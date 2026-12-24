package eu.kanade.tachiyomi.animeextension.en.anikage

import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@Serializable
data class DomainsConfigDto(
    val anikage: List<String> = emptyList(),
    val anikageProxy: List<String> = emptyList(),
)

object DomainResolver {
    private const val DOMAINS_URL =
        "https://raw.githubusercontent.com/blackravenbackup-design/z-repo/main/domains.json"

    private const val DEFAULT_DOMAIN = "https://anikage.cc"
    private const val DEFAULT_PROXY = "https://og.bakayaro.live"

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
    private var currentUrl: String = DEFAULT_DOMAIN

    @Volatile
    private var currentProxyUrl: String = DEFAULT_PROXY

    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            quickClient.newCall(GET(DOMAINS_URL)).execute().use { res ->
                if (!res.isSuccessful) return@use
                val cfg = json.decodeFromString<DomainsConfigDto>(res.body?.string().orEmpty())
                val clean = cfg.anikage.map { it.trim().removeSuffix("/") }.filter { it.startsWith("http") }
                if (clean.isNotEmpty()) {
                    currentUrl = clean.first()
                }
                val cleanProxy = cfg.anikageProxy.map { it.trim().removeSuffix("/") }.filter { it.startsWith("http") }
                if (cleanProxy.isNotEmpty()) {
                    currentProxyUrl = cleanProxy.first()
                }
            }
        }
    }

    fun anikageUrl(): String = currentUrl

    fun proxyUrl(): String = currentProxyUrl
}
