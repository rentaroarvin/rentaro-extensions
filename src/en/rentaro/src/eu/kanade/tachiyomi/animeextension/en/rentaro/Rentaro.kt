package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.content.SharedPreferences
import android.os.Build
import android.text.InputType
import androidx.annotation.RequiresApi
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.ProgressiveVideoSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelMapNotNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.last
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class Rentaro :
    AnimeHttpSource(),
    ConfigurableAnimeSource,
    ProgressiveVideoSource {

    override val name = "Rentaro"

    private val preferences: SharedPreferences by getPreferencesLazy {
        clearOldPrefs()
    }

    // Official TMDB v3 API.
    //
    // The previous speedracelight mirror began returning Cloudflare 1027 / HTTP 429 for
    // catalogue, search and detail requests. The v3 key is necessarily public in a client APK,
    // so this uses the same working public key as the WatchBox host rather than depending on an
    // unofficial proxy for all metadata.
    override val baseUrl = "https://api.themoviedb.org/3"

    private val apiUrl = baseUrl

    /** Starts an official TMDB request with the v3 API key already attached. */
    private fun tmdbUrlBuilder(): HttpUrl.Builder = apiUrl.toHttpUrl().newBuilder()
        .addQueryParameter("api_key", TMDB_V3_KEY)

    override val lang = "en"
    override val supportsLatest = true

    // Fallback to DNS-over-HTTPS only when the device's resolver fails or sinkholes a host.
    private val dohDns by lazy { DohFallbackDns() }

    // TMDB metadata requests get the same fallback, so a sinkholed api.themoviedb.org still resolves.
    override val client: OkHttpClient by lazy { network.client.newBuilder().dns(dohDns).build() }

    private val extractorClient by lazy { client.newBuilder().dns(dohDns).build() }

    // Older compatible hosts still keep a separate Cloudflare-aware client.
    @Suppress("DEPRECATION")
    private val extractorChallengeClient by lazy { network.cloudflareClient.newBuilder().dns(dohDns).build() }

    private val extractor by lazy {
        RentaroExtractor(
            extractorClient,
            headers,
            challengeClient = { extractorChallengeClient },
        )
    }

    // ============================== Popular ===============================
    override fun popularAnimeRequest(page: Int): Request = GET(tabUrl(preferences.popularListPref, PREF_POPULAR_DEFAULT, page))

    override fun popularAnimeParse(response: Response): AnimesPage = parseMediaPage(response)

    /**
     * Resolves a tab preference to a list endpoint. Both tabs point at real
     * TMDB lists, so a single request is enough; [RentaroFilters.KEY_RECENT]
     * is the one exception and is handled by [getLatestUpdates].
     */
    private fun tabUrl(key: String, fallbackKey: String, page: Int): HttpUrl {
        val path = RentaroFilters.listByKey(key)?.path
            ?: RentaroFilters.listByKey(fallbackKey)?.path
            ?: listOf("trending", "all", "week")
        return listUrl(path, page)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val key = preferences.latestListPref
        // "Recently Released" has no list endpoint: it merges two discover
        // queries sorted by release date.
        if (key == RentaroFilters.KEY_RECENT) {
            val types = if (preferences.latestPref == "movie") {
                listOf("movie", "tv")
            } else {
                listOf("tv", "movie")
            }
            // Either list alone is still a useful page; only fail when every request failed.
            return types.parallelMapOrThrowIfAllFail { mediaType ->
                client.newCall(recentlyReleasedRequest(page, mediaType))
                    .awaitSuccess()
                    .use { latestUpdatesParse(it) }
            }.let { animePages ->
                AnimesPage(
                    animePages.flatMap { it.animes },
                    animePages.any { it.hasNextPage },
                )
            }
        }

        return client.newCall(latestUpdatesRequest(page))
            .awaitSuccess()
            .use { latestUpdatesParse(it) }
    }

    override fun latestUpdatesRequest(page: Int): Request = GET(tabUrl(preferences.latestListPref, PREF_LATEST_LIST_DEFAULT, page))

    /** Newest releases that already aired, with a vote floor to drop noise. */
    private fun recentlyReleasedRequest(page: Int, mediaType: String): Request {
        val isMovie = mediaType == "movie"
        val dateField = if (isMovie) "primary_release_date" else "first_air_date"
        val url = tmdbUrlBuilder().apply {
            addPathSegment("discover")
            addPathSegment(mediaType)
            addQueryParameter("language", "en-US")
            addQueryParameter("sort_by", "$dateField.desc")
            addQueryParameter("page", page.toString())
            addQueryParameter("vote_count.gte", MIN_VOTES_FOR_RECENT_SORT)
            addQueryParameter("$dateField.lte", today())
        }.build()
        return GET(url)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = parseMediaPage(response)

    // =============================== Search ===============================
    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        // The intent filter accepts both schemes, so match both here or an
        // http deep link would fall through to a plain text search.
        if (query.startsWith("https://") || query.startsWith("http://")) {
            val url = query.toHttpUrlOrNull() ?: throw Exception("Unsupported url")
            if (url.host !in DEEP_LINK_HOSTS) {
                throw Exception("Unsupported url")
            }
            val type = url.pathSegments.getOrNull(0)
                ?: throw Exception("Unsupported url")
            val rawId = url.pathSegments.getOrNull(1)
                ?: throw Exception("Unsupported url")
            if (type !in listOf("movie", "tv")) throw Exception("Unsupported url")
            // TMDB canonical paths append a slug: "/movie/550-fight-club".
            val id = rawId.takeWhile { it.isDigit() }
            if (id.isEmpty()) throw Exception("Unsupported url")
            return getSearchAnime(page, "$PREFIX_ID$type/$id", filters)
        }

        // Deep link from RentaroUrlActivity: "id:<type>/<id>"
        if (query.startsWith(PREFIX_ID)) {
            val rawPath = query.substringAfter(PREFIX_ID)
            if (!DEEP_LINK_PATH_REGEX.matches(rawPath)) {
                return AnimesPage(emptyList(), false)
            }
            val url = "/$rawPath"
            val tempAnime = SAnime.create().apply { this.url = url }
            return runCatching {
                getAnimeDetails(tempAnime).apply { this.url = url }
                    .let(::listOf)
            }.getOrElse { emptyList() }
                .let { AnimesPage(it, false) }
        }

        val typeIndex = filters.filterIsInstance<RentaroFilters.TypeFilter>()
            .firstOrNull()?.state ?: RentaroFilters.TYPE_ALL
        val isAnimes = typeIndex == RentaroFilters.TYPE_ANIMES
        val isAll = typeIndex == RentaroFilters.TYPE_ALL

        val listIndex = filters.filterIsInstance<RentaroFilters.ListFilter>()
            .firstOrNull()?.state ?: 0
        val selectedList = RentaroFilters.BROWSE_LISTS.getOrNull(listIndex)

        val rawPages: List<PageDto<MediaItemDto>> = if (query.isNotBlank() && isAll) {
            listOfNotNull(fetchMediaPage(textSearchRequest(page, query, "multi")))
        } else if (query.isBlank() && selectedList?.path != null) {
            // A ready-made TMDB list; filters other than Type don't apply.
            listOfNotNull(fetchMediaPage(GET(listUrl(selectedList.path, page))))
        } else {
            val mediaTypes: List<String> = when (typeIndex) {
                RentaroFilters.TYPE_MOVIES -> listOf("movie")
                RentaroFilters.TYPE_TV, RentaroFilters.TYPE_ANIMES -> listOf("tv")
                else -> if (preferences.latestPref == "movie") listOf("movie", "tv") else listOf("tv", "movie")
            }
            mediaTypes.parallelMapNotNull { mediaType ->
                val request = if (query.isNotBlank()) {
                    textSearchRequest(page, query, mediaType)
                } else if (selectedList?.key == RentaroFilters.KEY_RECENT) {
                    recentlyReleasedRequest(page, mediaType)
                } else {
                    discoverRequest(page, mediaType, filters, animesOnly = isAnimes)
                }
                fetchMediaPage(request)
            }
        }

        var items = rawPages.flatMap { it.results }
        if (query.isNotBlank() && isAll) {
            items = items.filter { it.mediaType == "movie" || it.mediaType == "tv" }
        }
        // Ready-made lists ignore the discover params, so honour Type here.
        if (query.isBlank() && selectedList?.path != null) {
            items = when (typeIndex) {
                RentaroFilters.TYPE_MOVIES -> items.filter(::isMovieItem)
                RentaroFilters.TYPE_TV, RentaroFilters.TYPE_ANIMES -> items.filterNot(::isMovieItem)
                else -> items
            }
        }
        if (isAnimes) items = items.filter(::isLikelyAnime)
        val hasNextPage = rawPages.any { it.page < it.totalPages }

        return AnimesPage(items.map(::mediaItemToSAnime), hasNextPage)
    }

    /** Curated list endpoints omit `media_type`; fall back to the title field. */
    private fun isMovieItem(media: MediaItemDto): Boolean = media.mediaType?.let { it == "movie" } ?: (media.title != null)

    private fun listUrl(path: List<String>, page: Int): HttpUrl = tmdbUrlBuilder().apply {
        path.forEach(::addPathSegment)
        addQueryParameter("language", "en-US")
        addQueryParameter("page", page.toString())
    }.build()

    private suspend fun fetchMediaPage(request: Request): PageDto<MediaItemDto>? = runCatching {
        client.newCall(request).awaitSuccess()
            .parseAs<PageDto<MediaItemDto>>()
    }.getOrNull()

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = throw UnsupportedOperationException("Not used; getSearchAnime is overridden")

    override fun searchAnimeParse(response: Response): AnimesPage = parseMediaPage(response)

    private fun textSearchRequest(page: Int, query: String, mediaType: String): Request {
        val url = tmdbUrlBuilder().apply {
            addPathSegment("search")
            addPathSegment(mediaType)
            addQueryParameter("language", "en-US")
            addQueryParameter("page", page.toString())
            addQueryParameter("query", query)
        }.build()
        return GET(url)
    }

    private fun discoverRequest(
        page: Int,
        mediaType: String,
        filters: AnimeFilterList,
        animesOnly: Boolean,
    ): Request {
        val isMovie = mediaType == "movie"

        val sortIndex = filters.filterIsInstance<RentaroFilters.SortFilter>()
            .firstOrNull()?.state ?: RentaroFilters.SORT_POPULAR
        val sortBy = RentaroFilters.sortValue(sortIndex, isMovie)

        val genreMap = if (isMovie) {
            RentaroFilters.MOVIE_GENRE_MAP
        } else {
            RentaroFilters.TV_GENRE_MAP
        }
        val userGenres = filters.filterIsInstance<RentaroFilters.GenreFilter>()
            .firstOrNull()?.state
            ?.filter { it.state }
            ?.mapNotNull { genreMap[it.name] }
            .orEmpty()
        val genreIds = if (animesOnly) (listOf("16") + userGenres).distinct() else userGenres
        val genreParam = genreIds.joinToString(",")

        val excluded = filters.filterIsInstance<RentaroFilters.ExcludeGenreFilter>()
            .firstOrNull()?.state
            ?.filter { it.state }
            ?.mapNotNull { genreMap[it.name] }
            ?.filterNot { it in genreIds }
            .orEmpty()
            .joinToString(",")

        val providers = filters.filterIsInstance<RentaroFilters.WatchProviderFilter>()
            .firstOrNull()?.state
            ?.filter { it.state }
            ?.joinToString("|") { it.id }
            .orEmpty()

        val monetization = filters.filterIsInstance<RentaroFilters.MonetizationFilter>()
            .firstOrNull()?.state
            ?.withIndex()
            ?.filter { it.value.state }
            ?.mapNotNull { RentaroFilters.MONETIZATION_TYPES.getOrNull(it.index)?.second }
            .orEmpty()
            .joinToString("|")

        val regionIndex = filters.filterIsInstance<RentaroFilters.RegionFilter>()
            .firstOrNull()?.state ?: 0
        val region = RentaroFilters.REGIONS.getOrNull(regionIndex)?.second ?: "US"

        val languageIndex = filters.filterIsInstance<RentaroFilters.LanguageFilter>()
            .firstOrNull()?.state ?: 0
        val language = RentaroFilters.LANGUAGES.getOrNull(languageIndex)?.second.orEmpty()

        val year = filters.filterIsInstance<RentaroFilters.YearFilter>()
            .firstOrNull()?.state?.trim().orEmpty()
            .takeIf { it.length == 4 && it.all(Char::isDigit) }
            .orEmpty()

        val minRatingIndex = filters.filterIsInstance<RentaroFilters.MinRatingFilter>()
            .firstOrNull()?.state ?: 0
        val minRating = RentaroFilters.MIN_RATINGS.getOrNull(minRatingIndex).orEmpty()

        val runtimeIndex = filters.filterIsInstance<RentaroFilters.RuntimeFilter>()
            .firstOrNull()?.state ?: 0
        val runtime = RentaroFilters.RUNTIME_RANGES.getOrNull(runtimeIndex)

        val certIndex = filters.filterIsInstance<RentaroFilters.CertificationFilter>()
            .firstOrNull()?.state ?: 0
        val certification = RentaroFilters.CERTIFICATIONS.getOrNull(certIndex).orEmpty()

        val statusIndex = filters.filterIsInstance<RentaroFilters.SeriesStatusFilter>()
            .firstOrNull()?.state ?: 0
        val seriesStatus = RentaroFilters.SERIES_STATUS.getOrNull(statusIndex).orEmpty()

        val seriesTypeIndex = filters.filterIsInstance<RentaroFilters.SeriesTypeFilter>()
            .firstOrNull()?.state ?: 0
        val seriesType = RentaroFilters.SERIES_TYPES.getOrNull(seriesTypeIndex).orEmpty()

        val networks = filters.filterIsInstance<RentaroFilters.NetworkFilter>()
            .firstOrNull()?.state
            ?.filter { it.state }
            ?.joinToString("|") { it.id }
            .orEmpty()

        val url = tmdbUrlBuilder().apply {
            addPathSegment("discover")
            addPathSegment(mediaType)
            addQueryParameter("sort_by", sortBy)
            addQueryParameter("language", "en-US")
            addQueryParameter("page", page.toString())

            if (genreParam.isNotBlank()) addQueryParameter("with_genres", genreParam)
            if (excluded.isNotBlank()) addQueryParameter("without_genres", excluded)

            // "Animes only" already pins the original language to Japanese.
            if (animesOnly) {
                addQueryParameter("with_original_language", "ja")
            } else if (language.isNotBlank()) {
                addQueryParameter("with_original_language", language)
            }

            if (year.isNotBlank()) {
                val yearField = if (isMovie) "primary_release_year" else "first_air_date_year"
                addQueryParameter(yearField, year)
            }

            if (minRating.isNotBlank()) {
                addQueryParameter("vote_average.gte", minRating)
                // Without a vote floor, a single 10/10 vote outranks everything.
                addQueryParameter("vote_count.gte", MIN_VOTES_FOR_RATING_SORT)
            }

            // Availability filters are meaningless without a region.
            if (providers.isNotBlank() || monetization.isNotBlank()) {
                addQueryParameter("watch_region", region)
                if (providers.isNotBlank()) addQueryParameter("with_watch_providers", providers)
                if (monetization.isNotBlank()) {
                    addQueryParameter("with_watch_monetization_types", monetization)
                }
            }

            if (isMovie) {
                runtime?.let { (min, max) ->
                    min?.let { addQueryParameter("with_runtime.gte", it) }
                    max?.let { addQueryParameter("with_runtime.lte", it) }
                }
                if (certification.isNotBlank()) {
                    addQueryParameter("certification_country", "US")
                    addQueryParameter("certification", certification)
                }
            } else {
                if (seriesStatus.isNotBlank()) addQueryParameter("with_status", seriesStatus)
                if (seriesType.isNotBlank()) addQueryParameter("with_type", seriesType)
                if (networks.isNotBlank()) addQueryParameter("with_networks", networks)
            }

            // Rating sorts need a floor; date sorts need an upper bound so
            // unreleased titles don't fill the first pages.
            when {
                RentaroFilters.sortNeedsVoteFloor(sortIndex) && minRating.isBlank() -> {
                    addQueryParameter("vote_count.gte", MIN_VOTES_FOR_RATING_SORT)
                }
                RentaroFilters.sortIsByDate(sortIndex) -> {
                    if (minRating.isBlank()) {
                        addQueryParameter("vote_count.gte", MIN_VOTES_FOR_RECENT_SORT)
                    }
                    val dateField = if (isMovie) {
                        "primary_release_date.lte"
                    } else {
                        "first_air_date.lte"
                    }
                    addQueryParameter(dateField, today())
                }
            }
        }.build()
        return GET(url)
    }

    private fun today(): String = synchronized(DATE_FORMATTER) {
        DATE_FORMATTER.format(Date())
    }

    private fun isLikelyAnime(item: MediaItemDto): Boolean {
        val isJapanese = item.originalLanguage == "ja" || "JP" in item.originCountries
        return isJapanese && ANIMATION_GENRE_ID in item.genreIds
    }

    // ============================== Filters ==============================
    override fun getFilterList(): AnimeFilterList = RentaroFilters.getFilterList()

    // ============================== Details ==============================
    // anime.url holds TMDB paths: "/movie/<id>" or "/tv/<id>".
    override fun getAnimeUrl(anime: SAnime): String = TMDB_WEB_URL + anime.url

    private fun animeUrlToId(anime: SAnime): Pair<String, String> = animeUrlRegex.find(anime.url)?.let { matchResult ->
        val type = matchResult.groupValues[1]
        val rawId = matchResult.groupValues[2]
        type to rawId
    } ?: throw IllegalArgumentException("Invalid anime URL: ${anime.url}")

    override fun animeDetailsRequest(anime: SAnime): Request {
        val (type, id) = animeUrlToId(anime)
        val url = tmdbUrlBuilder().apply {
            addPathSegment(type)
            addPathSegment(id)
            addQueryParameter("append_to_response", "external_ids")
        }.build()
        return GET(url)
    }

    override fun animeDetailsParse(response: Response): SAnime = try {
        if ("/movie/" in response.request.url.toString()) {
            movieDetailsParse(response)
        } else {
            tvDetailsParse(response)
        }
    } catch (e: Exception) {
        throw Exception("Failed to parse details.", e)
    }

    private fun movieDetailsParse(response: Response): SAnime {
        val movie = response.parseAs<MovieDetailDto>()
        return SAnime.create().apply {
            title = movie.title
            url = "/movie/${movie.id}"
            thumbnail_url = movie.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
            author = movie.productionCompanies.joinToString { it.name }
            genre = movie.genres.joinToString { it.name }
            status = parseStatus(movie.status)
            description = buildString {
                movie.overview?.also { append(it + "\n\n") }
                val details = listOfNotNull(
                    "**Type:** Movie",
                    movie.voteAverage.takeIf { it > 0f }?.let {
                        "**Score:** ★ ${String.format(Locale.US, "%.1f", it)}"
                    },
                    movie.tagline?.takeIf(String::isNotBlank)?.let { "**Tagline:** *$it*" },
                    movie.releaseDate?.takeIf(String::isNotBlank)?.let { "**Release Date:** $it" },
                    movie.countries?.takeIf { it.isNotEmpty() }
                        ?.let { "**Country:** ${it.joinToString()}" },
                    movie.originalTitle?.takeIf {
                        it.isNotBlank() && it.trim() != movie.title.trim()
                    }?.let { "**Original Title:** $it" },
                    movie.runtime?.takeIf { it > 0 }?.let {
                        val hours = it / 60
                        val minutes = it % 60
                        "**Runtime:** ${if (hours > 0) "${hours}h " else ""}${minutes}m"
                    },
                    movie.homepage?.takeIf(String::isNotBlank)?.let { "**[Official Site]($it)**" },
                    movie.externalIds?.imdbId?.let {
                        "**[IMDB](https://www.imdb.com/title/$it)**"
                    },
                )
                if (details.isNotEmpty()) {
                    append(details.joinToString("\n"))
                }
                movie.backdropPath?.let {
                    if (isNotEmpty()) append("\n\n")
                    append("![Backdrop](https://image.tmdb.org/t/p/w1280$it)")
                }
            }
        }
    }

    private fun tvDetailsParse(response: Response): SAnime {
        val tv = response.parseAs<TvDetailDto>()
        return SAnime.create().apply {
            title = tv.name
            url = "/tv/${tv.id}"
            thumbnail_url = tv.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
            author = tv.productionCompanies.joinToString { it.name }
            artist = tv.networks.joinToString { it.name }
            genre = tv.genres.joinToString { it.name }
            status = parseStatus(tv.status)
            description = buildString {
                tv.overview?.also { append(it + "\n\n") }
                val details = listOfNotNull(
                    "**Type:** TV Show",
                    tv.voteAverage.takeIf { it > 0f }?.let {
                        "**Score:** ★ ${String.format(Locale.US, "%.1f", it)}"
                    },
                    tv.tagline?.takeIf(String::isNotBlank)?.let { "**Tagline:** *$it*" },
                    tv.firstAirDate?.takeIf(String::isNotBlank)?.let { "**First Air Date:** $it" },
                    tv.lastAirDate?.takeIf(String::isNotBlank)?.let { "**Last Air Date:** $it" },
                    tv.countries?.takeIf { it.isNotEmpty() }
                        ?.let { "**Country:** ${it.joinToString()}" },
                    tv.originalName?.takeIf {
                        it.isNotBlank() && it.trim() != tv.name.trim()
                    }?.let { "**Original Name:** $it" },
                    tv.homepage?.takeIf(String::isNotBlank)?.let { "**[Official Site]($it)**" },
                    tv.externalIds?.imdbId?.let {
                        "**[IMDB](https://www.imdb.com/title/$it)**"
                    },
                )
                if (details.isNotEmpty()) {
                    append(details.joinToString("\n"))
                }
                tv.backdropPath?.let {
                    if (isNotEmpty()) append("\n\n")
                    append("![Backdrop](https://image.tmdb.org/t/p/w1280$it)")
                }
            }
        }
    }

    /**
     * Maps in parallel and keeps whatever succeeded, so one failed request costs only its own
     * entry. When every request fails the first error is rethrown instead of presenting an empty
     * result as if there were nothing to show. Cancellation always propagates.
     */
    private suspend fun <T, R> Iterable<T>.parallelMapOrThrowIfAllFail(transform: suspend (T) -> R): List<R> {
        val outcomes = coroutineScope {
            map { item ->
                async {
                    try {
                        Result.success(transform(item))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
            }.awaitAll()
        }
        val values = outcomes.filter { it.isSuccess }.map { it.getOrThrow() }
        if (values.isEmpty()) {
            outcomes.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
        }
        return values
    }

    // ============================== Episodes ==============================
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val (type, _) = animeUrlToId(anime)
        val response = client.newCall(animeDetailsRequest(anime)).awaitSuccess()
        return if (type == "tv") {
            val tv = response.parseAs<TvDetailDto>()
            val extraData = Triple(
                tv.name,
                tv.firstAirDate?.take(4) ?: "",
                tv.externalIds?.imdbId ?: "",
            )
            val extraDataEncoded = extraData.toJsonString()
            tv.seasons
                .filter { it.seasonNumber > 0 }
                .parallelMapOrThrowIfAllFail { season ->
                    val seasonUrl = tmdbUrlBuilder().apply {
                        addPathSegment("tv")
                        addPathSegment(tv.id.toString())
                        addPathSegment("season")
                        addPathSegment(season.seasonNumber.toString())
                    }.build()
                    val seasonDetail = client.newCall(GET(seasonUrl))
                        .awaitSuccess()
                        .parseAs<TvSeasonDetailDto>()
                    seasonDetail.episodes.map { episode ->
                        SEpisode.create().apply {
                            name = "S${season.seasonNumber} E${episode.episodeNumber} - " +
                                "${episode.name}${scheduledNote(episode.airDate, isMovie = false)}"
                            episode_number = episode.episodeNumber.toFloat()
                            scanlator = "Season ${season.seasonNumber}"
                            date_upload = parseDate(episode.airDate)
                            url = "tv/${tv.id}/${season.seasonNumber}/" +
                                "${episode.episodeNumber}#$extraDataEncoded"
                        }
                    }
                }
                .flatten()
                .sortedWith(
                    compareByDescending<SEpisode> {
                        it.scanlator?.substringAfter(" ")?.toIntOrNull()
                    }.thenByDescending { it.episode_number },
                )
        } else {
            val movie = response.parseAs<MovieDetailDto>()
            val extraData = Triple(
                movie.title,
                movie.releaseDate?.take(4) ?: "",
                movie.externalIds?.imdbId ?: "",
            )
            val extraDataEncoded = extraData.toJsonString()
            listOf(
                SEpisode.create().apply {
                    name = "Movie${scheduledNote(movie.releaseDate, isMovie = true)}"
                    episode_number = 1.0f
                    date_upload = parseDate(movie.releaseDate)
                    url = "movie/${movie.id}#$extraDataEncoded"
                },
            )
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException("Not used")

    // ============================ Video Links ============================

    // Rentaro lists its own episodes and hosters; the request/parse pairs below are never used.
    override fun seasonListParse(response: Response): List<SAnime> = throw UnsupportedOperationException("Not used")

    override fun hosterListParse(response: Response): List<Hoster> = throw UnsupportedOperationException("Not used")

    /**
     * One hoster per enabled server, except Miro, which has one per enabled provider.
     * Catalogue order is the lib 16 host's order of preference.
     *
     * Nothing is requested here. Each hoster is resolved on its own by [getVideoList], so a
     * host loading them side by side shows a server's streams as soon as that server answers,
     * and one that is slow or down holds up nobody but itself. A single Miro hoster would
     * wait for every Miro provider before returning any streams.
     */
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val enabled = preferences.enabledServerNames
        return RentaroExtractor.SERVER_DISPLAY_NAMES
            .filter { it in enabled }
            .flatMap { server ->
                if (server == Movir.SERVER_NAME) {
                    Movir.hosters(episode.url, preferences.enabledMiroProviders)
                } else {
                    listOf(Hoster(hosterUrl = episode.url, hosterName = server))
                }
            }
    }

    /** Resolves just this hoster, not other providers in the same family. */
    @RequiresApi(Build.VERSION_CODES.N)
    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val miroProvider = hoster.internalData.takeIf { hoster.hosterName.startsWith("${Movir.SERVER_NAME}/") }
        return videosFlow(
            episodeUrl = hoster.hosterUrl,
            servers = setOf(if (miroProvider != null) Movir.SERVER_NAME else hoster.hosterName),
            miroProviders = miroProvider?.let { setOf(it) } ?: preferences.enabledMiroProviders,
        ).last()
    }

    /**
     * Streams for [episode] from every enabled server, including individual Miro provider batches.
     *
     * Backend families are started concurrently and differ widely in cost, so joining them all
     * before returning can withhold usable streams until the slowest enabled path finishes. Hosts
     * that recognise [ProgressiveVideoSource] collect this instead and can start playback before
     * every backend has completed. Lib 16 hosts that list hosters never call it; they get the same
     * streams one hoster at a time through [getHosterList] and [getVideoList].
     *
     * Emissions are cumulative and fully ordered; the last one is the whole list.
     */
    @RequiresApi(Build.VERSION_CODES.N)
    override fun getVideoListFlow(episode: SEpisode): Flow<List<Video>> = videosFlow(episode.url, preferences.enabledServerNames)

    @RequiresApi(Build.VERSION_CODES.N)
    private fun videosFlow(
        episodeUrl: String,
        servers: Set<String>,
        miroProviders: Set<String> = preferences.enabledMiroProviders,
    ): Flow<List<Video>> {
        val (path, extraDataEncoded) = episodeUrl.split("#", limit = 2)
        val (title, year, imdbId) =
            extraDataEncoded.parseAs<Triple<String, String, String>>()

        return extractor.videosFlowFromUrl(
            path = path,
            title = title,
            year = year,
            imdbId = imdbId,
            enabledServers = servers,
            subLimit = preferences.subLimitPref.toIntOrNull()
                ?: PREF_SUB_LIMIT_DEFAULT.toInt(),
            qualityPref = preferences.qualityPref,
            enabledNexusProviders = preferences.enabledNexusProviders,
            enabledCineJoyServers = preferences.enabledCineJoyServers,
            enabledScreenscapeLanguages = preferences.enabledScreenscapeLanguages,
            enabledScreenscapeServers = preferences.enabledScreenscapeServers,
            enabledMiroProviders = miroProviders,
        )
    }

    // ============================== Settings ==============================
    private val SharedPreferences.popularListPref by preferences.delegate(
        PREF_POPULAR_KEY,
        PREF_POPULAR_DEFAULT,
    )
    private val SharedPreferences.latestListPref by preferences.delegate(
        PREF_LATEST_LIST_KEY,
        PREF_LATEST_LIST_DEFAULT,
    )
    private val SharedPreferences.qualityPref by preferences.delegate(
        PREF_QUALITY_KEY,
        PREF_QUALITY_DEFAULT,
    )
    private val SharedPreferences.latestPref by preferences.delegate(
        PREF_LATEST_KEY,
        PREF_LATEST_DEFAULT,
    )
    private val SharedPreferences.subLimitPref by preferences.delegate(
        PREF_SUB_LIMIT_KEY,
        PREF_SUB_LIMIT_DEFAULT,
    )
    private val SharedPreferences.enabledServerNames: Set<String> by preferences.delegate(
        PREF_SERVERS_KEY,
        PREF_SERVERS_DEFAULT,
    )
    private val SharedPreferences.enabledNexusProviders: Set<String> by preferences.delegate(
        PREF_NEXUS_PROVIDERS_KEY,
        RentaroExtractor.NEXUS_PROVIDER_DEFAULT,
    )
    private val SharedPreferences.enabledCineJoyServers: Set<String> by preferences.delegate(
        PREF_CINEJOY_SERVERS_KEY,
        RentaroExtractor.CINEJOY_SERVER_DEFAULT,
    )
    private val SharedPreferences.enabledScreenscapeServers: Set<String> by preferences.delegate(
        PREF_SCREENSCAPE_SERVERS_KEY,
        RentaroExtractor.SCREENSCAPE_SERVER_DEFAULT,
    )
    private val SharedPreferences.enabledScreenscapeLanguages: Set<String> by preferences.delegate(
        PREF_SCREENSCAPE_LANGUAGES_KEY,
        RentaroExtractor.SCREENSCAPE_LANGUAGE_DEFAULT,
    )
    private val SharedPreferences.enabledMiroProviders: Set<String> by preferences.delegate(
        PREF_MIRO_PROVIDERS_KEY,
        RentaroExtractor.MIRO_PROVIDER_DEFAULT,
    )

    private fun SharedPreferences.clearOldPrefs(): SharedPreferences {
        // Remove the domain setting persisted by earlier versions; the
        // metadata host and player origin are both fixed now.
        if (contains(PREF_DOMAIN_KEY)) {
            edit().remove(PREF_DOMAIN_KEY).apply()
        }

        // Retired server settings are no longer displayed or queried. Their names are
        // pruned from the enabled-server selection below.
        if (contains("pref_vidlove_providers") || contains("pref_optin_yoru") || contains("pref_optin_pulse")) {
            edit()
                .remove("pref_vidlove_providers")
                .remove("pref_optin_yoru")
                .remove("pref_optin_pulse")
                .apply()
        }

        // Drop server names removed from the catalog; restore defaults
        // if nothing valid remains (catalog pruning happens occasionally).
        val pendingOptIn = NEW_SERVERS_OPT_IN.filterNot { (key, _) -> getBoolean(key, false) }
        val pendingOptOut = WITHDRAWN_SERVERS_OPT_OUT
            .filterNot { (key, _) -> getBoolean(key, false) }
        val storedServers = getStringSet(PREF_SERVERS_KEY, null)
        if (storedServers != null) {
            val knownServers = RentaroExtractor.SERVER_DISPLAY_NAMES.toSet()
            val validServers = storedServers.intersect(knownServers)
            // Pruning alone can only shrink the set, so newly added servers
            // would stay switched off forever on an existing install. Opt those
            // in once, tracked by key so it happens exactly one time each.
            val added = pendingOptIn.flatMap { (_, names) -> names }.filter { it in knownServers }
            // Conversely, a server force-enabled by an earlier version cannot be
            // pruned once it turns out to be broken, because the name is still
            // valid. Withdraw those once, on the same one-shot basis.
            val removed = pendingOptOut.flatMap { (_, names) -> names }.toSet()
            val healed = (validServers + added - removed).ifEmpty { PREF_SERVERS_DEFAULT }

            if (healed != storedServers || pendingOptIn.isNotEmpty() || pendingOptOut.isNotEmpty()) {
                edit().apply {
                    putStringSet(PREF_SERVERS_KEY, healed)
                    pendingOptIn.forEach { (key, _) -> putBoolean(key, true) }
                    pendingOptOut.forEach { (key, _) -> putBoolean(key, true) }
                }.apply()
            }
        } else if (pendingOptIn.isNotEmpty() || pendingOptOut.isNotEmpty()) {
            // Fresh installs already default to PREF_SERVERS_DEFAULT; spend current
            // migration markers so the user's first opt-out is not undone on restart.
            edit().apply {
                pendingOptIn.forEach { (key, _) -> putBoolean(key, true) }
                pendingOptOut.forEach { (key, _) -> putBoolean(key, true) }
            }.apply()
        }

        // The Art provider default was first derived from how many probe titles
        // each scraper answered for, which turned out not to track whether the
        // source plays. Following each one through to real media bytes produced
        // a different set, so the stored selection is reset once to match. Keyed
        // so a later hand-picked selection is never overridden again.
        if (!getBoolean(PREF_NEXUS_PROVIDERS_RESET_KEY, false)) {
            edit().apply {
                putStringSet(PREF_NEXUS_PROVIDERS_KEY, RentaroExtractor.NEXUS_PROVIDER_DEFAULT)
                putBoolean(PREF_NEXUS_PROVIDERS_RESET_KEY, true)
            }.apply()
        }

        // CineJoy moved to wing.st and now advertises four providers. Reset once so an
        // existing installation does not retain removed names such as Castle or Sakura.
        if (!getBoolean(PREF_CINEJOY_SERVERS_RESET_KEY, false)) {
            edit().apply {
                putStringSet(PREF_CINEJOY_SERVERS_KEY, RentaroExtractor.CINEJOY_SERVER_DEFAULT)
                putBoolean(PREF_CINEJOY_SERVERS_RESET_KEY, true)
            }.apply()
        }

        // The November catalogue replaced Lisbon, Solara and Athens. Keep current manual
        // selections, including an intentionally empty one, and replace only retired choices.
        if (!getBoolean(PREF_CINEJOY_CATALOGUE_20261127_KEY, false)) {
            val selected = getStringSet(PREF_CINEJOY_SERVERS_KEY, null)
            edit().apply {
                if (selected != null) {
                    putStringSet(PREF_CINEJOY_SERVERS_KEY, RentaroExtractor.migrateCineJoyServers(selected))
                }
                putBoolean(PREF_CINEJOY_CATALOGUE_20261127_KEY, true)
            }.apply()
        }

        // Sun's December 2026 catalogue: `castel` (renamed from MONGO to MSBOX) failed DNS on its
        // media host, while CAT (`scapeplus`) and ALS (`als`) now play cleanly alongside Sealx and
        // Elite. Reset once to the verified default set; later manual choices are left alone.
        if (!getBoolean(PREF_SCREENSCAPE_CATALOGUE_20261206_KEY, false)) {
            edit().apply {
                putStringSet(PREF_SCREENSCAPE_SERVERS_KEY, RentaroExtractor.SCREENSCAPE_SERVER_DEFAULT)
                putBoolean(PREF_SCREENSCAPE_CATALOGUE_20261206_KEY, true)
            }.apply()
        }

        // Wave's old nested selector is no longer a setting. The resolver owns its mirror
        // selection, so clear the obsolete value and its migration marker.
        if (contains(PREF_VIDFAST_SERVERS_KEY) || contains(PREF_VIDFAST_SERVERS_RESET_KEY)) {
            edit().apply {
                remove(PREF_VIDFAST_SERVERS_KEY)
                remove(PREF_VIDFAST_SERVERS_RESET_KEY)
            }.apply()
        }

        // Historical one-shot Art migrations (kept for installs upgrading across multiple releases
        // before the December 2026 catalogue sync below).
        if (!getBoolean(PREF_NON_PLAYING_PRUNED_KEY, false)) {
            edit().apply {
                getStringSet(PREF_CINEJOY_SERVERS_KEY, null)?.let { stored ->
                    val pruned = stored - RentaroExtractor.CINEJOY_OFFLINE_SERVERS
                    putStringSet(
                        PREF_CINEJOY_SERVERS_KEY,
                        pruned.ifEmpty { RentaroExtractor.CINEJOY_SERVER_DEFAULT },
                    )
                }
                putBoolean(PREF_NON_PLAYING_PRUNED_KEY, true)
            }.apply()
        }

        // The Art backend's 6 December 2026 catalogue: drop dead and retired scrapers, uncheck
        // upstream-blocked Vixo once, and opt existing selections into newly working Nitro,
        // Mahalala, Icemango and AwsPly. Any later manual choices are left alone.
        if (!getBoolean(PREF_NEXUS_CATALOGUE_20261206_KEY, false)) {
            val stored = getStringSet(PREF_NEXUS_PROVIDERS_KEY, null)
            edit().apply {
                if (stored != null) {
                    val known = RentaroExtractor.nexusProviderValues().toSet()
                    val synced = (stored.intersect(known) - "vixolity") +
                        setOf("nitro", "mahalala", "icemango", "awsind")
                    putStringSet(
                        PREF_NEXUS_PROVIDERS_KEY,
                        synced.ifEmpty { RentaroExtractor.NEXUS_PROVIDER_DEFAULT },
                    )
                }
                putBoolean(PREF_NEXUS_CATALOGUE_20261206_KEY, true)
            }.apply()
        }

        // Remove retired Art scraper names once without resetting valid manual selections.
        // An intentionally empty selection stays empty; a selection made solely of retired
        // names falls back to the current defaults rather than leaving Art unusable.
        if (!getBoolean(PREF_NEXUS_CATALOGUE_20261219_KEY, false)) {
            val stored = getStringSet(PREF_NEXUS_PROVIDERS_KEY, null)
            edit().apply {
                if (!stored.isNullOrEmpty()) {
                    val known = RentaroExtractor.nexusProviderValues().toSet()
                    putStringSet(
                        PREF_NEXUS_PROVIDERS_KEY,
                        stored.intersect(known).ifEmpty { RentaroExtractor.NEXUS_PROVIDER_DEFAULT },
                    )
                }
                putBoolean(PREF_NEXUS_CATALOGUE_20261219_KEY, true)
            }.apply()
        }

        // Miro's December 2026 catalogue: English providers only are on by default. Reset once
        // so existing installs get that default; later manual choices are left alone.
        if (!getBoolean(PREF_MIRO_ENGLISH_DEFAULT_KEY, false)) {
            edit().apply {
                putStringSet(PREF_MIRO_PROVIDERS_KEY, RentaroExtractor.MIRO_PROVIDER_DEFAULT)
                putBoolean(PREF_MIRO_ENGLISH_DEFAULT_KEY, true)
            }.apply()
        }

        // 18 December 2026 refresh: prune Art scrapers that no longer return playable streams
        // (while ensuring fixed Mahalala is on) and prune dead Miro/Austin once.
        if (!getBoolean(PREF_PROVIDERS_REFRESH_20261218_KEY, false)) {
            val storedArt = getStringSet(PREF_NEXUS_PROVIDERS_KEY, null)
            val storedMiro = getStringSet(PREF_MIRO_PROVIDERS_KEY, null)
            edit().apply {
                if (storedArt != null) {
                    val synced = (storedArt.intersect(RentaroExtractor.NEXUS_PROVIDER_DEFAULT) + "mahalala")
                        .ifEmpty { RentaroExtractor.NEXUS_PROVIDER_DEFAULT }
                    putStringSet(PREF_NEXUS_PROVIDERS_KEY, synced)
                }
                if (storedMiro != null) {
                    val prunedMiro = (storedMiro - "austin")
                        .ifEmpty { RentaroExtractor.MIRO_PROVIDER_DEFAULT }
                    putStringSet(PREF_MIRO_PROVIDERS_KEY, prunedMiro)
                }
                putBoolean(PREF_PROVIDERS_REFRESH_20261218_KEY, true)
            }.apply()
        }

        // 19 December 2026: prune Art/Nitro once from existing installs now that it is off by
        // default; later manual re-enables are preserved because the marker is set once.
        if (!getBoolean(PREF_NITRO_PRUNE_20261219_KEY, false)) {
            val storedArt = getStringSet(PREF_NEXUS_PROVIDERS_KEY, null)
            edit().apply {
                if (storedArt != null && "nitro" in storedArt) {
                    val prunedArt = (storedArt - "nitro")
                        .ifEmpty { RentaroExtractor.NEXUS_PROVIDER_DEFAULT }
                    putStringSet(PREF_NEXUS_PROVIDERS_KEY, prunedArt)
                }
                putBoolean(PREF_NITRO_PRUNE_20261219_KEY, true)
            }.apply()
        }

        // Add just the two new Art defaults once. Keep other selections, including an
        // intentionally empty set, and honor any opt-outs made after the update.
        if (!getBoolean(PREF_ART_HUB_OPT_IN_KEY, false)) {
            val storedArt = getStringSet(PREF_NEXUS_PROVIDERS_KEY, null)
            edit().apply {
                if (!storedArt.isNullOrEmpty()) {
                    putStringSet(PREF_NEXUS_PROVIDERS_KEY, storedArt + RentaroExtractor.NEXUS_HUB_PROVIDERS)
                }
                putBoolean(PREF_ART_HUB_OPT_IN_KEY, true)
            }.apply()
        }

        // 26 December 2026: opt non-empty Art selections into hdplay (Loa) once; keep other
        // choices, null, intentionally empty sets, and later manual opt-outs untouched.
        if (!getBoolean(PREF_ART_HDPLAY_20261226_KEY, false)) {
            val storedArt = getStringSet(PREF_NEXUS_PROVIDERS_KEY, null)
            edit().apply {
                if (!storedArt.isNullOrEmpty()) {
                    putStringSet(PREF_NEXUS_PROVIDERS_KEY, storedArt + "hdplay")
                }
                putBoolean(PREF_ART_HDPLAY_20261226_KEY, true)
            }.apply()
        }

        // 19 December 2026: prune newly offline CineJoy servers (e.g. Polaris) once on upgraded
        // installs while leaving null, intentional empty sets, and later manual opt-ins untouched.
        if (!getBoolean(PREF_CINEJOY_OFFLINE_PRUNE_20261219_KEY, false)) {
            val storedCineJoy = getStringSet(PREF_CINEJOY_SERVERS_KEY, null)
            edit().apply {
                if (storedCineJoy != null && storedCineJoy.any { it in RentaroExtractor.CINEJOY_OFFLINE_SERVERS }) {
                    val pruned = (storedCineJoy - RentaroExtractor.CINEJOY_OFFLINE_SERVERS)
                        .ifEmpty { RentaroExtractor.CINEJOY_SERVER_DEFAULT }
                    putStringSet(PREF_CINEJOY_SERVERS_KEY, pruned)
                }
                putBoolean(PREF_CINEJOY_OFFLINE_PRUNE_20261219_KEY, true)
            }.apply()
        }

        // 26 December 2026: prune retired Jay/Lisbon and Sirius and opt non-empty selections into
        // Solara once; null, intentional empty sets, and later manual changes stay untouched.
        if (!getBoolean(PREF_CINEJOY_SOLARA_20261226_KEY, false)) {
            val storedCineJoy = getStringSet(PREF_CINEJOY_SERVERS_KEY, null)
            edit().apply {
                if (!storedCineJoy.isNullOrEmpty()) {
                    val synced = ((storedCineJoy - setOf("Lisbon", "Sirius")) + "Solara")
                        .intersect(RentaroExtractor.CINEJOY_SERVERS.toSet())
                        .ifEmpty { RentaroExtractor.CINEJOY_SERVER_DEFAULT }
                    putStringSet(PREF_CINEJOY_SERVERS_KEY, synced)
                }
                putBoolean(PREF_CINEJOY_SOLARA_20261226_KEY, true)
            }.apply()
        }

        // 19 December 2026: prune Miro/Dallas once from existing installs now that it is off by
        // default; later manual re-enables are preserved because the marker is set once.
        if (!getBoolean(PREF_MIRO_DALLAS_PRUNE_20261219_KEY, false)) {
            val storedMiro = getStringSet(PREF_MIRO_PROVIDERS_KEY, null)
            edit().apply {
                if (storedMiro != null && "dallas" in storedMiro) {
                    val prunedMiro = (storedMiro - "dallas")
                        .ifEmpty { RentaroExtractor.MIRO_PROVIDER_DEFAULT }
                    putStringSet(PREF_MIRO_PROVIDERS_KEY, prunedMiro)
                }
                putBoolean(PREF_MIRO_DALLAS_PRUNE_20261219_KEY, true)
            }.apply()
        }

        // 26 December 2026: prune Miro/Phoenix once from existing installs now that it is off by
        // default; later manual re-enables are preserved because the marker is set once.
        if (!getBoolean(PREF_MIRO_PHOENIX_PRUNE_20261226_KEY, false)) {
            val storedMiro = getStringSet(PREF_MIRO_PROVIDERS_KEY, null)
            edit().apply {
                if (storedMiro != null && "phoenix" in storedMiro) {
                    val prunedMiro = (storedMiro - "phoenix")
                        .ifEmpty { RentaroExtractor.MIRO_PROVIDER_DEFAULT }
                    putStringSet(PREF_MIRO_PROVIDERS_KEY, prunedMiro)
                }
                putBoolean(PREF_MIRO_PHOENIX_PRUNE_20261226_KEY, true)
            }.apply()
        }

        return this
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_POPULAR_KEY,
            title = "'Popular' Tab Shows",
            entries = RentaroFilters.TAB_LISTS.map { it.label },
            entryValues = RentaroFilters.TAB_LISTS.map { it.key },
            default = PREF_POPULAR_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_LATEST_LIST_KEY,
            title = "'Latest' Tab Shows",
            entries = RentaroFilters.TAB_LISTS.map { it.label },
            entryValues = RentaroFilters.TAB_LISTS.map { it.key },
            default = PREF_LATEST_LIST_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            entries = listOf("2160p", "1080p", "720p", "480p", "360p"),
            entryValues = listOf("2160", "1080", "720", "480", "360"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_LATEST_KEY,
            title = "Prioritise in mixed lists",
            entries = listOf("Movies", "TV Shows"),
            entryValues = listOf("movie", "tv"),
            default = PREF_LATEST_DEFAULT,
            summary = "Which type comes first when both are shown. Current: %s",
        )

        screen.addEditTextPreference(
            key = PREF_SUB_LIMIT_KEY,
            title = "Subtitle Search Limit",
            summary = "Limit subtitle count. Current: ${preferences.subLimitPref}",
            getSummary = { "Limit subtitle count. Current: $it" },
            default = PREF_SUB_LIMIT_DEFAULT,
            inputType = InputType.TYPE_CLASS_NUMBER,
            onChange = { _, newValue ->
                val n = newValue.toIntOrNull()
                (n != null && n >= 0)
            },
        )

        // Display "Name (Language)" but persist bare display names so
        // the catalog code can match them as keys.
        screen.addSetPreference(
            key = PREF_SERVERS_KEY,
            title = "Enabled Servers",
            entries = RentaroExtractor.SERVER_DISPLAY_NAMES.map { name ->
                val suffix = RentaroExtractor.serverStatusNote(name)?.let { " - $it" }.orEmpty()
                "$name (${RentaroExtractor.audioLabelFor(name)})$suffix"
            },
            entryValues = RentaroExtractor.SERVER_DISPLAY_NAMES,
            default = PREF_SERVERS_DEFAULT,
            summary = "Select servers to enable. Unavailable and experimental servers are off by default; browser verification may still be required.",
        )

        // Art fans out to its backend's own scrapers, each a separate upstream
        // request, so they are selectable rather than all-or-nothing.
        screen.addSetPreference(
            key = PREF_NEXUS_PROVIDERS_KEY,
            title = "Art Providers",
            entries = RentaroExtractor.nexusProviderEntries(),
            entryValues = RentaroExtractor.nexusProviderValues(),
            default = RentaroExtractor.NEXUS_PROVIDER_DEFAULT,
            summary = "Which providers Art queries. Each is a separate request, " +
                "so enabling every one slows the video list. Only applies when " +
                "Art is enabled above.",
        )

        // Jay fans out to its backend's own upstream servers, each a separate
        // three-call chain, so they are selectable rather than all-or-nothing.
        screen.addSetPreference(
            key = PREF_CINEJOY_SERVERS_KEY,
            title = "Jay Servers",
            entries = RentaroExtractor.cineJoyServerEntries(),
            entryValues = RentaroExtractor.CINEJOY_SERVERS,
            default = RentaroExtractor.CINEJOY_SERVER_DEFAULT,
            summary = "Which upstream servers Jay queries. Each is a separate " +
                "request, so enabling every one slows the video list. Only " +
                "applies when Jay is enabled above.",
        )

        // Sun fans out to Screenscape's own servers, one request each, so they are selectable
        // like Art's providers rather than all-or-nothing.
        screen.addSetPreference(
            key = PREF_SCREENSCAPE_SERVERS_KEY,
            title = "Sun Providers",
            entries = RentaroExtractor.screenscapeServerEntries(),
            entryValues = RentaroExtractor.screenscapeServerValues(),
            default = RentaroExtractor.SCREENSCAPE_SERVER_DEFAULT,
            summary = "Which Screenscape servers Sun queries. Each is a separate request, so " +
                "enabling every one slows the video list. Only applies when Sun is enabled above.",
        )

        // Sun's servers lead with Hindi dubs, so the audio language is filtered rather than the
        // server. Hindi is off by default; dual "Hindi + English" releases count as English.
        screen.addSetPreference(
            key = PREF_SCREENSCAPE_LANGUAGES_KEY,
            title = "Sun Languages",
            entries = RentaroExtractor.SCREENSCAPE_LANGUAGES,
            entryValues = RentaroExtractor.SCREENSCAPE_LANGUAGES,
            default = RentaroExtractor.SCREENSCAPE_LANGUAGE_DEFAULT,
            summary = "Audio languages Sun lists. Hindi is off by default. Only applies when " +
                "Sun is enabled above.",
        )

        // Miro fans out to Movir's Vidy city servers, MovieBox, and Movilax, each a
        // separate request, so every provider is individually selectable.
        screen.addSetPreference(
            key = PREF_MIRO_PROVIDERS_KEY,
            title = "Miro Providers",
            entries = RentaroExtractor.miroProviderEntries(),
            entryValues = RentaroExtractor.miroProviderValues(),
            default = RentaroExtractor.MIRO_PROVIDER_DEFAULT,
            summary = "Which providers Miro queries. English providers, including the " +
                "in-app pages Bang, Prime, Lari and Cinemaos, are enabled by default; the " +
                "German, French, Hindi and Spanish ones can be turned on here. Only applies " +
                "when Miro is enabled above.",
        )
    }

    // ============================= Utilities ==============================
    private fun parseMediaPage(response: Response): AnimesPage {
        val pageDto = response.parseAs<PageDto<MediaItemDto>>()
        val hasNextPage = pageDto.page < pageDto.totalPages
        val animeList = pageDto.results.map(::mediaItemToSAnime)
        return AnimesPage(animeList, hasNextPage)
    }

    private fun mediaItemToSAnime(media: MediaItemDto): SAnime = SAnime.create().apply {
        title = media.realTitle
        val type = media.mediaType
            ?: if (media.title != null) "movie" else "tv"
        url = "/$type/${media.id}"
        thumbnail_url = media.posterPath
            ?.let { "https://image.tmdb.org/t/p/w500$it" }
    }

    private fun parseStatus(status: String?): Int = when (status) {
        "Released", "Ended" -> SAnime.COMPLETED
        "Returning Series", "In Production" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    private fun parseDate(dateStr: String?): Long = runCatching {
        synchronized(DATE_FORMATTER) {
            DATE_FORMATTER.parse(dateStr ?: "")?.time ?: 0L
        }
    }.getOrDefault(0L)

    /**
     * Suffix marking an entry whose date has not arrived yet.
     *
     * TMDB lists episodes as soon as they are announced, so a season in progress
     * carries entries that no backend can resolve. Flagging them keeps the list
     * honest without hiding them, since the announced date is usually the thing
     * worth knowing.
     *
     * The note goes in the name rather than the scanlator: episode ordering
     * parses the scanlator as "Season N", so anything appended there would sort
     * the episode to the end.
     *
     * Returns an empty string when the date has passed, and when it is missing —
     * an absent date means the schedule is unknown, not that the entry is
     * upcoming.
     */
    private fun scheduledNote(dateStr: String?, isMovie: Boolean): String {
        val raw = dateStr?.takeIf { it.isNotBlank() } ?: return ""
        val parsed = runCatching {
            synchronized(DATE_FORMATTER) { DATE_FORMATTER.parse(raw) }
        }.getOrNull() ?: return ""

        // Compared at day granularity against local midnight, so something
        // airing today reads as out rather than upcoming.
        val startOfToday = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.time
        if (!parsed.after(startOfToday)) return ""

        val verb = if (isMovie) "Releases" else "Airs"
        val shown = synchronized(DISPLAY_FORMATTER) { DISPLAY_FORMATTER.format(parsed) }
        return " · $verb $shown"
    }

    companion object {
        // Deep-link prefix shared with RentaroUrlActivity.
        const val PREFIX_ID = "id:"

        private val DEEP_LINK_PATH_REGEX = Regex("""(movie|tv)/\d+""")

        private val animeUrlRegex = Regex("""/(movie|tv)/(\d+)""")

        private val DATE_FORMATTER by lazy { SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH) }

        /** Human-readable form of an upcoming date, e.g. "20 Sep 2026". */
        private val DISPLAY_FORMATTER by lazy { SimpleDateFormat("d MMM yyyy", Locale.ENGLISH) }

        private const val ANIMATION_GENRE_ID = 16

        // Rating sort uses a higher floor: TMDB has many obscure titles
        // with a handful of perfect-score votes that would dominate.
        private const val MIN_VOTES_FOR_RATING_SORT = "200"
        private const val MIN_VOTES_FOR_RECENT_SORT = "50"

        // Where "Open in browser" sends the user. TMDB ids are native here.
        private const val TMDB_WEB_URL = "https://www.themoviedb.org"

        /**
         * TMDB v3 client key.
         *
         * API keys embedded in an Android client are public by design. This is the same
         * published key used by WatchBox's artwork client, verified against the official API
         * on 20 September 2026. The extractor reads it too, for Koto's season counts.
         */
        internal const val TMDB_V3_KEY = "d8cd4489c203c5e8c8efb70aa8e33565"

        // Hosts accepted when a URL is pasted into search. Kept in sync with
        // the intent filter in AndroidManifest.xml.
        private val DEEP_LINK_HOSTS = setOf(
            "www.themoviedb.org",
            "themoviedb.org",
        )

        // Retained only so the stale value can be purged from existing installs.
        private const val PREF_DOMAIN_KEY = "pref_domain"

        // Which TMDB list each browse tab shows.
        private const val PREF_POPULAR_KEY = "pref_popular_list"
        private const val PREF_POPULAR_DEFAULT = "trending_all_week"

        private const val PREF_LATEST_LIST_KEY = "pref_latest_list"
        private const val PREF_LATEST_LIST_DEFAULT = RentaroFilters.KEY_RECENT

        private const val PREF_LATEST_KEY = "pref_latest"
        private const val PREF_LATEST_DEFAULT = "movie"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private const val PREF_SUB_LIMIT_KEY = "pref_sub_limit"
        private const val PREF_SUB_LIMIT_DEFAULT = "25"

        private const val PREF_SERVERS_KEY = "pref_servers_v2"
        private val PREF_SERVERS_DEFAULT = RentaroExtractor.DEFAULT_SERVERS

        private const val PREF_NEXUS_PROVIDERS_KEY = "pref_nexus_providers"

        private const val PREF_CINEJOY_SERVERS_KEY = "pref_cinejoy_servers"

        /** Legacy Wave sub-setting; mirror selection now belongs to the resolver. */
        private const val PREF_VIDFAST_SERVERS_KEY = "pref_vidfast_servers"

        private const val PREF_SCREENSCAPE_LANGUAGES_KEY = "pref_screenscape_languages"

        private const val PREF_SCREENSCAPE_SERVERS_KEY = "pref_screenscape_servers"

        private const val PREF_MIRO_PROVIDERS_KEY = "pref_miro_providers"

        private const val PREF_MIRO_ENGLISH_DEFAULT_KEY = "pref_miro_english_default_20261218"

        /** One-shot pruning of non-playing Art scrapers and dead Miro/Austin (18 Dec 2026). */
        private const val PREF_PROVIDERS_REFRESH_20261218_KEY = "pref_providers_refresh_20261218"

        /** One-shot pruning of Art/Nitro after removing it from the default set (19 Dec 2026). */
        private const val PREF_NITRO_PRUNE_20261219_KEY = "pref_nitro_prune_20261219"

        private const val PREF_ART_HUB_OPT_IN_KEY = "pref_art_hub_opt_in"

        /** One-shot opt-in for Art/hdplay (Loa) on existing non-empty selections (26 Dec 2026). */
        private const val PREF_ART_HDPLAY_20261226_KEY = "pref_art_hdplay_20261226"

        /** One-shot pruning of newly offline CineJoy servers (e.g. Polaris) (19 Dec 2026). */
        private const val PREF_CINEJOY_OFFLINE_PRUNE_20261219_KEY = "pref_cinejoy_offline_prune_20261219"

        /** One-shot pruning of retired Jay/Lisbon & Sirius and opt-in for Solara (26 Dec 2026). */
        private const val PREF_CINEJOY_SOLARA_20261226_KEY = "pref_cinejoy_solara_20261226"

        /** One-shot pruning of Miro/Dallas after removing it from the default set (19 Dec 2026). */
        private const val PREF_MIRO_DALLAS_PRUNE_20261219_KEY = "pref_miro_dallas_prune_20261219"

        /** One-shot pruning of Miro/Phoenix after removing it from the default set (26 Dec 2026). */
        private const val PREF_MIRO_PHOENIX_PRUNE_20261226_KEY = "pref_miro_phoenix_prune_20261226"

        /**
         * One-shot marker for resetting the Art provider selection to the
         * playback-verified default. Set once so a later hand-picked selection
         * survives future updates.
         */
        private const val PREF_NEXUS_PROVIDERS_RESET_KEY = "pref_nexus_providers_reset_v4"

        /** One-shot migration to the current wing.st CineJoy provider list. */
        private const val PREF_CINEJOY_SERVERS_RESET_KEY = "pref_cinejoy_servers_wing_v1"

        /** Prune the retired wing.st servers and opt their users into the verified replacements. */
        private const val PREF_CINEJOY_CATALOGUE_20261127_KEY = "pref_cinejoy_catalogue_20261127"

        /** One-shot refresh of the stored Sun providers to the 6 December 2026 catalogue. */
        private const val PREF_SCREENSCAPE_CATALOGUE_20261206_KEY = "pref_screenscape_catalogue_20261206"

        /** One-shot removal of non-playing CineJoy servers from existing selections. */
        private const val PREF_NON_PLAYING_PRUNED_KEY = "pref_non_playing_pruned_20260926"

        /** One-shot sync of stored Art selections with the 6 December 2026 backend catalogue. */
        private const val PREF_NEXUS_CATALOGUE_20261206_KEY = "pref_nexus_catalogue_20261206"

        /** One-shot pruning of Art scraper names withdrawn from the December 19 inventory. */
        private const val PREF_NEXUS_CATALOGUE_20261219_KEY = "pref_nexus_catalogue_20261219_v30"

        /** Legacy Wave migration marker, cleared with the removed nested setting. */
        private const val PREF_VIDFAST_SERVERS_RESET_KEY = "pref_vidfast_servers_bravo_v1"

        /**
         * Servers added after the initial release, keyed by a one-shot marker.
         *
         * Healing the stored set only intersects it with the known catalogue,
         * which can remove names but never add them. Without this, a server
         * introduced later stays disabled on every existing install even though
         * it is in [PREF_SERVERS_DEFAULT]. Each key is set once so a user who
         * deliberately turns the server off is not overridden again.
         */
        private val NEW_SERVERS_OPT_IN = listOf(
            // v8 withdrew Orion while its playback was broken; the DASH fix
            // makes it work, so switch it back on once.
            "pref_optin_orion_dash" to setOf("Orion"),
            // The Nexus backend shipped as "Vega" in v10-v12 and was renamed to
            // "Art" in v13. Pruning drops the stale name and cannot add the new
            // one, and the original opt-in marker is already spent, so this
            // enables it once under the name the catalogue now uses.
            "pref_optin_art" to setOf("Art"),
            // CineJoy shipped as "Jay" in v22. Pruning cannot add a new name, so
            // without this it would stay switched off on every existing install
            // despite being in PREF_SERVERS_DEFAULT.
            "pref_optin_jay" to setOf("Jay"),
            // CineFlix shipped as "Dave" in v30, on the same one-shot basis.
            "pref_optin_dave" to setOf("Dave"),
            // VidFast shipped as "Wave" in v32, on the same one-shot basis.
            "pref_optin_wave" to setOf("Wave"),
            // Screenscape shipped as "Sun" in v49, on the same one-shot basis.
            "pref_optin_sun" to setOf("Sun"),
            // KissKH shipped as "Kiss" in v57, on the same one-shot basis.
            "pref_optin_kiss" to setOf("Kiss"),
            // Anikoto shipped as "Koto" in v59, on the same one-shot basis.
            "pref_optin_koto" to setOf("Koto"),
            // Videasy and VidSrc.to shipped as "Haru" in v61, on the same one-shot basis.
            "pref_optin_haru" to setOf("Haru"),
            // ZxcStream shipped as "Flux" in v62, on the same one-shot basis.
            "pref_optin_flux" to setOf("Flux"),
            // OneTouchTV shipped as "Sora" in v63, on the same one-shot basis.
            "pref_optin_sora" to setOf("Sora"),
            // HollyMovieHD shipped as "Aki" in v64, on the same one-shot basis.
            "pref_optin_aki" to setOf("Aki"),
            // Vidrock shipped as "Ishi" in v65, on the same one-shot basis.
            "pref_optin_ishi" to setOf("Ishi"),
            // Restore Dave and Sun once after v16.4 withdrew them. Later manual opt-outs
            // remain untouched because this marker is persisted with the enabled set.
            "pref_optin_dave_sun_default_20261127" to setOf("Dave", "Sun"),
            // The current VidStuck integration restores Flux; opt it back in once.
            "pref_optin_flux_vidstuck_20261128" to setOf("Flux"),
            // Native VidFast v3 handshake restores Wave and segment validation restores Aki.
            "pref_optin_wave_aki_20261128" to setOf("Wave", "Aki"),
            // The native v3 proof-of-work solver and the in-app Cloudflare gate restore Dave.
            "pref_optin_dave_pow_v3_solved_20261129" to setOf("Dave"),
            // Vumeto shipped as "Gaia" in 16.16, on the same one-shot basis.
            "pref_optin_gaia_20261206" to setOf("Gaia"),
            // Movir shipped as "Miro" in 16.19, on the same one-shot basis.
            "pref_optin_miro_20261218" to setOf("Miro"),
        )

        /** Remove known failures once; a later deliberate manual opt-in is preserved. */
        private val WITHDRAWN_SERVERS_OPT_OUT = listOf(
            "pref_unavailable_servers_20261127" to
                (RentaroExtractor.UNAVAILABLE_SERVERS + RentaroExtractor.EXPERIMENTAL_SERVERS),
        )
    }
}
