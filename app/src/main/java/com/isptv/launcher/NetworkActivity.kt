package com.isptv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * "নেটওয়ার্ক ডিভাইস": the devices on this home network, Fing-style. Each row shows the device's name, kind,
 * address, answer time and open ports; OK / tap shows the details, and a device with a web page can be opened
 * in the channel screen (which also checks whether it is a live TV server).
 */
class NetworkActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var listBox: LinearLayout
    private lateinit var status: TextView
    private val rows = HashMap<String, TextView>()
    private val devices = HashMap<String, NetworkScan.Device>()
    @Volatile private var stop = false
    private var run = 0

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun box(fill: String, edge: String) = GradientDrawable().apply {
        setColor(Color.parseColor(fill)); cornerRadius = dp(12).toFloat(); setStroke(dp(2), Color.parseColor(edge))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashGuard.install(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1424"))
            setPadding(dp(16), dp(16), dp(16), dp(8))
        }
        root.addView(TextView(this).apply {
            text = "নেটওয়ার্ক ডিভাইস"
            setTextColor(Color.WHITE); textSize = 22f
        })
        status = TextView(this).apply { setTextColor(Color.parseColor("#9FB3D1")); textSize = 14f; setPadding(0, dp(4), 0, dp(8)) }
        root.addView(status)
        val again = TextView(this).apply {
            text = "↻  আবার খুঁজুন"
            setTextColor(Color.parseColor("#F5C249")); textSize = 16f
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = box("#1A1E16", "#3A3420")
            isFocusable = true; isClickable = true
            setOnFocusChangeListener { v, f -> v.background = if (f) box("#2A2A16", "#F5C249") else box("#1A1E16", "#3A3420") }
            setOnClickListener { startScan() }
        }
        val copy = TextView(this).apply {
            text = "⧉  কপি করুন"
            setTextColor(Color.parseColor("#F5C249")); textSize = 16f
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = box("#1A1E16", "#3A3420")
            isFocusable = true; isClickable = true
            setOnFocusChangeListener { v, f -> v.background = if (f) box("#2A2A16", "#F5C249") else box("#1A1E16", "#3A3420") }
            setOnClickListener { copyAll() }
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(again)
        buttons.addView(copy, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
        root.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(listBox) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(TextView(this).apply {
            text = "শুধু এই বাসার নেটওয়ার্কের ২৫৪টা ঠিকানা দেখা হয়। Android-এ অন্য ডিভাইসের MAC দেখা যায় না, তাই কোম্পানির নাম আসে ডিভাইস নিজে যা জানায় তা থেকে।"
            setTextColor(Color.parseColor("#6F84A3")); textSize = 12f; setPadding(0, dp(6), 0, 0)
        })
        setContentView(root)
        startScan()
        again.requestFocus()
    }

    private fun startScan() {
        val own = NetworkScan.ownAddress()
        if (own == null) {
            status.text = "Wi-Fi বা তারের নেটওয়ার্ক পাওয়া যায়নি। Wi-Fi-তে যুক্ত হয়ে আবার চেষ্টা করুন।"
            return
        }
        stop = true
        val myRun = ++run
        stop = false
        rows.clear(); devices.clear(); listBox.removeAllViews()
        status.text = "খোঁজা হচ্ছে… ${own.substringBeforeLast('.')}.1–254"
        val started = System.currentTimeMillis()
        thread(isDaemon = true) {
            val all = NetworkScan.scan(this, own, { stop || myRun != run || isFinishing },
                { done, total -> handler.post { if (myRun == run) status.text = "খোঁজা হচ্ছে… $done/$total ঠিকানা • ${devices.size}টি ডিভাইস" } },
                { d -> handler.post { if (myRun == run) show(d) } })
            handler.post {
                if (myRun != run || isFinishing) return@post
                for (d in all) show(d)
                val secs = (System.currentTimeMillis() - started) / 1000
                status.text = "${all.size}টি ডিভাইস পাওয়া গেছে • $secs সেকেন্ড • ${own.substringBeforeLast('.')}.0/24"
                android.util.Log.i("ISPTV-NET", "found ${all.size} devices in $secs s: " + all.joinToString(" | ") { "${it.ip} ${it.kind()} ${it.name()} ${it.ports.sorted()}" })
            }
        }
    }

    /** Everything on the screen as text, for pasting (status line, then each device in address order). */
    private fun copyAll() {
        val list = devices.values.sortedBy { it.ip.substringAfterLast('.').toIntOrNull() ?: 0 }
        val text = "ISP TV ${BuildConfigVersion.name} • নেটওয়ার্ক ডিভাইস\n${status.text}\n\n" +
            list.joinToString("\n\n") { line(it) }.ifEmpty { "কোনো ডিভাইস পাওয়া যায়নি" }
        (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
            .setPrimaryClip(android.content.ClipData.newPlainText("ISP TV network", text))
        android.widget.Toast.makeText(this, "কপি হয়েছে", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun line(d: NetworkScan.Device): String {
        val name = d.name().ifBlank { "নাম জানা যায়নি" }
        val ports = d.ports.sorted().joinToString(", ") { NetworkScan.portName(it) }
        return "${d.kind()}  •  $name\n${d.ip}" + (if (d.ms >= 0) "  •  ${d.ms} ms" else "") +
            (if (ports.isNotEmpty()) "\nখোলা পোর্ট: $ports" else "")
    }

    private fun show(d: NetworkScan.Device) {
        devices[d.ip] = d
        val existing = rows[d.ip]
        if (existing != null) { existing.text = line(d); return }
        val row = TextView(this).apply {
            text = line(d)
            setTextColor(Color.WHITE); textSize = 15f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = box("#16233A", "#26354F")
            isFocusable = true; isClickable = true
            setOnFocusChangeListener { v, f -> v.background = if (f) box("#2A3B5C", "#F5C249") else box("#16233A", "#26354F") }
            setOnClickListener { details(d) }
        }
        rows[d.ip] = row
        // Kept in address order.
        val n = d.ip.substringAfterLast('.').toIntOrNull() ?: 0
        val at = (0 until listBox.childCount).firstOrNull { i ->
            ((listBox.getChildAt(i).tag as? Int) ?: 0) > n
        } ?: listBox.childCount
        row.tag = n
        listBox.addView(row, at, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
    }

    private fun details(d: NetworkScan.Device) {
        val text = buildString {
            append("ধরন: ${d.kind()}\nঠিকানা: ${d.ip}")
            if (d.ms >= 0) append("\nসাড়া দিতে সময়: ${d.ms} ms")
            if (d.names.isNotEmpty()) append("\nনাম: ${d.names.joinToString(", ")}")
            if (d.maker.isNotBlank() || d.model.isNotBlank()) append("\nকোম্পানি / মডেল: ${listOf(d.maker, d.model).filter { it.isNotBlank() }.joinToString(" • ")}")
            if (d.services.isNotEmpty()) append("\nসেবা: ${d.services.joinToString(", ")}")
            append("\nখোলা পোর্ট: " + d.ports.sorted().joinToString(", ") { NetworkScan.portName(it) }.ifEmpty { "কোনোটা না (শুধু নাম ঘোষণা করেছে)" })
        }
        val b = AlertDialog.Builder(this).setTitle(d.name().ifBlank { d.ip }).setMessage(text).setPositiveButton("ঠিক আছে", null)
        val web = d.web()
        if (web != null && !d.self) b.setNeutralButton("ওয়েব পেজ / লাইভ টিভি দেখুন") { _, _ ->
            startActivity(Intent(this, LiveServerActivity::class.java).putExtra("url", web).putExtra("name", d.name().ifBlank { d.ip }))
        }
        b.show()
    }

    override fun onDestroy() {
        stop = true
        run++
        super.onDestroy()
    }
}
