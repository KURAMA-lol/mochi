package com.sahil.chibi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What Nana has installed or saved for herself. It lives in her scratch folder (.toolbox.json) and is shown to her in every run,
 * so "I installed it earlier" is a fact she can check instead of a guess she forgets.
 */
object Toolbox {
    private fun file(c: Context) = File(Shell.home(c), ".toolbox.json")

    private fun load(c: Context): JSONArray = try { JSONArray(file(c).readText()) } catch (e: Exception) { JSONArray() }

    fun record(c: Context, kind: String, name: String, note: String = "") {
        try {
            val a = load(c)
            val out = JSONArray()
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                if (!(o.optString("kind") == kind && o.optString("name") == name)) out.put(o)
            }
            out.put(JSONObject().put("kind", kind).put("name", name).put("note", note.take(120)).put("t", System.currentTimeMillis()))
            val keep = JSONArray()
            val from = if (out.length() > 60) out.length() - 60 else 0
            for (i in from until out.length()) keep.put(out.get(i))
            file(c).writeText(keep.toString())
        } catch (e: Exception) {}
    }

    fun list(c: Context): String {
        val a = load(c)
        val sb = StringBuilder()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            sb.append("- ").append(o.optString("kind")).append(": ").append(o.optString("name"))
            if (o.optString("note").isNotEmpty()) sb.append(" (").append(o.optString("note")).append(")")
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** Shown in the system prompt on every run. */
    fun block(c: Context): String {
        val l = list(c)
        val ready = TermuxBridge.state(c) == "ready"
        val base = if (ready) "\n\nTOOLS YOU INSTALLED: when the user names a command or a tool you installed in Termux (like eyes), it is real and works: run it with shell_run, first `<tool> --help` if unsure, then the real command. Never say it is unsupported, never say you cannot use it, and never answer \"checking now\" without running a tool. Instagram, YouTube, X links etc. go to the installed tool through shell_run, not agent_reach. A long run goes through job_start.\n\nYOUR TERMINAL: shell_run runs in Termux, a real Linux terminal on this phone (home " + TermuxBridge.HOME + "). pkg/apt, pip, npm, node, git, python, curl, ssh all work. Everything you install or save there stays for good and can be used again in any later chat; check with command -v <tool> or pkg list-installed before installing again, and never claim something is missing without checking. Scripts saved in ~/bin run by name. Long jobs: nohup sh -c '...' > ~/.nana/job.log 2>&1 & and read the log later. Also built in: skills add <link|owner/repo>, agent-browser <command>, toolbox."
        else "\n\nYOUR TERMINAL: Termux is not ready (" + TermuxBridge.state(c) + "), so shell_run cannot run commands yet; it replies with the one step the user must do (Settings > Data > Terminal). Do not pretend anything was installed or run. Built in without Termux: skills add <link|owner/repo>, agent-browser <command>, py_run/pip_install for pure Python."
        return base + (if (l.isEmpty()) "\nNoted so far: nothing." else "\nNoted so far (Nana's list, not the full Termux contents):\n" + l)
    }
}
