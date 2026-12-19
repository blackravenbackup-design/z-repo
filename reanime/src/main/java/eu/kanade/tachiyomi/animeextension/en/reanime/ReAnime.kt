package eu.kanade.tachiyomi.animeextension.en.reanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ReAnime : AnimeHttpSource() {

    override val name = "ReAnime"

    override val baseUrl: String
        get() = DomainResolver.reanimeUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val fastClient by lazy {
        client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val videoPool by lazy { Executors.newFixedThreadPool(4) }

    private val dateFormat by lazy {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Accept", "application/json")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        val offset = (page - 1) * 30
        return GET("$baseUrl/api/v1/search?limit=30&offset=$offset&sort=popularity_desc", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        val env = runCatching { json.decodeFromString<ReSearchEnvelope>(body) }.getOrNull()
        val items = env?.results.orEmpty().mapNotNull { it.toSAnime() }
        return AnimesPage(items, items.size >= 30)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/api/v1/home/latest-aired?limit=30", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        val env = runCatching { json.decodeFromString<ReHomeEnvelope>(body) }.getOrNull()
        val items = env?.data.orEmpty().mapNotNull { it.toSAnime() }
        return AnimesPage(items, false)
    }

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val offset = (page - 1) * 30
        val trimmed = query.trim()
        val builder = "$baseUrl/api/v1/search".toHttpUrl().newBuilder()
            .addQueryParameter("limit", "30")
            .addQueryParameter("offset", offset.toString())

        if (trimmed.isNotEmpty()) {
            builder.addQueryParameter("q", trimmed)
        } else {
            val sort = filters.filterIsInstance<ReSortFilter>().firstOrNull()?.selectedValue() ?: "popularity_desc"
            builder.addQueryParameter("sort", sort)
        }
        return GET(builder.build(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String {
        val slug = anime.url.removePrefix("/anime/").removePrefix("/")
        return "$baseUrl/anime/$slug"
    }

    override fun animeDetailsRequest(anime: SAnime): Request {
        val slug = anime.url.removePrefix("/anime/").removePrefix("/")
        return GET("$baseUrl/api/v1/anime/$slug", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val detail = json.decodeFromString<ReAnimeDetail>(response.body?.string().orEmpty())
        return SAnime.create().apply {
            title = detail.title?.display().orEmpty()
            thumbnail_url = detail.coverImage?.best()
            description = detail.description?.replace(Regex("<[^>]+>"), "")?.trim()
            genre = detail.genres?.joinToString(", ")
            status = when (detail.status?.uppercase()) {
                "RELEASING" -> SAnime.ONGOING
                "FINISHED" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        val slug = anime.url.removePrefix("/anime/").removePrefix("/")
        return GET("$baseUrl/api/v1/anime/$slug/episodes?limit=2000", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val slug = response.request.url.pathSegments.getOrNull(3).orEmpty()
        val detailJson = runCatching {
            fastClient.newCall(GET("$baseUrl/api/v1/anime/$slug", headers)).execute().use { res ->
                if (res.isSuccessful) json.decodeFromString<ReAnimeDetail>(res.body?.string().orEmpty()) else null
            }
        }.getOrNull()

        val env = json.decodeFromString<ReEpisodesEnvelope>(response.body?.string().orEmpty())
        val anilistId = detailJson?.anilistId ?: 0
        val tmdbId = detailJson?.themoviedbId ?: 0
        val season = detailJson?.externalSeasons?.tmdb ?: 1

        return env.data.mapNotNull { ep ->
            val num = ep.episodeNumber ?: return@mapNotNull null
            val langs = buildList {
                if (ep.subbed == true) add("Sub")
                if (ep.dubbed == true) add("Dub")
            }
            val cleanTitle = ep.title?.takeIf { it.isNotBlank() && !it.startsWith("Episode ") }
            SEpisode.create().apply {
                name = if (cleanTitle != null) "Episode $num: $cleanTitle" else "Episode $num"
                episode_number = num.toFloat()
                url = "$slug|$num|$anilistId|$tmdbId|$season"
                date_upload = parseDate(ep.aired)
                scanlator = langs.joinToString(" / ")
            }
        }.reversed()
    }

    // ============================ Video Links =============================

    override fun videoListRequest(episode: SEpisode): Request {
        val parts = episode.url.split("|")
        val ep = parts.getOrNull(1)?.toIntOrNull() ?: 1
        val anilistId = parts.getOrNull(2)?.toIntOrNull() ?: 0
        val tmdbId = parts.getOrNull(3)?.toIntOrNull() ?: 0
        val season = parts.getOrNull(4)?.toIntOrNull() ?: 1

        val path = if (anilistId > 0) {
            "/api/flix/$anilistId/$ep"
        } else {
            "/api/flix/0/$ep?tmdb=$tmdbId&season=$season"
        }
        val flixHeaders = headersBuilder().set("Referer", "$baseUrl/watch/").build()
        return GET("$baseUrl$path", flixHeaders)
    }

    override fun videoListParse(response: Response): List<Video> {
        val body = response.body?.string().orEmpty()
        val res = runCatching { json.decodeFromString<ReFlixResponse>(body) }.getOrNull() ?: return emptyList()
        if (res.success != true) return emptyList()

        val embedIdPattern = Regex("""/e/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
        val variantPattern = Regex("""[?&]v=(\d+)""")

        val embeds = res.servers.orEmpty().mapNotNull { server ->
            val link = server.dataLink?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val id = embedIdPattern.find(link)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
            val variant = variantPattern.find(link)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            id to variant
        }.distinct()

        val flixBase = "https://flixcloud.cc"
        val flixHeaders = Headers.Builder()
            .add("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
            .add("Referer", "$flixBase/")
            .build()

        val futures = embeds.map { (embedId, variant) ->
            CompletableFuture.supplyAsync({
                resolveFlix(embedId, variant, flixBase, flixHeaders)
            }, videoPool)
        }

        val videos = mutableListOf<Video>()
        for (f in futures) {
            runCatching { f.get(15, TimeUnit.SECONDS)?.let { videos.add(it) } }
        }
        return videos
    }

    private fun resolveFlix(
        embedId: String,
        variant: Int,
        flixBase: String,
        flixHeaders: Headers,
    ): Video? {
        val pageJson = runCatching {
            fastClient.newCall(GET("$flixBase/d/$embedId/__data.json?v=$variant", flixHeaders)).execute().use { res ->
                if (res.isSuccessful) res.body?.string().orEmpty() else null
            }
        }.getOrNull() ?: return null

        val root = runCatching { json.parseToJsonElement(pageJson).jsonObject }.getOrNull() ?: return null
        val nodes = root["nodes"]?.jsonArray ?: return null
        val data = nodes.getOrNull(1)?.jsonObject?.get("data")?.jsonArray ?: return null
        val slots = data.getOrNull(0)?.jsonObject ?: return null

        fun slot(obj: JsonObject, key: String): JsonElement? {
            val idx = obj[key]?.jsonPrimitive?.intOrNull ?: return null
            return data.getOrNull(idx)
        }

        val videoSlots = slot(slots, "video")?.jsonObject ?: return null
        val downloadSlots = slot(slots, "download")?.jsonObject ?: return null
        val fileId = slot(videoSlots, "fileId")?.jsonPrimitive?.contentOrNull ?: return null
        val base = slot(downloadSlots, "base")?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") } ?: flixBase
        val token = slot(downloadSlots, "token")?.jsonPrimitive?.contentOrNull ?: return null
        val disabled = slot(downloadSlots, "disabled")?.jsonPrimitive?.booleanOrNull == true
        if (disabled) return null

        val resolution = slot(videoSlots, "resolution")?.jsonPrimitive?.contentOrNull.orEmpty()
        val size = slot(videoSlots, "sizeHuman")?.jsonPrimitive?.contentOrNull
        val typeLabel = if (variant == 3) "Hardsub" else "Sub & Dub"
        val resPart = Regex("""(\d{3,4}p)""").find(resolution)?.groupValues?.getOrNull(1) ?: "HD"
        val sizePart = size?.let { " ($it)" } ?: ""

        val streamUrl = "$base/download/$fileId?token=$token"
        return Video(
            url = streamUrl,
            quality = "ReAnime - $typeLabel $resPart$sizePart",
            videoUrl = streamUrl,
            headers = flixHeaders,
        )
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        ReSortFilter(),
    )

    private class ReSortFilter : AnimeFilter.Select<String>(
        "Sort",
        arrayOf("Popular", "Trending", "Top Rated", "Newest"),
    ) {
        private val sortValues = arrayOf("popularity_desc", "trending_desc", "score_desc", "newest")
        fun selectedValue(): String = sortValues[state]
    }

    // ============================== Helpers ===============================

    private fun ReSearchItem.toSAnime(): SAnime? {
        val slug = animeId ?: return null
        val displayTitle = title?.display() ?: return null
        return SAnime.create().apply {
            title = displayTitle
            thumbnail_url = coverImage?.best()
            url = "/anime/$slug"
        }
    }

    private fun parseDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching {
            dateFormat.parse(raw.substringBefore("T").take(10))?.time ?: 0L
        }.getOrDefault(0L)
    }

    @Serializable
    data class ReSearchEnvelope(val results: List<ReSearchItem> = emptyList())

    @Serializable
    data class ReHomeEnvelope(val data: List<ReSearchItem> = emptyList())

    @Serializable
    data class ReSearchItem(
        @SerialName("anime_id") val animeId: String? = null,
        val title: ReTitle? = null,
        @SerialName("cover_image") val coverImage: ReCover? = null,
    )

    @Serializable
    data class ReTitle(
        val english: String? = null,
        val romaji: String? = null,
        val native: String? = null,
    ) {
        fun display(): String? = english?.takeIf { it.isNotBlank() }
            ?: romaji?.takeIf { it.isNotBlank() }
            ?: native?.takeIf { it.isNotBlank() }
    }

    @Serializable
    data class ReCover(
        @SerialName("extra_large") val extraLarge: String? = null,
        val large: String? = null,
        val medium: String? = null,
    ) {
        fun best(): String? = extraLarge ?: large ?: medium
    }

    @Serializable
    data class ReAnimeDetail(
        @SerialName("anilist_id") val anilistId: Int? = null,
        @SerialName("themoviedb_id") val themoviedbId: Int? = null,
        val title: ReTitle? = null,
        @SerialName("cover_image") val coverImage: ReCover? = null,
        val description: String? = null,
        val status: String? = null,
        val genres: List<String>? = null,
        @SerialName("external_seasons") val externalSeasons: ReExternalSeasons? = null,
    )

    @Serializable
    data class ReExternalSeasons(val tmdb: Int? = null)

    @Serializable
    data class ReEpisodesEnvelope(val data: List<ReEpisodeEntry> = emptyList())

    @Serializable
    data class ReEpisodeEntry(
        @SerialName("episode_number") val episodeNumber: Int? = null,
        val title: String? = null,
        val aired: String? = null,
        val subbed: Boolean? = null,
        val dubbed: Boolean? = null,
    )

    @Serializable
    data class ReFlixResponse(
        val success: Boolean? = null,
        val servers: List<ReFlixServer>? = null,
    )

    @Serializable
    data class ReFlixServer(val dataLink: String? = null)
}
