package eu.kanade.tachiyomi.animeextension.en.animeheaven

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
import java.util.concurrent.TimeUnit

class AnimeHeaven : AnimeHttpSource() {

    override val name = "AnimeHeaven"

    override val baseUrl: String
        get() = DomainResolver.animeheavenUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val decoyMarker = "2c523c8cd9cc129bd13fc7407fa81220"

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/popular.php", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), baseUrl)
        val items = doc.select("div.chart").mapNotNull { card ->
            val link = card.selectFirst("div.charttitle a[href^=anime.php?]")
                ?: card.selectFirst("div.chartimg a[href^=anime.php?]")
                ?: return@mapNotNull null
            val href = link.attr("href").trim()
            val title = link.text().trim()
                .ifBlank { card.selectFirst("img.coverimg")?.attr("alt")?.trim().orEmpty() }
            if (href.isBlank() || title.isBlank()) return@mapNotNull null
            val img = card.selectFirst("div.chartimg img.coverimg")?.let { resolveUrl(it.attr("src")) }
            SAnime.create().apply {
                url = "/${href.trimStart('/')}"
                this.title = title
                thumbnail_url = img
            }
        }
        return AnimesPage(items, false)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/new.php", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val selectedTag = filters.filterIsInstance<TagFilter>().firstOrNull()?.toUriPart().orEmpty()

        val httpUrl = if (query.isNotBlank()) {
            "$baseUrl/search.php".toHttpUrl().newBuilder()
                .addQueryParameter("s", query.trim())
                .build()
        } else if (selectedTag.isNotBlank()) {
            "$baseUrl/tags.php".toHttpUrl().newBuilder()
                .addQueryParameter("tag", selectedTag)
                .build()
        } else {
            "$baseUrl/popular.php".toHttpUrl()
        }

        return GET(httpUrl, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), baseUrl)
        val gridCards = doc.select("div.similarimg")
        if (gridCards.isNotEmpty()) {
            val items = gridCards.mapNotNull { card ->
                val link = card.selectFirst("div.similarname a[href^=anime.php?]")
                    ?: card.selectFirst("a[href^=anime.php?]")
                    ?: return@mapNotNull null
                val href = link.attr("href").trim()
                val title = link.text().trim()
                    .ifBlank { card.selectFirst("img.coverimg")?.attr("alt")?.trim().orEmpty() }
                if (href.isBlank() || title.isBlank()) return@mapNotNull null
                val img = card.selectFirst("img.coverimg")?.let { resolveUrl(it.attr("src")) }
                SAnime.create().apply {
                    url = "/${href.trimStart('/')}"
                    this.title = title
                    thumbnail_url = img
                }
            }
            return AnimesPage(items, false)
        }
        return popularAnimeParse(response)
    }

    // ============================== Details ===============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val path = anime.url.trimStart('/')
        return GET("$baseUrl/$path", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), baseUrl)
        val title = doc.selectFirst("div.infotitle")?.text()?.trim().orEmpty().ifBlank { "Unknown" }
        val desc = doc.selectFirst("div.infodes")?.text()?.trim().orEmpty()
        val cover = doc.selectFirst("img.posterimg")?.let { resolveUrl(it.attr("src")) }
        val genres = doc.select("div.infotags a div.boxitem")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        return SAnime.create().apply {
            url = "/${response.request.url.toString().substringAfter("$baseUrl/").trimStart('/')}"
            this.title = title
            thumbnail_url = cover
            description = desc
            genre = genres.joinToString(", ")
            status = SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val path = anime.url.trimStart('/')
        return GET("$baseUrl/$path", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), baseUrl)
        val now = System.currentTimeMillis()

        return doc.select("a[href=gate.php][id]").mapNotNull { el ->
            val key = el.attr("id").trim()
            if (key.isBlank()) return@mapNotNull null
            val numText = el.selectFirst("div.watch2")?.text()?.trim().orEmpty()
            val epNum = numText.toFloatOrNull() ?: return@mapNotNull null
            val ageText = el.select("div.watch1").lastOrNull()?.text()?.trim().orEmpty()

            SEpisode.create().apply {
                url = key
                episode_number = epNum
                name = if (numText.isNotBlank()) "Episode $numText" else "Episode ${epNum.toInt()}"
                date_upload = parseRelativeAge(ageText, now)
            }
        }.sortedByDescending { it.episode_number }
    }

    private fun parseRelativeAge(text: String, nowMs: Long): Long {
        val match = Regex("""(\d+)\s*([a-zA-Z]+)""").find(text) ?: return 0L
        val amount = match.groupValues[1].toLongOrNull() ?: return 0L
        val unit = match.groupValues[2].lowercase()
        val unitMs = when {
            unit.startsWith("min") || unit == "m" -> TimeUnit.MINUTES.toMillis(1)
            unit.startsWith("h") -> TimeUnit.HOURS.toMillis(1)
            unit.startsWith("d") -> TimeUnit.DAYS.toMillis(1)
            unit.startsWith("w") -> TimeUnit.DAYS.toMillis(7)
            unit.startsWith("mo") -> TimeUnit.DAYS.toMillis(30)
            unit.startsWith("y") -> TimeUnit.DAYS.toMillis(365)
            else -> return 0L
        }
        return nowMs - (amount * unitMs)
    }

    // =============================== Videos ===============================

    override fun videoListRequest(episode: SEpisode): Request {
        DomainResolver.ensureLoaded()
        val key = episode.url.trim()
        val gateHeaders = headersBuilder()
            .set("Cookie", "key=$key")
            .build()
        return GET("$baseUrl/gate.php", gateHeaders)
    }

    override fun videoListParse(response: Response): List<Video> {
        val key = response.request.header("Cookie")
            ?.substringAfter("key=", "")
            ?.substringBefore(";")
            ?.trim()
            .orEmpty()

        val doc = Jsoup.parse(response.body?.string().orEmpty(), baseUrl)
        val rawSources = doc.select("source[src]")
            .map { resolveUrl(it.attr("src")) }
            .filter { it.startsWith("http") }
            .distinct()

        // Filter out AnimeHeaven's 2.28 MB decoy clip and &bot / &error honeypot URLs
        val realUrls = rawSources.filter { src ->
            val isTrap = src.contains(decoyMarker) || src.contains("&bot") || src.contains("&error")
            val matchesKey = key.isBlank() || src.contains(key)
            !isTrap && matchesKey
        }.ifEmpty {
            rawSources.filter { src ->
                !src.contains(decoyMarker) && !src.contains("&bot") && !src.contains("&error")
            }
        }

        val playHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", "$baseUrl/")
            .build()

        return realUrls.mapIndexed { idx, mp4Url ->
            val label = if (realUrls.size == 1) {
                "AnimeHeaven - Sub (MP4)"
            } else {
                "AnimeHeaven - Sub Mirror ${idx + 1} (MP4)"
            }
            Video(mp4Url, label, mp4Url, headers = playHeaders)
        }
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
        TagFilter(),
    )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) :
        AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private class TagFilter : UriPartFilter(
        "Tag (when search is empty)",
        arrayOf(
            "All (Popular)" to "",
            "Action" to "Action",
            "Adventure" to "Adventure",
            "Comedy" to "Comedy",
            "Drama" to "Drama",
            "Fantasy" to "Fantasy",
            "Horror" to "Horror",
            "Magic" to "Magic",
            "Mecha" to "Mecha",
            "Music" to "Music",
            "Mystery" to "Mystery",
            "Psychological" to "Psychological",
            "Romance" to "Romance",
            "School" to "School",
            "Sci-Fi" to "Sci-Fi",
            "Seinen" to "Seinen",
            "Shoujo" to "Shoujo",
            "Shounen" to "Shounen",
            "Slice Of Life" to "Slice Of Life",
            "Sports" to "Sports",
            "Supernatural" to "Supernatural",
            "Thriller" to "Thriller",
            "Vampire" to "Vampire",
        ),
    )
}
