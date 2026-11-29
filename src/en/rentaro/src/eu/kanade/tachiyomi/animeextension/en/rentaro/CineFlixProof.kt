package eu.kanade.tachiyomi.animeextension.en.rentaro

import java.security.MessageDigest

/**
 * Proof of work for the CineFlix playback API.
 *
 * Older challenges are a single SHA-256 puzzle, kept here as [solve]:
 *
 *     SHA-256("<challenge>:<counter>")  ->  >= difficulty leading zero bits
 *
 * The current API answers with a `version` 3 challenge instead, which ships a
 * 520-byte bytecode `program` run by `/playback-proof.js?v=4` in a Web Worker.
 * The scheme was recovered from that worker (and confirmed against a captured
 * session, whose four counters this implementation reproduces exactly):
 *
 *  - `program` is 8 register bytes forming a permutation of 0..7, followed by
 *    64 eight-byte instructions. Every instruction is
 *    `{op, dst, rhs, rotate, imm32(le)}` and one of eight integer mixes, applied
 *    over 4096 words of PRNG memory seeded from the round's SHA-256.
 *  - Round `r` hashes `"v3:<challengeId>:<challenge>:<sha256(program)>:<r>:
 *    <previous round's hash>:"` and searches `counter` from zero for a
 *    `SHA-256(prefix + counter + ":" + state)` with `difficulty` leading zero
 *    bits. The resulting counters are posted back as an array.
 *
 * Difficulty 10 finds a counter in about a thousand tries, so a round costs a
 * few milliseconds; the work still grows exponentially, hence the ceilings.
 */
internal object CineFlixProof {

    /** Refuses a difficulty that could spin for minutes rather than millis. */
    private const val MAX_DIFFICULTY = 256

    /** Bounds the search even if the digest never clears the bar. */
    private const val MAX_COUNTER_V1 = 1 shl 26

    /** The worker's own per-round ceiling for a v3 challenge. */
    private const val MAX_COUNTER_V3 = 50_000_000

    private const val REGISTERS = 8
    private const val INSTRUCTION_COUNT = 64
    private const val INSTRUCTION_BYTES = 8
    private const val MEMORY_WORDS = 0x1000
    private const val PROGRAM_BYTES = REGISTERS + INSTRUCTION_COUNT * INSTRUCTION_BYTES
    private const val PROGRAM_HEX_LENGTH = PROGRAM_BYTES * 2
    private const val STATE_BYTES = 36
    private const val DEFAULT_TIMEOUT_MS = 20_000L

    private val COLON = ":".toByteArray(Charsets.US_ASCII)
    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    /**
     * Returns the lowest counter whose digest satisfies [difficulty], or null
     * if the search is refused or exhausted. Legacy (v1) single-hash scheme.
     */
    fun solve(challenge: String, difficulty: Int): Int? {
        if (challenge.isBlank()) return null
        if (difficulty <= 0 || difficulty > MAX_DIFFICULTY) return null

        val digest = MessageDigest.getInstance("SHA-256")
        val prefix = "$challenge:".toByteArray(Charsets.UTF_8)

        for (counter in 0 until MAX_COUNTER_V1) {
            digest.reset()
            digest.update(prefix)
            digest.update(counter.toString().toByteArray(Charsets.US_ASCII))
            if (leadingZeroBits(digest.digest()) >= difficulty) return counter
        }
        return null
    }

    /**
     * Runs the v3 program for every round and returns the counters the stream
     * endpoint expects, or null when the challenge is malformed, the search is
     * exhausted or [timeoutMs] elapses.
     */
    fun solveV3(
        challengeId: String,
        challenge: String,
        programHex: String,
        rounds: Int,
        difficulty: Int,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): IntArray? {
        if (challengeId.length != 36 || challenge.isBlank()) return null
        if (rounds <= 0 || rounds > 32) return null
        if (difficulty <= 0 || difficulty > MAX_DIFFICULTY) return null

        val program = decodeProgram(programHex) ?: return null
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(1L)
        val programHash = hex(sha256(program))
        val counters = IntArray(rounds)
        val registers = IntArray(REGISTERS)
        val state = ByteArray(STATE_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        var previous = ""

        for (round in 0 until rounds) {
            val prefix = "v3:$challengeId:$challenge:$programHash:$round:$previous:"
                .toByteArray(Charsets.US_ASCII)
            val seed = sha256(prefix)
            val memory = memory(seed)

            var found = false
            var counter = 0
            while (counter <= MAX_COUNTER_V3) {
                if ((counter and 0xFF) == 0 && System.currentTimeMillis() > deadline) return null
                execute(program, seed, memory, counter, registers, state)

                digest.reset()
                digest.update(prefix)
                digest.update(counter.toString().toByteArray(Charsets.US_ASCII))
                digest.update(COLON)
                digest.update(state)
                val hash = digest.digest()

                if (leadingZeroBits(hash) >= difficulty) {
                    counters[round] = counter
                    previous = hex(hash)
                    found = true
                    break
                }
                counter++
            }
            if (!found) return null
        }
        return counters
    }

    /** Decodes the hex program, rejecting anything the worker would refuse. */
    private fun decodeProgram(value: String): ByteArray? {
        if (value.length != PROGRAM_HEX_LENGTH) return null
        val bytes = ByteArray(PROGRAM_BYTES)
        for (index in bytes.indices) {
            val high = value[index * 2].digitToIntOrNull(16) ?: return null
            val low = value[index * 2 + 1].digitToIntOrNull(16) ?: return null
            bytes[index] = ((high shl 4) or low).toByte()
        }
        val seen = IntArray(REGISTERS)
        for (index in 0 until REGISTERS) {
            val register = bytes[index].toInt() and 0xFF
            if (register >= REGISTERS || seen[register] == 1) return null
            seen[register] = 1
        }
        return bytes
    }

    /** Expands a round seed into the 4096-word scratch memory the program runs over. */
    private fun memory(seed: ByteArray): IntArray {
        val base = IntArray(REGISTERS) { readUInt32Le(seed, it * 4) }
        val memory = IntArray(MEMORY_WORDS)
        var rolling = base[0]
        for (index in memory.indices) {
            rolling = (rolling xor base[index and 7] xor index) * -2048144789 + -1640531527
            memory[index] = Integer.rotateLeft(rolling, 13) xor if (index == 0) base[7] else memory[index - 1]
        }
        return memory
    }

    /**
     * Runs the 64-instruction program once and writes the 8 registers plus the
     * accumulator into [state] (both little-endian, 36 bytes total), matching the
     * worker's `DataView.setUint32(..., true)`.
     */
    private fun execute(
        program: ByteArray,
        seed: ByteArray,
        memory: IntArray,
        counter: Int,
        registers: IntArray,
        state: ByteArray,
    ) {
        readRegisters(seed, registers)
        var accumulator = counter
        for (index in 0 until REGISTERS) {
            registers[index] = registers[index] xor ((counter + index + 1) * -1640531535)
        }

        var offset = REGISTERS
        while (offset < PROGRAM_BYTES) {
            val op = program[program[offset].toInt() and 7].toInt() and 7
            val destination = program[offset + 1].toInt() and 7
            val right = program[offset + 2].toInt() and 7
            val rotate = (program[offset + 3].toInt() and 0xFF) % 31 + 1
            val constant = readUInt32Le(program, offset + 4)
            val leftValue = registers[destination]
            val rightValue = registers[right]
            val word = memory[(leftValue xor rightValue xor constant xor accumulator) and (MEMORY_WORDS - 1)]

            val result = when (op) {
                0 -> leftValue + rightValue + constant xor word
                1 -> Integer.rotateLeft(leftValue xor rightValue xor word, rotate) + constant
                2 -> (leftValue xor constant) * (rightValue or 1) + word
                3 -> (leftValue xor word) + Integer.rotateLeft(rightValue + constant, rotate)
                4 -> (word xor rightValue) * (constant or 1) xor leftValue
                5 -> Integer.rotateLeft(leftValue + word, rotate) xor rightValue xor constant
                6 -> leftValue and rightValue xor (leftValue.inv() and word) xor constant
                else -> Integer.rotateLeft(word xor constant, rotate) + (leftValue xor rightValue)
            }

            registers[destination] = result
            accumulator = (accumulator xor result) * -2048144789 + offset
            offset += INSTRUCTION_BYTES
        }

        for (index in 0 until REGISTERS) writeUInt32Le(state, index * 4, registers[index])
        writeUInt32Le(state, REGISTERS * 4, accumulator)
    }

    /** Reads the eight little-endian seed words that seed the registers. */
    private fun readRegisters(seed: ByteArray, registers: IntArray) {
        for (index in registers.indices) registers[index] = readUInt32Le(seed, index * 4)
    }

    private fun readUInt32Le(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeUInt32Le(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
        bytes[offset + 2] = (value ushr 16).toByte()
        bytes[offset + 3] = (value ushr 24).toByte()
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            out[index * 2] = HEX_DIGITS[value ushr 4]
            out[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
        }
        return String(out)
    }

    /** Counts leading zero bits, stopping at the first set bit. */
    private fun leadingZeroBits(hash: ByteArray): Int {
        var bits = 0
        for (byte in hash) {
            val value = byte.toInt() and 0xFF
            if (value == 0) {
                bits += 8
                continue
            }
            var mask = 0x80
            while (mask != 0 && value and mask == 0) {
                bits++
                mask = mask shr 1
            }
            break
        }
        return bits
    }
}
