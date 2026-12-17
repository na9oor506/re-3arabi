package com.lagradost.cloudstream3.snoanime

import android.util.Log
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SnoAnimeProvider : MainAPI() {
    override var mainUrl = SnoAnimeLogic.BASE_URL
    override var name = "SnoAnime"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "latest" to "أحدث الأنمي",
        "movies" to "أفلام الأنمي",
    )

    private val listMutex = Mutex()
    private var cachedList: List<SnoAnimeEntry> = emptyList()
    private var cachedAtMs: Long = 0L

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val all = getCatalogList()
        val items = when (request.data) {
            "movies" -> all.filter { it.type.equals("Movie", ignoreCase = true) }
            else -> all
        }
        val pageSize = 24
        val start = ((page - 1).coerceAtLeast(0)) * pageSize
        val slice = if (start < items.size) {
            items.subList(start, (start + pageSize).coerceAtMost(items.size))
        } else {
            emptyList()
        }
        val list = HomePageList(request.name, slice.map { it.toSearchResponse() })
        return newHomePageResponse(list, hasNext = start + pageSize < items.size)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val all = getCatalogList()
        return SnoAnimeLogic.searchCatalogEntries(all, trimmed).map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = extractIdFromUrl(url) ?: return null
        val detailUrl = "$mainUrl/api/anime_proxy.php?action=detail&id=$id&vr=2"
        val body = fetchAllowedText(detailUrl) ?: return null
        val detail = SnoAnimeLogic.parseDetailJson(body) ?: return null
        val posterUrl = resolveAllowedCoverUrl(detail.cover)
        val tvType = mapTvType(detail.type)
        val detailPageUrl = "$mainUrl/anime/$id"

        if (tvType == TvType.AnimeMovie) {
            val firstEpKey = detail.episodes.minByOrNull { it.num }?.epKey ?: "1"
            val epUrl = buildEpisodeSourcesUrl(detail.id, firstEpKey)
            return newMovieLoadResponse(detail.title, detailPageUrl, TvType.AnimeMovie, epUrl) {
                this.posterUrl = posterUrl
                this.year = detail.year
                this.plot = detail.desc
                this.tags = detail.genres
            }
        }

        val seasonNum = SnoAnimeLogic.extractSeasonNumber(detail.title)
        val episodes = detail.episodes
            .sortedBy { it.num }
            .map { ep ->
                val epUrl = buildEpisodeSourcesUrl(detail.id, ep.epKey)
                newEpisode(epUrl) {
                    this.name = ep.title ?: "الحلقة ${ep.num}"
                    this.episode = ep.num
                    this.season = seasonNum
                }
            }

        return newAnimeLoadResponse(detail.title, detailPageUrl, tvType) {
            this.posterUrl = posterUrl
            this.plot = detail.desc
            this.tags = detail.genres
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (!SnoAnimeLogic.isAllowedHost(data)) {
            Log.d(TAG, "loadLinks_blocked_host")
            return false
        }
        val body = fetchAllowedText(data) ?: return false
        val sources = SnoAnimeLogic.parseEpisodeSourcesJson(body)
        if (sources.isEmpty()) return false

        var emittedAny = false
        for (source in sources) {
            if (!SnoAnimeLogic.isAllowedHost(source.url)) {
                Log.d(TAG, "source_blocked_host")
                continue
            }
            val qualityValue = when (source.quality.uppercase()) {
                "HD" -> Qualities.P720.value
                "FHD", "1080P" -> Qualities.P1080.value
                "SD" -> Qualities.P480.value
                else -> Qualities.Unknown.value
            }
            val link = newExtractorLink(
                source = "$name (${source.quality}) • ${SnoAnimeLogic.BURNED_IN_ARABIC_TAG}",
                name = "$name (${source.quality}) • ${SnoAnimeLogic.BURNED_IN_ARABIC_TAG}",
                url = source.url,
                type = ExtractorLinkType.VIDEO,
            ) {
                this.quality = qualityValue
            }
            callback(link)
            emittedAny = true
        }
        return emittedAny
    }

    private suspend fun getCatalogList(): List<SnoAnimeEntry> = listMutex.withLock {
        val now = System.currentTimeMillis()
        if (cachedList.isNotEmpty() && now - cachedAtMs < LIST_CACHE_TTL_MS) {
            return cachedList
        }
        val listUrl = "$mainUrl/api/anime_proxy.php?action=list"
        val body = fetchAllowedText(listUrl)
        if (body != null) {
            val parsed = SnoAnimeLogic.parseListJson(body)
            if (parsed.isNotEmpty()) {
                cachedList = parsed
                cachedAtMs = now
                return parsed
            }
        }
        return cachedList
    }

    private suspend fun fetchAllowedText(url: String): String? {
        if (!SnoAnimeLogic.isAllowedHost(url)) {
            Log.d(TAG, "request_blocked_host")
            return null
        }
        return try {
            val response = app.get(
                url,
                headers = mapOf("User-Agent" to DEFAULT_USER_AGENT),
                timeout = 25,
                allowRedirects = false,
            )
            if (response.url.isNotBlank() && !SnoAnimeLogic.isAllowedHost(response.url)) {
                Log.w(TAG, "redirect_blocked_host")
                return null
            }
            val code = response.code
            if (code == 401 || code == 403 || code == 503) {
                Log.w(TAG, "blocked_status=$code")
                return null
            }
            val text = response.text
            if (SnoAnimeLogic.isChallengePage(text)) {
                Log.w(TAG, "challenge_detected")
                return null
            }
            if (code !in 200..299) {
                Log.w(TAG, "http_status=$code")
                return null
            }
            text
        } catch (e: Exception) {
            Log.w(TAG, "request_failed=${e.javaClass.simpleName}")
            null
        }
    }

    private fun SnoAnimeEntry.toSearchResponse(): SearchResponse {
        val itemUrl = "$mainUrl/anime/$id"
        val tvType = mapTvType(type)
        return newAnimeSearchResponse(title, itemUrl, tvType) {
            this.posterUrl = resolveAllowedCoverUrl(cover)
            this.year = if (tvType == TvType.AnimeMovie) this@toSearchResponse.year else null
        }
    }

    private fun resolveAllowedCoverUrl(cover: String?): String? {
        val clean = cover?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val full = if (clean.startsWith("/")) "$mainUrl$clean" else clean
        return full.takeIf(SnoAnimeLogic::isAllowedHost)
    }

    private fun buildEpisodeSourcesUrl(id: String, epKey: String): String =
        "$mainUrl/api/anime_proxy.php?action=episode_sources&id=$id&ep=$epKey&vr=2"

    private fun extractIdFromUrl(url: String): String? {
        val clean = url.trim()
        val afterAnime = clean.substringAfter("/anime/", "")
            .substringBefore("?")
            .substringBefore("/")
            .trim()
        if (afterAnime.isNotBlank() && afterAnime.all { it.isDigit() }) return afterAnime
        return Regex("""[?&]id=(\d+)""").find(clean)?.groupValues?.getOrNull(1)
    }

    private fun mapTvType(type: String): TvType = when (type.trim().lowercase()) {
        "movie" -> TvType.AnimeMovie
        "ova", "ona", "special", "tv_special" -> TvType.OVA
        else -> TvType.Anime
    }

    companion object {
        private const val TAG = "SnoAnime"
        private const val LIST_CACHE_TTL_MS = 6L * 60 * 60 * 1000
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
