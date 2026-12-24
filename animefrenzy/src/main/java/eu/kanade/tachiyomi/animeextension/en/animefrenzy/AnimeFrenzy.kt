package eu.kanade.tachiyomi.animeextension.en.animefrenzy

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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.Jsoup
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class AnimeFrenzy : AnimeHttpSource() {

    override val name = "AnimeFrenzy"

    override val baseUrl: String
        get() = DomainResolver.animefrenzyUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val anilistApi = "https://graphql.anilist.co"
    private val flixBase = "https://flixcloud.cc"
    private val megaPlayBase = "https://megaplay.buzz"

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val fastClient by lazy {
        client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val videoPool by lazy { Executors.newFixedThreadPool(4) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return anilistBrowseRequest(page, sort = "POPULARITY_DESC")
    }

    override fun popularAnimeParse(response: Response): AnimesPage = parseAnilistPage(response)

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        return anilistBrowseRequest(page, sort = "TRENDING_DESC")
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = parseAnilistPage(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val trimmed = query.trim()
        if (trimmed.isNotBlank()) {
            val url = "$baseUrl/api/anime/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", trimmed)
                .addQueryParameter("limit", "25")
                .addQueryParameter("sfw", "true")
                .build()
            return GET(url, headers)
        }

        var sort = "POPULARITY_DESC"
        var format: String? = null
        var status: String? = null
        var year: Int? = null
        val genres = mutableListOf<String>()

        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> sort = filter.toUriPart()
                is FormatFilter -> format = filter.toUriPart().takeIf { it.isNotBlank() }
                is StatusFilter -> status = filter.toUriPart().takeIf { it.isNotBlank() }
                is YearFilter -> year = filter.state.trim().toIntOrNull()?.takeIf { it in 1960..2030 }
                is GenreListFilter -> filter.state.forEach { if (it.state) genres.add(it.name) }
                else -> {}
            }
        }

        return anilistBrowseRequest(page, sort, format, status, year, genres)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val url = response.request.url.toString()
        if (url.startsWith(anilistApi)) {
            return parseAnilistPage(response)
        }

        val root = runCatching {
            json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        }.getOrNull() ?: return AnimesPage(emptyList(), false)

        val arr = root["data"] as? JsonArray ?: return AnimesPage(emptyList(), false)
        val items = arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val title = (obj["title_english"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: (obj["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val jpg = (obj["images"] as? JsonObject)?.get("jpg") as? JsonObject
            val cover = (jpg?.get("large_image_url") as? JsonPrimitive)?.contentOrNull
                ?: (jpg?.get("image_url") as? JsonPrimitive)?.contentOrNull
            SAnime.create().apply {
                this.url = id.toString()
                this.title = title
                thumbnail_url = cover
            }
        }
        return AnimesPage(items, false)
    }

    private fun anilistBrowseRequest(
        page: Int,
        sort: String,
        format: String? = null,
        status: String? = null,
        year: Int? = null,
        genres: List<String> = emptyList(),
    ): Request {
        val query = """
            query (${'$'}page: Int, ${'$'}sort: [MediaSort], ${'$'}format: MediaFormat, ${'$'}status: MediaStatus, ${'$'}seasonYear: Int, ${'$'}genreIn: [String]) {
              Page(page: ${'$'}page, perPage: 25) {
                pageInfo { hasNextPage }
                media(type: ANIME, isAdult: false, sort: ${'$'}sort, format: ${'$'}format, status: ${'$'}status, seasonYear: ${'$'}seasonYear, genre_in: ${'$'}genreIn) {
                  id
                  title { english romaji }
                  coverImage { extraLarge large }
                }
              }
            }
        """.trimIndent()

        val vars = buildJsonObject {
            put("page", page)
            put("sort", buildJsonArray { add(JsonPrimitive(sort)) })
            if (format != null) put("format", format)
            if (status != null) put("status", status)
            if (year != null) put("seasonYear", year)
            if (genres.isNotEmpty()) put("genreIn", buildJsonArray { genres.forEach { add(JsonPrimitive(it)) } })
        }

        val payload = buildJsonObject {
            put("query", query)
            put("variables", vars)
        }.toString()

        val reqHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Accept", "application/json")
            .build()

        return Request.Builder()
            .url(anilistApi)
            .headers(reqHeaders)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
    }

    private fun parseAnilistPage(response: Response): AnimesPage {
        val root = runCatching {
            json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        }.getOrNull() ?: return AnimesPage(emptyList(), false)

        val pageObj = (root["data"] as? JsonObject)?.get("Page") as? JsonObject
            ?: return AnimesPage(emptyList(), false)
        val hasNext = ((pageObj["pageInfo"] as? JsonObject)?.get("hasNextPage") as? JsonPrimitive)?.booleanOrNull ?: false
        val mediaArr = pageObj["media"] as? JsonArray ?: return AnimesPage(emptyList(), false)

        val items = mediaArr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val titleObj = obj["title"] as? JsonObject
            val title = (titleObj?.get("english") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: (titleObj?.get("romaji") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val coverObj = obj["coverImage"] as? JsonObject
            val cover = (coverObj?.get("extraLarge") as? JsonPrimitive)?.contentOrNull
                ?: (coverObj?.get("large") as? JsonPrimitive)?.contentOrNull
            SAnime.create().apply {
                url = id.toString()
                this.title = title
                thumbnail_url = cover
            }
        }
        return AnimesPage(items, hasNext)
    }

    // ============================== Details ===============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        val id = extractId(anime.url)
        val query = """
            query (${'$'}id: Int) {
              Media(id: ${'$'}id, type: ANIME) {
                id
                title { english romaji }
                description(asHtml: false)
                status
                genres
                coverImage { extraLarge large }
              }
            }
        """.trimIndent()

        val payload = buildJsonObject {
            put("query", query)
            put("variables", buildJsonObject { put("id", id) })
        }.toString()

        val reqHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Accept", "application/json")
            .build()

        return Request.Builder()
            .url(anilistApi)
            .headers(reqHeaders)
            .post(payload.toRequestBody(jsonMediaType))
            .build()
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val root = runCatching {
            json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        }.getOrNull() ?: return SAnime.create()
        val media = (root["data"] as? JsonObject)?.get("Media") as? JsonObject ?: return SAnime.create()

        val id = (media["id"] as? JsonPrimitive)?.intOrNull ?: 0
        val titleObj = media["title"] as? JsonObject
        val title = (titleObj?.get("english") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (titleObj?.get("romaji") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "Unknown"
        val rawDesc = (media["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val cleanDesc = if (rawDesc.isNotBlank()) Jsoup.parse(rawDesc).text() else ""
        val genres = (media["genres"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        val coverObj = media["coverImage"] as? JsonObject
        val cover = (coverObj?.get("extraLarge") as? JsonPrimitive)?.contentOrNull
            ?: (coverObj?.get("large") as? JsonPrimitive)?.contentOrNull
        val statusStr = (media["status"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val parsedStatus = when (statusStr.uppercase(Locale.US)) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        return SAnime.create().apply {
            url = id.toString()
            this.title = title
            thumbnail_url = cover
            description = cleanDesc
            genre = genres.joinToString(", ")
            status = parsedStatus
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val id = extractId(anime.url)
        return GET("$baseUrl/api/meta-episodes/$id", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val id = response.request.url.pathSegments.lastOrNull()?.toIntOrNull() ?: 0
        val root = runCatching {
            json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        }.getOrNull() ?: return emptyList()

        val epsObj = root["episodes"] as? JsonObject ?: return emptyList()
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val episodes = epsObj.entries.mapNotNull { (key, value) ->
            val obj = value as? JsonObject ?: return@mapNotNull null
            val num = (obj["episodeNumber"] as? JsonPrimitive)?.intOrNull
                ?: key.toIntOrNull()
                ?: return@mapNotNull null
            val titleObj = obj["title"] as? JsonObject
            val epTitle = (titleObj?.get("en") as? JsonPrimitive)?.contentOrNull?.trim()
                ?: (titleObj?.get("x-jat") as? JsonPrimitive)?.contentOrNull?.trim()
            val airDate = (obj["airDate"] as? JsonPrimitive)?.contentOrNull

            SEpisode.create().apply {
                url = "$id|$num"
                episode_number = num.toFloat()
                name = if (epTitle.isNullOrBlank()) "Episode $num" else "Episode $num: $epTitle"
                date_upload = runCatching {
                    if (!airDate.isNullOrBlank()) df.parse(airDate.take(10))?.time ?: 0L else 0L
                }.getOrDefault(0L)
            }
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    // =============================== Videos ===============================

    override fun videoListRequest(episode: SEpisode): Request {
        DomainResolver.ensureLoaded()
        val parts = episode.url.split("|")
        val id = parts.getOrNull(0).orEmpty()
        val ep = parts.getOrNull(1).orEmpty()
        val reqHeaders = headersBuilder().set("Referer", "$baseUrl/watch/$id/$ep").build()
        return GET("$baseUrl/api/servers?id=$id&ep=$ep", reqHeaders)
    }

    override fun videoListParse(response: Response): List<Video> {
        val reqUrl = response.request.url
        val id = reqUrl.queryParameter("id").orEmpty()
        val ep = reqUrl.queryParameter("ep").orEmpty()

        val root = runCatching {
            json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject
        }.getOrNull()
        val serversArr = root?.get("servers") as? JsonArray

        val futures = mutableListOf<CompletableFuture<List<Video>>>()

        // Primary: FlixCloud embeds from AnimeFrenzy /api/servers
        if (serversArr != null) {
            val embedIdPattern = Regex("""/e/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
            val variantPattern = Regex("""[?&]v=(\d+)""")
            val embeds = serversArr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val link = (obj["dataLink"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                val embedId = embedIdPattern.find(link)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
                val variant = variantPattern.find(link)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                embedId to variant
            }.distinct()

            val streamHeaders = Headers.Builder()
                .add("User-Agent", userAgent)
                .add("Origin", flixBase)
                .add("Referer", "$flixBase/")
                .build()

            val grouped = embeds.groupBy({ it.first }, { it.second })
            for ((embedId, variants) in grouped) {
                val hasHardsub = 3 in variants
                val subDubVariants = variants.filter { it != 3 }.sorted()
                if (subDubVariants.isNotEmpty()) {
                    futures.add(
                        CompletableFuture.supplyAsync({
                            for (v in subDubVariants) {
                                val resolved = runCatching {
                                    resolveFlix(embedId, v, streamHeaders)
                                }.getOrNull()
                                if (resolved != null) return@supplyAsync listOf(resolved)
                            }
                            emptyList()
                        }, videoPool),
                    )
                }
                if (hasHardsub) {
                    futures.add(
                        CompletableFuture.supplyAsync({
                            runCatching {
                                resolveFlix(embedId, 3, streamHeaders)?.let { listOf(it) } ?: emptyList()
                            }.getOrDefault(emptyList())
                        }, videoPool),
                    )
                }
            }
        }

        // Backup: MegaPlay (Sub & Dub)
        if (id.isNotBlank() && ep.isNotBlank()) {
            for (audio in listOf("sub", "dub")) {
                val audioLabel = if (audio == "dub") "Dub" else "Sub"
                val embedUrl = "$megaPlayBase/stream/ani/$id/$ep/$audio"
                futures.add(
                    CompletableFuture.supplyAsync({
                        runCatching {
                            resolveMegaPlay(embedUrl, "$baseUrl/", "AnimeFrenzy - MegaPlay ($audioLabel)")
                        }.getOrDefault(emptyList())
                    }, videoPool),
                )
            }
        }

        val videos = mutableListOf<Video>()
        for (f in futures) {
            runCatching { videos.addAll(f.get(20, TimeUnit.SECONDS)) }
        }
        return videos
    }

    // ============================= FlixCloud ==============================

    private fun resolveFlix(embedId: String, variant: Int, streamHeaders: Headers): Video? {
        val embedHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", "$baseUrl/")
            .add("Origin", baseUrl)
            .build()

        val pageJson = fastClient.newCall(
            GET("$flixBase/e/$embedId/__data.json?v=$variant", embedHeaders),
        ).execute().use { res ->
            if (res.isSuccessful) res.body?.string().orEmpty() else null
        } ?: return null

        val root = json.parseToJsonElement(pageJson).jsonObject
        val nodes = root["nodes"] as? JsonArray ?: return null
        val dataNode = nodes.lastOrNull { el ->
            ((el as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "data"
        } as? JsonObject ?: return null
        val data = dataNode["data"] as? JsonArray ?: return null
        val slots = data.getOrNull(0) as? JsonObject ?: return null

        fun slot(obj: JsonObject, key: String): JsonElement? {
            val idx = (obj[key] as? JsonPrimitive)?.intOrNull ?: return null
            if (idx < 0 || idx >= data.size) return null
            return data[idx]
        }

        val seed = (slot(slots, "obfuscation_seed") as? JsonPrimitive)?.contentOrNull ?: return null
        val wPayloadB64 = (slot(slots, "w_payload") as? JsonPrimitive)?.contentOrNull ?: return null
        val obfData = slot(slots, "obfuscated_crypto_data") as? JsonObject ?: return null

        var eHash = seed
        repeat(3) { i -> eHash = sha256Hex(eHash + i) }
        var rHash = eHash
        repeat(3) { i -> rHash = sha256Hex(rHash + i) }

        val keyField = "kf_${eHash.substring(8, 16)}"
        val ivField = "ivf_${eHash.substring(16, 24)}"
        val containerName = "cd_${eHash.substring(24, 32)}"
        val arrayName = "ad_${eHash.substring(32, 40)}"
        val objectName = "od_${eHash.substring(40, 48)}"
        val tokenField = "${eHash.substring(48, 64)}_${eHash.substring(56, 64)}"
        val keyFrag2Field = "${rHash.substring(0, 16)}_${rHash.substring(16, 24)}"

        val container = slot(obfData, containerName) as? JsonObject ?: return null
        val array = slot(container, arrayName) as? JsonArray ?: return null
        val firstItem = (array.firstOrNull() as? JsonPrimitive)?.intOrNull?.let { data.getOrNull(it) } as? JsonObject
            ?: return null
        val obfObj = slot(firstItem, objectName) as? JsonObject ?: return null

        val frag1B64 = (slot(obfObj, keyField) as? JsonPrimitive)?.contentOrNull ?: return null
        val ivB64 = (slot(obfObj, ivField) as? JsonPrimitive)?.contentOrNull ?: return null
        val frag2B64 = (slot(slots, keyFrag2Field) as? JsonPrimitive)?.contentOrNull ?: return null
        val token = (slot(slots, tokenField) as? JsonPrimitive)?.contentOrNull ?: return null

        val tokenHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Referer", "$flixBase/e/$embedId?v=$variant")
            .build()

        val m3u8Json = fastClient.newCall(
            GET("$flixBase/api/m3u8/$token", tokenHeaders),
        ).execute().use { res ->
            if (res.isSuccessful) res.body?.string().orEmpty() else null
        } ?: return null

        val m3u8Obj = json.parseToJsonElement(m3u8Json).jsonObject
        val vidKey = sha256Hex("${token}vid").substring(0, 10)
        val keyKey = sha256Hex("${token}key").substring(0, 10)
        val encVidB64 = (m3u8Obj[vidKey] as? JsonPrimitive)?.contentOrNull ?: return null
        val frag3B64 = (m3u8Obj[keyKey] as? JsonPrimitive)?.contentOrNull ?: return null

        val seedInt = seed.substring(0, 8).toLong(16).toInt()
        val mixedResult = MiniWasm.run(
            wasmBytes = decodeBase64(wPayloadB64),
            frag1 = decodeBase64(frag1B64),
            frag2 = decodeBase64(frag2B64),
            frag3 = decodeBase64(frag3B64),
            seed = seedInt,
        )

        val seedBytes = seed.toByteArray(Charsets.UTF_8)
        val derived = pbkdf2HmacSha256(mixedResult.mixed, seedBytes, 1000, 32)
        for (i in derived.indices) {
            derived[i] = (derived[i].toInt() xor (seedBytes[i % seedBytes.size].toInt() and 0xFF)).toByte()
        }
        val aesKey = MessageDigest.getInstance("SHA-256").digest(derived)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(aesKey, "AES"),
            IvParameterSpec(decodeBase64(ivB64)),
        )
        val masterUrl = String(cipher.doFinal(decodeBase64(encVidB64)), Charsets.UTF_8).trim()
        if (!masterUrl.startsWith("https://")) return null

        val proxyUrl = M3u8Proxy.register(masterUrl, mixedResult.playlistKey, streamHeaders)
        val tracks = parseFlixSubtitles(data, slots)
        val audioType = (slot(slots, "audio_type") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val titleHint = (slot(slots, "video_title") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val resPart = Regex("""(\d{3,4}p)""").find(titleHint)?.groupValues?.getOrNull(1) ?: "HD"
        val typeLabel = when {
            variant == 3 -> "Hardsub"
            audioType.equals("dual", ignoreCase = true) -> "Sub & Dub"
            else -> "Sub"
        }

        return Video(
            url = proxyUrl,
            quality = "AnimeFrenzy - FlixCloud ($typeLabel) $resPart",
            videoUrl = proxyUrl,
            headers = streamHeaders,
            subtitleTracks = tracks,
        )
    }

    private fun parseFlixSubtitles(data: JsonArray, slots: JsonObject): List<Track> {
        val subsIdx = (slots["subtitles"] as? JsonPrimitive)?.intOrNull ?: return emptyList()
        val subsArr = data.getOrNull(subsIdx) as? JsonArray ?: return emptyList()

        data class SubItem(val track: Track, val isDefault: Boolean, val isEnglish: Boolean)

        fun resolveStr(obj: JsonObject, key: String): String? {
            val idx = (obj[key] as? JsonPrimitive)?.intOrNull ?: return null
            if (idx < 0 || idx >= data.size) return null
            return (data[idx] as? JsonPrimitive)?.contentOrNull
        }

        fun resolveBool(obj: JsonObject, key: String): Boolean {
            val idx = (obj[key] as? JsonPrimitive)?.intOrNull ?: return false
            if (idx < 0 || idx >= data.size) return false
            return (data[idx] as? JsonPrimitive)?.booleanOrNull == true
        }

        return subsArr.mapNotNull { el ->
            val idx = (el as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val obj = data.getOrNull(idx) as? JsonObject ?: return@mapNotNull null
            val url = resolveStr(obj, "url")?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val label = resolveStr(obj, "language")?.takeIf { it.isNotBlank() } ?: "Subtitle"
            val isDefault = resolveBool(obj, "default")
            val isEnglish = label.contains("english", ignoreCase = true)
            SubItem(Track(url, label), isDefault, isEnglish)
        }.sortedWith(
            compareByDescending<SubItem> { it.isDefault }
                .thenByDescending { it.isEnglish },
        ).map { it.track }
    }

    // ============================== MegaPlay ==============================

    private fun resolveMegaPlay(embedUrl: String, referer: String, label: String): List<Video> {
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
            ?: return emptyList()

        val audioType = if (embedUrl.endsWith("/dub")) "dub" else "sub"
        val ajaxH = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Accept", "*/*")
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Origin", megaPlayBase)
            .add("Referer", embedUrl)
            .build()

        for (endpoint in listOf("getSourcesNew", "getSources")) {
            val rootObj = runCatching {
                fastClient.newCall(GET("$megaPlayBase/stream/$endpoint?id=$streamId&type=$audioType", ajaxH)).execute().use { res ->
                    if (res.isSuccessful) json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject else null
                }
            }.getOrNull() ?: continue

            val m3u8 = extractMegaPlayUrl(rootObj) ?: continue
            val tracks = parseMegaPlaySubtitles(rootObj)
            val playHeaders = Headers.Builder()
                .add("User-Agent", userAgent)
                .add("Referer", "$megaPlayBase/")
                .build()
            return resolveM3u8Variants(m3u8, label, playHeaders, tracks)
        }
        return emptyList()
    }

    private fun extractMegaPlayUrl(root: JsonObject): String? {
        val sources = root["sources"]
        val plain = when (sources) {
            is JsonObject -> (sources["file"] as? JsonPrimitive)?.contentOrNull
            is JsonArray -> ((sources.firstOrNull() as? JsonObject)?.get("file") as? JsonPrimitive)?.contentOrNull
            else -> null
        }
        if (!plain.isNullOrBlank()) return plain

        val enc = (root["enc"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        return decryptMegaPlay(enc)
    }

    private fun decryptMegaPlay(enc: String): String? {
        val fallbackKey = "i?LMTAx0Q6,:}50U"
        val fallbackIv = "W0;27ToaUpl_P%'c"

        fun tryDecrypt(keySeed: String, ivSeed: String): String? {
            val plain = runCatching {
                val cipherBytes = decodeBase64(enc)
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

        tryDecrypt(fallbackKey, fallbackIv)?.let { return it }

        val dynamic = runCatching {
            fastClient.newCall(GET("$megaPlayBase/lib/newclient.min.js")).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val js = res.body?.string().orEmpty()
                Regex("""[A-Za-z]\w*="([^"]{16})",[A-Za-z]\w*="([^"]{16})"""").find(js)?.let {
                    it.groupValues[1] to it.groupValues[2]
                }
            }
        }.getOrNull() ?: return null

        return tryDecrypt(dynamic.first, dynamic.second)
    }

    private fun parseMegaPlaySubtitles(root: JsonObject): List<Track> {
        val tracks = root["tracks"] as? JsonArray ?: return emptyList()
        return tracks.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (kind != "captions" && kind != "subtitles") return@mapNotNull null
            val file = (obj["file"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val label = (obj["label"] as? JsonPrimitive)?.contentOrNull ?: "English"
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

    // ============================== Helpers ===============================

    private fun extractId(url: String): Int =
        Regex("""(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val chars = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }

    private fun pbkdf2HmacSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hashLen = mac.macLength
        val blocks = (keyLength + hashLen - 1) / hashLen
        val out = ByteArray(blocks * hashLen)
        val blockIdx = ByteArray(4)

        for (b in 1..blocks) {
            blockIdx[0] = (b ushr 24).toByte()
            blockIdx[1] = (b ushr 16).toByte()
            blockIdx[2] = (b ushr 8).toByte()
            blockIdx[3] = b.toByte()

            mac.reset()
            mac.update(salt)
            mac.update(blockIdx)
            var u = mac.doFinal()
            val t = u.copyOf()

            for (i in 1 until iterations) {
                mac.reset()
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, out, (b - 1) * hashLen, hashLen)
        }
        return out.copyOf(keyLength)
    }

    companion object {
        private val B64_TABLE = IntArray(128) { -1 }.apply {
            for (c in 'A'..'Z') this[c.code] = c - 'A'
            for (c in 'a'..'z') this[c.code] = c - 'a' + 26
            for (c in '0'..'9') this[c.code] = c - '0' + 52
            this['+'.code] = 62
            this['/'.code] = 63
            this['-'.code] = 62
            this['_'.code] = 63
        }

        internal fun decodeBase64(input: String): ByteArray {
            val clean = input.trim()
            val out = ByteArray((clean.length * 3) / 4 + 3)
            var outPos = 0
            var buf = 0
            var bits = 0
            for (ch in clean) {
                val code = ch.code
                if (code >= 128) continue
                if (ch == '=') break
                val v = B64_TABLE[code]
                if (v < 0) continue
                buf = (buf shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out[outPos++] = ((buf ushr bits) and 0xFF).toByte()
                }
            }
            return out.copyOf(outPos)
        }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        FormatFilter(),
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
            "Trending" to "TRENDING_DESC",
            "Top Rated" to "SCORE_DESC",
            "Favorites" to "FAVOURITES_DESC",
            "Newest" to "START_DATE_DESC",
        ),
    )

    private class FormatFilter : UriPartFilter(
        "Format",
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
            "Releasing" to "RELEASING",
            "Finished" to "FINISHED",
            "Not Yet Released" to "NOT_YET_RELEASED",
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
