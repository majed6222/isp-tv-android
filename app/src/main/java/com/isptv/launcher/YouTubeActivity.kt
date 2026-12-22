package com.isptv.launcher

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * YouTube Live channels in YouTube's official embedded player.
 * The list and messages sit beside or below the player, never over it.
 */
class YouTubeActivity : Activity() {

    private class Channel(val group: String, val name: String, val videoId: String,
                          val country: String = "", val lang: String = "", val verified: String = "",
                          val matchLow: Boolean = false)

    private val langNames = mapOf("bn" to "বাংলা", "hi" to "হিন্দি", "en" to "ইংরেজি", "ur" to "উর্দু", "ar" to "আরবি", "ta" to "তামিল", "te" to "তেলুগু")

    /** Country, language and how fresh the last live check is: "BD • বাংলা • যাচাই আজ". */
    private fun detail(c: Channel): String {
        val parts = ArrayList<String>()
        if (c.country.isNotEmpty()) parts.add(c.country)
        if (c.lang.isNotEmpty()) parts.add(langNames[c.lang] ?: c.lang)
        if (c.verified.isNotEmpty()) {
            val days = try {
                val f = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                ((System.currentTimeMillis() - f.parse(c.verified)!!.time) / 86_400_000L).toInt()
            } catch (e: Exception) { -1 }
            parts.add(when {
                days < 0 -> "যাচাই ${c.verified}"
                days == 0 -> "যাচাই আজ"
                days == 1 -> "যাচাই গতকাল"
                else -> "যাচাই $days দিন আগে (পুরনো)"
            })
        }
        // A new live stream found automatically whose title did not show it is the channel's main broadcast.
        if (c.matchLow) parts.add("নতুন লাইভ, মূল সম্প্রচার কিনা নিশ্চিত না")
        return parts.joinToString(" • ")
    }

    private val listAddress =
        "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/youtube.json"
    // YouTube asks apps to identify themselves with their app ID as the page address.
    private val pageAddress = "https://com.isptv.launcher/"

    private val prefs by lazy { getSharedPreferences("isp_tv", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private var channels = listOf<Channel>()
    private var index = 0
    private var problem = false
    private var selectedAt = 0L
    private var noticeUntil = 0L
    private var listFetchedAt = 0L

    private var web: WebView? = null
    private lateinit var list: ListView
    private lateinit var message: TextView

    private val watch = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 2000)
            web?.evaluateJavascript("window.ytStatus ? ytStatus() : 'loading'") { showState(it.orEmpty().trim('"')) }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A fault is written down and the app goes on, in place of closing.
        CrashGuard.install(this)
        if (BuildConfigVersion.name.isEmpty()) BuildConfigVersion.name = try { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() } catch (e: Exception) { "" }
        // A TV channel or video stops the radio that may be playing in the background.
        RadioPlayback.stop(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        channels = parse(prefs.getString("youtube_list", null)).ifEmpty {
            parse(assets.open("youtube.json").bufferedReader().use { it.readText() })
        }
        if (channels.isEmpty()) {
            finish()
            return
        }
        val last = prefs.getString("youtube_last", null)
        index = channels.indexOfFirst { it.name == last }.coerceAtLeast(0)
        build()
        play(index)
        handler.postDelayed(watch, 2000)
        refreshList()
    }

    private fun build() {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
        }
        // Phones get a narrow button column beside the player.
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)) {
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            fun add(text: String, action: () -> Unit) {
                buttons.addView(TextView(this).apply {
                    this.text = text
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    // Touch only: the remote's focus must not reach ⌂ (it closed the screen on TV boxes with touch).
                    isFocusable = false
                    isFocusableInTouchMode = false
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams(dp(48), dp(56)))
            }
            add("☰") { if (list.visibility == View.VISIBLE) hideList() else showList() }
            add("▲") { step(1) }
            add("▼") { step(-1) }
            add("⌂") { finish() }
            row.addView(buttons, LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.MATCH_PARENT))
        }
        list = ListView(this).apply {
            setBackgroundColor(Color.parseColor("#0E1A2E"))
            visibility = View.GONE
            setOnItemClickListener { _, _, position, _ ->
                play(position)
                hideList()
            }
        }
        row.addView(list, LinearLayout.LayoutParams(dp(230), LinearLayout.LayoutParams.MATCH_PARENT))
        fillList()

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val player = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            WebSafety.harden(this)
        }
        player.webViewClient = object : WebViewClient() {
            // Links in the player, such as "Watch on YouTube", open outside the app.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request == null || !request.isForMainFrame) return false
                openOutside(request.url)
                return true
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                finish()
                return true
            }
        }
        right.addView(player, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        message = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0E1A2E"))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
        }
        right.addView(message, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        row.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        web = player
        setContentView(row)

        val html = assets.open("youtube.html").bufferedReader().use { it.readText() }
        player.loadDataWithBaseURL(pageAddress, html.replace("__VIDEO_ID__", channels[index].videoId),
            "text/html", "utf-8", null)
    }

    private fun fillList() {
        val rows = channels.map { c -> "${c.name}\n${c.group}" + detail(c).let { if (it.isEmpty()) "" else "\n$it" } }
        list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.textSize = 15f
                view.setTextColor(Color.parseColor(if (position == index) "#F2D18B" else "#FFFFFF"))
                return view
            }
        }
    }

    private fun showList() {
        fillList()
        list.visibility = View.VISIBLE
        list.requestFocus()
        list.setSelection(index)
    }

    private fun hideList() {
        list.visibility = View.GONE
        web?.requestFocus()
    }

    private fun step(direction: Int) = play((index + direction + channels.size) % channels.size)

    private fun play(position: Int) {
        val channel = channels.getOrNull(position) ?: return
        index = position
        problem = false
        selectedAt = SystemClock.uptimeMillis()
        prefs.edit().putString("youtube_last", channel.name).apply()
        web?.evaluateJavascript("window.ytSelect && ytSelect('${channel.videoId}')", null)
        notice("${position + 1}/${channels.size}  ${channel.name}   •   ◀ চ্যানেল লিস্ট")
    }

    private fun notice(text: String) {
        noticeUntil = SystemClock.uptimeMillis() + 3000
        message.text = text
        message.visibility = View.VISIBLE
    }

    private fun showState(status: String) {
        val waited = SystemClock.uptimeMillis() - selectedAt
        val text = when {
            status == "error:101" || status == "error:150" -> "এই ভিডিওটি অ্যাপের ভেতরে চালানোর অনুমতি নেই।"
            status == "error:100" -> "ভিডিওটি পাওয়া যায়নি। লাইভ লিংক বদলাতে হতে পারে।"
            status.startsWith("error:") -> "YouTube সমস্যা: কোড ${status.removePrefix("error:")}"
            status == "state:0" -> "ভিডিওটি শেষ হয়েছে। নতুন লাইভ লিংক লাগতে পারে।"
            status == "loading" && waited > 15_000 -> "YouTube লোড হচ্ছে না। ইন্টারনেট দেখুন।"
            else -> null
        }
        problem = text != null
        // The list on GitHub may already have a new link, so it is fetched again (at most every 5 minutes).
        if (problem && SystemClock.uptimeMillis() - listFetchedAt > 5 * 60_000L) refreshList()
        if (text != null) {
            message.text = "$text\nOK = YouTube-এ খুলুন   •   ▲▼ = অন্য চ্যানেল"
            message.visibility = View.VISIBLE
        } else if (SystemClock.uptimeMillis() > noticeUntil) {
            message.visibility = View.GONE
        }
    }

    private fun openOutside(address: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, address))
        } catch (e: ActivityNotFoundException) {
            notice("YouTube অ্যাপ বা ব্রাউজার পাওয়া যায়নি")
        }
    }

    private fun okPressed() {
        if (problem) openOutside(Uri.parse("https://www.youtube.com/watch?v=${channels[index].videoId}"))
        else web?.evaluateJavascript("window.ytToggle && ytToggle()", null)
    }

    // Accepts the usual YouTube link forms.
    private fun parse(json: String?): List<Channel> = try {
        val array = JSONArray(json ?: "[]")
        val pattern = Regex("(?:youtube\\.com/(?:live/|watch\\?v=|embed/)|youtu\\.be/)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])")
        (0 until array.length()).mapNotNull { i ->
            val item = array.getJSONObject(i)
            val id = pattern.find(item.getString("url"))?.groupValues?.get(1)
            if (id == null) null else Channel(item.optString("group"), item.getString("name"), id,
                item.optString("country"), item.optString("lang"), item.optString("verified"),
                item.optString("matchConfidence") == "low")
        }
    } catch (e: Exception) {
        emptyList()
    }

    // Gets the newest list from GitHub, so that changed links do not need a new APK.
    private fun refreshList() {
        listFetchedAt = SystemClock.uptimeMillis()
        thread {
            val text = try {
                val connection = URL(listAddress).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = 6000
                    connection.readTimeout = 6000
                    connection.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                null
            }
            val fresh = parse(text)
            if (fresh.isEmpty()) return@thread
            handler.post {
                if (isFinishing || isDestroyed) return@post
                prefs.edit().putString("youtube_list", text).apply()
                val current = channels[index]
                channels = fresh
                val found = fresh.indexOfFirst { it.name == current.name }
                index = found.coerceAtLeast(0)
                if (found < 0 || fresh[index].videoId != current.videoId) play(index)
                if (list.visibility == View.VISIBLE) showList()
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val pressed = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        val released = event.action == KeyEvent.ACTION_UP
        val listOpen = list.visibility == View.VISIBLE
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (released) {
                    if (listOpen) hideList() else finish()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MENU -> {
                if (released) {
                    if (listOpen) hideList()
                    else if (event.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) showList()
                }
                return true
            }
        }
        if (listOpen) return super.dispatchKeyEvent(event)
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                if (pressed) step(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (pressed) step(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (released) okPressed()
                true
            }
            else -> super.dispatchKeyEvent(event)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        @Suppress("DEPRECATION")
        if (hasFocus) {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    // Leaving the app closes this screen, so that the app comes back on Home.
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        web?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        web = null
        super.onDestroy()
    }
}
