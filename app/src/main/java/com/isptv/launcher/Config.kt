package com.isptv.launcher

import android.content.Context
import org.json.JSONObject

/**
 * Settings kept on GitHub (app/src/main/assets/config.json), so that filters, Jatrapala's page
 * patterns and similar rules can change without a new APK. The copy inside the APK is used until
 * the first download, and whenever GitHub cannot be reached.
 */
object Config {
    private const val ADDRESS = "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/config.json"

    @Volatile private var data: JSONObject = JSONObject()
    private val patterns = HashMap<String, Regex>()

    fun init(context: Context) {
        if (data.length() > 0) return
        val prefs = context.getSharedPreferences("isp_tv", Context.MODE_PRIVATE)
        data = parse(prefs.getString("remote_config", null))
            ?: parse(try { context.assets.open("config.json").bufferedReader().use { it.readText() } } catch (e: Exception) { null })
            ?: JSONObject()
    }

    /** Gets the newest settings; called off the main thread. */
    fun refresh(context: Context) {
        init(context)
        val text = LiveScanner.download(ADDRESS) ?: return
        val fresh = parse(text) ?: return
        context.getSharedPreferences("isp_tv", Context.MODE_PRIVATE).edit().putString("remote_config", text).apply()
        synchronized(patterns) { patterns.clear() }
        data = fresh
    }

    private fun parse(text: String?): JSONObject? = try {
        if (text.isNullOrBlank()) null else JSONObject(text).takeIf { it.has("paidWords") }
    } catch (e: Exception) {
        null
    }

    private fun value(path: String): Any? {
        var node: Any? = data
        for (part in path.split('.')) node = (node as? JSONObject)?.opt(part) ?: return null
        return node
    }

    fun text(path: String, fallback: String): String = (value(path) as? String)?.takeIf { it.isNotEmpty() } ?: fallback

    fun number(path: String, fallback: Int): Int = (value(path) as? Number)?.toInt() ?: fallback

    /** A pattern from the settings; the fallback is used if it is missing or not a valid pattern. */
    fun regex(path: String, fallback: String): Regex = synchronized(patterns) {
        val source = text(path, fallback)
        patterns.getOrPut("$path|$source") {
            try { Regex(source, RegexOption.IGNORE_CASE) } catch (e: Exception) { Regex(fallback, RegexOption.IGNORE_CASE) }
        }
    }
}
