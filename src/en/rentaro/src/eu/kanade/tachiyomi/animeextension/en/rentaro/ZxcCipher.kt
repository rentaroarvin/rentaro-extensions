package eu.kanade.tachiyomi.animeextension.en.rentaro

/**
 * What ZxcStream's current main player (vidstuck.cc, Flux) keeps in its bundle: the passphrase its links are
 * sealed under and the wire names of its request fields.
 *
 * Read from the player's chunks on 6 December 2026. The token route requires an encrypted
 * copy of the media identity. The chunk file names are build hashes, so read them from the
 * player page's HTML (`/embed/movie/<tmdb id>`) and search for the patterns below.
 */
internal object ZxcCipher {

    /**
     * The phrase the links are sealed under: the string in `AES.decrypt(link, "<this>")` in the get-source
     * hook (`\.AES\.decrypt\([A-Za-z_$][\w$.]*,"([0-9a-f]{64})"\)`). It ships in the page for every
     * visitor. Links are CryptoJS strings, so [ScreenscapeCipher.cryptoJsDecrypt] opens them.
     */
    private const val LINK_PHRASE = "7f4c9e2a81d63b05c4f7a9e8126d3b50e1a8c7f23d9465ab0c6e9f1d4a7b832c"

    /** Token minting route and its encrypted-identity JSON key, rotated alongside the field map. */
    const val TOKEN_ENDPOINT = "/backend/zzzzz"
    const val TOKEN_IDENTITY_KEY = "pussy"

    // The field map the player builds every request from; the names are meaningless hex, so a
    // rotation shows up as 400s. [TICKET] is the map's `token`, the field that carries the
    // per-route value [TOKEN_ENDPOINT] hands out.
    const val ID = "f82a6d193c74e5b1082f"
    const val TIMESTAMP = "a93d7e521c846b20f615"
    const val TICKET = "e64b1a839d725c40f218"
    const val TITLE = "c51f8a629d304e7b1526"
    const val YEAR = "d87a2c419e635b08f174"
    const val SEASON = "b42e9d718c536a20f861"
    const val EPISODE = "7c31f5a829e604b17d62"
    const val PATH = "9d62b4e8173a5c20f961"
    const val MEDIA_TYPE = "a48e2c719d536b10f827"
    const val DATE = "6f19a3d825e74b10c642"
    const val LATEST_DATE = "c73b5e918a264d70f142"
    const val IMDB_ID = "e25a8c419d736b02f154"

    /** The player sends a normal CryptoJS/OpenSSL envelope, not a URL-safe base64 string. */
    fun encryptFrontendToken(payload: String): String = ScreenscapeCipher.cryptoJsEncrypt(payload, LINK_PHRASE)

    /** A stream URL or same-origin path sealed in `link`, or null when it does not open to one. */
    fun decryptLink(link: String): String? = runCatching {
        // The current player sometimes wraps the normal OpenSSL envelope in another base64 layer.
        val envelope = if (link.startsWith("xArD_")) {
            String(android.util.Base64.decode(link.removePrefix("xArD_"), android.util.Base64.DEFAULT), Charsets.UTF_8)
        } else {
            link
        }
        ScreenscapeCipher.cryptoJsDecrypt(envelope, LINK_PHRASE)
    }
        .getOrNull()
        ?.takeIf { it.startsWith("https://") || it.startsWith("http://") || it.startsWith("/") }
}
