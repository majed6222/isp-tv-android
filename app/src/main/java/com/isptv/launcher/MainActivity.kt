package com.isptv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private enum class Source(val key: String, val title: String, val subtitle: String, val url: String) {
        LOCAL("local", "Local ISP TV", "সরাসরি লাইভ চ্যানেল", "http://172.17.50.112"),
        JATRAPALA("jatrapala", "Jatrapala Live TV", "সরাসরি লাইভ চ্যানেল", "http://jatrapala.com/live-tv.html")
    }

    private var webView: WebView? = null
    private var playerRoot: FrameLayout? = null
    private var statusView: TextView? = null
    private var source: Source? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var loadFailed = false
    private var reloadOnStart = false

    private var coverView: TextView? = null
    private var touchControls: View? = null
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var touchStartedOnControls = false

    // Jatrapala: channel pages found on its list page, as (url, name).
    private var jatraChannels = listOf<Pair<String, String>>()
    private var jatraIndex = 0
    // True when no list was recognised: the website is then left alone for manual use.
    private var jatraFallback = false
    private var pagePoll: Runnable? = null

    // Written from WebView's background thread, read from the UI thread.
    @Volatile private var lastStreamUrl: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private val hideStatus = Runnable { statusView?.visibility = View.GONE }
    private val retryLoad = Runnable {
        val current = source
        if (current != null) webView?.loadUrl(startUrl(current))
    }

    private val prefs by lazy { getSharedPreferences("isp_tv", Context.MODE_PRIVATE) }

    // __SAVED_CHANNEL__ is replaced with the last watched channel number (0 = none).
    private val localTvScript = """
        (function() {
          if (window.__ispTvInstalled) return;
          window.__ispTvInstalled = true;
          var style = document.createElement('style');
          style.textContent = 'html,body{margin:0!important;padding:0!important;background:#000!important;overflow:hidden!important}'
            + 'video,iframe{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;max-width:100vw!important;max-height:100vh!important;object-fit:contain!important;z-index:2147483000!important;background:#000!important;border:0!important}';
          document.documentElement.appendChild(style);

          function numberOf(el) {
            var t = (el.innerText || el.value || (el.getAttribute && el.getAttribute('aria-label')) || '').trim();
            var m = /^Channel\s*(\d+)$/i.exec(t);
            return m ? parseInt(m[1], 10) : 0;
          }
          function channels() {
            var byNumber = {};
            Array.from(document.querySelectorAll('button,a,[role=button],input[type=button],div,span')).forEach(function(el) {
              var n = numberOf(el);
              if (!n || !el.getClientRects().length) return;
              if (!byNumber[n] || el.querySelectorAll('*').length < byNumber[n].querySelectorAll('*').length) byNumber[n] = el;
            });
            var nums = Object.keys(byNumber).map(Number).sort(function(a, b) { return a - b; });
            return { byNumber: byNumber, nums: nums };
          }
          function markedActive(list) {
            for (var i = 0; i < list.nums.length; i++) {
              var el = list.byNumber[list.nums[i]];
              for (var depth = 0; el && depth < 2; depth++, el = el.parentElement) {
                if (depth > 0 && numberOf(el) !== list.nums[i]) break;
                var cls = typeof el.className === 'string' ? el.className : '';
                if (/(^|[\s_-])(active|selected|current|playing)($|[\s_-])/i.test(cls)
                    || el.getAttribute('aria-pressed') === 'true') return list.nums[i];
              }
            }
            return 0;
          }

          // The app remembers the current channel itself. Page focus is not used.
          window.__ispTvCurrent = 0;
          document.addEventListener('click', function(e) {
            for (var el = e.target; el && el !== document.body; el = el.parentElement) {
              var n = numberOf(el);
              if (n) { window.__ispTvCurrent = n; return; }
            }
          }, true);

          window.__ispTvChangeChannel = function(direction) {
            var list = channels();
            if (!list.nums.length) return 0;
            var idx = list.nums.indexOf(window.__ispTvCurrent || markedActive(list));
            if (idx < 0) idx = 0;
            idx = (idx + (direction > 0 ? 1 : -1) + list.nums.length) % list.nums.length;
            var n = list.nums[idx];
            list.byNumber[n].click();
            window.__ispTvCurrent = n;
            return n;
          };

          // Wait for the buttons, restore the last channel, and start paused video.
          var saved = __SAVED_CHANNEL__;
          var restored = false;
          var tries = 0;
          var timer = setInterval(function() {
            tries++;
            if (!restored) {
              var list = channels();
              if (list.nums.length) {
                restored = true;
                if (!window.__ispTvCurrent) {
                  if (saved && list.byNumber[saved]) list.byNumber[saved].click();
                  else window.__ispTvCurrent = markedActive(list) || list.nums[0];
                }
              }
            }
            var video = document.querySelector('video');
            if (video && video.paused) {
              var p = video.play();
              if (p && p.catch) p.catch(function() {});
            }
            if (tries >= 20 || (restored && video && !video.paused)) clearInterval(timer);
          }, 500);
        })();
    """.trimIndent()

    // Finds links to channel pages: same site, grouped by folder, folder named like live/channel/tv.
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

    // Makes the largest video (or player iframe) fill the screen. Returns true once found.
    private val jatraPlayerScript = """
        (function() {
          function largest(selector) {
            var best = null, area = 0;
            Array.from(document.querySelectorAll(selector)).forEach(function(el) {
              var r = el.getBoundingClientRect();
              if (r.width >= 200 && r.height >= 110 && r.width * r.height > area) { best = el; area = r.width * r.height; }
            });
            return best;
          }
          var player = document.querySelector('[data-isptv-player]') || largest('video') || largest('iframe');
          if (!player) return false;
          player.setAttribute('data-isptv-player', '1');
          var css = { position: 'fixed', left: '0', top: '0', width: '100vw', height: '100vh', 'max-width': '100vw',
            'max-height': '100vh', margin: '0', 'object-fit': 'contain', 'z-index': '2147483647', background: '#000', border: '0' };
          Object.keys(css).forEach(function(k) { player.style.setProperty(k, css[k], 'important'); });
          for (var el = player.parentElement; el; el = el.parentElement) {
            el.style.setProperty('transform', 'none', 'important');
            el.style.setProperty('z-index', 'auto', 'important');
          }
          document.documentElement.style.setProperty('overflow', 'hidden', 'important');
          // Sites often start video muted. Keep sound on while the player is starting (20 seconds).
          // Only videos in this page or same-origin frames can be reached.
          function videos(doc) {
            var found = Array.from(doc.querySelectorAll('video'));
            Array.from(doc.querySelectorAll('iframe')).forEach(function(f) {
              try { if (f.contentDocument) found = found.concat(videos(f.contentDocument)); } catch (e) {}
            });
            return found;
          }
          function start(v) {
            if (!v.paused) return;
            var p = v.play();
            if (p && p.catch) p.catch(function() {});
          }
          function soundOn() {
            var all = videos(document);
            // With several videos, only the main one is unmuted so that sounds do not overlap.
            var main = all.indexOf(player) >= 0 ? player : all.sort(function(a, b) {
              return b.clientWidth * b.clientHeight - a.clientWidth * a.clientHeight;
            })[0];
            if (!main) return;
            if (main.muted) main.muted = false;
            if (main.volume < 1) main.volume = 1;
            start(main);
          }
          soundOn();
          if (!window.__ispTvSoundTimer) {
            var ticks = 0;
            window.__ispTvSoundTimer = setInterval(function() {
              soundOn();
              if (++ticks >= 40) clearInterval(window.__ispTvSoundTimer);
            }, 500);
          }
          return true;
        })();
    """.trimIndent()

    // Page structure for troubleshooting. Query strings are removed so tokens are not copied.
    private val pageReportScript = """
        (function() {
          function clean(value) { return String(value || '').split('?')[0].split('#')[0]; }
          function pick(selector, limit, map) { return Array.from(document.querySelectorAll(selector)).slice(0, limit).map(map); }
          return {
            page: clean(location.href),
            videos: pick('video', 5, function(v) {
              return clean(v.currentSrc || v.src) + ' muted=' + v.muted + ' volume=' + v.volume + ' paused=' + v.paused
                + ' audioBytes=' + (v.webkitAudioDecodedByteCount === undefined ? '?' : v.webkitAudioDecodedByteCount);
            }),
            iframes: pick('iframe', 8, function(f) { return clean(f.src); }),
            linkCount: document.querySelectorAll('a[href]').length,
            links: pick('a[href]', 60, function(a) {
              return clean(a.href) + (a.querySelector('img') ? ' [img]' : '') + ' ' + String(a.className || '').slice(0, 40);
            }),
            buttons: pick('button,[onclick]', 20, function(b) {
              return b.tagName + ' ' + String(b.className || '').slice(0, 40) + ' ' + (b.innerText || '').trim().slice(0, 30);
            })
          };
        })();
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHome()
        // Go straight to the last used source. Back returns to Home.
        val last = Source.values().firstOrNull { it.key == prefs.getString("last_source", null) }
        if (last != null) openSource(last)
    }

    // ---------------------------------------------------------------- Home

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun rounded(fill: Int, stroke: Int, strokeDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(18).toFloat()
        setStroke(dp(strokeDp), stroke)
    }

    private fun showHome() {
        exitImmersiveMode()
        val compact = resources.configuration.screenHeightDp < 480
        val home = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(48), dp(if (compact) 8 else 24), dp(48), dp(if (compact) 8 else 24))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#0B1118"), Color.parseColor("#14263A"))
            )
        }
        if (!compact) {
            home.addView(ImageView(this).apply { setImageResource(R.drawable.ic_launcher) },
                LinearLayout.LayoutParams(dp(72), dp(72)))
        }
        home.addView(label("ISP TV", 36f, Color.WHITE, true))
        home.addView(label("কোন সার্ভার দেখবেন?", 16f, Color.parseColor("#9FB3C8")))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            setPadding(0, dp(if (compact) 14 else 28), 0, dp(if (compact) 12 else 24))
        }
        home.clipChildren = false
        val last = prefs.getString("last_source", null)
        var focusTarget: View? = null
        for (item in Source.values()) {
            val card = sourceCard(item)
            row.addView(card, LinearLayout.LayoutParams(0, dp(if (compact) 130 else 160), 1f).apply {
                setMargins(dp(14), 0, dp(14), 0)
            })
            if (focusTarget == null || item.key == last) focusTarget = card
        }
        home.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        home.addView(label("কার্ডে চাপুন বা রিমোটে ◀ ▶ ও OK   •   v1.5", 14f, Color.parseColor("#71869B")))
        setContentView(home)
        focusTarget?.requestFocus()
    }

    private fun sourceCard(item: Source): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(16), dp(16), dp(16))
            isFocusable = true
            isClickable = true
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused),
                    rounded(Color.parseColor("#1D6FB8"), Color.WHITE, 3))
                addState(intArrayOf(),
                    rounded(Color.parseColor("#1A2836"), Color.parseColor("#2E4155"), 1))
            }
            setOnClickListener { openSource(item) }
            setOnFocusChangeListener { view, focused ->
                val scale = if (focused) 1.06f else 1f
                view.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            }
        }
        card.addView(label("▶", 28f, Color.WHITE))
        card.addView(label(item.title, 22f, Color.WHITE, true))
        card.addView(label(item.subtitle, 14f, Color.parseColor("#C9D6E2")))
        return card
    }

    // ---------------------------------------------------------------- Player

    private fun openSource(item: Source) {
        closePlayer()
        source = item
        lastStreamUrl = null
        loadFailed = false
        jatraChannels = emptyList()
        jatraIndex = 0
        jatraFallback = false
        prefs.edit().putString("last_source", item.key).apply()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            allowFileAccess = false
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                root.addView(view, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                enterImmersiveMode()
            }

            override fun onHideCustomView() {
                hideCustomView()
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (url == "about:blank") return
                loadFailed = false
                cancelPagePoll()
                if (item == Source.JATRAPALA && !jatraFallback) showCover("চ্যানেল চালু হচ্ছে…")
                showStatus("${item.title} চালু হচ্ছে…", 0)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (url == "about:blank" || loadFailed) return
                if (item == Source.LOCAL) {
                    val saved = prefs.getInt("last_channel", 0)
                    view?.evaluateJavascript(localTvScript.replace("__SAVED_CHANNEL__", saved.toString()), null)
                }
                view?.requestFocus()
                if (item == Source.JATRAPALA) {
                    if (jatraChannels.isNotEmpty()) showJatraPlayer() else if (!jatraFallback) findJatraChannels()
                } else {
                    showStatus(item.title, 1500)
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame != true) return
                loadFailed = true
                cancelPagePoll()
                coverView?.visibility = View.GONE
                showStatus("সংযোগ পাওয়া যাচ্ছে না। ৫ সেকেন্ড পর আবার চেষ্টা হবে…\nBack = Home", 0)
                handler.removeCallbacks(retryLoad)
                handler.postDelayed(retryLoad, 5000)
            }

            // Only observes requests, to find the stream link for a future native player.
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val path = request?.url?.path?.lowercase() ?: return null
                if (path.endsWith(".m3u8") || path.endsWith(".mpd")) {
                    lastStreamUrl = request.url.toString()
                }
                return null
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                closePlayer()
                showHome()
                return true
            }
        }

        root.addView(web, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // Hides the website while Jatrapala's first channel is being opened.
        val cover = label("", 22f, Color.WHITE).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        root.addView(cover, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val controls = buildTouchControls()
        root.addView(controls, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL
        ).apply { marginEnd = dp(24) })
        coverView = cover
        touchControls = controls

        val status = label("", 20f, Color.WHITE).apply {
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = rounded(Color.parseColor("#CC000000"), Color.parseColor("#55FFFFFF"), 1)
            visibility = View.GONE
            elevation = dp(8).toFloat()
        }
        root.addView(status, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dp(24) })

        webView = web
        playerRoot = root
        statusView = status
        setContentView(root)
        enterImmersiveMode()
        web.loadUrl(item.url)
        web.requestFocus()
    }

    /** millis = 0 keeps the message until the next one. */
    private fun showStatus(message: String, millis: Long) {
        val view = statusView ?: return
        handler.removeCallbacks(hideStatus)
        view.text = message
        view.visibility = View.VISIBLE
        view.bringToFront()
        if (millis > 0) handler.postDelayed(hideStatus, millis)
    }

    private fun hideCustomView() {
        val view = customView ?: return
        playerRoot?.removeView(view)
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView?.requestFocus()
    }

    private fun closePlayer() {
        handler.removeCallbacksAndMessages(null)
        hideCustomView()
        webView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.stopLoading()
            it.destroy()
        }
        webView = null
        pagePoll = null
        coverView = null
        touchControls = null
        playerRoot = null
        statusView = null
        source = null
        reloadOnStart = false
    }

    private fun changeChannel(direction: Int) {
        if (source == Source.JATRAPALA) {
            if (jatraChannels.size < 2) {
                showStatus("চ্যানেল তালিকা পাওয়া যায়নি", 2000)
                return
            }
            openJatraChannel((jatraIndex + direction + jatraChannels.size) % jatraChannels.size)
            return
        }
        webView?.evaluateJavascript(
            "window.__ispTvChangeChannel ? window.__ispTvChangeChannel($direction) : 0"
        ) { result ->
            val number = result?.toIntOrNull() ?: 0
            if (number > 0) {
                prefs.edit().putInt("last_channel", number).apply()
                showStatus("Channel $number", 2000)
            } else {
                showStatus("চ্যানেল বোতাম পাওয়া যায়নি", 2000)
            }
        }
    }

    private fun startUrl(item: Source): String =
        if (item == Source.JATRAPALA) jatraChannels.getOrNull(jatraIndex)?.first ?: item.url else item.url

    private fun showCover(message: String) {
        coverView?.text = message
        coverView?.visibility = View.VISIBLE
    }

    private fun cancelPagePoll() {
        pagePoll?.let { handler.removeCallbacks(it) }
        pagePoll = null
    }

    /** Runs a script once a second until done() accepts its result or the tries run out. */
    private fun pollPage(script: String, tries: Int, done: (String) -> Boolean, failed: () -> Unit) {
        cancelPagePoll()
        var left = tries
        val poll = object : Runnable {
            override fun run() {
                val self: Runnable = this
                webView?.evaluateJavascript(script) { result ->
                    // Ignore answers that arrive after the page or player changed.
                    if (pagePoll === self) {
                        left--
                        if (done(result ?: "null")) {
                            pagePoll = null
                        } else if (left > 0) {
                            handler.postDelayed(self, 1000)
                        } else {
                            pagePoll = null
                            failed()
                        }
                    }
                }
            }
        }
        pagePoll = poll
        handler.post(poll)
    }

    private fun parseChannels(json: String): List<Pair<String, String>> = try {
        val array = JSONArray(json)
        List(array.length()) { i -> array.getJSONArray(i).getString(0) to array.getJSONArray(i).getString(1) }
    } catch (e: Exception) {
        emptyList()
    }

    private fun findJatraChannels() {
        pollPage(jatraListScript, 12, { result ->
            val found = parseChannels(result)
            if (found.isNotEmpty()) {
                jatraChannels = found
                val saved = prefs.getString("last_jatra_url", null)
                openJatraChannel(found.indexOfFirst { it.first == saved }.coerceAtLeast(0))
            }
            found.isNotEmpty()
        }, {
            // Fall back to the normal website so it can still be used.
            jatraFallback = true
            coverView?.visibility = View.GONE
            webView?.requestFocus()
            showStatus("চ্যানেল তালিকা শনাক্ত হয়নি। Menu বা ⓘ চেপে পেজের তথ্য কপি করুন।", 8000)
        })
    }

    private fun openJatraChannel(index: Int) {
        val channel = jatraChannels.getOrNull(index) ?: return
        jatraIndex = index
        prefs.edit().putString("last_jatra_url", channel.first).apply()
        cancelPagePoll()
        handler.removeCallbacks(retryLoad)
        showCover("চ্যানেল চালু হচ্ছে…")
        webView?.loadUrl(channel.first)
    }

    private fun showJatraPlayer() {
        var found = 0
        // Applied a few times because players are often rebuilt after the page loads.
        pollPage(jatraPlayerScript, 15, { result ->
            if (result == "true") {
                if (found == 0) {
                    coverView?.visibility = View.GONE
                    val name = jatraChannels.getOrNull(jatraIndex)?.second.orEmpty()
                    showStatus("${jatraIndex + 1}/${jatraChannels.size}  $name", 2500)
                }
                found++
            }
            found >= 5
        }, {
            if (found == 0) {
                coverView?.visibility = View.GONE
                showStatus("ভিডিও প্লেয়ার শনাক্ত হয়নি", 4000)
            }
        })
    }

    private fun channelsAvailable(): Boolean =
        source == Source.LOCAL || (source == Source.JATRAPALA && jatraChannels.size >= 2)

    private fun showPageInfo() {
        val web = webView ?: return
        web.evaluateJavascript(pageReportScript) { result ->
            val page = try { JSONObject(result ?: "{}").toString(2) } catch (e: Exception) { "{}" }
            val report = "ISP TV 1.5\nsource: ${source?.key}\nchannels found: ${jatraChannels.size}\n" +
                "stream: ${lastStreamUrl?.substringBefore('?') ?: "-"}\n$page"
            if (!isFinishing && webView === web) {
                AlertDialog.Builder(this)
                    .setTitle("পেজের তথ্য")
                    .setMessage(report)
                    .setPositiveButton("কপি করুন") { _, _ ->
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("ISP TV", report))
                        Toast.makeText(this, "কপি হয়েছে", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("বন্ধ", null)
                    .show()
            }
        }
    }

    // ---------------------------------------------------------------- Touch (phones)

    private val hideTouchControls = Runnable { touchControls?.visibility = View.GONE }

    private fun buildTouchControls(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            elevation = dp(10).toFloat()
        }
        fun add(text: String, action: () -> Unit) {
            val button = label(text, 18f, Color.WHITE, true).apply {
                background = rounded(Color.parseColor("#B3000000"), Color.parseColor("#88FFFFFF"), 1)
                isClickable = true
                isFocusable = false
                setOnClickListener { action() }
            }
            column.addView(button, LinearLayout.LayoutParams(dp(72), dp(52)).apply { setMargins(0, dp(5), 0, dp(5)) })
        }
        add("CH ▲") { changeChannel(1) }
        add("CH ▼") { changeChannel(-1) }
        add("⌂") {
            closePlayer()
            showHome()
        }
        add("ⓘ") { showPageInfo() }
        return column
    }

    private fun revealTouchControls() {
        val controls = touchControls ?: return
        controls.visibility = View.VISIBLE
        controls.bringToFront()
        handler.removeCallbacks(hideTouchControls)
        handler.postDelayed(hideTouchControls, 4000)
    }

    private fun isInside(view: View?, x: Float, y: Float): Boolean {
        if (view == null || view.visibility != View.VISIBLE) return false
        val position = IntArray(2)
        view.getLocationOnScreen(position)
        return x >= position[0] && x <= position[0] + view.width && y >= position[1] && y <= position[1] + view.height
    }

    // A tap shows the buttons. Swipe up = next channel, swipe down = previous channel.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (webView != null) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                touchStartX = event.rawX
                touchStartY = event.rawY
                touchStartedOnControls = isInside(touchControls, event.rawX, event.rawY)
                revealTouchControls()
            } else if (event.actionMasked == MotionEvent.ACTION_UP && !touchStartedOnControls && channelsAvailable()) {
                val dx = event.rawX - touchStartX
                val dy = event.rawY - touchStartY
                if (Math.abs(dy) > dp(70) && Math.abs(dy) > Math.abs(dx) * 1.5f) {
                    changeChannel(if (dy < 0) 1 else -1)
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    // Saves a channel the user picked on the page with OK.
    private val saveCurrentChannel = Runnable {
        webView?.evaluateJavascript("window.__ispTvCurrent || 0") { result ->
            val number = result?.toIntOrNull() ?: 0
            if (number > 0) prefs.edit().putInt("last_channel", number).apply()
        }
    }

    // ---------------------------------------------------------------- Remote

    // Keys are handled here so that WebView cannot take them first.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (webView == null) return super.dispatchKeyEvent(event)
        val firstPress = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0

        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (customView != null) {
                    hideCustomView()
                } else {
                    closePlayer()
                    showHome()
                }
            }
            return true
        }

        if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_INFO) {
            if (firstPress) showPageInfo()
            return true
        }

        // Without a channel list the website keeps normal remote navigation.
        if (channelsAvailable()) {
            val direction = when (event.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP -> 1
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_DOWN -> -1
                else -> 0
            }
            if (direction != 0) {
                if (firstPress) changeChannel(direction)
                return true
            }
            if (source == Source.LOCAL && event.action == KeyEvent.ACTION_UP &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
                handler.removeCallbacks(saveCurrentChannel)
                handler.postDelayed(saveCurrentChannel, 500)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------- Lifecycle

    override fun onStart() {
        super.onStart()
        val current = source
        if (reloadOnStart && current != null) {
            reloadOnStart = false
            webView?.onResume()
            webView?.loadUrl(startUrl(current))
        }
    }

    // Stop the stream in the background; reload at the live position on return.
    override fun onStop() {
        if (webView != null) {
            handler.removeCallbacksAndMessages(null)
            hideCustomView()
            webView?.loadUrl("about:blank")
            webView?.onPause()
            reloadOnStart = true
        }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && webView != null) enterImmersiveMode()
    }

    @Suppress("DEPRECATION")
    private fun enterImmersiveMode() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }

    @Suppress("DEPRECATION")
    private fun exitImmersiveMode() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
    }

    override fun onDestroy() {
        closePlayer()
        super.onDestroy()
    }
}
