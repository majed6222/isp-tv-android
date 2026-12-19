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
 * Keeps a fault from closing the app. An error on the screen's thread is written down and the app goes on
 * (the screen stays where it is); an error on a background thread is written down and that job just stops.
 * The note is shown on Home the next time, so that the real cause can be found and fixed.
 */
object CrashGuard {

    private var installed = false
    private var file: File? = null
    private val recent = ArrayList<Long>()
    @Volatile var onCaught: ((String) -> Unit)? = null

    fun install(context: Context) {
        if (installed) return
        installed = true
        file = File(context.applicationContext.filesDir, "crash_note.txt")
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
                    recent.removeAll { now - it > 10_000 }
                    // The same fault over and over, or out of memory: closing is the only safe thing left.
                    if (recent.size > 5 || error is OutOfMemoryError) throw error
                    try { onCaught?.invoke(error.javaClass.simpleName) } catch (e: Throwable) { }
                }
            }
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
