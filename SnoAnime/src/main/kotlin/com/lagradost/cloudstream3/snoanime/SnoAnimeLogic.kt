package com.lagradost.cloudstream3.snoanime

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

internal data class SnoAnimeEntry(
    val id: String,
    val title: String,
    val year: Int?,
    val type: String,
    val cover: String?,
    val genres: List<String>,
    val episodeCount: Int,
)

internal data class SnoEpisodeEntry(
    val num: Int,
    val title: String?,
    val epKey: String,
)

internal data class SnoAnimeDetail(
    val id: String,
    val title: String,
    val desc: String?,
    val year: Int?,
    val type: String,
    val cover: String?,
    val genres: List<String>,
    val episodes: List<SnoEpisodeEntry>,
)

internal data class SnoSourceEntry(
    val quality: String,
    val url: String,
)

internal object SnoAnimeLogic {
    const val BASE_URL = "https://snoanime.net"
    const val BURNED_IN_ARABIC_TAG = "ترجمة عربية مدمجة"

    fun isAllowedHost(url: String): Boolean {
        val host = try {
            URI(url.trim()).host?.lowercase()
        } catch (_: Exception) {
            null
        } ?: return false
        return host == "snoanime.net" ||
            host == "www.snoanime.net" ||
            host == "sanime.net" ||
            host.endsWith(".sanime.net")
    }

    fun isChallengePage(body: String): Boolean {
        val trimmed = body.trimStart()
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) return false
        return body.contains("Just a moment", ignoreCase = true) ||
            body.contains("_cf_chl_opt", ignoreCase = true) ||
            body.contains("cf-chl-", ignoreCase = true)
    }

    fun normalizeForSearch(text: String): String {
        if (text.isBlank()) return ""
        val sb = StringBuilder(text.length)
        var lastWasSpace = true
        for (ch in text.lowercase()) {
            val mapped = when (ch) {
                '\u0623', '\u0625', '\u0622', '\u0671' -> '\u0627'
                '\u0649' -> '\u064A'
                '\u0629' -> '\u0647'
                '\u0640' -> continue
                in '\u064B'..'\u065F', '\u0670' -> continue
                else -> ch
            }
            if (mapped.isLetterOrDigit()) {
                sb.append(mapped)
                lastWasSpace = false
            } else if (!lastWasSpace) {
                sb.append(' ')
                lastWasSpace = true
            }
        }
        return sb.toString().trim()
    }

    fun extractSeasonNumber(text: String): Int {
        val norm = normalizeForSearch(text)
        val patterns = listOf(
            Regex("""\bseason\s+(\d{1,2})\b"""),
            Regex("""\bs(\d{1,2})\b"""),
            Regex("""\b(\d{1,2})(?:st|nd|rd|th)\s+season\b"""),
        )
        for (p in patterns) {
            p.find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        }
        val arabicOrdinals = mapOf(
            "الاول" to 1,
            "الثاني" to 2,
            "الثالث" to 3,
            "الرابع" to 4,
            "الخامس" to 5,
            "السادس" to 6,
            "السابع" to 7,
            "الثامن" to 8,
            "التاسع" to 9,
            "العاشر" to 10,
        )
        for ((word, num) in arabicOrdinals) {
            if (norm.contains("الموسم $word") || norm.contains("الجزء $word")) return num
        }
        Regex("""(?:الموسم|الجزء)\s+(\d{1,2})\b""").find(norm)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it
        }
        return 1
    }

    fun searchCatalogEntries(
        catalog: List<SnoAnimeEntry>,
        query: String,
        limit: Int = 40,
    ): List<SnoAnimeEntry> {
        val normQuery = normalizeForSearch(query)
        if (normQuery.isBlank()) return emptyList()
        val queryTokens = normQuery.split(' ').filter { it.isNotBlank() }
        val querySeason = extractSeasonNumber(query).takeIf {
            hasExplicitSeasonMarker(normQuery)
        }
        val baseTokens = stripSeasonTokens(queryTokens)

        return catalog.mapNotNull { entry ->
            val normTitle = normalizeForSearch(entry.title)
            if (normTitle.isBlank()) return@mapNotNull null

            val entrySeason = extractSeasonNumber(entry.title)
            val exactMatch = normTitle == normQuery
            val startsWith = normTitle.startsWith(normQuery)
            val containsPhrase = normTitle.contains(normQuery)

            val tokenScore = when {
                exactMatch -> 1000
                startsWith -> 800
                containsPhrase -> 600
                baseTokens.isNotEmpty() && baseTokens.all { tok -> normTitle.contains(tok) } -> {
                    if (querySeason == null || entrySeason == querySeason) 400 else 100
                }
                else -> 0
            }
            if (tokenScore == 0) return@mapNotNull null

            val seasonBonus = if (querySeason != null && entrySeason == querySeason) 150 else 0
            entry to (tokenScore + seasonBonus)
        }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    private fun hasExplicitSeasonMarker(normText: String): Boolean {
        return Regex("""\b(?:season\s+\d+|s\d+|\d+(?:st|nd|rd|th)\s+season)\b""").containsMatchIn(normText) ||
            normText.contains("الموسم ") ||
            normText.contains("الجزء ")
    }

    private fun stripSeasonTokens(tokens: List<String>): List<String> {
        val ignored = setOf(
            "season", "st", "nd", "rd", "th",
            "الموسم", "الجزء", "الاول", "الثاني", "الثالث", "الرابع", "الخامس",
        )
        return tokens.filterNot { tok ->
            tok in ignored ||
                tok.matches(Regex("""s?\d{1,2}""")) ||
                tok.matches(Regex("""\d{1,2}(?:st|nd|rd|th)"""))
        }
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key, "").trim().takeIf { it.isNotEmpty() }
    }

    fun parseListJson(body: String): List<SnoAnimeEntry> {
        val arr = try {
            JSONArray(body.trim())
        } catch (_: Exception) {
            return emptyList()
        }
        val out = ArrayList<SnoAnimeEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optCleanString("id") ?: continue
            val title = obj.optCleanString("title") ?: continue
            val year = obj.optInt("year", 0).takeIf { it > 1900 }
            val type = obj.optCleanString("type") ?: obj.optCleanString("tag") ?: "TV"
            val cover = obj.optCleanString("cover")
            val genresArr = obj.optJSONArray("genres")
            val genres = buildList {
                if (genresArr != null) {
                    for (g in 0 until genresArr.length()) {
                        genresArr.optString(g, "").trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
            val epCount = obj.optInt("episode_count", obj.optInt("eps", 0)).coerceAtLeast(0)
            out.add(
                SnoAnimeEntry(
                    id = id,
                    title = title,
                    year = year,
                    type = type,
                    cover = cover,
                    genres = genres,
                    episodeCount = epCount,
                ),
            )
        }
        return out
    }

    fun parseDetailJson(body: String): SnoAnimeDetail? {
        val obj = try {
            JSONObject(body.trim())
        } catch (_: Exception) {
            return null
        }
        val id = obj.optCleanString("id") ?: return null
        val title = obj.optCleanString("title") ?: return null
        val desc = obj.optCleanString("desc")
        val year = obj.optInt("year", 0).takeIf { it > 1900 }
        val type = obj.optCleanString("type") ?: obj.optCleanString("tag") ?: "TV"
        val cover = obj.optCleanString("cover")
        val genresArr = obj.optJSONArray("genres")
        val genres = buildList {
            if (genresArr != null) {
                for (g in 0 until genresArr.length()) {
                    genresArr.optString(g, "").trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }
        val epsArr = obj.optJSONArray("episodes")
        val episodes = buildList {
            if (epsArr != null) {
                for (i in 0 until epsArr.length()) {
                    val epObj = epsArr.optJSONObject(i) ?: continue
                    val num = epObj.optInt("num", epObj.optInt("epName", -1))
                    if (num < 0) continue
                    val epKey = epObj.optCleanString("epKey") ?: num.toString()
                    val epTitle = epObj.optCleanString("title")
                    add(SnoEpisodeEntry(num = num, title = epTitle, epKey = epKey))
                }
            }
        }
        return SnoAnimeDetail(
            id = id,
            title = title,
            desc = desc,
            year = year,
            type = type,
            cover = cover,
            genres = genres,
            episodes = episodes,
        )
    }

    fun parseEpisodeSourcesJson(body: String): List<SnoSourceEntry> {
        val obj = try {
            JSONObject(body.trim())
        } catch (_: Exception) {
            return emptyList()
        }
        val arr = obj.optJSONArray("sources") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val quality = item.optCleanString("quality") ?: "Unknown"
                val url = item.optCleanString("url") ?: continue
                add(SnoSourceEntry(quality = quality, url = url))
            }
        }
    }
}
