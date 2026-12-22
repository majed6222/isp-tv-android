package com.isptv.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StreamParserTest {

    private fun page(name: String) = javaClass.getResource("/jatra/$name")!!.readText()

    @Test fun sourceJsonWithEscapedSlashes() {
        val c = StreamParser.best(page("source-json.html"), "http://jatrapala.com/live-tv/star-sports-1.html")!!
        assertEquals("http://jatrapala.com:8083/StarSports1HD/index.m3u8?token=abc123&e=99", c.url)
        assertEquals("config", c.method)
        assertEquals(1f, c.nameMatch)
    }

    @Test fun playerFileSetting() {
        val c = StreamParser.best(page("jwplayer-file.html"), "http://jatrapala.com/live-tv/sony-ten-1.html")!!
        assertEquals("http://jatrapala.com:8083/SonyTen1HD/index.m3u8?token=x1", c.url)
        assertEquals("field", c.method)
    }

    @Test fun htmlEntitiesAreDecoded() {
        val c = StreamParser.best(page("video-tag-entities.html"), "http://jatrapala.com/live-tv/colors-hd.html")!!
        assertEquals("http://jatrapala.com:8083/ColorsHD/index.m3u8?token=t9&e=5", c.url)
    }

    @Test fun base64Address() {
        val c = StreamParser.best(page("base64.html"), "http://jatrapala.com/live-tv/ptv.html")!!
        assertEquals("http://jatrapala.com:8083/PTV/index.m3u8?token=q4", c.url)
        assertEquals("base64", c.method)
    }

    @Test fun theChannelsOwnStreamWinsOverAnotherOnThePage() {
        val list = StreamParser.candidates(page("two-streams.html"), "http://jatrapala.com/live-tv/star-jalsha.html")
        assertEquals(2, list.size)
        assertTrue(list[0].url.contains("StarJalsha"))
        assertEquals("নাম মিলেছে (সম্ভবত সঠিক)", StreamParser.matchLabel(list[0].nameMatch))
        assertEquals("যাচাই হয়নি", StreamParser.matchLabel(list[1].nameMatch))
    }

    @Test fun noStreamGivesNothing() {
        assertNull(StreamParser.best(page("no-stream.html"), "http://jatrapala.com/live-tv/x.html"))
    }

    @Test fun nameMatchIgnoresHdTvAndPunctuation() {
        assertEquals(1f, StreamParser.nameMatch("Star Sports 1 HD", "http://h:8083/StarSports1HD/index.m3u8"))
        assertEquals(1f, StreamParser.nameMatch("star-sports-1", "http://h:8083/StarSports1HD/index.m3u8"))
        assertEquals(0f, StreamParser.nameMatch("Zee Bangla", "http://h:8083/StarJalsha/index.m3u8"))
    }

    /**
     * Real pages saved with tools/jatra_fixture.sh (real-<slug>.html, 8 pages saved on 22 Dec 2026 from a Bangladesh
     * network; the stream tokens are replaced by "TEST"): the page's own stream is found and its name matches.
     */
    @Test fun realPagesArePresent() {
        val dir = File(javaClass.getResource("/jatra/README.md")!!.toURI()).parentFile
        assertTrue(dir.listFiles { x -> x.name.startsWith("real-") }.orEmpty().size >= 8)
    }

    @Test fun realSavedPagesIfAny() {
        val dir = javaClass.getResource("/jatra/README.md")?.let { File(it.toURI()).parentFile } ?: return
        for (f in dir.listFiles { x -> x.name.startsWith("real-") && x.name.endsWith(".html") }.orEmpty()) {
            val slug = f.name.removePrefix("real-").removeSuffix(".html")
            val c = StreamParser.best(f.readText(), "http://jatrapala.com/live-tv/$slug.html")
            assertTrue("no stream in ${f.name}", c != null)
            assertTrue("${f.name}: ${c!!.url}", c.url.startsWith("http://jatrapala.com:8083/") && c.url.contains("/index.m3u8"))
            assertEquals("${f.name}: ${c.url}", "config", c.method)
            assertEquals("${f.name}: ${c.url}", 1f, c.nameMatch)
        }
    }

    @Test fun channelNumbersAreNotPrefixesOfLongerNumbers() {
        assertEquals(1f, StreamParser.nameMatch("Star Sports 1", "http://h:8083/StarSports1HD/index.m3u8"))
        assertTrue(StreamParser.nameMatch("Star Sports 1", "http://h:8083/StarSports10HD/index.m3u8") < 1f)
        assertTrue(StreamParser.nameMatch("Sony Ten 1", "http://h:8083/SonyTen12/index.m3u8") < 1f)
        assertEquals(1f, StreamParser.nameMatch("Sony Ten 2", "http://h:8083/SonyTen2/index.m3u8"))
    }
}
