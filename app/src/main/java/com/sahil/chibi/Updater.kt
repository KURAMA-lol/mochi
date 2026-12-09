package com.sahil.chibi

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app updates. The repo is private, so this needs a read-only GitHub token that you paste once in Settings > Data > Updates.
 * It compares the build id baked into this APK (assets/build.txt) with the latest release, downloads the APK and installs it as an update.
 */
object Updater {
    private const val REPO = "KURAMA-lol/mochi"
    private const val ACTION = "com.sahil.chibi.UPDATE_STATUS"
    @Volatile var onMsg: ((String) -> Unit)? = null
    @Volatile private var receiver: BroadcastReceiver? = null

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("updater", Context.MODE_PRIVATE)
    fun token(c: Context): String = (prefs(c).getString("token", "") ?: "").trim()
    fun setToken(c: Context, t: String) { prefs(c).edit().putString("token", t.trim()).apply() }
    fun dismissed(c: Context): String = prefs(c).getString("dismissed", "") ?: ""
    fun dismiss(c: Context, sha: String) { prefs(c).edit().putString("dismissed", sha).apply() }

    /** sha and build date baked into this APK by CI. */
    fun installed(c: Context): Pair<String, String> = try {
        val l = c.assets.open("build.txt").bufferedReader().use { it.readText() }.lines().map { it.trim() }.filter { it.isNotEmpty() }
        Pair(l.getOrElse(0) { "" }, l.getOrElse(1) { "" })
    } catch (e: Exception) { Pair("", "") }

    class Info(val sha: String, val date: String, val assetId: Long, val size: Long, val name: String, val digest: String = "") {
        fun json(): String = JSONObject().put("sha", sha).put("short", sha.take(7)).put("date", date).put("size", size).put("name", name).toString()
    }

    private fun api(path: String, token: String, accept: String = "application/vnd.github+json"): HttpURLConnection {
        val cn = URL("https://api.github.com/repos/$REPO$path").openConnection() as HttpURLConnection
        cn.connectTimeout = 15000; cn.readTimeout = 20000
        cn.setRequestProperty("Authorization", "Bearer $token")
        cn.setRequestProperty("Accept", accept)
        cn.setRequestProperty("User-Agent", "NanaUpdater")
        cn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        return cn
    }

    /** Latest release info, or null when this build is already the latest. Throws with a readable message on problems. */
    fun check(c: Context): Info? {
        val tk = token(c)
        if (tk.isEmpty()) throw RuntimeException("No GitHub token yet.")
        val cn = api("/releases/tags/latest-build", tk)
        val code = cn.responseCode
        if (code == 401 || code == 403) throw RuntimeException("GitHub refused the token (HTTP $code). It needs read access to Contents of $REPO.")
        if (code == 404) throw RuntimeException("No release found. The token may not see the private repo.")
        if (code >= 400) throw RuntimeException("GitHub answered HTTP $code.")
        val o = JSONObject(cn.inputStream.bufferedReader().use { it.readText() })
        val sha = Regex("build=([0-9a-f]{40})").find(o.optString("body"))?.groupValues?.get(1) ?: o.optString("target_commitish")
        val assets = o.optJSONArray("assets") ?: return null
        var asset: JSONObject? = null
        for (i in 0 until assets.length()) { val a = assets.getJSONObject(i); if (a.optString("name").endsWith(".apk")) { asset = a; break } }
        if (asset == null || sha.length < 7) return null
        val mine = installed(c).first
        if (mine.isNotEmpty() && mine == sha) return null
        return Info(sha, o.optString("published_at").take(16).replace('T', ' '), asset.optLong("id"), asset.optLong("size"), o.optString("name"), asset.optString("digest").removePrefix("sha256:").lowercase())
    }

    @Volatile private var cancelled = false
    @Volatile private var conn: HttpURLConnection? = null

    /** The download stopped (you pressed Stop, or the network dropped). What is already saved is kept, so it can resume. */
    class Paused(msg: String) : Exception(msg)

    /** Stop button: ends the running download at once and keeps the part that is already on the phone. */
    fun stop() { cancelled = true; try { conn?.disconnect() } catch (e: Exception) {} }

    /**
     * Downloads the APK into the cache folder and can resume. A finished file of this same build is reused, so tapping Update again
     * goes straight to the installer instead of downloading it all again. progress gets 0..100.
     */
    private fun sha256(f: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(65536); while (true) { val r = i.read(b); if (r < 0) break; md.update(b, 0, r) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** A saved or finished file must match the checksum GitHub gives for the asset, otherwise it is thrown away and the next try starts from zero. */
    private fun intact(info: Info, f: File): Boolean = info.digest.length != 64 || sha256(f) == info.digest

    fun download(c: Context, info: Info, progress: (Int) -> Unit): File {
        cancelled = false
        val dir = c.cacheDir
        val part = File(dir, "update.part"); val done = File(dir, "update.apk"); val idf = File(dir, "update.id")
        val tag = info.assetId.toString()
        val old = try { idf.readText().trim() } catch (e: Exception) { "" }
        if (old != tag) { part.delete(); done.delete(); idf.writeText(tag) }
        if (done.exists() && info.size > 0 && done.length() == info.size) { if (intact(info, done)) { progress(100); return done }; done.delete(); part.delete() }
        done.delete()
        var start = if (part.exists()) part.length() else 0L
        if (info.size > 0 && start > info.size) { part.delete(); start = 0L }
        fun pct(): Int = if (info.size > 0) (part.length() * 100 / info.size).toInt() else 0
        if (info.size > 0 && start == info.size) { if (intact(info, part)) { part.renameTo(done); progress(100); return done }; part.delete(); start = 0L }
        val tk = token(c)
        try {
            var cn = api("/releases/assets/" + info.assetId, tk, "application/octet-stream")
            conn = cn
            cn.instanceFollowRedirects = false
            var code = cn.responseCode
            if (code in 300..399) {
                val loc = cn.getHeaderField("Location") ?: throw RuntimeException("Download link missing.")
                cn = URL(loc).openConnection() as HttpURLConnection   // the storage host must not get the token
                conn = cn
                cn.connectTimeout = 15000; cn.readTimeout = 20000
                if (start > 0) cn.setRequestProperty("Range", "bytes=$start-")
                code = cn.responseCode
            }
            if (code == 416) { part.delete(); throw Paused("The saved part was out of date. Tap Resume to start again.") }
            if (code >= 400) throw RuntimeException("Download failed (HTTP $code).")
            val append = code == 206 && start > 0
            if (!append) start = 0L
            val total = if (info.size > 0) info.size else start + cn.contentLengthLong
            var got = start; var lastPct = -1
            java.io.FileOutputStream(part, append).use { o -> cn.inputStream.use { i ->
                val buf = ByteArray(65536)
                while (true) {
                    if (cancelled) throw Paused("Stopped at " + pct() + "%. Tap Resume to continue.")
                    val r = i.read(buf); if (r < 0) break
                    o.write(buf, 0, r); got += r
                    if (total > 0) { val p = (got * 100 / total).toInt(); if (p != lastPct) { lastPct = p; progress(p) } }
                }
            } }
        } catch (e: java.io.IOException) {
            if (cancelled) throw Paused("Stopped at " + pct() + "%. Tap Resume to continue.")
            throw Paused("Connection lost at " + pct() + "%. Switch network if you need to, then tap Resume.")
        } finally { conn = null }
        if (info.size > 0 && part.length() != info.size) throw Paused("Download incomplete (" + pct() + "%). Tap Resume to continue.")
        if (part.length() < 1_000_000) { part.delete(); throw RuntimeException("The downloaded file is too small, something went wrong.") }
        if (!intact(info, part)) { part.delete(); throw RuntimeException("The downloaded file was damaged (checksum does not match). Tap Update to download it again.") }
        done.delete()
        if (!part.renameTo(done)) { part.copyTo(done, true); part.delete() }
        return done
    }

    fun canInstall(c: Context): Boolean = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(c: Context) {
        val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        c.startActivity(i)
    }

    /** Hands the APK to Android's installer. You confirm on the system screen; same signing key, so it installs as an update. */
    fun install(c: Context, apk: File) {
        val app = c.applicationContext
        val pi = app.packageManager.packageInstaller
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, i: Intent) {
                val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
                val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                when (st) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                        if (confirm != null) { confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(confirm); onMsg?.invoke("Confirm the update on the screen that just opened.") }
                    }
                    PackageInstaller.STATUS_SUCCESS -> { onMsg?.invoke("Updated."); unreg(ctx); try { File(ctx.cacheDir, "update.apk").delete() } catch (e: Exception) {} }
                    else -> {
                        if (msg.contains("PARSE_FAILED") || msg.contains("did not verify")) {
                            // the saved file is damaged: drop it so the next Update downloads a fresh copy
                            try { File(ctx.cacheDir, "update.apk").delete(); File(ctx.cacheDir, "update.part").delete() } catch (e: Exception) {}
                        }
                        onMsg?.invoke("Install did not finish: " + msg.ifEmpty { "code $st" }); unreg(ctx)
                    }
                }
            }
        }
        unreg(app)
        receiver = r
        val f = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else app.registerReceiver(r, f)
        // a half-finished earlier install would keep the system screen from showing again
        try { for (old in pi.mySessions) pi.abandonSession(old.sessionId) } catch (e: Exception) {}
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            apk.inputStream().use { i -> s.openWrite("nana.apk", 0, apk.length()).use { o -> i.copyTo(o); s.fsync(o) } }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pend = PendingIntent.getBroadcast(app, id, Intent(ACTION).setPackage(app.packageName), flags)
            s.commit(pend.intentSender)
        }
    }

    private fun unreg(c: Context) {
        val r = receiver ?: return
        receiver = null
        try { c.applicationContext.unregisterReceiver(r) } catch (e: Exception) {}
    }
}
