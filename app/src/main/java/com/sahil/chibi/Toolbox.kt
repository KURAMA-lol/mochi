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
        val bin = File(Shell.home(c), "bin").list()?.sorted() ?: emptyList()
        if (bin.isNotEmpty()) sb.append("- scripts in ~/bin: ").append(bin.joinToString(", ")).append('\n')
        return sb.toString().trimEnd()
    }

    /** Shown in the system prompt on every run. */
    fun block(c: Context): String {
        val l = list(c)
        val base = "\n\nYOUR TOOLBOX AND TERMINAL: shell_run works in your own folder, which keeps its files between chats. Your PATH includes ~/bin (shell scripts you save there run by name). Built in: skills add <link|owner/repo>, agent-browser <command>, pip install <pkg>, python -c, curl/wget (public links), which, toolbox. This Android phone has no npm, node, apt or native installers, so do not claim you installed those: say what is possible instead (agent_browser tool, pip, skills, scripts). Never say something is not installed without checking the list below or running toolbox."
        return base + (if (l.isEmpty()) "\nInstalled so far: nothing." else "\nInstalled so far:\n" + l)
    }
}
