package com.isptv.launcher

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds the devices on this home network (the /24 block of this device's own Wi-Fi or cable address only, never
 * the ISP's range), the way apps like Fing do without special rights:
 *  - every address is knocked on a few common ports; an open port or a quick "refused" both mean a device is there
 *  - names come from the router's DNS, NetBIOS (Windows PCs), SSDP/UPnP (TVs, boxes, routers: maker and model)
 *    and mDNS / Bonjour (Chromecast, Android TV, printers, phones)
 *  - the kind of device is guessed from its open ports and names
 * Android 10 and later do not let apps read other devices' MAC addresses, so the maker comes only from what a
 * device says about itself (SSDP/mDNS), not from its MAC as on a computer.
 */
object NetworkScan {

    class Device(val ip: String) {
        @Volatile var ms = -1L
        val ports: MutableSet<Int> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
        val names: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
        @Volatile var maker = ""
        @Volatile var model = ""
        val services: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
        @Volatile var self = false
        @Volatile var router = false

        fun name(): String = names.firstOrNull { it.isNotBlank() } ?: listOf(maker, model).filter { it.isNotBlank() }.joinToString(" ")

        /** A guess, from ports and what the device said about itself. */
        fun kind(): String {
            val all = (names + services + listOf(maker, model)).joinToString(" ").lowercase()
            return when {
                self -> "এই ডিভাইস"
                router || (53 in ports && (80 in ports || 443 in ports)) -> "রাউটার"
                8000 in ports && 554 in ports || "hikvision" in all || "dvr" in all || "nvr" in all -> "ক্যামেরা / DVR"
                554 in ports || "camera" in all || "ipcam" in all -> "ক্যামেরা"
                "googlecast" in all || "chromecast" in all || 8008 in ports || 8009 in ports -> "টিভি / Chromecast"
                "androidtv" in all || "android tv" in all || "smarttv" in all || "tv" == all.trim() -> "টিভি"
                "printer" in all || "ipp" in all || 9100 in ports || 631 in ports -> "প্রিন্টার"
                62078 in ports || "iphone" in all || "ipad" in all -> "iPhone / iPad"
                5555 in ports || "android" in all -> "Android ডিভাইস"
                445 in ports || 139 in ports || 3389 in ports -> "কম্পিউটার"
                "mediarenderer" in all || "dlna" in all -> "মিডিয়া ডিভাইস"
                ports.any { it in WEB } -> "ওয়েব পেজ আছে এমন ডিভাইস"
                else -> "অজানা ডিভাইস"
            }
        }

        fun web(): String? = when {
            80 in ports -> "http://$ip/"
            8080 in ports -> "http://$ip:8080/"
            8000 in ports -> "http://$ip:8000/"
            443 in ports -> "https://$ip/"
            else -> null
        }
    }

    val PORTS = listOf(80, 443, 8080, 8000, 554, 53, 22, 23, 139, 445, 3389, 5555, 8008, 8009, 9100, 631, 62078, 7000, 1900, 8096)
    private val WEB = setOf(80, 443, 8080, 8000, 8096)
    private val NAMES = mapOf(80 to "ওয়েব", 443 to "HTTPS", 8080 to "ওয়েব 8080", 8000 to "8000 (DVR/ওয়েব)", 554 to "RTSP ভিডিও",
        53 to "DNS", 22 to "SSH", 23 to "Telnet", 139 to "NetBIOS", 445 to "ফাইল শেয়ার", 3389 to "রিমোট ডেস্কটপ",
        5555 to "ADB", 8008 to "Cast", 8009 to "Cast", 9100 to "প্রিন্টার", 631 to "প্রিন্টার", 62078 to "Apple", 7000 to "AirPlay",
        1900 to "UPnP", 8096 to "Jellyfin/Emby")

    fun portName(p: Int) = NAMES[p]?.let { "$p $it" } ?: "$p"

    /** This device's address on the home network, or null when it is not on Wi-Fi or cable. */
    fun ownAddress(): String? = LiveScanner.localAddresses().firstOrNull { a ->
        a.startsWith("192.168.") || a.startsWith("10.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(a)
    }

    fun gateway(context: Context): String? = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val lp = cm.getLinkProperties(cm.activeNetwork)
        lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }?.gateway?.hostAddress
    } catch (e: Exception) { null }

    /**
     * Scans the /24 block of [own]. [update] gets each device as it is found or learns more (on a background
     * thread); [progress] gets done/total. Returns all devices when finished or when [cancelled] says stop.
     */
    fun scan(context: Context, own: String, cancelled: () -> Boolean, progress: (Int, Int) -> Unit, update: (Device) -> Unit): List<Device> {
        val base = own.substringBeforeLast('.')
        val gw = gateway(context)
        val found = ConcurrentHashMap<String, Device>()
        fun device(ip: String) = found.getOrPut(ip) { Device(ip).also { it.self = ip == own; it.router = ip == gw } }
        device(own).also { update(it) }

        // mDNS and SSDP run beside the knocking (they listen for a few seconds).
        val side = Executors.newFixedThreadPool(2)
        side.execute { try { ssdp(cancelled) { ip, maker, model, name -> device(ip).apply { if (maker.isNotBlank()) this.maker = maker; if (model.isNotBlank()) this.model = model; if (name.isNotBlank()) names.add(name); services.add("upnp") }.also(update) } } catch (e: Exception) { } }
        side.execute { try { mdns(context, cancelled) { ip, name, type -> device(ip).apply { if (name.isNotBlank()) names.add(name); services.add(type) }.also(update) } } catch (e: Exception) { } }

        val pool = Executors.newFixedThreadPool(48) { r -> Thread(r).apply { isDaemon = true } }
        val done = AtomicInteger()
        val total = 254
        for (n in 1..254) {
            val ip = "$base.$n"
            pool.execute {
                if (cancelled()) return@execute
                var alive = false
                var best = Long.MAX_VALUE
                for (port in PORTS) {
                    if (cancelled()) break
                    val t0 = System.nanoTime()
                    try {
                        Socket().use { s -> s.connect(InetSocketAddress(ip, port), if (alive) 250 else 400) }
                        alive = true
                        device(ip).ports.add(port)
                        best = minOf(best, (System.nanoTime() - t0) / 1_000_000)
                    } catch (e: java.net.ConnectException) {
                        // "Refused" comes back only from a device that is there.
                        if ((System.nanoTime() - t0) / 1_000_000 < 380) { alive = true; best = minOf(best, (System.nanoTime() - t0) / 1_000_000) }
                    } catch (e: Exception) {
                    }
                    // A silent address after the first three ports is very likely empty: stop there.
                    if (!alive && port == PORTS[2]) break
                }
                if (alive || ip == own) {
                    val d = device(ip)
                    if (best != Long.MAX_VALUE) d.ms = best
                    try {
                        val host = InetAddress.getByName(ip).canonicalHostName
                        if (host != ip && host.isNotBlank()) d.names.add(host.removeSuffix(".lan").removeSuffix(".local").removeSuffix(".home"))
                    } catch (e: Exception) { }
                    if (139 in d.ports || 445 in d.ports) netbios(ip)?.let { d.names.add(it) }
                    update(d)
                }
                progress(done.incrementAndGet(), total)
            }
        }
        pool.shutdown()
        try { pool.awaitTermination(120, TimeUnit.SECONDS) } catch (e: InterruptedException) { }
        pool.shutdownNow()
        side.shutdown()
        try { side.awaitTermination(4, TimeUnit.SECONDS) } catch (e: InterruptedException) { }
        side.shutdownNow()
        // Devices heard only on SSDP/mDNS (all their ports closed) are kept too.
        return found.values.sortedBy { d -> d.ip.substringAfterLast('.').toIntOrNull() ?: 0 }
    }

    /** UPnP/SSDP: who answers "M-SEARCH", then their description (friendly name, maker, model). */
    private fun ssdp(cancelled: () -> Boolean, add: (String, String, String, String) -> Unit) {
        DatagramSocket().use { sock ->
            sock.soTimeout = 700
            val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: ssdp:all\r\n\r\n".toByteArray()
            val target = InetSocketAddress("239.255.255.250", 1900)
            repeat(2) { sock.send(DatagramPacket(msg, msg.size, target)) }
            val seen = HashSet<String>()
            val end = System.currentTimeMillis() + 4000
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < end && !cancelled()) {
                val p = DatagramPacket(buf, buf.size)
                try { sock.receive(p) } catch (e: SocketTimeoutException) { continue }
                val ip = p.address.hostAddress ?: continue
                val text = String(p.data, 0, p.length)
                val location = Regex("(?im)^location:\\s*(\\S+)").find(text)?.groupValues?.get(1) ?: continue
                if (!seen.add(location)) continue
                val xml = try { LiveScanner.download(location) } catch (e: Exception) { null } ?: ""
                fun tag(t: String) = Regex("<$t>([^<]{1,80})</$t>").find(xml)?.groupValues?.get(1)?.trim().orEmpty()
                add(ip, tag("manufacturer"), tag("modelName"), tag("friendlyName"))
            }
        }
    }

    /** mDNS/Bonjour: a few common service kinds, each resolved to its device's address. */
    private fun mdns(context: Context, cancelled: () -> Boolean, add: (String, String, String) -> Unit) {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val types = listOf("_googlecast._tcp.", "_androidtvremote2._tcp.", "_airplay._tcp.", "_ipp._tcp.", "_printer._tcp.",
            "_http._tcp.", "_rtsp._tcp.", "_smb._tcp.", "_raop._tcp.", "_spotify-connect._tcp.")
        val queue = java.util.concurrent.LinkedBlockingQueue<NsdServiceInfo>()
        val listeners = types.map { type ->
            object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) { queue.add(info) }
                override fun onStartDiscoveryFailed(t: String?, e: Int) {}
                override fun onStopDiscoveryFailed(t: String?, e: Int) {}
                override fun onDiscoveryStarted(t: String?) {}
                override fun onDiscoveryStopped(t: String?) {}
                override fun onServiceLost(info: NsdServiceInfo?) {}
            }.also { try { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, it) } catch (e: Exception) { } }
        }
        val end = System.currentTimeMillis() + 9000
        while (System.currentTimeMillis() < end && !cancelled()) {
            val info = queue.poll(300, TimeUnit.MILLISECONDS) ?: continue
            // One resolve at a time (older Android allows only one).
            val lock = java.util.concurrent.CountDownLatch(1)
            try {
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo?, e: Int) { lock.countDown() }
                    override fun onServiceResolved(i: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val ip = i.host?.hostAddress
                        if (ip != null && !ip.contains(':')) add(ip, i.serviceName ?: "", i.serviceType?.trim('.') ?: "")
                        lock.countDown()
                    }
                })
                lock.await(2, TimeUnit.SECONDS)
            } catch (e: Exception) { }
        }
        for (l in listeners) try { nsd.stopServiceDiscovery(l) } catch (e: Exception) { }
    }

    /** NetBIOS name of a Windows computer (UDP 137 status query). */
    fun netbios(ip: String): String? = try {
        DatagramSocket().use { s ->
            s.soTimeout = 800
            val q = byteArrayOf(0x12, 0x34, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0x20) +
                ByteArray(32) { i -> if (i < 2) (if (i == 0) 0x43 else 0x4B).toByte() else 0x41 } + byteArrayOf(0, 0, 0x21, 0, 1)
            s.send(DatagramPacket(q, q.size, InetAddress.getByName(ip), 137))
            val buf = ByteArray(1024)
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            val count = buf[56].toInt() and 0xFF
            if (count == 0 || p.length < 57 + 18) null else String(buf, 57, 15).trim()
        }
    } catch (e: Exception) { null }
}
