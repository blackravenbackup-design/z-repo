package eu.kanade.tachiyomi.animeextension.en.reanime

import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@Serializable
data class DomainsConfigDto(
    val anipm: List<String> = emptyList(),
    val reanime: List<String> = emptyList(),
)

object DomainResolver {
    private const val DOMAINS_URL =
        "https://raw.githubusercontent.com/blackravenbackup-design/z-repo/main/domains.json"

    private val defaultAnipm = listOf("https://anipm.pk", "https://ani.pm", "https://anipm.cfd", "https://anipm.lat")
    private val defaultReanime = listOf("https://reanime.cz", "https://reanime.wtf", "https://reanime.bz")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val quickClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var loaded = false

    @Volatile
    private var anipmList: List<String> = defaultAnipm

    @Volatile
    private var reanimeList: List<String> = defaultReanime

    @Volatile
    private var currentAnipm: String = defaultAnipm.first()

    @Volatile
    private var currentReanime: String = defaultReanime.first()

    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            quickClient.newCall(GET(DOMAINS_URL)).execute().use { res ->
                if (!res.isSuccessful) return@use
                val cfg = json.decodeFromString<DomainsConfigDto>(res.body?.string().orEmpty())
                val cleanAnipm = cfg.anipm.map { it.trim().removeSuffix("/") }.filter { it.startsWith("http") }
                val cleanReanime = cfg.reanime.map { it.trim().removeSuffix("/") }.filter { it.startsWith("http") }
                if (cleanAnipm.isNotEmpty()) {
                    anipmList = cleanAnipm
                    currentAnipm = cleanAnipm.first()
                }
                if (cleanReanime.isNotEmpty()) {
                    reanimeList = cleanReanime
                    currentReanime = cleanReanime.first()
                }
            }
        }
    }

    fun anipmUrl(): String = currentAnipm

    fun reanimeUrl(): String = currentReanime

    fun anipmFallbacks(): List<String> = (listOf(currentAnipm) + anipmList + defaultAnipm).distinct()

    fun reanimeFallbacks(): List<String> = (listOf(currentReanime) + reanimeList + defaultReanime).distinct()

    fun setAnipmUrl(url: String) {
        currentAnipm = url.removeSuffix("/")
    }

    fun setReanimeUrl(url: String) {
        currentReanime = url.removeSuffix("/")
    }
}
