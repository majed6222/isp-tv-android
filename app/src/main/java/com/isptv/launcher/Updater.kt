package com.isptv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * New versions: every APK the GitHub workflow builds is also published as a GitHub release.
 * The app looks for a newer release now and then, and offers to download and install it.
 * Android asks the viewer to confirm the install; the first time it also asks to allow it for ISP TV.
 */
object Updater {
    // A small file the build workflow writes for every release, served by GitHub's file servers.
    // GitHub's API (the fallback) allows only 60 questions an hour per address, and many homes
    // behind one ISP share an address, so it often refuses.
    private const val INFO = "https://raw.githubusercontent.com/majed6222/isp-tv-android/update/update.json"
    private const val LATEST = "https://api.github.com/repos/majed6222/isp-tv-android/releases/latest"

    private fun installed(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    /** "2.36.1" is newer than "2.36" and older than "2.37". */
    private fun newer(found: String, have: String): Boolean {
        val a = found.split('.').map { it.toIntOrNull() ?: 0 }
        val b = have.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** The newer version found last time, if it is still newer than this one: (version, APK address). */
    fun available(context: Context): Pair<String, String>? {
        val prefs = context.getSharedPreferences("isp_tv", Context.MODE_PRIVATE)
        val version = prefs.getString("update_version", "").orEmpty()
        val apk = prefs.getString("update_apk", "").orEmpty()
        return if (version.isNotEmpty() && apk.isNotEmpty() && newer(version, installed(context))) version to apk else null
    }

    /** Downloads and installs the version that available() names. */
    fun start(activity: Activity) {
        val (version, apk) = available(activity) ?: return
        AlertDialog.Builder(activity)
            .setTitle("নতুন ভার্সন $version")
            .setMessage("এখন আছে ${installed(activity)}। নতুনটা নামিয়ে ইনস্টল করবেন?")
            .setPositiveButton("আপডেট করুন") { _, _ -> download(activity, apk, version) }
            .setNegativeButton("পরে", null)
            .show()
    }

    /**
     * Looks for a newer version. Found: it is kept for available(), and found() runs (Home then shows
     * its update button). force: look now, and answer in a dialog either way.
     */
    fun check(activity: Activity, force: Boolean = false, found: (() -> Unit)? = null) {
        val prefs = activity.getSharedPreferences("isp_tv", Context.MODE_PRIVATE)
        val last = prefs.getLong("update_checked", 0)
        // How often to look, from config.json; 0 = every time the app opens.
        val every = Config.number("update.checkHours", 0) * 3_600_000L
        if (!force && System.currentTimeMillis() - last < every) return
        prefs.edit().putLong("update_checked", System.currentTimeMillis()).apply()
        val main = Handler(Looper.getMainLooper())
        thread {
            var version = ""
            var apk: String? = null
            val info = try { JSONObject(LiveScanner.download(INFO) ?: "") } catch (e: Exception) { null }
            if (info != null) {
                version = info.optString("version")
                apk = info.optString("apk").takeIf { it.endsWith(".apk") }
                // From 2.50.2 there is also one APK per kind of processor (about half the size); the first kind
                // the device runs is used, else the APK with both.
                val perAbi = info.optJSONObject("apks")
                if (perAbi != null) for (abi in android.os.Build.SUPPORTED_ABIS) {
                    val url = perAbi.optString(abi)
                    if (url.endsWith(".apk")) { apk = url; break }
                }
            } else {
                val release = try { JSONObject(LiveScanner.download(LATEST) ?: "") } catch (e: Exception) { null }
                version = release?.optString("tag_name").orEmpty().removePrefix("v")
                val assets = release?.optJSONArray("assets")
                for (i in 0 until (assets?.length() ?: 0)) {
                    val url = assets?.optJSONObject(i)?.optString("browser_download_url").orEmpty()
                    if (url.endsWith(".apk")) apk = url
                }
            }
            val reached = version.isNotEmpty()
            val have = installed(activity)
            main.post {
                if (activity.isFinishing) return@post
                if (!reached) {
                    if (force) Toast.makeText(activity, "নতুন ভার্সন খোঁজা যায়নি। ইন্টারনেট দেখে আবার চেষ্টা করুন।", Toast.LENGTH_LONG).show()
                    return@post
                }
                if (apk == null || !newer(version, have)) {
                    if (force) Toast.makeText(activity, "আপনার অ্যাপ সবচেয়ে নতুন ($have)", Toast.LENGTH_LONG).show()
                    return@post
                }
                prefs.edit().putString("update_version", version).putString("update_apk", apk).apply()
                if (force) start(activity) else found?.invoke()
            }
        }
    }

    private fun download(activity: Activity, address: String, version: String) {
        Toast.makeText(activity, "ISP TV $version নামানো হচ্ছে…", Toast.LENGTH_LONG).show()
        val main = Handler(Looper.getMainLooper())
        thread {
            val file = target(activity)
            val done = try {
                var url = URL(address)
                // GitHub sends the file from another address.
                var connection = open(url)
                var hops = 0
                while (connection.responseCode in 300..399 && hops++ < 5) {
                    url = URL(url, connection.getHeaderField("Location"))
                    connection.disconnect()
                    connection = open(url)
                }
                if (connection.responseCode == 200) {
                    file.parentFile?.mkdirs()
                    val expected = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    connection.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
                    // A download cut off half way gave "package appears to be invalid" on a TV box (2.43.1):
                    // the file must have its full size and open as an APK before the installer gets it.
                    file.length() > 100_000 && (expected < 0 || file.length() == expected) && opensAsApk(file)
                } else false
            } catch (e: Exception) {
                false
            }
            main.post {
                if (!done) {
                    file.delete()
                    Toast.makeText(activity, "পুরো ফাইল নামেনি (লাইন কেটে গিয়েছিল)। আবার চেষ্টা করুন।", Toast.LENGTH_LONG).show()
                } else {
                    install(activity, file)
                }
            }
        }
    }

    private fun opensAsApk(file: File): Boolean = try {
        java.util.zip.ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null && it.getEntry("classes.dex") != null }
    } catch (e: Exception) {
        false
    }

    private fun open(url: URL): HttpURLConnection = (url.openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 10000
        readTimeout = 30000
    }

    // Android 7 and newer take the file through ApkProvider; older ones read it from the app's public folder.
    private fun target(context: Context): File =
        if (Build.VERSION.SDK_INT >= 24) File(File(context.cacheDir, "update"), "ISP-TV.apk")
        else File(context.externalCacheDir ?: context.cacheDir, "ISP-TV.apk")

    private fun install(activity: Activity, file: File) {
        val uri = if (Build.VERSION.SDK_INT >= 24) Uri.parse("content://${activity.packageName}.apk/ISP-TV.apk") else Uri.fromFile(file)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(activity, "ইনস্টলার খোলা যায়নি", Toast.LENGTH_LONG).show()
        }
    }
}

/** Hands the downloaded APK to Android's installer; it serves only that one file. */
class ApkProvider : ContentProvider() {
    private fun file(): File = File(File(context!!.cacheDir, "update"), "ISP-TV.apk")

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (uri.lastPathSegment != "ISP-TV.apk" || !file().exists()) throw FileNotFoundException()
        return ParcelFileDescriptor.open(file(), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "application/vnd.android.package-archive"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
        val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        cursor.addRow(arrayOf<Any>("ISP-TV.apk", file().length()))
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
