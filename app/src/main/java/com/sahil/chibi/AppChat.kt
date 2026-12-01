package com.sahil.chibi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Nana's chat inside the app (the Chat tab), so you do not need the overlay while the app is open.
 * It talks to the same Agent as the overlay, with its own saved history.
 */
object AppChat {
    private class M(val id: Int, val role: String, val text: String, val t: Long)

    private val msgs = ArrayList<M>()
    private var nextId = 1
    private var loaded = false
    @Volatile private var busy = false
    @Volatile private var step = ""
    @Volatile private var gen = 0
    @Volatile private var app: Context? = null

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("appchat", Context.MODE_PRIVATE)

    private fun ensure(c: Context) {
        synchronized(msgs) {
            if (loaded) return
            loaded = true
            try {
                val a = JSONArray(prefs(c).getString("h", "[]"))
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    msgs.add(M(nextId++, o.optString("r"), o.optString("c"), o.optLong("t")))
                }
            } catch (e: Exception) {}
        }
    }

    private fun save() {
        val c = app ?: return
        try {
            val a = JSONArray()
            synchronized(msgs) { msgs.takeLast(60).forEach { a.put(JSONObject().put("r", it.role).put("c", it.text.take(6000)).put("t", it.t)) } }
            prefs(c).edit().putString("h", a.toString()).apply()
        } catch (e: Exception) {}
    }

    private fun add(role: String, text: String) {
        synchronized(msgs) {
            msgs.add(M(nextId++, role, text, System.currentTimeMillis()))
            while (msgs.size > 80) msgs.removeAt(0)
        }
        save()
    }

    /** Messages newer than `since`, plus whether Nana is working. */
    fun state(ctx: Context, since: Int): String {
        app = ctx.applicationContext
        ensure(ctx)
        val a = JSONArray()
        synchronized(msgs) {
            for (m in msgs) if (m.id > since) a.put(JSONObject().put("id", m.id).put("role", m.role).put("text", m.text).put("t", m.t))
        }
        return JSONObject().put("busy", busy).put("step", step).put("msgs", a).toString()
    }

    fun send(ctx: Context, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        app = ctx.applicationContext
        ensure(ctx)
        add("user", t)
        busy = true
        step = ""
        val g = ++gen
        Thread {
            try {
                val conf = ConfigStore.load(ctx)
                val hist = synchronized(msgs) { msgs.takeLast(30).map { Msg(if (it.role == "user") "user" else "assistant", it.text) } }
                val snap = Compactor.build(ctx, conf, hist)
                val res = Agent.run(ctx, conf, snap, false) { s -> if (gen == g) step = s.take(80) }
                if (gen == g) {
                    val clean = res.text.replace(Regex("^\\s*\\[(\\w+)]\\s*"), "").trim().ifEmpty { "..." }
                    add("assistant", clean)
                }
            } catch (e: Agent.Interrupted) {
                if (gen == g) add("assistant", "(stopped)")
            } catch (e: Exception) {
                if (gen == g) add("assistant", "Error: " + (e.message ?: e.toString()).take(240))
            } finally {
                if (gen == g) { busy = false; step = "" }
            }
        }.start()
    }

    fun stop() {
        gen++
        busy = false
        step = ""
        try { Agent.stop() } catch (e: Exception) {}
    }

    fun clear(ctx: Context) {
        app = ctx.applicationContext
        stop()
        synchronized(msgs) { msgs.clear() }
        prefs(ctx).edit().remove("h").apply()
    }
}
