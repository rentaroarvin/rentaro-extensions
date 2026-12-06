package eu.kanade.tachiyomi.animeextension.en.rentaro

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Vumeto (`vumeto.live` / `player.vumeto.live`), exposed in Rentaro as **Gaia**.
 *
 * The app discovers its current player host from `/api/config`, loads `/embed/{movie|tv}/...`
 * to receive a server-minted `vumeto-session` token and active provider list, and resolves
 * each direct-capable provider through `/_player/resolve` with `X-Vumeto-Session`.
 *
 * Same-origin `/media/` relays are locked to the web player and expire without a 60s browser
 * lease heartbeat, so only direct external media URLs (`directUrl`, or non-relay external `url`)
 * are emitted to the native player.
 */
internal class Vumeto(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val playlists by lazy { PlaylistUtils(client, headers) }
    private val cachedPlayerOrigin = AtomicReference<String?>(null)

    suspend fun videos(
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        if (tmdbId.isBlank()) return emptyList()
        val season = if (isMovie) null else seasonId.toIntOrNull()
        val episode = if (isMovie) null else episodeId.toIntOrNull()
        if (!isMovie && (season == null || episode == null)) return emptyList()

        val playerOrigin = resolvePlayerOrigin()
        val embedUrl = if (isMovie) {
            "$playerOrigin/embed/movie/$tmdbId"
        } else {
            "$playerOrigin/embed/tv/$tmdbId/$season/$episode"
        }

        val embedHeaders = headers.newBuilder()
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .set("Referer", "$APP_ORIGIN/")
            .build()
        val html = client.newCall(GET(embedUrl, embedHeaders, NO_CACHE)).awaitSuccess().bodyString()
        val meta = Jsoup.parse(html).selectFirst("meta[name=vumeto-session]") ?: return emptyList()
        val token = meta.attr("content").trim().takeIf { it.isNotEmpty() } ?: return emptyList()
        val advertised = meta.attr("data-providers")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

        val providers = DIRECT_PROVIDERS.filter { provider ->
            (!provider.movieOnly || isMovie) && (advertised.isEmpty() || provider.id in advertised)
        }
        if (providers.isEmpty()) return emptyList()

        val apiHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Origin", playerOrigin)
            .set("Referer", embedUrl)
            .set("X-Vumeto-Session", token)
            .build()

        return providers.parallelCatchingFlatMap { provider ->
            resolveProvider(
                playerOrigin = playerOrigin,
                provider = provider,
                tmdbId = tmdbId,
                season = season,
                episode = episode,
                isMovie = isMovie,
                apiHeaders = apiHeaders,
                subLimit = subLimit,
            )
        }.distinctBy { it.videoUrl }
    }

    private suspend fun resolvePlayerOrigin(): String {
        cachedPlayerOrigin.get()?.let { return it }
        val discovered = try {
            val body = client.newCall(GET("$APP_ORIGIN/api/config", headers, NO_CACHE))
                .awaitSuccess()
                .bodyString()
            json.decodeFromString<VumetoConfigDto>(body)
                .embedOrigin
                ?.trim()
                ?.trimEnd('/')
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        } catch (_: HttpException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }
        val origin = discovered ?: DEFAULT_PLAYER_ORIGIN
        cachedPlayerOrigin.compareAndSet(null, origin)
        return origin
    }

    private suspend fun resolveProvider(
        playerOrigin: String,
        provider: VumetoProvider,
        tmdbId: String,
        season: Int?,
        episode: Int?,
        isMovie: Boolean,
        apiHeaders: Headers,
        subLimit: Int,
    ): List<Video> {
        val url = "$playerOrigin/_player/resolve".toHttpUrl().newBuilder().apply {
            addQueryParameter("type", if (isMovie) "movie" else "tv")
            addQueryParameter("id", tmdbId)
            addQueryParameter("provider", provider.id)
            if (!isMovie && season != null && episode != null) {
                addQueryParameter("season", season.toString())
                addQueryParameter("episode", episode.toString())
            }
        }.build()

        val body = client.newCall(GET(url, apiHeaders, NO_CACHE)).awaitSuccess().bodyString()
        val response = json.decodeFromString<VumetoResolveDto>(body)

        return response.sources.flatMap { source ->
            videosForSource(provider, source, playerOrigin, subLimit)
        }
    }

    private fun videosForSource(
        provider: VumetoProvider,
        source: VumetoSourceDto,
        playerOrigin: String,
        subLimit: Int,
    ): List<Video> {
        if (source.type.equals("embed", ignoreCase = true)) return emptyList()
        val mediaUrl = pickDirectUrl(source, playerOrigin) ?: return emptyList()

        val subtitles = source.subtitles
            .filter { it.url?.startsWith("http") == true && !isRelayUrl(it.url, playerOrigin) }
            .sortedByDescending { track ->
                val tag = (track.label ?: track.lang).orEmpty()
                tag.startsWith("en", ignoreCase = true)
            }
            .take(subLimit.coerceAtLeast(0))
            .map { track ->
                Track(track.url!!, track.label?.takeIf { it.isNotBlank() } ?: track.lang ?: "Unknown")
            }

        val lower = mediaUrl.lowercase()
        val isHls = source.type?.contains("mpegurl", ignoreCase = true) == true ||
            source.type.equals("hls", ignoreCase = true) ||
            ".m3u8" in lower
        val hevc = HEVC_PATH_REGEX.containsMatchIn(lower)
        val language = source.language
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("Original", ignoreCase = true) }

        if (isHls) {
            val fallbackQuality = normaliseQuality(source.quality ?: source.label ?: "Auto")
            val expanded = runCatching {
                playlists.extractFromHls(
                    playlistUrl = mediaUrl,
                    videoNameGen = { quality ->
                        val resolved = if (quality.equals("Video", ignoreCase = true)) {
                            fallbackQuality
                        } else {
                            normaliseQuality(quality)
                        }
                        formatLabel(
                            provider = provider.label,
                            quality = resolved,
                            language = language,
                            container = "HLS",
                            hevc = hevc,
                            subCount = subtitles.size,
                        )
                    },
                    subtitleList = subtitles,
                    masterHeaders = headers,
                    videoHeaders = headers,
                )
            }.getOrDefault(emptyList())
            if (expanded.isNotEmpty()) return expanded

            return listOf(
                Video(
                    videoUrl = mediaUrl,
                    videoTitle = formatLabel(provider.label, fallbackQuality, language, "HLS", hevc, subtitles.size),
                    headers = headers,
                    subtitleTracks = subtitles,
                ),
            )
        }

        val container = if (".mkv" in lower) "MKV" else "MP4"
        val quality = normaliseQuality(source.quality ?: source.label ?: "Auto")
        return listOf(
            Video(
                videoUrl = mediaUrl,
                videoTitle = formatLabel(provider.label, quality, language, container, hevc, subtitles.size),
                headers = headers,
                subtitleTracks = subtitles,
            ),
        )
    }

    /** Prefers `directUrl`, then an external non-relay `url`; drops `/media/` player-only relays. */
    private fun pickDirectUrl(source: VumetoSourceDto, playerOrigin: String): String? {
        val candidates = listOfNotNull(
            source.directUrl?.trim()?.takeIf { it.isNotEmpty() },
            source.url?.trim()?.takeIf { it.isNotEmpty() },
        )
        return candidates.firstOrNull { candidate ->
            (candidate.startsWith("https://") || candidate.startsWith("http://")) &&
                !isRelayUrl(candidate, playerOrigin)
        }
    }

    private fun isRelayUrl(url: String, playerOrigin: String): Boolean {
        if (url.startsWith("/media/")) return true
        val parsed = url.toHttpUrlOrNull() ?: return true
        val originHost = playerOrigin.toHttpUrlOrNull()?.host
        return originHost != null && parsed.host.equals(originHost, ignoreCase = true) &&
            parsed.encodedPath.startsWith("/media/")
    }

    private fun normaliseQuality(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.equals("4k", ignoreCase = true) || trimmed == "2160p" || trimmed == "2160") return "2160p"
        FRAME_SIZE_REGEX.find(trimmed)?.let { match ->
            val width = match.groupValues[1].toIntOrNull() ?: 0
            val height = match.groupValues[2].toIntOrNull() ?: 0
            if (width > 0 && height > 0) {
                return "${StreamProbe.heightClass(width, height)}p"
            }
        }
        return trimmed.ifEmpty { "Auto" }
    }

    private fun formatLabel(
        provider: String,
        quality: String,
        language: String?,
        container: String,
        hevc: Boolean,
        subCount: Int,
    ): String {
        val audioTag = language?.let { lang ->
            val lower = lang.lowercase()
            if ("sub" in lower || "dub" in lower || "audio" in lower) lang else "$lang audio"
        }
        return listOfNotNull(
            "$SERVER_NAME/$provider",
            quality,
            audioTag,
            "HEVC".takeIf { hevc },
            container,
            "$subCount subs".takeIf { subCount > 0 },
        ).joinToString(" · ")
    }

    private class VumetoProvider(
        val id: String,
        val label: String,
        val movieOnly: Boolean = false,
    )

    companion object {
        const val SERVER_NAME = "Gaia"

        private const val APP_ORIGIN = "https://vumeto.live"
        private const val DEFAULT_PLAYER_ORIGIN = "https://player.vumeto.live"

        private val NO_CACHE = CacheControl.Builder().noCache().noStore().build()
        private val HEVC_PATH_REGEX = Regex("""/(?:h265|hevc)/""", RegexOption.IGNORE_CASE)
        private val FRAME_SIZE_REGEX = Regex("""(\d{3,5})[xX](\d{3,5})""")

        /**
         * Providers that return direct external media URLs playable outside the web player.
         * Relay-only providers (`streamm4u`, `play4u`, `vidy-miami`, `hdmoviepoint`) and HTML
         * embeds (`aniembed`) are skipped because `/media/` endpoints reject external players.
         */
        private val DIRECT_PROVIDERS = listOf(
            VumetoProvider("stream-library", "Astra"),
            VumetoProvider("cinelite-vault", "Vault", movieOnly = true),
            VumetoProvider("moviebox-0930", "Orion"),
            VumetoProvider("uwu", "Kumo"),
        )
    }
}
