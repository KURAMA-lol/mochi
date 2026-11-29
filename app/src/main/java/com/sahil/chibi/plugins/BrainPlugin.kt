package com.sahil.chibi.plugins

import android.content.Context
import android.net.Uri
import com.sahil.chibi.BgTime
import com.sahil.chibi.ConfigStore
import com.sahil.chibi.ParamSpec
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Nana's own server (see server/ in the repo). She keeps notes there (brain_get / brain_set) and the server can
 * hold scheduled tasks that Nana picks up and runs when they are due, even if you set them from another device.
 */
object BrainPlugin : Plugin {
    override val id = "brain"
    override val name = "Brain server"
    override val icon = "🧠"
    override val description = "Your own always-on server for Nana: a place to keep notes and tasks she can read and write."
    override val fields = listOf(
        PluginField("url", "Server address", "http://1.2.3.4:8080"),
        PluginField("token", "Server token", "the BRAIN_TOKEN you set", secret = true)
    )
    override val help = "Run server/brain_server.py from the repo on your server (steps in server/README.md), set BRAIN_TOKEN there, then paste the address and the same token here."
    override val options = listOf(
        PluginField("run_tasks", "Run tasks the server schedules (only if the server has no brain of its own)", toggle = true),
        PluginField("share_providers", "Share my AI providers with the server (sent over the network, read the server README first)", toggle = true)
    )

    override fun optionValues(ctx: Context) = mapOf("run_tasks" to (if (runTasks(ctx)) "1" else "0"), "share_providers" to (if (sharing(ctx)) "1" else "0"))

    override fun saveOptions(ctx: Context, input: Map<String, String>) {
        SecureStore.setMeta(ctx, "brain_run", if (input["run_tasks"] == "1") "1" else "0")
        val share = input["share_providers"] == "1"
        SecureStore.setMeta(ctx, "brain_share", if (share) "1" else "0")
        if (!isConnected(ctx)) return
        val app = ctx.applicationContext
        Thread {
            if (share) syncProviders(app, true)
            else { call(app, "DELETE", "/v1/providers"); SecureStore.setMeta(app, "brain_prov_hash", "") }
        }.start()
    }

    fun sharing(c: Context) = SecureStore.meta(c, "brain_share") == "1"

    private fun providersJson(c: Context): String {
        val arr = JSONArray()
        for (p in ConfigStore.load(c).providers) {
            if (!p.enabled || p.type !in listOf("openai", "anthropic", "gemini")) continue
            arr.put(JSONObject().put("name", p.name).put("type", p.type).put("baseUrl", p.baseUrl).put("apiKey", p.apiKey).put("model", p.model)
                .put("priority", p.priority).put("tags", p.tags).put("timeoutSec", p.timeoutSec).put("maxTokens", p.maxTokens)
                .put("temperature", p.temperature).put("enabled", true))
        }
        return JSONObject().put("providers", arr).toString()
    }

    /** Sends the app's AI providers to the server when sharing is on. Without force it only sends when they changed. */
    fun syncProviders(c: Context, force: Boolean): Boolean {
        if (!isConnected(c) || !sharing(c)) return false
        val body = providersJson(c)
        val h = body.hashCode().toString()
        if (!force && SecureStore.meta(c, "brain_prov_hash") == h) return true
        val r = call(c, "PUT", "/v1/providers", body)
        if (r.ok) SecureStore.setMeta(c, "brain_prov_hash", h)
        return r.ok
    }

    /** Address of the web dashboard. The token is in the part after # so it is not sent to the server in the request. */
    fun dashboardUrl(c: Context): String = if (!isConnected(c)) "" else base(c) + "/#t=" + Uri.encode(tok(c))

    private fun base(c: Context) = SecureStore.meta(c, "brain_url")
    private fun tok(c: Context) = SecureStore.get(c, "brain_token")
    fun runTasks(c: Context) = SecureStore.meta(c, "brain_run") != "0"

    override fun isConnected(ctx: Context) = base(ctx).isNotEmpty() && tok(ctx).isNotEmpty()
    override fun account(ctx: Context) = base(ctx).substringAfter("://")

    /** One request to the server. code 0 means it could not be reached. */
    fun call(c: Context, method: String, path: String, body: String? = null): Http.Res =
        try { Http.call(method, base(c) + path, mapOf("Authorization" to "Bearer " + tok(c)), body) } catch (e: Exception) { Http.Res(0, "") }

    private fun err(r: Http.Res) = when (r.code) {
        0 -> "Could not reach the brain server."
        401 -> "The brain server refused the token. Reconnect it in Settings."
        else -> "Brain server problem: " + Http.why(r)
    }

    override fun connect(ctx: Context, input: Map<String, String>, done: (Boolean, String) -> Unit) {
        var u = (input["url"] ?: "").trim().trimEnd('/')
        val t = (input["token"] ?: "").trim()
        if (u.isEmpty() || t.length < 8) { done(false, "Enter the server address and the token."); return }
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        Thread {
            try {
                val r = Http.call("GET", "$u/v1/ping", mapOf("Authorization" to "Bearer $t"))
                if (r.ok && r.json().optBoolean("ok")) {
                    val pj = r.json()
                    SecureStore.setMeta(ctx, "brain_url", u)
                    SecureStore.put(ctx, "brain_token", t)
                    SecureStore.setMeta(ctx, "brain_agent", if (pj.optBoolean("agent")) "1" else "0")
                    SecureStore.setMeta(ctx, "brain_tg", if (pj.optBoolean("telegram")) "1" else "0")
                    done(true, if (pj.optBoolean("agent")) "Connected. The server has its own Nana brain: it answers Telegram and runs tasks itself, even when this phone is off." else "Connected to the brain server (notes and tasks only).")
                } else done(false, if (r.code == 401) "The server refused this token." else "That address did not answer like a brain server (" + r.code + ").")
            } catch (e: Exception) { done(false, "Could not reach the server. Check the address and port, and that it is running.") }
        }.start()
    }

    override fun disconnect(ctx: Context) {
        SecureStore.setMeta(ctx, "brain_url", "")
        SecureStore.setMeta(ctx, "brain_agent", "0")
        SecureStore.setMeta(ctx, "brain_tg", "0")
        SecureStore.remove(ctx, "brain_token")
    }

    private fun kvPath(key: String) = "/v1/kv/" + Uri.encode(key.trim().trim('/'), "/")
    private fun fmt(ms: Long) = SimpleDateFormat("EEE d MMM, h:mm a", Locale.getDefault()).format(Date(ms))

    override val tools = listOf(
        PluginTool("brain_get", "Read a note from Nana's brain server by key.", listOf(ParamSpec("key", "string", true)), readOnly = true) { c, a ->
            val r = call(c, "GET", kvPath(a.optString("key")))
            when {
                r.code == 404 -> "No note with that key."
                !r.ok -> err(r)
                else -> r.json().optString("value")
            }
        },
        PluginTool("brain_set", "Save a note on Nana's brain server under a key (replaces the old value).", listOf(ParamSpec("key", "string", true), ParamSpec("value", "string", true)), readOnly = false) { c, a ->
            val r = call(c, "PUT", kvPath(a.optString("key")), JSONObject().put("value", a.optString("value")).toString())
            if (r.ok) "Saved." else err(r)
        },
        PluginTool("brain_list", "List the notes on Nana's brain server (key and start of the value). prefix is optional.", listOf(ParamSpec("prefix", "string")), readOnly = true) { c, a ->
            val r = call(c, "GET", "/v1/kv?prefix=" + Http.enc(a.optString("prefix")))
            if (!r.ok) return@PluginTool err(r)
            val items = r.json().optJSONArray("items")
            if (items == null || items.length() == 0) return@PluginTool "No notes yet."
            val sb = StringBuilder()
            for (i in 0 until items.length()) { val o = items.getJSONObject(i); sb.append(o.optString("key")).append(": ").append(o.optString("value").replace("\n", " ").take(60)).append('\n') }
            sb.toString().trimEnd()
        },
        PluginTool("brain_delete", "Delete a note from Nana's brain server.", listOf(ParamSpec("key", "string", true)), readOnly = false) { c, a ->
            val r = call(c, "DELETE", kvPath(a.optString("key")))
            if (r.ok) "Deleted." else err(r)
        },
        PluginTool(
            "brain_task_add",
            "Schedule a job on the brain server. At that time Nana picks it up, does it (she can use tools) and sends the result. Give minutes, or at (HH:mm) with an optional date (YYYY-MM-DD). Only when the user asked.",
            listOf(ParamSpec("prompt", "string", true), ParamSpec("minutes", "int"), ParamSpec("at", "string"), ParamSpec("date", "string"),
                ParamSpec("repeat", "string", false, listOf("daily", "weekly")), ParamSpec("deliver", "string", false, listOf("telegram", "notify", "none"))),
            readOnly = false
        ) { c, a ->
            val at = BgTime.parse(a) ?: return@PluginTool "Error: give when: minutes, or at (HH:mm) with an optional date (YYYY-MM-DD)."
            val deliver = a.optString("deliver").ifEmpty { if (TelegramPlugin.isConnected(c) && TelegramPlugin.owner(c).isNotEmpty()) "telegram" else "notify" }
            val body = JSONObject().put("prompt", a.optString("prompt").take(1500)).put("at", at).put("repeat", a.optString("repeat")).put("deliver", deliver).toString()
            val r = call(c, "POST", "/v1/tasks", body)
            if (r.ok) "Scheduled on the server for " + fmt(at) + ". Nana must be running on the phone to pick it up." else err(r)
        },
        PluginTool("brain_tasks", "List the tasks scheduled on the brain server.", emptyList(), readOnly = true) { c, _ ->
            val r = call(c, "GET", "/v1/tasks")
            if (!r.ok) return@PluginTool err(r)
            val items = r.json().optJSONArray("items")
            if (items == null || items.length() == 0) return@PluginTool "No tasks on the server."
            val sb = StringBuilder()
            for (i in 0 until items.length()) {
                val o = items.getJSONObject(i)
                sb.append(o.optString("id")).append(" | ").append(fmt(o.optLong("at"))).append(" | ").append(o.optString("repeat").ifEmpty { "once" }).append(" | ").append(o.optString("prompt").take(60)).append('\n')
            }
            sb.toString().trimEnd()
        },
        PluginTool("brain_task_cancel", "Cancel a task on the brain server by its id (from brain_tasks).", listOf(ParamSpec("id", "string", true)), readOnly = false) { c, a ->
            val id = a.optString("id").filter { it.isLetterOrDigit() }
            if (id.isEmpty()) return@PluginTool "Error: give the task id."
            val r = call(c, "DELETE", "/v1/tasks/$id")
            if (r.ok) "Cancelled." else err(r)
        }
    )
}
