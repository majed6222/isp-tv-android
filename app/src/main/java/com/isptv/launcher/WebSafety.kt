package com.isptv.launcher

import android.net.Uri
import android.webkit.WebView

/**
 * Limits for the app's web views, which show channel web pages the app does not control.
 * No JavaScript bridge is added anywhere in the app (checked in 2.50.2), so a page cannot call the app's code.
 * Pages may load over plain HTTP: most BDIX servers have no HTTPS, so cleartext stays allowed (the manifest's
 * usesCleartextTraffic); what is watched over HTTP can be seen by the network on the way, as with any HTTP site.
 */
object WebSafety {

    fun harden(web: WebView) {
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.settings.setGeolocationEnabled(false)
        web.settings.javaScriptCanOpenWindowsAutomatically = false
    }

    /** Only web addresses are opened inside the app; intent:, file:, content: and other schemes are blocked. */
    fun blocked(url: String?): Boolean {
        val scheme = try { Uri.parse(url ?: return false).scheme?.lowercase() } catch (e: Exception) { return true }
        return scheme != null && scheme != "http" && scheme != "https" && scheme != "about" && scheme != "data" && scheme != "blob"
    }
}
