package com.isptv.launcher

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The radio player: the station's logo, the song playing now (when the station sends its name),
 * the programme on now (from radio_schedule.json on GitHub), and bars that move with the music.
 */
class RadioActivity : Activity() {

    // urls: the station's own link first, then the same station's links from other lists (alternates).
    private class Station(val name: String, val url: String, val logo: String, val tags: String, val homepage: String = "",
                          val urls: MutableList<String> = mutableListOf(url))

    // Which of the current station's links is playing (0 = the first in tryOrder).
    private var linkTry = 0
    // Raised at every station start: a delayed retry or "next station" from an earlier choice is dropped
    // when the viewer has chosen again meanwhile.
    private var playGen = 0
    private var tryOrder = listOf<String>()

    /** The link that last played for this station comes first, then the rest in list order. */
    private fun orderFor(station: Station): List<String> {
        val ok = prefs.getString("radio_ok_" + AllChannels.key(station.name), null)
        // The link that played last first; the rest by how often they failed lately (fewest first).
        val rest = station.urls.filter { it != ok }.sortedBy { linkHealth(it).first }
        return if (ok != null && ok in station.urls) listOf(ok) + rest else rest
    }

    // ---- Link health (kept on this device only): failures of each radio link and when it last failed and
    // last played. Failures older than a day are forgotten, so a link that comes back is tried again.
    private fun healthKey(url: String) = "rhealth_" + url.hashCode()

    /** (recent failures, last failure time, last time it played) */
    private fun linkHealth(url: String): Triple<Int, Long, Long> {
        val parts = prefs.getString(healthKey(url), "")!!.split('|')
        val fails = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val lastFail = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        val lastOk = parts.getOrNull(2)?.toLongOrNull() ?: 0L
        val fresh = System.currentTimeMillis() - lastFail < 86_400_000L
        return Triple(if (fresh) fails else 0, lastFail, lastOk)
    }

    private fun noteLink(url: String, ok: Boolean) {
        val (fails, lastFail, lastOk) = linkHealth(url)
        val now = System.currentTimeMillis()
        val value = if (ok) "0|$lastFail|$now" else "${fails + 1}|$now|$lastOk"
        prefs.edit().putString(healthKey(url), value).apply()
    }

    /** Every link of the station failed within the last 6 hours and none has played since. */
    private fun unhealthy(station: Station): Boolean {
        val now = System.currentTimeMillis()
        return station.urls.all { u -> linkHealth(u).let { (f, lf, lo) -> f > 0 && now - lf < 6 * 3_600_000L && lo < lf } }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("isp_tv", Context.MODE_PRIVATE) }
    private val hasTouch by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
            && !packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private var stations = listOf<Station>()
    private var index = -1
    private var song = ""
    private var schedule: JSONObject? = null
    private var info: JSONObject? = null
    private val spectrum get() = RadioPlayback.spectrum
    private val logos = HashMap<String, Bitmap>()

    private lateinit var root: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var list: ListView
    private lateinit var logoView: ImageView
    private lateinit var nameView: TextView
    private lateinit var songView: TextView
    private lateinit var showView: TextView
    private lateinit var stateView: TextView
    private lateinit var playButton: TextView
    private lateinit var favButton: TextView
    private lateinit var headerView: TextView
    private lateinit var stationTitle: TextView
    private lateinit var liveView: TextView
    private lateinit var nowShow: TextView
    private lateinit var nextShow: TextView
    private lateinit var listTitle: TextView
    private lateinit var logoFrame: FrameLayout
    private lateinit var controls: LinearLayout
    private lateinit var scheduleCard: LinearLayout
    private lateinit var listBox: LinearLayout
    private lateinit var bars: BarsView

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A fault is written down and the app goes on, in place of closing.
        CrashGuard.install(this)
        if (BuildConfigVersion.name.isEmpty()) BuildConfigVersion.name = try { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() } catch (e: Exception) { "" }
        Config.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = if (hasTouch) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        build()
        startPlayer()
        // Android 13 and later ask before the app shows the "radio playing" notification.
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            && !prefs.getBoolean("asked_notify", false)) {
            prefs.edit().putBoolean("asked_notify", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 5)
        }
        stateView.text = "রেডিও স্টেশন খোঁজা হচ্ছে…"
        thread {
            val found = loadStations()
            val guide = loadSchedule()
            val about = loadJson("station_info.json")
            handler.post {
                if (isFinishing || isDestroyed) return@post
                schedule = guide
                info = about
                stations = found
                if (found.isEmpty()) {
                    stateView.text = "কোনো রেডিও স্টেশন পাওয়া যায়নি। ইন্টারনেট দেখে আবার খুলুন।"
                    return@post
                }
                // Favourite stations come first.
                val favs = favorites()
                stations = found.sortedBy { if (it.name in favs) 0 else 1 }
                fillList()
                // Back to the radio that is already playing (from Home's bar or the notification): it goes on.
                val playingNow = if (RadioPlayback.active) stations.indexOfFirst { it.name == RadioPlayback.name } else -1
                if (playingNow >= 0) {
                    index = playingNow
                    song = RadioPlayback.song
                    showStation()
                    fillList()
                    list.setSelection(maxOf(0, playingNow - 3))
                } else {
                    val last = prefs.getString("radio_last", "")
                    play(stations.indexOfFirst { it.name == last }.coerceAtLeast(0))
                }
            }
        }
        handler.post(ticker)
    }

    // ---------------------------------------------------------------- Stations

    private fun loadStations(): List<Station> {
        val out = ArrayList<Station>()
        val seen = HashMap<String, Station>()
        fun add(station: Station) {
            if (!station.url.startsWith("http")) return
            val key = AllChannels.key(station.name)
            if (key.isEmpty()) return
            // The same station from another list (or a second address in the same one) becomes an alternate link.
            val known = seen[key]
            if (known != null) {
                if (station.url !in known.urls && known.urls.size < 6) known.urls.add(station.url)
                return
            }
            seen[key] = station
            out.add(station)
        }
        for (source in AllChannels.sources(this).filter { it.radio }) {
            if (source.url.contains("radio-browser.info/m3u/")) {
                // The radio directory also gives each station's logo, in its JSON form.
                val text = LiveScanner.download(source.url.replace("/m3u/", "/json/")) ?: continue
                try {
                    val array = JSONArray(text)
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        add(Station(item.optString("name").trim(), item.optString("url_resolved").ifEmpty { item.optString("url") },
                            item.optString("favicon"), item.optString("tags"), item.optString("homepage")))
                    }
                } catch (e: Exception) {
                }
            } else {
                for (channel in LiveScanner.channelsOf(source.url)) add(Station(channel.name, channel.url, channel.logo, channel.group))
            }
        }
        // The stations' real logos, collected from their own websites, kept in a file on GitHub.
        val real = loadLogos()
        return out.map { station ->
            val key = AllChannels.key(station.name)
            val logo = real[key] ?: real.entries.firstOrNull { (k, _) -> k.length >= 5 && (key.startsWith(k) || k.startsWith(key)) }?.value
            when {
                logo != null -> Station(station.name, station.url, logo, station.tags, station.homepage, station.urls)
                // A made-up picture of letters is not a logo: the app's own letter tile is shown instead.
                station.logo.contains("ui-avatars") -> Station(station.name, station.url, "", station.tags, station.homepage, station.urls)
                else -> station
            }
        }
    }

    private fun loadLogos(): Map<String, String> {
        val address = "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/radio_logos.json"
        val text = LiveScanner.download(address)?.takeIf { it.trimStart().startsWith("{") }
            ?: try { assets.open("radio_logos.json").bufferedReader().use { it.readText() } } catch (e: Exception) { null }
        return try {
            val logos = JSONObject(text ?: return emptyMap()).optJSONObject("logos") ?: return emptyMap()
            logos.keys().asSequence().associateWith { logos.optString(it) }.filterValues { it.startsWith("http") }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    // The programme schedule is a file on GitHub, so that it can be filled in without a new version.
    private fun loadSchedule(): JSONObject? {
        val address = "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/radio_schedule.json"
        val text = LiveScanner.download(address)?.takeIf { it.trimStart().startsWith("{") }
            ?: try { assets.open("radio_schedule.json").bufferedReader().use { it.readText() } } catch (e: Exception) { null }
        return try { JSONObject(text ?: return null) } catch (e: Exception) { null }
    }

    private fun loadJson(file: String): JSONObject? {
        val address = "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/$file"
        val text = LiveScanner.download(address)?.takeIf { it.trimStart().startsWith("{") }
            ?: try { assets.open(file).bufferedReader().use { it.readText() } } catch (e: Exception) { null }
        return try { JSONObject(text ?: return null) } catch (e: Exception) { null }
    }

    /** The entry of a station in a file's "stations" list, found by a part of its name. */
    private fun entryFor(station: Station, file: JSONObject?): JSONObject? {
        val list = file?.optJSONArray("stations") ?: return null
        val key = AllChannels.key(station.name)
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val names = item.optJSONArray("match") ?: continue
            if ((0 until names.length()).any { n -> AllChannels.key(names.optString(n)).let { it.isNotEmpty() && key.contains(it) } }) return item
        }
        return null
    }

    /** Today's programmes of a station, in order: time, title, and whether it is on now. */
    private fun todaysShows(station: Station): List<Triple<String, String, Boolean>> {
        val slots = entryFor(station, schedule)?.optJSONArray("slots") ?: return emptyList()
        val now = Calendar.getInstance(TimeZone.getTimeZone("Asia/Dhaka"))
        val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val today = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")[now.get(Calendar.DAY_OF_WEEK) - 1]
        fun minutes(text: String) = text.split(":").let { if (it.size == 2) (it[0].toIntOrNull() ?: 0) * 60 + (it[1].toIntOrNull() ?: 0) else -1 }
        fun clock(text: String): String {
            val m = minutes(text)
            val h = m / 60 % 24
            return String.format(java.util.Locale.US, "%d:%02d %s", if (h % 12 == 0) 12 else h % 12, m % 60, if (h < 12) "AM" else "PM")
        }
        val out = ArrayList<Pair<Int, Triple<String, String, Boolean>>>()
        for (i in 0 until slots.length()) {
            val slot = slots.optJSONObject(i) ?: continue
            val on = slot.optString("days", "all")
            if (on != "all" && !on.split(",").map { it.trim() }.contains(today)) continue
            val from = minutes(slot.optString("from"))
            val to = minutes(slot.optString("to"))
            if (from < 0 || to < 0) continue
            val running = if (to > from) minute in from until to else minute >= from || minute < to
            out.add(from to Triple(clock(slot.optString("from")) + " – " + clock(slot.optString("to")), slot.optString("title"), running))
        }
        return out.sortedBy { it.first }.map { it.second }
    }

    /** The station's page: what it is, since when, its RJs, and today's programmes. */
    private fun showInfo() {
        val station = stations.getOrNull(index) ?: return
        val about = entryFor(station, info)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            clipToOutline = true
            setImageBitmap(logos[station.logo] ?: letterTile(station.name))
        }, LinearLayout.LayoutParams(dp(64), dp(64)))
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(text(21f, "#F5C249", true).apply { gravity = Gravity.START; text = station.name })
        val subtitle = listOfNotNull(about?.optString("frequency")?.takeIf { it.isNotEmpty() }, about?.optString("place")?.takeIf { it.isNotEmpty() })
            .joinToString("  •  ").ifEmpty { subtitle(station) }
        titles.addView(text(14f, "#B9C3D6", false).apply { gravity = Gravity.START; text = subtitle })
        head.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(14) })
        page.addView(head)
        fun section(title: String) = page.addView(text(16f, "#F5C249", true).apply { gravity = Gravity.START; text = title }, wrap(dp(16)))
        fun line(textValue: String, color: String = "#E6EAF2") = page.addView(text(15f, color, false).apply {
            gravity = Gravity.START
            maxLines = 20
            text = textValue
        }, wrap(dp(4)))
        if (about != null) {
            section("পরিচিতি")
            about.optString("about").takeIf { it.isNotEmpty() }?.let { line(it) }
            about.optString("founded").takeIf { it.isNotEmpty() }?.let { line("সম্প্রচার শুরু: $it") }
            about.optString("owner").takeIf { it.isNotEmpty() }?.let { line("মালিকানা: $it") }
            about.optJSONArray("rjs")?.let { rjs ->
                if (rjs.length() > 0) {
                    section("RJ")
                    line((0 until rjs.length()).joinToString(",  ") { rjs.optString(it) })
                }
            }
            about.optJSONArray("shows")?.let { shows ->
                if (shows.length() > 0) {
                    section("জনপ্রিয় অনুষ্ঠান")
                    line((0 until shows.length()).joinToString(",  ") { shows.optString(it) })
                }
            }
        }
        section("আজকের অনুষ্ঠান সূচি")
        val shows = todaysShows(station)
        if (shows.isEmpty()) line("এই স্টেশনের সূচি এখনো যোগ হয়নি", "#8A97AD")
        for ((time, title, now) in shows) {
            val row = LinearLayout(this).apply {
                setPadding(dp(10), dp(6), dp(10), dp(6))
                if (now) background = box(Color.parseColor("#2A2614"), 10, gold)
            }
            row.addView(text(14f, if (now) "#F5C249" else "#9FB3D1", false).apply { gravity = Gravity.START; text = time },
                LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(text(15f, if (now) "#F5C249" else "#FFFFFF", now).apply { gravity = Gravity.START; text = (if (now) "▶ " else "") + title },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            page.addView(row, wrap(dp(2)))
        }
        section("লিংক (${station.urls.size}টি)")
        val clock = java.text.SimpleDateFormat("d MMM h:mm a", java.util.Locale.US)
        for ((n, u) in orderFor(station).withIndex()) {
            val (fails, lastFail, lastOk) = linkHealth(u)
            line("${n + 1}. " + (if (lastOk > 0) "শেষ চলেছে ${clock.format(java.util.Date(lastOk))}" else "এই ডিভাইসে এখনো চলেনি") +
                (if (fails > 0) " • গত ২৪ ঘণ্টায় ব্যর্থ $fails বার (শেষ ${clock.format(java.util.Date(lastFail))})" else ""),
                if (fails > 0) "#E8A0A0" else "#9FB3D1")
        }
        if (unhealthy(station)) line("এই স্টেশনের সব লিংক গত কয়েক ঘণ্টায় ব্যর্থ হয়েছে", "#E8A0A0")
        val site = about?.optString("website")?.takeIf { it.isNotEmpty() } ?: station.homepage.takeIf { it.startsWith("http") }
        site?.let { line("ওয়েবসাইট: $it", "#8A97AD") }
        about?.optString("source")?.takeIf { it.isNotEmpty() }?.let { line("তথ্যের উৎস: $it", "#6B7891") }
        val scroll = android.widget.ScrollView(this).apply {
            addView(page)
            background = box(Color.parseColor("#F00E1A2E"), 22, Color.parseColor("#8C6F2A"), 2)
        }
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(scroll)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        val width = min(resources.displayMetrics.widthPixels - dp(24), dp(620))
        dialog.window?.setLayout(width, (resources.displayMetrics.heightPixels * 0.85f).toInt())
        dialog.show()
        scroll.isFocusable = true
        scroll.requestFocus()
    }

    /** The programme on now and the next one, for this station, in Bangladesh time. */
    private fun nowAndNext(station: Station): Pair<String?, String?> {
        val guide = schedule?.optJSONArray("stations") ?: return null to null
        val key = AllChannels.key(station.name)
        var entry: JSONObject? = null
        for (i in 0 until guide.length()) {
            val item = guide.optJSONObject(i) ?: continue
            val names = item.optJSONArray("match") ?: continue
            if ((0 until names.length()).any { n -> AllChannels.key(names.optString(n)).let { it.isNotEmpty() && key.contains(it) } }) {
                entry = item
                break
            }
        }
        val slots = entry?.optJSONArray("slots") ?: return null to null
        val now = Calendar.getInstance(TimeZone.getTimeZone("Asia/Dhaka"))
        val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val days = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")
        val today = days[now.get(Calendar.DAY_OF_WEEK) - 1]
        fun minutes(text: String): Int? {
            val parts = text.split(":")
            return if (parts.size != 2) null else (parts[0].toIntOrNull() ?: return null) * 60 + (parts[1].toIntOrNull() ?: return null)
        }
        class Slot(val from: Int, val to: Int, val title: String, val text: String)
        val todays = ArrayList<Slot>()
        for (i in 0 until slots.length()) {
            val slot = slots.optJSONObject(i) ?: continue
            val on = slot.optString("days", "all")
            if (on != "all" && !on.split(",").map { it.trim() }.contains(today)) continue
            val from = minutes(slot.optString("from")) ?: continue
            val to = minutes(slot.optString("to")) ?: continue
            todays.add(Slot(from, to, slot.optString("title"), slot.optString("from") + "–" + slot.optString("to")))
        }
        todays.sortBy { it.from }
        fun running(s: Slot) = if (s.to > s.from) minute in s.from until s.to else minute >= s.from || minute < s.to
        val current = todays.firstOrNull { running(it) }
        val next = todays.firstOrNull { it.from > minute && it != current } ?: todays.firstOrNull { it != current }
        return current?.let { "${it.title}  (${it.text})" } to next?.let { "${it.title}  ${it.text.substringBefore("–")}" }
    }

    // ---------------------------------------------------------------- Screen

    private val gold = Color.parseColor("#F5C249")
    private val card = Color.parseColor("#16233A")
    private val line = Color.parseColor("#26385A")

    private fun box(fill: Int, radius: Int, stroke: Int = 0, strokeWidth: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(strokeWidth), stroke)
    }

    // A pill button: gold edge when the remote is on it (or it is the main one).
    private fun pill(label: String, main: Boolean, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(if (main) gold else Color.parseColor("#E6EAF2"))
        setPadding(dp(18), dp(10), dp(18), dp(10))
        val normal = box(Color.parseColor(if (main) "#3A2E12" else "#1C2B45"), 12, if (main) gold else line)
        val focused = box(Color.parseColor("#3A2E12"), 12, gold, 2)
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun build() {
        root = LinearLayout(this).apply { setBackgroundColor(Color.parseColor("#070D19")) }
        // The "now playing" card: gold edge, a record with the logo in its middle, the song, the bars, the buttons.
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(18))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#2A2614"), Color.parseColor("#131D31"), Color.parseColor("#0E1626"))).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(2), Color.parseColor("#8C6F2A"))
            }
        }
        headerView = TextView(this).apply {
            textSize = 14f
            setTextColor(gold)
            setPadding(dp(14), dp(5), dp(14), dp(5))
            background = box(Color.parseColor("#3A2E12"), 20, Color.parseColor("#8C6F2A"))
            text = "●  এখন বাজছে"
        }
        stationTitle = text(19f, "#FFFFFF", true).apply { gravity = Gravity.START; maxLines = 1 }
        logoView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            clipToOutline = true
        }
        // A record: dark rings, a gold edge, the logo as its label.
        logoFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                gradientType = GradientDrawable.RADIAL_GRADIENT
                colors = intArrayOf(Color.parseColor("#2B2B2B"), Color.parseColor("#0A0A0A"), Color.parseColor("#1F1F1F"), Color.parseColor("#050505"))
                gradientRadius = dp(110).toFloat()
                setStroke(dp(4), gold)
            }
            // The logo opens the station's page: its history, RJs and today's programmes.
            isFocusable = true
            isClickable = true
            foreground = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT) }
            setOnFocusChangeListener { v, has -> v.alpha = if (has) 0.85f else 1f }
            setOnClickListener { showInfo() }
        }
        nameView = text(15f, "#8A97AD", false)
        songView = text(23f, "#FFFFFF", true).apply { gravity = Gravity.START }
        showView = text(16f, "#B9C3D6", false).apply { gravity = Gravity.START }
        stateView = text(13f, "#8A97AD", false)
        liveView = text(14f, "#F5C249", false).apply { gravity = Gravity.START; text = "▮▮▮  LIVE STREAM" }
        bars = BarsView(this, spectrum)
        controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val back = pill("◀  আগের", false) { step(-1) }
        playButton = pill("❚❚  বিরতি", true) { toggle() }
        val next = pill("পরের  ▶", false) { step(1) }
        favButton = pill("♡  ফেভারিট", false) { toggleFavorite() }
        for (b in listOf(back, playButton, next, favButton)) {
            controls.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) })
        }
        // The programme card, under the player.
        scheduleCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = box(Color.parseColor("#101B2E"), 18, line)
        }
        scheduleCard.addView(text(17f, "#FFFFFF", true).apply { gravity = Gravity.START; text = "◷  অনুষ্ঠানসূচি" })
        nowShow = text(15f, "#E6EAF2", false).apply { gravity = Gravity.START }
        nextShow = text(15f, "#8A97AD", false).apply { gravity = Gravity.START }
        scheduleCard.addView(nowShow, wrap(dp(6)))
        scheduleCard.addView(nextShow, wrap(dp(2)))

        listTitle = text(18f, "#FFFFFF", true).apply { gravity = Gravity.START; text = "রেডিও স্টেশন" }
        list = ListView(this).apply {
            divider = null
            dividerHeight = 0
            selector = box(Color.TRANSPARENT, 14, gold, 2)
            setDrawSelectorOnTop(true)
            setOnItemClickListener { _, _, position, _ -> play(position) }
        }
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(6))
            background = box(Color.parseColor("#0E1828"), 20, line)
            addView(listTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8); marginStart = dp(4) })
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        arrange()
        setContentView(root)
    }

    private fun text(size: Float, color: String, bold: Boolean) = TextView(this).apply {
        textSize = size
        setTextColor(Color.parseColor(color))
        gravity = Gravity.CENTER
        maxLines = 2
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun wrap(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = top }

    private fun portrait() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    private fun detach(vararg views: View) { for (v in views) (v.parent as? ViewGroup)?.removeView(v) }

    // Sideways (TV, phone turned): stations on the left; the player card and the programme card on the right.
    // Upright: the player card on top (logo above the song), the stations below.
    private fun arrange() {
        detach(headerView, stationTitle, logoView, logoFrame, nameView, songView, showView, liveView, bars, controls, stateView, scheduleCard, listBox, panel)
        panel.removeAllViews()
        root.removeAllViews()
        val shortSide = min(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(headerView)
        head.addView(stationTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        if (portrait()) {
            root.orientation = LinearLayout.VERTICAL
            root.setPadding(dp(12), dp(12), dp(12), 0)
            val record = (shortSide * 0.36f).toInt()
            logoFrame.addView(logoView, FrameLayout.LayoutParams((record * 0.64f).toInt(), (record * 0.64f).toInt(), Gravity.CENTER))
            panel.addView(head)
            panel.addView(logoFrame, LinearLayout.LayoutParams(record, record).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12) })
            songView.gravity = Gravity.CENTER
            showView.gravity = Gravity.CENTER
            songView.textSize = 20f
            panel.addView(songView, wrap(dp(10)))
            panel.addView(showView, wrap(dp(2)))
            panel.addView(bars, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)).apply { topMargin = dp(8) })
            controls.gravity = Gravity.CENTER
            for (i in 0 until controls.childCount) (controls.getChildAt(i) as TextView).apply { textSize = 13f; setPadding(dp(10), dp(9), dp(10), dp(9)) }
            panel.addView(controls, wrap(dp(8)))
            panel.addView(stateView, wrap(dp(6)))
            root.addView(panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            scheduleCard.visibility = View.GONE
            root.addView(listBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })
        } else {
            root.orientation = LinearLayout.HORIZONTAL
            root.setPadding(dp(20), dp(18), dp(20), dp(18))
            val record = (shortSide * 0.34f).toInt()
            logoFrame.addView(logoView, FrameLayout.LayoutParams((record * 0.64f).toInt(), (record * 0.64f).toInt(), Gravity.CENTER))
            root.addView(listBox, LinearLayout.LayoutParams(dp(if (hasTouch) 250 else 320), ViewGroup.LayoutParams.MATCH_PARENT))
            val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            panel.addView(head)
            val middle = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            middle.addView(logoFrame, LinearLayout.LayoutParams(record, record))
            val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            songView.gravity = Gravity.START
            showView.gravity = Gravity.START
            songView.textSize = 24f
            words.addView(songView)
            words.addView(showView, wrap(dp(4)))
            words.addView(liveView, wrap(dp(8)))
            words.addView(bars, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (shortSide * 0.14f).toInt()).apply { topMargin = dp(10) })
            controls.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            for (i in 0 until controls.childCount) (controls.getChildAt(i) as TextView).apply { textSize = 15f; setPadding(dp(16), dp(9), dp(16), dp(9)) }
            words.addView(controls, wrap(dp(12)))
            middle.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(28) })
            panel.addView(middle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })
            panel.addView(stateView, wrap(dp(4)))
            right.addView(panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            scheduleCard.visibility = View.VISIBLE
            right.addView(scheduleCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
            root.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(18) })
        }
        if (index >= 0) showStation()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    private fun favorites(): MutableSet<String> = prefs.getString("radio_favs", "").orEmpty().split("\n").filter { it.isNotEmpty() }.toMutableSet()

    private fun toggleFavorite() {
        val station = stations.getOrNull(index) ?: return
        val favs = favorites()
        if (!favs.add(station.name)) favs.remove(station.name)
        prefs.edit().putString("radio_favs", favs.joinToString("\n")).apply()
        showStation()
        fillList()
    }

    // Each station is a card: its logo in a circle, name, a second line; the one playing has a gold edge.
    private fun fillList() {
        listTitle.text = "▣  রেডিও স্টেশন  ${stations.size}টি"
        val favs = favorites()
        list.adapter = object : ArrayAdapter<Station>(this, 0, stations) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val station = stations[position]
                val playing = position == index
                val row = LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = box(if (playing) Color.parseColor("#2A2614") else card, 14, if (playing) gold else line, if (playing) 2 else 1)
                }
                val icon = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
                    clipToOutline = true
                    setImageBitmap(logos[station.logo] ?: letterTile(station.name))
                }
                if (station.logo.startsWith("http") && !logos.containsKey(station.logo)) loadLogo(station.logo)
                row.addView(icon, LinearLayout.LayoutParams(dp(42), dp(42)))
                val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                words.addView(TextView(context).apply {
                    text = (if (station.name in favs) "♥ " else "") + station.name
                    textSize = 16f
                    maxLines = 1
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (playing) gold else Color.WHITE)
                })
                words.addView(TextView(context).apply {
                    text = if (playing) "এখন বাজছে" else subtitle(station)
                    textSize = 12f
                    maxLines = 1
                    setTextColor(Color.parseColor(if (playing) "#F5C249" else "#8A97AD"))
                })
                row.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
                if (playing) row.addView(TextView(context).apply { text = "▮▮▮"; textSize = 12f; setTextColor(gold) })
                return FrameLayout(context).apply {
                    setPadding(0, dp(4), 0, dp(4))
                    addView(row)
                }
            }
        }
    }

    private fun subtitle(station: Station): String {
        val fm = Regex("(\\d{2,3}\\.\\d)").find(station.name)?.value
        val tag = station.tags.split(",").map { it.trim() }.firstOrNull { it.isNotEmpty() && it.length < 20 }
        return listOfNotNull(fm?.let { "$it FM" }, tag).joinToString("  •  ").ifEmpty { "অনলাইন রেডিও" }
    }

    private fun showStation() {
        val station = stations.getOrNull(index) ?: return
        stationTitle.text = "•  " + station.name
        songView.text = if (song.isNotEmpty()) "গান: $song" else station.name
        val (now, next) = nowAndNext(station)
        showView.text = when {
            now != null -> "শো: $now"
            song.isEmpty() -> "গানের নাম এই স্টেশন পাঠায় না"
            else -> station.name
        }
        nowShow.text = "●  এখন: " + (now ?: "সূচি এখনো যোগ হয়নি")
        nextShow.text = "●  পরে: " + (next ?: "—")
        val fav = station.name in favorites()
        favButton.text = if (fav) "♥  ফেভারিট" else "♡  ফেভারিট"
        val bitmap = logos[station.logo]
        logoView.setImageBitmap(bitmap ?: letterTile(station.name))
        if (bitmap == null && station.logo.startsWith("http")) loadLogo(station.logo)
    }

    // A station with no logo gets its first letter on a coloured tile.
    private fun letterTile(name: String): Bitmap {
        val size = 256
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val hue = (name.hashCode() and 0xFFFF) % 360
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(),
            Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.6f, 0.75f)),
            Color.HSVToColor(floatArrayOf((hue + 40f) % 360, 0.7f, 0.35f)), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.shader = null
        paint.color = Color.WHITE
        paint.textSize = 110f
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = Paint.Align.CENTER
        val letter = name.trim().take(1).uppercase().ifEmpty { "♪" }
        canvas.drawText(letter, size / 2f, size / 2f - (paint.descent() + paint.ascent()) / 2 - 12f, paint)
        paint.textSize = 34f
        paint.color = Color.parseColor("#FFE08A")
        canvas.drawText("FM", size / 2f, size - 46f, paint)
        return bitmap
    }

    private val logoPool = java.util.concurrent.Executors.newFixedThreadPool(3)
    private val logoAsked = HashSet<String>()

    private fun loadLogo(address: String) {
        if (!logoAsked.add(address)) return
        logoPool.execute {
            val file = java.io.File(cacheDir, "radio_" + Integer.toHexString(address.hashCode()))
            val bitmap = try {
                if (!file.exists() || file.length() == 0L) {
                    var url = address
                    var bytes: ByteArray? = null
                    for (hop in 0 until 4) {
                        val connection = URL(url).openConnection() as HttpURLConnection
                        connection.connectTimeout = 5000
                        connection.readTimeout = 6000
                        connection.instanceFollowRedirects = false
                        val code = connection.responseCode
                        if (code in 300..399) {
                            url = URL(URL(url), connection.getHeaderField("Location") ?: break).toString()
                            connection.disconnect()
                            continue
                        }
                        if (code == 200) bytes = connection.inputStream.use { input -> input.readBytes().takeIf { it.size < 3_000_000 } }
                        connection.disconnect()
                        break
                    }
                    if (bytes != null) file.writeBytes(bytes)
                }
                // Small enough for a circle; a huge picture is read at a lower size.
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, options)
                var sample = 1
                while (max(options.outWidth, options.outHeight) / sample > 512) sample *= 2
                BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            } catch (e: Exception) {
                null
            }
            if (bitmap != null) handler.post {
                if (isFinishing || isDestroyed) return@post
                logos[address] = bitmap
                if (stations.getOrNull(index)?.logo == address) logoView.setImageBitmap(bitmap)
                (list.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
            }
        }
    }

    // ---------------------------------------------------------------- Playing

    // The player belongs to the whole app (RadioPlayback), so that the radio goes on when this screen is left.
    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playButton.text = if (isPlaying) "❚❚  বিরতি" else "▶  চালান"
        }

        override fun onPlaybackStateChanged(state: Int) {
            stateView.text = when (state) {
                Player.STATE_BUFFERING -> "লোড হচ্ছে…"
                Player.STATE_READY -> "চলছে" + (if (tryOrder.size > 1) "  •  লিংক ${linkTry + 1}/${tryOrder.size}" else "") +
                    "  •  ▲▼ স্টেশন বদলান  •  লোগোতে চাপুন: স্টেশনের তথ্য"
                else -> stateView.text
            }
            // The link that plays is remembered and tried first next time.
            if (state == Player.STATE_READY) stations.getOrNull(index)?.let { st ->
                tryOrder.getOrNull(linkTry)?.let { prefs.edit().putString("radio_ok_" + AllChannels.key(st.name), it).apply(); noteLink(it, true) }
            }
        }

        override fun onPlayerError(error: PlaybackException) = linkFailed()
    }

    // A link that stays "loading" for 15 seconds counts as not working, like an error.
    private var loadingCheck = 0

    private fun watchLoading() {
        val check = ++loadingCheck
        val atIndex = index
        val atTry = linkTry
        val gen = playGen
        handler.postDelayed({
            if (check == loadingCheck && gen == playGen && !isFinishing && !isDestroyed && index == atIndex && linkTry == atTry &&
                RadioPlayback.player?.playbackState == Player.STATE_BUFFERING && RadioPlayback.player?.playWhenReady == true) linkFailed()
        }, 15_000)
    }

    private fun linkFailed() {
        run {
            tryOrder.getOrNull(linkTry)?.let { noteLink(it, false) }
            val station = stations.getOrNull(index)
            // Another link of the same station first; only when all fail, the next station.
            if (station != null && linkTry + 1 < tryOrder.size) {
                linkTry++
                stateView.text = "এই লিংক চলছে না, বিকল্প লিংক ${linkTry + 1}/${tryOrder.size} চেষ্টা হচ্ছে…"
                val url = tryOrder[linkTry]
                val gen = playGen
                handler.postDelayed({
                    if (!isFinishing && !isDestroyed && gen == playGen) {
                        RadioPlayback.play(this@RadioActivity, station.name, url, station.logo)
                        watchLoading()
                    }
                }, 1200)
                return
            }
            stateView.text = "এই স্টেশন এখন চলছে না, পরেরটা চালানো হচ্ছে…"
            val gen = playGen
            handler.postDelayed({ if (!isFinishing && !isDestroyed && gen == playGen) step(1) }, 2500)
        }
    }

    private val radioChanged: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            if (RadioPlayback.song != song) {
                song = RadioPlayback.song
                showStation()
            }
            if (!RadioPlayback.active && index >= 0) playButton.text = "▶  চালান"
        }
    }

    private fun startPlayer() {
        RadioPlayback.player(this)?.addListener(playerListener)
        RadioPlayback.listen(radioChanged)
        playButton.text = if (RadioPlayback.playing) "❚❚  বিরতি" else "▶  চালান"
    }

    private fun play(position: Int) {
        val station = stations.getOrNull(position) ?: return
        index = position
        song = ""
        prefs.edit().putString("radio_last", station.name).apply()
        showStation()
        fillList()
        list.setSelection(maxOf(0, position - 3))
        // After the radio was closed from Home or the notification, a new player is made.
        if (RadioPlayback.player == null) startPlayer()
        tryOrder = orderFor(station)
        linkTry = 0
        playGen++
        RadioPlayback.play(this, station.name, tryOrder.first(), station.logo)
        watchLoading()
    }

    private fun step(direction: Int) {
        if (stations.isEmpty()) return
        play((index + direction + stations.size) % stations.size)
    }

    private fun toggle() {
        if (!RadioPlayback.active) {
            if (index >= 0) play(index)
            return
        }
        RadioPlayback.toggle()
    }

    // Once a second: the clock moves the programme on; the bars are drawn about 30 times a second by their view.
    private var lastMinute = -1
    private val ticker = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 1000)
            val minute = (System.currentTimeMillis() / 60_000).toInt()
            if (minute != lastMinute) {
                lastMinute = minute
                if (index >= 0) showStation()
            }
            // The logo beats gently with the low notes.
            val bass = spectrum.bass()
            logoFrame.animate().scaleX(1f + bass * 0.05f).scaleY(1f + bass * 0.05f).setDuration(180).start()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val pressed = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        when (event.keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> { if (pressed) step(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (pressed) step(-1); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (pressed) toggle(); return true }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // The radio goes on; this screen only stops listening to it.
        RadioPlayback.player?.removeListener(playerListener)
        RadioPlayback.unlisten(radioChanged)
        logoPool.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- The moving bars

    /** Turns the sound into 32 bands, low notes on the left. Filled on the player's sound thread. */
    class Spectrum : TeeAudioProcessor.AudioBufferSink {
        private val size = 1024
        private val samples = FloatArray(size)
        private var filled = 0
        private var channels = 2
        private var encoding = C.ENCODING_PCM_16BIT
        private var rate = 44100
        @Volatile var bands = FloatArray(32)
            private set

        fun reset() { bands = FloatArray(32) }

        fun bass(): Float { val b = bands; return (b[0] + b[1] + b[2] + b[3]) / 4f }

        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            rate = sampleRateHz
            channels = max(1, channelCount)
            this.encoding = encoding
            filled = 0
        }

        override fun handleBuffer(buffer: ByteBuffer) {
            val data = buffer.duplicate().order(ByteOrder.nativeOrder())
            val frameBytes = when (encoding) {
                C.ENCODING_PCM_16BIT -> 2
                C.ENCODING_PCM_FLOAT -> 4
                else -> return
            } * channels
            while (data.remaining() >= frameBytes) {
                var sum = 0f
                for (c in 0 until channels) {
                    sum += if (encoding == C.ENCODING_PCM_FLOAT) data.float else data.short / 32768f
                }
                samples[filled++] = sum / channels
                if (filled == size) {
                    analyse()
                    filled = 0
                }
            }
        }

        private fun analyse() {
            val re = FloatArray(size)
            val im = FloatArray(size)
            for (i in 0 until size) {
                // A Hann window keeps the bands clean.
                val w = 0.5f - 0.5f * kotlin.math.cos(2.0 * Math.PI * i / (size - 1)).toFloat()
                re[i] = samples[i] * w
            }
            fft(re, im)
            val out = FloatArray(32)
            val nyquist = rate / 2f
            val low = 40f
            val high = min(16000f, nyquist)
            for (b in 0 until 32) {
                val f0 = low * Math.pow((high / low).toDouble(), b / 32.0).toFloat()
                val f1 = low * Math.pow((high / low).toDouble(), (b + 1) / 32.0).toFloat()
                val i0 = max(1, (f0 / nyquist * size / 2).toInt())
                val i1 = max(i0 + 1, (f1 / nyquist * size / 2).toInt())
                var peak = 0f
                for (i in i0 until min(i1, size / 2)) peak = max(peak, hypot(re[i], im[i]))
                // Loudness in a 0..1 scale (about 60 dB of range).
                val db = 20f * (ln(peak + 1e-6f) / ln(10f))
                out[b] = ((db + 10f) / 50f).coerceIn(0f, 1f)
            }
            bands = out
        }

        private fun fft(re: FloatArray, im: FloatArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val angle = -2.0 * Math.PI / len
                val wr = kotlin.math.cos(angle).toFloat()
                val wi = kotlin.math.sin(angle).toFloat()
                var i = 0
                while (i < n) {
                    var cr = 1f
                    var ci = 0f
                    for (k in 0 until len / 2) {
                        val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                        val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                        re[i + k + len / 2] = re[i + k] - ar
                        im[i + k + len / 2] = im[i + k] - ai
                        re[i + k] += ar
                        im[i + k] += ai
                        val nr = cr * wr - ci * wi
                        ci = cr * wi + ci * wr
                        cr = nr
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }

    /** Gold bars, mirrored from the middle, rising quickly and falling slowly like an old music player. */
    class BarsView(context: Context, private val spectrum: Spectrum) : View(context) {
        private val shown = FloatArray(32)
        private val peaks = FloatArray(32)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFF1C2") }
        private val rect = RectF()

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            paint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
                intArrayOf(Color.parseColor("#B8862B"), Color.parseColor("#FFE08A"), Color.parseColor("#B8862B")),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        }

        override fun onDraw(canvas: Canvas) {
            val target = spectrum.bands
            val count = 32
            val step = width / (count * 2f)
            val barWidth = step * 0.5f
            val middle = width / 2f
            val mid = height / 2f
            for (b in 0 until count) {
                val t = target[b]
                shown[b] = if (t > shown[b]) shown[b] + (t - shown[b]) * 0.6f else shown[b] * 0.88f
                // A sound wave: each bar grows up and down from the middle line, the middle bars tallest.
                val shape = 0.45f + 0.55f * (1f - b / count.toFloat())
                val h = max(height * 0.06f, shown[b] * shape * height)
                for (side in listOf(-1, 1)) {
                    val x = if (side < 0) middle - (b + 1) * step + (step - barWidth) / 2 else middle + b * step + (step - barWidth) / 2
                    rect.set(x, mid - h / 2, x + barWidth, mid + h / 2)
                    canvas.drawRoundRect(rect, barWidth / 2, barWidth / 2, paint)
                }
            }
            postInvalidateDelayed(33)
        }

        private fun dpPx(v: Float) = v * resources.displayMetrics.density
    }
}
