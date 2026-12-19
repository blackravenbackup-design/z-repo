package eu.kanade.tachiyomi.animeextension.en.circleftp

import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@Serializable
data class DomainsConfigDto(
    val circleftp: List<String> = emptyList(),
)

object DomainResolver {
    private const val DOMAINS_URL =
        "https://raw.githubusercontent.com/blackravenbackup-design/z-repo/main/domains.json"

    private const val DEFAULT_API = "http://new.circleftp.net:5000/api"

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
    private var currentApi: String = DEFAULT_API

    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            quickClient.newCall(GET(DOMAINS_URL)).execute().use { res ->
                if (!res.isSuccessful) return@use
                val cfg = json.decodeFromString<DomainsConfigDto>(res.body?.string().orEmpty())
                val clean = cfg.circleftp.map { it.trim().removeSuffix("/") }.filter { it.startsWith("http") }
                if (clean.isNotEmpty()) {
                    currentApi = clean.first()
                }
            }
        }
    }

    fun apiUrl(): String = currentApi

    fun uploadsBase(): String = currentApi.removeSuffix("/api") + "/uploads"
}
