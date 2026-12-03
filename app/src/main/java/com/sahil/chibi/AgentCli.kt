package com.sahil.chibi

import android.content.Context

/**
 * agent-browser style commands for Nana's built-in browser.
 * The real agent-browser is a desktop program (Rust + Chrome) and cannot run inside an Android app, so Nana speaks the same
 * commands (open, snapshot, click @e3, fill @e2 "text", press Enter, scroll, get text ...) and runs them on her own WebView.
 * @eN means element [N] of the last snapshot.
 */
object AgentCli {
    private fun words(cmd: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var q = ' '
        var any = false
        var esc = false
        for (ch in cmd) {
            if (esc) { sb.append(ch); esc = false; continue }
            if (ch == '\\' && q != '\'') { esc = true; continue }
            if (q != ' ') { if (ch == q) q = ' ' else sb.append(ch) }
            else if (ch == '"' || ch == '\'') { q = ch; any = true }
            else if (ch == ' ' || ch == '\t' || ch == '\n') { if (sb.isNotEmpty() || any) { out.add(sb.toString()); sb.setLength(0); any = false } }
            else sb.append(ch)
        }
        if (sb.isNotEmpty() || any) out.add(sb.toString())
        return out
    }

    /** "@e3" or "3" gives 3, anything else gives -1. */
    private fun refId(t: String): Int {
        val m = Regex("^@?e?(\\d{1,4})$").find(t.trim()) ?: return -1
        return m.groupValues[1].toInt()
    }

    private fun target(ctx: Context, t: String): Int {
        val id = refId(t)
        if (id >= 0) return id
        return AgentBrowser.findId(ctx, t)
    }

    private val HELP = "agent_browser commands (same names as the agent-browser CLI; @e3 = element [3] of the last snapshot):\n" +
        "open <url> | back | forward | reload | snapshot [-i] | click <@e3|label> | fill <@e3|label> <text> | type <@e3|label> <text>\n" +
        "press <Enter|Tab|Escape|ArrowDown...> | select <@e3> <option> | scroll <up|down|top|bottom> | scrollintoview <text>\n" +
        "get text|title|url|value <@e3>|count <css> | find text|label|placeholder|role <value> click|fill [text] | wait <ms> | wait --text <text>\n" +
        "eval <javascript> | batch \"cmd1\" \"cmd2\" | tab | skills list | skills get core\n" +
        "Passwords: fill @e5 \"{{vault:NAME}}\" (the user taps Allow first)."

    /** Runs one command line, for example: open https://example.com */
    fun run(ctx: Context, line: String): String {
        val w = words(line.trim())
        if (w.isEmpty()) return HELP
        val cmd = w[0].lowercase()
        val a = w.drop(1)
        val args = a.filter { !it.startsWith("--json") }
        return try {
            when (cmd) {
                "--help", "help", "-h" -> HELP
                "--version", "version" -> "agent-browser compatible front end for Nana's browser (not the desktop CLI)"
                "open", "goto", "navigate" -> {
                    if (args.isEmpty()) AgentBrowser.snapshot(ctx) else AgentBrowser.open(ctx, args.first { !it.startsWith("--") })
                }
                "back" -> AgentBrowser.back(ctx)
                "forward" -> AgentBrowser.nav(ctx, "forward")
                "reload" -> AgentBrowser.nav(ctx, "reload")
                "snapshot" -> AgentBrowser.snapshot(ctx)
                "click", "dblclick", "tap" -> {
                    val t = args.filter { !it.startsWith("--") }.joinToString(" ")
                    if (t.isEmpty()) "Usage: click <@e3 or label>"
                    else {
                        val id = refId(t)
                        if (id >= 0) AgentBrowser.click(ctx, id) else AgentBrowser.clickText(ctx, t)
                    }
                }
                "fill", "type" -> {
                    if (args.size < 2) "Usage: $cmd <@e3 or label> <text>"
                    else {
                        val id = target(ctx, args[0])
                        if (id < 0) "No element matches '" + args[0] + "'. Run snapshot and use @eN."
                        else AgentBrowser.type(ctx, id, args.drop(1).joinToString(" "), false)
                    }
                }
                "press", "key" -> if (args.isEmpty()) "Usage: press <key>" else AgentBrowser.keys(ctx, args[0].substringAfterLast('+'))
                "select" -> {
                    if (args.size < 2) "Usage: select <@e3> <option>"
                    else {
                        val id = target(ctx, args[0])
                        if (id < 0) "No dropdown matches '" + args[0] + "'." else AgentBrowser.select(ctx, id, args.drop(1).joinToString(" "))
                    }
                }
                "scroll" -> when (args.firstOrNull() ?: "down") {
                    "top" -> AgentBrowser.scrollEdge(ctx, true)
                    "bottom" -> AgentBrowser.scrollEdge(ctx, false)
                    "up" -> AgentBrowser.scroll(ctx, false)
                    else -> AgentBrowser.scroll(ctx, true)
                }
                "scrollintoview", "scrollinto" -> AgentBrowser.scrollTo(ctx, args.joinToString(" "))
                "get" -> {
                    val what = args.firstOrNull() ?: ""
                    val rest = args.drop(1).joinToString(" ")
                    when (what) {
                        "title" -> AgentBrowser.eval(ctx, "document.title")
                        "url" -> AgentBrowser.eval(ctx, "location.href")
                        "text" -> AgentBrowser.eval(ctx, "document.body?document.body.innerText:''").take(6000)
                        "html" -> AgentBrowser.eval(ctx, "document.documentElement.outerHTML").take(6000)
                        "count" -> AgentBrowser.eval(ctx, "document.querySelectorAll(" + org.json.JSONObject.quote(rest) + ").length")
                        "value" -> {
                            val id = refId(rest)
                            if (id < 0) "Usage: get value @e3"
                            else AgentBrowser.eval(ctx, "(function(){var e=document.querySelector('[data-nid=\"" + id + "\"]');return e&&e.type!=='password'?e.value:''})()")
                        }
                        else -> "Usage: get text|title|url|html|value @e3|count <css>"
                    }
                }
                "find" -> {
                    if (args.size < 2) "Usage: find text|label|placeholder|role <value> [click|fill <text>]"
                    else {
                        val value = args[1]
                        val action = args.getOrNull(2) ?: "click"
                        val id = AgentBrowser.findId(ctx, value)
                        if (id < 0) "Nothing on the page matches '$value'."
                        else if (action == "fill" || action == "type") AgentBrowser.type(ctx, id, args.drop(3).joinToString(" "), false)
                        else AgentBrowser.click(ctx, id)
                    }
                }
                "wait" -> {
                    val ti = args.indexOf("--text")
                    if (ti >= 0 && ti + 1 < args.size) AgentBrowser.waitAndRead(ctx, 10, args[ti + 1])
                    else {
                        val n = args.firstOrNull { it.toIntOrNull() != null }?.toInt()
                        if (n != null) AgentBrowser.waitAndRead(ctx, (n / 1000).coerceIn(1, 15))
                        else AgentBrowser.waitAndRead(ctx, 3)
                    }
                }
                "eval" -> AgentBrowser.eval(ctx, args.filter { it != "--stdin" }.joinToString(" ")).take(3000)
                "batch" -> {
                    val bail = args.contains("--bail")
                    val sb = StringBuilder()
                    for (c in args.filter { it != "--bail" }) {
                        val r = run(ctx, c)
                        sb.append("> ").append(c).append('\n').append(r.take(1500)).append("\n\n")
                        if (bail && (r.startsWith("No ") || r.startsWith("Usage") || r.startsWith("The user did not"))) break
                    }
                    sb.toString().trim()
                }
                "tab" -> if (args.firstOrNull() == "new" && args.size > 1) AgentBrowser.open(ctx, args[1]) else "1 tab: " + AgentBrowser.eval(ctx, "document.title + ' - ' + location.href")
                "skills" -> if (args.firstOrNull() == "list") "agent-browser (bundled). Open it with use_skill {\"name\":\"agent-browser\"}." else Skills.text(ctx, "agent-browser")
                "screenshot" -> "Screenshots are not returned as text. Use snapshot, or look_screen if the user asked you to look."
                "install", "upgrade", "doctor" -> "Nothing to install: Nana already has her own browser inside the app."
                "close", "quit", "exit" -> "Nana keeps her browser open. The user can close the floating window."
                "cookies", "state", "auth", "network", "set", "mouse", "record", "trace", "profiler", "stream", "dashboard", "mcp", "chat", "connect", "pdf", "upload", "download", "drag", "keyboard", "hover", "focus", "check", "uncheck" ->
                    "'" + cmd + "' needs the desktop agent-browser (Chrome). On the phone use: open, snapshot, click, fill, press, scroll, get, find, wait, eval, batch."
                else -> "Unknown command '" + cmd + "'.\n" + HELP
            }
        } catch (e: Throwable) { "Error: " + (e.message ?: e.toString()).take(200) }
    }
}
