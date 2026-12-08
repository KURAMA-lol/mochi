package com.sahil.chibi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The one conversation. The overlay chat, the Chat tab in the app, background follow-ups and finished jobs all
 * read and write here, so every surface shows the same messages, the same busy state and the same working steps.
 */
object ChatStore {
    class Media(val path: String, val name: String, val mime: String, val size: Long) {
        val isImage get() = mime.startsWith("image/")
        val isVideo get() = mime.startsWith("video/")
    }
    class M(val id: Int, val role: String, val text: String, val t: Long, val src: String, val media: List<Media> = emptyList())
    class Approval(val id: Int, val what: String)

    /** One working step, kept for the app's steps card (the overlay draws the same steps in Timeline). */
    class Step(var title: String, var sub: String, var input: String, var result: String, var state: Int, var count: Int, var t0: Long, var ms: Long)

    interface Listener {
        fun onMessage(m: M) {}
        fun onRun(on: Boolean, title: String, src: String, status: String) {}
        fun onEvent(kind: String, text: String) {}
        fun onCleared() {}
    }

    /** The provider the user picked for the next messages (null = Auto). Shared by the overlay chip and the app's model picker. */
    @Volatile var pick: String? = null

    /** Files the user attached in the app and has not sent yet. */
    val pendingAtts = CopyOnWriteArrayList<Att>()

    @Volatile var approval: Approval? = null; private set
    @Volatile private var apLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var apAnswer = false
    private var apSeq = 0

    /** Allow / Deny for a run that started in the app: the app's Chat tab shows the card. Blocks the agent thread. */
    fun askApproval(what: String): Boolean {
        val l = java.util.concurrent.CountDownLatch(1)
        apAnswer = false; apLatch = l; approval = Approval(++apSeq, what)
        try { l.await(120, java.util.concurrent.TimeUnit.SECONDS) } catch (e: InterruptedException) {}
        approval = null; apLatch = null
        return apAnswer
    }
    fun answerApproval(ok: Boolean) { apAnswer = ok; apLatch?.countDown() }
    fun cancelApproval() { apAnswer = false; apLatch?.countDown() }

    fun mediaDir(c: Context): java.io.File = java.io.File(c.filesDir, "chat_media").apply { mkdirs() }

    /** Key used in app URLs (https://nana.local/m/<key>), only for files in Nana's own folders. */
    fun mediaKey(c: Context, f: java.io.File): String? {
        val p = try { f.canonicalPath } catch (e: Exception) { return null }
        val md = mediaDir(c).canonicalPath; val ad = Attach.dir(c).canonicalPath
        return when {
            p.startsWith(md + "/") -> "c/" + android.net.Uri.encode(p.substring(md.length + 1))
            p.startsWith(ad + "/") -> "a/" + android.net.Uri.encode(p.substring(ad.length + 1))
            else -> null
        }
    }
    fun mediaFile(c: Context, key: String): java.io.File? {
        val kind = key.substringBefore('/'); val name = android.net.Uri.decode(key.substringAfter('/'))
        val base = (if (kind == "c") mediaDir(c) else if (kind == "a") Attach.dir(c) else return null).canonicalFile
        val f = java.io.File(base, name).canonicalFile
        return if (f.path.startsWith(base.path + "/") && f.isFile) f else null
    }

    private val msgs = ArrayList<M>()
    private var nextId = 1
    private var loaded = false
    @Volatile private var app: Context? = null
    private val listeners = CopyOnWriteArrayList<Listener>()

    // ---- run state ----
    @Volatile var running = false; private set
    @Volatile var runTitle = ""; private set
    @Volatile var runSrc = ""; private set
    @Volatile var runStatus = ""; private set
    @Volatile var runStart = 0L; private set
    @Volatile var runEnd = 0L; private set
    private val steps = ArrayList<Step>()

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("chatstore", Context.MODE_PRIVATE)

    fun ensure(c: Context) {
        app = c.applicationContext
        synchronized(msgs) {
            if (loaded) return
            loaded = true
            try {
                var a = JSONArray(prefs(c).getString("h", "[]"))
                if (a.length() == 0 && !prefs(c).getBoolean("migrated", false)) {
                    // first run of the unified chat: bring the overlay's old history over
                    a = JSONArray(c.applicationContext.getSharedPreferences("chat", Context.MODE_PRIVATE).getString("h", "[]"))
                    for (i in 0 until a.length()) {
                        val o = a.getJSONObject(i)
                        msgs.add(M(nextId++, if (o.optString("r") == "user") "user" else "assistant", o.optString("c"), System.currentTimeMillis(), "overlay"))
                    }
                    prefs(c).edit().putBoolean("migrated", true).apply()
                } else {
                    for (i in 0 until a.length()) {
                        val o = a.getJSONObject(i)
                        msgs.add(M(nextId++, o.optString("r"), o.optString("c"), o.optLong("t"), o.optString("s"), readMedia(o.optJSONArray("m"))))
                    }
                }
            } catch (e: Exception) {}
        }
        install()
    }

    /** The agent has one event hook; it is ours, and the overlay's Timeline listens through it. */
    fun install() {
        Agent.onEvent = { k, t -> event(k, t) }
        if (Agent.approver == null) Agent.approver = { what -> askApproval(what) }
    }

    fun addListener(l: Listener) { if (!listeners.contains(l)) listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    private fun save() {
        val c = app ?: return
        try {
            val a = JSONArray()
            synchronized(msgs) { msgs.takeLast(80).forEach { a.put(JSONObject().put("r", it.role).put("c", it.text.take(8000)).put("t", it.t).put("s", it.src).put("m", writeMedia(it.media))) } }
            prefs(c).edit().putString("h", a.toString()).apply()
        } catch (e: Exception) {}
    }

    private fun readMedia(a: JSONArray?): List<Media> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { i -> val o = a.optJSONObject(i); if (o == null || !java.io.File(o.optString("p")).isFile) null else Media(o.optString("p"), o.optString("n"), o.optString("t"), o.optLong("z")) }
    }
    private fun writeMedia(l: List<Media>): JSONArray { val a = JSONArray(); l.forEach { a.put(JSONObject().put("p", it.path).put("n", it.name).put("t", it.mime).put("z", it.size)) }; return a }

    private val TAGS = Regex("<\\s*/?\\s*(image|img)\\b[^>]*>?|image_agent_tag_\\d+", RegexOption.IGNORE_CASE)

    /** Models sometimes print a raw <Image ... /> tag. It must never reach the screen. */
    fun scrubTags(t: String): String {
        if (!TAGS.containsMatchIn(t)) return t
        val x = t.replace(TAGS, "").replace(Regex("\\n{3,}"), "\n\n").trim()
        return if (x.isBlank()) "Done." else x
    }

    fun add(c: Context, role: String, text: String, src: String, media: List<Media> = emptyList()): M {
        ensure(c)
        val m: M
        synchronized(msgs) {
            val l = msgs.lastOrNull()
            if (role == "assistant" && media.isEmpty() && text.isNotBlank() && l != null && l.role == "assistant" && l.media.isNotEmpty() && l.text.trim().equals(text.trim(), true)) return l
            m = M(nextId++, role, if (role == "assistant") scrubTags(text) else text, System.currentTimeMillis(), src, media)
            msgs.add(m)
            while (msgs.size > 100) msgs.removeAt(0)
        }
        save()
        for (l in listeners) try { l.onMessage(m) } catch (e: Throwable) {}
        return m
    }

    /** True when the last message is a picture or file whose caption is exactly this text (so the reply would only repeat it). */
    fun dupOfMedia(c: Context, text: String): Boolean {
        ensure(c)
        val l = synchronized(msgs) { msgs.lastOrNull() } ?: return false
        return l.role == "assistant" && l.media.isNotEmpty() && text.isNotBlank() && l.text.trim().equals(text.trim(), true)
    }

    /** What the agent sees as the conversation so far. */
    fun history(c: Context, max: Int = 60): List<Msg> {
        ensure(c)
        return synchronized(msgs) { msgs.takeLast(max).map { Msg(if (it.role == "user") "user" else "assistant", it.text) } }
    }

    fun all(c: Context): List<M> { ensure(c); return synchronized(msgs) { ArrayList(msgs) } }

    fun isEmpty(c: Context): Boolean { ensure(c); return synchronized(msgs) { msgs.isEmpty() } }

    fun clear(c: Context) {
        ensure(c)
        synchronized(msgs) { msgs.clear() }
        prefs(c).edit().putString("h", "[]").apply()
        synchronized(steps) { steps.clear() }
        running = false; runStatus = ""; cancelApproval()
        for (l in listeners) try { l.onCleared() } catch (e: Throwable) {}
    }

    // ---- runs ----
    fun beginRun(title: String, src: String) {
        synchronized(steps) { steps.clear() }
        runTitle = title; runSrc = src; runStatus = ""; runStart = System.currentTimeMillis(); runEnd = 0L; running = true
        for (l in listeners) try { l.onRun(true, title, src, "") } catch (e: Throwable) {}
    }

    fun endRun(status: String) {
        if (!running) return
        val src = runSrc
        running = false; runStatus = status; runEnd = System.currentTimeMillis()
        synchronized(steps) { for (s in steps) if (s.state == 1) { s.state = if (status == "done") 2 else 3; s.ms = runEnd - s.t0 } }
        for (l in listeners) try { l.onRun(false, runTitle, src, status) } catch (e: Throwable) {}
    }

    private fun event(k: String, t: String) {
        if (running) recordStep(k, t)
        for (l in listeners) try { l.onEvent(k, t) } catch (e: Throwable) {}
    }

    private var lastStep: Step? = null

    private fun recordStep(kind: String, text: String) {
        val now = System.currentTimeMillis()
        synchronized(steps) {
            when (kind) {
                "tool" -> {
                    val name = text.substringBefore('\u0001')
                    val raw = text.substringAfter('\u0001', "")
                    val title = StepFmt.title(name, raw)
                    val sub = StepFmt.sub(name, raw)
                    val p = lastStep
                    if (p != null && p.state >= 2 && p.title == title && p.sub == sub && steps.lastOrNull() === p) {
                        p.count++; p.state = 1; p.t0 = now; p.ms = -1; p.result = ""
                    } else {
                        val s = Step(title, sub, StepFmt.args(raw).take(1500), "", 1, 1, now, -1)
                        steps.add(s); lastStep = s
                    }
                }
                "ok", "fail" -> lastStep?.let {
                    it.state = if (kind == "ok") 2 else 3; it.ms = now - it.t0; it.result = text.take(4000)
                }
                else -> {}
            }
        }
    }

    /** Puts a message with pictures, videos or files into the chat, on every surface. */
    fun addMedia(c: Context, caption: String, files: List<java.io.File>, src: String = "media"): M {
        val ms = files.filter { it.isFile }.map { Media(it.absolutePath, it.name, Attach.guessMime(it.name), it.length()) }
        return add(c, "assistant", caption, src, ms)
    }

    private fun mediaJson(c: Context, l: List<Media>): JSONArray {
        val a = JSONArray()
        for (m in l) a.put(JSONObject().put("name", m.name).put("mime", m.mime).put("size", m.size).put("key", mediaKey(c, java.io.File(m.path)) ?: ""))
        return a
    }

    /** JSON for the app's Chat tab: messages newer than `since`, the busy state and the steps of the current or last run. */
    fun stateJson(c: Context, since: Int): String {
        ensure(c)
        val a = JSONArray()
        synchronized(msgs) {
            for (m in msgs) if (m.id > since) a.put(JSONObject().put("id", m.id).put("role", m.role).put("text", Attach.shown(m.text)).put("t", m.t).put("src", m.src).put("media", mediaJson(c, m.media)))
        }
        val st = JSONArray()
        val now = System.currentTimeMillis()
        synchronized(steps) {
            for (s in steps) st.put(JSONObject().put("title", s.title).put("sub", s.sub).put("input", s.input).put("result", s.result)
                .put("state", s.state).put("count", s.count).put("ms", if (s.state == 1) now - s.t0 else s.ms))
        }
        val last = synchronized(msgs) { msgs.lastOrNull()?.id ?: 0 }
        val run = JSONObject().put("on", running).put("title", runTitle).put("src", runSrc).put("status", runStatus)
            .put("ms", (if (running) now else runEnd) - runStart).put("steps", st).put("after", last)
        val pend = JSONArray()
        pendingAtts.forEach { pend.put(JSONObject().put("name", it.name).put("mime", it.mime).put("size", it.size).put("url", mediaKey(c, it.file) ?: "")) }
        val ap = approval
        return JSONObject().put("busy", running).put("run", run).put("msgs", a).put("last", last).put("pending", pend)
            .put("approval", if (ap == null) JSONObject.NULL else JSONObject().put("id", ap.id).put("what", ap.what)).toString()
    }
}

/** Shared wording for working steps (Timeline in the overlay and the steps card in the app). */
object StepFmt {
    fun label(name: String): String {
        val n = name.lowercase()
        return when {
            n == "agent_browser" -> "Browser"
            n.contains("shell") -> "Running a command"
            n.contains("job_") -> "Starting a background job"
            n.contains("task_") -> "Scheduling a follow-up"
            n.contains("py_run") -> "Running Python"
            n.contains("pip") -> "Installing a package"
            n.contains("skill") -> "Using a skill"
            n.contains("vault") -> "Using a saved secret"
            n.contains("search") -> "Searching the web"
            n.contains("screen_read") -> "Reading the screen"
            n.contains("read") -> "Reading the page"
            n.contains("tap") || n.contains("click") -> "Tapping on screen"
            n.contains("type") -> "Typing"
            n.contains("scroll") -> "Scrolling"
            n.contains("launch") -> "Opening an app"
            n.contains("open") || n.contains("url") -> "Opening a page"
            n.contains("alarm") || n.contains("timer") || n.contains("remind") -> "Setting it up"
            n.contains("status") -> "Checking phone status"
            n.contains("dial") || n.contains("call") -> "Preparing the call"
            else -> name.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
    }

    fun title(name: String, raw: String): String {
        var t = label(name)
        if (name == "agent_browser") {
            val verb = try { JSONObject(raw).optString("command").trim().substringBefore(' ') } catch (e: Exception) { "" }
            if (verb.isNotEmpty()) t = "Browser · " + verb
        }
        return t
    }

    fun args(raw: String): String {
        val o = try { JSONObject(raw) } catch (e: Exception) { return raw.take(1500) }
        val sb = StringBuilder()
        val it = o.keys()
        while (it.hasNext()) { val k = it.next(); sb.append(k).append(": ").append(o.opt(k).toString().take(800)).append('\n') }
        return sb.toString().trim()
    }

    fun sub(name: String, raw: String): String {
        val o = try { JSONObject(raw) } catch (e: Exception) { return "" }
        val u = o.optString("url")
        return when {
            name == "agent_browser" -> o.optString("command").substringAfter(' ', "").take(60)
            u.isNotEmpty() -> try { val x = java.net.URI(if (u.startsWith("http")) u else "https://" + u); ((x.host ?: u) + (x.path ?: "").let { p -> if (p.length > 1) p.take(26) else "" }).take(52) } catch (e: Exception) { u.take(52) }
            o.has("command") -> o.optString("command").take(60)
            o.has("query") -> o.optString("query").take(60)
            o.optString("text").isNotEmpty() -> "\"" + o.optString("text").take(44) + "\""
            o.optString("source").isNotEmpty() -> o.optString("source").take(52)
            o.optString("name").isNotEmpty() -> o.optString("name").take(44)
            o.has("id") -> "element " + o.optInt("id")
            o.optString("direction").isNotEmpty() -> o.optString("direction")
            o.optString("key").isNotEmpty() -> o.optString("key")
            else -> ""
        }
    }
}
