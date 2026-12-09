package com.sahil.chibi

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * PenGPT (greydanus/pengpt, Apache-2.0): a 6M handwriting model and a 54M sketch model that draw pen strokes.
 * Same idea as TinyVoca: a hidden page runs the project's own JavaScript (assets/pengpt) and reads the downloaded
 * pengpt.npz from the phone with Range requests, so only the needed part is loaded into memory.
 */
object PenGpt {
    const val URL = "https://github.com/greydanus/pengpt/releases/download/models-2026-11-16/pengpt.npz"
    const val SIZE = 81_528_834L
    private const val HOST = "pengpt.invalid"

    interface Listener {
        /** [json] is a flat list x,y,pen,x,y,pen... Replace = the whole drawing so far, otherwise append. */
        fun onPoints(id: String, json: String, replace: Boolean)
        fun onDone(id: String, ms: Int)
        fun onError(id: String, msg: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    @Volatile private var started = false
    @Volatile private var isReady = false
    @Volatile private var lastErr = ""
    @Volatile private var lastConsole = ""
    private val listeners = ConcurrentHashMap<String, Listener>()
    private val queued = ArrayList<String>()

    fun file(ctx: Context): File = File(File(ctx.filesDir, "pengpt"), "pengpt.npz")
    fun ready(ctx: Context): Boolean = file(ctx).let { it.isFile && it.length() == SIZE }
    fun stateMsg(): String = when {
        lastErr.isNotEmpty() -> "Could not start: " + lastErr.take(160)
        isReady -> "Engine ready."
        started -> "Starting..."
        else -> ""
    }

    fun release() {
        val w = web
        web = null; started = false; isReady = false
        synchronized(queued) { queued.clear() }
        for ((id, l) in listeners) try { l.onError(id, "PenGPT was stopped") } catch (e: Throwable) {}
        listeners.clear()
        if (w != null) main.post { try { w.destroy() } catch (e: Throwable) {} }
    }

    private class Bridge {
        @JavascriptInterface fun progress(name: String, got: Double, total: Double) {}
        @JavascriptInterface fun ready(writers: String) {
            isReady = true
            val q = synchronized(queued) { val c = ArrayList(queued); queued.clear(); c }
            for (js in q) main.post { web?.evaluateJavascript(js, null) }
        }
        @JavascriptInterface fun fail(m: String) {
            lastErr = m + (if (lastConsole.isNotEmpty()) " [" + lastConsole + "]" else "")
            for ((id, l) in listeners) try { l.onError(id, lastErr.take(160)) } catch (e: Throwable) {}
            listeners.clear()
        }
        @JavascriptInterface fun points(id: String, k: Int, json: String, replace: Int) { listeners[id]?.onPoints(id, json, replace != 0) }
        @JavascriptInterface fun done(id: String, ms: Int) { listeners.remove(id)?.onDone(id, ms) }
        @JavascriptInterface fun error(id: String, m: String) { listeners.remove(id)?.onError(id, m.take(160)) }
    }

    private fun mime(path: String) = when {
        path.endsWith(".js") -> "application/javascript"
        path.endsWith(".html") -> "text/html"
        else -> "application/octet-stream"
    }

    private fun hdr(): HashMap<String, String> = hashMapOf("Access-Control-Allow-Origin" to "*", "Cross-Origin-Resource-Policy" to "cross-origin")

    private fun missing() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", HashMap(), ByteArrayInputStream(ByteArray(0)))

    private class Slice(val s: InputStream, var left: Long) : InputStream() {
        override fun read(): Int { if (left <= 0) return -1; val r = s.read(); if (r >= 0) left--; return r }
        override fun read(b: ByteArray, o: Int, n: Int): Int {
            if (left <= 0) return -1
            val r = s.read(b, o, minOf(n.toLong(), left).toInt())
            if (r > 0) left -= r
            return r
        }
        override fun close() { s.close() }
    }

    /** The model file, with HTTP Range support (the page asks for the end of the zip first, then slices). */
    private fun model(app: Context, range: String?): WebResourceResponse {
        val f = file(app)
        if (!f.isFile) return missing()
        val size = f.length()
        val h = hdr()
        h["Accept-Ranges"] = "bytes"
        val m = if (range != null) Regex("bytes=(\\d*)-(\\d*)").find(range) else null
        if (m == null) {
            h["Content-Length"] = size.toString()
            return WebResourceResponse("application/octet-stream", null, 200, "OK", h, FileInputStream(f))
        }
        val a = m.groupValues[1]; val b = m.groupValues[2]
        var start: Long; var end: Long
        if (a.isEmpty()) { val n = (b.toLongOrNull() ?: 0L).coerceAtMost(size); start = size - n; end = size - 1 }
        else { start = a.toLong(); end = if (b.isEmpty()) size - 1 else minOf(b.toLong(), size - 1) }
        if (start < 0 || start >= size || end < start) {
            h["Content-Range"] = "bytes */$size"
            return WebResourceResponse("application/octet-stream", null, 416, "Range Not Satisfiable", h, ByteArrayInputStream(ByteArray(0)))
        }
        val len = end - start + 1
        h["Content-Range"] = "bytes $start-$end/$size"
        h["Content-Length"] = len.toString()
        val fis = FileInputStream(f)
        var skipped = 0L
        while (skipped < start) { val s = fis.skip(start - skipped); if (s <= 0) break; skipped += s }
        return WebResourceResponse("application/octet-stream", null, 206, "Partial Content", h, Slice(fis, len))
    }

    private fun serve(app: Context, r: WebResourceRequest): WebResourceResponse {
        val u: Uri = r.url
        if (u.host != HOST) return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", HashMap(), ByteArrayInputStream(ByteArray(0)))
        val path = u.path ?: "/"
        return try {
            when (path) {
                "/", "/index.html" -> WebResourceResponse("text/html", "utf-8", 200, "OK", hdr(), ByteArrayInputStream(app.assets.open("pengpt/index.html").use { it.readBytes() }))
                "/pen.js" -> WebResourceResponse(mime(path), "utf-8", 200, "OK", hdr(), ByteArrayInputStream(app.assets.open("pengpt/pen.js").use { it.readBytes() }))
                "/pengpt.npz" -> model(app, r.requestHeaders?.entries?.firstOrNull { it.key.equals("range", true) }?.value)
                else -> missing()
            }
        } catch (e: Throwable) { missing() }
    }

    private fun start(app: Context) {
        started = true; isReady = false; lastErr = ""
        main.post {
            try {
                val w = WebView(app)
                w.settings.javaScriptEnabled = true
                w.settings.allowFileAccess = false
                w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                w.addJavascriptInterface(Bridge(), "PGB")
                w.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(m: ConsoleMessage): Boolean { lastConsole = m.message().take(200); return true }
                }
                w.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = serve(app, request)
                    override fun onPageFinished(view: WebView, url: String?) { view.evaluateJavascript("pgStart()", null) }
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        lastErr = "the web view process stopped"
                        web = null; started = false; isReady = false
                        for ((id, l) in listeners) try { l.onError(id, "PenGPT stopped (low memory?)") } catch (e: Throwable) {}
                        listeners.clear()
                        try { view.destroy() } catch (e: Throwable) {}
                        return true
                    }
                }
                web = w
                w.loadUrl("https://$HOST/index.html")
            } catch (e: Throwable) {
                lastErr = e.message ?: e.toString()
                started = false
            }
        }
    }

    private fun run(ctx: Context, id: String, l: Listener, m: JSONObject) {
        val app = ctx.applicationContext
        if (!ready(app)) { l.onError(id, "PenGPT is not downloaded (Settings > Voice)"); return }
        listeners[id] = l
        m.put("id", id)
        val js = "pgRun(" + JSONObject.quote(m.toString()) + ")"
        if (!started) start(app)
        if (isReady) main.post { web?.evaluateJavascript(js, null) }
        else synchronized(queued) { queued.add(js) }
    }

    /** Handwriting of [text]: points arrive word by word (append). */
    fun write(ctx: Context, id: String, text: String, l: Listener) {
        run(ctx, id, l, JSONObject().put("model", "hand").put("text", text).put("writer", "sam").put("temperature", 0).put("seed", 0))
    }

    /** A sketch of [text]: every few tokens the whole drawing so far arrives (replace). */
    fun draw(ctx: Context, id: String, text: String, seed: Int, l: Listener) {
        run(ctx, id, l, JSONObject().put("model", "sketch").put("words", "words").put("text", text).put("draw", 1)
            .put("source", "").put("temperature", 0.6).put("seed", seed)
            .put("tune", JSONObject().put("guidance", 2).put("ink", JSONObject.NULL)))
    }

    /** Stops what is running (a new job id also stops the old one inside the page). */
    fun cancel() {
        listeners.clear()
        synchronized(queued) { queued.clear() }
        main.post { web?.evaluateJavascript("pgCancel()", null) }
    }

    fun pause(on: Boolean) { main.post { web?.evaluateJavascript("pgPause($on)", null) } }
}
