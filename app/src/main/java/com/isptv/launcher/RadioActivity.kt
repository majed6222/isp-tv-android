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

    private class Station(val name: String, val url: String, val logo: String, val tags: String)

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("isp_tv", Context.MODE_PRIVATE) }
    private val hasTouch by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
            && !packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private var stations = listOf<Station>()
    private var index = -1
    private var exo: ExoPlayer? = null
    private var song = ""
    private var schedule: JSONObject? = null
    private val spectrum = Spectrum()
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
    private lateinit var bars: BarsView

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = if (hasTouch) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        build()
        startPlayer()
        stateView.text = "রেডিও স্টেশন খোঁজা হচ্ছে…"
        thread {
            val found = loadStations()
            val guide = loadSchedule()
            handler.post {
                if (isFinishing || isDestroyed) return@post
                schedule = guide
                stations = found
                if (found.isEmpty()) {
                    stateView.text = "কোনো রেডিও স্টেশন পাওয়া যায়নি। ইন্টারনেট দেখে আবার খুলুন।"
                    return@post
                }
                fillList()
                val last = prefs.getString("radio_last", "")
                play(found.indexOfFirst { it.name == last }.coerceAtLeast(0))
            }
        }
        handler.post(ticker)
    }

    // ---------------------------------------------------------------- Stations

    private fun loadStations(): List<Station> {
        val out = ArrayList<Station>()
        val seen = HashSet<String>()
        fun add(station: Station) {
            if (!station.url.startsWith("http")) return
            val key = AllChannels.key(station.name)
            if (key.isEmpty() || !seen.add(key)) return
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
                            item.optString("favicon"), item.optString("tags")))
                    }
                } catch (e: Exception) {
                }
            } else {
                for (channel in LiveScanner.channelsOf(source.url)) add(Station(channel.name, channel.url, channel.logo, channel.group))
            }
        }
        return out
    }

    // The programme schedule is a file on GitHub, so that it can be filled in without a new version.
    private fun loadSchedule(): JSONObject? {
        val address = "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/radio_schedule.json"
        val text = LiveScanner.download(address)?.takeIf { it.trimStart().startsWith("{") }
            ?: try { assets.open("radio_schedule.json").bufferedReader().use { it.readText() } } catch (e: Exception) { null }
        return try { JSONObject(text ?: return null) } catch (e: Exception) { null }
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

    private fun build() {
        root = LinearLayout(this).apply { setBackgroundColor(Color.parseColor("#070D19")) }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#14223A"), Color.parseColor("#070D19")))
        }
        logoView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(Color.parseColor("#1C2C48")) }
            clipToOutline = true
        }
        nameView = text(26f, "#F5C249", true)
        songView = text(18f, "#FFFFFF", false)
        showView = text(15f, "#9FD3FF", false)
        stateView = text(13f, "#8A97AD", false)
        bars = BarsView(this, spectrum)
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER }
        fun button(label: String, size: Int, action: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = if (size > 60) 30f else 22f
            gravity = Gravity.CENTER
            setTextColor(if (size > 60) Color.parseColor("#1A1300") else Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(if (size > 60) "#F5C249" else "#22324F"))
            }
            isFocusable = true
            setOnClickListener { action() }
            setOnFocusChangeListener { v, has -> v.scaleX = if (has) 1.12f else 1f; v.scaleY = v.scaleX }
            controls.addView(this, LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(14), 0, dp(14), 0) })
        }
        button("⏮", 52) { step(-1) }
        playButton = button("⏸", 72) { toggle() }
        button("⏭", 52) { step(1) }

        panel.addView(logoView)
        panel.addView(nameView, wrap(dp(14)))
        panel.addView(songView, wrap(dp(6)))
        panel.addView(showView, wrap(dp(6)))
        panel.addView(bars)
        panel.addView(controls, wrap(dp(10)))
        panel.addView(stateView, wrap(dp(8)))

        list = ListView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1424"))
            divider = null
            setOnItemClickListener { _, _, position, _ -> play(position) }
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

    // Sideways (TV, phone turned): stations on the left, the player on the right. Upright: player on top, stations below.
    private fun arrange() {
        (panel.parent as? ViewGroup)?.removeView(panel)
        (list.parent as? ViewGroup)?.removeView(list)
        root.removeAllViews()
        val shortSide = min(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        if (portrait()) {
            root.orientation = LinearLayout.VERTICAL
            val logo = (shortSide * 0.42f).toInt()
            logoView.layoutParams = LinearLayout.LayoutParams(logo, logo)
            bars.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(70)).apply { topMargin = dp(10) }
            root.addView(panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        } else {
            root.orientation = LinearLayout.HORIZONTAL
            val logo = (shortSide * 0.36f).toInt()
            logoView.layoutParams = LinearLayout.LayoutParams(logo, logo)
            bars.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (shortSide * 0.16f).toInt()).apply { topMargin = dp(12) }
            root.addView(list, LinearLayout.LayoutParams(dp(if (hasTouch) 230 else 300), ViewGroup.LayoutParams.MATCH_PARENT))
            panel.gravity = Gravity.CENTER
            root.addView(panel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    private fun fillList() {
        val rows = stations.mapIndexed { n, s -> (if (n == index) "▶  " else "     ") + s.name }
        list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.textSize = 15f
                view.setTextColor(Color.parseColor(if (position == index) "#F5C249" else "#E6EAF2"))
                return view
            }
        }
    }

    private fun showStation() {
        val station = stations.getOrNull(index) ?: return
        nameView.text = station.name
        songView.text = if (song.isNotEmpty()) "♪  $song" else "♪  গানের নাম এই স্টেশন পাঠায় না"
        songView.alpha = if (song.isNotEmpty()) 1f else 0.55f
        val (now, next) = nowAndNext(station)
        showView.text = when {
            now != null -> "এখন: $now" + (next?.let { "\nপরে: $it" } ?: "")
            next != null -> "পরের অনুষ্ঠান: $next"
            else -> "অনুষ্ঠান সূচি এখনো যোগ হয়নি"
        }
        showView.alpha = if (now != null || next != null) 1f else 0.5f
        val bitmap = logos[station.logo]
        if (bitmap != null) logoView.setImageBitmap(bitmap) else logoView.setImageBitmap(letterTile(station.name))
        if (bitmap == null && station.logo.startsWith("http")) loadLogo(station)
    }

    // A station with no logo gets its first letter on a coloured tile.
    private fun letterTile(name: String): Bitmap {
        val size = 256
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val hue = (name.hashCode() and 0xFFFF) % 360
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(),
            Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.55f, 0.55f)),
            Color.HSVToColor(floatArrayOf((hue + 40f) % 360, 0.65f, 0.25f)), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.shader = null
        paint.color = Color.WHITE
        paint.textSize = 120f
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = Paint.Align.CENTER
        val letter = name.trim().take(1).uppercase().ifEmpty { "♪" }
        canvas.drawText(letter, size / 2f, size / 2f - (paint.descent() + paint.ascent()) / 2, paint)
        paint.textSize = 30f
        paint.color = Color.parseColor("#F5C249")
        canvas.drawText("FM", size / 2f, size - 30f, paint)
        return bitmap
    }

    private fun loadLogo(station: Station) {
        val address = station.logo
        thread {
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
                BitmapFactory.decodeFile(file.path)
            } catch (e: Exception) {
                null
            }
            if (bitmap != null) handler.post {
                logos[address] = bitmap
                if (stations.getOrNull(index)?.logo == address) logoView.setImageBitmap(bitmap)
            }
        }
    }

    // ---------------------------------------------------------------- Playing

    private fun startPlayer() {
        try {
            // The sound passes through the spectrum on its way to the speaker, so the bars follow the music.
            val renderers = object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                    DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(TeeAudioProcessor(spectrum))).build()
            }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            val player = ExoPlayer.Builder(this, renderers).build()
            player.addListener(object : Player.Listener {
                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    // Many internet radios send the song as "Artist - Title" with the stream.
                    val title = mediaMetadata.title?.toString()?.trim().orEmpty()
                    val artist = mediaMetadata.artist?.toString()?.trim().orEmpty()
                    val text = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" – ")
                    if (text.isNotEmpty() && text != song && !text.equals(stations.getOrNull(index)?.name, ignoreCase = true)) {
                        song = text
                        showStation()
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    playButton.text = if (isPlaying) "⏸" else "▶"
                }

                override fun onPlaybackStateChanged(state: Int) {
                    stateView.text = when (state) {
                        Player.STATE_BUFFERING -> "লোড হচ্ছে…"
                        Player.STATE_READY -> "চলছে  •  ▲▼ স্টেশন বদলান"
                        else -> stateView.text
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    stateView.text = "এই স্টেশন এখন চলছে না, পরেরটা চালানো হচ্ছে…"
                    handler.postDelayed({ if (!isFinishing && !isDestroyed) step(1) }, 2500)
                }
            })
            exo = player
        } catch (e: Exception) {
            exo = null
        }
    }

    private fun play(position: Int) {
        val station = stations.getOrNull(position) ?: return
        index = position
        song = ""
        spectrum.reset()
        prefs.edit().putString("radio_last", station.name).apply()
        showStation()
        fillList()
        list.setSelection(maxOf(0, position - 3))
        val player = exo ?: return
        player.setMediaItem(MediaItem.fromUri(Uri.parse(station.url)))
        player.prepare()
        player.playWhenReady = true
    }

    private fun step(direction: Int) {
        if (stations.isEmpty()) return
        play((index + direction + stations.size) % stations.size)
    }

    private fun toggle() {
        val player = exo ?: return
        player.playWhenReady = !player.playWhenReady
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
            logoView.animate().scaleX(1f + bass * 0.06f).scaleY(1f + bass * 0.06f).setDuration(180).start()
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
        exo?.release()
        exo = null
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
                intArrayOf(Color.parseColor("#FFE08A"), Color.parseColor("#F5C249"), Color.parseColor("#C2410C")),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        }

        override fun onDraw(canvas: Canvas) {
            val target = spectrum.bands
            val count = 32
            val gap = width / (count * 2f) * 0.35f
            val barWidth = width / (count * 2f) - gap
            val middle = width / 2f
            for (b in 0 until count) {
                val t = target[b]
                shown[b] = if (t > shown[b]) shown[b] + (t - shown[b]) * 0.6f else shown[b] * 0.88f
                peaks[b] = max(shown[b], peaks[b] - 0.012f)
                val h = max(height * 0.03f, shown[b] * height)
                val top = height - h
                val peakTop = height - max(height * 0.03f, peaks[b] * height) - dpPx(3f)
                val radius = barWidth / 2.5f
                for (side in listOf(-1, 1)) {
                    val x = if (side < 0) middle - (b + 1) * (barWidth + gap) else middle + b * (barWidth + gap) + gap
                    rect.set(x, top, x + barWidth, height.toFloat())
                    canvas.drawRoundRect(rect, radius, radius, paint)
                    rect.set(x, peakTop, x + barWidth, peakTop + dpPx(2f))
                    canvas.drawRect(rect, peakPaint)
                }
            }
            postInvalidateDelayed(33)
        }

        private fun dpPx(v: Float) = v * resources.displayMetrics.density
    }
}
