package com.isptv.launcher

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Sending a playlist link from a phone to the TV: the TV shows a QR code for a small page that it
 * serves itself on the home network. The page has two boxes, name and link; what is sent becomes a card.
 * A random number in the address keeps other devices on the network from sending without the code.
 */
class PairServer(private val received: (name: String, url: String) -> Unit) {
    private val code = (100000..999999).random().toString()
    private var server: ServerSocket? = null
    @Volatile private var running = false
    private val main = Handler(Looper.getMainLooper())

    /** Starts serving; returns the address to open on the phone, or null without a home network. */
    fun start(): String? {
        val ip = localIp() ?: return null
        val socket = try { ServerSocket(8686) } catch (e: Exception) { try { ServerSocket(0) } catch (x: Exception) { return null } }
        server = socket
        running = true
        thread(isDaemon = true) {
            while (running) {
                val client = try { socket.accept() } catch (e: Exception) { break }
                thread(isDaemon = true) { answer(client) }
            }
        }
        return "http://$ip:${socket.localPort}/$code"
    }

    fun stop() {
        running = false
        try { server?.close() } catch (e: Exception) {}
    }

    private fun answer(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = 15000
                val input = socket.getInputStream().buffered()
                fun line(): String {
                    val out = StringBuilder()
                    while (true) {
                        val c = input.read()
                        if (c < 0 || c == '\n'.code) break
                        if (c != '\r'.code) out.append(c.toChar())
                    }
                    return out.toString()
                }
                val request = line().split(' ')
                var length = 0
                while (true) {
                    val header = line()
                    if (header.isEmpty()) break
                    if (header.lowercase().startsWith("content-length:")) length = header.substringAfter(':').trim().toIntOrNull() ?: 0
                }
                val method = request.getOrNull(0).orEmpty()
                val path = request.getOrNull(1).orEmpty().substringBefore('?')
                val page = when {
                    path != "/$code" -> null
                    method == "POST" && length in 1..20000 -> {
                        val body = ByteArray(length)
                        var read = 0
                        while (read < length) {
                            val n = input.read(body, read, length - read)
                            if (n < 0) break
                            read += n
                        }
                        val form = Uri.parse("http://x/?" + String(body, 0, read, Charsets.UTF_8))
                        val name = form.getQueryParameter("name").orEmpty().trim()
                        val url = form.getQueryParameter("url").orEmpty().trim()
                        if (url.startsWith("http://") || url.startsWith("https://")) {
                            main.post { received(name, url) }
                            html("✓ টিভিতে পাঠানো হয়েছে", "<p class=ok>✓ টিভিতে কার্ড যোগ হয়েছে। এখন টিভিতে দেখুন।</p>")
                        } else {
                            html("লিংক ঠিক নয়", "<p class=bad>লিংক http:// বা https:// দিয়ে শুরু হতে হবে।</p>" + FORM)
                        }
                    }
                    else -> html("টিভিতে প্লেলিস্ট পাঠান", FORM)
                }
                val bytes = (page ?: "Not found").toByteArray(Charsets.UTF_8)
                val head = (if (page == null) "HTTP/1.1 404 Not Found" else "HTTP/1.1 200 OK") +
                    "\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
            } catch (e: Exception) {
            }
        }
    }

    private fun html(title: String, body: String) = """<!DOCTYPE html><html lang="bn"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>ISP TV</title><style>
body{margin:0;background:#0B1221;color:#fff;font-family:sans-serif;padding:24px}
h1{color:#F5C249;font-size:24px;margin:0 0 4px}h2{font-size:17px;font-weight:normal;color:#9FB0CC;margin:0 0 20px}
label{display:block;margin:14px 0 6px;color:#C8D3E6}input{width:100%;box-sizing:border-box;padding:14px;border-radius:12px;
border:1px solid #2A3B5A;background:#16233A;color:#fff;font-size:16px}button{margin-top:22px;width:100%;padding:15px;border:0;
border-radius:12px;background:#F5C249;color:#0B1221;font-size:17px;font-weight:bold}.ok{color:#7BE495;font-size:18px}.bad{color:#FF7B7B}
</style></head><body><h1>ISP TV</h1><h2>$title</h2>$body</body></html>"""

    companion object {
        private const val FORM = """<form method="post"><label>নাম (যেমন: আমার বাংলা চ্যানেল)</label><input name="name">
<label>M3U প্লেলিস্টের লিংক</label><input name="url" type="url" required placeholder="https://…/playlist.m3u">
<button>টিভিতে পাঠান</button></form>"""

        /** The device's address on the home network (Wi-Fi or cable). */
        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }?.hostAddress
        } catch (e: Exception) {
            null
        }

        fun qr(text: String, size: Int): Bitmap {
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
            val pixels = IntArray(size * size) { if (matrix[it % size, it / size]) Color.BLACK else Color.WHITE }
            return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        }
    }
}
