package eu.kanade.tachiyomi.animeextension.en.animegg

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

class AnimeGG : AnimeHttpSource() {

    override val name = "AnimeGG"

    override val baseUrl: String
        get() = DomainResolver.animeggUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        val url = "$baseUrl/popular-series".toHttpUrl().newBuilder()
            .addQueryParameter("sortBy", "hits")
            .addQueryParameter("sortDirection", "DESC")
            .addQueryParameter("limit", "25")
            .addQueryParameter("start", ((page - 1) * 25).toString())
            .build()
        return GET(url, headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), response.request.url.toString())
        val currentStart = response.request.url.queryParameter("start")?.toIntOrNull() ?: 0
        return parsePopularDoc(doc, currentStart)
    }

    private fun parsePopularDoc(doc: Document, currentStart: Int): AnimesPage {
        val items = doc.select("li.fea").mapNotNull { el ->
            val link = el.selectFirst("div.rightpop > a[href^=/series/]")
                ?: el.selectFirst("a.fealink[href^=/series/]")
                ?: return@mapNotNull null
            val href = link.attr("href").trim()
            val title = el.selectFirst("div.rightpop > a")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: el.selectFirst("img")?.attr("alt")?.trim().orEmpty()
            if (href.isBlank() || title.isBlank()) return@mapNotNull null
            val img = el.selectFirst("div.img img")?.attr("src")?.let(::resolveUrl)

            SAnime.create().apply {
                url = "/${href.trimStart('/')}"
                this.title = title
                thumbnail_url = img
            }
        }
        val hasNextPage = hasNextStart(doc, currentStart, items.isNotEmpty())
        return AnimesPage(items, hasNextPage)
    }

    private fun hasNextStart(doc: Document, currentStart: Int, hasItems: Boolean): Boolean {
        if (!hasItems) return false
        val nextHref = doc.select("ul.pagination a")
            .firstOrNull { it.text().trim().startsWith("Next", ignoreCase = true) }
            ?.attr("href")
            ?: return false
        val nextStart = Regex("""[?&]start=(\d+)""").find(nextHref)?.groupValues?.get(1)?.toIntOrNull()
        return if (nextStart != null) nextStart > currentStart else true
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        val url = "$baseUrl/releases".toHttpUrl().newBuilder()
            .addQueryParameter("limit", "10")
            .addQueryParameter("start", ((page - 1) * 10).toString())
            .build()
        return GET(url, headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), response.request.url.toString())
        val items = doc.select("li.fea.release").mapNotNull { el ->
            val link = el.selectFirst("a.releaseLink[href^=/series/]") ?: return@mapNotNull null
            val href = link.attr("href").trim()
            val title = link.text().trim()
            if (href.isBlank() || title.isBlank()) return@mapNotNull null
            val img = el.selectFirst("div.releaseImg img")?.attr("src")?.let(::resolveUrl)

            SAnime.create().apply {
                url = "/${href.trimStart('/')}"
                this.title = title
                thumbnail_url = img
            }
        }
        val currentStart = response.request.url.queryParameter("start")?.toIntOrNull() ?: 0
        val hasNextPage = hasNextStart(doc, currentStart, items.size >= 10)
        return AnimesPage(items, hasNextPage)
    }

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        if (query.isNotBlank()) {
            val url = "$baseUrl/search/".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .build()
            return GET(url, headers)
        }

        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.toUriPart().orEmpty()
        if (genre.isNotBlank()) {
            val url = "$baseUrl/".toHttpUrl().newBuilder()
                .addPathSegment("genre")
                .addPathSegment(genre)
                .addQueryParameter("limit", "25")
                .addQueryParameter("start", ((page - 1) * 25).toString())
                .build()
            return GET(url, headers)
        }

        val sortFilter = filters.filterIsInstance<SortFilter>().firstOrNull()
        val sortBy = sortFilter?.toUriPart()?.first ?: "hits"
        val sortDirection = sortFilter?.toUriPart()?.second ?: "DESC"
        val ongoing = filters.filterIsInstance<StatusFilter>().firstOrNull()?.toUriPart().orEmpty()

        val urlBuilder = "$baseUrl/popular-series".toHttpUrl().newBuilder()
            .addQueryParameter("sortBy", sortBy)
            .addQueryParameter("sortDirection", sortDirection)
            .addQueryParameter("limit", "25")
            .addQueryParameter("start", ((page - 1) * 25).toString())
        if (ongoing.isNotBlank()) {
            urlBuilder.addQueryParameter("ongoing", ongoing)
        }
        return GET(urlBuilder.build(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), response.request.url.toString())
        val searchCards = doc.select("a.mse")
        if (searchCards.isNotEmpty() || response.request.url.encodedPath.startsWith("/search")) {
            val items = searchCards.mapNotNull { el ->
                val href = el.attr("href").trim()
                val title = el.selectFirst("h2")?.text()?.trim().orEmpty()
                if (href.isBlank() || title.isBlank()) return@mapNotNull null
                val img = el.selectFirst("img.media-object")?.attr("src")?.let(::resolveUrl)

                SAnime.create().apply {
                    url = "/${href.trimStart('/')}"
                    this.title = title
                    thumbnail_url = img
                }
            }
            return AnimesPage(items, false)
        }
        val currentStart = response.request.url.queryParameter("start")?.toIntOrNull() ?: 0
        return parsePopularDoc(doc, currentStart)
    }

    // ============================== Details ===============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/${anime.url.trimStart('/')}", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val reqUrl = response.request.url.toString()
        val doc = Jsoup.parse(response.body?.string().orEmpty(), reqUrl)

        val animeTitle = doc.selectFirst("div.media h1")?.text()?.trim().orEmpty()
            .ifBlank { "Unknown" }
        val cover = doc.selectFirst("div.media img.media-object")?.attr("src")?.let(::resolveUrl)
        val desc = doc.selectFirst("p.ptext")?.text()
            ?.replace(Regex("""^\s*Plot Summary:\s*""", RegexOption.IGNORE_CASE), "")
            ?.trim()
            .orEmpty()
        val genreList = doc.select("ul.tagscat li a")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()
            .joinToString(", ")
        val statusText = doc.select("p.infoami span")
            .firstOrNull { it.text().contains("Status:", ignoreCase = true) }
            ?.text()
            .orEmpty()
        val animeStatus = when {
            statusText.contains("Ongoing", ignoreCase = true) -> SAnime.ONGOING
            statusText.contains("Completed", ignoreCase = true) -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        return SAnime.create().apply {
            url = "/${response.request.url.encodedPath.trimStart('/')}"
            title = animeTitle
            thumbnail_url = cover
            description = desc
            genre = genreList
            status = animeStatus
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/${anime.url.trimStart('/')}", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), response.request.url.toString())
        val epWordRegex = Regex("""episode\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        val epNumRegex = Regex("""(\d+(?:\.\d+)?)""")
        val hrefEpRegex = Regex("""episode-(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

        return doc.select("ul.newmanga li").mapNotNull { el ->
            val link = el.selectFirst("a.anm_det_pop") ?: return@mapNotNull null
            val cleanHref = link.attr("href").trim().substringBefore("#")
            if (cleanHref.isBlank()) return@mapNotNull null

            val aniTitle = el.selectFirst("i.anititle")?.text()?.trim().orEmpty()
            val epTitle = aniTitle.takeIf { it.isNotBlank() } ?: link.text().trim()
            val numStr = hrefEpRegex.find(cleanHref)?.groupValues?.get(1)
                ?: epWordRegex.find(aniTitle)?.groupValues?.get(1)
                ?: epNumRegex.find(aniTitle)?.groupValues?.get(1)

            SEpisode.create().apply {
                url = "/${cleanHref.trimStart('/')}"
                name = epTitle.ifBlank { "Episode ${numStr ?: "0"}" }
                episode_number = numStr?.toFloatOrNull() ?: 0f
            }
        }
            .distinctBy { it.url }
            .sortedByDescending { it.episode_number }
    }

    // =============================== Videos ===============================

    override fun videoListRequest(episode: SEpisode): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/${episode.url.trimStart('/')}", headers)
    }

    override fun videoListParse(response: Response): List<Video> {
        val episodeUrl = response.request.url.toString()
        val doc = Jsoup.parse(response.body?.string().orEmpty(), episodeUrl)

        data class VideoTarget(val id: String, val mirror: String, val version: String)

        val targets = doc.select("ul#videos a[data-id]").mapNotNull { el ->
            val id = el.attr("data-id").trim()
            if (id.isBlank()) return@mapNotNull null
            VideoTarget(
                id = id,
                mirror = el.attr("data-mirror").trim(),
                version = el.attr("data-version").trim(),
            )
        }.ifEmpty {
            doc.select("iframe[src*=/embed/]").mapNotNull { el ->
                val id = Regex("""/embed/(\d+)""").find(el.attr("src"))?.groupValues?.get(1)
                    ?: return@mapNotNull null
                VideoTarget(id = id, mirror = "Animegg", version = "subbed")
            }
        }.distinctBy { it.id }

        val embedHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", episodeUrl)
            .build()

        // vidcache.net:8161 returns HTTP 500 if Referer is missing across redirects
        val playHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", "$baseUrl/")
            .build()

        val videosArrayRegex = Regex("""var\s+videoSources\s*=\s*(\[.*?]);""", RegexOption.DOT_MATCHES_ALL)
        val objRegex = Regex("""\{[^{}]*}""")
        val fileRegex = Regex("""file\s*:\s*["']([^"']+)["']""")
        val labelRegex = Regex("""label\s*:\s*["']([^"']*)["']""")

        val videos = mutableListOf<Video>()
        val seenUrls = mutableSetOf<String>()

        for (target in targets) {
            val embedUrl = "$baseUrl/embed/${target.id}"
            runCatching {
                client.newCall(GET(embedUrl, embedHeaders)).execute().use { res ->
                    if (!res.isSuccessful) return@use
                    val html = res.body?.string().orEmpty()
                    val arrayContent = videosArrayRegex.find(html)?.groupValues?.get(1) ?: return@use

                    val versionTitle = target.version.ifBlank { "subbed" }
                        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                    val mirrorTitle = target.mirror.ifBlank { "Animegg" }

                    objRegex.findAll(arrayContent).forEach { match ->
                        val obj = match.value
                        val rawFile = fileRegex.find(obj)?.groupValues?.get(1)?.trim().orEmpty()
                        if (rawFile.isBlank()) return@forEach
                        val videoUrl = resolveUrl(rawFile)
                        if (!videoUrl.startsWith("http") || !seenUrls.add(videoUrl)) return@forEach

                        val quality = labelRegex.find(obj)?.groupValues?.get(1)?.trim().orEmpty()
                            .ifBlank { "Auto" }
                        val label = "AnimeGG - $versionTitle ($mirrorTitle) - $quality"
                        videos.add(Video(videoUrl, label, videoUrl, headers = playHeaders))
                    }
                }
            }
        }

        return videos.sortedWith(
            compareBy<Video> { if (it.quality.contains("Subbed", ignoreCase = true)) 0 else 1 }
                .thenByDescending {
                    Regex("""(\d+)p""").find(it.quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                },
        )
    }

    private fun resolveUrl(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.isBlank() -> ""
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$baseUrl$trimmed"
            else -> "$baseUrl/$trimmed"
        }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        StatusFilter(),
        GenreFilter(),
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "Sort",
        VALUES.map { it.first }.toTypedArray(),
    ) {
        fun toUriPart(): Pair<String, String> = VALUES[state].second

        companion object {
            private val VALUES = arrayOf(
                "Popular" to ("hits" to "DESC"),
                "Newest Added" to ("createdAt" to "DESC"),
                "Alphabetical" to ("sortLetter" to "ASC"),
            )
        }
    }

    private class StatusFilter : AnimeFilter.Select<String>(
        "Status",
        VALUES.map { it.first }.toTypedArray(),
    ) {
        fun toUriPart(): String = VALUES[state].second

        companion object {
            private val VALUES = arrayOf(
                "All" to "",
                "Ongoing" to "true",
                "Completed" to "false",
            )
        }
    }

    private class GenreFilter : AnimeFilter.Select<String>(
        "Genre (when search is empty)",
        VALUES.map { it.first }.toTypedArray(),
    ) {
        fun toUriPart(): String = VALUES[state].second

        companion object {
            private val VALUES = arrayOf(
                "All" to "",
                "Action" to "action",
                "Adventure" to "adventure",
                "Comedy" to "comedy",
                "Demons" to "demons",
                "Drama" to "drama",
                "Fantasy" to "fantasy",
                "Game" to "game",
                "Historical" to "historical",
                "Kids" to "kids",
                "Magic" to "magic",
                "Martial Arts" to "martial arts",
                "Military" to "military",
                "Romance" to "romance",
                "School" to "school",
                "School Life" to "school life",
                "Sci-Fi" to "scifi",
                "Shounen" to "shounen",
                "Slice of Life" to "slice of life",
                "Sports" to "sports",
                "Super Power" to "super power",
                "Supernatural" to "supernatural",
                "Swordplay" to "swordplay",
                "Time Travel" to "time travel",
            )
        }
    }
}
