package com.phoenix

import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class AnimePhoenixProvider : MainAPI() {
    override var mainUrl = "https://anime-phoenix.com"
    override var name = "anime-phoenix"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie
    )

    private val userAgent = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"
    private var savedCookies: String? = null
    private val cfMutex = Mutex()

    private fun buildHeaders(referer: String? = null): MutableMap<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to userAgent,
            "Referer" to (referer ?: mainUrl),
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
            "Upgrade-Insecure-Requests" to "1"
        )
        savedCookies?.let { headers["Cookie"] = it }
        return headers
    }

    private suspend fun httpGet(url: String, referer: String? = null): NiceResponse {
        var currentRequestUrl = url
        var headers = buildHeaders(referer)

        var res = app.get(currentRequestUrl, headers = headers, timeout = 30)
        if (res.code in listOf(403, 503, 429)) {
            cfMutex.withLock {
                val currentCookies = CookieManager.getInstance().getCookie(currentRequestUrl)
                if (currentCookies != null && currentCookies != savedCookies && currentCookies.contains("cf_clearance")) {
                    savedCookies = currentCookies
                } else {
                    val activity = CommonActivity.activity
                    if (activity != null) {
                        val solverResult = CloudflareSolver.solve(activity, currentRequestUrl, userAgent)
                        if (solverResult != null) {
                            if (!solverResult.cookies.isNullOrEmpty()) {
                                savedCookies = solverResult.cookies
                            }
                            if (solverResult.finalUrl != currentRequestUrl) {
                                try {
                                    val newHost = URL(solverResult.finalUrl).host
                                    mainUrl = "https://$newHost"
                                } catch (_: Exception) {}
                                currentRequestUrl = solverResult.finalUrl
                            }
                        }
                    }
                }
            }
            headers = buildHeaders(referer)
            res = app.get(currentRequestUrl, headers = headers, timeout = 30)
        }
        return res
    }

    private suspend fun httpPost(url: String, data: Map<String, String>, referer: String? = null): NiceResponse {
        var currentRequestUrl = url
        var headers = buildHeaders(referer).apply {
            put("X-Requested-With", "XMLHttpRequest")
            put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
        }

        var res = app.post(currentRequestUrl, data = data, headers = headers, timeout = 30)
        if (res.code in listOf(403, 503, 429)) {
            cfMutex.withLock {
                val currentCookies = CookieManager.getInstance().getCookie(currentRequestUrl)
                if (currentCookies != null && currentCookies != savedCookies && currentCookies.contains("cf_clearance")) {
                    savedCookies = currentCookies
                } else {
                    val activity = CommonActivity.activity
                    if (activity != null) {
                        val solverResult = CloudflareSolver.solve(activity, currentRequestUrl, userAgent)
                        if (solverResult != null) {
                            if (!solverResult.cookies.isNullOrEmpty()) {
                                savedCookies = solverResult.cookies
                            }
                            if (solverResult.finalUrl != currentRequestUrl) {
                                try {
                                    val newHost = URL(solverResult.finalUrl).host
                                    mainUrl = "https://$newHost"
                                } catch (_: Exception) {}
                                currentRequestUrl = solverResult.finalUrl
                            }
                        }
                    }
                }
            }
            headers = buildHeaders(referer).apply {
                put("X-Requested-With", "XMLHttpRequest")
                put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            }
            res = app.post(currentRequestUrl, data = data, headers = headers, timeout = 30)
        }
        return res
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse? {
        val url = if (page == 1) mainUrl else "$mainUrl/page/$page/"
        val document = try {
            httpGet(url).document
        } catch (e: Exception) {
            return null
        }

        val homePageRows = mutableListOf<HomePageList>()
        val latestSection = document.selectFirst("main.FJ-Phoenix-Anastasia-Latest")
        if (latestSection != null) {
            val sectionTitle = latestSection.selectFirst("h2.FJ-Phoenix-Anastasia-Title")?.text() ?: "آخر الحلقات المضافة"
            val latestItems = latestSection.select("a.FJ-Phoenix-Anastasia-EpCard").mapNotNull { card ->
                val cardName = card.selectFirst(".FJ-Phoenix-Anastasia-EpCard-Name")?.text() ?: return@mapNotNull null
                val epMeta = card.selectFirst(".FJ-Phoenix-Anastasia-EpCard-MetaModern")?.text() ?: ""
                val cleanTitle = if (epMeta.isNotEmpty()) "$cardName - $epMeta" else cardName
                val href = card.attr("href") ?: return@mapNotNull null
                val cleanHref = if (href.startsWith("http")) href else "$mainUrl$href"
                val poster = card.selectFirst("img.FJ-Phoenix-Anastasia-EpCard-Img")?.attr("src")

                newAnimeSearchResponse(cleanTitle, cleanHref, TvType.Anime).apply {
                    this.posterUrl = poster
                }
            }
            if (latestItems.isNotEmpty()) {
                homePageRows.add(HomePageList(sectionTitle, latestItems.map { it as SearchResponse }))
            }
        }
        val columns = document.select("section.home-cols div.home-cols-col")
        columns.forEach { col ->
            val colTitle = col.selectFirst("h2.home-cols-title")?.text() ?: ""
            val colItems = col.select("a.home-cols-card").mapNotNull { card ->
                val title = card.selectFirst("h3.home-cols-name")?.text() ?: return@mapNotNull null
                val href = card.attr("href") ?: return@mapNotNull null
                val cleanHref = if (href.startsWith("http")) href else "$mainUrl$href"
                val poster = card.selectFirst("img.home-cols-thumb")?.attr("src")
                val isMovie = href.contains("/movies/")

                newAnimeSearchResponse(title, cleanHref, if (isMovie) TvType.AnimeMovie else TvType.Anime).apply {
                    this.posterUrl = poster
                }
            }
            if (colTitle.isNotEmpty() && colItems.isNotEmpty()) {
                homePageRows.add(HomePageList(colTitle, colItems.map { it as SearchResponse }))
            }
        }
        val movieSections = document.select("section.FJ-Phoenix-Anastasia-Movies")
        movieSections.forEach { section ->
            val sectionTitle = section.selectFirst(".FJ-Phoenix-Anastasia-Title")?.text() ?: ""
            val items = section.select("a.FJ-Phoenix-Anastasia-EpCard").mapNotNull { card ->
                val title = card.selectFirst(".FJ-Phoenix-Anastasia-EpCard-Name")?.text() ?: return@mapNotNull null
                val href = card.attr("href") ?: return@mapNotNull null
                val cleanHref = if (href.startsWith("http")) href else "$mainUrl$href"
                val poster = card.selectFirst("img.FJ-Phoenix-Anastasia-EpCard-Img")?.attr("src")
                val isMovie = href.contains("/movies/")

                newAnimeSearchResponse(title, cleanHref, if (isMovie) TvType.AnimeMovie else TvType.Anime).apply {
                    this.posterUrl = poster
                }
            }
            if (sectionTitle.isNotEmpty() && items.isNotEmpty()) {
                homePageRows.add(HomePageList(sectionTitle, items.map { it as SearchResponse }))
            }
        }
        return newHomePageResponse(homePageRows, hasNext = true)
    }

    private suspend fun getNonce(query: String): String {
        return try {
            val searchLandingUrl = "$mainUrl/search/?q=${URLEncoder.encode(query, "UTF-8")}"
            val html = httpGet(searchLandingUrl).text
            val nonceRegex = """"nonce"\s*:\s*"([a-f0-9]+)"""".toRegex()
            nonceRegex.find(html)?.groupValues?.get(1) ?: "25ccbcb8fb"
        } catch (e: Exception) {
            "25ccbcb8fb"
        }
    }

    private fun parseSearchJson(jsonStr: String): List<SearchResponse> {
        val searchResults = mutableListOf<SearchResponse>()
        try {
            val root = if (jsonStr.trim().startsWith("[")) {
                org.json.JSONArray(jsonStr)
            } else {
                val obj = JSONObject(jsonStr)
                when {
                    obj.has("data") && obj.get("data") is JSONObject -> {
                        val dataObj = obj.getJSONObject("data")
                        dataObj.optJSONArray("results") ?: dataObj.optJSONArray("items")
                    }
                    obj.has("data") && obj.get("data") is org.json.JSONArray -> {
                        obj.getJSONArray("data")
                    }
                    obj.has("results") -> obj.optJSONArray("results")
                    obj.has("items") -> obj.optJSONArray("items")
                    else -> null
                }
            } ?: return emptyList()

            for (i in 0 until root.length()) {
                val item = root.optJSONObject(i) ?: continue
                val titleAr = item.optString("title_ar")
                val titleEn = item.optString("title_en")
                val titleDefault = item.optString("title")
                val name = item.optString("name")
                val title = when {
                    titleAr.isNotBlank() -> titleAr
                    titleEn.isNotBlank() -> titleEn
                    titleDefault.isNotBlank() -> titleDefault
                    name.isNotBlank() -> name
                    else -> ""
                }
                val href = item.optString("url").ifEmpty { item.optString("link") }
                val poster = item.optString("thumbnail_url").ifEmpty {
                    item.optString("thumbnail").ifEmpty { item.optString("poster") }
                }
                val itemType = item.optString("item_type").ifEmpty { item.optString("type") }

                val tvType = if (itemType == "movie" || href.contains("/movies/")) TvType.AnimeMovie else TvType.Anime

                if (title.isNotEmpty() && href.isNotEmpty()) {
                    searchResults.add(
                        newAnimeSearchResponse(title, href, tvType).apply {
                            this.posterUrl = poster
                        }
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return searchResults
    }
    private fun computeSearchSignature(
        query: String,
        timestamp: Long,
        publicKey: String,
        type: String = "all",
        genre: String = "",
        status: String = "",
        year: String = "",
        season: String = "",
        page: Int = 1,
        sort: String = "relevance"
    ): String {
        return try {
            val canonical = "$timestamp:$query:$type:$genre:$status:$year:$season:$page:$sort"
            val mac = Mac.getInstance("HmacSHA256")
            val secretKey = SecretKeySpec(publicKey.toByteArray(Charsets.UTF_8), "HmacSHA256")
            mac.init(secretKey)
            val hashBytes = mac.doFinal(canonical.toByteArray(Charsets.UTF_8))
            hashBytes.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            ""
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val searchLandingUrl = "$mainUrl/search/?q=${URLEncoder.encode(query, "UTF-8")}"
        val pageHtml = try {
            httpGet(searchLandingUrl).text
        } catch (e: Exception) {
            ""
        }

        val publicKey = Regex(""""public_key"\s*:\s*"([^"]+)"""")
            .find(pageHtml)?.groupValues?.get(1)
            ?: "c8052e98457156515d839dd050a95ac1b862437995778d89422a45f117478009"

        val rawApiUrl = Regex(""""api_url"\s*:\s*"([^"]+)"""")
            .find(pageHtml)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: "$mainUrl/api/search.php"
        val ts = System.currentTimeMillis() / 1000
        val signature = computeSearchSignature(query = query, timestamp = ts, publicKey = publicKey)
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val apiUrl = "$rawApiUrl?q=$encodedQ&type=all&sort=relevance&page=1&per_page=25&dropdown=0"

        val searchHeaders = buildHeaders(referer = searchLandingUrl).apply {
            put("X-Requested-With", "XMLHttpRequest")
            put("Accept", "application/json, text/javascript, */*; q=0.01")
            if (signature.isNotEmpty()) {
                put("X-PX-Timestamp", ts.toString())
                put("X-PX-Signature", signature)
            }
        }
        try {
            val responseText = app.get(apiUrl, headers = searchHeaders).text
            val json = JSONObject(responseText)

            if (json.optBoolean("success")) {
                val data = json.optJSONObject("data") ?: return emptyList()
                val resultsArray = data.optJSONArray("results") ?: return emptyList()
                val searchResults = mutableListOf<SearchResponse>()

                for (i in 0 until resultsArray.length()) {
                    val item = resultsArray.optJSONObject(i) ?: continue
                    val titleAr = item.optString("title_ar")
                    val titleEn = item.optString("title_en")
                    val title = if (titleAr.isNotBlank()) titleAr else titleEn
                    val href = item.optString("url")
                    val poster = item.optString("thumbnail_url")
                    val itemType = item.optString("item_type")

                    if (title.isNotEmpty() && href.isNotEmpty()) {
                        val tvType = if (itemType == "movie" || href.contains("/movies/")) {
                            TvType.AnimeMovie
                        } else {
                            TvType.Anime
                        }

                        searchResults.add(
                            newAnimeSearchResponse(title, href, tvType).apply {
                                this.posterUrl = poster
                            }
                        )
                    }
                }
                return searchResults
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return emptyList()
    }
    override suspend fun load(url: String): LoadResponse? {
        println("AnimePhoenix_DEBUG: Entering load() with url = $url")
        Log.d("AnimePhoenix", "Entering load() with url = $url")

        val response = try {
            httpGet(url)
        } catch (e: Exception) {
            println("AnimePhoenix_DEBUG: Exception during httpGet(url): ${e.message}")
            return null
        }

        val finalUrl = response.url
        val document = response.document

        val title = document.selectFirst("h1.FJ-Phoenix-Hero-Title")?.text()
            ?: document.selectFirst("h1.FJ-CC-Title")?.text()
            ?: document.selectFirst("h1")?.text()
            ?: ""
        val poster = document.selectFirst(".FJ-Phoenix-Hero-Poster img")?.attr("src")
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        val description = document.selectFirst(".FJ-Phoenix-Desc-Full")?.text()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")
        val isMovie = finalUrl.contains("/movies/")

        if (isMovie) {
            val watchBtn = document.selectFirst("a.FJ-Btn-Watch")
            val watchUrl = watchBtn?.attr("href") ?: "$finalUrl/watch"

            return newMovieLoadResponse(title, finalUrl, TvType.AnimeMovie, watchUrl).apply {
                this.posterUrl = poster
                this.plot = description
            }
        } else {
            val episodes = mutableListOf<Episode>()
            val isEpisodeUrl = finalUrl.contains("/episodes/")
            val parentAnimeUrl = if (isEpisodeUrl) {
                document.select("a[href*='/animes/'], a[href*='/series/'], a[href*='/tvshows/']").mapNotNull {
                    it.attr("href")
                }.firstOrNull { it.contains("/animes/") || it.contains("/series/") }?.let { fixUrlNull(it) }
            } else {
                null
            }
            val baseSeriesUrl = parentAnimeUrl ?: finalUrl
            val episodesPageUrl = if (baseSeriesUrl.contains("/episodes/")) {
                null // إذا لم نجد صفحة الأنمي وبقينا في رابط الحلقة، لا نضف /episodes/
            } else {
                "${baseSeriesUrl.removeSuffix("/")}/episodes/"
            }
            if (episodesPageUrl != null) {
                try {
                    val epResponse = httpGet(episodesPageUrl, referer = finalUrl)
                    if (epResponse.code in 200..299) {
                        val epDocument = epResponse.document
                        val epHtml = epResponse.text
                        val firstGroup = epDocument.select("div#episodesGrid a.FJ-episode-wrap").mapNotNull { item ->
                            val titleEl = item.selectFirst(".FJ-Phoenix-Anastasia-EpCard-Name")
                            val epTitle = titleEl?.text() ?: return@mapNotNull null
                            val epUrl = item.attr("href") ?: return@mapNotNull null
                            val cleanTitle = epTitle.replace("\\s+".toRegex(), " ").trim()
                            val epNum = """(\d+)$""".toRegex().find(cleanTitle)?.groupValues?.get(1)?.toIntOrNull()

                            newEpisode(epUrl) {
                                this.name = cleanTitle
                                this.episode = epNum
                                this.season = 1
                                this.posterUrl = poster
                            }
                        }

                        if (firstGroup.isNotEmpty()) {
                            episodes.addAll(firstGroup)
                            val tokenRegex = """"token"\s*:\s*"([^"]+)"""".toRegex()
                            val sigRegex = """"sig"\s*:\s*"([^"]+)"""".toRegex()

                            val token = tokenRegex.find(epHtml)?.groupValues?.get(1)
                            val sig = sigRegex.find(epHtml)?.groupValues?.get(1)
                            val paginationEl = epDocument.selectFirst("#pagination") ?: epDocument.selectFirst(".FJ-Phoenix-Anastasia-Pagination-Wrap")
                            val totalPages = paginationEl?.attr("data-total")?.toIntOrNull() ?: 1

                            if (totalPages > 1 && token != null && sig != null) {
                                val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php?action=fj_get_episodes&token=${URLEncoder.encode(token, "UTF-8")}&sig=$sig&page=$totalPages&sort=oldest&search="
                                val ajaxResponse = httpGet(ajaxUrl, referer = episodesPageUrl).text
                                val json = JSONObject(ajaxResponse)

                                if (json.optBoolean("success")) {
                                    val data = json.getJSONObject("data")
                                    val html = data.optString("html")
                                    if (html.isNotEmpty()) {
                                        val lastPageDoc = Jsoup.parse(html)
                                        val lastGroup = lastPageDoc.select("a.FJ-episode-wrap").mapNotNull { item ->
                                            val titleEl = item.selectFirst(".FJ-Phoenix-Anastasia-EpCard-Name")
                                            val epTitle = titleEl?.text() ?: return@mapNotNull null
                                            val epUrl = item.attr("href") ?: return@mapNotNull null
                                            val cleanTitle = epTitle.replace("\\s+".toRegex(), " ").trim()
                                            val epNum = """(\d+)$""".toRegex().find(cleanTitle)?.groupValues?.get(1)?.toIntOrNull()

                                            newEpisode(epUrl) {
                                                this.name = cleanTitle
                                                this.episode = epNum
                                                this.season = 1
                                                this.posterUrl = poster
                                            }
                                        }

                                        if (lastGroup.isNotEmpty()) {
                                            val sampleEp = firstGroup.first()
                                            val sampleTitle = sampleEp.name ?: ""
                                            val sampleUrl = sampleEp.data

                                            val titlePrefix = sampleTitle.replace("""\d+$""".toRegex(), "")
                                            val urlPrefix = sampleUrl.replace("""\d+$""".toRegex(), "")

                                            val startNum = (firstGroup.last().episode ?: firstGroup.size) + 1
                                            val endNum = (lastGroup.first().episode ?: 1000) - 1

                                            val middleEpisodes = mutableListOf<Episode>()
                                            for (num in startNum..endNum) {
                                                middleEpisodes.add(newEpisode("$urlPrefix$num") {
                                                    this.name = "$titlePrefix$num"
                                                    this.episode = num
                                                    this.season = 1
                                                    this.posterUrl = poster
                                                })
                                            }

                                            episodes.addAll(middleEpisodes)
                                            episodes.addAll(lastGroup)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    println("AnimePhoenix_DEBUG: Error fetching /episodes/: ${e.message}")
                }
            }
            if (episodes.isEmpty()) {
                val epPills = document.select("div.FJ-EpsGrid a, div#episodesGrid a.FJ-episode-wrap, ul.episodes-list a")
                if (epPills.isNotEmpty()) {
                    epPills.reversed().forEachIndexed { index, pill ->
                        val epTitle = pill.attr("title").ifEmpty { pill.text().ifEmpty { "الحلقة" } }
                        val epUrl = pill.attr("href")
                        val epNum = """(\d+)$""".toRegex().find(epTitle)?.groupValues?.get(1)?.toIntOrNull() ?: (index + 1)
                        if (epUrl.isNotEmpty()) {
                            episodes.add(newEpisode(epUrl) {
                                this.name = epTitle
                                this.episode = epNum
                                this.season = 1
                                this.posterUrl = poster
                            })
                        }
                    }
                }
            }
            if (episodes.isEmpty() && isEpisodeUrl) {
                val epNum = """(\d+)$""".toRegex().find(finalUrl)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                episodes.add(newEpisode(finalUrl) {
                    this.name = title.ifEmpty { "الحلقة 1" }
                    this.episode = epNum
                    this.season = 1
                    this.posterUrl = poster
                })
            }

            println("AnimePhoenix_DEBUG: Total successfully extracted episodes count = ${episodes.size}")
            return newTvSeriesLoadResponse(title, finalUrl, TvType.Anime, episodes).apply {
                this.posterUrl = poster
                this.plot = description
            }
        }
    }
    override suspend fun loadLinks(
        data: String,
        isCdn: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = try {
            httpGet(data).document
        } catch (e: Exception) {
            return false
        }

        val vaultPayloads = decodePxVaultWatchSlots(document)
        val serverPayloads = mutableListOf<JSONObject>()

        val serverLinks = document.select("a.server-link")
        if (vaultPayloads.isNotEmpty()) {
            serverLinks.forEach { sLink ->
                val slotKey = sLink.attr("data-k")
                val obj = if (slotKey.isNotEmpty()) vaultPayloads[slotKey] else null
                if (obj != null) {
                    serverPayloads.add(obj)
                }
            }
            if (serverPayloads.isEmpty()) {
                serverPayloads.addAll(vaultPayloads.values)
            }
        }

        if (serverPayloads.isEmpty()) {
            serverLinks.forEach { sLink ->
                val rawData = sLink.attr("data-server")
                if (rawData.isNotEmpty()) {
                    try {
                        val decodedBytes = Base64.decode(rawData, Base64.DEFAULT)
                        val decodedStr = String(decodedBytes, Charsets.UTF_8)
                        val unquotedJson = URLDecoder.decode(decodedStr, "UTF-8")
                        serverPayloads.add(JSONObject(unquotedJson))
                    } catch (_: Exception) {
                    }
                }
            }
        }

        var emittedAny = false
        serverPayloads.forEach { serverInfo ->
            try {
                val name = serverInfo.optString("name", "Phoenix Server")
                val linkType = serverInfo.optString("type")
                val videoUrl = serverInfo.optString("link")

                if (videoUrl.isNotEmpty()) {
                    val finalUrl = if (linkType == "iframe" && videoUrl.contains("<iframe")) {
                        Jsoup.parse(videoUrl).selectFirst("iframe")?.attr("src") ?: ""
                    } else {
                        videoUrl
                    }

                    if (finalUrl.isNotEmpty()) {
                        val guessedQuality = when {
                            finalUrl.contains("1080") -> Qualities.P1080.value
                            finalUrl.contains("720") -> Qualities.P720.value
                            finalUrl.contains("480") -> Qualities.P480.value
                            else -> Qualities.Unknown.value
                        }
                        if (finalUrl.contains("drive.google.com", ignoreCase = true)) {
                            val fileId = """/file/d/([0-9A-Za-z_-]{10,})""".toRegex().find(finalUrl)?.groupValues?.get(1)
                                ?: """[?&]id=([0-9A-Za-z_-]{10,})""".toRegex().find(finalUrl)?.groupValues?.get(1)

                            if (!fileId.isNullOrBlank()) {
                                val directDriveUrl = "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
                                callback.invoke(
                                    newExtractorLink(
                                        source = this.name,
                                        name = "$name (GDrive Direct)",
                                        url = directDriveUrl,
                                    ) {
                                        this.referer = "https://drive.google.com/"
                                        this.quality = guessedQuality
                                    }
                                )
                                emittedAny = true
                            } else {
                                if (loadExtractor(finalUrl, subtitleCallback, callback)) emittedAny = true
                            }
                        } else if (linkType == "direct") {
                            callback.invoke(
                                newExtractorLink(
                                    this.name,
                                    name,
                                    finalUrl,
                                ) {
                                    this.referer = "$mainUrl/"
                                    this.quality = guessedQuality
                                    this.headers = mapOf(
                                        "User-Agent" to userAgent,
                                        "Referer" to "$mainUrl/"
                                    )
                                }
                            )
                            emittedAny = true
                        } else {
                            if (loadExtractor(finalUrl, subtitleCallback, callback)) emittedAny = true
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return emittedAny
    }

    private fun decodePxVaultWatchSlots(document: org.jsoup.nodes.Document): Map<String, JSONObject> {
        val out = linkedMapOf<String, JSONObject>()
        val vltEl = document.selectFirst("#px-vlt") ?: return out
        val vkStyle = document.selectFirst("#px-vk")?.html() ?: document.html()
        val s1 = vltEl.attr("data-s").trim()
        val s2 = Regex("""--px-vt\s*:\s*["']([^"']+)["']""").find(vkStyle)?.groupValues?.get(1)?.trim() ?: return out
        val b64 = vltEl.data().ifBlank { vltEl.text() }.trim()
        if (s1.isEmpty() || s2.isEmpty() || b64.isEmpty()) return out

        fun b64UrlDecode(s: String): ByteArray? {
            var clean = s.trim().replace('-', '+').replace('_', '/')
            if (clean.isEmpty() || clean.length % 4 == 1) return null
            while (clean.length % 4 != 0) clean += "="
            return try {
                Base64.decode(clean, Base64.DEFAULT)
            } catch (_: Exception) {
                null
            }
        }

        fun toUint32Array4(bytes: ByteArray?): IntArray? {
            if (bytes == null || bytes.size != 16) return null
            return IntArray(4) { i ->
                val o = i * 4
                (bytes[o].toInt() and 0xff) or
                    ((bytes[o + 1].toInt() and 0xff) shl 8) or
                    ((bytes[o + 2].toInt() and 0xff) shl 16) or
                    ((bytes[o + 3].toInt() and 0xff) shl 24)
            }
        }

        fun rotl(v: Int, n: Int): Int = (v shl n) or (v ushr (32 - n))

        fun qr(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
            s[a] = s[a] + s[b]; s[d] = rotl(s[d] xor s[a], 16)
            s[c] = s[c] + s[d]; s[b] = rotl(s[b] xor s[c], 12)
            s[a] = s[a] + s[b]; s[d] = rotl(s[d] xor s[a], 8)
            s[c] = s[c] + s[d]; s[b] = rotl(s[b] xor s[c], 7)
        }

        fun pm(s: IntArray) {
            repeat(10) {
                qr(s, 0, 4, 8, 12); qr(s, 1, 5, 9, 13); qr(s, 2, 6, 10, 14); qr(s, 3, 7, 11, 15)
                qr(s, 0, 5, 10, 15); qr(s, 1, 6, 11, 12); qr(s, 2, 7, 8, 13); qr(s, 3, 4, 9, 14)
            }
        }

        fun kInit(): IntArray {
            val c = intArrayOf(
                0x56984134, 0x8ee122eb.toInt(), 0x12d1025b, 0x829bd3de.toInt(),
                0x49c359d8, 0x8ae717ee.toInt(), 0x15997d96, 0x58d344e1
            )
            val m = 0x3c91a753
            var a = 0x556b1f33 xor 0x25134902
            val q = (0xdf1f75ad xor 0x41280c14).toInt()
            val y = (0xd5d1f77d xor 0x17635948).toInt()
            val z = IntArray(8)
            for (i in 0 until 8) {
                var x = (c[i] xor (m xor (i * 0x09172b3d))) xor a
                x = x + q + ((i + 1) shl 24)
                x = rotl(x, 13)
                x = x xor (x ushr 16)
                a = (a + x) xor y
                z[i] = x
            }
            return z
        }

        fun st(p1: IntArray, p2: IntArray, p3: IntArray, si: Int, ct: Int, dm: Int): IntArray {
            return intArrayOf(
                p3[0], p3[1], p3[2], p3[3],
                p1[0] xor p3[4], p1[1] xor p3[5], p1[2] xor p3[6], p1[3] xor p3[7],
                p2[0] xor p3[7], p2[1] xor p3[6], p2[2] xor p3[5], p2[3] xor p3[4],
                ct, si, dm, ((p1[0] + p2[3]) + si) xor p3[4]
            )
        }

        fun bw(init: IntArray): IntArray {
            val w = init.copyOf()
            pm(w)
            for (i in 0 until 16) w[i] = w[i] + init[i]
            return w
        }

        val p1 = toUint32Array4(b64UrlDecode(s1)) ?: return out
        val p2 = toUint32Array4(b64UrlDecode(s2)) ?: return out
        val raw = b64UrlDecode(b64) ?: return out
        if (raw.size < 6) return out
        if (raw[0] != 0x50.toByte() || raw[1] != 0x58.toByte() || raw[2] != 0x56.toByte() || raw[3] != 0x31.toByte()) {
            return out
        }

        val p3 = kInit()
        val dk = 0x68707712 xor 0x23232323
        val dm = 0x6e626012 xor 0x23232323
        val cnt = (raw[4].toInt() and 0xff) or ((raw[5].toInt() and 0xff) shl 8)
        var off = 6

        for (si in 0 until cnt) {
            if (off + 1 > raw.size) break
            val il = raw[off++].toInt() and 0xff
            if (off + il + 9 > raw.size) break
            val idOff = off
            val slotId = String(raw, off, il, Charsets.UTF_8)
            off += il
            val tb = raw[off++].toInt() and 0xff
            val el = (raw[off].toInt() and 0xff) or
                ((raw[off + 1].toInt() and 0xff) shl 8) or
                ((raw[off + 2].toInt() and 0xff) shl 16) or
                ((raw[off + 3].toInt() and 0xff) shl 24)
            off += 4
            val m32 = (raw[off].toInt() and 0xff) or
                ((raw[off + 1].toInt() and 0xff) shl 8) or
                ((raw[off + 2].toInt() and 0xff) shl 16) or
                ((raw[off + 3].toInt() and 0xff) shl 24)
            off += 4
            if (el < 0 || off + el > raw.size) break

            if (tb != 0x77) {
                off += el
                continue
            }

            val pt = ByteArray(el)
            var ct = 0
            var p = 0
            while (p < el) {
                val ks = bw(st(p1, p2, p3, si, ct++, dk))
                val cl = minOf(64, el - p)
                for (q in 0 until cl) {
                    val keyByte = (ks[q ushr 2] ushr ((q and 3) * 8)) and 0xff
                    pt[p + q] = ((raw[off + p + q].toInt() and 0xff) xor keyByte).toByte()
                }
                p += 64
            }

            val ms = bw(st(p1, p2, p3, si, 0, dm))
            val ml = 2 + il + 4 + el + 1
            val pl = (ml + 31) and 31.inv()
            val mb = ByteArray(pl)
            mb[0] = tb.toByte()
            mb[1] = il.toByte()
            System.arraycopy(raw, idOff, mb, 2, il)
            mb[2 + il] = (el and 0xff).toByte()
            mb[3 + il] = ((el ushr 8) and 0xff).toByte()
            mb[4 + il] = ((el ushr 16) and 0xff).toByte()
            mb[5 + il] = ((el ushr 24) and 0xff).toByte()
            System.arraycopy(pt, 0, mb, 6 + il, el)
            mb[6 + il + el] = 0x80.toByte()

            var mo = 0
            while (mo < pl) {
                for (wi in 0 until 8) {
                    val wp = mo + wi * 4
                    val wd = (mb[wp].toInt() and 0xff) or
                        ((mb[wp + 1].toInt() and 0xff) shl 8) or
                        ((mb[wp + 2].toInt() and 0xff) shl 16) or
                        ((mb[wp + 3].toInt() and 0xff) shl 24)
                    ms[wi] = ms[wi] xor wd
                }
                pm(ms)
                mo += 32
            }
            val cm = ms[0] xor ms[4] xor ms[8] xor ms[12]
            off += el
            if (cm != m32) continue

            try {
                val obj = JSONObject(String(pt, Charsets.UTF_8))
                if (obj.optString("link").isNotBlank()) {
                    out[slotId] = obj
                }
            } catch (_: Exception) {
            }
        }
        return out
    }
}
