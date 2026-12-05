package com.sahil.chibi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Does this message need the browser and tools, or is it just chat? Decided by a SetFit model: a sentence encoder
 * fine-tuned with SetFit (trained in CI, see train/ and .github/workflows/setfit.yml, run on the phone by llama.cpp)
 * and a logistic-regression head. Every correction the user makes ("no need to use the browser") is kept in
 * Nana_training.json and the head is refitted from them on the phone at once.
 * Without the model file in the build the router says "not sure" and the old action-word check in Agent decides.
 */
object IntentRouter {
    private const val CUT = 0.5f

    private fun file(c: Context): File = File(NanaFiles.root(c), "Nana_training.json")

    private fun read(c: Context): JSONArray = try { JSONArray(file(c).readText()) } catch (e: Exception) { JSONArray() }

    private fun write(c: Context, a: JSONArray) {
        try {
            val keep = JSONArray()
            val from = if (a.length() > 600) a.length() - 600 else 0
            for (i in from until a.length()) keep.put(a.get(i))
            file(c).writeText(keep.toString())
        } catch (e: Exception) {}
    }

    /** Refits the head with the user's corrections. Returns a short report. */
    fun retrain(c: Context): String {
        val t0 = System.currentTimeMillis()
        val err = SetFit.ensure(c)
        if (err.isNotEmpty()) return err
        val a = read(c)
        val extra = ArrayList<Pair<FloatArray, Int>>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (!o.optBoolean("corrected", false)) continue
            val lab = o.optString("label", "")
            if (lab != "browser" && lab != "chat") continue
            val v = SetFit.embed(c, o.optString("text")) ?: continue
            extra.add(v to (if (lab == "browser") 1 else 0))
        }
        val used = SetFit.refit(c, extra)
        return "SetFit router ready: " + SetFit.baked + " trained examples + " + used + " of your corrections, " + (System.currentTimeMillis() - t0) + " ms. " + SetFit.status(c)
    }

    @Volatile private var applied = false

    /** Chance (0..1) that the message needs the browser or tools, -1 when the model is not available. */
    fun probBrowser(c: Context, text: String): Float {
        if (!applied && SetFit.ensure(c).isEmpty()) { applied = true; try { retrain(c) } catch (e: Throwable) {} }
        return SetFit.prob(c, text)
    }

    /** True only when the model is available and says the message needs tools. */
    fun wantsTools(c: Context, text: String): Boolean {
        if (text.trim().split(Regex("\\s+")).size < 2) return false
        return probBrowser(c, text) >= CUT
    }

    /** True when the SetFit model is loaded and can decide. */
    fun available(c: Context): Boolean = SetFit.ensure(c).isEmpty()

    private val TO_CHAT = Regex("(no need to (use|open)|don'?t (use|open) (the )?browser|why did you (open|browse|search)|i (just )?(wanted|asked) (you )?to (talk|chat)|just (chat|answer|talk)|this is not a browser|not a browser (task|job)|browser mat|browser nahi|bas baat)", RegexOption.IGNORE_CASE)
    private val TO_BROWSER = Regex("(use (the )?browser|open (it|that) in (the )?browser|check (it )?online|you should have (searched|browsed|opened)|browser (se|mein|me) (karo|dekho)|search it|go and (check|look))", RegexOption.IGNORE_CASE)

    /**
     * Called for every message. If it is a correction of the previous one ("no need to use the browser") the previous
     * message is relabelled and the head is refitted at once; otherwise the message is saved with what the router guessed.
     * Returns true when the message was a correction.
     */
    fun observe(c: Context, text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val words = t.split(Regex("\\s+")).size
        val a = read(c)
        if (words <= 16 && a.length() > 0) {
            val lab = when {
                TO_CHAT.containsMatchIn(t) -> "chat"
                TO_BROWSER.containsMatchIn(t) && !t.contains("http") && words <= 9 -> "browser"
                else -> ""
            }
            if (lab.isNotEmpty()) {
                val last = a.getJSONObject(a.length() - 1)
                if (last.optString("pred") != lab || last.optString("label").isNotEmpty()) {
                    last.put("label", lab).put("corrected", true)
                    write(c, a)
                    retrain(c)
                    return true
                }
            }
        }
        val p = probBrowser(c, t)
        a.put(JSONObject().put("t", System.currentTimeMillis()).put("text", t.take(300)).put("pred", if (p >= CUT) "browser" else "chat").put("p", Math.round(p * 100) / 100.0))
        write(c, a)
        return false
    }

    /** Tool and manual path: the user's last message was really `label`. */
    fun correct(c: Context, label: String): String {
        val l = label.trim().lowercase()
        if (l != "browser" && l != "chat") return "Label must be browser or chat."
        val a = read(c)
        if (a.length() == 0) return "No earlier message saved yet."
        val last = a.getJSONObject(a.length() - 1)
        last.put("label", l).put("corrected", true)
        write(c, a)
        return "Learned: \"" + last.optString("text").take(60) + "\" is " + l + ". " + retrain(c)
    }

    /** For Settings: how many messages and corrections, and what the model is. */
    fun stats(c: Context): String {
        val a = read(c)
        var fixes = 0
        for (i in 0 until a.length()) if (a.getJSONObject(i).optBoolean("corrected", false)) fixes++
        return JSONObject().put("saved", a.length()).put("corrections", fixes).put("file", file(c).absolutePath).put("model", SetFit.status(c)).toString()
    }
}
