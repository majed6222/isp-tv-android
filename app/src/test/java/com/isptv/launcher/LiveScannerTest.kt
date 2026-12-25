package com.isptv.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Playlist reading and the scan's completion state (gradle testDebugUnitTest). */
class LiveScannerTest {

    @Test fun m3uIsRead() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="somoy.bd" tvg-logo="http://l/somoy.png" group-title="News",Somoy TV
            http://s/somoy.m3u8
            #EXTINF:-1 group-title="Sports",T Sports (4) (4) (4)
            relative/tsports.m3u8
        """.trimIndent()
        val list = LiveScanner.parseM3u(text, "http://host/list/all.m3u")
        assertEquals(2, list.size)
        assertEquals("Somoy TV", list[0].name)
        assertEquals("somoy.bd", list[0].epgId)
        assertEquals("News", list[0].group)
        assertEquals("T Sports (4)", list[1].name)
        assertEquals("http://host/list/relative/tsports.m3u8", list[1].url)
    }

    @Test fun lockedAndDisguisedEntriesAreLeftOut() {
        val text = """
            #EXTM3U
            #EXTINF:-1,Locked
            #KODIPROP:inputstream.adaptive.license_key=abc
            http://s/locked.mpd
            #EXTINF:-1,Disguised
            http://user@other/x.m3u8
            #EXTINF:-1,Open
            http://s/open.m3u8
        """.trimIndent()
        val list = LiveScanner.parseM3u(text, "http://host/")
        assertEquals(listOf("Open"), list.map { it.name })
    }

    @Test fun apiListIsRead() {
        val list = LiveScanner.parseApi("""{"channels":[{"name":"ATN News","url":"/live/atn.m3u8","category":"News"},{"title":"no link"}]}""", "http://10.0.0.5/")
        assertEquals(1, list.size)
        assertEquals("http://10.0.0.5/live/atn.m3u8", list[0].url)
    }

    @Test fun onlyAFinishedScanIsFull() {
        assertTrue(LiveScanner.ScanResult(10, 10, 2, false, false, emptyList()).completedFully)
        assertFalse(LiveScanner.ScanResult(10, 7, 2, true, false, emptyList()).completedFully)
        assertFalse(LiveScanner.ScanResult(10, 10, 2, false, true, emptyList()).completedFully)
        assertFalse(LiveScanner.ScanResult(10, 9, 2, false, false, emptyList()).completedFully)
    }

    @Test fun scanThatIsCancelledIsPartial() {
        val candidates = (1..5).map { LiveScanner.Candidate("http://192.0.2.$it/", "c$it") }
        val result = LiveScanner.scan(candidates, { true }, { _, _ -> }, { })
        assertFalse(result.completedFully)
        assertTrue(result.cancelled)
        assertEquals(5, result.left.size)
    }

    @Test fun jatrapalaListIsReadWhateverIsInsideTheLinks() {
        val html = """
            <ul class="menu"><li><a href="/live-tv/bangla.html">Bangla</a></li><li><a href="/live-tv/sports.html">Sports</a></li></ul>
            <div class="product"><a href="/live-tv/zee-bangla.html"><img src="zb.png" alt="Zee Bangla"></a>
              <div class="product-title"><a href="/live-tv/zee-bangla.html"><span>Zee Bangla</span></a></div></div>
            <div class="product"><a href="http://jatrapala.com/live-tv/star-jalsha.html" title="Star Jalsha"><img src="sj.png"></a></div>
            <div class="product"><a href="/live-tv/colors-bangla.html"><img src="cb.png"></a></div>
            <a href="/live-tv/sub/folder.html">Not a channel</a>
            <a href="http://other.com/live-tv/x.html">Other site</a>
        """.trimIndent()
        val list = LiveScanner.parseJatraList(html, "http://jatrapala.com/live-tv.html")
        assertEquals(listOf("Zee Bangla", "Star Jalsha", "Colors Bangla"), list.map { it.name })
        assertEquals("http://jatrapala.com/live-tv/zee-bangla.html", list[0].url)
    }

    @Test fun jatrapalaListInScriptIsReadToo() {
        val html = """<script>var ch=[{"url":"\/live-tv\/sony-ten-1.html","logo":"a.png"},{"url":"/live-tv/ptv.html"}];</script>"""
        val list = LiveScanner.parseJatraList(html, "http://jatrapala.com/live-tv.html")
        assertEquals(listOf("Sony Ten 1", "Ptv"), list.map { it.name })
    }

    @Test fun channelPageStreamIsFoundInSeveralForms() {
        val page = "http://jatrapala.com/live-tv/x.html"
        assertEquals("http://jatrapala.com:8083/A/index.m3u8?token=1",
            LiveScanner.jatraSourceIn(""""source": "http:\/\/jatrapala.com:8083\/ A\/index.m3u8?token=1"""", page))
        assertEquals("http://jatrapala.com:8083/B/index.m3u8",
            LiveScanner.jatraSourceIn("""player.setup({ file: 'http://jatrapala.com:8083/B/index.m3u8' })""", page))
        assertEquals("http://jatrapala.com/hls/c.m3u8",
            LiveScanner.jatraSourceIn("""<video src="/hls/c.m3u8"></video>""", page))
        assertEquals("http://cdn.example.com/d/index.m3u8",
            LiveScanner.jatraSourceIn("""var x = "//cdn.example.com/d/index.m3u8";""", page))
        assertEquals(null, LiveScanner.jatraSourceIn("<p>no stream here</p>", page))
    }

    @Test
    fun khulnaplexPageListIsRead() {
        val html = javaClass.getResource("/live/khulnaplex.html")!!.readText()
        val list = LiveScanner.parseLinks(html, "http://khulnaplex.net/tv/")
        assertTrue("found ${list.size}", list.size >= 130)
        assertTrue(list.any { it.url == "http://10.10.20.14/BTV/index.m3u8" && it.name == "BTV" })
        assertTrue("sample address in a comment", list.none { it.url.contains("example.com") })
        assertTrue(list.all { it.url.startsWith("http://10.10.20.14/") })
    }
}
