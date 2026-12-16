package com.lagradost.cloudstream3.kickassanime

import android.util.Log
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

class KickAssAnimeProvider : MainAPI() {

    override var mainUrl = MAIN_URL
    override var name = "KickAssAnime"
    override val hasMainPage = false
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    companion object {
        private const val TAG = "KickAssAnime"
        private const val MAIN_URL = "https://kaa.lt"
        private const val CACHE_TTL_MS = 10 * 60 * 1000L
        private const val DUB_FRAGMENT = "#kaa_dub=1"
        private const val SHOW_LINKS_WITHOUT_ARABIC = true

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SERVER_ENTRY_REGEX = Regex(
            """\{name:"([^"]*)",shortName:"([^"]*)"[^}]*?src:"((?:\\.|[^"\\])*)""""
        )
        private val FALLBACK_PLAYER_SRC_REGEX = Regex(
            """src\s*:\s*"((?:\\.|[^"\\])*player\?id=(?:\\.|[^"\\])*)""""
        )
        private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
        private val SEASON_NUMBER_REGEX = Regex(
            """\bseason\s*(\d+)\b|\b(\d+)(?:st|nd|rd|th)\s+season\b""",
            RegexOption.IGNORE_CASE
        )
        private val SEARCH_NOISE_REGEX = Regex(
            """(?i)\bthe\s+movie\b|\bmovie\b|劇場版|[「」«»:\-]"""
        )
        private val KEEP_SUBTITLE_LANGS = setOf("ara", "ar", "arabic", "eng", "en", "english")
        private val ARABIC_LANGS = setOf("ara", "ar", "arabic")
    }

    private data class CachedSearchData(
        val fetchedAtMs: Long,
        val results: List<SearchResponse>,
    )

    private data class CachedEpisodeData(
        val fetchedAtMs: Long,
        val pagesCount: Int,
        val episodes: List<KaaEpisodeItem>,
    )

    private data class KaaEpisodeItem(
        val slug: String,
        val episodeNumber: Int,
        val episodeString: String,
    )

    private data class ServerEntry(
        val name: String,
        val src: String,
    )

    private val searchCache = ConcurrentHashMap<String, CachedSearchData>()
    private val episodeCache = ConcurrentHashMap<String, CachedEpisodeData>()

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val primaryResults = fetchFsearch(trimmed) ?: return emptyList()
        Log.d(TAG, "search query=\"$trimmed\" results=${primaryResults.size}")
        if (primaryResults.isNotEmpty()) return primaryResults

        val triedNormalized = HashSet<String>().apply { add(normalizeSearchKey(trimmed)) }
        for (candidate in buildFallbackQueries(trimmed)) {
            val norm = normalizeSearchKey(candidate)
            if (norm.isEmpty() || !triedNormalized.add(norm)) continue
            if (wordCount(candidate) < 2) continue

            val fallbackResults = fetchFsearch(candidate) ?: return emptyList()
            Log.d(TAG, "search fallback query=\"$candidate\" results=${fallbackResults.size}")
            if (fallbackResults.isNotEmpty()) return fallbackResults
        }
        return emptyList()
    }

    private suspend fun fetchFsearch(queryText: String): List<SearchResponse>? {
        val cacheKey = normalizeSearchKey(queryText)
        val now = System.currentTimeMillis()
        searchCache[cacheKey]?.let { cached ->
            if ((now - cached.fetchedAtMs) < CACHE_TTL_MS) return cached.results
        }

        val body = JSONObject().apply {
            put("page", 1)
            put("query", queryText)
        }.toString()

        val res = app.post(
            "$mainUrl/api/fsearch",
            requestBody = body.toRequestBody(JSON_MEDIA_TYPE),
            headers = mapOf(
                "Referer" to "$mainUrl/",
                "Content-Type" to "application/json",
            ),
        )
        if (detectChallengeMarker(res.code, res.headers["cf-mitigated"], res.text) != null) {
            return null
        }

        val items = parseSearchArray(res.text) ?: return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val locales = obj.optJSONArray("locales")
            if (locales == null || locales.length() == 0) continue

            val slug = obj.safeString("slug")
            if (slug.isEmpty()) continue

            val titleEn = obj.safeString("title_en")
            val titleOrig = obj.safeString("title")
            val displayName = titleEn.ifEmpty { titleOrig }.ifEmpty { continue }
            val rawType = obj.safeString("type").lowercase()
            val tvType = mapTvType(rawType)
            val yearVal = if (rawType == "movie" && !obj.isNull("year")) {
                obj.optInt("year", 0).takeIf { it > 0 }
            } else {
                null
            }

            out.add(
                newAnimeSearchResponse(displayName, "$mainUrl/$slug", tvType) {
                    if (yearVal != null) this.year = yearVal
                }
            )
        }
        searchCache[cacheKey] = CachedSearchData(fetchedAtMs = System.currentTimeMillis(), results = out)
        return out
    }

    private fun buildFallbackQueries(raw: String): List<String> {
        val candidates = mutableListOf<String>()
        val cleaned = raw.replace(SEARCH_NOISE_REGEX, " ").replace(Regex("""\s+"""), " ").trim()
        if (cleaned.isNotEmpty()) candidates.add(cleaned)
        if (raw.contains(':')) {
            val afterLastColon = raw.substringAfterLast(':').trim()
            if (afterLastColon.isNotEmpty()) candidates.add(afterLastColon)
        }
        return candidates
    }

    private fun normalizeSearchKey(text: String): String =
        text.lowercase().replace(Regex("""\s+"""), " ").trim()

    private fun wordCount(text: String): Int =
        text.split(Regex("""\s+""")).count { it.isNotBlank() }

    override suspend fun load(url: String): LoadResponse? {
        val cleanUrl = url.substringBefore("#").trimEnd('/')
        val slug = cleanUrl.substringAfterLast('/').trim()
        if (slug.isEmpty()) return null

        val showRes = app.get("$mainUrl/api/show/$slug", headers = mapOf("Referer" to "$mainUrl/"))
        if (detectChallengeMarker(showRes.code, showRes.headers["cf-mitigated"], showRes.text) != null) {
            return null
        }
        val showObj = runCatching { JSONObject(showRes.text) }.getOrNull() ?: return null
        val titleEn = showObj.safeString("title_en")
        val titleOrig = showObj.safeString("title")
        val displayName = titleEn.ifEmpty { titleOrig }.ifEmpty { slug }
        val rawType = showObj.safeString("type").lowercase()
        val tvType = mapTvType(rawType)
        val synopsis = showObj.safeString("synopsis").ifEmpty { null }
        val yearVal = if (rawType == "movie" && !showObj.isNull("year")) {
            showObj.optInt("year", 0).takeIf { it > 0 }
        } else {
            null
        }

        val langRes = app.get("$mainUrl/api/show/$slug/language", headers = mapOf("Referer" to "$mainUrl/"))
        if (detectChallengeMarker(langRes.code, langRes.headers["cf-mitigated"], langRes.text) != null) {
            return null
        }
        val availableLangs = parseLanguageList(langRes.text)
        val selectedLang = when {
            availableLangs.any { it.equals("ja-JP", ignoreCase = true) } -> "ja-JP"
            availableLangs.any { it.equals("en-US", ignoreCase = true) } -> "en-US"
            else -> availableLangs.firstOrNull() ?: "ja-JP"
        }
        val isDubbed = !selectedLang.equals("ja-JP", ignoreCase = true)

        val cachedOrFetched = fetchAllEpisodes(slug, selectedLang) ?: return null
        val epItems = cachedOrFetched.episodes
        Log.d(
            TAG,
            "load slug=$slug type=$rawType lang=$selectedLang pages=${cachedOrFetched.pagesCount} episodes=${epItems.size}"
        )
        if (epItems.isEmpty()) return null

        val dubSuffix = if (isDubbed) DUB_FRAGMENT else ""
        if (rawType == "movie") {
            val firstEp = epItems.first()
            val epUrl = "$mainUrl/$slug/ep-${firstEp.episodeNumber}-${firstEp.slug}$dubSuffix"
            return newMovieLoadResponse(displayName, cleanUrl, TvType.AnimeMovie, epUrl) {
                this.plot = synopsis
                if (yearVal != null) this.year = yearVal
            }
        }

        val seasonNum = extractSeasonNumber(titleEn) ?: extractSeasonNumber(titleOrig) ?: 1
        val episodes: List<Episode> = epItems.map { ep ->
            val epUrl = "$mainUrl/$slug/ep-${ep.episodeNumber}-${ep.slug}$dubSuffix"
            newEpisode(epUrl) {
                this.season = seasonNum
                this.episode = ep.episodeNumber
            }
        }
        val dubStatus = if (isDubbed) DubStatus.Dubbed else DubStatus.Subbed
        return newAnimeLoadResponse(displayName, cleanUrl, tvType) {
            this.plot = synopsis
            addEpisodes(dubStatus, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val isDubbed = data.contains(DUB_FRAGMENT)
        val episodeUrl = data.substringBefore("#")

        val episodeRes = app.get(episodeUrl, headers = mapOf("Referer" to "$mainUrl/"))
        if (detectChallengeMarker(episodeRes.code, episodeRes.headers["cf-mitigated"], episodeRes.text) != null) {
            return false
        }

        val servers = extractServers(episodeRes.text)
        Log.d(TAG, "loadLinks url=${episodeUrl.substringAfter(mainUrl)} servers=${servers.size}")
        if (servers.isEmpty()) return false

        val emittedUrls = HashMap<String, String>()
        val emittedSubUrls = HashSet<String>()
        var emittedAny = false

        for (server in servers) {
            val disallowedServerHost = disallowedHostOf(server.src)
            if (disallowedServerHost != null) {
                Log.d(TAG, "skip server=${server.name} reason=disallowed_host host=$disallowedServerHost")
                continue
            }
            val playerRes = app.get(server.src, headers = mapOf("Referer" to "$mainUrl/"))
            val playerChallenge = detectChallengeMarker(
                playerRes.code,
                playerRes.headers["cf-mitigated"],
                playerRes.text,
            )
            if (playerChallenge != null) {
                Log.d(TAG, "stop server=${server.name} reason=challenge:$playerChallenge")
                break
            }

            val origin = extractOrigin(server.src)
            if (origin == null) {
                Log.d(TAG, "skip server=${server.name} reason=invalid_origin")
                continue
            }
            val propsJson = playerRes.document
                .select("astro-island[props]")
                .mapNotNull { it.attr("props").takeIf { p -> p.contains("manifest") } }
                .firstOrNull()
            if (propsJson == null) {
                Log.d(TAG, "skip server=${server.name} reason=no_astro_island_manifest")
                continue
            }

            val root = runCatching { unwrapAstroObject(JSONObject(propsJson)) }.getOrNull()
            if (root == null) {
                Log.d(TAG, "skip server=${server.name} reason=astro_json_parse_failed")
                continue
            }
            val rawManifest = root["manifest"]
            val manifestUrl = (rawManifest as? String)?.let(::normalizeHttpsUrl)
            if (manifestUrl == null) {
                val manifestType = rawManifest?.let { it::class.simpleName } ?: "null"
                val manifestPreview = rawManifest?.toString()?.take(40) ?: "null"
                Log.d(TAG, "skip server=${server.name} reason=manifestUrl_null type=$manifestType preview=$manifestPreview")
                continue
            }
            val disallowedManifestHost = disallowedHostOf(manifestUrl)
            if (disallowedManifestHost != null) {
                Log.d(TAG, "skip server=${server.name} reason=disallowed_manifest_host host=$disallowedManifestHost")
                continue
            }
            val prevServer = emittedUrls.putIfAbsent(manifestUrl, server.name)
            if (prevServer != null) {
                Log.d(TAG, "skip server=${server.name} reason=duplicate_manifestUrl prev=$prevServer")
                continue
            }

            val subtitles = root["subtitles"] as? List<*> ?: emptyList<Any?>()
            var hasArabic = false
            val keptSubs = mutableListOf<Pair<String, String>>()
            for (item in subtitles) {
                val sub = item as? Map<*, *> ?: continue
                val langCode = (sub["language"] as? String)?.trim()?.lowercase().orEmpty()
                val langName = (sub["name"] as? String)?.trim().orEmpty()
                val subSrc = (sub["src"] as? String)?.let(::normalizeHttpsUrl) ?: continue
                val disallowedSubHost = disallowedHostOf(subSrc)
                if (disallowedSubHost != null) {
                    Log.d(TAG, "skip subtitle server=${server.name} reason=disallowed_sub_host host=$disallowedSubHost")
                    continue
                }
                val isArabic = langCode in ARABIC_LANGS || langName.lowercase() in ARABIC_LANGS
                val isEngOrAra = isArabic ||
                    langCode in KEEP_SUBTITLE_LANGS ||
                    langName.lowercase() in KEEP_SUBTITLE_LANGS
                if (isEngOrAra) {
                    if (isArabic) hasArabic = true
                    keptSubs.add(langName.ifBlank { langCode } to subSrc)
                }
            }

            if (!hasArabic && !SHOW_LINKS_WITHOUT_ARABIC) {
                Log.d(TAG, "skip server=${server.name} hasArabic=false")
                continue
            }

            for ((label, subSrc) in keptSubs) {
                if (emittedSubUrls.add(subSrc)) {
                    subtitleCallback(
                        newSubtitleFile(label, subSrc) {
                            this.headers = mapOf("Origin" to origin)
                        }
                    )
                }
            }

            val quality = fetchHighestM3u8Quality(manifestUrl, origin)
            val linkName = buildString {
                append("KickAssAnime (")
                append(server.name)
                append(") • ")
                append(if (hasArabic) "ترجمة عربية" else "بدون ترجمة عربية")
                if (isDubbed) append(" • دبلجة إنجليزية")
            }
            Log.d(TAG, "emit server=${server.name} hasArabic=$hasArabic isDubbed=$isDubbed quality=$quality")

            callback(
                newExtractorLink(
                    source = linkName,
                    name = linkName,
                    url = manifestUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = ""
                    this.headers = mapOf("Origin" to origin)
                    this.quality = quality
                }
            )
            emittedAny = true
        }
        return emittedAny
    }

    private suspend fun fetchAllEpisodes(slug: String, lang: String): CachedEpisodeData? {
        val cacheKey = "$slug::$lang"
        val now = System.currentTimeMillis()
        episodeCache[cacheKey]?.let { cached ->
            if ((now - cached.fetchedAtMs) < CACHE_TTL_MS) return cached
        }

        val firstRes = app.get(
            "$mainUrl/api/show/$slug/episodes?ep=1&lang=$lang",
            headers = mapOf("Referer" to "$mainUrl/")
        )
        if (detectChallengeMarker(firstRes.code, firstRes.headers["cf-mitigated"], firstRes.text) != null) {
            return null
        }
        val firstObj = runCatching { JSONObject(firstRes.text) }.getOrNull() ?: return null
        val pages = firstObj.optJSONArray("pages")
        val collected = mutableListOf<KaaEpisodeItem>()
        parseEpisodeResultArray(firstObj.optJSONArray("result"), collected)

        val pagesCount = pages?.length() ?: 0
        if (pages != null && pagesCount > 0) {
            val startIdx = if (collected.isEmpty()) 0 else 1
            for (i in startIdx until pagesCount) {
                val fromParam = pages.optJSONObject(i)?.safeString("from").orEmpty()
                if (fromParam.isEmpty()) continue
                val pageRes = app.get(
                    "$mainUrl/api/show/$slug/episodes?ep=$fromParam&lang=$lang",
                    headers = mapOf("Referer" to "$mainUrl/")
                )
                if (detectChallengeMarker(pageRes.code, pageRes.headers["cf-mitigated"], pageRes.text) != null) {
                    return null
                }
                val pageObj = runCatching { JSONObject(pageRes.text) }.getOrNull() ?: continue
                parseEpisodeResultArray(pageObj.optJSONArray("result"), collected)
            }
        }

        val entry = CachedEpisodeData(
            fetchedAtMs = System.currentTimeMillis(),
            pagesCount = pagesCount,
            episodes = collected,
        )
        episodeCache[cacheKey] = entry
        return entry
    }

    private fun parseEpisodeResultArray(arr: JSONArray?, out: MutableList<KaaEpisodeItem>) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val ep = arr.optJSONObject(i) ?: continue
            val epSlug = ep.safeString("slug")
            if (epSlug.isEmpty()) continue
            val epNum = if (ep.isNull("episode_number")) -1 else ep.optInt("episode_number", -1)
            val epStr = ep.safeString("episode_string")
            val resolvedNum = if (epNum >= 0) epNum else epStr.toIntOrNull() ?: continue
            out.add(KaaEpisodeItem(slug = epSlug, episodeNumber = resolvedNum, episodeString = epStr))
        }
    }

    private suspend fun fetchHighestM3u8Quality(manifestUrl: String, origin: String): Int {
        return runCatching {
            val res = app.get(manifestUrl, headers = mapOf("Origin" to origin))
            if (detectChallengeMarker(res.code, res.headers["cf-mitigated"], res.text) != null) {
                return@runCatching Qualities.Unknown.value
            }
            val maxHeight = RESOLUTION_REGEX.findAll(res.text)
                .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
                .maxOrNull()
            maxHeight ?: Qualities.Unknown.value
        }.getOrDefault(Qualities.Unknown.value)
    }

    private fun extractServers(html: String): List<ServerEntry> {
        val seen = HashSet<String>()
        val out = mutableListOf<ServerEntry>()
        for (match in SERVER_ENTRY_REGEX.findAll(html)) {
            val serverName = match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { "Server" }
            val normalized = decodeServerSrc(match.groupValues[3]) ?: continue
            if (seen.add(normalized)) {
                out.add(ServerEntry(name = serverName, src = normalized))
            }
        }
        if (out.isEmpty()) {
            for (match in FALLBACK_PLAYER_SRC_REGEX.findAll(html)) {
                val normalized = decodeServerSrc(match.groupValues[1]) ?: continue
                if (seen.add(normalized)) {
                    out.add(ServerEntry(name = "Server", src = normalized))
                }
            }
        }
        return out
    }

    private fun decodeServerSrc(rawSrc: String): String? {
        val unescaped = rawSrc
            .replace("\\u002F", "/")
            .replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("\\\\", "\\")
            .trim()
        return normalizeHttpsUrl(unescaped)
    }

    private fun JSONObject.safeString(key: String): String =
        if (isNull(key)) "" else optString(key).trim()

    private fun disallowedHostOf(url: String): String? {
        val host = runCatching { URI(url).host?.trim()?.lowercase() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return "invalid_host"
        val allowed = host == "kaa.lt" || host == "krussdomi.com" || host.endsWith(".krussdomi.com")
        return if (allowed) null else host
    }

    private fun extractOrigin(url: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
        "$scheme://$host"
    }.getOrNull()

    private fun parseSearchArray(text: String): JSONArray? = runCatching {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            val obj = JSONObject(trimmed)
            obj.optJSONArray("result")
                ?: obj.optJSONArray("results")
                ?: obj.optJSONArray("data")
        }
    }.getOrNull()

    private fun parseLanguageList(text: String): List<String> = runCatching {
        val arr = JSONObject(text).optJSONArray("result") ?: return@runCatching emptyList()
        (0 until arr.length()).mapNotNull { i ->
            if (arr.isNull(i)) null else arr.optString(i).trim().takeIf { it.isNotEmpty() }
        }
    }.getOrDefault(emptyList())

    private fun mapTvType(rawType: String): TvType = when (rawType) {
        "movie" -> TvType.AnimeMovie
        "ova", "ona", "special", "tv_special" -> TvType.OVA
        else -> TvType.Anime
    }

    private fun extractSeasonNumber(title: String): Int? {
        if (title.isBlank()) return null
        val match = SEASON_NUMBER_REGEX.find(title) ?: return null
        return (match.groupValues[1].ifEmpty { match.groupValues[2] }).toIntOrNull()
    }

    private fun normalizeHttpsUrl(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> null
        }
    }

    private fun detectChallengeMarker(code: Int, cfMitigated: String?, body: String): String? = when {
        code == 403 -> "http-403"
        code == 503 -> "http-503"
        cfMitigated.equals("challenge", ignoreCase = true) -> "cf-mitigated:challenge"
        body.contains("Just a moment", ignoreCase = true) -> "Just a moment"
        body.contains("_cf_chl_opt", ignoreCase = true) -> "_cf_chl_opt"
        body.contains("cf-chl-", ignoreCase = true) -> "cf-chl-"
        else -> null
    }

    private fun unwrapAstroValue(value: Any?): Any? {
        return when (value) {
            is JSONObject -> unwrapAstroObject(value)
            is JSONArray -> {
                if (value.length() == 2 && value.opt(0) is Int) {
                    when (value.getInt(0)) {
                        0 -> unwrapAstroValue(value.get(1))
                        1 -> {
                            val inner = value.optJSONArray(1) ?: return emptyList<Any?>()
                            (0 until inner.length()).map { idx -> unwrapAstroValue(inner.get(idx)) }
                        }
                        else -> (0 until value.length()).map { idx -> unwrapAstroValue(value.get(idx)) }
                    }
                } else {
                    (0 until value.length()).map { idx -> unwrapAstroValue(value.get(idx)) }
                }
            }
            JSONObject.NULL -> null
            else -> value
        }
    }

    private fun unwrapAstroObject(obj: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = unwrapAstroValue(obj.get(k))
        }
        return out
    }
}
