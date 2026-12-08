package com.animeblkom


import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.os.Handler
import android.os.Looper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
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

    private suspend fun diagLoadInWebView(url: String, ua: String) {
        val ctx = CloudStreamApp.context ?: run {
            Log.w(name, "DIAG WebView skipped: CloudStreamApp.context is null")
            return
        }
        suspendCancellableCoroutine<Unit> { cont ->
            Handler(Looper.getMainLooper()).post {
                val wv = WebView(ctx)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.userAgentString = ua
                var done = false
                val finish = {
                    if (!done) {
                        done = true
                        try { wv.destroy() } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                val timer = Handler(Looper.getMainLooper())
                val timeoutRunnable = Runnable {
                    Log.w(name, "DIAG WebView timeout (25s) for $url")
                    finish()
                }
                timer.postDelayed(timeoutRunnable, 25_000L)

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                        Log.d(name, "DIAG onPageFinished url=$finishedUrl")
                        view?.evaluateJavascript(
                            "(function(){return JSON.stringify({ready:document.readyState,title:document.title,html:(document.documentElement?document.documentElement.outerHTML.slice(0,300):'')});})()"
                        ) { raw ->
                            Log.d(name, "DIAG eval=$raw")
                            val rawCookie = try { CookieManager.getInstance()?.getCookie(url) } catch (_: Exception) { null }
                            val cookieNames = rawCookie?.split(";")
                                ?.mapNotNull { it.trim().substringBefore("=").trim().takeIf { k -> k.isNotBlank() } }
                                ?: emptyList()
                            Log.d(name, "DIAG cookieNames=${cookieNames.joinToString(",")}")
                            timer.removeCallbacks(timeoutRunnable)
                            finish()
                        }
                    }
                }
                wv.loadUrl(url)
            }
        }
    }

    private suspend fun httpGet(url: String, referer: String? = null): NiceResponse {
        var res = app.get(
            url,
            headers = buildHeaders(referer, url),
            interceptor = cfKiller,
            timeout = 30
        )
        if (res.code in listOf(403, 503)) {
            Log.d(name, "httpGet $url got ${res.code} server=${res.headers["Server"]}, invoking diagLoadInWebView")
            cfMutex.withLock {
                val headersUsed = buildHeaders(referer, url)
                val ua = headersUsed["User-Agent"] ?: browserUa
                diagLoadInWebView(url, ua)
                res = app.get(
                    url,
                    headers = buildHeaders(referer, url),
                    interceptor = cfKiller,
                    timeout = 30
                )
                Log.d(name, "DIAG retry app.get $url -> code=${res.code} len=${res.text.length}")
            }
        }
        return res
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val nameAnchor = selectFirst("div.info div.name a")
            ?: selectFirst("div.name a")
            ?: return null
        val href = nameAnchor.attr("href").trim().ifBlank {
            selectFirst("div.poster a")?.attr("href")?.trim().orEmpty()
        }
        if (href.isBlank()) return null
        val url = fixUrl(href)
        val lowerHref = url.lowercase()
        val tvType = when {
            lowerHref.contains("/anime/") -> TvType.Anime
            lowerHref.contains("/movie/") -> TvType.AnimeMovie
            lowerHref.contains("/ova/") || lowerHref.contains("/special/") || lowerHref.contains("/ona/") -> return null
            else -> return null
        }
        val name = nameAnchor.text().trim()
        if (name.isEmpty()) return null
        val img = selectFirst("div.poster img")
        val rawPoster = img?.attr("data-original")?.ifBlank { img.attr("src") } ?: ""
        val poster = if (rawPoster.isNotBlank()) fixUrl(rawPoster) else null
        return if (tvType == TvType.AnimeMovie) {
            newMovieSearchResponse(name, url, TvType.AnimeMovie) {
                this.posterUrl = poster
            }
        } else {
            newAnimeSearchResponse(name, url, TvType.Anime) {
                this.posterUrl = poster
            }
        }
    }
    override val mainPage = mainPageOf(
        "$mainUrl/anime-list?sort_by=rate&page=" to "Most rated",
        "$mainUrl/anime-list?sort_by=created_at&page=" to "Recently added",
        "$mainUrl/anime-list?states=finished&page=" to "Completed"
    )
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = httpGet(request.data + page).document
        val list = doc.select("div.content-inner, div.content")
            .mapNotNull { element ->
                element.toSearchResponse()
            }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val res = httpGet("$mainUrl/search?query=$q")
        val doc = res.document
        val items = doc.select("div.search-page-results div.content, div.content-inner")
        Log.d("AnimeBlkom", "search q=$query code=${res.code} len=${res.text.length} items=${items.size}")
        return items.mapNotNull { it.toSearchResponse() }
    }
    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = url.trimEnd('/')
        val slug = cleanUrl.substringAfterLast('/').substringBefore('?')
        val isMovie = cleanUrl.contains("/movie/", ignoreCase = true)
        val watchUrl = "$mainUrl/watch/$slug/1"
        val doc = httpGet(watchUrl, referer = cleanUrl).document

        val title = doc.selectFirst("h1, div.anime-name a, .head-title")?.text()
            ?.replace("\\(.*".toRegex(), "")
            ?.trim()
            ?.ifBlank { slug.replace('-', ' ') }
            ?: slug.replace('-', ' ')
        val img = doc.selectFirst("div.poster img")
        val rawPoster = img?.attr("data-original")?.ifBlank { img.attr("src") }
            ?.ifBlank { doc.selectFirst("meta[property=og:image]")?.attr("content") }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: ""
        val poster = if (rawPoster.isNotBlank()) fixUrl(rawPoster) else null

        if (isMovie) {
            return newMovieLoadResponse(title, cleanUrl, TvType.AnimeMovie, watchUrl) {
                this.posterUrl = poster
            }
        }

        val episodes = doc.select(".episodes-links .episode-link a[href]").mapNotNull { a ->
            val epHref = a.attr("href").trim()
            if (epHref.isBlank()) return@mapNotNull null
            val absEpUrl = fixUrl(epHref)
            val epNum = absEpUrl.substringBefore('?').trimEnd('/')
                .substringAfterLast('/')
                .toIntOrNull()
            newEpisode(absEpUrl) {
                this.name = a.text().replace(":", " ").replace("\\s+".toRegex(), " ").trim()
                    .ifBlank { epNum?.let { "Episode $it" } ?: "Episode" }
                this.episode = epNum
            }
        }.ifEmpty {
            listOf(newEpisode(watchUrl) {
                this.name = "Episode 1"
                this.episode = 1
            })
        }

        return newAnimeLoadResponse(title, cleanUrl, TvType.Anime) {
            engName = title
            posterUrl = poster
            addEpisodes(DubStatus.Subbed, episodes)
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
        doc.select("div.server a[data-src], div.item a[data-src]").forEach { el ->
            val rawSrc = el.attr("data-src").trim()
            if (rawSrc.isEmpty()) return@forEach
            val url = fixUrl(rawSrc)
            val serverLabel = el.text().trim().ifBlank { "Blkom" }
            if (serverLabel.equals("Blkom", ignoreCase = true) || url.contains("bkvideo.site/embedvideo/")) {
                val iframe = app.get(url, referer = "$mainUrl/", headers = mapOf("User-Agent" to browserUa)).document
                iframe.select("video source[src], source[src]").forEach { source ->
                    val vidSrc = source.attr("src").trim()
                    if (vidSrc.startsWith("http")) {
                        val q = source.attr("label").filter { it.isDigit() }.toIntOrNull()
                            ?: source.attr("res").filter { it.isDigit() }.toIntOrNull()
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