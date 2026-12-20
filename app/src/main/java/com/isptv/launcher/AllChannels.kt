package com.isptv.launcher

import android.content.Context
import org.json.JSONArray

/**
 * "সব চ্যানেল": every public playlist read together. A channel found in several lists shows once,
 * with each list's address as one of its links; the fastest working link comes first.
 */
object AllChannels {

    class Source(val name: String, val url: String, val languages: Boolean, val radio: Boolean)

    /**
     * One address of a channel and what is known of its health.
     * ms = how long the stream list took to answer (Long.MAX_VALUE: no answer or not asked yet).
     * segRatio = download time of one video piece / its playing time (NaN: not measured); 0.3 is good, above 1 stalls.
     * buffers / fails = times it stalled / failed while being watched (they count down again with time).
     */
    class Link(val url: String, val source: String) {
        // The country its own list entry names ("" when it names none).
        @Volatile var country = ""
        // True when the same channel name exists for more than one country and this entry named none, so it
        // was put with this country only by its name: shown as "দেশ যাচাই হয়নি" (country not checked).
        @Volatile var countryUnchecked = false
        @Volatile var ms = Long.MAX_VALUE
        @Volatile var checked = false
        @Volatile var segRatio = Double.NaN
        @Volatile var lastChecked = 0L
        @Volatile var lastOk = 0L
        @Volatile var lastFail = 0L
        @Volatile var buffers = 0
        @Volatile var fails = 0
        /** Video speed tests that could not be done (no piece, error): each pushes the link back a little. */
        @Volatile var segFails = 0
        /** Why the last video speed test failed, kept for the report ("" = it did not fail). */
        @Volatile var segFailReason = ""
        val dead get() = checked && ms == Long.MAX_VALUE
        /** Smooth unless measured slow, or it stalled more often than it played well. */
        val smooth get() = !(segRatio > 0.6) && buffers < 2
        val measured get() = !segRatio.isNaN()

        /**
         * Lower is better. A measured video speed counts most (0.25 → 250); a link only timed on its list
         * answer comes after the well-measured ones (600 + half its answer time). Each recent stall or
         * failure while watching pushes it back, so an old "good" result is not trusted for ever.
         */
        fun score(): Double {
            val base = if (measured) segRatio * 1000 else 600.0 + minOf(ms, 4000L) / 2.0
            return base + buffers * 400.0 + fails * 800.0 + minOf(segFails, 3) * 150.0
        }
    }

    /** [key] is the merge key, also kept in each channel shown (LiveScanner.Channel.key). */
    class Merged(val key: String, var channel: LiveScanner.Channel, @Volatile var links: List<Link>, val country: String = "")

    // ---------------------------------------------------------------- Link health, kept between visits

    /**
     * One line per link: url, ms (-1 none), segRatio (-1 unknown), lastChecked, lastOk, lastFail, buffers, fails,
     * segFails, segFailReason (the last two were added later; older lines without them still read).
     * Speeds older than [freshHours] are not used (the link is asked again); stalls and failures fade after a day each.
     */
    fun healthLine(l: Link) = listOf(l.url, if (l.ms == Long.MAX_VALUE) -1 else l.ms,
        if (l.measured) "%.3f".format(java.util.Locale.US, l.segRatio) else "-1",
        l.lastChecked, l.lastOk, l.lastFail, l.buffers, l.fails, l.segFails, l.segFailReason.replace('\t', ' ')).joinToString("\t")

    fun applyHealth(l: Link, parts: List<String>, freshHours: Int, now: Long = System.currentTimeMillis()) {
        if (parts.size < 8) return
        val checkedAt = parts[3].toLongOrNull() ?: 0L
        l.lastOk = parts[4].toLongOrNull() ?: 0L
        l.lastFail = parts[5].toLongOrNull() ?: 0L
        val day = 86_400_000L
        // A stall or failure counts for about a day; a later good playback forgives it sooner.
        val faded = ((now - maxOf(l.lastFail, l.lastOk)) / day).toInt().coerceAtLeast(0)
        l.buffers = ((parts[6].toIntOrNull() ?: 0) - faded).coerceAtLeast(0)
        l.fails = ((parts[7].toIntOrNull() ?: 0) - faded).coerceAtLeast(0)
        // Failed speed tests fade from the time of the last test.
        val testFaded = ((now - checkedAt) / day).toInt().coerceAtLeast(0)
        l.segFails = ((parts.getOrNull(8)?.toIntOrNull() ?: 0) - testFaded).coerceAtLeast(0)
        l.segFailReason = parts.getOrNull(9).orEmpty()
        if (now - checkedAt > freshHours * 3_600_000L) return
        val ms = parts[1].toLongOrNull() ?: -1
        // A link with no answer is asked again when opened; only answers are kept.
        if (ms < 0) return
        l.checked = true
        l.ms = ms
        l.lastChecked = checkedAt
        parts[2].toDoubleOrNull()?.takeIf { it >= 0 }?.let { l.segRatio = it }
    }

    private const val ADDRESS = "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/playlists.json"

    /** The public playlists, as Home keeps them (refreshed from GitHub), else the ones inside the app. */
    fun sources(context: Context): List<Source> {
        val prefs = context.getSharedPreferences("isp_tv", Context.MODE_PRIVATE)
        fun parse(text: String?): List<Source> = try {
            val array = JSONArray(text ?: "")
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }.mapNotNull {
                val url = it.optString("url")
                val flags = it.optJSONObject("flags")
                val radio = flags?.optBoolean("radio") == true || it.optString("key").contains("radio")
                if (!url.startsWith("http") || LiveScanner.isPlatform(url)) null
                else Source(it.optString("name"), url, flags?.optBoolean("languages") == true, radio)
            }
        } catch (e: Exception) {
            emptyList()
        }
        val public = parse(prefs.getString("playlists_json", null)).ifEmpty {
            parse(context.assets.open("playlists.json").bufferedReader().use { it.readText() })
        }
        // The viewer's own playlists (added with "লিংক যোগ করুন") join "সব চ্যানেল" too.
        val own = try {
            val array = JSONArray(prefs.getString("my_playlists", "[]"))
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }
                .filter { it.optString("url").startsWith("http") && !LiveScanner.isPlatform(it.optString("url")) }
                .map { Source(it.optString("name").ifEmpty { "নিজের লিস্ট" }, it.optString("url"), false, false) }
        } catch (e: Exception) {
            emptyList()
        }
        return own + public.filter { p -> own.none { it.url == p.url } }
    }

    fun address() = ADDRESS

    private val brackets = Regex("[\\[({][^\\])}]*[\\])}]")
    private val quality = Regex("(?i)\\b(hd|fhd|uhd|sd|4k|hevc|h265|\\d{3,4}p|backup|live|official|new)\\b")
    private val extra = Regex("(?i)\\b(tv|channel|bd|in|india|bangladesh|uk|usa?)\\b")
    private val signs = Regex("[^\\p{L}\\p{N}]")

    /** The same channel under slightly different names gets the same key: "Jamuna TV HD" = "JAMUNA TV". */
    // Worked out once per name: a list of 5000 channels asked for keys again and again froze the screen.
    private val keys = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun key(name: String): String = keys[name] ?: makeKey(name).also { if (keys.size < 50_000) keys[name] = it }

    private fun makeKey(name: String): String {
        val base = brackets.replace(name.lowercase(), " ")
        val plain = quality.replace(base, " ")
        val full = signs.replace(plain, "")
        val short = signs.replace(extra.replace(plain, " "), "")
        return if (short.length >= 3) short else full.ifEmpty { signs.replace(base, "") }
    }

    private val countryWords = mapOf(
        "bd" to "BD", "bangladesh" to "BD", "in" to "IN", "india" to "IN", "indian" to "IN",
        "uk" to "UK", "us" to "US", "usa" to "US", "pk" to "PK", "pakistan" to "PK", "np" to "NP", "nepal" to "NP")
    private val word = Regex("[\\p{L}\\p{N}]+")

    /**
     * The country a list entry says it is from, if it says: a country word in its name ("Colors UK"),
     * the ending of its programme-guide id ("colors.uk") or its list group ("India | Hindi"). Empty when unknown.
     */
    fun countryOf(c: LiveScanner.Channel): String {
        fun from(text: String) = word.findAll(text.lowercase()).mapNotNull { countryWords[it.value] }.firstOrNull()
        val epgEnd = c.epgId.substringAfterLast('.', "").lowercase()
        return from(c.name) ?: countryWords[epgEnd] ?: from(c.group) ?: ""
    }

    /**
     * Channels from every list put together. The lists' own order decides which name and logo are shown.
     * The same name from different countries stays apart ("Colors UK" and "Colors India" are two channels);
     * an entry that names no country joins the first one of that name. The second and later countries
     * show their country after the name.
     */
    fun merge(lists: List<Pair<Source, List<LiveScanner.Channel>>>): List<Merged> {
        val byKey = LinkedHashMap<String, Merged>()
        val firstOfName = HashMap<String, String>()
        // The same programme-guide id is the strongest sign of the same channel: it decides before the name.
        val byEpg = HashMap<String, String>()
        val seenUrl = HashSet<String>()
        for ((source, channels) in lists) {
            for (channel in channels) {
                if (!seenUrl.add(channel.url)) continue
                val name = key(channel.name)
                if (name.isEmpty()) continue
                val country = countryOf(channel)
                val first = firstOfName[name]
                val epg = channel.epgId.trim().lowercase()
                val bucket = when {
                    epg.isNotEmpty() && byEpg[epg] != null && byEpg[epg]!!.substringBefore('#') == name -> byEpg[epg]!!
                    first == null -> name
                    country.isEmpty() -> first
                    byKey[first]?.country.let { it == country || it.isNullOrEmpty() } -> first
                    else -> "$name#$country"
                }
                val old = byKey[bucket]
                if (old == null) {
                    val shown = if (bucket == name) channel
                        else LiveScanner.Channel(channel.group, "${channel.name.trim()} ($country)".takeIf { !channel.name.contains(country, true) } ?: channel.name,
                            channel.url, channel.logo, channel.epgId)
                    byKey[bucket] = Merged(bucket, shown, listOf(Link(channel.url, source.name).also { it.country = country }), country)
                    if (first == null) firstOfName[name] = bucket
                    if (epg.isNotEmpty()) byEpg.putIfAbsent(epg, bucket)
                } else {
                    if (epg.isNotEmpty()) byEpg.putIfAbsent(epg, bucket)
                    old.links = old.links + Link(channel.url, source.name).also { it.country = country }
                    // A logo or programme-guide id found in a later list fills the gap.
                    val c = old.channel
                    if ((c.logo.isEmpty() && channel.logo.isNotEmpty()) || (c.epgId.isEmpty() && channel.epgId.isNotEmpty())) {
                        old.channel = LiveScanner.Channel(c.group, c.name, c.url,
                            c.logo.ifEmpty { channel.logo }, c.epgId.ifEmpty { channel.epgId })
                    }
                    // The first entry named no country, a later one does: the group now has that country.
                    if (old.country.isEmpty() && country.isNotEmpty()) byKey[bucket] = Merged(old.key, old.channel, old.links, country)
                }
            }
        }
        // A name kept apart for two or more countries: its entries that named no country are marked.
        val countries = byKey.values.groupBy { it.key.substringBefore('#') }
        for ((_, group) in countries) {
            if (group.size < 2) continue
            for (m in group) for (l in m.links) if (l.country.isEmpty()) l.countryUnchecked = true
        }
        return byKey.values.toList()
    }

    /**
     * The links' numbers stay as they are (link 12 stays link 12); this gives the order to try them in:
     * answered links by score (measured video speed, then list answer time, minus stalls and failures),
     * then ones not checked yet, dead ones last.
     */
    fun rank(merged: Merged): List<Int> = merged.links.indices.sortedWith(compareBy<Int>(
        { merged.links[it].dead },
        { !merged.links[it].checked },
        { merged.links[it].score() }))

    fun best(merged: Merged): Int = rank(merged).firstOrNull() ?: 0

    fun allDead(merged: Merged) = merged.links.all { it.dead }
}
