package com.sahil.chibi

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * A tiny learning router: does this message need the browser and tools, or is it just chat?
 * It is not keyword matching. It learns weights for word, word-pair and letter patterns from examples (a built-in starter set
 * plus every message you send and every correction you make) and gives a probability. Everything is saved in
 * Nana_training.json (in Nana's files), and retrain() relearns from that file in a few milliseconds, so it picks up
 * how YOU talk. It is a small on-phone model, not a SetFit sentence-transformer (that needs PyTorch and ~90 MB, which an app cannot carry).
 */
object IntentRouter {
    private const val DIM = 1 shl 14
    private val lock = Any()
    @Volatile private var w = FloatArray(DIM)
    @Volatile private var bias = 0f
    @Volatile private var ready = false
    @Volatile private var trained = 0

    private val BROWSER = listOf(
        "open youtube and search lofi", "go to amazon and find the cheapest phone", "check the price of iphone on flipkart",
        "log in to the site and fill the form", "scrape the titles from this page", "search the web for the latest news",
        "open this link and read it", "visit github.com and star the repo", "sign up on this website", "download the pdf from this page",
        "click the second result", "scroll down and read the reviews", "youtube kholo aur lofi search karo", "flipkart pe iphone ka price dekho",
        "is link ko khol ke padho", "website pe login karo", "google pe search karo mausam", "open instagram and check my messages",
        "find the cheapest book on this site", "go to the login page and type the username", "add this to cart on the site",
        "open the browser and look up the score", "tap the button on screen", "install agent browser and open a page",
        "use the browser to check the weather in delhi", "go to this url and tell me the title", "fill the form on that page",
        "browse to the site and get the prices", "open settings and turn on wifi", "search for pizza near me online"
    )
    private val CHAT = listOf(
        "hey how are you", "tell me a joke", "what do you think about this idea", "explain photosynthesis in simple words", "kaisi ho",
        "good night", "i am bored talk to me", "what is the capital of france", "no need to use the browser anymore", "stop browsing",
        "just answer from your own knowledge", "i wanted to ask something related to our earlier work", "thanks that was helpful",
        "do you remember my name", "mujhe motivation chahiye", "physics ka formula samjhao", "write a short poem about rain", "kya haal hai",
        "what should i eat today", "summarize what we talked about", "i feel sad today", "bye nana", "add a feature to the app",
        "write a python function that sorts a list", "explain how this code works", "why did that fail", "kya tum meri baat samajh rahi ho",
        "i am tired today", "give me a study plan for tomorrow", "what does this error mean", "mera din accha tha"
    )

    private fun file(c: Context): File = File(NanaFiles.root(c), "Nana_training.json")

    private fun read(c: Context): JSONArray = try { JSONArray(file(c).readText()) } catch (e: Exception) { JSONArray() }

    private fun write(c: Context, a: JSONArray) {
        try {
            val keep = JSONArray()
            val from = if (a.length() > 800) a.length() - 800 else 0
            for (i in from until a.length()) keep.put(a.get(i))
            file(c).writeText(keep.toString())
        } catch (e: Exception) {}
    }

    private fun feats(text: String): IntArray {
        val toks = Regex("[a-z0-9\\u0900-\\u097f]+").findAll(text.lowercase()).map { it.value }.toList()
        val out = ArrayList<Int>()
        fun h(s: String) = (s.hashCode() and 0x7fffffff) % DIM
        for ((i, t) in toks.withIndex()) {
            out.add(h("w:$t"))
            if (i + 1 < toks.size) out.add(h("b:" + t + "_" + toks[i + 1]))
            val p = "^$t$"
            if (p.length >= 3) for (k in 0..p.length - 3) out.add(h("c:" + p.substring(k, k + 3)))
        }
        return out.toIntArray()
    }

    private fun score(f: IntArray): Float {
        if (f.isEmpty()) return 0f
        val n = 1f / sqrt(f.size.toFloat())
        var z = bias
        for (i in f) z += w[i] * n
        return z
    }

    private fun sig(z: Float): Float = (1.0 / (1.0 + exp(-z.toDouble().coerceIn(-30.0, 30.0)))).toFloat()

    private fun fit(samples: List<Triple<IntArray, Int, Int>>): Int {
        val nw = FloatArray(DIM)
        var nb = 0f
        val order = samples.indices.toMutableList()
        val rnd = java.util.Random(7)
        for (ep in 0 until 40) {
            val lr = 0.9f / (1f + ep * 0.15f)
            order.shuffle(rnd)
            for (idx in order) {
                val (f, y, wt) = samples[idx]
                if (f.isEmpty()) continue
                val n = 1f / sqrt(f.size.toFloat())
                var z = nb
                for (i in f) z += nw[i] * n
                val g = (y - sig(z)) * lr * wt
                for (i in f) nw[i] += g * n
                nb += g * 0.3f
            }
            // light weight decay keeps single odd words from dominating
            if (ep % 8 == 7) for (i in nw.indices) if (nw[i] != 0f) nw[i] *= 0.97f
        }
        synchronized(lock) { w = nw; bias = nb; ready = true }
        return samples.size
    }

    /** Relearns from the starter examples plus Nana_training.json. Returns a short report. */
    fun retrain(c: Context): String {
        val t0 = System.currentTimeMillis()
        val samples = ArrayList<Triple<IntArray, Int, Int>>()
        for (s in BROWSER) samples.add(Triple(feats(s), 1, 1))
        for (s in CHAT) samples.add(Triple(feats(s), 0, 1))
        val a = read(c)
        var mine = 0
        var fixes = 0
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val lab = o.optString("label", "")
            val use = if (lab.isNotEmpty()) lab else o.optString("pred", "")
            if (use != "browser" && use != "chat") continue
            val corrected = lab.isNotEmpty() && o.optBoolean("corrected", false)
            samples.add(Triple(feats(o.optString("text")), if (use == "browser") 1 else 0, if (corrected) 4 else 2))
            mine++
            if (corrected) fixes++
        }
        trained = samples.size
        fit(samples)
        var right = 0
        for (s in samples) if ((sig(score(s.first)) >= 0.5f) == (s.second == 1)) right++
        return "Router retrained on " + samples.size + " examples (" + mine + " yours, " + fixes + " corrections) in " + (System.currentTimeMillis() - t0) + " ms. It gets " + (right * 100 / samples.size.coerceAtLeast(1)) + "% of them right."
    }

    private fun ensure(c: Context) {
        if (!ready) synchronized(lock) { if (!ready) retrain(c) }
    }

    /** Chance (0..1) that the message needs the browser or tools. */
    fun probBrowser(c: Context, text: String): Float {
        ensure(c)
        return sig(score(feats(text)))
    }

    fun wantsTools(c: Context, text: String): Boolean {
        if (text.trim().split(Regex("\\s+")).size < 2) return false
        return probBrowser(c, text) >= 0.62f
    }

    private val TO_CHAT = Regex("(no need to (use|open)|don'?t (use|open) (the )?browser|why did you (open|browse|search)|i (just )?(wanted|asked) (you )?to (talk|chat)|just (chat|answer|talk)|this is not a browser|not a browser (task|job)|browser mat|browser nahi|bas baat)", RegexOption.IGNORE_CASE)
    private val TO_BROWSER = Regex("(use (the )?browser|open (it|that) in (the )?browser|check (it )?online|you should have (searched|browsed|opened)|browser (se|mein|me) (karo|dekho)|search it|go and (check|look))", RegexOption.IGNORE_CASE)

    /**
     * Called for every message. If it is a correction of the previous one ("no need to use the browser") the previous
     * message is relabelled and the router retrains at once; otherwise the message is saved with what the router guessed.
     * Returns true when the message was a correction.
     */
    fun observe(c: Context, text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        ensure(c)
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
        a.put(JSONObject().put("t", System.currentTimeMillis()).put("text", t.take(300)).put("pred", if (p >= 0.62f) "browser" else "chat").put("p", Math.round(p * 100) / 100.0))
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

    /** For Settings: how many examples and corrections. */
    fun stats(c: Context): String {
        val a = read(c)
        var fixes = 0
        for (i in 0 until a.length()) if (a.getJSONObject(i).optBoolean("corrected", false)) fixes++
        return JSONObject().put("saved", a.length()).put("corrections", fixes).put("file", file(c).absolutePath).toString()
    }
}
