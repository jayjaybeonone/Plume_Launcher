package dev.plume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IptvTest {
    private fun parse(text: String) = M3u.parse(text.byteInputStream(), "p1")

    @Test fun playlist() {
        val r = parse("""
            #EXTM3U url-tvg="http://guide/a.xml.gz,http://guide/b.xml"
            #EXTINF:-1 tvg-id="CBSNews.us" tvg-logo="http://l/cbs.png" group-title="News;Top",CBS News (720p) [Geo-blocked]
            http://s/cbs.m3u8
            #EXTINF:-1 tvg-name="Fallback name",
            #EXTVLCOPT:http-user-agent=MyAgent
            http://s/two.ts
            #EXTINF:-1,Kodi
            http://s/kodi.m3u8|User-Agent=Kodi%2F20&Referer=http://r/
        """.trimIndent())
        assertEquals("http://guide/a.xml.gz", r.guideUrl)
        assertEquals(3, r.channels.size)
        val cbs = r.channels[0]
        assertEquals("CBS News", cbs.name)
        assertEquals("720p · Geo-blocked", cbs.tags)
        assertEquals("p1|cbsnews.us", cbs.key)
        assertEquals(listOf("News", "Top"), cbs.groups)
        assertEquals("http://l/cbs.png", cbs.logo)
        assertEquals("Fallback name", r.channels[1].name)
        assertEquals("MyAgent", r.channels[1].userAgent)
        assertEquals("http://s/kodi.m3u8", r.channels[2].url)
        assertEquals("Kodi/20", r.channels[2].userAgent)
        assertEquals("http://r/", r.channels[2].referrer)
    }

    @Test fun sameNameGetsItsOwnKey() {
        val r = parse("#EXTM3U\n#EXTINF:-1,News\nhttp://a\n#EXTINF:-1,News\nhttp://b\n")
        assertEquals(listOf("p1|news", "p1|news#2"), r.channels.map { it.key })
    }

    @Test fun notAPlaylist() {
        val e = runCatching { parse("<html>login</html>") }.exceptionOrNull()
        assertTrue(e is IptvException)
    }

    @Test fun commaInQuotes() {
        val r = parse("#EXTINF:-1 group-title=\"Kids, Family\",Cartoons\nhttp://c\n")
        assertEquals("Cartoons", r.channels[0].name)
        assertEquals("Kids, Family", r.channels[0].group)
    }

    @Test fun guideTimes() {
        assertEquals(1_795_714_200L, XmlTv.time("20261126183000 +0100"))
        assertEquals(1_795_717_800L, XmlTv.time("20261126183000"))
        assertNull(XmlTv.time("soon"))
        assertEquals("cbsnews", XmlTv.normalise("CBS News (720p) [Geo-blocked]"))
        assertEquals("cbsnews", XmlTv.normalise("CBS News HD"))
    }

    @Test fun nowNext() {
        val a = Programme("A", 100, 200)
        val b = Programme("B", 200, 300)
        assertEquals(a to b, nowAndNext(listOf(a, b), 150))
        assertEquals(null to a, nowAndNext(listOf(a, b), 50))
        assertEquals(0.5f, a.progress(150), 0.001f)
    }

    @Test fun recentAndZap() {
        assertEquals(listOf("c", "a", "b"), recentChannels(listOf("a", "b", "c"), "c"))
        assertEquals(2, recentChannels(listOf("a", "b", "c"), "d", max = 2).size)
        assertEquals(0, zap(4, 1, 5))
        assertEquals(4, zap(0, -1, 5))
        assertEquals(0, zap(3, 1, 0))
    }

    @Test fun suggestedGuides() {
        val us = listOf(IptvChannel("k", "n", "u", tvgId = "CBS.us@SD"), IptvChannel("k2", "n", "u", tvgId = "ABC.us"))
        assertEquals(3, GuideSources.suggestFor(us).size)
        assertEquals(emptyList<String>(), GuideSources.suggestFor(listOf(IptvChannel("k", "n", "u"))))
    }
}
