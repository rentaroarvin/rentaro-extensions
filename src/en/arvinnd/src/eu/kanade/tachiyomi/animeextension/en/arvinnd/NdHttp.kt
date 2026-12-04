package eu.kanade.tachiyomi.animeextension.en.arvinnd

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The site answers the same HTML and JSON to crawler clients that it answers to a browser, and it is
 * happy to be read that way from any network. The source therefore introduces itself to the site's
 * own hosts as a crawler and keeps the ordinary browser agent for everything else, which is the
 * normal split between a site and its media and poster CDNs.
 */
internal const val ND_USER_AGENT =
    "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

/** Every address the site serves pages and JSON from, including the mirrors it lists. */
private val SITE_HOSTS = listOf(
    "narto-drama.com",
    "nartodrama.com",
    "nonton-dracin.com",
    "nonton-dracin.gratis",
    "free-short-drama.online",
    "free-streaming-short-drama.online",
    "narto.in",
)

/** True for a host of the site or one of its mirrors, false for a media, poster or other third-party host. */
internal fun isNartoHost(host: String): Boolean = SITE_HOSTS.any { host == it || host.endsWith(".$it") }

/** Introduces a site request as a crawler, and leaves every other request as it is. */
internal fun Request.withNartoUserAgent(enabled: Boolean): Request = if (enabled && isNartoHost(url.host)) {
    newBuilder().header("User-Agent", ND_USER_AGENT).build()
} else {
    this
}

/** A copy of this client that reads the site as a crawler while [enabled] answers true. */
internal fun OkHttpClient.asNartoClient(enabled: () -> Boolean): OkHttpClient = newBuilder()
    .addInterceptor(
        Interceptor { chain ->
            chain.proceed(chain.request().withNartoUserAgent(enabled()))
        },
    )
    .build()
