package eu.kanade.tachiyomi.animeextension.en.rentaro

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// ============================== TMDB DTOs ===============================
@Serializable
data class PageDto<T>(
    val page: Int,
    val results: List<T>,
    @SerialName("total_pages")
    val totalPages: Int,
)

@Serializable
data class MediaItemDto(
    val id: Int,
    @SerialName("poster_path")
    val posterPath: String? = null,
    @SerialName("media_type")
    val mediaType: String? = null,
    val title: String? = null,
    val name: String? = null,
    @SerialName("original_language")
    val originalLanguage: String? = null,
    @SerialName("origin_country")
    val originCountries: List<String> = emptyList(),
    @SerialName("genre_ids")
    val genreIds: List<Int> = emptyList(),
) {
    val realTitle: String
        get() = title ?: name ?: "No Title"
}

@Serializable
data class ExternalIdsDto(
    @SerialName("imdb_id")
    val imdbId: String? = null,
)

@Serializable
data class GenreDto(val name: String)

@Serializable
data class CompanyDto(val name: String)

@Serializable
data class NetworkDto(val name: String)

// ============================= Movie Detail =============================
@Serializable
data class MovieDetailDto(
    val id: Int,
    val title: String,
    val genres: List<GenreDto> = emptyList(),
    val overview: String? = null,
    @SerialName("poster_path")
    val posterPath: String? = null,
    @SerialName("backdrop_path")
    val backdropPath: String? = null,
    val status: String? = null,
    @SerialName("release_date")
    val releaseDate: String? = null,
    @SerialName("vote_average")
    val voteAverage: Float = 0f,
    @SerialName("production_companies")
    val productionCompanies: List<CompanyDto> = emptyList(),
    @SerialName("origin_country")
    val countries: List<String>? = null,
    @SerialName("original_title")
    val originalTitle: String? = null,
    @SerialName("external_ids")
    val externalIds: ExternalIdsDto? = null,
    val tagline: String? = null,
    val homepage: String? = null,
    val runtime: Int? = null,
)

// ============================== TV Detail ==============================
@Serializable
data class TvDetailDto(
    val id: Int,
    val name: String,
    val genres: List<GenreDto> = emptyList(),
    val overview: String? = null,
    @SerialName("poster_path")
    val posterPath: String? = null,
    @SerialName("backdrop_path")
    val backdropPath: String? = null,
    val status: String? = null,
    @SerialName("first_air_date")
    val firstAirDate: String? = null,
    @SerialName("last_air_date")
    val lastAirDate: String? = null,
    val seasons: List<SeasonDto> = emptyList(),
    val networks: List<NetworkDto> = emptyList(),
    @SerialName("production_companies")
    val productionCompanies: List<CompanyDto> = emptyList(),
    @SerialName("vote_average")
    val voteAverage: Float = 0f,
    @SerialName("origin_country")
    val countries: List<String>? = null,
    @SerialName("original_name")
    val originalName: String? = null,
    @SerialName("external_ids")
    val externalIds: ExternalIdsDto? = null,
    val tagline: String? = null,
    val homepage: String? = null,
)

@Serializable
data class SeasonDto(
    val id: Int,
    val name: String,
    @SerialName("season_number")
    val seasonNumber: Int,
    @SerialName("episode_count")
    val episodeCount: Int = 0,
)

// =========================== TV Season Detail ===========================
@Serializable
data class TvSeasonDetailDto(
    val episodes: List<EpisodeDto> = emptyList(),
)

@Serializable
data class EpisodeDto(
    val name: String,
    @SerialName("episode_number")
    val episodeNumber: Int,
    @SerialName("air_date")
    val airDate: String? = null,
)

// ============================ VidLink ============================
// Independent backend: its own signed-token API, no external decryption
// service. Responses carry either a per-quality map of progressive files or a
// single adaptive HLS playlist, so both shapes are modelled here.
@Serializable
data class VidLinkResponseDto(
    val stream: VidLinkStreamDto? = null,
)

@Serializable
data class VidLinkStreamDto(
    val type: String? = null,
    // Adaptive variant: one master playlist (HLS .m3u8 or DASH .mpd).
    val playlist: String? = null,
    // Progressive variant: quality label ("720") -> file entry.
    val qualities: Map<String, VidLinkQualityDto>? = null,
    val captions: List<VidLinkCaptionDto> = emptyList(),
    // Signed CloudFront cookie required by the DASH CDN. Without it the
    // manifest and every segment return 403.
    val playlistHeaders: Map<String, String>? = null,
    val playbackMetadata: VidLinkPlaybackMetadataDto? = null,
)

@Serializable
data class VidLinkPlaybackMetadataDto(
    val format: String? = null,
    val codecName: String? = null,
    val resolutions: List<String> = emptyList(),
)

@Serializable
data class VidLinkQualityDto(
    val url: String? = null,
    val type: String? = null,
    // "hevc"/"h265" files fail on players without hardware support, so the
    // codec is surfaced in the video label rather than silently offered.
    val codecName: String? = null,
    // Per-file request headers the API asks for; empty means send none.
    val headers: Map<String, String> = emptyMap(),
)

@Serializable
data class VidLinkCaptionDto(
    val url: String? = null,
    val language: String? = null,
)

// ============================= Nexus =============================
// Independent Nexus backend. Its API is symmetrically encrypted, so both the
// request and the response bodies are opaque strings; these model the decrypted
// JSON rather than the wire format.
@Serializable
data class NexusEnvelopeDto(
    @SerialName("_hash")
    val hash: String? = null,
)

@Serializable
data class NexusServersDto(
    val servers: List<NexusServerDto> = emptyList(),
)

/**
 * One selectable Nexus scraper.
 *
 * Not a wire type: this is the local catalogue backing the provider
 * preference, so the picker can be built without first calling the API.
 *
 * @param scraper value /api/sources expects as its `provider`
 * @param label backend display name, redundant tag trimmed
 * @param hitRate how many of four probe titles returned a playable source
 */
data class NexusProvider(
    val scraper: String,
    val label: String,
    val hitRate: Int,
)

@Serializable
data class NexusServerDto(
    val id: JsonPrimitive? = null,
    val name: String? = null,
    // The value the /api/sources call expects as its `provider`.
    val scraper: String? = null,
    val enabled: Boolean? = null,
    val disabled: Boolean? = null,
    @SerialName("isDisable")
    val isDisabled: Boolean? = null,
    @SerialName("web_support")
    val webSupport: Boolean? = null,
    @SerialName("dl_support")
    val downloadSupport: Boolean? = null,
) {
    // Download-only hub providers are usable natively even when the site's web player hides them.
    // Missing capability fields remain compatible with older catalogue responses.
    val isAvailable: Boolean
        get() = enabled != false && disabled != true && isDisabled != true &&
            (webSupport != false || downloadSupport == true)
}

@Serializable
data class NexusSourcesDto(
    // Explicit JSON `null` here, not just an absent key, for a provider with no
    // match: seen live from k4khdhub and hdhub4u. A non-null type would fail to
    // deserialise and lose the whole response, so it is nullable and normalised.
    @SerialName("sources")
    val sourcesOrNull: List<NexusSourceDto>? = null,
    val error: String? = null,
) {
    val sources: List<NexusSourceDto> get() = sourcesOrNull.orEmpty()
}

@Serializable
data class NexusSourceDto(
    val url: String? = null,
    // Usually a string ("1080p 2.9 GB | BluRay") but rive-flowcast sends a bare
    // number (720). Held as a primitive because `ignoreUnknownKeys` tolerates
    // unexpected fields and never a mismatched type, so declaring String here
    // makes that one provider's whole response unreadable.
    @SerialName("quality")
    val qualityRaw: JsonPrimitive? = null,
    @SerialName("label")
    val labelRaw: JsonPrimitive? = null,
    val type: String? = null,
    // A real JSON boolean, for the same reason as above.
    val isEmbed: Boolean? = null,
    val headers: Map<String, String>? = null,
) {
    /** The quality text, whichever JSON type it arrived as. */
    val quality: String? get() = qualityRaw?.contentOrNull

    val label: String? get() = labelRaw?.contentOrNull
}

// ============================ CineJoy ============================
// Independent CineJoy backend. Its API answers an encrypted body, so one call is
// needed: api.wing.st/g returns the ciphertext for a body that [CineJoyCipher]
// seals and opens in-process, using standard P-256 ECDH, HKDF and AES-GCM.

/** One upstream scraper CineJoy exposes, from `/servers`. */
@Serializable
data class CineJoyServerDto(
    val name: String? = null,
    val status: String? = null,
    // Flag image URL rather than a language code, so it is only usable as a
    // rough origin hint and is deliberately not surfaced in labels.
    val language: String? = null,
    val description: String? = null,
    @SerialName("4k")
    val is4k: Boolean = false,
)

@Serializable
data class CineJoyServersDto(
    val servers: List<CineJoyServerDto> = emptyList(),
)

/** The decrypted reply from `api.wing.st/g`. */
@Serializable
data class CineJoyDecResultDto(
    val data: CineJoyDataDto? = null,
    val status: Int? = null,
)

@Serializable
data class CineJoyDataDto(
    // Absent, rather than empty, for a title the server has no source for.
    val stream: List<CineJoyStreamDto> = emptyList(),
)

@Serializable
data class CineJoyStreamDto(
    // "hls" carries `playlist`; "file" carries `qualities`.
    val type: String? = null,
    // Upstream label, e.g. "primary" or "RedeFlix 720p".
    val id: String? = null,
    val playlist: String? = null,
    val qualities: Map<String, CineJoyQualityDto>? = null,
    val captions: List<CineJoyCaptionDto> = emptyList(),
)

@Serializable
data class CineJoyQualityDto(
    val url: String? = null,
    val type: String? = null,
)

@Serializable
data class CineJoyCaptionDto(
    val url: String? = null,
    val language: String? = null,
    val display: String? = null,
    val type: String? = null,
    val id: String? = null,
)

/** Plain-JSON subtitle catalogue served separately from the encrypted video API. */
@Serializable
data class CineJoySubtitleResponseDto(
    val total: Int = 0,
    val subtitles: List<CineJoyCaptionDto> = emptyList(),
)

// ============================= CineFlix =============================
// Independent CineFlix backend. Plain JSON throughout: a suggestions endpoint
// resolves a title to the slug its playback API needs, then a proof of work
// releases the stream. No external decryption service is involved.
@Serializable
data class CineFlixSuggestionsDto(
    val items: List<CineFlixSuggestionDto> = emptyList(),
)

@Serializable
data class CineFlixSuggestionDto(
    // Trailing token of the slug; the slug itself arrives in `href`.
    val id: String? = null,
    val href: String? = null,
    val title: String? = null,
    // "movie" or "series" — the only signal separating the two, since a query
    // readily returns both.
    val type: String? = null,
    val year: Int? = null,
    // TMDB path, which is unique per title and so confirms the match.
    val posterUrl: String? = null,
) {
    /** Slug the playback API expects, taken from `href` and verified. */
    val slug: String?
        get() = href?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
}

@Serializable
data class CineFlixChallengeDto(
    val version: Int? = null,
    val program: String? = null,
    val rounds: Int? = null,
    val challengeId: String? = null,
    val challenge: String? = null,
    val difficulty: Int? = null,
    val expiresAt: Long? = null,
) {
    /**
     * v3 challenges ship a multi-round bytecode program evaluated by the
     * `/playback-proof.js` worker; anything else is the legacy single-hash form.
     */
    val isV3: Boolean
        get() = (version ?: 1) >= 3 || !program.isNullOrBlank() || (rounds ?: 1) > 1
}

@Serializable
data class CineFlixStreamResponseDto(
    val stream: CineFlixStreamDto? = null,
    val tracks: List<CineFlixTrackDto> = emptyList(),
    val segments: CineFlixSegmentsDto? = null,
)

@Serializable
data class CineFlixSegmentsDto(
    val intro: JsonElement? = null,
    val credits: JsonElement? = null,
)

@Serializable
data class CineFlixStreamDto(
    val url: String? = null,
    // "hls" for every stream seen so far.
    val type: String? = null,
)

@Serializable
data class CineFlixTrackDto(
    // "captions" for subtitles; other kinds are ignored.
    val kind: String? = null,
    val file: String? = null,
    val language: String? = null,
    val label: String? = null,
    val default: Boolean = false,
)

// ============================ VidFast ============================
// Decrypted JSON shapes returned by VidFast's Protection Client v3 (`VidFastClient`).

@Serializable
data class VidFastServerDto(
    val name: String? = null,
    // Free text such as "Original audio, 4K?" — the master playlist carries the real heights.
    val description: String? = null,
    val image: String? = null,
    // Short-lived sealed token passed to the `fetch` endpoint to resolve this server's stream.
    val data: String? = null,
)

@Serializable
data class VidFastStreamDto(
    // HLS master/media playlist, DASH manifest, or progressive MP4 (may carry faststream-* params).
    val url: String? = null,
    // True when the CDN rejects a Referer, so the header must be omitted.
    val noReferrer: Boolean = false,
    // True when `url` is a progressive MP4 rather than an adaptive playlist.
    val mp4: Boolean = false,
    @SerialName("4kAvailable")
    val is4k: Boolean = false,
    // Inline caption objects (`{file, label, kind}`) when present; kept as JsonElement for safety.
    val tracks: List<JsonElement> = emptyList(),
)

/**
 * One subtitle from `/wyzie`.
 *
 * Plain JSON with no cipher, so subtitles are fetched directly in parallel with the stream.
 */
@Serializable
data class VidFastSubtitleDto(
    // Human-readable name, e.g. "English" or "Brazilian Portuguese".
    val display: String? = null,
    // Two-letter code, plus "pb" for Brazilian Portuguese.
    val language: String? = null,
    val url: String? = null,
    val encoding: String? = null,
)

// ============================ Screenscape DTOs ============================

/** Encrypted v3 handshake reply from `/api/<token route>`. */
@Serializable
data class ScreenscapeHandshakeDto(
    val pk: String? = null,
    val d: String? = null,
    val iv: String? = null,
    val v: Int = 0,
)

/** Encrypted v3 reply wrapper every Screenscape server route answers with. */
@Serializable
data class ScreenscapeEnvelopeDto(
    val d: String? = null,
    val iv: String? = null,
    val ts: Long? = null,
    val v: Int = 0,
)

/** Decrypted bootstrap reply: the per-session keys for every later call. */
@Serializable
data class ScreenscapeAuthDto(
    val responseKey: String? = null,
    val apiToken: String? = null,
)

/** Decrypted v3 response wrapper carrying the echoed timestamp and payload body. */
@Serializable
data class ScreenscapeBodyEnvelopeDto(
    val ts: Long? = null,
    val body: ScreenscapeStreamsDto? = null,
)

/** Decrypted server reply. */
@Serializable
data class ScreenscapeStreamsDto(
    val streams: List<ScreenscapeStreamDto> = emptyList(),
)

@Serializable
data class ScreenscapeStreamDto(
    val name: String? = null,
    val url: String? = null,
    val quality: String? = null,
    val size: String? = null,
    // "hls", "mp4", "mkv", "direct", "dash", "auto" or absent.
    val type: String? = null,
    val headers: Map<String, String>? = null,
    // Absent or "Original" for many entries; the name then carries the language.
    val language: String? = null,
    val subServer: String? = null,
    val provider: String? = null,
    // Pixeldrain and similar pages the site offers only as downloads.
    val downloadOnly: Boolean = false,
)

// ============================== KissKH DTOs ==============================

/** One `/DramaList/Search` hit. Only the title says which season a hit is. */
@Serializable
data class KissSearchItemDto(
    val id: Int? = null,
    val title: String? = null,
    val episodesCount: Int? = null,
)

@Serializable
data class KissDramaDto(
    // "TVSeries", "Movie", "Anime" or "Hollywood"; the last covers films and series alike.
    val type: String? = null,
    val episodes: List<KissEpisodeDto> = emptyList(),
)

@Serializable
data class KissEpisodeDto(
    val id: Int? = null,
    // Sent as 1.0, 2.0, …
    val number: Double? = null,
)

@Serializable
data class KissVideoDto(
    @SerialName("Video")
    val video: String? = null,
    // 1 is an HLS media playlist, 0 a progressive MP4, 2 a countdown for an unaired episode.
    @SerialName("Type")
    val type: Int? = null,
    // The HLS stream behind the player's "Data saver" button, when the episode has one.
    val dataSaver: String? = null,
)

@Serializable
data class KissSubtitleDto(
    val src: String? = null,
    val label: String? = null,
    val default: Boolean = false,
)

// ============================== Anikoto DTOs ==============================

/** An Anikoto `ajax/...` reply whose result is an HTML fragment. */
@Serializable
data class KotoHtmlDto(
    val status: Int? = null,
    val result: String? = null,
)

/** `ajax/server?get=`: the embed a server plays from. */
@Serializable
data class KotoServerDto(
    val status: Int? = null,
    val result: KotoServerResultDto? = null,
)

@Serializable
data class KotoServerResultDto(
    val url: String? = null,
)

/** MegaPlay's `/stream/getSources`. The stream is sealed in `enc`; see [MegaPlayCipher]. */
@Serializable
data class MegaPlaySourcesDto(
    val enc: String? = null,
    val tracks: List<MegaPlayTrackDto> = emptyList(),
)

@Serializable
data class MegaPlayTrackDto(
    val file: String? = null,
    val label: String? = null,
    // "captions" for subtitles; a thumbnail sprite track would be "thumbnails".
    val kind: String? = null,
    val default: Boolean = false,
)

/** What [MegaPlayCipher] opens `enc` into. */
@Serializable
data class MegaPlayFileDto(
    val file: String? = null,
)

// ====================== Videasy / VidSrc.to DTOs ======================

/** `vs_src.php`: the player page the entry hands the request on to. */
@Serializable
data class HaruEntryDto(
    val src: String? = null,
)

/** `window.CFG` of the player's landing page. */
@Serializable
data class HaruLandingDto(
    val playerUrl: String? = null,
)

/**
 * `window.CONFIG` of the player page. A film names its stream request in [api]; an episode gives
 * [streamBase] and the season and episode are appended.
 */
@Serializable
data class HaruPlayerDto(
    val api: String? = null,
    val metaApi: String? = null,
    val streamBase: String? = null,
    val apiToken: String? = null,
    val turnstile: Boolean = false,
    val castGate: Boolean = false,
    val cstCaptcha: Boolean = false,
    val rateLimited: Boolean = false,
) {
    val requiresVerification: Boolean
        get() = apiToken.isNullOrBlank() && (turnstile || castGate || cstCaptcha)
}

/** vidsrc.sh `api.php`. The stream list is sealed in `data.stream_urls`; see [VidSrcCipher]. */
@Serializable
data class HaruStreamDto(
    val data: HaruStreamDataDto? = null,
    @SerialName("default_subs")
    val defaultSubs: List<HaruSubtitleDto>? = null,
    val vs: HaruWindowDto? = null,
    // Signed on the stream host for the requester's address range; the token `/generate.php`
    // accepts in place of the page's single-use `apiToken`.
    @SerialName("gen_token")
    val genToken: String? = null,
)

@Serializable
data class HaruStreamDataDto(
    // One sealed string when the reply carries `vs`, a plain array of URLs when it does not.
    @SerialName("stream_urls")
    val streamUrls: JsonElement? = null,
    @SerialName("stream_urls_api_host")
    val streamUrlsApiHost: String? = null,
)

/** The decryptor the reply was sealed for, regenerated every five minutes. */
@Serializable
data class HaruWindowDto(
    @SerialName("wasm_url")
    val wasmUrl: String? = null,
    val wasm: String? = null,
)

@Serializable
data class HaruSubtitleDto(
    val lang: String? = null,
    val url: String? = null,
)

// ============================ ZxcStream DTOs ============================

/** The current player's metadata, used verbatim when requesting sources. */
@Serializable
data class FluxDetailsDto(
    val title: String? = null,
    val name: String? = null,
    @SerialName("release_date")
    val releaseDate: String? = null,
    @SerialName("first_air_date")
    val firstAirDate: String? = null,
    @SerialName("last_air_date")
    val lastAirDate: String? = null,
    @SerialName("imdb_id")
    val imdbId: String? = null,
)

/** Token minting response carrying the per-route ticket, timestamp, and session id. */
@Serializable
data class FluxTokenDto(
    val token: String? = null,
    // Milliseconds. Read as a primitive so a number and a quoted number are both taken.
    val ts: JsonPrimitive? = null,
    val sessionId: String? = null,
)

/** `/backend/servers/<server>`. Each link is sealed; see [ZxcCipher]. */
@Serializable
data class FluxSourcesDto(
    val success: Boolean = false,
    val links: List<FluxLinkDto>? = null,
)

@Serializable
data class FluxLinkDto(
    val type: String? = null,
    val link: String? = null,
    // The height, as a number or a quoted one; absent or 0 for a stream that names none.
    val resolution: JsonPrimitive? = null,
)

@Serializable
data class FluxCaptionsDto(
    val captions: List<FluxCaptionDto>? = null,
)

@Serializable
data class FluxCaptionDto(
    val display: String? = null,
    val file: String? = null,
)

// ============================ OneTouchTV DTOs ============================

@Serializable
internal data class OneTouchResponseDto<T>(
    val success: Boolean = false,
    val result: T? = null,
)

@Serializable
internal data class OneTouchTitleDto(
    val id: String? = null,
    val title: String? = null,
    val otherTitles: List<String>? = null,
    val type: String? = null,
    val year: JsonPrimitive? = null,
    val episodes: List<OneTouchEpisodeDto>? = null,
)

@Serializable
internal data class OneTouchEpisodeDto(
    val id: String? = null,
    val identifier: String? = null,
    val episode: JsonPrimitive? = null,
    val playId: JsonPrimitive? = null,
) {
    /** Mirrors the app's gSA: explicit playId, -episode- suffix, then "first". */
    val sourceId: String
        get() = playId?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: id?.substringAfterLast("-episode-", "")?.takeIf { it.isNotBlank() }
            ?: "first"
}

@Serializable
internal data class OneTouchSourcesDto(
    val sources: List<OneTouchSourceDto>? = null,
    val track: List<OneTouchTrackDto>? = null,
)

@Serializable
internal data class OneTouchSourceDto(
    val url: String? = null,
    val type: String? = null,
    val name: String? = null,
    val quality: String? = null,
)

@Serializable
internal data class OneTouchTrackDto(
    val file: String? = null,
    val name: String? = null,
    val code: String? = null,
    val kind: String? = null,
    val default: Boolean = false,
)

// =========================== HollyMovieHD DTOs ===========================

@Serializable
internal data class AkiSearchDto(
    val title: String? = null,
    val url: String? = null,
    val subtype: String? = null,
)

@Serializable
internal data class AkiEmbedsDto(
    // PHP may serialise an empty server map as `[]` instead of `{}`; read flexibly.
    @SerialName("servers_iframe")
    val iframes: JsonElement? = null,
    val subtitles: JsonElement? = null,
)

@Serializable
internal data class AkiSourcesDto(
    val success: Boolean = false,
    val sources: List<AkiSourceDto>? = null,
    val tracks: List<AkiTrackDto>? = null,
)

@Serializable
internal data class AkiSourceDto(
    val file: String? = null,
    val label: String? = null,
    val type: String? = null,
)

@Serializable
internal data class AkiTrackDto(
    val file: String? = null,
    val label: String? = null,
    val kind: String? = null,
)

// ============================== Vidrock DTOs ==============================

/** One source of `vidrock.net/api/...`. [url] is sealed (see [VidrockCipher]) and empty for a source with no stream. */
@Serializable
data class IshiSourceDto(
    val url: String? = null,
    val language: String? = null,
    val type: String? = null,
)

/** One caption of `sub.vdrk.site/v2/...`. */
@Serializable
data class IshiCaptionDto(
    val label: String? = null,
    val file: String? = null,
)

// ============================== Vumeto DTOs ==============================

/** `GET vumeto.live/api/config`: active player origin. */
@Serializable
internal data class VumetoConfigDto(
    val embedOrigin: String? = null,
)

/** `GET player.vumeto.live/_player/resolve`: resolved stream list for one provider. */
@Serializable
internal data class VumetoResolveDto(
    val sources: List<VumetoSourceDto> = emptyList(),
)

@Serializable
internal data class VumetoSourceDto(
    val url: String? = null,
    val directUrl: String? = null,
    val label: String? = null,
    val quality: String? = null,
    val language: String? = null,
    val type: String? = null,
    val subtitles: List<VumetoSubtitleDto> = emptyList(),
)

@Serializable
internal data class VumetoSubtitleDto(
    val url: String? = null,
    val lang: String? = null,
    val label: String? = null,
)

/** `GET pp.animex.one/rest/api/sources`: resolved anime streams behind Vumeto's `aniembed` provider. */
@Serializable
internal data class AniembedSourcesDto(
    val sources: List<AniembedSourceDto> = emptyList(),
    val tracks: List<AniembedTrackDto>? = null,
    val headers: Map<String, String>? = null,
)

@Serializable
internal data class AniembedSourceDto(
    val url: String? = null,
    val quality: String? = null,
    val type: String? = null,
)

@Serializable
internal data class AniembedTrackDto(
    val url: String? = null,
    val lang: String? = null,
    val label: String? = null,
    val kind: String? = null,
)

// ============================== Movir DTOs ==============================

/** `GET api.wecollege.net/seed`: short-lived decryption seed for Vidy (`www.vidy.st`). */
@Serializable
internal data class VidySeedDto(
    val seed: String? = null,
    val ttlMs: Long? = null,
)

@Serializable
internal data class VidyResponseDto(
    val sources: List<VidySourceDto> = emptyList(),
    val subtitles: List<VidySubtitleDto> = emptyList(),
)

@Serializable
internal data class VidySourceDto(
    val quality: String? = null,
    val url: String? = null,
)

@Serializable
internal data class VidySubtitleDto(
    val lang: String? = null,
    val language: String? = null,
    val url: String? = null,
)

/** `GET themoviebox.uk/api/resolve`: Movir download / `cld` stream list. */
@Serializable
internal data class MovieBoxResolveDto(
    val sources: List<MovieBoxSourceDto> = emptyList(),
)

@Serializable
internal data class MovieBoxSourceDto(
    val provider: String? = null,
    val server: String? = null,
    val url: String? = null,
    @SerialName("original_url")
    val originalUrl: String? = null,
    val quality: String? = null,
    val type: String? = null,
    val language: String? = null,
)

/** `GET movilax.lol/api/resolve`: Tier-1 `cld` (`flaxmovies.xyz`) direct stream list. */
@Serializable
internal data class MovilaxResolveDto(
    val sources: List<MovilaxSourceDto> = emptyList(),
    val subtitles: List<MovilaxSubtitleDto> = emptyList(),
)

@Serializable
internal data class MovilaxSourceDto(
    val provider: String? = null,
    val server: String? = null,
    val name: String? = null,
    val quality: String? = null,
    val protocol: String? = null,
    val type: String? = null,
    val format: String? = null,
    val directPlay: Boolean? = null,
    val url: String? = null,
)

@Serializable
internal data class MovilaxSubtitleDto(
    val label: String? = null,
    val language: String? = null,
    val url: String? = null,
    val file: String? = null,
)

/** `GET opensubtitles-v3.strem.io/subtitles/...`: fallback OpenSubtitles caption list. */
@Serializable
internal data class StremioSubtitlesResponseDto(
    val subtitles: List<StremioSubtitleDto> = emptyList(),
)

@Serializable
internal data class StremioSubtitleDto(
    val url: String? = null,
    val lang: String? = null,
)
