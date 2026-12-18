package com.isptv.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * The programme guide ("এখন চলছে"). A GitHub workflow builds it every 6 hours from public XMLTV
 * guides (see .github/scripts/build_epg.py) and keeps only the hours around now, so it is small.
 * Channels are found by their tvg-id, or else by name, written the same way as in the script.
 */
object Epg {
    class Programme(val start: Long, val end: Long, val title: String)

    private const val ADDRESS = "https://raw.githubusercontent.com/majed6222/isp-tv-android/epg/epg.json.gz"
    private const val FRESH_MILLIS = 3 * 3_600_000L

    @Volatile private var guide: JSONObject? = null
    private val lock = Any()
    // Channel → its place in the guide, worked out once.
    private val found = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Reads the saved guide, and gets a new one when it is older than 3 hours. True if a guide is here. */
    fun load(context: Context): Boolean = synchronized(lock) {
        val file = File(context.filesDir, "epg.json.gz")
        val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > FRESH_MILLIS
        if (stale) download(file)
        if (guide == null || stale) {
            found.clear()
            guide = try {
                GZIPInputStream(file.inputStream()).bufferedReader().use { JSONObject(it.readText()) }
            } catch (e: Exception) {
                null
            } catch (e: OutOfMemoryError) {
                null
            }
        }
        guide != null
    }

    private fun download(file: File) {
        try {
            val connection = URL(ADDRESS).openConnection() as HttpURLConnection
            connection.connectTimeout = 8000
            connection.readTimeout = 20000
            try {
                if (connection.responseCode != 200) return
                val part = File(file.path + ".part")
                connection.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
                if (part.length() > 0) part.renameTo(file)
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
        }
    }

    /** "T Sports HD (4)" becomes "tsports", as in build_epg.py. */
    // Made once: building a pattern is slow, and a list can have a thousand names.
    private val brackets = Regex("\\(.*?\\)|\\[.*?\\]")
    private val extras = Regex("\\b(hd|fhd|uhd|sd|4k|hevc|live|tv|channel|india|in|bd|uk|usa?)\\b")
    private val signs = Regex("[^0-9a-z]+")

    fun normalise(name: String): String {
        val plain = name.lowercase().replace(brackets, " ")
        val short = plain.replace(extras, " ").replace(signs, "")
        return if (short.length >= 3) short else plain.replace(signs, "")
    }

    private fun programmes(channel: LiveScanner.Channel): JSONArray? {
        val data = guide ?: return null
        val key = channel.epgId + "|" + channel.name
        val index = found[key] ?: run {
            val ids = data.optJSONObject("ids")
            val names = data.optJSONObject("names")
            val byId = if (channel.epgId.isNotEmpty() && ids?.has(channel.epgId) == true) ids.optInt(channel.epgId) else -1
            val byName = names?.optInt(normalise(channel.name), -1) ?: -1
            (if (byId >= 0) byId else byName).also { found[key] = it }
        }
        if (index < 0) return null
        return data.optJSONArray("list")?.optJSONArray(index)
    }

    /** The programme on now and the one after it; null where the guide does not know. */
    fun nowAndNext(channel: LiveScanner.Channel): Pair<Programme?, Programme?> {
        val items = programmes(channel) ?: return null to null
        val minute = System.currentTimeMillis() / 60_000
        for (i in 0 until items.length()) {
            val item = items.optJSONArray(i) ?: continue
            val start = item.optLong(0)
            val end = start + item.optLong(1)
            if (minute in start until end) {
                val next = items.optJSONArray(i + 1)?.let { Programme(it.optLong(0), it.optLong(0) + it.optLong(1), it.optString(2)) }
                return Programme(start, end, item.optString(2)) to next
            }
        }
        return null to null
    }

    fun current(channel: LiveScanner.Channel): Programme? = if (guide == null) null else nowAndNext(channel).first

    /** A start or end minute as local clock time, e.g. "9:30 PM". */
    fun time(minute: Long): String =
        java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date(minute * 60_000))
}
