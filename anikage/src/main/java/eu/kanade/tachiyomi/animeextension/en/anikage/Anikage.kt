package eu.kanade.tachiyomi.animeextension.en.anikage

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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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

class Anikage : AnimeHttpSource() {

    override val name = "Anikage"

    override val baseUrl: String
        get() = DomainResolver.anikageUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val apiBase: String
        get() = "$baseUrl/api/media/anime"

    private val proxyBase: String
        get() = DomainResolver.proxyUrl()

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val preferredProviderOrder = listOf("rai", "kite", "ken", "koto")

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
        return GET("$apiBase/browse?sort=popularity&limit=24&adult=false&page=$page", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        val results = (root["data"] as? JsonArray).orEmpty()
        val items = results.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val slug = (obj["slug"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val title = extractTitle(obj["title"] as? JsonObject) ?: return@mapNotNull null
            val cover = extractCoverUrl(obj["coverImage"])
            SAnime.create().apply {
                url = slug
                this.title = title
                thumbnail_url = cover
            }
        }
        val hasNext = (root["hasNext"] as? JsonPrimitive)?.booleanOrNull ?: false
        return AnimesPage(items, hasNext)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$apiBase/browse?sort=trending&limit=24&adult=false&page=$page", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val builder = "$apiBase/browse".toHttpUrl().newBuilder()
            .addQueryParameter("limit", "24")
            .addQueryParameter("adult", "false")
            .addQueryParameter("page", page.toString())

        if (query.isNotBlank()) {
            builder.addQueryParameter("q", query.trim())
        }

        var hasSort = false
        val selectedGenres = mutableListOf<String>()
        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> {
                    builder.addQueryParameter("sort", filter.toUriPart())
                    hasSort = true
                }
                is FormatFilter -> filter.toUriPart().takeIf { it.isNotBlank() }?.let {
                    builder.addQueryParameter("format", it)
                }
                is StatusFilter -> filter.toUriPart().takeIf { it.isNotBlank() }?.let {
                    builder.addQueryParameter("status", it)
                }
                is SeasonFilter -> filter.toUriPart().takeIf { it.isNotBlank() }?.let {
                    builder.addQueryParameter("season", it)
                }
                is YearFilter -> filter.state.trim().takeIf { it.matches(Regex("""\d{4}""")) }?.let {
                    builder.addQueryParameter("yearMin", it)
                    builder.addQueryParameter("yearMax", it)
                }
                is GenreListFilter -> filter.state.forEach { g ->
                    if (g.state) selectedGenres.add(g.name)
                }
                else -> {}
            }
        }

        if (!hasSort) {
            builder.addQueryParameter("sort", "popularity")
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
        val slug = extractSlug(anime.url)
        return GET("$apiBase/$slug", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val root = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        val data = (root["anime"] as? JsonObject) ?: (root["data"] as? JsonObject) ?: root
        val title = extractTitle(data["title"] as? JsonObject) ?: "Unknown"

        val rawDesc = (data["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val cleanDesc = if (rawDesc.isNotBlank()) Jsoup.parse(rawDesc).text() else ""
        val genresList = runCatching {
            data["genres"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        }.getOrDefault(emptyList())

        val statusStr = (data["status"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val parsedStatus = when (statusStr.uppercase(Locale.US)) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        val slug = (data["slug"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: response.request.url.pathSegments.lastOrNull().orEmpty()

        return SAnime.create().apply {
            url = slug
            this.title = title
            thumbnail_url = extractCoverUrl(data["coverImage"])
            description = cleanDesc
            genre = genresList.joinToString(", ")
            status = parsedStatus
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val slug = extractSlug(anime.url)
        return GET("$apiBase/$slug/episodes?view=site", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val reqPath = response.request.url.pathSegments
        val epIdx = reqPath.indexOf("episodes")
        val slug = if (epIdx > 0) reqPath[epIdx - 1] else ""
        val rawEl = json.parseToJsonElement(response.body?.string().orEmpty())
        val arr = when (rawEl) {
            is JsonArray -> rawEl
            is JsonObject -> rawEl["episodes"]?.jsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }

        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return arr.mapNotNull { el ->
            val ep = el as? JsonObject ?: return@mapNotNull null
            val num = (ep["number"] as? JsonPrimitive)?.floatOrNull ?: return@mapNotNull null
            val epStr = if (num % 1f == 0f) num.toInt().toString() else num.toString()
            val epTitle = (ep["title"] as? JsonPrimitive)?.contentOrNull?.trim()
            val airDate = (ep["airDate"] as? JsonPrimitive)?.contentOrNull

            SEpisode.create().apply {
                url = "$slug/$epStr"
                episode_number = num
                name = if (epTitle.isNullOrBlank()) "Episode $epStr" else "Episode $epStr: $epTitle"
                date_upload = runCatching {
                    if (!airDate.isNullOrBlank()) df.parse(airDate)?.time ?: 0L else 0L
                }.getOrDefault(0L)
            }
        }.sortedByDescending { it.episode_number }
    }

    // =============================== Videos ===============================

    override fun videoListRequest(episode: SEpisode): Request {
        DomainResolver.ensureLoaded()
        val parts = episode.url.split("/")
        val slug = parts.getOrNull(0).orEmpty()
        val epNum = parts.getOrNull(1).orEmpty()
        return GET("$apiBase/$slug/episodes/$epNum/servers", headers)
    }

    override fun videoListParse(response: Response): List<Video> {
        val baseEpUrl = response.request.url.toString().substringBefore("/servers")
        val root = runCatching {
            json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        }.getOrNull() ?: return emptyList()

        val serversArr = (root["servers"] as? JsonArray) ?: return emptyList()
        val tasks = mutableListOf<Pair<String, String>>()

        val sortedServers = serversArr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val isEmbed = (obj["embed"] as? JsonPrimitive)?.booleanOrNull ?: false
            if (isEmbed) return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: (obj["providerId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            // Skip embed-only providers that don't always carry embed:true
            if (id == "kage" || id == "pam" || id == "zen" || id == "yuki" || id == "e-koto" || id == "wave") {
                return@mapNotNull null
            }
            val subTypes = (obj["subTypes"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.US) }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf("sub")
            id to subTypes
        }.sortedBy { (id, _) ->
            val idx = preferredProviderOrder.indexOf(id)
            if (idx == -1) preferredProviderOrder.size else idx
        }

        for ((providerId, subTypes) in sortedServers) {
            for (lang in listOf("sub", "dub")) {
                if (subTypes.contains(lang)) {
                    tasks.add(providerId to lang)
                }
            }
        }

        val futures = tasks.map { (providerId, lang) ->
            CompletableFuture.supplyAsync({
                resolveProviderVideos(baseEpUrl, providerId, lang)
            }, videoPool)
        }

        val videos = mutableListOf<Video>()
        for (f in futures) {
            runCatching { videos.addAll(f.get(18, TimeUnit.SECONDS)) }
        }

        return videos.sortedWith(
            compareByDescending<Video> { videoQualityScore(it.quality) }
                .thenBy { providerSortRank(it.quality) },
        )
    }

    private fun resolveProviderVideos(baseEpUrl: String, providerId: String, lang: String): List<Video> {
        val url = "$baseEpUrl/sources".toHttpUrl().newBuilder()
            .addQueryParameter("provider", providerId)
            .addQueryParameter("lang", lang)
            .addQueryParameter("server", providerId)
            .build()

        val bodyStr = runCatching {
            fastClient.newCall(GET(url, headers)).execute().use { res ->
                if (res.isSuccessful) res.body?.string().orEmpty() else ""
            }
        }.getOrDefault("")
        if (bodyStr.isBlank()) return emptyList()

        val rawRoot = runCatching { json.parseToJsonElement(bodyStr).jsonObject }.getOrNull() ?: return emptyList()
        val root = (rawRoot["sources"] as? JsonObject) ?: rawRoot
        val sources = runCatching { root["sources"]?.jsonArray }.getOrNull() ?: return emptyList()
        if (sources.isEmpty()) return emptyList()

        val tracks = parseSubtitles(root)
        val audioLabel = if (lang == "dub") "Dub" else "Sub"
        val playHeaders = buildPlayHeaders()
        val out = mutableListOf<Video>()

        // Limit mirrors per provider call (e.g. rai returns 4 mirrors) so loading stays fast
        val selectedSources = sources.take(2)
        for ((index, srcEl) in selectedSources.withIndex()) {
            val src = srcEl as? JsonObject ?: continue
            val rawUrl = (src["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (rawUrl.isBlank()) continue
            val isM3u8 = (src["isM3U8"] as? JsonPrimitive)?.booleanOrNull ?: rawUrl.contains(".m3u8")
            val streamUrl = resolveProxyUrl(rawUrl, if (isM3u8) "m3u8" else "stream")
            val qualityRaw = (src["quality"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                .ifBlank { if (selectedSources.size > 1) "Mirror ${index + 1}" else "Auto" }

            val mirrorSuffix = if (selectedSources.size > 1) " #$qualityRaw" else ""
            val labelPrefix = "Anikage - ${providerId.uppercase(Locale.US)} ($audioLabel)$mirrorSuffix"

            if (isM3u8) {
                out.addAll(resolveM3u8Variants(streamUrl, labelPrefix, playHeaders, tracks))
            } else {
                out.add(Video(streamUrl, "$labelPrefix - $qualityRaw", streamUrl, headers = playHeaders, subtitleTracks = tracks))
            }
        }

        return out
    }

    private fun resolveProxyUrl(raw: String, type: String): String {
        if (raw.isBlank()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        if (raw.startsWith("/stream/") || raw.startsWith("/m3u8/") || raw.startsWith("/hls/")) {
            return "$proxyBase$raw"
        }
        if (raw.startsWith("stream/") || raw.startsWith("m3u8/") || raw.startsWith("hls/")) {
            return "$proxyBase/$raw"
        }
        return "$proxyBase/$type/$raw"
    }

    private fun buildPlayHeaders(): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Origin", baseUrl)
        .add("Referer", "$baseUrl/")
        .build()

    private fun parseSubtitles(section: JsonObject): List<Track> {
        val subs = runCatching { section["subtitles"]?.jsonArray }.getOrNull() ?: return emptyList()
        return subs.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.US).orEmpty()
            if (kind == "thumbnails" || kind == "thumbnail" || kind == "chapters") return@mapNotNull null
            val rawFile = (obj["file"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: (obj["url"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val label = (obj["label"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: (obj["lang"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: "English"
            if (label.equals("thumbnails", ignoreCase = true) || rawFile.contains("/thumbnails", ignoreCase = true)) {
                return@mapNotNull null
            }
            val subUrl = resolveProxyUrl(rawFile, "stream")
            Track(subUrl, label)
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

        // Preserve master playlist when separate audio tracks are declared (e.g. rai multi-audio)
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

    private fun videoQualityScore(quality: String): Int =
        Regex("""(\d{3,4})p""").find(quality)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

    private fun providerSortRank(quality: String): Int {
        val upper = quality.uppercase(Locale.US)
        val idx = preferredProviderOrder.indexOfFirst { upper.contains(" - ${it.uppercase(Locale.US)} ") }
        return if (idx == -1) preferredProviderOrder.size else idx
    }

    private fun extractSlug(url: String): String =
        url.trim('/').substringAfterLast('/').substringBefore('?')

    private fun extractTitle(titleObj: JsonObject?): String? {
        if (titleObj == null) return null
        return (titleObj["english"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (titleObj["romaji"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (titleObj["userPreferred"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (titleObj["native"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun extractCoverUrl(coverEl: kotlinx.serialization.json.JsonElement?): String? = when (coverEl) {
        is JsonPrimitive -> coverEl.contentOrNull
        is JsonObject -> (coverEl["extraLarge"] as? JsonPrimitive)?.contentOrNull
            ?: (coverEl["large"] as? JsonPrimitive)?.contentOrNull
            ?: (coverEl["medium"] as? JsonPrimitive)?.contentOrNull
        else -> null
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        FormatFilter(),
        StatusFilter(),
        SeasonFilter(),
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
            "Popularity" to "popularity",
            "Trending" to "trending",
            "Average Score" to "score",
            "Favorites" to "favourites",
            "Recently Updated" to "updated",
            "Release Year" to "year",
            "Title" to "title",
        ),
    )

    private class FormatFilter : UriPartFilter(
        "Format",
        arrayOf(
            "All" to "",
            "TV" to "TV",
            "TV Short" to "TV_SHORT",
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
            "Releasing" to "RELEASING",
            "Finished" to "FINISHED",
            "Not Yet Released" to "NOT_YET_RELEASED",
        ),
    )

    private class SeasonFilter : UriPartFilter(
        "Season",
        arrayOf(
            "All" to "",
            "Winter" to "WINTER",
            "Spring" to "SPRING",
            "Summer" to "SUMMER",
            "Fall" to "FALL",
        ),
    )

    private class YearFilter : AnimeFilter.Text("Year (e.g. 2026)")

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
