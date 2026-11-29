package com.sahil.chibi

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.sahil.chibi.plugins.BrainPlugin
import com.sahil.chibi.plugins.Http
import com.sahil.chibi.plugins.PluginManager
import com.sahil.chibi.plugins.SecureStore
import com.sahil.chibi.plugins.TelegramPlugin
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Turns "in 30 minutes" or "at 18:00 (on 2026-12-01)" into epoch milliseconds. */
object BgTime {
    fun parse(a: JSONObject): Long? {
        val m = a.optDouble("minutes", Double.NaN)
        if (!m.isNaN() && m > 0) return System.currentTimeMillis() + (m * 60000).toLong()
        val at = a.optString("at").trim()
        val hm = Regex("""^(\d{1,2}):(\d{2})$""").find(at) ?: return null
        val cal = Calendar.getInstance()
        val d = a.optString("date").trim()
        if (d.isNotEmpty()) {
            val p = Regex("""^(\d{4})-(\d{2})-(\d{2})$""").find(d) ?: return null
            cal.set(p.groupValues[1].toInt(), p.groupValues[2].toInt() - 1, p.groupValues[3].toInt())
        }
        val h = hm.groupValues[1].toInt()
        val mi = hm.groupValues[2].toInt()
        if (h > 23 || mi > 59) return null
        cal.set(Calendar.HOUR_OF_DAY, h); cal.set(Calendar.MINUTE, mi); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        if (d.isEmpty() && cal.timeInMillis <= System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }
}

/**
 * Background work while the companion service runs: scheduled tasks (local and from the brain server)
 * and Telegram auto-reply. Nana only does what a task or an owner message asks.
 */
object Bg {
    @Volatile private var started = false
    @Volatile private var gen = 0
    private val runLock = Any()
    @Volatile var lastError = ""
    private const val CH = "nana_bg"

    fun start(app: Context) {
        val ctx = app.applicationContext
        var g = 0
        synchronized(this) { if (started) return; started = true; gen++; g = gen }
        val my = g
        Thread { loopTasks(ctx, my) }.also { it.isDaemon = true }.start()
        Thread { loopTelegram(ctx, my) }.also { it.isDaemon = true }.start()
        Thread { loopBrain(ctx, my) }.also { it.isDaemon = true }.start()
    }

    fun stop() { synchronized(this) { gen++; started = false } }

    /** True while something needs the background loops: Telegram auto-reply, brain tasks, or tasks scheduled here. */
    fun wanted(c: Context): Boolean {
        val tg = TelegramPlugin.isConnected(c) && TelegramPlugin.autoOn(c) && SecureStore.meta(c, "brain_tg") != "1"
        val br = BrainPlugin.isConnected(c) && BrainPlugin.runTasks(c)
        return tg || br || listTasks(c).isNotEmpty()
    }

    private fun alive(my: Int) = started && gen == my
    private fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (e: InterruptedException) {} }

    // ---- local tasks ----
    private fun prefs(c: Context) = c.getSharedPreferences("bg", Context.MODE_PRIVATE)
    private fun load(c: Context): JSONArray = try { JSONArray(prefs(c).getString("tasks", "[]")) } catch (e: Exception) { JSONArray() }
    private fun save(c: Context, a: JSONArray) { prefs(c).edit().putString("tasks", a.toString()).apply() }

    @Synchronized fun addTask(c: Context, prompt: String, at: Long, repeat: String, deliver: String): String {
        val a = load(c)
        if (a.length() >= 50) return ""
        val id = java.lang.Long.toString(System.currentTimeMillis() % 100000000L, 36)
        a.put(JSONObject().put("id", id).put("prompt", prompt).put("at", at).put("repeat", repeat).put("deliver", deliver).put("tries", 0))
        save(c, a)
        return id
    }

    @Synchronized fun listTasks(c: Context): List<JSONObject> {
        val a = load(c)
        return (0 until a.length()).map { a.getJSONObject(it) }.sortedBy { it.optLong("at") }
    }

    @Synchronized fun cancelTasks(c: Context, id: String): Int {
        val a = load(c)
        val out = JSONArray()
        var n = 0
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (id == "all" || o.optString("id") == id) n++ else out.put(o) }
        save(c, out)
        return n
    }

    @Synchronized private fun nextDue(c: Context): JSONObject? {
        val now = System.currentTimeMillis()
        return listTasks(c).firstOrNull { it.optLong("at") <= now }
    }

    @Synchronized private fun finish(c: Context, id: String, ok: Boolean) {
        val a = load(c)
        val out = JSONArray()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("id") != id) { out.put(o); continue }
            val step = when (o.optString("repeat")) { "daily" -> 86400000L; "weekly" -> 7 * 86400000L; else -> 0L }
            if (ok && step > 0) {
                var n = o.optLong("at")
                while (n <= System.currentTimeMillis()) n += step
                o.put("at", n).put("tries", 0); out.put(o)
            } else if (!ok && o.optInt("tries") < 2) {
                o.put("tries", o.optInt("tries") + 1).put("at", System.currentTimeMillis() + 120000L); out.put(o)
            }
        }
        save(c, out)
    }

    // ---- running Nana ----
    /** Runs one prompt through the normal agent. Waits while the user is in a chat. Returns null on failure. */
    fun runPrompt(app: Context, history: List<Msg>, extra: String = ""): String? {
        synchronized(runLock) {
            val t0 = System.currentTimeMillis()
            while (Agent.busy() && System.currentTimeMillis() - t0 < 120000) sleep(1000)
            if (Agent.busy()) { lastError = "Nana was busy"; return null }
            return try {
                Agent.extraSystem = if (extra.isEmpty()) "" else "\n\n" + extra
                val res = Agent.run(app, ConfigStore.load(app), history, false) { _ -> }
                lastError = ""
                res.text.trim().replace(Regex("""^\[[a-zA-Z_ ]{1,20}\]\s*"""), "").ifEmpty { "(no answer)" }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                null
            } finally { Agent.extraSystem = "" }
        }
    }

    private fun notify(c: Context, title: String, text: String) {
        try {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CH, "Nana tasks", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(c, CH) else android.app.Notification.Builder(c)
            b.setSmallIcon(android.R.drawable.ic_popup_reminder).setContentTitle(title).setContentText(text.take(200))
                .setStyle(android.app.Notification.BigTextStyle().bigText(text.take(3000))).setAutoCancel(true).setContentIntent(open)
            nm.notify((System.currentTimeMillis() % 100000000L).toInt(), b.build())
        } catch (e: Exception) {}
    }

    private fun deliver(c: Context, how: String, text: String) {
        when (how) {
            "none" -> {}
            "telegram" -> if (!TelegramPlugin.sendOwner(c, text)) notify(c, "Nana", text)
            else -> notify(c, "Nana", text)
        }
    }

    private fun taskPrompt(p: String) = "Scheduled task, the user asked for this earlier. Do it now and answer with the result only: " + p

    private fun loopTasks(c: Context, my: Int) {
        while (alive(my)) {
            if (!wanted(c)) { try { c.stopService(Intent(c, BgService::class.java)) } catch (e: Exception) {}; stop(); return }
            try {
                val t = nextDue(c)
                if (t != null) {
                    val ans = runPrompt(c, listOf(Msg("user", taskPrompt(t.optString("prompt")))))
                    if (ans != null) deliver(c, t.optString("deliver", "notify"), ans)
                    else if (t.optInt("tries") >= 2) notify(c, "Nana: task failed", t.optString("prompt").take(80) + " (" + lastError + ")")
                    finish(c, t.optString("id"), ans != null)
                    continue
                }
            } catch (e: Exception) {}
            sleep(20000)
        }
    }

    // ---- Brain server tasks ----
    private fun syncPersona(c: Context) {
        val persona = Persona.system(ConfigStore.load(c))
        val h = persona.hashCode().toString()
        if (SecureStore.meta(c, "brain_persona") == h) return
        val r = BrainPlugin.call(c, "PUT", "/v1/kv/persona", JSONObject().put("value", persona.take(20000)).toString())
        if (r.ok) SecureStore.setMeta(c, "brain_persona", h)
    }

    private fun loopBrain(c: Context, my: Int) {
        while (alive(my)) {
            sleep(60000)
            try {
                if (!alive(my)) break
                if (!BrainPlugin.isConnected(c)) { SecureStore.setMeta(c, "brain_tg", "0"); SecureStore.setMeta(c, "brain_agent", "0"); continue }
                val p = BrainPlugin.call(c, "GET", "/v1/ping")
                if (p.ok) {
                    val j = p.json()
                    SecureStore.setMeta(c, "brain_agent", if (j.optBoolean("agent")) "1" else "0")
                    SecureStore.setMeta(c, "brain_tg", if (j.optBoolean("telegram")) "1" else "0")
                    // The server has its own brain: it answers Telegram and runs tasks itself, the phone only shares Nana's persona.
                    if (j.optBoolean("agent")) { syncPersona(c); BrainPlugin.syncProviders(c, false); continue }
                }
                if (!BrainPlugin.runTasks(c)) continue
                val r = BrainPlugin.call(c, "GET", "/v1/tasks/due")
                if (!r.ok) continue
                val items = r.json().optJSONArray("items") ?: continue
                for (i in 0 until items.length()) {
                    val t = items.getJSONObject(i)
                    val ans = runPrompt(c, listOf(Msg("user", taskPrompt(t.optString("prompt"))))) ?: continue
                    deliver(c, t.optString("deliver", "notify"), ans)
                    BrainPlugin.call(c, "POST", "/v1/tasks/" + t.optString("id").filter { it.isLetterOrDigit() } + "/done", JSONObject().put("result", ans.take(1500)).toString())
                }
            } catch (e: Exception) {}
        }
    }

    // ---- Telegram auto-reply ----
    private val history = ArrayList<Msg>()
    private val lastHint = HashMap<String, Long>()

    private fun loopTelegram(c: Context, my: Int) {
        var errs = 0
        while (alive(my)) {
            try {
                if (!TelegramPlugin.isConnected(c) || !TelegramPlugin.autoOn(c) || SecureStore.meta(c, "brain_tg") == "1") { sleep(5000); continue }
                val tok = TelegramPlugin.tokenFor(c)
                val off = SecureStore.meta(c, "tg_offset").toLongOrNull() ?: 0L
                val r = Http.call("GET", "https://api.telegram.org/bot$tok/getUpdates?timeout=20&allowed_updates=" + Http.enc("[\"message\"]") + (if (off > 0) "&offset=$off" else ""))
                if (!r.ok) { errs++; sleep(minOf(60000L, 3000L * errs)); continue }
                errs = 0
                val res = r.json().optJSONArray("result") ?: continue
                for (i in 0 until res.length()) {
                    val u = res.getJSONObject(i)
                    SecureStore.setMeta(c, "tg_offset", (u.optLong("update_id") + 1).toString())
                    val m = u.optJSONObject("message") ?: continue
                    val chat = m.optJSONObject("chat") ?: continue
                    val chatId = chat.optLong("id").toString()
                    val text = m.optString("text").trim()
                    if (text.isEmpty() || chat.optString("type") != "private") continue
                    val owner = TelegramPlugin.owner(c)
                    if (owner.isEmpty()) {
                        val now = System.currentTimeMillis()
                        if (now - (lastHint[chatId] ?: 0L) > 600000L) {
                            lastHint[chatId] = now
                            TelegramPlugin.send(c, chatId, "Your chat id is $chatId. Put it in Nana > Settings > Connected Apps > Telegram > Your chat id, then message me again.")
                        }
                        continue
                    }
                    if (chatId != owner) continue
                    handle(c, chatId, text)
                }
            } catch (e: Exception) { errs++; sleep(minOf(60000L, 3000L * errs)) }
        }
    }

    private fun handle(c: Context, chat: String, text: String) {
        TelegramPlugin.typing(c, chat)
        val hist = synchronized(history) { history.add(Msg("user", text)); while (history.size > 10) history.removeAt(0); ArrayList(history) }
        val ans = runPrompt(c, hist, "CHANNEL: the user wrote this on Telegram. Reply short and plain, no markdown. Nothing on Telegram can ask for approval: if something needs it, say to do it in the app.")
        val out = ans ?: "Nana could not answer: " + lastError
        if (ans != null) synchronized(history) { history.add(Msg("assistant", ans)); while (history.size > 10) history.removeAt(0) }
        TelegramPlugin.send(c, chat, out)
    }

    fun promptBlock(): String =
        "SCHEDULED TASKS: when the user asks to do something later, at a time, or repeatedly, use task_schedule (this phone) or brain_task_add (their brain server, if connected). " +
        "When they ask what is scheduled use task_list, and to cancel use task_cancel. Only schedule what the user asked for. Reminders stay silent notifications."
}

object BgTools {
    private var done = false
    private fun fmt(ms: Long) = SimpleDateFormat("EEE d MMM, h:mm a", Locale.getDefault()).format(Date(ms))

    @Synchronized fun register() {
        if (done) return
        done = true
        ToolRegistry.register(ToolDef(
            "task_schedule",
            "Schedule a background job on this phone. At that time Nana does the prompt like a normal request (she can use tools) and sends the result. Give minutes, or at (HH:mm) with an optional date (YYYY-MM-DD). Only when the user asked.",
            listOf(ParamSpec("prompt", "string", true), ParamSpec("minutes", "int"), ParamSpec("at", "string"), ParamSpec("date", "string"),
                ParamSpec("repeat", "string", false, listOf("daily", "weekly")), ParamSpec("deliver", "string", false, listOf("telegram", "notify", "none"))),
            false, false, false, false
        ) { c, a ->
            val p = a.optString("prompt").trim().take(1500)
            if (p.isEmpty()) return@ToolDef "Error: say what the task should do."
            val at = BgTime.parse(a) ?: return@ToolDef "Error: give when: minutes, or at (HH:mm) with an optional date (YYYY-MM-DD)."
            val tgOk = TelegramPlugin.isConnected(c) && TelegramPlugin.owner(c).isNotEmpty()
            var how = a.optString("deliver").ifEmpty { if (tgOk) "telegram" else "notify" }
            if (how == "telegram" && !tgOk) how = "notify"
            val id = Bg.addTask(c, p, at, a.optString("repeat"), how)
            BgService.ensure(c)
            if (id.isEmpty()) "Error: too many tasks already." else "Scheduled (id $id) for " + fmt(at) + ", result by $how. Nana has to be running on the phone."
        })
        ToolRegistry.register(ToolDef("task_list", "List the background tasks scheduled on this phone.", emptyList(), false, true, false, false) { c, _ ->
            val l = Bg.listTasks(c)
            if (l.isEmpty()) "No tasks scheduled on this phone." else l.joinToString("\n") { it.optString("id") + " | " + fmt(it.optLong("at")) + " | " + it.optString("repeat").ifEmpty { "once" } + " | " + it.optString("prompt").take(60) }
        })
        ToolRegistry.register(ToolDef("task_cancel", "Cancel a background task on this phone by id (from task_list), or all.", listOf(ParamSpec("id", "string", true)), false, false, false, false) { c, a ->
            val n = Bg.cancelTasks(c, a.optString("id").trim())
            if (n > 0) "Cancelled $n." else "No task with that id."
        })
    }
}
