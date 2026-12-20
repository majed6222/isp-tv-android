package com.isptv.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Channel matching, link ranking and link health (gradle testDebugUnitTest). */
class AllChannelsTest {

    private fun src(name: String) = AllChannels.Source(name, "https://example.com/$name.m3u", false, false)
    private fun ch(name: String, url: String, group: String = "", epg: String = "") = LiveScanner.Channel(group, name, url, "", epg)

    // ------------------------------------------------------------ matching

    @Test fun sameChannelUnderDifferentNamesMerges() {
        val merged = AllChannels.merge(listOf(
            src("a") to listOf(ch("Jamuna TV HD", "http://a/1.m3u8")),
            src("b") to listOf(ch("JAMUNA TV", "http://b/1.m3u8")),
            src("c") to listOf(ch("Jamuna TV (Backup)", "http://c/1.m3u8"))))
        assertEquals(1, merged.size)
        assertEquals(3, merged[0].links.size)
    }

    @Test fun sameNameFromTwoCountriesStaysApart() {
        val merged = AllChannels.merge(listOf(
            src("a") to listOf(ch("Colors India", "http://a/1.m3u8")),
            src("b") to listOf(ch("Colors UK", "http://b/1.m3u8"))))
        assertEquals(2, merged.size)
        assertNotEquals(merged[0].key, merged[1].key)
    }

    @Test fun countryFromProgrammeGuideIdSplitsToo() {
        val merged = AllChannels.merge(listOf(
            src("a") to listOf(ch("Colors", "http://a/1.m3u8", epg = "colors.in")),
            src("b") to listOf(ch("Colors", "http://b/1.m3u8", epg = "colors.uk"))))
        assertEquals(2, merged.size)
        assertTrue(merged[1].channel.name.contains("UK"))
    }

    @Test fun entryWithoutCountryJoinsTheFirst() {
        val merged = AllChannels.merge(listOf(
            src("a") to listOf(ch("Somoy TV BD", "http://a/1.m3u8")),
            src("b") to listOf(ch("Somoy TV", "http://b/1.m3u8"))))
        assertEquals(1, merged.size)
        assertEquals(2, merged[0].links.size)
    }

    @Test fun sameAddressIsNotAddedTwice() {
        val merged = AllChannels.merge(listOf(
            src("a") to listOf(ch("ATN Bangla", "http://x/1.m3u8")),
            src("b") to listOf(ch("ATN Bangla", "http://x/1.m3u8"))))
        assertEquals(1, merged[0].links.size)
    }

    @Test fun differentChannelsStayApart() {
        val merged = AllChannels.merge(listOf(src("a") to listOf(
            ch("Star Jalsha", "http://a/1"), ch("Star Jalsha Movies", "http://a/2"), ch("Zee Bangla", "http://a/3"), ch("Zee Bangla Cinema", "http://a/4"))))
        assertEquals(4, merged.size)
    }

    // ------------------------------------------------------------ ranking

    private fun link(ms: Long, ratio: Double = Double.NaN, fails: Int = 0, buffers: Int = 0) =
        AllChannels.Link("http://l/$ms/$ratio/$fails/$buffers", "s").apply {
            checked = true; this.ms = ms; segRatio = ratio; this.fails = fails; this.buffers = buffers
        }

    @Test fun fastVideoBeatsFastListAnswer() {
        // Link 0 answers its list in 100 ms but its video is slow; link 1 answers in 400 ms with fast video.
        val m = AllChannels.Merged("k", ch("X", "u"), listOf(link(100, ratio = 1.4), link(400, ratio = 0.2)))
        assertEquals(1, AllChannels.best(m))
    }

    @Test fun measuredGoodBeatsUnmeasured() {
        val m = AllChannels.Merged("k", ch("X", "u"), listOf(link(80), link(500, ratio = 0.4)))
        assertEquals(1, AllChannels.best(m))
    }

    @Test fun failuresWhileWatchingPushBack() {
        val m = AllChannels.Merged("k", ch("X", "u"), listOf(link(100, ratio = 0.2, fails = 1), link(300, ratio = 0.5)))
        assertEquals(1, AllChannels.best(m))
    }

    @Test fun deadAndUncheckedComeLast() {
        val dead = AllChannels.Link("http://dead", "s").apply { checked = true }
        val unchecked = AllChannels.Link("http://new", "s")
        val m = AllChannels.Merged("k", ch("X", "u"), listOf(dead, unchecked, link(2000, ratio = 0.9)))
        assertEquals(listOf(2, 1, 0), AllChannels.rank(m))
        assertTrue(dead.dead)
    }

    // ------------------------------------------------------------ health kept between visits

    @Test fun healthRoundTrip() {
        val now = System.currentTimeMillis()
        val a = link(250, ratio = 0.35).apply { lastChecked = now; lastOk = now; buffers = 1 }
        val b = AllChannels.Link(a.url, "s")
        AllChannels.applyHealth(b, AllChannels.healthLine(a).split("\t"), 6, now)
        assertTrue(b.checked)
        assertEquals(250L, b.ms)
        assertEquals(0.35, b.segRatio, 0.001)
        assertEquals(1, b.buffers)
    }

    @Test fun oldSpeedIsAskedAgainButFailuresAreKept() {
        val now = System.currentTimeMillis()
        val a = link(250, ratio = 0.35, fails = 2).apply { lastChecked = now - 10 * 3_600_000L; lastFail = now - 3_600_000L }
        val b = AllChannels.Link(a.url, "s")
        AllChannels.applyHealth(b, AllChannels.healthLine(a).split("\t"), 6, now)
        assertFalse(b.checked)
        assertEquals(2, b.fails)
    }

    @Test fun failuresFadeWithTime() {
        val now = System.currentTimeMillis()
        val a = link(250, fails = 2).apply { lastChecked = now; lastFail = now - 3 * 86_400_000L }
        val b = AllChannels.Link(a.url, "s")
        AllChannels.applyHealth(b, AllChannels.healthLine(a).split("\t"), 6, now)
        assertEquals(0, b.fails)
    }

    @Test fun failedSpeedTestIsKeptWithItsReason() {
        val now = System.currentTimeMillis()
        val a = link(250).apply { lastChecked = now; segFails = 2; segFailReason = "piece answered 403" }
        val b = AllChannels.Link(a.url, "s")
        AllChannels.applyHealth(b, AllChannels.healthLine(a).split("\t"), 6, now)
        assertEquals(2, b.segFails)
        assertEquals("piece answered 403", b.segFailReason)
        // It counts against the link: an equal link without failed tests comes first.
        val m = AllChannels.Merged("k", ch("X", "u"), listOf(b, link(250)))
        assertEquals(1, AllChannels.best(m))
    }

    @Test fun olderHealthLinesStillRead() {
        val now = System.currentTimeMillis()
        val b = AllChannels.Link("http://old", "s")
        AllChannels.applyHealth(b, listOf("http://old", "300", "0.4", now.toString(), "0", "0", "0", "0"), 6, now)
        assertTrue(b.checked)
        assertEquals(0, b.segFails)
    }

    @Test fun sameGuideIdJoinsEvenWithoutCountry() {
        val merged = AllChannels.merge(listOf(
            src("a") to listOf(ch("Colors", "http://a/1.m3u8", epg = "colors.in")),
            src("b") to listOf(ch("Colors", "http://b/1.m3u8", epg = "colors.uk")),
            src("c") to listOf(ch("Colors HD", "http://c/1.m3u8", epg = "colors.uk"))))
        assertEquals(2, merged.size)
        assertEquals(2, merged.first { it.country == "UK" }.links.size)
    }

    @Test fun entryWithoutCountryIsMarkedWhenTheNameHasTwoCountries() {
        val merged = AllChannels.merge(listOf(src("a") to listOf(ch("Colors UK", "u1"), ch("Colors India", "u2"), ch("Colors", "u3"))))
        val unchecked = merged.flatMap { m -> m.links.filter { it.countryUnchecked }.map { it.url } }
        assertEquals(listOf("u3"), unchecked)
        val single = AllChannels.merge(listOf(src("b") to listOf(ch("Somoy TV", "s1"), ch("Somoy TV BD", "s2"))))
        assertTrue(single.all { m -> m.links.none { it.countryUnchecked } })
    }
}
