package com.lagradost.cloudstream3.snoanime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnoAnimeProviderTest {
    @Test
    fun parsesListDetailAndEpisodeSourcesFromStaticJson() {
        val listJson = """
            [
              {
                "id": "12012",
                "title": "Black Clover 2nd Season",
                "eps": 11,
                "tag": "TV",
                "year": 2026,
                "type": "TV",
                "cover": "/img/anime/12012/image.jpg",
                "genres": ["أكشن", "خيال"],
                "episode_count": 11
              }
            ]
        """.trimIndent()
        val list = SnoAnimeLogic.parseListJson(listJson)
        assertEquals(1, list.size)
        assertEquals("12012", list[0].id)
        assertEquals("Black Clover 2nd Season", list[0].title)
        assertEquals(2026, list[0].year)

        val detailJson = """
            {
              "id": "12012",
              "title": "Black Clover 2nd Season",
              "year": 2026,
              "type": "TV",
              "cover": "/img/anime/12012/image.jpg",
              "desc": "الموسم الثاني من الأنمي.",
              "genres": ["أكشن"],
              "episodes": [
                { "num": 11, "title": "الحلقة 11", "epKey": "11" },
                { "num": 10, "title": "الحلقة 10", "epKey": "10" }
              ]
            }
        """.trimIndent()
        val detail = SnoAnimeLogic.parseDetailJson(detailJson)
        assertNotNull(detail)
        assertEquals("الموسم الثاني من الأنمي.", detail.desc)
        assertEquals(2, detail.episodes.size)
        assertEquals("11", detail.episodes[0].epKey)

        val sourcesJson = """
            {
              "download": "https://server.sanime.net/Video/12012/11SD.mp4",
              "sources": [
                { "quality": "SD", "url": "https://server.sanime.net/Video/12012/11SD.mp4" },
                { "quality": "HD", "url": "https://server.sanime.net/Video/12012/11.mp4" }
              ]
            }
        """.trimIndent()
        val sources = SnoAnimeLogic.parseEpisodeSourcesJson(sourcesJson)
        assertEquals(2, sources.size)
        assertEquals("SD", sources[0].quality)
        assertEquals("HD", sources[1].quality)
    }

    @Test
    fun rejectsDisallowedHostsAndAllowsOnlySnoAnimeAndSanime() {
        assertTrue(SnoAnimeLogic.isAllowedHost("https://snoanime.net/api/anime_proxy.php?action=list"))
        assertTrue(SnoAnimeLogic.isAllowedHost("https://server.sanime.net/Video/12012/11.mp4"))
        assertTrue(SnoAnimeLogic.isAllowedHost("https://sanime.net/Video/1.mp4"))

        assertFalse(SnoAnimeLogic.isAllowedHost("https://evilsanime.net/Video/1.mp4"))
        assertFalse(SnoAnimeLogic.isAllowedHost("https://sanime.net.evil.com/1.mp4"))
        assertFalse(SnoAnimeLogic.isAllowedHost("https://snoanime.net.evil.io/1.mp4"))
        assertFalse(SnoAnimeLogic.isAllowedHost("https://sanime.net@evil.com/1.mp4"))
        assertFalse(SnoAnimeLogic.isAllowedHost("https://example.com/1.mp4"))
        assertFalse(SnoAnimeLogic.isAllowedHost("not a url"))
    }

    @Test
    fun matchesArabicAndEnglishAndSeasonVariants() {
        val catalog = listOf(
            SnoAnimeEntry("1", "Black Clover", 2017, "TV", null, emptyList(), 170),
            SnoAnimeEntry("12012", "Black Clover 2nd Season", 2026, "TV", null, emptyList(), 11),
            SnoAnimeEntry("2", "مذكرات الصيدلانية", 2023, "TV", null, emptyList(), 24),
        )

        val s2Results = SnoAnimeLogic.searchCatalogEntries(catalog, "Black Clover Season 2")
        assertEquals("12012", s2Results.first().id)

        val arSeason2Results = SnoAnimeLogic.searchCatalogEntries(catalog, "Black Clover الموسم الثاني")
        assertEquals("12012", arSeason2Results.first().id)

        val arabicNormalized = SnoAnimeLogic.searchCatalogEntries(catalog, "مذكرات الصيدلانيه")
        assertEquals("2", arabicNormalized.first().id)
    }

    @Test
    fun handlesEmptyListAndEpisodeWithoutSources() {
        assertTrue(SnoAnimeLogic.parseListJson("[]").isEmpty())
        assertTrue(SnoAnimeLogic.parseListJson("not json").isEmpty())
        assertNull(SnoAnimeLogic.parseDetailJson("{}"))
        assertTrue(SnoAnimeLogic.parseEpisodeSourcesJson("""{"sources":[]}""").isEmpty())
    }

    @Test
    fun extractsSeasonNumbersWithoutTreatingEnglishPartAsSeason() {
        assertEquals(1, SnoAnimeLogic.extractSeasonNumber("Attack on Titan The Final Season Part 2"))
        assertEquals(2, SnoAnimeLogic.extractSeasonNumber("Black Clover 2nd Season"))
        assertEquals(2, SnoAnimeLogic.extractSeasonNumber("Jujutsu Kaisen Season 2"))
        assertEquals(1, SnoAnimeLogic.extractSeasonNumber("Kaguya-sama: Ultra Romantic"))
    }

    @Test
    fun doesNotFlagValidJsonContainingJustAMomentTitleAsChallenge() {
        val jsonList = """[{"id":"1","title":"Just a moment"}]"""
        assertFalse(SnoAnimeLogic.isChallengePage(jsonList))
        assertTrue(SnoAnimeLogic.isChallengePage("<html><title>Just a moment...</title></html>"))
    }
}
