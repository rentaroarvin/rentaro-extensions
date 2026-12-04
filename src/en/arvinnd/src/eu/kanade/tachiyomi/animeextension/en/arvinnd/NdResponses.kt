package eu.kanade.tachiyomi.animeextension.en.arvinnd

import okhttp3.Response
import java.io.IOException

internal class NdAccessException(message: String) : IOException(message)

/** Narto can return a network-block page with HTTP 200, including from its JSON endpoints. */
internal fun Response.readNdBody(): String = use { response ->
    val body = response.body.string()
    if (response.header("X-ND-VPN-Wall") == "1" || BLOCK_PAGE_TITLE.containsMatchIn(body)) {
        throw NdAccessException(
            "Narto Drama returned no content for this network as a VPN or proxy. " +
                "Try another VPN server or another network, then retry, or open the site once in the app's WebView",
        )
    }
    if (body.contains("Checking your browser", ignoreCase = true)) {
        throw NdAccessException("Narto Drama asked for a browser check; open it in WebView once and retry")
    }
    body
}

private val BLOCK_PAGE_TITLE = Regex(
    """<title>\s*(?:Please\s+)?turn off (?:your )?VPN\s*(?:/|or)\s*Proxy\s*</title>""",
    RegexOption.IGNORE_CASE,
)
