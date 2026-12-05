package com.sahil.chibi

import android.content.Context
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * The SetFit router's brain on the phone. The sentence encoder was fine-tuned with SetFit in CI (see train/ and
 * .github/workflows/setfit.yml) and is run here by llama.cpp from a GGUF file. The head is a logistic regression on the
 * encoder's vectors; the phone can refit it in milliseconds with the user's own corrections.
 */
object SetFit {
    private external fun nativeLoad(path: String, threads: Int): ByteArray
    private external fun nativeEmbed(text: String): FloatArray?

    private val lock = Any()
    @Volatile private var loaded = false
    @Volatile private var libOk = false
    @Volatile var err = ""; private set
    @Volatile var built = ""; private set
    @Volatile var heldout = -1.0; private set
    @Volatile var parity = -1.0; private set
    @Volatile var baked = 0; private set

    private var dim = 384
    private var w0 = FloatArray(0)
    private var b0 = 0f
    private var xs: Array<FloatArray> = emptyArray()
    private var ys = IntArray(0)

    @Volatile private var w = FloatArray(0)
    @Volatile private var b = 0f
    @Volatile var fitted = 0; private set

    private val cache = object : LinkedHashMap<String, Float>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Float>?): Boolean = size > 64
    }

    fun hasAssets(c: Context): Boolean = try { c.assets.open("setfit/head.json").close(); c.assets.open("setfit/model.gguf").close(); true } catch (e: Exception) { false }

    fun ready(): Boolean = loaded && err.isEmpty()

    /** Loads the model and the baked head once. Returns "" when ready, else the reason. */
    fun ensure(c: Context): String {
        if (loaded) return err
        synchronized(lock) {
            if (loaded) return err
            try {
                if (!hasAssets(c)) { err = "No SetFit model in this build yet. Run the Train SetFit workflow on GitHub."; return err }
                val headTxt = c.assets.open("setfit/head.json").bufferedReader().use { it.readText() }
                val j = JSONObject(headTxt)
                built = j.optString("built")
                heldout = j.optDouble("heldout", -1.0)
                dim = j.getInt("dim")
                val wa = j.getJSONArray("w"); w0 = FloatArray(wa.length()) { wa.getDouble(it).toFloat() }
                b0 = j.getDouble("b").toFloat()
                val ya = j.getJSONArray("y"); ys = IntArray(ya.length()) { ya.getInt(it) }
                val ea = j.getJSONArray("emb")
                xs = Array(ea.length()) { i -> val r = ea.getJSONArray(i); FloatArray(r.length()) { k -> r.getDouble(k).toFloat() } }
                baked = xs.size
                val dir = File(c.filesDir, "setfit").apply { mkdirs() }
                val f = File(dir, "model.gguf")
                val stamp = File(dir, "stamp.txt")
                if (!f.exists() || !stamp.exists() || stamp.readText() != built) {
                    c.assets.open("setfit/model.gguf").use { i -> f.outputStream().use { o -> i.copyTo(o, 65536) } }
                    stamp.writeText(built)
                }
                if (!libOk) { System.loadLibrary("nana_llm"); libOk = true }
                val r = String(nativeLoad(f.absolutePath, 2), Charsets.UTF_8)
                if (r.startsWith("ERR:")) { err = r.removePrefix("ERR:"); return err }
                w = w0.copyOf(); b = b0
                loaded = true
                err = ""
                // does the phone's encoder agree with the one that trained the head?
                val pj = j.optJSONObject("parity")
                if (pj != null) {
                    val pt = pj.getJSONArray("texts"); val pe = pj.getJSONArray("emb")
                    var worst = 1.0
                    for (i in 0 until pt.length()) {
                        val v = embedRaw(pt.getString(i)) ?: continue
                        val r2 = pe.getJSONArray(i)
                        var dot = 0.0
                        for (k in 0 until minOf(dim, v.size)) dot += v[k] * r2.getDouble(k)
                        if (dot < worst) worst = dot
                    }
                    parity = worst
                }
            } catch (t: Throwable) {
                err = (t.message ?: t.toString()).take(160)
                loaded = false
            }
            return err
        }
    }

    private fun embedRaw(text: String): FloatArray? {
        val v = try { nativeEmbed(text.take(600)) } catch (t: Throwable) { null } ?: return null
        var n = 0.0
        for (x in v) n += x * x
        val s = sqrt(n).toFloat()
        if (s > 1e-9f) for (i in v.indices) v[i] = v[i] / s
        return v
    }

    fun embed(c: Context, text: String): FloatArray? {
        if (ensure(c).isNotEmpty()) return null
        return embedRaw(text)
    }

    private fun sig(z: Double): Float = (1.0 / (1.0 + exp(-z.coerceIn(-30.0, 30.0)))).toFloat()

    private fun dot(a: FloatArray, v: FloatArray): Float {
        var s = 0f
        val n = minOf(a.size, v.size)
        for (i in 0 until n) s += a[i] * v[i]
        return s
    }

    /** Chance (0..1) that the message needs tools. -1 when the model is not available. */
    fun prob(c: Context, text: String): Float {
        val t = text.trim()
        if (t.isEmpty()) return 0f
        synchronized(cache) { cache[t]?.let { return it } }
        val v = embed(c, t) ?: return -1f
        val p = sig((dot(w, v) + b).toDouble())
        synchronized(cache) { cache[t] = p }
        return p
    }

    /** Refits the head on the baked examples plus the user's corrections (text to label). Returns the number of corrections used. */
    fun refit(c: Context, extra: List<Pair<FloatArray, Int>>): Int {
        if (ensure(c).isNotEmpty()) return 0
        synchronized(cache) { cache.clear() }
        if (extra.isEmpty()) { w = w0.copyOf(); b = b0; fitted = 0; return 0 }
        val n = xs.size + extra.size
        val ww = FloatArray(dim) { if (it < w0.size) w0[it] else 0f }
        var bb = b0
        val wt = FloatArray(n) { if (it < xs.size) 1f else 6f }
        val sumW = wt.sum()
        val gw = FloatArray(dim)
        for (it in 0 until 250) {
            java.util.Arrays.fill(gw, 0f)
            var gb = 0f
            for (i in 0 until n) {
                val x = if (i < xs.size) xs[i] else extra[i - xs.size].first
                val y = if (i < xs.size) ys[i] else extra[i - xs.size].second
                val g = (sig((dot(ww, x) + bb).toDouble()) - y) * wt[i]
                for (k in 0 until minOf(dim, x.size)) gw[k] += g * x[k]
                gb += g
            }
            val lr = 3.0f
            for (k in 0 until dim) ww[k] -= lr * (gw[k] / sumW + 0.0008f * ww[k])
            bb -= lr * gb / sumW
        }
        w = ww; b = bb; fitted = extra.size
        return extra.size
    }

    fun status(c: Context): String {
        val e = ensure(c)
        if (e.isNotEmpty()) return e
        return "SetFit ready: trained " + built + ", " + baked + " examples" + (if (heldout >= 0) ", held-out accuracy " + Math.round(heldout * 100) + "%" else "") +
            (if (parity >= 0) ", encoder match " + Math.round(parity * 100) + "%" else "")
    }
}
