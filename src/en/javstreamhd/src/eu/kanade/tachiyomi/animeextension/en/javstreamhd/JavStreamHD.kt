package eu.kanade.tachiyomi.animeextension.en.javstreamhd

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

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

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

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
            .build()

        val body = client.newCall(GET(hoster.hosterUrl, embedHeaders)).execute().use { it.bodyString() }
        val embedHost = hoster.hosterUrl.substringBefore("/", missingDelimiterValue = hoster.hosterUrl).let {
            runCatching {
                val uri = java.net.URI(hoster.hosterUrl)
                "${uri.scheme}://${uri.host}/"
            }.getOrDefault("$baseUrl/")
        }

        val packedRegex = Regex("""eval\(function\(p,a,c,k,e,d\).*?\.split\('\|'\)\)\)""", RegexOption.DOT_MATCHES_ALL)
        val packedScript = packedRegex.find(body)?.value ?: return@withContext emptyList()

        val unpacked = unpackJs(packedScript) ?: return@withContext emptyList()

        val m3u8Regex = Regex("""file\s*:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""")
        val m3u8Url = m3u8Regex.find(unpacked)?.groupValues?.get(1) ?: return@withContext emptyList()

        val videoHeaders = headersBuilder()
            .set("Referer", embedHost)
            .set("Origin", embedHost.removeSuffix("/"))
            .build()

        playlistUtils.extractFromHls(
            playlistUrl = m3u8Url,
            referer = embedHost,
            videoHeadersGen = { _, _, _ -> videoHeaders },
            videoNameGen = { quality -> "LuluStream - $quality" },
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
}
