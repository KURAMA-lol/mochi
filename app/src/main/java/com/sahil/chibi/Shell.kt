package com.sahil.chibi

import android.content.Context
import java.io.File

/** Nana's terminal. Shell commands run in her scratch folder; they need no card when the user's message told her to run something. Python and pip always show an Allow card. */
object Shell {
    private val BLOCK = Regex("shared_prefs|databases|/data/data|/data/user|\\.\\.|/proc/self|agent_cfg|nana_mail|bloub|dirname|realpath|readlink", RegexOption.IGNORE_CASE)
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

    fun run(c: Context, command: String, timeout: Int): String {
        val cmd = command.trim()
        if (cmd.isEmpty()) return "No command given. Example: ls -la"
        if (cmd.length > 2000) return "Not run: the command is too long."
        if (BLOCK.containsMatchIn(cmd)) return "Blocked: that command reaches the app's private data or leaves the scratch folder."
        if (RUN_REQ.containsMatchIn(Agent.requestText())) AuditLog.add(c, "RUN: terminal " + cmd.take(120))
        else allow(c, "Run in terminal:\n" + cmd.take(300))?.let { return it }
        val dir = home(c)
        builtin(c, cmd)?.let { return it }
        val bin = File(dir, "bin").apply { mkdirs() }
        // scripts saved in ~/bin run by name (the phone does not let apps run files directly, so they go through sh)
        var cmd2 = cmd
        val first = cmd.substringBefore(' ')
        if (!first.contains('/') && File(bin, first).isFile) cmd2 = "/system/bin/sh " + File(bin, first).absolutePath + cmd.removePrefix(first)
        return try {
            val pb = ProcessBuilder("/system/bin/sh", "-c", cmd2).directory(dir).redirectErrorStream(true)
            pb.environment().apply {
                put("HOME", dir.absolutePath); put("TMPDIR", dir.absolutePath); put("PATH", bin.absolutePath + ":/system/bin:/system/xbin")
            }
            val p = pb.start()
            try { p.outputStream.close() } catch (e: Exception) {}
            val sb = StringBuffer()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(2048)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            if (sb.length < 8000) sb.append(buf, 0, n)
                        }
                    }
                } catch (e: Exception) {}
            }
            reader.start()
            val ms = timeout.coerceIn(1, 60) * 1000L
            val end = System.currentTimeMillis() + ms
            var code: Int? = null
            while (System.currentTimeMillis() < end) {
                try { code = p.exitValue(); break } catch (e: IllegalThreadStateException) { Thread.sleep(100) }
            }
            if (code == null) {
                p.destroy()
                reader.join(500)
                return "Stopped after " + (ms / 1000) + " s. Output so far:\n" + sb.toString().take(4000)
            }
            reader.join(1000)
            "exit " + code + "\n" + sb.toString().take(6000).ifBlank { "(no output)" }
        } catch (e: Throwable) { "Could not run: " + (e.message ?: e.toString()) }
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

    private fun publicHost(h: String): Boolean {
        val x = h.lowercase()
        if (x.isEmpty() || x == "localhost" || x.endsWith(".local") || x.endsWith(".internal")) return false
        if (Regex("^(127\\.|10\\.|192\\.168\\.|169\\.254\\.|172\\.(1[6-9]|2\\d|3[01])\\.|0\\.|\\[?::1)").containsMatchIn(x)) return false
        return true
    }

    /** curl / wget for public links: prints text, or saves with -o / -O into her folder. */
    private fun fetch(c: Context, w: List<String>): String {
        var url = ""; var out = ""; var save = false
        var i = 1
        while (i < w.size) {
            val a = w[i]
            if (w[0] == "curl" && (a == "-o" || a == "--output") && i + 1 < w.size) { out = w[i + 1]; save = true; i += 2; continue }
            if (w[0] == "wget" && a == "-O" && i + 1 < w.size) { out = w[i + 1]; save = true; i += 2; continue }
            if (w[0] == "curl" && a == "-O") { save = true; i++; continue }
            if (a.startsWith("http://") || a.startsWith("https://")) url = a
            i++
        }
        if (url.isEmpty()) return "Give a link, for example: curl https://example.com/file.txt -o file.txt"
        val host = try { java.net.URI(url).host ?: "" } catch (e: Exception) { "" }
        if (!publicHost(host)) return "Blocked: only public internet links."
        if (w[0] == "wget" && out.isEmpty()) save = true
        if (save && out.isEmpty()) out = url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifEmpty { "download.bin" }
        return try {
            val cn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            cn.connectTimeout = 15000; cn.readTimeout = 30000; cn.instanceFollowRedirects = true
            cn.setRequestProperty("User-Agent", "Nana/1.0")
            if (cn.responseCode >= 400) return "HTTP " + cn.responseCode + " from " + host
            if (!save) return "exit 0\n" + cn.inputStream.bufferedReader().use { it.readText().take(6000) }
            val dest = File(home(c), out.replace("..", "").trimStart('/'))
            dest.parentFile?.mkdirs()
            var n = 0L
            cn.inputStream.use { ins -> dest.outputStream().use { os ->
                val buf = ByteArray(16384)
                while (true) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    n += r
                    if (n > 20_000_000L) { dest.delete(); return "Stopped: the file is over 20 MB." }
                    os.write(buf, 0, r)
                }
            } }
            Toolbox.record(c, "file", dest.name, (n / 1024).toString() + " KB from " + host)
            "exit 0\nSaved " + dest.name + " (" + (n / 1024) + " KB) in Nana's folder."
        } catch (e: Throwable) { "Could not fetch: " + (e.message ?: e.toString()).take(150) }
    }

    /** Commands that Nana's terminal understands itself. Null means: run it as a normal shell command. */
    private fun builtin(c: Context, cmd: String): String? {
        var w = words(cmd)
        if (w.isEmpty()) return null
        if (w[0] == "sudo" || w[0] == "npx") w = w.drop(1)
        if (w.isEmpty()) return null
        val head = w[0]
        val rest = w.drop(1)
        return when (head) {
            "skills", "skill", "install-skill" -> when {
                head == "install-skill" -> Skills.installFrom(c, rest.joinToString(" "))
                rest.isEmpty() || rest[0] == "list" || rest[0] == "ls" -> Skills.listText(c)
                rest[0] == "add" || rest[0] == "install" -> Skills.installFrom(c, rest.drop(1).filter { !it.startsWith("-") }.firstOrNull() ?: "")
                else -> "Use: skills list | skills add <link or owner/repo>"
            }
            "agent-browser", "agent_browser" -> AgentCli.run(c, rest.joinToString(" ") { if (it.contains(' ') || it.isEmpty()) "\"" + it.replace("\"", "\\\"") + "\"" else it })
            "pip", "pip3" -> if (rest.isNotEmpty() && rest[0] == "install") {
                val pk = rest.drop(1).filter { !it.startsWith("-") }
                if (pk.isEmpty()) "Give a package name." else { val sb = StringBuilder(); for (p in pk) sb.append(p).append(": ").append(pipNoCard(c, p)).append('\n'); sb.toString().trim() }
            } else if (rest.isNotEmpty() && rest[0] == "list") PyRuntime.pyRun(c, "import pkgutil\nprint(', '.join(sorted(m.name for m in pkgutil.iter_modules())))", 20) else "Use: pip install <package>"
            "python", "python3" -> {
                val ci = rest.indexOf("-c")
                if (ci >= 0 && ci + 1 < rest.size) PyRuntime.pyRun(c, rest[ci + 1], 30)
                else if (rest.isNotEmpty() && File(home(c), rest[0]).isFile) PyRuntime.pyRun(c, File(home(c), rest[0]).readText().take(20000), 30)
                else "Use: python -c \"print(1)\" or python script.py (a file in Nana's folder)."
            }
            "curl", "wget" -> fetch(c, w)
            "toolbox" -> "exit 0\n" + Toolbox.list(c).ifEmpty { "Nothing installed yet." }
            "which", "command" -> {
                val n = rest.lastOrNull() ?: ""
                when {
                    n in setOf("skills", "agent-browser", "pip", "python", "curl", "wget", "toolbox") -> n + ": built in to Nana's terminal"
                    n.isNotEmpty() && File(File(home(c), "bin"), n).isFile -> File(File(home(c), "bin"), n).absolutePath
                    n in setOf("npm", "npx", "node", "yarn", "pnpm", "bun", "apt", "apt-get", "brew", "cargo", "go", "gcc", "git") -> n + ": not available on this phone"
                    else -> null
                }
            }
            "npm", "node", "yarn", "pnpm", "bun", "apt", "apt-get", "brew", "cargo", "go", "gcc", "git", "docker" ->
                "exit 127\n" + head + " does not exist on this phone (Android apps cannot run Node, apt or native installers). Options: the agent_browser tool for browser work, pip install for pure Python packages, skills add <link>, curl/wget for files, or a shell script saved in ~/bin."
            else -> null
        }
    }

    /** pip for the terminal path: the Allow card was already handled by shell_run itself. */
    private fun pipNoCard(c: Context, pkg: String): String {
        if (!Regex("^[A-Za-z0-9._-]{1,60}$").matches(pkg)) return "Give just the package name."
        return try {
            val r = PyRuntime.pip(c, pkg)
            if (!r.startsWith("Could not") && !r.startsWith("Error")) Toolbox.record(c, "python package", pkg)
            r
        } catch (e: Throwable) { "Could not install: " + (e.message ?: e.toString()).take(200) }
    }
}
