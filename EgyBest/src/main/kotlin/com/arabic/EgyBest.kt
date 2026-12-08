package com.arabic

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class EgyBest : MainAPI() {
    override var mainUrl = "https://egybest.la"
    override var name = "EgyBest"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
    )

    override val mainPage = mainPageOf(
        "$mainUrl/movies" to "أفلام",
        "$mainUrl/series" to "مسلسلات",
    )

    private fun extractBootstrapData(html: String): JSONObject? {
        val marker = "window.bootstrapData"
        val idx = html.indexOf(marker)
        if (idx == -1) return null
        val start = html.indexOf('{', idx)
        if (start == -1) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until html.length) {
            val ch = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\') {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        return try {
                            JSONObject(html.substring(start, i + 1))
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }
        }
        return null
    }

    private fun JSONObject.toSearchResponse(): SearchResponse? {
        if (optString("model_type") != "title") return null
        val id = optInt("id", -1)
        if (id <= 0) return null
        val displayTitle = optString("original_title").trim().ifBlank { optString("name").trim() }
        if (displayTitle.isBlank()) return null
        val year = optInt("year", 0).takeIf { it > 0 }
        val poster = optString("poster").trim().ifBlank { null }
        val isSeries = optBoolean("is_series", false) || optString("type").equals("series", ignoreCase = true)
        val href = "$mainUrl/titles/$id/x"
        return if (isSeries) {
            newTvSeriesSearchResponse(displayTitle, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(displayTitle, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val html = app.get("${request.data}?page=$page").text
        val bootstrap = extractBootstrapData(html) ?: return newHomePageResponse(request.name, emptyList())
        val loaders = bootstrap.optJSONObject("loaders") ?: return newHomePageResponse(request.name, emptyList())
        val items = mutableListOf<SearchResponse>()
        val keys = loaders.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val loader = loaders.optJSONObject(k) ?: continue
            val arr = loader.optJSONObject("pagination")?.optJSONArray("data")
                ?: loader.optJSONArray("results")
                ?: continue
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.toSearchResponse()?.let { items.add(it) }
            }
        }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val html = app.get("$mainUrl/search/$encoded").text
        val bootstrap = extractBootstrapData(html) ?: return emptyList()
        val results = bootstrap.optJSONObject("loaders")
            ?.optJSONObject("searchPage")
            ?.optJSONArray("results")
            ?: return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until results.length()) {
            results.optJSONObject(i)?.toSearchResponse()?.let { out.add(it) }
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse? {
        val html = app.get(url).text
        val bootstrap = extractBootstrapData(html) ?: return null
        val titlePage = bootstrap.optJSONObject("loaders")?.optJSONObject("titlePage") ?: return null
        val titleObj = titlePage.optJSONObject("title") ?: return null

        val id = titleObj.optInt("id", -1)
        val displayTitle = titleObj.optString("original_title").trim().ifBlank { titleObj.optString("name").trim() }
        if (displayTitle.isBlank()) return null

        val poster = titleObj.optString("poster").trim().ifBlank { null }
        val backdrop = titleObj.optString("backdrop").trim().ifBlank { null }
        val plot = titleObj.optString("description").trim().ifBlank { null }
        val year = titleObj.optInt("year", 0).takeIf { it > 0 }
        val runtime = titleObj.optInt("runtime", 0).takeIf { it > 0 }
        val isSeries = titleObj.optBoolean("is_series", false) || titleObj.optString("type").equals("series", ignoreCase = true)

        if (!isSeries) {
            return newMovieLoadResponse(displayTitle, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.duration = runtime
            }
        }

        val episodeList = mutableListOf<Episode>()
        val seenSeasons = mutableSetOf<Int>()
        fun collectEpisodes(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val ep = arr.optJSONObject(i) ?: continue
                val sNum = ep.optInt("season_number", 0).takeIf { it > 0 } ?: continue
                val eNum = ep.optInt("episode_number", 0).takeIf { it > 0 } ?: continue
                seenSeasons.add(sNum)
                val epName = ep.optString("name").trim().ifBlank { null }
                val epPoster = ep.optString("poster").trim().ifBlank { null }
                val epPlot = ep.optString("description").trim().ifBlank { null }
                val epUrl = "$mainUrl/titles/$id/x/season/$sNum/episode/$eNum"
                episodeList.add(
                    newEpisode(epUrl) {
                        this.name = epName
                        this.season = sNum
                        this.episode = eNum
                        this.posterUrl = epPoster
                        this.description = epPlot
                    }
                )
            }
        }

        collectEpisodes(titlePage.optJSONObject("episodes")?.optJSONArray("data"))

        val seasonsArr = titlePage.optJSONObject("seasons")?.optJSONArray("data")
        if (seasonsArr != null) {
            for (i in 0 until seasonsArr.length()) {
                val sObj = seasonsArr.optJSONObject(i) ?: continue
                val sNum = sObj.optInt("number", 0).takeIf { it > 0 } ?: continue
                if (sNum !in seenSeasons) {
                    try {
                        val sHtml = app.get("$mainUrl/titles/$id/x/season/$sNum").text
                        val sBd = extractBootstrapData(sHtml)
                        val sEpArr = sBd?.optJSONObject("loaders")
                            ?.optJSONObject("seasonPage")
                            ?.optJSONObject("episodes")
                            ?.optJSONArray("data")
                            ?: sBd?.optJSONObject("loaders")
                                ?.optJSONObject("titlePage")
                                ?.optJSONObject("episodes")
                                ?.optJSONArray("data")
                        collectEpisodes(sEpArr)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        return newTvSeriesLoadResponse(displayTitle, url, TvType.TvSeries, episodeList.distinctBy { it.data }) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val html = app.get(data).text
        val bootstrap = extractBootstrapData(html) ?: return false
        val loaders = bootstrap.optJSONObject("loaders") ?: return false
        val videos = loaders.optJSONObject("episodePage")?.optJSONObject("episode")?.optJSONArray("videos")
            ?: loaders.optJSONObject("titlePage")?.optJSONObject("title")?.optJSONArray("videos")
            ?: return false

        var found = false
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            val type = v.optString("type")
            val src = v.optString("src").trim()
            if (src.isBlank()) continue
            if (type.equals("embed", ignoreCase = true) || type.isBlank()) {
                if (loadExtractor(src, mainUrl, subtitleCallback, callback)) {
                    found = true
                }
            }
        }
        return found
    }
}

class EgyBestVid : ExtractorApi() {
    override var name = "EgyBestVid"
    override var mainUrl = "https://egybestvid.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val ref = referer ?: "https://egybest.la/"
        val text = app.get(url, referer = ref).text
        val match = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(text) ?: return
        val m3u8Url = match.groupValues[1]
        M3u8Helper.generateM3u8(
            source = name,
            streamUrl = m3u8Url,
            referer = url,
            headers = mapOf("Referer" to url),
        ).forEach(callback)
    }
}
