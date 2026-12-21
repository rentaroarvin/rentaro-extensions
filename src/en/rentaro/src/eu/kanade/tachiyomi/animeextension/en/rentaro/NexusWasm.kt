package eu.kanade.tachiyomi.animeextension.en.rentaro

import java.math.BigInteger
import java.util.Arrays

/**
 * Minimal sandboxed WASM32 MVP interpreter (+ bulk-memory `memory.copy` / `memory.fill`)
 * for running Nexus's standalone cipher `.wasm` module on Android without native deps.
 *
 * Pure Kotlin, Android API 21 compatible (avoids API 26+ unsigned Integer/Long methods),
 * thread-safe per instance via an internal monitor, and bounded by [MAX_MEMORY_PAGES],
 * [MAX_CALL_DEPTH], and [MAX_STEPS] per exported invocation.
 */
internal class NexusWasm private constructor(
    private val types: Array<FuncType>,
    private val importFuncs: Array<ImportFunc>,
    private val funcTypeIndices: IntArray,
    private val bodies: Array<FuncBody>,
    private val globals: LongArray,
    private val globalMutable: BooleanArray,
    private val table: IntArray,
    private var memory: ByteArray,
    private val maxPages: Int,
    private val exportFuncs: Map<String, Int>,
) {
    private val lock = Any()
    private var importHandlers: Map<String, (IntArray) -> Long?> = emptyMap()

    class WasmTrap(message: String) : RuntimeException(message)

    private class FuncType(val params: IntArray, val results: IntArray)

    private class ImportFunc(val module: String, val name: String, val typeIdx: Int)

    private class FuncBody(
        val code: ByteArray,
        val localCount: Int,
        // Pre-parsed instruction target table keyed by PC relative to body start:
        // for block/loop/if: endPc; for if: elsePc (-1 if absent); for else: endPc.
        val blockEnd: IntArray,
        val ifElse: IntArray,
        val hasResult: BooleanArray,
    )

    private class ControlFrame(
        val kind: Int, // 0 = block, 1 = loop, 2 = if
        val startPc: Int,
        val endPc: Int,
        val stackHeight: Int,
        val arity: Int,
    )

    fun hasExport(name: String): Boolean = name in exportFuncs

    fun exportType(name: String): Pair<Int, Int>? {
        val funcIdx = exportFuncs[name] ?: return null
        val type = typeOfFunc(funcIdx)
        return type.params.size to type.results.size
    }

    fun imports(): List<Pair<String, String>> = importFuncs.map { it.module to it.name }

    fun importType(module: String, name: String): Pair<Int, Int>? {
        val imp = importFuncs.firstOrNull { it.module == module && it.name == name } ?: return null
        val type = types[imp.typeIdx]
        return type.params.size to type.results.size
    }

    fun setImportHandler(module: String, name: String, handler: (IntArray) -> Long?) {
        synchronized(lock) {
            importHandlers = importHandlers + ("$module.$name" to handler)
        }
    }

    /** Executes [fn] atomically under this instance's lock so linear memory stays consistent. */
    fun <T> withLock(fn: NexusWasm.() -> T): T = synchronized(lock) { fn() }

    fun readBytes(ptr: Int, len: Int): ByteArray {
        val start = checkRange(ptr, len)
        return memory.copyOfRange(start, start + len)
    }

    fun writeBytes(ptr: Int, data: ByteArray) {
        val start = checkRange(ptr, data.size)
        data.copyInto(memory, start)
    }

    fun fillBytes(ptr: Int, len: Int, value: Byte) {
        val start = checkRange(ptr, len)
        Arrays.fill(memory, start, start + len, value)
    }

    fun call(name: String, vararg args: Int): Int {
        val funcIdx = exportFuncs[name] ?: throw WasmTrap("Missing WASM export: $name")
        val type = typeOfFunc(funcIdx)
        if (args.size != type.params.size) {
            throw WasmTrap("Export $name expects ${type.params.size} args, got ${args.size}")
        }
        val longArgs = LongArray(args.size) { args[it].toLong() }
        val result = invoke(funcIdx, longArgs)
        return if (type.results.isEmpty()) 0 else result.toInt()
    }

    private fun invoke(rootFuncIdx: Int, rootArgs: LongArray): Long = synchronized(lock) {
        val ctx = ExecContext(MAX_STEPS)
        try {
            callFunc(rootFuncIdx, rootArgs, 0, ctx)
        } catch (e: WasmTrap) {
            throw e
        } catch (e: IndexOutOfBoundsException) {
            throw WasmTrap("WASM runtime bounds error: ${e.message}")
        }
    }

    private class ExecContext(var stepsRemaining: Long)

    private fun typeOfFunc(funcIdx: Int): FuncType {
        val typeIdx = if (funcIdx < importFuncs.size) {
            importFuncs[funcIdx].typeIdx
        } else {
            funcTypeIndices[funcIdx - importFuncs.size]
        }
        return types[typeIdx]
    }

    private fun callFunc(funcIdx: Int, args: LongArray, depth: Int, ctx: ExecContext): Long {
        if (depth >= MAX_CALL_DEPTH) throw WasmTrap("Call stack limit exceeded")
        if (funcIdx < importFuncs.size) {
            val imp = importFuncs[funcIdx]
            val handler = importHandlers["${imp.module}.${imp.name}"]
                ?: throw WasmTrap("Unbound WASM import: ${imp.module}.${imp.name}")
            val intArgs = IntArray(args.size) { args[it].toInt() }
            return handler(intArgs) ?: 0L
        }

        val definedIdx = funcIdx - importFuncs.size
        if (definedIdx !in bodies.indices) throw WasmTrap("Invalid function index: $funcIdx")
        val type = types[funcTypeIndices[definedIdx]]
        val body = bodies[definedIdx]
        val code = body.code
        val locals = LongArray(type.params.size + body.localCount)
        args.copyInto(locals, 0)

        var stack = LongArray(64)
        var sp = 0
        fun push(v: Long) {
            if (sp == stack.size) stack = stack.copyOf(stack.size * 2)
            stack[sp++] = v
        }
        fun pop(): Long {
            if (sp <= 0) throw WasmTrap("Operand stack underflow")
            return stack[--sp]
        }

        val frames = ArrayList<ControlFrame>(16)
        frames.add(ControlFrame(kind = 0, startPc = 0, endPc = code.size - 1, stackHeight = 0, arity = type.results.size))

        var pc = 0
        var steps = ctx.stepsRemaining
        while (pc < code.size) {
            if (--steps < 0L) throw WasmTrap("Instruction step budget exceeded")
            val opPos = pc
            val op = code[pc++].toInt() and 0xff

            when (op) {
                0x00 -> throw WasmTrap("unreachable")
                0x01 -> Unit // nop
                0x02 -> { // block
                    pc++ // blocktype
                    val endPc = body.blockEnd[opPos]
                    val arity = if (body.hasResult[opPos]) 1 else 0
                    frames.add(ControlFrame(0, opPos, endPc, sp, arity))
                }
                0x03 -> { // loop
                    pc++ // blocktype
                    val endPc = body.blockEnd[opPos]
                    val arity = if (body.hasResult[opPos]) 1 else 0
                    frames.add(ControlFrame(1, pc, endPc, sp, arity))
                }
                0x04 -> { // if
                    pc++ // blocktype
                    val cond = pop().toInt()
                    val endPc = body.blockEnd[opPos]
                    val elsePc = body.ifElse[opPos]
                    val arity = if (body.hasResult[opPos]) 1 else 0
                    if (cond != 0) {
                        frames.add(ControlFrame(2, opPos, endPc, sp, arity))
                    } else if (elsePc >= 0) {
                        frames.add(ControlFrame(2, opPos, endPc, sp, arity))
                        pc = elsePc + 1
                    } else {
                        pc = endPc + 1
                    }
                }
                0x05 -> { // else (reached only from end of taken `if` branch)
                    pc = body.blockEnd[opPos]
                }
                0x0b -> { // end
                    val frame = frames.removeAt(frames.size - 1)
                    if (frame.arity == 1) {
                        val res = pop()
                        sp = frame.stackHeight
                        push(res)
                    } else {
                        sp = frame.stackHeight
                    }
                    if (frames.isEmpty()) {
                        ctx.stepsRemaining = steps
                        return if (type.results.isEmpty()) 0L else pop()
                    }
                }
                0x0c -> { // br
                    val (relDepth, _) = readUleb32(code, pc)
                    pc = branch(frames, relDepth, stack, sp) { sp = it }
                    if (pc == -1) {
                        ctx.stepsRemaining = steps
                        return if (type.results.isEmpty()) 0L else pop()
                    }
                }
                0x0d -> { // br_if
                    val (relDepth, nextPc) = readUleb32(code, pc)
                    val cond = pop().toInt()
                    if (cond != 0) {
                        pc = branch(frames, relDepth, stack, sp) { sp = it }
                        if (pc == -1) {
                            ctx.stepsRemaining = steps
                            return if (type.results.isEmpty()) 0L else pop()
                        }
                    } else {
                        pc = nextPc
                    }
                }
                0x0e -> { // br_table
                    val (count, afterCount) = readUleb32(code, pc)
                    var q = afterCount
                    val idx = pop().toInt()
                    var chosenDepth = 0
                    for (i in 0..count) {
                        val (d, nq) = readUleb32(code, q)
                        q = nq
                        if (i == idx || (i == count && (idx < 0 || idx >= count))) {
                            chosenDepth = d
                        }
                    }
                    pc = branch(frames, chosenDepth, stack, sp) { sp = it }
                    if (pc == -1) {
                        ctx.stepsRemaining = steps
                        return if (type.results.isEmpty()) 0L else pop()
                    }
                }
                0x0f -> { // return
                    ctx.stepsRemaining = steps
                    return if (type.results.isEmpty()) 0L else pop()
                }
                0x10 -> { // call
                    val (target, nextPc) = readUleb32(code, pc)
                    pc = nextPc
                    val calleeType = typeOfFunc(target)
                    val callArgs = LongArray(calleeType.params.size)
                    for (i in callArgs.size - 1 downTo 0) callArgs[i] = pop()
                    ctx.stepsRemaining = steps
                    val res = callFunc(target, callArgs, depth + 1, ctx)
                    steps = ctx.stepsRemaining
                    if (calleeType.results.isNotEmpty()) push(res)
                }
                0x11 -> { // call_indirect
                    val (expectedTypeIdx, afterType) = readUleb32(code, pc)
                    val (tableIdx, nextPc) = readUleb32(code, afterType)
                    pc = nextPc
                    if (tableIdx != 0) throw WasmTrap("Unsupported table index: $tableIdx")
                    val elemIdx = pop().toInt()
                    if (elemIdx < 0 || elemIdx >= table.size) throw WasmTrap("Table index out of bounds: $elemIdx")
                    val target = table[elemIdx]
                    if (target < 0) throw WasmTrap("Uninitialized table element: $elemIdx")
                    val actualTypeIdx = if (target < importFuncs.size) {
                        importFuncs[target].typeIdx
                    } else {
                        funcTypeIndices[target - importFuncs.size]
                    }
                    if (!sameType(types[expectedTypeIdx], types[actualTypeIdx])) {
                        throw WasmTrap("Indirect call signature mismatch")
                    }
                    val calleeType = types[expectedTypeIdx]
                    val callArgs = LongArray(calleeType.params.size)
                    for (i in callArgs.size - 1 downTo 0) callArgs[i] = pop()
                    ctx.stepsRemaining = steps
                    val res = callFunc(target, callArgs, depth + 1, ctx)
                    steps = ctx.stepsRemaining
                    if (calleeType.results.isNotEmpty()) push(res)
                }
                0x1a -> pop() // drop
                0x1b -> { // select
                    val cond = pop().toInt()
                    val v2 = pop()
                    val v1 = pop()
                    push(if (cond != 0) v1 else v2)
                }
                0x20 -> { // local.get
                    val (idx, nextPc) = readUleb32(code, pc)
                    pc = nextPc
                    push(locals[idx])
                }
                0x21 -> { // local.set
                    val (idx, nextPc) = readUleb32(code, pc)
                    pc = nextPc
                    locals[idx] = pop()
                }
                0x22 -> { // local.tee
                    val (idx, nextPc) = readUleb32(code, pc)
                    pc = nextPc
                    locals[idx] = stack[sp - 1]
                }
                0x23 -> { // global.get
                    val (idx, nextPc) = readUleb32(code, pc)
                    pc = nextPc
                    push(globals[idx])
                }
                0x24 -> { // global.set
                    val (idx, nextPc) = readUleb32(code, pc)
                    pc = nextPc
                    if (!globalMutable[idx]) throw WasmTrap("Immutable global $idx")
                    globals[idx] = pop()
                }
                // Loads
                0x28 -> { // i32.load
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 4)
                    pc = nextPc
                    push(readIntLe(addr).toLong())
                }
                0x29 -> { // i64.load
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 8)
                    pc = nextPc
                    push(readLongLe(addr))
                }
                0x2c -> { // i32.load8_s
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 1)
                    pc = nextPc
                    push(memory[addr].toInt().toLong())
                }
                0x2d -> { // i32.load8_u
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 1)
                    pc = nextPc
                    push((memory[addr].toInt() and 0xff).toLong())
                }
                0x2e -> { // i32.load16_s
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 2)
                    pc = nextPc
                    push(readShortLe(addr).toInt().toLong())
                }
                0x2f -> { // i32.load16_u
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 2)
                    pc = nextPc
                    push((readShortLe(addr).toInt() and 0xffff).toLong())
                }
                0x30 -> { // i64.load8_s
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 1)
                    pc = nextPc
                    push(memory[addr].toLong())
                }
                0x31 -> { // i64.load8_u
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 1)
                    pc = nextPc
                    push((memory[addr].toInt() and 0xff).toLong())
                }
                0x32 -> { // i64.load16_s
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 2)
                    pc = nextPc
                    push(readShortLe(addr).toLong())
                }
                0x33 -> { // i64.load16_u
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 2)
                    pc = nextPc
                    push((readShortLe(addr).toInt() and 0xffff).toLong())
                }
                0x34 -> { // i64.load32_s
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 4)
                    pc = nextPc
                    push(readIntLe(addr).toLong())
                }
                0x35 -> { // i64.load32_u
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 4)
                    pc = nextPc
                    push(readIntLe(addr).toLong() and 0xffffffffL)
                }
                // Stores
                0x36 -> { // i32.store
                    val v = pop().toInt()
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 4)
                    pc = nextPc
                    writeIntLe(addr, v)
                }
                0x37 -> { // i64.store
                    val v = pop()
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 8)
                    pc = nextPc
                    writeLongLe(addr, v)
                }
                0x3a -> { // i32.store8
                    val v = pop().toInt()
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 1)
                    pc = nextPc
                    memory[addr] = v.toByte()
                }
                0x3b -> { // i32.store16
                    val v = pop().toInt()
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 2)
                    pc = nextPc
                    writeShortLe(addr, v)
                }
                0x3c -> { // i64.store8
                    val v = pop()
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 1)
                    pc = nextPc
                    memory[addr] = v.toByte()
                }
                0x3d -> { // i64.store16
                    val v = pop()
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 2)
                    pc = nextPc
                    writeShortLe(addr, v.toInt())
                }
                0x3e -> { // i64.store32
                    val v = pop()
                    val (addr, nextPc) = readMemAddr(code, pc, pop().toInt(), 4)
                    pc = nextPc
                    writeIntLe(addr, v.toInt())
                }
                0x3f -> { // memory.size
                    pc++ // mem idx 0
                    push((memory.size / PAGE_SIZE).toLong())
                }
                0x40 -> { // memory.grow
                    pc++ // mem idx 0
                    val delta = pop().toInt()
                    val curPages = memory.size / PAGE_SIZE
                    if (delta < 0 || curPages.toLong() + delta.toLong() > maxPages.toLong()) {
                        push(-1L)
                    } else {
                        val newPages = curPages + delta
                        if (delta > 0) memory = memory.copyOf(newPages * PAGE_SIZE)
                        push(curPages.toLong())
                    }
                }
                // Constants
                0x41 -> { // i32.const
                    val (v, nextPc) = readSleb32(code, pc)
                    pc = nextPc
                    push(v.toLong())
                }
                0x42 -> { // i64.const
                    val (v, nextPc) = readSleb64(code, pc)
                    pc = nextPc
                    push(v)
                }
                // i32 comparisons
                0x45 -> push(if (pop().toInt() == 0) 1L else 0L) // i32.eqz
                0x46 -> {
                    val b = pop().toInt()
                    push(if (pop().toInt() == b) 1L else 0L)
                } // eq
                0x47 -> {
                    val b = pop().toInt()
                    push(if (pop().toInt() != b) 1L else 0L)
                } // ne
                0x48 -> {
                    val b = pop().toInt()
                    push(if (pop().toInt() < b) 1L else 0L)
                } // lt_s
                0x49 -> {
                    val b = pop().toInt()
                    push(if (cmpU32(pop().toInt(), b) < 0) 1L else 0L)
                } // lt_u
                0x4a -> {
                    val b = pop().toInt()
                    push(if (pop().toInt() > b) 1L else 0L)
                } // gt_s
                0x4b -> {
                    val b = pop().toInt()
                    push(if (cmpU32(pop().toInt(), b) > 0) 1L else 0L)
                } // gt_u
                0x4c -> {
                    val b = pop().toInt()
                    push(if (pop().toInt() <= b) 1L else 0L)
                } // le_s
                0x4d -> {
                    val b = pop().toInt()
                    push(if (cmpU32(pop().toInt(), b) <= 0) 1L else 0L)
                } // le_u
                0x4e -> {
                    val b = pop().toInt()
                    push(if (pop().toInt() >= b) 1L else 0L)
                } // ge_s
                0x4f -> {
                    val b = pop().toInt()
                    push(if (cmpU32(pop().toInt(), b) >= 0) 1L else 0L)
                } // ge_u
                // i64 comparisons
                0x50 -> push(if (pop() == 0L) 1L else 0L) // i64.eqz
                0x51 -> {
                    val b = pop()
                    push(if (pop() == b) 1L else 0L)
                } // eq
                0x52 -> {
                    val b = pop()
                    push(if (pop() != b) 1L else 0L)
                } // ne
                0x53 -> {
                    val b = pop()
                    push(if (pop() < b) 1L else 0L)
                } // lt_s
                0x54 -> {
                    val b = pop()
                    push(if (cmpU64(pop(), b) < 0) 1L else 0L)
                } // lt_u
                0x55 -> {
                    val b = pop()
                    push(if (pop() > b) 1L else 0L)
                } // gt_s
                0x56 -> {
                    val b = pop()
                    push(if (cmpU64(pop(), b) > 0) 1L else 0L)
                } // gt_u
                0x57 -> {
                    val b = pop()
                    push(if (pop() <= b) 1L else 0L)
                } // le_s
                0x58 -> {
                    val b = pop()
                    push(if (cmpU64(pop(), b) <= 0) 1L else 0L)
                } // le_u
                0x59 -> {
                    val b = pop()
                    push(if (pop() >= b) 1L else 0L)
                } // ge_s
                0x5a -> {
                    val b = pop()
                    push(if (cmpU64(pop(), b) >= 0) 1L else 0L)
                } // ge_u
                // i32 arithmetic
                0x67 -> push(Integer.numberOfLeadingZeros(pop().toInt()).toLong()) // clz
                0x68 -> push(Integer.numberOfTrailingZeros(pop().toInt()).toLong()) // ctz
                0x69 -> push(Integer.bitCount(pop().toInt()).toLong()) // popcnt
                0x6a -> {
                    val b = pop().toInt()
                    push((pop().toInt() + b).toLong())
                } // add
                0x6b -> {
                    val b = pop().toInt()
                    push((pop().toInt() - b).toLong())
                } // sub
                0x6c -> {
                    val b = pop().toInt()
                    push((pop().toInt() * b).toLong())
                } // mul
                0x6d -> { // div_s
                    val b = pop().toInt()
                    val a = pop().toInt()
                    if (b == 0) throw WasmTrap("integer divide by zero")
                    if (a == Int.MIN_VALUE && b == -1) throw WasmTrap("integer overflow")
                    push((a / b).toLong())
                }
                0x6e -> { // div_u
                    val b = pop().toInt()
                    val a = pop().toInt()
                    if (b == 0) throw WasmTrap("integer divide by zero")
                    push(((a.toLong() and 0xffffffffL) / (b.toLong() and 0xffffffffL)).toInt().toLong())
                }
                0x6f -> { // rem_s
                    val b = pop().toInt()
                    val a = pop().toInt()
                    if (b == 0) throw WasmTrap("integer divide by zero")
                    push(if (a == Int.MIN_VALUE && b == -1) 0L else (a % b).toLong())
                }
                0x70 -> { // rem_u
                    val b = pop().toInt()
                    val a = pop().toInt()
                    if (b == 0) throw WasmTrap("integer divide by zero")
                    push(((a.toLong() and 0xffffffffL) % (b.toLong() and 0xffffffffL)).toInt().toLong())
                }
                0x71 -> {
                    val b = pop().toInt()
                    push((pop().toInt() and b).toLong())
                } // and
                0x72 -> {
                    val b = pop().toInt()
                    push((pop().toInt() or b).toLong())
                } // or
                0x73 -> {
                    val b = pop().toInt()
                    push((pop().toInt() xor b).toLong())
                } // xor
                0x74 -> {
                    val b = pop().toInt()
                    push((pop().toInt() shl (b and 31)).toLong())
                } // shl
                0x75 -> {
                    val b = pop().toInt()
                    push((pop().toInt() shr (b and 31)).toLong())
                } // shr_s
                0x76 -> {
                    val b = pop().toInt()
                    push((pop().toInt() ushr (b and 31)).toLong())
                } // shr_u
                0x77 -> {
                    val b = pop().toInt()
                    push(Integer.rotateLeft(pop().toInt(), b).toLong())
                } // rotl
                0x78 -> {
                    val b = pop().toInt()
                    push(Integer.rotateRight(pop().toInt(), b).toLong())
                } // rotr
                // i64 arithmetic
                0x79 -> push(java.lang.Long.numberOfLeadingZeros(pop()).toLong()) // clz
                0x7a -> push(java.lang.Long.numberOfTrailingZeros(pop()).toLong()) // ctz
                0x7b -> push(java.lang.Long.bitCount(pop()).toLong()) // popcnt
                0x7c -> {
                    val b = pop()
                    push(pop() + b)
                } // add
                0x7d -> {
                    val b = pop()
                    push(pop() - b)
                } // sub
                0x7e -> {
                    val b = pop()
                    push(pop() * b)
                } // mul
                0x7f -> { // div_s
                    val b = pop()
                    val a = pop()
                    if (b == 0L) throw WasmTrap("integer divide by zero")
                    if (a == Long.MIN_VALUE && b == -1L) throw WasmTrap("integer overflow")
                    push(a / b)
                }
                0x80 -> { // div_u
                    val b = pop()
                    val a = pop()
                    if (b == 0L) throw WasmTrap("integer divide by zero")
                    push(divU64(a, b))
                }
                0x81 -> { // rem_s
                    val b = pop()
                    val a = pop()
                    if (b == 0L) throw WasmTrap("integer divide by zero")
                    push(if (a == Long.MIN_VALUE && b == -1L) 0L else a % b)
                }
                0x82 -> { // rem_u
                    val b = pop()
                    val a = pop()
                    if (b == 0L) throw WasmTrap("integer divide by zero")
                    push(remU64(a, b))
                }
                0x83 -> {
                    val b = pop()
                    push(pop() and b)
                } // and
                0x84 -> {
                    val b = pop()
                    push(pop() or b)
                } // or
                0x85 -> {
                    val b = pop()
                    push(pop() xor b)
                } // xor
                0x86 -> {
                    val b = pop().toInt()
                    push(pop() shl (b and 63))
                } // shl
                0x87 -> {
                    val b = pop().toInt()
                    push(pop() shr (b and 63))
                } // shr_s
                0x88 -> {
                    val b = pop().toInt()
                    push(pop() ushr (b and 63))
                } // shr_u
                0x89 -> {
                    val b = pop().toInt()
                    push(java.lang.Long.rotateLeft(pop(), b))
                } // rotl
                0x8a -> {
                    val b = pop().toInt()
                    push(java.lang.Long.rotateRight(pop(), b))
                } // rotr
                // Conversions / sign extensions
                0xa7 -> push(pop().toInt().toLong()) // i32.wrap_i64
                0xac -> push(pop().toInt().toLong()) // i64.extend_i32_s
                0xad -> push(pop().toInt().toLong() and 0xffffffffL) // i64.extend_i32_u
                0xc0 -> push(pop().toByte().toInt().toLong()) // i32.extend8_s
                0xc1 -> push(pop().toShort().toInt().toLong()) // i32.extend16_s
                0xc2 -> push(pop().toByte().toLong()) // i64.extend8_s
                0xc3 -> push(pop().toShort().toLong()) // i64.extend16_s
                0xc4 -> push(pop().toInt().toLong()) // i64.extend32_s
                0xfc -> { // Bulk memory prefix
                    val (sub, afterSub) = readUleb32(code, pc)
                    when (sub) {
                        10 -> { // memory.copy
                            val (_, afterDst) = readUleb32(code, afterSub)
                            val (_, nextPc) = readUleb32(code, afterDst)
                            pc = nextPc
                            val n = pop().toInt()
                            val src = pop().toInt()
                            val dst = pop().toInt()
                            val srcOff = checkRange(src, n)
                            val dstOff = checkRange(dst, n)
                            if (n > 0) System.arraycopy(memory, srcOff, memory, dstOff, n)
                        }
                        11 -> { // memory.fill
                            val (_, nextPc) = readUleb32(code, afterSub)
                            pc = nextPc
                            val n = pop().toInt()
                            val valByte = pop().toInt().toByte()
                            val dst = pop().toInt()
                            val dstOff = checkRange(dst, n)
                            if (n > 0) Arrays.fill(memory, dstOff, dstOff + n, valByte)
                        }
                        else -> throw WasmTrap("Unsupported 0xfc opcode: $sub")
                    }
                }
                else -> throw WasmTrap("Unsupported WASM opcode: 0x${op.toString(16)}")
            }
        }
        throw WasmTrap("Unexpected end of WASM function")
    }

    /**
     * Unwinds [frames] to the target at [relDepth]. Returns the new PC, or `-1` if the branch
     * targets the function root frame (meaning the function returns immediately).
     */
    private fun branch(
        frames: ArrayList<ControlFrame>,
        relDepth: Int,
        stack: LongArray,
        spIn: Int,
        setSp: (Int) -> Unit,
    ): Int {
        val targetIdx = frames.size - 1 - relDepth
        if (targetIdx < 0) throw WasmTrap("Invalid branch depth: $relDepth")
        val target = frames[targetIdx]
        var sp = spIn
        val retVal = if (target.kind != 1 && target.arity == 1) {
            if (sp <= 0) throw WasmTrap("Operand stack underflow on branch")
            stack[--sp]
        } else {
            0L
        }
        while (frames.size - 1 > targetIdx) frames.removeAt(frames.size - 1)
        sp = target.stackHeight
        if (target.kind == 1) {
            setSp(sp)
            return target.startPc
        }
        frames.removeAt(frames.size - 1)
        if (target.arity == 1) stack[sp++] = retVal
        setSp(sp)
        return if (frames.isEmpty()) -1 else target.endPc + 1
    }

    private fun readMemAddr(code: ByteArray, pc: Int, base: Int, width: Int): Pair<Int, Int> {
        val (_, afterAlign) = readUleb32(code, pc)
        val (offset, nextPc) = readUleb32(code, afterAlign)
        val addr = (base.toLong() and 0xffffffffL) + (offset.toLong() and 0xffffffffL)
        if (addr < 0L || addr + width.toLong() > memory.size.toLong()) {
            throw WasmTrap("Memory access out of bounds: $addr+$width (size=${memory.size})")
        }
        return addr.toInt() to nextPc
    }

    private fun checkRange(ptr: Int, len: Int): Int {
        if (len < 0) throw WasmTrap("Negative memory length: $len")
        val start = ptr.toLong() and 0xffffffffL
        val end = start + len.toLong()
        if (end > memory.size.toLong()) {
            throw WasmTrap("Memory range out of bounds: $start+$len (size=${memory.size})")
        }
        return start.toInt()
    }

    private fun readShortLe(addr: Int): Short = ((memory[addr].toInt() and 0xff) or ((memory[addr + 1].toInt() and 0xff) shl 8)).toShort()

    private fun writeShortLe(addr: Int, value: Int) {
        memory[addr] = (value and 0xff).toByte()
        memory[addr + 1] = ((value ushr 8) and 0xff).toByte()
    }

    private fun readIntLe(addr: Int): Int = (memory[addr].toInt() and 0xff) or
        ((memory[addr + 1].toInt() and 0xff) shl 8) or
        ((memory[addr + 2].toInt() and 0xff) shl 16) or
        ((memory[addr + 3].toInt() and 0xff) shl 24)

    private fun writeIntLe(addr: Int, value: Int) {
        memory[addr] = (value and 0xff).toByte()
        memory[addr + 1] = ((value ushr 8) and 0xff).toByte()
        memory[addr + 2] = ((value ushr 16) and 0xff).toByte()
        memory[addr + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun readLongLe(addr: Int): Long {
        var out = 0L
        for (i in 0 until 8) {
            out = out or ((memory[addr + i].toLong() and 0xffL) shl (8 * i))
        }
        return out
    }

    private fun writeLongLe(addr: Int, value: Long) {
        for (i in 0 until 8) {
            memory[addr + i] = ((value ushr (8 * i)) and 0xffL).toByte()
        }
    }

    private fun cmpU32(a: Int, b: Int): Int = (a xor Int.MIN_VALUE).compareTo(b xor Int.MIN_VALUE)

    private fun cmpU64(a: Long, b: Long): Int = (a xor Long.MIN_VALUE).compareTo(b xor Long.MIN_VALUE)

    private fun divU64(a: Long, b: Long): Long {
        if (a >= 0L && b > 0L) return a / b
        return toUnsignedBigInt(a).divide(toUnsignedBigInt(b)).toLong()
    }

    private fun remU64(a: Long, b: Long): Long {
        if (a >= 0L && b > 0L) return a % b
        return toUnsignedBigInt(a).remainder(toUnsignedBigInt(b)).toLong()
    }

    private fun toUnsignedBigInt(v: Long): BigInteger {
        val bytes = ByteArray(8)
        for (i in 0 until 8) bytes[7 - i] = ((v ushr (8 * i)) and 0xffL).toByte()
        return BigInteger(1, bytes)
    }

    private fun sameType(a: FuncType, b: FuncType): Boolean = a.params.contentEquals(b.params) && a.results.contentEquals(b.results)

    companion object {
        private const val PAGE_SIZE = 65_536
        private const val MAX_MEMORY_PAGES = 256 // 16 MiB cap
        private const val MAX_CALL_DEPTH = 256
        private const val MAX_STEPS = 10_000_000L

        fun load(wasm: ByteArray): NexusWasm = try {
            loadInternal(wasm)
        } catch (e: WasmTrap) {
            throw e
        } catch (e: IndexOutOfBoundsException) {
            throw WasmTrap("Malformed WASM binary: ${e.message}")
        }

        private fun loadInternal(wasm: ByteArray): NexusWasm {
            if (wasm.size < 8 ||
                wasm[0] != 0x00.toByte() ||
                wasm[1] != 0x61.toByte() ||
                wasm[2] != 0x73.toByte() ||
                wasm[3] != 0x6d.toByte() ||
                wasm[4] != 0x01.toByte() ||
                wasm[5] != 0x00.toByte() ||
                wasm[6] != 0x00.toByte() ||
                wasm[7] != 0x00.toByte()
            ) {
                throw WasmTrap("Invalid WASM header")
            }

            val sections = HashMap<Int, ByteArray>()
            var pos = 8
            while (pos < wasm.size) {
                val id = wasm[pos++].toInt() and 0xff
                val (size, afterSize) = readUleb32(wasm, pos)
                if (size < 0 || afterSize + size > wasm.size) throw WasmTrap("Truncated WASM section $id")
                if (id != 0) sections[id] = wasm.copyOfRange(afterSize, afterSize + size)
                pos = afterSize + size
            }

            val types = sections[1]?.let(::parseTypes) ?: emptyArray()
            val importFuncs = sections[2]?.let(::parseImports) ?: emptyArray()
            val funcTypeIndices = sections[3]?.let(::parseFuncSection) ?: IntArray(0)
            val tableSize = sections[4]?.let(::parseTableSize) ?: 0
            val (minPages, maxPages) = sections[5]?.let(::parseMemoryLimits) ?: (0 to MAX_MEMORY_PAGES)
            if (minPages < 0 || minPages > MAX_MEMORY_PAGES) throw WasmTrap("WASM memory too large: $minPages pages")
            val effectiveMax = minOf(maxPages, MAX_MEMORY_PAGES).coerceAtLeast(minPages)
            val memory = ByteArray(minPages * PAGE_SIZE)

            val (globals, globalMutable) = sections[6]?.let(::parseGlobals) ?: (LongArray(0) to BooleanArray(0))
            val exportFuncs = sections[7]?.let(::parseExports) ?: emptyMap()
            val table = IntArray(tableSize) { -1 }
            sections[9]?.let { applyElements(it, table, globals) }
            val bodies = sections[10]?.let(::parseCodeSection) ?: emptyArray()
            if (bodies.size != funcTypeIndices.size) throw WasmTrap("Code/function count mismatch")
            sections[11]?.let { applyData(it, memory, globals) }

            return NexusWasm(
                types = types,
                importFuncs = importFuncs,
                funcTypeIndices = funcTypeIndices,
                bodies = bodies,
                globals = globals,
                globalMutable = globalMutable,
                table = table,
                memory = memory,
                maxPages = effectiveMax,
                exportFuncs = exportFuncs,
            )
        }

        private fun parseTypes(sec: ByteArray): Array<FuncType> {
            val (count, start) = readUleb32(sec, 0)
            var p = start
            return Array(count) {
                if (sec[p++].toInt() and 0xff != 0x60) throw WasmTrap("Invalid function type form")
                val (pc, afterPc) = readUleb32(sec, p)
                p = afterPc
                val params = IntArray(pc) { sec[p++].toInt() and 0xff }
                val (rc, afterRc) = readUleb32(sec, p)
                p = afterRc
                if (rc > 1) throw WasmTrap("Multi-value WASM functions unsupported")
                val results = IntArray(rc) { sec[p++].toInt() and 0xff }
                FuncType(params, results)
            }
        }

        private fun parseImports(sec: ByteArray): Array<ImportFunc> {
            val (count, start) = readUleb32(sec, 0)
            var p = start
            val out = ArrayList<ImportFunc>(count)
            repeat(count) {
                val (mod, p1) = readString(sec, p)
                val (name, p2) = readString(sec, p1)
                val kind = sec[p2].toInt() and 0xff
                p = p2 + 1
                if (kind != 0) throw WasmTrap("Only function imports supported (got kind=$kind)")
                val (typeIdx, p3) = readUleb32(sec, p)
                p = p3
                out.add(ImportFunc(mod, name, typeIdx))
            }
            return out.toTypedArray()
        }

        private fun parseFuncSection(sec: ByteArray): IntArray {
            val (count, start) = readUleb32(sec, 0)
            var p = start
            return IntArray(count) {
                val (ti, next) = readUleb32(sec, p)
                p = next
                ti
            }
        }

        private fun parseTableSize(sec: ByteArray): Int {
            val (count, start) = readUleb32(sec, 0)
            if (count == 0) return 0
            if (count > 1) throw WasmTrap("Multiple tables unsupported")
            var p = start
            if (sec[p++].toInt() and 0xff != 0x70) throw WasmTrap("Unsupported table elemtype")
            p++ // limits flags; bit 0 indicates optional max field, which we ignore.
            val min = readUleb32(sec, p).first
            if (min < 0 || min > 65_536) throw WasmTrap("Table too large: $min")
            return min
        }

        private fun parseMemoryLimits(sec: ByteArray): Pair<Int, Int> {
            val (count, start) = readUleb32(sec, 0)
            if (count == 0) return 0 to MAX_MEMORY_PAGES
            if (count > 1) throw WasmTrap("Multiple memories unsupported")
            var p = start
            val flags = sec[p++].toInt() and 0xff
            val (min, p2) = readUleb32(sec, p)
            val max = if (flags and 1 != 0) readUleb32(sec, p2).first else MAX_MEMORY_PAGES
            return min to max
        }

        private fun parseGlobals(sec: ByteArray): Pair<LongArray, BooleanArray> {
            val (count, start) = readUleb32(sec, 0)
            var p = start
            val values = LongArray(count)
            val muts = BooleanArray(count)
            for (i in 0 until count) {
                p++ // valtype
                muts[i] = (sec[p++].toInt() and 0xff) == 1
                val (v, next) = evalInitExpr(sec, p, values)
                values[i] = v
                p = next
            }
            return values to muts
        }

        private fun parseExports(sec: ByteArray): Map<String, Int> {
            val (count, start) = readUleb32(sec, 0)
            var p = start
            val out = LinkedHashMap<String, Int>()
            repeat(count) {
                val (name, p1) = readString(sec, p)
                val kind = sec[p1].toInt() and 0xff
                val (idx, p2) = readUleb32(sec, p1 + 1)
                p = p2
                if (kind == 0) out[name] = idx
            }
            return out
        }

        private fun applyElements(sec: ByteArray, table: IntArray, globals: LongArray) {
            val (count, start) = readUleb32(sec, 0)
            var p = start
            repeat(count) {
                val (flags, p1) = readUleb32(sec, p)
                if (flags != 0) throw WasmTrap("Unsupported element segment flags: $flags")
                val (offsetLong, p2) = evalInitExpr(sec, p1, globals)
                val offset = offsetLong.toInt()
                val (n, p3) = readUleb32(sec, p2)
                p = p3
                if (offset < 0 || offset.toLong() + n.toLong() > table.size.toLong()) {
                    throw WasmTrap("Element segment out of bounds")
                }
                for (i in 0 until n) {
                    val (fi, next) = readUleb32(sec, p)
                    table[offset + i] = fi
                    p = next
                }
            }
        }

        private fun applyData(sec: ByteArray, memory: ByteArray, globals: LongArray) {
            val (count, start) = readUleb32(sec, 0)
            var p = start
            repeat(count) {
                val (flags, p1) = readUleb32(sec, p)
                if (flags != 0) throw WasmTrap("Unsupported data segment flags: $flags")
                val (offsetLong, p2) = evalInitExpr(sec, p1, globals)
                val offset = offsetLong and 0xffffffffL
                val (len, p3) = readUleb32(sec, p2)
                if (len < 0 || offset + len.toLong() > memory.size.toLong() || p3 + len > sec.size) {
                    throw WasmTrap("Data segment out of bounds")
                }
                sec.copyInto(memory, offset.toInt(), p3, p3 + len)
                p = p3 + len
            }
        }

        private fun parseCodeSection(sec: ByteArray): Array<FuncBody> {
            val (count, start) = readUleb32(sec, 0)
            var p = start
            return Array(count) {
                val (bodySize, bodyStart) = readUleb32(sec, p)
                val bodyEnd = bodyStart + bodySize
                if (bodySize < 0 || bodyEnd > sec.size) throw WasmTrap("Truncated function body")
                var q = bodyStart
                val (localGroups, afterGroups) = readUleb32(sec, q)
                q = afterGroups
                var localCount = 0
                repeat(localGroups) {
                    val (n, next) = readUleb32(sec, q)
                    if (n < 0 || localCount.toLong() + n.toLong() > 65_536L) {
                        throw WasmTrap("Function local count too large")
                    }
                    localCount += n
                    q = next + 1 // skip valtype
                }
                val code = sec.copyOfRange(q, bodyEnd)
                p = bodyEnd
                preparseBody(code, localCount)
            }
        }

        private fun preparseBody(code: ByteArray, localCount: Int): FuncBody {
            val blockEnd = IntArray(code.size) { -1 }
            val ifElse = IntArray(code.size) { -1 }
            val hasResult = BooleanArray(code.size)
            val openPc = ArrayList<Int>(16)
            val openKind = ArrayList<Int>(16) // 0=block/loop, 2=if, 3=else
            var p = 0
            while (p < code.size) {
                val opPos = p
                val op = code[p++].toInt() and 0xff
                when (op) {
                    0x02, 0x03 -> {
                        val bt = code[p++].toInt() and 0xff
                        if (bt != 0x40 && bt != 0x7f && bt != 0x7e) {
                            throw WasmTrap("Unsupported blocktype: 0x${bt.toString(16)}")
                        }
                        hasResult[opPos] = bt != 0x40
                        openPc.add(opPos)
                        openKind.add(0)
                    }
                    0x04 -> {
                        val bt = code[p++].toInt() and 0xff
                        if (bt != 0x40 && bt != 0x7f && bt != 0x7e) {
                            throw WasmTrap("Unsupported blocktype: 0x${bt.toString(16)}")
                        }
                        hasResult[opPos] = bt != 0x40
                        openPc.add(opPos)
                        openKind.add(2)
                    }
                    0x05 -> {
                        if (openPc.isEmpty() || openKind[openKind.size - 1] != 2) {
                            throw WasmTrap("Misplaced else opcode")
                        }
                        val ifPos = openPc[openPc.size - 1]
                        ifElse[ifPos] = opPos
                        openPc[openPc.size - 1] = opPos
                        openKind[openKind.size - 1] = 3
                    }
                    0x0b -> {
                        if (openPc.isNotEmpty()) {
                            val topPos = openPc.removeAt(openPc.size - 1)
                            val topKind = openKind.removeAt(openKind.size - 1)
                            blockEnd[topPos] = opPos
                            if (topKind == 3) {
                                // Map the matching `if` to the final `end` too.
                                for (k in opPos - 1 downTo 0) {
                                    if (ifElse[k] == topPos) {
                                        blockEnd[k] = opPos
                                        break
                                    }
                                }
                            }
                        }
                    }
                    0x0c, 0x0d, 0x10, 0x20, 0x21, 0x22, 0x23, 0x24, 0x3f, 0x40 -> {
                        p = readUleb32(code, p).second
                    }
                    0x0e -> {
                        val (c, afterC) = readUleb32(code, p)
                        p = afterC
                        repeat(c + 1) { p = readUleb32(code, p).second }
                    }
                    0x11 -> {
                        val (_, p1) = readUleb32(code, p)
                        p = readUleb32(code, p1).second
                    }
                    0x41 -> p = readSleb32(code, p).second
                    0x42 -> p = readSleb64(code, p).second
                    0x43 -> p += 4
                    0x44 -> p += 8
                    0xfc -> {
                        val (sub, p1) = readUleb32(code, p)
                        p = when (sub) {
                            10 -> readUleb32(code, readUleb32(code, p1).second).second
                            11 -> readUleb32(code, p1).second
                            else -> throw WasmTrap("Unsupported 0xfc opcode: $sub")
                        }
                    }
                    else -> {
                        if (op in 0x28..0x3e) {
                            val (_, p1) = readUleb32(code, p)
                            p = readUleb32(code, p1).second
                        }
                    }
                }
            }
            if (openPc.isNotEmpty()) throw WasmTrap("Unclosed WASM block")
            return FuncBody(code, localCount, blockEnd, ifElse, hasResult)
        }

        private fun evalInitExpr(sec: ByteArray, start: Int, globals: LongArray): Pair<Long, Int> {
            var p = start
            val op = sec[p++].toInt() and 0xff
            val value = when (op) {
                0x41 -> {
                    val (v, next) = readSleb32(sec, p)
                    p = next
                    v.toLong()
                }
                0x42 -> {
                    val (v, next) = readSleb64(sec, p)
                    p = next
                    v
                }
                0x23 -> {
                    val (idx, next) = readUleb32(sec, p)
                    p = next
                    globals[idx]
                }
                else -> throw WasmTrap("Unsupported init expr opcode: 0x${op.toString(16)}")
            }
            if (sec[p++].toInt() and 0xff != 0x0b) throw WasmTrap("Init expr missing end")
            return value to p
        }

        private fun readString(bytes: ByteArray, start: Int): Pair<String, Int> {
            val (len, p) = readUleb32(bytes, start)
            if (len < 0 || p + len > bytes.size) throw WasmTrap("Truncated WASM string")
            return String(bytes, p, len, Charsets.UTF_8) to (p + len)
        }

        private fun readUleb32(bytes: ByteArray, start: Int): Pair<Int, Int> {
            var result = 0
            var shift = 0
            var p = start
            while (p < bytes.size && shift <= 28) {
                val b = bytes[p++].toInt() and 0xff
                result = result or ((b and 0x7f) shl shift)
                if ((b and 0x80) == 0) return result to p
                shift += 7
            }
            throw WasmTrap("Invalid uleb128 at $start")
        }

        private fun readSleb32(bytes: ByteArray, start: Int): Pair<Int, Int> {
            var result = 0
            var shift = 0
            var p = start
            var b: Int
            while (p < bytes.size && shift <= 28) {
                b = bytes[p++].toInt() and 0xff
                result = result or ((b and 0x7f) shl shift)
                shift += 7
                if ((b and 0x80) == 0) {
                    if (shift < 32 && (b and 0x40) != 0) result = result or (0.inv() shl shift)
                    return result to p
                }
            }
            throw WasmTrap("Invalid sleb128(32) at $start")
        }

        private fun readSleb64(bytes: ByteArray, start: Int): Pair<Long, Int> {
            var result = 0L
            var shift = 0
            var p = start
            var b: Int
            while (p < bytes.size && shift < 70) {
                b = bytes[p++].toInt() and 0xff
                result = result or ((b.toLong() and 0x7fL) shl shift)
                shift += 7
                if ((b and 0x80) == 0) {
                    if (shift < 64 && (b and 0x40) != 0) result = result or (0L.inv() shl shift)
                    return result to p
                }
            }
            throw WasmTrap("Invalid sleb128(64) at $start")
        }
    }
}
