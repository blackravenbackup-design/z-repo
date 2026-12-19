package eu.kanade.tachiyomi.animeextension.en.animepahe

import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@Serializable
data class DomainsConfigDto(
    val animepahe: List<String> = emptyList(),
)

object DomainResolver {
    private const val DOMAINS_URL =
        "https://raw.githubusercontent.com/blackravenbackup-design/z-repo/main/domains.json"

    private val defaultDomains = listOf(
        "https://animepahe.pw",
        "https://animepahe.com",
        "https://animepahe.org",
        "https://animepahe.si",
    )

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
    private var currentUrl: String = defaultDomains.first()

    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            quickClient.newCall(GET(DOMAINS_URL)).execute().use { res ->
                if (!res.isSuccessful) return@use
                val cfg = json.decodeFromString<DomainsConfigDto>(res.body?.string().orEmpty())
                val clean = cfg.animepahe.map { it.trim().removeSuffix("/") }.filter { it.startsWith("http") }
                if (clean.isNotEmpty()) {
                    currentUrl = clean.first()
                }
            }
        }
    }

    fun animepaheUrl(): String = currentUrl
}
