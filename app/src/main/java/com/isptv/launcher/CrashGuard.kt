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
 * Writes every fault down first (crash_note.txt, crash_log.txt and the ISPTV-CRASH log), so that the real cause
 * can be found and fixed; it is not meant to hide faults.
 * - A background thread's error: written down, that job stops, the app goes on.
 * - An error on the screen's thread: written down, then the app is started again in a fresh process (Home opens
 *   and shows the note). Until 2.47 the same thread went on after the error, with screens closed; that kept
 *   the app open, but objects could be left half changed by the failed step, so 2.48 restarts cleanly instead.
 * - Out of memory, or more than 3 such restarts in 60 seconds (a crash loop): Android's own crash handling.
 */
object CrashGuard {

    private var installed = false
    private var file: File? = null
    private var app: Context? = null

    fun install(context: Context) {
        if (installed) return
        installed = true
        app = context.applicationContext
        file = File(context.applicationContext.filesDir, "crash_note.txt")
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            write(thread.name, error)
            val main = thread === Looper.getMainLooper().thread
            when {
                // A background job that fails only stops itself.
                !main && error !is OutOfMemoryError -> Unit
                error is OutOfMemoryError || crashLoop() -> system?.uncaughtException(thread, error)
                else -> restart() ?: system?.uncaughtException(thread, error)
            }
        }
    }

    /** True after more than 3 screen-thread errors in 60 seconds (kept in a file, because each one restarts). */
    private fun crashLoop(): Boolean {
        return try {
            val f = File(file?.parentFile ?: return false, "crash_times.txt")
            val now = System.currentTimeMillis()
            val times = (if (f.exists()) f.readText().split(',').mapNotNull { it.trim().toLongOrNull() } else emptyList())
                .filter { now - it < 60_000 } + now
            f.writeText(times.joinToString(","))
            times.size > 3
        } catch (e: Throwable) {
            false
        }
    }

    /** Home again in a new process; this process ends. Null if that could not be started. */
    private fun restart(): Unit? {
        return try {
            val context = app ?: return null
            android.util.Log.w("ISPTV-CRASH", "restarting the app after a screen-thread error")
            context.startActivity(android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            android.os.Process.killProcess(android.os.Process.myPid())
            kotlin.system.exitProcess(10)
        } catch (e: Throwable) {
            null
        }
    }

    // One writer at a time: two threads failing together must not interleave or lose each other's lines.
    @Synchronized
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
