package com.shahidwbas

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.jsoup.Jsoup
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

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

                val lowerUrl = finalIframeUrl.lowercase()
                val label = serverName.ifBlank { "ShahidWBas" }

                if (lowerUrl.contains("liiivideo.com")) {
                    if (extractDirectPackedMedia(finalIframeUrl, data, "VipServer", callback)) {
                        anySuccess = true
                    }
                } else if (lowerUrl.contains("mixdrop") || lowerUrl.contains("mxdrop")) {
                    if (extractMixdropMedia(finalIframeUrl, data, label, callback)) {
                        anySuccess = true
                    }
                } else if (lowerUrl.contains("byse")) {
                    if (extractByseMedia(finalIframeUrl, label, callback)) {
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
                    } else if (extractDirectPackedMedia(finalIframeUrl, data, label, callback)) {
                        anySuccess = true
                    } else if (
                        lowerUrl.contains("hgcloud") ||
                        lowerUrl.contains("hglink") ||
                        lowerUrl.contains("dhcplay") ||
                        lowerUrl.contains("streamhg")
                    ) {
                        val vibuxerUrl = try {
                            val u = java.net.URI(finalIframeUrl)
                            val q = if (!u.rawQuery.isNullOrBlank()) "?${u.rawQuery}" else ""
                            "https://vibuxer.com${u.rawPath}$q"
                        } catch (_: Exception) {
                            ""
                        }
                        if (vibuxerUrl.isNotBlank() && extractDirectPackedMedia(vibuxerUrl, finalIframeUrl, label, callback)) {
                            anySuccess = true
                        }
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
        val resp = try {
            app.get(embedUrl, referer = referer, headers = mapOf("User-Agent" to browserUa))
        } catch (_: Exception) {
            return false
        }
        val html = resp.text
        val finalEmbedUrl = resp.url.ifBlank { embedUrl }
        val combined = unpackAllPacked(html)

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
        if (found.isEmpty()) {
            val wurlRegex = Regex("""MDCore\.wurl\s*=\s*["']((?:https?:)?//[^"']+)["']""")
            for (m in wurlRegex.findAll(combined)) {
                val raw = m.groupValues[1].trim()
                val u = if (raw.startsWith("//")) "https:$raw" else raw
                if (seen.add(u)) found.add(u)
            }
        }
        if (found.isEmpty()) return false

        val origin = try {
            val uri = java.net.URI(finalEmbedUrl)
            "${uri.scheme}://${uri.host}"
        } catch (_: Exception) {
            finalEmbedUrl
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

    private suspend fun extractByseMedia(
        embedUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val browserUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        val origin = try {
            val uri = java.net.URI(embedUrl)
            "${uri.scheme}://${uri.host}"
        } catch (_: Exception) {
            return false
        }
        val code = Regex("""/(?:e|d|v)/([A-Za-z0-9_-]+)""").find(embedUrl)?.groupValues?.get(1) ?: return false
        val body = try {
            app.get(
                "$origin/api/videos/$code",
                referer = "$origin/",
                headers = mapOf(
                    "User-Agent" to browserUa,
                    "Accept" to "application/json, text/plain, */*"
                )
            ).text
        } catch (_: Exception) {
            return false
        }

        val playback = try {
            JSONObject(body).optJSONObject("playback")
        } catch (_: Exception) {
            null
        } ?: return false

        val keyParts = playback.optJSONArray("key_parts") ?: return false
        val version = playback.optInt("version", 1)
        val iv = b64UrlDecode(playback.optString("iv")) ?: return false
        val payload = b64UrlDecode(playback.optString("payload")) ?: return false
        val parts = (0 until keyParts.length()).map { keyParts.optString(it) }.filter { it.isNotEmpty() }

        val candidateKeys = ArrayList<ByteArray>()
        fun addPair(a: Int, b: Int) {
            if (a !in 1..parts.size || b !in 1..parts.size) return
            val pa = b64UrlDecode(parts[a - 1]) ?: return
            val pb = b64UrlDecode(parts[b - 1]) ?: return
            candidateKeys.add(pa + pb)
        }
        if (version in 1..30) addPair(version, 31 - version)
        addPair(1, 2)
        for (i in 1..30) addPair(i, 31 - i)

        var decryptedJson: String? = null
        for (k in candidateKeys) {
            if (k.size != 16 && k.size != 24 && k.size != 32) continue
            val dec = try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
                String(cipher.doFinal(payload), Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
            if (dec != null && dec.contains("sources")) {
                decryptedJson = dec
                break
            }
        }
        val decObj = try {
            if (decryptedJson != null) JSONObject(decryptedJson) else null
        } catch (_: Exception) {
            null
        } ?: return false

        val sources = decObj.optJSONArray("sources") ?: return false
        val streamReferer = "$origin/"
        val streamHeaders = mapOf(
            "User-Agent" to browserUa,
            "Referer" to streamReferer,
            "Origin" to origin
        )

        var emitted = false
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val rawUrl = s.optString("url").ifBlank { s.optString("file") }.trim()
            if (rawUrl.isEmpty()) continue
            val fileUrl = when {
                rawUrl.startsWith("//") -> "https:$rawUrl"
                rawUrl.startsWith("/") -> "$origin$rawUrl"
                else -> rawUrl
            }
            val qLabel = s.optString("label").ifBlank { s.optString("quality") }
            val linkName = if (qLabel.isNotBlank()) "$label ($qLabel)" else label
            if (fileUrl.contains(".m3u8") || s.optString("type").contains("mpegURL", ignoreCase = true)) {
                val m3u8Links = try {
                    M3u8Helper.generateM3u8(label, fileUrl, streamReferer, headers = streamHeaders)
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
                        newExtractorLink(label, linkName, fileUrl, ExtractorLinkType.M3U8) {
                            this.referer = streamReferer
                            this.headers = streamHeaders
                        }
                    )
                    emitted = true
                }
            } else {
                callback(
                    newExtractorLink(label, linkName, fileUrl, ExtractorLinkType.VIDEO) {
                        this.referer = streamReferer
                        this.headers = streamHeaders
                    }
                )
                emitted = true
            }
        }
        return emitted
    }

    private fun unpackAllPacked(html: String): String {
        val sb = StringBuilder(html)
        val marker = "eval(function(p,a,c,k,e,"
        var idx = html.indexOf(marker)
        var guard = 0
        while (idx != -1 && guard < 8) {
            guard++
            val unpacked = try {
                JsUnpacker(html.substring(idx)).unpack()
            } catch (_: Exception) {
                null
            }
            if (!unpacked.isNullOrBlank()) {
                sb.append('\n').append(unpacked)
            }
            idx = html.indexOf(marker, idx + marker.length)
        }
        return sb.toString()
    }

    private suspend fun extractMixdropMedia(
        embedUrl: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val browserUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        val resp = try {
            app.get(embedUrl, referer = referer, headers = mapOf("User-Agent" to browserUa))
        } catch (_: Exception) {
            return false
        }
        val origin = try {
            val uri = java.net.URI(embedUrl)
            "${uri.scheme}://${uri.host}"
        } catch (_: Exception) {
            try {
                val uri = java.net.URI(resp.url.ifBlank { embedUrl })
                "${uri.scheme}://${uri.host}"
            } catch (_: Exception) {
                "https://mixdrop.top"
            }
        }
        val combined = unpackAllPacked(resp.text)
        val wurl = Regex("""MDCore\.wurl\s*=\s*["']([^"']+)["']""").find(combined)?.groupValues?.get(1)?.trim()
            ?: return false
        if (wurl.isBlank()) return false
        val videoUrl = when {
            wurl.startsWith("//") -> "https:$wurl"
            wurl.startsWith("http") -> wurl
            else -> "$origin$wurl"
        }
        callback(
            newExtractorLink(label, "$label [MP4]", videoUrl, ExtractorLinkType.VIDEO) {
                this.referer = "$origin/"
                this.quality = Qualities.P720.value
                this.headers = mapOf(
                    "User-Agent" to browserUa,
                    "Referer" to "$origin/"
                )
            }
        )
        return true
    }

    private fun b64UrlDecode(input: String): ByteArray? {
        if (input.isBlank()) return null
        return try {
            val pad = (4 - input.length % 4) % 4
            val padded = input.replace('-', '+').replace('_', '/') + "=".repeat(pad)
            Base64.decode(padded, Base64.DEFAULT)
        } catch (_: Exception) {
            null
        }
    }
}