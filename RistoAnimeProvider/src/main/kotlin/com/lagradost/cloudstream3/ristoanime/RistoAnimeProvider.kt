package com.lagradost.cloudstream3.ristoanime

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Element
import org.jsoup.Jsoup

class RistoAnimeProvider : MainAPI() {

    override var mainUrl = "https://ristoanime.cc"

    private fun String.replaceDomain(): String {
        return this.replace("https://ristoanime.org", mainUrl)
            .replace("https://ristoanime.me", mainUrl)
            .replace("http://ristoanime.org", mainUrl)
            .replace("http://ristoanime.me", mainUrl)
    }

    override var name = "RistoAnime"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val userAgents = listOf(
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:121.0) Gecko/20100101 Firefox/121.0"
    )

    private val baseHeaders = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "ar,en-US;q=0.7,en;q=0.3",
        "Connection" to "keep-alive",
        "Upgrade-Insecure-Requests" to "1",
    )

    private fun headers() = baseHeaders + mapOf("User-Agent" to userAgents.random())
    private suspend fun politeDelay(extraMs: Long = 0) = delay((1200L..2600L).random() + extraMs)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "المضاف حديثاََ",
        "$mainUrl/movies/" to "افلام انمي",
        "$mainUrl/time/" to "مواعيد الحلقات"
    )

    private fun buildPagedUrl(base: String, page: Int): String {
        if (page <= 1) return base
        return when {
            base == "$mainUrl/" -> "$mainUrl/?page=$page/"
            base.contains("/movies/") -> "${base}page/$page/"
            else -> "$base?page=$page"
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = buildPagedUrl(request.data.replaceDomain(), page)
        val doc = app.get(url, headers = headers()).document
        politeDelay()

        val items = doc.select(".MovieItem, article, .item, .video-item, .film-item")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    private fun Element.extractPoster(): String? {
        val posterElement = this.selectFirst(".poster")
        return posterElement?.attr("data-style")?.let { style ->
            Regex("""url\((['"]?)(.*?)\1\)""").find(style)?.groupValues?.get(2)
        } ?: posterElement?.attr("style")?.let { style ->
            Regex("""url\((['"]?)(.*?)\1\)""").find(style)?.groupValues?.get(2)
        } ?: this.selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val link = if (this.tagName() == "a") this else this.selectFirst("a[href]") ?: return null
        val href = fixUrlNull(link.attr("href")) ?: return null

        val ignorePaths = listOf("/privacy", "/dmca", "/contactus", "/genre/", "/category/",
            "/quality/", "/release-year/", "/country/", "/language/", "/time", "/search")
        if (ignorePaths.any { href.contains(it, ignoreCase = true) }) return null

        val title = link.selectFirst("h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: link.selectFirst(".title p")?.text()?.trim()
            ?: link.ownText().trim()
        if (title.length < 3) return null

        val poster = fixUrlNull(this.extractPoster())

        val isMovie = href.contains("فيلم", ignoreCase = true) || href.contains("%d9%81%d9%8a%d9%84%d9%85", ignoreCase = true)
        val type = if (isMovie) TvType.AnimeMovie else TvType.Anime

        return newAnimeSearchResponse(title, href, type) {
            this.posterUrl = poster
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${query.trim().replace(" ", "+")}"
        val doc = app.get(url, headers = headers()).document
        politeDelay()

        // The page also carries ~50 site-wide "latest episodes" widgets; only the
        // results block (#MainFiltar) belongs to the query.
        val resultsBlock = doc.selectFirst("main #MainFiltar, main .BlocksHolder")
        val items = resultsBlock?.select(".MovieItem")
            ?: doc.select("main .MovieItem, main article")
        return items.mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanUrl = url.replaceDomain().removeSuffix("/watch").removeSuffix("/download")
        val doc = app.get(cleanUrl, headers = headers()).document
        politeDelay()

        val title = doc.selectFirst("h1.PostTitle, .PostTitle")?.text()?.trim()
            ?: doc.select("h1").firstOrNull { !it.text().equals("RISTO", ignoreCase = true) }?.text()?.trim()
            ?: doc.title().replace("RISTO", "", ignoreCase = true).replace("|", "").trim()
            .ifEmpty { return null }

        val poster = fixUrlNull(doc.extractPoster())
        val description = doc.selectFirst(".StoryArea p, .StoryArea, .description, .plot, .summary")?.text()?.trim()
        val tags = doc.select("a[href*='/genre/']").map { it.text().trim() }.distinct()
        val hasEpisodeList = doc.select(".EpisodesList").isNotEmpty()
        val isSeriesUrl = cleanUrl.contains("/series/")
        val isSeries = isSeriesUrl || hasEpisodeList
        val type = if (isSeries) TvType.Anime else TvType.AnimeMovie

        return if (isSeries) {
            val allEpisodes = mutableListOf<Episode>()
            val pageHtml = doc.html()
            val ajaxUrl = Regex("""AjaxtURL\s*=\s*"(.*?)"""").find(pageHtml)?.groupValues?.get(1)?.replaceDomain()
                ?: "$mainUrl/wp-content/themes/TopAnime/Ajaxt/"
            val postId = Regex("""post_id\s*:\s*'(\d+)'""").find(pageHtml)?.groupValues?.get(1)
                ?: Regex("""id=(\d+)""").find(pageHtml)?.groupValues?.get(1)

            val seasonItems = doc.select(".SeasonsList li a[data-season]")
            if (seasonItems.isNotEmpty()) {
                seasonItems.forEachIndexed { idx, a ->
                    val seasonId = a.attr("data-season").trim()
                    val seasonText = a.text().trim()
                    val seasonNum = extractSeasonNum(seasonText).takeIf { it > 1 || seasonText.contains("1") } ?: (idx + 1)
                    val isActive = a.parent()?.hasClass("active") == true
                    if (isActive) {
                        allEpisodes.addAll(parseEpisodeList(doc, seasonNum))
                    } else if (seasonId.isNotBlank() && postId != null) {
                        try {
                            val epHtml = app.post(
                                "${ajaxUrl}Single/Episodes.php",
                                data = mapOf("season" to seasonId, "post_id" to postId),
                                headers = headers() + mapOf(
                                    "X-Requested-With" to "XMLHttpRequest",
                                    "Referer" to cleanUrl
                                )
                            ).text
                            politeDelay(100)
                            val epDoc = Jsoup.parse("<div class=\"EpisodesList\">$epHtml</div>")
                            allEpisodes.addAll(parseEpisodeList(epDoc, seasonNum))
                        } catch (_: Exception) {}
                    }
                }
            }

            if (allEpisodes.isEmpty()) {
                val seasonLinks = doc.select(".SeasonsList a[href], .SeasonsList > ul li a[href]")
                    .mapNotNull { fixUrlNull(it.attr("href")) }
                    .filter { it.contains("/series/") }
                    .distinct()

                if (seasonLinks.isNotEmpty()) {
                    seasonLinks.forEachIndexed { idx, seasonUrl ->
                        val seasonNum = idx + 1
                        try {
                            val seasonDoc = app.get(seasonUrl, headers = headers()).document
                            politeDelay()
                            val eps = parseEpisodeList(seasonDoc, seasonNum)
                            allEpisodes.addAll(eps)
                        } catch (_: Exception) {}
                    }
                }
            }
            if (allEpisodes.isEmpty()) {
                val activeText = doc.selectFirst(".SeasonsList li.active a")?.text().orEmpty()
                val seasonNum = extractSeasonNum(activeText.ifBlank { cleanUrl })
                allEpisodes.addAll(parseEpisodeList(doc, seasonNum))
            }
            val sorted = allEpisodes.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))

            newAnimeLoadResponse(title, cleanUrl, type) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
                addEpisodes(DubStatus.Subbed, sorted.ifEmpty {
                    listOf(newEpisode(cleanUrl) {
                        this.name = title
                        this.episode = 1
                        this.season = 1
                    })
                })
            }
        } else {
            newMovieLoadResponse(title, cleanUrl, type, cleanUrl) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
            }
        }
    }

    /** Extracts the season number from a URL slug (e.g. الموسم-3 → 3). */
    private fun extractSeasonNum(url: String): Int {
        val decoded = java.net.URLDecoder.decode(url, "UTF-8")
        return Regex("""الموسم[- _]*(\d+)""").find(decoded)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""season[- _]*(\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1
    }

    /**
     * Parses the .EpisodesList from a Jsoup document.
     * Episodes are listed newest-first on the site, so we reverse to get ascending order (ep 1 → N).
     * Structure: <div class="EpisodesList"><a href="...">حلقة<em>3</em></a>...
     */
    private fun parseEpisodeList(doc: org.jsoup.nodes.Document, seasonNum: Int): List<Episode> {
        val episodeList = doc.selectFirst(".EpisodesList") ?: return emptyList()
        val links = episodeList.select("a[href]")
        if (links.isEmpty()) return emptyList()

        val episodes = links.mapNotNull { a ->
            val epUrl = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val epNumStr = a.selectFirst("em")?.text()?.trim()
            val epNum = epNumStr?.toIntOrNull()
                ?: Regex("""\d+""").find(a.text())?.value?.toIntOrNull()
            val cleanTitle = if (epNum != null) "الحلقة $epNum" else a.text().trim().ifBlank { "الحلقة" }

            newEpisode(epUrl) {
                this.name = cleanTitle
                this.episode = epNum
                this.season = seasonNum
            }
        }
        return episodes.reversed()
    }


    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val postUrl = data.replaceDomain().removeSuffix("/watch").removeSuffix("/download")
        val embedUrls = java.util.Collections.synchronizedSet(linkedSetOf<String>())

        supervisorScope {
            val watchPageJob = async(Dispatchers.IO) {
                try {
                    val watchDoc = app.get("$postUrl/watch", headers = headers()).document
                    watchDoc.select("ul#watch li[data-watch], [data-watch]").forEach { li ->
                        val embedUrl = li.attr("data-watch").trim()
                        if (embedUrl.startsWith("http")) embedUrls.add(embedUrl)
                    }
                    watchDoc.select("iframe[src]").forEach { iframe ->
                        var src = iframe.attr("src").trim()
                        if (src.startsWith("//")) src = "https:$src"
                        if (src.startsWith("http")) embedUrls.add(src)
                    }
                } catch (_: Exception) {}
            }

            val ajaxWatchJob = async(Dispatchers.IO) {
                try {
                    val postDoc = app.get(postUrl, headers = headers()).document
                    val pageHtml = postDoc.html()
                    val postId = Regex("""'id'\s*,\s*'(\d+)'""").find(pageHtml)?.groupValues?.get(1)
                        ?: Regex("""id:\s*'(\d+)'""").find(pageHtml)?.groupValues?.get(1)
                        ?: Regex("""post_id:\s*'(\d+)'""").find(pageHtml)?.groupValues?.get(1)
                        ?: Regex(""""id","(\d+)"""").find(pageHtml)?.groupValues?.get(1)
                        ?: Regex("""AjaxtURL\+'Rate\.php'.*?id=(\d+)""").find(pageHtml)?.groupValues?.get(1)
                        ?: Regex("""'id=\d+&id=(\d+)'""").find(pageHtml)?.groupValues?.get(1)

                    val ajaxUrl = Regex("""var AjaxtURL\s*=\s*"(.*?)"""").find(pageHtml)?.groupValues?.get(1)?.replaceDomain()
                        ?: "$mainUrl/wp-content/themes/TopAnime/Ajaxt/"

                    if (postId != null) {
                        val watchResponse = app.post(
                            "${ajaxUrl}Single/Watch.php",
                            data = mapOf("id" to postId),
                            headers = headers() + mapOf(
                                "X-Requested-With" to "XMLHttpRequest",
                                "Referer" to postUrl
                            )
                        ).text
                        val watchDoc = Jsoup.parse(watchResponse)
                        watchDoc.select("ul#watch li[data-watch], [data-watch]").forEach { li ->
                            val embedUrl = li.attr("data-watch").trim()
                            if (embedUrl.startsWith("http")) embedUrls.add(embedUrl)
                        }
                        watchDoc.select(".ServersList.Download ul li a[href]").forEach { a ->
                            val link = fixUrlNull(a.attr("href")) ?: return@forEach
                            if (link.startsWith("http") && !link.contains(mainUrl)) {
                                embedUrls.add(link)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            listOf(watchPageJob, ajaxWatchJob).awaitAll()
        }

        if (embedUrls.isEmpty()) return false

        val semaphore = Semaphore(6)
        supervisorScope {
            embedUrls.map { url ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        withTimeoutOrNull(12_000L) {
                            try {
                                loadExtractor(url, postUrl, subtitleCallback, callback)
                            } catch (_: Exception) {}
                        }
                    }
                }
            }.awaitAll()
        }

        return true
    }
}
