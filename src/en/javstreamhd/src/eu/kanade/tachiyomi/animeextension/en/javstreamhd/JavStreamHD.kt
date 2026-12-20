package eu.kanade.tachiyomi.animeextension.en.javstreamhd

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Element

@Source
class JavStreamHD(
    override val lang: String,
    override val id: Long,
) : AnimeHttpSource() {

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

    override fun popularAnimeRequest(page: Int): Request {
        val url = if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/"
        return GET(url, headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val cards = document.select("article.video-card")

        val animeList = cards.mapNotNull { card -> parseVideoCard(card) }
        val hasNextPage = document.selectFirst("link[rel=next], a:contains(Next)") != null

        return AnimesPage(animeList, hasNextPage)
    }

    override fun latestUpdatesRequest(page: Int): Request = popularAnimeRequest(page)
    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = if (query.isNotBlank()) {
            "$baseUrl/?q=${java.net.URLEncoder.encode(query, "UTF-8")}"
        } else {
            if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/"
        }
        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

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

    override fun animeDetailsRequest(anime: SAnime): Request = GET("$baseUrl/", headers)
    override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException()

    override fun episodeListRequest(anime: SAnime): Request = GET(anime.url, headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val embedUrl = response.request.url.toString()
        val episode = SEpisode.create().apply {
            name = "Full Video (HD)"
            url = embedUrl
            episode_number = 1f
        }
        return listOf(episode)
    }

    override fun videoListRequest(episode: SEpisode): Request {
        val embedHeaders = headersBuilder()
            .set("Referer", "$baseUrl/")
            .build()
        return GET(episode.url, embedHeaders)
    }

    override fun videoListParse(response: Response): List<Video> {
        val body = response.body.string()
        val embedHost = response.request.url.let { "${it.scheme}://${it.host}/" }

        val packedRegex = Regex("""eval\(function\(p,a,c,k,e,d\).*?\.split\('\|'\)\)\)""", RegexOption.DOT_MATCHES_ALL)
        val packedScript = packedRegex.find(body)?.value ?: return emptyList()

        val unpacked = unpackJs(packedScript) ?: return emptyList()

        val m3u8Regex = Regex("""file\s*:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""")
        val m3u8Url = m3u8Regex.find(unpacked)?.groupValues?.get(1) ?: return emptyList()

        val videoHeaders = headersBuilder()
            .set("Referer", embedHost)
            .build()

        return playlistUtils.extractFromHls(
            playlistUrl = m3u8Url,
            referer = embedHost,
            videoHeadersGen = { _, _ -> videoHeaders },
            videoNameGen = { quality -> "LuluStream - $quality" },
        )
    }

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
