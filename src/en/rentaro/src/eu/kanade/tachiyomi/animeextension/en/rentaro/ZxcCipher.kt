package eu.kanade.tachiyomi.animeextension.en.rentaro

/**
 * What ZxcStream's current main player (vidstuck.cc, Flux) keeps in its bundle: the passphrase its links are
 * sealed under and the wire names of its request fields.
 *
 * Read from the player's chunks on 28 November 2026. The token route requires an encrypted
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

    // The field map (`\{id:"[0-9a-f]{20,32}",fToken:.*?latestDate:"[0-9a-f]+"\}`) the player builds
    // every request from; the names are meaningless hex, so a rotation shows up as 400s. [TICKET] is the
    // map's `token`, the field that carries the per-server value `/backend/boobs` hands out.
    const val ID = "a7f39c821d604e5b9157b"
    const val TIMESTAMP = "61d9a5274c8e3b2f8291e6"
    const val TICKET = "c492f7a183d0e36c538a716d"
    const val TITLE = "5e28c9147a0de29f3674b392a1"
    const val YEAR = "b731e6c94f87f8341c306e"
    const val SEASON = "d8427b5c82f957c3613e85b"
    const val EPISODE = "91c6ea5d1f785c92346b713d"
    const val PATH = "6b491e28392e7561a9384c"
    const val MEDIA_TYPE = "c1306d28147a35632e816b"
    const val DATE = "e1649139e5814b3027"
    const val LATEST_DATE = "e95416ad739e5814b3027"
    const val IMDB_ID = "f35a814265e871c4933a725f"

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
