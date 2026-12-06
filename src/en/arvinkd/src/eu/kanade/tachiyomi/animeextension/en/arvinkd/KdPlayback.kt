package eu.kanade.tachiyomi.animeextension.en.arvinkd

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val KD_MEDIA_RELAY = "https://cdn.dramadizilerim.xyz"

/** The relay the site's player falls back to for DramaBox files when the first one refuses. */
internal const val KD_MEDIA_FALLBACK_RELAY = "https://hls-proxy-i4ic7.b-cdn.net"

/**
 * ShortTV's HLS host refuses direct playback. Use the same relay path as KiligDrama's
 * browser player; its playlists also rewrite segment URLs through that relay.
 * Leave providers that already work directly unchanged.
 */
internal fun kdMediaUrl(link: String): String {
    val url = link.toHttpUrlOrNull() ?: return link
    if (url.host != "volcengine-forward.shorttv.live") return link
    val upstream = url.newBuilder().fragment(null).build().toString()
    return "$KD_MEDIA_RELAY/${upstream.replaceFirst("://", "/")}"
}

internal fun kdMediaHeaders(headers: Headers, siteUrl: String, mediaUrl: String): Headers {
    val host = mediaUrl.toHttpUrlOrNull()?.host
    if (!mediaUrl.startsWith("$KD_MEDIA_RELAY/") && host != "hls-store.b-cdn.net") return headers
    return headers.newBuilder()
        .set("Origin", siteUrl.trimEnd('/'))
        .set("Referer", "${siteUrl.trimEnd('/')}/")
        .build()
}

/**
 * A page can embed an expired signed URL even when it describes the correct episode.
 * Try its fallback chain first, then request and resolve a fresh descriptor once.
 */
internal suspend fun <T> resolveKdPlayback(
    initial: SourceDescriptorDto?,
    refresh: (suspend () -> SourceDescriptorDto?)?,
    resolve: suspend (SourceDescriptorDto) -> List<T>,
): List<T> {
    initial?.let { descriptor ->
        resolve(descriptor).takeIf { it.isNotEmpty() }?.let { return it }
    }
    val refreshed = refresh?.invoke() ?: return emptyList()
    return resolve(refreshed)
}

/**
 * Of the heights a source lists (`"720"`, `"1080"`, or written with a `p`), the sealed link for the one
 * asked for, else the highest below it, else the lowest. With no height asked for, the highest.
 */
internal fun pickQualityLink(byQuality: Map<String, String>, preferred: Int?): String? {
    val heights = byQuality.mapNotNull { (key, sealed) ->
        key.trim().removeSuffix("p").toIntOrNull()?.let { it to sealed }
    }.sortedBy { it.first }
    val picked = heights.lastOrNull { preferred == null || it.first <= preferred } ?: heights.firstOrNull()
    return picked?.second
}
