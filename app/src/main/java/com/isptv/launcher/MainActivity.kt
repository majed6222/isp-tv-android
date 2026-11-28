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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var webView: WebView
    private lateinit var fullScreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val jatrapalaUrl = "http://jatrapala.com/live-tv.html"
    private val localIspUrl = "http://172.17.50.112"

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
            text = "ISP TV"
            textSize = 38f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 28)
        })
        addHomeButton("Jatrapala Live TV") { openWeb(jatrapalaUrl) }
        addHomeButton("Local ISP TV") { openWeb(localIspUrl) }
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

    private fun openWeb(url: String) {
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
                fullScreenContainer = FrameLayout(this@MainActivity).apply {
                    setBackgroundColor(0xFF000000.toInt())
                    addView(view, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    ))
                }
                setContentView(fullScreenContainer)
                enterImmersiveMode()
            }

            override fun onHideCustomView() {
                if (customView == null) return
                fullScreenContainer.removeView(customView)
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                setContentView(webView)
                enterImmersiveMode()
                webView.requestFocus()
            }
        }
        webView.webViewClient = WebViewClient()
        setContentView(webView)
        enterImmersiveMode()
        webView.loadUrl(url)
        webView.requestFocus()
    }

    private fun enterImmersiveMode() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    private fun exitImmersiveMode() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::webView.isInitialized && customView == null) {
            val mappedCode = when (keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> KeyEvent.KEYCODE_DPAD_UP
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
                else -> keyCode
            }
            if (mappedCode != keyCode) {
                val original = event ?: KeyEvent(KeyEvent.ACTION_DOWN, mappedCode)
                return webView.dispatchKeyEvent(
                    KeyEvent(original.downTime, original.eventTime, original.action,
                        mappedCode, original.repeatCount, original.metaState,
                        original.deviceId, original.scanCode, original.flags,
                        original.source)
                )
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
