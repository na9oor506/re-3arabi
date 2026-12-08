package com.lagradost.cloudstream3.fushaar

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element

class FushaarProvider : MainAPI() {
    override var lang = "ar"
    override var mainUrl = "https://u.fushar.video"
    override var name = "Fushaar"
    override val usesWebView = true
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)


    private fun String.getIntFromText(): Int? {
        return Regex("""\d+""").find(this)?.groupValues?.firstOrNull()?.toIntOrNull()
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val a = selectFirst("div.thumb > a") ?: return null
        val url = a.attr("href")
        val img = a.selectFirst("img") ?: return null
        val posterUrl = img.attr("data-src").ifBlank { img.attr("src") }
        val title = img.attr("alt")
        
        val isSeries = title.contains("مسلسل") || title.contains("الحلقة") || url.contains("مسلسل") || url.contains("series")
        val type = if (isSeries) TvType.TvSeries else TvType.Movie

        return if (isSeries) {
            newTvSeriesSearchResponse(title, fixUrl(url), type) {
                this.posterUrl = fixUrl(posterUrl)
            }
        } else {
            newMovieSearchResponse(title, fixUrl(url), type) {
                this.posterUrl = fixUrl(posterUrl)
            }
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/category/افلام-اون-لاين-online-movies/" to "Movies | أفلام",
        "$mainUrl/category/مسلسلات-اون-لاين-online-series/" to "Series | مسلسلات",
    )

    override suspend fun getMainPage(page: Int, request : MainPageRequest): HomePageResponse {
        val url = if (page > 1) "${request.data}page/$page/" else request.data
        val doc = app.get(url).document
        val list = doc.select("li.video-grid").mapNotNull { element ->
            element.toSearchResponse()
        }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.replace(" ", "+")
        return app.get("$mainUrl/?s=$q").document.select("article.poster, li.video-grid").mapNotNull {
            it.toSearchResponse()
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url).document
        val rawTitle = doc.select("div.info-warpper h1, h1").text().ifBlank { doc.title() }
        val posterUrl = doc.selectFirst("meta[property=\"og:image\"]")?.attr("content")
        val year = doc.select("div.date, div.year").text().getIntFromText() ?: rawTitle.getIntFromText()
        val synopsis = doc.select("div.details > p, div.description").text()
        val tags = doc.select("div.categories a, div.tags a").map { it.text() }
        val recommendations = doc.select("li.video-grid").mapNotNull { element ->
            element.toSearchResponse()
        }

        val isCategoryPage = url.contains("/category/") && !url.contains("/category/مسلسلات-اون-لاين-online-series/")
        val breadcrumbs = doc.select("ol.breadcrumbs a, .breadcrumbs a")
        val isMoviePage = !isCategoryPage && breadcrumbs.any {
            val h = try { java.net.URLDecoder.decode(it.attr("href"), "UTF-8") } catch (_: Exception) { it.attr("href") }
            h.contains("/category/افلام-اون-لاين-online-movies/")
        }
        val seriesCrumb = breadcrumbs.firstOrNull { 
            val h = try { java.net.URLDecoder.decode(it.attr("href"), "UTF-8") } catch (_: Exception) { it.attr("href") }
            h.contains("/category/") && 
            !h.contains("/category/مسلسلات-اون-لاين-online-series/") && 
            !h.contains("/category/افلام-اون-لاين-online-movies/") &&
            h != "$mainUrl/"
        }
        val isSeries = !isMoviePage && (
            isCategoryPage || seriesCrumb != null ||
            rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") ||
            url.contains("مسلسل") || url.contains("الحلقة")
        )

        if (isSeries) {
            val seriesUrl = if (isCategoryPage) url else seriesCrumb?.attr("href")
            val cleanTitle = seriesCrumb?.text()?.ifBlank { null } 
                ?: rawTitle.substringBefore("الحلقة").trim()
            val episodes = mutableListOf<Episode>()
            val targetUrl = seriesUrl ?: url
            var nextEpPageUrl: String? = targetUrl
            var epPage = 1

            while (nextEpPageUrl != null && epPage <= 10) {
                val epDoc = if (epPage == 1 && targetUrl == url) doc else try {
                    app.get(fixUrl(nextEpPageUrl)).document
                } catch (_: Exception) { null }

                val items = epDoc?.select("li.video-grid") ?: emptyList()
                if (items.isEmpty()) break

                items.forEach { element ->
                    val a = element.selectFirst("div.thumb > a") ?: element.selectFirst("a") ?: return@forEach
                    val epHref = fixUrl(a.attr("href"))
                    val img = a.selectFirst("img")
                    val epPoster = img?.attr("data-src")?.ifBlank { img.attr("src") }
                    val epTitle = img?.attr("alt")?.ifBlank { a.attr("title") } ?: a.text()
                    val epNum = Regex("""الحلقة\s*(\d+)""").find(epTitle)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""\d+""").find(epTitle)?.groupValues?.firstOrNull()?.toIntOrNull()
                    val seasonNum = Regex("""الموسم\s*(\d+)""").find(epTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    episodes.add(
                        newEpisode(epHref) {
                            this.name = epTitle
                            this.episode = epNum
                            this.season = seasonNum
                            this.posterUrl = epPoster?.let { fixUrl(it) }
                        }
                    )
                }

                val nextLink = epDoc?.selectFirst("a.next, .pagination a.next, a[rel='next']")?.attr("href")
                if (!nextLink.isNullOrBlank() && nextLink != nextEpPageUrl) {
                    nextEpPageUrl = nextLink
                    epPage++
                } else {
                    nextEpPageUrl = null
                }
            }

            if (episodes.isEmpty()) {
                val watchUrl = doc.selectFirst("a.video-play-button, a#play-video")?.attr("href") ?: url
                val epNum = Regex("""الحلقة\s*(\d+)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""\d+""").find(rawTitle)?.groupValues?.firstOrNull()?.toIntOrNull() ?: 1
                val seasonNum = Regex("""الموسم\s*(\d+)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                episodes.add(
                    newEpisode(fixUrl(watchUrl)) {
                        this.name = rawTitle
                        this.episode = epNum
                        this.season = seasonNum
                        this.posterUrl = posterUrl?.let { fixUrl(it) }
                    }
                )
            }

            return newTvSeriesLoadResponse(
                cleanTitle,
                url,
                TvType.TvSeries,
                episodes.distinctBy { it.data }.reversed()
            ) {
                this.posterUrl = posterUrl?.let { fixUrl(it) }
                this.year = year
                this.plot = synopsis
                this.tags = tags
                this.recommendations = recommendations
            }
        }
        val watchUrl = doc.selectFirst("a.video-play-button, a#play-video")?.attr("href") ?: url

        return newMovieLoadResponse(
            rawTitle,
            url,
            TvType.Movie,
            fixUrl(watchUrl)
        ) {
            this.posterUrl = posterUrl?.let { fixUrl(it) }
            this.year = year
            this.plot = synopsis
            this.tags = tags
            this.recommendations = recommendations
        }
    }


    override val hasChromecastSupport = true

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var anySuccess = false
        val doc = app.get(data).document
        if (data.contains("hash=")) {
            val hashValue = Regex("""[?&]hash=([^&]+)""").find(data)?.groupValues?.get(1)
            hashValue?.split("__")?.forEach { part ->
                try {
                    val decoded = String(android.util.Base64.decode(part, android.util.Base64.DEFAULT))
                    val playerUrl = Regex("""https?://[^\s<>"']+""").find(decoded)?.value
                    if (playerUrl != null && (playerUrl.contains("aflamy.pro") || playerUrl.contains("albaplayer.pro") || playerUrl.contains("shadwo.pro") || playerUrl.contains("dazzwo.pro") || playerUrl.contains("dazwo.pro"))) {
                        if (loadExtractorDirect(playerUrl, data, subtitleCallback, callback)) anySuccess = true
                    }
                } catch (e: Exception) { }
            }
        }
        if (anySuccess) return true
        doc.select("a[href*='akoam.news/article454']")
            .mapNotNull { it.attr("href").takeIf { it.isNotBlank() } }
            .forEach { link ->
                val hashValue = Regex("""[?&]hash=([^&]+)""").find(link)?.groupValues?.get(1) ?: return@forEach
                hashValue.split("__").forEach { part ->
                    try {
                        val decoded = String(android.util.Base64.decode(part, android.util.Base64.DEFAULT))
                        val playerUrl = Regex("""https?://[^\s<>"']+""").find(decoded)?.value
                        if (playerUrl != null && (playerUrl.contains("aflamy.pro") || playerUrl.contains("albaplayer.pro") || playerUrl.contains("shadwo.pro") || playerUrl.contains("dazzwo.pro") || playerUrl.contains("dazwo.pro"))) {
                            if (loadExtractorDirect(playerUrl, data, subtitleCallback, callback)) {
                                anySuccess = true
                            }
                        }
                    } catch (e: Exception) { 
                    }
                }
            }
        
        if (anySuccess) return true
        if (data.contains("/video-")) {
            try {
                val slug = data.substringAfterLast("/video-").substringBefore("-ar-online").substringBefore("/").trim()
                if (slug.isNotBlank()) {
                    val playerUrl = "https://w.aflamy.pro/albaplayer/$slug"
                    if (loadExtractorDirect(playerUrl, data, subtitleCallback, callback)) {
                        return true
                    }
                }
            } catch (e: Exception) { 
            }
        }
        doc.select("a.video-play-button, a#play-video, div#FCplayer a")
            .mapNotNull { it.attr("href").takeIf { it.isNotBlank() && it != data } }
            .distinct().forEach { playerUrl ->
                if (loadExtractorDirect(playerUrl, data, subtitleCallback, callback)) anySuccess = true
            }
        doc.select("iframe[src]").forEach { iframe ->
            var src = iframe.attr("src")
            if (src.startsWith("//")) src = "https:$src"
            if (src.startsWith("http")) {
                if (src.contains("fushar") && src.contains("/embed/")) {
                    try {
                        val embedDoc = app.get(src, referer = data).document
                        embedDoc.select("iframe[src]").forEach { innerIframe ->
                            var innerSrc = innerIframe.attr("src")
                            if (innerSrc.startsWith("//")) innerSrc = "https:$innerSrc"
                            if (innerSrc.startsWith("http")) {
                                if (loadExtractorDirect(innerSrc, src, subtitleCallback, callback)) anySuccess = true
                            }
                        }
                    } catch (e: Exception) {
                    }
                }
                if (loadExtractorDirect(src, data, subtitleCallback, callback)) anySuccess = true
            }
        }

        return anySuccess
    }

    private suspend fun loadExtractorDirect(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val fixedUrl = fixUrl(url)
        var emitted = false
        val wrappedCallback: (ExtractorLink) -> Unit = { link ->
            emitted = true
            callback(link)
        }

        if (isAlbaplayerUrl(fixedUrl)) {
            if (extractAlbaplayer(fixedUrl, referer, subtitleCallback, wrappedCallback)) {
                return true
            }
        }

        return try {
            val ok = loadExtractor(fixedUrl, referer, subtitleCallback, wrappedCallback)
            if (ok || emitted) true
            else if (fixedUrl.contains("/embed-")) extractDirectEmbedSources(fixedUrl, referer, wrappedCallback)
            else false
        } catch (e: Exception) {
            emitted
        }
    }

    private fun isAlbaplayerUrl(url: String): Boolean {
        return url.contains("/albaplayer/") ||
            url.contains("aflamy.pro") ||
            url.contains("albaplayer.pro") ||
            url.contains("shadwo.pro") ||
            url.contains("dazzwo.pro") ||
            url.contains("dazwo.pro")
    }

    private suspend fun extractAlbaplayer(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var anyExtracted = false
        val seenIframes = mutableSetOf<String>()

        suspend fun extractPageIframes(pageDoc: org.jsoup.nodes.Document, pageReferer: String) {
            val iframes = pageDoc.select("iframe#iframe[src], iframe[src]")
            for (iframe in iframes) {
                var src = iframe.attr("src").trim()
                if (src.startsWith("//")) src = "https:$src"
                if (!src.startsWith("http") || !seenIframes.add(src)) continue
                val fixedSrc = fixUrl(src)
                if (isAlbaplayerUrl(fixedSrc)) continue
                var pageEmitted = false
                try {
                    loadExtractor(fixedSrc, pageReferer, subtitleCallback) {
                        pageEmitted = true
                        callback(it)
                    }
                    if (pageEmitted) {
                        anyExtracted = true
                        continue
                    }
                } catch (_: Exception) {
                }
                if (extractDirectEmbedSources(fixedSrc, pageReferer, callback)) {
                    anyExtracted = true
                }
            }
        }

        val doc = try {
            app.get(url, referer = referer).document
        } catch (_: Exception) {
            return false
        }

        extractPageIframes(doc, url)

        val serverUrls = doc.select("ul.aplr-menu a.aplr-link[href]")
            .mapNotNull { it.attr("href").trim().takeIf { h -> h.startsWith("http") && h != url } }
            .distinct()
            .take(8)

        for (servUrl in serverUrls) {
            try {
                val servDoc = app.get(servUrl, referer = url).document
                extractPageIframes(servDoc, servUrl)
            } catch (_: Exception) {
            }
        }

        return anyExtracted
    }

    private suspend fun extractDirectEmbedSources(
        embedUrl: String,
        referer: String,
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
        val hostLabel = try {
            java.net.URI(embedUrl).host.substringBefore(".").replaceFirstChar { it.uppercase() }
        } catch (_: Exception) {
            "FushaarServer"
        }

        val found = mutableListOf<Pair<String, String>>()
        val seenUrls = mutableSetOf<String>()

        val srcRegex = Regex("""\{[^}]*file\s*:\s*["'](https?://[^"']+)["'](?:[^}]*label\s*:\s*["']([^"']*)["'])?""")
        for (m in srcRegex.findAll(combined)) {
            val u = m.groupValues[1].trim()
            val lbl = m.groupValues[2].trim()
            if (seenUrls.add(u)) found.add(u to lbl)
        }

        if (found.isEmpty()) {
            val mediaRegex = Regex("""https?://[^\s"'<>]+(?:\.m3u8|\.mp4)(?:\?[^\s"'<>]*)?""")
            for (m in mediaRegex.findAll(combined)) {
                val u = m.value.trim()
                if (seenUrls.add(u)) found.add(u to "")
            }
        }

        if (found.isEmpty()) return false

        var emitted = false
        val embedOrigin = try {
            val uri = java.net.URI(embedUrl)
            "${uri.scheme}://${uri.host}"
        } catch (_: Exception) {
            embedUrl
        }
        val streamReferer = "$embedOrigin/"
        val streamHeaders = mapOf(
            "Referer" to streamReferer,
            "Origin" to embedOrigin,
            "User-Agent" to browserUa
        )
        for ((vidUrl, qLabel) in found) {
            if (vidUrl.contains(".m3u8")) {
                val m3u8Links = try {
                    M3u8Helper.generateM3u8(
                        hostLabel,
                        vidUrl,
                        streamReferer,
                        headers = streamHeaders
                    )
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
                        newExtractorLink(hostLabel, hostLabel, vidUrl, ExtractorLinkType.M3U8) {
                            this.referer = streamReferer
                            this.headers = streamHeaders
                        }
                    )
                    emitted = true
                }
            } else {
                val displayName = if (qLabel.isNotBlank()) "$hostLabel ($qLabel)" else hostLabel
                val qNum = Regex("""(\d{3,4})""").find(qLabel)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Qualities.Unknown.value
                callback(
                    newExtractorLink(hostLabel, displayName, vidUrl, ExtractorLinkType.VIDEO) {
                        this.referer = embedUrl
                        this.headers = streamHeaders
                        this.quality = qNum
                    }
                )
                emitted = true
            }
        }
        return emitted
    }
}