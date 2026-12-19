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
}
