package eu.kanade.tachiyomi.animeextension.en.rentaro

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingMapNotNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okio.ByteString.Companion.decodeBase64
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Movir (`movir.lol`), exposed in Rentaro as **Miro**.
 *
 * Resolves the native-accessible playback backends embedded by `movir.lol`:
 * - **Vidy** (`www.vidy.st` -> `api.wecollege.net`): 17 city servers sharing a short-lived
 *   `/seed` token and a pure-Kotlin `mvm1` stream cipher (`Origin`/`Referer: https://www.vidy.st/`).
 * - **MovieBox** (`themoviebox.uk/api/resolve`): direct 4K MKV, 1080p/720p/480p MP4/HLS, and
 *   multi-host HLS mirrors linked from Movir's download and `cld` (`flaxmovies.xyz`) embeds.
 * - **Movilax** (`movilax.lol/api/resolve`): Tier-1 `cld` (`flaxmovies.xyz`) direct HLS mirrors
 *   with built-in captions.
 *
 * All providers are individually selectable in **Miro Providers**; the English ones are on
 * by default, while the German, French, Hindi and Spanish servers are opt-in.
 */
internal class Movir(
    private val client: OkHttpClient,
    private val headers: Headers,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val playlists by lazy { PlaylistUtils(client, headers) }
    private val probeClient by lazy {
        client.newBuilder().callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
    }
    private val resolveClient by lazy {
        client.newBuilder().callTimeout(RESOLVE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
    }

    private val seedCache = ConcurrentHashMap<String, CachedSeed>()
    private val seedLock = Mutex()
    private val subtitleLookups = LinkedHashMap<Pair<String, Int>, SubtitleLookup>(8, 0.75f, true)

    private val vidyApiHeaders by lazy {
        headers.newBuilder()
            .set("Origin", VIDY_ORIGIN)
            .set("Referer", "$VIDY_ORIGIN/")
            .set("Accept", "*/*")
            .set("Accept-Language", "en-US,en;q=0.9")
            .build()
    }

    private val vidyMediaHeaders by lazy {
        headers.newBuilder()
            .set("Origin", VIDY_ORIGIN)
            .set("Referer", "$VIDY_ORIGIN/")
            .build()
    }

    private val cldApiHeaders by lazy {
        headers.newBuilder()
            .set("Origin", FLAX_ORIGIN)
            .set("Referer", "$FLAX_ORIGIN/")
            .set("Accept", "application/json")
            .build()
    }

    private val movieBoxMediaHeaders by lazy {
        headers.newBuilder()
            .set("Origin", MOVIEBOX_ORIGIN)
            .set("Referer", "$MOVIEBOX_ORIGIN/")
            .build()
    }

    /** Calls [onProviderResolved] in each provider's task, without waiting for its siblings. */
    suspend fun resolveProviders(
        tmdbId: String,
        title: String,
        year: String,
        imdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        enabledProviders: Set<String> = DEFAULT_PROVIDERS,
        subLimit: Int,
        onProviderResolved: suspend (List<Video>) -> Unit,
    ): Unit = coroutineScope {
        if (tmdbId.isBlank()) return@coroutineScope
        val season = if (isMovie) null else seasonId.toIntOrNull()
        val episode = if (isMovie) null else episodeId.toIntOrNull()
        if (!isMovie && (season == null || episode == null)) return@coroutineScope

        val selected = PROVIDERS.filter { it.id in enabledProviders }
        if (selected.isEmpty()) return@coroutineScope

        // Prefetch once when resolving the whole family. A single hoster only looks up
        // fallback captions if it finds streams that need them.
        val fallbackSubsDeferred = async(start = if (selected.size == 1) CoroutineStart.LAZY else CoroutineStart.DEFAULT) {
            fetchStremioSubtitles(imdbId, season, episode, isMovie, subLimit)
        }

        val verificationError = AtomicReference<ProviderVerificationRequired?>(null)
        val resolved = selected.parallelCatchingMapNotNull { provider ->
            val batch = try {
                when (provider.kind) {
                    ProviderKind.VIDY -> resolveVidyCity(
                        provider = provider,
                        tmdbId = tmdbId,
                        title = title,
                        year = year,
                        imdbId = imdbId,
                        season = season ?: 1,
                        episode = episode ?: 1,
                        isMovie = isMovie,
                        subLimit = subLimit,
                        fallbackSubs = { fallbackSubsDeferred.await() },
                    )
                    ProviderKind.MOVIEBOX -> resolveMovieBox(
                        tmdbId = tmdbId,
                        season = season,
                        episode = episode,
                        isMovie = isMovie,
                        fallbackSubs = { fallbackSubsDeferred.await() },
                    )
                    ProviderKind.MOVILAX -> resolveMovilax(
                        tmdbId = tmdbId,
                        season = season,
                        episode = episode,
                        isMovie = isMovie,
                        subLimit = subLimit,
                        fallbackSubs = { fallbackSubsDeferred.await() },
                    )
                    ProviderKind.BANG -> resolveOnPage(
                        site = MiroSession.Site.BANG,
                        provider = provider,
                        pageUrl = if (isMovie) {
                            "$BANG_ORIGIN/embed/movie/$tmdbId"
                        } else {
                            "$BANG_ORIGIN/embed/tv/$tmdbId/$season/$episode"
                        },
                        subLimit = subLimit,
                        fallbackSubs = { fallbackSubsDeferred.await() },
                    )
                    ProviderKind.PRIME -> resolveOnPage(
                        site = MiroSession.Site.PRIME,
                        provider = provider,
                        pageUrl = if (isMovie) {
                            "$PRIME_ORIGIN/$PRIME_SLUG/movie/$tmdbId"
                        } else {
                            "$PRIME_ORIGIN/$PRIME_SLUG/tv/$tmdbId/$season/$episode"
                        },
                        subLimit = subLimit,
                        fallbackSubs = { fallbackSubsDeferred.await() },
                    )
                    ProviderKind.LARI -> resolveOnPage(
                        site = MiroSession.Site.LARI,
                        provider = provider,
                        pageUrl = if (isMovie) {
                            "$LARI_ORIGIN/embed/movie/$tmdbId"
                        } else {
                            "$LARI_ORIGIN/embed/tv/$tmdbId?s=$season&e=$episode"
                        },
                        subLimit = subLimit,
                        fallbackSubs = { fallbackSubsDeferred.await() },
                    )
                    ProviderKind.CINEMAOS -> resolveOnPage(
                        site = MiroSession.Site.CINEMAOS,
                        provider = provider,
                        pageUrl = if (isMovie) {
                            "$CINEMAOS_ORIGIN/player/$tmdbId"
                        } else {
                            "$CINEMAOS_ORIGIN/player/$tmdbId?s=$season&e=$episode"
                        },
                        subLimit = subLimit,
                        fallbackSubs = { fallbackSubsDeferred.await() },
                    )
                }
            } catch (e: ProviderVerificationRequired) {
                verificationError.compareAndSet(null, e)
                throw e
            }
            if (batch.isEmpty()) return@parallelCatchingMapNotNull null
            onProviderResolved(batch)
            Unit
        }

        // An unused prefetch must not hold up completion or the single-hoster result.
        fallbackSubsDeferred.cancel()
        if (resolved.isEmpty()) verificationError.get()?.let { throw it }
    }

    // ============================== Vidy (`www.vidy.st`) ==============================

    private suspend fun getVidySeed(tmdbId: String, forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            seedCache[tmdbId]?.takeIf { it.expiresAtMs - SEED_MARGIN_MS > now }?.let { return it.seed }
        }
        return seedLock.withLock {
            val refreshedNow = System.currentTimeMillis()
            if (!forceRefresh) {
                seedCache[tmdbId]?.takeIf { it.expiresAtMs - SEED_MARGIN_MS > refreshedNow }?.let { return it.seed }
            }
            val url = "$VIDY_API_ORIGIN/seed".toHttpUrl().newBuilder()
                .addQueryParameter("mediaId", tmdbId)
                .build()
            val body = resolveClient.newCall(GET(url, vidyApiHeaders, NO_CACHE)).await().use { response ->
                if (!response.isSuccessful) throw HttpException(response.code)
                response.bodyString()
            }
            val dto = json.decodeFromString<VidySeedDto>(body)
            val seed = dto.seed?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw IOException("Empty Vidy seed")
            val ttl = (dto.ttlMs ?: DEFAULT_SEED_TTL_MS).coerceIn(10_000L, 120_000L)
            seedCache[tmdbId] = CachedSeed(seed, System.currentTimeMillis() + ttl)
            seed
        }
    }

    private suspend fun fetchVidyCityPayload(
        provider: MovirProvider,
        tmdbId: String,
        title: String,
        year: String,
        imdbId: String,
        season: Int,
        episode: Int,
        isMovie: Boolean,
    ): VidyResponseDto? {
        val mediaId = tmdbId.toUIntOrNull() ?: return null
        val rawTitle = title.ifBlank { tmdbId }

        suspend fun attempt(forceRefreshSeed: Boolean): String {
            val seed = getVidySeed(tmdbId, forceRefresh = forceRefreshSeed)
            val url = "$VIDY_API_ORIGIN/${provider.id}/sources".toHttpUrl().newBuilder().apply {
                addQueryParameter("title", rawTitle)
                addQueryParameter("mediaType", if (isMovie) "movie" else "tv")
                if (year.isNotBlank()) addQueryParameter("year", year)
                addQueryParameter("episodeId", episode.toString())
                addQueryParameter("seasonId", season.toString())
                addQueryParameter("tmdbId", tmdbId)
                if (imdbId.isNotBlank()) addQueryParameter("imdbId", imdbId)
                if (provider.queryLanguage != null) addQueryParameter("language", provider.queryLanguage)
                addQueryParameter("seed", seed)
            }.build()

            val response = resolveClient.newCall(GET(url, vidyApiHeaders, NO_CACHE)).await()
            val raw = response.use {
                if (!it.isSuccessful) throw HttpException(it.code)
                it.bodyString()
            }
            return decryptVidyPayload(raw, seed, mediaId)
        }

        val decrypted = try {
            attempt(forceRefreshSeed = false)
        } catch (e: HttpException) {
            if (e.code == 401) {
                seedCache.remove(tmdbId)
                attempt(forceRefreshSeed = true)
            } else {
                return null
            }
        }
        return runCatching { json.decodeFromString<VidyResponseDto>(decrypted) }.getOrNull()
    }

    private suspend fun resolveVidyCity(
        provider: MovirProvider,
        tmdbId: String,
        title: String,
        year: String,
        imdbId: String,
        season: Int,
        episode: Int,
        isMovie: Boolean,
        subLimit: Int,
        fallbackSubs: suspend () -> List<Track>,
    ): List<Video> {
        val payload = fetchVidyCityPayload(
            provider = provider,
            tmdbId = tmdbId,
            title = title,
            year = year,
            imdbId = imdbId,
            season = season,
            episode = episode,
            isMovie = isMovie,
        ) ?: return emptyList()

        val filteredSources = provider.qualityFilter?.let { required ->
            payload.sources.filter { it.quality.equals(required, ignoreCase = true) }
        } ?: payload.sources
        if (filteredSources.isEmpty()) return emptyList()

        val inlineSubs = parseVidySubtitles(payload.subtitles, subLimit)
        val subtitles = inlineSubs.ifEmpty { fallbackSubs() }

        return filteredSources.parallelCatchingFlatMap { source ->
            val mediaUrl = source.url?.trim()?.takeIf { it.isHttpUrl() } ?: return@parallelCatchingFlatMap emptyList()
            val lower = mediaUrl.lowercase()
            val rawQuality = source.quality.orEmpty()
            val fallbackQuality = normaliseQuality(rawQuality)
            val hevc = HEVC_PATH_REGEX.containsMatchIn(lower) ||
                rawQuality.contains("hevc", ignoreCase = true) ||
                rawQuality.contains("h265", ignoreCase = true)

            val isDash = provider.id == "nashville" || ".mpd" in lower.substringBefore('?')
            if (isDash) {
                val hinted = ensureDashFragment(mediaUrl)
                return@parallelCatchingFlatMap listOf(
                    Video(
                        videoUrl = hinted,
                        videoTitle = formatLabel(
                            provider = provider.label,
                            quality = fallbackQuality,
                            language = provider.audioLanguage,
                            container = "DASH",
                            hevc = hevc,
                            subCount = subtitles.size,
                        ),
                        headers = vidyMediaHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }

            val isDirectMp4 = "/mp4/" in lower || ".mp4" in lower.substringBefore('?')
            if (isDirectMp4) {
                return@parallelCatchingFlatMap listOf(
                    Video(
                        videoUrl = mediaUrl,
                        videoTitle = formatLabel(
                            provider = provider.label,
                            quality = fallbackQuality,
                            language = provider.audioLanguage,
                            container = "MP4",
                            hevc = hevc,
                            subCount = subtitles.size,
                        ),
                        headers = vidyMediaHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }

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
                            language = provider.audioLanguage,
                            container = "HLS",
                            hevc = hevc,
                            subCount = subtitles.size,
                        )
                    },
                    subtitleList = subtitles,
                    masterHeaders = vidyMediaHeaders,
                    videoHeaders = vidyMediaHeaders,
                ).map { video ->
                    val tagged = ensureHlsFragment(video.videoUrl)
                    if (tagged == video.videoUrl) {
                        video
                    } else {
                        Video(
                            videoUrl = tagged,
                            videoTitle = video.videoTitle,
                            headers = video.headers,
                            subtitleTracks = video.subtitleTracks,
                            audioTracks = video.audioTracks,
                        )
                    }
                }
            }.getOrDefault(emptyList())
            if (expanded.isNotEmpty()) return@parallelCatchingFlatMap expanded

            listOf(
                Video(
                    videoUrl = ensureHlsFragment(mediaUrl),
                    videoTitle = formatLabel(
                        provider = provider.label,
                        quality = fallbackQuality,
                        language = provider.audioLanguage,
                        container = "HLS",
                        hevc = hevc,
                        subCount = subtitles.size,
                    ),
                    headers = vidyMediaHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    private fun parseVidySubtitles(items: List<VidySubtitleDto>, subLimit: Int): List<Track> {
        if (subLimit <= 0) return emptyList()
        return items.mapNotNull { sub ->
            val rawUrl = sub.url?.trim()?.takeIf { it.isHttpUrl() } ?: return@mapNotNull null
            val parsed = rawUrl.toHttpUrlOrNull() ?: return@mapNotNull null
            // Skip disguised HLS proxy links if an upstream mislabels them as subtitles.
            if (parsed.encodedPath.endsWith(".m3u8", ignoreCase = true)) return@mapNotNull null
            val label = sub.language?.trim()?.takeIf { it.isNotEmpty() }
                ?: sub.lang?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            Track(parsed.toString(), label)
        }
            .sortedByDescending { it.lang.startsWith("en", ignoreCase = true) }
            .take(subLimit)
    }

    // ============================== MovieBox (`themoviebox.uk`) ==============================

    private suspend fun resolveMovieBox(
        tmdbId: String,
        season: Int?,
        episode: Int?,
        isMovie: Boolean,
        fallbackSubs: suspend () -> List<Track>,
    ): List<Video> {
        val url = "$MOVIEBOX_ORIGIN/api/resolve".toHttpUrl().newBuilder().apply {
            addQueryParameter("type", if (isMovie) "movie" else "tv")
            addQueryParameter("id", tmdbId)
            if (!isMovie && season != null && episode != null) {
                addQueryParameter("season", season.toString())
                addQueryParameter("episode", episode.toString())
            }
        }.build()

        val body = resolveClient.newCall(GET(url, cldApiHeaders, NO_CACHE)).await().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.bodyString()
        }
        val dto = runCatching { json.decodeFromString<MovieBoxResolveDto>(body) }.getOrNull()
            ?: return emptyList()
        if (dto.sources.isEmpty()) return emptyList()

        val subtitles = fallbackSubs()
        // Deduplicate upstream duplicates sharing the same origin media URL and keep English-only slots.
        val unique = dto.sources
            .filter { source ->
                !source.url.isNullOrBlank() &&
                    source.url.trim().isHttpUrl() &&
                    !isNonEnglishMovieBoxSource(source)
            }
            .distinctBy { it.originalUrl?.trim()?.takeIf { u -> u.isNotEmpty() } ?: it.url!!.trim() }

        return unique.parallelCatchingMapNotNull { source ->
            val playUrl = source.url?.trim() ?: return@parallelCatchingMapNotNull null
            val serverName = source.server?.trim().orEmpty()
            val lowerServer = serverName.lowercase()
            val lowerOrig = source.originalUrl?.lowercase().orEmpty()
            val lowerOrigPath = lowerOrig.substringBefore('?').substringBefore('#')
            val lowerPlay = playUrl.lowercase()
            val lowerPlayPath = lowerPlay.substringBefore('?').substringBefore('#')

            val explicitHls = ".m3u8" in lowerPlayPath || ".m3u8" in lowerOrigPath
            val hintMkv = !explicitHls && ("mkv" in lowerServer || ".mkv" in lowerPlayPath || ".mkv" in lowerOrigPath)
            val ambiguousContainer = !explicitHls && (
                "/proxy?" in lowerPlay || source.type.equals("hls", ignoreCase = true)
                )
            val sniffedContainer = if (ambiguousContainer) {
                sniffMovieBoxContainer(playUrl, movieBoxMediaHeaders)
            } else {
                null
            }
            val isMkv = sniffedContainer == "MKV" || (sniffedContainer == null && hintMkv)
            val isHls = when (sniffedContainer) {
                "HLS" -> true
                "MP4", "MKV" -> false
                else -> explicitHls || (!isMkv && (source.type.equals("hls", ignoreCase = true) || "/proxy?" in lowerPlay))
            }
            val probeResult = StreamProbe.probe(
                client = probeClient,
                url = playUrl,
                headers = movieBoxMediaHeaders,
                range = !isHls,
            )
            if (probeResult is StreamProbe.Gone) return@parallelCatchingMapNotNull null

            val quality = when (probeResult) {
                is StreamProbe.Resolution -> formatHeight(StreamProbe.heightClass(probeResult.width, probeResult.height))
                else -> normaliseQuality(source.quality ?: serverName)
            }
            val container = when {
                isMkv -> "MKV"
                isHls -> "HLS"
                else -> "MP4"
            }
            val hevc = HEVC_PATH_REGEX.containsMatchIn(lowerOrig) || "hevc" in lowerServer || "h265" in lowerServer
            val language = source.language?.trim()
                ?.takeIf {
                    it.isNotEmpty() &&
                        !it.equals("English", ignoreCase = true) &&
                        !it.equals("Original", ignoreCase = true) &&
                        !it.equals("Multi", ignoreCase = true)
                }
            val labelPrefix = buildMovieBoxLabel(source.provider, serverName)
            val finalUrl = if (isHls) ensureHlsFragment(playUrl) else playUrl

            Video(
                videoUrl = finalUrl,
                videoTitle = formatLabel(
                    provider = labelPrefix,
                    quality = quality,
                    language = language,
                    container = container,
                    hevc = hevc,
                    subCount = subtitles.size,
                ),
                headers = movieBoxMediaHeaders,
                subtitleTracks = subtitles,
            )
        }
    }

    /**
     * Sniffs the real container behind ambiguous MovieBox URLs (such as `/proxy?...` endpoints
     * whose upstream metadata mislabels progressive MP4s as `hls`). Returns `"HLS"`, `"MP4"`,
     * `"MKV"`, or `null` when inconclusive.
     */
    private suspend fun sniffMovieBoxContainer(url: String, requestHeaders: Headers): String? {
        val sniffHeaders = requestHeaders.newBuilder().set("Range", "bytes=0-31").build()
        return try {
            probeClient.newCall(GET(url, sniffHeaders)).await().use { response ->
                if (!response.isSuccessful) return null
                val source = response.body.source()
                source.request(CONTAINER_SNIFF_BYTES)
                val bytes = source.buffer.readByteArray(minOf(CONTAINER_SNIFF_BYTES, source.buffer.size))
                val headText = String(bytes, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
                when {
                    headText.startsWith("#EXTM3U") -> "HLS"
                    bytes.size >= 8 && String(bytes, 4, 4, Charsets.ISO_8859_1) in MP4_LEADING_BOXES -> "MP4"
                    bytes.size >= 4 &&
                        bytes[0] == 0x1A.toByte() &&
                        bytes[1] == 0x45.toByte() &&
                        bytes[2] == 0xDF.toByte() &&
                        bytes[3] == 0xA3.toByte() -> "MKV"
                    else -> {
                        val contentType = response.header("Content-Type")?.lowercase().orEmpty()
                        when {
                            "mpegurl" in contentType -> "HLS"
                            "video/mp4" in contentType -> "MP4"
                            "matroska" in contentType || "webm" in contentType -> "MKV"
                            else -> null
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        }
    }

    private fun isNonEnglishMovieBoxSource(source: MovieBoxSourceDto): Boolean {
        val lang = source.language?.trim().orEmpty()
        if (lang.isNotEmpty()) return isNonEnglishServer(lang)
        val server = source.server?.trim().orEmpty()
        return server.isNotEmpty() && isNonEnglishServer(server)
    }

    private fun buildMovieBoxLabel(provider: String?, server: String): String {
        val cleanServer = server
            .replace(QUALITY_PAREN_REGEX, "")
            .replace(BRACKET_TAG_REGEX, "")
            .trim()
        val tag = provider?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            tag != null && cleanServer.isNotEmpty() && !cleanServer.startsWith(tag, ignoreCase = true) ->
                "MovieBox · $cleanServer"
            cleanServer.isNotEmpty() -> "MovieBox · $cleanServer"
            tag != null -> "MovieBox · $tag"
            else -> "MovieBox"
        }
    }

    // ============================== Movilax (`movilax.lol`) ==============================

    private suspend fun resolveMovilax(
        tmdbId: String,
        season: Int?,
        episode: Int?,
        isMovie: Boolean,
        subLimit: Int,
        fallbackSubs: suspend () -> List<Track>,
    ): List<Video> {
        val url = "$MOVILAX_ORIGIN/api/resolve".toHttpUrl().newBuilder().apply {
            addQueryParameter("type", if (isMovie) "movie" else "tv")
            addQueryParameter("id", tmdbId)
            if (!isMovie && season != null && episode != null) {
                addQueryParameter("season", season.toString())
                addQueryParameter("episode", episode.toString())
                addQueryParameter("s", season.toString())
                addQueryParameter("e", episode.toString())
            }
        }.build()

        val body = resolveClient.newCall(GET(url, cldApiHeaders, NO_CACHE)).await().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.bodyString()
        }
        val dto = runCatching { json.decodeFromString<MovilaxResolveDto>(body) }.getOrNull()
            ?: return emptyList()

        // Keep only direct-play sources; `movilax.lol/proxy?...` relays frequently time out or
        // serve tiny placeholder frames.
        val directSources = dto.sources
            .filter { it.directPlay == true && it.url?.trim()?.isHttpUrl() == true }
            .distinctBy { it.url!!.trim() }
        if (directSources.isEmpty()) return emptyList()

        val inlineSubs = parseMovilaxSubtitles(dto.subtitles, subLimit)
        val subtitles = inlineSubs.ifEmpty { fallbackSubs() }

        return directSources.parallelCatchingMapNotNull { source ->
            val mediaUrl = source.url!!.trim()
            val lower = mediaUrl.lowercase()
            val isHls = source.type.equals("hls", ignoreCase = true) ||
                source.format.equals("hls", ignoreCase = true) ||
                source.protocol.equals("hls", ignoreCase = true) ||
                ".m3u8" in lower

            val probeResult = StreamProbe.probe(
                client = probeClient,
                url = mediaUrl,
                headers = headers,
                range = !isHls,
            )
            if (probeResult is StreamProbe.Gone) return@parallelCatchingMapNotNull null

            val quality = when (probeResult) {
                is StreamProbe.Resolution -> formatHeight(StreamProbe.heightClass(probeResult.width, probeResult.height))
                else -> normaliseQuality(source.quality ?: source.server ?: source.name ?: "Auto")
            }
            val container = when {
                isHls -> "HLS"
                ".mkv" in lower -> "MKV"
                else -> "MP4"
            }
            val hevc = HEVC_PATH_REGEX.containsMatchIn(lower)
            val rawServer = source.server ?: source.name
            val labelPrefix = buildMovilaxLabel(source.provider, rawServer)
            val language = extractMovilaxLanguage(rawServer)
            val finalUrl = if (isHls) ensureHlsFragment(mediaUrl) else mediaUrl

            Video(
                videoUrl = finalUrl,
                videoTitle = formatLabel(
                    provider = labelPrefix,
                    quality = quality,
                    language = language,
                    container = container,
                    hevc = hevc,
                    subCount = subtitles.size,
                ),
                headers = headers,
                subtitleTracks = subtitles,
            )
        }
    }

    private fun buildMovilaxLabel(provider: String?, server: String?): String {
        val clean = (server ?: provider).orEmpty()
            .substringBefore('|')
            .replace(QUALITY_INLINE_REGEX, "")
            .replace("Direct", "", ignoreCase = true)
            .replace(MULTI_DOT_SPACE_REGEX, " ")
            .trim(' ', '·', '-', '•')
        return if (clean.isNotEmpty()) "Movilax · $clean" else "Movilax"
    }

    private fun extractMovilaxLanguage(server: String?): String? {
        val raw = server ?: return null
        if ('|' !in raw) return null
        return raw.substringAfter('|')
            .replace(MULTI_DOT_SPACE_REGEX, " ")
            .trim(' ', '·', '-', '•')
            .takeIf {
                it.isNotEmpty() &&
                    !it.equals("English", ignoreCase = true) &&
                    !it.equals("Original", ignoreCase = true) &&
                    !it.equals("Multi", ignoreCase = true)
            }
    }

    private fun parseMovilaxSubtitles(items: List<MovilaxSubtitleDto>, subLimit: Int): List<Track> {
        if (subLimit <= 0) return emptyList()
        return items.mapNotNull { sub ->
            val rawUrl = (sub.url ?: sub.file)?.trim()?.takeIf { it.isHttpUrl() } ?: return@mapNotNull null
            val parsed = rawUrl.toHttpUrlOrNull() ?: return@mapNotNull null
            val label = sub.label?.trim()?.takeIf { it.isNotEmpty() }
                ?: sub.language?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            Track(parsed.toString(), label)
        }
            .sortedByDescending { it.lang.startsWith("en", ignoreCase = true) }
            .take(subLimit)
    }

    // ============================== In-app pages ==============================

    /**
     * Resolves one embed that only publishes streams once its own scripts have run.
     *
     * [MiroSession] hands back the page's server list as JSON together with the cookies of
     * the hosts it touched; each entry becomes its own [Video] with the site origin as
     * `Origin`/`Referer`, since every media host wants both.
     */
    private suspend fun resolveOnPage(
        site: MiroSession.Site,
        provider: MovirProvider,
        pageUrl: String,
        subLimit: Int,
        fallbackSubs: suspend () -> List<Track> = { emptyList() },
    ): List<Video> {
        val snapshot = MiroSession.collect(site, pageUrl, site.referer) ?: return emptyList()
        val servers = runCatching {
            json.parseToJsonElement(snapshot.payload).jsonObject["servers"]?.jsonArray
        }.getOrNull() ?: return emptyList()

        val label = provider.label
        val entries = servers.mapNotNull { element ->
            val obj = element.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isHttpUrl() } ?: return@mapNotNull null
            // Obfuscated hosts also answer on `.m3u8`, which is the plain text copy.
            val plainUrl = url.replace(PLAIN_PLAYLIST_REGEX, ".m3u8$1")
            val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val quality = obj["quality"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val subs = obj["subs"]?.jsonArray.orEmpty().mapNotNull { sub ->
                val s = sub.jsonObject
                val subUrl = s["url"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isHttpUrl() } ?: return@mapNotNull null
                val subLabel = s["label"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: "Subtitle"
                Track(subUrl, subLabel)
            }
            val serverLabel = obj["label"]?.jsonPrimitive?.contentOrNull?.trim()
            if (serverLabel != null && isNonEnglishServer(serverLabel)) return@mapNotNull null
            PageSource(
                url = plainUrl,
                type = type,
                quality = quality,
                subtitles = subs,
                label = serverLabel?.takeIf { it.isNotEmpty() },
            )
        }.distinctBy { it.url }
        if (entries.isEmpty()) return emptyList()

        return entries.parallelCatchingFlatMap { source ->
            val hls = source.type.equals("hls", ignoreCase = true) ||
                ".m3u8" in source.url.lowercase()
            val cookie = snapshot.cookieFor(source.url)
            val mediaHeaders = headers.newBuilder()
                .set("Origin", site.origin)
                .set("Referer", site.referer)
                .apply { if (!cookie.isNullOrBlank()) set("Cookie", cookie) }
                .build()

            val subtitles = if (subLimit <= 0) {
                emptyList()
            } else {
                (source.subtitles.ifEmpty { fallbackSubs() })
                    .distinctBy { it.url }
                    .sortedByDescending { it.lang.startsWith("en", ignoreCase = true) }
                    .take(subLimit)
            }

            val namePrefix = listOfNotNull(
                label,
                source.label?.takeIf { it.isNotBlank() },
            ).joinToString("/")
            val quality = source.quality.takeIf { it.isNotBlank() }
                ?.let { normaliseQuality(it) }
                ?.takeIf { it != "Auto" }

            if (!hls) {
                return@parallelCatchingFlatMap listOf(
                    Video(
                        videoUrl = source.url,
                        videoTitle = formatLabel(
                            provider = namePrefix,
                            quality = quality ?: "Auto",
                            language = null,
                            container = "MP4",
                            hevc = HEVC_PATH_REGEX.containsMatchIn(source.url),
                            subCount = subtitles.size,
                        ),
                        headers = mediaHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }

            runCatching {
                playlists.extractFromHls(
                    playlistUrl = ensureHlsFragment(source.url),
                    referer = site.referer,
                    masterHeaders = mediaHeaders,
                    videoHeaders = mediaHeaders,
                    videoNameGen = { variant ->
                        formatLabel(
                            provider = namePrefix,
                            quality = quality ?: normaliseQuality(variant),
                            language = null,
                            container = "HLS",
                            hevc = HEVC_PATH_REGEX.containsMatchIn(source.url),
                            subCount = subtitles.size,
                        )
                    },
                    subtitleList = subtitles,
                )
            }.getOrElse {
                // A playlist that fails the quality split can still play as a whole.
                listOf(
                    Video(
                        videoUrl = ensureHlsFragment(source.url),
                        videoTitle = formatLabel(
                            provider = namePrefix,
                            quality = quality ?: "Auto",
                            language = null,
                            container = "HLS",
                            hevc = false,
                            subCount = subtitles.size,
                        ),
                        headers = mediaHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }
    }

    private class PageSource(
        val url: String,
        val type: String,
        val quality: String,
        val subtitles: List<Track>,
        val label: String? = null,
    )

    // ============================== Subtitles Fallback ==============================

    private suspend fun fetchStremioSubtitles(
        imdbId: String,
        season: Int?,
        episode: Int?,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Track> {
        if (subLimit <= 0 || !imdbId.startsWith("tt")) return emptyList()
        val url = if (isMovie) {
            "$STREMIO_SUBS_ORIGIN/subtitles/movie/$imdbId.json"
        } else {
            "$STREMIO_SUBS_ORIGIN/subtitles/series/$imdbId:$season:$episode.json"
        }

        // Lib 16 resolves Miro hosters independently. Reuse the same lookup for the
        // episode instead of having each hoster request identical fallback captions.
        val lookup = synchronized(subtitleLookups) {
            subtitleLookups.getOrPut(url to subLimit, ::SubtitleLookup).also {
                if (subtitleLookups.size > SUBTITLE_CACHE_ENTRIES) subtitleLookups.remove(subtitleLookups.keys.first())
            }
        }
        return lookup.lock.withLock {
            if (System.currentTimeMillis() < lookup.expiresAtMs) return@withLock lookup.tracks
            lookup.tracks = requestStremioSubtitles(url, subLimit)
            lookup.expiresAtMs = System.currentTimeMillis() + SUBTITLE_CACHE_MS
            lookup.tracks
        }
    }

    private suspend fun requestStremioSubtitles(url: String, subLimit: Int): List<Track> {
        return try {
            val body = probeClient.newCall(GET(url, headers)).await().use { response ->
                if (!response.isSuccessful) return emptyList()
                response.bodyString()
            }
            json.decodeFromString<StremioSubtitlesResponseDto>(body).subtitles
                .mapNotNull { item ->
                    val trackUrl = item.url?.trim()?.toHttpUrlOrNull()?.toString() ?: return@mapNotNull null
                    val code = item.lang?.trim()?.lowercase().orEmpty()
                    val label = STREMIO_LANG_LABELS[code] ?: code.uppercase().ifEmpty { "Unknown" }
                    code to Track(trackUrl, label)
                }
                .sortedByDescending { (code, _) -> code == "eng" || code == "en" }
                .take(subLimit)
                .map { (_, track) -> track }
        } catch (_: IOException) {
            emptyList()
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: HttpException) {
            emptyList()
        }
    }

    // ============================== Formatting Helpers ==============================

    private fun String.isHttpUrl(): Boolean = startsWith("https://") || startsWith("http://")

    private fun ensureHlsFragment(url: String): String = if (".m3u8" in url.substringBefore('?').lowercase() || "#" in url) url else "$url#.m3u8"

    private fun ensureDashFragment(url: String): String = if (".mpd" in url.substringBefore('?').lowercase() || "#" in url) url else "$url#.mpd"

    private fun formatHeight(height: Int): String = if (height >= 2160) "2160p" else "${height}p"

    private fun normaliseQuality(raw: String): String {
        val trimmed = raw.trim()
        if (FOUR_K_REGEX.containsMatchIn(trimmed)) return "2160p"
        FRAME_SIZE_REGEX.find(trimmed)?.let { match ->
            val width = match.groupValues[1].toIntOrNull() ?: 0
            val height = match.groupValues[2].toIntOrNull() ?: 0
            if (width > 0 && height > 0) {
                return formatHeight(StreamProbe.heightClass(width, height))
            }
        }
        HEIGHT_REGEX.find(trimmed)?.let { match ->
            val height = match.groupValues[1].toIntOrNull() ?: 0
            if (height >= 240) return formatHeight(height)
        }
        return "Auto"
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

    // ============================== Models & Catalogue ==============================

    private class CachedSeed(val seed: String, val expiresAtMs: Long)

    private class SubtitleLookup {
        val lock = Mutex()
        var expiresAtMs = 0L
        var tracks: List<Track> = emptyList()
    }

    private enum class ProviderKind {
        VIDY,
        MOVIEBOX,
        MOVILAX,
        BANG,
        PRIME,
        LARI,
        CINEMAOS,
    }

    private class MovirProvider(
        val id: String,
        val label: String,
        val kind: ProviderKind,
        val audioLanguage: String? = null,
        val queryLanguage: String? = null,
        val qualityFilter: String? = null,
        val defaultEnabled: Boolean = true,
        val note: String = "",
    )

    companion object {
        const val SERVER_NAME = "Miro"

        private const val VIDY_ORIGIN = "https://www.vidy.st"
        private const val VIDY_API_ORIGIN = "https://api.wecollege.net"
        private const val FLAX_ORIGIN = "https://flaxmovies.xyz"
        private const val MOVIEBOX_ORIGIN = "https://themoviebox.uk"
        private const val MOVILAX_ORIGIN = "https://movilax.lol"
        private const val BANG_ORIGIN = "https://bingeapi.st"
        private const val PRIME_ORIGIN = "https://embedmaster.link"
        private const val PRIME_SLUG = "d680vgv7dhiapy8k"
        private const val LARI_ORIGIN = "https://cinesrc.st"
        private const val CINEMAOS_ORIGIN = "https://cinemaos.tech"
        private val PLAIN_PLAYLIST_REGEX = Regex("""\.txt(\?|#|$)""", RegexOption.IGNORE_CASE)

        /** Labels whose audio is not English, e.g. `Hindi`, `VN-Beta`, `Ukrainian`. */
        private val NON_ENGLISH_SERVER_REGEX = Regex(
            """\b(?:hindi|urdu|tamil|telugu|malayalam|kannada|bengali|punjabi|marathi|vietnamese|vn|ukrainian|""" +
                """russian|french|vostfr|vfq|fr|german|spanish|portuguese|italian|arabic|turkish|indonesian|thai|""" +
                """japanese|korean|chinese|mandarin|cantonese|dutch|polish|swedish|norwegian|danish|finnish|""" +
                """greek|hebrew|czech|hungarian|romanian)\b""",
            RegexOption.IGNORE_CASE,
        )

        /** Labels that still include English audio, e.g. `English`, `Paris (FR&ENG)`, `🇮🇳 🇺🇸`. */
        private val ENGLISH_SERVER_REGEX = Regex(
            """\b(?:english|eng|original|multi|dual)\b|🇺🇸|🇬🇧""",
            RegexOption.IGNORE_CASE,
        )

        /** True when a server label names non-English audio and no English track. */
        private fun isNonEnglishServer(label: String): Boolean = NON_ENGLISH_SERVER_REGEX.containsMatchIn(label) && !ENGLISH_SERVER_REGEX.containsMatchIn(label)
        private const val STREMIO_SUBS_ORIGIN = "https://opensubtitles-v3.strem.io"

        private const val DEFAULT_SEED_TTL_MS = 30_000L
        private const val SEED_MARGIN_MS = 5_000L
        private const val PROBE_TIMEOUT_SECONDS = 8L
        private const val RESOLVE_TIMEOUT_SECONDS = 18L
        private const val SUBTITLE_CACHE_ENTRIES = 8
        private const val SUBTITLE_CACHE_MS = 30_000L
        private const val CONTAINER_SNIFF_BYTES = 32L
        private val MP4_LEADING_BOXES = setOf("ftyp", "styp", "moov", "moof")

        private val NO_CACHE = CacheControl.Builder().noCache().noStore().build()
        private val HEVC_PATH_REGEX = Regex("""/(?:h265|hevc)/""", RegexOption.IGNORE_CASE)
        private val FOUR_K_REGEX = Regex("""\b(?:4k|2160p?)\b""", RegexOption.IGNORE_CASE)
        private val FRAME_SIZE_REGEX = Regex("""(\d{3,5})[xX](\d{3,5})""")
        private val HEIGHT_REGEX = Regex("""\b(2160|1440|1080|720|576|480|360|240)[pP]?\b""")
        private val QUALITY_PAREN_REGEX = Regex("""\s*\([^)]*(?:2160|1080|720|480|360|4K|HD|SD|Master|Ultra|FHD|Direct)[^)]*\)""", RegexOption.IGNORE_CASE)
        private val BRACKET_TAG_REGEX = Regex("""\s*\[[^\]]*\]""")
        private val QUALITY_INLINE_REGEX = Regex("""\b(?:2160|1440|1080|720|480|360)[pP]\b|\b4K\b""", RegexOption.IGNORE_CASE)
        private val MULTI_DOT_SPACE_REGEX = Regex("""[\s·•-]+""")

        private val MVM1_MAGIC = byteArrayOf(109, 118, 109, 49) // "mvm1"

        private val STREMIO_LANG_LABELS = mapOf(
            "eng" to "English",
            "spa" to "Spanish",
            "fre" to "French",
            "fra" to "French",
            "ger" to "German",
            "deu" to "German",
            "ita" to "Italian",
            "por" to "Portuguese",
            "pob" to "Portuguese (BR)",
            "rus" to "Russian",
            "ara" to "Arabic",
            "hin" to "Hindi",
            "jpn" to "Japanese",
            "kor" to "Korean",
            "chi" to "Chinese",
            "zho" to "Chinese",
            "dut" to "Dutch",
            "nld" to "Dutch",
            "pol" to "Polish",
            "tur" to "Turkish",
            "ind" to "Indonesian",
            "vie" to "Vietnamese",
            "tha" to "Thai",
            "tgl" to "Filipino",
            "swe" to "Swedish",
            "nor" to "Norwegian",
            "dan" to "Danish",
            "fin" to "Finnish",
            "ell" to "Greek",
            "gre" to "Greek",
            "heb" to "Hebrew",
            "ces" to "Czech",
            "cze" to "Czech",
            "hun" to "Hungarian",
            "ron" to "Romanian",
            "rum" to "Romanian",
            "ukr" to "Ukrainian",
            "msa" to "Malay",
            "may" to "Malay",
        )

        /**
         * Complete provider catalogue for `movir.lol` (Vidy + MovieBox + Movilax), exposed
         * individually in **Miro Providers** settings.
         */
        private val PROVIDERS = listOf(
            MovirProvider("miami", "Miami", ProviderKind.VIDY, note = "4K/1080p"),
            MovirProvider("boise", "Boise", ProviderKind.VIDY, note = "4K/1080p"),
            MovirProvider("nashville", "Nashville", ProviderKind.VIDY, note = "DASH"),
            MovirProvider("chicago", "Chicago", ProviderKind.VIDY),
            MovirProvider("vegas", "Vegas", ProviderKind.VIDY),
            MovirProvider("reno", "Reno", ProviderKind.VIDY),
            MovirProvider("oakland", "Oakland", ProviderKind.VIDY),
            MovirProvider("seattle", "Seattle", ProviderKind.VIDY),
            MovirProvider("phoenix", "Phoenix", ProviderKind.VIDY, defaultEnabled = false, note = "offline upstream"),
            MovirProvider("moviebox", "MovieBox", ProviderKind.MOVIEBOX, note = "4K MKV / MP4 / HLS"),
            MovirProvider("movilax", "Movilax", ProviderKind.MOVILAX, note = "Direct HLS"),
            MovirProvider("bang", "Bang", ProviderKind.BANG, note = "In-app page"),
            MovirProvider("prime", "Prime", ProviderKind.PRIME, note = "In-app page"),
            MovirProvider("lari", "Lari", ProviderKind.LARI, note = "In-app page"),
            MovirProvider("cinemaos", "Cinemaos", ProviderKind.CINEMAOS, note = "MP4 / HLS"),
            MovirProvider("portland", "Portland", ProviderKind.VIDY),
            MovirProvider("austin", "Austin", ProviderKind.VIDY, qualityFilter = "English", defaultEnabled = false, note = "no video when tested"),
            MovirProvider("dallas", "Dallas", ProviderKind.VIDY, defaultEnabled = false, note = "retired upstream"),
            MovirProvider("munich", "Munich", ProviderKind.VIDY, audioLanguage = "German", queryLanguage = "german", defaultEnabled = false, note = "German audio"),
            MovirProvider("berlin", "Berlin", ProviderKind.VIDY, audioLanguage = "German", defaultEnabled = false, note = "German audio"),
            MovirProvider("paris", "Paris", ProviderKind.VIDY, audioLanguage = "French", defaultEnabled = false, note = "French audio"),
            MovirProvider("delhi", "Delhi", ProviderKind.VIDY, audioLanguage = "Hindi", qualityFilter = "Hindi", defaultEnabled = false, note = "Hindi audio"),
            MovirProvider("cancun", "Cancun", ProviderKind.VIDY, audioLanguage = "Spanish", defaultEnabled = false, note = "Spanish audio"),
        )

        val DEFAULT_PROVIDERS: Set<String> = PROVIDERS
            .filter { it.defaultEnabled }
            .map { it.id }
            .toSet()

        fun providerEntries(): List<String> = PROVIDERS.map { provider ->
            if (provider.note.isNotEmpty()) "${provider.label} (${provider.note})" else provider.label
        }

        fun providerValues(): List<String> = PROVIDERS.map { it.id }

        fun providerRank(label: String): Int = PROVIDERS.indexOfFirst { it.label == label }.takeIf { it >= 0 } ?: PROVIDERS.size

        fun hosters(episodeUrl: String, enabledProviders: Set<String>): List<Hoster> = PROVIDERS
            .filter { it.id in enabledProviders }
            .map { Hoster(hosterUrl = episodeUrl, hosterName = "$SERVER_NAME/${it.label}", internalData = it.id) }

        // ============================== Vidy `mvm1` Cipher ==============================

        private fun mix(value: UInt): UInt {
            var x = value
            x = x xor (x shr 16)
            x *= 2246822507u
            x = x xor (x shr 13)
            x *= 3266489909u
            x = x xor (x shr 16)
            return x
        }

        private fun rotl(value: UInt, shift: Int): UInt {
            val s = shift and 31
            return if (s == 0) value else (value shl s) or (value shr (32 - s))
        }

        private fun fnv1aMixed(seed: String): UInt {
            var h = 2166136261u
            for (i in seed.indices) {
                h = (h xor seed[i].code.toUInt()) * 16777619u
            }
            return mix(h)
        }

        /**
         * Decrypts a base64url-encoded `mvm1` payload from `api.wecollege.net/{city}/sources`.
         */
        internal fun decryptVidyPayload(encoded: String, seed: String, mediaId: UInt): String {
            val cleaned = encoded.trim().trim('"')
                .replace('-', '+')
                .replace('_', '/')
            val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
            val data = padded.decodeBase64()?.toByteArray()
                ?: throw IOException("Invalid Vidy base64 payload")
            if (data.size < MVM1_MAGIC.size) throw IOException("Truncated Vidy payload")

            val table = IntArray(61)
            val present = BooleanArray(61)
            var s = mix(fnv1aMixed(seed) xor mix(mediaId xor 2654435769u))
            for (idx in 0 until 8) {
                val slot = (s % 61u).toInt()
                s = rotl(s + 2654435769u, 7 + (idx and 7))
                table[slot] = (s xor mix(s)).toInt()
                present[slot] = true
                s = mix(s + slot.toUInt())
            }
            var acc = mix(2779096485u xor s)

            var step = 0u
            var pos = 0
            while (pos < data.size) {
                val d = (acc % 61u).toInt()
                val mask = if (present[d]) 0xFFFFFFFFu else 0u
                val sVal = table[d].toUInt() xor (2654435769u * (step + 1u))
                var lv = (acc xor sVal) or (acc and sVal and mask)
                lv = rotl(lv + acc, d and 31) xor rotl(acc, (d * 7) and 31)
                acc = mix(lv + 2654435769u)
                table[d] = acc.toInt()
                present[d] = true
                step++

                data[pos] = (data[pos].toInt() xor (acc and 0xFFu).toInt()).toByte()
                pos++
                if (pos < data.size) {
                    data[pos] = (data[pos].toInt() xor ((acc shr 8) and 0xFFu).toInt()).toByte()
                    pos++
                }
                if (pos < data.size) {
                    data[pos] = (data[pos].toInt() xor ((acc shr 16) and 0xFFu).toInt()).toByte()
                    pos++
                }
                if (pos < data.size) {
                    data[pos] = (data[pos].toInt() xor ((acc shr 24) and 0xFFu).toInt()).toByte()
                    pos++
                }
            }

            for (i in MVM1_MAGIC.indices) {
                if (data[i] != MVM1_MAGIC[i]) {
                    throw IOException("Vidy decrypt failed: bad seed or magic")
                }
            }
            return String(data, MVM1_MAGIC.size, data.size - MVM1_MAGIC.size, Charsets.UTF_8)
        }
    }
}
