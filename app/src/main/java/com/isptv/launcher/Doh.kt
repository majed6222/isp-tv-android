package com.isptv.launcher

import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * DNS over HTTPS: when the provider's DNS cannot find a name (or blocks it), the address is asked
 * from Cloudflare (1.1.1.1) or Google (8.8.8.8) over HTTPS, which the provider cannot change.
 */
object Doh {
    private val cache = ConcurrentHashMap<String, String>()
    private val servers = listOf("https://1.1.1.1/dns-query", "https://8.8.8.8/resolve")

    fun resolve(host: String): String? {
        if (host.isEmpty() || host.all { it.isDigit() || it == '.' }) return null
        cache[host]?.let { return it }
        for (server in servers) {
            try {
                val connection = URL("$server?name=$host&type=A").openConnection() as HttpsURLConnection
                connection.connectTimeout = 4000
                connection.readTimeout = 4000
                connection.setRequestProperty("Accept", "application/dns-json")
                val text = try { connection.inputStream.bufferedReader().use { it.readText() } } finally { connection.disconnect() }
                val answers = JSONObject(text).optJSONArray("Answer") ?: continue
                for (i in 0 until answers.length()) {
                    val answer = answers.optJSONObject(i) ?: continue
                    if (answer.optInt("type") == 1) {
                        val ip = answer.optString("data")
                        cache[host] = ip
                        return ip
                    }
                }
            } catch (e: Exception) {
            }
        }
        return null
    }

    /** An HTTPS connection made to an address: the site's own name is still sent and checked. */
    fun useName(connection: HttpsURLConnection, host: String) {
        val base = HttpsURLConnection.getDefaultSSLSocketFactory()
        connection.sslSocketFactory = object : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = base.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = base.supportedCipherSuites
            override fun createSocket(socket: Socket, ignored: String, port: Int, autoClose: Boolean): Socket =
                base.createSocket(socket, host, port, autoClose)
            // These are given the address already, so they connect to it.
            override fun createSocket(address: String, port: Int): Socket = base.createSocket(address, port)
            override fun createSocket(address: String, port: Int, local: InetAddress, localPort: Int): Socket =
                base.createSocket(address, port, local, localPort)
            override fun createSocket(address: InetAddress, port: Int): Socket = base.createSocket(address, port)
            override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
                base.createSocket(address, port, local, localPort)
        }
        connection.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, session ->
            HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)
        }
    }
}
