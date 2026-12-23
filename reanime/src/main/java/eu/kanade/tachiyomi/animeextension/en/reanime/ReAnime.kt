package eu.kanade.tachiyomi.animeextension.en.reanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
        val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val streamHeaders = Headers.Builder()
            .add("User-Agent", userAgent)
            .add("Origin", flixBase)
            .add("Referer", "$flixBase/")
            .build()

        // Group by embedId so v=2 acts as fallback for v=1 without duplicate Sub & Dub entries.
        val grouped = embeds.groupBy({ it.first }, { it.second })
        val futures = mutableListOf<CompletableFuture<Video?>>()

        for ((embedId, variants) in grouped) {
            val hasHardsub = 3 in variants
            val subDubVariants = variants.filter { it != 3 }.sorted()
            if (subDubVariants.isNotEmpty()) {
                futures.add(
                    CompletableFuture.supplyAsync({
                        for (v in subDubVariants) {
                            val resolved = runCatching {
                                resolveFlix(embedId, v, flixBase, userAgent, streamHeaders)
                            }.getOrNull()
                            if (resolved != null) return@supplyAsync resolved
                        }
                        null
                    }, videoPool),
                )
            }
            if (hasHardsub) {
                futures.add(
                    CompletableFuture.supplyAsync({
                        runCatching {
                            resolveFlix(embedId, 3, flixBase, userAgent, streamHeaders)
                        }.getOrNull()
                    }, videoPool),
                )
            }
        }

        val videos = mutableListOf<Video>()
        for (f in futures) {
            runCatching { f.get(20, TimeUnit.SECONDS)?.let { videos.add(it) } }
        }
        return videos
    }

    private fun resolveFlix(
        embedId: String,
        variant: Int,
        flixBase: String,
        userAgent: String,
        streamHeaders: Headers,
    ): Video? {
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
        val nodes = root["nodes"]?.jsonArray ?: return null
        val dataNode = nodes.lastOrNull { el ->
            (el as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "data"
        }?.jsonObject ?: return null
        val data = dataNode["data"]?.jsonArray ?: return null
        val slots = data.getOrNull(0)?.jsonObject ?: return null

        fun slot(obj: JsonObject, key: String): JsonElement? {
            val idx = (obj[key] as? JsonPrimitive)?.intOrNull ?: return null
            if (idx < 0 || idx >= data.size) return null
            return data[idx]
        }

        val seed = slot(slots, "obfuscation_seed")?.jsonPrimitive?.contentOrNull ?: return null
        val wPayloadB64 = slot(slots, "w_payload")?.jsonPrimitive?.contentOrNull ?: return null
        val obfData = slot(slots, "obfuscated_crypto_data")?.jsonObject ?: return null

        // Derive obfuscated field names from seed (matches player Yr(seed)).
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

        val container = slot(obfData, containerName)?.jsonObject ?: return null
        val array = slot(container, arrayName)?.jsonArray ?: return null
        val firstItem = (array.firstOrNull() as? JsonPrimitive)?.intOrNull?.let { data.getOrNull(it) }?.jsonObject
            ?: return null
        val obfObj = slot(firstItem, objectName)?.jsonObject ?: return null

        val frag1B64 = slot(obfObj, keyField)?.jsonPrimitive?.contentOrNull ?: return null
        val ivB64 = slot(obfObj, ivField)?.jsonPrimitive?.contentOrNull ?: return null
        val frag2B64 = slot(slots, keyFrag2Field)?.jsonPrimitive?.contentOrNull ?: return null
        val token = slot(slots, tokenField)?.jsonPrimitive?.contentOrNull ?: return null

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
        val encVidB64 = m3u8Obj[vidKey]?.jsonPrimitive?.contentOrNull ?: return null
        val frag3B64 = m3u8Obj[keyKey]?.jsonPrimitive?.contentOrNull ?: return null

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

        val tracks = parseSubtitles(data, slots)
        val audioType = slot(slots, "audio_type")?.jsonPrimitive?.contentOrNull.orEmpty()
        val titleHint = slot(slots, "video_title")?.jsonPrimitive?.contentOrNull.orEmpty()
        val resPart = Regex("""(\d{3,4}p)""").find(titleHint)?.groupValues?.getOrNull(1) ?: "HD"
        val typeLabel = when {
            variant == 3 -> "Hardsub"
            audioType.equals("dual", ignoreCase = true) -> "Sub & Dub"
            else -> "Sub"
        }

        return Video(
            url = proxyUrl,
            quality = "ReAnime - $typeLabel $resPart (Multi-Quality)",
            videoUrl = proxyUrl,
            headers = streamHeaders,
            subtitleTracks = tracks,
        )
    }

    private fun parseSubtitles(data: JsonArray, slots: JsonObject): List<Track> {
        val subsIdx = slots["subtitles"]?.jsonPrimitive?.intOrNull ?: return emptyList()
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

    /**
     * Pure-byte PBKDF2-HMAC-SHA256 avoiding PBEKeySpec CharArray UTF-8 mangling
     * on raw binary keys and working on Android API 21+.
     */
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
