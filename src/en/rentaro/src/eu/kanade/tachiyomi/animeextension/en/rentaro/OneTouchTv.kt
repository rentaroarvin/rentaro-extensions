package eu.kanade.tachiyomi.animeextension.en.rentaro

import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * OneTouchTV's public Devcorp API. Its catalogue uses its own slugs, not TMDB ids.
 *
 * Both HLS and DASH can arrive under a `.m3u8` URL, and the same episode can change format or
 * upstream between requests. The manifest body, never its suffix or API hint, selects the parser.
 */
internal class OneTouchTv(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val cacheDir: File = File(System.getProperty("java.io.tmpdir") ?: "."),
    private val challengeClient: () -> OkHttpClient = { client },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val apiHeaders = headers.newBuilder()
        .set("Origin", ORIGIN)
        .set("Referer", "$ORIGIN/")
        .build()
    private val mediaHeaders = headers.newBuilder()
        .set("Accept", "*/*")
        .set("Origin", PLAYER_ORIGIN)
        .set("Referer", "$PLAYER_ORIGIN/")
        .build()

    suspend fun videos(
        title: String,
        year: String,
        season: Int,
        episode: Int,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        if (title.isBlank() || season < 1 || episode < 1) return emptyList()
        val selected = findEpisode(title, year, season, episode, isMovie) ?: return emptyList()
        val identifier = selected.identifier?.takeIf { it.isNotBlank() } ?: return emptyList()
        val result = api<OneTouchSourcesDto>(
            API.toHttpUrl().newBuilder()
                .addPathSegments("web/vod")
                .addPathSegment(identifier)
                .addPathSegment("episode")
                .addPathSegment(selected.sourceId)
                .build(),
        ) ?: return emptyList()
        val subtitles = result.track.orEmpty()
            .filter { it.kind == null || it.kind.equals("captions", true) || it.kind.equals("subtitles", true) }
            .sortedByDescending { it.default }
            .mapNotNull { track ->
                track.file?.toHttpUrlOrNull()?.let { Track(it.toString(), track.name ?: track.code ?: "Unknown") }
            }
            .distinctBy { it.url }
            .take(subLimit.coerceAtLeast(0))

        val sources = result.sources.orEmpty()
            .distinctBy { it.url }
            .filterNot { it.type.equals("webpage", true) }
        if (sources.isEmpty()) return emptyList()

        val verification = AtomicReference<Throwable?>(null)
        val videos = coroutineScope {
            sources.map { source ->
                async(Dispatchers.IO) {
                    try {
                        sourceVideos(source, subtitles)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ProviderVerificationRequired) {
                        verification.compareAndSet(null, e)
                        emptyList()
                    } catch (e: Exception) {
                        if (e.isCloudflareChallengeError()) verification.compareAndSet(null, e)
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
        if (videos.isEmpty()) verification.get()?.let { throw it }
        return videos
    }

    private suspend fun findEpisode(
        title: String,
        year: String,
        season: Int,
        number: Int,
        isMovie: Boolean,
    ): OneTouchEpisodeDto? {
        val wanted = normalise(title)
        val wantedYear = year.take(4).toIntOrNull()
        for (page in 1..MAX_SEARCH_PAGES) {
            val search = API.toHttpUrl().newBuilder()
                .addPathSegments("vod/search")
                .addQueryParameter("page", page.toString())
                .addQueryParameter("keyword", title)
                .build()
            val hits = api<List<OneTouchTitleDto>>(search).orEmpty()
            val candidates = hits.filter { item ->
                val names = listOfNotNull(item.title) + item.otherTitles.orEmpty()
                val candidateYear = item.year?.contentOrNull?.toIntOrNull()
                    ?: item.title?.let { YEAR.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                item.id?.isNotBlank() == true &&
                    item.type?.lowercase(Locale.ROOT) in (if (isMovie) MOVIE_TYPES else SERIES_TYPES) &&
                    names.any { normalise(it) == wanted } &&
                    (isMovie || seasonOf(item.title.orEmpty()) == season) &&
                    (wantedYear == null || candidateYear == null || (!isMovie && season > 1) || abs(candidateYear - wantedYear) <= 1)
            }.sortedByDescending { it.year?.contentOrNull?.toIntOrNull() == wantedYear }

            for (candidate in candidates) {
                val detail = api<OneTouchTitleDto>(
                    API.toHttpUrl().newBuilder()
                        .addPathSegments("web/vod")
                        .addPathSegment(candidate.id!!)
                        .addPathSegment("detail")
                        .build(),
                ) ?: continue
                val episodes = detail.episodes.orEmpty()
                // Match numbers, never array positions: the site lists the latest episode first.
                val selected = if (isMovie) {
                    episodes.singleOrNull()
                } else {
                    episodes.firstOrNull { it.episode?.contentOrNull?.toDoubleOrNull() == number.toDouble() }
                } ?: continue
                return selected.copy(identifier = selected.identifier?.takeIf { it.isNotBlank() } ?: detail.id ?: candidate.id)
            }
            if (hits.size < SEARCH_PAGE_SIZE) break
        }
        return null
    }

    private suspend fun apiBody(url: HttpUrl): String? = try {
        protectedResponse(GET(url, apiHeaders)).use { it.body.string() }
    } catch (_: HttpException) {
        null
    }

    private suspend inline fun <reified T> api(url: HttpUrl): T? {
        val body = apiBody(url) ?: return null
        val envelope = json.decodeFromString<OneTouchResponseDto<T>>(OneTouchCipher.decrypt(body))
        return envelope.result.takeIf { envelope.success }
    }

    private suspend fun protectedResponse(request: Request): Response {
        val response = challengeClient().newCall(request).await()
        if (response.code == 403 || response.code == 503) {
            val body = runCatching { response.peekBody(4096).string() }.getOrDefault("")
            if (response.header("cf-mitigated") == "challenge" ||
                body.contains("challenges.cloudflare.com", true) ||
                body.contains("Just a moment", true) ||
                body.contains("Attention Required! | Cloudflare", true)
            ) {
                response.close()
                throw ProviderVerificationRequired(
                    "$NAME (${request.url.host}) requires browser verification. " +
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

    private suspend fun sourceVideos(source: OneTouchSourceDto, subtitles: List<Track>): List<Video> {
        val url = source.url?.toHttpUrlOrNull() ?: return emptyList()
        val body = try {
            protectedResponse(GET(url, mediaHeaders)).use { response ->
                val head = response.peekBody(MANIFEST_HEAD_BYTES).string().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
                if (!head.startsWith("#EXTM3U") && !head.startsWith("<")) return emptyList()
                response.body.string().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            }
        } catch (_: HttpException) {
            return emptyList()
        }
        return when {
            body.startsWith("#EXTM3U") -> hlsVideosFromBody(url, body, source, subtitles)
            else -> dashVideos(url, body, source, subtitles)
        }
    }

    /** Parse the already-fetched HLS manifest directly so the master playlist is only fetched once. */
    private fun hlsVideosFromBody(
        playlistUrl: HttpUrl,
        body: String,
        source: OneTouchSourceDto,
        subtitles: List<Track>,
    ): List<Video> {
        if (PLAYLIST_SEPARATOR !in body) {
            return listOf(
                Video(
                    videoUrl = playlistUrl.toString(),
                    videoTitle = label(source, "Auto", "HLS", subtitles.size),
                    headers = mediaHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
        val subtitleTracks = subtitles + parseHlsMediaTracks(body, "SUBTITLES", playlistUrl)
        val audioTracks = parseHlsMediaTracks(body, "AUDIO", playlistUrl)
        return body.substringAfter(PLAYLIST_SEPARATOR).split(PLAYLIST_SEPARATOR).mapNotNull { block ->
            val codec = CODECS_REGEX.find(block)?.groupValues?.get(1)
            if (!codec.isNullOrBlank()) {
                val hasVideo = codec.split(',').map(String::trim).any { entry ->
                    VIDEO_CODEC_PREFIXES.any { entry.startsWith(it, ignoreCase = true) }
                }
                if (!hasVideo) return@mapNotNull null
            }
            val quality = RESOLUTION_REGEX.find(block)?.let { match ->
                val width = match.groupValues[1].toIntOrNull() ?: 0
                val height = match.groupValues[2].toIntOrNull() ?: 0
                if (width > 0 && height > 0) "${StreamProbe.heightClass(width, height)}p" else null
            } ?: "Auto"
            val bandwidth = BANDWIDTH_REGEX.find(block)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val rawUri = block.substringAfter('\n', "").lineSequence()
                .map(String::trim)
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return@mapNotNull null
            val resolvedUrl = playlistUrl.resolve(rawUri)?.toString() ?: return@mapNotNull null
            bandwidth to Video(
                videoUrl = resolvedUrl,
                videoTitle = label(source, quality, "HLS", subtitleTracks.size),
                headers = mediaHeaders,
                subtitleTracks = subtitleTracks,
                audioTracks = audioTracks,
            )
        }
            .sortedByDescending { (bandwidth, _) -> bandwidth }
            .map { (_, video) -> video }
    }

    private fun parseHlsMediaTracks(masterPlaylist: String, type: String, baseUrl: HttpUrl): List<Track> {
        return EXT_X_MEDIA_REGEX.findAll(masterPlaylist).mapNotNull { match ->
            val attrs = match.groupValues[1]
            if (MEDIA_TYPE_REGEX.find(attrs)?.groupValues?.get(1) != type) return@mapNotNull null
            val uri = MEDIA_URI_REGEX.find(attrs)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = MEDIA_NAME_REGEX.find(attrs)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                ?: MEDIA_LANGUAGE_REGEX.find(attrs)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val resolved = baseUrl.resolve(uri)?.toString() ?: return@mapNotNull null
            Track(resolved, name)
        }.toList()
    }

    /**
     * Keep the entire MPD, including audio and SegmentTemplates. Treating Representation.text()
     * as a file URL loses segmented DASH. A local `.mpd` also lets extension-based players choose
     * DASH instead of HLS when the upstream URL misleadingly ends in `.m3u8`.
     */
    private fun dashVideos(url: HttpUrl, body: String, source: OneTouchSourceDto, subtitles: List<Track>): List<Video> {
        val document = Jsoup.parse(body, url.toString(), Parser.xmlParser())
        document.outputSettings().prettyPrint(false).syntax(Document.OutputSettings.Syntax.xml)
        val mpd = document.getElementsByTag("MPD").firstOrNull() ?: return emptyList()
        if (mpd.getElementsByTag("ContentProtection").isNotEmpty()) return emptyList()
        val representations = mpd.getElementsByTag("Representation")
        val height = representations.mapNotNull { it.attr("height").toIntOrNull() }.maxOrNull()
        val hevc = representations.any { it.attr("codecs").startsWith("hev1") || it.attr("codecs").startsWith("hvc1") }

        // The cached document has a file: base. Preserve the original HTTP base recursively for
        // relative BaseURLs at MPD, Period, AdaptationSet, and Representation levels.
        if (!resolveDashBaseUrls(mpd, url, isRoot = true)) return emptyList()
        cacheDir.mkdirs()
        pruneCachedManifests()
        val manifest = File.createTempFile(CACHE_PREFIX, ".mpd", cacheDir).apply { writeText(document.outerHtml()) }
        val playable = manifest.toURI().toString()
        return listOf(
            Video(
                videoUrl = playable,
                videoTitle = label(source, height?.let { "${it}p" } ?: "Auto", "DASH", subtitles.size, hevc),
                headers = mediaHeaders,
                subtitleTracks = subtitles,
            ),
        )
    }

    private fun resolveDashBaseUrls(element: Element, inheritedBase: HttpUrl, isRoot: Boolean): Boolean {
        val bases = element.children().filter { it.tagName() == "BaseURL" }
        val nextBase = when {
            bases.isEmpty() -> {
                if (isRoot) element.prependElement("BaseURL").text(inheritedBase.toString())
                inheritedBase
            }
            else -> {
                var firstResolved: HttpUrl? = null
                for (base in bases) {
                    val resolved = inheritedBase.resolve(base.text().trim()) ?: return false
                    base.text(resolved.toString())
                    if (firstResolved == null) firstResolved = resolved
                }
                firstResolved ?: inheritedBase
            }
        }
        for (child in element.children()) {
            if (child.tagName() in DASH_BASE_CONTAINERS) {
                if (!resolveDashBaseUrls(child, nextBase, isRoot = false)) return false
            }
        }
        return true
    }

    private fun pruneCachedManifests() {
        val cutoff = System.currentTimeMillis() - CACHE_TTL_MS
        val cached = cacheDir.listFiles { file -> file.name.startsWith(CACHE_PREFIX) && file.name.endsWith(".mpd") }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
        cached.forEachIndexed { index, file ->
            if (file.lastModified() < cutoff || index >= MAX_CACHED_MANIFESTS) {
                file.delete()
            }
        }
    }

    private fun label(source: OneTouchSourceDto, quality: String, format: String, subCount: Int, hevc: Boolean = false): String = listOfNotNull(
        source.name?.takeIf { it.isNotBlank() }?.let { "$NAME/$it" } ?: NAME,
        quality,
        format,
        "HEVC".takeIf { hevc },
        "$subCount subs".takeIf { subCount > 0 },
    ).joinToString(" · ")

    private fun seasonOf(title: String): Int = SEASON.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    private fun normalise(title: String): String = Normalizer.normalize(title, Normalizer.Form.NFD)
        .replace(MARKS, "")
        .replace(YEAR, " ")
        .replace(SEASON, " ")
        .lowercase(Locale.ROOT)
        .replace("&", " and ")
        .filter { it.isLetterOrDigit() || it.isWhitespace() }
        .replace(WHITESPACE, " ")
        .trim()

    companion object {
        private const val NAME = "Sora"
        private const val ORIGIN = "https://onetouchtv.xyz"
        private const val PLAYER_ORIGIN = "https://s1.devcorp.me"
        private const val API = "https://api3.devcorp.me"
        private const val MAX_SEARCH_PAGES = 3
        private const val SEARCH_PAGE_SIZE = 20
        private const val MANIFEST_HEAD_BYTES = 512L
        private const val CACHE_PREFIX = "rentaro-onetouch-"
        private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L
        private const val MAX_CACHED_MANIFESTS = 20
        private const val PLAYLIST_SEPARATOR = "#EXT-X-STREAM-INF:"
        private val DASH_BASE_CONTAINERS = setOf("Period", "AdaptationSet", "Representation")
        private val VIDEO_CODEC_PREFIXES = listOf(
            "avc1", "avc3", "hev1", "hvc1", "hvc2", "dvh1", "dvhe",
            "vp8", "vp9", "vp09", "av01", "mp4v",
        )
        private val EXT_X_MEDIA_REGEX = Regex("""#EXT-X-MEDIA:([^\r\n]*)""")
        private val MEDIA_TYPE_REGEX = Regex("""\bTYPE=([A-Z-]+)""")
        private val MEDIA_NAME_REGEX = Regex("""\bNAME="([^"]*)"""")
        private val MEDIA_URI_REGEX = Regex("""\bURI="([^"]*)"""")
        private val MEDIA_LANGUAGE_REGEX = Regex("""\bLANGUAGE="([^"]*)"""")
        private val CODECS_REGEX = Regex("""CODECS="([^"]+)"""")
        private val RESOLUTION_REGEX = Regex("""RESOLUTION=(\d+)[xX](\d+)""")
        private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""")
        private val MOVIE_TYPES = setOf("movie")
        private val SERIES_TYPES = setOf("drama", "tv show", "tv series", "series", "anime")
        private val YEAR = Regex("""\(((?:19|20)\d{2})\)""")
        private val SEASON = Regex("""(?i)\b(?:season\s*|s)(\d+)\b""")
        private val MARKS = Regex("""\p{M}+""")
        private val WHITESPACE = Regex("""\s+""")
    }
}
