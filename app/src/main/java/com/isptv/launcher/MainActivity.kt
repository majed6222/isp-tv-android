package com.isptv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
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
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextClock
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast
import java.util.Calendar
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private enum class Source(val key: String, val title: String, val subtitle: String, val url: String) {
        LOCAL("local", "Local ISP TV", "সরাসরি লাইভ চ্যানেল", "http://172.17.50.112"),
        JATRAPALA("jatrapala", "Jatrapala Live TV", "সরাসরি লাইভ চ্যানেল", "http://jatrapala.com/live-tv.html"),
        // Opens its own screen, see YouTubeActivity.
        YOUTUBE("youtube", "YouTube Live", "বাংলা নিউজ ও স্পোর্টস", "")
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
    // Jatrapala watchdog: when channels stop starting, the player is rebuilt, like going Home and back.
    // Time of the first channel change since a channel last played (0 = playing), and changes since then.
    private var jatraDeadSince = 0L
    private var jatraDeadSwitches = 0
    // The channel already refreshed once, so that a channel that is off air cannot cause a loop.
    private var jatraRecoveredUrl: String? = null
    private val jatraWatchdog = Runnable { recoverJatra() }
    private val jatraHealth = object : Runnable {
        override fun run() {
            val web = webView ?: return
            handler.postDelayed(this, 3000)
            web.evaluateJavascript(jatraHealthScript) { result ->
                if (webView === web && (result == "\"ok\"" || result == "\"frame\"")) {
                    stopJatraWatch()
                    // Kept as watched only if it is still playing half a minute later.
                    val playing = jatraIndex
                    handler.postDelayed({
                        if (webView === web && source == Source.JATRAPALA && jatraIndex == playing) {
                            web.evaluateJavascript(jatraHealthScript) { again ->
                                if (webView === web && jatraIndex == playing && (again == "\"ok\"" || again == "\"frame\"")) rememberJatra()
                            }
                        }
                    }, 30_000)
                    jatraDeadSince = 0L
                    jatraDeadSwitches = 0
                    jatraRecoveredUrl = null
                }
            }
        }
    }
    // True once the current Jatrapala page's player has been shown.
    private var jatraShown = false
    // Checks in a row that found the same player.
    private var jatraStable = 0

    // Local portal: guards against one remote press arriving twice. The log helps troubleshooting.
    private var lastLocalChange = 0L
    private var lastRefresh = 0L
    private var jatraPageUntil = 0L
    private var localPageUntil = 0L

    // Brightness. Touch devices change this app's screen brightness. Without touch (TV) the picture
    // is dimmed with a black layer, because an app usually cannot change a TV's backlight.
    // Some TV boxes also report a touchscreen, so TV devices are excluded.
    private val hasTouch by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
            && !packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
    private var dimView: View? = null
    // -1 = not changed, so the phone's own setting applies. Kept only while the app is open.
    private var phoneBrightness = -1
    private var brightnessMode = false
    private var ignoreOkRelease = false
    private var brightnessSwipe = false
    private var touchInBrightnessZone = false
    private var brightnessAtTouch = 100
    private val leaveBrightnessMode = Runnable { brightnessMode = false }
    private val remoteLog = ArrayDeque<String>()

    // BDIX live TV servers found on the current network, shown below the three main cards.
    private val playlistsAddress = "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/playlists.json"
    private var phoneGrid: LinearLayout? = null
    private val bdixListAddress =
        "https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/bdix_live.txt"
    private var liveInfo: TextView? = null
    private var netView: TextView? = null
    // Recent and favourite channels as Home last showed them; Home is drawn again when they change.
    private var homeShown = ""
    private var liveTitle: TextView? = null
    private var liveRow: LinearLayout? = null
    private var scanRun = 0
    private var scannedAt = 0L
    @Volatile private var onScreen = true
    private var scannedKey = ""

    // Home header.
    private var englishDateView: TextView? = null
    private var banglaDateView: TextView? = null
    private var weatherView: TextView? = null
    private var weatherRequest = 0
    private var weatherBusy = false
    private val homeHandler = Handler(Looper.getMainLooper())
    private val homeTick = object : Runnable {
        override fun run() {
            if (webView != null) return
            updateDates()
            updateWeather()
            homeHandler.postDelayed(this, 60_000)
        }
    }

    private class Channel(val id: String, val number: Int, val name: String)

    private var channelPanel: View? = null
    private var panelChannels = listOf<Channel>()
    private var panelCategories = listOf<String>()
    private var panelCategory = 0
    private var panelShown = listOf<Channel>()
    private var panelList: ListView? = null
    private var panelHeader: TextView? = null

    // Written from WebView's background thread, read from the UI thread.
    @Volatile private var lastStreamUrl: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private val hideStatus = Runnable { statusView?.visibility = View.GONE }
    private val retryLoad = Runnable {
        val current = source
        if (current != null) webView?.loadUrl(startUrl(current))
    }

    // Temporary, until the two-channel jump is confirmed fixed on the TV.
    private val localReport = Runnable {
        webView?.evaluateJavascript("window.__ispTvReport ? window.__ispTvReport() : ''") { result ->
            val text = result?.trim('"').orEmpty()
            if (source == Source.LOCAL && text.isNotEmpty()) {
                remember(text)
                if (text.startsWith("problem")) showStatus("পরীক্ষার তথ্য (ছবি তুলুন)\n$text", 12000)
            }
        }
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

          // The visible text is tried first. textContent is only a second chance, for a button that is
          // hidden for a while; by itself it also includes hidden words, which would stop the match.
          function numberOf(el) {
            var texts = [el.innerText, el.value, el.getAttribute && el.getAttribute('aria-label'), el.textContent];
            for (var i = 0; i < texts.length; i++) {
              var m = /^Channel\s*(\d+)$/i.exec(String(texts[i] || '').trim());
              if (m) return parseInt(m[1], 10);
            }
            return 0;
          }
          // Every channel button seen so far. The page can hide or relabel one for a while,
          // and it must not drop out of the order, or the next press jumps over it.
          var known = {};
          function shown(el) {
            return el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden';
          }
          function channels() {
            var byNumber = {};
            Array.from(document.querySelectorAll('button,a,[role=button],input[type=button],div,span')).forEach(function(el) {
              var n = numberOf(el);
              if (!n) return;
              var old = byNumber[n];
              if (!old || (shown(el) && !shown(old))
                  || (shown(el) === shown(old) && el.querySelectorAll('*').length < old.querySelectorAll('*').length)) byNumber[n] = el;
            });
            Object.keys(byNumber).forEach(function(n) { known[n] = byNumber[n]; });
            // A remembered button is reused while it is on the page and has not become another channel.
            Object.keys(known).forEach(function(n) {
              if (byNumber[n]) return;
              var el = known[n], now = numberOf(el);
              if (el.isConnected && (!now || now === Number(n))) byNumber[n] = el;
            });
            var nums = Object.keys(known).map(Number).sort(function(a, b) { return a - b; });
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
          window.__ispTvClicks = [];
          var lastChange = '';
          var lastTarget = 0;
          var lastProblem = false;
          // For troubleshooting: every channel click since the press, including clicks made by the page itself.
          window.__ispTvReport = function() {
            var list = channels();
            var other = window.__ispTvClicks.some(function(c) { return parseInt(c, 10) !== lastTarget; });
            return (lastProblem || other ? 'problem | ' : '') + lastChange + ' | click: ' + window.__ispTvClicks.join(',')
              + ' | page active: ' + (markedActive(list) || '?')
              + ' | list(' + list.nums.length + '): ' + list.nums.slice(0, 12).join(',');
          };
          document.addEventListener('click', function(e) {
            for (var el = e.target; el && el !== document.body; el = el.parentElement) {
              var n = numberOf(el);
              if (n) {
                window.__ispTvCurrent = n;
                window.__ispTvClicks.push(n + (e.isTrusted ? '(touch)' : ''));
                return;
              }
            }
          }, true);

          window.__ispTvList = function() { return channels().nums; };
          window.__ispTvSelect = function(n) {
            var list = channels();
            if (!list.byNumber[n]) return 0;
            list.byNumber[n].click();
            window.__ispTvCurrent = n;
            return n;
          };

          window.__ispTvChangeChannel = function(direction) {
            var list = channels();
            var count = list.nums.length;
            if (!count) return 0;
            var step = direction > 0 ? 1 : -1;
            var from = window.__ispTvCurrent || markedActive(list) || list.nums[0];
            var idx = Math.max(list.nums.indexOf(from), 0);
            var missing = [];
            for (var i = 0; i < count; i++) {
              idx = (idx + step + count) % count;
              var n = list.nums[idx], el = list.byNumber[n];
              if (!el) { missing.push(n); continue; }
              lastTarget = n;
              lastProblem = missing.length > 0;
              lastChange = from + ' > ' + n + (shown(el) ? '' : ' (hidden button)')
                + (numberOf(el) === n ? '' : ' (changed text)') + (missing.length ? ' | missing: ' + missing.join(',') : '');
              window.__ispTvClicks = [];
              el.click();
              window.__ispTvCurrent = n;
              return n;
            }
            return 0;
          };

          // Wait for the buttons, restore the last channel, and start paused video.
          var saved = __SAVED_CHANNEL__;
          var restored = false;
          var tries = 0;
          // Keeps the list of buttons up to date while the page is open.
          setInterval(channels, 3000);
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
          // While the page is still loading, only a large video-shaped frame counts, so that adverts are not picked.
          function earlyFrame() {
            var f = largest('iframe');
            if (!f) return null;
            var r = f.getBoundingClientRect();
            return r.width >= window.innerWidth * 0.45 && r.width / r.height >= 1.2 && r.width / r.height <= 2.5 ? f : null;
          }
          var player = document.querySelector('[data-isptv-player]') || largest('video')
            || (__PAGE_DONE__ ? largest('iframe') : earlyFrame());
          if (!player) return 0;
          var seenBefore = player.hasAttribute('data-isptv-player');
          function fill(target) {
            target.setAttribute('data-isptv-player', '1');
            var css = { position: 'fixed', left: '0', top: '0', width: '100vw', height: '100vh', 'max-width': '100vw',
              'max-height': '100vh', margin: '0', 'object-fit': 'contain', 'z-index': '2147483647', background: '#000',
              border: '0', visibility: 'visible', opacity: '1' };
            Object.keys(css).forEach(function(k) { target.style.setProperty(k, css[k], 'important'); });
            for (var el = target.parentElement; el; el = el.parentElement) {
              el.style.setProperty('transform', 'none', 'important');
              el.style.setProperty('z-index', 'auto', 'important');
            }
            document.documentElement.style.setProperty('overflow', 'hidden', 'important');
          }
          fill(player);
          // Everything except the player stays invisible, even while the site rebuilds it.
          if (!document.getElementById('isptv-hide')) {
            var hide = document.createElement('style');
            hide.id = 'isptv-hide';
            hide.textContent = 'html,body{background:#000!important}body *{visibility:hidden!important}'
              + 'body [data-isptv-player]{visibility:visible!important}';
            document.documentElement.appendChild(hide);
          }
          // A replacement video is made full screen at once.
          if (!window.__ispTvObserver) {
            window.__ispTvObserver = new MutationObserver(function() {
              if (document.querySelector('[data-isptv-player]')) return;
              var video = largest('video');
              if (video) fill(video);
            });
            window.__ispTvObserver.observe(document.documentElement, { childList: true, subtree: true });
          }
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
          // Makes a quiet stream louder. Only "blob:" sources are connected, because Web Audio
          // silences a source that it is not allowed to read.
          function boost(v) {
            if (v.__ispTvBoost === 'on') return;
            if ((v.currentSrc || '').indexOf('blob:') !== 0 || v.mediaKeys) {
              v.__ispTvBoost = 'not possible for this source';
              return;
            }
            if (v.paused || v.readyState < 3) return;
            try {
              var win = v.ownerDocument.defaultView;
              var AudioClass = win.AudioContext || win.webkitAudioContext;
              var context = win.__ispTvAudio || (win.__ispTvAudio = new AudioClass());
              // Connect only to a running context, otherwise the sound would stop.
              if (context.state !== 'running') { context.resume(); v.__ispTvBoost = 'waiting'; return; }
              var input = context.createMediaElementSource(v);
              var gain = context.createGain();
              gain.gain.value = 2.0;
              // The limiter reduces distortion in loud parts.
              var limiter = context.createDynamicsCompressor();
              limiter.threshold.value = -6;
              limiter.knee.value = 4;
              limiter.ratio.value = 12;
              limiter.attack.value = 0.003;
              limiter.release.value = 0.25;
              input.connect(gain);
              gain.connect(limiter);
              limiter.connect(context.destination);
              v.addEventListener('playing', function() { context.resume(); });
              v.__ispTvBoost = 'on';
            } catch (e) {
              v.__ispTvBoost = 'failed ' + e.name;
            }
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
            boost(main);
          }
          soundOn();
          if (!window.__ispTvSoundTimer) {
            var ticks = 0;
            window.__ispTvSoundTimer = setInterval(function() {
              soundOn();
              if (++ticks >= 40) clearInterval(window.__ispTvSoundTimer);
            }, 500);
          }
          // 0 = nothing yet or a new player, 1 = same player as last time, 2 = its video is playing.
          // A playing video counts at once, also when it is inside a frame of the same site.
          var own = [];
          if (player.tagName === 'VIDEO') own = [player];
          else { try { if (player.contentDocument) own = videos(player.contentDocument); } catch (e) {} }
          if (own.some(function(v) { return !v.paused && v.readyState >= 3 && v.currentTime > 0; })) return 2;
          return seenBefore ? 1 : 0;
        })();
    """.trimIndent()

    // "ok" = a video of the new page is playing; "frame" = the player is in a frame that cannot be
    // checked; "no" = nothing is playing yet, or the previous page is still there.
    private val jatraHealthScript = """
        (function() {
          if (window.__ispTvOld) return 'no';
          function videos(doc) {
            var found = Array.from(doc.querySelectorAll('video'));
            Array.from(doc.querySelectorAll('iframe')).forEach(function(f) {
              try { if (f.contentDocument) found = found.concat(videos(f.contentDocument)); } catch (e) {}
            });
            return found;
          }
          var playing = videos(document).some(function(v) {
            return !v.paused && v.readyState >= 3 && v.currentTime > 0;
          });
          if (playing) return 'ok';
          var player = document.querySelector('[data-isptv-player]');
          if (player && player.tagName === 'IFRAME') {
            var inner = null;
            try { inner = player.contentDocument; } catch (e) {}
            if (!inner) return 'frame';
          }
          return 'no';
        })();
    """.trimIndent()

    // Page structure for troubleshooting. Query strings are removed so tokens are not copied.
    private val pageReportScript = """
        (function() {
          function clean(value) { return String(value || '').split('?')[0].split('#')[0]; }
          function pick(selector, limit, map) { return Array.from(document.querySelectorAll(selector)).slice(0, limit).map(map); }
          function allVideos(doc) {
            var found = Array.from(doc.querySelectorAll('video'));
            Array.from(doc.querySelectorAll('iframe')).forEach(function(f) {
              try { if (f.contentDocument) found = found.concat(allVideos(f.contentDocument)); } catch (e) {}
            });
            return found;
          }
          var reachable = allVideos(document);
          var states = reachable.map(function(v) { return v.__ispTvBoost || 'not started'; });
          return {
            soundBoost: !reachable.length ? 'not possible: the app cannot reach the video'
              : states.indexOf('on') >= 0 ? 'on' : states.join(', '),
            page: clean(location.href),
            videos: pick('video', 5, function(v) {
              return clean(v.currentSrc || v.src) + ' muted=' + v.muted + ' volume=' + v.volume + ' paused=' + v.paused
                + ' audioBytes=' + (v.webkitAudioDecodedByteCount === undefined ? '?' : v.webkitAudioDecodedByteCount)
                + ' boost=' + (v.__ispTvBoost || '-');
            }),
            iframes: pick('iframe', 8, function(f) { return clean(f.src); }),
            linkCount: document.querySelectorAll('a[href]').length,
            links: pick('a[href]', 60, function(a) {
              return clean(a.href) + (a.querySelector('img') ? ' [img]' : '') + ' ' + String(a.className || '').slice(0, 40);
            }),
            channelNumbers: window.__ispTvList ? window.__ispTvList().join(',') : '',
            currentChannel: window.__ispTvCurrent || 0,
            buttons: pick('button,[onclick]', 20, function(b) {
              return b.tagName + ' ' + String(b.className || '').slice(0, 40) + ' ' + (b.innerText || '').trim().slice(0, 30);
            })
          };
        })();
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A fault is written down and the app goes on, in place of closing.
        CrashGuard.install(this)
        if (BuildConfigVersion.name.isEmpty()) BuildConfigVersion.name = try { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() } catch (e: Exception) { "" }
        Config.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Always start on Home. Choosing a source opens its channel directly.
        showHome()
        // The newest settings from GitHub, then a message from there if there is a new one.
        thread {
            Config.refresh(this)
            homeHandler.post { if (!isFinishing) showNotice() }
        }
        // A newer version on GitHub: Home shows its update button.
        Updater.check(this) { if (webView == null && !isFinishing) showHome() }
    }

    // ---------------------------------------------------------------- Helpers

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

    // ---------------------------------------------------------------- Home (layout of ISP-TV-home-v2)

    // Sizes follow the design drawn for a 960 x 540 dp TV screen; smaller screens shrink them.
    private var k = 1f
    private fun u(value: Int): Int = dp(Math.max(1, Math.round(value * k)))
    private fun sp(value: Float): Float = value * Math.max(k, 0.8f)

    private val navy = Color.parseColor("#0B1221")
    private val gold = Color.parseColor("#F5C249")
    private val muted = Color.parseColor("#8FA3BF")
    private val soft = Color.parseColor("#B6C4D8")

    private fun icon(res: Int, sizeDp: Int, color: Int) = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(color)
        layoutParams = LinearLayout.LayoutParams(u(sizeDp), u(sizeDp))
    }

    private fun box(color: String, radius: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = u(radius).toFloat()
    }

    // A focusable block: a gold border and a slight zoom show where the remote is.
    private fun focusable(view: View, action: () -> Unit, normal: String = "#13233D", corner: Int = 12, zoom: Float = 1.05f,
                          normalDrawable: android.graphics.drawable.Drawable? = null) {
        view.isFocusable = true
        view.isClickable = true
        view.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                setColor(Color.parseColor("#1C2E4D")); cornerRadius = u(corner).toFloat()
                setStroke(dp(2), gold)
            })
            addState(intArrayOf(), normalDrawable ?: box(normal, corner))
        }
        view.setOnClickListener { action() }
        view.setOnFocusChangeListener { v, focused ->
            val scale = if (focused) zoom else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(150).start()
        }
    }

    private fun showHome() {
        jatraDeadSince = 0L
        jatraDeadSwitches = 0
        jatraRecoveredUrl = null
        exitImmersiveMode()
        val height = resources.configuration.screenHeightDp
        // A phone held upright gets a menu bar at the bottom and one column; a TV is always sideways.
        val upright = hasTouch && resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        requestedOrientation = if (hasTouch) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        k = if (upright) Math.min(1f, Math.max(0.6f, resources.configuration.screenWidthDp / 600f))
            else Math.min(1f, Math.max(0.6f, height / 540f))
        homeShown = savedChannels()
        if (upright) {
            showPhoneHome()
            return
        }
        phoneGrid = null

        val recent = entries("recent_items")
        val favs = entries("fav_items")
        val favUrls = favs.map { it.optString("url") }.toSet()
        val last = prefs.getString("last_source", null)
        val pad = u(32)

        // Header: the TV's own name and the dates on the left; search, weather and clock on the right.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, u(14), pad, u(10))
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(wordmark(sp(22f)))
        val dateLine = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val englishDate = label("", sp(11f), muted).apply { gravity = Gravity.START }
        val banglaDate = label("", sp(11f), muted).apply { gravity = Gravity.START }
        dateLine.addView(englishDate)
        dateLine.addView(label("  •  ", sp(11f), muted))
        dateLine.addView(banglaDate)
        titles.addView(dateLine)
        header.addView(ImageView(this).apply { setImageResource(R.drawable.logo_mark) },
            LinearLayout.LayoutParams(u(46), u(46)).apply { marginEnd = u(14) })
        header.addView(titles, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        // The free space sits between the name and the buttons, so the name is never squeezed.
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val search = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(16), 0, u(12), 0)
        }
        search.addView(label("চ্যানেল খুঁজুন", sp(11f), muted).apply { gravity = Gravity.START },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        search.addView(icon(R.drawable.ic_search, 16, muted))
        focusable(search, { searchSaved() }, "#16233A", 18, 1f)
        // A newer version: a gold button beside the search.
        Updater.available(this)?.let { (version, _) ->
            val update = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), u(7), u(18), u(7))
            }
            update.addView(icon(R.drawable.ic_download, 16, navy))
            update.addView(label("  আপডেট $version", sp(12f), navy, true).apply { maxLines = 1 })
            goldButton(update) { Updater.start(this) }
            header.addView(update, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = u(16) })
        }
        val narrow = Updater.available(this) != null
        header.addView(search, LinearLayout.LayoutParams(u(if (narrow) 130 else 210), u(34)).apply { marginEnd = u(20) })
        // Selecting the weather changes the place.
        val weather = label("", sp(12f), soft).apply {
            gravity = Gravity.END
            setPadding(u(8), u(4), u(8), u(4))
            maxLines = 2
        }
        focusable(weather, { chooseWeatherPlace() }, "#00000000", 8, 1f)
        header.addView(weather, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { marginEnd = u(20) })
        header.addView(TextClock(this).apply {
            format12Hour = "h:mm a"
            format24Hour = "HH:mm"
            textSize = sp(24f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        englishDateView = englishDate
        banglaDateView = banglaDate
        weatherView = weather

        // Tab bar: the app's name on the left, the tabs in the middle, the network on the right.
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, u(5), pad, u(5))
            setBackgroundColor(Color.parseColor("#0E182B"))
        }
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(10), u(3), u(10), u(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#16233A")); cornerRadius = u(6).toFloat()
                setStroke(dp(1), Color.parseColor("#2A3B5A"))
            }
        }
        val (brand, model) = deviceName()
        chip.addView(icon(R.drawable.ic_device_tv, 13, gold))
        chip.addView(label("  " + listOf(brand.uppercase(), model).filter { it.isNotEmpty() }.joinToString(" "), sp(10f), Color.WHITE, true)
            .apply { maxLines = 1 })
        chip.addView(label("  •  v${appVersion()}", sp(10f), soft))
        tabs.addView(chip)
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        tabs.addView(tabRow, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tabs.addView(icon(R.drawable.ic_wifi, 14, muted))
        val network = label("", sp(10f), muted).apply { maxLines = 1; setPadding(u(6), 0, 0, 0) }
        tabs.addView(network)
        netView = network

        // The last channel watched, played again with OK.
        val (hero, play) = heroCard(recent.firstOrNull(), favUrls)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, u(14), pad, u(10))
            clipChildren = false
            clipToPadding = false
        }
        body.addView(hero, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // The three sources.
        body.addView(sectionTitle(R.drawable.ic_device_tv, "টিভি উৎসসমূহ"))
        val sources = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((i, item) in Source.values().withIndex()) {
            sources.addView(sourceCard(item, item.key == last), LinearLayout.LayoutParams(0, u(58), 1f).apply {
                if (i > 0) marginStart = u(16)
            })
        }
        body.addView(sources, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Recently watched and favourite channels in one row; favourites first.
        val channels = (favs + recent).distinctBy { it.optString("url") }
        var firstFavorite: View? = null
        if (channels.isNotEmpty()) {
            body.addView(sectionTitle(R.drawable.ic_history, "সম্প্রতি দেখা ও ফেভারিট চ্যানেল"))
            val row = tileRow(channels, favUrls)
            firstFavorite = row.second
            body.addView(row.first)
        }

        body.addView(buildLiveSection())

        // Footer: the network on the left, the remote's keys on the right.
        val status = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, u(7), pad, u(8))
            setBackgroundColor(Color.parseColor("#0E182B"))
        }
        val info = label("", sp(10f), muted).apply {
            gravity = Gravity.START
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        status.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        status.addView(label("▲▼◀▶ নেভিগেশন  •  OK চালান  •  ", sp(10f), muted))
        status.addView(label("Majed Bin Mohsin", sp(10f), Color.parseColor("#D9B56B"), true))
        liveInfo = info

        fun tab(text: String, selected: Boolean, action: () -> Unit) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(u(14), u(5), u(14), u(3))
            }
            val name = label(text, sp(13f), if (selected) gold else soft, selected)
            item.addView(name)
            // A fixed width: a stretching line would push the other tabs out of the bar.
            item.addView(View(this).apply {
                setBackgroundColor(if (selected) gold else Color.TRANSPARENT)
            }, LinearLayout.LayoutParams(name.paint.measureText(text).toInt() + u(4), dp(2)).apply { topMargin = u(4) })
            focusable(item, action, "#00000000", 8, 1f)
            tabRow.addView(item, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(u(4), 0, u(4), 0) })
        }
        tab("হোম", true) { play.requestFocus() }
        tab("লাইভ টিভি", false) { openSource(Source.LOCAL) }
        tab("ফেভারিট", false) {
            val target = firstFavorite
            if (target != null) target.requestFocus()
            else Toast.makeText(this, "এখনো ফেভারিট নেই। চ্যানেল লিস্টে OK চেপে ধরে রাখুন।", Toast.LENGTH_LONG).show()
        }
        tab("প্লেলিস্ট", false) { liveRow?.getChildAt(0)?.requestFocus() ?: askPlaylist(null) }
        tab("সেটিংস", false) { showAbout() }

        fun line() = View(this).apply { setBackgroundColor(Color.parseColor("#1C2A44")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(navy)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(body)
        }
        root.addView(header)
        root.addView(line(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        root.addView(tabs)
        root.addView(line(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(line(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        root.addView(status)
        setContentView(root)
        attachRadioBar()
        // The remote starts on the last channel; the screen is laid out first so that the focus sticks.
        play.post { play.requestFocus() }
        homeHandler.removeCallbacks(homeTick)
        // Posted so that webView is already cleared when it runs.
        homeHandler.post(homeTick)
        startLiveScan(false)
    }

    // "ISP" in white and "TV" in gold, the app's name next to its mark.
    private fun wordmark(size: Float): TextView = TextView(this).apply {
        val text = android.text.SpannableString("ISP TV")
        text.setSpan(android.text.style.ForegroundColorSpan(gold), 4, 6, 0)
        this.text = text
        textSize = size
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.04f
        setTextColor(Color.WHITE)
        includeFontPadding = false
    }

    // The TV's maker and model, e.g. ("Singer", "43GU5000TV").
    private fun deviceName(): Pair<String, String> {
        val brand = android.os.Build.MANUFACTURER.orEmpty().trim().takeUnless { it.equals("unknown", true) }.orEmpty()
        var model = android.os.Build.MODEL.orEmpty().trim()
        if (brand.isNotEmpty() && model.startsWith(brand, true)) model = model.substring(brand.length).trim()
        return brand to model.ifEmpty { "Android TV" }
    }

    // Looks through the channels kept on Home (favourites and recently watched).
    private fun searchSaved() {
        val box = android.widget.EditText(this).apply { setSingleLine(); hint = "চ্যানেলের নাম" }
        AlertDialog.Builder(this)
            .setTitle("চ্যানেল খুঁজুন")
            .setView(box)
            .setPositiveButton("খুঁজুন") { _, _ ->
                val word = box.text.toString().trim()
                val found = (entries("fav_items") + entries("recent_items")).distinctBy { it.optString("url") }
                    .filter { word.isNotEmpty() && it.optString("name").contains(word, true) }
                when (found.size) {
                    0 -> Toast.makeText(this, "ফেভারিট বা সম্প্রতি দেখায় পাওয়া যায়নি। প্লেলিস্ট খুলে 🔍 দিয়ে খুঁজুন।", Toast.LENGTH_LONG).show()
                    1 -> openEntry(found[0])
                    else -> AlertDialog.Builder(this)
                        .setTitle("পাওয়া গেছে ${found.size}টি")
                        .setItems(found.map { it.optString("name") + "  •  " + it.optString("srcName") }.toTypedArray()) { _, i -> openEntry(found[i]) }
                        .show()
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun toggleFavourite(entry: JSONObject): Boolean {
        val url = entry.optString("url")
        val urls = prefs.getString("fav_urls", "").orEmpty().split("\n").filter { it.isNotBlank() }.toMutableList()
        val added = !urls.contains(url)
        if (added) urls.add(0, url) else urls.remove(url)
        val old = try { JSONArray(prefs.getString("fav_items", "[]")) } catch (e: Exception) { JSONArray() }
        val out = JSONArray()
        if (added) out.put(entry)
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (item.optString("url") == url || out.length() >= 60) continue
            out.put(item)
        }
        prefs.edit().putString("fav_urls", urls.joinToString("\n")).putString("fav_items", out.toString()).apply()
        return added
    }

    // ---------------------------------------------------------------- Channel logos

    private val logoCache = HashMap<String, android.graphics.Bitmap>()
    private val logoPool by lazy { java.util.concurrent.Executors.newFixedThreadPool(3) }

    // A round channel mark: the playlist's logo when it has one, otherwise coloured initials.
    private fun channelLogo(entry: JSONObject?, name: String, size: Int): View {
        val frame = FrameLayout(this)
        frame.addView(TextView(this).apply {
            text = initials(name)
            gravity = Gravity.CENTER
            textSize = size / resources.displayMetrics.density / 3f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(navy)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(logoColors[Math.abs(name.hashCode()) % logoColors.size]))
            }
        }, FrameLayout.LayoutParams(size, size))
        val url = entry?.optString("logo").orEmpty()
        if (url.startsWith("http")) {
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                val inset = size / 7
                setPadding(inset, inset, inset, inset)
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
                clipToOutline = true
                visibility = View.GONE
            }
            frame.addView(image, FrameLayout.LayoutParams(size, size))
            loadLogo(url) { image.setImageBitmap(it); image.visibility = View.VISIBLE }
        }
        return frame
    }

    private fun loadLogo(url: String, done: (android.graphics.Bitmap) -> Unit) {
        logoCache[url]?.let { done(it); return }
        logoPool.execute {
            try {
                val file = java.io.File(cacheDir, "logo_" + Integer.toHexString(url.hashCode()))
                var bytes: ByteArray? = if (file.length() > 0) file.readBytes() else null
                if (bytes == null) {
                    val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 5000
                    c.readTimeout = 8000
                    c.setRequestProperty("User-Agent", "Mozilla/5.0")
                    if (c.responseCode == 200) {
                        val out = java.io.ByteArrayOutputStream()
                        c.inputStream.use { input ->
                            val buffer = ByteArray(16384)
                            while (out.size() < 1_500_000) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                            }
                        }
                        if (out.size() < 1_500_000) bytes = out.toByteArray()
                    }
                    c.disconnect()
                    bytes?.let { file.writeBytes(it) }
                }
                val data = bytes ?: return@execute
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 160 && bounds.outHeight / (sample * 2) >= 160) sample *= 2
                val bitmap = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) ?: return@execute
                homeHandler.post { logoCache[url] = bitmap; done(bitmap) }
            } catch (e: Exception) {
            } catch (e: OutOfMemoryError) {
            }
        }
    }

    private fun entries(key: String): List<JSONObject> = try {
        val array = JSONArray(prefs.getString(key, "[]"))
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            .filter { it.optString("url").isNotEmpty() && it.optString("src").startsWith("http") }
    } catch (e: Exception) {
        emptyList()
    }

    // Opens a remembered channel in the list it came from.
    private fun openEntry(entry: JSONObject) {
        scanRun++
        val intent = Intent(this, LiveServerActivity::class.java)
            .putExtra("url", entry.optString("src"))
            .putExtra("name", entry.optString("srcName"))
            .putExtra("channel", entry.optString("url"))
        val flags = entry.optJSONObject("flags") ?: JSONObject()
        for (name in flags.keys()) intent.putExtra(name, flags.optBoolean(name))
        val code = when {
            flags.optBoolean("jatra") -> 77
            entry.optString("src").contains("172.17.50.112") -> 78
            else -> 0
        }
        @Suppress("DEPRECATION")
        if (code != 0) startActivityForResult(intent, code) else startActivity(intent)
    }

    private val logoColors = listOf("#F5C249", "#9FD3FF", "#F09595", "#5DCAA5", "#AFA9EC", "#FAC775", "#F4C0D1", "#97C459")

    private fun initials(name: String): String {
        val words = name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        return when {
            words.isEmpty() -> "TV"
            words.size == 1 -> words[0].take(2).uppercase()
            else -> (words[0].take(1) + words[1].take(1)).uppercase()
        }
    }


    // A gold button; it gets lighter with a white edge where the remote is.
    private fun goldButton(view: View, action: () -> Unit) {
        view.isFocusable = true
        view.isClickable = true
        view.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                setColor(Color.parseColor("#FFD889")); cornerRadius = u(10).toFloat()
                setStroke(dp(2), Color.WHITE)
            })
            addState(intArrayOf(), box("#F5C249", 10))
        }
        view.setOnClickListener { action() }
        view.setOnFocusChangeListener { v, focused ->
            val scale = if (focused) 1.05f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(150).start()
        }
    }

    // Returns the card and its play button, which gets the remote first.
    private fun heroCard(entry: JSONObject?, favUrls: Set<String>): Pair<View, View> {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111C30")); cornerRadius = u(14).toFloat()
                setStroke(dp(1), Color.parseColor("#22324F"))
            }
        }
        val name = entry?.optString("name") ?: "Local ISP TV"
        // The picture: a gold-edged panel with LIVE, the channel's mark and a play mark.
        val thumb = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                Color.parseColor("#25406A"), Color.parseColor("#16253E"), Color.parseColor("#3A2A12"))).apply {
                cornerRadius = u(13).toFloat()
                setStroke(dp(2), gold)
            }
        }
        val mark = if (entry != null) channelLogo(entry, name, u(96))
            else icon(R.drawable.ic_device_tv, 80, gold)
        thumb.addView(mark, FrameLayout.LayoutParams(u(96), u(96), Gravity.CENTER))
        val height = entry?.optInt("res") ?: 0
        val quality = when {
            height >= 2160 -> "  •  4K"
            height >= 1080 -> "  •  1080p HD"
            height >= 720 -> "  •  720p HD"
            height > 0 -> "  •  ${height}p"
            else -> ""
        }
        thumb.addView(label("●  LIVE$quality", sp(11f), Color.WHITE, true).apply {
            setPadding(u(9), u(3), u(9), u(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1F1F2B")); cornerRadius = u(6).toFloat()
                setStroke(dp(1), Color.parseColor("#FF4D4D"))
            }
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
            .apply { setMargins(u(12), u(12), 0, 0) })
        thumb.addView(FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.parseColor("#CC0B1220")); setStroke(dp(2), gold)
            }
            addView(icon(R.drawable.ic_player_play, 18, gold).apply {
                layoutParams = FrameLayout.LayoutParams(u(18), u(18), Gravity.CENTER)
            })
        }, FrameLayout.LayoutParams(u(40), u(40), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, u(12), u(12)) })
        val start = { if (entry != null) openEntry(entry) else openSource(Source.LOCAL) }
        thumb.setOnClickListener { start() }
        card.addView(thumb, LinearLayout.LayoutParams(u(288), u(162)))

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(28), u(12), u(20), u(12))
            clipChildren = false
            clipToPadding = false
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        top.addView(label(if (entry != null) "আবার দেখুন" else "শুরু করুন", sp(15f), Color.WHITE, true))
        if (entry != null) top.addView(label("  (Last Watched)", sp(12f), muted))
        texts.addView(top)
        texts.addView(label(name, sp(30f), Color.WHITE, true).apply {
            gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, u(4), 0, u(2))
        })
        val group = entry?.optString("group").orEmpty()
        val detail = if (entry != null) entry.optString("srcName") + (if (group.isNotEmpty()) "  •  $group" else "")
            else "হোম নেটওয়ার্ক  •  সরাসরি লাইভ চ্যানেল"
        texts.addView(label(detail, sp(13f), muted).apply {
            gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val play = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(16), u(9), u(18), u(9))
        }
        play.addView(icon(R.drawable.ic_player_play, 16, navy))
        play.addView(label("  এখনই দেখুন (OK চাপুন)", sp(13f), navy, true))
        goldButton(play, start)
        buttons.addView(play)
        if (entry != null) {
            val fav = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(14), u(9), u(14), u(9))
            }
            val favText = label("", sp(13f), gold)
            fun showFav(on: Boolean) { favText.text = if (on) "  ফেভারিট থেকে সরান" else "  ফেভারিটে যোগ করুন" }
            showFav(favUrls.contains(entry.optString("url")))
            fav.addView(icon(R.drawable.ic_star, 16, gold))
            fav.addView(favText)
            focusable(fav, {
                val added = toggleFavourite(entry)
                showFav(added)
                Toast.makeText(this, if (added) "★ ফেভারিটে যোগ হলো: $name" else "ফেভারিট থেকে সরানো হলো: $name", Toast.LENGTH_SHORT).show()
            }, "#00000000", 10, 1.03f)
            buttons.addView(fav, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = u(16) })
        }
        texts.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = u(16) })
        card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return card to play
    }

    private fun sourceCard(item: Source, lastWatched: Boolean): View {
        class Look(val res: Int, val from: String, val to: String, val edge: String, val tint: String, val title: String, val line: String)
        val look = when (item) {
            Source.LOCAL -> Look(R.drawable.ic_device_tv, "#1B3A63", "#142C4C", "#2E5A8C", "#6FB6FF", "Local ISP TV", "লাইভ চ্যানেল  •  হোম নেটওয়ার্ক")
            Source.JATRAPALA -> Look(R.drawable.ic_masks_theater, "#3A2457", "#281A40", "#5E4290", "#C9A2FF", "Jatrapala", "লাইভ টিভি  •  ইন্টারনেট")
            Source.YOUTUBE -> Look(R.drawable.ic_brand_youtube, "#4A1820", "#341117", "#8A2A36", "#FF5A5A", "YouTube Live", "বাংলা খবর, খেলা ও লাইভ")
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(16), u(6), u(14), u(6))
        }
        card.addView(icon(look.res, 30, Color.parseColor(look.tint)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(u(14), 0, 0, 0) }
        texts.addView(label(look.title, sp(15f), Color.WHITE, true).apply { gravity = Gravity.START; maxLines = 1 })
        texts.addView(label(if (lastWatched) "${look.line}  •  শেষ দেখা" else look.line, sp(11f), soft).apply {
            gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        focusable(card, { openSource(item) }, "#13233D", 13, 1.04f,
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.parseColor(look.from), Color.parseColor(look.to))).apply {
                cornerRadius = u(13).toFloat()
                setStroke(dp(1), Color.parseColor(look.edge))
            })
        return card
    }

    private fun sectionTitle(res: Int, text: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, u(16), 0, u(8))
        }
        row.addView(icon(res, 16, gold))
        row.addView(label("  $text", sp(14f), Color.WHITE, true))
        return row
    }

    // A row of channel tiles; returns the row and its first favourite tile.
    private fun tileRow(items: List<JSONObject>, favUrls: Set<String>): Pair<View, View?> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(u(4), u(4), u(4), u(4))
        }
        var firstFavourite: View? = null
        for ((n, entry) in items.take(16).withIndex()) {
            val name = entry.optString("name")
            val favourite = favUrls.contains(entry.optString("url"))
            val tile = FrameLayout(this).apply { setPadding(u(8), u(6), u(8), u(6)) }
            tile.addView(label(String.format("%02d | %s", n + 1, initials(name)), sp(9.5f), muted).apply { gravity = Gravity.START },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            if (favourite) tile.addView(icon(R.drawable.ic_star, 12, gold).apply {
                layoutParams = FrameLayout.LayoutParams(u(12), u(12), Gravity.TOP or Gravity.END)
            })
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            inner.addView(channelLogo(entry, name, u(40)), LinearLayout.LayoutParams(u(40), u(40)))
            inner.addView(label(name, sp(12.5f), Color.WHITE, true).apply {
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, u(5), 0, 0)
            })
            val sub = entry.optString("group").ifEmpty { entry.optString("srcName") }
            inner.addView(label(sub, sp(9.5f), muted).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            tile.addView(inner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            focusable(tile, { openEntry(entry) }, "#16233A", 12)
            row.addView(tile, LinearLayout.LayoutParams(u(148), u(100)).apply { marginEnd = u(12) })
            if (favourite && firstFavourite == null) firstFavourite = tile
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(row)
        }
        return scroll to firstFavourite
    }

    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle("ISP TV ${BuildConfigVersion.name}")
            .setMessage("রিমোট:\n• OK: চালান, OK ধরে রাখুন: ব্রাইটনেস\n• ভিডিওতে ▲▼: চ্যানেল, ◀: লিস্ট, ▶: রিফ্রেশ\n" +
                "• নম্বর চেপে চ্যানেল, 0: আগের চ্যানেল\n• লিস্টে OK ধরে রাখুন: ফেভারিট বা লুকান\n\n" +
                "আবহাওয়া: Open-Meteo.com  •  আইকন: Tabler Icons (MIT)\n\nDesigned & developed by Majed Bin Mohsin")
            .setPositiveButton("নতুন ভার্সন দেখুন") { _, _ -> Updater.check(this, true) }
            .setNeutralButton("স্ক্যানের বিবরণ") { _, _ -> showScanReport() }
            .setNegativeButton("আবহাওয়ার জায়গা") { _, _ -> chooseWeatherPlace() }
            .show()
    }

    // ---------------------------------------------------------------- Phone held upright

    private fun phoneTitle(text: String, res: Int? = null): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(20), 0, dp(10))
        }
        if (res != null) row.addView(ImageView(this).apply { setImageResource(res); setColorFilter(gold) }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
        row.addView(label(text, 16f, Color.WHITE, true))
        return row
    }

    private fun phoneBox(fill: String, stroke: String, radius: Int, dashed: Boolean = false) = GradientDrawable().apply {
        setColor(Color.parseColor(fill))
        cornerRadius = dp(radius).toFloat()
        if (dashed) setStroke(dp(1), Color.parseColor(stroke), dp(6).toFloat(), dp(4).toFloat()) else setStroke(dp(1), Color.parseColor(stroke))
    }

    private fun tappable(view: View, action: () -> Unit) {
        view.isClickable = true
        view.isFocusable = true
        view.setOnClickListener { action() }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
            }
            false
        }
    }

    private fun phoneCard(item: Entry): View {
        val mine = item.key == "mine"
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(10), 0)
            background = if (mine) phoneBox("#1A1E16", "#F5C249", 12, true) else phoneBox("#16233A", "#26354F", 12)
        }
        val res = when {
            mine -> R.drawable.ic_plus
            item.key == "rescan" -> R.drawable.ic_refresh
            item.key == "report" -> R.drawable.ic_info_circle
            item.key == "network" -> R.drawable.ic_wifi
            item.key.startsWith("http") -> R.drawable.ic_router
            else -> R.drawable.ic_list_details
        }
        card.addView(ImageView(this).apply { setImageResource(res); setColorFilter(if (mine) gold else Color.parseColor("#7FB2F0")) },
            LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(item.title, 14f, if (mine) gold else Color.WHITE, true).apply {
            gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        texts.addView(label(item.sub, 11f, muted).apply {
            gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tappable(card, item.action)
        return card
    }

    private fun phoneSource(item: Source, big: Boolean): View {
        val (res, fill, stroke, line) = when (item) {
            Source.LOCAL -> listOf(R.drawable.ic_device_tv, "#1C2C4F", "#3A5A9A", "হোম নেটওয়ার্ক • সরাসরি")
            Source.JATRAPALA -> listOf(R.drawable.ic_masks_theater, "#2A1E45", "#5A3F8F", "লাইভ • ইন্টারনেট")
            Source.YOUTUBE -> listOf(R.drawable.ic_brand_youtube, "#3A1820", "#7A2A35", "বাংলা নিউজ ও স্পোর্টস")
        }
        val card = LinearLayout(this).apply {
            orientation = if (big) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (big) Gravity.BOTTOM else Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(12), dp(12))
            background = phoneBox(fill as String, stroke as String, 14)
        }
        val iconBox = FrameLayout(this).apply { background = phoneBox("#33FFFFFF", "#22FFFFFF", 10) }
        iconBox.addView(ImageView(this).apply { setImageResource(res as Int); setColorFilter(Color.WHITE) },
            FrameLayout.LayoutParams(dp(if (big) 26 else 20), dp(if (big) 26 else 20), Gravity.CENTER))
        if (big) {
            card.addView(iconBox, LinearLayout.LayoutParams(dp(46), dp(46)))
            card.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        } else {
            card.addView(iconBox, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = if (item == Source.JATRAPALA) "Jatrapala" else item.title
        texts.addView(label(title, if (big) 16f else 14f, Color.WHITE, true).apply { gravity = Gravity.START; maxLines = 1 })
        texts.addView(label(line as String, 11f, soft).apply { gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        card.addView(texts)
        tappable(card) { openSource(item) }
        return card
    }

    private fun showPhoneHome() {
        netView = null
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(navy)
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(18))
        }

        // Header: name in gold, date and weather under it, search on the right.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val brandRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        brandRow.addView(ImageView(this).apply { setImageResource(R.drawable.logo_mark) },
            LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) })
        brandRow.addView(wordmark(24f))
        titles.addView(brandRow)
        val englishDate = label("", 12f, muted).apply { gravity = Gravity.START }
        val banglaDate = label("", 11f, muted).apply { gravity = Gravity.START; visibility = View.GONE }
        val weather = label("", 12f, muted).apply { gravity = Gravity.START }
        tappable(weather) { chooseWeatherPlace() }
        titles.addView(englishDate)
        titles.addView(banglaDate)
        titles.addView(weather)
        header.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // The phone's status bar has the clock, so the header has search instead.
        val search = FrameLayout(this).apply { background = phoneBox("#16233A", "#26354F", 22) }
        search.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(soft)
        }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        tappable(search) { searchSaved() }
        // A newer version: a gold "Update" button before the search.
        if (Updater.available(this) != null) {
            val update = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(14), 0)
                background = phoneBox("#3A2E12", "#F5C249", 22)
            }
            update.addView(ImageView(this).apply { setImageResource(R.drawable.ic_download); setColorFilter(gold) },
                LinearLayout.LayoutParams(dp(18), dp(18)))
            update.addView(label("  Update", 14f, gold, true))
            tappable(update) { Updater.start(this) }
            header.addView(update, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(10) })
        }
        header.addView(search, LinearLayout.LayoutParams(dp(44), dp(44)))
        englishDateView = englishDate
        banglaDateView = banglaDate
        weatherView = weather
        page.addView(header)
        page.addView(View(this).apply { setBackgroundColor(Color.parseColor("#1C2A42")) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(12) })

        val recent = entries("recent_items")
        val favs = entries("fav_items")
        val last = recent.firstOrNull()

        // Last channel: a large card with a play mark and a gold button.
        page.addView(phoneTitle(if (last != null) "শেষ দেখা চ্যানেল" else "শুরু করুন"))
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = phoneBox("#141F33", "#B8913F", 16)
        }
        val picture = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                Color.parseColor("#23395E"), Color.parseColor("#141F33"), Color.parseColor("#3A2A12"))).apply { cornerRadius = dp(12).toFloat() }
        }
        picture.addView(FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#99F5C249")) }
            addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_player_play); setColorFilter(navy) },
                FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        }, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.CENTER))
        picture.addView(label("● LIVE", 11f, Color.WHITE, true).apply {
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = phoneBox("#D33A3A", "#F09595", 6)
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
            .apply { setMargins(dp(10), dp(10), 0, 0) })
        val width = resources.displayMetrics.widthPixels - dp(56)
        hero.addView(picture, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, width * 9 / 20))
        val name = last?.optString("name") ?: "Local ISP TV"
        hero.addView(label(name, 18f, Color.WHITE, true).apply {
            gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(10), 0, 0) })
        val group = last?.optString("group").orEmpty()
        hero.addView(label(if (last != null) last.optString("srcName") + (if (group.isNotEmpty()) "  •  $group" else "") else "হোম নেটওয়ার্ক • সরাসরি লাইভ চ্যানেল",
            12f, muted).apply { gravity = Gravity.START; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        val watch = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(
                Color.parseColor("#D9A84E"), Color.parseColor("#F5C249"), Color.parseColor("#C9963E"))).apply { cornerRadius = dp(10).toFloat() }
        }
        watch.addView(ImageView(this).apply { setImageResource(R.drawable.ic_player_play); setColorFilter(navy) }, LinearLayout.LayoutParams(dp(18), dp(18)))
        watch.addView(label("  এখনই দেখুন", 15f, navy, true))
        val play = { if (last != null) openEntry(last) else openSource(Source.LOCAL) }
        tappable(watch, play)
        hero.addView(watch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(12) })
        tappable(picture, play)
        page.addView(hero)

        // Sources: Local ISP large on the left, the other two stacked on the right.
        page.addView(phoneTitle("উৎসসমূহ"))
        val sources = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sources.addView(phoneSource(Source.LOCAL, true), LinearLayout.LayoutParams(0, dp(140), 1f).apply { marginEnd = dp(10) })
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        right.addView(phoneSource(Source.JATRAPALA, false), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(10) })
        right.addView(phoneSource(Source.YOUTUBE, false), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        sources.addView(right, LinearLayout.LayoutParams(0, dp(140), 1f))
        page.addView(sources)

        if (recent.size > 1) {
            page.addView(phoneTitle("সম্প্রতি দেখা", R.drawable.ic_history))
            page.addView(phoneTiles(recent))
        }
        var firstFavorite: View? = null
        if (favs.isNotEmpty()) {
            page.addView(phoneTitle("ফেভারিট", R.drawable.ic_star))
            val row = phoneTiles(favs)
            firstFavorite = row
            page.addView(row)
        }

        // Playlists and servers in two columns.
        val listHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        listHead.addView(phoneTitle("প্লেলিস্ট ও সার্ভার", R.drawable.ic_list_details))
        val status = label("", 10f, muted).apply { gravity = Gravity.END; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(8), dp(12), 0, 0) }
        listHead.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        page.addView(listHead)
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(grid)
        liveTitle = status
        liveRow = null
        phoneGrid = grid

        // Network and version in a small pill.
        val info = label("", 11f, soft).apply {
            maxLines = 2
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = phoneBox("#16233A", "#26354F", 20)
        }
        page.addView(info, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(10) })
        page.addView(label("v${appVersion()}  •  Designed & developed by Majed Bin Mohsin", 11f, Color.parseColor("#D9B56B")).apply { setPadding(0, dp(8), 0, 0) })
        liveInfo = info

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(page)
        }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom bar.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0F1A2E"))
        }
        fun tab(res: Int, text: String, selected: Boolean, action: () -> Unit) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, 0, 0, dp(6))
            }
            item.addView(View(this).apply { setBackgroundColor(if (selected) gold else Color.TRANSPARENT) },
                LinearLayout.LayoutParams(dp(36), dp(3)).apply { bottomMargin = dp(6) })
            val color = if (selected) gold else muted
            item.addView(ImageView(this).apply { setImageResource(res); setColorFilter(color) }, LinearLayout.LayoutParams(dp(22), dp(22)))
            item.addView(label(text, 11f, color).apply { setPadding(0, dp(3), 0, 0) })
            tappable(item, action)
            bar.addView(item, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        tab(R.drawable.ic_home, "হোম", true) { scroll.smoothScrollTo(0, 0) }
        tab(R.drawable.ic_star, "ফেভারিট", false) {
            val target = firstFavorite
            if (target != null) scroll.smoothScrollTo(0, target.top)
            else Toast.makeText(this, "এখনো ফেভারিট নেই। চ্যানেল লিস্টে চ্যানেলে লম্বা চাপ দিন।", Toast.LENGTH_LONG).show()
        }
        tab(R.drawable.ic_brand_youtube, "YouTube", false) { openSource(Source.YOUTUBE) }
        tab(R.drawable.ic_list_details, "প্লেলিস্ট", false) { scroll.smoothScrollTo(0, grid.top) }
        tab(R.drawable.ic_settings, "সেটিংস", false) { showAbout() }
        root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        attachRadioBar()
        homeHandler.removeCallbacks(homeTick)
        homeHandler.post(homeTick)
        startLiveScan(false)
    }

    private fun phoneTiles(items: List<JSONObject>): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lastUrl = entries("recent_items").firstOrNull()?.optString("url")
        for (entry in items.take(12)) {
            val name = entry.optString("name")
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(8))
                background = phoneBox("#16233A", "#26354F", 14)
            }
            // The channel watched last carries a LIVE mark.
            tile.addView(label(if (entry.optString("url") == lastUrl) "● LIVE" else " ", 9f, Color.parseColor("#FF5A5A"), true)
                .apply { setPadding(0, 0, 0, dp(3)) })
            tile.addView(channelLogo(entry, name, dp(44)), LinearLayout.LayoutParams(dp(44), dp(44)))
            tile.addView(label(name, 11.5f, Color.WHITE).apply {
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(6), 0, 0) })
            tappable(tile) { openEntry(entry) }
            row.addView(tile, LinearLayout.LayoutParams(dp(92), dp(110)).apply { marginEnd = dp(10) })
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    // ---------------------------------------------------------------- BDIX live TV servers

    // Playlists and servers found on this network, as small tiles under one title.
    private fun buildLiveSection(): View {
        val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, u(11), 0, u(6))
        }
        head.addView(icon(R.drawable.ic_list_details, 14, gold))
        head.addView(label("  প্লেলিস্ট ও সার্ভার", sp(13f), Color.WHITE))
        val title = label("", sp(10f), muted).apply {
            gravity = Gravity.END
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        head.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(u(3), u(3), u(3), u(3))
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(row)
        }
        section.addView(head)
        section.addView(scroll)
        liveTitle = title
        liveRow = row
        return section
    }

    private fun liveCard(title: String, subtitle: String, key: String, action: () -> Unit): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(u(6), u(4), u(6), u(4))
            tag = key
        }
        val plus = key == "mine"
        tile.addView(icon(when {
                plus -> R.drawable.ic_plus
                key == "rescan" -> R.drawable.ic_refresh
                key == "report" -> R.drawable.ic_info_circle
                key == "network" -> R.drawable.ic_wifi
                key.startsWith("http") -> R.drawable.ic_router
                else -> R.drawable.ic_list_details
            },
            22, Color.parseColor(if (plus) "#F5C249" else "#9FD3FF")))
        tile.addView(label(title, sp(11.5f), Color.WHITE).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, u(5), 0, 0)
        })
        tile.addView(label(subtitle, sp(9f), muted).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        focusable(tile, action, "#1A2B47", 11)
        return tile
    }

    private class Playlist(val key: String, val name: String, val sub: String, val url: String, val flags: JSONObject)

    // The public playlists: kept in the app, and refreshed from GitHub so that new ones need no new version.
    private fun playlists(): List<Playlist> {
        fun parse(text: String?): List<Playlist> = try {
            val array = JSONArray(text ?: "")
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }.mapNotNull {
                val url = it.optString("url")
                if (!url.startsWith("http") || LiveScanner.isPlatform(url)) null
                else Playlist(it.optString("key", url), it.optString("name"), it.optString("sub"), url,
                    it.optJSONObject("flags") ?: JSONObject())
            }
        } catch (e: Exception) {
            emptyList()
        }
        return parse(prefs.getString("playlists_json", null)).ifEmpty {
            parse(assets.open("playlists.json").bufferedReader().use { it.readText() })
        }
    }

    // A message written in config.json ("notice") is shown once on every TV and phone.
    private fun showNotice() {
        val notice = Config.text("notice", "")
        if (notice.isEmpty() || prefs.getString("notice_seen", "") == notice) return
        prefs.edit().putString("notice_seen", notice).apply()
        AlertDialog.Builder(this).setTitle("ISP TV").setMessage(notice).setPositiveButton("ঠিক আছে", null).show()
    }

    private fun refreshPlaylists() {
        val text = LiveScanner.download(playlistsAddress) ?: return
        try {
            if (JSONArray(text).length() >= 3) prefs.edit().putString("playlists_json", text).apply()
        } catch (e: Exception) {
        }
    }

    private fun isRadio(list: Playlist) = list.flags.optBoolean("radio") || list.key.contains("radio")

    private fun openAll() {
        startActivity(Intent(this, LiveServerActivity::class.java)
            .putExtra("url", AllChannels.address()).putExtra("name", "সব চ্যানেল").putExtra("all", true))
    }

    private fun openPlaylist(list: Playlist) {
        val intent = Intent(this, LiveServerActivity::class.java).putExtra("url", list.url).putExtra("name", list.name)
        for (name in list.flags.keys()) intent.putExtra(name, list.flags.optBoolean(name))
        startActivity(intent)
    }

    private class Entry(val title: String, val sub: String, val key: String, val action: () -> Unit)

    // The last cards shown, so that they can be drawn again after one is moved, added or removed.
    private var lastFound: Triple<List<LiveScanner.Server>, String, Boolean>? = null

    // ---------------------------------------------------------------- The viewer's own playlists

    // hidden: no card on Home; its channels still come in "সব চ্যানেল".
    private class MyList(val name: String, val url: String, val hidden: Boolean = false)

    private fun myLists(): List<MyList> {
        val array = try { JSONArray(prefs.getString("my_playlists", "[]")) } catch (e: Exception) { JSONArray() }
        val out = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            .map { MyList(it.optString("name"), it.optString("url"), it.optBoolean("hidden")) }.filter { it.url.startsWith("http") }.toMutableList()
        // Asked once: Shihab's list gives its links to "সব চ্যানেল" but has no card of its own.
        if (!prefs.getBoolean("shihab_card_hidden", false)) {
            prefs.edit().putBoolean("shihab_card_hidden", true).apply()
            val shihab = Regex("(?i)shihab|শিহাব")
            if (out.any { !it.hidden && (shihab.containsMatchIn(it.name) || shihab.containsMatchIn(it.url)) }) {
                for (i in out.indices) if (shihab.containsMatchIn(out[i].name) || shihab.containsMatchIn(out[i].url)) out[i] = MyList(out[i].name, out[i].url, true)
                saveMyLists(out)
            }
        }
        // The single link kept by older versions becomes the first card.
        val old = prefs.getString("my_playlist", "").orEmpty()
        if (old.startsWith("http") && out.none { it.url == old }) {
            out.add(0, MyList("নিজের প্লেলিস্ট", old))
            saveMyLists(out)
        }
        if (old.isNotEmpty()) prefs.edit().remove("my_playlist").apply()
        return out
    }

    private fun saveMyLists(lists: List<MyList>) {
        val array = JSONArray()
        for (list in lists) array.put(JSONObject().put("name", list.name).put("url", list.url).put("hidden", list.hidden))
        prefs.edit().putString("my_playlists", array.toString()).apply()
    }

    private fun openMyList(list: MyList) {
        startActivity(Intent(this, LiveServerActivity::class.java)
            .putExtra("url", list.url).putExtra("name", list.name)
            .putExtra("check", true).putExtra("sections", true))
    }

    private fun redrawCards() {
        val last = lastFound ?: return
        showFound(last.first, last.second, last.third)
    }

    // ---------------------------------------------------------------- Card order

    // The order the viewer chose; cards not in it (new ones) follow in their usual order.
    private fun cardOrder(): List<String> =
        prefs.getString("card_order", "").orEmpty().split("\n").filter { it.isNotEmpty() }

    private fun moveCard(key: String, keys: List<String>, step: Int) {
        val list = keys.toMutableList()
        val from = list.indexOf(key)
        if (from < 0) return
        val to = when (step) {
            Int.MIN_VALUE -> 0
            Int.MAX_VALUE -> list.size - 1
            else -> (from + step).coerceIn(0, list.size - 1)
        }
        if (to == from) return
        list.removeAt(from)
        list.add(to, key)
        // Keys of cards not shown now (another network's servers) keep their place at the end.
        val rest = cardOrder().filter { it !in list }
        prefs.edit().putString("card_order", (list + rest).joinToString("\n")).apply()
        redrawCards()
    }

    // Held OK on the remote, or a long touch: move the card, and for the viewer's own lists rename or remove.
    private fun cardMenu(item: Entry, keys: List<String>) {
        val mine = myLists().firstOrNull { "my:" + it.url == item.key }
        val actions = ArrayList<Pair<String, () -> Unit>>()
        val at = keys.indexOf(item.key)
        if (at > 0) {
            actions.add("◀  এক ঘর আগে" to { moveCard(item.key, keys, -1) })
            actions.add("⏮  সবার আগে" to { moveCard(item.key, keys, Int.MIN_VALUE) })
        }
        if (at in 0 until keys.size - 1) {
            actions.add("▶  এক ঘর পরে" to { moveCard(item.key, keys, 1) })
            actions.add("⏭  সবার শেষে" to { moveCard(item.key, keys, Int.MAX_VALUE) })
        }
        if (mine != null) {
            actions.add("✎  নাম বা লিংক বদলান" to { askPlaylist(mine) })
            actions.add("⊘  কার্ড সরান (চ্যানেলগুলো \"সব চ্যানেল\"-এ থাকবে)" to {
                saveMyLists(myLists().map { if (it.url == mine.url) MyList(it.name, it.url, true) else it })
                redrawCards()
            })
            actions.add("🗑  মুছে ফেলুন" to {
                AlertDialog.Builder(this)
                    .setTitle("\"${mine.name}\" মুছবেন?")
                    .setPositiveButton("মুছুন") { _, _ ->
                        saveMyLists(myLists().filter { it.url != mine.url })
                        redrawCards()
                    }
                    .setNegativeButton("না", null)
                    .show()
            })
        }
        val hiddenLists = myLists().filter { it.hidden }
        if (item.key == "all" && hiddenLists.isNotEmpty()) {
            actions.add("↺  সরানো নিজের লিস্টের কার্ড ফেরত আনুন (${hiddenLists.size})" to {
                saveMyLists(myLists().map { MyList(it.name, it.url, false) })
                redrawCards()
            })
        }
        if (actions.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun showFound(servers: List<LiveScanner.Server>, status: String, canScan: Boolean) {
        lastFound = Triple(servers, status, canScan)
        // Paid platforms are never shown, also from results saved by older versions.
        val allowed = servers.filter { !LiveScanner.isPlatform(it.name) && !LiveScanner.isPlatform(it.url) }
        val playable = allowed.filter { it.channels > 0 }
        // A server with live TV signs whose channel list the app cannot read (it is loaded by the page's script)
        // is shown too, opening in its own web page full screen. Until 2.51.1 these were hidden ("x টি লুকানো"),
        // so servers such as KhulnaPlex never reached Home.
        val pageOnly = allowed.filter { it.channels == 0 }
            .filter { s -> listOf("172.17.50.112", "jatrapala.com").none { s.url.contains(it) } }
        liveTitle?.text = status + "  •  কার্ড সাজাতে চেপে ধরুন"
        val items = ArrayList<Entry>()
        for (server in playable) {
            items.add(Entry(server.name, "${server.channels} চ্যানেল • এই নেটওয়ার্ক", server.url) {
                startActivity(Intent(this, LiveServerActivity::class.java).putExtra("url", server.url).putExtra("name", server.name))
            })
        }
        // All of them together in one card, so they do not fill Home; a tap lists them.
        if (pageOnly.isNotEmpty()) items.add(Entry("ওয়েবপেজের সার্ভার", "${pageOnly.size} টি • চ্যানেল তালিকা পড়া যায় না", "pages") {
            AlertDialog.Builder(this)
                .setTitle("ওয়েবপেজের সার্ভার (সাইটের নিজের প্লেয়ারে চলে)")
                .setItems(pageOnly.map { it.name }.toTypedArray()) { _, i ->
                    val s = pageOnly[i]
                    startActivity(Intent(this, LiveServerActivity::class.java).putExtra("url", s.url).putExtra("name", s.name))
                }
                .setNegativeButton("বন্ধ", null)
                .show()
        })
        // Every public playlist together in one card; the radio lists have their own player.
        val lists = playlists()
        val tvLists = lists.count { !isRadio(it) }
        if (tvLists > 0) items.add(Entry("সব চ্যানেল", "$tvLists টি লিস্ট একসাথে • দ্রুত লিংক আগে", "all") { openAll() })
        if (lists.any { isRadio(it) }) items.add(Entry("রেডিও", "FM ও অনলাইন রেডিও", "radio") {
            startActivity(Intent(this, RadioActivity::class.java))
        })
        for (list in myLists().filter { !it.hidden }) items.add(Entry(list.name, "নিজের লিস্ট", "my:" + list.url) { openMyList(list) })
        // Arranged as the viewer chose; adding a link, scanning and the report stay at the end.
        val order = cardOrder()
        val natural = items.map { it.key }
        items.sortBy { item -> order.indexOf(item.key).let { if (it >= 0) it else order.size + natural.indexOf(item.key) } }
        val keys = items.map { it.key }
        // On a TV the link is easier to send from a phone (QR code); a phone takes it directly.
        items.add(Entry("লিংক যোগ করুন", "নিজের M3U প্লেলিস্ট", "mine") { if (hasTouch) askPlaylist(null) else showQrAdd() })
        if (canScan) items.add(Entry("আবার স্ক্যান", "সার্ভার খুঁজুন", "rescan") { startLiveScan(true) })
        if (canScan) items.add(Entry("বিবরণ", "স্ক্যানের ফল", "report") { showScanReport() })
        // The devices on this home network, Fing-style (names, kinds, open ports).
        items.add(Entry("নেটওয়ার্ক ডিভাইস", "বাসার নেটওয়ার্কে কে কে আছে", "network") {
            startActivity(Intent(this, NetworkActivity::class.java))
        })

        val grid = phoneGrid
        if (grid != null) {
            grid.removeAllViews()
            var line: LinearLayout? = null
            for ((n, item) in items.withIndex()) {
                if (n % 2 == 0) {
                    line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    grid.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(58)).apply { bottomMargin = dp(10) })
                }
                val card = phoneCard(item)
                if (item.key in keys) card.setOnLongClickListener { cardMenu(item, keys); true }
                line?.addView(card, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    .apply { if (n % 2 == 0) marginEnd = dp(10) })
            }
            if (items.size % 2 == 1) line?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            return
        }
        val row = liveRow ?: return
        val focusedKey = row.findFocus()?.tag as? String
        row.removeAllViews()
        for (item in items) {
            val card = liveCard(item.title, item.sub, item.key, item.action)
            if (item.key in keys) card.setOnLongClickListener { cardMenu(item, keys); true }
            row.addView(card, LinearLayout.LayoutParams(u(118), u(74)).apply { marginEnd = u(12) })
        }
        if (focusedKey != null) {
            for (i in 0 until row.childCount) {
                if (row.getChildAt(i).tag == focusedKey) row.getChildAt(i).requestFocus()
            }
        }
    }

    private fun addMyList(name: String, url: String): MyList {
        val lists = myLists().toMutableList()
        val title = name.ifEmpty {
            android.net.Uri.parse(url).lastPathSegment?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "নিজের প্লেলিস্ট ${lists.size + 1}"
        }
        val list = MyList(title, url)
        val at = lists.indexOfFirst { it.url == url }
        if (at >= 0) lists[at] = list else lists.add(list)
        saveMyLists(lists)
        return list
    }

    // A QR code for the phone: its camera opens a small page served by this TV, where the link is pasted.
    private fun showQrAdd() {
        var dialog: AlertDialog? = null
        val server = PairServer { name, url ->
            val list = addMyList(name, url)
            dialog?.dismiss()
            redrawCards()
            Toast.makeText(this, "✓ \"${list.name}\" যোগ হলো", Toast.LENGTH_LONG).show()
        }
        val address = server.start()
        if (address == null) {
            askPlaylist(null)
            return
        }
        val pad = dp(20)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, dp(10), pad, 0)
        }
        box.addView(ImageView(this).apply { setImageBitmap(PairServer.qr(address, 480)) }, LinearLayout.LayoutParams(dp(200), dp(200)))
        box.addView(TextView(this).apply {
            text = "ফোনের ক্যামেরা দিয়ে স্ক্যান করুন, অথবা ফোনের ব্রাউজারে লিখুন:\n$address\n\nফোন আর টিভি একই WiFi-তে থাকতে হবে। লিংক পাঠালে এখানে নিজেই কার্ড তৈরি হবে।"
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        })
        dialog = AlertDialog.Builder(this)
            .setTitle("ফোন থেকে প্লেলিস্ট পাঠান")
            .setView(box)
            .setPositiveButton("রিমোট দিয়ে লিখুন") { _, _ -> askPlaylist(null) }
            .setNegativeButton("বন্ধ", null)
            .setOnDismissListener { server.stop() }
            .show()
    }

    // Adds one of the viewer's own playlists as a card of its own, or changes one (editing not null).
    private fun askPlaylist(editing: MyList?) {
        val pad = dp(20)
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
        val name = android.widget.EditText(this).apply {
            setSingleLine()
            hint = "নাম (যেমন: আমার বাংলা চ্যানেল)"
            setText(editing?.name.orEmpty())
        }
        val link = android.widget.EditText(this).apply {
            setSingleLine()
            hint = "https://…/playlist.m3u"
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(editing?.url.orEmpty())
        }
        form.addView(name)
        form.addView(link)
        AlertDialog.Builder(this)
            .setTitle(if (editing == null) "নিজের প্লেলিস্ট যোগ করুন" else "প্লেলিস্ট বদলান")
            .setView(form)
            .setPositiveButton(if (editing == null) "যোগ করে চালান" else "রাখুন") { _, _ ->
                val url = link.text.toString().trim()
                if (!(url.startsWith("http://") || url.startsWith("https://"))) {
                    Toast.makeText(this, "লিংক http:// বা https:// দিয়ে শুরু হতে হবে", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val lists = myLists().toMutableList()
                val title = name.text.toString().trim().ifEmpty {
                    android.net.Uri.parse(url).lastPathSegment?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "নিজের প্লেলিস্ট ${lists.size + 1}"
                }
                val list = MyList(title, url)
                val at = lists.indexOfFirst { it.url == (editing?.url ?: url) }
                if (at >= 0) lists[at] = list else lists.add(list)
                saveMyLists(lists)
                // A changed link keeps the card's place.
                if (editing != null && editing.url != url) {
                    prefs.edit().putString("card_order", cardOrder().map { if (it == "my:" + editing.url) "my:$url" else it }
                        .joinToString("\n")).apply()
                }
                redrawCards()
                if (editing == null) openMyList(list)
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    /**
     * The scan dashboard (রিভিউয়ের প্রথম অগ্রাধিকার): what the last scan of this network did, in numbers,
     * plus the last 5 scans for comparison. Live servers' first channel is also tried, so "ভিডিও যাচাই"
     * says how many found servers really give a stream, not only a page.
     */
    private fun saveScanDashboard(key: String, o: LiveScanner.ScanResult, servers: List<LiveScanner.Server>, wide: Boolean) {
        val live = servers.filter { it.channels > 0 }
        val verified = live.take(10).count { server ->
            try {
                LiveScanner.channelsOf(server.url).firstOrNull()?.let { LiveScanner.alive(it.url) } ?: false
            } catch (e: Exception) { false }
        }
        val time = java.text.SimpleDateFormat("d MMM, h:mm a", java.util.Locale.US).format(java.util.Date())
        val state = when {
            o.completedFully -> "পুরো স্ক্যান"
            o.cancelled -> "আংশিক (Home ছেড়ে যাওয়ায় থেমেছে)"
            o.timedOut -> "আংশিক (সময় শেষ)"
            else -> "আংশিক"
        }
        val text = "শেষ স্ক্যান: $time • ${o.seconds} সেকেন্ড • " + (if (wide) "বড় স্ক্যান (ISP-র ব্লকসহ)" else "সাধারণ স্ক্যান") +
            "\nঅবস্থা: $state" +
            "\nঠিকানা: মোট ${o.total} • দেখা শেষ ${o.completed} • শুরুই হয়নি ${o.notStarted} • মাঝপথে থেমেছে ${o.left.size - o.notStarted}" +
            "\nপাওয়া গেছে: লাইভ টিভির চিহ্ন আছে ${servers.size}টি সার্ভারে • চ্যানেল পড়া গেছে ${live.size}টির (মোট ${live.sumOf { it.channels }} চ্যানেল)" +
            "\nভিডিও যাচাই: ${if (live.isEmpty()) "—" else "$verified/${minOf(live.size, 10)} সার্ভারের প্রথম চ্যানেল চলে"}"
        val histKey = "scan_hist_${key.hashCode()}"
        val line = "$time • ${if (wide) "বড়" else "সাধারণ"} • ${o.completed}/${o.total} • সার্ভার ${servers.size} (চ্যানেল পড়া ${live.size}) • ${if (o.completedFully) "পুরো" else "আংশিক"}"
        val history = (listOf(line) + prefs.getString(histKey, "").orEmpty().split("\n").filter { it.isNotBlank() }).take(5)
        prefs.edit().putString("scan_dash_${key.hashCode()}", text).putString(histKey, history.joinToString("\n")).apply()
    }

    private fun showScanReport() {
        // The last report of this network is kept, so it is there after the app restarts too.
        val key = "scan_report_${LiveScanner.networkKey().hashCode()}"
        val net0 = LiveScanner.networkKey().hashCode()
        val fresh = LiveScanner.localReport()
        if (fresh.isNotEmpty()) prefs.edit().putString(key, fresh).apply()
        val net = LiveScanner.networkKey().hashCode()
        val dash = prefs.getString("scan_dash_$net", null)
        val hist = prefs.getString("scan_hist_$net", null)
        val known = LiveScanner.knownReport()
        if (known.isNotEmpty()) prefs.edit().putString("known_report_$net0", known).apply()
        val detail = (listOfNotNull(fresh.ifEmpty { prefs.getString(key, null) }, known.ifEmpty { prefs.getString("known_report_$net0", null) }))
            .joinToString("\n\n").ifEmpty { null }
        val text = (listOfNotNull(dash, hist?.let { "আগের স্ক্যানগুলো:\n$it" }, detail?.let { "সার্ভারগুলো:\n$it" })
            .joinToString("\n\n").ifEmpty { "এই নেটওয়ার্কে এখনো স্ক্যান হয়নি। \"আবার স্ক্যান\" চাপুন, স্ক্যান শেষ হলে আবার খুলুন।" }) +
            "\n\n" + PlaybackHealth.report(prefs)
        AlertDialog.Builder(this)
            .setTitle("স্ক্যান ড্যাশবোর্ড")
            .setMessage(text)
            .setPositiveButton("ঠিক আছে", null)
            .setNeutralButton("কপি করুন") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("ISP TV scan", "ISP TV ${appVersion()} • স্ক্যান ড্যাশবোর্ড\n\n$text"))
                Toast.makeText(this, "কপি হয়েছে", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /** The installed version, as Android reports it (until 2.51.2 Home showed a fixed "2.44"). */
    private fun appVersion(): String = BuildConfigVersion.name.ifEmpty {
        try { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() } catch (e: Exception) { "" }
            .also { BuildConfigVersion.name = it }
    }

    private fun foundSummary(servers: List<LiveScanner.Server>): String {
        val count = servers.count { it.channels > 0 }
        return if (count > 0) "লাইভ সার্ভার $count টি" else "লাইভ সার্ভার নেই"
    }

    /** Shows the network before the BDIX title: provider name, public IP and this device's own IP. */
    private fun showNetworkInfo(key: String, fetchOnline: Boolean) {
        val local = LiveScanner.localAddresses().joinToString(", ").ifEmpty { "?" }
        val saved = prefs.getString("net_info_${key.hashCode()}", null)?.split("|")
        fun line(isp: String?, ip: String?) =
            "● সংযুক্ত  •  ${isp?.ifBlank { null } ?: "…"}  •  IP ${ip?.ifBlank { null } ?: "…"}  •  এই ডিভাইস $local"
        liveInfo?.text = line(saved?.getOrNull(1), saved?.getOrNull(0))
        netView?.text = "${saved?.getOrNull(1)?.ifBlank { null } ?: "…"}  •  সংযুক্ত"
        if (!fetchOnline && saved != null) return
        val run = scanRun
        thread {
            val info = LiveScanner.publicInfo() ?: return@thread
            prefs.edit().putString("net_info_${key.hashCode()}", info.first + "|" + info.second).apply()
            homeHandler.post {
                if (run == scanRun) {
                    liveInfo?.text = line(info.second, info.first)
                    netView?.text = "${info.second.ifBlank { "…" }}  •  সংযুক্ত"
                }
            }
        }
    }

    private fun foundKey(key: String) = "bdix_found_${key.hashCode()}"

    private fun loadFound(key: String): List<LiveScanner.Server> = try {
        val array = JSONArray(prefs.getString(foundKey(key), "[]"))
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            LiveScanner.Server(item.getString("name"), item.getString("url"), item.optInt("channels"))
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun saveFound(key: String, servers: List<LiveScanner.Server>) {
        val array = JSONArray()
        for (server in servers) {
            array.put(JSONObject().put("name", server.name).put("url", server.url).put("channels", server.channels))
        }
        prefs.edit().putString(foundKey(key), array.toString()).apply()
    }

    /**
     * Looks for BDIX live TV servers on the current Wi-Fi or LAN network. The result of an earlier
     * scan of the same network shows at once. A new scan runs when the network is a different one,
     * or the last scan is older than 15 minutes, or when asked for.
     */
    private fun startLiveScan(force: Boolean) {
        val key = LiveScanner.networkKey()
        if (key.isEmpty()) {
            scanRun++
            liveInfo?.text = "○ Wi-Fi বা LAN-এ যুক্ত নন"
            netView?.text = "যুক্ত নন"
            showFound(emptyList(), "Wi-Fi বা LAN-এ যুক্ত হলে স্ক্যান হবে", false)
            return
        }
        val cached = loadFound(key)
        // A scan takes the connection for a while, so it runs by itself only when this network's last
        // full scan is older than some hours (config.json "scanHours"); "আবার স্ক্যান" always runs one.
        val lastFull = prefs.getLong("scan_time_" + Integer.toHexString(key.hashCode()), 0)
        val fresh = !force && (key == scannedKey && SystemClock.elapsedRealtime() - scannedAt < 15 * 60_000L ||
            System.currentTimeMillis() - lastFull < Config.number("scanHours", 6) * 3_600_000L)
        if (fresh) {
            showNetworkInfo(key, false)
            showFound(cached, foundSummary(cached), true)
            return
        }
        val run = ++scanRun
        showNetworkInfo(key, true)
        showFound(cached, "স্ক্যান হচ্ছে…", true)
        thread {
            val saved = LiveScanner.parseCandidates(prefs.getString("bdix_list", null))
            val listed = saved.ifEmpty {
                LiveScanner.parseCandidates(assets.open("bdix_live.txt").bufferedReader().use { it.readText() })
            }
            homeHandler.post { if (run == scanRun) showFound(cached, "চেনা সার্ভারগুলো দেখা হচ্ছে…", true) }
            // A network seen for the first time gets the big scan (the ISP's own blocks) by itself;
            // before, it ran only when "আবার স্ক্যান" was pressed, so a new ISP's server was often missed.
            val firstTime = prefs.getLong("scan_time_" + Integer.toHexString(key.hashCode()), 0) == 0L
            // The known list is checked first (about 15 seconds) and goes on even when Home is left: it is a few
            // hundred small page requests. Until 2.51 the slow port knocking ran first and the whole scan stopped
            // when Home was left, so automatic scans often checked nothing (dashboard "0/194").
            LiveScanner.resetKnownReport()
            val knownFound = ArrayList<LiveScanner.Server>()
            val knownOutcome = LiveScanner.scan(listed, { run != scanRun || isFinishing || isDestroyed }, { _, _ -> },
                { server -> synchronized(knownFound) { knownFound.add(server) }
                    homeHandler.post { if (run == scanRun) showFound((synchronized(knownFound) { knownFound.toList() } + cached).distinctBy { it.url.lowercase() }.sortedBy { it.name.lowercase() }, "স্ক্যান হচ্ছে…", true) } })
            android.util.Log.i("ISPTV-SCAN", "known list of $key: $knownOutcome")
            homeHandler.post { if (run == scanRun && onScreen) showFound(cached, "লোকাল নেটওয়ার্ক খোঁজা হচ্ছে…", true) }
            val local = LiveScanner.localCandidates(this, listed, wide = force || firstTime) { run != scanRun || isFinishing || isDestroyed || !onScreen }
            // Candidates a partial scan never reached go first this time.
            val leftKey = "scan_left_" + Integer.toHexString(key.hashCode())
            val leftBefore = prefs.getString(leftKey, "").orEmpty().split("\n").filter { it.isNotBlank() }.toHashSet()
            val knownAsked = listed.map { it.url }.toHashSet().apply { removeAll(knownOutcome.left.map { it.url }.toSet()) }
            val candidates = (local + listed).distinctBy { it.url.lowercase() }.filter { it.url !in knownAsked }
                .sortedByDescending { it.url in leftBefore }
            val found = ArrayList<LiveScanner.Server>(knownFound)
            fun snapshot() = synchronized(found) { found.sortedBy { it.name.lowercase() } }
            val rawOutcome = LiveScanner.scan(candidates, { run != scanRun || isFinishing || isDestroyed || !onScreen },
                { done, total ->
                    if (done % 10 == 0 && done < total) {
                        homeHandler.post { if (run == scanRun) showFound(snapshot(), "স্ক্যান হচ্ছে… $done/$total", true) }
                    }
                },
                { server ->
                    synchronized(found) { found.add(server) }
                    homeHandler.post { if (run == scanRun) showFound(snapshot(), "স্ক্যান হচ্ছে…", true) }
                })
            // The dashboard counts the known list and the local search together.
            val outcome = LiveScanner.ScanResult(rawOutcome.total + knownAsked.size, rawOutcome.completed + knownAsked.size,
                rawOutcome.discovered + knownFound.size, rawOutcome.timedOut || knownOutcome.timedOut, rawOutcome.cancelled,
                rawOutcome.left, rawOutcome.notStarted, rawOutcome.seconds + knownOutcome.seconds)
            android.util.Log.i("ISPTV-SCAN", "scan of $key: $outcome")
            saveScanDashboard(key, outcome, snapshot(), force || firstTime)
            prefs.edit().putString("scan_last_" + Integer.toHexString(key.hashCode()),
                "${System.currentTimeMillis()}\t${outcome.total}\t${outcome.completed}\t${outcome.discovered}\t${outcome.timedOut}\t${outcome.cancelled}").apply()
            // Only a scan that asked every candidate counts as this network's full scan (its time is saved).
            // A partial one (time limit, or Home was left) adds what it found to the last full result,
            // keeps the old full-scan time, and remembers the candidates it did not reach.
            // Saved even when Home was left: the known list's servers found meanwhile are kept.
            if (run == scanRun) {
                val full = outcome.completedFully
                val result = if (full) snapshot() else (snapshot() + cached).distinctBy { it.url.lowercase() }.sortedBy { it.name.lowercase() }
                saveFound(key, result)
                prefs.edit().apply {
                    if (full) putLong("scan_time_" + Integer.toHexString(key.hashCode()), System.currentTimeMillis())
                    putString(leftKey, outcome.left.joinToString("\n") { it.url })
                }.apply()
                val partNote = if (full) "" else "   •   আংশিক স্ক্যান ${outcome.completed}/${outcome.total}" +
                    (if (outcome.timedOut) " (সময় শেষ)" else "") + ", বাকিগুলো পরের স্ক্যানে আগে দেখা হবে"
                homeHandler.post {
                    if (run == scanRun) {
                        if (full) {
                            scannedKey = key
                            scannedAt = SystemClock.elapsedRealtime()
                        }
                        showFound(result, foundSummary(result) + partNote + LiveScanner.localShort().let { if (it.isEmpty()) "" else "   •   $it" }, true)
                        LiveScanner.localReport().takeIf { it.isNotEmpty() }?.let {
                            prefs.edit().putString("scan_report_${key.hashCode()}", it).apply()
                        }
                    }
                }
            }
            // The newest candidate list from GitHub is used from the next scan on.
            refreshPlaylists()
            val newList = LiveScanner.download(bdixListAddress)
            if (LiveScanner.parseCandidates(newList).size >= 20) prefs.edit().putString("bdix_list", newList).apply()
        }
    }

    private fun updateDates() {
        val now = Calendar.getInstance()
        englishDateView?.text = BanglaDate.english(now)
        banglaDateView?.text = BanglaDate.bangla(now)
    }

    // The last result is shown at once; a new one is fetched when it is 20 minutes old.
    // The saved weather has three lines (weather, place, source); Home shows the first two on one line.
    private fun setWeather(text: String) {
        val lines = text.lines()
        val place = lines.getOrNull(1)?.substringBefore(" • ")?.removePrefix("≈ ").orEmpty()
        weatherView?.text = if (lines.size >= 3) "${lines[0]}  •  $place" else text
    }

    private fun showSavedWeather() {
        val age = System.currentTimeMillis() - prefs.getLong("weather_time", 0)
        val saved = prefs.getString("weather_text", null)
        setWeather(if (saved != null && age < 3 * 3_600_000L) saved else "আবহাওয়া…\nOpen-Meteo.com")
    }

    private fun updateWeather() {
        showSavedWeather()
        val age = System.currentTimeMillis() - prefs.getLong("weather_time", 0)
        if (weatherBusy || age < 20 * 60_000L) return
        weatherBusy = true
        val request = ++weatherRequest
        val choice = prefs.getInt("weather_city", -1)
        thread {
            var text: String? = null
            try {
                val place = Weather.cities.getOrNull(choice) ?: Weather.locate()
                val (temperature, humidity, code) = Weather.current(place)
                val mark = if (choice < 0) "≈ " else ""
                text = "${BanglaDate.digits(temperature)}°C  ${Weather.describe(code)}\n" +
                    "$mark${place.name} • আর্দ্রতা ${BanglaDate.digits(humidity)}%\nOpen-Meteo.com"
            } catch (e: Exception) {
                // No internet, or the service did not answer. It is tried again in a minute.
            }
            homeHandler.post {
                if (request != weatherRequest) return@post
                weatherBusy = false
                if (text != null) {
                    prefs.edit().putString("weather_text", text)
                        .putLong("weather_time", System.currentTimeMillis()).apply()
                    setWeather(text)
                } else if (System.currentTimeMillis() - prefs.getLong("weather_time", 0) >= 3 * 3_600_000L) {
                    setWeather("আবহাওয়া পাওয়া যায়নি\nজায়গা বাছতে OK চাপুন")
                }
            }
        }
    }

    private fun chooseWeatherPlace() {
        val names = arrayOf("স্বয়ংক্রিয় (ইন্টারনেট থেকে আনুমানিক)") + Weather.cities.map { it.name }
        AlertDialog.Builder(this)
            .setTitle("আবহাওয়ার জায়গা")
            .setSingleChoiceItems(names, prefs.getInt("weather_city", -1) + 1) { dialog, which ->
                prefs.edit().putInt("weather_city", which - 1)
                    .remove("weather_text").remove("weather_time").apply()
                // Drops any answer still on its way for the old place.
                weatherRequest++
                weatherBusy = false
                updateWeather()
                dialog.dismiss()
            }
            .show()
    }

    private fun gradient(from: String, to: String, stroke: Int, strokeDp: Int) = GradientDrawable(
        GradientDrawable.Orientation.TL_BR, intArrayOf(Color.parseColor(from), Color.parseColor(to))
    ).apply {
        cornerRadius = dp(22).toFloat()
        setStroke(dp(strokeDp), stroke)
    }

    // ---------------------------------------------------------------- Player

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 78 && resultCode == RESULT_FIRST_USER) {
            localPageUntil = SystemClock.uptimeMillis() + 3_600_000L
            openSource(Source.LOCAL)
        }
        if (requestCode == 77 && resultCode == RESULT_FIRST_USER) {
            // The website's own player is used this time only (2 minutes, so that the same tap does not loop).
            // It used to stay for an hour: one failed list read kept every channel on the website's player,
            // which looks poor next to the app's own player.
            jatraPageUntil = SystemClock.uptimeMillis() + 120_000L
            openSource(Source.JATRAPALA)
        }
    }

    private fun openSource(item: Source) {
        RadioPlayback.stop(this)
        // A scan of the network stops when a channel is opened.
        scanRun++
        if (item == Source.YOUTUBE) {
            prefs.edit().putString("last_source", item.key).apply()
            startActivity(Intent(this, YouTubeActivity::class.java))
            return
        }
        if (item == Source.LOCAL && SystemClock.uptimeMillis() > localPageUntil) {
            // Local ISP TV plays in the native player. If its channel list cannot be read, its own page opens.
            prefs.edit().putString("last_source", item.key).apply()
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, LiveServerActivity::class.java)
                .putExtra("url", "http://172.17.50.112/").putExtra("name", "Local ISP TV")
                .putExtra("fallback", true), 78)
            return
        }
        if (item == Source.JATRAPALA && SystemClock.uptimeMillis() > jatraPageUntil) {
            // Jatrapala plays in the native player. If its channel list cannot be read, the website's own player opens.
            prefs.edit().putString("last_source", item.key).apply()
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, LiveServerActivity::class.java)
                .putExtra("url", "http://jatrapala.com/live-tv.html").putExtra("name", "Jatrapala Live TV")
                .putExtra("jatra", true), 77)
            return
        }
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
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
            WebSafety.harden(web)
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
                dimView?.bringToFront()
                enterImmersiveMode()
            }

            override fun onHideCustomView() {
                hideCustomView()
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                WebSafety.blocked(request?.url?.toString())
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (url == "about:blank") return
                loadFailed = false
                jatraShown = false
                jatraStable = 0
                cancelPagePoll()
                if (item == Source.JATRAPALA && !jatraFallback) showCover("চ্যানেল চালু হচ্ছে…")
                showStatus("${item.title} চালু হচ্ছে…", 0)
            }

            // The page has started drawing; adverts and other files may still be loading.
            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (url == "about:blank" || loadFailed) return
                if (item == Source.JATRAPALA && jatraChannels.isNotEmpty()) showJatraPlayer(false)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (url == "about:blank" || loadFailed) return
                if (item == Source.LOCAL) {
                    val saved = prefs.getInt("last_channel", 0)
                    view?.evaluateJavascript(localTvScript.replace("__SAVED_CHANNEL__", saved.toString()), null)
                }
                view?.requestFocus()
                if (item == Source.JATRAPALA) {
                    if (jatraChannels.isNotEmpty()) showJatraPlayer(true) else if (!jatraFallback) findJatraChannels()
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
        val dim = View(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(dim, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        dimView = dim
        val controls = buildTouchControls()
        root.addView(controls, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL
        ).apply { marginEnd = dp(24) })
        coverView = cover
        touchControls = controls

        val status = label("", 20f, Color.WHITE, true).apply {
            setPadding(dp(24), dp(12), dp(24), dp(12))
            maxWidth = dp(520)
            background = gradient("#EE0E1A2E", "#CC05080F", Color.parseColor("#88D9B56B"), 1)
            visibility = View.GONE
            elevation = dp(8).toFloat()
        }
        root.addView(status, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START
        ).apply { setMargins(dp(32), 0, dp(32), dp(28)) })

        webView = web
        playerRoot = root
        statusView = status
        setContentView(root)
        enterImmersiveMode()
        applyBrightness()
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
        channelPanel = null
        panelList = null
        panelHeader = null
        coverView = null
        touchControls = null
        playerRoot = null
        statusView = null
        dimView = null
        brightnessMode = false
        ignoreOkRelease = false
        brightnessSwipe = false
        setScreenBrightness(-1)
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
        val now = SystemClock.uptimeMillis()
        if (now - lastLocalChange < 700) {
            remember("ignored repeat after ${now - lastLocalChange} ms")
            return
        }
        lastLocalChange = now
        webView?.evaluateJavascript(
            "window.__ispTvChangeChannel ? window.__ispTvChangeChannel($direction) : 0"
        ) { result ->
            val number = result?.toIntOrNull() ?: 0
            remember("direction $direction -> channel $number")
            if (number > 0) {
                prefs.edit().putInt("last_channel", number).apply()
                showStatus("Channel $number", 2000)
                handler.removeCallbacks(localReport)
                handler.postDelayed(localReport, 2000)
            } else {
                showStatus("চ্যানেল বোতাম পাওয়া যায়নি", 2000)
            }
        }
    }

    /** Opens the current source again. The last watched channel comes back. */
    private fun refreshPlayer() {
        val item = source ?: return
        val now = SystemClock.uptimeMillis()
        // A second press would only start the same loading again.
        if (now - lastRefresh < 3000) return
        lastRefresh = now
        jatraRecoveredUrl = null
        jatraDeadSince = 0L
        jatraDeadSwitches = 0
        remember("manual refresh")
        openSource(item)
        showStatus("রিফ্রেশ হচ্ছে…", 0)
    }

    private fun remember(line: String) {
        remoteLog.addLast("${SystemClock.uptimeMillis() % 100_000} $line")
        while (remoteLog.size > 12) remoteLog.removeFirst()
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
    private fun pollPage(script: String, tries: Int, done: (String) -> Boolean, failed: () -> Unit,
                         interval: Long = 1000) {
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
                            handler.postDelayed(self, interval)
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
                // Pictures are hidden behind the player, so they are not downloaded from here on.
                webView?.settings?.loadsImagesAutomatically = false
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

    // A Jatrapala channel playing in the website's player goes to "recently watched" too,
    // kept like the native player keeps it, so that Home opens it again.
    private fun rememberJatra() {
        val (url, name) = jatraChannels.getOrNull(jatraIndex) ?: return
        val entry = JSONObject().put("name", name.ifBlank { "Jatrapala" }).put("url", url).put("group", "Live TV")
            .put("logo", "").put("res", 0).put("src", "http://jatrapala.com/live-tv.html").put("srcName", "Jatrapala Live TV")
            .put("flags", JSONObject().put("jatra", true))
        val old = try { JSONArray(prefs.getString("recent_items", "[]")) } catch (e: Exception) { JSONArray() }
        if (old.optJSONObject(0)?.optString("url") == url) return
        val out = JSONArray().put(entry)
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (item.optString("url") == url || out.length() >= 12) continue
            out.put(item)
        }
        prefs.edit().putString("recent_items", out.toString()).apply()
        showStatus("✓ $name সম্প্রতি দেখায় রাখা হলো", 2500)
    }

    private fun stopJatraWatch() {
        handler.removeCallbacks(jatraWatchdog)
        handler.removeCallbacks(jatraHealth)
    }

    private fun recoverJatra() {
        stopJatraWatch()
        // A connection error has its own retry.
        if (source != Source.JATRAPALA || webView == null || loadFailed) return
        val url = jatraChannels.getOrNull(jatraIndex)?.first ?: return
        jatraDeadSince = 0L
        jatraDeadSwitches = 0
        if (jatraRecoveredUrl == url) {
            coverView?.visibility = View.GONE
            showStatus("এই চ্যানেলটি চালু হচ্ছে না। অন্য চ্যানেলে যান।", 6000)
            return
        }
        jatraRecoveredUrl = url
        remember("jatrapala auto refresh, channel ${jatraIndex + 1}")
        // The channel being opened is saved, so it opens again after the list has loaded.
        openSource(Source.JATRAPALA)
        showStatus("চ্যানেল আসছিল না, প্লেয়ার রিফ্রেশ হচ্ছে…", 0)
    }

    private fun openJatraChannel(index: Int) {
        val channel = jatraChannels.getOrNull(index) ?: return
        jatraIndex = index
        prefs.edit().putString("last_jatra_url", channel.first).apply()
        cancelPagePoll()
        handler.removeCallbacks(retryLoad)
        jatraShown = false
        jatraStable = 0
        showCover("চ্যানেল চালু হচ্ছে…")
        stopJatraWatch()
        if (jatraRecoveredUrl != channel.first) jatraRecoveredUrl = null
        val now = SystemClock.uptimeMillis()
        if (jatraDeadSince == 0L) jatraDeadSince = now
        jatraDeadSwitches++
        // Marks the old page, whose video may keep playing until the new page arrives.
        webView?.evaluateJavascript("window.__ispTvOld = true", null)
        webView?.loadUrl(channel.first)
        // Several changes over half a minute with nothing playing: refresh without waiting longer.
        if (jatraDeadSwitches >= 3 && now - jatraDeadSince > 30_000) {
            loadFailed = false
            recoverJatra()
            return
        }
        handler.postDelayed(jatraHealth, 4000)
        handler.postDelayed(jatraWatchdog, 20_000)
    }

    private fun showJatraPlayer(pageDone: Boolean) {
        var found = 0
        // Applied several times because players are often rebuilt while the page loads.
        pollPage(jatraPlayerScript.replace("__PAGE_DONE__", pageDone.toString()), if (pageDone) 60 else 80, { result ->
            val state = result.toIntOrNull() ?: 0
            if (state == 0) {
                jatraStable = 0
            } else {
                jatraStable++
                found++
            }
            // A playing video is shown at once. A frame that cannot be checked waits about a second.
            // The website itself is already hidden, so showing the player early does not show the page.
            // The last condition keeps the cover from staying if the player never settles.
            if (!jatraShown && (state == 2 || jatraStable >= 3 || found >= 12)) revealJatraPlayer()
            found >= 20
        }, {
            // Before the page has finished, a later attempt is still coming.
            if (pageDone && !jatraShown) {
                coverView?.visibility = View.GONE
                if (found == 0) showStatus("ভিডিও প্লেয়ার শনাক্ত হয়নি", 4000)
            }
        }, 250)
    }

    // The cover is removed only after WebView has drawn the full-screen player.
    private fun revealJatraPlayer() {
        val web = webView ?: return
        jatraShown = true
        web.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (webView !== web || !jatraShown) return
                coverView?.visibility = View.GONE
                val name = jatraChannels.getOrNull(jatraIndex)?.second.orEmpty()
                showStatus("${jatraIndex + 1}/${jatraChannels.size}  $name", 2500)
            }
        })
    }

    private fun channelsAvailable(): Boolean =
        source == Source.LOCAL || (source == Source.JATRAPALA && jatraChannels.size >= 2)

    private fun showPageInfo() {
        val web = webView ?: return
        web.evaluateJavascript(pageReportScript) { result ->
            val data = try { JSONObject(result ?: "{}") } catch (e: Exception) { JSONObject() }
            val boost = data.remove("soundBoost") as? String ?: "-"
            val page = data.toString(2)
            val report = "ISP TV 2.32\nsound boost: $boost\n" +
                "source: ${source?.key}\nchannels found: ${jatraChannels.size}\n" +
                "stream: ${lastStreamUrl?.substringBefore('?') ?: "-"}\n" +
                "remote:\n${remoteLog.joinToString("\n")}\n$page"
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

    // ---------------------------------------------------------------- Channel list

    private val allCategory = "All Channels"
    private val favouriteCategory = "★ Favourites"

    // Categories are guessed from the channel name, so some may be wrong.
    private val categoryRules = listOf(
        "News" to Regex("news|খবর|সংবাদ|somoy|jamuna|ekattor|independent|\\bdbc\\b|channel ?24|\\bcnn\\b|\\bbbc\\b|jazeera|সময়|যমুনা", RegexOption.IGNORE_CASE),
        "Sports" to Regex("sport|cricket|football|\\bespn\\b|willow|খেলা", RegexOption.IGNORE_CASE),
        "Kids" to Regex("kids|cartoon|\\bnick\\b|pogo|disney|hungama|duronto|দুরন্ত", RegexOption.IGNORE_CASE),
        "Music" to Regex("music|\\bmtv\\b|9xm|gaan|সঙ্গীত|গান", RegexOption.IGNORE_CASE),
        "Movies" to Regex("movie|cinema|\\bfilms?\\b|সিনেমা", RegexOption.IGNORE_CASE),
        "Religious" to Regex("islam|quran|peace ?tv|madani|makkah|madina|ইসলাম", RegexOption.IGNORE_CASE)
    )

    private fun categoryOf(name: String): String =
        categoryRules.firstOrNull { it.second.containsMatchIn(name) }?.first ?: "Other"

    private fun favourites(): Set<String> = prefs.getStringSet("favourites", emptySet()) ?: emptySet()

    private fun favouriteKey(channel: Channel) = "${source?.key}|${channel.id}"

    private fun openChannelList() {
        if (channelPanel != null) return
        if (source == Source.JATRAPALA) {
            val list = jatraChannels.mapIndexed { i, c ->
                Channel(c.first, i + 1, c.second.ifBlank { "Channel ${i + 1}" })
            }
            showChannelPanel(list, jatraChannels.getOrNull(jatraIndex)?.first)
            return
        }
        val web = webView ?: return
        web.evaluateJavascript(
            "[window.__ispTvList ? window.__ispTvList() : [], window.__ispTvCurrent || 0]"
        ) { result ->
            if (webView === web && channelPanel == null) {
                try {
                    val data = JSONArray(result)
                    val numbers = data.getJSONArray(0)
                    val list = List(numbers.length()) { i ->
                        val n = numbers.getInt(i)
                        Channel(n.toString(), n, "Channel $n")
                    }
                    showChannelPanel(list, data.getInt(1).toString())
                } catch (e: Exception) {
                    showStatus("চ্যানেল তালিকা পাওয়া যায়নি", 2000)
                }
            }
        }
    }

    private fun showChannelPanel(channels: List<Channel>, currentId: String?) {
        val root = playerRoot ?: return
        if (channels.isEmpty()) {
            showStatus("চ্যানেল তালিকা পাওয়া যায়নি", 2000)
            return
        }
        panelChannels = channels
        val names = channels.map { categoryOf(it.name) }.toSet()
        // Named categories appear only when at least one channel name matches.
        val matched = categoryRules.map { it.first }.filter { it in names }
        panelCategories = listOf(allCategory, favouriteCategory) + matched +
            (if (matched.isNotEmpty() && "Other" in names) listOf("Other") else emptyList())
        panelCategory = 0

        // A tap outside the panel closes it.
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#55000000"))
            isClickable = true
            elevation = dp(20).toFloat()
            setOnClickListener { closeChannelPanel() }
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(14), dp(14), dp(14), dp(10))
            setBackgroundColor(Color.parseColor("#F20A111E"))
        }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        fun arrow(text: String, step: Int) = label(text, 22f, Color.parseColor("#D9B56B"), true).apply {
            setPadding(dp(12), dp(4), dp(12), dp(4))
            isClickable = true
            setOnClickListener { switchCategory(step) }
        }
        val header = label("", 17f, Color.WHITE, true)
        top.addView(arrow("◀", -1))
        top.addView(header, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(arrow("▶", 1))
        column.addView(top)

        val list = ListView(this).apply {
            divider = null
            isVerticalScrollBarEnabled = false
            selector = rounded(Color.parseColor("#551677C8"), Color.parseColor("#F2D18B"), 2)
            setDrawSelectorOnTop(true)
            setOnItemClickListener { _, _, position, _ -> panelShown.getOrNull(position)?.let { selectChannel(it) } }
            setOnItemLongClickListener { _, _, position, _ ->
                panelShown.getOrNull(position)?.let { toggleFavourite(it) }
                true
            }
        }
        column.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        column.addView(label("◀ ▶ Category  •  OK Play  •  Hold OK ★  •  Back", 11f, Color.parseColor("#8396AD")))

        val width = minOf(dp(380), (resources.displayMetrics.widthPixels * 0.65f).toInt())
        scrim.addView(column, FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
        root.addView(scrim, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        channelPanel = scrim
        panelList = list
        panelHeader = header
        touchControls?.visibility = View.GONE
        statusView?.visibility = View.GONE
        fillChannelList(currentId)
        list.requestFocus()
    }

    private fun fillChannelList(focusId: String?) {
        val list = panelList ?: return
        val category = panelCategories.getOrNull(panelCategory) ?: return
        val saved = favourites()
        panelShown = when (category) {
            allCategory -> panelChannels
            favouriteCategory -> panelChannels.filter { favouriteKey(it) in saved }
            else -> panelChannels.filter { categoryOf(it.name) == category }
        }
        panelHeader?.text = if (panelShown.isEmpty()) "$category\nখালি: All-এ OK ধরে রেখে যোগ করুন"
            else "$category  (${panelShown.size})"
        val shown = panelShown
        list.adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(position: Int): Any = shown[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val row = (convertView as? TextView) ?: label("", 17f, Color.WHITE).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    minHeight = dp(48)
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                }
                val channel = shown[position]
                val star = if (favouriteKey(channel) in saved) "  ★" else ""
                row.text = "${channel.number}   ${channel.name}$star"
                return row
            }
        }
        val index = shown.indexOfFirst { it.id == focusId }
        list.setSelection(if (index < 0) 0 else index)
    }

    private fun switchCategory(step: Int) {
        if (panelCategories.isEmpty()) return
        panelCategory = (panelCategory + step + panelCategories.size) % panelCategories.size
        fillChannelList(null)
        panelList?.requestFocus()
    }

    private fun toggleFavourite(channel: Channel) {
        val updated = HashSet(favourites())
        val key = favouriteKey(channel)
        if (!updated.remove(key)) updated.add(key)
        prefs.edit().putStringSet("favourites", updated).apply()
        fillChannelList(channel.id)
    }

    private fun closeChannelPanel() {
        val panel = channelPanel ?: return
        channelPanel = null
        panelList = null
        panelHeader = null
        playerRoot?.removeView(panel)
        webView?.requestFocus()
    }

    private fun selectChannel(channel: Channel) {
        closeChannelPanel()
        if (source == Source.JATRAPALA) {
            val index = jatraChannels.indexOfFirst { it.first == channel.id }
            if (index >= 0) openJatraChannel(index)
            return
        }
        webView?.evaluateJavascript(
            "window.__ispTvSelect ? window.__ispTvSelect(${channel.number}) : 0"
        ) { result ->
            if (result == channel.number.toString()) {
                prefs.edit().putInt("last_channel", channel.number).apply()
                showStatus("CH ${channel.number}", 2000)
            }
        }
    }

    // ---------------------------------------------------------------- Brightness

    private val lowestBrightness get() = if (hasTouch) 5 else 20

    private fun brightness(): Int {
        if (!hasTouch) return prefs.getInt("tv_brightness", 100)
        if (phoneBrightness >= 0) return phoneBrightness
        // Starts from the phone's own level. Reading it needs no permission.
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
            // At 100% the layer is removed completely.
            dimView?.visibility = if (value >= 100) View.GONE else View.VISIBLE
            dimView?.alpha = (100 - value) / 100f
        }
    }

    /** Changes only this app's window. -1 gives the screen back to the phone's setting. */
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
        showStatus("☀ ব্রাইটনেস ${brightness()}%\n▲ ▼ কমান-বাড়ান   •   OK = শেষ", 5000)
    }

    private fun closeBrightnessMode() {
        brightnessMode = false
        handler.removeCallbacks(leaveBrightnessMode)
        showStatus("☀ ব্রাইটনেস ${brightness()}%", 1500)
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
            column.addView(button, LinearLayout.LayoutParams(dp(72), dp(46)).apply { setMargins(0, dp(3), 0, dp(3)) })
        }
        add("☰") { openChannelList() }
        add("CH ▲") { changeChannel(1) }
        add("CH ▼") { changeChannel(-1) }
        add("⟳") { refreshPlayer() }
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
    // A swipe that starts in the left quarter of the screen changes the brightness instead.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (webView != null && channelPanel == null) {
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                touchStartX = event.rawX
                touchStartY = event.rawY
                touchStartedOnControls = isInside(touchControls, event.rawX, event.rawY)
                brightnessSwipe = false
                touchInBrightnessZone = !touchStartedOnControls
                    && event.rawX < window.decorView.width * 0.25f
                if (touchInBrightnessZone) brightnessAtTouch = brightness()
                revealTouchControls()
            } else if (action == MotionEvent.ACTION_MOVE && touchInBrightnessZone && event.pointerCount == 1) {
                val dx = event.rawX - touchStartX
                val dy = event.rawY - touchStartY
                if (!brightnessSwipe && Math.abs(dy) > dp(24) && Math.abs(dy) > Math.abs(dx) * 1.5f) {
                    brightnessSwipe = true
                }
                if (brightnessSwipe) {
                    // A swipe over most of the screen height covers the whole range.
                    val change = (-dy / (window.decorView.height.coerceAtLeast(1) * 0.8f) * 100).toInt()
                    setBrightness(brightnessAtTouch + change)
                    showStatus("☀ ব্রাইটনেস ${brightness()}%", 1500)
                }
            } else if (action == MotionEvent.ACTION_UP && !touchStartedOnControls && !touchInBrightnessZone
                    && channelsAvailable()) {
                val dx = event.rawX - touchStartX
                val dy = event.rawY - touchStartY
                if (Math.abs(dy) > dp(70) && Math.abs(dy) > Math.abs(dx) * 1.5f) {
                    changeChannel(if (dy < 0) 1 else -1)
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    // ---------------------------------------------------------------- Remote

    // Keys are handled here so that WebView cannot take them first.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (webView == null) return radioBarKey(event) || super.dispatchKeyEvent(event)
        val firstPress = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (firstPress) remember("key ${KeyEvent.keyCodeToString(event.keyCode)} scan ${event.scanCode}")

        val okKey = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        // The button that opened brightness mode is still held down; its release does nothing.
        if (okKey && ignoreOkRelease) {
            if (event.action == KeyEvent.ACTION_UP) ignoreOkRelease = false
            return true
        }
        if (brightnessMode) {
            val change = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT -> 10
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT -> -10
                else -> 0
            }
            if (change != 0) {
                // Only the press changes the level; holding the button keeps changing it.
                if (event.action == KeyEvent.ACTION_DOWN) {
                    setBrightness(brightness() + change)
                    showBrightnessMode()
                }
                return true
            }
            if (okKey || event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) closeBrightnessMode()
                return true
            }
        }

        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (channelPanel != null) {
                    closeChannelPanel()
                } else if (customView != null) {
                    hideCustomView()
                } else {
                    closePlayer()
                    showHome()
                }
            }
            return true
        }

        val isOk = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER

        // While the list is open, Up/Down/OK go to the list and Left/Right change category.
        if (channelPanel != null) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (firstPress) switchCategory(if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                    true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (firstPress) closeChannelPanel()
                    true
                }
                else -> super.dispatchKeyEvent(event)
            }
        }

        if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_INFO) {
            if (firstPress) showPageInfo()
            return true
        }

        // Right refreshes. In the website fallback it keeps moving through the page, unless loading failed.
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && customView == null && (channelsAvailable() || loadFailed)) {
            if (event.action == KeyEvent.ACTION_UP) refreshPlayer()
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
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && customView == null) {
                if (event.action == KeyEvent.ACTION_UP) openChannelList()
                return true
            }
            if (isOk && customView == null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 1) {
                    ignoreOkRelease = true
                    showBrightnessMode()
                } else if (event.action == KeyEvent.ACTION_UP) {
                    showStatus("◀ চ্যানেল লিস্ট   •   ▶ রিফ্রেশ   •   OK চেপে ধরুন: ব্রাইটনেস", 3000)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------- Lifecycle

    override fun onStart() {
        super.onStart()
        showCrashNote()
        onScreen = true
        RadioPlayback.listen(radioChanged)
        // Coming back to the app also starts on Home.
        if (reloadOnStart) {
            closePlayer()
            showHome()
        } else if (webView == null) {
            // Back from a channel list: Home shows the channels just watched.
            if (savedChannels() != homeShown) showHome()
            homeHandler.removeCallbacks(homeTick)
            homeHandler.post(homeTick)
        }
        if (webView == null) attachRadioBar()
    }

    /** After a fault, Home shows what happened once, so that it can be sent to be fixed. */
    private fun showCrashNote() {
        val note = CrashGuard.takeNote() ?: return
        AlertDialog.Builder(this)
            .setTitle("অ্যাপে একটা সমস্যা ধরা পড়েছিল")
            .setMessage("এই লেখাটার স্ক্রিনশট বা কপি পাঠালে সমস্যাটা ঠিক করা যাবে।\n\n" + note.take(1800))
            .setPositiveButton("কপি করুন") { _, _ ->
                val clip = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clip.setPrimaryClip(android.content.ClipData.newPlainText("ISP TV error", note))
                android.widget.Toast.makeText(this, "কপি হয়েছে", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ঠিক আছে", null)
            .show()
    }

    // ---------------------------------------------------------------- The radio bar on Home

    private var radioBar: View? = null
    private val radioChanged: () -> Unit = { if (onScreen && webView == null) attachRadioBar() }

    /** While a radio plays, a small bar at the bottom of Home: tap to open it, ❚❚ to pause, ✕ to stop it. */
    private var radioClose: View? = null
    private var focusBeforeRadio: View? = null

    /**
     * Home on a TV: ▼ from the lowest row goes straight to the radio bar's ✕ (it used to be reached only by
     * walking through every recent channel to the end of the row). ▲ from the bar goes back where it came from.
     */
    private fun radioBarKey(event: KeyEvent): Boolean {
        val bar = radioBar ?: return false
        val close = radioClose ?: return false
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val focus = currentFocus
        val inBar = focus != null && generateSequence(focus as View?) { it.parent as? View }.any { it === bar }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !inBar) {
            val here = IntArray(2).also { focus?.getLocationOnScreen(it) }
            val next = focus?.focusSearch(View.FOCUS_DOWN)
            val there = IntArray(2).also { next?.getLocationOnScreen(it) }
            // No row below (nothing found, only sideways, or the bar itself): the ✕ takes the focus.
            val lowest = focus == null || next == null || there[1] <= here[1] ||
                generateSequence(next as View?) { it.parent as? View }.any { it === bar }
            if (lowest) {
                focusBeforeRadio = focus
                close.requestFocus()
                return true
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && inBar) {
            focusBeforeRadio?.takeIf { it.isAttachedToWindow && it.isShown }?.let { it.requestFocus(); return true }
        }
        return false
    }

    private fun attachRadioBar() {
        val content = findViewById<FrameLayout>(android.R.id.content) ?: return
        radioBar?.let { content.removeView(it) }
        radioBar = null
        radioClose = null
        if (!RadioPlayback.active || webView != null) return
        val gold = Color.parseColor("#F5C249")
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(8), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#F2121D33"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(2), Color.parseColor("#8C6F2A"))
            }
            elevation = dp(8).toFloat()
            isClickable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, RadioActivity::class.java)) }
        }
        bar.addView(TextView(this).apply {
            text = "♪"
            textSize = 20f
            setTextColor(gold)
        })
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        words.addView(TextView(this).apply {
            text = RadioPlayback.name
            textSize = 15f
            maxLines = 1
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(gold)
        })
        words.addView(TextView(this).apply {
            text = RadioPlayback.song.ifEmpty { if (RadioPlayback.playing) "রেডিও চলছে  •  খুলতে চাপুন" else "থেমে আছে" }
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#B9C3D6"))
        })
        bar.addView(words, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        fun button(label: String, action: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            isFocusable = true
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Color.parseColor("#3A2E12")); setStroke(dp(2), gold)
                })
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            setOnClickListener { action() }
            bar.addView(this, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        button(if (RadioPlayback.playing) "❚❚" else "▶") { RadioPlayback.toggle() }
        radioClose = button("✕") { RadioPlayback.stop(this) }
        val upright = hasTouch && resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        val params = FrameLayout.LayoutParams(
            if (upright) FrameLayout.LayoutParams.MATCH_PARENT else dp(420), FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or (if (upright) Gravity.CENTER_HORIZONTAL else Gravity.END)
        ).apply { setMargins(dp(12), 0, dp(12), if (upright) dp(78) else dp(44)) }
        content.addView(bar, params)
        radioBar = bar
    }

    private fun savedChannels() = prefs.getString("recent_items", "") + "|" + prefs.getString("fav_items", "")

    // Stop the stream in the background.
    override fun onStop() {
        // A scan stops when Home is left (a channel, YouTube): it would slow what is being watched.
        onScreen = false
        RadioPlayback.unlisten(radioChanged)
        homeHandler.removeCallbacks(homeTick)
        if (webView != null) {
            handler.removeCallbacksAndMessages(null)
            hideCustomView()
            closeChannelPanel()
            webView?.loadUrl("about:blank")
            webView?.onPause()
            reloadOnStart = true
        }
        super.onStop()
    }

    // Turning a phone redraws Home for the new shape; a playing channel stays as it is.
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (webView == null) showHome()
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
        homeHandler.removeCallbacksAndMessages(null)
        closePlayer()
        super.onDestroy()
    }
}
