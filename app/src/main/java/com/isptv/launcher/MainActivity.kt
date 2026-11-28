package com.isptv.launcher

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var webView: WebView
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var currentSource = ""

    private val jatrapalaUrl = "http://jatrapala.com/live-tv.html"
    private val localIspUrl = "http://172.17.50.112"

    // The local portal visibly labels its in-player channel controls "Channel 1", etc.
    // Keep the page's own channel logic and trigger those controls from the TV remote.
    private val localTvScript = """
        (function() {
          if (window.__ispTvEnhancerInstalled) return;
          window.__ispTvEnhancerInstalled = true;
          var style = document.createElement('style');
          style.id = 'isp-tv-fullscreen-style';
          style.textContent = 'html,body{margin:0!important;padding:0!important;background:#000!important;overflow:hidden!important}'
            + 'video,iframe{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;max-width:100vw!important;max-height:100vh!important;object-fit:contain!important;z-index:2147483000!important;background:#000!important;border:0!important}';
          document.documentElement.appendChild(style);
          window.__ispTvChangeChannel = function(direction) {
            var nodes = Array.from(document.querySelectorAll('button,a,[role=button],input[type=button],div,span'))
              .filter(function(el) {
                if (!el || !el.getBoundingClientRect) return false;
                var t = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim();
                return /^Channel\s*\d+$/i.test(t) && el.getClientRects().length;
              });
            // Prefer the smallest clickable element for each visible Channel N label.
            var byNumber = {};
            nodes.forEach(function(el) {
              var t = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim();
              var n = parseInt(t.replace(/[^0-9]/g,''),10);
              if (!n) return;
              if (!byNumber[n] || el.querySelectorAll('*').length < byNumber[n].querySelectorAll('*').length) byNumber[n] = el;
            });
            var nums = Object.keys(byNumber).map(Number).sort(function(a,b){return a-b;});
            if (!nums.length) return false;
            var active = document.activeElement;
            var activeText = active ? (active.innerText || '').trim() : '';
            var activeNum = parseInt(activeText.replace(/[^0-9]/g,''),10);
            var idx = nums.indexOf(activeNum);
            if (idx < 0) idx = 0;
            idx = (idx + (direction > 0 ? 1 : -1) + nums.length) % nums.length;
            var target = byNumber[nums[idx]];
            target.click();
            return true;
          };
        })();
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHome()
    }

    private fun showHome() {
        exitImmersiveMode()
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 32, 48, 32)
            setBackgroundColor(0xFF101820.toInt())
        }
        root.addView(TextView(this).apply {
            text = "▶  ISP TV"
            textSize = 38f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 28)
        })
        addHomeButton("Jatrapala Live TV") { openWeb(jatrapalaUrl, "jatrapala") }
        addHomeButton("Local ISP TV") { openWeb(localIspUrl, "local") }
        root.addView(TextView(this).apply {
            text = "Select a TV source  •  Use OK to open"
            textSize = 16f
            setTextColor(0xFFB8C4CE.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 0)
        })
        setContentView(root)
    }

    private fun addHomeButton(label: String, action: () -> Unit) {
        val button = Button(this).apply {
            text = label
            textSize = 20f
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { action() }
        }
        root.addView(button, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 76
        ).apply { setMargins(0, 10, 0, 10) })
    }

    private fun openWeb(url: String, source: String) {
        currentSource = source
        webView = WebView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                val container = android.widget.FrameLayout(this@MainActivity).apply {
                    setBackgroundColor(0xFF000000.toInt())
                    addView(view, android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                    ))
                }
                setContentView(container)
                enterImmersiveMode()
            }

            override fun onHideCustomView() {
                val old = customView ?: return
                (old.parent as? android.view.ViewGroup)?.removeView(old)
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                setContentView(webView)
                enterImmersiveMode()
                webView.requestFocus()
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, pageUrl: String?) {
                super.onPageFinished(view, pageUrl)
                if (currentSource == "local") {
                    webView.evaluateJavascript(localTvScript, null)
                }
                webView.requestFocus()
            }
        }
        setContentView(webView)
        enterImmersiveMode()
        webView.loadUrl(url)
        webView.requestFocus()
    }

    private fun enterImmersiveMode() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }

    private fun exitImmersiveMode() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::webView.isInitialized && customView == null) {
            if (currentSource == "local" &&
                (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP ||
                 keyCode == KeyEvent.KEYCODE_DPAD_UP)) {
                webView.evaluateJavascript("window.__ispTvChangeChannel && window.__ispTvChangeChannel(1)", null)
                return true
            }
            if (currentSource == "local" &&
                (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN ||
                 keyCode == KeyEvent.KEYCODE_DPAD_DOWN)) {
                webView.evaluateJavascript("window.__ispTvChangeChannel && window.__ispTvChangeChannel(-1)", null)
                return true
            }
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && ::webView.isInitialized) {
            if (customView != null) {
                (webView.webChromeClient as? WebChromeClient)?.onHideCustomView()
            } else if (webView.canGoBack()) {
                webView.goBack()
            } else {
                webView.destroy()
                showHome()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
