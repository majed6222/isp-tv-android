package com.isptv.launcher

import android.content.Context
import org.json.JSONObject

/**
 * The sections of a channel list (বাংলা নিউজ, কলকাতা বাংলা, স্পোর্টস …), read from categories.json on GitHub,
 * so that channels can be sorted differently without a new version of the app.
 */
object Categories {

    private class Rule(val name: String, val words: List<String>, val groups: Set<String>)

    private const val ADDRESS = "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/categories.json"

    @Volatile private var rules: List<Rule> = emptyList()
    // The order in which the sections are shown (the rules are checked in their own order).
    @Volatile private var shown: List<String> = emptyList()
    @Volatile var other = "অন্যান্য"
        private set

    private val signs = Regex("[^\\p{L}\\p{N}&]+")

    /** " zee bangla hd " — so that a word is found only as a whole word. */
    private fun words(text: String) = " " + signs.replace(text.lowercase(), " ").trim() + " "

    private fun parse(text: String?): Boolean {
        return try {
            val json = JSONObject(text ?: return false)
            val list = json.optJSONArray("categories") ?: return false
            val parsed = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.map { item ->
                val w = item.optJSONArray("words")
                val g = item.optJSONArray("groups")
                Rule(item.optString("name"),
                    (0 until (w?.length() ?: 0)).map { words(w!!.optString(it)).trim() }.filter { it.isNotEmpty() },
                    (0 until (g?.length() ?: 0)).map { words(g!!.optString(it)).trim() }.filter { it.isNotEmpty() }.toSet())
            }.filter { it.name.isNotEmpty() }
            if (parsed.size < 3) return false
            rules = parsed
            other = json.optString("other").ifEmpty { "অন্যান্য" }
            val order = json.optJSONArray("order")
            shown = (0 until (order?.length() ?: 0)).map { order!!.optString(it) }.filter { it.isNotEmpty() }
            true
        } catch (e: Exception) {
            false
        }
    }

    /** The rules kept from GitHub, else the ones inside the app. Quick: no network. */
    fun load(context: Context) {
        if (rules.isNotEmpty()) return
        val prefs = context.getSharedPreferences("isp_tv", Context.MODE_PRIVATE)
        if (!parse(prefs.getString("categories_json", null))) {
            parse(try { context.assets.open("categories.json").bufferedReader().use { it.readText() } } catch (e: Exception) { null })
        }
    }

    /** The newest rules from GitHub (on a background thread). */
    fun refresh(context: Context) {
        load(context)
        val text = LiveScanner.download(ADDRESS) ?: return
        val before = rules
        if (parse(text)) {
            context.getSharedPreferences("isp_tv", Context.MODE_PRIVATE).edit().putString("categories_json", text).apply()
        } else {
            rules = before
        }
    }

    fun order(): List<String> {
        val names = rules.map { it.name }
        return (shown.filter { it in names } + names.filter { it !in shown } + other).distinct()
    }

    /** The section of a channel: its name decides first, then the playlist's own group, then its script. */
    fun of(name: String, group: String): String {
        val n = words(name)
        for (rule in rules) if (rule.words.any { n.contains(" $it ") }) return rule.name
        val g = words(group).trim()
        for (rule in rules) if (g.isNotEmpty() && g in rule.groups) return rule.name
        for (rule in rules) if (g.isNotEmpty() && rule.groups.any { " $g ".contains(" $it ") }) return rule.name
        return when {
            Regex("[\\u0980-\\u09FF]").containsMatchIn(name) -> rules.firstOrNull { it.name.contains("বাংলা") && it.name.contains("বিনোদন") }?.name ?: other
            Regex("[\\u0900-\\u097F]").containsMatchIn(name) -> rules.firstOrNull { it.name.contains("হিন্দি") && it.name.contains("বিনোদন") }?.name ?: other
            else -> other
        }
    }
}
