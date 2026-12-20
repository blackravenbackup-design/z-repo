package eu.kanade.tachiyomi.animeextension.en.movy

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Movy : AnimeHttpSource() {

    override val name = "Movy"

    override val baseUrl: String
        get() = DomainResolver.movyUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val tmdbBase = "https://db.wecollege.net/3"
    private val streamBase = "https://api.wecollege.net"
    private val imageBase = "https://image.tmdb.org/t/p"
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val fastClient by lazy {
        client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val videoPool by lazy { Executors.newFixedThreadPool(6) }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val cities = listOf(
        "miami" to "Miami",
        "boise" to "Boise",
        "vegas" to "Vegas",
        "reno" to "Reno",
        "seattle" to "Seattle",
        "dallas" to "Dallas",
    )

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Accept", "*/*")
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$tmdbBase/discover/tv?with_genres=16&sort_by=popularity.desc&page=$page", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        val data = runCatching { json.decodeFromString<TmdbPageDto>(body) }.getOrNull()
            ?: return AnimesPage(emptyList(), false)
        val fallbackKind = if (response.request.url.encodedPath.contains("/movie")) "movie" else "tv"
        val list = data.results.mapNotNull { it.toSAnime(fallbackKind) }
        return AnimesPage(list, data.page < data.totalPages)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$tmdbBase/trending/all/week?page=$page", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            return GET("$tmdbBase/search/multi?query=$encoded&page=$page", headers)
        }
        val catPath = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.selectedValue()
            ?: "discover/tv?with_genres=16&sort_by=popularity.desc"
        val sep = if (catPath.contains("?")) "&" else "?"
        return GET("$tmdbBase/$catPath${sep}page=$page", headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    private fun TmdbItemDto.toSAnime(fallbackKind: String): SAnime? {
        val itemId = id ?: return null
        val displayTitle = (title ?: name)?.takeIf { it.isNotBlank() } ?: return null
        val kind = when (mediaType) {
            "movie" -> "movie"
            "tv" -> "tv"
            "person" -> return null
            else -> fallbackKind
        }
        return SAnime.create().apply {
            this.title = displayTitle
            this.url = "/$kind/$itemId"
            this.thumbnail_url = posterPath?.takeIf { it.isNotBlank() }?.let { "$imageBase/w342$it" }
        }
    }

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl${anime.url}"

    override fun animeDetailsRequest(anime: SAnime): Request = GET("$tmdbBase${anime.url}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val detail = json.decodeFromString<TmdbDetailDto>(response.body?.string().orEmpty())
        return SAnime.create().apply {
            title = (detail.title ?: detail.name).orEmpty()
            thumbnail_url = detail.posterPath?.takeIf { it.isNotBlank() }?.let { "$imageBase/w500$it" }
            description = detail.overview
            genre = detail.genres.mapNotNull { it.name.takeIf(String::isNotBlank) }.joinToString(", ")
            status = when (detail.status?.lowercase()) {
                "returning series", "in production" -> SAnime.ONGOING
                "ended", "released", "canceled" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = GET("$tmdbBase${anime.url}?append_to_response=external_ids", headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val isMovie = response.request.url.encodedPath.contains("/movie/")
        val detail = runCatching { json.decodeFromString<TmdbDetailDto>(response.body?.string().orEmpty()) }.getOrNull()
            ?: return emptyList()
        val tmdbId = detail.id ?: return emptyList()
        val imdbId = detail.externalIds?.imdbId.orEmpty()
        val displayTitle = (detail.title ?: detail.name).orEmpty()
        val year = (detail.releaseDate ?: detail.firstAirDate)?.take(4).orEmpty()

        if (isMovie) {
            return listOf(
                SEpisode.create().apply {
                    name = displayTitle.ifBlank { "Movie" }
                    episode_number = 1f
                    url = "movie|$tmdbId|$imdbId|$displayTitle|$year|1|1"
                },
            )
        }

        val seasons = detail.seasons.filter { (it.seasonNumber ?: 0) > 0 }
        val seasonFutures = seasons.map { s ->
            val sNum = s.seasonNumber ?: 1
            CompletableFuture.supplyAsync({
                runCatching {
                    fastClient.newCall(GET("$tmdbBase/tv/$tmdbId/season/$sNum", headers)).execute().use { res ->
                        if (res.isSuccessful) {
                            sNum to json.decodeFromString<TmdbSeasonDto>(res.body?.string().orEmpty()).episodes
                        } else {
                            sNum to emptyList()
                        }
                    }
                }.getOrDefault(sNum to emptyList())
            }, videoPool)
        }

        val allEpisodes = mutableListOf<SEpisode>()
        for (f in seasonFutures) {
            val (sNum, eps) = runCatching { f.get(12, TimeUnit.SECONDS) }.getOrNull() ?: continue
            for (ep in eps) {
                val epNum = ep.episodeNumber ?: continue
                val epName = ep.name?.takeIf { it.isNotBlank() }
                allEpisodes.add(
                    SEpisode.create().apply {
                        name = if (epName != null) "S${sNum}E$epNum: $epName" else "S${sNum}E$epNum"
                        episode_number = epNum.toFloat()
                        url = "tv|$tmdbId|$imdbId|$displayTitle|$year|$sNum|$epNum"
                    },
                )
            }
        }
        return allEpisodes.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val parts = episode.url.split("|")
        if (parts.size < 7) return emptyList()
        val mediaType = parts[0]
        val tmdbId = parts[1]
        val imdbId = parts[2]
        val title = parts[3]
        val year = parts[4]
        val season = parts[5].toIntOrNull() ?: 1
        val epNum = parts[6].toIntOrNull() ?: 1

        val seed = fetchSeed(tmdbId) ?: return emptyList()
        val futures = cities.map { (slug, label) ->
            CompletableFuture.supplyAsync({
                fetchCityVideos(slug, label, mediaType, tmdbId, imdbId, title, year, season, epNum, seed)
            }, videoPool)
        }

        val videos = mutableListOf<Video>()
        for (f in futures) {
            runCatching { videos.addAll(f.get(15, TimeUnit.SECONDS)) }
        }
        return videos
    }

    override fun videoListRequest(episode: SEpisode): Request = GET(baseUrl, headers)

    override fun videoListParse(response: Response): List<Video> = emptyList()

    private fun fetchSeed(mediaId: String): String? {
        return runCatching {
            fastClient.newCall(GET("$streamBase/seed?mediaId=$mediaId", headers)).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val obj = json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject
                obj["seed"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private fun titleOnWire(title: String): String {
        val once = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        return once.replace("%", "%25")
    }

    private fun fetchCityVideos(
        slug: String,
        cityLabel: String,
        mediaType: String,
        tmdbId: String,
        imdbId: String,
        title: String,
        year: String,
        season: Int,
        epNum: Int,
        seed: String,
    ): List<Video> {
        val qs = buildString {
            append("title=").append(titleOnWire(title))
            append("&mediaType=").append(mediaType)
            append("&year=").append(year)
            append("&episodeId=").append(epNum)
            append("&seasonId=").append(season)
            append("&tmdbId=").append(tmdbId)
            if (imdbId.isNotBlank()) append("&imdbId=").append(imdbId)
            append("&enc=2&seed=").append(URLEncoder.encode(seed, "UTF-8"))
        }
        val url = "$streamBase/$slug/sources?$qs"
        val body = runCatching {
            fastClient.newCall(GET(url, headers)).execute().use { res ->
                if (res.isSuccessful) res.body?.string().orEmpty() else ""
            }
        }.getOrDefault("")
        if (body.isBlank()) return emptyList()

        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val payload = root["payload"]?.jsonPrimitive?.contentOrNull
        val decryptedJson = if (payload != null) {
            MovyCrypto.decrypt(payload, seed, tmdbId) ?: return emptyList()
        } else {
            body
        }

        val srcObj = runCatching { json.parseToJsonElement(decryptedJson).jsonObject }.getOrNull() ?: return emptyList()
        val tracks = parseSubtitles(srcObj)
        val streams = runCatching { srcObj["sources"]?.jsonArray }.getOrNull() ?: return emptyList()

        val playHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", "$baseUrl/")
            .add("Origin", baseUrl)
            .build()

        val out = mutableListOf<Video>()
        for (el in streams) {
            val sObj = el as? JsonObject ?: continue
            val sUrl = sObj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") } ?: continue
            val qStr = sObj["quality"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val label = if (qStr.isNotBlank()) "Movy ($cityLabel) - $qStr" else "Movy ($cityLabel)"
            out.add(Video(sUrl, label, sUrl, headers = playHeaders, subtitleTracks = tracks))
        }
        return out
    }

    private fun parseSubtitles(root: JsonObject): List<Track> {
        val tracks = runCatching { root["tracks"]?.jsonArray ?: root["subtitles"]?.jsonArray }.getOrNull()
            ?: return emptyList()
        return tracks.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val subUrl = (obj["url"] ?: obj["file"])?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val label = (obj["label"] ?: obj["lang"])?.jsonPrimitive?.contentOrNull ?: "English"
            Track(subUrl, label)
        }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
    )

    private class CategoryFilter : AnimeFilter.Select<String>(
        "Category",
        arrayOf(
            "Anime Series",
            "Anime Movies",
            "Trending Movies",
            "Trending TV Shows",
            "Popular Movies",
            "Popular TV Shows",
            "Top Rated Movies",
            "Top Rated TV Shows",
            "Action Movies",
            "Comedy Movies",
            "Horror Movies",
            "Sci-Fi Movies",
        ),
    ) {
        private val paths = arrayOf(
            "discover/tv?with_genres=16&sort_by=popularity.desc",
            "discover/movie?with_genres=16&sort_by=popularity.desc",
            "trending/movie/week",
            "trending/tv/week",
            "movie/popular",
            "tv/popular",
            "movie/top_rated",
            "tv/top_rated",
            "discover/movie?with_genres=28&sort_by=popularity.desc&vote_count.gte=300",
            "discover/movie?with_genres=35&sort_by=popularity.desc&vote_count.gte=300",
            "discover/movie?with_genres=27&sort_by=popularity.desc&vote_count.gte=300",
            "discover/movie?with_genres=878&sort_by=popularity.desc&vote_count.gte=300",
        )
        fun selectedValue(): String = paths[state]
    }

    @Serializable
    data class TmdbPageDto(
        val page: Int = 1,
        @SerialName("total_pages") val totalPages: Int = 1,
        val results: List<TmdbItemDto> = emptyList(),
    )

    @Serializable
    data class TmdbItemDto(
        val id: Int? = null,
        val title: String? = null,
        val name: String? = null,
        @SerialName("media_type") val mediaType: String? = null,
        @SerialName("poster_path") val posterPath: String? = null,
    )

    @Serializable
    data class TmdbDetailDto(
        val id: Int? = null,
        val title: String? = null,
        val name: String? = null,
        val overview: String? = null,
        val status: String? = null,
        @SerialName("poster_path") val posterPath: String? = null,
        @SerialName("release_date") val releaseDate: String? = null,
        @SerialName("first_air_date") val firstAirDate: String? = null,
        val genres: List<TmdbGenreDto> = emptyList(),
        val seasons: List<TmdbSeasonRefDto> = emptyList(),
        @SerialName("external_ids") val externalIds: TmdbExternalIdsDto? = null,
    )

    @Serializable
    data class TmdbGenreDto(val name: String = "")

    @Serializable
    data class TmdbSeasonRefDto(@SerialName("season_number") val seasonNumber: Int? = null)

    @Serializable
    data class TmdbExternalIdsDto(@SerialName("imdb_id") val imdbId: String? = null)

    @Serializable
    data class TmdbSeasonDto(val episodes: List<TmdbEpisodeDto> = emptyList())

    @Serializable
    data class TmdbEpisodeDto(
        @SerialName("episode_number") val episodeNumber: Int? = null,
        val name: String? = null,
    )
}
