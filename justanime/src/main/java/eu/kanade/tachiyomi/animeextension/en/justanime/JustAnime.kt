package eu.kanade.tachiyomi.animeextension.en.justanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class JustAnime : AnimeHttpSource() {

    override val name = "JustAnime"

    override val baseUrl: String
        get() = DomainResolver.justanimeUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val apiBase: String
        get() {
            val host = baseUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
            return "https://core.$host/api"
        }

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val fastClient by lazy {
        client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val videoPool by lazy { Executors.newFixedThreadPool(6) }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Origin", baseUrl)
        .set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$apiBase/search?sort=POPULARITY_DESC&page=$page", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        val results = root["results"]?.jsonArray.orEmpty()
        val items = results.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val titleObj = obj["title"]?.jsonObject
            val title = titleObj?.get("english")?.jsonPrimitive?.contentOrNull
                ?: titleObj?.get("romaji")?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            val cover = obj["cover"]?.jsonPrimitive?.contentOrNull
                ?: obj["coverImage"]?.jsonPrimitive?.contentOrNull
            SAnime.create().apply {
                url = id
                this.title = title
                thumbnail_url = cover
            }
        }
        val hasNext = root["pageInfo"]?.jsonObject?.get("hasNextPage")?.jsonPrimitive?.booleanOrNull ?: false
        return AnimesPage(items, hasNext)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$apiBase/search?sort=updated&page=$page", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val builder = "$apiBase/search".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())

        if (query.isNotBlank()) {
            builder.addQueryParameter("query", query.trim())
        }

        val selectedGenres = mutableListOf<String>()
        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> builder.addQueryParameter("sort", filter.toUriPart())
                is TypeFilter -> filter.toUriPart().takeIf { it.isNotBlank() }?.let {
                    builder.addQueryParameter("type", it)
                }
                is StatusFilter -> filter.toUriPart().takeIf { it.isNotBlank() }?.let {
                    builder.addQueryParameter("status", it)
                }
                is YearFilter -> filter.state.trim().takeIf { it.matches(Regex("""\d{4}""")) }?.let {
                    builder.addQueryParameter("year", it)
                }
                is GenreListFilter -> filter.state.forEach { g ->
                    if (g.state) selectedGenres.add(g.name)
                }
                else -> {}
            }
        }

        if (selectedGenres.isNotEmpty()) {
            builder.addQueryParameter("genres", selectedGenres.joinToString(","))
        }

        return GET(builder.build(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    // ============================== Details ===============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val animeId = Regex("""(\d+)""").find(anime.url)?.groupValues?.getOrNull(1) ?: anime.url.trim('/')
        return GET("$apiBase/anime/$animeId", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        val data = root["data"]?.jsonObject ?: root
        val titleObj = data["title"]?.jsonObject
        val title = (titleObj?.get("english") as? JsonPrimitive)?.contentOrNull
            ?: (titleObj?.get("romaji") as? JsonPrimitive)?.contentOrNull
            ?: "Unknown"

        val rawDesc = (data["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val cleanDesc = if (rawDesc.isNotBlank()) Jsoup.parse(rawDesc).text() else ""
        val genresList = runCatching {
            data["genres"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        }.getOrDefault(emptyList())

        val coverEl = data["coverImage"]
        val coverUrl = when (coverEl) {
            is JsonPrimitive -> coverEl.contentOrNull
            is JsonObject -> (coverEl["extraLarge"] as? JsonPrimitive)?.contentOrNull
                ?: (coverEl["large"] as? JsonPrimitive)?.contentOrNull
                ?: (coverEl["medium"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }

        val statusStr = (data["status"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val parsedStatus = when (statusStr.uppercase()) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        val id = (data["id"] as? JsonPrimitive)?.contentOrNull
            ?: Regex("""/anime/(\d+)""").find(response.request.url.toString())?.groupValues?.getOrNull(1)
            ?: ""

        return SAnime.create().apply {
            url = id
            this.title = title
            thumbnail_url = coverUrl
            description = cleanDesc
            genre = genresList.joinToString(", ")
            status = parsedStatus
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val animeId = Regex("""(\d+)""").find(anime.url)?.groupValues?.getOrNull(1) ?: anime.url.trim('/')
        return GET("$apiBase/anime/$animeId/episodes?page=1", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val reqUrl = response.request.url.toString()
        val animeId = Regex("""/anime/(\d+)/episodes""").find(reqUrl)?.groupValues?.getOrNull(1) ?: ""
        val firstObj = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject

        val episodes = mutableListOf<SEpisode>()
        parseEpisodePage(firstObj, animeId, episodes)

        var hasNext = firstObj["hasNextPage"]?.jsonPrimitive?.booleanOrNull ?: false
        val totalPages = firstObj["totalPages"]?.jsonPrimitive?.intOrNull ?: 1
        var page = 2
        while (hasNext && page <= totalPages && page <= 30) {
            val nextObj = runCatching {
                fastClient.newCall(GET("$apiBase/anime/$animeId/episodes?page=$page", headers)).execute().use { res ->
                    if (res.isSuccessful) json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject else null
                }
            }.getOrNull() ?: break
            parseEpisodePage(nextObj, animeId, episodes)
            hasNext = nextObj["hasNextPage"]?.jsonPrimitive?.booleanOrNull ?: false
            page++
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    private fun parseEpisodePage(obj: JsonObject, animeId: String, out: MutableList<SEpisode>) {
        val arr = obj["episodes"]?.jsonArray ?: return
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        for (el in arr) {
            val ep = el.jsonObject
            val num = ep["number"]?.jsonPrimitive?.floatOrNull ?: continue
            val epInt = if (num % 1f == 0f) num.toInt().toString() else num.toString()
            val title = ep["title"]?.jsonPrimitive?.contentOrNull?.trim()
            val airDate = ep["airDate"]?.jsonPrimitive?.contentOrNull

            out.add(
                SEpisode.create().apply {
                    url = "$animeId/$epInt"
                    episode_number = num
                    name = if (title.isNullOrBlank()) "Episode $epInt" else "Episode $epInt: $title"
                    date_upload = runCatching { if (!airDate.isNullOrBlank()) df.parse(airDate)?.time ?: 0L else 0L }
                        .getOrDefault(0L)
                },
            )
        }
    }

    // =============================== Videos ===============================

    override fun videoListRequest(episode: SEpisode): Request {
        DomainResolver.ensureLoaded()
        val parts = episode.url.split("/")
        val animeId = parts.getOrNull(0).orEmpty()
        val epNum = parts.getOrNull(1).orEmpty()
        return GET("$apiBase/watch/$animeId/episode/$epNum/servers", headers)
    }

    override fun videoListParse(response: Response): List<Video> {
        val reqUrl = response.request.url.toString()
        val baseWatchUrl = reqUrl.substringBefore("/servers")
        val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        val serversObj = root["servers"]?.jsonObject ?: return emptyList()

        val serverNames = serversObj.keys.toList()
        val futures = serverNames.map { serverName ->
            CompletableFuture.supplyAsync({
                resolveServerVideos("$baseWatchUrl/$serverName", serverName)
            }, videoPool)
        }

        val videos = mutableListOf<Video>()
        for (f in futures) {
            runCatching { videos.addAll(f.get(15, TimeUnit.SECONDS)) }
        }

        return videos.sortedByDescending { videoQualityScore(it.quality) }
    }

    private fun resolveServerVideos(url: String, serverName: String): List<Video> {
        val bodyStr = runCatching {
            fastClient.newCall(GET(url, headers)).execute().use { res ->
                if (res.isSuccessful) res.body?.string().orEmpty() else ""
            }
        }.getOrDefault("")
        if (bodyStr.isBlank()) return emptyList()

        val root = runCatching { json.parseToJsonElement(bodyStr).jsonObject }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Video>()

        for ((audioKey, audioLabel) in listOf("sub" to "Sub", "dub" to "Dub", "hindi" to "Hindi")) {
            val section = runCatching { root[audioKey]?.jsonObject }.getOrNull() ?: continue
            val tracks = parseSubtitles(section)
            val customHeaders = section["headers"]?.jsonObject ?: root["headers"]?.jsonObject
            val sources = runCatching { section["sources"]?.jsonArray }.getOrNull() ?: continue

            for (srcEl in sources) {
                val src = srcEl.jsonObject
                val streamUrl = src["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") } ?: continue
                val isM3u8 = src["isM3U8"]?.jsonPrimitive?.booleanOrNull ?: streamUrl.contains(".m3u8")
                val q = src["quality"]?.jsonPrimitive?.contentOrNull ?: "Auto"

                val playHeaders = buildPlayHeaders(streamUrl, customHeaders)
                val labelPrefix = "JustAnime - ${serverName.uppercase()} ($audioLabel)"

                if (isM3u8) {
                    out.addAll(resolveM3u8Variants(streamUrl, labelPrefix, playHeaders, tracks))
                } else {
                    out.add(Video(streamUrl, "$labelPrefix - $q", streamUrl, headers = playHeaders, subtitleTracks = tracks))
                }
            }
        }

        return out
    }

    private fun buildPlayHeaders(streamUrl: String, customHeaders: JsonObject?): Headers {
        val hb = Headers.Builder().add("User-Agent", userAgent)
        if (streamUrl.startsWith(apiBase)) {
            hb.add("Origin", baseUrl)
            hb.add("Referer", "$baseUrl/")
        } else if (customHeaders != null) {
            customHeaders.forEach { (k, v) ->
                val valStr = v.jsonPrimitive.contentOrNull
                if (!valStr.isNullOrBlank()) hb.set(k, valStr)
            }
        } else {
            hb.add("Referer", "$baseUrl/")
        }
        return hb.build()
    }

    private fun parseSubtitles(section: JsonObject): List<Track> {
        val subs = runCatching { section["subtitles"]?.jsonArray }.getOrNull() ?: return emptyList()
        return subs.mapNotNull { el ->
            val obj = el.jsonObject
            val kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
            if (kind == "thumbnails" || kind == "thumbnail") return@mapNotNull null
            val file = (obj["file"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val label = (obj["label"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "English"
            if (label.equals("thumbnails", ignoreCase = true) || file.contains("/thumbnails", ignoreCase = true)) {
                return@mapNotNull null
            }
            Track(file, label)
        }
    }

    private data class M3u8Variant(val height: Int, val bandwidth: Long, val url: String)

    private fun resolveM3u8Variants(
        masterUrl: String,
        serverLabel: String,
        videoHeaders: Headers,
        tracks: List<Track>,
    ): List<Video> {
        val playlistText = runCatching {
            fastClient.newCall(GET(masterUrl, videoHeaders)).execute().use { res ->
                if (res.isSuccessful) res.body?.string().orEmpty() else return emptyList()
            }
        }.getOrDefault("")
        if (playlistText.isBlank()) return emptyList()

        if (!playlistText.contains("#EXT-X-STREAM-INF")) {
            return listOf(Video(masterUrl, "$serverLabel - Auto", masterUrl, headers = videoHeaders, subtitleTracks = tracks))
        }

        if (playlistText.contains("#EXT-X-MEDIA:TYPE=AUDIO")) {
            val maxH = Regex("""RESOLUTION=\d+x(\d+)""").findAll(playlistText)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .maxOrNull()
            val qLabel = if (maxH != null && maxH > 0) "${maxH}p" else "Auto"
            return listOf(Video(masterUrl, "$serverLabel - $qLabel", masterUrl, headers = videoHeaders, subtitleTracks = tracks))
        }

        val baseHttp = masterUrl.toHttpUrl()
        val lines = playlistText.lines()
        val bestByHeight = mutableMapOf<Int, M3u8Variant>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val bandwidth = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                var nextIdx = i + 1
                while (nextIdx < lines.size && (lines[nextIdx].isBlank() || lines[nextIdx].trim().startsWith("#"))) {
                    nextIdx++
                }
                if (nextIdx < lines.size) {
                    val rawUri = lines[nextIdx].trim()
                    val resolved = runCatching { baseHttp.resolve(rawUri)?.toString() }.getOrNull() ?: rawUri
                    val existing = bestByHeight[height]
                    if (existing == null || bandwidth > existing.bandwidth) {
                        bestByHeight[height] = M3u8Variant(height, bandwidth, resolved)
                    }
                }
            }
            i++
        }

        if (bestByHeight.isEmpty()) {
            return listOf(Video(masterUrl, "$serverLabel - Auto", masterUrl, headers = videoHeaders, subtitleTracks = tracks))
        }

        return bestByHeight.values
            .sortedByDescending { it.height }
            .map { v ->
                val qLabel = if (v.height > 0) "${v.height}p" else "Auto"
                Video(v.url, "$serverLabel - $qLabel", v.url, headers = videoHeaders, subtitleTracks = tracks)
            }
    }

    private fun videoQualityScore(quality: String): Int {
        val m = Regex("""(\d{3,4})p""").find(quality)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return m ?: 0
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        TypeFilter(),
        StatusFilter(),
        YearFilter(),
        GenreListFilter(),
    )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) :
        AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private class SortFilter : UriPartFilter(
        "Sort By",
        arrayOf(
            "Popular" to "POPULARITY_DESC",
            "Trending" to "trending",
            "Top Rated" to "rating",
            "Recently Updated" to "updated",
            "Recently Completed" to "completed",
            "Newest" to "newest",
            "Most Favourited" to "favourites",
        ),
    )

    private class TypeFilter : UriPartFilter(
        "Type",
        arrayOf(
            "All" to "",
            "TV" to "TV",
            "Movie" to "MOVIE",
            "OVA" to "OVA",
            "ONA" to "ONA",
            "Special" to "SPECIAL",
        ),
    )

    private class StatusFilter : UriPartFilter(
        "Status",
        arrayOf(
            "All" to "",
            "Airing" to "RELEASING",
            "Finished" to "FINISHED",
            "Upcoming" to "NOT_YET_RELEASED",
        ),
    )

    private class YearFilter : AnimeFilter.Text("Year (e.g. 2025)")

    private class GenreCheckBox(name: String) : AnimeFilter.CheckBox(name)

    private class GenreListFilter : AnimeFilter.Group<GenreCheckBox>(
        "Genres",
        listOf(
            "Action", "Adventure", "Comedy", "Drama", "Ecchi", "Fantasy",
            "Horror", "Mahou Shoujo", "Mecha", "Music", "Mystery", "Psychological",
            "Romance", "Sci-Fi", "Slice of Life", "Sports", "Supernatural", "Thriller",
        ).map { GenreCheckBox(it) },
    )
}
