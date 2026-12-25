package com.isptv.launcher

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds BDIX live TV servers on the network the device is connected to.
 *
 * Two sources of addresses: a fixed list of known BDIX servers (assets/bdix_live.txt), and the local
 * network itself: the address blocks of this device, its router and its DNS servers (private addresses
 * only), on the usual web ports. A server is kept when its answer looks like a live TV list.
 * Paid streaming platforms (Bioscope, Toffee and the like) are left out. No logins are tried.
 */
object LiveScanner {
    class Candidate(val url: String, val name: String)
    class Server(val name: String, val url: String, val channels: Int)
    /** [key]: in "সব চ্যানেল", the channel's merge key (AllChannels.Merged.key); empty elsewhere. */
    class Channel(val group: String, val name: String, val url: String, val logo: String = "", val epgId: String = "", val key: String = "")

    private const val AGENT = "ISP-TV"
    private const val PARALLEL = 40
    // Checks the whole scan; an address that does not answer by then is given up.
    private const val SCAN_SECONDS = 40L

    private val liveHint = Regex("channel_logo|/api/channels|LiveTV|live tv|live-tv|iptv|video\\.m3u8|videojs|hls\\.js|\\.m3u[\"'\\s?]", RegexOption.IGNORE_CASE)
    // Paid or app-only streaming platforms: never shown.
    // The list itself is kept in config.json on GitHub, so that it can grow without a new APK.
    private val platform get() = Config.regex("paidWords", "bioscope|toffee|binge|chorki|hoichoi|aynaott|ayna\\.tv|tapmad|rtvplus|iscreen|deeptoplay|sonyliv|hotstar|jiocinema|zee5|tsports\\.com|gpcdn\\.net|jiotv|tataplay|tatasky|tata sky|akash ?go")
    // A link that carries someone's IPTV account (user name and password in the path) or a box's MAC address.
    private val accountLink get() = Config.regex("accountLink", "/(live|movie|series)/[^/]+/[^/]+/\\d+(\\.\\w+)?$|([0-9a-f]{2}[:-]){5}[0-9a-f]{2}")
    // Ports where ISP TV servers are found. Set on GitHub (config.json "scan.ports" / "scan.publicPorts",
    // comma separated), so new ones can be added without a new app. Only the local network and the
    // ISP's own blocks are knocked on, never the whole internet.
    private fun ports(path: String, fallback: String) =
        Config.text(path, fallback).split(',').mapNotNull { it.trim().toIntOrNull()?.takeIf { p -> p in 1..65535 } }.distinct()
    private val webPorts get() = ports("scan.ports", "80,8080,8000,8001,8081,8090,8096,8888,9000,9090")
    private val publicPorts get() = ports("scan.publicPorts", "80,8080,8000,8096")

    fun isPlatform(text: String) = platform.containsMatchIn(text)

    /** What the last local search looked at, shown on the Home screen. */
    @Volatile private var localSummary = ""
    @Volatile private var localOpen = emptyList<String>()
    // What each open local server is, by its address: its page title and whether it looks like live TV.
    private val localInfo = java.util.concurrent.ConcurrentHashMap<String, String>()
    // What each known-list server that answered with a page showed (for the dashboard; silent ones are counted).
    private val knownInfo = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val knownSilent = AtomicInteger(0)

    fun resetKnownReport() { knownInfo.clear(); knownSilent.set(0) }

    /** The known-list servers that answered: what each showed, and whether it is shown on Home. */
    fun knownReport(): String {
        if (knownInfo.isEmpty() && knownSilent.get() == 0) return ""
        val lines = knownInfo.entries.sortedBy { it.key }.joinToString("\n") { (url, info) ->
            "• " + url.removePrefix("http://").removePrefix("https://").removeSuffix("/") + " — " + info
        }
        return "চেনা তালিকার যে সার্ভারগুলো পেজ দেখিয়েছে:\n" + lines.ifEmpty { "কোনোটা না" } +
            "\nসাড়া দেয়নি বা পেজ নেই: ${knownSilent.get()}টি"
    }

    /** A short line for the Home screen. */
    fun localShort(): String = if (localSummary.isEmpty()) "" else "লোকাল ${localOpen.size}টি খোলা"

    /** What a server is for, in plain words, judged from its page. */
    private fun role(info: String): String {
        val text = info.lowercase()
        return when {
            info == "Local ISP TV" -> "লাইভ টিভি (Local ISP TV কার্ডে আছে)"
            "📺?" in info -> "লাইভ টিভির চিহ্ন আছে, কিন্তু চ্যানেল পড়া যায়নি"
            "📺" in info -> "লাইভ টিভি"
            "বাদ" in info -> "পেইড প্ল্যাটফর্ম (বাদ দেওয়া হয়েছে)"
            info == "সাড়া নেই" -> "সাড়া দেয়নি"
            info == "লগইন লাগে" || "লগইন" in info -> "লগইন লাগে (সম্ভবত অ্যাডমিন প্যানেল)"
            Regex("movie|film|cinema|flix|dm\\b|^dm|video|series|vod").containsMatchIn(text) -> "মুভি বা ভিডিও সাইট"
            Regex("index of|ftp|h5ai|file").containsMatchIn(text) -> "ফাইল (FTP) সার্ভার"
            Regex("routeros|mikrotik|router|openwrt|tp-link|tplink|tenda|huawei|zte|netgear|d-link|dlink|cisco|ubiquiti|unifi|opening").containsMatchIn(text) -> "রাউটার বা নেটওয়ার্ক যন্ত্র"
            Regex("xenserver|citrix|vmware|esxi|proxmox|hyper-v|cpanel|plesk").containsMatchIn(text) -> "ISP-র সার্ভার পরিচালনার পেজ"
            Regex("support|billing|bill|payment|customer|ticket|portal|limited|ltd").containsMatchIn(text) -> "ISP-র সাপোর্ট বা বিলের পেজ"
            text.startsWith("http ") -> "পেজ নেই ($info)"
            else -> "অন্য ওয়েব পেজ"
        }
    }

    /**
     * The local search, one server per line: address, what it is for, and its page title.
     * Useful servers come first and are all listed; routers (often other customers' ones in the ISP's
     * network), login pages and silent addresses are only counted, with a few examples.
     */
    fun localReport(): String {
        if (localSummary.isEmpty()) return ""
        if (localOpen.isEmpty()) return localSummary
        class Line(val role: String, val text: String)
        val all = localOpen.map { url ->
            val info = if (hostOf(url) in hiddenHosts) "Local ISP TV" else localInfo[url].orEmpty()
            val role = role(info)
            val title = info.substringBefore(" • ").takeIf { it.isNotBlank() }
            val shownTitle = if (title != null && title != "সাড়া নেই" && title != "লগইন লাগে" && !title.startsWith("HTTP") && title != "Local ISP TV") "  [$title]" else ""
            Line(role, "• " + url.removePrefix("http://").removeSuffix("/") + " — " + role + shownTitle)
        }
        val minor = listOf("রাউটার বা নেটওয়ার্ক যন্ত্র", "লগইন লাগে (সম্ভবত অ্যাডমিন প্যানেল)", "সাড়া দেয়নি")
        fun isMinor(line: Line) = line.role in minor || line.role.startsWith("পেজ নেই")
        val order = listOf("লাইভ টিভি", "লাইভ টিভির চিহ্ন আছে, কিন্তু চ্যানেল পড়া যায়নি", "মুভি বা ভিডিও সাইট",
            "ফাইল (FTP) সার্ভার", "ISP-র সাপোর্ট বা বিলের পেজ", "ISP-র সার্ভার পরিচালনার পেজ", "অন্য ওয়েব পেজ")
        val useful = all.filter { !isMinor(it) }.sortedBy { order.indexOf(it.role).let { n -> if (n < 0) order.size else n } }
        val parts = ArrayList<String>()
        parts.add(if (useful.isEmpty()) "কাজের কোনো সার্ভার পাওয়া যায়নি (লাইভ টিভি, মুভি বা FTP)।" else useful.joinToString("\n") { it.text })
        val counts = all.filter { isMinor(it) }.groupBy { if (it.role.startsWith("পেজ নেই")) "পেজ নেই" else it.role }
        if (counts.isNotEmpty()) {
            parts.add("বাকিগুলো কাজের নয়:\n" + counts.entries.joinToString("\n") { (role, lines) ->
                "• $role: ${lines.size}টি (যেমন ${lines.take(3).joinToString(", ") { it.text.removePrefix("• ").substringBefore(" — ") }})"
            })
        }
        return localSummary + "\n\n" + parts.joinToString("\n\n")
    }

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
            if (hostOf(url) in hiddenHosts || isPlatform(url) || isPlatform(name)) continue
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

    /** The addresses of this device on Wi-Fi or LAN, for example "192.168.0.23". */
    fun localAddresses(): List<String> {
        try {
            val out = ArrayList<String>()
            for (item in NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()) {
                val name = item.name.lowercase()
                if (!item.isUp || item.isLoopback) continue
                if (!(name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en"))) continue
                for (address in item.inetAddresses.toList()) {
                    if (address is Inet4Address && !address.isLoopbackAddress) out.add(address.hostAddress ?: continue)
                }
            }
            return out
        } catch (e: Exception) {
            return emptyList()
        }
    }

    private fun privateBlock(address: String): String? {
        val parts = address.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return null
        val (a, b) = parts[0] to parts[1]
        val isPrivate = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 100 && b in 64..127)
        return if (isPrivate) "${parts[0]}.${parts[1]}.${parts[2]}" else null
    }

    /**
     * Web servers on the local network: every address of the blocks that this device, its router and its
     * DNS servers are in, plus addresses that the router's DNS gives for usual TV server names.
     */
    /** wide: also the ISP's public address blocks (thousands of addresses); only for a scan the viewer asked for. */
    fun localCandidates(context: Context, known: List<Candidate>, wide: Boolean = false, cancelled: () -> Boolean): List<Candidate> {
        val blocks = LinkedHashSet<String>()
        val hosts = LinkedHashSet<String>()
        try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val links = manager.activeNetwork?.let { manager.getLinkProperties(it) }
            links?.dnsServers?.forEach { dns -> dns.hostAddress?.let { address -> privateBlock(address)?.let { blocks.add(it); hosts.add(address) } } }
            links?.routes?.forEach { route -> route.gateway?.hostAddress?.let { privateBlock(it)?.let(blocks::add) } }
        } catch (e: Exception) {
        }
        for (address in localAddresses()) privateBlock(address)?.let(blocks::add)
        // The ISP's own routers on the way out (like traceroute): its servers are often in their blocks.
        val hops = hops()
        for (address in hops) privateBlock(address)?.let(blocks::add)
        // Behind a home router the ISP's own servers are in other blocks: the blocks of servers that are
        // already known (the Local ISP TV server, private addresses in the list) are searched too.
        for (host in hiddenHosts) privateBlock(host)?.let(blocks::add)
        for (candidate in known) privateBlock(hostOf(candidate.url))?.let(blocks::add)
        // Names that ISPs often give their TV server, asked from the router's DNS.
        // With the provider's own domain too (tv.example.net …), which may give a public address.
        val provider = provider()
        val names = listOf("tv", "livetv", "iptv", "tvserver", "live", "bdixtv", "tv.local", "livetv.local", "iptv.local") +
            (provider?.domain?.takeIf { it.contains('.') }?.let { domain ->
                listOf("tv", "livetv", "iptv", "live", "ftp", "media", "stream", "play").map { "$it.$domain" }
            } ?: emptyList())
        val lookups = Executors.newFixedThreadPool(names.size)
        val asked = names.map { name -> lookups.submit<List<String>> {
            try { InetAddress.getAllByName(name).mapNotNull { it.hostAddress } } catch (e: Exception) { emptyList() }
        } }
        for (task in asked) {
            val found = try { task.get(3, TimeUnit.SECONDS) } catch (e: Exception) { emptyList() }
            for (address in found) {
                if (address.contains(':')) continue
                hosts.add(address)
                privateBlock(address)?.let(blocks::add)
            }
        }
        lookups.shutdownNow()
        val targets = LinkedHashSet<String>()
        targets.addAll(hosts)
        val maxBlocks = Config.number("scan.localBlocks", 12)
        for (block in blocks.take(maxBlocks)) for (last in 1..254) targets.add("$block.$last")
        // The provider's public address blocks (from its network number): many ISPs keep the TV server
        // there. Those addresses are mostly customers' routers, so only pages that look like live TV count.
        val publicBlocks = if (wide) provider?.let { ispBlocks(it) } ?: emptyList() else emptyList()
        val publicTargets = LinkedHashSet<String>()
        for (block in publicBlocks) for (last in 1..254) publicTargets.add("$block.$last")
        publicTargets.removeAll(targets)
        // A quick knock on each web port; only the ones that open are asked for a page later.
        val open = java.util.concurrent.ConcurrentLinkedQueue<String>()
        // Enough for a quick search, without taking the whole connection from what is playing. Both limits are
        // set on GitHub (config.json): "scan.threads" (16–64, default 64 as before) and "scan.maxKnocks", the
        // most address-and-port tries in one scan (default 50 000, above today's largest scan of about 47 000).
        val threads = Config.number("scan.threads", 64).coerceIn(8, 64)
        val maxKnocks = Config.number("scan.maxKnocks", 50_000)
        val knocks = java.util.concurrent.atomic.AtomicInteger()
        val knocksDone = java.util.concurrent.atomic.AtomicInteger()
        val pool = Executors.newFixedThreadPool(threads) { runnable -> Thread(runnable).apply { isDaemon = true } }
        val localPorts = webPorts
        for (host in targets) for (port in localPorts) {
            if (knocks.incrementAndGet() > maxKnocks) break
            pool.execute {
            if (cancelled()) return@execute
            knocksDone.incrementAndGet()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 350)
                    open.add(if (port == 80) "http://$host/" else "http://$host:$port/")
                }
            } catch (e: Exception) {
            }
            }
        }
        val ispPorts = publicPorts
        for (host in publicTargets) for (port in ispPorts) {
            if (knocks.incrementAndGet() > maxKnocks) break
            pool.execute {
            if (cancelled()) return@execute
            knocksDone.incrementAndGet()
            val address = if (port == 80) "http://$host/" else "http://$host:$port/"
            try {
                Socket().use { socket -> socket.connect(InetSocketAddress(host, port), 300) }
                val page = fetch(address, 1500, 2500, 200_000)?.text.orEmpty()
                if (isPlaylist(page) || liveHint.containsMatchIn(page) || page.contains(".m3u8") ||
                    Regex("<title>[^<]*(live ?tv|iptv|tv server|টিভি)", RegexOption.IGNORE_CASE).containsMatchIn(page)) open.add(address)
            } catch (e: Exception) {
            }
            }
        }
        pool.shutdown()
        var knockTimeUp = false
        try {
            if (!pool.awaitTermination(Config.number("scan.knockSeconds", 100).toLong(), TimeUnit.SECONDS)) { knockTimeUp = true; pool.shutdownNow() }
        } catch (e: InterruptedException) { knockTimeUp = true; pool.shutdownNow() }
        val planned = targets.size * localPorts.size + publicTargets.size * ispPorts.size
        localInfo.clear()
        localOpen = open.sortedWith(compareBy({ hostOf(it).split('.').map { p -> p.toIntOrNull() ?: 0 }.fold(0L) { a, n -> a * 256 + n } }, { it }))
        localSummary = (if (wide) "বড় স্ক্যান" else "সাধারণ স্ক্যান") + " • পোর্ট ${localPorts.joinToString(",")}" +
            " • লোকাল খোঁজ: ব্লক ${blocks.take(maxBlocks).joinToString(", ") { "$it.x" }.ifEmpty { "পাওয়া যায়নি" }}" +
            (if (hops.isNotEmpty()) " • বাইরে যাওয়ার পথ: ${hops.joinToString(" → ")}" else "") +
            (if (provider != null) " • ISP নেটওয়ার্ক AS${provider.asn}" + (if (provider.domain.isNotEmpty()) " (${provider.domain})" else "") else "") +
            (if (publicBlocks.isNotEmpty()) ", ISP-র ব্লক ${publicBlocks.joinToString(", ") { "$it.x" }}" else "") +
            " • ${targets.size + publicTargets.size} ঠিকানা দেখা হয়েছে • ${open.size}টি ওয়েব সার্ভার খোলা" +
            " • পোর্ট-চেষ্টা ${knocksDone.get()}/$planned (থ্রেড $threads" + (if (planned > maxKnocks) ", সীমা $maxKnocks" else "") + ")" +
            (if (knockTimeUp) " • সময় শেষ হওয়ায় কিছু বাকি থেকে গেছে" else "") +
            // Port by port: how many open web servers each port gave (shows which ports are worth scanning).
            open.groupingBy { a -> try { java.net.URL(a).port.let { if (it < 0) 80 else it } } catch (e: Exception) { 0 } }.eachCount()
                .entries.sortedByDescending { it.value }.joinToString(", ", prefix = "\nপোর্ট অনুযায়ী খোলা: ") { "${it.key}→${it.value}" }
                .takeIf { open.isNotEmpty() }.orEmpty()
        return open.filter { hostOf(it) !in hiddenHosts }.map { Candidate(it, "লোকাল সার্ভার ${hostOf(it)}") }
    }

    private class Provider(val ip: String, val asn: Int, val domain: String)

    private fun provider(): Provider? {
        val first = fetch("https://ipwho.is/?fields=success,ip,connection", 4000, 4000, 20_000)?.let { reply ->
            try {
                val json = JSONObject(reply.text)
                val connection = json.optJSONObject("connection")
                if (!json.optBoolean("success") || connection == null) null
                else Provider(json.optString("ip"), connection.optInt("asn"), connection.optString("domain").trim().lowercase())
            } catch (e: Exception) { null }
        }
        if (first != null && first.asn > 0) return first
        // ipwho.is did not answer: ip-api.com instead (free, no key; it gives no domain).
        val second = ipApi() ?: return first
        return Provider(second.ip, second.asn, "")
    }

    private class IpApi(val ip: String, val asn: Int, val name: String)

    /** Second source for the public address and provider, used only when ipwho.is fails. Free plan is http only. */
    private fun ipApi(): IpApi? {
        val reply = fetch("http://ip-api.com/json/?fields=status,query,isp,org,as", 4000, 4000, 20_000) ?: return null
        return try {
            val json = JSONObject(reply.text)
            if (json.optString("status") != "success") return null
            val asn = Regex("^AS(\\d+)").find(json.optString("as"))?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val name = json.optString("isp").takeIf { it.isNotBlank() } ?: json.optString("org")
            IpApi(json.optString("query"), asn, name.trim())
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The provider's public IPv4 blocks (/24), from the routes its network announces (RIPEstat).
     * The block of this connection's own address first; at most 8 blocks, so the search stays short.
     */
    private fun ispBlocks(provider: Provider): List<String> {
        if (provider.asn <= 0) return emptyList()
        val reply = fetch("https://stat.ripe.net/data/announced-prefixes/data.json?resource=AS${provider.asn}", 4000, 6000, 2_000_000)
            ?: return emptyList()
        val out = LinkedHashSet<String>()
        val own = provider.ip.split('.')
        if (own.size == 4) out.add("${own[0]}.${own[1]}.${own[2]}")
        try {
            val prefixes = JSONObject(reply.text).optJSONObject("data")?.optJSONArray("prefixes") ?: return out.toList()
            for (i in 0 until prefixes.length()) {
                val prefix = prefixes.optJSONObject(i)?.optString("prefix").orEmpty()
                val (base, size) = prefix.split('/').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
                val parts = base.split('.').mapNotNull { it.toIntOrNull() }
                if (parts.size != 4 || size !in 20..24) continue
                val start = (parts[0] shl 16) or (parts[1] shl 8) or parts[2]
                for (n in 0 until (1 shl (24 - size))) {
                    val v = start + n
                    out.add("${v shr 16 and 255}.${v shr 8 and 255}.${v and 255}")
                }
            }
        } catch (e: Exception) {
        }
        return out.take(Config.number("scan.ispBlocks", 16))
    }

    /** The routers on the way out, found like traceroute: ping with a growing hop limit. No root needed. */
    private fun hops(): List<String> {
        val pool = Executors.newFixedThreadPool(5)
        val tasks = (1..5).map { ttl ->
            pool.submit<String?> {
                try {
                    val process = ProcessBuilder("ping", "-c", "1", "-W", "1", "-t", ttl.toString(), "1.1.1.1")
                        .redirectErrorStream(true).start()
                    val text = process.inputStream.bufferedReader().use { it.readText() }
                    process.waitFor()
                    Regex("[Ff]rom (\\d+\\.\\d+\\.\\d+\\.\\d+)").find(text)?.groupValues?.get(1)
                } catch (e: Exception) {
                    null
                }
            }
        }
        val out = tasks.mapNotNull { try { it.get(4, TimeUnit.SECONDS) } catch (e: Exception) { null } }.distinct().filter { it != "1.1.1.1" }
        pool.shutdownNow()
        return out
    }

    /** The public address and the name of the internet provider, from ipwho.is. Null without internet. */
    fun publicInfo(): Pair<String, String>? {
        val first = fetch("https://ipwho.is/?fields=success,ip,connection", 4000, 4000, 20_000)?.let { reply ->
            try {
                val json = JSONObject(reply.text)
                if (!json.optBoolean("success")) null else {
                    val connection = json.optJSONObject("connection")
                    val name = connection?.optString("isp")?.takeIf { it.isNotBlank() }
                        ?: connection?.optString("org").orEmpty()
                    Pair(json.optString("ip"), name)
                }
            } catch (e: Exception) { null }
        }
        if (first != null && first.second.isNotBlank()) return first
        val second = ipApi() ?: return first
        return Pair(second.ip, second.name)
    }

    private fun fetch(address: String, connectMs: Int, readMs: Int, maxBytes: Int, agent: String = AGENT): Reply? {
        return try {
            fetchOnce(address, connectMs, readMs, maxBytes, agent, null)
        } catch (e: java.net.UnknownHostException) {
            // The provider's DNS does not know the name (or blocks it): ask Cloudflare or Google instead.
            val host = try { URL(address).host } catch (x: Exception) { return null }
            val ip = Doh.resolve(host) ?: return null
            try { fetchOnce(address, connectMs, readMs, maxBytes, agent, ip) } catch (x: Exception) { null }
        } catch (e: Exception) {
            null
        }
    }

    // ip: connect to this address but still ask for the named site (Host header, and its name for HTTPS).
    private fun fetchOnce(address: String, connectMs: Int, readMs: Int, maxBytes: Int, agent: String, ip: String?): Reply {
        val url = URL(address)
        val target = if (ip == null) url else URL(url.protocol, ip, url.port, url.file)
        val connection = target.openConnection() as HttpURLConnection
        try {
            if (ip != null) {
                connection.setRequestProperty("Host", if (url.port > 0) "${url.host}:${url.port}" else url.host)
                if (connection is javax.net.ssl.HttpsURLConnection) Doh.useName(connection, url.host)
            }
            connection.connectTimeout = connectMs
            connection.readTimeout = readMs
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", agent)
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
            return Reply(status, text)
        } finally {
            connection.disconnect()
        }
    }

    /** Downloads a text file, for the candidate list kept on GitHub. */
    fun download(address: String): String? = fetch(address, 6000, 6000, 400_000)?.takeIf { it.status == 200 }?.text

    /**
     * How a scan ended. Only a scan with [completedFully] may count as this network's full scan;
     * a scan stopped by the time limit or by leaving Home is partial, and [left] holds the candidates
     * it never asked (they go first in the next scan).
     */
    class ScanResult(
        val total: Int,
        val completed: Int,
        val discovered: Int,
        val timedOut: Boolean,
        val cancelled: Boolean,
        val left: List<Candidate>,
        /** Of [left]: never started (no time left) vs started but stopped half way. */
        val notStarted: Int = left.size,
        val seconds: Long = 0
    ) {
        val completedFully get() = !timedOut && !cancelled && completed == total
        override fun toString() = "total=$total completed=$completed discovered=$discovered timedOut=$timedOut cancelled=$cancelled"
    }

    /**
     * Asks every candidate once. [found] is called from a worker thread for each live TV server.
     * [cancelled] is checked often, so that the work stops soon after the screen is left.
     */
    fun scan(
        candidates: List<Candidate>,
        cancelled: () -> Boolean,
        progress: (done: Int, total: Int) -> Unit,
        found: (Server) -> Unit
    ): ScanResult {
        val pool = Executors.newFixedThreadPool(PARALLEL) { runnable ->
            Thread(runnable).apply { isDaemon = true }
        }
        val done = AtomicInteger(0)
        val discovered = AtomicInteger(0)
        // A candidate counts as asked only when its probe ran to the end without being stopped.
        val asked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val started = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val begin = System.currentTimeMillis()
        for (candidate in candidates) {
            pool.execute {
                try {
                    started.add(candidate.url)
                    if (probeOne(candidate, cancelled) { discovered.incrementAndGet(); found(it) }) asked.add(candidate.url)
                } finally {
                    progress(done.incrementAndGet(), candidates.size)
                }
            }
        }
        pool.shutdown()
        var timedOut = false
        try {
            if (!pool.awaitTermination(Config.number("scan.seconds", 60).toLong(), TimeUnit.SECONDS)) { timedOut = true; pool.shutdownNow() }
        } catch (e: InterruptedException) {
            timedOut = true
            pool.shutdownNow()
        }
        val left = candidates.filter { it.url !in asked }
        return ScanResult(candidates.size, asked.size, discovered.get(), timedOut, cancelled(), left,
            left.count { it.url !in started }, (System.currentTimeMillis() - begin) / 1000)
    }

    /** Returns true when the candidate was really asked (not skipped or stopped half way). */
    private fun probeOne(candidate: Candidate, cancelled: () -> Boolean, found: (Server) -> Unit): Boolean {
        if (cancelled()) return false
        val server = probe(candidate)
        if (Thread.currentThread().isInterrupted || cancelled()) return false
        if (server != null) found(server)
        return true
    }

    private fun probe(candidate: Candidate): Server? {
        val local = candidate.url in localOpen
        fun note(text: String) { if (local) localInfo[candidate.url] = text else knownInfo[candidate.url] = text }
        val reply = fetch(candidate.url, 2500, 3000, 100_000)
        if (reply == null) { if (local) note("সাড়া নেই") else knownSilent.incrementAndGet(); return null }
        if (reply.status != 200 && !local) { knownSilent.incrementAndGet(); return null }
        if (reply.status != 200) {
            note(if (reply.status == 401 || reply.status == 403) "লগইন লাগে" else "HTTP ${reply.status}")
            return null
        }
        val text = reply.text
        val title = Regex("<title[^>]*>([^<]{1,60})", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
            ?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
        val kind = title ?: when {
            text.trimStart().startsWith("#EXTM3U") -> "M3U তালিকা"
            text.contains("Index of", ignoreCase = true) -> "ফাইলের তালিকা"
            text.contains("type=\"password\"", ignoreCase = true) -> "লগইন পেজ"
            text.isBlank() -> "ফাঁকা পেজ"
            else -> "শিরোনাম নেই"
        }
        if (!(isPlaylist(text) || liveHint.containsMatchIn(text) || text.contains(".m3u8"))) {
            note(if (local) kind else "[$kind] লাইভ টিভির চিহ্ন নেই")
            return null
        }
        // A server whose own address is a paid platform is left out. Until 2.51 a server was also left out when its
        // page merely named one (Khulnaplex's page has "jiotv" in it), which dropped whole ISP servers; now only
        // the paid platforms' channels are left out, by channelsOf() below.
        if (isPlatform(candidate.url)) { note("$kind • বাদ"); return null }
        // The page already read here is used when reading it again gives nothing. KhulnaPlex at the owner's
        // home: this page holds 130+ links (a unit test reads them), yet the second read returned none. Why is
        // not known; a guess is that the site's protection refuses a quick second request. The note says so.
        var second = channelsOf(candidate.url)
        var fromFirst = false
        if (second.isEmpty()) {
            val base = candidate.url.replaceFirst(Regex("[^/]*$"), "")
            second = parseLinks(text, base).filter { !isPlatform(it.url) && !isPlatform(it.name) && !accountLink.containsMatchIn(it.url) }
            fromFirst = second.isNotEmpty()
        }
        val list = second
        val count = list.size  // 0 = a page without a readable live TV list
        // A list whose streams cannot be reached from this network is not shown: KhulnaPlex's page lists
        // 10.10.20.14, a server inside one ISP; elsewhere every channel would fail. Up to 3 streams are tried.
        if (count > 0 && hostOf(candidate.url) !in hiddenHosts) {
            val sample = list.map { it.url }.distinct().take(3)
            if (sample.none { alive(it) }) {
                val where = list.map { hostOf(it.url) }.distinct().take(2).joinToString(", ")
                note(if (local) "$kind • 📺 $count চ্যানেল, স্ট্রিমে যাওয়া যায় না"
                    else "[$kind] $count চ্যানেল পড়া গেছে${if (fromFirst) " (প্রথম পড়া পেজ থেকে)" else ""}, কিন্তু স্ট্রিম সার্ভারে ($where) এই নেটওয়ার্ক থেকে যাওয়া যায় না • লুকানো")
                return null
            }
        }
        note(if (local) (if (count > 0) "$kind • 📺 $count চ্যানেল" else "$kind • 📺?")
            else if (count > 0) "[$kind] $count চ্যানেল পড়া গেছে${if (fromFirst) " (প্রথম পড়া পেজ থেকে)" else ""} • Home-এ কার্ড" else "[$kind] লাইভ টিভির চিহ্ন আছে, চ্যানেল পড়া যায়নি • Home-এ \"ওয়েবপেজের সার্ভার\" কার্ডে")
        val name = candidate.name.ifBlank { hostOf(candidate.url) }
        return Server(name, candidate.url, count)
    }

    /** Reads a server's channels; streams of paid platforms (Toffee, Bioscope …) are left out. */
    fun channelsOf(address: String): List<Channel> =
        rawChannelsOf(address).filter {
            !isPlatform(it.url) && !isPlatform(it.name) && !isPlatform(it.group) && !accountLink.containsMatchIn(it.url)
        }

    private fun rawChannelsOf(address: String): List<Channel> {
        val base = address.replaceFirst(Regex("[^/]*$"), "")
        fetch(base + "api/channels", 3000, 5000, 3_000_000)?.takeIf { it.status == 200 }?.let { reply ->
            val list = parseApi(reply.text, base)
            if (list.isNotEmpty()) return list
        }
        val page = fetch(address, 3000, 6000, 3_000_000)?.takeIf { it.status == 200 } ?: return emptyList()
        if (isPlaylist(page.text)) return parseM3u(page.text, base)
        // A page that carries its channel list inside its own text or script files.
        val inPage = parseLinks(page.text, base)
        if (inPage.isNotEmpty()) return inPage
        val host = hostOf(address)
        val scripts = Regex("<script[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .findAll(page.text).mapNotNull { absolute(it.groupValues[1], base) }
            .filter { hostOf(it) == host }.distinct().take(5).toList()
        // The script with the longest channel list is used (one script may only mention a few streams).
        var best = emptyList<Channel>()
        for (script in scripts) {
            val reply = fetch(script, 3000, 5000, 1_500_000)?.takeIf { it.status == 200 } ?: continue
            val found = parseLinks(reply.text, base)
            if (found.size > best.size) best = found
        }
        return best
    }

    private val streamPattern = Regex(
        """(?:https?:)?//[^\s"'<>()\\]+?\.m3u8[^\s"'<>()\\]*|[A-Za-z0-9_./-]+\.m3u8[^\s"'<>()\\]*""")
    private val namePattern = Regex("""(?:name|title|channel)["']?\s*[:=]\s*["']([^"'<>]{2,60})["']""", RegexOption.IGNORE_CASE)

    /** Finds .m3u8 stream addresses written in a page, with a channel name from the text around each. */
    private val placeholderHost = Regex("^https?://(www\\.)?(example\\.(com|org|net)|localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0)([:/]|$)", RegexOption.IGNORE_CASE)

    fun parseLinks(text: String, base: String): List<Channel> {
        val clean = text.replace("\\/", "/")
        val out = ArrayList<Channel>()
        val seen = HashSet<String>()
        for (match in streamPattern.findAll(clean)) {
            val url = absolute(match.value, base) ?: continue
            // Sample addresses in a page's comments (KhulnaPlex has 'http://example.com/my-stream.m3u8') are not channels.
            if (placeholderHost.containsMatchIn(url)) continue
            if (!seen.add(url)) continue
            val before = clean.substring(maxOf(0, match.range.first - 200), match.range.first)
            val after = clean.substring(match.range.last + 1, minOf(clean.length, match.range.last + 201))
            val name = namePattern.findAll(before).lastOrNull()?.groupValues?.get(1)
                ?: namePattern.find(after)?.groupValues?.get(1)
                ?: "Channel ${out.size + 1}"
            out.add(Channel("Live TV", name.trim(), url))
            if (out.size >= 3000) break
        }
        return out
    }

    // Only http and https addresses are accepted, so that a list cannot make the player open anything else.
    /** True when the stream address answers like a live stream (one plain request, no special headers). */
    fun alive(url: String): Boolean {
        val reply = fetch(url, 3000, 4000, 4000) ?: return false
        if (reply.status != 200) return false
        if (isDash(url)) return reply.text.contains("<MPD")
        return !url.contains(".m3u8", ignoreCase = true) || reply.text.trimStart().startsWith("#EXTM3U")
    }

    /** A DASH stream (.mpd), played like an .m3u8 one. */
    fun isDash(url: String) = Regex("\\.mpd($|[?#])", RegexOption.IGNORE_CASE).containsMatchIn(url)

    /**
     * Speed check of a live stream: one video piece of it is downloaded and timed.
     * It is smooth when the piece arrives in at most 60% of its own playing time.
     * Returns false when the stream is not a plain .m3u8 list (nothing to measure) or is too slow.
     */
    fun smooth(url: String): Boolean = segmentRatio(url).let { it != null && it <= 0.6 }

    /**
     * Real video speed of a stream: one piece of video is downloaded and its download time is divided by
     * its playing time (0.2 = arrives 5 times faster than it plays; above 1 = the picture will stop).
     * HLS: one real piece of the lightest picture version is timed (one piece; the player may later pick
     * another version, so this is a good guide, not a guarantee).
     * DASH: no piece is downloaded; only the description's answer time against 2.5 seconds (an estimate).
     * Null when nothing could be measured; [why] then says why.
     */
    fun segmentRatio(url: String, why: (String) -> Unit = {}): Double? {
        try {
            // DASH: the stream description has to arrive within 1.5 seconds; its pieces are not timed.
            if (isDash(url)) {
                val start = System.nanoTime()
                val reply = fetch(url, 3000, 4000, 2_000_000) ?: return null.also { why("DASH: no answer") }
                if (reply.status != 200 || !reply.text.contains("<MPD") || reply.text.contains("ContentProtection")) return null.also { why("DASH: bad or locked description") }
                return (System.nanoTime() - start) / 1e9 / 2.5
            }
            if (!url.contains(".m3u8", ignoreCase = true)) return null.also { why("not HLS or DASH: nothing to measure") }
            var listUrl = url
            var text = fetch(listUrl, 3000, 5000, 300_000)?.takeIf { it.status == 200 }?.text ?: return null.also { why("list did not load") }
            if (text.contains("#EXT-X-STREAM-INF")) {
                // The lightest picture version is measured: the player moves to a lighter one when the line is slow.
                var best: String? = null
                var bestRate = Long.MAX_VALUE
                val lines = text.lines()
                for ((i, raw) in lines.withIndex()) {
                    if (!raw.startsWith("#EXT-X-STREAM-INF")) continue
                    val rate = Regex("BANDWIDTH=(\\d+)").find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: Long.MAX_VALUE - 1
                    val next = lines.drop(i + 1).map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: continue
                    if (rate < bestRate) { bestRate = rate; best = next }
                }
                listUrl = absolute(best ?: return null.also { why("master list has no variant") }, listUrl) ?: return null.also { why("bad variant address") }
                text = fetch(listUrl, 3000, 5000, 300_000)?.takeIf { it.status == 200 }?.text ?: return null.also { why("variant list did not load") }
            }
            // The last complete piece is used: [duration, address].
            var duration = 0.0
            var piece: Pair<Double, String>? = null
            for (raw in text.lines()) {
                val line = raw.trim()
                if (line.startsWith("#EXTINF:")) {
                    duration = line.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: 0.0
                } else if (line.isNotEmpty() && !line.startsWith("#") && duration > 0) {
                    piece = duration to line
                    duration = 0.0
                }
            }
            val (seconds, ref) = piece ?: return null.also { why("no video piece in list") }
            val address = absolute(ref, listUrl) ?: return null.also { why("bad piece address") }
            val start = System.nanoTime()
            val connection = URL(address).openConnection() as HttpURLConnection
            var bytes = 0L
            try {
                connection.connectTimeout = 3000
                connection.readTimeout = 6000
                connection.setRequestProperty("User-Agent", AGENT)
                if (connection.responseCode != 200) return null.also { why("piece answered ${connection.responseCode}") }
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16384)
                    while (bytes < 8_000_000) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                    }
                }
            } finally {
                connection.disconnect()
            }
            val took = (System.nanoTime() - start) / 1e9
            if (bytes <= 1000 || seconds <= 0) return null.also { why("piece empty") }
            return took / seconds
        } catch (e: Exception) {
            why(e.javaClass.simpleName)
            return null
        }
    }

    /** Channel pages listed on a Jatrapala-style list page: (page address, channel name). */
    fun jatraChannels(listUrl: String, agent: String): List<Channel> {
        val page = fetch(listUrl, 4000, 8000, 3_000_000, agent)?.takeIf { it.status == 200 } ?: return emptyList()
        return parseJatraList(page.text, listUrl)
    }

    /**
     * Channel pages on a Jatrapala list page. Every link to a page directly inside /live-tv/ counts, whatever
     * is inside it: on 19 Dec 2026 the names stopped being plain link text (the old pattern then found nothing
     * and every channel fell back to the website's player). The name comes from the link's text, else its
     * title, else its picture's alt text, else the page's own address ("zee-bangla" → "Zee Bangla").
     */
    fun parseJatraList(html: String, listUrl: String): List<Channel> {
        val pagePath = Config.regex("jatra.pagePath", "^/live-tv/[^/]+\\.html$")
        val host = hostOf(listUrl)
        val anchor = Regex("""<a\b([^>]*?)href=["']([^"']+)["']([^>]*)>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val names = LinkedHashMap<String, String>()
        fun attr(text: String, name: String) =
            Regex("""\b$name=["']([^"']*)["']""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.trim().orEmpty()
        for (m in anchor.findAll(html)) {
            val url = absolute(m.groupValues[2].trim(), listUrl) ?: continue
            val path = try { URL(url).path } catch (e: Exception) { continue }
            if (hostOf(url) != host || !pagePath.containsMatchIn(path)) continue
            val inner = m.groupValues[4]
            val text = inner.replace(Regex("<[^>]+>"), " ").replace("&amp;", "&").replace(Regex("\\s+"), " ").trim()
            val name = text.ifEmpty { attr(m.groupValues[1] + m.groupValues[3], "title") }.ifEmpty { attr(inner, "alt") }
            if (names[url].isNullOrEmpty()) names[url] = name
        }
        // Adapter: the list may give its channel pages inside script or data instead of plain links
        // ("url":"/live-tv/x.html"); any such page address in the text is taken then, named from its slug.
        if (names.isEmpty()) {
            for (m in Regex("""["'(]((?:https?://[^"'\s)]+)?/[^"'\s)]*?\.html)["')]""").findAll(html.replace("\\/", "/"))) {
                val url = absolute(m.groupValues[1], listUrl) ?: continue
                val path = try { URL(url).path } catch (e: Exception) { continue }
                if (hostOf(url) == host && pagePath.containsMatchIn(path)) names.putIfAbsent(url, "")
            }
        }
        // Category pages ("Bangla", "Sports" …) sit in the same folder; they are recognised later by having
        // no stream, so only names that look like menu words are dropped here.
        val menu = Config.regex("jatra.menuWords", "^(bangla|entertainment|general|indian bangla|indian|movies|sports|news|kids|all)$")
        return names.mapNotNull { (url, raw) ->
            val slug = url.substringAfterLast('/').substringBefore(".html").replace('-', ' ').replace('_', ' ').trim()
            val name = raw.ifEmpty { slug.split(' ').filter { it.isNotEmpty() }.joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) } }
            if (name.isEmpty() || menu.matches(name.lowercase())) null else Channel("Live TV", name, url)
        }
    }

    /** The stream address that a channel page gives to its player (the page issues it to every visitor). */
    fun jatraSource(pageUrl: String, agent: String, hint: String = ""): StreamParser.StreamCandidate? {
        val page = fetch(pageUrl, 4000, 8000, 3_000_000, agent)?.takeIf { it.status == 200 } ?: return null
        return jatraCandidate(page.text, pageUrl, hint)
    }

    /** The best stream of a channel page (see StreamParser for the adapters and the ranking). */
    fun jatraSourceIn(text: String, pageUrl: String, hint: String = ""): String? = jatraCandidate(text, pageUrl, hint)?.url

    fun jatraCandidate(text: String, pageUrl: String, hint: String = ""): StreamParser.StreamCandidate? =
        StreamParser.best(text, pageUrl, hint, Config.regex("jatra.sourcePattern", """"source"\s*:\s*"([^"]+)""""))

    private fun absolute(value: String, base: String): String? = try {
        val full = URL(URL(base), value.trim()).toString()
        if (full.startsWith("http://") || full.startsWith("https://")) full else null
    } catch (e: Exception) {
        null
    }

    // A playlist may start with comment lines before #EXTM3U, so the first lines are looked at.
    private fun isPlaylist(text: String) =
        text.lineSequence().take(60).any { it.trim().startsWith("#EXTM3U") } || text.contains("#EXTINF")

    fun parseM3u(text: String, base: String): List<Channel> {
        val out = ArrayList<Channel>()
        var name = ""
        var group = ""
        var logo = ""
        var epgId = ""
        var locked = false
        var pending = false
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) {
                // Some lists repeat a number after the name, e.g. "T Sports (4) (4) (4)": kept once.
                name = line.substringAfterLast(',', "").trim().replace(Regex("(\\s*\\(\\d+\\))\\1+"), "$1")
                logo = Regex("tvg-logo=\"([^\"]*)\"").find(line)?.groupValues?.get(1)?.trim().orEmpty()
                group = Regex("group-title=\"([^\"]*)\"").find(line)?.groupValues?.get(1)?.trim().orEmpty()
                epgId = Regex("tvg-id=\"([^\"]*)\"").find(line)?.groupValues?.get(1)?.trim().orEmpty()
                locked = false
                pending = true
            } else if (pending && line.startsWith("#") && Regex("license_key|license_type|drm", RegexOption.IGNORE_CASE).containsMatchIn(line)) {
                // A locked (DRM) stream needs a key from a paid service: such channels are left out.
                locked = true
            } else if (line.isNotEmpty() && !line.startsWith("#") && pending) {
                val url = absolute(line, base)
                // An address with a user-name part ("host@other-host") is a disguised link: skipped.
                val disguised = url != null && try { URL(url).userInfo != null } catch (e: Exception) { true }
                if (url != null && !disguised && !locked && name.isNotEmpty()) out.add(Channel(group.ifEmpty { "Live TV" }, name, url, logo, epgId))
                pending = false
                if (out.size >= 20000) break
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
            out.add(Channel(group.trim(), name.trim(), url, item.optString("logo")))
        }
        return out
    }
}
