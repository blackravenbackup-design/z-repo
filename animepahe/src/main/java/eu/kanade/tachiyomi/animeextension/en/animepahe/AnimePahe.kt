package eu.kanade.tachiyomi.animeextension.en.animepahe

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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AnimePahe : AnimeHttpSource() {

    override val name = "AnimePahe"

    override val baseUrl: String
        get() = DomainResolver.animepaheUrl()

    override val lang = "en"

    override val supportsLatest = false

    override val client: OkHttpClient
        get() = network.cloudflareClient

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
        coerceInputValues = true
    }

    private val dateFormat by lazy {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("$baseUrl/api?m=airing&page=$page", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        val data = runCatching { json.decodeFromString<PahePageDto<PaheAiringDto>>(body) }.getOrNull()
            ?: return AnimesPage(emptyList(), false)
        val hasNext = data.currentPage < data.lastPage
        val list = data.data.map { item ->
            SAnime.create().apply {
                title = item.title
                thumbnail_url = item.snapshot
                url = "/anime/${item.session}"
                artist = item.fansub
            }
        }
        return AnimesPage(list, hasNext)
    }

    override fun latestUpdatesRequest(page: Int): Request = popularAnimeRequest(page)

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return popularAnimeRequest(page)
        val url = "$baseUrl/api".toHttpUrl().newBuilder()
            .addQueryParameter("m", "search")
            .addQueryParameter("q", trimmed)
            .build()
        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        if (response.request.url.queryParameter("m") == "airing") {
            return popularAnimeParse(response)
        }
        val data = runCatching { json.decodeFromString<PaheSearchDto>(body) }.getOrNull()
            ?: return AnimesPage(emptyList(), false)
        val list = data.data.map { item ->
            SAnime.create().apply {
                title = item.title
                thumbnail_url = item.poster
                url = "/anime/${item.session}"
            }
        }
        return AnimesPage(list, false)
    }

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl${anime.url}"

    override fun animeDetailsRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = Jsoup.parse(response.body?.string().orEmpty(), response.request.url.toString())
        return SAnime.create().apply {
            title = doc.selectFirst("div.title-wrapper > h1 > span")?.text().orEmpty()
            author = doc.selectFirst("div.col-sm-4.anime-info p:contains(Studios:)")
                ?.text()?.replace("Studios: ", "")?.trim()
            thumbnail_url = doc.selectFirst("div.anime-poster a")?.attr("href")
            genre = doc.select("div.anime-genre ul li").joinToString { it.text() }
            description = doc.select("div.anime-summary").text()
            val statusText = doc.selectFirst("div.col-sm-4.anime-info p:contains(Status:) a")?.text()
            status = when {
                statusText?.contains("Airing", ignoreCase = true) == true -> SAnime.ONGOING
                statusText?.contains("Finished", ignoreCase = true) == true -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        val session = anime.url.removePrefix("/anime/").trim('/')
        return GET("$baseUrl/api?m=release&id=$session&sort=episode_desc&page=1", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val animeSession = response.request.url.queryParameter("id").orEmpty()
        val body = response.body?.string().orEmpty()
        val first = runCatching { json.decodeFromString<PahePageDto<PaheEpisodeDto>>(body) }.getOrNull()
            ?: return emptyList()

        val allEpisodes = mutableListOf<PaheEpisodeDto>()
        allEpisodes.addAll(first.data)

        // Fetch remaining pages if >1 page (capped at 10 pages for speed)
        val lastPage = minOf(first.lastPage, 10)
        for (p in 2..lastPage) {
            runCatching {
                fastClient.newCall(GET("$baseUrl/api?m=release&id=$animeSession&sort=episode_desc&page=$p", headers))
                    .execute().use { res ->
                        if (res.isSuccessful) {
                            val pageDto = json.decodeFromString<PahePageDto<PaheEpisodeDto>>(res.body?.string().orEmpty())
                            allEpisodes.addAll(pageDto.data)
                        }
                    }
            }
        }

        return allEpisodes.map { ep ->
            val epNum = ep.episode
            val epLabel = if (epNum % 1f == 0f) epNum.toInt().toString() else epNum.toString()
            SEpisode.create().apply {
                name = if (!ep.title.isNullOrBlank()) "Episode $epLabel: ${ep.title}" else "Episode $epLabel"
                episode_number = epNum
                url = "/play/$animeSession/${ep.session}"
                date_upload = parseDate(ep.createdAt)
            }
        }
    }

    // ============================ Video Links =============================

    override fun videoListRequest(episode: SEpisode): Request = GET("$baseUrl${episode.url}", headers)

    override fun videoListParse(response: Response): List<Video> {
        val referer = response.request.url.toString()
        val doc = Jsoup.parse(response.body?.string().orEmpty(), referer)
        val buttons = doc.select("div#resolutionMenu > button")
        if (buttons.isEmpty()) return emptyList()

        val futures = buttons.mapNotNull { btn ->
            val kwikUrl = btn.attr("data-src").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val resolution = btn.attr("data-resolution").ifBlank { "HD" }
            val audio = btn.attr("data-audio").uppercase()
            val fansub = btn.attr("data-fansub")
            val label = buildString {
                append("${resolution}p")
                if (audio.isNotBlank()) append(" [$audio]")
                if (fansub.isNotBlank()) append(" ($fansub)")
            }
            val resNum = resolution.toIntOrNull() ?: 0
            CompletableFuture.supplyAsync({
                resNum to resolveKwikHls(kwikUrl, referer, label)
            }, videoPool)
        }

        val resolved = mutableListOf<Pair<Int, Video>>()
        for (f in futures) {
            runCatching {
                val (resNum, video) = f.get(15, TimeUnit.SECONDS)
                if (video != null) resolved.add(resNum to video)
            }
        }

        return resolved.sortedByDescending { it.first }.map { it.second }
    }

    private fun resolveKwikHls(kwikUrl: String, referer: String, label: String): Video? {
        val reqHeaders = headers.newBuilder().set("Referer", referer).build()
        return runCatching {
            fastClient.newCall(GET(kwikUrl, reqHeaders)).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val finalUrl = res.request.url.toString()
                val doc = Jsoup.parse(res.body?.string().orEmpty(), finalUrl)
                val scriptData = doc.selectFirst("script:containsData(eval(function)")?.data() ?: return@use null
                val packed = "eval(function(" + scriptData.substringAfterLast("eval(function(")
                val unpacked = unpackPacker(packed) ?: return@use null
                val m3u8 = unpacked.substringAfter("const source='", "").substringBefore("';", "")
                    .ifBlank { unpacked.substringAfter("source=\\'", "").substringBefore("\\';", "") }
                if (!m3u8.startsWith("http")) return@use null
                val playHeaders = headers.newBuilder()
                    .set("Origin", "https://kwik.cx")
                    .set("Referer", finalUrl)
                    .build()
                Video(url = m3u8, quality = "AnimePahe - $label", videoUrl = m3u8, headers = playHeaders)
            }
        }.getOrNull()
    }

    // Minimal P.A.C.K.E.R unpacker for Kwik scripts
    private fun unpackPacker(script: String): String? {
        val match = Regex("""\}\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""").find(script) ?: return null
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        val symtab = match.groupValues[4].split('|')
        if (symtab.size < count) return null

        return Regex("""\b\w+\b""").replace(payload) { m ->
            val word = m.value
            val idx = word.toIntOrNull(radix)
            if (idx != null && idx in symtab.indices && symtab[idx].isNotEmpty()) symtab[idx] else word
        }
    }

    private fun parseDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching { dateFormat.parse(raw)?.time ?: 0L }.getOrDefault(0L)
    }

    @Serializable
    data class PahePageDto<T>(
        @SerialName("current_page") val currentPage: Int = 1,
        @SerialName("last_page") val lastPage: Int = 1,
        val data: List<T> = emptyList(),
    )

    @Serializable
    data class PaheAiringDto(
        val id: Int = 0,
        @SerialName("anime_title") val title: String = "",
        @SerialName("anime_session") val session: String = "",
        val snapshot: String? = null,
        val fansub: String? = null,
    )

    @Serializable
    data class PaheSearchDto(
        val data: List<PaheSearchItemDto> = emptyList(),
    )

    @Serializable
    data class PaheSearchItemDto(
        val title: String = "",
        val session: String = "",
        val poster: String? = null,
    )

    @Serializable
    data class PaheEpisodeDto(
        val episode: Float = 0f,
        val title: String? = null,
        val session: String = "",
        @SerialName("created_at") val createdAt: String? = null,
    )
}
