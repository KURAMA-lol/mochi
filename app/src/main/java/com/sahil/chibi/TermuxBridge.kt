package com.sahil.chibi

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Nana's real terminal: the Termux app. Commands are sent with Termux's RUN_COMMAND service and the output comes back
 * through a PendingIntent. Everything Nana installs lives in Termux's own storage, so it stays until Termux is uninstalled.
 */
object TermuxBridge {
    const val PKG = "com.termux"
    const val PERM = "com.termux.permission.RUN_COMMAND"
    const val PREFIX = "/data/data/com.termux/files/usr"
    const val HOME = "/data/data/com.termux/files/home"
    const val SETUP_CMD = "mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings"

    class Job { val latch = CountDownLatch(1); @Volatile var out = ""; @Volatile var err = ""; @Volatile var code: Int? = null; @Volatile var errmsg = ""; @Volatile var gotErr: Int? = null }

    private val jobs = ConcurrentHashMap<Int, Job>()
    private val seq = AtomicInteger(4000)

    fun installed(c: Context): Boolean = try { c.packageManager.getPackageInfo(PKG, 0); true } catch (e: Exception) { false }

    fun permitted(c: Context): Boolean = c.checkSelfPermission(PERM) == PackageManager.PERMISSION_GRANTED

    /** "missing" (Termux not installed), "permission" (not granted to Nana), or "ready" (still needs allow-external-apps, which only a test can confirm). */
    fun state(c: Context): String = if (!installed(c)) "missing" else if (!permitted(c)) "permission" else "ready"

    /** Plain words for the user or for Nana when the terminal is not usable yet. */
    fun setupHelp(c: Context): String = when (state(c)) {
        "missing" -> "Termux is not installed. Install Termux from F-Droid or its GitHub releases (not the Play Store copy), open it once, then open Nana's Settings > Data > Terminal."
        "permission" -> "Nana does not have the Termux permission yet. Settings > Data > Terminal > Allow Termux, or Android Settings > Apps > Nana > Permissions > Additional permissions > Run commands in Termux environment. If the option is missing, install Termux first and then reinstall Nana."
        else -> "Termux must allow other apps. In Termux run once: " + SETUP_CMD + "  then close and reopen Termux."
    }

    private fun flags(): Int {
        var f = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 31) f = f or PendingIntent.FLAG_MUTABLE // Termux must be able to add the result to it
        return f
    }

    /** Runs one command in Termux (bash) and waits for the result. */
    fun run(c: Context, command: String, timeoutSec: Int): String {
        val st = state(c)
        if (st != "ready") return "Not run: " + setupHelp(c)
        val id = seq.incrementAndGet()
        val job = Job()
        jobs[id] = job
        try {
            val back = Intent(c, TermuxResultReceiver::class.java).putExtra("nana_job", id)
            val pi = PendingIntent.getBroadcast(c.applicationContext, id, back, flags())
            val script = "export PATH=\"\$HOME/bin:\$PATH\"; mkdir -p \"\$HOME/bin\" \"\$HOME/.nana\"; " + command
            val i = Intent("com.termux.RUN_COMMAND")
            i.setClassName(PKG, "com.termux.app.RunCommandService")
            i.putExtra("com.termux.RUN_COMMAND_PATH", "$PREFIX/bin/bash")
            i.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", script))
            i.putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME)
            i.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            i.putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "Nana")
            i.putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pi)
            i.putExtra("pendingIntent", pi)
            c.startService(i)
        } catch (e: SecurityException) {
            jobs.remove(id)
            return "Not run: Android refused it. " + setupHelp(c)
        } catch (e: Throwable) {
            jobs.remove(id)
            return "Could not reach Termux: " + (e.message ?: e.toString()).take(160) + ". Open Nana once so it is in the foreground, and open Termux once."
        }
        val done = try { job.latch.await(timeoutSec.coerceIn(1, 900).toLong(), TimeUnit.SECONDS) } catch (e: InterruptedException) { false }
        jobs.remove(id)
        if (!done) return "Still running after " + timeoutSec + " s. Termux keeps going. For long jobs run them like: nohup sh -c '<command>' > ~/.nana/job.log 2>&1 &  and read ~/.nana/job.log later."
        if (job.errmsg.isNotBlank() && job.code == null && job.out.isBlank()) {
            val m = job.errmsg
            return "Termux said: " + m.take(300) + if (m.contains("allow-external-apps", true) || m.contains("external", true)) "\nIn Termux run once: $SETUP_CMD  then close and reopen Termux." else ""
        }
        val sb = StringBuilder()
        sb.append("exit ").append(job.code ?: "?").append('\n')
        val o = job.out.trimEnd()
        if (o.isNotEmpty()) sb.append(clip(o, 6000)).append('\n')
        if (job.err.isNotBlank()) sb.append("[stderr]\n").append(clip(job.err.trimEnd(), 2500)).append('\n')
        if (o.isEmpty() && job.err.isBlank()) sb.append("(no output)")
        return sb.toString().trim()
    }

    private fun clip(s: String, n: Int): String = if (s.length <= n) s else s.take(n * 2 / 3) + "\n... (cut) ...\n" + s.takeLast(n / 3)

    private val INSTALL = Regex("\\b(pkg|apt|apt-get)\\s+(install|i)\\b|\\bpip3?\\s+install\\b|\\bnpm\\s+(i|install)\\b|\\byarn\\s+(add|global)\\b|\\bcargo\\s+install\\b|\\bgo\\s+install\\b|\\bgem\\s+install\\b|\\bgit\\s+clone\\b|\\bpipx\\s+install\\b")

    /** Keeps a short note of successful installs, so Nana can look at it later. */
    fun noteInstall(c: Context, command: String, result: String) {
        if (result.startsWith("exit 0") && INSTALL.containsMatchIn(command)) Toolbox.record(c, "termux", command.trim().replace('\n', ' ').take(100))
    }

    /** Called by the receiver: reads the result whatever the exact key names are. */
    fun deliver(intent: Intent) {
        val id = intent.getIntExtra("nana_job", -1)
        val job = jobs[id] ?: return
        val ex = intent.extras
        var b: Bundle? = null
        if (ex != null) {
            b = intent.getBundleExtra("result")
            if (b == null) for (k in ex.keySet()) { @Suppress("DEPRECATION") val v = ex.get(k); if (v is Bundle) { b = v; break } }
        }
        if (b != null) {
            for (k in b.keySet()) {
                val key = k.lowercase()
                @Suppress("DEPRECATION") val v = b.get(k)
                when {
                    key.contains("length") -> {}
                    key.contains("stdout") -> job.out = v?.toString() ?: ""
                    key.contains("stderr") -> job.err = v?.toString() ?: ""
                    key.contains("exit") -> job.code = (v as? Int) ?: v?.toString()?.toIntOrNull()
                    key == "errmsg" -> job.errmsg = v?.toString() ?: ""
                    key == "err" -> job.gotErr = (v as? Int)
                }
            }
        } else job.errmsg = "Termux sent no result."
        job.latch.countDown()
    }

    fun statusJson(c: Context): String = JSONObject().put("state", state(c)).put("setup", SETUP_CMD).toString()
}

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { try { TermuxBridge.deliver(intent) } catch (e: Throwable) {} }
}
