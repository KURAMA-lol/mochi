package com.sahil.chibi

import android.content.Context
import java.io.File

/** Nana's terminal is Termux (TermuxBridge). Commands need no Allow card when the user's message told her to run something; python and pip (in-app) always show one. */
object Shell {
    private val RUN_REQ = Regex("\\b(run|execute|exec|terminal|shell|command|bash|python|script|pip|chala\\w*|ls|cat|grep|ping|install|download|skills?|setup|set up)\\b", RegexOption.IGNORE_CASE)

    fun home(c: Context): File = File(c.filesDir, "shell").apply { mkdirs() }

    /** Null when the user allowed it, else the message to give back. */
    private fun allow(c: Context, text: String): String? {
        val ap = Agent.approver ?: return "Not run: the Allow card is not available. Start Nana first."
        val tag = text.take(120).replace('\n', ' ')
        if (!ap(text)) { AuditLog.add(c, "DENIED: " + tag); return "Not run: the user denied it." }
        AuditLog.add(c, "APPROVED: " + tag)
        return null
    }

    /** shell_run: the command goes to Termux (a real Linux terminal). Nothing runs inside the app. */
    fun run(c: Context, command: String, timeout: Int): String {
        val cmd = command.trim()
        if (cmd.isEmpty()) return "No command given. Example: ls -la"
        if (cmd.length > 20000) return "Not run: the command is too long."
        if (cmd.contains("com.sahil.chibi", true)) return "Blocked: that command reaches Nana's private app data."
        builtin(c, cmd)?.let { return it }
        if (TermuxBridge.state(c) != "ready") return "Not run: " + TermuxBridge.setupHelp(c)
        if (RUN_REQ.containsMatchIn(Agent.requestText())) AuditLog.add(c, "RUN: termux " + cmd.take(120))
        else allow(c, "Run in Termux:\n" + cmd.take(300))?.let { return it }
        val r = TermuxBridge.run(c, cmd, timeout)
        TermuxBridge.noteInstall(c, cmd, r)
        return r
    }

    fun py(c: Context, code: String, timeout: Int): String {
        val src = code.trim()
        if (src.isEmpty()) return "No code given."
        if (src.length > 20000) return "Not run: the code is too long."
        allow(c, "Run Python:\n" + src.take(300))?.let { return it }
        return try { PyRuntime.pyRun(c, src, timeout) } catch (e: Throwable) { "Could not run: " + (e.message ?: e.toString()).take(300) }
    }

    fun pip(c: Context, pkg: String): String {
        val name = pkg.trim()
        if (!Regex("^[A-Za-z0-9._-]{1,60}$").matches(name)) return "Give just the package name, for example: beautifulsoup4"
        allow(c, "Install Python package:\n" + name)?.let { return it }
        return try { val r = PyRuntime.pip(c, name); if (!r.startsWith("Could not") && !r.startsWith("Error")) Toolbox.record(c, "python package", name); r } catch (e: Throwable) { "Could not install: " + (e.message ?: e.toString()).take(300) }
    }

    private fun words(cmd: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var q = ' '
        var any = false
        for (ch in cmd) {
            if (q != ' ') { if (ch == q) q = ' ' else sb.append(ch) }
            else if (ch == '"' || ch == '\'') { q = ch; any = true }
            else if (ch == ' ' || ch == '\t') { if (sb.isNotEmpty() || any) { out.add(sb.toString()); sb.setLength(0); any = false } }
            else sb.append(ch)
        }
        if (sb.isNotEmpty() || any) out.add(sb.toString())
        return out
    }

    /** Only Nana's own commands are handled here (skills, agent-browser, her notes). Everything else goes to Termux. */
    private fun builtin(c: Context, cmd: String): String? {
        val w = words(cmd)
        if (w.isEmpty()) return null
        val rest = w.drop(1)
        return when (w[0]) {
            "skills", "skill", "install-skill" -> when {
                w[0] == "install-skill" -> Skills.installFrom(c, rest.joinToString(" "))
                rest.isEmpty() || rest[0] == "list" || rest[0] == "ls" -> Skills.listText(c)
                rest[0] == "add" || rest[0] == "install" -> Skills.installFrom(c, rest.drop(1).filter { !it.startsWith("-") }.firstOrNull() ?: "")
                else -> "Use: skills list | skills add <link or owner/repo>"
            }
            "agent-browser", "agent_browser" -> AgentCli.run(c, rest.joinToString(" ") { if (it.contains(' ') || it.isEmpty()) "\"" + it.replace("\"", "\\\"") + "\"" else it })
            "toolbox" -> "exit 0\n" + Toolbox.list(c).ifEmpty { "Nothing noted yet." }
            else -> null
        }
    }
}
