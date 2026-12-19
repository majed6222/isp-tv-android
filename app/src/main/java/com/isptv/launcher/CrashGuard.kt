package com.isptv.launcher

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Writes every fault down first (crash_note.txt and the ISPTV-CRASH log), so that the real cause can be found
 * and fixed; it is not meant to hide faults.
 * - A background thread's error: written down, that job stops, the app goes on.
 * - An error on the screen's thread: written down, and the screen it happened in is closed (its state may be
 *   half changed, so it is not trusted); Home opens again and shows the note. If Home itself failed, Home is
 *   rebuilt. The app process is not killed.
 * - Out of memory, or more than 3 errors in 30 seconds (a crash loop): the app is allowed to close normally.
 */
object CrashGuard {

    private var installed = false
    private var file: File? = null
    private val recent = ArrayList<Long>()
    // The screen in front, so that the one an error happened in can be closed.
    private var top: java.lang.ref.WeakReference<android.app.Activity>? = null

    fun install(context: Context) {
        if (installed) return
        installed = true
        file = File(context.applicationContext.filesDir, "crash_note.txt")
        (context.applicationContext as? android.app.Application)?.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: android.app.Activity) { top = java.lang.ref.WeakReference(activity) }
            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) { top = java.lang.ref.WeakReference(activity) }
            override fun onActivityStarted(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            write(thread.name, error)
            // A background job that fails only stops itself; the screen's thread is handled below.
            if (thread === Looper.getMainLooper().thread || error is OutOfMemoryError) system?.uncaughtException(thread, error)
        }
        // The screen's thread: each error is caught here and its work goes on with the next message.
        Handler(Looper.getMainLooper()).post {
            while (true) {
                try {
                    Looper.loop()
                } catch (error: Throwable) {
                    write("main", error)
                    val now = SystemClock.uptimeMillis()
                    recent.add(now)
                    recent.removeAll { now - it > 30_000 }
                    // Out of memory, or a crash loop: closing is the only safe thing left.
                    if (recent.size > 3 || error is OutOfMemoryError) throw error
                    recover()
                }
            }
        }
    }

    /** The screen the error happened in is not trusted any more: it is closed (Home is rebuilt instead). */
    private fun recover() {
        try {
            val activity = top?.get() ?: return
            android.util.Log.w("ISPTV-CRASH", "recovery: closing ${activity.javaClass.simpleName}")
            if (activity is MainActivity) activity.recreate() else activity.finish()
        } catch (e: Throwable) {
        }
    }

    private fun write(where: String, error: Throwable) {
        try {
            val text = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
            // Also in the system log, where the automatic test on GitHub looks for it.
            android.util.Log.e("ISPTV-CRASH", "[$where] $text")
            val note = "ISP TV ${BuildConfigVersion.name} • Android ${Build.VERSION.RELEASE} • ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                "সময়: ${java.text.SimpleDateFormat("d MMM, h:mm:ss a", java.util.Locale.US).format(java.util.Date())} • থ্রেড: $where\n\n" +
                text.lines().take(40).joinToString("\n")
            file?.writeText(note)
            // A running log of all faults too (the newest ~60 KB), not only the last one.
            file?.parentFile?.let { dir ->
                val log = File(dir, "crash_log.txt")
                val old = if (log.exists()) log.readText().takeLast(60_000) else ""
                log.writeText(old + "\n===== " + note + "\n")
            }
        } catch (e: Throwable) {
        }
    }

    /** The last note, once: it is removed after reading. */
    fun takeNote(): String? {
        val f = file ?: return null
        if (!f.exists()) return null
        val text = try { f.readText() } catch (e: Exception) { null }
        f.delete()
        return text?.takeIf { it.isNotBlank() }
    }
}

/** The app's version, read once from the package. */
object BuildConfigVersion {
    var name = ""
}
