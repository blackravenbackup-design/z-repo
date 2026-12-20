package eu.kanade.tachiyomi.animeextension.en.anihosts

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
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AniHosts : AnimeHttpSource() {

    override val name = "AniHosts"

    override val baseUrl: String
        get() = DomainResolver.anihostsUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val catalogUrl = "https://anicore.dpdns.org/v1"
    private val cdnPrimary = "https://cdn.anihosts.xyz"
    private val cdnFallback = "https://cdn.animetvplus.site"
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val fastClient by lazy {
        client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val videoPool by lazy { Executors.newFixedThreadPool(4) }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Accept", "application/json, text/plain, */*")
        .set("Origin", baseUrl)
        .set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return if (page <= 1) {
            GET("$catalogUrl/popular", headers)
        } else {
            GET("$catalogUrl/anime?sort=popularity&perPage=24&page=$page", headers)
        }
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return AnimesPage(emptyList(), false)
        val arr = root["items"]?.jsonArray ?: root["data"]?.jsonArray ?: return AnimesPage(emptyList(), false)
        val items = arr.mapNotNull { it.toSAnime() }
        val hasNext = items.size >= 20
        return AnimesPage(items, hasNext)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/api/feed?type=latest&page=$page&perPage=24", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val trimmed = query.trim()
        val builder = "$catalogUrl/anime".toHttpUrl().newBuilder()
            .addQueryParameter("perPage", "24")
            .addQueryParameter("page", page.toString())

        if (trimmed.isNotEmpty()) {
            builder.addQueryParameter("search", trimmed)
        }
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.selectedValue().orEmpty()
        if (sort.isNotEmpty()) builder.addQueryParameter("sort", sort)

        val format = filters.filterIsInstance<FormatFilter>().firstOrNull()?.selectedValue().orEmpty()
        if (format.isNotEmpty()) builder.addQueryParameter("format", format)

        return GET(builder.build(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    private fun JsonElement.toSAnime(): SAnime? {
        val obj = this as? JsonObject ?: return null
        val extIds = obj["externalIds"] as? JsonObject
        val mal = extIds?.get("mal")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        val titleText = obj["titleEnglish"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: obj["titleNative"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return null
        val rawSlug = obj["slug"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (rawSlug.isBlank()) return null
        val fullSlug = if (rawSlug.endsWith("-$mal")) rawSlug else "$rawSlug-$mal"

        val images = obj["images"] as? JsonObject
        val poster = images?.get("poster")?.jsonPrimitive?.contentOrNull
            ?: images?.get("cover")?.jsonPrimitive?.contentOrNull
            ?: obj["poster"]?.jsonPrimitive?.contentOrNull
            ?: obj["image"]?.jsonPrimitive?.contentOrNull

        return SAnime.create().apply {
            title = titleText
            url = "/anime/$fullSlug"
            thumbnail_url = poster?.takeIf { it.startsWith("http") }
        }
    }

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl${anime.url}"

    override fun animeDetailsRequest(anime: SAnime): Request {
        val slug = anime.url.removePrefix("/anime/").trim('/')
        return GET("$baseUrl/api/season?slug=${URLEncoder.encode(slug, "UTF-8")}&season=1", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val root = runCatching { json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject }.getOrNull()
        val info = root?.get("info") as? JsonObject
        return SAnime.create().apply {
            title = info?.get("title")?.jsonPrimitive?.contentOrNull
                ?: info?.get("titleEnglish")?.jsonPrimitive?.contentOrNull
                ?: ""
            thumbnail_url = info?.get("poster")?.jsonPrimitive?.contentOrNull
                ?: info?.get("image")?.jsonPrimitive?.contentOrNull
            description = info?.get("description")?.jsonPrimitive?.contentOrNull
                ?.replace(Regex("<[^>]+>"), "")?.trim()
            val statusStr = info?.get("status")?.jsonPrimitive?.contentOrNull?.uppercase()
            status = when (statusStr) {
                "RELEASING", "ONGOING" -> SAnime.ONGOING
                "FINISHED", "COMPLETED" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val slug = response.request.url.queryParameter("slug").orEmpty()
        val malId = Regex("""-(\d+)$""").find(slug)?.groupValues?.getOrNull(1) ?: return emptyList()
        val root = runCatching { json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject }.getOrNull()
            ?: return emptyList()

        val epArray = runCatching { root["episodes"]?.jsonArray }.getOrNull()
        val list = mutableListOf<SEpisode>()

        if (epArray != null && epArray.isNotEmpty()) {
            for ((idx, el) in epArray.withIndex()) {
                val epObj = el as? JsonObject ?: continue
                val num = epObj["number"]?.jsonPrimitive?.contentOrNull?.toFloatOrNull()
                    ?: epObj["episode"]?.jsonPrimitive?.contentOrNull?.toFloatOrNull()
                    ?: (idx + 1).toFloat()
                val epStr = if (num % 1f == 0f) num.toInt().toString() else num.toString()
                val epTitle = epObj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                list.add(
                    SEpisode.create().apply {
                        name = if (epTitle.isNotBlank() && !epTitle.equals("Episode $epStr", true)) {
                            "Episode $epStr: $epTitle"
                        } else {
                            "Episode $epStr"
                        }
                        episode_number = num
                        url = "$malId|$epStr"
                    },
                )
            }
        } else {
            list.add(
                SEpisode.create().apply {
                    name = "Episode 1"
                    episode_number = 1f
                    url = "$malId|1"
                },
            )
        }

        return list.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val parts = episode.url.split("|")
        val mal = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return emptyList()
        val ep = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return emptyList()

        val origins = fetchEdgeOrigins()
        val tracksFuture = CompletableFuture.supplyAsync({ fetchSubtitles(mal, ep) }, videoPool)
        val subFuture = CompletableFuture.supplyAsync({ resolveEdge(origins, mal, ep, "sub") }, videoPool)
        val dubFuture = CompletableFuture.supplyAsync({ resolveEdge(origins, mal, ep, "dub") }, videoPool)

        val tracks = runCatching { tracksFuture.get(10, TimeUnit.SECONDS) }.getOrDefault(emptyList())
        val videos = mutableListOf<Video>()

        runCatching { subFuture.get(15, TimeUnit.SECONDS) }.getOrNull()?.let { (master, text) ->
            videos.addAll(resolveM3u8Variants(master, text, "AniHosts - Sub", tracks))
        }
        runCatching { dubFuture.get(15, TimeUnit.SECONDS) }.getOrNull()?.let { (master, text) ->
            videos.addAll(resolveM3u8Variants(master, text, "AniHosts - Dub", emptyList()))
        }

        return videos
    }

    override fun videoListRequest(episode: SEpisode): Request = GET(baseUrl, headers)

    override fun videoListParse(response: Response): List<Video> = emptyList()

    private fun fetchEdgeOrigins(): List<String> {
        val fallback = listOf("https://edge.animetvplus.com", "https://edge.anihosts.xyz")
        return runCatching {
            fastClient.newCall(GET("$baseUrl/srv-pick.json", headers)).execute().use { res ->
                if (!res.isSuccessful) return@use fallback
                val root = json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject
                val servers = root["servers"]?.jsonArray ?: return@use fallback
                val okOrigins = servers.mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    if (obj["ok"]?.jsonPrimitive?.booleanOrNull != true) return@mapNotNull null
                    obj["origin"]?.jsonPrimitive?.contentOrNull?.trimEnd('/')?.takeIf { it.startsWith("https://") }
                }
                (okOrigins + fallback).distinct()
            }
        }.getOrDefault(fallback)
    }

    private fun resolveEdge(origins: List<String>, mal: String, ep: String, kind: String): Pair<String, String>? {
        val h = Headers.Builder().add("User-Agent", userAgent).build()
        for (origin in origins) {
            val url = "$origin/v/$mal/$ep/$kind.m3u8"
            val result = runCatching {
                fastClient.newCall(GET(url, h)).execute().use { res ->
                    val txt = if (res.isSuccessful) res.body?.string().orEmpty() else ""
                    if (txt.contains("#EXTM3U")) url to txt else null
                }
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    private fun fetchSubtitles(mal: String, ep: String): List<Track> {
        for (cdn in listOf(cdnPrimary, cdnFallback)) {
            val list = runCatching {
                fastClient.newCall(GET("$cdn/$mal/$ep", headers)).execute().use { res ->
                    if (!res.isSuccessful) return@use null
                    val root = json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject
                    val arr = root["tracks"]?.jsonArray ?: return@use null
                    arr.mapNotNull { el ->
                        val obj = el as? JsonObject ?: return@mapNotNull null
                        val files = obj["files"] as? JsonObject
                        val vtt = files?.get("vtt")?.jsonPrimitive?.contentOrNull
                        val srt = files?.get("srt")?.jsonPrimitive?.contentOrNull
                        val rawUrl = obj["url"]?.jsonPrimitive?.contentOrNull
                        val subUrl = listOfNotNull(vtt, srt, rawUrl).firstOrNull { it.startsWith("http") }
                            ?: return@mapNotNull null
                        val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: "English"
                        Track(subUrl, label)
                    }
                }
            }.getOrNull()
            if (!list.isNullOrEmpty()) return list
        }
        return emptyList()
    }

    private data class M3u8Variant(val height: Int, val bandwidth: Long, val url: String)

    private fun resolveM3u8Variants(
        masterUrl: String,
        playlistText: String,
        serverLabel: String,
        tracks: List<Track>,
    ): List<Video> {
        val playHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", "$baseUrl/")
            .build()

        if (!playlistText.contains("#EXT-X-STREAM-INF")) {
            return listOf(Video(masterUrl, "$serverLabel - Auto", masterUrl, headers = playHeaders, subtitleTracks = tracks))
        }

        // If the master playlist uses separate audio renditions (#EXT-X-MEDIA:TYPE=AUDIO),
        // we must pass the master playlist so the player loads both video and audio!
        if (playlistText.contains("#EXT-X-MEDIA:TYPE=AUDIO")) {
            val maxH = Regex("""RESOLUTION=\d+x(\d+)""").findAll(playlistText)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .maxOrNull()
            val qLabel = if (maxH != null && maxH > 0) "${maxH}p" else "Auto"
            return listOf(Video(masterUrl, "$serverLabel - $qLabel", masterUrl, headers = playHeaders, subtitleTracks = tracks))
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
                i = nextIdx
            }
            i++
        }

        if (bestByHeight.isEmpty()) {
            return listOf(Video(masterUrl, "$serverLabel - Auto", masterUrl, headers = playHeaders, subtitleTracks = tracks))
        }

        return bestByHeight.values
            .sortedWith(compareByDescending<M3u8Variant> { it.height }.thenByDescending { it.bandwidth })
            .map { v ->
                val qLabel = if (v.height > 0) "${v.height}p" else "Auto"
                Video(v.url, "$serverLabel - $qLabel", v.url, headers = playHeaders, subtitleTracks = tracks)
            }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        FormatFilter(),
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "Sort",
        arrayOf("Default", "Popularity", "Score", "Title"),
    ) {
        private val sortValues = arrayOf("", "popularity", "score", "title")
        fun selectedValue(): String = sortValues[state]
    }

    private class FormatFilter : AnimeFilter.Select<String>(
        "Format",
        arrayOf("Any", "TV", "Movie", "OVA", "ONA", "Special"),
    ) {
        private val formatValues = arrayOf("", "TV", "MOVIE", "OVA", "ONA", "SPECIAL")
        fun selectedValue(): String = formatValues[state]
    }
}
