package eu.kanade.tachiyomi.animeextension.en.circleftp

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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

class CircleFTP : AnimeHttpSource() {

    override val name = "CircleFTP"

    override val baseUrl = "http://new.circleftp.net"

    override val lang = "en"

    override val supportsLatest = true

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val isoDateFormat by lazy {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Accept", "application/json")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("${DomainResolver.apiUrl()}/posts?category=21&limit=30&page=$page", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        val data = runCatching { json.decodeFromString<CirclePostsDto>(body) }.getOrNull()
            ?: return AnimesPage(emptyList(), false)
        val hasNext = data.pagination.active < data.pagination.pages
        val list = data.posts.mapNotNull { it.toSAnime() }
        return AnimesPage(list, hasNext)
    }

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return GET("${DomainResolver.apiUrl()}/posts?limit=30&page=$page", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val builder = "${DomainResolver.apiUrl()}/posts".toHttpUrl().newBuilder()
            .addQueryParameter("limit", "30")
            .addQueryParameter("page", page.toString())

        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            builder.addQueryParameter("searchTerm", trimmed)
        }
        val cat = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.selectedValue().orEmpty()
        if (cat.isNotEmpty()) {
            builder.addQueryParameter("category", cat)
        }
        return GET(builder.build(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String {
        val id = anime.url.removePrefix("/posts/").trim('/')
        return "$baseUrl/content/$id"
    }

    override fun animeDetailsRequest(anime: SAnime): Request {
        val id = anime.url.removePrefix("/posts/").trim('/')
        return GET("${DomainResolver.apiUrl()}/posts/$id", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val post = json.decodeFromString<CirclePostDetailDto>(response.body?.string().orEmpty())
        return SAnime.create().apply {
            title = cleanTitle(post.name.ifBlank { post.title })
            thumbnail_url = coverUrl(post.image ?: post.imageSm)
            genre = post.categories.mapNotNull { it.name.takeIf(String::isNotBlank) }.joinToString(", ")
            description = buildString {
                if (!post.year.isNullOrBlank()) append("Year: ${post.year}\n")
                if (!post.quality.isNullOrBlank()) append("Quality: ${post.quality}\n")
                if (!post.tags.isNullOrBlank()) append("Tags: ${post.tags}")
            }.trim().ifBlank { null }
            status = if (post.type == "singleVideo") SAnime.COMPLETED else SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val post = json.decodeFromString<CirclePostDetailDto>(response.body?.string().orEmpty())
        val content = post.content ?: return emptyList()
        val uploadDate = parseDate(post.updatedAt ?: post.createdAt)
        val episodes = mutableListOf<SEpisode>()

        if (content is JsonPrimitive && content.isString) {
            val link = content.contentOrNull?.takeIf { it.startsWith("http") } ?: return emptyList()
            episodes.add(
                SEpisode.create().apply {
                    name = cleanTitle(post.name.ifBlank { post.title }).ifBlank { "Movie / Video" }
                    episode_number = 1f
                    url = link
                    date_upload = uploadDate
                },
            )
            return episodes
        }

        val seasonObjects: List<JsonObject> = when (content) {
            is JsonObject -> listOf(content)
            is JsonArray -> content.mapNotNull { it as? JsonObject }
            else -> emptyList()
        }

        var counter = 1
        for (seasonObj in seasonObjects) {
            val seasonName = seasonObj["seasonName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val epArray = runCatching { seasonObj["episodes"]?.jsonArray }.getOrNull() ?: continue
            for (epEl in epArray) {
                val epObj = epEl as? JsonObject ?: continue
                val link = epObj["link"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") } ?: continue
                val epTitle = epObj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    .ifBlank { if (seasonName.isNotBlank()) "$seasonName Episode $counter" else "Episode $counter" }
                val num = Regex("""[Ee](\d+)""").find(epTitle)?.groupValues?.getOrNull(1)?.toFloatOrNull()
                    ?: counter.toFloat()
                episodes.add(
                    SEpisode.create().apply {
                        name = cleanTitle(epTitle)
                        episode_number = num
                        url = link
                        date_upload = uploadDate
                    },
                )
                counter++
            }
        }

        return episodes.reversed()
    }

    // ============================ Video Links =============================

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val link = episode.url
        if (!link.startsWith("http")) return emptyList()
        val quality = Regex("""(\d{3,4}p)""").find(link)?.groupValues?.getOrNull(1) ?: "Direct"
        return listOf(
            Video(
                url = link,
                quality = "CircleFTP - $quality",
                videoUrl = link,
            ),
        )
    }

    override fun videoListRequest(episode: SEpisode): Request = GET(episode.url, headers)

    override fun videoListParse(response: Response): List<Video> = emptyList()

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
    )

    private class CategoryFilter : AnimeFilter.Select<String>(
        "Category",
        arrayOf(
            "All",
            "Anime Series",
            "Animation Movies",
            "Animation Dubbed Movies",
            "English Movies",
            "English & Foreign TV Series",
            "Dubbed TV Series & Shows",
            "Hindi Dubbed Movies",
        ),
    ) {
        private val catIds = arrayOf("", "21", "1", "20", "6", "9", "22", "7")
        fun selectedValue(): String = catIds[state]
    }

    // ============================== Helpers ===============================

    private fun CirclePostDto.toSAnime(): SAnime? {
        val display = cleanTitle(name.ifBlank { title })
        if (display.isBlank()) return null
        return SAnime.create().apply {
            title = display
            thumbnail_url = coverUrl(image ?: imageSm)
            url = "/posts/$id"
        }
    }

    private fun coverUrl(filename: String?): String? {
        if (filename.isNullOrBlank()) return null
        return if (filename.startsWith("http")) filename else "${DomainResolver.uploadsBase()}/$filename"
    }

    private fun cleanTitle(raw: String): String = raw
        .replace("& 038;", "&")
        .replace("&amp;", "&")
        .trim()

    private fun parseDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching {
            isoDateFormat.parse(raw.take(19))?.time ?: 0L
        }.getOrDefault(0L)
    }

    @Serializable
    data class CirclePostsDto(
        val posts: List<CirclePostDto> = emptyList(),
        val pagination: CirclePaginationDto = CirclePaginationDto(),
    )

    @Serializable
    data class CirclePaginationDto(
        val active: Int = 1,
        val pages: Int = 1,
    )

    @Serializable
    data class CirclePostDto(
        val id: Long = 0,
        val name: String = "",
        val title: String = "",
        val image: String? = null,
        val imageSm: String? = null,
    )

    @Serializable
    data class CirclePostDetailDto(
        val id: Long = 0,
        val name: String = "",
        val title: String = "",
        val type: String = "",
        val image: String? = null,
        val imageSm: String? = null,
        val year: String? = null,
        val quality: String? = null,
        val tags: String? = null,
        val createdAt: String? = null,
        val updatedAt: String? = null,
        val content: JsonElement? = null,
        val categories: List<CircleCategoryDto> = emptyList(),
    )

    @Serializable
    data class CircleCategoryDto(
        val name: String = "",
    )
}
