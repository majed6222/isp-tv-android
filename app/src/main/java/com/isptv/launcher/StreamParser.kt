package com.isptv.launcher

import java.net.URL

/**
 * Finds the stream address a channel web page gives its player, through several small adapters, and ranks
 * what they find. Each adapter reads one kind of page:
 *  - config: the pattern set on GitHub (config.json "jatra.sourcePattern", default "source": "…")
 *  - field:  player settings and HTML attributes (file: '…', src="…", hls/stream/url = …)
 *  - base64: addresses hidden as atob("…") or plain base64 text
 *  - raw:    any .m3u8 / .mpd address written anywhere in the page
 * The text is cleaned first (\/, \u002F, &amp; and other HTML entities). Every candidate carries how it was
 * found, how much that way is trusted, and how well the address matches the channel (its page name or the
 * channel name): a page that also lists other channels' streams then still gives the right one first.
 * Nothing here logs in or gets round any access control: it reads only what the page sends every visitor.
 */
object StreamParser {

    data class StreamCandidate(val url: String, val method: String, val confidence: Float, val nameMatch: Float) {
        val score get() = confidence + nameMatch
    }

    /** How sure the app is that a stream belongs to the channel, for the info card. */
    fun matchLabel(nameMatch: Float): String = when {
        nameMatch >= 0.99f -> "নাম মিলেছে (সম্ভবত সঠিক)"
        nameMatch >= 0.5f -> "নাম আংশিক মিলেছে"
        else -> "যাচাই হয়নি"
    }

    fun clean(text: String): String = text
        .replace("\\/", "/")
        .replace(Regex("""\\u00([0-9a-fA-F]{2})""")) { it.groupValues[1].toInt(16).toChar().toString() }
        .replace(Regex("""&#x([0-9a-fA-F]+);""")) { runCatching { it.groupValues[1].toInt(16).toChar().toString() }.getOrDefault(it.value) }
        .replace(Regex("""&#(\d+);""")) { runCatching { it.groupValues[1].toInt().toChar().toString() }.getOrDefault(it.value) }
        .replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&amp;", "&")

    /** All stream candidates of a page, best first. hint: the channel's name (the page name is used too). */
    fun candidates(text: String, pageUrl: String, hint: String = "", configPattern: Regex? = null): List<StreamCandidate> {
        val clean = clean(text)
        val found = LinkedHashMap<String, StreamCandidate>()
        val names = listOf(hint, slugOf(pageUrl)).filter { it.isNotBlank() }
        fun add(raw: String, method: String, confidence: Float) {
            // Jatrapala's own lists sometimes have a stray space ("…:8083/ SonyPIXHD/…"); it is removed.
            val tidy = raw.trim().replace(Regex("/\\s+"), "/").replace(" ", "%20")
            val url = (if (tidy.startsWith("//")) "http:$tidy" else absolute(tidy, pageUrl)) ?: return
            if (!isStream(url)) return
            val match = names.maxOfOrNull { nameMatch(it, url) } ?: 0f
            val old = found[url]
            if (old == null || old.confidence < confidence) found[url] = StreamCandidate(url, method, confidence, match)
        }
        val config = configPattern ?: Regex(""""source"\s*:\s*"([^"]+)"""")
        for (m in config.findAll(clean)) add(m.groupValues[1], "config", 0.9f)
        for (m in FIELD.findAll(clean)) add(m.groupValues[1], "field", 0.8f)
        for (m in BASE64.findAll(clean)) decode64(m.groupValues[1])?.let { add(it, "base64", 0.7f) }
        for (m in RAW.findAll(clean)) add(m.groupValues[1], "raw", 0.5f)
        return found.values.sortedByDescending { it.score }
    }

    fun best(text: String, pageUrl: String, hint: String = "", configPattern: Regex? = null): StreamCandidate? =
        candidates(text, pageUrl, hint, configPattern).firstOrNull()

    /**
     * 1.0 when the channel's name (letters and digits only, "hd"/"tv"/"live" left out) is inside the stream's
     * path, else the share of its words found there. "star-sports-1" and ".../StarSports1HD/index.m3u8" → 1.0.
     */
    fun nameMatch(name: String, url: String): Float {
        val path = norm(try { URL(url).path } catch (e: Exception) { url })
        val words = name.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && it !in NOISE }
        if (words.isEmpty() || path.isEmpty()) return 0f
        if (within(path, words.joinToString(""))) return 1f
        return words.count { within(path, it) }.toFloat() / words.size
    }

    /**
     * part inside text, but a number is never read as part of a longer number: "starsports1" is not in
     * "starsports10hd" (Star Sports 1 is not Star Sports 10), and "1" is not in "10".
     */
    private fun within(text: String, part: String): Boolean {
        var from = 0
        while (true) {
            val at = text.indexOf(part, from)
            if (at < 0) return false
            val before = text.getOrNull(at - 1)
            val after = text.getOrNull(at + part.length)
            val digitClash = (part.first().isDigit() && before?.isDigit() == true) ||
                (part.last().isDigit() && after?.isDigit() == true)
            if (!digitClash) return true
            from = at + 1
        }
    }

    private val NOISE = setOf("hd", "tv", "live", "channel", "html", "the", "sd", "fhd", "uhd")
    private val FIELD = Regex("""\b(?:file|src|source|hls|stream|url|videoUrl|streamUrl)["']?\s*[:=]\s*["']([^"']+\.(?:m3u8|mpd)[^"']*)["']""", RegexOption.IGNORE_CASE)
    private val BASE64 = Regex("""(?:atob\(\s*["']|["'])([A-Za-z0-9+/]{24,}={0,2})["']""")
    private val RAW = Regex("""((?:https?:)?//[^\s"'<>()\\]+\.(?:m3u8|mpd)[^\s"'<>()\\]*)""", RegexOption.IGNORE_CASE)

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]"), "")

    private fun slugOf(pageUrl: String) = try {
        URL(pageUrl).path.substringAfterLast('/').substringBeforeLast('.')
    } catch (e: Exception) { "" }

    private fun isStream(url: String) = (url.startsWith("http://") || url.startsWith("https://")) &&
        (url.contains(".m3u8") || url.contains(".mpd"))

    private fun decode64(s: String): String? = try {
        val text = String(base64(s), Charsets.UTF_8).trim()
        if (text.startsWith("http") && (text.contains(".m3u8") || text.contains(".mpd"))) text else null
    } catch (e: Exception) { null }

    // Own small decoder: java.util.Base64 needs Android 8 and the app runs from Android 6.
    private fun base64(s: String): ByteArray {
        val abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in s) {
            if (c == '=') break
            val v = abc.indexOf(c)
            require(v >= 0)
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) { bits -= 8; out.write((buffer shr bits) and 0xFF) }
        }
        return out.toByteArray()
    }

    private fun absolute(value: String, base: String): String? = try {
        val full = URL(URL(base), value.trim()).toString()
        if (full.startsWith("http://") || full.startsWith("https://")) full else null
    } catch (e: Exception) { null }
}
