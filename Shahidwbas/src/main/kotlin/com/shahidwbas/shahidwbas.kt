package com.shahidwbas

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import org.jsoup.Jsoup

class ShahidWBasProvider : MainAPI() {
    override var name = "ShahidWBas"
    override var mainUrl = "https://w30.shahidwbas.tv"
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val hasMainPage = true

    private fun fixUrl(url: String): String {
        if (url.startsWith("//")) return "https:$url"
        if (url.startsWith("/")) return "$mainUrl$url"
        return url
    }
    private fun Element.toSearchResult(): SearchResponse? {
        val a = this.select("a").firstOrNull { it.attr("href").contains("watch.php") } ?: return null
        val href = fixUrl(a.attr("href"))
        val title = (a.attr("title").ifBlank { this.selectFirst(".caption h3 a")?.text() } ?: a.text()).trim()

        if (title.isEmpty()) return null

        val posterUrl = this.selectFirst("img")?.attr("src")?.let { fixUrl(it) }
            ?: this.selectFirst(".postImgBg")?.attr("style")?.substringAfter("url('")?.substringBefore("')")?.let { fixUrl(it) }

        val isTv = title.contains("حلقة") || title.contains("الموسم") || this.selectFirst(".ep") != null

        return if (isTv) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = posterUrl }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val response = app.post(
            "$mainUrl/ajax-search.php",
            data = mapOf("queryString" to query),
            headers = mapOf("Referer" to "$mainUrl/", "X-Requested-With" to "XMLHttpRequest")
        ).text
        return Jsoup.parseBodyFragment(response).select("li").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = app.get("$mainUrl/index.php").document
        val sections = mutableListOf<HomePageList>()
        val latest = document.select("ul.pm-ul-browse-videos li").mapNotNull { it.toSearchResult() }
        if (latest.isNotEmpty()) sections.add(HomePageList("جديد الموقع", latest))
        document.select("div.row.pm-featured-cat-row").forEach { row ->
            val catName = row.selectFirst("h2 a")?.text()?.trim() ?: return@forEach
            val items = row.select("li").mapNotNull { it.toSearchResult() }
            if (items.isNotEmpty()) sections.add(HomePageList(catName, items))
        }
        return newHomePageResponse(sections)
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val rawTitle = document.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.let { fixUrl(it) }
        val plot = document.selectFirst("div[itemprop=description]")?.text()?.trim()
        val seasonsBox = document.selectFirst("div.SeasonsBox")

        return if (seasonsBox != null) {
            val episodes = mutableListOf<Episode>()
            document.select("div.SeasonsBoxUL button.tablinks").forEachIndexed { index, tab ->
                val seasonNum = parseArabicSeasonNumber(tab.text(), index + 1)
                document.select("#Season$index a[href*='watch.php']").reversed().forEach { epLink ->
                    val epName = epLink.text().trim()
                    val vid = epLink.attr("href").substringAfter("vid=").substringBefore("&")
                    episodes.add(newEpisode("$mainUrl/play.php?vid=$vid") {
                        this.name = epName
                        this.season = seasonNum
                        this.episode = epName.filter { it.isDigit() }.toIntOrNull()
                        this.posterUrl = poster
                    })
                }
            }
            newTvSeriesLoadResponse(rawTitle, url, TvType.TvSeries, episodes) { this.posterUrl = poster; this.plot = plot }
        } else {
            val vid = url.substringAfter("vid=").substringBefore("&")
            newMovieLoadResponse(rawTitle, url, TvType.Movie, "$mainUrl/play.php?vid=$vid") { this.posterUrl = poster; this.plot = plot }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val referer = data.replace("play.php", "watch.php")
        val document = app.get(data, referer = referer).document
        var anySuccess = false

        document.select("ul.list_servers li").forEach { li ->
            val serverName = li.select("strong").text().trim()
            val embedHtml = li.attr("data-embed")

            if (embedHtml.isNotEmpty()) {
                val iframeSrc = Jsoup.parseBodyFragment(embedHtml).selectFirst("iframe")?.attr("src") ?: return@forEach
                val finalIframeUrl = fixUrl(iframeSrc)

                if (finalIframeUrl.contains("liiivideo.com")) {
                    if (extractDirectPackedMedia(finalIframeUrl, data, "VipServer", callback)) {
                        anySuccess = true
                    }
                } else {
                    var emitted = false
                    try {
                        loadExtractor(finalIframeUrl, data, subtitleCallback) { link ->
                            emitted = true
                            callback(link)
                        }
                    } catch (_: Exception) {
                    }
                    if (emitted) {
                        anySuccess = true
                    } else if (extractDirectPackedMedia(finalIframeUrl, data, serverName.ifBlank { "ShahidWBas" }, callback)) {
                        anySuccess = true
                    }
                }
            }
        }
        return anySuccess
    }

    private suspend fun extractDirectPackedMedia(
        embedUrl: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val browserUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        val html = try {
            app.get(embedUrl, referer = referer, headers = mapOf("User-Agent" to browserUa)).text
        } catch (_: Exception) {
            return false
        }
        val unpacked = try {
            if (html.contains("eval(function(p,a,c,k,e,d)")) getAndUnpack(html) else ""
        } catch (_: Exception) {
            ""
        }
        val combined = "$html\n$unpacked"

        val found = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        val fileRegex = Regex("""file\s*:\s*["'](https?://[^"']+(?:\.m3u8|\.mp4)[^"']*)["']""")
        for (m in fileRegex.findAll(combined)) {
            val u = m.groupValues[1].trim()
            if (seen.add(u)) found.add(u)
        }
        if (found.isEmpty()) {
            val mediaRegex = Regex("""https?://[^\s"'<>]+(?:\.m3u8|\.mp4)(?:\?[^\s"'<>]*)?""")
            for (m in mediaRegex.findAll(combined)) {
                val u = m.value.trim()
                if (seen.add(u)) found.add(u)
            }
        }
        if (found.isEmpty()) return false

        val origin = try {
            val uri = java.net.URI(embedUrl)
            "${uri.scheme}://${uri.host}"
        } catch (_: Exception) {
            embedUrl
        }
        val streamReferer = "$origin/"
        val streamHeaders = mapOf(
            "Referer" to streamReferer,
            "Origin" to origin,
            "User-Agent" to browserUa
        )

        var emitted = false
        for (vidUrl in found) {
            if (vidUrl.contains(".m3u8")) {
                val m3u8Links = try {
                    M3u8Helper.generateM3u8(label, vidUrl, streamReferer, headers = streamHeaders)
                } catch (_: Exception) {
                    emptyList()
                }
                if (m3u8Links.isNotEmpty()) {
                    m3u8Links.forEach { link ->
                        callback(
                            newExtractorLink(link.source, link.name, link.url, link.type) {
                                this.referer = streamReferer
                                this.headers = streamHeaders
                                this.quality = link.quality
                            }
                        )
                        emitted = true
                    }
                } else {
                    callback(
                        newExtractorLink(label, label, vidUrl, ExtractorLinkType.M3U8) {
                            this.referer = streamReferer
                            this.headers = streamHeaders
                        }
                    )
                    emitted = true
                }
            } else {
                callback(
                    newExtractorLink(label, label, vidUrl, ExtractorLinkType.VIDEO) {
                        this.referer = streamReferer
                        this.headers = streamHeaders
                    }
                )
                emitted = true
            }
        }
        return emitted
    }

    private fun parseArabicSeasonNumber(text: String, fallback: Int): Int {
        text.filter { it.isDigit() }.toIntOrNull()?.let { return it }
        val norm = text
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .trim()
        val ordinals = listOf(
            "الحادي عشر" to 11,
            "الثاني عشر" to 12,
            "الثالث عشر" to 13,
            "الرابع عشر" to 14,
            "الخامس عشر" to 15,
            "الاول" to 1,
            "الأول" to 1,
            "الثاني" to 2,
            "الثالث" to 3,
            "الرابع" to 4,
            "الخامس" to 5,
            "السادس" to 6,
            "السابع" to 7,
            "الثامن" to 8,
            "التاسع" to 9,
            "العاشر" to 10
        )
        for ((word, num) in ordinals) {
            if (norm.contains(word)) return num
        }
        return fallback
    }
}