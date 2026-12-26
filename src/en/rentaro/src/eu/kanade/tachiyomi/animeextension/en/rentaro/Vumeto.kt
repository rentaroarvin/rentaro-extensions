package eu.kanade.tachiyomi.animeextension.en.rentaro

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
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
    /** Only protected API calls may open the host's Cloudflare WebView; media stays native. */
    private val challengeClient: () -> OkHttpClient = { client },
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
        val html = protectedResponse(GET(embedUrl, embedHeaders, NO_CACHE)).bodyString()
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

        val challenge = AtomicReference<Throwable?>(null)
        val videos = providers.parallelCatchingFlatMap { provider ->
            try {
                withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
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
                }.orEmpty()
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                throw e
            } catch (e: ProviderVerificationRequired) {
                challenge.compareAndSet(null, e)
                throw e
            }
        }.distinctBy { it.videoUrl }
        if (videos.isEmpty()) challenge.get()?.let { throw it }
        return videos
    }

    private suspend fun resolvePlayerOrigin(): String {
        cachedPlayerOrigin.get()?.let { return it }
        val discovered = try {
            val body = protectedResponse(GET("$APP_ORIGIN/api/config", headers, NO_CACHE))
                .bodyString()
            json.decodeFromString<VumetoConfigDto>(body)
                .embedOrigin
                ?.trim()
                ?.trimEnd('/')
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        } catch (_: HttpException) {
            null
        } catch (e: IOException) {
            if (e.isCloudflareChallengeError()) throw e
            null
        } catch (_: SerializationException) {
            null
        }
        if (discovered != null) {
            cachedPlayerOrigin.compareAndSet(null, discovered)
            return discovered
        }
        return DEFAULT_PLAYER_ORIGIN
    }

    private suspend fun protectedResponse(request: Request): Response {
        val response = challengeClient().newCall(request).await()
        if (response.code == 403 || response.code == 503) {
            val body = response.peekBody(4096).string()
            if (response.header("cf-mitigated") == "challenge" ||
                body.contains("challenges.cloudflare.com", true) ||
                body.contains("Just a moment", true) ||
                body.contains("Attention Required! | Cloudflare", true)
            ) {
                response.close()
                throw ProviderVerificationRequired(
                    "$SERVER_NAME (${request.url.host}) requires browser verification. " +
                        "Its protected API is not currently accessible; choose another Rentaro server.",
                )
            }
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw HttpException(code)
        }
        return response
    }

    private fun Throwable.isCloudflareChallengeError(): Boolean {
        var current: Throwable? = this
        val seen = mutableSetOf<Throwable>()
        while (current != null && seen.add(current)) {
            if (current::class.java.simpleName == "CloudflareChallengeException") return true
            current = current.cause
        }
        return false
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

        val body = protectedResponse(GET(url, apiHeaders, NO_CACHE)).bodyString()
        val response = json.decodeFromString<VumetoResolveDto>(body)

        if (provider.id == ANIEMBED_PROVIDER_ID) {
            return resolveAniembedSources(response.sources, playerOrigin, subLimit)
        }

        return response.sources.flatMap { source ->
            videosForSource(provider, source, playerOrigin, subLimit)
        }
    }

    /**
     * Resolves Vumeto's `aniembed` anime embeds through `aniembed.se`'s SvelteKit `__data.json`
     * and `pp.animex.one/rest/api/sources`, keeping only playback-verified HLS providers.
     */
    private suspend fun resolveAniembedSources(
        sources: List<VumetoSourceDto>,
        playerOrigin: String,
        subLimit: Int,
    ): List<Video> {
        val grouped = linkedMapOf<String, MutableSet<String>>()
        for (source in sources) {
            val parsed = source.url?.trim()?.toHttpUrlOrNull() ?: continue
            val baseUrl = parsed.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
            val lang = parsed.queryParameter("lang")?.lowercase()?.takeIf { it == "sub" || it == "dub" }
            val langs = grouped.getOrPut(baseUrl) { linkedSetOf() }
            if (lang != null) langs += lang
        }
        if (grouped.isEmpty()) return emptyList()

        return grouped.entries.parallelCatchingFlatMap { (baseUrl, requestedLangs) ->
            resolveAniembedEntry(
                baseUrl = baseUrl,
                requestedLangs = requestedLangs.ifEmpty { setOf("sub", "dub") },
                playerOrigin = playerOrigin,
                subLimit = subLimit,
            )
        }
    }

    private suspend fun resolveAniembedEntry(
        baseUrl: String,
        requestedLangs: Set<String>,
        playerOrigin: String,
        subLimit: Int,
    ): List<Video> {
        val embedOrigin = baseUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" } ?: ANIEMBED_ORIGIN
        val dataHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", "$playerOrigin/")
            .build()
        val dataBody = protectedResponse(GET("$baseUrl/__data.json?lang=sub", dataHeaders, NO_CACHE)).bodyString()
        val pageData = parseAniembedPageData(dataBody) ?: return emptyList()

        val targets = buildList {
            if ("sub" in requestedLangs) {
                ANIEMBED_PROVIDERS
                    .filter { pageData.subProviders.isEmpty() || it.id in pageData.subProviders }
                    .forEach { add("sub" to it) }
            }
            if ("dub" in requestedLangs) {
                ANIEMBED_PROVIDERS
                    .filter { it.id in pageData.dubProviders }
                    .forEach { add("dub" to it) }
            }
        }
        if (targets.isEmpty()) return emptyList()

        val apiHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Origin", embedOrigin)
            .set("Referer", "$embedOrigin/")
            .build()

        return targets.parallelCatchingFlatMap { (audioType, subProvider) ->
            resolveAniembedProvider(
                slug = pageData.slug,
                epNum = pageData.epNum,
                audioType = audioType,
                provider = subProvider,
                apiHeaders = apiHeaders,
                subLimit = subLimit,
            )
        }
    }

    private suspend fun resolveAniembedProvider(
        slug: String,
        epNum: Int,
        audioType: String,
        provider: VumetoProvider,
        apiHeaders: Headers,
        subLimit: Int,
    ): List<Video> {
        val url = "$ANIEMBED_API_ORIGIN/rest/api/sources".toHttpUrl().newBuilder()
            .addQueryParameter("id", slug)
            .addQueryParameter("epNum", epNum.toString())
            .addQueryParameter("type", audioType)
            .addQueryParameter("providerId", provider.id)
            .build()

        val body = protectedResponse(GET(url, apiHeaders, NO_CACHE)).bodyString()
        val response = json.decodeFromString<AniembedSourcesDto>(body)
        if (response.sources.isEmpty()) return emptyList()

        val streamHeaders = buildAniembedStreamHeaders(response.headers)
        val subtitles = response.tracks.orEmpty()
            .filterNot { isThumbnailTrack(it) }
            .mapNotNull { track ->
                val rawUrl = normaliseTrackUrl(track.url) ?: return@mapNotNull null
                val label = track.label?.trim()?.takeIf { it.isNotEmpty() }
                    ?: track.lang?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val sortKey = (track.label ?: track.lang).orEmpty()
                sortKey to Track(rawUrl, label)
            }
            .sortedByDescending { (tag, _) -> tag.startsWith("en", ignoreCase = true) }
            .take(subLimit.coerceAtLeast(0))
            .map { (_, track) -> track }

        val languageLabel = if (audioType == "dub") "English dub" else "Japanese sub"
        return response.sources.flatMap { source ->
            val mediaUrl = source.url?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: return@flatMap emptyList()
            val lower = mediaUrl.lowercase()
            val isHls = source.type?.contains("mpegurl", ignoreCase = true) == true ||
                source.type.equals("hls", ignoreCase = true) ||
                ".m3u8" in lower
            val hevc = HEVC_PATH_REGEX.containsMatchIn(lower)
            val fallbackQuality = normaliseQuality(source.quality ?: "Auto")

            if (isHls) {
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
                                language = languageLabel,
                                container = "HLS",
                                hevc = hevc,
                                subCount = subtitles.size,
                            )
                        },
                        subtitleList = subtitles,
                        masterHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                    ).map { video ->
                        val taggedUrl = ensureHlsFragment(video.videoUrl)
                        if (taggedUrl == video.videoUrl) {
                            video
                        } else {
                            Video(
                                videoUrl = taggedUrl,
                                videoTitle = video.videoTitle,
                                headers = video.headers,
                                subtitleTracks = video.subtitleTracks,
                                audioTracks = video.audioTracks,
                            )
                        }
                    }
                }.getOrDefault(emptyList())
                if (expanded.isNotEmpty()) return@flatMap expanded

                return@flatMap listOf(
                    Video(
                        videoUrl = ensureHlsFragment(mediaUrl),
                        videoTitle = formatLabel(provider.label, fallbackQuality, languageLabel, "HLS", hevc, subtitles.size),
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }

            val container = if (".mkv" in lower) "MKV" else "MP4"
            listOf(
                Video(
                    videoUrl = mediaUrl,
                    videoTitle = formatLabel(provider.label, fallbackQuality, languageLabel, container, hevc, subtitles.size),
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    private fun buildAniembedStreamHeaders(extra: Map<String, String>?): Headers {
        val builder = headers.newBuilder()
        var referer: String? = null
        var hasOrigin = false
        extra.orEmpty().forEach { (key, value) ->
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) {
                builder.set(key, trimmed)
                if (key.equals("Referer", ignoreCase = true)) referer = trimmed
                if (key.equals("Origin", ignoreCase = true)) hasOrigin = true
            }
        }
        if (!hasOrigin) {
            referer?.toHttpUrlOrNull()?.let { parsed ->
                builder.set("Origin", "${parsed.scheme}://${parsed.host}")
            }
        }
        return builder.build()
    }

    private fun parseAniembedPageData(raw: String): AniembedPageData? {
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val nodes = root["nodes"]?.jsonArray ?: return null
        val dataArray = nodes.mapNotNull { (it as? JsonObject)?.get("data") as? JsonArray }
            .firstOrNull { it.isNotEmpty() && it[0] is JsonObject }
            ?: return null
        val entry = dataArray[0].jsonObject
        val slug = devalueString(dataArray, entry["id"])?.takeIf { it.isNotBlank() } ?: return null
        val epNum = devalueInt(dataArray, entry["epNum"]) ?: return null
        val serversObj = devalueObject(dataArray, entry["servers"])
        val subProviders = devalueProviderIds(dataArray, serversObj?.get("subProviders"))
        val dubProviders = devalueProviderIds(dataArray, serversObj?.get("dubProviders"))
        return AniembedPageData(slug, epNum, subProviders, dubProviders)
    }

    private fun devalueObject(data: JsonArray, ref: JsonElement?): JsonObject? {
        val idx = (ref as? JsonPrimitive)?.intOrNull ?: return null
        return data.getOrNull(idx) as? JsonObject
    }

    private fun devalueString(data: JsonArray, ref: JsonElement?): String? {
        val idx = (ref as? JsonPrimitive)?.intOrNull ?: return null
        return (data.getOrNull(idx) as? JsonPrimitive)?.contentOrNull
    }

    private fun devalueInt(data: JsonArray, ref: JsonElement?): Int? {
        val idx = (ref as? JsonPrimitive)?.intOrNull ?: return null
        return (data.getOrNull(idx) as? JsonPrimitive)?.intOrNull
    }

    private fun devalueProviderIds(data: JsonArray, ref: JsonElement?): Set<String> {
        val listIdx = (ref as? JsonPrimitive)?.intOrNull ?: return emptySet()
        val array = data.getOrNull(listIdx) as? JsonArray ?: return emptySet()
        return array.mapNotNull { itemRef ->
            val obj = devalueObject(data, itemRef) ?: return@mapNotNull null
            devalueString(data, obj["id"])?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        }.toSet()
    }

    private fun isThumbnailTrack(track: AniembedTrackDto): Boolean {
        if (track.kind.equals("thumbnails", ignoreCase = true)) return true
        val url = track.url?.trim().orEmpty()
        return THUMBNAIL_TRACK_REGEX.containsMatchIn(url)
    }

    private fun normaliseTrackUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val fixed = when {
            trimmed.startsWith("https:///") -> "https://" + trimmed.removePrefix("https:///")
            trimmed.startsWith("http:///") -> "http://" + trimmed.removePrefix("http:///")
            else -> trimmed
        }
        return fixed.takeIf { it.toHttpUrlOrNull() != null }
    }

    private fun ensureHlsFragment(url: String): String = if (".m3u8" in url.lowercase() || "#" in url) url else "$url#.m3u8"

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

        val mediaHeaders = mediaHeadersFor(mediaUrl)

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
                    masterHeaders = mediaHeaders,
                    videoHeaders = mediaHeaders,
                ).map { video ->
                    val taggedUrl = ensureHlsFragment(video.videoUrl)
                    if (taggedUrl == video.videoUrl) {
                        video
                    } else {
                        Video(
                            videoUrl = taggedUrl,
                            videoTitle = video.videoTitle,
                            headers = video.headers,
                            subtitleTracks = video.subtitleTracks,
                            audioTracks = video.audioTracks,
                        )
                    }
                }
            }.getOrDefault(emptyList())
            if (expanded.isNotEmpty()) return expanded

            return listOf(
                Video(
                    videoUrl = ensureHlsFragment(mediaUrl),
                    videoTitle = formatLabel(provider.label, fallbackQuality, language, "HLS", hevc, subtitles.size),
                    headers = mediaHeaders,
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
                headers = mediaHeaders,
                subtitleTracks = subtitles,
            ),
        )
    }

    /**
     * `hakunaymatata.com` (Orion / `moviebox-0930`) answers HTTP 428 to `Mozilla/` user agents
     * and HTTP 429 when a site Referer is sent; a bare non-browser User-Agent gets HTTP 206.
     */
    private fun mediaHeadersFor(url: String): Headers {
        val host = url.toHttpUrlOrNull()?.host.orEmpty()
        return if (host == HAKUNA_HOST || host.endsWith(".$HAKUNA_HOST")) {
            Headers.Builder().set("User-Agent", HAKUNA_UA).build()
        } else {
            headers
        }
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

    private class AniembedPageData(
        val slug: String,
        val epNum: Int,
        val subProviders: Set<String>,
        val dubProviders: Set<String>,
    )

    companion object {
        const val SERVER_NAME = "Gaia"

        private const val APP_ORIGIN = "https://vumeto.live"
        private const val DEFAULT_PLAYER_ORIGIN = "https://player.vumeto.live"
        private const val ANIEMBED_PROVIDER_ID = "aniembed"
        private const val ANIEMBED_ORIGIN = "https://aniembed.se"
        private const val ANIEMBED_API_ORIGIN = "https://pp.animex.one"
        private const val HAKUNA_HOST = "hakunaymatata.com"
        private const val HAKUNA_UA = "okhttp/4.12.0"
        private const val PROVIDER_TIMEOUT_MS = 14_000L

        private val NO_CACHE = CacheControl.Builder().noCache().noStore().build()
        private val HEVC_PATH_REGEX = Regex("""/(?:h265|hevc)/""", RegexOption.IGNORE_CASE)
        private val FRAME_SIZE_REGEX = Regex("""(\d{3,5})[xX](\d{3,5})""")
        private val THUMBNAIL_TRACK_REGEX = Regex("""(?:^|/)(?:[^/]*[._-])?(?:thumbnails?|thumbs|storyboard)(?:[._-][^/]*)?\.vtt(?:$|\?)""", RegexOption.IGNORE_CASE)

        /**
         * Providers that return direct external media URLs playable outside the web player,
         * plus `aniembed` for anime (resolved via `aniembed.se` + `pp.animex.one`).
         * Relay-only providers (`streamm4u`, `play4u`, `vidy-miami`, `hdmoviepoint`) are skipped
         * because `/media/` endpoints reject external players.
         */
        private val DIRECT_PROVIDERS = listOf(
            VumetoProvider("stream-library", "Astra"),
            // Removed from Vumeto's `data-providers` in Dec 2026; skipped when not advertised.
            VumetoProvider("cinelite-vault", "Vault", movieOnly = true),
            VumetoProvider("moviebox-0930", "Orion"),
            VumetoProvider("uwu", "Kumo"),
            VumetoProvider(ANIEMBED_PROVIDER_ID, "Zen"),
        )

        /** Verified playable `aniembed.se` sub-providers (`sora` returns 403 HTML segments). */
        private val ANIEMBED_PROVIDERS = listOf(
            VumetoProvider("nero", "Nero"),
            VumetoProvider("yuki", "Yuki"),
            VumetoProvider("zuna", "Zuna"),
        )
    }
}
