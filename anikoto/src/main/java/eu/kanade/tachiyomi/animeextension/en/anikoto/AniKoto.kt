package eu.kanade.tachiyomi.animeextension.en.anikoto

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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class AniKoto : AnimeHttpSource() {

    override val name = "AniKoto"

    override val baseUrl: String
        get() = DomainResolver.anikotoUrl()

    override val lang = "en"

    override val supportsLatest = true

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
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Referer", "$baseUrl/")

    private fun ajaxHeaders(referer: String): Headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("X-Requested-With", "XMLHttpRequest")
        .add("Accept", "application/json, text/javascript, */*; q=0.01")
        .add("Referer", referer)
        .build()

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/most-viewed?page=$page", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), response.request.url.toString())
        val items = doc.select("div.ani.items > div.item").mapNotNull { it.toSAnime() }
        val hasNext = doc.selectFirst("ul.pagination li.active + li a, a[rel=next]") != null || items.size >= 24
        return AnimesPage(items, hasNext)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/latest-updated?page=$page", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val builder = "$baseUrl/filter".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())

        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            builder.addQueryParameter("keyword", trimmed)
        }
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.selectedValue().orEmpty()
        if (sort.isNotEmpty()) builder.addQueryParameter("sort", sort)

        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.selectedValue().orEmpty()
        if (type.isNotEmpty()) builder.addQueryParameter("type", type)

        val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.selectedValue().orEmpty()
        if (status.isNotEmpty()) builder.addQueryParameter("status", status)

        return GET(builder.build(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    private fun Element.toSAnime(): SAnime? {
        val linkEl = selectFirst("a.name.d-title, a.d-title, a[title]")
            ?: selectFirst("a[href*='/watch/']")
            ?: return null
        val href = linkEl.attr("href").ifBlank { selectFirst("div.poster a, a")?.attr("href").orEmpty() }
            .takeIf { it.isNotBlank() } ?: return null
        val titleText = linkEl.text().trim().ifBlank { linkEl.attr("title").trim() }.ifBlank { return null }
        val img = selectFirst("div.poster img, img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
        return SAnime.create().apply {
            title = titleText
            url = if (href.startsWith("http")) href.removePrefix(baseUrl) else href
            thumbnail_url = img?.let { if (it.startsWith("http")) it else "$baseUrl$it" }
        }
    }

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String =
        if (anime.url.startsWith("http")) anime.url else "$baseUrl${anime.url}"

    override fun animeDetailsRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), response.request.url.toString())
        return SAnime.create().apply {
            title = doc.selectFirst("#w-info h1.title, h1[itemprop=name], .title[itemprop=name], h1.title")
                ?.text()?.trim().orEmpty()
            thumbnail_url = doc.selectFirst("#w-info .poster img, img[itemprop=image], .poster img")
                ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
            description = doc.selectFirst("#w-info .synopsis .content, #w-info .synopsis, .synopsis .content")
                ?.text()?.trim()
            genre = doc.select("#w-info a[href*='/genre/'], .meta a[href*='/genre/']")
                .joinToString { it.text().trim() }
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val pageUrl = response.request.url.toString()
        val doc = Jsoup.parse(response.body?.string().orEmpty(), pageUrl)
        val animeId = doc.selectFirst("#watch-main")?.attr("data-id")
            ?: doc.selectFirst("[data-id]")?.attr("data-id")
            ?: Regex("""data-id=["'](\d+)["']""").find(doc.html())?.groupValues?.get(1)
            ?: return emptyList()

        val epJson = runCatching {
            fastClient.newCall(GET("$baseUrl/ajax/episode/list/$animeId", ajaxHeaders(pageUrl))).execute().use { res ->
                if (res.isSuccessful) res.body?.string().orEmpty() else ""
            }
        }.getOrDefault("")

        val html = jsonStringField(epJson, "result") ?: return emptyList()
        val list = mutableListOf<SEpisode>()
        Jsoup.parse(html).select("a[data-ids]").forEach { el ->
            val serverIds = el.attr("data-ids").takeIf { it.isNotBlank() } ?: return@forEach
            val epNum = el.attr("data-num").toFloatOrNull() ?: return@forEach
            val epLabel = if (epNum % 1f == 0f) epNum.toInt().toString() else epNum.toString()
            val hasSub = el.attr("data-sub") == "1"
            val hasDub = el.attr("data-dub") == "1"
            val langs = buildList {
                if (hasSub) add("Sub")
                if (hasDub) add("Dub")
            }
            val dTitle = el.selectFirst(".d-title")?.text()?.trim()?.ifBlank { null }
                ?: el.parent()?.attr("title")?.trim()?.ifBlank { null }
            list.add(
                SEpisode.create().apply {
                    name = if (dTitle != null && !dTitle.equals("Episode $epLabel", true)) {
                        "Episode $epLabel: $dTitle"
                    } else {
                        "Episode $epLabel"
                    }
                    episode_number = epNum
                    url = "$pageUrl|$serverIds|${if (hasSub) "sub" else "dub"}|${if (hasDub) "1" else "0"}"
                    scanlator = langs.joinToString(" / ")
                },
            )
        }
        return list.reversed()
    }

    // ============================ Video Links =============================

    override fun videoListRequest(episode: SEpisode): Request {
        val parts = episode.url.split("|")
        val referer = parts.getOrNull(0).orEmpty()
        val serverIds = parts.getOrNull(1).orEmpty()
        val encodedIds = URLEncoder.encode(serverIds, "UTF-8")
        return GET("$baseUrl/ajax/server/list?servers=$encodedIds", ajaxHeaders(referer))
    }

    override fun videoListParse(response: Response): List<Video> {
        val referer = response.request.header("Referer") ?: "$baseUrl/"
        val serverListHtml = jsonStringField(response.body?.string().orEmpty(), "result") ?: return emptyList()
        val doc = Jsoup.parse(serverListHtml)

        val entries = doc.select("div.type li[data-link-id]").mapNotNull { el ->
            val linkId = el.attr("data-link-id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val typeAttr = el.parents().firstOrNull { it.hasClass("type") }?.attr("data-type").orEmpty()
            val audioLabel = when (typeAttr.lowercase()) {
                "dub" -> "Dub"
                "hsub" -> "Hardsub"
                else -> "Sub"
            }
            val sName = el.text().trim().ifBlank { "Server" }
            Triple(linkId, audioLabel, sName)
        }.distinctBy { it.first }

        val futures = entries.map { (linkId, audioLabel, sName) ->
            CompletableFuture.supplyAsync({
                runCatching {
                    val encId = URLEncoder.encode(linkId, "UTF-8")
                    val serverJson = fastClient.newCall(
                        GET("$baseUrl/ajax/server?get=$encId", ajaxHeaders(referer)),
                    ).execute().use { res ->
                        if (res.isSuccessful) res.body?.string().orEmpty() else ""
                    }
                    var embedUrl = jsonResultUrl(serverJson) ?: return@supplyAsync emptyList<Video>()
                    if (embedUrl.startsWith("//")) embedUrl = "https:$embedUrl"
                    else if (embedUrl.startsWith("/")) embedUrl = "$baseUrl$embedUrl"

                    val desiredAudio = if (audioLabel == "Dub") "dub" else "sub"
                    if (desiredAudio == "dub" && embedUrl.contains("/sub")) {
                        embedUrl = embedUrl.replace("/sub", "/dub")
                    } else if (desiredAudio == "sub" && embedUrl.contains("/dub")) {
                        embedUrl = embedUrl.replace("/dub", "/sub")
                    }

                    resolveMegaPlay(embedUrl, referer, "AniKoto - $sName ($audioLabel)")
                }.getOrDefault(emptyList())
            }, videoPool)
        }

        val videos = mutableListOf<Video>()
        for (f in futures) {
            runCatching { videos.addAll(f.get(15, TimeUnit.SECONDS)) }
        }
        return videos
    }

    private fun resolveMegaPlay(embedUrl: String, referer: String, label: String): List<Video> {
        val host = Regex("""https?://([^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return emptyList()
        val pageHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", referer)
            .build()

        val pageHtml = runCatching {
            fastClient.newCall(GET(embedUrl, pageHeaders)).execute().use { res ->
                if (res.isSuccessful) res.body?.string().orEmpty() else ""
            }
        }.getOrDefault("")
        if (pageHtml.isBlank()) return emptyList()

        val streamId = Regex("""data-id=["'](\d+)""").find(pageHtml)?.groupValues?.getOrNull(1)
            ?: Regex("""data-realid=["'](\d+)""").find(pageHtml)?.groupValues?.getOrNull(1)
            ?: Regex("""/stream/s-\d+/(\d+)/""").find(embedUrl)?.groupValues?.getOrNull(1)
            ?: return emptyList()

        val audioType = Regex("""/(dub|sub)(?:[/?#]|$)""").find(embedUrl)?.groupValues?.getOrNull(1)
            ?: Regex("""type\s*:\s*['"](dub|sub)['"]""").find(pageHtml)?.groupValues?.getOrNull(1)
            ?: "sub"

        val base = "https://$host"
        val ajaxH = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Accept", "*/*")
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Origin", base)
            .add("Referer", embedUrl)
            .build()

        for (endpoint in listOf("getSourcesNew", "getSources")) {
            val rootObj = runCatching {
                fastClient.newCall(GET("$base/stream/$endpoint?id=$streamId&type=$audioType", ajaxH)).execute().use { res ->
                    if (res.isSuccessful) json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject else null
                }
            }.getOrNull() ?: continue

            val m3u8 = extractStreamUrl(rootObj, base) ?: continue
            val tracks = parseSubtitles(rootObj)
            val playHeaders = Headers.Builder()
                .add("User-Agent", userAgent)
                .add("Referer", "$base/")
                .build()
            return resolveM3u8Variants(m3u8, label, playHeaders, tracks)
        }
        return emptyList()
    }

    private fun extractStreamUrl(root: JsonObject, base: String): String? {
        val sources = root["sources"]
        val plain = when {
            sources == null -> null
            sources is JsonObject -> sources["file"]?.jsonPrimitive?.contentOrNull
            else -> runCatching { sources.jsonArray.firstOrNull()?.jsonObject?.get("file")?.jsonPrimitive?.contentOrNull }.getOrNull()
        }
        if (!plain.isNullOrBlank()) return plain

        val enc = root["enc"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        return decryptMegaPlay(enc, base)
    }

    private fun decryptMegaPlay(enc: String, base: String): String? {
        val fallbackKey = "i?LMTAx0Q6,:}50U"
        val fallbackIv = "W0;27ToaUpl_P%'c"

        fun tryDecrypt(keySeed: String, ivSeed: String): String? {
            val plain = runCatching {
                var b64 = enc.replace('-', '+').replace('_', '/')
                while (b64.length % 4 != 0) b64 += "="
                val cipherBytes = Base64.getDecoder().decode(b64)
                val keyBytes = ByteArray(32).also {
                    val sb = keySeed.toByteArray(Charsets.UTF_8)
                    System.arraycopy(sb, 0, it, 0, minOf(32, sb.size))
                }
                val ivBytes = ByteArray(16).also {
                    val ib = ivSeed.toByteArray(Charsets.UTF_8)
                    System.arraycopy(ib, 0, it, 0, minOf(16, ib.size))
                }
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
                String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            }.getOrNull() ?: return null
            return Regex(""""file"\s*:\s*"([^"]+)"""").find(plain)?.groupValues?.getOrNull(1)
        }

        // Try known key first (0ms) before fetching newclient.min.js
        tryDecrypt(fallbackKey, fallbackIv)?.let { return it }

        val dynamic = runCatching {
            fastClient.newCall(GET("$base/lib/newclient.min.js")).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val js = res.body?.string().orEmpty()
                Regex("""[A-Za-z]\w*="([^"]{16})",[A-Za-z]\w*="([^"]{16})"""").find(js)?.let {
                    it.groupValues[1] to it.groupValues[2]
                }
            }
        }.getOrNull() ?: return null

        return tryDecrypt(dynamic.first, dynamic.second)
    }

    private fun parseSubtitles(root: JsonObject): List<Track> {
        val tracks = runCatching { root["tracks"]?.jsonArray }.getOrNull() ?: return emptyList()
        return tracks.mapNotNull { el ->
            val obj = el.jsonObject
            val kind = obj["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (kind != "captions" && kind != "subtitles") return@mapNotNull null
            val file = obj["file"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: "English"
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
                if (res.isSuccessful) res.body?.string().orEmpty() else ""
            }
        }.getOrDefault("")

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
                i = nextIdx
            }
            i++
        }

        if (bestByHeight.isEmpty()) {
            return listOf(Video(masterUrl, "$serverLabel - Auto", masterUrl, headers = videoHeaders, subtitleTracks = tracks))
        }

        return bestByHeight.values
            .sortedWith(compareByDescending<M3u8Variant> { it.height }.thenByDescending { it.bandwidth })
            .map { v ->
                val qLabel = if (v.height > 0) "${v.height}p" else "Auto"
                Video(v.url, "$serverLabel - $qLabel", v.url, headers = videoHeaders, subtitleTracks = tracks)
            }
    }

    private fun jsonStringField(raw: String, field: String): String? {
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            obj[field]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    private fun jsonResultUrl(raw: String): String? {
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val res = obj["result"]
            when (res) {
                is JsonObject -> res["url"]?.jsonPrimitive?.contentOrNull
                else -> res?.jsonPrimitive?.contentOrNull
            } ?: obj["url"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        TypeFilter(),
        StatusFilter(),
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "Sort",
        arrayOf("Default", "Recently Updated", "Most Viewed", "Top Rated"),
    ) {
        private val sortValues = arrayOf("", "recently_updated", "most_viewed", "scores")
        fun selectedValue(): String = sortValues[state]
    }

    private class TypeFilter : AnimeFilter.Select<String>(
        "Type",
        arrayOf("All", "TV", "Movie", "OVA", "ONA", "Special"),
    ) {
        private val typeValues = arrayOf("", "tv", "movie", "ova", "ona", "special")
        fun selectedValue(): String = typeValues[state]
    }

    private class StatusFilter : AnimeFilter.Select<String>(
        "Status",
        arrayOf("All", "Ongoing", "Completed"),
    ) {
        private val statusValues = arrayOf("", "currently-airing", "finished-airing")
        fun selectedValue(): String = statusValues[state]
    }
}
