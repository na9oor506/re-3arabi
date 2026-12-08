package com.animeblkom


import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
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

    private suspend fun loadHtmlInWebView(url: String, ua: String): String? {
        val ctx = CloudStreamApp.context ?: return null
        return suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val wv = WebView(ctx)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.userAgentString = ua
                var done = false
                val finish: (String?) -> Unit = { html ->
                    if (!done) {
                        done = true
                        try { wv.destroy() } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(html)
                    }
                }
                val timer = Handler(Looper.getMainLooper())
                val timeoutRunnable = Runnable {
                    Log.w(name, "WebView timeout (25s) for $url")
                    finish(null)
                }
                timer.postDelayed(timeoutRunnable, 25_000L)

                wv.webViewClient = object : WebViewClient() {
                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request?.isForMainFrame == true) {
                            Log.e(name, "WebView error code=${error?.errorCode} desc=${error?.description} url=${request.url}")
                        }
                    }

                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                        view?.evaluateJavascript(
                            "(function(){var h=document.documentElement?document.documentElement.outerHTML:'';return JSON.stringify({title:document.title,len:h.length,full:h});})()"
                        ) { raw ->
                            val unescaped = try {
                                org.json.JSONTokener(raw).nextValue()?.toString() ?: ""
                            } catch (_: Exception) {
                                ""
                            }
                            val obj = try { org.json.JSONObject(unescaped) } catch (_: Exception) { null }
                            val title = obj?.optString("title").orEmpty()
                            val len = obj?.optInt("len") ?: 0
                            val fullHtml = obj?.optString("full").orEmpty()

                            val isCfPage = title.contains("Just a moment", ignoreCase = true) ||
                                title.contains("لحظة") ||
                                fullHtml.contains("challenge-platform") ||
                                fullHtml.contains("cf-turnstile")

                            if (isCfPage) {
                                Log.d(name, "Waiting on Cloudflare challenge for $url")
                            } else if (len > 0) {
                                timer.removeCallbacks(timeoutRunnable)
                                finish(fullHtml)
                            } else {
                                timer.removeCallbacks(timeoutRunnable)
                                finish(null)
                            }
                        }
                    }
                }
                wv.loadUrl(url)
            }
        }
    }

    private suspend fun httpGetDoc(url: String, referer: String? = null): org.jsoup.nodes.Document {
        cfMutex.withLock {
            val ua = buildHeaders(referer, url)["User-Agent"] ?: browserUa
            val wvHtml = loadHtmlInWebView(url, ua)
            if (!wvHtml.isNullOrBlank()) {
                return org.jsoup.Jsoup.parse(wvHtml, url)
            }
        }
        val res = app.get(
            url,
            headers = buildHeaders(referer, url),
            interceptor = cfKiller,
            timeout = 30
        )
        return res.document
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
        val name = nameAnchor.text()
            .replace(Regex("\\s*\\(TV\\)\\s*$", RegexOption.IGNORE_CASE), "")
            .trim()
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
        val doc = httpGetDoc(request.data + page)
        val list = doc.select("div.content-inner, div.content")
            .mapNotNull { element ->
                element.toSearchResponse()
            }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val doc = httpGetDoc("$mainUrl/search?query=$q")
        val items = doc.select("div.search-page-results div.content, div.content-inner")
        Log.d("AnimeBlkom", "search q=$query items=${items.size}")
        return items.mapNotNull { it.toSearchResponse() }
    }
    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = url.trimEnd('/')
        val slug = cleanUrl.substringAfterLast('/').substringBefore('?')
        val isMovie = cleanUrl.contains("/movie/", ignoreCase = true)
        val watchUrl = "$mainUrl/watch/$slug/1"
        val doc = httpGetDoc(watchUrl, referer = cleanUrl)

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
        val doc = httpGetDoc(data)
        val serverEls = doc.select("div.server a[data-src], div.item a[data-src]")
        var anySuccess = false
        coroutineScope {
            serverEls.map { el ->
                async {
                    val rawSrc = el.attr("data-src").trim()
                    if (rawSrc.isEmpty()) return@async false
                    val url = fixUrl(rawSrc)
                    val serverLabel = el.text().trim().ifBlank { "Blkom" }
                    if (serverLabel.equals("Blkom", ignoreCase = true) || url.contains("bkvideo.site/embedvideo/")) {
                        try {
                            val iframeRes = app.get(url, referer = "$mainUrl/", headers = mapOf("User-Agent" to browserUa), timeout = 15)
                            val sources = iframeRes.document.select("video source[src], source[src]")
                            var found = false
                            sources.forEach { source ->
                                val vidSrc = source.attr("src").trim()
                                if (vidSrc.startsWith("http")) {
                                    val q = source.attr("label").filter { it.isDigit() }.toIntOrNull()
                                        ?: source.attr("res").filter { it.isDigit() }.toIntOrNull()
                                        ?: Qualities.Unknown.value
                                    callback.invoke(
                                        newExtractorLink(
                                            this@AnimeBlkom.name,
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
                                    found = true
                                }
                            }
                            found
                        } catch (_: Throwable) {
                            false
                        }
                    } else {
                        var sourceUrl = url
                        if (serverLabel.contains("Google", ignoreCase = true)) sourceUrl = "http://gdriveplayer.to/embed2.php?link=$url"
                        var found = false
                        withTimeoutOrNull(8_000L) {
                            try {
                                loadExtractor(sourceUrl, "$mainUrl/", subtitleCallback) { link ->
                                    found = true
                                    callback(link)
                                }
                            } catch (_: Exception) {
                            }
                        }
                        found
                    }
                }
            }.awaitAll().any { it }.also { anySuccess = it }
        }
        return anySuccess
    }
}