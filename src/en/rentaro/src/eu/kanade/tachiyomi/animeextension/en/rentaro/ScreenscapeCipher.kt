package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Request signing and v3 reply decryption for the Screenscape (Sun) backend.
 *
 * Read from the player bundle on 29 November 2026:
 *
 *  1. The client generates an ephemeral ECDH P-256 keypair and POSTs to `/api/<token route>`
 *     with the raw 65-byte uncompressed public key (base64url, unpadded) in
 *     `x-screenscape-bootstrap`. The reply `{pk, d, iv, v: 3}` decrypts under
 *     `HKDF-SHA256(ECDH(priv, pk), "screenscape-ecdh-v3-salt", "screenscape-ecdh-v3")`
 *     with AES-256-GCM to `{responseKey, apiToken}`.
 *  2. Each server call is `/api/<route id>/<server id>?q=<tmdb id>` (plus `&type=movie|tv`
 *     for the six typed servers), every id a `base64url(payload).hmac24(payload, responseKey)`
 *     pair sent with `x-api-token`.
 *  3. Each server reply is `{d, iv, ts, v: 3}` whose AES-256-GCM key is derived from
 *     `HKDF-SHA256(responseKey, "screenscape-resp-v3", "$context|$ts")` and opens to
 *     `{ts, body}`.
 */
internal object ScreenscapeCipher {

    private const val EC_CURVE = "secp256r1"
    private const val HANDSHAKE_SALT = "screenscape-ecdh-v3-salt"
    private const val HANDSHAKE_INFO = "screenscape-ecdh-v3"
    private const val RESPONSE_SALT = "screenscape-resp-v3"
    private const val MAX_ENVELOPE_AGE_MS = 300_000L
    private const val GCM_TAG_BITS = 128

    /** Signature length the site truncates its request ids to. */
    private const val ID_SIGNATURE_LENGTH = 24

    private val random = SecureRandom()

    /** Ephemeral ECDH P-256 keypair for one bootstrap handshake. */
    class HandshakeKeyPair(
        val publicKeyB64: String,
        val privateKey: PrivateKey,
    )

    /** Generates an ephemeral ECDH P-256 keypair with raw uncompressed base64url public key. */
    fun generateHandshakeKeyPair(): HandshakeKeyPair {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec(EC_CURVE), random)
        }.generateKeyPair()
        val rawPublic = encodeUncompressedPoint((pair.public as ECPublicKey).w)
        return HandshakeKeyPair(
            publicKeyB64 = base64Url(rawPublic),
            privateKey = pair.private,
        )
    }

    /** A random lowercase hex string of [bytes] bytes, as the site's nonces are. */
    fun randomHex(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).toHex()

    /** Path code for the bootstrap POST, signed with the client's base64url public key. */
    fun tokenRouteCode(publicKeyB64: String): String = signedId("token.${now36()}.${randomHex(9)}", publicKeyB64)

    /** First path segment of a server call. */
    fun routeId(responseKey: String): String = signedId(
        JsonObject(
            mapOf(
                "k" to JsonPrimitive("route"),
                "v" to JsonPrimitive("server"),
                "t" to JsonPrimitive(System.currentTimeMillis()),
                "n" to JsonPrimitive(randomHex(9)),
            ),
        ).toString(),
        responseKey,
    )

    /** Second path segment of a server call, naming the upstream server. */
    fun serverId(server: String, responseKey: String): String = signedId("$server.${now36()}.${randomHex(9)}", responseKey)

    /** The `q` parameter of a server call, carrying the title being asked for. */
    fun tmdbId(tmdbId: String, season: Int?, episode: Int?, responseKey: String): String = signedId(
        JsonObject(
            mapOf(
                "k" to JsonPrimitive("tmdb"),
                "t" to JsonPrimitive(System.currentTimeMillis()),
                "n" to JsonPrimitive(randomHex(9)),
                "tmdbId" to JsonPrimitive(tmdbId),
                "season" to JsonPrimitive(season),
                "episode" to JsonPrimitive(episode),
            ),
        ).toString(),
        responseKey,
    )

    /**
     * The canonical request the envelope key is bound to: `METHOD:/path?sorted-query`.
     *
     * Query pairs are sorted by name then value, as the site's URLSearchParams sort does.
     * Every value this backend sends is base64url or a plain word, so no escaping is needed.
     */
    fun cipherContext(method: String, path: String, query: List<Pair<String, String>>): String {
        val sorted = query.sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
        return "${method.uppercase()}:$path?" + sorted.joinToString("&") { (name, value) -> "$name=$value" }
    }

    /**
     * Decrypts a v3 bootstrap handshake reply `{pk, d, iv, v: 3}` to its JSON plaintext
     * (`{responseKey, apiToken}`), or returns null on any mismatch.
     */
    fun openHandshake(
        privateKey: PrivateKey,
        serverPublicKey: String,
        d: String,
        iv: String,
        v: Int,
    ): String? {
        if (v != 3 || serverPublicKey.isBlank() || d.isBlank() || iv.isBlank()) return null
        return runCatching {
            val peerKey = importUncompressedPublicKey(serverPublicKey) ?: return null
            val sharedSecret = deriveEcdhSharedSecret(privateKey, peerKey)
            val aesKey = hkdfSha256(
                ikm = sharedSecret,
                salt = HANDSHAKE_SALT.toByteArray(Charsets.UTF_8),
                info = HANDSHAKE_INFO.toByteArray(Charsets.UTF_8),
            )
            aesGcmDecrypt(aesKey, base64UrlDecode(iv) ?: return null, base64UrlDecode(d) ?: return null)
        }.getOrNull()
    }

    /**
     * Decrypts a v3 API response envelope `{d, iv, ts, v: 3}` to its JSON plaintext
     * (`{ts, body}`), or returns null if expired or tampered.
     */
    fun openResponse(
        d: String,
        iv: String,
        ts: Long,
        v: Int,
        responseKey: String,
        context: String,
    ): String? {
        if (v != 3 || d.isBlank() || iv.isBlank() || responseKey.isBlank()) return null
        if (abs(System.currentTimeMillis() - ts) > MAX_ENVELOPE_AGE_MS) return null
        return runCatching {
            val aesKey = hkdfSha256(
                ikm = responseKey.toByteArray(Charsets.UTF_8),
                salt = RESPONSE_SALT.toByteArray(Charsets.UTF_8),
                info = "$context|$ts".toByteArray(Charsets.UTF_8),
            )
            aesGcmDecrypt(aesKey, base64UrlDecode(iv) ?: return null, base64UrlDecode(d) ?: return null)
        }.getOrNull()
    }

    /**
     * CryptoJS `AES.decrypt(ciphertext, passphrase)`: OpenSSL "Salted__" framing, key and IV
     * from EVP_BytesToKey with MD5, AES-256-CBC with PKCS#7 padding. [ZxcCipher] opens its links with it too.
     */
    fun cryptoJsDecrypt(encoded: String, passphrase: String): String? {
        val raw = Base64.decode(encoded, Base64.DEFAULT)
        if (raw.size < 16 || String(raw, 0, 8, Charsets.US_ASCII) != "Salted__") return null
        val salt = raw.copyOfRange(8, 16)
        val derived = cryptoJsKey(passphrase, salt)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(derived.copyOfRange(0, 32), "AES"),
                IvParameterSpec(derived.copyOfRange(32, 48)),
            )
        }
        return String(cipher.doFinal(raw, 16, raw.size - 16), Charsets.UTF_8)
    }

    /** CryptoJS `AES.encrypt(plaintext, passphrase)`, as used by ZxcStream's token request. */
    fun cryptoJsEncrypt(plaintext: String, passphrase: String): String {
        val salt = ByteArray(8).also(random::nextBytes)
        val derived = cryptoJsKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(derived.copyOfRange(0, 32), "AES"),
                IvParameterSpec(derived.copyOfRange(32, 48)),
            )
        }
        val framed = "Salted__".toByteArray(Charsets.US_ASCII) + salt + cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(framed, Base64.NO_WRAP)
    }

    private fun cryptoJsKey(passphrase: String, salt: ByteArray): ByteArray {
        val password = passphrase.toByteArray(Charsets.UTF_8)

        var derived = ByteArray(0)
        var block = ByteArray(0)
        val md5 = MessageDigest.getInstance("MD5")
        while (derived.size < 48) {
            md5.reset()
            md5.update(block)
            md5.update(password)
            md5.update(salt)
            block = md5.digest()
            derived += block
        }

        return derived
    }

    private fun importUncompressedPublicKey(rawB64Url: String): ECPublicKey? {
        val raw = base64UrlDecode(rawB64Url) ?: return null
        if (raw.size != 65 || raw[0] != 0x04.toByte()) return null
        val params = AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec(EC_CURVE))
            getParameterSpec(ECParameterSpec::class.java)
        }
        val point = ECPoint(
            BigInteger(1, raw.copyOfRange(1, 33)),
            BigInteger(1, raw.copyOfRange(33, 65)),
        )
        return KeyFactory.getInstance("EC")
            .generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
    }

    private fun deriveEcdhSharedSecret(privateKey: PrivateKey, peerPublicKey: ECPublicKey): ByteArray {
        val raw = KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(peerPublicKey, true)
            generateSecret()
        }
        return normalize32Bytes(raw)
    }

    /** RFC 5869 HKDF-SHA256 for a single 32-byte (256-bit) output block. */
    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(salt, ikm)
        return hmacSha256(prk, info + byteArrayOf(1))
    }

    private fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, ciphertext: ByteArray): String {
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            doFinal(ciphertext)
        }
        return String(plain, Charsets.UTF_8)
    }

    private fun encodeUncompressedPoint(point: ECPoint): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        writeCoordinate(point.affineX, out, 1)
        writeCoordinate(point.affineY, out, 33)
        return out
    }

    private fun writeCoordinate(value: BigInteger, out: ByteArray, offset: Int) {
        val bytes = value.toByteArray()
        val from = maxOf(0, bytes.size - 32)
        val length = bytes.size - from
        bytes.copyInto(out, offset + 32 - length, from, bytes.size)
    }

    private fun normalize32Bytes(bytes: ByteArray): ByteArray {
        if (bytes.size == 32) return bytes
        val out = ByteArray(32)
        val from = maxOf(0, bytes.size - 32)
        val length = bytes.size - from
        bytes.copyInto(out, 32 - length, from, bytes.size)
        return out
    }

    private fun signedId(payload: String, key: String): String = base64Url(payload) + "." + hmacHex(payload, key).take(ID_SIGNATURE_LENGTH)

    private fun now36(): String = System.currentTimeMillis().toString(36)

    private fun base64Url(value: String): String = base64Url(value.toByteArray(Charsets.UTF_8))

    private fun base64Url(bytes: ByteArray): String = bytes.toByteString().base64Url().trimEnd('=')

    private fun base64UrlDecode(value: String): ByteArray? {
        val standard = value.replace('-', '+').replace('_', '/')
        val padded = standard + "=".repeat((4 - standard.length % 4) % 4)
        return padded.decodeBase64()?.toByteArray()
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    private fun hmacHex(message: String, key: String): String = hmacSha256(
        key.toByteArray(Charsets.UTF_8),
        message.toByteArray(Charsets.UTF_8),
    ).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
