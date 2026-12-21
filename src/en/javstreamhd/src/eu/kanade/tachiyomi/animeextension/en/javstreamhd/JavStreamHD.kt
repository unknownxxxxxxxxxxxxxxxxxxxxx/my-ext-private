package eu.kanade.tachiyomi.animeextension.en.javstreamhd

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors

@Source
class JavStreamHD(
    override val lang: String,
    override val id: Long,
) : AniSource() {

    override val name = "JavStream HD"
    override val baseUrl = "https://javstreamhd.com"
    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36",
        )

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val url = if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/"
        client.newCall(GET(url, headers)).execute().use { parseVideoList(it) }
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val url = if (query.isNotBlank()) {
            "$baseUrl/?q=${URLEncoder.encode(query, "UTF-8")}"
        } else {
            if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/"
        }
        client.newCall(GET(url, headers)).execute().use { parseVideoList(it) }
    }

    private fun parseVideoList(response: Response): AnimesPage {
        val html = response.bodyString()
        val document = Jsoup.parse(html, baseUrl)
        val cards = document.select("article.video-card")

        val animeList = cards.mapNotNull { card -> parseVideoCard(card) }
        val hasNextPage = document.selectFirst("link[rel=next], a:contains(Next)") != null

        return AnimesPage(animeList, hasNextPage)
    }

    private fun parseVideoCard(card: Element): SAnime? {
        val code = card.attr("data-code").ifBlank { card.selectFirst("h2")?.text() } ?: return null
        val embedUrl = card.attr("data-embed").ifBlank {
            card.selectFirst("button.lite-player")?.attr("data-embed")
        } ?: return null

        val coverFile = card.attr("data-cover")
        val actress = card.selectFirst("a.video-profile")?.text().orEmpty()
        val series = card.attr("data-series")
        val tags = card.select("button.tag-pill").joinToString(", ") { it.attr("data-tag") }

        return SAnime.create().apply {
            title = if (actress.isNotBlank()) "$code - $actress" else code
            thumbnail_url = if (coverFile.isNotBlank()) "$baseUrl/covers/$coverFile" else null
            url = embedUrl
            author = actress
            genre = listOfNotNull(series.ifBlank { null }, tags.ifBlank { null }).joinToString(", ")
            description = buildString {
                append("Code: $code\n")
                if (series.isNotBlank()) append("Series: $series\n")
                if (actress.isNotBlank()) append("Actress: $actress\n")
                if (tags.isNotBlank()) append("Tags: $tags")
            }
            status = SAnime.COMPLETED
            initialized = true
        }
    }

    // =========================== Details & Episodes ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        val episodeList = if (fetchEpisodes) {
            listOf(
                SEpisode.create().apply {
                    name = "Full Video (HD)"
                    url = anime.url
                    episode_number = 1f
                },
            )
        } else {
            episodes
        }

        SAnimeUpdate(
            anime = anime,
            episodes = episodeList,
        )
    }

    // ============================ Hoster & Video =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterName = "LuluStream",
            hosterUrl = episode.url,
        ),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val embedHeaders = headersBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()

        val (finalEmbedUrl, body) = client.newCall(GET(hoster.hosterUrl, embedHeaders)).execute().use { resp ->
            resp.request.url.toString() to resp.bodyString()
        }

        val embedOrigin = runCatching {
            val uri = URI(finalEmbedUrl)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault("https://luplaylu.com")
        val embedHost = "$embedOrigin/"

        val packedRegex = Regex("""eval\(function\(p,a,c,k,e,d\).*?\.split\('\|'\)\)\)""", RegexOption.DOT_MATCHES_ALL)
        val packedScript = packedRegex.find(body)?.value ?: return@withContext emptyList()

        val unpacked = unpackJs(packedScript) ?: return@withContext emptyList()

        val m3u8Regex = Regex("""file\s*:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""")
        val m3u8Url = m3u8Regex.find(unpacked)?.groupValues?.get(1) ?: return@withContext emptyList()

        val proxyUrl = LocalHlsProxy.buildProxyUrl(
            targetUrl = m3u8Url,
            referer = embedHost,
            origin = embedOrigin,
            userAgent = headers["User-Agent"].orEmpty(),
        )

        listOf(
            Video(
                url = proxyUrl,
                quality = "LuluStream - Auto (HD Proxy)",
                videoUrl = proxyUrl,
            ),
        )
    }

    // ============================= Utilities ==============================

    private fun unpackJs(packed: String): String? {
        val match = Regex("""\}\('(.*)',\s*(\d+),\s*(\d+),\s*'([^']*)'\.split\('\|'\)""").find(packed)
            ?: return null

        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: 36
        val symtab = match.groupValues[4].split("|")

        return Regex("""\b\w+\b""").replace(payload) { m ->
            val word = m.value
            val index = word.toIntOrNull(radix)
            if (index != null && index in symtab.indices && symtab[index].isNotEmpty()) {
                symtab[index]
            } else {
                word
            }
        }
    }

    // =========================== Local HLS Proxy ============================

    private object LocalHlsProxy {
        private var serverSocket: ServerSocket? = null
        private var port: Int = 0
        private val proxyClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        private val executor = Executors.newCachedThreadPool()

        @Synchronized
        fun ensureStarted(): Int {
            if (serverSocket != null && !serverSocket!!.isClosed) {
                return port
            }
            val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = server
            port = server.localPort

            Thread {
                while (!server.isClosed) {
                    try {
                        val socket = server.accept()
                        executor.execute { handleClient(socket) }
                    } catch (_: Exception) {
                        break
                    }
                }
            }.apply {
                isDaemon = true
                name = "JavStreamHD-LocalProxy"
                start()
            }
            return port
        }

        fun buildProxyUrl(
            targetUrl: String,
            referer: String,
            origin: String,
            userAgent: String,
        ): String {
            val p = ensureStarted()
            val cleanPath = targetUrl.substringBefore("?").lowercase()
            val suffix = when {
                cleanPath.endsWith(".m3u8") -> "playlist.m3u8"
                cleanPath.endsWith(".key") -> "encryption.key"
                cleanPath.endsWith(".ts") -> "segment.ts"
                else -> "proxy"
            }
            val encUrl = URLEncoder.encode(targetUrl, "UTF-8")
            val encRef = URLEncoder.encode(referer, "UTF-8")
            val encOri = URLEncoder.encode(origin, "UTF-8")
            val encUa = URLEncoder.encode(userAgent, "UTF-8")
            return "http://127.0.0.1:$p/$suffix?url=$encUrl&ref=$encRef&ori=$encOri&ua=$encUa"
        }

        private fun handleClient(socket: Socket) {
            socket.use { sock ->
                try {
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    val requestLine = reader.readLine() ?: return
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }

                    val parts = requestLine.split(" ")
                    if (parts.size < 2) return
                    val method = parts[0].uppercase()
                    val pathWithQuery = parts[1]
                    val query = pathWithQuery.substringAfter("?", "")
                    val params = query.split("&").mapNotNull {
                        val idx = it.indexOf("=")
                        if (idx > 0) {
                            it.substring(0, idx) to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                        } else {
                            null
                        }
                    }.toMap()

                    val targetUrl = params["url"] ?: return
                    val referer = params["ref"].orEmpty().ifBlank { "https://luplaylu.com/" }
                    val origin = params["ori"].orEmpty().ifBlank { "https://luplaylu.com" }
                    val userAgent = params["ua"].orEmpty().ifBlank {
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
                    }

                    val reqHeaders = Headers.Builder()
                        .add("Referer", referer)
                        .add("Origin", origin)
                        .add("User-Agent", userAgent)
                        .add("Accept", "*/*")
                        .build()

                    val request = Request.Builder()
                        .url(targetUrl)
                        .headers(reqHeaders)
                        .build()

                    val out = sock.getOutputStream()

                    proxyClient.newCall(request).execute().use { resp ->
                        val contentType = resp.header("Content-Type") ?: "application/octet-stream"
                        val isM3u8 = targetUrl.substringBefore("?").endsWith(".m3u8", ignoreCase = true) ||
                            contentType.contains("mpegurl", ignoreCase = true)

                        if (!resp.isSuccessful) {
                            val header = "HTTP/1.1 ${resp.code} ${resp.message}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                            out.write(header.toByteArray(Charsets.UTF_8))
                            out.flush()
                            return
                        }

                        if (isM3u8) {
                            val rawM3u8 = resp.body?.string().orEmpty()
                            val rewritten = rewriteM3u8(rawM3u8, targetUrl, referer, origin, userAgent)
                            val bytes = rewritten.toByteArray(Charsets.UTF_8)
                            val header = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: application/vnd.apple.mpegurl\r\n")
                                append("Content-Length: ${bytes.size}\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(header.toByteArray(Charsets.UTF_8))
                            if (method != "HEAD") {
                                out.write(bytes)
                            }
                            out.flush()
                        } else {
                            val body = resp.body ?: return
                            val contentLength = body.contentLength()
                            val header = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: $contentType\r\n")
                                if (contentLength >= 0) append("Content-Length: $contentLength\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(header.toByteArray(Charsets.UTF_8))
                            if (method != "HEAD") {
                                body.byteStream().use { input ->
                                    input.copyTo(out, 16 * 1024)
                                }
                            }
                            out.flush()
                        }
                    }
                } catch (_: Exception) {
                    // Abaikan koneksi yang ditutup lebih awal oleh player (misal saat seek)
                }
            }
        }

        private fun rewriteM3u8(
            content: String,
            baseM3u8Url: String,
            referer: String,
            origin: String,
            userAgent: String,
        ): String {
            val baseUri = runCatching { URI(baseM3u8Url) }.getOrNull()
            val uriRegex = Regex("""URI="([^"]+)"""")

            fun toProxy(raw: String): String {
                val resolved = runCatching {
                    baseUri?.resolve(raw)?.toString() ?: raw
                }.getOrDefault(raw)
                return buildProxyUrl(resolved, referer, origin, userAgent)
            }

            return content.lineSequence().joinToString("\n") { line ->
                val trimmed = line.trim()
                when {
                    trimmed.isEmpty() -> line

                    trimmed.startsWith("#") -> {
                        if (trimmed.contains("URI=\"")) {
                            uriRegex.replace(line) { m ->
                                "URI=\"${toProxy(m.groupValues[1])}\""
                            }
                        } else {
                            line
                        }
                    }

                    else -> toProxy(trimmed)
                }
            }
        }
    }
}
