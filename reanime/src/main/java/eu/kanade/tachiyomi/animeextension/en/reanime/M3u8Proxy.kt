package eu.kanade.tachiyomi.animeextension.en.reanime

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tiny localhost-only HTTP proxy that decodes FlixCloud's XOR-obfuscated
 * `.m3u8` playlists into standard plaintext `#EXTM3U` while pointing all
 * media segments and AES-128 keys directly at the upstream HTTPS URLs.
 */
internal object M3u8Proxy {

    private const val MAX_ENTRIES = 64

    private data class StreamEntry(
        val pk: ByteArray,
        val headers: Headers,
        val allowedHost: String,
    )

    private val entries = LinkedHashMap<String, StreamEntry>(MAX_ENTRIES, 0.75f, true)

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val workers by lazy {
        Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "reanime-m3u8-worker").apply { isDaemon = true }
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    private val startLock = Any()

    private val uriAttrRegex = Regex("""URI="([^"]+)"""")

    fun register(masterUrl: String, pk: ByteArray, headers: Headers): String {
        ensureStarted()
        val parsed = masterUrl.toHttpUrlOrNull() ?: error("Invalid master URL")
        val id = UUID.randomUUID().toString().replace("-", "")
        synchronized(entries) {
            entries[id] = StreamEntry(pk.copyOf(), headers, parsed.host.lowercase())
            while (entries.size > MAX_ENTRIES) {
                val eldest = entries.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                }
            }
        }
        return proxyUrl(id, masterUrl)
    }

    private fun proxyUrl(id: String, targetUrl: String): String {
        val encoded = URLEncoder.encode(targetUrl, "UTF-8")
        return "http://127.0.0.1:$port/p/$id?u=$encoded"
    }

    private fun ensureStarted() {
        if (port > 0 && serverSocket?.isClosed == false) return
        synchronized(startLock) {
            if (port > 0 && serverSocket?.isClosed == false) return
            val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            Thread({
                while (!ss.isClosed) {
                    try {
                        val sock = ss.accept()
                        workers.execute { handleClient(sock) }
                    } catch (_: Exception) {
                        if (ss.isClosed) break
                    }
                }
            }, "reanime-m3u8-proxy").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            // Drain remaining request headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                send(sock, 400, "text/plain", ByteArray(0), true)
                return
            }
            val method = parts[0].uppercase()
            val headOnly = method == "HEAD"
            if (method != "GET" && !headOnly) {
                send(sock, 405, "text/plain", ByteArray(0), true)
                return
            }

            val fullPath = parts[1]
            val path = fullPath.substringBefore('?')
            val query = fullPath.substringAfter('?', "")
            if (!path.startsWith("/p/")) {
                send(sock, 404, "text/plain", ByteArray(0), headOnly)
                return
            }

            val id = path.removePrefix("/p/").substringBefore('/')
            val entry = synchronized(entries) { entries[id] }
            if (entry == null) {
                send(sock, 404, "text/plain", ByteArray(0), headOnly)
                return
            }

            val rawTarget = query.split('&')
                .firstOrNull { it.startsWith("u=") }
                ?.removePrefix("u=")
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                ?: run {
                    send(sock, 400, "text/plain", ByteArray(0), headOnly)
                    return
                }

            val targetHttp = rawTarget.toHttpUrlOrNull()
            if (targetHttp == null || targetHttp.scheme != "https" || !isAllowedHost(targetHttp.host, entry.allowedHost)) {
                send(sock, 403, "text/plain", ByteArray(0), headOnly)
                return
            }

            val req = Request.Builder().url(targetHttp).headers(entry.headers).build()
            val bodyText = try {
                httpClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        send(sock, res.code, "text/plain", ByteArray(0), headOnly)
                        return
                    }
                    res.body?.string().orEmpty()
                }
            } catch (_: Exception) {
                send(sock, 502, "text/plain", ByteArray(0), headOnly)
                return
            }

            val decoded = decodePlaylist(bodyText, entry.pk)
            if (!decoded.startsWith("#EXTM3U")) {
                send(sock, 502, "text/plain", ByteArray(0), headOnly)
                return
            }

            val rewritten = rewritePlaylist(decoded, targetHttp, id)
            send(sock, 200, "application/vnd.apple.mpegurl", rewritten.toByteArray(Charsets.UTF_8), headOnly)
        }
    }

    private fun isAllowedHost(host: String, allowedHost: String): Boolean {
        val h = host.lowercase()
        return h == allowedHost || h == "flixcloud.cc" || h.endsWith(".flixcloud.cc")
    }

    private fun decodePlaylist(raw: String, pk: ByteArray): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("#EXTM3U")) return trimmed
        val bytes = try {
            ReAnime.decodeBase64(trimmed)
        } catch (_: Exception) {
            return trimmed
        }
        if (pk.isEmpty()) return String(bytes, Charsets.UTF_8)
        for (i in bytes.indices) {
            bytes[i] = (bytes[i].toInt() xor (pk[i % pk.size].toInt() and 0xFF)).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun rewritePlaylist(playlist: String, baseHttp: okhttp3.HttpUrl, id: String): String {
        val sb = StringBuilder(playlist.length + 256)
        for (line in playlist.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val out = when {
                trimmed.startsWith("#") -> {
                    uriAttrRegex.replace(trimmed) { match ->
                        val orig = match.groupValues[1]
                        val resolved = baseHttp.resolve(orig)
                        if (resolved == null) {
                            match.value
                        } else if (resolved.encodedPath.lowercase().endsWith(".m3u8")) {
                            """URI="${proxyUrl(id, resolved.toString())}""""
                        } else {
                            """URI="$resolved""""
                        }
                    }
                }
                else -> {
                    val resolved = baseHttp.resolve(trimmed)
                    if (resolved == null) {
                        trimmed
                    } else if (resolved.encodedPath.lowercase().endsWith(".m3u8")) {
                        proxyUrl(id, resolved.toString())
                    } else {
                        resolved.toString()
                    }
                }
            }
            sb.append(out).append('\n')
        }
        return sb.toString()
    }

    private fun send(socket: Socket, status: Int, contentType: String, body: ByteArray, headOnly: Boolean) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Bad Gateway"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        if (!headOnly && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }
}
