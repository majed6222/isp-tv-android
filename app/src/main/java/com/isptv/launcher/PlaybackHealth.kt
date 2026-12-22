package com.isptv.launcher

import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Playback counts kept on this device for the last 7 days (no data leaves the device): channel starts, first
 * pictures and their time, "no picture", VLC starts and VLC pictures, and the frames each player drew and lost.
 * Shown in Home's scan dashboard, and the base for comparing the app's own player with VLC on a real device.
 */
object PlaybackHealth {

    private val day = SimpleDateFormat("yyyyMMdd", Locale.US)
    private fun key(d: Date = Date()) = "pb_" + day.format(d)

    @Synchronized
    fun add(prefs: SharedPreferences, vararg pairs: Pair<String, Long>) {
        val k = key()
        val map = parse(prefs.getString(k, "").orEmpty()).toMutableMap()
        for ((name, v) in pairs) map[name] = (map[name] ?: 0L) + v
        prefs.edit().putString(k, map.entries.joinToString(";") { "${it.key}=${it.value}" }).apply()
    }

    fun parse(s: String): Map<String, Long> = s.split(';').mapNotNull { e ->
        val i = e.indexOf('=')
        if (i <= 0) null else e.substring(0, i) to (e.substring(i + 1).toLongOrNull() ?: return@mapNotNull null)
    }.toMap()

    /** The last 7 days added together. */
    fun week(prefs: SharedPreferences): Map<String, Long> {
        val out = HashMap<String, Long>()
        val now = System.currentTimeMillis()
        for (n in 0 until 7) for ((k, v) in parse(prefs.getString(key(Date(now - n * 86_400_000L)), "").orEmpty()))
            out[k] = (out[k] ?: 0L) + v
        return out
    }

    fun report(prefs: SharedPreferences): String {
        val w = week(prefs)
        fun g(k: String) = w[k] ?: 0L
        if (g("starts") == 0L) return "প্লেব্যাক (৭ দিন): এখনো কোনো হিসাব নেই।"
        val first = g("first")
        val avg = if (first > 0) "%.1f".format(g("firstMs") / first / 1000.0) else "-"
        val exoLoss = if (g("exoFrames") > 0) "%.2f".format(g("exoDropped") * 100.0 / (g("exoFrames") + g("exoDropped"))) else "-"
        val vlcLoss = if (g("vlcShown") > 0) "%.2f".format(g("vlcLost") * 100.0 / (g("vlcShown") + g("vlcLost"))) else "-"
        return "প্লেব্যাক (৭ দিন, এই ডিভাইসে):\n" +
            "চ্যানেল শুরু ${g("starts")} • ছবি এসেছে ${first} বার (গড়ে $avg সে) • ছবি আসেনি ${g("noPicture")} বার\n" +
            "অ্যাপের প্লেয়ার: ফ্রেম ${g("exoFrames")}, বাদ ${g("exoDropped")} ($exoLoss%)\n" +
            "VLC: চালু ${g("vlcStarts")} বার, ছবি এসেছে ${g("vlcFirst")} বার • দেখানো ${g("vlcShown")}, হারানো ${g("vlcLost")} ($vlcLoss%)"
    }
}
