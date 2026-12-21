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
import java.math.BigInteger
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
 * route-token AAD (`"nxsha-route-token:v7"`). The 32-byte key is stored inside
 * a small WASM helper embedded in the player's lazy Turbopack JS chunk.
 *
 * Implemented in pure Kotlin so it works on all Android API levels (minSdk 21)
 * with no extra dependencies. If decoding fails (e.g. after a key or version
 * rotation), [refresh] fetches the live player chunk, extracts the current
 * version/AAD/key under a [Mutex] with cooldown, and retries once.
 */
internal object NexusCrypto {

    internal class KeyConfig(
        val version: String,
        val aad: ByteArray,
        val key: ByteArray,
    ) {
        fun sameAs(other: KeyConfig): Boolean = version == other.version &&
            aad.contentEquals(other.aad) &&
            key.contentEquals(other.key)
    }

    // Updated from live web.nxsha.app chunk 25vnk8-st5vpr.js (module 41159) on 21 Dec 2026.
    // Earlier versions used CryptoJS AES-256-CBC ("Salted__"); the backend switched to v7
    // XChaCha20-Poly1305-IETF while still answering HTTP 200 to stale/missing ?q= tokens.
    private const val DEFAULT_VERSION = "v7"
    private const val DEFAULT_AAD = "nxsha-route-token:v7"
    private const val DEFAULT_KEY_HEX = "de3babd9b742b41c5853aadb57add8e47b0d22e03b57e6f1634db2b77a402cef"

    private const val KEY_SIZE = 32
    private const val NONCE_SIZE = 24
    private const val TAG_SIZE = 16
    private const val BLOCK_SIZE = 64
    private const val REFRESH_COOLDOWN_MS = 60_000L
    private const val MAX_CHUNKS_TO_SCAN = 20

    private val TWO = BigInteger.valueOf(2)
    private val POLY_P = TWO.pow(130).subtract(BigInteger.valueOf(5))
    private val POLY_TWO_128 = TWO.pow(128)
    private val POLY_R_CLAMP = BigInteger(1, hexToBytes("0ffffffc0ffffffc0ffffffc0fffffff"))

    private val SIGMA = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)

    private val CHUNK_PATH_REGEX = Regex("""/_next/static/chunks/[A-Za-z0-9_.-]+\.js""")
    private val LAZY_CHUNK_REF_REGEX = Regex("""static/chunks/([A-Za-z0-9_.-]+\.js)""")
    private val VERSION_CHARS_REGEX = Regex("""=String\.fromCharCode\(([0-9,\s]+)\)""")
    private val AAD_CHARS_REGEX = Regex("""from_string\(String\.fromCharCode\(([0-9,\s]+)\)\)""")
    private val WASM_B64_REGEX = Regex("""atob\("([A-Za-z0-9+/=]{80,512})"\)""")
    private val CODEC_MARKER = "crypto_aead_xchacha20poly1305_ietf_decrypt"
    private val VERSION_REGEX = Regex("""v\d+""")

    private val secureRandom by lazy { SecureRandom() }
    private val refreshLock = Mutex()

    private val defaultConfig = KeyConfig(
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
    fun encode(json: String, config: KeyConfig = activeConfig): String {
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

    /** Decrypts a `<version>.<base64url>` `_hash` string back to JSON, or null if unreadable. */
    fun decode(payload: String, config: KeyConfig = activeConfig): String? = runCatching {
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

            if (CODEC_MARKER in js) {
                parseConfigFromChunk(js)?.let { return it }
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

    private fun parseConfigFromChunk(js: String): KeyConfig? {
        val markerIdx = js.indexOf(CODEC_MARKER)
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

        return KeyConfig(version = version, aad = aad.toByteArray(Charsets.UTF_8), key = key)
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
