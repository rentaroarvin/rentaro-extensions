package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.bodyString
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingMapNotNull
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.decodeBase64
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Resolves Rentaro playback through the independent VidLink, Nexus, CineJoy,
 * CineFlix, VidFast and other backend families.
 */
class RentaroExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
    /** Only protected API calls may open the host's Cloudflare WebView; media stays native. */
    private val challengeClient: () -> OkHttpClient = { client },
) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val sora by lazy { OneTouchTv(client, headers, challengeClient = challengeClient) }
    private val aki by lazy { HollyMovieHd(client, headers, challengeClient) }
    private val vidFast by lazy { VidFastClient(client, headers, challengeClient) }
    private val gaia by lazy { Vumeto(client, headers, challengeClient) }
    private val miro by lazy { Movir(client, headers) }

    /** True when the host's Cloudflare interceptor flagged an interactive browser challenge. */
    private fun Throwable.isCloudflareChallengeError(): Boolean {
        var current: Throwable? = this
        val seen = mutableSetOf<Throwable>()
        while (current != null && seen.add(current)) {
            if (current::class.java.simpleName == "CloudflareChallengeException") return true
            current = current.cause
        }
        return false
    }

    /** Give a single-hoster request a useful error without sacrificing other backend results. */
    private suspend fun protectedResponse(request: Request, server: String, allowUnauthorized: Boolean = false): Response {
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
                    "$server (${request.url.host}) requires browser verification. " +
                        "Its protected API is not currently accessible; choose another Rentaro server.",
                )
            }
        }
        if (!response.isSuccessful && !(allowUnauthorized && response.code == 401)) {
            val code = response.code
            response.close()
            throw HttpException(code)
        }
        return response
    }

    /**
     * Resolves every enabled backend and returns the finished list.
     *
     * Kept as the terminal value of [videosFlowFromUrl] so the ordering rules
     * live in one place: a host that cannot collect a flow gets exactly what a
     * host that can would see last.
     */
    @RequiresApi(Build.VERSION_CODES.N)
    suspend fun videosFromUrl(
        path: String,
        title: String,
        year: String,
        imdbId: String,
        enabledServers: Set<String>,
        subLimit: Int,
        qualityPref: String,
        enabledNexusProviders: Set<String> = NEXUS_PROVIDER_DEFAULT,
        enabledCineJoyServers: Set<String> = CINEJOY_SERVER_DEFAULT,
        enabledScreenscapeLanguages: Set<String> = SCREENSCAPE_LANGUAGE_DEFAULT,
        enabledScreenscapeServers: Set<String> = SCREENSCAPE_SERVER_DEFAULT,
        enabledMiroProviders: Set<String> = MIRO_PROVIDER_DEFAULT,
    ): List<Video> = videosFlowFromUrl(
        path,
        title,
        year,
        imdbId,
        enabledServers,
        subLimit,
        qualityPref,
        enabledNexusProviders,
        enabledCineJoyServers,
        enabledScreenscapeLanguages,
        enabledScreenscapeServers,
        enabledMiroProviders,
    ).last()

    /**
     * Resolves every enabled backend, emitting the list again as results arrive.
     * Miro reports each provider separately rather than waiting for the whole family.
     *
     * Backend families are started concurrently and differ enormously in
     * cost. Some make one request while others fan out across selectable upstream
     * servers or encrypted request chains. Waiting for every family before
     * returning anything would withhold usable streams until the slowest enabled
     * path completes.
     *
     * Emissions are cumulative and fully ordered, per the [ProgressiveVideoSource]
     * contract: each one carries every stream found so far, so a collector can
     * treat the latest as the whole list. Ordering is recomputed each time rather
     * than appended, because a backend that lands late still belongs in its
     * catalogue position - but nothing already emitted is ever removed.
     */
    @RequiresApi(Build.VERSION_CODES.N)
    fun videosFlowFromUrl(
        path: String,
        title: String,
        year: String,
        imdbId: String,
        enabledServers: Set<String>,
        subLimit: Int,
        qualityPref: String,
        enabledNexusProviders: Set<String> = NEXUS_PROVIDER_DEFAULT,
        enabledCineJoyServers: Set<String> = CINEJOY_SERVER_DEFAULT,
        enabledScreenscapeLanguages: Set<String> = SCREENSCAPE_LANGUAGE_DEFAULT,
        enabledScreenscapeServers: Set<String> = SCREENSCAPE_SERVER_DEFAULT,
        enabledMiroProviders: Set<String> = MIRO_PROVIDER_DEFAULT,
    ): Flow<List<Video>> = channelFlow {
        val pathParts = path.split("/")
        val isMovie = pathParts.first() == "movie"
        val tmdbId = pathParts[1]
        val seasonId = if (isMovie) "1" else pathParts[2]
        val episodeId = if (isMovie) "1" else pathParts[3]

        val vidLinkEnabled = VIDLINK_NAME in enabledServers
        val nexusEnabled = NEXUS_NAME in enabledServers
        val cineJoyEnabled = CINEJOY_NAME in enabledServers
        val cineFlixEnabled = CINEFLIX_NAME in enabledServers
        val vidFastEnabled = VIDFAST_NAME in enabledServers
        val screenscapeEnabled = SCREENSCAPE_NAME in enabledServers
        val kissEnabled = KISS_NAME in enabledServers
        val kotoEnabled = KOTO_NAME in enabledServers
        val haruEnabled = HARU_NAME in enabledServers
        val fluxEnabled = FLUX_NAME in enabledServers
        val soraEnabled = SORA_NAME in enabledServers
        val akiEnabled = AKI_NAME in enabledServers
        val ishiEnabled = ISHI_NAME in enabledServers
        val gaiaEnabled = GAIA_NAME in enabledServers
        val miroEnabled = MIRO_NAME in enabledServers

        // Emitted even when nothing is enabled: the contract asks for at least
        // one emission so the host can tell "none found" from "still working".
        if (!vidLinkEnabled && !nexusEnabled && !cineJoyEnabled &&
            !cineFlixEnabled && !vidFastEnabled && !screenscapeEnabled && !kissEnabled &&
            !kotoEnabled && !haruEnabled && !fluxEnabled && !soraEnabled && !akiEnabled &&
            !ishiEnabled && !gaiaEnabled && !miroEnabled
        ) {
            send(emptyList())
            return@channelFlow
        }

        val found = mutableListOf<Video>()
        val seenMiroUrls = mutableSetOf<String>()
        val lock = Mutex()
        var published = false

        suspend fun publish(batch: List<Video>, fromMiro: Boolean = false) {
            if (batch.isEmpty()) return
            lock.withLock {
                val newVideos = if (fromMiro) batch.filter { seenMiroUrls.add(it.videoUrl) } else batch
                if (newVideos.isEmpty()) return@withLock
                found += newVideos
                published = true
                send(orderVideos(found, qualityPref))
            }
        }

        // Servers *within* a backend are already resolved in parallel; these
        // family tasks run concurrently and report independently.
        val resolvers: List<suspend () -> List<Video>> = listOf(
            // VidLink is independent from the other backend families.
            //
            // Only IOException is absorbed here. A blanket catch previously hid a
            // NoSuchFieldError thrown during token class-init on older devices,
            // so the server silently vanished instead of surfacing the fault.
            {
                if (!vidLinkEnabled) {
                    emptyList()
                } else {
                    try {
                        vidLinkVideos(tmdbId, seasonId, episodeId, isMovie, subLimit)
                    } catch (_: IOException) {
                        emptyList()
                    }
                }
            },
            // Nexus is an independent backend with its own encrypted API.
            {
                if (!nexusEnabled) {
                    emptyList()
                } else {
                    try {
                        nexusVideos(tmdbId, imdbId, seasonId, episodeId, isMovie, enabledNexusProviders)
                    } catch (_: IOException) {
                        emptyList()
                    }
                }
            },
            // CineJoy is an independent backend, reached through its own
            // encrypt/decrypt chain. Usually the slowest, which is the whole
            // reason the others are not made to wait for it.
            {
                if (!cineJoyEnabled) {
                    emptyList()
                } else {
                    try {
                        cineJoyVideos(
                            title,
                            year,
                            imdbId,
                            tmdbId,
                            seasonId,
                            episodeId,
                            isMovie,
                            enabledCineJoyServers,
                            subLimit,
                        )
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
            // CineFlix is an independent backend, and the cheapest: plain
            // JSON both ways, with a proof of work solved in-process.
            {
                if (!cineFlixEnabled) {
                    emptyList()
                } else {
                    try {
                        cineFlixVideos(title, year, seasonId, episodeId, isMovie, subLimit)
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
            // VidFast resolves natively through its v3 ECDH/ECDSA/AES-GCM protection handshake.
            {
                if (!vidFastEnabled) {
                    emptyList()
                } else {
                    try {
                        vidFastVideos(
                            tmdbId,
                            seasonId,
                            episodeId,
                            isMovie,
                            subLimit,
                        )
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
            // Screenscape is an independent aggregate behind its own encrypted API.
            {
                if (!screenscapeEnabled) {
                    emptyList()
                } else {
                    try {
                        screenscapeVideos(
                            tmdbId,
                            seasonId,
                            episodeId,
                            isMovie,
                            enabledScreenscapeLanguages,
                            enabledScreenscapeServers,
                        )
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
            // KissKH has no TMDB ids, so it is matched by title and season before anything plays.
            {
                if (!kissEnabled) {
                    emptyList()
                } else {
                    try {
                        kissVideos(title, year, seasonId, episodeId, isMovie, subLimit)
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
            // Anikoto is anime only and has its own ids, so it too is matched by title first.
            {
                if (!kotoEnabled) {
                    emptyList()
                } else {
                    try {
                        kotoVideos(tmdbId, title, year, seasonId, episodeId, isMovie, subLimit)
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
            // Videasy and VidSrc.to share one player; it takes several requests to reach a stream, so it
            // runs alongside the others rather than in front of them.
            {
                if (!haruEnabled) {
                    emptyList()
                } else {
                    try {
                        haruVideos(tmdbId, seasonId, episodeId, isMovie, subLimit)
                    } catch (_: IOException) {
                        emptyList()
                    }
                }
            },
            // ZxcStream's current main player is VidStuck, not its retired Alatreon integration.
            {
                if (!fluxEnabled) {
                    emptyList()
                } else {
                    try {
                        fluxVideos(tmdbId, title, year, seasonId, episodeId, isMovie, subLimit)
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
            // OneTouchTV matches its own catalogue by title and season, then decodes Devcorp's
            // metadata. The returned manifest, not the often-misleading URL suffix, selects HLS/DASH.
            {
                if (!soraEnabled) {
                    emptyList()
                } else {
                    try {
                        sora.videos(
                            title,
                            year,
                            seasonId.toIntOrNull() ?: 1,
                            episodeId.toIntOrNull() ?: 1,
                            isMovie,
                            subLimit,
                        )
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
            // HollyMovieHD matches its WordPress catalogue, then follows the page nonce and
            // GoodStream's guest CSRF source lookup without decoding or forging its opaque links.
            {
                if (!akiEnabled) {
                    emptyList()
                } else {
                    try {
                        akiVideos(tmdbId, title, year, imdbId, seasonId, episodeId, isMovie, subLimit)
                    } catch (_: IOException) {
                        emptyList()
                    }
                }
            },
            // Vidrock answers by TMDB id alone, with each stream URL sealed under a key in its player.
            {
                if (!ishiEnabled) {
                    emptyList()
                } else {
                    try {
                        ishiVideos(tmdbId, seasonId, episodeId, isMovie, subLimit)
                    } catch (_: IOException) {
                        emptyList()
                    }
                }
            },
            // Vumeto resolves direct external streams by TMDB id using its embed session token.
            {
                if (!gaiaEnabled) {
                    emptyList()
                } else {
                    try {
                        gaia.videos(tmdbId, seasonId, episodeId, isMovie, subLimit)
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) throw e
                        emptyList()
                    }
                }
            },
        )

        val miroJob = if (miroEnabled) {
            launch {
                try {
                    miro.resolveProviders(
                        tmdbId = tmdbId,
                        title = title,
                        year = year,
                        imdbId = imdbId,
                        seasonId = seasonId,
                        episodeId = episodeId,
                        isMovie = isMovie,
                        enabledProviders = enabledMiroProviders,
                        subLimit = subLimit,
                    ) { batch ->
                        publish(withResolutions(batch), fromMiro = true)
                    }
                } catch (e: ProviderUnavailable) {
                    if (enabledServers.size == 1) throw e
                }
            }
        } else {
            null
        }

        // Publish inside each child rather than awaiting the resolver list in catalogue order.
        // Awaiting Orion first created head-of-line blocking: a finished Dave or Jay result sat
        // hidden until every earlier entry had been collected, after which several batches were
        // emitted back-to-back and appeared to arrive together.
        //
        // Each resolver absorbs IOException itself, but an error status (HttpException) or a
        // reply that is not the JSON expected (SerializationException) is neither, so it escaped
        // and cancelled every other backend with it: on 11 October 2026 one 403 left Fight Club
        // with no videos at all. Both are the server's answer rather than a fault here, so they
        // now cost only their own backend.
        resolvers
            .map { resolver ->
                launch {
                    val batch = try {
                        resolver()
                    } catch (_: HttpException) {
                        emptyList()
                    } catch (_: SerializationException) {
                        emptyList()
                    } catch (e: IOException) {
                        if (enabledServers.size == 1 && e.isCloudflareChallengeError()) throw e
                        emptyList()
                    } catch (e: ProviderUnavailable) {
                        // A hoster request should explain the required user action. The
                        // aggregate flow must still publish every other working backend.
                        if (enabledServers.size == 1) throw e
                        emptyList()
                    }
                    publish(withResolutions(batch))
                }
            }
            .joinAll()
        miroJob?.join()

        if (!published) send(emptyList())
    }

    /**
     * Gives each row whose label names no height the one its stream has, and drops the rows
     * whose stream is gone. Done before publishing because an emitted row is never withdrawn.
     *
     * A source with a single rendition - every KissKH episode, StremFx's one MKV, XDrop's MP4 -
     * has no other quality to offer, so "Auto" is replaced rather than expanded: "Kiss · Auto"
     * becomes "Kiss · 720p". A row is dropped only on proof (an error status or a host that no
     * longer resolves); a slow or unreadable stream normally keeps its row as it was.
     * Astra is checked even when its label already advertises a height. A local TLS or timeout
     * failure is not proof that the host app's player cannot read a stream.
     */
    private suspend fun withResolutions(videos: List<Video>): List<Video> = videos.parallelMapNotNull { video ->
        // These upstreams can advertise a perfectly plausible height for a dead segment.
        val needsValidation = video.videoTitle.startsWith("$ISHI_NAME/Astra ")
        if (labelHasHeight(video.videoTitle) && !needsValidation) return@parallelMapNotNull video
        val url = video.videoUrl
        // OneTouchTV caches misnamed DASH manifests with a .mpd extension for the player.
        // Their representations have already been inspected; an HTTP probe cannot read file:.
        if (url.startsWith("file:")) return@parallelMapNotNull video
        val lower = "${url.lowercase()} ${video.videoTitle.lowercase()}"
        val adaptive = ".m3u8" in lower || ".mpd" in lower || " hls" in lower || " dash" in lower
        when (val result = StreamProbe.probe(streamProbeClient, url, video.headers ?: headers, range = !adaptive)) {
            is StreamProbe.Resolution -> {
                val height = StreamProbe.heightClass(result.width, result.height)
                Video(
                    videoUrl = video.videoUrl,
                    videoTitle = labelWithHeight(video.videoTitle, if (height >= 2160) "4K" else "${height}p"),
                    headers = video.headers,
                    subtitleTracks = video.subtitleTracks,
                    audioTracks = video.audioTracks,
                )
            }
            StreamProbe.Gone -> null
            StreamProbe.Unknown -> video
        }
    }

    private val streamProbeClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(STREAM_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
    }

    /**
     * Whether any segment after the server names a height. The server segment is skipped
     * because names such as "Art/4k-bk" read as one.
     */
    private fun labelHasHeight(label: String): Boolean = label.split(" · ").drop(1).any { part ->
        LABEL_HEIGHT_REGEX.containsMatchIn(part) || part.equals("4K", ignoreCase = true)
    }

    /** [label] without the height segments after its server name. */
    private fun labelWithoutHeight(label: String): String = label.split(" · ")
        .filterIndexed { index, part -> index == 0 || !(LABEL_HEIGHT_REGEX.matches(part) || part.equals("4K", ignoreCase = true)) }
        .joinToString(" · ")

    /** Replaces an "Auto" segment with [height], or puts it straight after the server name. */
    private fun labelWithHeight(label: String, height: String): String {
        val parts = label.split(" · ").toMutableList()
        val auto = parts.indexOfFirst { it.equals("Auto", ignoreCase = true) }
        if (auto > 0) parts[auto] = height else parts.add(minOf(1, parts.size), height)
        return parts.joinToString(" · ")
    }

    /**
     * Groups by server, best quality first inside each group.
     *
     * Every label is built as "<server> · <detail>…", so the leading segment
     * identifies the group. Server order follows the catalogue rather than the
     * alphabet, which keeps a preferred server near the top instead of scattering
     * one server's entries through the list. Preferred Quality then orders
     * entries within a group, not across the whole list.
     */
    private fun orderVideos(videos: List<Video>, qualityPref: String): List<Video> {
        val serverRank = SERVER_ORDER_HINT.withIndex().associate { (index, name) -> name to index }
        val preferredHeight = extractQualityValue(qualityPref).takeIf { it > 0 }

        return videos
            .groupBy { videoServerName(it.videoTitle) }
            .toList()
            .sortedWith(
                compareBy<Pair<String, List<Video>>> { (server, _) ->
                    // Rank providers by their base server so the family stays together.
                    serverRank[server.substringBefore('/')] ?: serverRank.size
                }.thenBy { (server, _) ->
                    if (server.startsWith("$MIRO_NAME/")) {
                        Movir.providerRank(server.substringAfter('/').substringBefore('/'))
                    } else {
                        0
                    }
                },
            )
            .flatMap { (_, group) ->
                group.sortedWith(
                    compareByDescending<Video> { video ->
                        val height = extractQualityValue(video.videoTitle)
                        if (preferredHeight != null) {
                            height == preferredHeight
                        } else {
                            video.videoTitle.substringAfter(" · ", video.videoTitle)
                                .contains(qualityPref, ignoreCase = true)
                        }
                    }.thenByDescending {
                        extractQualityValue(it.videoTitle)
                    },
                )
            }
    }

    /**
     * The leading segment of a video label, which every builder sets to the
     * server that produced the entry. Art keeps its "Art/<provider>" form so
     * each provider groups separately while staying next to its siblings.
     */
    private fun videoServerName(label: String): String = label.substringBefore(" · ").trim()

    /**
     * VidLink resolves in one signed request: no seed, no external decryption.
     * Responses are either a per-quality map of progressive MP4s or a single
     * adaptive HLS playlist, and `null` means the title simply isn't carried.
     */
    private suspend fun vidLinkVideos(
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        val expiry = System.currentTimeMillis() / 1000 + VIDLINK_TOKEN_TTL_SECONDS
        val token = VidLinkToken.create(tmdbId, expiry)

        val url = VIDLINK_API_BASE.toHttpUrl().newBuilder().apply {
            addPathSegments("api/b")
            addPathSegment(if (isMovie) "movie" else "tv")
            addPathSegment(token)
            if (!isMovie) {
                addPathSegment(seasonId)
                addPathSegment(episodeId)
            }
            addQueryParameter("multiLang", "0")
        }.build()

        val apiHeaders = headers.newBuilder()
            .set("Referer", "$VIDLINK_ORIGIN/")
            .set("Origin", VIDLINK_ORIGIN)
            // Matches the player's playback environment hint: steers the API toward
            // playable DASH/HLS responses (with signed cookies when required) and
            // guards against unusable progressive redirects such as fzmovies.cms.
            .set("X-Playback-Environment", VIDLINK_PLAYBACK_ENV)
            .build()

        val body = client.newCall(GET(url.toString(), apiHeaders))
            .awaitSuccess()
            .bodyString()
            .trim()

        // The API answers a literal `null` for titles it has no source for.
        if (body.isEmpty() || body == "null") return emptyList()

        val stream = body.parseAs<VidLinkResponseDto>().stream ?: return emptyList()

        val subtitles = stream.captions
            .mapNotNull { caption ->
                val subUrl = caption.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Track(subUrl, caption.language?.takeIf { it.isNotBlank() } ?: "Unknown")
            }
            .distinctBy { it.url }
            .sortedByDescending {
                it.lang.startsWith("English", ignoreCase = true) || it.lang.equals("en", ignoreCase = true)
            }
            .take(subLimit.coerceAtLeast(0))

        // The CDN authorises by signed CloudFront cookie, not by Referer: the
        // manifest and every segment 403 without it. Header names are copied
        // verbatim from the response so a future addition is picked up too.
        val streamHeaders = headers.newBuilder().apply {
            stream.playlistHeaders.orEmpty().forEach { (name, value) ->
                set(name, value)
            }
        }.build()

        stream.playlist?.takeIf { it.isNotBlank() }?.let { playlist ->
            val meta = stream.playbackMetadata
            val isDash = stream.type.equals("dash", ignoreCase = true) ||
                meta?.format.equals("DASH", ignoreCase = true) ||
                playlist.endsWith(".mpd", ignoreCase = true)

            // PlaylistUtils parses HLS only; a DASH manifest is handed to the
            // player whole, which resolves its own representations. Leave the
            // height unset so [withResolutions] reads the MPD itself: the API's
            // `playbackMetadata.resolutions` advertises 1080p for 480p-only TV,
            // anime and K-Drama manifests.
            if (isDash) {
                return listOf(
                    Video(
                        videoUrl = playlist,
                        videoTitle = vidLinkLabel("Auto", playlist, subtitles.size, meta?.codecName),
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }

            val expanded = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = playlist,
                    videoNameGen = { quality ->
                        vidLinkLabel(quality, playlist, subtitles.size)
                    },
                    subtitleList = subtitles,
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                )
            }.getOrDefault(emptyList())

            return expanded.ifEmpty {
                listOf(
                    Video(
                        videoUrl = playlist,
                        videoTitle = vidLinkLabel("Auto", playlist, subtitles.size),
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }

        // Progressive files: each quality is directly playable, so there is no
        // playlist to expand. The signed CDN URLs reject a Referer/Origin with 429
        // and a browser user agent with 428, so only the per-file headers the API
        // supplies are sent; the older filmboom host still wants the player origin.
        return stream.qualities.orEmpty()
            .mapNotNull { (label, entry) ->
                val videoUrl = entry.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val quality = if (label.all(Char::isDigit)) "${label}p" else label
                val host = videoUrl.toHttpUrlOrNull()?.host
                val isFilmboom = host != null &&
                    (host.equals(VIDLINK_CDN_HOST, ignoreCase = true) || host.endsWith(".$VIDLINK_CDN_HOST", ignoreCase = true))
                val entryHeaders = if (isFilmboom) {
                    headers.newBuilder()
                        .set("Referer", "$VIDLINK_CDN_ORIGIN/")
                        .set("Origin", VIDLINK_CDN_ORIGIN)
                        .build()
                } else {
                    Headers.Builder().apply {
                        entry.headers.forEach { (name, value) -> set(name, value) }
                        // The player appends its own browser User-Agent after these headers, and
                        // the CDN reads only the first one; a Mozilla agent gets 428.
                        if (get("User-Agent") == null) set("User-Agent", VIDLINK_PROGRESSIVE_UA)
                    }.build()
                }
                Video(
                    videoUrl = videoUrl,
                    videoTitle = vidLinkLabel(quality, videoUrl, subtitles.size, entry.codecName),
                    headers = entryHeaders,
                    subtitleTracks = subtitles,
                )
            }
            .sortedByDescending { extractQualityValue(it.videoTitle) }
    }

    private fun vidLinkLabel(
        quality: String,
        url: String,
        subCount: Int,
        codec: String? = null,
    ): String {
        val parts = mutableListOf(VIDLINK_NAME, quality)
        val lower = url.lowercase()
        when {
            ".mpd" in lower -> parts += "DASH"
            ".m3u8" in lower -> parts += "HLS"
            ".mp4" in lower -> parts += "MP4"
            ".mkv" in lower -> parts += "MKV"
        }
        // HEVC needs hardware support; label it so a failure to play is
        // attributable rather than mysterious.
        if (codec != null && HEVC_NAMES.any { codec.equals(it, ignoreCase = true) }) {
            parts += "HEVC"
        }
        if (subCount > 0) parts += "$subCount subs"
        return parts.joinToString(" · ")
    }

    // ======================= CineJoy (Jay) backend =======================

    /**
     * CineJoy is an independent backend. One call per server:
     * `POST api.wing.st/g` carrying a sealed body, answering ciphertext.
     *
     * The site assembles that body in a WASM module, which is why this used to
     * go through enc-dec.app. The construction underneath is standard, though —
     * P-256 ECDH, HKDF-SHA256, AES-256-GCM — so [CineJoyCipher] seals and opens
     * in-process and no external service is involved.
     *
     * Each upstream server is a separate chain, so they are resolved
     * concurrently and one failing cannot lose the others.
     */
    private suspend fun cineJoyVideos(
        title: String,
        year: String,
        imdbId: String,
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        enabledServers: Set<String>,
        subLimit: Int,
    ): List<Video> {
        if (enabledServers.isEmpty()) return emptyList()

        // The current site fetches subtitles from a separate plain-JSON service rather than
        // returning them inside every encrypted provider response. Read it once per episode,
        // not once per selected provider.
        val subtitles = cineJoySubtitles(
            tmdbId = tmdbId,
            seasonId = seasonId,
            episodeId = episodeId,
            isMovie = isMovie,
            subLimit = subLimit,
        )

        val challenge = AtomicReference<Throwable?>(null)
        val videos = CINEJOY_SERVERS.filter { it in enabledServers }.parallelCatchingFlatMap { server ->
            try {
                cineJoyVideosForServer(
                    server,
                    title,
                    year,
                    imdbId,
                    tmdbId,
                    seasonId,
                    episodeId,
                    isMovie,
                    subtitles,
                    subLimit,
                )
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                throw e
            } catch (e: ProviderVerificationRequired) {
                challenge.compareAndSet(null, e)
                throw e
            }
        }
        if (videos.isEmpty()) challenge.get()?.let { throw it }
        return videos
    }

    private suspend fun cineJoyVideosForServer(
        server: String,
        title: String,
        year: String,
        imdbId: String,
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        externalSubtitles: List<Track>,
        subLimit: Int,
    ): List<Video> {
        // The query the backend expects, as the site's own player sends it. The
        // path segment is `series` rather than `tv`; every other spelling 404s.
        val query = buildJsonObject {
            put("path", "/$server/${if (isMovie) "movie" else "series"}")
            putJsonObject("payload") {
                put("tmdb", tmdbId)
                put("imdb", imdbId)
                put("year", year)
                put("title", title)
                if (!isMovie) {
                    put("season", seasonId)
                    put("episode", episodeId)
                }
            }
        }.toString()

        // Null only if the platform lacks P-256 or AES-GCM, which no supported
        // Android release does.
        val sealed = CineJoyCipher.seal(query) ?: return emptyList()

        // The captured browser request sends the binary body as text/plain and carries no
        // Origin or Referer. The API rejects the retired shegu.st key/domain with 404.
        val siteHeaders = headers
        val encrypted = try {
            protectedResponse(
                POST(
                    CINEJOY_UPSTREAM_URL,
                    siteHeaders,
                    sealed.body.toRequestBody(CINEJOY_REQUEST_MEDIA_TYPE),
                ),
                CINEJOY_NAME,
            ).use { it.body.bytes() }
        } catch (e: HttpException) {
            if (e.code == 404) return emptyList()
            throw e
        }
        if (encrypted.isEmpty()) return emptyList()

        // Null means the reply failed authentication (truncated body or rotated server key),
        // distinct from a clean "no stream" reply.
        val plaintext = sealed.open(encrypted)
            ?: throw IOException("$CINEJOY_NAME/$server decryption failed")
        val dec = plaintext.parseAs<CineJoyDecResultDto>()

        // A server with no match for the title reports it by omitting `stream`
        // rather than by status code.
        val streams = dec.data?.stream.orEmpty()
        if (streams.isEmpty()) return emptyList()

        return streams.flatMap { stream ->
            cineJoyVideosForStream(server, stream, externalSubtitles, subLimit)
        }
    }

    internal suspend fun cineJoyVideosForStream(
        server: String,
        stream: CineJoyStreamDto,
        externalSubtitles: List<Track>,
        subLimit: Int,
    ): List<Video> {
        val subtitles = (
            stream.captions
                .mapNotNull { caption ->
                    val url = caption.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Track(
                        subtitleHintedUrl(url, caption.type, caption.display),
                        caption.display ?: caption.language ?: "Unknown",
                    )
                } +
                externalSubtitles
            )
            .distinctBy { it.url }
            .take(subLimit.coerceAtLeast(0))

        // The browser fetches every stream cross-site from cinejoy.pk, and two CDNs now enforce
        // it: Solara (cheaptruckrepairs.cc) 403s the master, variants and segments without the
        // site Origin/Referer, and Nebula (bright67.online) 404s the init/segments of some titles
        // without the Origin. Lisbon accepts the same headers, so they apply to every stream.
        val streamHeaders = headers.newBuilder()
            .set("Referer", "$CINEJOY_ORIGIN/")
            .set("Origin", CINEJOY_ORIGIN)
            .build()

        // Only an absolute URL is usable. A placeholder label from an upstream provider would
        // otherwise reach the player as an unresolvable host.
        stream.playlist?.takeIf { it.startsWith("http") }?.let { playlist ->
            // Master playlists here carry up to 2160p plus several audio
            // renditions, so they are expanded: handed over whole the player
            // would offer one unselectable rendition.
            val (masterContentType, expanded) = try {
                client.newCall(GET(playlist, streamHeaders)).await().use { response ->
                    response.header("Content-Type") to playlistUtils.extractFromHls(
                        response = response,
                        playlistUrl = playlist,
                        headers = streamHeaders,
                        videoNameGen = { variant ->
                            cineJoyLabel(server, stream.id, variant, playlist, subtitles.size)
                        },
                        subtitleList = subtitles,
                    )
                }
            } catch (_: IOException) {
                null to emptyList()
            }

            // A non-.m3u8 master can list a dead rendition alongside playable ones. Don't let
            // the highest-bitrate variant decide whether the entire server is shown.
            val masterPath = playlist.substringBefore('#').substringBefore('?')
            val playable = if (!masterPath.endsWith(".m3u8", ignoreCase = true)) {
                expanded.parallelMapNotNull { video ->
                    video.takeIf { it.videoUrl == playlist || cineJoyVariantPlayable(it.videoUrl, streamHeaders) }
                }
            } else {
                expanded
            }
            if (playable.isEmpty() && expanded.isNotEmpty()) return emptyList()

            if (shouldKeepMasterPlaylist(playlist, masterContentType, playable)) {
                val top = playable.first()
                return listOf(
                    Video(
                        videoUrl = hlsHintedUrl(playlist) ?: playlist,
                        videoTitle = top.videoTitle,
                        headers = top.headers ?: streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }

            // Players that pick a parser from the URL rather than the response
            // get it wrong when a variant URL has no HLS extension, such as a
            // bare "/m3u8?=<token>" route. A "#.m3u8" fragment makes the URL
            // self-describing without altering the request, since a fragment is
            // never sent to the server and relative segment URIs still resolve
            // against the same base.
            return playable.map { video ->
                val hinted = hlsHintedUrl(video.videoUrl)
                if (hinted == null) {
                    video
                } else {
                    Video(
                        videoUrl = hinted,
                        videoTitle = video.videoTitle,
                        headers = video.headers,
                        subtitleTracks = video.subtitleTracks,
                        audioTracks = video.audioTracks,
                    )
                }
            }.ifEmpty {
                listOf(
                    Video(
                        videoUrl = hlsHintedUrl(playlist) ?: playlist,
                        videoTitle = cineJoyLabel(server, stream.id, "Auto", playlist, subtitles.size),
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }

        // Progressive entries advertise a quality map, but the live API returns
        // a slug there ("redeflix-720p") rather than a URL. Anything that is not
        // an absolute URL would fail in the player, so it is dropped here.
        return stream.qualities.orEmpty().mapNotNull { (label, entry) ->
            val videoUrl = entry.url?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val quality = if (label.all(Char::isDigit)) "${label}p" else label
            Video(
                videoUrl = videoUrl,
                videoTitle = cineJoyLabel(server, stream.id, quality, videoUrl, subtitles.size),
                headers = streamHeaders,
                subtitleTracks = subtitles,
            )
        }
    }

    private suspend fun cineJoyVariantPlayable(variantUrl: String, streamHeaders: Headers): Boolean = try {
        mediaProbeClient.newCall(GET(variantUrl, streamHeaders)).await().use { response ->
            if (!response.isSuccessful) return@use false
            val head = response.peekBody(HLS_HEAD_BYTES).string().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            head.startsWith("#EXTM3U")
        }
    } catch (_: IOException) {
        true
    }

    /**
     * Subtitle tracks from the current CineJoy subtitle service.
     *
     * The supplied capture showed the movie shape as
     * `?type=movie&tmdb=<id>`. Television adds season and episode, matching the site's current
     * route model. Failure is non-fatal: video playback is still useful without an external
     * subtitle catalogue.
     */
    private suspend fun cineJoySubtitles(
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Track> {
        if (subLimit <= 0) return emptyList()

        val url = CINEJOY_SUBTITLES_URL.toHttpUrl().newBuilder().apply {
            addQueryParameter("type", if (isMovie) "movie" else "tv")
            addQueryParameter("tmdb", tmdbId)
            if (!isMovie) {
                addQueryParameter("season", seasonId)
                addQueryParameter("episode", episodeId)
            }
        }.build()

        return runCatching {
            client.newCall(GET(url, headers))
                .awaitSuccess()
                .parseAs<CineJoySubtitleResponseDto>()
                .subtitles
                .mapNotNull { subtitle ->
                    val file = subtitle.url?.takeIf { it.isNotBlank() }
                        ?: return@mapNotNull null
                    Track(
                        subtitleHintedUrl(file, subtitle.type, subtitle.display),
                        subtitle.display ?: subtitle.language ?: "Unknown",
                    )
                }
                .sortedBy { track ->
                    if (track.lang.startsWith("English", ignoreCase = true) ||
                        track.lang.equals("en", ignoreCase = true)
                    ) {
                        0
                    } else {
                        1
                    }
                }
                .take(subLimit)
        }.getOrDefault(emptyList())
    }

    /**
     * Makes an extensionless subtitle URL self-describing without changing its request.
     *
     * Wing returns SubRip from bare `/sub/<token>` URLs. Players choose WebVTT for those URLs,
     * leaving the track selectable but unable to parse any cue. A URL fragment is local to the
     * player and is never sent to the server, so `#.srt` safely selects the correct parser.
     */
    private fun subtitleHintedUrl(url: String, type: String?, display: String?): String {
        if (url.isBlank() || "#" in url) return url

        val path = url.substringBefore("?")
        if (CINEJOY_SUBTITLE_FORMATS.any { path.endsWith(".$it", ignoreCase = true) }) {
            return url
        }

        val declared = type?.trim()?.removePrefix(".")?.lowercase()
        val displayed = display?.substringAfterLast(".", "")?.lowercase()
        val format = when {
            declared in CINEJOY_SUBTITLE_FORMATS -> declared
            displayed in CINEJOY_SUBTITLE_FORMATS -> displayed
            else -> null
        }

        return format?.let { "$url#.$it" } ?: url
    }

    /**
     * Appends a `#.m3u8` fragment to a media-playlist URL that does not already
     * look like HLS, or returns null when the URL needs no help.
     *
     * The fragment is a client-side hint only - it is never transmitted - so it
     * cannot change what the CDN returns, and relative segment URIs continue to
     * resolve against the same base.
     */
    private fun hlsHintedUrl(url: String): String? {
        if (url.isBlank() || '#' in url) return null
        val path = url.substringBefore('?').substringBefore('#')
        if (path.endsWith(".m3u8", ignoreCase = true)) return null
        if (path.endsWith(".mpd", ignoreCase = true)) return null
        return "$url#.m3u8"
    }

    /**
     * Returns true when a master playlist should be handed to the player whole instead of expanded:
     *
     * - FFmpeg/mpv's HLS probe ignores `#fragment` and rejects variant or external audio URLs that
     *   carry a non-HLS extension (such as Nebula's `playlist.jpg` served as `image/jpeg`), whereas
     *   opening the `.m3u8` master directly lets the HLS demuxer read those sub-playlists natively.
     * - A single-variant master with separate `#EXT-X-MEDIA:TYPE=AUDIO` tracks (such as Flux's
     *   Milky Way per-resolution masters or Jay's Light) gains no extra quality rows from expansion,
     *   while splitting tears audio tracks out into separate external loads.
     */
    internal fun shouldKeepMasterPlaylist(
        masterUrl: String,
        masterContentType: String?,
        variants: List<Video>,
    ): Boolean {
        if (variants.isEmpty()) return false
        val masterPath = masterUrl.substringBefore('#').substringBefore('?')
        val masterIsNativeHls = masterPath.endsWith(".m3u8", ignoreCase = true) ||
            masterContentType.orEmpty().contains("mpegurl", ignoreCase = true)
        if (!masterIsNativeHls) return false
        val singleWithAudio = variants.size == 1 && variants.first().audioTracks.isNotEmpty()
        val disguisedChild = variants.any { video ->
            hasDisguisedHlsExtension(video.videoUrl) ||
                video.audioTracks.any { track -> hasDisguisedHlsExtension(track.url) }
        }
        return singleWithAudio || disguisedChild
    }

    private fun hasDisguisedHlsExtension(url: String): Boolean {
        val path = url.substringBefore('#').substringBefore('?')
        val lastSegment = path.substringAfterLast('/')
        val ext = lastSegment.substringAfterLast('.', "").lowercase()
        return ext in DISGUISED_HLS_EXTENSIONS
    }

    /**
     * Builds a picker label, e.g. `Jay/Lisbon · 1080p · HLS · 2 subs`.
     *
     * The upstream stream id is only included when it adds something: every
     * adaptive entry calls itself "primary", which would repeat in every row.
     */
    private fun cineJoyLabel(
        server: String,
        streamId: String?,
        quality: String,
        url: String,
        subCount: Int,
    ): String {
        val parts = mutableListOf("$CINEJOY_NAME/$server")
        streamId
            ?.takeIf { it.isNotBlank() && !it.equals("primary", ignoreCase = true) }
            ?.let { parts += it }
        parts += quality
        // The container comes from the URL; `quality` is a resolution such as
        // "1080p" and never carries an extension.
        val lower = url.lowercase()
        when {
            ".mpd" in lower -> parts += "DASH"
            ".m3u8" in lower -> parts += "HLS"
            ".mp4" in lower -> parts += "MP4"
            ".mkv" in lower -> parts += "MKV"
        }
        if (subCount > 0) parts += "$subCount subs"
        return parts.joinToString(" · ")
    }

    // CineFlix sits behind Cloudflare, so requests go through the host's
    // challenge-aware client and inherit its User-Agent and shared cookie store.
    private fun cineFlixHeaders(): Headers = headers.newBuilder()
        .set("Cache-Control", "no-cache")
        .set("Pragma", "no-cache")
        .set("Origin", CINEFLIX_API_BASE)
        .build()

    // Runs a CineFlix call through the host's Cloudflare-aware client so manual
    // verification cookies saved in the shared AndroidCookieJar are reused.
    private suspend fun cineFlixCall(request: Request): Response = protectedResponse(request, CINEFLIX_NAME)

    /**
     * Resolves a title through CineFlix.
     *
     * Three plain-JSON hops, with no external decryption service anywhere:
     *
     *  1. `/api/search/suggestions?q=` maps the title to the slug its playback
     *     API needs. That slug ends in a ten-character id which is the site's
     *     own and cannot be derived from TMDB data, so the lookup is required.
     *  2. `/api/playback/challenge` issues the proof of work: a v3 challenge
     *     carries a bytecode program, older ones a single hash.
     *  3. `/api/playback/stream` releases the stream for the counters (or the
     *     counter) that clear that work, solved in-process by [CineFlixProof].
     *
     * The challenge endpoint accepts any slug, so a wrong one is not caught
     * until step three answers `P003`; the match is therefore verified before
     * the proof is attempted rather than after.
     */
    private suspend fun cineFlixVideos(
        title: String,
        year: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        val slug = cineFlixSlug(title, year, isMovie) ?: return emptyList()

        val apiHeaders = cineFlixHeaders()
            .newBuilder()
            .set("Accept", "application/json")
            .set("Referer", "$CINEFLIX_API_BASE/watch/$slug")
            .build()

        val challengeBody = buildJsonObject {
            put("slug", slug)
            // Both are null for a film; the API distinguishes on their presence.
            if (isMovie) {
                put("season", JsonNull)
                put("episode", JsonNull)
            } else {
                put("season", seasonId.toIntOrNull() ?: 1)
                put("episode", episodeId.toIntOrNull() ?: 1)
            }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)

        val challenge = cineFlixCall(
            POST("$CINEFLIX_API_BASE/api/playback/challenge", apiHeaders, challengeBody),
        ).parseAs<CineFlixChallengeDto>()

        val challengeId = challenge.challengeId?.takeIf { it.isNotBlank() } ?: return emptyList()
        val puzzle = challenge.challenge?.takeIf { it.isNotBlank() } ?: return emptyList()

        val streamBody = buildJsonObject {
            put("challengeId", challengeId)
            if (challenge.isV3) {
                val program = challenge.program?.takeIf { it.isNotBlank() } ?: return emptyList()
                // The worker caps itself at the challenge's own remaining life, minus a second.
                val timeout = challenge.expiresAt
                    ?.let { it - System.currentTimeMillis() - 1_000L }
                    ?.coerceIn(1_000L, 20_000L)
                    ?: 20_000L
                val counters = CineFlixProof.solveV3(
                    challengeId = challengeId,
                    challenge = puzzle,
                    programHex = program,
                    rounds = challenge.rounds ?: 4,
                    difficulty = challenge.difficulty ?: 10,
                    timeoutMs = timeout,
                ) ?: return emptyList()
                put("counters", JsonArray(counters.map { JsonPrimitive(it) }))
            } else {
                // Legacy single-counter puzzle.
                val counter = CineFlixProof.solve(puzzle, challenge.difficulty ?: 0) ?: return emptyList()
                put("counter", counter)
            }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)

        val response = cineFlixCall(
            POST("$CINEFLIX_API_BASE/api/playback/stream", apiHeaders, streamBody),
        ).parseAs<CineFlixStreamResponseDto>()

        val playlist = response.stream?.url?.takeIf { it.startsWith("http") } ?: return emptyList()

        val subtitles = response.tracks
            .filter { it.kind.equals("captions", ignoreCase = true) }
            .sortedWith(
                compareByDescending<CineFlixTrackDto> { it.default }
                    .thenByDescending {
                        it.language.equals("en", ignoreCase = true) ||
                            it.label?.startsWith("English", ignoreCase = true) == true
                    },
            )
            .mapNotNull { track ->
                val file = track.file?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Track(file, track.label ?: track.language ?: "Unknown")
            }
            .take(subLimit.coerceAtLeast(0))

        // The captured nebula.bright67.online requests carry no CineFlix Referer.
        val streamHeaders = headers

        val (masterContentType, expanded) = try {
            client.newCall(GET(playlist, streamHeaders)).await().use { response ->
                response.header("Content-Type") to playlistUtils.extractFromHls(
                    response = response,
                    playlistUrl = playlist,
                    headers = streamHeaders,
                    videoNameGen = { variant -> cineFlixLabel(variant, playlist, subtitles.size) },
                    subtitleList = subtitles,
                )
            }
        } catch (_: IOException) {
            null to emptyList()
        }

        if (shouldKeepMasterPlaylist(playlist, masterContentType, expanded)) {
            val top = expanded.first()
            return listOf(
                Video(
                    videoUrl = hlsHintedUrl(playlist) ?: playlist,
                    videoTitle = top.videoTitle,
                    headers = top.headers ?: streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }

        return expanded.map { video ->
            val hinted = hlsHintedUrl(video.videoUrl)
            if (hinted == null) {
                video
            } else {
                Video(
                    videoUrl = hinted,
                    videoTitle = video.videoTitle,
                    headers = video.headers,
                    subtitleTracks = video.subtitleTracks,
                    audioTracks = video.audioTracks,
                )
            }
        }.ifEmpty {
            listOf(
                Video(
                    videoUrl = hlsHintedUrl(playlist) ?: playlist,
                    videoTitle = cineFlixLabel("Auto", playlist, subtitles.size),
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    /**
     * Finds the CineFlix slug for a title.
     *
     * Suggestions are a fuzzy match that readily returns both a film and a
     * series for one query, so the result is filtered by kind and then scored:
     * an exact title with the right year beats a looser match, and a candidate
     * is only accepted if something corroborates it. Ordering alone is not
     * trusted, because a wrong slug still yields a challenge and only fails two
     * requests later.
     */
    private suspend fun cineFlixSlug(title: String, year: String, isMovie: Boolean): String? {
        val url = "$CINEFLIX_API_BASE/api/search/suggestions".toHttpUrl().newBuilder()
            .addQueryParameter("q", title)
            .build()

        val requestHeaders = cineFlixHeaders().newBuilder()
            .set("Referer", "$CINEFLIX_API_BASE/")
            .build()
        val items = cineFlixCall(GET(url.toString(), requestHeaders))
            .parseAs<CineFlixSuggestionsDto>()
            .items

        val wanted = if (isMovie) "movie" else "series"
        val candidates = items.filter { it.type.equals(wanted, ignoreCase = true) }
        if (candidates.isEmpty()) return null

        val normalisedTitle = normaliseTitle(title)
        val wantedYear = year.take(4).toIntOrNull()

        // Require an exact normalised title match; year only breaks ties among
        // matching titles so an unrelated same-year entry is never accepted.
        return candidates
            .filter { normaliseTitle(it.title ?: "") == normalisedTitle && it.slug != null }
            .maxByOrNull { candidate ->
                if (wantedYear != null && candidate.year == wantedYear) 1 else 0
            }
            ?.slug
    }

    /** Lowercases and replaces punctuation runs with spaces so titles compare on words alone. */
    private fun normaliseTitle(value: String): String = value.lowercase()
        .replace(CINEFLIX_NON_ALNUM_REGEX, " ")
        .trim()

    private fun cineFlixLabel(quality: String, url: String, subCount: Int): String {
        val parts = mutableListOf(CINEFLIX_NAME, quality)
        if (".m3u8" in url.lowercase()) parts += "HLS"
        if (subCount > 0) parts += "$subCount subs"
        return parts.joinToString(" · ")
    }

    // ====================== Screenscape (Sun) backend =======================

    /** Session keys from Screenscape's bootstrap call, valid for about four and a half minutes. */
    private class ScreenscapeAuth(val responseKey: String, val apiToken: String, val expiresAt: Long)

    @Volatile
    private var screenscapeAuth: ScreenscapeAuth? = null
    private val screenscapeAuthLock = Mutex()

    private val screenscapeApiHeaders: Headers
        get() = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", "$SCREENSCAPE_ORIGIN/")
            .set("Origin", SCREENSCAPE_ORIGIN)
            .set("x-screenscape-client", "web-player")
            .build()

    /** Returns live session keys, bootstrapping once and sharing them across concurrent calls. */
    private suspend fun screenscapeAuth(failedToken: String? = null): ScreenscapeAuth? = screenscapeAuthLock.withLock {
        screenscapeAuth
            ?.takeIf {
                System.currentTimeMillis() < it.expiresAt &&
                    (failedToken == null || it.apiToken != failedToken)
            }
            ?.let { return@withLock it }

        val handshake = ScreenscapeCipher.generateHandshakeKeyPair()
        val path = "/api/${ScreenscapeCipher.tokenRouteCode(handshake.publicKeyB64)}"
        val requestHeaders = screenscapeApiHeaders.newBuilder()
            .set("x-screenscape-bootstrap", handshake.publicKeyB64)
            .build()
        val envelope = protectedResponse(
            POST("$SCREENSCAPE_ORIGIN$path", requestHeaders, ByteArray(0).toRequestBody(null), SCREENSCAPE_NO_CACHE),
            SCREENSCAPE_NAME,
        ).parseAs<ScreenscapeHandshakeDto>()

        val auth = screenscapeOpenHandshake(handshake, envelope)?.parseAs<ScreenscapeAuthDto>()
        val responseKey = auth?.responseKey?.takeIf { it.isNotBlank() } ?: return@withLock null
        val apiToken = auth.apiToken?.takeIf { it.isNotBlank() } ?: return@withLock null

        ScreenscapeAuth(
            responseKey = responseKey,
            apiToken = apiToken,
            // The site refreshes 30 s before its 270 s lifetime ends.
            expiresAt = System.currentTimeMillis() + SCREENSCAPE_AUTH_TTL_MS,
        ).also { screenscapeAuth = it }
    }

    private fun screenscapeOpenHandshake(
        handshake: ScreenscapeCipher.HandshakeKeyPair,
        envelope: ScreenscapeHandshakeDto,
    ): String? {
        val pk = envelope.pk ?: return null
        val d = envelope.d ?: return null
        val iv = envelope.iv ?: return null
        return ScreenscapeCipher.openHandshake(handshake.privateKey, pk, d, iv, envelope.v)
    }

    private fun screenscapeOpenResponse(
        envelope: ScreenscapeEnvelopeDto,
        responseKey: String,
        context: String,
    ): ScreenscapeStreamsDto? {
        val d = envelope.d ?: return null
        val iv = envelope.iv ?: return null
        val ts = envelope.ts ?: return null
        val decrypted = ScreenscapeCipher.openResponse(d, iv, ts, envelope.v, responseKey, context)
            ?.parseAs<ScreenscapeBodyEnvelopeDto>()
            ?: return null
        if (decrypted.ts != ts) return null
        return decrypted.body
    }

    /**
     * Screenscape aggregates many upstream servers behind one encrypted API. Only the ones
     * that played in testing are queried, and streams are kept or dropped by audio language
     * so that the Hindi-first servers still contribute their English and regional dubs.
     */
    private suspend fun screenscapeVideos(
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        enabledLanguages: Set<String>,
        enabledServers: Set<String>,
    ): List<Video> {
        if (tmdbId.isBlank() || enabledLanguages.isEmpty() || enabledServers.isEmpty()) return emptyList()
        if (screenscapeAuth() == null) return emptyList()

        val season = if (isMovie) null else seasonId.toIntOrNull()
        val episode = if (isMovie) null else episodeId.toIntOrNull()

        val challenge = AtomicReference<Throwable?>(null)
        val streams = SCREENSCAPE_SERVERS.filter { it.key in enabledServers }.parallelCatchingFlatMap { server ->
            try {
                screenscapeServer(server, tmdbId, season, episode).map { server to it }
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                throw e
            } catch (e: ProviderVerificationRequired) {
                challenge.compareAndSet(null, e)
                throw e
            }
        }
        if (streams.isEmpty()) challenge.get()?.let { throw it }

        return streams
            .asSequence()
            .filterNot { (_, stream) -> stream.downloadOnly }
            .mapNotNull { (server, stream) ->
                val url = stream.url?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                if (isScreenscapeDeadHost(url) || isExpiredSignedUrl(url)) return@mapNotNull null
                val language = screenscapeLanguage(stream)
                if (screenscapeLanguageGroup(language) !in enabledLanguages) return@mapNotNull null
                screenscapeVideo(server, stream, url, language)
            }
            .distinctBy { it.videoUrl }
            .toList()
    }

    private suspend fun screenscapeServer(
        server: ScreenscapeServer,
        tmdbId: String,
        season: Int?,
        episode: Int?,
        failedToken: String? = null,
    ): List<ScreenscapeStreamDto> {
        val auth = screenscapeAuth(failedToken = failedToken) ?: return emptyList()
        val path = "/api/${ScreenscapeCipher.routeId(auth.responseKey)}/" +
            ScreenscapeCipher.serverId(server.key, auth.responseKey)
        val query = buildList {
            add("q" to ScreenscapeCipher.tmdbId(tmdbId, season, episode, auth.responseKey))
            if (server.key in SCREENSCAPE_TYPED_SERVERS) {
                add("type" to if (season != null && episode != null) "tv" else "movie")
            }
        }
        val url = "$SCREENSCAPE_ORIGIN$path?" + query.joinToString("&") { (name, value) -> "$name=$value" }
        val requestHeaders = screenscapeApiHeaders.newBuilder()
            .set("x-api-token", auth.apiToken)
            .build()

        val response = protectedResponse(GET(url, requestHeaders, SCREENSCAPE_NO_CACHE), SCREENSCAPE_NAME, allowUnauthorized = true)
        // The token is renewed a little early, but a server restart still invalidates it.
        if (response.code == 401 && failedToken == null) {
            response.close()
            return screenscapeServer(server, tmdbId, season, episode, failedToken = auth.apiToken)
        }
        if (!response.isSuccessful) {
            response.close()
            return emptyList()
        }

        val envelope = response.parseAs<ScreenscapeEnvelopeDto>()
        return screenscapeOpenResponse(envelope, auth.responseKey, ScreenscapeCipher.cipherContext("GET", path, query))
            ?.streams
            .orEmpty()
    }

    private fun screenscapeVideo(
        server: ScreenscapeServer,
        stream: ScreenscapeStreamDto,
        url: String,
        language: String,
    ): Video {
        // Per-stream headers are what the site's player sends: Castle needs its browser-like
        // set, Jay's hosts need the cinejoy.pk Referer, and so on. A pre-set Range would pin
        // every request to the first byte, so it is left to the player.
        val streamHeaders = headers.newBuilder().apply {
            stream.headers.orEmpty().forEach { (name, value) ->
                if (!name.equals("Range", true) && !name.equals("Accept-Encoding", true) && value.isNotBlank()) {
                    set(name, value)
                }
            }
        }.build()

        val lower = url.lowercase().substringBefore('?').substringBefore('#')
        val type = stream.type?.lowercase()
        val isHls = type == "hls" || lower.endsWith(".m3u8") ||
            (type == "auto" && !lower.endsWith(".mp4") && !lower.endsWith(".mkv"))
        val isDash = type == "dash" || lower.endsWith(".mpd")
        val container = when {
            isDash -> "DASH"
            isHls -> "HLS"
            lower.endsWith(".mkv") || type == "mkv" -> "MKV"
            lower.endsWith(".mp4") || type == "mp4" -> "MP4"
            else -> null
        }
        val playable = if (isHls) hlsHintedUrl(url) ?: url else url

        val detail = stream.subServer?.takeIf { it.isNotBlank() && !it.equals(server.label, true) }
        val resolution = qualityRegex.find(stream.quality.orEmpty())?.groupValues?.get(1)?.let { "${it}p" }
        val label = listOfNotNull(
            "$SCREENSCAPE_NAME/${server.label}",
            detail,
            resolution ?: stream.quality?.takeIf { it.isNotBlank() && !it.equals("auto", true) } ?: "Auto",
            language,
            container,
            // HEVC (often 10-bit, with EAC3 audio) needs a hardware decoder many phones lack;
            // Viduki's English files are both. Flagged so a failure reads as the device, not Sun.
            "HEVC".takeIf { SCREENSCAPE_HEVC_REGEX.containsMatchIn("$url ${stream.name.orEmpty()}") },
            stream.size?.takeIf { it.isNotBlank() && it != "-" },
        ).joinToString(" · ")

        return Video(
            videoUrl = playable,
            videoTitle = label,
            headers = streamHeaders,
        )
    }

    /**
     * Hosts whose links cannot play on the device, checked on Breaking Bad and five other
     * titles on 26 September 2026:
     *
     *  - hunts439kow: the playlist path embeds the IP of the Screenscape server that fetched it
     *    and the CDN answers 404 to anyone else. This is every ALICE stream and most of
     *    Viduki's, HBOX's and Mune's English/Tamil/Telugu entries.
     *  - tiktoks.animanga.fun (HBOX "Catflix"): master plays, but every segment 403s with
     *    "bad signature" from a proxy that also times out.
     *  - goodstream.cc (HBOX "Prime"): 403 on every request.
     *
     * Dropping them is what made HBOX look like it was "only loading": it was being handed
     * nothing but these.
     */
    private fun isScreenscapeDeadHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return true
        return SCREENSCAPE_DEAD_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /**
     * The audio language, mirroring the site's own inference: the declared field unless it is
     * missing or "Original", otherwise the first language named in the stream's title.
     */
    private fun screenscapeLanguage(stream: ScreenscapeStreamDto): String {
        stream.language?.trim()?.takeIf { it.isNotEmpty() && !it.equals("Original", true) }?.let { return it }
        val text = "${stream.name.orEmpty()} ${stream.quality.orEmpty()} ${stream.subServer.orEmpty()}".lowercase()
        SCREENSCAPE_NAMED_LANGUAGES.firstOrNull { it.lowercase() in text }?.let { return it }
        return "Original"
    }

    // ========================= KissKH (Kiss) backend ==========================

    private val kissApiHeaders: Headers
        get() = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", "$KISS_ORIGIN/")
            .build()

    /**
     * KissKH carries Asian dramas, films and anime, plus a share of Western titles, under its
     * own ids, so the TMDB title is searched and matched to the right season by [kissDrama].
     * The episode's stream and subtitles are then fetched in parallel with keys from
     * [KissCipher].
     *
     * Where the episode has one, the stream behind the site player's "Data saver" button is
     * listed as a second source, "Kiss/Data saver" (none of 61 sampled episodes did on
     * 11 October 2026, so it is usually absent).
     *
     * The episode reply also names a third-party embed. Those are not used: on 11 October 2026
     * sbplay2 had an expired certificate, dwish reset every connection and awish and streamsss
     * redirected to parked-domain pages.
     */
    private suspend fun kissVideos(
        title: String,
        year: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        val drama = kissDrama(title, year, isMovie, seasonId.toIntOrNull() ?: 1) ?: return emptyList()
        val episode = if (isMovie) {
            drama.episodes.firstOrNull { it.number == 1.0 } ?: drama.episodes.singleOrNull()
        } else {
            val wanted = episodeId.toDoubleOrNull() ?: return emptyList()
            drama.episodes.firstOrNull { it.number == wanted }
        }
        val id = episode?.id ?: return emptyList()

        return coroutineScope {
            val subtitles = async { runCatching { kissSubtitles(id, subLimit) }.getOrDefault(emptyList()) }
            val stream = protectedResponse(
                GET(
                    "$KISS_API_BASE/DramaList/Episode/$id.png?err=false&ts=&time=&kkey=${KissCipher.videoKey(id)}",
                    kissApiHeaders,
                ),
                KISS_NAME,
            ).parseAs<KissVideoDto>()

            // Type 2 is an embed/iframe URL rather than a direct MP4 (0) or HLS (1) stream.
            val allowedType = stream.type == null || stream.type == 0 || stream.type == 1
            val url = stream.video?.takeIf { it.startsWith("http") && allowedType }
            val dataSaver = stream.dataSaver?.takeIf { it.startsWith("http") && it != url }
            if (url == null && dataSaver == null) {
                subtitles.cancel()
                emptyList()
            } else {
                val tracks = subtitles.await()
                url?.let { kissStreams(it, stream.type, tracks, KISS_NAME) }.orEmpty() +
                    dataSaver?.let { kissStreams(it, 1, tracks, "$KISS_NAME/$KISS_DATA_SAVER") }.orEmpty()
            }
        }
    }

    /**
     * Finds the KissKH drama for a TMDB title and season, or null when it carries none.
     *
     * Search is fuzzy ("Shadow Punisher" also returns "Shadow Love"), so a hit must have the
     * title exactly, after [kissCandidate] strips its season and year. KissKH lists each season
     * as its own drama ("Squid Game Season 2", "Game Of Thrones - Season 1") and an unmarked
     * one is the first. A year in the title must be within one of TMDB's for a film or a first
     * season; a later season airs years after the show's first air date, so it is not checked.
     * The drama's type then has to agree, since a film and a series can share a title.
     *
     * Checked on 10 October 2026 against 19 titles (Korean, Chinese and Western series and
     * films, anime, later seasons): every one KissKH carries was matched, and Fight Club and
     * MASHLE, which it does not, matched nothing rather than a near miss.
     */
    private suspend fun kissDrama(title: String, year: String, isMovie: Boolean, season: Int): KissDramaDto? {
        val url = "$KISS_API_BASE/DramaList/Search".toHttpUrl().newBuilder()
            .addQueryParameter("q", title)
            .addQueryParameter("type", "0")
            .build()
        val wanted = kissNormalise(title)
        val wantedYear = year.take(4).toIntOrNull()

        val matches = protectedResponse(GET(url.toString(), kissApiHeaders), KISS_NAME)
            .parseAs<List<KissSearchItemDto>>()
            .mapNotNull(::kissCandidate)
            .filter { wanted in it.names }
            .filter { isMovie || it.season == season }
            .filter { candidate ->
                val year = candidate.year
                year == null || wantedYear == null || !(isMovie || season == 1) || abs(year - wantedYear) <= 1
            }
            .sortedByDescending { it.year == wantedYear }

        for (candidate in matches) {
            val body = protectedResponse(
                GET("$KISS_API_BASE/DramaList/Drama/${candidate.id}?isq=false", kissApiHeaders),
                KISS_NAME,
            ).bodyString()
            val drama = body.parseAs<KissDramaDto>()
            val status = (runCatching { nexusJson.parseToJsonElement(body) }.getOrNull() as? JsonObject)
                ?.get("status")
                ?.let { (it as? JsonPrimitive)?.contentOrNull }
            val isOngoingSeries = status.equals("Ongoing", ignoreCase = true) ||
                status.equals("Upcoming", ignoreCase = true)
            // "Hollywood" and "Anime" hold films and series alike; a film is their completed one-episode entry.
            val isFilm = drama.type == "Movie" ||
                (candidate.episodesCount == 1 && drama.type != "TVSeries" && !isOngoingSeries)
            if (isFilm == isMovie) return drama
        }
        return null
    }

    /** A search hit reduced to the names, season and year its title carries. */
    private class KissCandidate(
        val id: Int,
        val episodesCount: Int?,
        val names: List<String>,
        val season: Int,
        val year: Int?,
    )

    /**
     * Splits a KissKH title into its names and season. Alternate names are joined with " - "
     * ("Goblin - Guardian: The Lonely and Great God"); a season is "Season N" or a trailing
     * "S2"; a year is "(2026)". Combined anime entries ("Solo Leveling S1+S2") number their
     * episodes straight through, as TMDB does for those shows, so they count as the first.
     */
    private fun kissCandidate(item: KissSearchItemDto): KissCandidate? {
        val id = item.id ?: return null
        val title = item.title?.takeIf { it.isNotBlank() } ?: return null
        var season = KISS_SEASON_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()

        fun normalisePart(raw: String): String? {
            var base = raw.replace(KISS_YEAR_REGEX, " ")
                .replace(KISS_SEASON_TAIL_REGEX, " ")
                .replace(KISS_COMBINED_SEASONS_REGEX, " ")
            KISS_TRAILING_SEASON_REGEX.find(base)?.let { match ->
                if (season == null) season = match.groupValues[1].toIntOrNull()
                base = base.substring(0, match.range.first)
            }
            return kissNormalise(base).takeIf { it.isNotEmpty() }
        }

        val names = (listOf(title) + title.split(KISS_NAME_SEPARATOR_REGEX))
            .mapNotNull(::normalisePart)
            .distinct()

        return KissCandidate(
            id = id,
            episodesCount = item.episodesCount,
            names = names,
            season = season ?: 1,
            year = KISS_YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull(),
        )
    }

    /**
     * Lowercases, drops punctuation and collapses spaces. Unlike [normaliseTitle] the spaces
     * are collapsed, because TMDB's "Maxton Hall – The World Between Us" and KissKH's
     * "Maxton Hall: The World Between Us" differ only in punctuation and its spacing.
     */
    private fun kissNormalise(value: String): String = value.lowercase()
        .replace("&", " and ")
        .filter { it.isLetterOrDigit() || it.isWhitespace() }
        .replace(KISS_WHITESPACE_REGEX, " ")
        .trim()

    /**
     * Type 1 is an HLS media playlist and type 0 a seekable MP4; both play without the site's
     * headers, but they are sent as the browser sends them.
     *
     * The playlist is fetched here, which doubles as a liveness check: an episode can point at
     * a host that no longer resolves (one on vipdracdn.net did), and listing it would only fail
     * in the player.
     */
    private suspend fun kissStreams(url: String, type: Int?, subtitles: List<Track>, server: String): List<Video> {
        val streamHeaders = headers.newBuilder()
            .set("Referer", "$KISS_ORIGIN/")
            .set("Origin", KISS_ORIGIN)
            .build()

        val isHls = type == 1 || ".m3u8" in url.lowercase().substringBefore('?')
        if (!isHls) {
            return listOf(
                Video(
                    videoUrl = url,
                    videoTitle = kissLabel(server, "Auto", "MP4", subtitles.size),
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }

        return runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = url,
                // A media playlist has no variants and is named "Video"; it carries no height.
                videoNameGen = { variant ->
                    kissLabel(server, if (variant.equals("Video", ignoreCase = true)) "Auto" else variant, "HLS", subtitles.size)
                },
                subtitleList = subtitles,
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
            )
        }.getOrDefault(emptyList())
    }

    /**
     * The episode's subtitles, the site's default (English) first. Plain SRT is handed to the
     * player by URL. Encrypted files (`.txt1` for about one in nine on 10 October 2026) are
     * decrypted by [kissDecryptedSubtitle]; one that cannot be read is dropped.
     */
    private suspend fun kissSubtitles(episodeId: Int, subLimit: Int): List<Track> {
        if (subLimit <= 0) return emptyList()
        return client.newCall(
            GET("$KISS_API_BASE/Sub/$episodeId?kkey=${KissCipher.subtitleKey(episodeId)}", kissApiHeaders),
        ).awaitSuccess()
            .parseAs<List<KissSubtitleDto>>()
            .filter { !it.src.isNullOrBlank() }
            .sortedByDescending { it.default }
            .take(subLimit)
            .parallelCatchingMapNotNull { subtitle ->
                val src = subtitle.src!!
                val label = subtitle.label?.takeIf { it.isNotBlank() } ?: "Unknown"
                if (KissCipher.isEncryptedSubtitle(src)) kissDecryptedSubtitle(src, label) else Track(src, label)
            }
    }

    /**
     * Decrypts an encrypted KissKH subtitle into a local SRT file and returns it as a track.
     *
     * The player loads subtitles by URL and cannot decrypt them, so the readable copy has to
     * exist somewhere it can open; a `file://` URI in the app's cache is what other Aniyomi
     * KissKH sources use. Each cue's text is one base64 line, decrypted on its own as the site
     * does (1,548 cues across six files, none spanning lines).
     */
    private suspend fun kissDecryptedSubtitle(url: String, label: String): Track? {
        val extension = KissCipher.subtitleExtension(url)
        val body = client.newCall(GET(url, headers)).awaitSuccess().bodyString()

        val cues = body.replace("\r\n", "\n").split(KISS_CUE_BREAK_REGEX).mapNotNull { block ->
            val lines = block.lines()
            val timing = lines.indexOfFirst { "-->" in it }.takeIf { it >= 0 } ?: return@mapNotNull null
            val text = lines.drop(timing + 1)
                .filter { it.isNotBlank() }
                .joinToString("\n") { KissCipher.decryptCueLine(it, extension) }
                // A blank line would end the cue early, and decrypted text can contain one.
                .lines()
                .filter { it.isNotBlank() }
                .joinToString("\n")
            "${lines[timing].trim()}\n$text"
        }
        if (cues.isEmpty()) return null

        val srt = cues.withIndex().joinToString("\n\n") { (index, cue) -> "${index + 1}\n$cue" }
        return Track(Uri.fromFile(kissSubtitleFile(url, srt)).toString(), label)
    }

    /**
     * Writes a decrypted subtitle to the app's cache, one file per source URL so a rewatch reuses
     * it. Copies older than a day are removed on each write, so the directory stays bounded.
     */
    private fun kissSubtitleFile(url: String, content: String): File {
        val dir = File(System.getProperty("java.io.tmpdir") ?: ".")
        val cutoff = System.currentTimeMillis() - KISS_SUBTITLE_TTL_MS
        dir.listFiles { file -> file.name.startsWith(KISS_SUBTITLE_PREFIX) && file.lastModified() < cutoff }
            ?.forEach { it.delete() }
        return File(dir, "$KISS_SUBTITLE_PREFIX${url.hashCode().toUInt()}.srt").apply { writeText(content) }
    }

    private fun kissLabel(server: String, quality: String, container: String, subCount: Int): String = listOfNotNull(
        server,
        quality,
        container,
        "$subCount subs".takeIf { subCount > 0 },
    ).joinToString(" · ")

    // ======================== Anikoto (Koto) backend =========================

    @Volatile
    private var kotoOrigin = KOTO_ORIGIN

    private val kotoAjaxHeaders: Headers
        get() = headers.newBuilder()
            .set("Accept", "application/json, text/javascript, */*; q=0.01")
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Referer", "$kotoOrigin/")
            .build()

    /**
     * Anikoto carries anime only, each season, part and film as its own entry under the site's
     * own ids, so [kotoEpisodeIds] works out which of its episodes a TMDB episode is. That episode
     * lists, per audio ("sub" is the Japanese track, "dub" the English), one MegaPlay file on up
     * to four servers; each distinct stream among them is listed once, as "Koto/Sub" or
     * "Koto/Dub" with the site's server name.
     *
     * Checked on 15 October 2026 across thirteen series and films, old, current and long-running:
     * Vidstream-2 and Vidstream-1 are the same fetch.nexabloom.top stream in two player skins,
     * and HD-2 (`?s=bcdn`), offered on about half, is a second CDN. Both serve H.264/AAC MPEG-TS
     * under image and page names (`seg-f1-00000.jpg`, `.html`, `.js`, `.png`), as Dave's and
     * Jay's Nebula do, and need MegaPlay's Referer. HD-1 (`?s=tcdn`) is skipped: every one put
     * its segments on TikTok's ad CDN behind a PNG header, which players reject and ad-blocking
     * DNS sinkholes, as Art's HubStream did.
     */
    private suspend fun kotoVideos(
        tmdbId: String,
        title: String,
        year: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        val number = episodeId.toIntOrNull() ?: return emptyList()
        val ids = kotoEpisodeIds(tmdbId, title, year, isMovie, seasonId.toIntOrNull() ?: 1, number)
            ?: return emptyList()
        return coroutineScope {
            val subtitleCache = ConcurrentHashMap<String, Deferred<Track>>()
            val cacheScope = this
            val challenge = AtomicReference<Throwable?>(null)
            val videos = kotoServers(ids)
                .groupBy { it.audio }
                .toList()
                .parallelCatchingFlatMap { (audio, servers) ->
                    try {
                        kotoAudioVideos(audio, servers, subLimit, cacheScope, subtitleCache)
                    } catch (e: IOException) {
                        if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                        throw e
                    } catch (e: ProviderVerificationRequired) {
                        challenge.compareAndSet(null, e)
                        throw e
                    }
                }
            if (videos.isEmpty()) challenge.get()?.let { throw it }
            videos
        }
    }

    /** One server button of an episode, by audio. */
    private class KotoServer(val audio: String, val name: String, val linkId: String)

    private suspend fun kotoServers(episodeIds: String): List<KotoServer> {
        // Sent as the site sends it, unencoded: the value is already URL-safe text.
        val url = "$kotoOrigin/ajax/server/list".toHttpUrl().newBuilder()
            .addEncodedQueryParameter("servers", episodeIds)
            .build()
        val html = protectedResponse(GET(url.toString(), kotoAjaxHeaders), KOTO_NAME)
            .parseAs<KotoHtmlDto>().result ?: return emptyList()
        return Jsoup.parseBodyFragment(html).select(".type[data-type]").flatMap { block ->
            val audio = kotoAudio(block.attr("data-type"))
            block.select("li[data-link-id]").mapNotNull { item ->
                val linkId = item.attr("data-link-id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                KotoServer(audio, item.text().trim(), linkId)
            }
        }
    }

    /** The site's audio groups, named as its own buttons name them: SUB and DUB. */
    private fun kotoAudio(type: String): String = when {
        type.startsWith("dub", ignoreCase = true) -> "Dub"
        // "sub", "sub-1", "softsub" and "hsub" are all the Japanese audio.
        type.contains("sub", ignoreCase = true) -> "Sub"
        else -> type.replaceFirstChar { it.uppercase() }
    }

    /**
     * Every distinct stream of one audio group. The servers of a group play the same MegaPlay
     * file, so its page is read once per player path, and two servers that resolve to the same
     * master playlist are listed once, under the first one's name.
     */
    private suspend fun kotoAudioVideos(
        audio: String,
        servers: List<KotoServer>,
        subLimit: Int,
        cacheScope: CoroutineScope,
        subtitleCache: ConcurrentHashMap<String, Deferred<Track>>,
    ): List<Video> {
        val challenge = AtomicReference<Throwable?>(null)
        val embeds = servers.parallelCatchingMapNotNull { server ->
            try {
                val embed = protectedResponse(
                    GET("$kotoOrigin/ajax/server?get=${server.linkId}", kotoAjaxHeaders),
                    KOTO_NAME,
                ).parseAs<KotoServerDto>().result?.url?.toHttpUrlOrNull()
                embed?.takeIf { it.queryParameter("s") !in KOTO_SKIPPED_CDNS }?.let { server to it }
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                throw e
            } catch (e: ProviderVerificationRequired) {
                challenge.compareAndSet(null, e)
                throw e
            }
        }

        val fileIds = embeds.map { (_, embed) -> megaPlayPage(embed) }.distinct()
            .parallelCatchingMapNotNull { page ->
                try {
                    megaPlayFileId(page)?.let { page to it }
                } catch (e: IOException) {
                    if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                    throw e
                } catch (e: ProviderVerificationRequired) {
                    challenge.compareAndSet(null, e)
                    throw e
                }
            }
            .toMap()

        val streams = embeds.parallelCatchingMapNotNull { (server, embed) ->
            val fileId = fileIds[megaPlayPage(embed)] ?: return@parallelCatchingMapNotNull null
            try {
                megaPlayStream(embed, fileId)?.let { server to it }
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                throw e
            } catch (e: ProviderVerificationRequired) {
                challenge.compareAndSet(null, e)
                throw e
            }
        }.distinctBy { (_, stream) -> stream.master }

        if (streams.isEmpty()) challenge.get()?.let { throw it }

        return streams.parallelCatchingFlatMap { (server, stream) ->
            // The CDN answers 403 without the player's Referer, and it must be the bare origin:
            // a Referer naming the embed page is refused too.
            val origin = "${stream.embed.scheme}://${stream.embed.host}"
            val streamHeaders = headers.newBuilder()
                .set("Referer", "$origin/")
                .set("Origin", origin)
                .build()
            val subtitles = if (subLimit <= 0) {
                emptyList()
            } else {
                stream.tracks
                    .filter { it.kind == null || it.kind == "captions" || it.kind == "subtitles" }
                    .filter { it.file?.startsWith("http") == true }
                    .sortedByDescending { it.default }
                    .take(subLimit)
                    .map { track ->
                        val url = track.file!!
                        val label = track.label?.takeIf { it.isNotBlank() } ?: "Unknown"
                        subtitleCache.computeIfAbsent(url) {
                            cacheScope.async { kotoSubtitleTrack(url, label, streamHeaders) }
                        }
                    }
                    .map { it.await() }
            }
            playlistUtils.extractFromHls(
                playlistUrl = stream.master,
                videoNameGen = { variant ->
                    val height = LABEL_HEIGHT_REGEX.find(variant)?.value ?: "Auto"
                    kotoLabel(audio, server.name, height, subtitles.size)
                },
                subtitleList = subtitles,
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
            )
        }
    }

    /**
     * Fetches a Koto subtitle with bare-origin headers and caches it locally so players that do
     * not forward [Video.headers] to external tracks avoid 403s. Falls back to the raw URL on error.
     */
    private suspend fun kotoSubtitleTrack(url: String, label: String, streamHeaders: Headers): Track {
        val dir = File(System.getProperty("java.io.tmpdir") ?: ".")
        val cutoff = System.currentTimeMillis() - KOTO_SUBTITLE_TTL_MS
        val hash = url.hashCode().toUInt()
        listOf("vtt", "srt").forEach { ext ->
            val cached = File(dir, "$KOTO_SUBTITLE_PREFIX$hash.$ext")
            if (cached.exists() && cached.lastModified() >= cutoff && cached.length() > 0L) {
                return Track(Uri.fromFile(cached).toString(), label)
            }
        }
        val content = try {
            client.newCall(GET(url, streamHeaders)).await().use { response ->
                if (!response.isSuccessful) return@use null
                response.body.string()
            }
        } catch (_: IOException) {
            return Track(url, label)
        } ?: return Track(url, label)
        val trimmed = content.trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        if (trimmed.isEmpty() ||
            trimmed.startsWith("<!doctype html", true) ||
            trimmed.startsWith("<html", true)
        ) {
            return Track(url, label)
        }
        val ext = if (trimmed.startsWith("WEBVTT")) "vtt" else "srt"
        dir.listFiles { file -> file.name.startsWith(KOTO_SUBTITLE_PREFIX) && file.lastModified() < cutoff }
            ?.forEach { it.delete() }
        val file = File(dir, "$KOTO_SUBTITLE_PREFIX$hash.$ext").apply { writeText(content) }
        return Track(Uri.fromFile(file).toString(), label)
    }

    /** A MegaPlay player page without its CDN choice; `/videojs/` is only another skin. */
    private fun megaPlayPage(embed: HttpUrl): String = embed.newBuilder().query(null).build().toString().replace("/videojs/", "/")

    /** The file id the player page asks `/stream/getSources` for, which is not the one in its path. */
    private suspend fun megaPlayFileId(page: String): String? {
        val html = protectedResponse(
            GET(page, headers.newBuilder().set("Referer", "$kotoOrigin/").build()),
            KOTO_NAME,
        ).bodyString()
        return Jsoup.parse(html).selectFirst("#megaplay-player[data-id]")?.attr("data-id")?.takeIf { it.isNotBlank() }
    }

    private class MegaPlayStream(val embed: HttpUrl, val master: String, val tracks: List<MegaPlayTrackDto>)

    /** The stream the player would load for [embed]: its `s` picks the CDN, as the page's own rewrite does. */
    private suspend fun megaPlayStream(embed: HttpUrl, fileId: String): MegaPlayStream? {
        val url = "${embed.scheme}://${embed.host}/stream/getSources".toHttpUrl().newBuilder()
            .addQueryParameter("id", fileId)
            .apply { embed.queryParameter("s")?.let { addQueryParameter("s", it) } }
            .build()
        val sources = protectedResponse(
            GET(
                url.toString(),
                headers.newBuilder()
                    .set("Accept", "application/json, text/javascript, */*; q=0.01")
                    .set("X-Requested-With", "XMLHttpRequest")
                    .set("Referer", embed.toString())
                    .build(),
            ),
            KOTO_NAME,
        ).parseAs<MegaPlaySourcesDto>()
        val master = sources.enc?.let(MegaPlayCipher::decrypt)
            ?.let { runCatching { it.parseAs<MegaPlayFileDto>() }.getOrNull() }
            ?.file?.takeIf { it.startsWith("http") }
            ?: return null
        return MegaPlayStream(embed, master, sources.tracks)
    }

    private fun kotoLabel(audio: String, server: String, quality: String, subCount: Int): String = listOfNotNull(
        "$KOTO_NAME/$audio",
        server.takeIf { it.isNotBlank() },
        quality,
        "HLS",
        "$subCount subs".takeIf { subCount > 0 },
    ).joinToString(" · ")

    /** One Anikoto `/filter` hit. */
    private class KotoEntry(
        val id: String,
        // The English name first, then the romaji one.
        val names: List<String>,
        val type: String,
        // The site's episode total, which it leaves blank while a season airs.
        val total: Int?,
        val released: Int,
    ) {
        /** The episodes a walk past this entry skips: its total, or what is out while it airs. */
        val length: Int get() = total ?: released
    }

    /** A name cut down to the title it belongs to and the season, part and year it marks. */
    private class KotoName(val base: String, val season: Int?, val part: Int?, val year: Int?)

    /**
     * The `data-ids` of the Anikoto episode a TMDB episode is, or null when the site has none.
     *
     * A film is the one-episode Movie entry named as TMDB names it, within a year of its release.
     *
     * A series is harder, because Anikoto lists every season and cour apart, as MyAnimeList
     * does, while TMDB groups them as its editors chose: Frieren, Jujutsu Kaisen, Solo Leveling
     * and Oshi no Ko put every cour in one "Season 1", One Piece and Naruto Shippuden cut one
     * long Anikoto entry into arcs, and Returner's Magic, Slime and Vinland Saga split as the
     * site does. So the franchise's TV entries are put in order by the season and part their
     * names carry ([kotoName]), and the TMDB episode is counted along them:
     *
     *  - A later TMDB season starts at the entry marked with that season, if there is one.
     *  - Otherwise, and when TMDB's earlier seasons already run past that entry (a "Season 1"
     *    that took in Anikoto's first two seasons), the episode is numbered from the very
     *    first, after every episode TMDB's earlier seasons hold.
     *
     * The count moves only from an entry to its next part or the next season's first, so a
     * season the site names without a number (Demon Slayer's arcs, Attack on Titan's "Final
     * Season") ends the walk and nothing is played rather than a later season's episode.
     *
     * Checked on 15 October 2026 against 23 TMDB episodes and films, each matched to the episode
     * the site itself plays for it, from One Piece S23 (episode 1156) to Hunter x Hunter's 2011
     * remake and Kaguya-sama's "Ultra Romantic"; Demon Slayer S2, Attack on Titan S4, Dr. Stone's
     * "Stone Wars", the live-action One Piece and Breaking Bad matched nothing.
     */
    private suspend fun kotoEpisodeIds(
        tmdbId: String,
        title: String,
        year: String,
        isMovie: Boolean,
        season: Int,
        episode: Int,
    ): String? = coroutineScope {
        val earlierEpisodes = if (!isMovie && season > 1) async { tmdbEpisodesBefore(tmdbId, season) } else null
        val entries = kotoSearch(title)
        val wanted = kotoNormalise(title)
        val wantedYear = year.take(4).toIntOrNull()

        if (isMovie) {
            val filmTitle = kotoFilmTitle(title)
            val films = entries.filter { entry ->
                entry.type.equals("Movie", ignoreCase = true) && entry.names.any { kotoFilmTitle(it) == filmTitle }
            }
            val film = kotoClosestInYear(films, wantedYear) ?: return@coroutineScope null
            // A film the site splits into parts would play only its first, so it is left out.
            return@coroutineScope kotoEpisodeList(film.id).singleOrNull()?.second
        }

        val shows = entries.filter { it.type.equals("TV", ignoreCase = true) || it.type.equals("ONA", ignoreCase = true) }
        val parsed = shows.associateWith { entry -> entry.names.map(::kotoName) }
        fun position(entry: KotoEntry): Pair<Int, Int> {
            val names = parsed.getValue(entry)
            return (names.firstNotNullOfOrNull { it.season } ?: 1) to (names.firstNotNullOfOrNull { it.part } ?: 1)
        }

        val first = kotoClosestInYear(
            shows.filter { entry -> position(entry) == (1 to 1) && parsed.getValue(entry).any { it.base == wanted } },
            wantedYear,
        ) ?: return@coroutineScope null

        // A sequel can be recognisable by its romaji name alone ("Dr. Stone 3rd Season" is
        // "Dr. Stone: New World" in English), so the first season's names all count as the title.
        val bases = parsed.getValue(first).map { it.base }.toSet() + wanted
        val chain = mutableMapOf<Pair<Int, Int>, KotoEntry>(1 to 1 to first)
        shows.filter { it !== first && parsed.getValue(it).any { name -> name.base in bases } }
            .forEach { chain.getOrPut(position(it)) { it } }

        fun next(at: Pair<Int, Int>): Pair<Int, Int>? = listOf(at.first to at.second + 1, at.first + 1 to 1).firstOrNull { it in chain }

        /** How many episodes come before [target] along the chain, or null if it cannot be reached. */
        fun episodesBefore(target: Pair<Int, Int>): Int? {
            var at = 1 to 1
            var count = 0
            while (at != target) {
                count += chain.getValue(at).length
                at = next(at) ?: return null
            }
            return count
        }

        val earlier = earlierEpisodes?.await()
        val direct = (season to 1).takeIf { season > 1 && it in chain }
        var at: Pair<Int, Int>
        var index: Int
        val directStart = direct?.let(::episodesBefore)
        if (direct != null && (earlier == null || directStart == null || earlier < directStart + chain.getValue(direct).length)) {
            at = direct
            index = episode
        } else {
            at = 1 to 1
            index = (if (season > 1) earlier ?: return@coroutineScope null else 0) + episode
        }

        while (true) {
            val entry = chain.getValue(at)
            if (entry.total == null || index <= entry.total) break
            index -= entry.total
            at = next(at) ?: return@coroutineScope null
        }

        kotoEpisodeList(chain.getValue(at).id).firstOrNull { (number, _) -> number == index.toDouble() }?.second
    }

    /** TMDB's episode count over the seasons before [season], or null when it cannot be read. */
    private suspend fun tmdbEpisodesBefore(tmdbId: String, season: Int): Int? = runCatching {
        val url = "$TMDB_API_BASE/tv/$tmdbId".toHttpUrl().newBuilder()
            .addQueryParameter("api_key", Rentaro.TMDB_V3_KEY)
            .build()
        client.newCall(GET(url.toString())).awaitSuccess().parseAs<TvDetailDto>()
            .seasons.filter { it.seasonNumber in 1 until season }
            .sumOf { it.episodeCount }
    }.getOrNull()

    /** The site's `/filter` results for [title], in its order. */
    private suspend fun kotoSearch(title: String): List<KotoEntry> {
        // Brackets and accents keep the site's search from finding "【OSHI NO KO】" or "Shippūden".
        val keyword = Normalizer.normalize(title, Normalizer.Form.NFD)
            .replace(KOTO_LATIN_MARK_REGEX, "")
            .replace(KOTO_QUERY_NOISE_REGEX, " ")
            .replace(KISS_WHITESPACE_REGEX, " ")
            .trim()
        val url = "$kotoOrigin/filter".toHttpUrl().newBuilder()
            .addQueryParameter("keyword", keyword)
            .build()
        val html = protectedResponse(GET(url.toString(), headers), KOTO_NAME).use { response ->
            val finalUrl = response.request.url
            if (finalUrl.scheme == "https" && finalUrl.host.isNotBlank()) {
                kotoOrigin = "${finalUrl.scheme}://${finalUrl.host}"
            }
            response.body.string()
        }
        return Jsoup.parse(html).select("#list-items .item").mapNotNull { item ->
            val id = item.selectFirst("[data-tip]")?.attr("data-tip")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = item.selectFirst(".name.d-title") ?: return@mapNotNull null
            fun count(selector: String) = item.selectFirst(selector)?.text()?.trim()?.toIntOrNull()
            KotoEntry(
                id = id,
                names = listOf(name.text(), name.attr("data-jp")).filter { it.isNotBlank() }.distinct(),
                type = item.selectFirst(".meta .right")?.text()?.trim().orEmpty(),
                total = count(".ep-status.total span"),
                released = maxOf(count(".ep-status.sub span") ?: 0, count(".ep-status.dub span") ?: 0),
            )
        }
    }

    /**
     * Of [entries], the one whose year is nearest [year] and within one of it, or null.
     *
     * Hunter x Hunter (1999 and 2011) and Fruits Basket (2001 and 2019) share their names, and a
     * live-action One Piece shares the anime's, so the year decides. It comes from the name when
     * it carries one, "(2011)", and otherwise from the site's tooltip.
     */
    private suspend fun kotoClosestInYear(entries: List<KotoEntry>, year: Int?): KotoEntry? {
        if (entries.isEmpty()) return null
        if (year == null) return entries.first()
        val challenge = AtomicReference<Throwable?>(null)
        val match = entries.parallelCatchingMapNotNull { entry ->
            try {
                val released = entry.names.firstNotNullOfOrNull { kotoName(it).year } ?: kotoYear(entry.id)
                released?.takeIf { abs(it - year) <= 1 }?.let { entry to abs(it - year) }
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                throw e
            } catch (e: ProviderVerificationRequired) {
                challenge.compareAndSet(null, e)
                throw e
            }
        }.minByOrNull { (_, distance) -> distance }?.first
        if (match == null) challenge.get()?.let { throw it }
        return match
    }

    private suspend fun kotoYear(id: String): Int? {
        val html = protectedResponse(GET("$kotoOrigin/ajax/anime/tooltip/$id", kotoAjaxHeaders), KOTO_NAME)
            .bodyString()
        return KOTO_TOOLTIP_YEAR_REGEX.find(html)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** An entry's episodes as (number, `data-ids`), in the site's order. */
    private suspend fun kotoEpisodeList(id: String): List<Pair<Double, String>> {
        val html = protectedResponse(GET("$kotoOrigin/ajax/episode/list/$id", kotoAjaxHeaders), KOTO_NAME)
            .parseAs<KotoHtmlDto>().result ?: return emptyList()
        return Jsoup.parseBodyFragment(html).select("a[data-num][data-ids]").mapNotNull { link ->
            val number = link.attr("data-num").toDoubleOrNull() ?: return@mapNotNull null
            number to link.attr("data-ids").takeIf { it.isNotBlank() }.orEmpty()
        }.filter { (_, ids) -> ids.isNotEmpty() }
    }

    /**
     * Splits an Anikoto name into its title, season and part: "Season 2", "2nd Season" or a
     * trailing "II"; "Part 2", ", Part 2" or "(Part 2)"; a "(2011)" year and a "(TV)" tag
     * are dropped. Whatever follows the first marker is a subtitle ("Solo Leveling Season 2:
     * Arise from the Shadow") and is not part of the title.
     */
    private fun kotoName(name: String): KotoName {
        val year = KOTO_YEAR_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull()
        val text = name.replace(KOTO_YEAR_REGEX, " ").replace(KOTO_TV_TAG_REGEX, " ").trim()

        val seasonMatch = KOTO_SEASON_REGEX.find(text)
        val romanMatch = if (seasonMatch == null) KOTO_ROMAN_SEASON_REGEX.find(text) else null
        val partMatch = KOTO_PART_REGEX.find(text)
        val season = seasonMatch?.groupValues?.drop(1)?.firstNotNullOfOrNull { it.toIntOrNull() }
            ?: romanMatch?.let { KOTO_ROMAN_NUMERALS[it.groupValues[1]] }
        val cut = listOfNotNull(seasonMatch, romanMatch, partMatch).minOfOrNull { it.range.first } ?: text.length

        return KotoName(kotoNormalise(text.substring(0, cut)), season, partMatch?.groupValues?.get(1)?.toIntOrNull(), year)
    }

    /** A film's name without a "(2016)" year or the "Movie" the site often ends one with. */
    private fun kotoFilmTitle(name: String): String = kotoNormalise(name.replace(KOTO_YEAR_REGEX, " ").trim().replace(KOTO_MOVIE_TAIL_REGEX, ""))

    /**
     * Lowercase letters and digits only, accents dropped: TMDB's "Dan Da Dan", "SPY x FAMILY"
     * and "Naruto Shippūden" are the site's "Dandadan", "Spy x Family" and "Naruto: Shippuden".
     */
    private fun kotoNormalise(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .lowercase()
        .replace("&", "and")
        .filter { it.isLetterOrDigit() }

    /**
     * The rows of one HLS stream, or none when the URL does not answer with a playlist.
     *
     * Read only the head of a media playlist, which can be slow to download in full. For a master
     * playlist, expand the variants from the same response rather than requesting it again.
     *
     * [label] turns a height ("720p", or "Auto" when the playlist names none) into the row's name.
     * [hinted] marks a media playlist whose URL carries no `.m3u8`, as [hlsHintedUrl] does.
     */
    internal suspend fun hlsRows(
        url: String,
        streamHeaders: Headers,
        subtitles: List<Track>,
        hinted: Boolean = false,
        fallbackQuality: String? = null,
        label: (String) -> String,
    ): List<Video> {
        fun singlePlaylist(quality: String): List<Video> {
            val playable = if (hinted) hlsHintedUrl(url) ?: url else url
            return listOf(
                Video(
                    videoUrl = playable,
                    videoTitle = label(quality),
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }

        val variants = try {
            client.newCall(GET(url, streamHeaders)).await().use { response ->
                if (!response.isSuccessful) return emptyList()
                val head = response.peekBody(HLS_HEAD_BYTES).string().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
                if (!head.startsWith("#EXTM3U")) return emptyList()
                if ("#EXT-X-STREAM-INF:" !in head) return singlePlaylist(fallbackQuality ?: "Auto")

                val parsed = playlistUtils.extractFromHls(
                    response = response,
                    playlistUrl = url,
                    headers = streamHeaders,
                    videoNameGen = { variant -> label(hlsHeightLabel(variant)) },
                    subtitleList = subtitles,
                ).filterNot { it.videoUrl == url }
                if (shouldKeepMasterPlaylist(url, response.header("Content-Type"), parsed)) {
                    val top = parsed.first()
                    return listOf(
                        Video(
                            videoUrl = if (hinted) hlsHintedUrl(url) ?: url else url,
                            videoTitle = top.videoTitle,
                            headers = streamHeaders,
                            subtitleTracks = subtitles,
                        ),
                    )
                }
                parsed
            }
        } catch (_: IOException) {
            return emptyList()
        }
        if (variants.isEmpty()) {
            return fallbackQuality?.let(::singlePlaylist).orEmpty()
        }
        if (!hinted) return variants
        return variants.map { video ->
            val hintedUrl = hlsHintedUrl(video.videoUrl) ?: return@map video
            Video(
                videoUrl = hintedUrl,
                videoTitle = video.videoTitle,
                headers = video.headers,
                subtitleTracks = video.subtitleTracks,
                audioTracks = video.audioTracks,
            )
        }
    }

    /**
     * The height class of an HLS variant as [PlaylistUtils] names it ("480p (1280x534) - 2.3 MB/s"),
     * taken from the frame size it carries. The library rounds the height alone to a standard one,
     * which calls a letterboxed 1280x534 stream 480p and a 1920x800 one 720p.
     */
    private fun hlsHeightLabel(variant: String): String {
        val size = FRAME_SIZE_REGEX.find(variant)
        if (size == null) return LABEL_HEIGHT_REGEX.find(variant)?.value ?: "Auto"
        val height = StreamProbe.heightClass(size.groupValues[1].toInt(), size.groupValues[2].toInt())
        return if (height >= 2160) "4K" else "${height}p"
    }

    // =================== Videasy / VidSrc.to (Haru) backend ===================

    private fun haruHeaders(referer: String): Headers = headers.newBuilder()
        .set("Accept", "*/*")
        .set("Referer", referer)
        .build()

    private class HaruToken(val value: String, val expiresAt: Long)

    /**
     * Stream-host tokens by host. The JWT lives four hours and names only its issuer, times and the
     * requester's address range, not a title. Its host answers `/generate.php` once, then refuses with
     * 429 for about ten seconds (measured on two hosts: polled every 1 to 2 seconds the next request
     * to get through came 10.4 seconds later, so refusals do not extend it). Opening the same episode
     * again is therefore served from here rather than asking again. Kept for far less than its life,
     * since a phone that changes network changes the address range the token names.
     */
    private val haruTokens = ConcurrentHashMap<String, HaruToken>()

    /**
     * VidSrc.to currently frames vidsrc.sh, which resolves its signed upstream player URL.
     * The older entry domains remain fallbacks, but a successful entry response is not enough:
     * its landing page or player can still be expired, missing, or unavailable.
     *
     *  1. `vs_src.php` names the player page, on a host that changes.
     *  2. That page's `window.CFG` names the real player, whose `window.CONFIG` carries the stream API
     *     and usually a single-use `apiToken` bound to the requester's address.
     *  3. When the page is gated it carries no token; its own Turnstile widget mints one, which
     *     [HaruGate] runs a WebView for.
     *  4. The API answers with the stream list sealed (see [VidSrcCipher]) plus the module that opens it.
     *  5. The list holds one HLS stream three times (identical renditions, bandwidths and content id,
     *     on one host) and that host hands out a JWT at `/generate.php`, to be sent as `?token=`.
     *
     * A gate that still cannot be passed is reported for the selected hoster without cancelling
     * other backend results.
     */
    private suspend fun haruVideos(
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        val query = if (isMovie) "type=movie&id=$tmdbId" else "type=tv&id=$tmdbId&season=$seasonId&episode=$episodeId"
        val embedPath = if (isMovie) "/embed/movie/$tmdbId/" else "/embed/tv/$tmdbId/$seasonId/$episodeId/"
        var verification: ProviderVerificationRequired? = null
        for (origin in HARU_ORIGINS) {
            val videos = try {
                haruVideosForOrigin(origin, query, embedPath, seasonId, episodeId, isMovie, subLimit)
            } catch (e: ProviderVerificationRequired) {
                // An origin whose gate cannot be passed must not hide one that answers openly.
                verification = e
                emptyList()
            } catch (_: HttpException) {
                emptyList()
            } catch (_: IOException) {
                emptyList()
            } catch (_: SerializationException) {
                emptyList()
            }
            if (videos.isNotEmpty()) return videos
        }
        verification?.let { throw it }
        return emptyList()
    }

    private suspend fun haruVideosForOrigin(
        entryOrigin: String,
        query: String,
        embedPath: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        val nested = haruEntry(entryOrigin, query, embedPath) ?: return emptyList()
        val playerOrigin = "${nested.scheme}://${nested.host}"

        // The landing checks that its embedder is the entry origin; the player checks its own page.
        val landing = protectedResponse(
            GET(nested.toString(), haruHeaders("$entryOrigin/"), HARU_NO_CACHE),
            HARU_NAME,
        ).bodyString()
        val playerPath = HARU_CFG_REGEX.find(landing)?.groupValues?.get(1)?.parseAs<HaruLandingDto>()?.playerUrl
            ?: return emptyList()
        val playerUrl = nested.resolve(playerPath) ?: return emptyList()

        val page = protectedResponse(
            GET(playerUrl.toString(), haruHeaders("$playerOrigin/"), HARU_NO_CACHE),
            HARU_NAME,
        ).bodyString()
        val player = HARU_CONFIG_REGEX.find(page)?.groupValues?.get(1)?.parseAs<HaruPlayerDto>() ?: return emptyList()
        if (player.rateLimited) return emptyList()
        // A gated page names no token; its own Turnstile widget mints one after verifying. Run that
        // verification in a WebView and carry the token out, rather than giving up on the page.
        val apiToken = player.apiToken?.takeIf { it.isNotBlank() }
            ?: if (player.requiresVerification) {
                HaruGate.token(playerUrl.toString(), "$playerOrigin/")
            } else {
                null
            }
        if (apiToken.isNullOrBlank()) {
            if (player.requiresVerification) {
                throw ProviderVerificationRequired(
                    "$HARU_NAME could not pass its upstream player's verification. Try another Rentaro server.",
                )
            }
            return emptyList()
        }
        // A film names its stream request; an episode gives the base and the site adds the numbers.
        val baseApi = (if (isMovie) player.api else player.streamBase?.let { "$it&season=$seasonId&episode=$episodeId&stream_urls" })
            ?.toHttpUrlOrNull() ?: return emptyList()
        // Query metaApi first to pick up any pool host (`stream_urls_api_host`), matching player.js.
        val meta = haruMeta(player.metaApi, playerOrigin)
        val api = haruPoolApiUrl(baseApi, meta?.data?.streamUrlsApiHost)

        val stream = protectedResponse(
            GET(
                api.newBuilder().addQueryParameter("api_token", apiToken).build().toString(),
                haruHeaders("$playerOrigin/"),
                HARU_NO_CACHE,
            ),
            HARU_NAME,
        ).parseAs<HaruStreamDto>()
        val urls = haruStreamUrls(stream, playerOrigin)
        if (urls.isEmpty()) return emptyList()

        val subtitles = haruSubtitles(stream, subLimit).ifEmpty {
            meta?.let { haruSubtitles(it, subLimit) }.orEmpty()
        }
        // The browser sends the player's origin as Referer on every request to the stream host, and the
        // segments answer 403 to a Referer naming anything else.
        val streamHeaders = headers.newBuilder()
            .set("Referer", "$playerOrigin/")
            .set("Origin", playerOrigin)
            .build()
        // `/generate.php` now takes the `gen_token` the stream reply signs for the requester's
        // address range; the page's own single-use `apiToken` is refused with 403.
        val generateToken = stream.genToken?.takeIf { it.isNotBlank() } ?: apiToken
        for (url in urls.distinctBy { raw -> raw.toHttpUrlOrNull()?.let { "${it.host}${it.encodedPath}" } ?: raw }) {
            val rows = haruStream(url, streamHeaders, generateToken, subtitles)
            if (rows.isNotEmpty()) return rows
        }
        // None opened. The token names the requester's address range, so one minted before the phone
        // changed network is refused now; forget them so the next request mints again.
        urls.mapNotNull { it.toHttpUrlOrNull()?.host }.forEach(haruTokens::remove)
        return emptyList()
    }

    /** Optional metadata response carrying `stream_urls_api_host` and fallback subtitles. */
    private suspend fun haruMeta(metaApi: String?, playerOrigin: String): HaruStreamDto? {
        val metaUrl = metaApi?.toHttpUrlOrNull() ?: return null
        return try {
            protectedResponse(GET(metaUrl.toString(), haruHeaders("$playerOrigin/"), HARU_NO_CACHE), HARU_NAME)
                .parseAs<HaruStreamDto>()
        } catch (_: ProviderVerificationRequired) {
            null
        } catch (_: HttpException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }
    }

    /** Swaps only the host/port of [baseApi] to [poolHost] when advertised by metadata. */
    private fun haruPoolApiUrl(baseApi: HttpUrl, poolHost: String?): HttpUrl {
        val host = poolHost?.trim()?.takeIf { it.isNotEmpty() } ?: return baseApi
        return runCatching {
            val parsed = "https://$host".toHttpUrl()
            baseApi.newBuilder()
                .host(parsed.host)
                .port(parsed.port)
                .build()
        }.getOrDefault(baseApi)
    }

    /** The player page `vs_src.php` names, or null when [origin] does not answer for the title. */
    private suspend fun haruEntry(origin: String, query: String, embedPath: String): HttpUrl? = try {
        protectedResponse(
            GET("$origin/vs_src.php?$query", haruHeaders("$origin$embedPath"), HARU_NO_CACHE),
            HARU_NAME,
        )
            .parseAs<HaruEntryDto>().src?.toHttpUrlOrNull()
    } catch (_: HttpException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }

    /** The stream URLs of [stream]: opened with the module the reply names, or plain when it is not sealed. */
    private suspend fun haruStreamUrls(stream: HaruStreamDto, playerOrigin: String): List<String> {
        val urls = when (val listed = stream.data?.streamUrls) {
            is JsonArray -> listed.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> {
                if (!listed.isString) return emptyList()
                val wasm = stream.vs?.wasmUrl?.let { module ->
                    try {
                        client.newCall(GET(module, haruHeaders("$playerOrigin/"), HARU_NO_CACHE))
                            .awaitSuccess()
                            .use { it.body.bytes() }
                    } catch (_: HttpException) {
                        null
                    } catch (_: IOException) {
                        null
                    }
                } ?: stream.vs?.wasm?.decodeBase64()?.toByteArray()
                    ?: return emptyList()
                VidSrcCipher.open(listed.content, wasm)
            }
            else -> emptyList()
        }
        return urls.filter { it.startsWith("http") }
    }

    private fun haruSubtitles(stream: HaruStreamDto, subLimit: Int): List<Track> {
        if (subLimit <= 0) return emptyList()
        return stream.defaultSubs.orEmpty()
            .filter { it.url?.startsWith("http") == true }
            .sortedByDescending { it.lang?.startsWith("English", ignoreCase = true) == true }
            .take(subLimit)
            .map { Track(it.url!!, it.lang?.takeIf { lang -> lang.isNotBlank() } ?: "Unknown") }
    }

    /**
     * One mirror's rows. Rewrites static `/pl/<P>` to `/pli/<P>` and adaptive/photo-prepend
     * `/pla/<P>` or `/plp/<P>[/<Q>]` to `/plai/<P>/master.m3u8` so tokens are server-stamped and
     * segments are served as plain fMP4 rather than photo-prepended MPEG-TS.
     */
    private suspend fun haruStream(url: String, streamHeaders: Headers, apiToken: String, subtitles: List<Track>): List<Video> {
        val stream = url.toHttpUrlOrNull() ?: return emptyList()
        val token = haruToken(stream, streamHeaders, apiToken) ?: return emptyList()
        for (candidate in haruStreamCandidates(stream)) {
            val master = candidate.newBuilder().addQueryParameter("token", token).build().toString()
            val rows = hlsRows(master, streamHeaders, subtitles) { height -> haruLabel(height, subtitles.size) }
            if (rows.isNotEmpty()) return rows
        }
        return emptyList()
    }

    /** Rewrites [stream]'s path for native token-stamped playback while keeping query/fragment intact. */
    private fun haruStreamCandidates(stream: HttpUrl): List<HttpUrl> {
        val path = stream.encodedPath
        val candidates = mutableListOf<HttpUrl>()
        val adaptive = HARU_ADAPTIVE_PL_REGEX.find(path)
        if (adaptive != null) {
            val id = adaptive.groupValues[1]
            val plaiPath = HARU_ADAPTIVE_PL_REGEX.replaceFirst(path, "/plai/$id/master.m3u8")
            candidates += stream.newBuilder().encodedPath(plaiPath).build()
            if (adaptive.value.startsWith("/plp/")) {
                val pliPath = HARU_ADAPTIVE_PL_REGEX.replaceFirst(path, "/pli/$id")
                candidates += stream.newBuilder().encodedPath(pliPath).build()
            }
        } else {
            val staticMatch = HARU_STATIC_PL_REGEX.find(path)
            if (staticMatch != null) {
                val pliPath = HARU_STATIC_PL_REGEX.replaceFirst(
                    path,
                    "/pli/${staticMatch.groupValues[1]}${staticMatch.groupValues[2]}",
                )
                candidates += stream.newBuilder().encodedPath(pliPath).build()
            }
        }
        candidates += stream
        return candidates.distinct()
    }

    private suspend fun haruToken(stream: HttpUrl, streamHeaders: Headers, apiToken: String): String? {
        // The reply is the JWT itself, as plain text. A 429 is the throttle, waited out in steps that
        // together cover its ten seconds. The cache is looked at again each time because a request
        // made at the same moment for the same host may have filled it meanwhile.
        val tokenUrl = "${stream.scheme}://${stream.host}/generate.php".toHttpUrl()
            .newBuilder()
            .addQueryParameter("api_token", apiToken)
            .build()
            .toString()
        for (attempt in 0 until HARU_TOKEN_ATTEMPTS) {
            if (attempt > 0) delay(HARU_TOKEN_RETRY_MS)
            val now = System.currentTimeMillis()
            haruTokens[stream.host]?.takeIf { it.expiresAt > now }?.let { return it.value }
            val (code, body) = try {
                client.newCall(GET(tokenUrl, streamHeaders, HARU_NO_CACHE)).await()
                    .use { it.code to it.body.string().trim() }
            } catch (_: IOException) {
                return null
            }
            if (code == THROTTLED) continue
            if (code !in 200..299 || !HARU_TOKEN_REGEX.matches(body)) return null
            haruTokens[stream.host] = HaruToken(body, now + HARU_TOKEN_TTL_MS)
            return body
        }
        return null
    }

    private fun haruLabel(height: String, subCount: Int): String = listOfNotNull(
        HARU_NAME,
        height,
        "HLS",
        "$subCount subs".takeIf { subCount > 0 },
    ).joinToString(" · ")

    // ==================== ZxcStream (Flux) backend =====================

    /** What the current VidStuck player sends when embedded by ZxcStream. */
    private class FluxMedia(
        val tmdbId: String,
        val title: String,
        val year: String,
        val date: String,
        val latestDate: String?,
        val imdbId: String?,
        val season: Int?,
        val episode: Int?,
    ) {
        val type = if (season == null || episode == null) "movie" else "tv"

        /** The page the browser would be on; the backend checks the Origin and is happy with this Referer. */
        val referer = if (type == "movie") "$FLUX_ORIGIN/embed/movie/$tmdbId" else "$FLUX_ORIGIN/embed/tv/$tmdbId/$season/$episode"
    }

    private class FluxToken(val value: String, val timestamp: String, val sessionId: String? = null)

    private class FluxLink(val server: String, val url: String, val height: Int?, val type: String)

    private fun fluxHeaders(referer: String): Headers = headers.newBuilder()
        .set("Accept", "application/json, text/plain, */*")
        .set("Origin", FLUX_ORIGIN)
        .set("Referer", referer)
        .build()

    private fun fluxHeaders(media: FluxMedia): Headers = fluxHeaders(media.referer)

    /**
     * ZxcStream's main player now embeds VidStuck. Read its metadata, mint its per-server token,
     * and open the returned links locally. Unlike the old Alatreon path, Andromeda can return
     * DASH as well as HLS; handing a DASH link to PlaylistUtils silently loses that stream.
     */
    private suspend fun fluxVideos(
        tmdbId: String,
        title: String,
        year: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        if (tmdbId.isBlank()) return emptyList()
        val type = if (isMovie) "movie" else "tv"
        val season = if (isMovie) null else seasonId.toIntOrNull()
        val episode = if (isMovie) null else episodeId.toIntOrNull()
        if (!isMovie && (season == null || episode == null)) return emptyList()

        val referer = if (isMovie) "$FLUX_ORIGIN/embed/movie/$tmdbId" else "$FLUX_ORIGIN/embed/tv/$tmdbId/$season/$episode"
        val detailsToken = fluxToken(FLUX_DETAILS_PATH, tmdbId, type, season, episode, referer) ?: return emptyList()
        val detailsUrl = "$FLUX_ORIGIN/backend/tmdb/details/$type/$tmdbId".toHttpUrl().newBuilder().apply {
            addQueryParameter("language", "en-US")
            addQueryParameter(ZxcCipher.PATH, FLUX_DETAILS_PATH)
            addQueryParameter(ZxcCipher.TIMESTAMP, detailsToken.timestamp)
            addQueryParameter(ZxcCipher.TICKET, detailsToken.value)
            detailsToken.sessionId?.let { addQueryParameter("sessionId", it) }
            if (season != null && episode != null) {
                addQueryParameter(ZxcCipher.SEASON, season.toString())
                addQueryParameter(ZxcCipher.EPISODE, episode.toString())
            }
        }.build()
        val details = protectedResponse(
            GET(detailsUrl, fluxHeaders(referer)),
            FLUX_NAME,
        ).parseAs<FluxDetailsDto>()
        val date = details.releaseDate?.takeIf { it.isNotBlank() }
            ?: details.firstAirDate?.takeIf { it.isNotBlank() }
            ?: year.takeIf { it.isNotBlank() }?.let { "$it-01-01" }
            ?: return emptyList()
        val media = FluxMedia(
            tmdbId = tmdbId,
            title = details.title ?: details.name ?: title,
            year = date.take(4),
            date = date,
            latestDate = details.lastAirDate,
            imdbId = details.imdbId,
            season = season,
            episode = episode,
        )

        return coroutineScope {
            val subtitles = async { fluxSubtitles(media, subLimit) }
            val challenge = AtomicReference<Throwable?>(null)
            val streamHeaders = headers.newBuilder()
                .set("Referer", "$FLUX_ORIGIN/")
                .set("Origin", FLUX_ORIGIN)
                .build()
            val videos = FLUX_SERVERS.parallelCatchingFlatMap { server ->
                try {
                    fluxServerVideos(server, media, subtitles, streamHeaders)
                } catch (e: IOException) {
                    if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                    throw e
                } catch (e: ProviderVerificationRequired) {
                    challenge.compareAndSet(null, e)
                    throw e
                }
            }
            if (videos.isEmpty()) {
                subtitles.cancel()
                challenge.get()?.let { throw it }
                return@coroutineScope emptyList()
            }
            videos
        }
    }

    /**
     * Resolves one Flux server all the way to playable rows. Milky Way rotates across a pool of
     * Cloudflare Workers proxies where some workers answer HTTP 451; retrying with a fresh token
     * rotates onto a live worker without retrying servers that cleanly report no links.
     */
    private suspend fun fluxServerVideos(
        server: FluxServer,
        media: FluxMedia,
        subtitles: Deferred<List<Track>>,
        streamHeaders: Headers,
    ): List<Video> {
        repeat(FLUX_SERVER_ATTEMPTS) {
            val links = fluxLinks(server, media)
            if (links.isEmpty()) return emptyList()
            val tracks = subtitles.await()
            val resolved = links.parallelCatchingFlatMap { link ->
                fluxLinkVideos(link, streamHeaders, tracks)
            }
            if (resolved.isNotEmpty()) return resolved
        }
        return emptyList()
    }

    private suspend fun fluxLinkVideos(
        link: FluxLink,
        streamHeaders: Headers,
        tracks: List<Track>,
    ): List<Video> = if (link.type == "hls" || link.type == "m3u8") {
        hlsRows(
            url = link.url,
            streamHeaders = streamHeaders,
            subtitles = tracks,
            hinted = true,
            fallbackQuality = link.height?.let { "${it}p" } ?: "Auto",
        ) { height ->
            val resolvedHeight = height.takeIf { it != "Auto" } ?: link.height?.let { "${it}p" } ?: "Auto"
            fluxLabel(link.server, resolvedHeight, tracks.size, "HLS")
        }
    } else if (link.type == "dash" || link.type == "mpd") {
        fluxDashVideos(link, streamHeaders, tracks)
    } else {
        listOf(
            Video(
                videoUrl = link.url,
                videoTitle = fluxLabel(link.server, link.height?.let { "${it}p" } ?: "Auto", tracks.size, "MP4"),
                headers = streamHeaders,
                subtitleTracks = tracks,
            ),
        )
    }

    /**
     * Some Andromeda MPDs contain bare ampersands in signed template attributes. Browser players
     * tolerate those, but native XML parsers reject them. Re-serialize the complete document as
     * XML, preserving the original HTTP base and every audio/quality representation.
     */
    private suspend fun fluxDashVideos(link: FluxLink, streamHeaders: Headers, subtitles: List<Track>): List<Video> {
        val (url, body) = client.newCall(GET(link.url, streamHeaders)).awaitSuccess().use {
            it.request.url to it.body.string()
        }
        val document = Jsoup.parse(body, url.toString(), org.jsoup.parser.Parser.xmlParser())
        document.outputSettings().syntax(org.jsoup.nodes.Document.OutputSettings.Syntax.xml).prettyPrint(false)
        val mpd = document.getElementsByTag("MPD").firstOrNull() ?: return emptyList()
        if (mpd.getElementsByTag("ContentProtection").isNotEmpty()) return emptyList()
        val representations = mpd.getElementsByTag("Representation")
        val height = representations.mapNotNull { it.attr("height").toIntOrNull() }.maxOrNull() ?: link.height
        val hevc = representations.any { it.attr("codecs").contains("hev1", true) || it.attr("codecs").contains("hvc1", true) }
        if (mpd.children().none { it.tagName() == "BaseURL" }) {
            mpd.prependElement("BaseURL").text(url.toString())
        }
        if (!resolveDashBaseUrls(mpd, url)) return emptyList()

        // A real .mpd file also gives extension-based players the correct container for the
        // provider's extensionless proxy URLs. This is the same strategy Sora uses.
        val directory = File(System.getProperty("java.io.tmpdir") ?: ".").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - FLUX_DASH_CACHE_TTL_MS
        directory.listFiles { file -> file.name.startsWith(FLUX_DASH_CACHE_PREFIX) && file.lastModified() < cutoff }
            ?.forEach { it.delete() }
        val manifest = File.createTempFile(FLUX_DASH_CACHE_PREFIX, ".mpd", directory).apply { writeText(document.outerHtml()) }
        return listOf(
            Video(
                videoUrl = manifest.toURI().toString(),
                videoTitle = fluxLabel(link.server, height?.let { "${it}p" } ?: "Auto", subtitles.size, "DASH", hevc),
                headers = streamHeaders,
                subtitleTracks = subtitles,
            ),
        )
    }

    /** Resolves relative `<BaseURL>` children recursively across MPD, Period, AdaptationSet and Representation. */
    private fun resolveDashBaseUrls(element: Element, parentBase: HttpUrl): Boolean {
        val directBases = element.children().filter { it.tagName() == "BaseURL" }
        var effectiveBase = parentBase
        if (directBases.isNotEmpty()) {
            directBases.forEach { base ->
                val resolved = parentBase.resolve(base.text().trim()) ?: return false
                base.text(resolved.toString())
            }
            effectiveBase = directBases.first().text().toHttpUrlOrNull() ?: return false
        }
        for (child in element.children()) {
            if (child.tagName() in FLUX_DASH_BASE_TAGS && !resolveDashBaseUrls(child, effectiveBase)) {
                return false
            }
        }
        return true
    }

    /** The playable links [server] gives for [media], opened. */
    private suspend fun fluxLinks(server: FluxServer, media: FluxMedia): List<FluxLink> {
        val token = fluxToken(server.key, media) ?: return emptyList()
        val url = fluxUrl("$FLUX_ORIGIN/backend/servers/${server.key}", server.key, token, media)
        val reply = protectedResponse(GET(url.toString(), fluxHeaders(media)), FLUX_NAME).parseAs<FluxSourcesDto>()
        if (!reply.success) return emptyList()

        return reply.links.orEmpty()
            .filter { it.type?.lowercase() in setOf("hls", "m3u8", "dash", "mpd", "mp4") }
            .mapNotNull { link ->
                val opened = link.link?.let(ZxcCipher::decryptLink)
                    ?.let { FLUX_ORIGIN.toHttpUrl().resolve(it)?.toString() }
                    ?: return@mapNotNull null
                FluxLink(server.label, opened, link.resolution?.contentOrNull?.toIntOrNull()?.takeIf { it > 0 }, link.type!!.lowercase())
            }
            // A server repeats one URL under each resolution it lists.
            .distinctBy { it.url }
    }

    /** The captions the site lists for [media], English first. Never throws: subtitles are not worth a row. */
    private suspend fun fluxSubtitles(media: FluxMedia, subLimit: Int): List<Track> {
        if (subLimit <= 0) return emptyList()
        return try {
            val token = fluxToken(FLUX_SUBTITLE_PATH, media) ?: return emptyList()
            val url = fluxUrl("$FLUX_SUBTITLE_ORIGIN/backend/subtitle", FLUX_SUBTITLE_PATH, token, media)
            protectedResponse(GET(url.toString(), fluxHeaders(media)), FLUX_NAME).parseAs<FluxCaptionsDto>()
                .captions.orEmpty()
                .filter { it.file?.startsWith("http") == true }
                .sortedByDescending { it.display.equals("English", ignoreCase = true) }
                .take(subLimit)
                .map { Track(it.file!!, it.display?.takeIf { display -> display.isNotBlank() } ?: "Unknown") }
        } catch (_: HttpException) {
            emptyList()
        } catch (_: IOException) {
            emptyList()
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: ProviderUnavailable) {
            emptyList()
        }
    }

    /** The token for [path], with the same encrypted identity the current player sends. */
    private suspend fun fluxToken(path: String, media: FluxMedia): FluxToken? = fluxToken(
        path = path,
        tmdbId = media.tmdbId,
        type = media.type,
        season = media.season,
        episode = media.episode,
        referer = media.referer,
    )

    private suspend fun fluxToken(
        path: String,
        tmdbId: String,
        type: String,
        season: Int?,
        episode: Int?,
        referer: String,
    ): FluxToken? {
        val identity = buildJsonObject {
            put("id", tmdbId)
            put("media_type", type)
            put("path", path)
            season?.let { put("season", it) }
            episode?.let { put("episode", it) }
        }.toString()
        val body = buildJsonObject {
            put(ZxcCipher.ID, tmdbId)
            put(ZxcCipher.MEDIA_TYPE, type)
            put(ZxcCipher.PATH, path)
            put(ZxcCipher.TOKEN_IDENTITY_KEY, ZxcCipher.encryptFrontendToken(identity))
            season?.let { put(ZxcCipher.SEASON, it) }
            episode?.let { put(ZxcCipher.EPISODE, it) }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)

        repeat(FLUX_TOKEN_ATTEMPTS) {
            val reply = try {
                protectedResponse(
                    POST("$FLUX_ORIGIN${ZxcCipher.TOKEN_ENDPOINT}", fluxHeaders(referer), body),
                    FLUX_NAME,
                ).parseAs<FluxTokenDto>()
            } catch (_: HttpException) {
                null
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) throw e
                null
            } catch (_: SerializationException) {
                null
            }
            val token = reply?.token?.takeIf { it.isNotBlank() }
            val timestamp = reply?.ts?.contentOrNull?.takeIf { it.isNotBlank() }
            val sessionId = reply?.sessionId?.takeIf { it.isNotBlank() }
            if (token != null && timestamp != null) return FluxToken(token, timestamp, sessionId)
        }
        return null
    }

    /** [base] with every field the backend reads; the token is the one minted for [path]. */
    private fun fluxUrl(base: String, path: String, token: FluxToken, media: FluxMedia): HttpUrl = base.toHttpUrl().newBuilder().apply {
        addQueryParameter(ZxcCipher.ID, media.tmdbId)
        addQueryParameter(ZxcCipher.PATH, path)
        addQueryParameter(ZxcCipher.MEDIA_TYPE, media.type)
        addQueryParameter(ZxcCipher.TIMESTAMP, token.timestamp)
        addQueryParameter(ZxcCipher.TICKET, token.value)
        token.sessionId?.let { addQueryParameter("sessionId", it) }
        addQueryParameter(ZxcCipher.TITLE, media.title)
        addQueryParameter(ZxcCipher.YEAR, media.year)
        addQueryParameter(ZxcCipher.DATE, media.date)
        media.imdbId?.takeIf { it.isNotBlank() }?.let { addQueryParameter(ZxcCipher.IMDB_ID, it) }
        media.latestDate?.takeIf { media.type == "tv" && it.isNotBlank() }?.let { addQueryParameter(ZxcCipher.LATEST_DATE, it) }
        media.season?.let { addQueryParameter(ZxcCipher.SEASON, it.toString()) }
        media.episode?.let { addQueryParameter(ZxcCipher.EPISODE, it.toString()) }
    }.build()

    private fun fluxLabel(server: String, quality: String, subCount: Int, container: String, hevc: Boolean = false): String = listOfNotNull(
        "$FLUX_NAME/$server",
        quality,
        container,
        "HEVC".takeIf { hevc },
        "$subCount subs".takeIf { subCount > 0 },
    ).joinToString(" · ")

    // ===================== HollyMovieHD (Aki) backend =====================

    private suspend fun akiVideos(
        tmdbId: String,
        title: String,
        year: String,
        imdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> = aki.streams(
        title,
        year,
        tmdbId,
        imdbId,
        seasonId.toIntOrNull() ?: 1,
        episodeId.toIntOrNull() ?: 1,
        isMovie,
        subLimit,
    ).parallelCatchingFlatMap { stream ->
        hlsRows(stream.url, stream.headers, stream.subtitles, hinted = true) { quality ->
            listOfNotNull(
                "$AKI_NAME/${stream.name}",
                quality,
                "HLS",
                "${stream.subtitles.size} subs".takeIf { stream.subtitles.isNotEmpty() },
            ).joinToString(" · ")
        }.parallelMapNotNull { video ->
            val videoHeaders = video.headers ?: stream.headers
            // GoodStream frequently pairs a working LS mirror (papacdn*) with an unreachable
            // GS/LS CDN (letsgocdn* failing TLS). Verify the first media segment so dead rows
            // are dropped instead of sitting ahead of playable ones, while capturing the height
            // in the same pass so [withResolutions] does not fetch the playlist a second time.
            val titled = if (!labelHasHeight(video.videoTitle)) {
                when (val probed = StreamProbe.probe(streamProbeClient, video.videoUrl, videoHeaders, range = false)) {
                    is StreamProbe.Resolution -> {
                        val height = StreamProbe.heightClass(probed.width, probed.height)
                        labelWithHeight(video.videoTitle, if (height >= 2160) "4K" else "${height}p")
                    }
                    StreamProbe.Gone -> return@parallelMapNotNull null
                    StreamProbe.Unknown -> {
                        if (!akiSegmentPlayable(video.videoUrl, videoHeaders)) return@parallelMapNotNull null
                        video.videoTitle
                    }
                }
            } else {
                if (!akiSegmentPlayable(video.videoUrl, videoHeaders)) return@parallelMapNotNull null
                video.videoTitle
            }
            // GoodStream's masters and renditions both use extensionless routes. Apply the
            // same client-side hint used by the other servers, preserving every query token.
            val playable = hlsHintedUrl(video.videoUrl) ?: video.videoUrl
            Video(
                videoUrl = playable,
                videoTitle = titled,
                headers = video.headers,
                subtitleTracks = video.subtitleTracks,
                audioTracks = video.audioTracks,
            )
        }
    }

    /**
     * Checks that an Aki HLS playlist resolves to a reachable, non-HTML media segment.
     *
     * Unlike [StreamProbe.probe], a TLS/connection failure on the segment host drops the row
     * immediately rather than keeping it as [StreamProbe.Unknown].
     */
    private suspend fun akiSegmentPlayable(playlistUrl: String, streamHeaders: Headers): Boolean = try {
        val base = playlistUrl.toHttpUrlOrNull() ?: return false
        val body = streamProbeClient.newCall(GET(playlistUrl, streamHeaders)).await().use { response ->
            if (!response.isSuccessful) return false
            response.peekBody(HLS_HEAD_BYTES).string()
        }
        if (!body.trimStart().startsWith("#EXTM3U")) return false
        val firstUri = body.lineSequence()
            .map(String::trim)
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return false
        val targetUrl = base.resolve(firstUri)?.toString() ?: return false
        if ("#EXT-X-STREAM-INF" in body) {
            return akiSegmentPlayable(targetUrl, streamHeaders)
        }
        val segmentHeaders = streamHeaders.newBuilder().set("Range", "bytes=0-65535").build()
        streamProbeClient.newCall(GET(targetUrl, segmentHeaders)).await().use { response ->
            if (!response.isSuccessful) return false
            val source = response.body.source()
            source.request(AKI_SEGMENT_PROBE_BYTES)
            val bytes = source.buffer.readByteArray(minOf(AKI_SEGMENT_PROBE_BYTES, source.buffer.size))
            bytes.isNotEmpty() && !StreamProbe.isNonMedia(bytes)
        }
    } catch (_: IOException) {
        false
    }

    // ======================== Vidrock (Ishi) backend ========================

    /** Vidrock's CDNs answer 403 to a request without both its Referer and its Origin. */
    private val ishiHeaders: Headers
        get() = headers.newBuilder()
            .set("Accept", "*/*")
            .set("Referer", "$ISHI_ORIGIN/")
            .set("Origin", ISHI_ORIGIN)
            .build()

    /**
     * Vidrock keys everything by TMDB id: `/api/tv/<id>/<season>/<episode>` or `/api/movie/<id>` answers
     * with one object per upstream (Nova, Atlas, Orion, Luna, Astra, Lyra and three Indian-language
     * slots), each holding a sealed stream URL that [VidrockCipher] opens. A slot with no stream has an
     * empty `url`. Captions come from a separate host, `sub.vdrk.site`, with no headers.
     *
     * Checked on 30 October 2026 against the API on over 40 titles (films and episodes): Orion and Luna
     * answered for nearly all, a few had only one of them or neither, no other slot ever held a stream,
     * and every answer was HLS. Lupin S1E1 and Fight Club were then run through this code and each row
     * followed to its first segment with the headers above, all MPEG-TS: Orion is H.264 at 1080p, 720p
     * and 360p with segments named `page-N.html`, Luna is H.264 at up to 1080p on rotating workers.dev
     * hosts whose master, playlists and segments carry no file extension. FFmpeg 9 played Orion's
     * playlist as it stands and refused Luna's segment names until told `extension_picky 0`, as with
     * Flux, Koto, Dave and Jay; whether the app's player does is untested. A source whose playlist does
     * not load costs only its own rows.
     */
    private suspend fun ishiVideos(
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        val path = if (isMovie) "movie/$tmdbId" else "tv/$tmdbId/$seasonId/$episodeId"
        return coroutineScope {
            val captions = async { ishiSubtitles(path, subLimit) }
            val reply = client.newCall(GET("$ISHI_API_BASE/$path", ishiHeaders)).awaitSuccess().parseAs<JsonObject>()
            val streams = reply.mapNotNull { (name, element) ->
                if (name in ISHI_SKIPPED_SERVERS) return@mapNotNull null
                // A slot is an object, but the player skips anything else rather than fail, so do the same.
                val source = runCatching { element.parseAs<IshiSourceDto>() }.getOrNull() ?: return@mapNotNull null
                if (!source.type.equals("hls", ignoreCase = true)) return@mapNotNull null
                val url = source.url?.takeIf { it.isNotBlank() }?.let(VidrockCipher::decrypt)
                    ?.takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                Triple(name, source.language?.trim()?.takeIf { it.isNotBlank() }, url)
            }
            val tracks = captions.await()

            streams.parallelCatchingFlatMap { (name, language, url) ->
                hlsRows(url, ishiHeaders, tracks, hinted = true) { quality ->
                    listOfNotNull(
                        "$ISHI_NAME/$name",
                        quality,
                        language,
                        "HLS",
                        "${tracks.size} subs".takeIf { tracks.isNotEmpty() },
                    ).joinToString(" · ")
                }.map { video ->
                    // Luna's master and renditions are extensionless; Orion's already end in .m3u8 and pass
                    // through. The fragment is the same client-side hint the other servers use.
                    val playable = hlsHintedUrl(video.videoUrl) ?: return@map video
                    Video(videoUrl = playable, videoTitle = video.videoTitle, headers = video.headers, subtitleTracks = video.subtitleTracks, audioTracks = video.audioTracks)
                }
            }
        }
    }

    /** The captions Vidrock lists for [path], English first. Never throws: subtitles are not worth a row. */
    private suspend fun ishiSubtitles(path: String, subLimit: Int): List<Track> {
        if (subLimit <= 0) return emptyList()
        return try {
            client.newCall(GET("$ISHI_SUBTITLE_BASE/$path", headers)).awaitSuccess().parseAs<List<IshiCaptionDto>>()
                .mapNotNull { caption ->
                    // The file names hold spaces ("English - English.vtt"); parsing percent-encodes them.
                    val file = caption.file?.toHttpUrlOrNull() ?: return@mapNotNull null
                    Track(file.toString(), ishiCaptionLabel(caption.label))
                }
                .sortedByDescending { it.lang.startsWith("English", ignoreCase = true) }
                .take(subLimit)
        } catch (_: HttpException) {
            emptyList()
        } catch (_: IOException) {
            emptyList()
        } catch (_: SerializationException) {
            emptyList()
        }
    }

    /** "English - English (SDH)" reads "English (SDH)"; "Arabic - Arabic" reads "Arabic". */
    private fun ishiCaptionLabel(label: String?): String {
        val text = label?.trim().orEmpty().ifEmpty { return "Unknown" }
        val language = text.substringBefore(" - ")
        val named = text.substringAfter(" - ", "")
        return if (named.startsWith(language, ignoreCase = true)) named else text
    }

    // ======================== VidFast (Wave) backend ========================

    /**
     * Native VidFast Protection Client v3 flow (see [VidFastClient]):
     *
     *  1. `GET /movie/{tmdb}` (or `/tv/{tmdb}/{s}/{e}`) extracts `en`, `artifact`, and `material`.
     *  2. The polymorphic artifact chunk yields the pinned server ECDH key, API base, and manifest.
     *  3. `vm-key-v2` decrypts the `VMC3` constant pools (cached per manifest) to locate the live
     *     `servers` and `fetch` slugs, and signed ECDH/ECDSA/HKDF/AES-GCM POSTs retrieve the
     *     server list and each server's stream payload directly — no external helper required.
     *  4. Subtitles come from both inline `stream.tracks` and `/wyzie` (fetched in parallel).
     */
    private suspend fun vidFastVideos(
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Video> {
        if (tmdbId.isBlank()) return emptyList()

        val path = if (isMovie) {
            "movie/$tmdbId"
        } else {
            "tv/$tmdbId/$seasonId/$episodeId"
        }

        val session = vidFast.openSession(path) ?: return emptyList()
        val serverList = vidFast.servers(session)
        val selected = serverList.filter { server -> server.name in VIDFAST_SERVERS }
        if (selected.isEmpty()) return emptyList()

        return coroutineScope {
            val wyzieSubs = async { vidFastSubtitles(tmdbId, seasonId, episodeId, isMovie, subLimit) }
            val challenge = AtomicReference<Throwable?>(null)

            // Servers are independent, so one failing or returning 404 must not lose the others.
            val videos = selected.parallelCatchingFlatMap { server ->
                val data = server.data?.takeIf { it.isNotBlank() }
                    ?: return@parallelCatchingFlatMap emptyList()
                val stream = try {
                    vidFast.fetchStream(session, data)
                } catch (e: IOException) {
                    if (e.isCloudflareChallengeError()) challenge.compareAndSet(null, e)
                    throw e
                } catch (e: ProviderVerificationRequired) {
                    challenge.compareAndSet(null, e)
                    throw e
                } ?: return@parallelCatchingFlatMap emptyList()
                vidFastVideosForStream(server, stream, wyzieSubs.await(), subLimit)
            }
            if (videos.isEmpty()) {
                wyzieSubs.cancel()
                challenge.get()?.let { throw it }
            }
            videos
        }
    }

    private suspend fun vidFastVideosForStream(
        server: VidFastServerDto,
        stream: VidFastStreamDto,
        wyzieSubtitles: List<Track>,
        subLimit: Int,
    ): List<Video> {
        val rawUrl = stream.url?.takeIf { it.isNotBlank() } ?: return emptyList()
        val parsed = stripFastStreamParams(rawUrl)
        val url = parsed.url

        // Honour faststream-headers when present; otherwise send VidFast's Origin/Referer unless
        // the server flags noReferrer.
        val playbackHeaders = when {
            parsed.headers.isNotEmpty() -> headers.newBuilder().apply {
                removeAll("X-Requested-With")
                removeAll("Referer")
                removeAll("Origin")
                parsed.headers.forEach { (k, v) -> set(k, v) }
            }.build()
            stream.noReferrer -> headers.newBuilder()
                .removeAll("X-Requested-With")
                .removeAll("Referer")
                .removeAll("Origin")
                .build()
            else -> vidFastHeaders()
        }

        val inlineTracks = vidFastInlineTracks(stream.tracks)
        val subtitles = (inlineTracks + wyzieSubtitles)
            .distinctBy { it.url }
            .sortedBy { track -> if (track.lang.startsWith("English", true)) 0 else 1 }
            .take(subLimit.coerceAtLeast(0))

        val name = server.name?.takeIf { it.isNotBlank() } ?: VIDFAST_NAME
        val quality = if (stream.is4k) "4K" else "Auto"
        val lower = url.lowercase()
        val isDash = parsed.mode.equals("accelerated_dash", ignoreCase = true) || ".mpd" in lower
        val isMp4 = stream.mp4 || parsed.mode.equals("accelerated_mp4", ignoreCase = true) ||
            (".mp4" in lower && ".m3u8" !in lower)

        // Progressive MP4 and DASH manifests are handed to the player directly.
        if (isMp4 || isDash) {
            val label = vidFastLabel(name, quality, url, isMp4, isDash, subtitles.size)
            return listOf(
                Video(
                    videoUrl = url,
                    videoTitle = label,
                    headers = playbackHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }

        return hlsRows(
            url = url,
            streamHeaders = playbackHeaders,
            subtitles = subtitles,
            hinted = true,
            fallbackQuality = quality,
        ) { res ->
            vidFastLabel(name, res, url, isMp4 = false, isDash = false, subCount = subtitles.size)
        }
    }

    private data class FastStreamUrl(
        val url: String,
        val headers: Map<String, String>,
        val mode: String?,
    )

    /** Mirrors VidFast VM syscall 2: strips `faststream-headers` and `faststream-mode` from a resolved URL. */
    private fun stripFastStreamParams(rawUrl: String): FastStreamUrl {
        val parsed = rawUrl.toHttpUrlOrNull() ?: return FastStreamUrl(rawUrl, emptyMap(), null)
        val headersJson = parsed.queryParameter("faststream-headers")
        val mode = parsed.queryParameter("faststream-mode")
        if (headersJson == null && mode == null) return FastStreamUrl(rawUrl, emptyMap(), null)
        val customHeaders = headersJson?.let { raw ->
            runCatching {
                nexusJson.parseToJsonElement(raw).let { el ->
                    (el as? JsonObject)?.mapNotNull { (k, v) ->
                        val value = (v as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                        k to value
                    }?.toMap()
                }
            }.getOrNull()
        }.orEmpty()
        val cleanUrl = parsed.newBuilder()
            .removeAllQueryParameters("faststream-headers")
            .removeAllQueryParameters("faststream-mode")
            .build()
            .toString()
        return FastStreamUrl(cleanUrl, customHeaders, mode)
    }

    private fun vidFastInlineTracks(tracks: List<JsonElement>): List<Track> = tracks.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull
        if (kind != null && !kind.equals("captions", true) && !kind.equals("subtitles", true)) {
            return@mapNotNull null
        }
        val file = ((obj["file"] ?: obj["url"] ?: obj["src"]) as? JsonPrimitive)?.contentOrNull
            ?.toHttpUrlOrNull()?.toString()
            ?: return@mapNotNull null
        val label = ((obj["label"] ?: obj["display"] ?: obj["language"]) as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: "Unknown"
        Track(file, label)
    }

    /**
     * Fetches subtitles from `/wyzie`.
     *
     * Plain JSON, so English is preferred and the rest follow, matching how the other backends
     * order their tracks.
     */
    private suspend fun vidFastSubtitles(
        tmdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        subLimit: Int,
    ): List<Track> {
        if (subLimit <= 0) return emptyList()

        val url = "$VIDFAST_ORIGIN/wyzie".toHttpUrl().newBuilder().apply {
            addQueryParameter("id", tmdbId)
            if (!isMovie) {
                addQueryParameter("season", seasonId)
                addQueryParameter("episode", episodeId)
            }
        }.build().toString()

        val tracks = runCatching {
            client.newCall(GET(url, vidFastHeaders()))
                .awaitSuccess()
                .use { nexusJson.decodeFromString<List<VidFastSubtitleDto>>(it.body.string()) }
        }.getOrNull().orEmpty()

        return tracks
            .mapNotNull { track ->
                val file = track.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = track.display?.takeIf { it.isNotBlank() }
                    ?: track.language?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                Track(subtitleHintedUrl(file, "srt", name), name)
            }
            .sortedBy { track -> if (track.lang.startsWith("English", true)) 0 else 1 }
            .take(subLimit)
    }

    /**
     * Headers for VidFast streams and the subtitle endpoint.
     *
     * `X-Requested-With` is deliberately absent: the embed page answers 403 to a request carrying it.
     */
    private fun vidFastHeaders(): Headers = headers.newBuilder()
        .removeAll("X-Requested-With")
        .set("Referer", "$VIDFAST_ORIGIN/")
        .set("Origin", VIDFAST_ORIGIN)
        .build()

    private fun vidFastLabel(
        server: String,
        quality: String,
        url: String,
        isMp4: Boolean,
        isDash: Boolean,
        subCount: Int,
    ): String {
        val parts = mutableListOf("$VIDFAST_NAME/$server", quality)
        when {
            isMp4 -> parts += "MP4"
            isDash -> parts += "DASH"
            ".m3u8" in url.lowercase() -> parts += "HLS"
        }
        if (subCount > 0) parts += "$subCount subs"
        return parts.joinToString(" · ")
    }

    // ======================== Nexus (Art) backend ========================

    private val nexusJson = Json { ignoreUnknownKeys = true }

    /**
     * Builds the plaintext the encrypted `?q=` parameter carries.
     *
     * `_req_ts` and `_req_salt` mirror what the site's own client appends; the
     * backend tolerates them and echoes them back. Assembled through
     * JsonObject rather than string concatenation so a value needing escaping
     * cannot produce malformed JSON.
     *
     * Deliberately omits `method`. Sending `method=dl` restricts /api/servers
     * to the four providers that expose downloadable files; without it the same
     * call advertises all 27, including the DASH-only ones. The site's own
     * player sends no `method` here.
     */
    private fun nexusPayload(
        tmdbId: Int,
        imdbId: String,
        type: String,
        seasonId: String,
        episodeId: String,
        provider: String? = null,
    ): String = buildJsonObject {
        put("tmdbId", tmdbId)
        put("imdb_id", imdbId)
        put("type", type)
        put("season", seasonId)
        put("episode", episodeId)
        if (provider != null) {
            put("provider", provider)
            put("ex_lang", false)
        }
        put("_req_ts", System.currentTimeMillis())
        put("_req_salt", randomSalt())
    }.toString()

    /**
     * Nexus is an independent backend, encrypted symmetrically in both
     * directions. /api/servers lists the scrapers carrying the title and
     * /api/sources resolves each one to direct files.
     *
     * Only the scrapers named in [enabledProviders] are resolved. The backend
     * advertises 27 and each is a separate upstream request, so resolving all
     * of them costs a burst of traffic for providers that mostly answer 404.
     */
    private suspend fun nexusVideos(
        tmdbId: String,
        imdbId: String,
        seasonId: String,
        episodeId: String,
        isMovie: Boolean,
        enabledProviders: Set<String>,
        retried: Boolean = false,
    ): List<Video> {
        if (enabledProviders.isEmpty()) return emptyList()

        val tmdbInt = tmdbId.toIntOrNull() ?: return emptyList()
        val type = if (isMovie) "movie" else "tv"
        val cryptoConfig = NexusCrypto.currentConfig()

        val serversQuery = NexusCrypto.encode(
            nexusPayload(tmdbInt, imdbId, type, seasonId, episodeId),
            cryptoConfig,
        )

        val nexusHeaders = headers.newBuilder()
            .set("Referer", "$NEXUS_ORIGIN/")
            .set("Accept", "application/json")
            .build()

        val serversUrl = "$NEXUS_API_BASE/api/servers?q=${URLEncoder.encode(serversQuery, "UTF-8")}"
        val serversBody = client.newCall(GET(serversUrl, nexusHeaders))
            .awaitSuccess()
            .bodyString()

        val envelope = nexusJson.decodeFromString<NexusEnvelopeDto>(serversBody)
        val serversJson = envelope.hash?.let { NexusCrypto.decode(it, cryptoConfig) }
        if (serversJson == null) {
            if (!retried &&
                NexusCrypto.refresh(client, NEXUS_ORIGIN, nexusHeaders, tmdbInt, isMovie, cryptoConfig)
            ) {
                return nexusVideos(
                    tmdbId,
                    imdbId,
                    seasonId,
                    episodeId,
                    isMovie,
                    enabledProviders,
                    retried = true,
                )
            }
            throw ProviderUnavailable(
                "$NEXUS_NAME returned an unreadable API response. Update Rentaro or try again later.",
            )
        }
        val servers = nexusJson.decodeFromString<NexusServersDto>(serversJson).servers
            .filter { it.isAvailable && it.scraper != null && it.scraper in enabledProviders }
        if (servers.isEmpty()) return emptyList()

        // Every scraper proxies a different upstream site, so one being down or
        // slow must not lose the rest.
        return servers.parallelCatchingFlatMap { server ->
            nexusSourcesForServer(
                server,
                tmdbInt,
                imdbId,
                type,
                seasonId,
                episodeId,
                nexusHeaders,
            )
        }
    }

    private suspend fun nexusSourcesForServer(
        server: NexusServerDto,
        tmdbId: Int,
        imdbId: String,
        type: String,
        seasonId: String,
        episodeId: String,
        nexusHeaders: Headers,
        retried: Boolean = false,
    ): List<Video> {
        val provider = server.scraper ?: return emptyList()
        val serverName = server.name ?: provider
        val cryptoConfig = NexusCrypto.currentConfig()

        val sourcesQuery = NexusCrypto.encode(
            nexusPayload(tmdbId, imdbId, type, seasonId, episodeId, provider),
            cryptoConfig,
        )
        val sourcesUrl = "$NEXUS_API_BASE/api/sources?q=${URLEncoder.encode(sourcesQuery, "UTF-8")}"

        val sourcesBody = client.newCall(GET(sourcesUrl, nexusHeaders))
            .awaitSuccess()
            .bodyString()

        val srcEnvelope = nexusJson.decodeFromString<NexusEnvelopeDto>(sourcesBody)
        val srcHash = srcEnvelope.hash ?: return emptyList()
        val srcJson = NexusCrypto.decode(srcHash, cryptoConfig)
        if (srcJson == null) {
            if (!retried &&
                NexusCrypto.refresh(
                    client,
                    NEXUS_ORIGIN,
                    nexusHeaders,
                    tmdbId,
                    type == "movie",
                    cryptoConfig,
                )
            ) {
                return nexusSourcesForServer(
                    server,
                    tmdbId,
                    imdbId,
                    type,
                    seasonId,
                    episodeId,
                    nexusHeaders,
                    retried = true,
                )
            }
            return emptyList()
        }
        val sourcesDto = nexusJson.decodeFromString<NexusSourcesDto>(srcJson)

        // A provider with no match reports it here rather than by status code.
        if (!sourcesDto.error.isNullOrBlank()) return emptyList()

        // 4k-bk (hdhub4u) advertises VidHide player pages as `mp4`. They are HTML, so each is
        // resolved to the HLS stream its player loads; one that cannot be resolved is dropped.
        val vidHideStreams = coroutineScope {
            sourcesDto.sources
                .mapNotNull { it.url?.trim()?.takeIf(::isVidHidePage) }
                .distinct()
                .map { page -> async { page to runCatching { resolveVidHide(page) }.getOrNull() } }
                .map { it.await() }
                .toMap()
        }

        // 4k-bkl/4k-Hublink (and the hubcloud mirrors of 4k-bk/4k-Hub) point at hubcloud,
        // hubdrive and hubcdn download pages. Each is followed through to the files it offers.
        //
        // A hubdrive page is only a pointer to a hubcloud drive, and 4k-Hublink lists both for
        // the same release (Breaking Bad S1E1: "HubCloud | 8.94 GB" and "HubDrive | 8.94 GB"
        // are one file). Pages are first reduced to the drive they lead to, so each file is
        // resolved and listed once.
        val hubDrives = coroutineScope {
            sourcesDto.sources
                .mapNotNull { it.url?.trim()?.takeIf(::isHubPage) }
                .distinct()
                .map { page -> async { page to (runCatching { canonicalHubPage(page) }.getOrNull() ?: page) } }
                .map { it.await() }
                .toMap()
        }
        val hubFiles = coroutineScope {
            hubDrives.values
                .distinct()
                .map { page -> async { page to runCatching { resolveHubPage(page) }.getOrDefault(emptyList()) } }
                .map { it.await() }
                .toMap()
        }
        val listedHubDrives = mutableSetOf<String>()

        val resolvedCandidates = sourcesDto.sources.flatMap { source ->
            val rawUrl = source.url?.trim()?.takeIf { it.isNotBlank() } ?: return@flatMap emptyList()
            // Embeds are player pages, not streams.
            if (source.isEmbed == true) return@flatMap emptyList()
            // Citadel (and other Castle mirrors) can hand back a cached link whose signature has
            // already lapsed: Breaking Bad S1E1 arrived three hours past its `expire=` on
            // 26 September 2026 and every request answered "Sign expired".
            if (isExpiredSignedUrl(rawUrl)) return@flatMap emptyList()

            val quality = source.quality?.takeIf { it.isNotBlank() }
                ?: source.label?.takeIf { it.isNotBlank() }
                ?: "Auto"

            if (isHubPage(rawUrl)) {
                val drive = hubDrives[rawUrl] ?: rawUrl
                if (!listedHubDrives.add(drive)) return@flatMap emptyList()
                return@flatMap hubFiles[drive].orEmpty().map { file ->
                    NexusCandidate(
                        url = file.url,
                        label = "${nexusLabel(serverName, quality, file.url, "mkv")} · ${file.mirror}",
                        videoHeaders = headers.newBuilder()
                            .apply { if (needsNexusReferer(file.url)) set("Referer", "$NEXUS_ORIGIN/") }
                            .build(),
                        type = "mkv",
                    )
                }
            }

            // Verified against the live API: these answer text/html landing
            // pages rather than media, so they would only fail in the player.
            if (isNexusLandingPage(rawUrl)) return@flatMap emptyList()

            if (isVidHidePage(rawUrl)) {
                val stream = vidHideStreams[rawUrl] ?: return@flatMap emptyList()
                return@flatMap listOf(
                    NexusCandidate(
                        url = stream.url,
                        label = nexusLabel(serverName, quality, stream.url, "hls"),
                        videoHeaders = stream.headers,
                        type = "hls",
                        subtitles = stream.subtitles,
                    ),
                )
            }

            val url = sanitiseNexusUrl(rawUrl)

            // These CDNs disagree about Referer/Origin, so they are applied per host
            // rather than globally.
            //
            // Verified against the live API: the Cloudflare Worker hosts
            // (StremFx, CastVid, Mahalala, Loa) require the site Referer and Loa
            // (`loa.*.workers.dev`) also requires Origin, whereas non-worker hosts
            // such as ZokoAnime (`hls.dramahot.top`) 403 when Origin is present.
            //
            // The worker subdomain rotates on every request
            // (mp4.shafer15c51d, mp4.gyimah15c2da, ...), so the registrable
            // suffix is the only stable thing to key on. A header map supplied
            // by the backend still overrides this.
            val videoHeaders = headers.newBuilder()
                .apply {
                    if (needsNexusReferer(url)) {
                        set("Referer", "$NEXUS_ORIGIN/")
                        set("Origin", NEXUS_ORIGIN)
                    }
                    source.headers?.forEach { (name, value) -> set(name, value) }
                }
                .build()

            NexusCandidate(
                url = url,
                label = nexusLabel(serverName, quality, url, source.type) +
                    if (isNoSeekHost(url)) " · 10Gbps · no seek" else "",
                videoHeaders = videoHeaders,
                type = source.type,
            ).let(::listOf)
        }

        // Direct file mirrors die in two ways the API cannot see: Google Drive answers 403
        // "download quota exceeded" once a file is popular, and some workers.dev mirrors serve
        // the MKV wrapped in a deflated ZIP. Interstellar on 26 September 2026 had both, and
        // every such row failed in the player. The first bytes tell them apart, so each direct
        // file is probed once, in parallel, and dropped unless it starts like media.
        val probed = coroutineScope {
            resolvedCandidates.map { candidate ->
                async {
                    candidate.takeIf { !needsMediaProbe(it) || isPlayableMediaFile(it.url, it.videoHeaders) }
                }
            }.mapNotNull { it.await() }
        }
        // Google's `video-downloads` host ignores Range and always answers 200 from byte 0, so
        // a seek - including the one the player makes to read an MKV index stored at the end -
        // means downloading everything before the target. On Interstellar's 21-34 GB files the
        // player sat "loading" while 200 MB+ streamed in. Such a file is listed only when its
        // release has no seekable mirror, and the label says so either way.
        val playable = probed.filterNot { candidate ->
            isNoSeekHost(candidate.url) &&
                probed.any { other -> other !== candidate && !isNoSeekHost(other.url) && sameRelease(other, candidate) }
        }

        // Distinct releases can still share a label once the same file is
        // offered on several hosts. Those mirrors are worth keeping as
        // fallbacks — these hosts die often — but need numbering so they read
        // as alternates rather than as a glitch.
        val labelCounts = playable.groupingBy { it.label }.eachCount()
        val seen = mutableMapOf<String, Int>()

        return playable.flatMap { candidate ->
            val nth = seen.merge(candidate.label, 1, Int::plus)!!
            val label = if (labelCounts[candidate.label]!! > 1) {
                "${candidate.label} · $nth"
            } else {
                candidate.label
            }

            val asSingleFile = listOf(
                Video(
                    videoUrl = candidate.url,
                    videoTitle = label,
                    headers = candidate.videoHeaders,
                    subtitleTracks = candidate.subtitles,
                ),
            )

            // Dropping `method=dl` widened the catalogue from four
            // download-only providers to all 27, which brought adaptive
            // playlists with it. A master playlist handed to the player as
            // though it were a file offers a single unselectable rendition, so
            // HLS is expanded into its variants here. DASH has no equivalent
            // parser and is passed through whole for the player to resolve.
            val lowerPath = candidate.url.substringBefore('?').substringBefore('#').lowercase()
            val ambiguousMp4 = candidate.type.equals("mp4", ignoreCase = true) &&
                !lowerPath.endsWith(".mp4") &&
                !lowerPath.endsWith(".mkv") &&
                !lowerPath.endsWith(".mpd")
            val declaredHls = candidate.type.equals("hls", ignoreCase = true) ||
                candidate.type.equals("m3u8", ignoreCase = true) ||
                ".m3u8" in candidate.url.lowercase()
            val sniffedHls = !declaredHls && (
                "/getm3u8/" in lowerPath ||
                    (provider == "awsind" && ambiguousMp4 && isHlsPlaylistResponse(candidate.url, candidate.videoHeaders))
                )
            val isHls = declaredHls || sniffedHls
            if (!isHls) return@flatMap asSingleFile

            val hlsLabel = if (sniffedHls && label.endsWith(" · MP4")) "${label.removeSuffix(" · MP4")} · HLS" else label
            val hlsSingleFile = if (!sniffedHls) {
                asSingleFile
            } else {
                listOf(
                    Video(
                        videoUrl = hlsHintedUrl(candidate.url) ?: candidate.url,
                        videoTitle = hlsLabel,
                        headers = candidate.videoHeaders,
                        subtitleTracks = candidate.subtitles,
                    ),
                )
            }

            val expanded = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = candidate.url,
                    // PlaylistUtils names a playlist with no variants "Video",
                    // which adds nothing to a label that already carries the
                    // height. Citadel and CastVid return media playlists rather
                    // than masters, so that was every one of their rows.
                    //
                    // A real variant's height replaces the one the provider
                    // claimed: PureWave says "1080p" for a master whose only
                    // variant is 720p, which read "1080p · … · 720p".
                    videoNameGen = { variant ->
                        if (variant.equals("Video", ignoreCase = true)) hlsLabel else "${labelWithoutHeight(hlsLabel)} · $variant"
                    },
                    subtitleList = candidate.subtitles,
                    masterHeaders = candidate.videoHeaders,
                    videoHeaders = candidate.videoHeaders,
                )
            }.getOrDefault(emptyList()).let { rows ->
                if (!sniffedHls) {
                    rows
                } else {
                    rows.map { video ->
                        val hintedUrl = hlsHintedUrl(video.videoUrl) ?: return@map video
                        Video(
                            videoUrl = hintedUrl,
                            videoTitle = video.videoTitle,
                            headers = video.headers,
                            subtitleTracks = video.subtitleTracks,
                            audioTracks = video.audioTracks,
                        )
                    }
                }
            }.ifEmpty { hlsSingleFile }

            if (provider == "nitro") {
                expanded.parallelMapNotNull { video ->
                    video.takeIf { isNitroHlsPlayable(it.videoUrl, it.headers ?: candidate.videoHeaders) }
                }
            } else {
                expanded
            }
        }
    }

    /**
     * Whether a Nexus stream host requires the site Referer.
     *
     * The Cloudflare Worker hosts allowlist the site origin and answer 403
     * without it. Other hosts are either indifferent or actively reject it, so
     * this is deliberately a narrow allowlist rather than a default.
     */
    private fun needsNexusReferer(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return NEXUS_REFERER_HOST_SUFFIXES.any { host == it || host.endsWith(".$it") }
    }

    /**
     * Whether a Nexus source URL is a hubcloud landing page rather than a file.
     *
     * hubcloud rotates its registrable domain (`hubcloud.cx`, `.ist`, `.one`
     * and `.fans` have all been seen; the site links between them and Nexus
     * currently normalises to `.cx`), so the TLD cannot be part of the test.
     * What is stable is the host label plus the first path segment:
     *
     *     drive  file listing, needs a further hop to reach media
     *     tg     hands off to telegram.me/<bot>
     *     none   a bare host, e.g. the `pixel.` and `gpdl2.` subdomains whose
     *            `?id=` redirects to a worker that answers 500
     *
     * None of these carry media, yet the backend advertises them as `mp4`, so
     * they would only fail once the player had already committed to them.
     *
     * A file is never served from the host root, so a URL with no path segment
     * is a landing page whatever its query carries. Segments outside the
     * blocklist are kept: the `re` redirect does reach a file.
     */
    private fun isNexusLandingPage(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        val labels = parsed.host.split('.')
        // HubStream (4k-bkl) is a web player, not a file. Of its three delivery routes the
        // in-house one 403s and the Cloudflare one fails; the TikTok one serves MPEG-TS pieces
        // behind a 120-byte PNG header that players reject, from a host ad-blocking DNS sinkholes.
        // Played normally in a browser on 26 September 2026, none of six titles played at all.
        if ("hubstream" in labels) return true
        // pixeldrain `/u/<id>` is the viewer page, not the file, and every id seen (4k-Hub's
        // Breaking Bad mirror included) now 404s anyway.
        if ("pixeldrain" in labels) return true
        if (labels.none { it == "hubcloud" }) return false

        val firstSegment = parsed.pathSegments.firstOrNull { it.isNotEmpty() }
            ?: return true
        return firstSegment in NEXUS_LANDING_PATH_SEGMENTS
    }

    private fun isNoSeekHost(url: String): Boolean = url.toHttpUrlOrNull()?.host == "video-downloads.googleusercontent.com"

    /**
     * Whether two candidates are the same release on different mirrors. Their labels differ only
     * in the trailing mirror name, so everything before it is compared.
     */
    private fun sameRelease(a: NexusCandidate, b: NexusCandidate): Boolean {
        fun release(label: String) = label.substringBefore(" · Direct").substringBefore(" · 10Gbps").trim()
        return release(a.label) == release(b.label)
    }

    /** Direct-file hosts whose links are worth a byte probe before they are listed. */
    private fun needsMediaProbe(candidate: NexusCandidate): Boolean {
        if (candidate.type.equals("hls", true) ||
            candidate.type.equals("m3u8", true) ||
            candidate.type.equals("dash", true) ||
            candidate.type.equals("mpd", true) ||
            ".mpd" in candidate.url.lowercase()
        ) {
            return false
        }
        val host = candidate.url.toHttpUrlOrNull()?.host ?: return false
        return host.endsWith("workers.dev") ||
            host.endsWith("googleusercontent.com") ||
            host.endsWith(".r2.cloudflarestorage.com")
    }

    /**
     * Reads the first bytes of a direct file and accepts it only when it answers 2xx with a
     * container signature: Matroska/WebM (`1A 45 DF A3`), MP4 (`ftyp` at offset 4) or MPEG-TS
     * (`0x47`). An unreachable host is kept rather than dropped, so a slow probe never costs
     * a working source.
     */
    private suspend fun isPlayableMediaFile(url: String, videoHeaders: Headers): Boolean {
        // An open-ended range, as the player sends. Some Google-backed workers (vip.hotstar)
        // serve `bytes=0-15` but answer the player's `bytes=0-` with 403 "quota exceeded", so a
        // bounded probe passed files that could never play. Only 16 bytes are read either way.
        val probeHeaders = videoHeaders.newBuilder().set("Range", "bytes=0-").build()
        val response = runCatching {
            mediaProbeClient.newCall(GET(url, probeHeaders)).await()
        }.getOrElse { return true }
        return response.use {
            if (!it.isSuccessful) return@use false
            val head = runCatching {
                val source = it.body.source()
                source.request(16)
                source.buffer.readByteArray(minOf(16L, source.buffer.size))
            }.getOrElse { ByteArray(0) }
            isMediaSignature(head)
        }
    }

    private fun isMediaSignature(head: ByteArray): Boolean {
        if (head.size < 4) return false
        val matroska = head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
        val mp4 = head.size >= 8 && String(head, 4, 4, Charsets.US_ASCII) == "ftyp"
        val mpegTs = head[0] == 0x47.toByte()
        return matroska || mp4 || mpegTs
    }

    /**
     * Checks Nitro's first media segment directly because its master playlists expose height-labeled
     * variants (skipping [withResolutions]) whose segments can be 70-byte PNGs, 404 JSON, or
     * MPEG-TS wrapped behind PNG/BMP headers that native players reject. Keeps the row on I/O errors
     * so a slow probe never hides a playable source.
     */
    private suspend fun isNitroHlsPlayable(playlistUrl: String, videoHeaders: Headers): Boolean = try {
        val (resolvedUrl, body) = fetchNitroPlaylist(playlistUrl, videoHeaders) ?: return false
        val firstRef = body.lineSequence()
            .map(String::trim)
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return false
        val targetUrl = resolvedUrl.resolve(firstRef) ?: return false

        val mediaUrl = if ("#EXT-X-STREAM-INF" in body) {
            val (variantUrl, variantBody) = fetchNitroPlaylist(targetUrl.toString(), videoHeaders) ?: return false
            val segRef = variantBody.lineSequence()
                .map(String::trim)
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return false
            variantUrl.resolve(segRef) ?: return false
        } else {
            targetUrl
        }

        val probeHeaders = videoHeaders.newBuilder().set("Range", "bytes=0-").build()
        mediaProbeClient.newCall(GET(mediaUrl.toString(), probeHeaders)).await().use {
            if (!it.isSuccessful) return@use false
            val head = runCatching {
                val source = it.body.source()
                source.request(16)
                source.buffer.readByteArray(minOf(16L, source.buffer.size))
            }.getOrElse { ByteArray(0) }
            isMediaSignature(head) || isFmp4Segment(head)
        }
    } catch (_: IOException) {
        true
    }

    private suspend fun fetchNitroPlaylist(url: String, videoHeaders: Headers): Pair<HttpUrl, String>? {
        val response = mediaProbeClient.newCall(GET(url, videoHeaders)).await()
        return response.use {
            if (!it.isSuccessful) return@use null
            val text = it.body.string().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            if (!text.startsWith("#EXTM3U")) return@use null
            it.request.url to text
        }
    }

    private suspend fun isHlsPlaylistResponse(url: String, videoHeaders: Headers): Boolean = try {
        val probeHeaders = videoHeaders.newBuilder().set("Range", "bytes=0-63").build()
        mediaProbeClient.newCall(GET(url, probeHeaders)).await().use { response ->
            if (!response.isSuccessful) return@use false
            val contentType = response.header("Content-Type").orEmpty()
            if (contentType.contains("mpegurl", ignoreCase = true)) return@use true
            val head = runCatching {
                val source = response.body.source()
                source.request(64)
                source.buffer.readByteArray(minOf(64L, source.buffer.size))
            }.getOrElse { ByteArray(0) }
            String(head, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t').startsWith("#EXTM3U")
        }
    } catch (_: IOException) {
        false
    }

    private fun isFmp4Segment(head: ByteArray): Boolean {
        if (head.size < 8) return false
        val box = String(head, 4, 4, Charsets.US_ASCII)
        return box == "styp" || box == "moof" || box == "sidx"
    }

    private val mediaProbeClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(MEDIA_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
    }

    /**
     * Whether a signed URL carries an `expire=` / `expires=` timestamp that has already passed.
     * Both seconds and milliseconds are in use, told apart by magnitude.
     */
    private fun isExpiredSignedUrl(url: String): Boolean {
        val raw = SIGNED_EXPIRY_REGEX.find(url)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        val expiresAtMs = if (raw > 100_000_000_000L) raw else raw * 1000
        return expiresAtMs < System.currentTimeMillis()
    }

    /** A Nexus source that passed filtering, before HLS expansion. */
    private data class NexusCandidate(
        val url: String,
        val label: String,
        val videoHeaders: Headers,
        val type: String?,
        val subtitles: List<Track> = emptyList(),
    )

    /** The HLS stream a VidHide player page loads, with the headers its CDN needs. */
    private class VidHideStream(val url: String, val headers: Headers, val subtitles: List<Track>)

    /** Whether a Nexus source URL is a VidHide player page (hdstream4u) rather than a file. */
    private fun isVidHidePage(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return VIDHIDE_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /**
     * Resolves a VidHide `/file/<code>` page to the HLS stream its player loads.
     *
     * The player setup is P.A.C.K.E.R.-packed and declares
     * `var links={"hls2":…,"hls3":…,"hls4":…}`; not every page carries all three. Checked
     * against three titles and the site's own player on 26 September 2026:
     *
     *     hls3  CDN master; 404s without the page Referer. What the player actually plays.
     *     hls2  CDN master on a second host; the fallback when hls3 is absent.
     *     hls4  same-origin proxy that pads the variant with ad images and often hangs. Unused.
     *
     * The browser fetches both CDNs cross-site with `Origin` and `Referer` set to the page
     * origin, so those go on the master, variants and segments alike. Some titles still 404
     * on odd segments for the site's own player too, which is a CDN gap, not a header issue.
     */
    private suspend fun resolveVidHide(pageUrl: String): VidHideStream? {
        val page = pageUrl.toHttpUrlOrNull() ?: return null
        val pageHeaders = headers.newBuilder().removeAll("Referer").removeAll("Origin").build()
        val html = client.newCall(GET(pageUrl, pageHeaders)).awaitSuccess().bodyString()

        val script = VIDHIDE_PACKED_REGEX.findAll(html)
            .mapNotNull { unpackPacker(it.value) }
            .firstOrNull { "links" in it && "jwplayer" in it }
            ?: return null

        val links = VIDHIDE_LINKS_REGEX.find(script)?.groupValues?.get(1)
            ?.let { runCatching { nexusJson.decodeFromString<Map<String, String>>(it) }.getOrNull() }
            ?: return null

        val origin = "${page.scheme}://${page.host}"
        val streamHeaders = pageHeaders.newBuilder()
            .set("Referer", "$origin/")
            .set("Origin", origin)
            .build()

        // The page is regenerated per load with a different link set, and either CDN may
        // answer 404 or stall on a given load, so the first master that actually answers wins.
        val streamUrl = listOfNotNull(links["hls3"], links["hls2"])
            .mapNotNull { page.resolve(it)?.toString() }
            .firstOrNull { isLiveHlsMaster(it, streamHeaders) }
            ?: return null

        // Captions sit in the player's `tracks` alongside a thumbnail sprite, which is skipped.
        val subtitles = VIDHIDE_TRACK_REGEX.findAll(script)
            .filter { it.groupValues[3] == "captions" || it.groupValues[3] == "subtitles" }
            .mapNotNull { match ->
                val url = page.resolve(match.groupValues[1])?.toString() ?: return@mapNotNull null
                Track(url, match.groupValues[2])
            }
            .toList()

        return VidHideStream(streamUrl, streamHeaders, subtitles)
    }

    /** A media file behind a hub download page, and which of its mirrors it came from. */
    private class HubFile(val url: String, val mirror: String)

    /**
     * Whether a Nexus source URL is a hubcloud/hubdrive/hubcdn download page that
     * [resolveHubPage] can follow. The families rotate TLDs, so the host label is matched.
     *
     * Only the `/drive/` (hubcloud) and `/file/` (hubdrive, hubcdn) pages carry a file;
     * `/tg/` hands off to Telegram and stays with [isNexusLandingPage].
     */
    private fun isHubPage(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        val labels = parsed.host.split('.')
        val first = parsed.pathSegments.firstOrNull { it.isNotEmpty() }
        return when {
            // A bare pixel./gpdl. hubcloud ?id= link (4k-bk and 4k-Hub hand these out) is the
            // 10Gbps mirror.
            "hubcloud" in labels && isHubDirectHost(parsed.host) -> true
            "hubcloud" in labels -> first == "drive"
            "hubdrive" in labels || "hubcdn" in labels -> first == "file"
            else -> false
        }
    }

    /**
     * Follows a hub download page to its media files. Traced on 26 September 2026:
     *
     *     hubdrive /file/<n>  page links one hubcloud /drive/<id>, or says "File not found"
     *     hubcloud /drive/<id>  `var url = '…/hubcloud.php?…'`, a generator page whose buttons
     *                          are the mirrors:
     *                            - a `*.workers.dev/<token>/<file>.mkv` link: the file itself,
     *                              with byte ranges (seekable)
     *                            - `pixel.hubcloud…/?id=` (10Gbps): redirects to
     *                              `…/dl.php?link=<googleusercontent URL>`, the file without
     *                              byte ranges, so it plays but cannot seek
     *                            - pixeldrain (404 on every title tried), Telegram: skipped
     *     hubcdn /file/<id>   `var reurl = "…?r=<base64>"`, which decodes to
     *                          `…/dl/?link=<googleusercontent URL>`, the same no-seek file
     *
     * Seekable workers.dev mirrors are listed first.
     */
    private suspend fun resolveHubPage(pageUrl: String): List<HubFile> {
        val page = pageUrl.toHttpUrlOrNull() ?: return emptyList()
        val labels = page.host.split('.')
        return when {
            "hubcdn" in labels -> listOfNotNull(resolveHubCdn(pageUrl))
            isHubDirectHost(page.host) ->
                listOfNotNull(resolveGoogleDownload(pageUrl)?.let { HubFile(it, "10Gbps · no seek") })
            "hubdrive" in labels -> {
                val html = fetchHubHtml(pageUrl) ?: return emptyList()
                val drive = HUBDRIVE_CLOUD_LINK_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
                resolveHubCloud(drive)
            }
            else -> resolveHubCloud(pageUrl)
        }
    }

    /** The hubcloud drive a hubdrive page points at, or the page itself for any other host. */
    private suspend fun canonicalHubPage(pageUrl: String): String {
        val page = pageUrl.toHttpUrlOrNull() ?: return pageUrl
        if ("hubdrive" !in page.host.split('.')) return pageUrl
        val html = fetchHubHtml(pageUrl) ?: return pageUrl
        return HUBDRIVE_CLOUD_LINK_REGEX.find(html)?.groupValues?.get(1) ?: pageUrl
    }

    private suspend fun resolveHubCloud(driveUrl: String): List<HubFile> {
        val drive = fetchHubHtml(driveUrl) ?: return emptyList()
        val generatorUrl = HUBCLOUD_GENERATOR_REGEX.find(drive)?.groupValues?.get(1) ?: return emptyList()
        val generator = client.newCall(GET(generatorUrl, hubHeaders(driveUrl))).awaitSuccess().bodyString()

        val files = HUBCLOUD_BUTTON_REGEX.findAll(generator).toList().mapNotNull { match ->
            val href = match.groupValues[1].unescapeHtml().replace(" ", "%20")
            val host = href.toHttpUrlOrNull()?.host ?: return@mapNotNull null
            when {
                host.endsWith("workers.dev") || host.endsWith(".r2.cloudflarestorage.com") -> HubFile(href, "Direct")
                host.split('.').let { "hubcloud" in it } && isHubDirectHost(host) ->
                    resolveGoogleDownload(href)?.let { HubFile(it, "10Gbps · no seek") }
                else -> null
            }
        }.toList()
        return files.sortedBy { if (it.mirror == "Direct") 0 else 1 }
    }

    private suspend fun resolveHubCdn(fileUrl: String): HubFile? {
        val html = fetchHubHtml(fileUrl) ?: return null
        val redirect = HUBCDN_REURL_REGEX.find(html)?.groupValues?.get(1) ?: return null
        // Read raw: HttpUrl.queryParameter would turn a base64 '+' into a space.
        val encoded = redirect.substringAfter("r=", "").substringBefore('&').takeIf { it.isNotEmpty() }
            ?.let { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
            ?.let { it + "=".repeat((4 - it.length % 4) % 4) }
            ?: return null
        val decoded = runCatching {
            String(android.util.Base64.decode(encoded, android.util.Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return linkParameter(decoded)?.let { HubFile(it, "10Gbps · no seek") }
    }

    /**
     * The hubcloud subdomains whose `?id=` redirects to `dl.php?link=<file>`. `gpdl.` joined
     * `pixel.` by 26 September 2026 and is now the only mirror some Breaking Bad pages offer,
     * so skipping it left 4k-Hub and 4k-Hublink with nothing playable.
     */
    private fun isHubDirectHost(host: String): Boolean = host.startsWith("pixel.") || host.startsWith("gpdl")

    /** Follows the pixel./gpdl. hubcloud redirect chain to the `link=` media URL it ends on. */
    private suspend fun resolveGoogleDownload(pixelUrl: String): String? {
        val response = client.newCall(GET(pixelUrl, hubHeaders(pixelUrl))).awaitSuccess()
        val finalUrl = response.use { it.request.url.toString() }
        return linkParameter(finalUrl)
    }

    /**
     * The media URL after `link=` in a `dl.php?link=` / `dl/?link=` hand-off. Taken as the rest
     * of the string, since the target is not encoded and could carry its own query.
     */
    private fun linkParameter(url: String): String? = url.substringAfter("link=", "")
        .let { if (it.startsWith("http%3A") || it.startsWith("https%3A")) URLDecoder.decode(it, "UTF-8") else it }
        .takeIf { it.startsWith("http") && it.toHttpUrlOrNull() != null }

    private suspend fun fetchHubHtml(url: String): String? = runCatching {
        client.newCall(GET(url, hubHeaders(null))).awaitSuccess().bodyString()
    }.getOrNull()

    private fun hubHeaders(referer: String?): Headers = headers.newBuilder()
        .removeAll("Origin")
        .apply { if (referer != null) set("Referer", referer) else removeAll("Referer") }
        .build()

    private fun String.unescapeHtml(): String = replace("&amp;", "&").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")

    /** Short-timeout client for probing VidHide masters, whose CDNs can stall indefinitely. */
    private val vidHideProbeClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(VIDHIDE_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
    }

    /** Whether `url` answers with an HLS playlist right now. */
    private suspend fun isLiveHlsMaster(url: String, headers: Headers): Boolean = runCatching {
        vidHideProbeClient.newCall(GET(url, headers)).awaitSuccess().use { response ->
            response.peekBody(HLS_PROBE_BYTES).string().trimStart().startsWith("#EXTM3U")
        }
    }.getOrDefault(false)

    /**
     * Unpacks Dean Edwards' P.A.C.K.E.R. (`eval(function(p,a,c,k,e,d){…}('…',a,c,'…'.split('|')))`).
     *
     * Every word token in the payload is a base-`a` index into the keyword list and is swapped
     * for that keyword, unless the entry is empty, in which case the token stands for itself.
     */
    private fun unpackPacker(packed: String): String? {
        val match = PACKER_ARGS_REGEX.find(packed) ?: return null
        val payload = match.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val keywords = match.groupValues[4].split('|')
        if (radix !in 2..62) return null

        return PACKER_WORD_REGEX.replace(payload) { word ->
            val index = decodeBase(word.value, radix)
            keywords.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: word.value
        }
    }

    /** Parses a token written in P.A.C.K.E.R.'s base-62 digits: 0-9, a-z, then A-Z. */
    private fun decodeBase(token: String, radix: Int): Int {
        var value = 0L
        for (c in token) {
            val digit = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'z' -> c - 'a' + 10
                in 'A'..'Z' -> c - 'A' + 36
                else -> return -1
            }
            if (digit >= radix) return -1
            value = value * radix + digit
            // Past this it cannot index the keyword list, and would overflow.
            if (value > Int.MAX_VALUE) return -1
        }
        return value.toInt()
    }

    /**
     * Percent-encodes whitespace in a Nexus source URL.
     *
     * k4khdhub embeds the release filename in the path unencoded, so the URL
     * arrives with literal spaces ("…/1397996373/Fight Club (1999) REPACK…").
     * OkHttp rejects that outright, which made a working provider look dead;
     * encoding the spaces returns the file. Only whitespace is touched, so an
     * already-encoded URL is left byte-identical rather than double-encoded.
     */
    private fun sanitiseNexusUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.none(Char::isWhitespace)) return trimmed
        return buildString(trimmed.length) {
            trimmed.forEach { c ->
                when (c) {
                    ' ' -> append("%20")
                    '\t' -> append("%09")
                    '\n', '\r' -> Unit
                    else -> append(c)
                }
            }
        }
    }

    /**
     * Builds a picker label from a Nexus quality string.
     *
     * The backends word these very differently and the audio language is often
     * the only thing separating otherwise identical entries, so it has to
     * survive. All four shapes seen on the live API:
     *
     *     "Hindi dub : 1080"                            -> 1080p · Hindi dub
     *     "720p | Hindi"                                -> 720p · Hindi audio
     *     "[Hindi, English] - 720P"                     -> 720p · Hindi, English audio
     *     "480P (Telugu)"                               -> 480p · Telugu audio
     *     "20.26 GB | 1080p | Hindi | English | BluRay" -> 1080p · Hindi, English audio · BluRay · 20.26 GB
     *
     * Reducing these to the resolution alone made Citadel's sixteen language
     * variants display as two identical rows, and the same for CastVid and
     * MbBlast. The word "audio" is appended because players group these entries
     * by looking for it - a bare language reads as an unclassified detail.
     */
    private fun nexusLabel(serverName: String, rawQuality: String, url: String, type: String? = null): String {
        val parts = mutableListOf("$NEXUS_NAME/${shortenNexusServer(serverName)}")
        val quality = normaliseNexusQuality(rawQuality)

        // Codec tags carry a bare number ("x264", "H.265") that reads as a
        // resolution, so they are taken out before the height is looked for.
        // Without this "1.4 GB | … | x264" was labelled 264p.
        //
        // A height written with its "p" wins over a bare number: MD-4K's release names open
        // with the year ("Interstellar (2014) [...] 2160p ..."), which was labelled 2014p.
        val heightSource = NEXUS_CODEC_NOISE_REGEX.replace(quality, " ")
        val resolution = (NEXUS_EXPLICIT_HEIGHT_REGEX.find(heightSource) ?: qualityRegex.find(heightSource))
            ?.groupValues?.get(1)
        val audio = nexusAudioDescriptor(quality)
        when {
            resolution != null -> parts += "${resolution}p"
            quality.contains("4k", ignoreCase = true) -> parts += "4K"
            // No height anywhere. Falling back to the raw string produced a row
            // titled with the whole tag list, so only the part before the first
            // separator is used and the rest is left to the tags below. A part
            // that is itself the language list the audio descriptor was built
            // from is left to it, so XDrop's "English" does not read
            // "English · English audio".
            else -> quality.substringBefore('|').trim()
                .takeIf { it.isNotBlank() && audio != nexusAudioSuffixed(nexusTrimLanguages(it)) }
                ?.let { parts += it.take(NEXUS_LABEL_LIMIT) }
        }

        audio?.let { parts += it }

        // "… | 1080p | Hindi | BluRay | x265 …" style: keep the source and codec
        // tags, which separate a BluRay rip from a WEB-DL of the same height.
        // Split on both separators the backends use, so MbBlast's
        // "1080P - HEVC (Telugu)" is not read as one opaque tag.
        val tags = quality.split('|', '-', '(', ')').map { it.trim() }
        NEXUS_RELEASE_TAGS.firstOrNull { tag -> tags.any { it.equals(tag, ignoreCase = true) } }
            ?.let { parts += it }
        NEXUS_AUDIO_CODEC_TAGS.firstOrNull { codec -> tags.any { it.equals(codec, ignoreCase = true) } }
            ?.let { parts += it }
        if (tags.any { it.equals("HEVC", ignoreCase = true) || it.equals("x265", ignoreCase = true) }) {
            parts += "HEVC"
        }
        // Size is what separates the 66 GB, 41 GB and 20 GB releases. Skipped
        // when the height was missing and the size already became the title, so
        // "1.4 GB | Hindi | …" is not labelled with its size twice. Release names
        // with no tag separators (MD-4K's "… x265 HEVC 10bit [10.8GB] …") carry
        // it inline, so the first size anywhere is the fallback.
        (tags.firstOrNull { NEXUS_SIZE_REGEX.matches(it) } ?: NEXUS_SIZE_REGEX.find(quality)?.value)
            ?.takeIf { size -> parts.none { it == size } }
            ?.let { parts += it }

        // The backend's own `type` is authoritative and covers the adaptive
        // sources whose URL carries no usable extension; the URL is only a
        // fallback for entries that omit it.
        val lower = url.lowercase()
        val container = when {
            type.equals("mpd", ignoreCase = true) || ".mpd" in lower -> "DASH"
            type.equals("hls", ignoreCase = true) ||
                type.equals("m3u8", ignoreCase = true) || ".m3u8" in lower || "/getm3u8/" in lower -> "HLS"
            ".mkv" in lower -> "MKV"
            ".mp4" in lower || type.equals("mp4", ignoreCase = true) -> "MP4"
            else -> null
        }
        if (container != null) parts += container
        return parts.joinToString(" · ")
    }

    /**
     * Rewrites the " · "-joined quality strings of the scrapers added by 10 October 2026 into
     * the pipe-tagged shape [nexusLabel] reads, e.g.
     *
     *     "Purstream · pulse · 1080p · MULTI"             -> "1080p | MULTI"
     *     "XDownloader · English, Deutsch, Español S1E1"  -> "English, Deutsch, Español"
     *     "Vixolity"                                      -> ""
     *
     * They lead with their own upstream name, which was otherwise read as a title and then
     * again as a language ("Vixolity · Vixolity audio"). The episode tag repeats what is
     * already being played. Strings without the separator pass through unchanged.
     */
    private fun normaliseNexusQuality(quality: String): String = quality.split('·')
        .map { NEXUS_EPISODE_TAG_REGEX.replace(it, "").trim() }
        .filter { it.isNotEmpty() && it.lowercase() !in NEXUS_UPSTREAM_NAMES }
        .joinToString(" | ")

    /**
     * Extracts the audio descriptor from a Nexus quality string.
     *
     * Tried in order of how specific the shape is. Anything already carrying its
     * own descriptor word - MhPly's "Hindi dub", "Arabic sub", "Original Audio"
     * - is passed through untouched; a bare language list gets "audio" appended
     * so it reads as a choice rather than a stray tag.
     */
    private fun nexusAudioDescriptor(quality: String): String? {
        // "Hindi dub : 1080,720" - the descriptor precedes the colon.
        quality.substringBefore(':', "")
            .trim()
            .takeIf { it.isNotBlank() && it.length <= NEXUS_AUDIO_LIMIT }
            ?.let { return it }

        // "[Hindi, English] - 720P" and "480P (Telugu)" - bracketed language
        // list. Rejected when it holds no language at all, so MbBlast's
        // "1080P - HEVC (Telugu)" keeps HEVC as a release tag, and Ophm's
        // "Vietsub (Full)" does not turn "Full" into an audio track.
        NEXUS_BRACKETED_AUDIO_REGEX.find(quality)
            ?.groupValues?.get(1)
            ?.trim()
            ?.takeIf { candidate ->
                candidate.isNotBlank() &&
                    candidate.none(Char::isDigit) &&
                    candidate.split(',').any { part ->
                        part.trim().lowercase() !in NEXUS_NON_AUDIO_TAGS
                    }
            }
            ?.let { return nexusAudioSuffixed(nexusTrimLanguages(it)) }

        // "720p | Hindi" and "… | Hindi | English | BluRay | x265" - the
        // pipe-separated parts that are languages rather than release metadata.
        val languages = quality.split('|')
            .map { it.trim() }
            .filter { part ->
                part.isNotEmpty() &&
                    part.none(Char::isDigit) &&
                    part.lowercase() !in NEXUS_NON_AUDIO_TAGS
            }
        if (languages.isNotEmpty()) {
            return nexusAudioSuffixed(nexusTrimLanguages(languages.joinToString(", ")))
        }
        return null
    }

    /**
     * Shortens a language list that would overflow the picker.
     *
     * A list of five dub languages is longer than the label can carry, but
     * dropping it entirely brought back the collisions this is meant to fix -
     * CastVid lists the same height with five different language sets. Keeping
     * the first few and counting the rest stays inside the limit while remaining
     * distinct.
     */
    private fun nexusTrimLanguages(text: String): String {
        if (text.length <= NEXUS_AUDIO_LIMIT) return text

        val languages = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (languages.size <= 1) return text.take(NEXUS_AUDIO_LIMIT).trim()

        for (keep in languages.size - 1 downTo 1) {
            val candidate = languages.take(keep).joinToString(", ") + " +${languages.size - keep}"
            if (candidate.length <= NEXUS_AUDIO_LIMIT) return candidate
        }
        return "${languages.size} langs"
    }

    /** Appends "audio" unless the text already names what kind of track it is. */
    private fun nexusAudioSuffixed(text: String): String = if (NEXUS_AUDIO_WORDS.any { text.contains(it, ignoreCase = true) }) text else "$text audio"

    /**
     * Trims the trailing tag from a Nexus server name, e.g.
     *
     *     "MbPly-[Multi-Lang]"      -> "MbPly"
     *     "Nitro - [Multi-Lang]"    -> "Nitro"
     *     "FlyVid (FHD)"            -> "FlyVid"
     *
     * The tag is redundant next to the per-entry language and resolution the
     * label already carries. The separator varies between names, so it is
     * consumed along with the bracket rather than left dangling, and names
     * without a tag ("4k-Hub") keep their own hyphens intact.
     */
    private fun shortenNexusServer(name: String): String = NEXUS_SERVER_TAG_REGEX.replace(name, "")
        .trim()
        .trimEnd('-')
        .trim()
        .ifBlank { name }

    private fun randomSalt(): String = (1..NEXUS_SALT_LENGTH).map { NEXUS_SALT_ALPHABET.random() }.joinToString("")

    /**
     * Extracts a numeric quality value for sorting. Strips the server prefix,
     * codec tags (x264/x265) and file sizes (500 MB / 1080 MB) first, then prefers
     * explicit `<height>p` or `4K` (mapped to 2160) before bare standard heights.
     */
    private fun extractQualityValue(quality: String): Int {
        val cleaned = quality.substringAfter(" · ", quality)
            .replace(NEXUS_SIZE_REGEX, " ")
            .replace(NEXUS_CODEC_NOISE_REGEX, " ")
        NEXUS_EXPLICIT_HEIGHT_REGEX.find(cleaned)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        if (QUALITY_4K_REGEX.containsMatchIn(cleaned)) return 2160
        QUALITY_BARE_HEIGHT_REGEX.find(cleaned)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return 0
    }

    companion object {
        // VidLink is an independent backend. It signs its own requests and
        // needs no external decryption service.
        private const val VIDLINK_NAME = "Orion"
        private const val VIDLINK_API_BASE = "https://vidlink.pro"
        private const val VIDLINK_ORIGIN = "https://vidlink.pro"

        /**
         * Sent as `X-Playback-Environment` on the API call. Matches what the site's
         * player sends: steers the API toward playable DASH/HLS streams (with signed
         * cookies when required) and guards against unusable progressive redirects
         * such as `fzmovies.cms`.
         */
        private const val VIDLINK_PLAYBACK_ENV = "dash-hevc"

        // CineJoy is an independent backend. The site builds its request body
        // in a WASM module, but the construction underneath is standard P-256
        // ECDH plus HKDF and AES-GCM, so [CineJoyCipher] does it in-process.
        private const val CINEJOY_NAME = "Jay"
        private const val CINEJOY_UPSTREAM_URL = "https://api.wing.st/g"
        private const val CINEJOY_SUBTITLES_URL = "https://subs.wing.st/subtitles"

        /** Site origin the Solara and Nebula CDNs allowlist for playlists and segments. */
        private const val CINEJOY_ORIGIN = "https://cinejoy.pk"
        private val CINEJOY_SUBTITLE_FORMATS = setOf("srt", "vtt", "ass", "ssa", "ttml", "dfxp")

        // CineFlix is an independent backend, and the only one whose whole
        // chain is plain JSON. Its proof of work is solved in-process, so it
        // needs no external decryption service and no browser runtime.
        private const val CINEFLIX_NAME = "Dave"
        private const val CINEFLIX_API_BASE = "https://cineflix.st"
        private val CINEFLIX_NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

        // Screenscape (screenscape.me) aggregates about twenty upstream servers behind one
        // encrypted API; see [ScreenscapeCipher].
        private const val SCREENSCAPE_NAME = "Sun"

        // The main site's embed documentation now points to this player/API origin.
        private const val SCREENSCAPE_ORIGIN = "https://web.screenscape.fun"
        private const val SCREENSCAPE_AUTH_TTL_MS = 240_000L
        private val SCREENSCAPE_NO_CACHE = CacheControl.Builder().noCache().noStore().build()

        /** Servers whose v3 route builder appends `&type=movie|tv` alongside `q`. */
        private val SCREENSCAPE_TYPED_SERVERS = setOf(
            "vidnest",
            "vidnestfun",
            "qsply",
            "hayduk",
            "cinemaos",
            "vidlux",
        )

        // KissKH (kisskh.do) is an independent catalogue of Asian dramas, films and anime with
        // its own ids; its stream and subtitle routes are keyed by [KissCipher].
        private const val KISS_NAME = "Kiss"
        private const val KISS_ORIGIN = "https://kisskh.do"
        private const val KISS_API_BASE = "$KISS_ORIGIN/api"

        /** Label of the lower-bitrate stream behind the site player's "Data saver" button. */
        private const val KISS_DATA_SAVER = "Data saver"

        /** "(2026)" in a KissKH title. */
        private val KISS_YEAR_REGEX = Regex("""\((\d{4})\)""")

        /** "Season 2" anywhere in a KissKH title. */
        private val KISS_SEASON_REGEX = Regex("""\bSeason\s*(\d+)""", RegexOption.IGNORE_CASE)

        /** "Season 2" and what follows it ("Season 2: Light and Shadow"), cut from a name. */
        private val KISS_SEASON_TAIL_REGEX = Regex("""\bSeason\s*\d+.*$""", RegexOption.IGNORE_CASE)

        /** A combined entry's "S1+S2" or "S2 + S1". */
        private val KISS_COMBINED_SEASONS_REGEX = Regex("""\bS\d+(?:\s*\+\s*S\d+)+\b""", RegexOption.IGNORE_CASE)

        /** A lone trailing "S2". */
        private val KISS_TRAILING_SEASON_REGEX = Regex("""\bS(\d{1,2})\s*$""", RegexOption.IGNORE_CASE)

        /** The " - " joining a KissKH title's alternate names. */
        private val KISS_NAME_SEPARATOR_REGEX = Regex("""\s+-\s+""")

        private val KISS_WHITESPACE_REGEX = Regex("""\s+""")

        /** The blank line between SRT cues. */
        private val KISS_CUE_BREAK_REGEX = Regex("""\n\s*\n""")

        private const val KISS_SUBTITLE_PREFIX = "rentaro-kiss-"
        private const val KISS_SUBTITLE_TTL_MS = 24 * 60 * 60 * 1000L

        // Anikoto (anikototv.bz) is an anime-only catalogue with its own ids; every server it
        // offers plays through MegaPlay/VidTube, whose sources are sealed by [MegaPlayCipher].
        private const val KOTO_NAME = "Koto"
        private const val KOTO_ORIGIN = "https://anikototv.bz"
        private const val KOTO_SUBTITLE_PREFIX = "rentaro-koto-"
        private const val KOTO_SUBTITLE_TTL_MS = 24 * 60 * 60 * 1000L

        /** MegaPlay CDN choices not listed: `tcdn` (HD-1) wraps its segments in PNG. */
        private val KOTO_SKIPPED_CDNS = setOf("tcdn")

        /** "(2011)" in an Anikoto name. */
        private val KOTO_YEAR_REGEX = Regex("""\((\d{4})\)""")

        /** The "(TV)" that tells "Jujutsu Kaisen (TV)" from its film. */
        private val KOTO_TV_TAG_REGEX = Regex("""\(TV\)""", RegexOption.IGNORE_CASE)

        /** "Season 2", "Season 03" or "2nd Season". */
        private val KOTO_SEASON_REGEX =
            Regex("""\bSeason\s*0*(\d+)\b|\b(\d+)(?:st|nd|rd|th)\s+Season\b""", RegexOption.IGNORE_CASE)

        /** A trailing "II" to "IV", as in "Mob Psycho 100 II". Upper case only, so a word never reads as one. */
        private val KOTO_ROMAN_SEASON_REGEX = Regex("""\s(II|III|IV)\s*$""")
        private val KOTO_ROMAN_NUMERALS = mapOf("II" to 2, "III" to 3, "IV" to 4)

        /** "Part 2" or "Cour 2", bare, after a comma or in brackets. */
        private val KOTO_PART_REGEX = Regex("""\b(?:Part|Cour)\s*(\d+)\b""", RegexOption.IGNORE_CASE)

        /** The "Movie" or "The Movie" ending a film's name: "Jujutsu Kaisen 0 Movie". */
        private val KOTO_MOVIE_TAIL_REGEX = Regex("""\s*(?:the\s+)?movie\s*$""", RegexOption.IGNORE_CASE)

        private val KOTO_TOOLTIP_YEAR_REGEX = Regex("""Year\s*:\s*</span>\s*<span>\s*(\d{4})""")

        /** An accent left on a Latin letter once the title is decomposed. */
        private val KOTO_LATIN_MARK_REGEX = Regex("""(?<=\p{IsLatin})\p{Mn}+""")

        /** Characters the site's search does not match on, such as the brackets of "【OSHI NO KO】". */
        private val KOTO_QUERY_NOISE_REGEX = Regex("""[^\p{L}\p{N}\s':.,!?&-]""")

        // Prefer the current first-party entry shown by VidSrc.to's own embed. Retain the old
        // aliases for recovery, with failover covering the whole chain, not just vs_src.php.
        private const val HARU_NAME = "Haru"
        private val HARU_ORIGINS = listOf("https://vidsrc.sh", "https://player.videasy.ws", "https://vsembed.ru")

        /** Entry signatures and API tokens are short-lived or single-use; never cache them. */
        private val HARU_NO_CACHE = CacheControl.Builder().noCache().noStore().build()

        /** The two `window.` objects the player pages inline; the second holds the stream request. */
        private val HARU_CFG_REGEX = Regex("""window\.CFG\s*=\s*(\{.*?\})\s*;\s*</script>""", RegexOption.DOT_MATCHES_ALL)
        private val HARU_CONFIG_REGEX = Regex("""window\.CONFIG\s*=\s*(\{.*?\})\s*;\s*</script>""", RegexOption.DOT_MATCHES_ALL)

        /** What `/generate.php` answers with: a JWT. Anything else, an error page included, is not one. */
        private val HARU_TOKEN_REGEX = Regex("""[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")
        private const val HARU_TOKEN_TTL_MS = 20 * 60 * 1000L

        /**
         * Static tokenless playlists from live `player.js`:
         *  - `/pl/<P>[/master.m3u8]` maps to `/pli/<P>[/master.m3u8]` (server-stamped iOS route).
         *  - `/pla/<P>[/master.m3u8]` and photo-prepend `/plp/<P>[/<32-hex-Q>|/master.m3u8]` map
         *    to `/plai/<P>/master.m3u8` (server-stamped adaptive plain-fMP4 route).
         */
        private val HARU_STATIC_PL_REGEX =
            Regex("""/pl/([A-Za-z0-9_-]{40,160})(/master\.m3u8)?/?$""")
        private val HARU_ADAPTIVE_PL_REGEX =
            Regex("""/(?:plp|pla)/([A-Za-z0-9_-]{40,160})(?:/[0-9a-f]{32}|/master\.m3u8)?/?$""")

        /** Tries at `/generate.php`, three seconds apart: the throttle it answers with lasts about ten. */
        private const val HARU_TOKEN_ATTEMPTS = 4
        private const val HARU_TOKEN_RETRY_MS = 3_000L
        private const val THROTTLED = 429

        // ZxcStream's current main player, as advertised by zxcstream.com's watch page.
        private const val FLUX_NAME = "Flux"
        private const val FLUX_ORIGIN = "https://vidstuck.cc"
        private const val FLUX_SUBTITLE_ORIGIN = FLUX_ORIGIN

        /** The pseudo-server paths for metadata and subtitle token minting. */
        private const val FLUX_DETAILS_PATH = "details"
        private const val FLUX_SUBTITLE_PATH = "subtitle"

        private const val FLUX_TOKEN_ATTEMPTS = 2
        private const val FLUX_SERVER_ATTEMPTS = 3
        private const val FLUX_DASH_CACHE_PREFIX = "rentaro-flux-"
        private const val FLUX_DASH_CACHE_TTL_MS = 24 * 60 * 60 * 1000L

        /** Non-HLS asset extensions used by disguised CDNs that FFmpeg's HLS probe rejects. */
        private val DISGUISED_HLS_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "ico", "svg",
            "css", "js", "html", "htm", "txt",
        )

        private class FluxServer(val key: String, val label: String)

        /** Verified playable VidStuck servers across movies, TV, and anime (checked 6 December 2026). */
        private val FLUX_SERVERS = listOf(
            FluxServer("andromeda", "Andromeda"),
            FluxServer("milkyway", "Milky Way"),
            FluxServer("atlas", "Atlas"),
        )

        // OneTouchTV's public Devcorp catalogue and playback API.
        private const val SORA_NAME = "Sora"

        // HollyMovieHD's WordPress and GoodStream playback chain.
        private const val AKI_NAME = "Aki"

        // Vidrock (vidrock.net) answers by TMDB id; the captions live on a separate host.
        private const val ISHI_NAME = "Ishi"
        private const val ISHI_ORIGIN = "https://vidrock.net"
        private const val ISHI_API_BASE = "$ISHI_ORIGIN/api"
        private const val ISHI_SUBTITLE_BASE = "https://sub.vdrk.site/v2"

        /** Vidrock slots that wrap MPEG-TS segments behind fake PNG/WebP headers native players reject. */
        private val ISHI_SKIPPED_SERVERS = setOf("Nova")

        // Vumeto (vumeto.live / player.vumeto.live) answers by TMDB id with a session token.
        private const val GAIA_NAME = Vumeto.SERVER_NAME

        // Movir (movir.lol) aggregates Vidy (api.wecollege.net), MovieBox (themoviebox.uk),
        // and Movilax (movilax.lol).
        private const val MIRO_NAME = Movir.SERVER_NAME

        val MIRO_PROVIDER_DEFAULT: Set<String> = Movir.DEFAULT_PROVIDERS

        fun miroProviderEntries(): List<String> = Movir.providerEntries()

        fun miroProviderValues(): List<String> = Movir.providerValues()

        private const val TMDB_API_BASE = "https://api.themoviedb.org/3"

        private class ScreenscapeServer(val key: String, val label: String, val note: String = "")

        /**
         * Every server the site currently offers in `SERVER_DEFS`, named as its own picker names
         * them, in order of reliability for us. All are selectable in "Sun Providers".
         *
         * Updated on 6 December 2026 against the verified live player (`09fwrmsacptys.js`):
         * Sealx (`streamflix`), Elite (`drive`), CAT (`scapeplus`) and ALS (`als`) returned
         * playable streams. `castel` was renamed from MONGO to MSBOX and its `mbfiles.spacemb.site`
         * host failed DNS (`ERR_NAME_NOT_RESOLVED`), so it is off by default; Viduki returned to
         * `SERVER_DEFS` with HTTP 500 errors.
         */
        private val SCREENSCAPE_SERVERS = listOf(
            ScreenscapeServer("streamflix", "Sealx"),
            ScreenscapeServer("drive", "Elite"),
            ScreenscapeServer("scapeplus", "CAT"),
            ScreenscapeServer("als", "ALS"),
            ScreenscapeServer("castel", "MSBOX", " - dead stream host when tested"),
            ScreenscapeServer("cinejoy", "4KELITE", " - same as Jay"),
            ScreenscapeServer("blast", "Tamil", " - audio proxy blocked"),
            ScreenscapeServer("hindibox", "HBOX", " - no video when tested"),
            ScreenscapeServer("engstream", "Scape", " - no video when tested"),
            ScreenscapeServer("vidnestfun", "Mune", " - no video when tested"),
            ScreenscapeServer("films365", "YURI", " - server error when tested"),
            ScreenscapeServer("korso", "1xC", " - server error when tested"),
            ScreenscapeServer("awsind", "ALICE", " - server error when tested"),
            ScreenscapeServer("viduki", "Viduki", " - server error when tested"),
            ScreenscapeServer("nitro", "Nitro", " - host refuses playback"),
            ScreenscapeServer("vaplayer", "Vortex", " - rate-limited when tested"),
            ScreenscapeServer("showbox", "4K", " - rarely has sources"),
            ScreenscapeServer("filmyfly", "FOGS", " - download only"),
            ScreenscapeServer("hdhub", "HDHub", " - no video when tested"),
        )

        /** The servers that played when tested; see [SCREENSCAPE_SERVERS]. */
        val SCREENSCAPE_SERVER_DEFAULT: Set<String> = SCREENSCAPE_SERVERS
            .filter { it.note.isEmpty() }
            .map { it.key }
            .toSet()

        fun screenscapeServerEntries(): List<String> = SCREENSCAPE_SERVERS.map { "${it.label}${it.note}" }

        fun screenscapeServerValues(): List<String> = SCREENSCAPE_SERVERS.map { it.key }

        private val SCREENSCAPE_HEVC_REGEX = Regex("""(?i)\b(h\.?265|x265|hevc)\b|/h265/""")

        private val SCREENSCAPE_DEAD_HOSTS = listOf("hunts439kow.com", "animanga.fun", "goodstream.cc")

        /** Languages the site names in stream titles when the language field is unset. */
        private val SCREENSCAPE_NAMED_LANGUAGES = listOf(
            "Hindi", "English", "Tamil", "Telugu", "Bengali", "Malayalam", "Kannada",
            "French", "Italian", "Spanish", "Portuguese", "Latin", "Korean", "Japanese",
        )

        /** Language groups offered in the Sun picker, in display order. */
        val SCREENSCAPE_LANGUAGES: List<String> = listOf(
            "English",
            "Original",
            "Hindi",
            "Tamil",
            "Telugu",
            "Other",
        )

        /** Everything except Hindi, which most of these servers lead with. */
        val SCREENSCAPE_LANGUAGE_DEFAULT: Set<String> = SCREENSCAPE_LANGUAGES.toSet() - "Hindi"

        /**
         * Buckets a stream's language for filtering. Anything mentioning English counts as
         * English, so a "Hindi + English" dual-audio release survives with Hindi switched off;
         * "Hindi dub" and "Hindi Subbed" are Hindi.
         */
        internal fun screenscapeLanguageGroup(language: String): String {
            val lower = language.lowercase()
            return when {
                "english" in lower -> "English"
                "hindi" in lower -> "Hindi"
                "tamil" in lower -> "Tamil"
                "telugu" in lower -> "Telugu"
                lower == "original" || lower == "original audio" || lower == "multi" -> "Original"
                else -> "Other"
            }
        }

        // Wave resolves natively via VidFastClient (Protection Client v3, no enc-dec.app).
        private const val VIDFAST_NAME = "Wave"
        private const val VIDFAST_ORIGIN = VidFastClient.ORIGIN

        /**
         * The VidFast servers queried, so no nested setting is needed.
         *
         * Verified live on 26 December 2026 across movies, TV, anime, and K-Drama: vRapid and
         * vBlaze both deliver 4K/1080p/720p HLS across all 5 titles. Bravo and Delta returned
         * 404 across all 5 titles, and Cobra returned 502 HTML error pages on TV/K-Drama, so all
         * three are left out.
         */
        private val VIDFAST_SERVERS = setOf("vRapid", "vBlaze")

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val CINEJOY_REQUEST_MEDIA_TYPE = "text/plain; charset=utf-8".toMediaType()
        private const val AKI_SEGMENT_PROBE_BYTES = 64L * 1024

        /**
         * Current CineJoy providers, from `https://api.wing.st/servers`.
         *
         * The 26 December 2026 inventory advertises these four and marks each `ok`
         * (`Lisbon` and `Sirius` were retired with 404; `Solara` returned and works 5/5).
         * Hard-coded so opening the settings screen never needs a network call.
         */
        val CINEJOY_SERVERS: List<String> = listOf(
            "Light",
            "Nebula",
            "Solara",
            "Polaris",
        )

        /**
         * Polaris served 72B WebP placeholders on seg[0] in the 26 December 2026 matrix checks.
         * It remains selectable, but a server advertised as "ok" is not enough to enable it by
         * default.
         */
        val CINEJOY_OFFLINE_SERVERS: Set<String> = setOf("Polaris")

        val CINEJOY_SERVER_DEFAULT: Set<String> = CINEJOY_SERVERS.toSet() - CINEJOY_OFFLINE_SERVERS

        /** Replace withdrawn names once without changing an already-current custom selection. */
        fun migrateCineJoyServers(selected: Set<String>): Set<String> {
            if (selected.isEmpty()) return emptySet()
            val known = selected.intersect(CINEJOY_SERVERS.toSet())
            val hadRetired = selected.any { it in setOf("Lisbon", "Sirius", "Athens", "Castle", "Sakura") }
            return if (hadRetired) known + CINEJOY_SERVER_DEFAULT else known
        }

        /** Entry labels for the CineJoy server preference, ordered as the list is. */
        fun cineJoyServerEntries(): List<String> = CINEJOY_SERVERS.map { server ->
            val label = if (server == "Light") "$server (US, 4K)" else "$server (US)"
            if (server in CINEJOY_OFFLINE_SERVERS) "$label - no video when tested" else label
        }

        /**
         * Origin the progressive-file CDN allowlists. Only used for the
         * `qualities` fallback, since the DASH path authorises by cookie.
         */
        private const val VIDLINK_CDN_ORIGIN = "https://filmboom.top"
        private const val VIDLINK_CDN_HOST = "filmboom.top"
        private const val VIDLINK_PROGRESSIVE_UA = "okhttp/4.12.0"

        // Nexus is an independent backend (web.nxsha.app). Encrypted API, no
        // external decryption service needed.
        private const val NEXUS_NAME = "Art"
        private const val NEXUS_API_BASE = "https://web.nxsha.app"
        private const val NEXUS_ORIGIN = "https://web.nxsha.app"

        /**
         * Hosts that answer an HTML landing page instead of media. Confirmed
         * against the live API, where these returned `text/html` for a source
         * the backend still advertised as a playable file.
         *
         * First path segments on a hubcloud host that mean "landing page", not
         * "file". Matched against the host label rather than a full domain
         * because hubcloud rotates its TLD - see [isNexusLandingPage].
         *
         * `drive` is a file listing needing another hop; `tg` is a Telegram
         * hand-off that redirects out to telegram.me.
         */
        private val NEXUS_LANDING_PATH_SEGMENTS = setOf("drive", "tg")

        private const val MEDIA_PROBE_TIMEOUT_SECONDS = 8L

        /** Bounds the resolution probe, which reads up to two small ranges per stream. */
        private const val STREAM_PROBE_TIMEOUT_SECONDS = 10L

        /** A height such as "720p" or "1080P" in one label segment. */
        private val LABEL_HEIGHT_REGEX = Regex("""(?<!\d)\d{3,4}p\b""", RegexOption.IGNORE_CASE)

        /** The "1280x534" an HLS variant name carries. */
        private val FRAME_SIZE_REGEX = Regex("""(\d{3,5})[xX](\d{3,5})""")

        private val SIGNED_EXPIRY_REGEX = Regex("""[?&]expires?=(\d{10,13})(?:&|$)""", RegexOption.IGNORE_CASE)

        /** VidHide mirrors 4k-bk links as player pages rather than files. */
        private val VIDHIDE_HOSTS = listOf("hdstream4u.com")

        /** A whole P.A.C.K.E.R. block, from `eval(function(p,a,c,k,e,d)` to its `.split('|')))`. */
        private val VIDHIDE_PACKED_REGEX =
            Regex("""eval\(function\(p,a,c,k,e,d\).*?\.split\('\|'\)\)\)""", RegexOption.DOT_MATCHES_ALL)

        /** The packer's arguments: payload, radix, count and the `|`-joined keyword list. */
        private val PACKER_ARGS_REGEX =
            Regex("""\}\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)

        private val PACKER_WORD_REGEX = Regex("""\b\w+\b""")

        private val VIDHIDE_LINKS_REGEX = Regex("""var\s+links\s*=\s*(\{[^}]*\})""")

        private val VIDHIDE_TRACK_REGEX = Regex("""\{file:"([^"]+)",label:"([^"]*)",kind:"(\w+)"""")

        /** A live master answers in 1-3 s; a stalled CDN never does. */
        private const val VIDHIDE_PROBE_TIMEOUT_SECONDS = 12L

        private const val HLS_PROBE_BYTES = 64L

        /** Enough of a playlist to tell a master from a media playlist: a master is far smaller. */
        private const val HLS_HEAD_BYTES = 32L * 1024

        /** The hubcloud /drive/ link on a hubdrive /file/ page; absent when the file is gone. */
        private val HUBDRIVE_CLOUD_LINK_REGEX = Regex("""href="(https?://[^"]*hubcloud\.[a-z]+/drive/[A-Za-z0-9]+)"""")

        /** hubcloud's hand-off to its link generator. */
        private val HUBCLOUD_GENERATOR_REGEX = Regex("""var url\s*=\s*'(https?://[^']+)'""")

        /** Mirror buttons on the hubcloud generator page. */
        private val HUBCLOUD_BUTTON_REGEX = Regex("""<a[^>]+href="([^"]+)"[^>]*class="btn[^"]*"""")

        /** hubcdn's redirect, carrying the destination base64-encoded in `r`. */
        private val HUBCDN_REURL_REGEX = Regex("""var reurl\s*=\s*"([^"]+)"""")

        /** Keeps a verbose Nexus quality string from overflowing the picker. */
        private const val NEXUS_LABEL_LIMIT = 40

        /**
         * Caps the "Hindi dub"-style audio descriptor. Anything longer is not a
         * language tag but the whole quality string lacking a resolution, which
         * the fallback branch already handles.
         */
        private const val NEXUS_AUDIO_LIMIT = 24

        /** Release-source tags worth surfacing, best-quality first. */
        private val NEXUS_RELEASE_TAGS = listOf(
            "BluRay",
            "WEB-DL",
            "WEBRip",
            "HDTS",
            "HDTV",
            "CAM",
        )

        /** Matches a size tag such as "20.26 GB" or "643.3 MB". */
        private val NEXUS_SIZE_REGEX = Regex("""\d+(\.\d+)?\s*[MG]B""", RegexOption.IGNORE_CASE)

        /** A height written with its unit, "2160p" or "720P", as opposed to a bare number. */
        private val NEXUS_EXPLICIT_HEIGHT_REGEX = Regex("""(?<!\d)(\d{3,4})[pP]\b""")

        /** An episode tag such as "S1E1" or "S01E10" in a quality string. */
        private val NEXUS_EPISODE_TAG_REGEX = Regex("""\bS\d{1,2}E\d{1,4}\b""", RegexOption.IGNORE_CASE)

        /** Upstream names the newer scrapers lead their quality strings with. */
        private val NEXUS_UPSTREAM_NAMES = setOf(
            "purstream",
            "pulse",
            "vixolity",
            "icemango",
            "mahalala",
            "hguider",
            "fsl",
            "direct r2",
        )

        /**
         * Codec tags whose digits would otherwise be read as a resolution.
         *
         * "1.4 GB | Hindi | English | BluRay | x264" has no height at all, and
         * the x264 was picked up as 264p until these were stripped first.
         */
        private val NEXUS_CODEC_NOISE_REGEX =
            Regex("""\b(?:[xh]\.?26[45]|hevc|avc|av1|vp9|aac|ac3|dd5|dts|atmos)\b""", RegexOption.IGNORE_CASE)

        /**
         * A bracketed language list: `[Hindi, English] - 720P` or `480P (Telugu)`.
         * Only one group matches per string, so both bracket styles share it.
         */
        private val NEXUS_BRACKETED_AUDIO_REGEX = Regex("""[\[(]([^\])]+)[\])]""")

        /**
         * Pipe-separated tags that describe the release rather than its audio.
         *
         * Everything else between pipes is treated as a language, so this has to
         * cover the codec, container and source words the backends emit.
         */
        private val NEXUS_NON_AUDIO_TAGS = setOf(
            "bluray", "web-dl", "webrip", "webdl", "hdrip", "hdts", "hdtv", "cam", "dvdrip",
            "hevc", "avc", "x264", "x265", "h264", "h265", "h.264", "h.265", "av1", "vp9",
            "mkv", "mp4", "ts", "dts", "atmos", "aac", "ac3", "dd", "ddp", "truehd", "org",
            "10bit", "8bit", "hdr", "sdr", "dv", "remux", "esub", "msub",
            // The placeholder used when a source names no quality at all, not a language.
            "auto",
            // 4k-Hublink leads its quality string with the file host ("HubDrive | 11.4 GB | …"),
            // which otherwise read as a language: "HubCloud, Hindi, English audio".
            "hubcloud", "hubdrive", "hubcdn", "gdflix", "pixeldrain", "filepress", "gofile",
            "direct", "direct r2", "fsl", "hguider", "10gbps",
        )

        /**
         * Audio codec tags worth showing, most specific first. They separate releases that
         * share a height and languages, e.g. 4k-Hublink's DTS BluRay from its AAC encode.
         */
        private val NEXUS_AUDIO_CODEC_TAGS = listOf("TrueHD", "Atmos", "DTS", "DDP", "EAC3", "AC3", "DD", "AAC", "Opus")

        /** Words that already say what kind of track a descriptor names. */
        private val NEXUS_AUDIO_WORDS = listOf("dub", "sub", "audio")

        /**
         * Stream hosts that require the site Referer, matched on the
         * registrable suffix because the subdomain rotates per request.
         *
         * Kept as an allowlist: VidPi's segment host serves media bare and
         * rejects the header outright, so this cannot be a global default.
         *
         * `itsnitrox.tech` fronts Multi-blue's (and Nitro's) masters: 403 bare, 200 with the
         * Referer. Their segments sit on `workers.dev`, which already has it.
         */
        private val NEXUS_REFERER_HOST_SUFFIXES = listOf("workers.dev", "itsnitrox.tech")

        /**
         * The active scrapers offered for the Nexus backend, each a separate upstream
         * site reached by its own request.
         *
         * Updated against the 19 December 2026 inventory. Retired scrapers and providers with
         * neither web nor download support are omitted. Newly advertised but non-playing
         * providers remain opt-in; an upstream "online" flag alone is not playback evidence.
         */
        val NEXUS_PROVIDERS = listOf(
            NexusProvider("mahalala", "Mahalala", 4),
            NexusProvider("watchout", "Multi-bill", 0),
            NexusProvider("castle", "CastVid", 4),
            NexusProvider("nitro", "Nitro", 4),
            NexusProvider("awsind", "AwsPly", 2),
            NexusProvider("streamflix", "StremFx", 4),
            NexusProvider("purstream", "PureWave", 4),
            NexusProvider("hdplay", "Loa", 4),
            NexusProvider("vixolity", "Vixo", 0),
            NexusProvider("stvv", "Stvvid", 0),
            NexusProvider("k4khdhub", "4k-Hub", 4),
            NexusProvider("k4khdhub-direct", "4k-Hublink", 4),
            NexusProvider("moviesdrive", "MD-4K", 4),
            NexusProvider("hdhub4u-direct", "4k-bkl", 3),
            NexusProvider("hdhub4u", "4k-bk", 2),
            NexusProvider("filmyfly", "FlyVid", 0),
            NexusProvider("filmyfly-direct", "FlyVid Direct", 0),
            NexusProvider("movone", "MovOne", 0),
            NexusProvider("showbox-online", "Xuhd", 0),
            NexusProvider("zoko", "ZokoAnime", 0),
        )

        /** Hub scrapers are enabled by default, but their mirrors can hit host quota limits. */
        internal val NEXUS_HUB_PROVIDERS = setOf("k4khdhub", "k4khdhub-direct")

        /** Enabled out of the box; see [nexusProviderEntries] for provider status notes. */
        val NEXUS_PROVIDER_DEFAULT: Set<String> = setOf(
            "castle", // CastVid - HLS across movies, TV, anime, and K-Drama
            "mahalala", // Mahalala - 1080p HEVC DASH across movies, TV, anime, and K-Drama
            "streamflix", // StremFx - MKV across all 5 categories
            "purstream", // PureWave - HLS across TV and anime
            "hdplay", // Loa - HLS across movies, TV, anime, and K-Drama
        ) + NEXUS_HUB_PROVIDERS

        /** Scrapers serving dead PNG placeholders, 404s, or PNG/BMP-wrapped TS segments when tested. */
        private val NEXUS_BROKEN_SEGMENTS = setOf("nitro")

        /** No sources in their latest checks; kept opt-in in case the upstream recovers. */
        private val NEXUS_NO_VIDEO = setOf(
            "moviesdrive",
            "hdhub4u-direct",
            "hdhub4u",
            "stvv",
            "filmyfly",
            "filmyfly-direct",
        )

        /** Multi-bill returns URLs, but both sampled movie/episode hosts failed DNS resolution. */
        private val NEXUS_SOURCE_DNS_UNAVAILABLE = setOf("watchout")

        /**
         * Scrapers that resolve source URLs whose upstream media is unavailable (HTTP 403/404/502).
         *
         * Vixo (vixolity) returns worker HLS URLs for every probed title, but its upstream
         * `ha.vixolity.com` currently answers 403 (worker 502), checked 6 December 2026.
         * AwsPly (awsind) returns HLS URLs whose media answered 404 on 19 December 2026.
         */
        private val NEXUS_UPSTREAM_BLOCKED = setOf("vixolity", "awsind")

        /**
         * Scrapers whose file host sits behind a Cloudflare browser challenge, which a player
         * cannot solve. Kept apart from [NEXUS_UPSTREAM_BLOCKED] because the cause is the
         * challenge (`cf-mitigated: challenge`), not a refusal of the request itself.
         *
         * movone (MovOne) lists up to 36 files a title, but its a.111477.xyz host answers every
         * request, Referer or not, with "Just a moment..." (403).
         */
        private val NEXUS_CHALLENGE_REQUIRED = setOf("movone")

        /**
         * Scrapers that answer `febbox_cookie_required` without the user's own Febbox login,
         * which the site's player collects in a separate form. The extension has no such login,
         * so Xuhd (showbox-online) never returns a source.
         */
        private val NEXUS_COOKIE_REQUIRED = setOf("showbox-online")

        /** Entry labels for the provider preference, ordered as the list is. */
        fun nexusProviderEntries(): List<String> = NEXUS_PROVIDERS.map { provider ->
            val note = when {
                provider.scraper in NEXUS_HUB_PROVIDERS -> " - quota / host blocked when tested"
                provider.scraper in NEXUS_PROVIDER_DEFAULT -> ""
                provider.scraper in NEXUS_NO_VIDEO -> " - no video when tested"
                provider.scraper in NEXUS_SOURCE_DNS_UNAVAILABLE -> " - source DNS unavailable when tested"
                provider.scraper in NEXUS_UPSTREAM_BLOCKED -> " - source host unavailable when tested"
                provider.scraper in NEXUS_BROKEN_SEGMENTS -> " - invalid or wrapped segments when tested"
                provider.scraper in NEXUS_CHALLENGE_REQUIRED -> " - challenge required"
                provider.scraper in NEXUS_COOKIE_REQUIRED -> " - needs a Febbox login"
                else -> ""
            }
            "${provider.label}$note"
        }

        fun nexusProviderValues(): List<String> = NEXUS_PROVIDERS.map { it.scraper }

        /**
         * Matches a trailing "[Multi-Lang]" or "(FHD)" tag on a Nexus server
         * name, together with whatever separator precedes it. Verified against
         * all 27 names the backend has been seen to return.
         */
        private val NEXUS_SERVER_TAG_REGEX = Regex("""\s*[-–]?\s*[\[(][^\])]*[\])]\s*$""")

        private const val NEXUS_SALT_LENGTH = 10
        private const val NEXUS_SALT_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

        private val HEVC_NAMES = setOf("hevc", "h265", "h.265")

        // Their token embeds an expiry; the site itself signs ~2 minutes ahead.
        private const val VIDLINK_TOKEN_TTL_SECONDS = 120L
        private val FLUX_DASH_BASE_TAGS = setOf("Period", "AdaptationSet", "Representation")
        private val QUALITY_4K_REGEX = Regex("""\b4k\b""", RegexOption.IGNORE_CASE)
        private val QUALITY_BARE_HEIGHT_REGEX = Regex("""(?<!\d)(2160|1440|1080|720|576|540|480|360|240)(?!\d)""")
        private val qualityRegex = Regex("""(\d{3,4})[pP]?""")

        /** The independent backend families offered in settings. */
        val SERVER_DISPLAY_NAMES: List<String> = listOf(
            VIDLINK_NAME,
            NEXUS_NAME,
            CINEJOY_NAME,
            CINEFLIX_NAME,
            VIDFAST_NAME,
            SCREENSCAPE_NAME,
            KISS_NAME,
            KOTO_NAME,
            HARU_NAME,
            FLUX_NAME,
            SORA_NAME,
            AKI_NAME,
            ISHI_NAME,
            GAIA_NAME,
            MIRO_NAME,
        )

        /**
         * Order the video list groups servers in. Mirrors [SERVER_DISPLAY_NAMES]
         * so the picker follows the same order as the settings list rather than
         * the alphabet; a name missing from it sorts last instead of throwing.
         */
        private val SERVER_ORDER_HINT: List<String> = SERVER_DISPLAY_NAMES

        /** No verified native path yet; this does not mean the provider's website is offline. */
        val UNAVAILABLE_SERVERS: Set<String> = emptySet()

        /** Interactive-player and transport-dependent providers remain opt-in. */
        val EXPERIMENTAL_SERVERS: Set<String> = emptySet()

        val DEFAULT_SERVERS: Set<String> = SERVER_DISPLAY_NAMES.toSet() - UNAVAILABLE_SERVERS - EXPERIMENTAL_SERVERS

        fun serverStatusNote(displayName: String): String? = when (displayName) {
            CINEFLIX_NAME -> "browser verification may be required"
            SCREENSCAPE_NAME -> "browser verification may be required"
            HARU_NAME -> "interactive player verification required"
            GAIA_NAME -> "browser verification may be required"
            else -> null
        }

        /** Audio-language hint shown per server in the preference list. */
        fun audioLabelFor(displayName: String): String = when (displayName) {
            VIDLINK_NAME -> "Original"
            NEXUS_NAME -> "Multi-Lang"
            CINEJOY_NAME -> "Multi-Lang"
            CINEFLIX_NAME -> "Original"
            VIDFAST_NAME -> "Multi-Lang"
            SCREENSCAPE_NAME -> "Multi-Lang"
            KISS_NAME -> "Original"
            KOTO_NAME -> "Sub/Dub"
            HARU_NAME -> "Original"
            FLUX_NAME -> "Original"
            SORA_NAME -> "Original"
            AKI_NAME -> "Original"
            ISHI_NAME -> "Multi-Lang"
            GAIA_NAME -> "Multi-Lang"
            MIRO_NAME -> "Multi-Lang"
            else -> "Unknown"
        }
    }
}
