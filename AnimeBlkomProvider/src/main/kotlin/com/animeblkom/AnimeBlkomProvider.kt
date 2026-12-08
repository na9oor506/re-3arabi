package com.animeblkom


import android.util.Log
import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import org.jsoup.nodes.Element

class AnimeBlkom : MainAPI() {
    override var mainUrl = "https://animeblkom.net"
    override var name = "AnimeBlkom"
    override var lang = "ar"
    override val hasMainPage = true

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
    )
	
    private val browserUa = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"
    private val cfKiller by lazy { CloudflareKiller() }
    private val cfMutex = Mutex()

    private fun buildHeaders(referer: String? = null, url: String? = null): MutableMap<String, String> {
        val ua = try {
            CloudStreamApp.context?.let { android.webkit.WebSettings.getDefaultUserAgent(it) }
        } catch (_: Throwable) {
            null
        } ?: browserUa
        val headers = mutableMapOf(
            "User-Agent" to ua,
            "Referer" to (referer ?: "$mainUrl/"),
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8"
        )
        val cookie = url?.let {
            try { CookieManager.getInstance()?.getCookie(it) } catch (_: Exception) { null }
        }
        if (!cookie.isNullOrBlank()) {
            headers["Cookie"] = cookie
        }
        return headers
    }

    private suspend fun httpGet(url: String, referer: String? = null): NiceResponse {
        var res = app.get(
            url,
            headers = buildHeaders(referer, url),
            interceptor = cfKiller,
            timeout = 30
        )
        if (res.code in listOf(403, 503)) {
            Log.d(name, "httpGet $url got ${res.code} server=${res.headers["Server"]}, invoking WebViewResolver")
            cfMutex.withLock {
                val existingCookie = try { CookieManager.getInstance()?.getCookie(url) } catch (_: Exception) { null }
                if (existingCookie.isNullOrBlank() || !existingCookie.contains("cf_clearance")) {
                    try {
                        WebViewResolver(
                            interceptUrl = Regex(".^"),
                            userAgent = null,
                            useOkhttp = false,
                            additionalUrls = listOf(Regex("."))
                        ).resolveUsingWebView(url) {
                            try {
                                CookieManager.getInstance()?.getCookie(url)?.contains("cf_clearance") == true
                            } catch (_: Exception) {
                                false
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(name, "WebViewResolver failed for $url: ${e.message}")
                    }
                }
                res = app.get(
                    url,
                    headers = buildHeaders(referer, url),
                    interceptor = cfKiller,
                    timeout = 30
                )
            }
        }
        return res
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val url = selectFirst("div.poster a")?.attr("href")?.let { fixUrl(it) }
            ?: selectFirst("div.name a")?.attr("href")?.let { fixUrl(it) }
            ?: return null
        val name = select("div.name a").text().trim()
        if (name.isEmpty()) return null
        val img = selectFirst("div.poster img")
        val rawPoster = img?.attr("data-original")?.ifBlank { img.attr("src") } ?: ""
        val poster = if (rawPoster.isNotBlank()) fixUrl(rawPoster) else null
        val year = select("div[title=\"سنة الانتاج\"]").text().toIntOrNull()
        val episodesNumber = select("div[title=\"عدد الحلقات\"]").text().filter { it.isDigit() }.toIntOrNull()
        val tvType = select("div[title=\"النوع\"]").text().let {
            when {
                it.contains("فيلم|خاصة".toRegex()) -> TvType.AnimeMovie
                it.contains("أوفا|أونا".toRegex()) -> TvType.OVA
                else -> TvType.Anime
            }
        }
        return newAnimeSearchResponse(
            name,
            url,
            tvType,
        ) {
            addDubStatus(false, episodesNumber)
            this.year = year
            this.posterUrl = poster
        }
    }
    override val mainPage = mainPageOf(
        "$mainUrl/anime-list?sort_by=rate&page=" to "Most rated",
        "$mainUrl/anime-list?sort_by=created_at&page=" to "Recently added",
        "$mainUrl/anime-list?states=finished&page=" to "Completed"
    )
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = httpGet(request.data + page).document
        val list = doc.select("div.content-inner")
            .mapNotNull { element ->
                element.toSearchResponse()
            }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val res = httpGet("$mainUrl/search?query=$q")
        val doc = res.document
        val items = doc.select("div.content-inner, div.content.ratable")
        Log.d("AnimeBlkom", "search q=$query code=${res.code} len=${res.text.length} items=${items.size}")
        return items.mapNotNull { it.toSearchResponse() }
    }
    override suspend fun load(url: String): LoadResponse {
        val doc = httpGet(url).document

        val title = doc.select("span h1, h1").first()?.text()?.replace("\\(.*".toRegex(), "")?.trim() ?: ""
        val img = doc.selectFirst("div.poster img")
        val rawPoster = img?.attr("data-original")?.ifBlank { img.attr("src") } ?: ""
        val poster = if (rawPoster.isNotBlank()) fixUrl(rawPoster) else null
        val description = doc.select(".story p").text()
        val genre = doc.select("p.genres a").map {
            it.text()
        }
        val year = doc.select(".info-table div:contains(تاريخ الانتاج) span.info").text().split("-")[0].toIntOrNull()
        val status = doc.select(".info-table div:contains(حالة الأنمي) span.info").text().let { if(it.contains("مستمر")) ShowStatus.Ongoing else ShowStatus.Completed }
        val nativeName = doc.select("span[title=\"الاسم باليابانية\"]").text().replace(".*:".toRegex(),"")
        val type = doc.select("h1 small").text().lowercase().let {
            when {
                it.contains("movie") -> TvType.AnimeMovie
                it.contains("ova|ona".toRegex()) -> TvType.OVA
                else -> TvType.Anime
            }
        }

        val malId = doc.select("a.blue.cta:contains(المزيد من المعلومات)").attr("href")
            .replace(".*anime/|/.*".toRegex(), "").toIntOrNull()
        val episodes = arrayListOf<Episode>()
        val episodeElements = doc.select(".episode-link")
        if(episodeElements.isEmpty()) {
            episodes.add(newEpisode(url) {
                this.name = "Watch"
            })
        } else {
            episodeElements.map {
                val a = it.select("a")
                val epHref = a.attr("href")
                if (epHref.isNotBlank()) {
                    episodes.add(newEpisode(fixUrl(epHref)) {
                        this.name = a.text().replace(":", " ").replace("\\s+".toRegex(), " ").trim()
                        this.episode = a.select("span").not(".pull-left").last()?.text()?.filter { ch -> ch.isDigit() }?.toIntOrNull()
                    })
                }
            }
        }
        return newAnimeLoadResponse(title, url, type) {
            if (malId != null) addMalId(malId)
            japName = nativeName
            engName = title
            posterUrl = poster
            this.year = year
            addEpisodes(DubStatus.Subbed, episodes) // TODO CHECK
            plot = description
            tags = genre

            showStatus = status
        }
    }
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = httpGet(data).document
        var anySuccess = false
        doc.select("div.item a[data-src], .server a[data-src]").forEach { el ->
            val rawSrc = el.attr("data-src").trim()
            if (rawSrc.isEmpty()) return@forEach
            val url = fixUrl(rawSrc)
            val serverLabel = el.text().trim().ifBlank { "Blkom" }
            if (url.startsWith("https://animetitans.net/")) {
                val iframe = app.get(url, referer = "$mainUrl/", headers = mapOf("User-Agent" to browserUa)).document
                val m3u8 = iframe.select("script").last()?.data()?.substringAfter("source: \"")?.substringBefore("\"").orEmpty()
                if (m3u8.startsWith("http")) {
                    callback.invoke(
                        newExtractorLink(
                            this.name,
                            "Animetitans $serverLabel",
                            m3u8,
                            ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$mainUrl/"
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    anySuccess = true
                }
            } else if (serverLabel.equals("Blkom", ignoreCase = true) || url.contains("bkvideo.site/embedvideo/")) {
                val iframe = app.get(url, referer = "$mainUrl/", headers = mapOf("User-Agent" to browserUa)).document
                iframe.select("source").forEach { source ->
                    val vidSrc = source.attr("src").trim()
                    if (vidSrc.startsWith("http")) {
                        val q = source.attr("res").filter { it.isDigit() }.toIntOrNull()
                            ?: source.attr("label").filter { it.isDigit() }.toIntOrNull()
                            ?: Qualities.Unknown.value
                        callback.invoke(
                            newExtractorLink(
                                this.name,
                                "$serverLabel (${q}p)",
                                vidSrc,
                                ExtractorLinkType.VIDEO
                            ) {
                                this.referer = "https://bkvideo.site/"
                                this.quality = q
                                this.headers = mapOf(
                                    "User-Agent" to browserUa,
                                    "Referer" to "https://bkvideo.site/"
                                )
                            }
                        )
                        anySuccess = true
                    }
                }
            } else {
                var sourceUrl = url
                if (serverLabel.contains("Google", ignoreCase = true)) sourceUrl = "http://gdriveplayer.to/embed2.php?link=$url"
                try {
                    loadExtractor(sourceUrl, "$mainUrl/", subtitleCallback) { link ->
                        anySuccess = true
                        callback(link)
                    }
                } catch (_: Exception) {
                }
            }
        }
        return anySuccess
    }
}