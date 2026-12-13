package com.sahil.chibi

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject

/**
 * Explainer: a step-by-step animated explanation (packets moving between nodes, or an array being sorted) on a full-screen overlay.
 * The model sends plain JSON (nodes, edges, steps); assets/explain/index.html draws it, so a bad spec can never run code.
 * Nana speaks each step and the screen follows her voice. The user can also step with the buttons or by swiping.
 * Idea from the Visualize skill (step-through, narrated explainers), rebuilt for a phone.
 */
object Explain {
    @Volatile private var cur: ExplainOverlay? = null

    fun show(c: Context, a: JSONObject): String {
        val app = c.applicationContext
        if (!Settings.canDrawOverlays(app)) return "Error: the 'display over other apps' permission is off. Ask the user to turn it on for Nana in Settings, then try again."
        val steps = a.optJSONArray("steps")
        if (steps == null || steps.length() == 0) return "Error: give steps, like [{\"title\":\"...\",\"say\":\"one short sentence\",\"hi\":[\"id\"],\"send\":[{\"from\":\"a\",\"to\":\"b\",\"label\":\"x\"}]}]."
        val hasNodes = (a.optJSONArray("nodes")?.length() ?: 0) > 0
        val hasArray = a.opt("array") != null && a.opt("array") != JSONObject.NULL
        if (!hasNodes && !hasArray) return "Error: give nodes (and edges) for a process, or array {values:[...]} for an algorithm."
        val spec = JSONObject(a.toString())
        val texts = ArrayList<String>()
        for (i in 0 until steps.length()) {
            val s = steps.opt(i)
            texts.add(if (s is JSONObject) s.optString("say").ifBlank { s.optString("title") } else s?.toString() ?: "")
        }
        Handler(Looper.getMainLooper()).post {
            try {
                Visual.close()
                cur?.close()
                val o = ExplainOverlay(app, spec, texts) { if (cur != null) cur = null }
                cur = o
                o.open()
            } catch (e: Throwable) { cur = null }
        }
        return "Explaining it on screen now (" + steps.length() + " steps), and speaking each step. The user can step back and forward, pause and replay. Do not repeat the explanation in text; answer with one short line."
    }

    fun close() { Handler(Looper.getMainLooper()).post { cur?.close() } }
}

class ExplainOverlay(private val ctx: Context, private val spec: JSONObject, private val texts: List<String>, private val onClosed: () -> Unit) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private var root: FrameLayout? = null
    private var web: WebView? = null
    private var closed = false
    private var playing = true
    private var spoke = false

    inner class Bridge {
        @JavascriptInterface fun spec(): String = this@ExplainOverlay.spec.toString()
        @JavascriptInterface fun ready(json: String) { main.post { if (!closed) speakFrom(0) } }
        @JavascriptInterface fun err(m: String?) { main.post { close() } }
        @JavascriptInterface fun jump(i: Int) { main.post { if (!closed) { if (playing) speakFrom(i) else stopVoice() } } }
        @JavascriptInterface fun pause() { main.post { playing = false; if (spoke) try { Voice.pause() } catch (e: Throwable) {} } }
        @JavascriptInterface fun resume() { main.post { playing = true; if (spoke) try { Voice.resume() } catch (e: Throwable) {} } }
        @JavascriptInterface fun replay() { main.post { playing = true; speakFrom(0) } }
        @JavascriptInterface fun close() { main.post { this@ExplainOverlay.close() } }
    }

    private fun stopVoice() { if (spoke) try { Voice.stop() } catch (e: Throwable) {} }

    /** Speaks step i, i+1, ... and moves the screen to each step just before its voice starts. */
    private fun speakFrom(i: Int) {
        if (closed || i >= texts.size) return
        stopVoice()
        spoke = true
        val from = i
        try {
            Voice.speakSegments(ctx, texts.subList(from, texts.size), { k ->
                if (!closed) web?.evaluateJavascript("E.go(" + (from + k) + ")", null)
            }, {})
        } catch (e: Throwable) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun open() {
        val d = ctx.resources.displayMetrics.density
        val r = FrameLayout(ctx)
        r.setBackgroundColor(0xFF0B0B0F.toInt())
        val w = WebView(ctx)
        w.setBackgroundColor(0xFF0B0B0F.toInt())
        w.settings.javaScriptEnabled = true
        w.settings.allowFileAccess = true
        w.settings.allowContentAccess = false
        w.addJavascriptInterface(Bridge(), "NanaExp")
        val sbId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        val sb = if (sbId > 0) ctx.resources.getDimensionPixelSize(sbId) / d else 28f
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView?, url: String?) {
                v?.evaluateJavascript("setInsets(" + sb.toInt() + ",20)", null)
            }
        }
        r.addView(w, FrameLayout.LayoutParams(-1, -1))
        web = w
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE
        )
        lp.gravity = Gravity.TOP or Gravity.START
        r.alpha = 0f
        wm.addView(r, lp)
        root = r
        w.loadUrl("file:///android_asset/explain/index.html")
        r.animate().alpha(1f).setDuration(220).start()
    }

    fun close() {
        if (closed) return
        closed = true
        stopVoice()
        val r = root
        root = null
        val w = web
        web = null
        onClosed()
        if (r == null) return
        r.animate().alpha(0f).setDuration(180).withEndAction {
            try { wm.removeView(r) } catch (e: Exception) {}
            try { w?.destroy() } catch (e: Exception) {}
        }.start()
    }
}
