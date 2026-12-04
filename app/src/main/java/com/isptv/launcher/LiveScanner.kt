package com.isptv.launcher

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds BDIX live TV servers on the network the device is connected to.
 *
 * A BDIX server only answers inside its own ISP network, so a fixed list of public candidate addresses
 * (assets/bdix_live.txt) is asked once each. Nothing else is scanned: no address ranges, no other ports,
 * no logins. A server is kept when its answer looks like a live TV list.
 */
object LiveScanner {
    class Candidate(val url: String, val name: String)
    class Server(val name: String, val url: String, val channels: Int)
    class Channel(val group: String, val name: String, val url: String)

    private const val AGENT = "ISP-TV"
    private const val PARALLEL = 40
    // Checks the whole scan; an address that does not answer by then is given up.
    private const val SCAN_SECONDS = 40L

    private val liveHint = Regex("channel_logo|/api/channels|LiveTV", RegexOption.IGNORE_CASE)
    private val hiddenHosts = setOf("172.17.50.112", "jatrapala.com", "www.jatrapala.com")

    private class Reply(val status: Int, val text: String)

    /** One candidate per line: address, a tab, then an optional name. */
    fun parseCandidates(text: String?): List<Candidate> {
        if (text == null) return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<Candidate>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val address = line.substringBefore('\t').trim()
            val name = if (line.contains('\t')) line.substringAfter('\t').trim() else ""
            val url = normalize(address) ?: continue
            if (hostOf(url) in hiddenHosts) continue
            if (seen.add(url.lowercase())) out.add(Candidate(url, name))
        }
        return out
    }

    // An address without a file name gets a closing slash, so that "api/channels" can be added to it.
    private fun normalize(address: String): String? {
        if (!(address.startsWith("http://") || address.startsWith("https://"))) return null
        if (address.any { it.isWhitespace() }) return null
        return try {
            URL(address)
            if (Regex("\\.[A-Za-z0-9]{2,4}$").containsMatchIn(address) || address.contains('?') || address.endsWith("/")) {
                address
            } else {
                "$address/"
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun hostOf(address: String): String = try {
        URL(address).host.lowercase()
    } catch (e: Exception) {
        ""
    }

    /**
     * Names the current Wi-Fi or LAN network by the address blocks of this device, such as "192.168.1".
     * Empty without Wi-Fi or LAN (mobile data cannot reach BDIX servers). Needs no permission.
     */
    fun networkKey(): String {
        try {
            val blocks = sortedSetOf<String>()
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            // Some devices hide their interfaces; then every network counts as the same one and scans stay possible.
            if (interfaces.isEmpty()) return "unknown"
            for (item in interfaces) {
                val name = item.name.lowercase()
                if (!item.isUp || item.isLoopback) continue
                if (!(name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en"))) continue
                for (address in item.inetAddresses.toList()) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        val b = address.address
                        blocks.add("${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}")
                    }
                }
            }
            return blocks.joinToString(",")
        } catch (e: Exception) {
            return ""
        }
    }

    private fun fetch(address: String, connectMs: Int, readMs: Int, maxBytes: Int): Reply? {
        return try {
            val connection = URL(address).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = connectMs
                connection.readTimeout = readMs
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", AGENT)
                val status = connection.responseCode
                val text = if (status in 200..299) {
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(8192)
                        val out = java.io.ByteArrayOutputStream()
                        while (out.size() < maxBytes) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                        }
                        out.toString("UTF-8")
                    }
                } else {
                    ""
                }
                Reply(status, text)
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Downloads a text file, for the candidate list kept on GitHub. */
    fun download(address: String): String? = fetch(address, 6000, 6000, 400_000)?.takeIf { it.status == 200 }?.text

    /**
     * Asks every candidate once. [found] is called from a worker thread for each live TV server.
     * [cancelled] is checked often, so that the work stops soon after the screen is left.
     */
    fun scan(
        candidates: List<Candidate>,
        cancelled: () -> Boolean,
        progress: (done: Int, total: Int) -> Unit,
        found: (Server) -> Unit
    ) {
        val pool = Executors.newFixedThreadPool(PARALLEL) { runnable ->
            Thread(runnable).apply { isDaemon = true }
        }
        val done = AtomicInteger(0)
        for (candidate in candidates) {
            pool.execute {
                try {
                    probeOne(candidate, cancelled, found)
                } finally {
                    progress(done.incrementAndGet(), candidates.size)
                }
            }
        }
        pool.shutdown()
        try {
            if (!pool.awaitTermination(SCAN_SECONDS, TimeUnit.SECONDS)) pool.shutdownNow()
        } catch (e: InterruptedException) {
            pool.shutdownNow()
        }
    }

    private fun probeOne(candidate: Candidate, cancelled: () -> Boolean, found: (Server) -> Unit) {
        if (cancelled()) return
        val server = probe(candidate) ?: return
        if (!cancelled()) found(server)
    }

    private fun probe(candidate: Candidate): Server? {
        val reply = fetch(candidate.url, 2500, 3000, 100_000) ?: return null
        if (reply.status != 200) return null
        val text = reply.text
        if (!(text.trimStart().startsWith("#EXTM3U") || liveHint.containsMatchIn(text))) return null
        val count = channelsOf(candidate.url).size
        val name = candidate.name.ifBlank { hostOf(candidate.url) }
        return Server(name, candidate.url, count)
    }

    /** Reads a server's channels from its channel API or its .m3u playlist. Empty if it has neither. */
    fun channelsOf(address: String): List<Channel> {
        val base = address.replaceFirst(Regex("[^/]*$"), "")
        fetch(base + "api/channels", 3000, 5000, 3_000_000)?.takeIf { it.status == 200 }?.let { reply ->
            val list = parseApi(reply.text, base)
            if (list.isNotEmpty()) return list
        }
        val page = fetch(address, 3000, 6000, 3_000_000)?.takeIf { it.status == 200 } ?: return emptyList()
        return if (page.text.trimStart().startsWith("#EXTM3U")) parseM3u(page.text, base) else emptyList()
    }

    // Only http and https addresses are accepted, so that a list cannot make the player open anything else.
    private fun absolute(value: String, base: String): String? = try {
        val full = URL(URL(base), value.trim()).toString()
        if (full.startsWith("http://") || full.startsWith("https://")) full else null
    } catch (e: Exception) {
        null
    }

    fun parseM3u(text: String, base: String): List<Channel> {
        val out = ArrayList<Channel>()
        var name = ""
        var group = ""
        var pending = false
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) {
                name = line.substringAfterLast(',', "").trim()
                group = Regex("group-title=\"([^\"]*)\"").find(line)?.groupValues?.get(1)?.trim().orEmpty()
                pending = true
            } else if (line.isNotEmpty() && !line.startsWith("#") && pending) {
                val url = absolute(line, base)
                if (url != null && name.isNotEmpty()) out.add(Channel(group.ifEmpty { "Live TV" }, name, url))
                pending = false
                if (out.size >= 3000) break
            }
        }
        return out
    }

    fun parseApi(text: String, base: String): List<Channel> {
        val array: JSONArray = try {
            val trimmed = text.trim()
            if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                val root = JSONObject(trimmed)
                root.optJSONArray("channels") ?: root.optJSONArray("data") ?: return emptyList()
            }
        } catch (e: Exception) {
            return emptyList()
        }
        val out = ArrayList<Channel>()
        for (i in 0 until minOf(array.length(), 3000)) {
            val item = array.optJSONObject(i) ?: continue
            val link = listOf("url", "stream", "link").map { item.optString(it) }.firstOrNull { it.isNotBlank() }
            val name = listOf("name", "title").map { item.optString(it) }.firstOrNull { it.isNotBlank() }
            if (link == null || name == null) continue
            val url = absolute(link, base) ?: continue
            val group = listOf("category", "group").map { item.optString(it) }.firstOrNull { it.isNotBlank() } ?: "Live TV"
            out.add(Channel(group.trim(), name.trim(), url))
        }
        return out
    }
}
