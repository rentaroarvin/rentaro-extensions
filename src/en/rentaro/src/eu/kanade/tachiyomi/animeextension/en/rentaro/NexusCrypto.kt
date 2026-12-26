package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.util.Base64
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.bodyString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Payload codec for the Nexus (`web.nxsha.app`) backend.
 *
 * Nexus seals both `?q=` requests and `_hash` responses as:
 *
 *     "<version>." ++ base64url_nopad( nonce(24) ++ ciphertext ++ tag(16) )
 *
 * using XChaCha20-Poly1305-IETF (RFC 8439 + draft-irtf-cfrg-xchacha) with the
 * route-token AAD (`"nxsha-route-token:v8"`). Current builds serve the cipher
 * as a standalone `.wasm` module loaded from a lazy Turbopack JS chunk.
 *
 * Uses a pure-Kotlin XChaCha20-Poly1305 fast path by default (Android minSdk 21,
 * zero startup overhead, no extra dependencies). If decoding fails after an
 * upstream rotation, [refresh] dynamically discovers the live loader chunk,
 * downloads the `.wasm` module (capped at [MAX_WASM_BYTES]), binds its CSPRNG
 * import and string wrapper exports without hardcoding minified names, and
 * executes it inside the sandboxed [NexusWasm] interpreter. Also retains a
 * fallback parser for legacy inline-WASM libsodium chunks (`v7`-style).
 */
internal object NexusCrypto {

    internal sealed class KeyConfig {
        abstract fun sameAs(other: KeyConfig): Boolean
    }

    internal class StaticConfig(
        val version: String,
        val aad: ByteArray,
        val key: ByteArray,
    ) : KeyConfig() {
        override fun sameAs(other: KeyConfig): Boolean = other is StaticConfig &&
            version == other.version &&
            aad.contentEquals(other.aad) &&
            key.contentEquals(other.key)
    }

    internal class WasmConfig(
        val wasmPath: String,
        val sha256: String,
        val codec: LiveWasmCodec,
    ) : KeyConfig() {
        override fun sameAs(other: KeyConfig): Boolean = other is WasmConfig && sha256 == other.sha256
    }

    internal class LiveWasmCodec(
        private val wasm: NexusWasm,
        private val allocFn: String,
        private val encodeFn: String,
        private val decodeFn: String,
        private val outLenFn: String,
        private val freeFn: String,
    ) {
        fun encode(json: String): String = try {
            invokeString(encodeFn, json).orEmpty()
        } catch (_: NexusWasm.WasmTrap) {
            ""
        }

        fun decode(payload: String): String? = if (payload.isEmpty()) {
            null
        } else {
            try {
                invokeString(decodeFn, payload)
            } catch (_: NexusWasm.WasmTrap) {
                null
            }
        }

        private fun invokeString(fnName: String, input: String): String? = wasm.withLock {
            val inBytes = input.toByteArray(Charsets.UTF_8)
            val inPtr = call(allocFn, inBytes.size)
            if (inPtr == 0 && inBytes.isNotEmpty()) return@withLock null
            var outPtr = 0
            var outLen = 0
            try {
                writeBytes(inPtr, inBytes)
                outPtr = call(fnName, inPtr, inBytes.size)
                outLen = call(outLenFn)
                if (outPtr == 0 || outLen <= 0) return@withLock null
                String(readBytes(outPtr, outLen), Charsets.UTF_8)
            } finally {
                call(freeFn, inPtr, inBytes.size)
                if (outPtr != 0 && outLen >= 0) call(freeFn, outPtr, outLen)
            }
        }
    }

    private class WasmGlue(
        val wasmPath: String,
        val csprngModule: String,
        val csprngName: String,
        val allocFn: String,
        val encodeFn: String,
        val decodeFn: String,
        val outLenFn: String,
        val freeFn: String,
    )

    // Updated from live web.nxsha.app chunk /_next/static/chunks/19h8ebopls6am.js + /24cf4298479ae452.wasm (26 Dec 2026).
    // Earlier versions used CryptoJS AES-256-CBC and then inline libsodium WASM (v7);
    // the backend now uses standalone WASM v8 XChaCha20-Poly1305-IETF while still
    // answering HTTP 200 to stale/missing ?q= tokens.
    private const val DEFAULT_VERSION = "v8"
    private const val DEFAULT_AAD = "nxsha-route-token:v8"
    private const val DEFAULT_KEY_HEX = "0eae2fd1e73b7e4dc549af030d3839b62c31dab1a9fa77e3f94e119a64659ef2"

    private const val KEY_SIZE = 32
    private const val NONCE_SIZE = 24
    private const val TAG_SIZE = 16
    private const val BLOCK_SIZE = 64
    private const val REFRESH_COOLDOWN_MS = 60_000L
    private const val MAX_CHUNKS_TO_SCAN = 20
    private const val MAX_WASM_BYTES = 512 * 1024
    private const val PROBE_JSON = """{"tmdbId":1,"type":"movie","season":"1","episode":"1"}"""

    private val TWO = BigInteger.valueOf(2)
    private val POLY_P = TWO.pow(130).subtract(BigInteger.valueOf(5))
    private val POLY_TWO_128 = TWO.pow(128)
    private val POLY_R_CLAMP = BigInteger(1, hexToBytes("0ffffffc0ffffffc0ffffffc0fffffff"))

    private val SIGMA = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)

    private val CHUNK_PATH_REGEX = Regex("""/_next/static/chunks/[A-Za-z0-9_.-]+\.js""")
    private val LAZY_CHUNK_REF_REGEX = Regex("""static/chunks/([A-Za-z0-9_.-]+\.js)""")

    // Dynamic standalone WASM loader patterns (avoids hardcoding minified names).
    private const val WASM_MARKER = "WebAssembly.instantiate"
    private val WASM_FETCH_REGEX = Regex("""fetch\(\s*["']([^"']+\.wasm(?:\?[^"']*)?)["']""")
    private val WASM_PATH_FALLBACK_REGEX = Regex("""["'](/[A-Za-z0-9_./-]+\.wasm(?:\?[^"']*)?)["']""")
    private val WASM_IMPORT_REGEX = Regex(
        """WebAssembly\.instantiate\s*\([^,]+,\s*\{\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*:\s*\{""" +
            """\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*(?:\(|:\s*(?:function|\())""",
    )
    private val WASM_EXPORTS_REGEX = Regex("""\b([A-Za-z_$][A-Za-z0-9_$]*)\s*=\s*[A-Za-z_$][A-Za-z0-9_$]*\.exports\b""")
    private val FINALLY_BLOCK_REGEX = Regex("""finally\s*\{([^}]+)\}""")

    // Legacy v7 inline-WASM libsodium chunk patterns.
    private val VERSION_CHARS_REGEX = Regex("""=String\.fromCharCode\(([0-9,\s]+)\)""")
    private val AAD_CHARS_REGEX = Regex("""from_string\(String\.fromCharCode\(([0-9,\s]+)\)\)""")
    private val WASM_B64_REGEX = Regex("""atob\("([A-Za-z0-9+/=]{80,512})"\)""")
    private const val LEGACY_CODEC_MARKER = "crypto_aead_xchacha20poly1305_ietf_decrypt"
    private val VERSION_REGEX = Regex("""v\d+""")

    private val secureRandom by lazy { SecureRandom() }
    private val refreshLock = Mutex()

    private val defaultConfig: KeyConfig = StaticConfig(
        version = DEFAULT_VERSION,
        aad = DEFAULT_AAD.toByteArray(Charsets.UTF_8),
        key = hexToBytes(DEFAULT_KEY_HEX),
    )

    @Volatile
    private var activeConfig: KeyConfig = defaultConfig

    @Volatile
    private var lastRefreshAttemptMs: Long = 0L

    fun currentConfig(): KeyConfig = activeConfig

    /** Encrypts [json] into the `<version>.<base64url>` form expected by `?q=`. */
    fun encode(json: String, config: KeyConfig = activeConfig): String = when (config) {
        is WasmConfig -> config.codec.encode(json)
        is StaticConfig -> encodeStatic(json, config)
    }

    /** Decrypts a `<version>.<base64url>` `_hash` string back to JSON, or null if unreadable. */
    fun decode(payload: String, config: KeyConfig = activeConfig): String? = when (config) {
        is WasmConfig -> config.codec.decode(payload)
        is StaticConfig -> decodeStatic(payload, config)
    }

    private fun encodeStatic(json: String, config: StaticConfig): String {
        val plaintext = json.toByteArray(Charsets.UTF_8)
        val nonce = ByteArray(NONCE_SIZE).also(secureRandom::nextBytes)
        val subkey = hChaCha20(config.key, nonce, 0)
        val subnonce = subNonce(nonce)

        val polyKey = chacha20Block(subkey, 0, subnonce).copyOfRange(0, 32)
        val ciphertext = chacha20Xor(subkey, subnonce, plaintext)
        val tag = poly1305Aead(config.aad, ciphertext, polyKey)

        val out = ByteArray(NONCE_SIZE + ciphertext.size + TAG_SIZE)
        nonce.copyInto(out, 0)
        ciphertext.copyInto(out, NONCE_SIZE)
        tag.copyInto(out, NONCE_SIZE + ciphertext.size)

        val encoded = Base64.encodeToString(out, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        return "${config.version}.$encoded"
    }

    private fun decodeStatic(payload: String, config: StaticConfig): String? = runCatching {
        val parts = payload.split('.')
        if (parts.size != 2 || parts[0] != config.version || parts[1].isEmpty()) return@runCatching null

        val raw = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        if (raw.size < NONCE_SIZE + TAG_SIZE + 1) return@runCatching null

        val nonce = raw.copyOfRange(0, NONCE_SIZE)
        val cipherLen = raw.size - NONCE_SIZE - TAG_SIZE
        val ciphertext = raw.copyOfRange(NONCE_SIZE, NONCE_SIZE + cipherLen)
        val tag = raw.copyOfRange(NONCE_SIZE + cipherLen, raw.size)

        val subkey = hChaCha20(config.key, nonce, 0)
        val subnonce = subNonce(nonce)
        val polyKey = chacha20Block(subkey, 0, subnonce).copyOfRange(0, 32)
        val expectedTag = poly1305Aead(config.aad, ciphertext, polyKey)
        if (!MessageDigest.isEqual(expectedTag, tag)) return@runCatching null

        val plaintext = chacha20Xor(subkey, subnonce, ciphertext)
        String(plaintext, Charsets.UTF_8)
    }.getOrNull()

    /**
     * Attempts to refresh the active Nexus route-token config from the live player JS chunks.
     *
     * Returns `true` only if [activeConfig] is now different from [failedConfig] (either refreshed
     * by this call or by a sibling coroutine while waiting on [refreshLock]). Rate-limited by
     * [REFRESH_COOLDOWN_MS] so repeated failures never loop or hammer the origin.
     */
    suspend fun refresh(
        client: OkHttpClient,
        origin: String,
        headers: Headers,
        tmdbId: Int,
        isMovie: Boolean,
        failedConfig: KeyConfig,
    ): Boolean = refreshLock.withLock {
        if (activeConfig !== failedConfig) return@withLock true

        val now = System.currentTimeMillis()
        if (lastRefreshAttemptMs > 0L && now - lastRefreshAttemptMs < REFRESH_COOLDOWN_MS) {
            return@withLock false
        }
        lastRefreshAttemptMs = now

        val extracted = try {
            fetchLiveConfig(client, origin, headers, tmdbId, isMovie)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProviderVerificationRequired) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return@withLock false

        if (extracted.sameAs(failedConfig)) return@withLock false
        activeConfig = extracted
        true
    }

    private suspend fun fetchLiveConfig(
        client: OkHttpClient,
        origin: String,
        headers: Headers,
        tmdbId: Int,
        isMovie: Boolean,
    ): KeyConfig? {
        val base = origin.trimEnd('/')
        val embedPath = if (isMovie) "embed/movie/$tmdbId" else "embed/tv/$tmdbId/1/1"
        val html = client.newCall(GET("$base/$embedPath", headers)).awaitSuccess().bodyString()

        val initialChunks = CHUNK_PATH_REGEX.findAll(html).map { it.value }.distinct().toList()
        val seen = LinkedHashSet<String>(initialChunks)
        val queue = ArrayDeque(initialChunks)
        var scanned = 0

        while (queue.isNotEmpty() && scanned < MAX_CHUNKS_TO_SCAN) {
            val chunkPath = queue.removeFirst()
            scanned++
            val js = try {
                client.newCall(GET("$base$chunkPath", headers)).awaitSuccess().bodyString()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderVerificationRequired) {
                throw e
            } catch (_: Exception) {
                continue
            }

            if (WASM_MARKER in js) {
                val glue = parseWasmGlue(js)
                if (glue != null) {
                    val wasmUrl = resolveSameOriginWasmUrl(base, glue.wasmPath)
                    if (wasmUrl != null) {
                        val wasmBytes = try {
                            fetchWasmBytes(client, wasmUrl, headers)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: ProviderVerificationRequired) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (wasmBytes != null) {
                            buildWasmConfig(glue, wasmBytes)?.let { return it }
                        }
                    }
                }
            }

            if (LEGACY_CODEC_MARKER in js) {
                parseLegacyConfigFromChunk(js)?.let { return it }
            }

            for (ref in LAZY_CHUNK_REF_REGEX.findAll(js)) {
                val next = "/_next/static/chunks/${ref.groupValues[1]}"
                if (seen.add(next) && seen.size <= MAX_CHUNKS_TO_SCAN) {
                    queue.addLast(next)
                }
            }
        }
        return null
    }

    private fun parseWasmGlue(js: String): WasmGlue? {
        var searchFrom = 0
        while (searchFrom < js.length) {
            val markerIdx = js.indexOf(WASM_MARKER, searchFrom)
            if (markerIdx < 0) return null
            searchFrom = markerIdx + WASM_MARKER.length

            val winStart = (markerIdx - 1000).coerceAtLeast(0)
            val winEnd = (markerIdx + 1800).coerceAtMost(js.length)
            val window = js.substring(winStart, winEnd)
            val afterInstantiate = js.substring(markerIdx, winEnd)
            if ("getRandomValues" !in afterInstantiate) continue

            val wasmPath = WASM_FETCH_REGEX.find(window)?.groupValues?.get(1)
                ?: WASM_PATH_FALLBACK_REGEX.find(window)?.groupValues?.get(1)
                ?: continue
            val impMatch = WASM_IMPORT_REGEX.find(afterInstantiate) ?: continue
            val csprngModule = impMatch.groupValues[1]
            val csprngName = impMatch.groupValues[2]

            val exportsVar = WASM_EXPORTS_REGEX.find(afterInstantiate)?.groupValues?.get(1) ?: continue
            val exp = Regex.escape(exportsVar)
            val ident = """[A-Za-z_$][A-Za-z0-9_$]*"""

            val allocFn = Regex("""=\s*$exp\.($ident)\(\s*$ident\.length\s*\)""")
                .find(afterInstantiate)?.groupValues?.get(1) ?: continue
            val outLenFn = Regex("""=\s*$exp\.($ident)\(\s*\)""")
                .find(afterInstantiate)?.groupValues?.get(1) ?: continue
            val finallyBody = FINALLY_BLOCK_REGEX.find(afterInstantiate)?.groupValues?.get(1) ?: continue
            val freeCalls = Regex("""$exp\.($ident)\(""").findAll(finallyBody)
                .map { it.groupValues[1] }
                .distinct()
                .toList()
            val freeFn = freeCalls.singleOrNull() ?: continue

            val wrapFn = Regex("""function\s+($ident)\s*\([^)]*\)\s*\{[^}]*$exp\.${Regex.escape(allocFn)}\(""")
                .find(afterInstantiate)?.groupValues?.get(1)
                ?: Regex("""(?:const|let|var)\s+($ident)\s*=\s*\([^)]*\)\s*=>\s*\{[^}]*$exp\.${Regex.escape(allocFn)}\(""")
                    .find(afterInstantiate)?.groupValues?.get(1)
                ?: continue
            val wrap = Regex.escape(wrapFn)

            val decodeFn = Regex("""\b$wrap\s*\(\s*$exp\.($ident)\s*,[^)]{1,40}\)[\s\S]{0,120}JSON\.parse""")
                .find(afterInstantiate)?.groupValues?.get(1) ?: continue
            val encodeFn = Regex("""\b$wrap\s*\(\s*$exp\.($ident)\s*,\s*JSON\.stringify\(""")
                .find(afterInstantiate)?.groupValues?.get(1) ?: continue

            if (setOf(allocFn, outLenFn, freeFn, decodeFn, encodeFn).size != 5) continue

            return WasmGlue(
                wasmPath = wasmPath,
                csprngModule = csprngModule,
                csprngName = csprngName,
                allocFn = allocFn,
                encodeFn = encodeFn,
                decodeFn = decodeFn,
                outLenFn = outLenFn,
                freeFn = freeFn,
            )
        }
        return null
    }

    private fun resolveSameOriginWasmUrl(base: String, rawPath: String): String? = runCatching {
        val baseUri = URI(base)
        val resolved = baseUri.resolve(rawPath)
        val scheme = resolved.scheme?.lowercase() ?: return@runCatching null
        if (scheme != "https" && scheme != "http") return@runCatching null
        if (!scheme.equals(baseUri.scheme, ignoreCase = true)) return@runCatching null
        if (!resolved.host.equals(baseUri.host, ignoreCase = true)) return@runCatching null
        if (resolved.port != baseUri.port) return@runCatching null
        resolved.toString()
    }.getOrNull()

    private suspend fun fetchWasmBytes(client: OkHttpClient, wasmUrl: String, headers: Headers): ByteArray? = client.newCall(GET(wasmUrl, headers)).awaitSuccess().use { response ->
        val body = response.body
        val declaredLen = body.contentLength()
        if (declaredLen > MAX_WASM_BYTES) return@use null
        body.byteStream().use { input ->
            val out = ByteArrayOutputStream(if (declaredLen in 1..MAX_WASM_BYTES) declaredLen.toInt() else 64 * 1024)
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > MAX_WASM_BYTES) return@use null
                out.write(buf, 0, read)
            }
            if (total < 8) null else out.toByteArray()
        }
    }

    private fun buildWasmConfig(glue: WasmGlue, wasmBytes: ByteArray): WasmConfig? {
        val wasm = try {
            NexusWasm.load(wasmBytes)
        } catch (_: NexusWasm.WasmTrap) {
            return null
        }

        if (wasm.exportType(glue.allocFn) != (1 to 1)) return null
        if (wasm.exportType(glue.outLenFn) != (0 to 1)) return null
        if (wasm.exportType(glue.freeFn) != (2 to 0)) return null
        if (wasm.exportType(glue.encodeFn) != (2 to 1)) return null
        if (wasm.exportType(glue.decodeFn) != (2 to 1)) return null

        val imports = wasm.imports()
        if (imports.isNotEmpty()) {
            if (imports.size != 1) return null
            if (imports[0] != (glue.csprngModule to glue.csprngName)) return null
            if (wasm.importType(glue.csprngModule, glue.csprngName) != (2 to 0)) return null
            wasm.setImportHandler(glue.csprngModule, glue.csprngName) { args ->
                val len = args[1]
                if (len < 0 || len > MAX_WASM_BYTES) {
                    throw NexusWasm.WasmTrap("Invalid random length: $len")
                }
                val buf = ByteArray(len)
                if (len > 0) secureRandom.nextBytes(buf)
                wasm.writeBytes(args[0], buf)
                null
            }
        }

        val codec = LiveWasmCodec(
            wasm = wasm,
            allocFn = glue.allocFn,
            encodeFn = glue.encodeFn,
            decodeFn = glue.decodeFn,
            outLenFn = glue.outLenFn,
            freeFn = glue.freeFn,
        )
        val probeEncoded = codec.encode(PROBE_JSON)
        if (probeEncoded.isEmpty() || codec.decode(probeEncoded) != PROBE_JSON) return null

        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(wasmBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return WasmConfig(wasmPath = glue.wasmPath, sha256 = sha256, codec = codec)
    }

    private fun parseLegacyConfigFromChunk(js: String): StaticConfig? {
        val markerIdx = js.indexOf(LEGACY_CODEC_MARKER)
        if (markerIdx < 0) return null
        val windowStart = (markerIdx - 1500).coerceAtLeast(0)
        val window = js.substring(windowStart, markerIdx)

        val version = VERSION_CHARS_REGEX.find(window)?.groupValues?.get(1)
            ?.let(::decodeCharCodes)
            ?.takeIf { VERSION_REGEX.matches(it) }
            ?: return null
        val aad = AAD_CHARS_REGEX.find(window)?.groupValues?.get(1)
            ?.let(::decodeCharCodes)
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val wasmB64 = WASM_B64_REGEX.find(window)?.groupValues?.get(1) ?: return null
        val wasm = runCatching { Base64.decode(wasmB64, Base64.DEFAULT) }.getOrNull() ?: return null
        val key = extractKeyFromWasm(wasm) ?: return null

        return StaticConfig(version = version, aad = aad.toByteArray(Charsets.UTF_8), key = key)
    }

    private fun decodeCharCodes(raw: String): String? {
        val bytes = raw.split(',').mapNotNull { part ->
            part.trim().toIntOrNull()?.takeIf { it in 0..127 }?.toByte()
        }
        if (bytes.isEmpty()) return null
        return String(bytes.toByteArray(), Charsets.US_ASCII)
    }

    /**
     * Parses the tiny Nexus key-reader WASM module without executing untrusted bytecode.
     *
     * Expects section 10 (code) to hold the affine XOR transform
     * `mem[i] ^ ((i * mul + add) & 0xff)` and section 11 (data) to supply 32 bytes at offset 0.
     */
    private fun extractKeyFromWasm(wasm: ByteArray): ByteArray? {
        if (wasm.size < 8 ||
            wasm[0] != 0x00.toByte() ||
            wasm[1] != 0x61.toByte() ||
            wasm[2] != 0x73.toByte() ||
            wasm[3] != 0x6d.toByte()
        ) {
            return null
        }

        var code: ByteArray? = null
        var data: ByteArray? = null
        var pos = 8
        while (pos < wasm.size) {
            val sectionId = wasm[pos++].toInt() and 0xff
            val (sectionSize, afterSize) = readUleb128(wasm, pos) ?: return null
            pos = afterSize
            if (sectionSize < 0 || pos + sectionSize > wasm.size) return null
            if (sectionId == 10) code = wasm.copyOfRange(pos, pos + sectionSize)
            if (sectionId == 11) data = wasm.copyOfRange(pos, pos + sectionSize)
            pos += sectionSize
        }

        val (mul, add) = parseAffineXorCode(code ?: return null) ?: return null
        val rawKey = parseDataSegment32(data ?: return null) ?: return null
        return ByteArray(KEY_SIZE) { i ->
            ((rawKey[i].toInt() and 0xff) xor ((i * mul + add) and 0xff)).toByte()
        }
    }

    private fun parseAffineXorCode(code: ByteArray): Pair<Int, Int>? {
        // Expect 1 function body with 0 locals.
        var p = 0
        val (fnCount, afterCount) = readUleb128(code, p) ?: return null
        if (fnCount != 1) return null
        val (_, afterBodySize) = readUleb128(code, afterCount) ?: return null
        val (localDecls, bodyStart) = readUleb128(code, afterBodySize) ?: return null
        if (localDecls != 0) return null
        p = bodyStart

        fun expect(byteVal: Int): Boolean {
            if (p >= code.size || (code[p].toInt() and 0xff) != byteVal) return false
            p++
            return true
        }

        // local.get 0; i32.load8_u align=0 offset=0; local.get 0; i32.const <mul>; i32.mul
        if (!expect(0x20) || !expect(0x00)) return null
        if (!expect(0x2d) || !expect(0x00) || !expect(0x00)) return null
        if (!expect(0x20) || !expect(0x00)) return null
        if (!expect(0x41)) return null
        val (mul, afterMul) = readSleb128(code, p) ?: return null
        p = afterMul
        if (!expect(0x6c)) return null

        // i32.const <add>; i32.add; i32.const 0xff; i32.and; i32.xor; end
        if (!expect(0x41)) return null
        val (add, afterAdd) = readSleb128(code, p) ?: return null
        p = afterAdd
        if (!expect(0x6a)) return null
        if (!expect(0x41)) return null
        val (mask, afterMask) = readSleb128(code, p) ?: return null
        p = afterMask
        if (mask != 0xff || !expect(0x71) || !expect(0x73) || !expect(0x0b) || p != code.size) return null
        return mul to add
    }

    private fun parseDataSegment32(data: ByteArray): ByteArray? {
        val (segCount, afterCount) = readUleb128(data, 0) ?: return null
        if (segCount != 1) return null
        var p = afterCount
        // Active segment for memory 0: 0x00, i32.const 0, end
        if (p + 3 >= data.size || data[p] != 0x00.toByte() || data[p + 1] != 0x41.toByte()) return null
        p += 2
        val (offset, afterOffset) = readSleb128(data, p) ?: return null
        p = afterOffset
        if (offset != 0 || p >= data.size || data[p++] != 0x0b.toByte()) return null
        val (len, afterLen) = readUleb128(data, p) ?: return null
        if (len != KEY_SIZE || afterLen + KEY_SIZE != data.size) return null
        return data.copyOfRange(afterLen, afterLen + KEY_SIZE)
    }

    private fun readUleb128(bytes: ByteArray, start: Int): Pair<Int, Int>? {
        var result = 0
        var shift = 0
        var pos = start
        while (pos < bytes.size && shift <= 28) {
            val b = bytes[pos++].toInt() and 0xff
            result = result or ((b and 0x7f) shl shift)
            if ((b and 0x80) == 0) return result to pos
            shift += 7
        }
        return null
    }

    private fun readSleb128(bytes: ByteArray, start: Int): Pair<Int, Int>? {
        var result = 0
        var shift = 0
        var pos = start
        var b = 0
        while (pos < bytes.size && shift <= 28) {
            b = bytes[pos++].toInt() and 0xff
            result = result or ((b and 0x7f) shl shift)
            shift += 7
            if ((b and 0x80) == 0) {
                if (shift < 32 && (b and 0x40) != 0) {
                    result = result or (0.inv() shl shift)
                }
                return result to pos
            }
        }
        return null
    }

    // =================== XChaCha20-Poly1305-IETF (pure Kotlin) ===================

    private fun subNonce(nonce24: ByteArray): ByteArray {
        val out = ByteArray(12)
        nonce24.copyInto(out, 4, 16, 24)
        return out
    }

    private fun hChaCha20(key: ByteArray, nonce: ByteArray, nonceOffset: Int): ByteArray {
        val s = IntArray(16)
        SIGMA.copyInto(s, 0)
        for (i in 0 until 8) s[4 + i] = readIntLe(key, i * 4)
        for (i in 0 until 4) s[12 + i] = readIntLe(nonce, nonceOffset + i * 4)
        chachaRounds(s)

        val out = ByteArray(KEY_SIZE)
        for (i in 0 until 4) writeIntLe(out, i * 4, s[i])
        for (i in 0 until 4) writeIntLe(out, 16 + i * 4, s[12 + i])
        return out
    }

    private fun chacha20Block(key: ByteArray, counter: Int, nonce12: ByteArray): ByteArray {
        val initial = IntArray(16)
        SIGMA.copyInto(initial, 0)
        for (i in 0 until 8) initial[4 + i] = readIntLe(key, i * 4)
        initial[12] = counter
        for (i in 0 until 3) initial[13 + i] = readIntLe(nonce12, i * 4)

        val working = initial.copyOf()
        chachaRounds(working)

        val out = ByteArray(BLOCK_SIZE)
        for (i in 0 until 16) writeIntLe(out, i * 4, working[i] + initial[i])
        return out
    }

    private fun chacha20Xor(key: ByteArray, nonce12: ByteArray, input: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        var counter = 1
        var offset = 0
        while (offset < input.size) {
            val block = chacha20Block(key, counter++, nonce12)
            val take = minOf(BLOCK_SIZE, input.size - offset)
            for (i in 0 until take) {
                out[offset + i] = (input[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += take
        }
        return out
    }

    private fun chachaRounds(s: IntArray) {
        repeat(10) {
            quarterRound(s, 0, 4, 8, 12)
            quarterRound(s, 1, 5, 9, 13)
            quarterRound(s, 2, 6, 10, 14)
            quarterRound(s, 3, 7, 11, 15)
            quarterRound(s, 0, 5, 10, 15)
            quarterRound(s, 1, 6, 11, 12)
            quarterRound(s, 2, 7, 8, 13)
            quarterRound(s, 3, 4, 9, 14)
        }
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]
        s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
        s[c] += s[d]
        s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
        s[a] += s[b]
        s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
        s[c] += s[d]
        s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
    }

    private fun poly1305Aead(aad: ByteArray, ciphertext: ByteArray, polyKey: ByteArray): ByteArray {
        val aadPad = (16 - (aad.size % 16)) % 16
        val cipherPad = (16 - (ciphertext.size % 16)) % 16
        val macData = ByteArray(aad.size + aadPad + ciphertext.size + cipherPad + 16)

        var pos = 0
        aad.copyInto(macData, pos)
        pos += aad.size + aadPad
        ciphertext.copyInto(macData, pos)
        pos += ciphertext.size + cipherPad
        writeLongLe(macData, pos, aad.size.toLong())
        writeLongLe(macData, pos + 8, ciphertext.size.toLong())

        val r = leToBigInt(polyKey, 0, 16).and(POLY_R_CLAMP)
        val s = leToBigInt(polyKey, 16, 16)
        var acc = BigInteger.ZERO
        var offset = 0
        while (offset < macData.size) {
            val len = minOf(16, macData.size - offset)
            val block = ByteArray(len + 1)
            macData.copyInto(block, 0, offset, offset + len)
            block[len] = 1
            acc = acc.add(leToBigInt(block, 0, block.size)).multiply(r).mod(POLY_P)
            offset += len
        }
        return bigIntToLe(acc.add(s).mod(POLY_TWO_128), TAG_SIZE)
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and 0xff) or
        ((bytes[offset + 1].toInt() and 0xff) shl 8) or
        ((bytes[offset + 2].toInt() and 0xff) shl 16) or
        ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private fun writeIntLe(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xff).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xff).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xff).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun writeLongLe(bytes: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            bytes[offset + i] = ((value ushr (8 * i)) and 0xffL).toByte()
        }
    }

    private fun leToBigInt(bytes: ByteArray, from: Int, length: Int): BigInteger {
        val be = ByteArray(length)
        for (i in 0 until length) {
            be[length - 1 - i] = bytes[from + i]
        }
        return BigInteger(1, be)
    }

    private fun bigIntToLe(value: BigInteger, length: Int): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(length)
        var src = be.size - 1
        var dst = 0
        while (src >= 0 && dst < length) {
            out[dst++] = be[src--]
        }
        return out
    }

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
