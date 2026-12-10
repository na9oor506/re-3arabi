package com.elif

import android.annotation.SuppressLint
import android.app.Activity
import android.util.Log
import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.nicehttp.NiceResponse
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URL

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlin.coroutines.cancellation.CancellationException

class ElifNewsProvider : MainAPI() {
    override var mainUrl = "https://w.elif.news"
    override var name = "Elif"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val appUserAgent = CloudflareSolver.EXACT_USER_AGENT
    private val solverMutex = Mutex()

    override val mainPage = mainPageOf(
        "$mainUrl/home12" to "الصفحة الرئيسية",
        "$mainUrl/category.php?cat=movies2" to "أفلام",
        "$mainUrl/category.php?cat=turkish-series9-3sk" to "مسلسلات تركية",
        "$mainUrl/category.php?cat=arabic-series12" to "مسلسلات عربية",
        "$mainUrl/category.php?cat=indian-serie" to "مسلسلات هندية",
        "$mainUrl/category.php?cat=anime-series" to "مسلسلات أنمي",
        "$mainUrl/category.php?cat=english-series3" to "مسلسلات أجنبية مترجمة"
    )

    @SuppressLint("DiscouragedPrivateApi", "PrivateApi")
    private fun getCurrentActivity(): Activity? {
        CommonActivity.activity?.let { if (!it.isFinishing) return it }
        try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            val activitiesField = activityThreadClass.getDeclaredField("mActivities")
            activitiesField.isAccessible = true
            val activities = activitiesField.get(activityThread) as? Map<*, *> ?: return null
            for (activityRecord in activities.values) {
                val activityRecordClass = activityRecord!!.javaClass
                val pausedField = activityRecordClass.getDeclaredField("paused")
                pausedField.isAccessible = true
                if (!pausedField.getBoolean(activityRecord)) {
                    val activityField = activityRecordClass.getDeclaredField("activity")
                    activityField.isAccessible = true
                    return activityField.get(activityRecord) as Activity
                }
            }
        } catch (e: Exception) {
            Log.e(name, "Failed to get current Activity: ${e.message}")
        }
        return null
    }

    private fun isCloudflareBlock(code: Int, text: String): Boolean {
        if (code in listOf(403, 404, 409, 503, 429)) return true
        val lowerText = text.lowercase()
        return (lowerText.contains("cloudflare") && lowerText.contains("checking your browser")) ||
                lowerText.contains("just a moment") ||
                lowerText.contains("cf-browser-verification")
    }

    private val browserHeaders = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "Accept-Language" to "ar-EG,ar;q=0.9",
        "Sec-Ch-Ua" to "\"Chromium\";v=\"137\", \"Not/A)Brand\";v=\"24\"",
        "Sec-Ch-Ua-Platform" to "\"Android\"",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "none",
        "Upgrade-Insecure-Requests" to "1"
    )

    private fun applyCookiesAndAgent(url: String, originalHeaders: Map<String, String>): Map<String, String> {
        val newHeaders = mutableMapOf<String, String>()
        newHeaders.putAll(browserHeaders)
        newHeaders.putAll(originalHeaders)
        newHeaders["User-Agent"] = appUserAgent
        val isMainDomain = url.contains("elif.news") || url.contains(mainUrl)
        if (isMainDomain) {
            val allCookies = CookieManager.getInstance().getCookie(url)
            if (!allCookies.isNullOrBlank()) {
                newHeaders["Cookie"] = allCookies
            }
        }
        return newHeaders
    }

    private suspend fun httpGet(url: String, referer: String?, headers: Map<String, String>): NiceResponse {
        var last: Exception? = null
        for (attempt in 1..2) {
            try {
                return app.get(url, referer = referer, headers = headers, allowRedirects = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                Log.w(name, "GET failed (${e.javaClass.simpleName}) attempt $attempt: $url")
                if (attempt < 2) delay(800)
            }
        }
        throw last!!
    }

    private class Page(val code: Int, val text: String, val document: Document)

    private fun NiceResponse.toPage() = Page(code, text, document)

    private fun Document.looksLikeSite(): Boolean =
        selectFirst("ul.pm-ul-browse-videos, ul#pm-grid, #BiBplayer, link[itemprop=embedUrl], h1[itemprop=name], .serie_eps") != null

    private suspend fun safeGet(url: String, referer: String? = null, headers: Map<String, String> = emptyMap()): Page {
        var response = httpGet(url, referer, headers)
        var solved: Document? = null

        if (isCloudflareBlock(response.code, response.text)) {
            Log.w(name, "Cloudflare/Block detected on GET: $url (Code: ${response.code}). Waiting for lock...")

            solverMutex.withLock {
                var currentHeaders = applyCookiesAndAgent(url, headers)
                response = httpGet(url, referer, currentHeaders)

                if (isCloudflareBlock(response.code, response.text)) {
                    Log.w(name, "Still blocked. Triggering Solver for GET...")
                    val activity = getCurrentActivity()
                    if (activity != null) {
                        solved = CloudflareSolver.solve(activity, url)
                        currentHeaders = applyCookiesAndAgent(url, headers)
                        response = httpGet(url, referer, currentHeaders)
                    } else {
                        Log.e(name, "Cannot solve Cloudflare: Activity is null")
                    }
                }
            }
            if (isCloudflareBlock(response.code, response.text)) {
                // the HTTP client is still refused, but the solver WebView may have loaded the real page
                val sd = solved
                if (sd != null && sd.looksLikeSite()) {
                    Log.i(name, "Using the page fetched by the solver for $url (HTTP client still ${response.code})")
                    return Page(200, sd.outerHtml(), sd)
                }
                Log.e(name, "Cloudflare solve FAILED for $url (final code: ${response.code})")
            }
        }
        return response.toPage()
    }

    private fun Page.stillBlocked(): Boolean = isCloudflareBlock(code, text)

    // v23: in-memory caches (search pages + merged seasons) so reopening a show is instant
    private class Cached<T>(val at: Long, val value: T)
    private val cacheTtl = 60 * 60 * 1000L
    private val searchCache = java.util.concurrent.ConcurrentHashMap<String, Cached<Page>>()
    private val seasonCache = java.util.concurrent.ConcurrentHashMap<String, Cached<Pair<List<Episode>, Boolean>>>()

    private fun <T> java.util.concurrent.ConcurrentHashMap<String, Cached<T>>.fresh(key: String): T? {
        val c = this[key] ?: return null
        if (System.currentTimeMillis() - c.at > cacheTtl) { remove(key); return null }
        return c.value
    }

    private fun <T> java.util.concurrent.ConcurrentHashMap<String, Cached<T>>.store(key: String, v: T) {
        if (size > 150) clear()
        this[key] = Cached(System.currentTimeMillis(), v)
    }

    private suspend fun cachedGet(url: String): Page {
        searchCache.fresh(url)?.let { return it }
        val p = safeGet(url)
        if (!p.stillBlocked()) searchCache.store(url, p)
        return p
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val resp = safeGet(request.data)
        if (resp.stillBlocked()) return newHomePageResponse(request.name, emptyList())
        val document = resp.document
        val homeItems = document.select("ul.pm-ul-browse-videos li, ul#pm-grid li").mapNotNull {
            it.toSearchResult()
        }
        return newHomePageResponse(request.name, homeItems)
    }

    // the site's script cuts link text with "..." (class="ellipsis"); the title attribute keeps the full name
    private fun Element.fullTitle(): String {
        val txt = text().trim()
        val attr = attr("title").trim()
        if (attr.isEmpty()) return txt
        return if (attr.length > txt.length || txt.endsWith("...") || txt.endsWith("…")) attr else txt
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val titleEl = this.selectFirst(".caption h3 a") ?: return null
        val title = titleEl.fullTitle()
        val href = titleEl.attr("href") ?: return null
        val url = fixUrl(href)
        val thumb = this.selectFirst(".pm-video-thumb img")?.attr("src") ?: ""
        val isTv = url.contains("series") || title.contains("الحلقة") || title.contains("الموسم")

        return if (isTv) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                posterUrl = fixUrl(thumb)
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                posterUrl = fixUrl(thumb)
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$mainUrl/search.php?keywords=$encoded"
        val resp = cachedGet(url)
        if (resp.stillBlocked()) return emptyList()
        val document = resp.document
        return document.select("ul#pm-grid li, ul.pm-ul-browse-videos li").mapNotNull {
            it.toSearchResult()
        }
    }

    private val seasonWords = mapOf(
        "الاول" to 1, "الثاني" to 2, "الثالث" to 3, "الرابع" to 4, "الخامس" to 5,
        "السادس" to 6, "السابع" to 7, "الثامن" to 8, "التاسع" to 9, "العاشر" to 10,
    )

    // "الموسم 2" / "الجزء الرابع" -> number, null when absent
    private fun parseSeason(t: String): Int? {
        val m = Regex("""(?:الموسم|الجزء)\s*([0-9٠-٩]+|[ء-ي]+)""").find(t) ?: return numberedSeason(t)
        val w = m.groupValues[1]
        w.toIntOrNull()?.let { return it }
        val norm = w.replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ى', 'ي').replace('ة', 'ه')
        seasonWords[norm]?.let { return it }
        return numberedSeason(t)
    }

    // "مسلسل بيت بابا 2 الحلقة 10" -> 2 (the site writes later seasons as a number after the name)
    private fun numberedSeason(t: String): Int? {
        if (t.contains("الموسم") || t.contains("الجزء")) return null
        val n = Regex("""(?:^|\s)([0-9]{1,2})\s+الحلقة""").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return n.takeIf { it in 2..20 }
    }

    private fun parseEpisode(t: String): Int? =
        Regex("""الحلقة\s*([0-9٠-٩]+)""").find(t)?.groupValues?.get(1)?.toIntOrNull()

    private suspend fun buildEpisodes(document: Document, pageSeason: Int, poster: String): List<Episode> {
        val out = mutableListOf<Episode>()
        document.select("#Season0 a, .tabcontent a").reversed().forEachIndexed { index, element ->
            val epHref = element.attr("href")
            if (epHref.isNullOrBlank()) return@forEachIndexed
            val epTitle = element.attr("title")?.trim()?.ifEmpty { null } ?: "الحلقة ${index + 1}"
            out.add(newEpisode(fixUrl(epHref)) {
                this.name = epTitle
                this.season = parseSeason(epTitle) ?: pageSeason
                this.episode = parseEpisode(epTitle) ?: (index + 1)
                this.posterUrl = fixUrl(poster)
            })
        }
        return out
    }

    // "انمي هجوم العمالقة Attack On Titan الموسم الرابع الحلقة 2 ..." -> "هجوم العمالقة"
    private fun baseTitle(t: String): String {
        var s = t.substringBefore("الموسم").substringBefore("الجزء").substringBefore("الحلقة")
        s = s.replace(Regex("""^\s*(انمي|أنمي|مسلسل|فيلم|برنامج)\s+"""), "")
        s = s.replace(Regex("""(?:^|\s)[0-9]+(?=\s|$)"""), " ")
        s = s.replace(Regex("""(?:^|\s)(?:مدبلج|مدبلجة|مترجم|مترجمة)(?=\s|$)"""), " ")
        val arabic = s.replace(Regex("""[A-Za-z0-9:'&.\-]+"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (arabic.length >= 3) return arabic
        // English-only anime names ("انمي Ao Ashi الموسم الثاني") -> "ao ashi"
        return s.replace(Regex("""[^A-Za-z0-9 ]"""), " ").replace(Regex("""\s+"""), " ").trim().lowercase()
    }

    private val seasonNames = listOf("", "الاول", "الثاني", "الثالث", "الرابع", "الخامس", "السادس", "السابع", "الثامن", "التاسع", "العاشر")

    // 0 = subtitled, 1 = unmarked, 2 = dubbed. Subtitled pages follow the original (TMDB) episode numbering.
    private fun versionRank(t: String): Int = when {
        t.contains("مدبلج") -> 2
        t.contains("مترجم") -> 0
        else -> 1
    }

    private fun versionLabel(t: String): String? = when (versionRank(t)) {
        2 -> "مدبلج"
        0 -> "مترجم"
        else -> null
    }

    // collects the best episode page per season out of a search result page (matching the show's base title)
    private fun seasonLinks(doc: Document, base: String, into: MutableMap<Int, Pair<Int, String>>) {
        doc.select("ul#pm-grid li, ul.pm-ul-browse-videos li").forEach { li ->
            val a = li.selectFirst(".caption h3 a") ?: return@forEach
            val t = a.fullTitle()
            if (!t.contains("الحلقة") || baseTitle(t) != base) return@forEach
            val s = parseSeason(t) ?: 1
            if (s > 12) return@forEach
            val cand = versionRank(t) to fixUrl(a.attr("href"))
            synchronized(into) {
                val old = into[s]
                if (old == null || cand.first < old.first) into[s] = cand
            }
        }
    }

    private suspend fun searchSeasons(seasons: List<Int>, base: String, currentSeason: Int, numbered: Boolean, into: MutableMap<Int, Pair<Int, String>>) {
        if (seasons.isEmpty()) return
        val enc = { q: String -> java.net.URLEncoder.encode(q, "UTF-8") }
        coroutineScope {
            seasons.map { n ->
                async {
                    withTimeoutOrNull(20_000L) {
                        try {
                            val q = if (numbered || n > currentSeason) "$base $n" else "$base الموسم ${seasonNames[n]}"
                            val r = cachedGet("$mainUrl/search.php?keywords=${enc(q)}")
                            if (!r.stillBlocked()) seasonLinks(r.document, base, into)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(name, "season $n search failed: ${e.javaClass.simpleName}")
                        }
                    }
                }
            }.awaitAll()
        }
    }

    // returns the other seasons' episodes, and true when the current season was swapped for its subtitled version
    private suspend fun otherSeasonEpisodes(base: String, currentSeason: Int, poster: String, numbered: Boolean, currentRank: Int): Pair<List<Episode>, Boolean> {
        if (base.length < 3) return emptyList<Episode>() to false
        val key = "$base|$currentSeason|$numbered|$currentRank"
        seasonCache.fresh(key)?.let {
            Log.d(name, "seasons: cache hit '$base' (${it.first.size} eps)")
            return it
        }
        val into = java.util.Collections.synchronizedMap(LinkedHashMap<Int, Pair<Int, String>>())
        val resp = cachedGet("$mainUrl/search.php?keywords=${java.net.URLEncoder.encode(base, "UTF-8")}")
        if (!resp.stillBlocked()) seasonLinks(resp.document, base, into)

        // stage 1: missing earlier seasons + the next one; stage 2 only when the next season exists
        val skip1 = { n: Int -> numbered && n == 1 }
        val first = ((1 until currentSeason) + (currentSeason + 1)).filter { it <= 10 && !into.containsKey(it) && !skip1(it) }
        searchSeasons(first, base, currentSeason, numbered, into)
        if (into.containsKey(currentSeason + 1)) {
            val later = ((currentSeason + 2)..(currentSeason + 3)).filter { it <= 10 && !into.containsKey(it) }
            searchSeasons(later, base, currentSeason, numbered, into)
        }

        val pick = LinkedHashMap<Int, String>()
        var swapped = false
        synchronized(into) {
            into.forEach { (s, v) ->
                if (s != currentSeason) pick[s] = v.second
                else if (v.first < currentRank) { pick[s] = v.second; swapped = true }
            }
        }
        val chosen = pick.entries.sortedBy { it.key }.take(8)
        Log.d(name, "seasons: base='$base' current=$currentSeason found=${into.keys.sorted()} swapCurrent=$swapped")
        if (chosen.isEmpty()) return (emptyList<Episode>() to false).also { seasonCache.store(key, it) }
        val result = coroutineScope {
            chosen.map { (season, href) ->
                async {
                    withTimeoutOrNull(20_000L) {
                        try {
                            val r = safeGet(href)
                            if (r.stillBlocked()) emptyList() else buildEpisodes(r.document, season, poster).filter { (it.season ?: season) == season }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(name, "season $season fetch failed: ${e.javaClass.simpleName}")
                            emptyList<Episode>()
                        }
                    } ?: emptyList()
                }
            }.awaitAll().flatten()
        }
        val swappedOk = swapped && result.any { it.season == currentSeason }
        Log.d(name, "seasons: added ${result.size} eps " +
            result.groupBy { it.season }.map { (k, v) -> "S$k=${v.size}(${v.minOf { it.episode ?: 0 }}..${v.maxOf { it.episode ?: 0 }})" })
        val out = result to swappedOk
        // a timed-out season would be cached as missing: only cache complete answers
        if (result.map { it.season }.distinct().size == chosen.size) seasonCache.store(key, out)
        return out
    }

    override suspend fun load(url: String): LoadResponse? {
        val resp = safeGet(url)
        if (resp.stillBlocked()) return null
        val document = resp.document
        val title = document.selectFirst("h1[itemprop=name]")?.text()?.trim() ?: return null
        val poster = document.selectFirst("meta[property=\"og:image\"]")?.attr("content") ?: ""
        val description = document.selectFirst("meta[property=\"og:description\"]")?.attr("content")

        val isSeries = document.selectFirst(".serie_eps") != null || document.selectFirst("#Season0") != null

        if (isSeries) {
            val pageSeason = parseSeason(title) ?: 1
            val episodes = buildEpisodes(document, pageSeason, poster).toMutableList()
            // the site keeps each season on its own pages: pull the other seasons through search
            val (extra, swapped) = try {
                otherSeasonEpisodes(baseTitle(title), pageSeason, poster, numberedSeason(title) != null, versionRank(title))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(name, "other seasons failed: ${e.javaClass.simpleName} ${e.message}")
                emptyList<Episode>() to false
            }
            // a subtitled copy of this season was found: its numbering matches TMDB, so it replaces the dubbed list
            if (swapped) episodes.removeAll { it.season == pageSeason }
            episodes.addAll(extra)
            episodes.sortWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = fixUrl(poster)
                this.plot = description
            }
        } else {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = fixUrl(poster)
                this.plot = description
            }
        }
    }

    private fun deobfuscatePacker(packed: String): String {
        try {
            val packerRegex = """eval\(function\(p,a,c,k,e,[rd]\)\{.*?\}\((['"])(.*?)\1\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(['"])(.*?)\5\.split\(['"]\|['"]\)""".toRegex()
            val match = packerRegex.find(packed) ?: return ""
            val (_, p, aStr, cStr, _, kStr) = match.destructured
            val a = aStr.toIntOrNull() ?: return ""
            val c = cStr.toIntOrNull() ?: return ""
            val k = kStr.split('|')

            fun getBaseNString(num: Int, base: Int): String {
                val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
                if (base <= 36) return num.toString(base)
                var n = num
                var res = ""
                while (n > 0) {
                    res = chars[n % base] + res
                    n /= base
                }
                return if (res.isEmpty()) "0" else res
            }

            val dict = mutableMapOf<String, String>()
            for (i in 0 until c) {
                val key = getBaseNString(i, a)
                val value = if (i < k.size && k[i].isNotEmpty()) k[i] else key
                dict[key] = value
            }

            val wordRegex = """\b\w+\b""".toRegex()
            return wordRegex.replace(p) { matchResult ->
                val word = matchResult.value
                dict[word] ?: word
            }
        } catch (e: Exception) {
            return ""
        }
    }
    private fun extractLogic(htmlText: String): String {
        try {
            val startMarker = "eval(function(p,a,c,k,e,"
            val startIdx = htmlText.indexOf(startMarker)
            if (startIdx != -1) {
                val endMarker = ".split('|')))"
                val endIdx = htmlText.indexOf(endMarker, startIdx)
                if (endIdx != -1) {
                    val packedJs = htmlText.substring(startIdx, endIdx + endMarker.length)
                    val unpacked = deobfuscatePacker(packedJs)
                    if (unpacked.isNotEmpty()) {
                        return unpacked
                    }
                }
            }
        } catch (_: Exception) {
        }
        return htmlText
    }

    private fun findMediaUrl(text: String): String? {
        val fileRegex = """file\s*:\s*["'](https?://[^"']+)["']""".toRegex()
        val fileMatch = fileRegex.find(text)
        if (fileMatch != null) return fileMatch.groupValues[1]

        val m3u8Regex = """(https?://[^\s"\'<>]+?\.m3u8[^\s"\'<>?]*(?:\?[^\s"\'<>]*)?)""".toRegex()
        val m3u8Match = m3u8Regex.find(text)
        if (m3u8Match != null) return m3u8Match.groupValues[1]

        val mp4Regex = """(https?://[^\s"\'<>]+?\.mp4[^\s"\'<>?]*(?:\?[^\s"\'<>]*)?)""".toRegex()
        return mp4Regex.find(text)?.groupValues?.get(1)
    }

    private suspend fun extractVfastStream(
        serverUrl: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val filecode = serverUrl.substringAfterLast("/").substringBefore("?").trim()
        if (filecode.isEmpty()) return false
        val origin = "https://vfaststream.co"
        val body = JSONObject().apply {
            put("filecode", filecode)
            put("device", "web")
            put("codecs", org.json.JSONArray(listOf("av1", "h265")))
        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val resp = app.post(
            url = "$origin/api/stream",
            requestBody = body,
            headers = mapOf(
                "Accept" to "*/*",
                "Content-Type" to "application/json",
                "Origin" to origin,
                "Referer" to serverUrl,
                "User-Agent" to appUserAgent,
            ),
            timeout = 10,
        )
        val streamUrl = runCatching { JSONObject(resp.text).optString("streaming_url") }.getOrNull()
            ?.takeIf { it.startsWith("http") } ?: return false
        callback(
            newExtractorLink(
                source = name,
                name = "vfaststream.co",
                url = streamUrl,
            ) {
                referer = "$origin/"
                quality = Qualities.Unknown.value
                headers = mapOf(
                    "Origin" to origin,
                    "Referer" to "$origin/",
                )
            }
        )
        return true
    }

    private suspend fun extractByselapuix(
        serverUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val code = serverUrl.substringAfterLast("/").substringBefore("?").trim()
        if (code.isEmpty()) return false
        val origin = "https://byselapuix.com"
        val resp = app.get(
            url = "$origin/api/videos/$code/embed/details",
            headers = mapOf(
                "Accept" to "application/json",
                "Referer" to serverUrl,
                "User-Agent" to appUserAgent,
            ),
            timeout = 10,
        )
        val frameUrl = runCatching { JSONObject(resp.text).optString("embed_frame_url") }.getOrNull()
            ?.takeIf { it.startsWith("http") } ?: return false
        loadExtractor(frameUrl, serverUrl, subtitleCallback, callback)
        val frameResp = app.get(frameUrl, headers = mapOf("Referer" to serverUrl, "User-Agent" to appUserAgent), timeout = 10)
        if (frameResp.code == 200) {
            val content = extractLogic(frameResp.text)
            val videoLink = findMediaUrl(content)
            if (!videoLink.isNullOrEmpty()) {
                val frameUri = URL(frameUrl)
                val frameOrigin = "${frameUri.protocol}://${frameUri.host}"
                callback(
                    newExtractorLink(
                        source = name,
                        name = "byselapuix.com",
                        url = fixUrl(videoLink),
                    ) {
                        referer = "$frameOrigin/"
                        quality = Qualities.Unknown.value
                        headers = mapOf("Origin" to frameOrigin, "Referer" to "$frameOrigin/")
                    }
                )
                return true
            }
        }
        return false
    }

    private val hostLabels = mapOf(
        "vfaststream" to "VFastStream", "abyssplayer" to "Abyss", "byselapuix" to "Byse",
        "savefiles" to "SaveFiles", "uqload" to "Uqload", "forafile" to "Forafile",
        "anafast" to "Anafast", "vidspeed" to "VidSpeed", "vidoba" to "Vidoba",
        "streamfile" to "StreamFile", "vidmoly" to "Vidmoly", "hanerix" to "Hanerix",
    )

    private fun prettyHost(host: String): String {
        val h = host.lowercase().removePrefix("www.")
        hostLabels.entries.firstOrNull { h.contains(it.key) }?.let { return it.value }
        val parts = h.split(".")
        val core = if (parts.size >= 2) parts[parts.size - 2] else h
        return core.replaceFirstChar { it.uppercase() }.ifEmpty { name }
    }

    // "مترجم · سرفر 3 · Byse · 1080p"
    private fun linkLabel(num: String?, host: String, quality: Int, version: String? = null): String {
        val v = if (version != null) "$version · " else ""
        val n = if (!num.isNullOrBlank()) "$num · " else ""
        val q = if (quality > 0) " · ${quality}p" else ""
        return "$v$n${prettyHost(host)}$q"
    }

    // best effort: highest RESOLUTION in an HLS master playlist (0 = unknown)
    private suspend fun probeQuality(url: String, headers: Map<String, String>): Int {
        return try {
            val txt = withTimeoutOrNull(6_000L) { app.get(url, headers = headers, timeout = 6).text } ?: return 0
            val best = Regex("""RESOLUTION=(\d+)x(\d+)""").findAll(txt).mapNotNull {
                val w = it.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val h = it.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                maxOf(h, w * 9 / 16)
            }.maxOrNull() ?: return 0
            when {
                best >= 2000 -> 2160
                best >= 1000 -> 1080
                best >= 700 -> 720
                best >= 460 -> 480
                best >= 340 -> 360
                else -> best
            }
        } catch (_: Exception) {
            0
        }
    }

    private suspend fun emitLinks(
        num: String?,
        host: String,
        got: List<ExtractorLink>,
        callback: (ExtractorLink) -> Unit,
        version: String? = null,
    ) {
        val seen = HashSet<String>()
        for (l in got.toList()) {
            if (!seen.add(l.url)) continue
            val q = when {
                l.quality > 0 && l.quality != Qualities.Unknown.value -> l.quality
                l.url.contains(".m3u8") -> {
                    val h = l.headers.toMutableMap()
                    if (l.referer.isNotBlank()) h["Referer"] = l.referer
                    probeQuality(l.url, h)
                }
                else -> 0
            }
            Log.d(name, "link server=$host src=${l.source} q=$q (orig=${l.quality}) type=${l.type} url=${l.url.take(90)}")
            // Nuvio shows `source` as the card title and the quality below it, so the label goes there
            callback(
                newExtractorLink(linkLabel(num, host, 0, version), linkLabel(num, host, q, version), l.url, l.type) {
                    this.referer = l.referer
                    this.quality = if (q > 0) q else Qualities.Unknown.value
                    this.headers = l.headers
                    this.extractorData = l.extractorData
                }
            )
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCaster: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = safeGet(data).document
        val version = versionLabel(document.selectFirst("h1[itemprop=name]")?.text() ?: document.title())
        val embedUrl = document.selectFirst("link[itemprop=embedUrl]")?.attr("href")
        if (!embedUrl.isNullOrEmpty()) {
            val got = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
            loadExtractor(embedUrl, data, subtitleCallback) { got.add(it) }
            emitLinks(null, runCatching { URL(embedUrl).host }.getOrDefault(""), got, callback, version)
        }
        val xtgoLink = document.selectFirst("#BiBplayer a.xtgo")?.attr("href")
        if (!xtgoLink.isNullOrEmpty()) {
            val resolvedXtgoUrl = fixUrl(xtgoLink)

            val playerDoc = safeGet(
                url = resolvedXtgoUrl,
                referer = data,
            ).document

            val servers = playerDoc.select(".embeding ul li")

            coroutineScope {
                servers.map { server ->
                    async {
                        val embedSource = server.attr("data-embed") ?: return@async
                        if (embedSource.isEmpty()) return@async
                        val num = server.text().trim().ifEmpty { null }
                        val serverUrl = fixUrl(embedSource)
                        val host = runCatching { URL(serverUrl).host }.getOrDefault("")
                        val got = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
                        val collect: (ExtractorLink) -> Unit = { got.add(it) }

                        withTimeoutOrNull(10_000L) {
                            try {
                                val uri = URL(serverUrl)
                                val domain = "${uri.protocol}://${uri.host}/"
                                val origin = domain.removeSuffix("/")
                                val serverName = uri.host.replace("www.", "").lowercase()

                                when {
                                    serverName.contains("vfaststream") -> {
                                        if (extractVfastStream(serverUrl, collect)) return@withTimeoutOrNull
                                    }
                                    serverName.contains("byselapuix") -> {
                                        if (extractByselapuix(serverUrl, subtitleCallback, collect)) return@withTimeoutOrNull
                                    }
                                }

                                loadExtractor(serverUrl, resolvedXtgoUrl, subtitleCallback, collect)
                                // the built-in extractor already produced links: skip the manual page fetch (duplicates + time)
                                if (got.isNotEmpty()) return@withTimeoutOrNull

                                val serverResponse = app.get(
                                    serverUrl,
                                    headers = mapOf(
                                        "Referer" to resolvedXtgoUrl,
                                        "User-Agent" to appUserAgent,
                                    ),
                                    timeout = 8,
                                )
                                if (serverResponse.code == 200) {
                                    val content = extractLogic(serverResponse.text)
                                    val videoLink = findMediaUrl(content)

                                    if (!videoLink.isNullOrEmpty()) {
                                        val finalVideoUrl = fixUrl(videoLink)
                                        val streamHeaders = mapOf(
                                            "User-Agent" to appUserAgent,
                                            "Accept" to "*/*",
                                            "Origin" to origin,
                                            "Referer" to domain,
                                        )
                                        collect(
                                            newExtractorLink(
                                                source = name,
                                                name = serverName,
                                                url = finalVideoUrl,
                                            ) {
                                                referer = domain
                                                quality = Qualities.Unknown.value
                                                headers = streamHeaders
                                            }
                                        )
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                        // links gathered before a timeout are still emitted
                        emitLinks(num, host, got, callback, version)
                    }
                }.awaitAll()
            }
        }

        return true
    }
}
