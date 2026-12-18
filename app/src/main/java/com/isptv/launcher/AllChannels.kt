package com.isptv.launcher

import android.content.Context
import org.json.JSONArray

/**
 * "সব চ্যানেল": every public playlist read together. A channel found in several lists shows once,
 * with each list's address as one of its links; the fastest working link comes first.
 */
object AllChannels {

    class Source(val name: String, val url: String, val languages: Boolean, val radio: Boolean)

    /** One address of a channel. ms = how long the stream took to answer (Long.MAX_VALUE: not checked yet). */
    class Link(val url: String, val source: String) {
        @Volatile var ms = Long.MAX_VALUE
        @Volatile var smooth = true
        @Volatile var checked = false
        val dead get() = checked && ms == Long.MAX_VALUE
    }

    class Merged(val key: String, var channel: LiveScanner.Channel, @Volatile var links: List<Link>)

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

    /** Channels from every list put together. The lists' own order decides which name and logo are shown. */
    fun merge(lists: List<Pair<Source, List<LiveScanner.Channel>>>): List<Merged> {
        val byKey = LinkedHashMap<String, Merged>()
        val seenUrl = HashSet<String>()
        for ((source, channels) in lists) {
            for (channel in channels) {
                if (!seenUrl.add(channel.url)) continue
                val key = key(channel.name)
                if (key.isEmpty()) continue
                val old = byKey[key]
                if (old == null) {
                    byKey[key] = Merged(key, channel, listOf(Link(channel.url, source.name)))
                } else {
                    old.links = old.links + Link(channel.url, source.name)
                    // A logo or programme-guide id found in a later list fills the gap.
                    val c = old.channel
                    if ((c.logo.isEmpty() && channel.logo.isNotEmpty()) || (c.epgId.isEmpty() && channel.epgId.isNotEmpty())) {
                        old.channel = LiveScanner.Channel(c.group, c.name, c.url,
                            c.logo.ifEmpty { channel.logo }, c.epgId.ifEmpty { channel.epgId })
                    }
                }
            }
        }
        return byKey.values.toList()
    }

    /**
     * The links' numbers stay as they are (link 12 stays link 12); this gives the order to try them in:
     * smooth ones by speed, then ones that buffer, then ones not checked yet, dead ones last.
     */
    fun rank(merged: Merged): List<Int> = merged.links.indices.sortedWith(compareBy<Int>(
        { merged.links[it].dead },
        { !merged.links[it].checked },
        { !merged.links[it].smooth },
        { merged.links[it].ms }))

    fun best(merged: Merged): Int = rank(merged).firstOrNull() ?: 0

    fun allDead(merged: Merged) = merged.links.all { it.dead }
}
