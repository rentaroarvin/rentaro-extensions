package eu.kanade.tachiyomi.animeextension.en.rentaro

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * What ZxcStream's current main player (vidstuck.cc, Flux) keeps in its bundle: the passphrases
 * for its identity envelope and returned links, plus the wire names of its request fields.
 *
 * Read from the player's chunks on 26 December 2026. The token route requires an encrypted copy
 * of the media identity and returns a `token`, `ts`, and `sessionId`. The chunk file names are
 * build hashes, so read them from the player page's HTML (`/embed/movie/<tmdb id>`).
 */
internal object ZxcCipher {

    /** Passphrase used to seal the frontend identity object sent to [TOKEN_ENDPOINT]. */
    private const val FRONTEND_PHRASE = "7f4c9e2a81d63b05c4f7a9e8126d3b50e1a8c7f23d9465ab0c6e9f1d4a7b832c"

    /** 32-byte AES-256 key used to decrypt `v3_` and CryptoJS links returned by `/backend/servers`. */
    private const val LINK_KEY = "33f073c55f6d79123165c2153a4cd578"

    /** Token minting route and its encrypted-identity JSON key, rotated alongside the field map. */
    const val TOKEN_ENDPOINT = "/backend/techies"
    const val TOKEN_IDENTITY_KEY = "terrorblade"

    // The field map the player builds every request from; the names are meaningless hex, so a
    // rotation shows up as 400s. [TICKET] is the map's `token`, the field that carries the
    // per-route value [TOKEN_ENDPOINT] hands out.
    const val ID = "a8f31c9e72d64b0125233a3b1"
    const val TIMESTAMP = "7c4e91b2d8f53603ae12218f306"
    const val TICKET = "e2a76d4c91b384d3212c523b8406"
    const val TITLE = "9f3b72d1c6e532923e4123c6583f20"
    const val YEAR = "b6d28f41a947049262b31012"
    const val SEASON = "3e8a51d3cf4e5f722393c41210"
    const val EPISODE = "f1c74b9281f5a7293b640d12"
    const val PATH = "c8a35f7e23a3c6e73429223d531012"
    const val MEDIA_TYPE = "2e44503e19d234a332337b54812c610"
    const val DATE = "a4d821e9f246c8154e7223012"
    const val LATEST_DATE = "d034341a6e9d334233512c728f410"
    const val IMDB_ID = "6d2f9153a334d1f8223e3745c1210"

    /** The player sends a normal CryptoJS/OpenSSL envelope, not a URL-safe base64 string. */
    fun encryptFrontendToken(payload: String): String = ScreenscapeCipher.cryptoJsEncrypt(payload, FRONTEND_PHRASE)

    /** A stream URL or same-origin path sealed in `link`, or null when it does not open to one. */
    fun decryptLink(link: String): String? = runCatching {
        if (link.startsWith("v3_")) {
            val raw = android.util.Base64.decode(link.removePrefix("v3_"), android.util.Base64.DEFAULT)
            if (raw.size <= 16) return@runCatching null
            val iv = raw.copyOfRange(0, 16)
            val ciphertext = raw.copyOfRange(16, raw.size)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(LINK_KEY.toByteArray(Charsets.UTF_8), "AES"),
                IvParameterSpec(iv),
            )
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } else {
            val envelope = if (link.startsWith("xArD_")) {
                String(android.util.Base64.decode(link.removePrefix("xArD_"), android.util.Base64.DEFAULT), Charsets.UTF_8)
            } else {
                link
            }
            ScreenscapeCipher.cryptoJsDecrypt(envelope, LINK_KEY)
        }
    }
        .getOrNull()
        ?.takeIf { it.startsWith("https://") || it.startsWith("http://") || it.startsWith("/") }
}
