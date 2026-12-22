package com.isptv.launcher

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.net.Uri
import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.util.Rational
import android.view.Gravity
import android.view.SurfaceView
import android.view.KeyEvent
import android.view.MotionEvent
import android.provider.Settings
import android.media.audiofx.LoudnessEnhancer
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * A BDIX live TV server found on this network. Its channels play one by one in a video page, or,
 * when the server gives no channel list the app can read, the server's own page is shown.
 */
class LiveServerActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("isp_tv", Context.MODE_PRIVATE) }

    private lateinit var address: String
    private lateinit var serverName: String
    private var channels = listOf<LiveScanner.Channel>()
    private var index = 0
    private var pageMode = false
    private var selectedAt = 0L
    private var noticeUntil = 0L

    private var web: WebView? = null
    private var exo: ExoPlayer? = null
    private var nativeOn = false
    private var webLoaded = false
    private var playedOnce = false
    private var jatra = false
    private var sections = false
    // "সব চ্যানেল": one row per channel, each with its links from every list; linkAt = the link playing now.
    private var allMode = false
    private val merged = HashMap<String, AllChannels.Merged>()
    private var linkAt = 0
    private var homeAskedAt = 0L
    private var pictureCheck = 0
    private var hasVideoTrack = false
    private var videoCodecs = ""
    private var videoDecoder = ""
    private var softwareDecoders = false
    private var softTriedFor = ""
    private var ffmpegDecoding = false
    private var ffmpegTriedFor = ""

    /** A stream without its changing token: "/StarSports1HD/index.m3u8" on its host. */
    private fun streamKey(url: String) = url.substringBefore('?')

    /**
     * Streams that showed no picture with the device's decoders but did with VLC, kept for 7 days
     * ("address|time"), so that a stream that changes format later is tried with the device's decoders again.
     */
    private fun vlcEntries(): Map<String, Long> =
        prefs.getStringSet("vlc_streams", emptySet())!!.mapNotNull { e ->
            val at = e.substringAfterLast('|', "").toLongOrNull() ?: return@mapNotNull null
            e.substringBeforeLast('|') to at
        }.toMap()

    private fun needsVlc(url: String): Boolean {
        val at = vlcEntries()[streamKey(url)] ?: return false
        return System.currentTimeMillis() - at < 7 * 86_400_000L
    }

    private fun rememberVlc(url: String) {
        val now = System.currentTimeMillis()
        val kept = vlcEntries().filter { (k, at) -> k != streamKey(url) && now - at < 7 * 86_400_000L }
        prefs.edit().putStringSet("vlc_streams", (kept + (streamKey(url) to now)).map { "${it.key}|${it.value}" }.toSet()).apply()
    }
    private var linkPanel: LinearLayout? = null
    // The sections of the list that are open (null: not decided yet), and the section titles in list order.
    private var openGroups: HashSet<String>? = null
    private val groupNames = ArrayList<String>()
    // The links of the channel playing that have been tried since it was chosen.
    private val tried = HashSet<Int>()
    private var probeId = 0
    // Brightness: touch devices change this app's window, a TV is dimmed with a black layer.
    private val hasTouch by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
            && !packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
    private var dimView: View? = null
    private var buttonsView: View? = null
    private var phoneBrightness = -1
    private var brightnessMode = false
    private var ignoreOkRelease = false
    private var brightnessSwipe = false
    private var touchInZone = false
    private var touchOnButtons = false
    private var brightnessAtTouch = 100
    private var touchStartX = 0f
    private var touchStartY = 0f
    private val leaveBrightnessMode = Runnable { brightnessMode = false }
    private var loudness: LoudnessEnhancer? = null
    private var refreshedAt = 0L
    private var stallSince = 0L
    private var autoRefreshedFor = ""
    private var number = ""
    private val jumpToNumber = Runnable {
        val typed = number
        val wanted = typed.toIntOrNull()
        number = ""
        // A single 0 goes back to the previous channel.
        if (typed == "0") { goPrevious(); return@Runnable }
        if (wanted != null && wanted in 1..channels.size) play(wanted - 1) else notice("এই নম্বরে চ্যানেল নেই", 2000)
    }
    private var filter = ""
    // Which channels the list shows: 0 all, 1 favourites, 2 recently watched, 3 sports.
    private var listMode = 0
    private val modeNames = listOf("সব", "ফেভারিট", "সম্প্রতি", "খেলা")
    private val sportWords = Regex("sport|খেলা|স্পোর্টস|cricket|football|soccer|t ?sports|gazi|ten ?\\d|espn|eurosport|bein|ptv sports|a sports|willow", RegexOption.IGNORE_CASE)
    private var previous = -1
    private var shownHeight = 0
    // A channel goes to "recently watched" only once it really plays.
    private var recentSaved = false
    // Only a channel that plays smoothly goes there: 20 seconds of play with no buffering after it started.
    private var smoothSince = 0L
    private var rebuffered = false
    private val hidden = HashSet<String>()
    // Extras that describe how this list was opened; kept with recent and favorite channels so Home can reopen them.
    private val flagNames = listOf("check", "sections", "smooth", "languages", "jatra", "fallback", "groups", "all")
    private val favorites = HashSet<String>()
    private var rowChannel = listOf<Int>()
    private var callerFallback = false
    private var pageShown = false
    private var resolveId = 0
    private var surface: SurfaceView? = null
    private var shutter: View? = null
    // The channel page already tried for a link that stayed stuck (once per channel start).
    private var stuckPageFor = ""
    private var rootView: LinearLayout? = null
    private var rightView: LinearLayout? = null
    private var inPip = false
    private var downInVideo = false
    private lateinit var list: ListView
    private lateinit var message: TextView

    private var watchTicks = 0
    private val watch = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 2000)
            // A channel in its website's own player: kept as watched once the page has been open a while.
            // Its picture cannot be checked there, so it counts once it has stayed open for 30 seconds.
            if (pageShown && !pageMode && channels.isNotEmpty() && SystemClock.uptimeMillis() - selectedAt > 30_000) markPlaying()
            if (pageMode || pageShown || channels.isEmpty()) return
            if (nativeOn) {
                val state = nativeStatus()
                // Every 10 seconds: frames drawn and dropped so far, for the stress test (tag ISPTV-PLAY).
                if (++watchTicks % 5 == 0 && !vlcOn) exo?.videoDecoderCounters?.let {
                    it.ensureUpdated()
                    android.util.Log.i("ISPTV-PLAY", "frames=${it.renderedOutputBufferCount} dropped=${it.droppedBufferCount} state=$state")
                }
                showState(state)
                notePlayback(state)
                val now = SystemClock.uptimeMillis()
                if (state == "playing" || state == "paused") stallSince = 0L else if (stallSince == 0L) stallSince = now
                val url = currentUrl()
                // "সব চ্যানেল": a link that has not started after 8 seconds, or stops for 12 seconds while
                // playing, gives way to the next fastest link of the same channel.
                val limit = if (smoothSince == 0L) 8_000 else 12_000
                if (decoderTestGen > 0) stallSince = 0L
                // VLC has its own 15-second picture check; links are not changed under it meanwhile.
                if (vlcOn && !vlcPicture) stallSince = 0L
                if (stallSince != 0L && now - stallSince > limit && canAutoSwitch()) {
                    stallSince = 0L
                    nextLink(true)
                    return
                }
                // Stuck for 20 seconds: the channel is opened again once, with a fresh link.
                if (stallSince != 0L && now - stallSince > 20_000 && url != null && autoRefreshedFor != url) {
                    autoRefreshedFor = url
                    stallSince = 0L
                    notice("চ্যানেল আটকে ছিল, রিফ্রেশ হচ্ছে…", 3000)
                    playUrl(url)
                } else if (stallSince != 0L && now - stallSince > 20_000 && url != null && autoRefreshedFor == url && stuckPageFor != url) {
                    // Still stuck after the refresh: Jatrapala's own channel page is tried; elsewhere the viewer is told.
                    stuckPageFor = url
                    stallSince = 0L
                    currentLink()?.let { it.fails++; it.lastFail = System.currentTimeMillis(); linksChanged = true }
                    val name = channels.getOrNull(index)?.name.orEmpty()
                    if (jatra) {
                        notice("$name: অ্যাপের প্লেয়ারে লোড হচ্ছে না, চ্যানেলের নিজের পেজে চালানো হচ্ছে…", 5000)
                        showPage(url)
                    } else notice("$name: এই চ্যানেল এখন চলছে না। ▲▼ = অন্য চ্যানেল", 8000)
                }
                return
            }
            web?.evaluateJavascript("window.liveStatus ? liveStatus() : 'loading'") {
                val state = it.orEmpty().trim('"')
                showState(state)
                notePlayback(state)
            }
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
        Config.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // A TV stays sideways; a phone may be held upright too.
        requestedOrientation = if (hasTouch) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        address = intent.getStringExtra("url").orEmpty()
        serverName = intent.getStringExtra("name").orEmpty()
        jatra = intent.getBooleanExtra("jatra", false)
        sections = intent.getBooleanExtra("sections", false)
        allMode = intent.getBooleanExtra("all", false)
        // Test builds only: every stream goes to VLC, so the automatic test can check VLC's start, picture and
        // quick channel changes (VLC is otherwise used only after "no picture", which the emulator rarely has).
        forceVlc = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent.getBooleanExtra("forceVlc", false)
        if (allMode) sections = true
        favorites.addAll(prefs.getString("fav_urls", "").orEmpty().split("\n").filter { it.isNotBlank() })
        hidden.addAll(prefs.getString("hidden_urls", "").orEmpty().split("\n").filter { it.isNotBlank() })
        callerFallback = intent.getBooleanExtra("fallback", jatra)
        if (!address.startsWith("http://") && !address.startsWith("https://")) {
            finish()
            return
        }
        build()
        applyBrightness()
        if (intent.getBooleanExtra("site", false)) {
            // A website that is only opened as it is, at its own address, like in a browser.
            openPage()
            notice("$serverName ওয়েবসাইট খোলা হয়েছে   •   Back = বের হন", 5000)
            return
        }
        notice("$serverName: চ্যানেল খোঁজা হচ্ছে…", 60_000)
        // The programme guide comes alongside; the list shows it once it is here.
        thread(priority = Thread.MIN_PRIORITY) {
            if (Epg.load(this) && !isFinishing && !isDestroyed) handler.post {
                if (channels.isNotEmpty() && list.visibility == View.VISIBLE) fillList()
            }
        }
        thread(priority = Thread.MIN_PRIORITY) {
            val found = when {
                jatra -> LiveScanner.jatraChannels(address, browserAgent())
                allMode -> loadAll()
                else -> LiveScanner.channelsOf(address)
            }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                // Off by default (2.43.4/2.43.5 sent many channels to a spinning page player); like 2.43.3,
                // Jatrapala then opens in Home's page player. Can be turned on from GitHub: config.json "jatra.webList": 1.
                if (found.isEmpty() && jatra && !webListTried && Config.number("jatra.webList", 0) == 1) {
                    // The app could not read Jatrapala's list by itself (since 19 Dec it did not, and Jatrapala
                    // then always opened in Home's web-page player, whose video a TV box often cannot show).
                    // The page is opened in this screen's web view and its links are read there instead.
                    webListTried = true
                    jatraListFromWeb { list -> if (list.isEmpty()) noChannels() else start(list) }
                    return@post
                }
                if (found.isEmpty()) {
                    if (callerFallback) {
                        // The caller opens the website's own player instead.
                        setResult(RESULT_FIRST_USER)
                        finish()
                    } else {
                        openPage()
                    }
                } else {
                    start(found)
                }
            }
        }
    }

    private fun build() {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
        }
        rootView = row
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
                    // Touch only: the remote's focus must never land here. On a TV box that reports a
                    // touch screen, ◀/▼ in the list moved onto these buttons and OK pressed ⌂, which
                    // closed the screen (found by the emulator stress test, 5–11 times in 60 rounds).
                    isFocusable = false
                    isFocusableInTouchMode = false
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams(dp(48), dp(56)))
            }
            add("☰") { if (list.visibility == View.VISIBLE) hideList() else showList() }
            add("★") { toggleFavorite(index) }
            add("⟳") { refreshChannel() }
            if (allMode) add("⇄") { chooseLink() }
            add("↺") { goPrevious() }
            add("▲") { step(1) }
            add("▼") { step(-1) }
            if (hasTouch) {
                // Phone: turn the picture sideways (full screen) or upright, and play in a small window.
                // The chosen way stays while channels change, until this button is pressed again.
                add("⛶") {
                    requestedOrientation = if (portrait()) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                if (Build.VERSION.SDK_INT >= 26) add("▣") { enterPip() }
                // Decoder test: about 2½ minutes; a second press stops it.
                add("🔬") {
                    if (decoderTestGen > 0) { decoderTestGen = 0; notice("ডিকোডার পরীক্ষা বন্ধ", 2000); stopVlc(); restartPlayer(false); currentUrl()?.let { playUrl(it) } }
                    else startDecoderTest()
                }
            }
            // Leaving needs a second press within 3 seconds, so that a stray touch does not close the channel.
            add("⌂") {
                val now = SystemClock.uptimeMillis()
                if (now - homeAskedAt < 3000) finish()
                else {
                    homeAskedAt = now
                    notice("Home-এ যেতে ⌂ আবার চাপুন", 3000)
                }
            }
            buttonsView = buttons
        }
        list = ListView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1424"))
            divider = null
            dividerHeight = 0
            // The remote's place in the list: a gold frame over the row.
            selector = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.argb(40, 245, 194, 73))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(2), Color.parseColor("#F5C249"))
            }
            setDrawSelectorOnTop(true)
            visibility = View.GONE
            setOnItemClickListener { _, _, position, _ ->
                val code = rowChannel.getOrNull(position) ?: position
                when {
                    code <= -1000 -> {
                        // A section's title opens or folds it.
                        // One section open at a time: opening Kids folds Sports away.
                        val group = groupNames.getOrNull(-1000 - code)
                        if (group != null) {
                            val wasOpen = openGroups?.contains(group) == true
                            openGroups = if (wasOpen) hashSetOf() else hashSetOf(group)
                            fillList()
                            setSelection(rowChannel.indexOf(code).coerceAtLeast(0))
                        }
                    }
                    code == -3 -> askSearch()
                    code == -4 -> {
                        listMode = (listMode + 1) % modeNames.size
                        fillList()
                        setSelection(0)
                    }
                    code == -2 -> {
                        filter = ""
                        fillList()
                        setSelection(0)
                    }
                    code >= 0 -> {
                        play(code)
                        hideList()
                    }
                }
            }
            // Long press on OK (or a long touch): favorite, hide, or bring hidden channels back.
            setOnItemLongClickListener { _, _, position, _ ->
                val code = rowChannel.getOrNull(position) ?: -1
                if (code >= 0) channelMenu(code)
                code >= 0
            }
        }

        linkPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#101B2E"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#8C6F2A"))
            }
            visibility = View.GONE
        }
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rightView = right
        val player = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.allowFileAccess = false
            WebSafety.harden(this)
        }
        // Page players need a chrome client (without it many web video players only spin on a TV box).
        player.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun getDefaultVideoPoster(): android.graphics.Bitmap =
                android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
        }
        player.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean =
                WebSafety.blocked(request?.url?.toString())
            // Jatrapala pages that the app could not read: the page's own player asks for its stream here.
            // That address is taken and played by the TV's own player instead (a TV box's web view often
            // plays the sound but not the picture). Locked (DRM) streams are not touched.
            override fun shouldInterceptRequest(view: WebView?, request: android.webkit.WebResourceRequest?): android.webkit.WebResourceResponse? {
                val asked = request?.url?.toString() ?: return null
                if (jatra && pageShown && Regex("\\.(m3u8|mpd)($|[?#])|/(playlist|chunklist|manifest|index)\\.(m3u8?|mpd)|[?&](type|format)=(m3u8|hls)", RegexOption.IGNORE_CASE).containsMatchIn(asked)) {
                    // The headers the page's player really sent (its Referer is often the player's own site,
                    // e.g. an embedded player from another domain, not the Jatrapala page).
                    val sent = HashMap(request.requestHeaders ?: emptyMap())
                    handler.post { takeStreamFromPage(asked, sent) }
                }
                return null
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // Android closed the page player (short of memory). The page goes; the viewer stays on the channels.
                (view?.parent as? ViewGroup)?.removeView(view)
                try { view?.destroy() } catch (e: Exception) { }
                if (web === view) {
                    web = null
                    webLoaded = false
                }
                handler.post { if (!isFinishing && !isDestroyed) notice("এই চ্যানেল চালানো গেল না  •  ▲▼ দিয়ে অন্য চ্যানেলে যান", 5000) }
                return true
            }
        }
        val frame = FrameLayout(this)
        val sv = SurfaceView(this)
        frame.addView(sv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // VLC's picture, for streams the device's decoders cannot draw (hidden until used).
        val vl = org.videolan.libvlc.util.VLCVideoLayout(this).apply { visibility = View.GONE }
        frame.addView(vl, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        vlcLayout = vl
        // Black until the new channel's first picture: the last channel's frame must not stay on screen
        // (it looked as if the new channel was "stuck" on the old one).
        val shut = View(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE }
        frame.addView(shut, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        shutter = shut
        frame.addView(player, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val dim = View(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        frame.addView(dim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        dimView = dim
        surface = sv
        right.addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        // The information bar floats over the bottom of the picture and hides itself after a few seconds.
        message = TextView(this).apply {
            textSize = 13f
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { toggleInfo() }
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#E6091020"))
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
            visibility = View.GONE
        }
        frame.addView(message, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
        web = player
        arrange()
        setContentView(row)
    }

    private fun portrait() = hasTouch && resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    // Landscape (TV, phone turned sideways): buttons, list, picture side by side.
    // Phone upright: picture on top, buttons under it, the channel list below.
    // Small window (picture in picture): only the picture.
    private fun arrange() {
        val root = rootView ?: return
        val right = rightView ?: return
        val buttons = buttonsView as? LinearLayout
        for (view in listOf<View?>(buttons, list, right, linkPanel)) (view?.parent as? ViewGroup)?.removeView(view)
        root.removeAllViews()
        when {
            inPip -> {
                root.orientation = LinearLayout.VERTICAL
                root.addView(right, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT))
            }
            portrait() -> {
                root.orientation = LinearLayout.VERTICAL
                val width = resources.displayMetrics.widthPixels
                root.addView(right, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, width * 9 / 16))
                if (buttons != null) {
                    buttons.orientation = LinearLayout.HORIZONTAL
                    buttons.setBackgroundColor(Color.parseColor("#0F1A2E"))
                    for (i in 0 until buttons.childCount) {
                        buttons.getChildAt(i).layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                    }
                    root.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
                }
                if (channels.isNotEmpty()) {
                    fillList()
                    list.visibility = View.VISIBLE
                }
                linkPanel?.let {
                    root.addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(10), dp(8), dp(10), dp(4)) })
                    fillLinkPanel()
                }
                root.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            }
            else -> {
                root.orientation = LinearLayout.HORIZONTAL
                if (buttons != null) {
                    buttons.orientation = LinearLayout.VERTICAL
                    buttons.setBackgroundColor(Color.TRANSPARENT)
                    for (i in 0 until buttons.childCount) {
                        // Shared out over the height, so that ☰ and ⌂ also fit on a phone held sideways.
                        buttons.getChildAt(i).layoutParams = LinearLayout.LayoutParams(dp(48), 0, 1f)
                    }
                    root.addView(buttons, LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.MATCH_PARENT))
                }
                if (hasTouch) list.visibility = View.GONE
                root.addView(list, LinearLayout.LayoutParams(dp(260), LinearLayout.LayoutParams.MATCH_PARENT))
                root.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    // Phone: leaving with Home keeps the channel playing in a small window.
    private fun enterPip() {
        if (Build.VERSION.SDK_INT < 26 || !hasTouch || pageMode || channels.isEmpty()) return
        try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
        } catch (e: Exception) {
            notice("এই ফোনে ছোট জানালায় চালানো যায় না", 3000)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (nativeOn && exo?.playWhenReady == true) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (inPip) message.visibility = View.GONE
        arrange()
    }

    // The server has no channel list that the app can read: its own page is shown.
    private fun openPage() {
        pageMode = true
        notice("চ্যানেল তালিকা পড়া যায়নি, সার্ভারের নিজের পেজ খোলা হয়েছে   •   Back = বের হন", 6000)
        web?.settings?.useWideViewPort = true
        web?.settings?.loadWithOverviewMode = true
        web?.loadUrl(address)
        web?.requestFocus()
    }

    private fun start(original: List<LiveScanner.Channel>) {
        var found = when {
            intent.getBooleanExtra("groups", false) -> {
                sections = true
                ownGroups(original)
            }
            allMode -> original
            sections -> categorize(original)
            else -> original
        }
        if (sections && intent.getBooleanExtra("languages", false)) {
            // A very large list: only Bangla, Hindi and English channels are kept.
            val wanted = found.filter { it.group != Categories.other }
            if (wanted.isNotEmpty()) found = wanted
        }
        // Channels hidden by the viewer stay out, unless every channel would be gone.
        val visible = found.filter { idOf(it) !in hidden }
        if (visible.isNotEmpty()) found = visible
        channels = found
        if (portrait()) list.visibility = View.VISIBLE
        val last = prefs.getString(lastKey(), null)
        val wantedUrl = intent.getStringExtra("channel")
        val wanted = if (wantedUrl.isNullOrEmpty()) -1 else channels.indexOfFirst { idOf(it) == wantedUrl || it.url == wantedUrl }
        index = if (wanted >= 0) wanted else channels.indexOfFirst { it.name == last }.coerceAtLeast(0)
        fillList()
        startNativePlayer()
        startChannel()
        announce()
        // "সব চ্যানেল" has thousands of links: asking all of them at once slowed TV boxes to a crawl.
        // Each channel's links are asked only when it is opened (a quick race), and the answers are kept.
        if (allMode) notice("${channels.size} টি চ্যানেল  •  চ্যানেল চালু হলে তার দ্রুততম লিংক বেছে নেওয়া হয়", 3500)
        else if (intent.getBooleanExtra("check", false) && found.size > 1) checkChannels(found)
        handler.postDelayed(watch, 2000)
    }

    // The result of the last check of this list (the channels that passed), kept for some hours, so that
    // opening a list again does not check hundreds of channels while one is playing.
    private fun checkFile() = java.io.File(cacheDir, "checked_" + Integer.toHexString((address + intent.getBooleanExtra("smooth", false)).hashCode()))

    // Public playlists have many dead links: each is asked once, and only the ones that answer stay in the list.
    private fun checkChannels(all: List<LiveScanner.Channel>) {
        val smoothOnly = intent.getBooleanExtra("smooth", false)
        val saved = checkFile()
        val hours = Config.number("checkHours", 6)
        if (saved.exists() && System.currentTimeMillis() - saved.lastModified() < hours * 3_600_000L) {
            val passed = try { saved.readLines().toHashSet() } catch (e: Exception) { emptySet<String>() }
            val good = all.filter { it.url in passed }
            if (good.size >= 3) {
                applyList(good)
                notice("${good.size} টি চ্যানেল (শেষ যাচাইয়ের ফল)", 4000)
                return
            }
        }
        notice("চ্যানেল যাচাই হচ্ছে…", 8000)
        thread {
            val alive = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
            runChecks(all, 16) { channel -> if (LiveScanner.alive(channel.url)) alive[channel.url] = true }
            val answering = all.filter { alive.containsKey(it.url) }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                // If almost nothing answers, this network is probably the problem: the full list stays.
                if (answering.size < 3) {
                    notice("যাচাইয়ে খুব কম চ্যানেল সাড়া দিয়েছে, পুরো তালিকা রাখা হলো", 5000)
                    return@post
                }
                applyList(answering)
                if (!smoothOnly) try { saved.writeText(answering.joinToString("\n") { it.url }) } catch (e: Exception) {}
                notice(if (smoothOnly) "${answering.size}/${all.size} চ্যানেল সাড়া দিয়েছে, এবার স্পিড দেখা হচ্ছে…"
                       else "${answering.size}/${all.size} চ্যানেল সাড়া দিয়েছে, বাকিগুলো বাদ", 6000)
            }
            if (!smoothOnly || answering.size < 3 || isFinishing || isDestroyed) return@thread
            // A few at a time, so that the checks do not slow each other down.
            val fast = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
            runChecks(answering, 3) { channel -> if (LiveScanner.smooth(channel.url)) fast[channel.url] = true }
            val smooth = answering.filter { fast.containsKey(it.url) }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                if (smooth.size < 3) {
                    notice("স্পিড যাচাইয়ে খুব কম চ্যানেল পাশ করেছে (লাইন ধীর হতে পারে), সাড়া-দেওয়া তালিকা রাখা হলো", 8000)
                    return@post
                }
                applyList(smooth)
                try { saved.writeText(smooth.joinToString("\n") { it.url }) } catch (e: Exception) {}
                notice("${smooth.size} টি চ্যানেল বাফার ছাড়া চলার মতো, বাকিগুলো বাদ", 8000)
            }
        }
    }

    // ---------------------------------------------------------------- "সব চ্যানেল"

    /** How a channel is remembered (favourites, recent, hidden): its address, or in "সব চ্যানেল" its name key. */
    private fun idOf(channel: LiveScanner.Channel): String =
        if (allMode) "all:" + mkey(channel) else channel.url

    /** The channel's merge key: the one it was shown with, else worked out from its name. */
    private fun mkey(channel: LiveScanner.Channel) = channel.key.ifEmpty { AllChannels.key(channel.name) }

    private fun linksOf(channel: LiveScanner.Channel): List<AllChannels.Link> =
        if (allMode) merged[mkey(channel)]?.links ?: emptyList() else emptyList()

    private fun currentUrl(): String? {
        val channel = channels.getOrNull(index) ?: return null
        val links = linksOf(channel)
        return if (links.isEmpty()) channel.url else links[linkAt.coerceIn(0, links.size - 1)].url
    }

    private fun mergedOf(channel: LiveScanner.Channel?) = if (allMode && channel != null) merged[mkey(channel)] else null

    /** The link playing now, in "সব চ্যানেল". */
    private fun currentLink(): AllChannels.Link? = mergedOf(channels.getOrNull(index))?.links?.getOrNull(linkAt)

    /**
     * Starts the channel at index on its best link. Links not checked yet are all asked at once (a race of
     * a second or two); the fastest one that answers plays first, whatever its number.
     */
    private fun startChannel() {
        val channel = channels.getOrNull(index) ?: return
        val m = mergedOf(channel)
        tried.clear()
        if (m == null || m.links.size < 2) {
            linkAt = 0
            playUrl(channel.url)
            return
        }
        val unchecked = m.links.filter { !it.checked }
        // A link that answered before plays at once; the others are asked quietly for later.
        if (unchecked.isEmpty() || m.links.any { it.checked && !it.dead }) {
            linkAt = AllChannels.best(m)
            tried.add(linkAt)
            playUrl(m.links[linkAt].url)
            measureLinks(m)
            if (unchecked.isNotEmpty()) {
                racePool?.shutdownNow()
                val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(unchecked.size, 4), lowPriority)
                racePool = pool
                for (link in unchecked) pool.execute { probe(link) }
                pool.shutdown()
                linksChanged = true
            }
            return
        }
        val id = ++probeId
        // Until the race picks a link, the number points at this channel's own first link (never the last channel's).
        linkAt = AllChannels.best(m)
        racePool?.shutdownNow()
        exo?.stop()
        notice("${channel.name}: ${m.links.size}টি লিংকের মধ্যে দ্রুততমটা খোঁজা হচ্ছে…", 4000)
        thread {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(unchecked.size, 6), lowPriority)
            racePool = pool
            for (link in unchecked) pool.execute { probe(link) }
            pool.shutdown()
            val begin = SystemClock.uptimeMillis()
            while (!pool.isTerminated) {
                val waited = SystemClock.uptimeMillis() - begin
                // The fastest answer is usually in within a second; slow links are not waited for long.
                if (waited > 3000 || (waited > 1000 && m.links.any { it.checked && !it.dead })) break
                Thread.sleep(100)
            }
            handler.post {
                if (id != probeId || isFinishing || isDestroyed || channels.getOrNull(index)?.name != channel.name) return@post
                linkAt = AllChannels.best(m)
                tried.add(linkAt)
                playUrl(m.links[linkAt].url)
                measureLinks(m)
                announce()
                linksChanged = true
            }
        }
    }

    private var racePool: java.util.concurrent.ExecutorService? = null

    // Work in the background runs at low priority, so that the picture and the remote always come first
    // (on a TV box, a dozen busy threads made the list and channel changes wait 10–20 seconds).
    private val lowPriority = java.util.concurrent.ThreadFactory { job ->
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            job.run()
        }
    }
    private val refresher = java.util.concurrent.Executors.newSingleThreadExecutor(lowPriority)
    private var linksChanged = false

    /** The answers of the links asked so far, kept for the next visit (written when the screen closes). */
    private fun saveCheckedLinks() {
        if (!allMode || !linksChanged) return
        linksChanged = false
        val known = merged.values.flatMap { it.links }.filter { it.lastChecked > 0 || it.lastOk > 0 || it.lastFail > 0 }
        if (known.isEmpty()) return
        val text = known.joinToString("\n") { AllChannels.healthLine(it) }
        thread { try { allCheckFile().writeText(text) } catch (e: Exception) { } }
    }

    private fun probe(link: AllChannels.Link) {
        try {
            val begin = SystemClock.uptimeMillis()
            if (LiveScanner.alive(link.url)) link.ms = SystemClock.uptimeMillis() - begin
        } catch (e: Exception) {
        } finally {
            // A check stopped half-way (the viewer moved to another channel) says nothing about the link.
            if (!Thread.currentThread().isInterrupted) {
                link.checked = true
                link.lastChecked = System.currentTimeMillis()
            }
        }
    }

    private val speedPool = java.util.concurrent.Executors.newSingleThreadExecutor(lowPriority)
    @Volatile private var speedFor = 0

    /**
     * The list answer time only says a server is awake; the real speed is how fast its video arrives.
     * Once a channel plays, its link and its next best links (up to 3) get one video piece downloaded
     * and timed, one after another at low priority; the result decides the order from then on and is
     * kept for the next visit. Moving to another channel stops the measuring.
     */
    private fun measureLinks(m: AllChannels.Merged) {
        val id = ++speedFor
        val playing = m.links.getOrNull(linkAt)
        val todo = (listOfNotNull(playing) + AllChannels.rank(m).map { m.links[it] })
            .distinct().filter { !it.dead && !it.measured }.take(3)
        if (todo.isEmpty()) return
        try {
            speedPool.execute {
                for (link in todo) {
                    if (id != speedFor || isFinishing || isDestroyed) return@execute
                    // Not while the picture is still starting: the first seconds belong to the player.
                    if (link === playing) try { Thread.sleep(4000) } catch (e: InterruptedException) { return@execute }
                    if (id != speedFor) return@execute
                    var reason = ""
                    val ratio = try { LiveScanner.segmentRatio(link.url) { reason = it } } catch (e: Exception) { null }
                    if (id != speedFor) return@execute
                    if (ratio != null) {
                        link.segRatio = ratio
                        link.segFails = 0
                        link.segFailReason = ""
                    } else if (!Thread.currentThread().isInterrupted) {
                        // A test that could not be done is kept with its reason, and counts a little against the link.
                        link.segFails++
                        link.segFailReason = reason
                    }
                    link.lastChecked = System.currentTimeMillis()
                    linksChanged = true
                    // Shown as soon as each link is measured (phone panel and the open link chooser).
                    handler.post { if (id == speedFor && !isFinishing && !isDestroyed) { fillLinkPanel(); refreshLinkDialog() } }
                }
            }
        } catch (e: Exception) { }
    }

    /** The next link to try when one fails: the best one not tried yet (not simply the next number). */
    private fun nextTry(): Int? {
        val m = mergedOf(channels.getOrNull(index)) ?: return null
        return AllChannels.rank(m).firstOrNull { it !in tried && !m.links[it].dead }
    }

    private fun canAutoSwitch(): Boolean = nextTry() != null

    private fun nextLink(auto: Boolean) {
        val to = nextTry() ?: return
        switchLink(to, if (auto) "লিংক ${linkAt + 1} চলছিল না" else "")
    }

    private fun switchLink(to: Int, why: String) {
        val channel = channels.getOrNull(index) ?: return
        val links = linksOf(channel)
        if (to !in links.indices) return
        linkAt = to
        tried.add(to)
        shownHeight = 0
        smoothSince = 0L
        rebuffered = false
        selectedAt = SystemClock.uptimeMillis()
        playUrl(links[to].url)
        announce()
        if (why.isNotEmpty()) notice("$why, লিংক ${to + 1}/${links.size} (${links[to].source}) চালানো হচ্ছে…", 3500)
    }

    private val gold = Color.parseColor("#F5C249")

    private fun box(fill: Int, radius: Int, stroke: Int = 0, width: Int = 1) = android.graphics.drawable.GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(width), stroke)
    }

    /** How a link did in the check: label, colour. */
    private fun grade(link: AllChannels.Link, first: Boolean): Pair<String, Int> = when {
        link.dead -> "সাড়া নেই" to Color.parseColor("#F87171")
        link.ms == Long.MAX_VALUE -> "যাচাই হয়নি" to Color.parseColor("#94A3B8")
        first -> "দ্রুততম" to Color.parseColor("#4ADE80")
        // Measured video speed decides when known; otherwise the list answer time.
        link.measured -> if (link.smooth) "ভালো" to Color.parseColor("#FACC15") else "ধীর" to Color.parseColor("#F87171")
        !link.smooth || link.ms > 1000 -> "ধীর" to Color.parseColor("#F87171")
        else -> "ভালো" to Color.parseColor("#FACC15")
    }

    /** The measured video speed, as "times faster than it plays": " • ভিডিও 3.2×". */
    // HLS: a real video piece was timed. DASH: only an estimate from the description's answer time ("≈").
    private fun speedText(link: AllChannels.Link) =
        if (link.measured && link.segRatio > 0) " • ভিডিও " + (if (LiveScanner.isDash(link.url)) "≈" else "") +
            String.format(java.util.Locale.US, "%.1f×", 1 / link.segRatio) else ""

    // The link chooser while it is open: its rows, so that speeds measured meanwhile show at once (on TV the
    // chooser is the only place they show; it used to keep the values it had when it opened).
    private var linkDialog: android.app.Dialog? = null
    private val dialogRows = ArrayList<Triple<View, Int, AllChannels.Link>>()

    private fun refreshLinkDialog() {
        val dialog = linkDialog ?: return
        if (!dialog.isShowing) return
        val m = mergedOf(channels.getOrNull(index)) ?: return
        val best = AllChannels.best(m)
        for ((row, n, link) in dialogRows) setRowTexts(row as LinearLayout, n, link, n == linkAt, n == best, false)
    }

    /** One link as a row: "1. Mrgify • 210 ms", a coloured speed and grade, a tick on the one playing. */
    private fun linkRow(n: Int, link: AllChannels.Link, playing: Boolean, best: Boolean, compact: Boolean, action: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(if (compact) 9 else 12), dp(14), dp(if (compact) 9 else 12))
            val normal = box(Color.parseColor(if (playing) "#2A2614" else "#16233A"), 12, if (playing) gold else Color.parseColor("#26385A"), if (playing) 2 else 1)
            val focused = box(Color.parseColor("#2A2614"), 12, gold, 2)
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(android.R.attr.state_pressed), focused)
                addState(intArrayOf(), normal)
            }
            isFocusable = true
            isClickable = true
            setOnClickListener { action() }
        }
        row.addView(TextView(this).apply {
            textSize = if (compact) 14f else 16f
            maxLines = 1
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            textSize = if (compact) 12f else 14f
            setPadding(dp(10), dp(3), dp(10), dp(3))
        })
        setRowTexts(row, n, link, playing, best, compact)
        return row
    }

    private fun setRowTexts(row: LinearLayout, n: Int, link: AllChannels.Link, playing: Boolean, best: Boolean, compact: Boolean) {
        val (label, color) = grade(link, best)
        (row.getChildAt(0) as? TextView)?.apply {
            text = (if (playing) "✓  " else "") + "লিংক ${n + 1}  •  ${link.source}" + (if (link.checked) "  •  $label" else "") +
                (if (link.countryUnchecked) "  •  দেশ যাচাই হয়নি" else "")
            setTextColor(if (playing) gold else Color.WHITE)
        }
        (row.getChildAt(1) as? TextView)?.apply {
            text = if (link.ms == Long.MAX_VALUE) label else "●  ${link.ms} ms" + speedText(link)
            setTextColor(color)
            background = box(Color.argb(40, Color.red(color), Color.green(color), Color.blue(color)), 12, Color.argb(120, Color.red(color), Color.green(color), Color.blue(color)))
        }
    }

    private fun chooseLink() {
        val channel = channels.getOrNull(index) ?: return
        val links = linksOf(channel)
        if (links.size < 2) {
            notice("এই চ্যানেলের একটাই লিংক আছে", 2500)
            return
        }
        val dialog = android.app.Dialog(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = box(Color.parseColor("#F00E1A2E"), 20, Color.parseColor("#8C6F2A"), 2)
        }
        card.addView(TextView(this).apply {
            text = "${channel.name}  •  ${links.size}টি লিংক (দ্রুততমটা আগে চলে)"
            textSize = 19f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        var focus: View? = null
        val best = mergedOf(channel)?.let { AllChannels.best(it) } ?: 0
        val scroll = android.widget.ScrollView(this)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(rows)
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dialogRows.clear()
        linkDialog = dialog
        dialog.setOnDismissListener { if (linkDialog === dialog) { linkDialog = null; dialogRows.clear() } }
        for ((n, link) in links.withIndex()) {
            val row = linkRow(n, link, n == linkAt, n == best, false) {
                dialog.dismiss()
                tried.clear()
                if (n != linkAt) switchLink(n, "")
            }
            dialogRows.add(Triple(row, n, link))
            if (n == linkAt) focus = row
            rows.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        card.addView(TextView(this).apply {
            text = if (hasTouch) "ট্যাপ করলে ওই লিংক চলবে  •  আটকালে নিজে পরেরটায় যায়" else "OK = এই লিংক চালান  •  লিংক আটকালে নিজে পরেরটায় যায়"
            textSize = 13f
            setTextColor(gold)
            setPadding(0, dp(12), 0, 0)
        })
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(card)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(dp(if (hasTouch) 340 else 560), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
        focus?.requestFocus()
    }

    // Phone held upright: the links of the channel playing, between the picture and the channel list.
    private fun fillLinkPanel() {
        val panel = linkPanel ?: return
        panel.removeAllViews()
        val links = channels.getOrNull(index)?.let { linksOf(it) }.orEmpty()
        if (!allMode || !portrait() || links.size < 2) {
            panel.visibility = View.GONE
            return
        }
        panel.visibility = View.VISIBLE
        panel.addView(TextView(this).apply {
            text = "⇄  লিংক বেছে নিন  •  ${links.size}টি (দ্রুততমটা চলছে)"
            textSize = 15f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        val m = mergedOf(channels.getOrNull(index)) ?: return
        val order = AllChannels.rank(m)
        // linkAt may still belong to the last channel for a moment (a new channel's link race runs in the
        // background): only numbers this channel has are used. 2.43 crashed here (Index 7, Size 4).
        val at = linkAt.takeIf { it in links.indices } ?: order.first()
        val shown = (listOf(at) + order.filter { it != at }).take(3).filter { it in links.indices }.sortedBy { order.indexOf(it) }
        for (n in shown) {
            val link = links[n]
            panel.addView(linkRow(n, link, n == linkAt, n == order.first(), true) {
                tried.clear()
                if (n != linkAt) switchLink(n, "")
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        if (links.size > 3) panel.addView(TextView(this).apply {
            text = "আরও ${links.size - 3}টি লিংক: ⇄ চাপুন"
            textSize = 12f
            setTextColor(Color.parseColor("#8A97AD"))
            setPadding(0, dp(6), 0, 0)
        })
    }

    /** Every public playlist (not the radio ones) is read, a few at a time, then put together. */
    private fun loadAll(): List<LiveScanner.Channel> {
        // The newest sections from GitHub first, so that this list is sorted by them.
        Categories.refresh(this)
        val sources = AllChannels.sources(this).filter { !it.radio }
        val results = arrayOfNulls<List<LiveScanner.Channel>>(sources.size)
        val done = java.util.concurrent.atomic.AtomicInteger()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3, lowPriority)
        val tasks = sources.mapIndexed { n, source ->
            pool.submit {
                var found = try { categorize(cachedList(source.url)) } catch (e: Exception) { emptyList() }
                if (source.languages) {
                    // A very large list: only Bangla, Hindi and English channels are kept.
                    val wanted = found.filter { it.group != Categories.other }
                    if (wanted.isNotEmpty()) found = wanted
                }
                results[n] = found
                val count = done.incrementAndGet()
                handler.post { if (!isFinishing && !isDestroyed) notice("সব চ্যানেল: লিস্ট পড়া হচ্ছে… $count/${sources.size}", 60_000) }
            }
        }
        for (task in tasks) try { task.get() } catch (e: Exception) { }
        pool.shutdownNow()
        val all = AllChannels.merge(sources.indices.map { sources[it] to (results[it] ?: emptyList()) })
        // Each link's health from earlier visits: recent speeds are used, older ones are asked again;
        // stalls and failures while watching push a link back for about a day.
        val saved = linkHealth()
        val freshHours = Config.number("checkHours", 6)
        merged.clear()
        val order = Categories.order()
        val out = ArrayList<LiveScanner.Channel>()
        for (m in all) {
            for (link in m.links) saved[link.url]?.let { AllChannels.applyHealth(link, it, freshHours) }
            merged[m.key] = m
            val c = m.channel
            out.add(LiveScanner.Channel(c.group, c.name, m.links[AllChannels.best(m)].url, c.logo, c.epgId, m.key))
        }
        return out.sortedBy { order.indexOf(it.group).let { n -> if (n < 0) order.size else n } }
    }

    /**
     * A playlist for "সব চ্যানেল", kept on the device for 3 hours so that the list opens at once next time.
     * An older copy is still used at once, and a fresh one is fetched quietly for the next visit.
     */
    private fun cachedList(url: String): List<LiveScanner.Channel> {
        val file = java.io.File(cacheDir, "list_" + Integer.toHexString(url.hashCode()) + ".json")
        fun read(): List<LiveScanner.Channel>? = try {
            val array = org.json.JSONArray(file.readText())
            (0 until array.length()).mapNotNull { array.optJSONArray(it) }.map {
                LiveScanner.Channel(it.optString(0), it.optString(1), it.optString(2), it.optString(3), it.optString(4))
            }.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
        fun fetch(): List<LiveScanner.Channel> {
            val found = LiveScanner.channelsOf(url)
            if (found.isNotEmpty()) try {
                val array = org.json.JSONArray()
                for (c in found) array.put(org.json.JSONArray().put(c.group).put(c.name).put(c.url).put(c.logo).put(c.epgId))
                file.writeText(array.toString())
            } catch (e: Exception) { }
            return found
        }
        if (file.exists()) {
            val kept = read()
            if (kept != null) {
                if (System.currentTimeMillis() - file.lastModified() > 3 * 3_600_000L) {
                    try { refresher.execute { try { fetch() } catch (e: Exception) { } } } catch (e: Exception) { }
                }
                return kept
            }
        }
        return fetch()
    }

    private fun allCheckFile() = java.io.File(cacheDir, "checked_all_links")

    /** Saved link health (url → its fields, see AllChannels.healthLine). Old two-field files are ignored. */
    private fun linkHealth(): Map<String, List<String>> = try {
        val file = allCheckFile()
        if (!file.exists() || System.currentTimeMillis() - file.lastModified() > 7 * 86_400_000L) emptyMap()
        else file.readLines().mapNotNull { line -> line.split("\t").takeIf { it.size >= 8 }?.let { it[0] to it } }.toMap()
    } catch (e: Exception) {
        emptyMap()
    }

    /** Sorts each channel's links after a check; channels with no working link leave the list. */
    private fun applyLinks(message: String) {
        val good = ArrayList<LiveScanner.Channel>()
        for (channel in channels) {
            val m = merged[mkey(channel)] ?: continue
            if (AllChannels.allDead(m)) continue
            good.add(LiveScanner.Channel(channel.group, channel.name, m.links[AllChannels.best(m)].url, channel.logo, channel.epgId, m.key))
        }
        if (good.size < 3) return
        // The link playing now keeps playing (its number does not change).
        applyList(good)
        fillLinkPanel()
        notice("$message  •  ${good.size} টি চ্যানেল", 6000)
    }

    private fun runChecks(items: List<LiveScanner.Channel>, parallel: Int, check: (LiveScanner.Channel) -> Unit) {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(parallel)
        val tasks = items.map { channel -> pool.submit { try { check(channel) } catch (e: Exception) { } } }
        for (task in tasks) {
            try { task.get() } catch (e: Exception) { }
            if (isFinishing || isDestroyed) break
        }
        pool.shutdownNow()
    }

    // The list shrinks to the given channels. If the one being watched is gone, the first one plays.
    private fun applyList(good: List<LiveScanner.Channel>) {
        previous = -1
        val currentChannel = channels.getOrNull(index)
        val current = currentChannel?.url
        channels = good
        // In "সব চ্যানেল" the best link may have changed; the channel is the same one (same name).
        val at = good.indexOfFirst { it.url == current || (allMode && it.name == currentChannel?.name) }
        index = at.coerceAtLeast(0)
        fillList()
        if (at < 0) {
            startChannel()
            announce()
        }
    }

    // Channels are sorted into Bangla, Hindi, English, then by topic. The playlist's own group and the name decide.
    private fun categorize(all: List<LiveScanner.Channel>): List<LiveScanner.Channel> {
        Categories.load(this)
        val order = Categories.order()
        return all.map { LiveScanner.Channel(Categories.of(it.name, it.group), it.name, it.url, it.logo, it.epgId) }
            .sortedBy { order.indexOf(it.group).let { n -> if (n < 0) order.size else n } }
    }

    // The playlist's own groups are kept. A channel listed twice (once in "ALL CHANNELS") shows once, in its own group.
    private fun ownGroups(all: List<LiveScanner.Channel>): List<LiveScanner.Channel> {
        fun generic(group: String) = group.equals("ALL CHANNELS", ignoreCase = true)
        val byUrl = LinkedHashMap<String, LiveScanner.Channel>()
        for (channel in all) {
            val old = byUrl[channel.url]
            if (old == null || (generic(old.group) && !generic(channel.group))) byUrl[channel.url] = channel
        }
        val list = byUrl.values.toList()
        val order = list.map { it.group }.distinct()
        return list.sortedBy { order.indexOf(it.group) }
    }

    private fun lastKey() = "bdix_last_${address.hashCode()}"

    private fun fillList() {
        val rows = ArrayList<String>()
        val map = ArrayList<Int>()
        val query = filter.trim()
        // -1 = section title, -2 = clear search, -3 = open search, 0 and up = a channel.
        if (query.isEmpty()) {
            rows.add("🔍  চ্যানেল খুঁজুন")
            map.add(-3)
        } else {
            rows.add("✕  \"$query\" — সার্চ মুছুন")
            map.add(-2)
        }
        // With the programme on now, where the guide has this channel.
        fun label(i: Int) = (if (favorites.contains(idOf(channels[i]))) "★ " else "") + channels[i].name +
            (linksOf(channels[i]).size.takeIf { allMode && it > 1 }?.let { "   · $it লিংক" } ?: "") +
            (Epg.current(channels[i])?.let { "\n   ▶ ${it.title}" } ?: "")
        // -4 = the filter row: OK changes it.
        if (query.isEmpty()) {
            rows.add("▸ " + modeNames.withIndex().joinToString("   ") { (n, name) -> if (n == listMode) "[$name]" else name } + "   (OK চাপুন)")
            map.add(-4)
        }
        val chosen: List<Int>? = when (listMode) {
            1 -> channels.indices.filter { favorites.contains(idOf(channels[it])) }
            2 -> {
                val recent = try { org.json.JSONArray(prefs.getString("recent_items", "[]")) } catch (e: Exception) { org.json.JSONArray() }
                (0 until recent.length()).mapNotNull { n ->
                    val url = recent.optJSONObject(n)?.optString("url")
                    channels.indexOfFirst { idOf(it) == url }.takeIf { it >= 0 }
                }
            }
            3 -> channels.indices.filter { sportWords.containsMatchIn(channels[it].name) || sportWords.containsMatchIn(channels[it].group) }
            else -> null
        }
        if (query.isEmpty() && chosen != null) {
            if (chosen.isEmpty()) {
                rows.add("এখানে কোনো চ্যানেল নেই")
                map.add(-1)
            }
            for (i in chosen) {
                rows.add(if (sections) label(i) else "${label(i)}\n${channels[i].group}")
                map.add(i)
            }
        } else if (query.isNotEmpty()) {
            for (i in channels.indices) {
                if (channels[i].name.contains(query, ignoreCase = true)) {
                    rows.add(label(i))
                    map.add(i)
                }
            }
        } else {
            val favs = channels.indices.filter { favorites.contains(idOf(channels[it])) }
            if (favs.isNotEmpty()) {
                rows.add("▌ ★ ফেভারিট  (${favs.size})")
                map.add(-1)
                for (i in favs) {
                    rows.add(label(i))
                    map.add(i)
                }
            }
            // Sections fold like a dish box's menu: only the open ones show their channels.
            // At first only the section of the channel playing is open.
            if (sections && openGroups == null) openGroups = hashSetOf(channels.getOrNull(index)?.group.orEmpty())
            val counts = HashMap<String, Int>()
            if (sections) for (c in channels) counts[c.group] = (counts[c.group] ?: 0) + 1
            groupNames.clear()
            for ((i, channel) in channels.withIndex()) {
                if (sections && (i == 0 || channels[i - 1].group != channel.group)) {
                    val open = openGroups?.contains(channel.group) == true
                    groupNames.add(channel.group)
                    rows.add((if (open) "▾  " else "▸  ") + "${channel.group}  (${counts[channel.group]})")
                    map.add(-1000 - (groupNames.size - 1))
                }
                if (sections && openGroups?.contains(channel.group) != true) continue
                rows.add(if (sections) label(i) else "${label(i)}\n${channel.group}")
                map.add(i)
            }
        }
        rowChannel = map
        list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, rows) {
            override fun isEnabled(position: Int) = map[position] >= 0 || map[position] <= -2

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val code = map[position]
                if (code >= 0) return channelRow(code, rows[position], convertView)
                if (code <= -1000) return sectionRow(code, rows[position])
                val view = super.getView(position, null, parent) as TextView
                val header = code == -1 || code <= -1000
                view.textSize = if (code <= -1000) 16f else if (header) 14f else 15f
                view.setBackgroundColor(Color.parseColor(if (header) "#1D3557" else "#00000000"))
                if (code <= -1000) view.typeface = android.graphics.Typeface.DEFAULT_BOLD
                view.setTextColor(Color.parseColor(when {
                    header -> "#D9B56B"
                    code == -4 -> "#F5C249"
                    code <= -2 -> "#9FD3FF"
                    code == index -> "#F2D18B"
                    else -> "#FFFFFF"
                }))
                return view
            }
        }
    }

    // A channel as a card: its number, a round badge with its first letters, the name, and a second line
    // (how many links, or the programme on now). The channel playing has a gold edge.
    private class RowViews(val card: LinearLayout, val number: TextView, val badge: TextView, val name: TextView, val second: TextView, val mark: TextView)

    // A list of thousands of channels: a row that scrolls out of sight is reused for the next one.
    private fun channelRow(i: Int, label: String, old: View?): View {
        val holder = old?.tag as? RowViews
        val view = if (holder != null) old else {
            val card = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            val number = TextView(this).apply { textSize = 13f }
            card.addView(number, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT))
            val badge = TextView(this).apply {
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            card.addView(badge, LinearLayout.LayoutParams(dp(34), dp(34)))
            val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val name = TextView(this).apply { textSize = 15f; maxLines = 1 }
            val second = TextView(this).apply { textSize = 12f; maxLines = 1; setTextColor(Color.parseColor("#9FB3D1")) }
            words.addView(name)
            words.addView(second)
            card.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
            val mark = TextView(this).apply { text = "▶"; textSize = 13f; setTextColor(gold) }
            card.addView(mark)
            FrameLayout(this).apply {
                setPadding(dp(8), dp(3), dp(8), dp(3))
                addView(card)
                tag = RowViews(card, number, badge, name, second, mark)
            }
        }
        val h = view.tag as RowViews
        val channel = channels[i]
        val playing = i == index
        h.card.background = if (playing) rowPlaying else rowNormal
        h.number.text = String.format(java.util.Locale.US, "%02d", i + 1)
        h.number.setTextColor(if (playing) gold else Color.parseColor("#8A97AD"))
        h.badge.text = channel.name.split(' ').filter { it.isNotEmpty() }.let { words ->
            if (words.size >= 2 && words[1].first().isLetter()) "${words[0].first()}${words[1].first()}" else channel.name.take(2)
        }.uppercase()
        val hue = (channel.name.lowercase().hashCode() and 0xFFFF) % 360f
        h.badge.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.55f)))
        }
        val lines = label.split("\n")
        h.name.text = lines[0].substringBefore("   · ")
        h.name.setTextColor(if (playing) gold else Color.WHITE)
        val links = linksOf(channel).size
        val second = listOfNotNull(
            if (allMode && links > 1) "($links লিংক)" else null,
            lines.drop(1).joinToString(" ").trim().takeIf { it.isNotEmpty() }
        ).joinToString("  ")
        h.second.text = second
        h.second.visibility = if (second.isEmpty()) View.GONE else View.VISIBLE
        h.mark.visibility = if (playing) View.VISIBLE else View.GONE
        return view
    }

    private fun sectionIcon(name: String) = when {
        name.contains("স্পোর্টস") || name.contains("খেলা") -> "⚽"
        name.contains("কিডস") -> "🧸"
        name.contains("নিউজ") -> "📰"
        name.contains("কলকাতা") -> "🎭"
        name.contains("বাংলা") -> "📺"
        name.contains("হিন্দি") -> "🎬"
        name.contains("ইংলিশ") -> "🌐"
        name.contains("ডকুমেন্টারি") -> "🌍"
        name.contains("মিউজিক") -> "🎵"
        name.contains("ধর্মীয়") -> "🕌"
        name.contains("রেডিও") -> "📻"
        else -> "📡"
    }

    // A section as a card, like a dish box's menu: icon, name and count; the open one has a gold edge.
    private fun sectionRow(code: Int, text: String): View {
        val group = groupNames.getOrNull(-1000 - code).orEmpty()
        val open = openGroups?.contains(group) == true
        val card = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = if (open) box(Color.parseColor("#3A2E12"), 12, gold, 2) else box(Color.parseColor("#1C2B45"), 12, Color.parseColor("#2E4266"), 1)
        }
        card.addView(TextView(this).apply { this.text = sectionIcon(group); textSize = 17f })
        card.addView(TextView(this).apply {
            this.text = text.removePrefix("▾  ").removePrefix("▸  ")
            textSize = 16f
            maxLines = 1
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(if (open) gold else Color.WHITE)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        if (open) card.addView(TextView(this).apply {
            this.text = "এখন খোলা"
            textSize = 11f
            setTextColor(Color.parseColor("#1A1300"))
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = box(gold, 10)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) })
        card.addView(TextView(this).apply {
            this.text = if (open) "▼" else "▶"
            textSize = 14f
            setTextColor(if (open) gold else Color.parseColor("#9FB3D1"))
        })
        return FrameLayout(this).apply {
            setPadding(dp(8), dp(5), dp(8), dp(5))
            addView(card)
        }
    }

    private val rowNormal by lazy { box(Color.parseColor("#16233A"), 12, Color.parseColor("#26385A"), 1) }
    private val rowPlaying by lazy { box(Color.parseColor("#2A2614"), 12, gold, 2) }

    private fun askSearch() {
        val box = android.widget.EditText(this)
        box.setSingleLine()
        box.setText(filter)
        box.setSelection(box.text.length)
        android.app.AlertDialog.Builder(this)
            .setTitle("চ্যানেলের নাম")
            .setView(box)
            .setPositiveButton("খুঁজুন") { _, _ ->
                filter = box.text.toString()
                fillList()
                list.setSelection(0)
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun toggleFavorite(position: Int) {
        val channel = channels.getOrNull(position) ?: return
        val added = favorites.add(idOf(channel))
        if (!added) favorites.remove(idOf(channel))
        prefs.edit().putString("fav_urls", favorites.joinToString("\n")).apply()
        // Kept with its list, so that Home can show and open it.
        if (added) saveEntries("fav_items", entryOf(channel), null, 60) else saveEntries("fav_items", null, idOf(channel), 60)
        val at = list.selectedItemPosition
        fillList()
        if (at >= 0) list.setSelection(at)
        notice(if (added) "★ ফেভারিটে যোগ হলো: ${channel.name}" else "ফেভারিট থেকে সরানো হলো: ${channel.name}", 3000)
    }

    // ---------------------------------------------------------------- Recent, favorites, hidden

    private fun entryOf(channel: LiveScanner.Channel): JSONObject {
        val flags = JSONObject()
        for (name in flagNames) if (intent.getBooleanExtra(name, false)) flags.put(name, true)
        return JSONObject().put("name", channel.name).put("url", idOf(channel)).put("group", channel.group)
            .put("logo", channel.logo).put("res", if (channel.url == channels.getOrNull(index)?.url) shownHeight else 0).put("src", address).put("srcName", serverName).put("flags", flags)
    }

    private fun saveEntries(key: String, add: JSONObject?, removeUrl: String?, limit: Int) {
        val old = try { org.json.JSONArray(prefs.getString(key, "[]")) } catch (e: Exception) { org.json.JSONArray() }
        val out = org.json.JSONArray()
        if (add != null) out.put(add)
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            val url = item.optString("url")
            if (url == add?.optString("url") || url == removeUrl) continue
            if (out.length() >= limit) break
            out.put(item)
        }
        prefs.edit().putString(key, out.toString()).apply()
    }

    private fun rememberRecent(channel: LiveScanner.Channel) = saveEntries("recent_items", entryOf(channel), null, 12)

    // Called with each status, every 2 seconds.
    private fun notePlayback(state: String) {
        val now = SystemClock.uptimeMillis()
        when (state) {
            "playing" -> {
                if (smoothSince == 0L) smoothSince = now
                if (!rebuffered && now - smoothSince >= Config.number("recent.smoothSeconds", 20) * 1000L) markPlaying()
            }
            // Waiting again once the picture has run for a few seconds: this channel buffers.
            // A short wait right at the start is normal for internet streams such as Jatrapala's.
            "buffering", "loading" -> if (smoothSince != 0L && now - smoothSince > Config.number("recent.graceSeconds", 6) * 1000L) {
                // A stall counts once per channel start against the link playing.
                if (!rebuffered) currentLink()?.let { it.buffers++; it.lastFail = System.currentTimeMillis(); linksChanged = true }
                rebuffered = true
            }
        }
    }

    private fun markPlaying() {
        if (recentSaved) return
        // A good stretch of playback is the best proof a link works; it forgives one old failure.
        currentLink()?.let {
            it.lastOk = System.currentTimeMillis()
            if (it.fails > 0) it.fails--
            linksChanged = true
        }
        val channel = channels.getOrNull(index) ?: return
        recentSaved = true
        rememberRecent(channel)
        notice("✓ ${channel.name} সম্প্রতি দেখায় রাখা হলো", 2500)
    }

    private fun goPrevious() {
        val target = previous
        if (target < 0 || target >= channels.size || target == index) {
            notice("আগের কোনো চ্যানেল নেই", 2000)
            return
        }
        play(target)
    }

    private fun channelMenu(position: Int) {
        val channel = channels.getOrNull(position) ?: return
        val isFavorite = favorites.contains(idOf(channel))
        val options = ArrayList<Pair<String, () -> Unit>>()
        val links = linksOf(channel)
        if (allMode && links.size > 1) options.add("⇄ লিংক বেছে নিন (${links.size}টি)" to {
            if (position != index) play(position)
            chooseLink()
        })
        options.add((if (isFavorite) "★ ফেভারিট থেকে সরান" else "★ ফেভারিটে যোগ করুন") to { toggleFavorite(position) })
        options.add("চ্যানেলটি লুকান" to { hideChannel(position) })
        if (hidden.isNotEmpty()) options.add("লুকানো ${hidden.size}টি চ্যানেল ফেরত আনুন" to {
            hidden.clear()
            prefs.edit().putString("hidden_urls", "").apply()
            notice("লুকানো চ্যানেল ফেরত আসবে পরের বার তালিকা খুললে", 4000)
        })
        android.app.AlertDialog.Builder(this)
            .setTitle(channel.name)
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .show()
    }

    private fun hideChannel(position: Int) {
        val channel = channels.getOrNull(position) ?: return
        if (channels.size <= 1) return
        hidden.add(idOf(channel))
        prefs.edit().putString("hidden_urls", hidden.joinToString("\n")).apply()
        val current = channels.getOrNull(index)?.url
        channels = channels.filter { idOf(it) != idOf(channel) }
        previous = -1
        val at = channels.indexOfFirst { it.url == current }
        index = if (at >= 0) at else position.coerceAtMost(channels.size - 1)
        fillList()
        if (at < 0) play(index)
        notice("লুকানো হলো: ${channel.name}   •   চ্যানেলে OK ধরে রাখলে ফেরত আনা যায়", 4000)
    }

    private fun showList() {
        if (channels.isEmpty()) return
        // The section of the channel playing is the open one, so that the list starts on it.
        channels.getOrNull(index)?.group?.let { if (sections) openGroups = hashSetOf(it) }
        fillList()
        list.visibility = View.VISIBLE
        list.requestFocus()
        list.setSelection(rowChannel.indexOf(index).coerceAtLeast(0))
    }

    private fun hideList() {
        if (portrait()) {
            web?.requestFocus()
            return
        }
        list.visibility = View.GONE
        web?.requestFocus()
    }

    private fun step(direction: Int) {
        if (channels.isEmpty()) return
        play((index + direction + channels.size) % channels.size)
    }

    /** The frames the app's own player drew and dropped for the channel that is ending, into the 7-day counts. */
    private fun notePlayerFrames() {
        if (decoderTestGen != 0 || vlcOn) return
        exo?.videoDecoderCounters?.let {
            it.ensureUpdated()
            if (it.renderedOutputBufferCount > 0)
                PlaybackHealth.add(prefs, "exoFrames" to it.renderedOutputBufferCount.toLong(), "exoDropped" to it.droppedBufferCount.toLong())
        }
    }

    private fun play(position: Int) {
        notePlayerFrames()
        val channel = channels.getOrNull(position) ?: return
        // Another channel stops a decoder test that is running.
        decoderTestGen = 0
        if (position != index) previous = index
        index = position
        shownHeight = 0
        recentSaved = false
        smoothSince = 0L
        rebuffered = false
        // A new channel start may take its stream from its page again (once per start, so no loop).
        takenFrom.clear()
        // The info card's "শেষ সমস্যা" belongs to the channel it happened on.
        lastPictureProblem = ""
        streamIdentity = ""
        selectedAt = SystemClock.uptimeMillis()
        prefs.edit().putString(lastKey(), channel.name).apply()
        startChannel()
        announce()
    }

    /**
     * Sound plays but the picture does not (the device cannot decode this video, e.g. HEVC on many TV boxes,
     * or the picture never arrives). It counts against the link; another link of the channel is tried if
     * there is one, else the viewer is told plainly why there is only sound.
     */
    private fun noPicture(codecs: String, check: Int) {
        if (check != pictureCheck || isFinishing || isDestroyed) return
        pictureCheck++
        val p = exo
        val f = p?.videoFormat
        val detail = (if (!hasVideoTrack) "ভিডিও ট্র্যাক পাওয়া যায়নি" else codecs.ifEmpty { "?" }) +
            (if (f != null && f.width > 0) " ${f.width}×${f.height}" else "") +
            (if (videoDecoder.isNotEmpty()) " • ডিকোডার $videoDecoder" else "") +
            (if (softwareDecoders) " (সফটওয়্যার)" else "")
        android.util.Log.w("ISPTV-LIFE", "no picture: $detail")
        android.util.Log.i("ISPTV-PLAY", "no-picture")
        PlaybackHealth.add(prefs, "noPicture" to 1L)
        lastPictureProblem = detail
        val name = channels.getOrNull(index)?.name.orEmpty()
        val url = currentUrl()
        val stream = streamNow.ifEmpty { null }
        // First: the same link once more in VLC (its own decoder plays interlaced H.264 that some phones'
        // decoders take and then draw nothing for). It is remembered if a picture comes.
        if (stream != null && hasVideoTrack && vlcTriedFor != streamKey(stream)) {
            vlcTriedFor = streamKey(stream)
            notice("$name: ছবি আসছে না ($detail) — VLC প্লেয়ারে চেষ্টা হচ্ছে…", 4000)
            playVlc(stream)
            return
        }
        if (softwareDecoders) restartPlayer(false)
        pictureFallback(detail, codecs)
    }

    /** No picture with any player here: another link, Jatrapala's own page, or a plain notice. */
    private fun pictureFallback(detail: String, codecs: String) {
        val name = channels.getOrNull(index)?.name.orEmpty()
        val url = currentUrl()
        currentLink()?.let { it.fails++; it.lastFail = System.currentTimeMillis(); linksChanged = true }
        val kind = if (codecs.contains("hvc") || codecs.contains("hev") || codecs.contains("hevc", true)) "HEVC/H.265 • $detail" else detail
        if (canAutoSwitch()) {
            notice("$name: লিংক ${linkAt + 1}-এর ছবি ($kind) এই ডিভাইসে চলছে না, অন্য লিংক চেষ্টা হচ্ছে…", 4000)
            nextLink(true)
        } else if (jatra && url != null) {
            // Jatrapala: the channel's own web page has its own player; it is tried before giving up.
            notice("$name: ছবি ($kind) এই প্লেয়ারে আসছে না, চ্যানেলের নিজের পেজে চালানো হচ্ছে…", 5000)
            showPage(url)
        } else {
            notice("$name: শুধু শব্দ আসছে — এর ভিডিও ($kind) এই ডিভাইস চালাতে পারে না। অন্য কোনো লিংকও নেই।", 8000)
        }
    }

    /** What the player is doing with the picture right now, for the info card: format, size, decoder, frames. */
    private fun videoLine(): String {
        if (!nativeOn) return if (pageShown) "\nভিডিও: ওয়েবসাইটের পেজ-প্লেয়ারে চলছে (অ্যাপের প্লেয়ারে নয়)" else ""
        if (vlcOn) {
            val st = vlcStats()
            return "\nভিডিও: VLC প্লেয়ারে" + (if (vlcPicture) "" else " (ছবি এখনো আসেনি)") +
                (if (st != null) " • ডিকোড ${st.decodedVideo}, দেখানো ${st.displayedPictures}, হারানো ${st.lostPictures}" else "") +
                (if (lastPictureProblem.isNotEmpty()) "\nশেষ সমস্যা: $lastPictureProblem" else "")
        }
        val p = exo ?: return ""
        val f = p.videoFormat
        val frames = p.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount } ?: 0
        val codec = f?.codecs ?: f?.sampleMimeType ?: videoCodecs.ifEmpty { if (hasVideoTrack) "?" else "ভিডিও ট্র্যাক নেই" }
        return "\nভিডিও: $codec" + (if (f != null && f.width > 0) " ${f.width}×${f.height}" else "") +
            (if (videoDecoder.isNotEmpty()) " • ডিকোডার $videoDecoder" + (if (softwareDecoders) " (সফটওয়্যার)" else "") else "") +
            " • ফ্রেম $frames" + (if (streamIdentity.isNotEmpty()) "\n$streamIdentity" else "") +
            (if (lastPictureProblem.isNotEmpty()) "\nশেষ সমস্যা: $lastPictureProblem" else "")
    }

    /** The last "no picture" details, shown in the channel's info card (INFO / OK). */
    private var lastPictureProblem = ""

    private fun restartPlayer(softwareFirst: Boolean, ffmpegVideo: Boolean = false) {
        try { exo?.release() } catch (e: Exception) { }
        exo = null
        startNativePlayer(softwareFirst, ffmpegVideo)
    }

    private fun forgetVlc(url: String) {
        val kept = vlcEntries().filter { it.key != streamKey(url) }
        prefs.edit().putStringSet("vlc_streams", kept.map { "${it.key}|${it.value}" }.toSet()).apply()
    }

    // ---- VLC: streams whose picture the device's decoders cannot draw. ExoPlayer stays the player for
    // everything else; VLC is used only after "no picture", or for a stream that needed it before (7 days).
    private var vlcLib: org.videolan.libvlc.LibVLC? = null
    private var vlcPlayer: org.videolan.libvlc.MediaPlayer? = null
    private var vlcLayout: org.videolan.libvlc.util.VLCVideoLayout? = null
    private var vlcAttached = false
    private var vlcOn = false
    private var vlcPicture = false
    private var vlcState = "loading"
    private var vlcTriedFor = ""
    private var vlcFirstPictureAt = 0L
    private var vlcError = ""
    // The stream VLC plays now and a number raised at every VLC start. Until 2.50.1 the event listener kept the
    // address of the first stream VLC ever played (it was made once), so a later stream's success could be saved
    // under the wrong address; old timers and events are now dropped by the number.
    private var vlcUrl = ""
    private var vlcGen = 0
    // "Vout" only says VLC made its video output; a picture counts as shown once VLC's own count of displayed
    // pictures is above 0 (checked every half second after Vout).
    private var vlcVout = false
    private var forceVlc = false

    /** VLC's counts for the playing media; the media reference is released after reading. */
    private fun vlcStats(): org.videolan.libvlc.interfaces.IMedia.Stats? = try {
        val m = vlcPlayer?.media
        try { m?.stats } finally { m?.release() }
    } catch (e: Throwable) { null }

    private fun playVlc(url: String) {
        streamNow = url
        vlcUrl = url
        val gen = ++vlcGen
        pictureCheck++
        val check = pictureCheck
        try {
            val lib = vlcLib ?: org.videolan.libvlc.LibVLC(this, arrayListOf("--deinterlace=1", "--deinterlace-mode=yadif", "--stats"))
                .also { vlcLib = it }
            val mp = vlcPlayer ?: org.videolan.libvlc.MediaPlayer(lib).also { m ->
                vlcPlayer = m
                m.setEventListener { ev ->
                    val atGen = vlcGen
                    handler.post { if (atGen == vlcGen) onVlcEvent(ev, vlcUrl, atGen) }
                }
            }
            exo?.stop()
            pausePage()
            web?.visibility = View.GONE
            surface?.visibility = View.GONE
            shutter?.visibility = View.VISIBLE
            vlcLayout?.visibility = View.VISIBLE
            if (!vlcAttached) { vlcLayout?.let { mp.attachViews(it, null, false, false) }; vlcAttached = true }
            val media = org.videolan.libvlc.Media(lib, Uri.parse(url))
            // The same headers as the app's own player sends.
            if (jatra) media.addOption(":http-referrer=http://jatrapala.com/")
            media.addOption(":http-user-agent=" + browserAgent())
            media.addOption(":network-caching=1500")
            mp.media = media
            media.release()
            vlcOn = true
            nativeOn = true
            vlcPicture = false
            vlcVout = false
            vlcState = "loading"
            vlcError = ""
            pageShown = false
            selectedAt = SystemClock.uptimeMillis()
            playedOnce = false
            mp.play()
            android.util.Log.i("ISPTV-LIFE", "VLC: $url")
            if (decoderTestGen == 0) PlaybackHealth.add(prefs, "vlcStarts" to 1L)
        } catch (e: Throwable) {
            android.util.Log.w("ISPTV-LIFE", "VLC could not start", e)
            vlcFailed("VLC চালু হয়নি: ${e.javaClass.simpleName}")
            return
        }
        // No picture from VLC either within 15 seconds: the usual way on (another link, the page …).
        handler.postDelayed({
            if (gen == vlcGen && check == pictureCheck && vlcOn && !vlcPicture && decoderTestGen == 0 && !isFinishing && !isDestroyed)
                vlcFailed("VLC-তেও ছবি আসেনি")
        }, 15_000)
    }

    private fun onVlcEvent(ev: org.videolan.libvlc.MediaPlayer.Event, url: String, gen: Int) {
        if (!vlcOn || isFinishing || isDestroyed) return
        when (ev.type) {
            org.videolan.libvlc.MediaPlayer.Event.Vout -> if (ev.voutCount > 0 && !vlcVout) {
                vlcVout = true
                watchVlcPictures(url, gen)
            }
            org.videolan.libvlc.MediaPlayer.Event.Playing -> { vlcState = "playing"; playedOnce = true }
            org.videolan.libvlc.MediaPlayer.Event.Buffering ->
                vlcState = if (ev.buffering >= 100f) "playing" else if (playedOnce) "buffering" else "loading"
            org.videolan.libvlc.MediaPlayer.Event.EncounteredError -> {
                vlcError = "VLC ত্রুটি"
                if (decoderTestGen == 0) vlcFailed("VLC স্ট্রিম চালাতে পারেনি")
            }
            org.videolan.libvlc.MediaPlayer.Event.EndReached -> vlcState = "loading"
        }
    }

    /** After Vout: the picture counts as shown when VLC has displayed at least one; only then it is remembered. */
    private fun watchVlcPictures(url: String, gen: Int) {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (gen != vlcGen || !vlcOn || vlcPicture || isFinishing || isDestroyed) return
                val shown = vlcStats()?.displayedPictures ?: 0
                if (shown > 0) {
                    vlcPicture = true
                    if (vlcFirstPictureAt == 0L) vlcFirstPictureAt = SystemClock.uptimeMillis()
                    shutter?.visibility = View.GONE
                    android.util.Log.i("ISPTV-PLAY", "vlc-first-picture $shown")
                    if (decoderTestGen == 0) PlaybackHealth.add(prefs, "vlcFirst" to 1L)
                    if (decoderTestGen == 0 && url == vlcUrl) rememberVlc(url)
                } else handler.postDelayed(this, 500)
            }
        }, 300)
    }

    private fun stopVlc() {
        if (!vlcOn) return
        if (decoderTestGen == 0) vlcStats()?.let { PlaybackHealth.add(prefs, "vlcShown" to it.displayedPictures.toLong(), "vlcLost" to it.lostPictures.toLong()) }
        vlcOn = false
        vlcGen++
        try { vlcPlayer?.stop() } catch (e: Throwable) { }
        vlcLayout?.visibility = View.GONE
        surface?.visibility = View.VISIBLE
    }

    private fun vlcFailed(why: String) {
        val stream = streamNow
        stopVlc()
        if (stream.isNotEmpty()) forgetVlc(stream)
        lastPictureProblem = why
        pictureFallback(why, videoCodecs)
    }

    // ---- Decoder test (🔬): the same stream with the device's decoders, its software decoders first, and
    // VLC, 45 seconds each; what each drew is written down so it can be sent to the developer.
    private var decoderTestGen = 0
    // Ever-rising number for each test: a stopped test's timers never match a new one (in 2.48 a stop and a
    // new start both used 1, so old timers wrote extra lines into the new result).
    private var decoderTestSeq = 0
    // The stream address really playing now. For Jatrapala, currentUrl() is the channel's web page and the
    // stream is read from it; 2.48's test and FFmpeg retry used the page address by mistake.
    private var streamNow = ""
    // For a stream read from a web page: where it came from and how well its address matches the channel.
    private var streamIdentity = ""
    private val decoderTestLines = ArrayList<String>()

    private fun startDecoderTest() {
        val url = streamNow.ifEmpty { null } ?: return
        if (!nativeOn || exo == null) {
            notice("ডিকোডার পরীক্ষা শুধু অ্যাপের নিজের প্লেয়ারে চলা চ্যানেলে হয়", 4000)
            return
        }
        decoderTestGen = ++decoderTestSeq
        decoderTestLines.clear()
        val name = channels.getOrNull(index)?.name.orEmpty()
        decoderTestLines.add("ISP TV ${BuildConfigVersion.name} • ${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE}")
        decoderTestLines.add("চ্যানেল: $name")
        decoderTestLines.add("লিংক: ${streamKey(url)}")
        decoderTestStep(0, decoderTestGen, url)
    }

    private fun decoderTestStep(step: Int, gen: Int, url: String) {
        if (gen != decoderTestGen || isFinishing || isDestroyed) return
        val modes = listOf(Triple("ডিভাইসের ডিকোডার", false, false), Triple("সফটওয়্যার ডিকোডার আগে", true, false), Triple("VLC", false, true))
        if (step >= modes.size) { finishDecoderTest(url); return }
        val (label, software, ffmpeg) = modes[step]
        notice("ডিকোডার পরীক্ষা ${step + 1}/3: $label (৪৫ সেকেন্ড)…", 45_000)
        val started = SystemClock.uptimeMillis()
        if (ffmpeg) {
            // VLC step: its own counts (decoded, shown, lost pictures).
            vlcFirstPictureAt = 0L
            playVlc(url)
            handler.postDelayed({
                if (gen != decoderTestGen) return@postDelayed
                val st = vlcStats()
                decoderTestLines.add("${step + 1}. $label: " + (if (st == null) "তথ্য পাওয়া যায়নি" else
                    "ডিকোড ${st.decodedVideo}, দেখানো ${st.displayedPictures}, হারানো ${st.lostPictures}") +
                    " • প্রথম ছবি " + (if (vlcFirstPictureAt == 0L) "আসেনি" else "${(vlcFirstPictureAt - started) / 100 / 10.0} সে") +
                    (if (vlcError.isNotEmpty()) " • ত্রুটি $vlcError" else ""))
                stopVlc()
                decoderTestStep(step + 1, gen, url)
            }, 45_000)
            return
        }
        restartPlayer(software, false)
        playStream(url, keepDecoder = true)
        var firstFrameAt = 0L
        var bufferings = 0
        var error = ""
        val p = exo
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() { if (firstFrameAt == 0L) firstFrameAt = SystemClock.uptimeMillis() }
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_BUFFERING && firstFrameAt != 0L) bufferings++ }
            override fun onPlayerError(e: androidx.media3.common.PlaybackException) { error = e.errorCodeName }
        }
        p?.addListener(listener)
        handler.postDelayed({
            if (gen != decoderTestGen) return@postDelayed
            val q = exo
            val c = q?.videoDecoderCounters?.also { it.ensureUpdated() }
            val f = q?.videoFormat
            val line = "${step + 1}. $label: " + (if (c == null) "ভিডিও ডিকোডার চালু হয়নি" else
                "ফ্রেম ${c.renderedOutputBufferCount}, বাদ পড়া ${c.droppedBufferCount} (একটানা সর্বোচ্চ ${c.maxConsecutiveDroppedBufferCount})") +
                " • প্রথম ছবি " + (if (firstFrameAt == 0L) "আসেনি" else "${(firstFrameAt - started) / 100 / 10.0} সে") +
                " • বাফার $bufferings বার" +
                (if (videoDecoder.isNotEmpty()) " • ডিকোডার $videoDecoder" else "") +
                (if (f != null) " • ${f.codecs ?: f.sampleMimeType} ${f.width}×${f.height}" + (if (f.frameRate > 0) " ${f.frameRate}fps" else "") else "") +
                (if (error.isNotEmpty()) " • ত্রুটি $error" else "")
            decoderTestLines.add(line)
            q?.removeListener(listener)
            decoderTestStep(step + 1, gen, url)
        }, 45_000)
    }

    private fun finishDecoderTest(url: String) {
        decoderTestGen = 0
        val text = decoderTestLines.joinToString("\n")
        try { java.io.File(filesDir, "decoder_test.txt").appendText("\n===== " + java.util.Date() + "\n" + text + "\n") } catch (e: Exception) { }
        try {
            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("ISP TV decoder test", text))
        } catch (e: Exception) { }
        // Back to normal playing (Jatrapala: its page is read again for a fresh stream address).
        stopVlc()
        restartPlayer(false)
        currentUrl()?.let { playUrl(it) }
        android.app.AlertDialog.Builder(this)
            .setTitle("ডিকোডার পরীক্ষার ফল (কপি হয়ে গেছে)")
            .setMessage(text)
            .setPositiveButton("ঠিক আছে", null)
            .show()
    }

    // The phone's or TV's own player (ExoPlayer) plays first. If it cannot play a channel, the video page tries it.
    private fun startNativePlayer(softwareFirst: Boolean = false, ffmpegVideo: Boolean = false) {
        try {
            val http = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setUserAgent(browserAgent())
            if (jatra) http.setDefaultRequestProperties(mapOf("Referer" to "http://jatrapala.com/"))
            httpFactory = http
            // The device's own decoders first; FFmpeg only for sound formats the device cannot play.
            // (2.43.9–2.49 put Media3's ExperimentalFfmpegVideoRenderer here for pictures the device cannot
            // draw. It never worked: in Media3 it is an unfinished stub that turns every format down, and the
            // jellyfin FFmpeg library has no video decoding. 2.50 uses VLC for those streams: playVlc().)
            val renderers = DefaultRenderersFactory(this)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                // If the first video decoder cannot start (common on TV boxes), the next one is tried.
                .setEnableDecoderFallback(true)
            // Second try after "no picture": the device's software decoders before its hardware ones. Some TV
            // boxes' hardware decoders say they can play a stream but show nothing.
            if (softwareFirst) renderers.setMediaCodecSelector { mime, secure, tunneling ->
                androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
                    .sortedBy { it.hardwareAccelerated }
            }
            softwareDecoders = softwareFirst
            ffmpegDecoding = false
            // Only picture versions this device can really decode are chosen. Before, the player could pick a
            // version the TV box cannot decode (sound but no picture) even when a lighter, playable one existed.
            val selector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(this).apply {
                setParameters(buildUponParameters()
                    .setExceedRendererCapabilitiesIfNecessary(false)
                    .setExceedVideoConstraintsIfNecessary(true))
            }
            val player = ExoPlayer.Builder(this, renderers).setTrackSelector(selector)
                .setMediaSourceFactory(DefaultMediaSourceFactory(http)).build()
            surface?.let { player.setVideoSurfaceView(it) }
            player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                override fun onVideoDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                    videoDecoder = decoderName
                    android.util.Log.i("ISPTV-LIFE", "video decoder: $decoderName")
                }
            })
            player.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    // The picture size is known once the channel starts: the bar shows it once.
                    if (videoSize.height > 0 && shownHeight == 0) {
                        shownHeight = videoSize.height
                        // Home shows the picture size of the last channel: saved again now that it is known.
                        if (recentSaved) handler.post { channels.getOrNull(index)?.let { rememberRecent(it) } }
                        handler.post { if (!isFinishing && !isDestroyed && channels.isNotEmpty()) announce() }
                    }
                }

                override fun onRenderedFirstFrame() {
                    shutter?.visibility = View.GONE
                    // For the stress test's playback count (tag ISPTV-PLAY).
                    android.util.Log.i("ISPTV-PLAY", "first-frame ${SystemClock.uptimeMillis() - selectedAt}")
                    PlaybackHealth.add(prefs, "first" to 1L, "firstMs" to (SystemClock.uptimeMillis() - selectedAt))
                }

                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    attachBoost(audioSessionId)
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) {
                        playedOnce = true
                        // Sound but no picture after 8 seconds of playing: the picture cannot be shown here.
                        val check = pictureCheck
                        handler.postDelayed({
                            val p = exo ?: return@postDelayed
                            // No frame drawn at all (counted by the decoder), with or without a known video track.
                            val frames = p.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount } ?: 0
                            if (check == pictureCheck && !isFinishing && !isDestroyed && p.isPlaying && frames == 0)
                                noPicture(videoCodecs, check)
                        }, 8000)
                    }
                }

                override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                    val video = tracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                    hasVideoTrack = video.isNotEmpty()
                    if (video.isEmpty()) return
                    videoCodecs = video.flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).let { f -> f.codecs ?: f.sampleMimeType ?: "?" } } }
                        .distinct().joinToString(", ")
                    val supported = video.any { g -> (0 until g.length).any { g.isTrackSupported(it) } }
                    android.util.Log.i("ISPTV-LIFE", "video: $videoCodecs supported=$supported")
                    // The device has no decoder for any of the picture versions (for example HEVC / H.265).
                    if (!supported) {
                        val check = pictureCheck
                        handler.post { noPicture(videoCodecs, check) }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    // The decoder test writes the error down itself and goes on to its next decoder.
                    if (decoderTestGen > 0) return
                    val url = currentUrl() ?: return
                    handler.post {
                        if (isFinishing || isDestroyed) return@post
                        currentLink()?.let { it.fails++; it.lastFail = System.currentTimeMillis(); linksChanged = true }
                        // Another list's link for the same channel is tried before the video page.
                        if (canAutoSwitch()) nextLink(true)
                        // "সব চ্যানেল": a page player on a TV box is heavy and slow; the viewer moves on instead.
                        else if (allMode) notice("${channels.getOrNull(index)?.name ?: ""}: কোনো লিংক এখন চলছে না  •  ▲▼ দিয়ে অন্য চ্যানেলে যান", 6000)
                        else if (jatra && deadCode(error) != 0) {
                            // Jatrapala's own server says the stream is gone (404 …): its web page shows only the
                            // logo then, so the viewer is told plainly instead of being sent there.
                            notice("${channels.getOrNull(index)?.name ?: ""}: যাত্রাপালাতেই চ্যানেলটা এখন বন্ধ (সার্ভার ${deadCode(error)})  •  ▲▼ = অন্য চ্যানেল", 8000)
                            lastPictureProblem = "যাত্রাপালার সার্ভারে বন্ধ (${deadCode(error)})"
                        }
                        else if (jatra) showPage(url) else playInPage(url)
                    }
                }
            })
            exo = player
            attachBoost(player.audioSessionId)
        } catch (e: Exception) {
            exo = null
        }
    }

    /** The server's "not there" answer (403, 404, 410) behind a player error, or 0. */
    private fun deadCode(error: Throwable): Int {
        var e: Throwable? = error
        while (e != null) {
            if (e is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                return if (e.responseCode in listOf(403, 404, 410)) e.responseCode else 0
            e = e.cause
        }
        return 0
    }

    private fun browserAgent(): String = WebSettings.getDefaultUserAgent(this)

    // A Jatrapala channel is a page: the stream address is read from it, then played.
    // Makes quiet streams louder (about 2 times). Not every TV or phone allows it; then the sound stays normal.
    private fun attachBoost(session: Int) {
        try {
            loudness?.release()
            loudness = null
            if (session == 0) return
            val enhancer = LoudnessEnhancer(session)
            enhancer.setTargetGain(600)
            enhancer.enabled = true
            loudness = enhancer
        } catch (e: Exception) {
            loudness = null
        }
    }

    private fun refreshChannel() {
        val now = SystemClock.uptimeMillis()
        if (now - refreshedAt < 3000) return
        refreshedAt = now
        val url = currentUrl() ?: return
        autoRefreshedFor = ""
        notice("রিফ্রেশ হচ্ছে…", 2000)
        playUrl(url)
    }

    private fun typeDigit(digit: Int) {
        number = (number + digit).takeLast(4)
        notice("চ্যানেল নম্বর: $number", 1600)
        handler.removeCallbacks(jumpToNumber)
        handler.postDelayed(jumpToNumber, 1500)
    }

    // ---------------------------------------------------------------- Brightness

    private val lowestBrightness get() = if (hasTouch) 5 else 20

    private fun brightness(): Int {
        if (!hasTouch) return prefs.getInt("tv_brightness", 100)
        if (phoneBrightness >= 0) return phoneBrightness
        val system = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        return (system * 100 / 255).coerceIn(lowestBrightness, 100)
    }

    private fun setBrightness(percent: Int) {
        val value = percent.coerceIn(lowestBrightness, 100)
        if (hasTouch) phoneBrightness = value else prefs.edit().putInt("tv_brightness", value).apply()
        applyBrightness()
    }

    private fun applyBrightness() {
        if (hasTouch) {
            dimView?.visibility = View.GONE
            setScreenBrightness(phoneBrightness)
        } else {
            val value = brightness()
            dimView?.visibility = if (value >= 100) View.GONE else View.VISIBLE
            dimView?.alpha = (100 - value) / 100f
        }
    }

    private fun setScreenBrightness(percent: Int) {
        val wanted = if (percent < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else percent / 100f
        val attributes = window.attributes
        if (attributes.screenBrightness != wanted) {
            attributes.screenBrightness = wanted
            window.attributes = attributes
        }
    }

    private fun showBrightnessMode() {
        brightnessMode = true
        handler.removeCallbacks(leaveBrightnessMode)
        handler.postDelayed(leaveBrightnessMode, 5000)
        notice("☀ ব্রাইটনেস ${brightness()}%   •   ▲ ▼ কমান-বাড়ান   •   OK = শেষ", 5000)
    }

    private fun closeBrightnessMode() {
        brightnessMode = false
        handler.removeCallbacks(leaveBrightnessMode)
        notice("☀ ব্রাইটনেস ${brightness()}%", 1500)
    }

    private fun isInside(view: View?, x: Float, y: Float): Boolean {
        if (view == null || view.visibility != View.VISIBLE) return false
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        return x >= at[0] && x <= at[0] + view.width && y >= at[1] && y <= at[1] + view.height
    }

    // Swipe up = next channel, down = previous. A swipe in the left quarter of the screen changes the brightness.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) downInVideo = isInside(rightView, event.rawX, event.rawY)
        // Upright, gestures work on the picture only; sideways, when the list is closed.
        val gestures = if (portrait()) downInVideo else list.visibility != View.VISIBLE
        if (!pageMode && channels.isNotEmpty() && gestures) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    touchOnButtons = isInside(buttonsView, event.rawX, event.rawY)
                    brightnessSwipe = false
                    touchInZone = !touchOnButtons && event.rawX < window.decorView.width * 0.25f
                    if (touchInZone) brightnessAtTouch = brightness()
                }
                MotionEvent.ACTION_MOVE -> if (touchInZone && event.pointerCount == 1) {
                    val dx = event.rawX - touchStartX
                    val dy = event.rawY - touchStartY
                    if (!brightnessSwipe && Math.abs(dy) > dp(24) && Math.abs(dy) > Math.abs(dx) * 1.5f) brightnessSwipe = true
                    if (brightnessSwipe) {
                        val change = (-dy / (window.decorView.height.coerceAtLeast(1) * 0.8f) * 100).toInt()
                        setBrightness(brightnessAtTouch + change)
                        notice("☀ ব্রাইটনেস ${brightness()}%", 1500)
                    }
                }
                MotionEvent.ACTION_UP -> if (!touchOnButtons && !touchInZone) {
                    val dx = event.rawX - touchStartX
                    val dy = event.rawY - touchStartY
                    if (Math.abs(dy) > dp(70) && Math.abs(dy) > Math.abs(dx) * 1.5f) step(if (dy < 0) 1 else -1)
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun playUrl(url: String) {
        if (!jatra) {
            playStream(url)
            return
        }
        val id = ++resolveId
        selectedAt = SystemClock.uptimeMillis()
        playedOnce = false
        pausePage()
        exo?.stop()
        thread {
            val hint = channels.getOrNull(index)?.name.orEmpty()
            val candidate = LiveScanner.jatraSource(url, browserAgent(), hint)
            val source = candidate?.url
            handler.post {
                if (id != resolveId || isFinishing || isDestroyed) return@post
                // Channel identity: how well the stream's address matches the channel (never "verified").
                streamIdentity = candidate?.let { "স্ট্রিম ${it.method} থেকে • ${StreamParser.matchLabel(it.nameMatch)}" }.orEmpty()
                if (source == null) showPage(url) else {
                    // Back to the usual header (a stream taken from a page may have set its own).
                    httpFactory?.setDefaultRequestProperties(mapOf("Referer" to "http://jatrapala.com/"))
                    playStream(source)
                }
            }
        }
    }

    // The channel's own page, when its stream cannot be played here.
    private val jatraListScript = """
        (function() {
          var groups = {};
          Array.from(document.querySelectorAll('a[href]')).forEach(function(a) {
            var u;
            try { u = new URL(a.href, location.href); } catch (e) { return; }
            if (u.host !== location.host || u.pathname === location.pathname) return;
            var dir = u.pathname.replace(/\/+$/, '').replace(/[^\/]*$/, '');
            if (!/(live|channel|(^|[\/_-])tv([\/_-]|$))/i.test(dir) || /movie|series|categor|genre|country/i.test(dir)) return;
            var img = a.querySelector('img');
            if (!img && !/(live|channel)/i.test(dir)) return;
            var name = (a.getAttribute('title') || (img && img.getAttribute('alt')) || a.innerText || '').trim();
            var href = u.href.split('#')[0];
            var group = groups[dir] || (groups[dir] = { list: [], seen: {} });
            if (!group.seen[href]) { group.seen[href] = true; group.list.push([href, name.slice(0, 60)]); }
          });
          var best = [];
          Object.keys(groups).forEach(function(k) { if (groups[k].list.length > best.length) best = groups[k].list; });
          return best.length >= 3 ? best : [];
        })();
    """.trimIndent()

    private var webListTried = false
    private var httpFactory: DefaultHttpDataSource.Factory? = null

    // Put into a channel page before its player starts: notes every address whose answer is a stream list
    // (#EXTM3U / <MPD), whatever its name, so streams without ".m3u8" in the address are found too.
    private val streamHook = """
        (function() {
          if (window.__isptvHook) return; window.__isptvHook = true; window.__isptvStreams = [];
          function note(u, t) { try { if (t && (t.indexOf('#EXTM3U') === 0 || t.indexOf('<MPD') >= 0) && window.__isptvStreams.indexOf(u) < 0) window.__isptvStreams.push(u); } catch (e) {} }
          var open = XMLHttpRequest.prototype.open;
          XMLHttpRequest.prototype.open = function(m, u) { this.__u = u; return open.apply(this, arguments); };
          var send = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.send = function() { var x = this; x.addEventListener('load', function() {
            try { if (x.responseType === '' || x.responseType === 'text') note(new URL(x.__u, location.href).href, x.responseText.slice(0, 200)); } catch (e) {} });
            return send.apply(this, arguments); };
          if (window.fetch) { var f = window.fetch; window.fetch = function(r) { return f.apply(this, arguments).then(function(res) {
            try { var u = (typeof r === 'string') ? r : r.url; res.clone().text().then(function(t) { note(new URL(u, location.href).href, t.slice(0, 200)); }); } catch (e) {} return res; }); }; }
        })();
    """.trimIndent()

    // A page player shown in this screen fills the screen: the largest video (or video frame) is laid over
    // the whole page on black, as Home's page player does, instead of the website's small boxed layout.
    private val fillScript = """
        (function() {
          var best = null, area = 0;
          Array.from(document.querySelectorAll('video,iframe')).forEach(function(el) {
            var r = el.getBoundingClientRect();
            if (r.width >= 200 && r.height >= 110 && r.width * r.height > area) { best = el; area = r.width * r.height; }
          });
          if (!best) return;
          var css = { position: 'fixed', left: '0', top: '0', width: '100vw', height: '100vh', 'max-width': '100vw',
            'max-height': '100vh', margin: '0', 'object-fit': 'contain', 'z-index': '2147483647', background: '#000', border: '0' };
          Object.keys(css).forEach(function(k) { best.style.setProperty(k, css[k], 'important'); });
          for (var el = best.parentElement; el; el = el.parentElement) {
            el.style.setProperty('transform', 'none', 'important');
            el.style.setProperty('overflow', 'visible', 'important');
          }
          document.documentElement.style.setProperty('background', '#000', 'important');
          document.body.style.setProperty('overflow', 'hidden', 'important');
        })();
    """.trimIndent()

    /** While a channel page plays: install the hook, then look for a stream it found (up to 20 s). */
    private fun watchPageForStream(page: String) {
        val w = web ?: return
        var left = 20
        val poll = object : Runnable {
            override fun run() {
                if (!pageShown || pageUrl != page || isFinishing || isDestroyed) return
                val self = this
                val js = streamHook + fillScript + """;(function(){
                  var out = (window.__isptvStreams || []).slice();
                  function add(u) { if (u && /^https?:/i.test(u) && out.indexOf(u) < 0) out.push(u); }
                  function scan(doc) { try {
                    Array.from(doc.querySelectorAll('video,video source,audio source')).forEach(function(v) { add(v.currentSrc || v.src); });
                    Array.from(doc.querySelectorAll('iframe')).forEach(function(f) { try { scan(f.contentDocument); } catch (e) {} });
                  } catch (e) {} }
                  scan(document);
                  out = out.filter(function(u) { return /m3u8|mpd|\/hls\/|playlist|chunklist|manifest/i.test(u); });
                  return JSON.stringify(out);
                })()"""
                w.evaluateJavascript(js) { result ->
                    val found = try {
                        val text = org.json.JSONTokener(result ?: "\"[]\"").nextValue() as? String ?: "[]"
                        org.json.JSONArray(text).optString(0)
                    } catch (e: Exception) { "" }
                    if (found.startsWith("http")) takeStreamFromPage(found)
                    else if (--left > 0) handler.postDelayed(self, 1000)
                }
            }
        }
        handler.postDelayed(poll, 500)
    }

    /** Nothing to play: the caller's fallback, or the server's own page. */
    private fun noChannels() {
        if (callerFallback) {
            setResult(RESULT_FIRST_USER)
            finish()
        } else {
            openPage()
        }
    }

    /** Reads a Jatrapala-style channel list in the web view (where the page's own scripts run). */
    private fun jatraListFromWeb(done: (List<LiveScanner.Channel>) -> Unit) {
        val w = web ?: return done(emptyList())
        notice("$serverName: পেজ থেকে চ্যানেল তালিকা পড়া হচ্ছে…", 20_000)
        android.util.Log.w("ISPTV-LIFE", "jatra list: plain read found nothing, reading it in the web view")
        w.visibility = View.INVISIBLE
        w.loadUrl(address)
        var left = 15
        val poll = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                val self = this
                w.evaluateJavascript(jatraListScript) { result ->
                    val list = try {
                        val array = org.json.JSONArray(result ?: "[]")
                        (0 until array.length()).mapNotNull { i ->
                            val pair = array.optJSONArray(i) ?: return@mapNotNull null
                            val url = pair.optString(0)
                            val name = pair.optString(1).trim().ifEmpty { url.substringAfterLast('/').substringBefore('.').replace('-', ' ') }
                            if (url.startsWith("http")) LiveScanner.Channel("Live TV", name, url) else null
                        }
                    } catch (e: Exception) { emptyList() }
                    if (list.isNotEmpty()) {
                        android.util.Log.i("ISPTV-LIFE", "jatra list from web view: ${list.size} channels")
                        w.loadUrl("about:blank")
                        w.visibility = View.GONE
                        done(list)
                    } else if (--left > 0) {
                        handler.postDelayed(self, 1000)
                    } else {
                        w.loadUrl("about:blank")
                        done(emptyList())
                    }
                }
            }
        }
        handler.postDelayed(poll, 2000)
    }

    /** Channel pages whose stream was already taken once (if it then failed natively, the page keeps playing). */
    private val takenFrom = HashSet<String>()
    private var pageUrl = ""

    private fun takeStreamFromPage(stream: String, sent: Map<String, String> = emptyMap()) {
        if (!pageShown || isFinishing || isDestroyed || exo == null) return
        if (!takenFrom.add(pageUrl)) return
        android.util.Log.i("ISPTV-LIFE", "stream taken from page $pageUrl: $stream")
        notice("${channels.getOrNull(index)?.name.orEmpty()}: পেজ থেকে স্ট্রিম পাওয়া গেছে, টিভির নিজের প্লেয়ারে চালানো হচ্ছে", 4000)
        // The stream may want what the page sent: its address as Referer, its origin, and its cookies.
        val headers = HashMap<String, String>()
        headers["Referer"] = pageUrl
        try { java.net.URL(pageUrl).let { headers["Origin"] = "${it.protocol}://${it.host}" + if (it.port > 0) ":${it.port}" else "" } } catch (e: Exception) { }
        // What the page's player itself sent wins (Referer / Origin of an embedded player's site).
        for ((k, v) in sent) if (k.equals("Referer", true) || k.equals("Origin", true)) headers[if (k.equals("Referer", true)) "Referer" else "Origin"] = v
        android.util.Log.i("ISPTV-LIFE", "stream headers: Referer=${headers["Referer"]} Origin=${headers["Origin"]}")
        android.webkit.CookieManager.getInstance().getCookie(stream)?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        httpFactory?.setDefaultRequestProperties(headers)
        web?.loadUrl("about:blank")
        val match = StreamParser.nameMatch(channels.getOrNull(index)?.name.orEmpty(), stream)
        streamIdentity = "স্ট্রিম পেজের প্লেয়ার থেকে ধরা • ${StreamParser.matchLabel(match)}"
        android.util.Log.i("ISPTV-LIFE", "page stream identity: $match for $stream")
        playStream(stream)
    }

    private fun showPage(url: String) {
        stopVlc()
        pageUrl = url
        nativeOn = false
        pageShown = true
        webLoaded = false
        exo?.stop()
        surface?.visibility = View.GONE
        web?.visibility = View.VISIBLE
        web?.settings?.useWideViewPort = true
        web?.settings?.loadWithOverviewMode = true
        notice("${channels.getOrNull(index)?.name.orEmpty()}: অ্যাপ এই পেজ থেকে স্ট্রিম পড়তে পারেনি, ওয়েবসাইটের নিজের প্লেয়ারে চলছে", 6000)
        android.util.Log.w("ISPTV-LIFE", "page player: $url")
        lastPictureProblem = "পেজ-প্লেয়ার (অ্যাপ স্ট্রিম পড়তে পারেনি)"
        web?.loadUrl(url)
        if (jatra) watchPageForStream(url)
    }

    private fun playStream(url: String, keepDecoder: Boolean = false) {
        // A stream that needed FFmpeg before starts with it at once; any other one with the device's decoders.
        // keepDecoder: the player was just set up on purpose (the FFmpeg retry, the decoder test) and stays so.
        // Before 2.48 the FFmpeg retry was undone right here, so FFmpeg was never really tried.
        streamNow = url
        // A stream that drew its picture only in VLC before goes to VLC at once.
        if (!keepDecoder && (needsVlc(url) || forceVlc)) { playVlc(url); return }
        stopVlc()
        android.util.Log.i("ISPTV-PLAY", "start")
        PlaybackHealth.add(prefs, "starts" to 1L)
        pictureCheck++
        val check = pictureCheck
        // Not one frame drawn 12 seconds after start, whatever the player says (a decoder that draws
        // nothing can keep the player "loading" for ever, so the earlier "8 s after playing" check never ran).
        handler.postDelayed({
            val p = exo ?: return@postDelayed
            val frames = p.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount } ?: 0
            if (decoderTestGen > 0) return@postDelayed
            if (check == pictureCheck && !isFinishing && !isDestroyed && nativeOn && p.playWhenReady && hasVideoTrack && frames == 0)
                noPicture(videoCodecs, check)
        }, 12_000)
        hasVideoTrack = false
        videoCodecs = ""
        videoDecoder = ""
        pageShown = false
        selectedAt = SystemClock.uptimeMillis()
        playedOnce = false
        val player = exo
        if (player == null) {
            playInPage(url)
            return
        }
        pausePage()
        nativeOn = true
        web?.visibility = View.GONE
        surface?.visibility = View.VISIBLE
        shutter?.visibility = View.VISIBLE
        // A DASH address is named as such, in case its ending does not show it.
        val item = MediaItem.Builder().setUri(Uri.parse(url))
        if (LiveScanner.isDash(url)) item.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_MPD)
        player.setMediaItem(item.build())
        player.prepare()
        player.playWhenReady = true
    }

    private fun playInPage(url: String) {
        stopVlc()
        nativeOn = false
        pageShown = false
        exo?.stop()
        surface?.visibility = View.GONE
        shutter?.visibility = View.GONE
        web?.visibility = View.VISIBLE
        selectedAt = SystemClock.uptimeMillis()
        if (webLoaded) {
            web?.evaluateJavascript("window.playStream && playStream(${JSONObject.quote(url)})", null)
        } else {
            webLoaded = true
            val html = assets.open("live_player.html").bufferedReader().use { it.readText() }
            // The first stream is written into the page, because a page that has not loaded cannot be called.
            web?.loadDataWithBaseURL("http://isp-tv.local/", html.replace("__FIRST__", JSONObject.quote(url)),
                "text/html", "utf-8", null)
        }
    }

    private fun pausePage() {
        if (webLoaded) {
            web?.evaluateJavascript("(function(){var v=document.querySelector('video');if(v)v.pause();})()", null)
        }
    }

    private fun nativeStatus(): String {
        if (vlcOn) return vlcState
        val player = exo ?: return "loading"
        return when (player.playbackState) {
            Player.STATE_READY -> if (player.playWhenReady) "playing" else "paused"
            Player.STATE_BUFFERING -> if (playedOnce) "buffering" else "loading"
            else -> "loading"
        }
    }

    private fun announce() {
        autoRefreshedFor = ""
        stuckPageFor = ""
        fillLinkPanel()
        val channel = channels[index]
        val quality = "   •   LIVE • HLS" + if (shownHeight > 0) " • ${shownHeight}p" else ""
        val star = if (favorites.contains(idOf(channel))) "★ " else ""
        val clock = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date())
        val (now, next) = Epg.nowAndNext(channel)
        val guide = if (now == null) "" else
            "এখন চলছে: ${now.title}  (${Epg.time(now.start)}–${Epg.time(now.end)})" +
                (next?.let { "   •   পরে: ${it.title}  ${Epg.time(it.start)}" } ?: "") + "\n"
        val links = linksOf(channel)
        val linkLine = if (allMode && links.isNotEmpty()) {
            val link = links[linkAt.coerceIn(0, links.size - 1)]
            "লিংক ${linkAt + 1}/${links.size} • ${link.source}" + (if (link.ms != Long.MAX_VALUE) " • ${link.ms} ms" else "") + speedText(link) +
                (if (links.size > 1) (if (hasTouch) "   (⇄ = লিংক বদলান)" else "   (▶ = লিংক বদলান)") else "") + "\n"
        } else ""
        fullInfo = "${index + 1}/${channels.size}   $star${channel.name}\n" + guide + linkLine +
            "$serverName   •   ${channel.group}$quality   •   $clock\n" +
            "▲▼ চ্যানেল  •  ◀ লিস্ট  •  ▶ রিফ্রেশ  •  OK ধরুন: ☀  •  0: আগের চ্যানেল  •  লিস্টে OK ধরুন: ★ / লুকান"
        // A short line that covers little of the picture; the full card opens on a tap (or OK on a TV).
        val short = StringBuilder("${index + 1}  $star${channel.name}")
        now?.let { short.append("  •  ▶ ${it.title}") }
        if (allMode && links.size > 1) {
            val link = links[linkAt.coerceIn(0, links.size - 1)]
            short.append("  •  লিংক ${linkAt + 1}/${links.size}" + if (link.ms != Long.MAX_VALUE) " ${link.ms}ms" else "")
        }
        short.append(if (hasTouch) "   ⓘ" else "   ⓘ OK")
        notice(short.toString(), 2500)
        shortInfoShown = true
    }

    private fun notice(text: String, millis: Long) {
        noticeUntil = SystemClock.uptimeMillis() + millis
        shortInfoShown = false
        infoOpen = false
        message.maxLines = 3
        message.textSize = 13f
        message.text = text
        message.visibility = View.VISIBLE
    }

    private var fullInfo = ""
    private var shortInfoShown = false
    private var infoOpen = false

    /** The full card of the channel: programme, link, source, clock and the remote's keys. */
    private fun toggleInfo() {
        if (infoOpen) {
            infoOpen = false
            message.visibility = View.GONE
            return
        }
        if (fullInfo.isEmpty()) return
        shortInfoShown = false
        infoOpen = true
        message.maxLines = 16
        message.textSize = 15f
        message.text = fullInfo + videoLine()
        message.visibility = View.VISIBLE
        noticeUntil = SystemClock.uptimeMillis() + 8000
    }

    private fun showState(status: String) {
        if (inPip) return
        val waited = SystemClock.uptimeMillis() - selectedAt
        val text = when {
            status == "error" -> "এই চ্যানেলটি এই অ্যাপে চলছে না। ▲▼ = অন্য চ্যানেল"
            status == "loading" && waited > 15_000 -> "চ্যানেল লোড হচ্ছে না। ▲▼ = অন্য চ্যানেল"
            status == "buffering" && waited > 20_000 -> "বাফার হচ্ছে… সার্ভার ধীর হতে পারে"
            else -> null
        }
        if (text != null) {
            message.text = text
            message.visibility = View.VISIBLE
        } else if (SystemClock.uptimeMillis() > noticeUntil) {
            message.visibility = View.GONE
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val pressed = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        val released = event.action == KeyEvent.ACTION_UP
        val listOpen = list.visibility == View.VISIBLE
        val okKey = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        // The button that opened brightness mode is still held down; its release does nothing.
        if (okKey && ignoreOkRelease) {
            if (released) ignoreOkRelease = false
            return true
        }
        if (brightnessMode) {
            val change = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT -> 10
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT -> -10
                else -> 0
            }
            if (change != 0) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    setBrightness(brightness() + change)
                    showBrightnessMode()
                }
                return true
            }
            if (okKey || event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (released) closeBrightnessMode()
                return true
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (released) {
                if (listOpen && !portrait()) hideList()
                else if (pageMode && web?.canGoBack() == true) web?.goBack()
                else finish()
            }
            return true
        }
        // The server's own page keeps normal remote navigation.
        if (pageMode) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MENU -> {
                if (released) {
                    if (listOpen) hideList()
                    else if (event.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) showList()
                    else if (allMode && channels.getOrNull(index)?.let { linksOf(it).size } ?: 0 > 1) chooseLink()
                    else refreshChannel()
                }
                return true
            }
        }
        // A remote's channel keys change the channel even while the list is open (on a phone the list is
        // always shown, so this is also how the automatic test changes channels there).
        if (listOpen && (event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP || event.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN)) {
            if (pressed) step(if (event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP) 1 else -1)
            return true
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
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 1) {
                    ignoreOkRelease = true
                    showBrightnessMode()
                } else if (released && message.visibility == View.VISIBLE && (shortInfoShown || infoOpen)) {
                    toggleInfo()
                } else if (released) {
                    val player = exo
                    if (nativeOn && player != null) player.playWhenReady = !player.playWhenReady
                    else web?.evaluateJavascript("window.liveToggle && liveToggle()", null)
                }
                true
            }
            KeyEvent.KEYCODE_LAST_CHANNEL -> {
                if (pressed) goPrevious()
                true
            }
            KeyEvent.KEYCODE_INFO -> {
                if (pressed && channels.isNotEmpty()) { announce(); toggleInfo() }
                true
            }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                if (pressed) typeDigit(event.keyCode - KeyEvent.KEYCODE_0)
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

    // Every close of this screen is written to the log with where it came from (tag ISPTV-LIFE),
    // so that an unexpected return to Home can be traced.
    override fun finish() {
        android.util.Log.w("ISPTV-LIFE", "finish() called", Throwable("who closed the channel screen"))
        super.finish()
    }

    override fun onPause() {
        super.onPause()
        android.util.Log.i("ISPTV-LIFE", "onPause pip=$inPip finishing=$isFinishing")
    }

    // Leaving the app closes this screen, so that the app comes back on Home.
    override fun onStop() {
        android.util.Log.i("ISPTV-LIFE", "onStop finishing=$isFinishing changingConfig=$isChangingConfigurations")
        super.onStop()
        saveCheckedLinks()
        racePool?.shutdownNow()
        refresher.shutdown()
        speedFor++
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { notePlayerFrames(); stopVlc() } catch (e: Throwable) { }
        exo?.release()
        exo = null
        try { vlcPlayer?.detachViews(); vlcPlayer?.release(); vlcLib?.release() } catch (e: Throwable) { }
        vlcPlayer = null
        vlcLib = null
        try { loudness?.release() } catch (e: Exception) { }
        loudness = null
        setScreenBrightness(-1)
        web?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        web = null
        super.onDestroy()
    }
}
