package com.sahil.chibi

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Visual Mode: Nana draws a diagram or a chart on a full-screen overlay above every other app, animated step by step while she
 * explains it aloud. It is separate from the chat. The user can pinch to zoom, drag the canvas or a node, tap a node to ask about it,
 * and save the picture. Uses the same "display over other apps" permission as the floating Nana.
 */
object Visual {
    @Volatile private var cur: VisualOverlay? = null

    /** Called by the visual_show tool (agent thread). Returns a short text for the model. */
    fun show(c: Context, a: JSONObject): String {
        val app = c.applicationContext
        if (!Settings.canDrawOverlays(app)) return "Error: the 'display over other apps' permission is off. Ask the user to turn it on for Nana in Settings, then try again."
        val spec = try { VisualSpec.parse(a) } catch (e: Exception) { return "Error: bad drawing spec (" + (e.message ?: "") + ")." }
        if (spec.kind == "diagram" && spec.nodes.isEmpty()) return "Error: give nodes (and edges), or flow like \"A -> B -> C\"."
        if (spec.kind != "diagram" && spec.data.isEmpty()) return "Error: a chart needs data like [{\"label\":\"A\",\"value\":3}]."
        Handler(Looper.getMainLooper()).post {
            try {
                cur?.close()
                val o = VisualOverlay(app, spec) { if (cur != null) cur = null }
                cur = o
                o.open()
            } catch (e: Throwable) { cur = null }
        }
        val what = if (spec.kind == "diagram") spec.nodes.size.toString() + " nodes, " + spec.edges.size + " links" else spec.kind + " chart, " + spec.data.size + " values"
        return "Drawing it on screen now (" + what + ")" + (if (spec.say.isNotBlank()) ", and speaking the explanation" else "") + ". The user can zoom, drag, tap a node and save it. Do not repeat the explanation in text; answer with one short line."
    }

    fun close() { Handler(Looper.getMainLooper()).post { cur?.close() } }
}

class VNode(val id: String, val label: String, val shape: String, val note: String, val img: String, val color: Int) {
    var x = 0f
    var y = 0f
    var w = 0f
    var h = 0f
    var bmp: Bitmap? = null
    var lines: List<String> = emptyList()
}

class VEdge(val a: VNode, val b: VNode, val label: String)

class VSpec(
    val title: String, val say: String, val kind: String,
    val nodes: List<VNode>, val edges: List<VEdge>, val data: List<Pair<String, Float>>, val dir: String
)

object VisualSpec {
    val PAL = intArrayOf(
        0xFFFF9F6E.toInt(), 0xFF7BC8F6.toInt(), 0xFFA3E3A1.toInt(), 0xFFF4A0BE.toInt(),
        0xFFC7A6FF.toInt(), 0xFFFFD36E.toInt(), 0xFF6EE0D0.toInt(), 0xFFFF8F8F.toInt()
    )

    fun parse(a: JSONObject): VSpec {
        val title = a.optString("title", "").trim()
        val say = a.optString("say", "").trim()
        val dir = a.optString("dir", "").trim().lowercase()
        val chart = a.optString("chart", "").trim().lowercase()
        if (chart == "bar" || chart == "pie" || chart == "line") {
            val data = ArrayList<Pair<String, Float>>()
            val arr = a.optJSONArray("data")
            if (arr != null) {
                for (i in 0 until min(arr.length(), 24)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val v = o.optDouble("value", Double.NaN)
                    if (!v.isNaN()) data.add(Pair(o.optString("label", (i + 1).toString()), v.toFloat()))
                }
            }
            return VSpec(title, say, chart, emptyList(), emptyList(), data, dir)
        }
        val nodes = ArrayList<VNode>()
        fun find(key: String): VNode? {
            val k = key.trim().lowercase()
            return nodes.firstOrNull { it.id.lowercase() == k || it.label.lowercase() == k }
        }
        fun make(id: String, label: String, shape: String, note: String, img: String): VNode {
            val sh = if (img.isNotBlank() && shape != "circle") "image" else shape
            val n = VNode(id, label, sh, note, img.trim(), PAL[nodes.size % PAL.size])
            nodes.add(n)
            return n
        }
        fun need(key: String): VNode? {
            if (key.isBlank()) return null
            val f = find(key)
            if (f != null) return f
            return if (nodes.size < 30) make(key.trim(), key.trim(), "box", "", "") else null
        }
        val na = a.optJSONArray("nodes")
        if (na != null) {
            for (i in 0 until na.length()) {
                if (nodes.size >= 30) break
                val v = na.opt(i)
                if (v is JSONObject) {
                    val label = v.optString("label", v.optString("id", "")).trim()
                    if (label.isEmpty()) continue
                    val id = v.optString("id", label).trim().ifEmpty { label }
                    if (find(id) == null) make(id, label, v.optString("shape", "box").lowercase(), v.optString("note", ""), v.optString("img", v.optString("image", "")))
                } else if (v is String && v.isNotBlank()) {
                    if (find(v) == null) make(v.trim(), v.trim(), "box", "", "")
                }
            }
        }
        val edges = ArrayList<VEdge>()
        fun addEdge(f: String, t: String, label: String) {
            val x = need(f)
            val y = need(t)
            if (x != null && y != null && x !== y && edges.size < 60 && edges.none { it.a === x && it.b === y }) edges.add(VEdge(x, y, label))
        }
        val ea = a.optJSONArray("edges")
        if (ea != null) {
            for (i in 0 until ea.length()) {
                val v = ea.opt(i)
                if (v is JSONObject) {
                    addEdge(v.optString("from", v.optString("source", "")), v.optString("to", v.optString("target", "")), v.optString("label", ""))
                } else if (v is String) {
                    val parts = v.split("->", "→")
                    for (j in 0 until parts.size - 1) addEdge(parts[j], parts[j + 1], "")
                }
            }
        }
        val flow = a.optString("flow", "")
        if (flow.isNotBlank()) {
            val parts = flow.split("->", "→")
            for (j in 0 until parts.size - 1) addEdge(parts[j], parts[j + 1], "")
        }
        return VSpec(title, say, "diagram", nodes, edges, emptyList(), dir)
    }
}

/** Automatic layout: layers by link direction (cycles tolerated), nodes of a layer side by side; no links = a grid. */
object VisualLayout {
    private fun wrap(s: String): List<String> {
        val out = ArrayList<String>()
        var cur = ""
        for (w in s.trim().split(Regex("\\s+"))) {
            if (cur.isEmpty()) cur = w
            else if ((cur + " " + w).length <= 14) cur = cur + " " + w
            else { out.add(cur); cur = w }
        }
        if (cur.isNotEmpty()) out.add(cur)
        if (out.size > 3) { val k = out.take(3).toMutableList(); k[2] = k[2].take(11) + "…"; return k }
        return out
    }

    fun measure(nodes: List<VNode>, p: Paint, d: Float) {
        for (n in nodes) {
            n.lines = wrap(n.label)
            var tw = 0f
            for (l in n.lines) tw = max(tw, p.measureText(l))
            val lh = p.fontSpacing
            when (n.shape) {
                "image" -> { n.w = max(104f * d, tw + 16f * d); n.h = 104f * d + n.lines.size * lh + 8f * d }
                "circle" -> { val dia = max(76f * d, max(tw + 30f * d, n.lines.size * lh + 30f * d)); n.w = dia; n.h = dia }
                else -> { n.w = max(tw + 30f * d, 84f * d); n.h = n.lines.size * lh + 22f * d }
            }
        }
    }

    private fun ranks(nodes: List<VNode>, edges: List<VEdge>): IntArray {
        val n = nodes.size
        val idx = HashMap<VNode, Int>()
        for (i in 0 until n) idx[nodes[i]] = i
        val adj = Array(n) { ArrayList<Int>() }
        for (e in edges) { val u = idx[e.a] ?: continue; val v = idx[e.b] ?: continue; adj[u].add(v) }
        val indeg = IntArray(n)
        for (u in 0 until n) for (v in adj[u]) indeg[v]++
        val state = IntArray(n)
        val order = ArrayList<Int>()
        val back = HashSet<Long>()
        fun dfs(u: Int) {
            state[u] = 1
            for (v in adj[u]) {
                if (state[v] == 1) back.add(u.toLong() * 1000L + v)
                else if (state[v] == 0) dfs(v)
            }
            state[u] = 2
            order.add(u)
        }
        for (u in 0 until n) if (indeg[u] == 0 && state[u] == 0) dfs(u)
        for (u in 0 until n) if (state[u] == 0) dfs(u)
        val r = IntArray(n)
        for (u in order.reversed()) for (v in adj[u]) if (!back.contains(u.toLong() * 1000L + v)) r[v] = max(r[v], r[u] + 1)
        return r
    }

    fun place(spec: VSpec, d: Float, vertical: Boolean) {
        val nodes = spec.nodes
        val n = nodes.size
        if (n == 0) return
        val r: IntArray
        if (spec.edges.isEmpty()) {
            val cols = max(1, ceil(sqrt(n.toDouble())).toInt())
            r = IntArray(n) { it / cols }
        } else r = ranks(nodes, spec.edges)
        var layersN = 0
        for (v in r) layersN = max(layersN, v + 1)
        val layers = Array(layersN) { ArrayList<VNode>() }
        for (i in 0 until n) layers[r[i]].add(nodes[i])
        val gapL = 70f * d
        val gapS = 26f * d
        val thick = FloatArray(layersN)
        val span = FloatArray(layersN)
        for (l in 0 until layersN) {
            var t = 0f
            var s = 0f
            for (m in layers[l]) {
                t = max(t, if (vertical) m.h else m.w)
                s += (if (vertical) m.w else m.h) + gapS
            }
            thick[l] = t
            span[l] = max(0f, s - gapS)
        }
        var maxSpan = 0f
        for (s in span) maxSpan = max(maxSpan, s)
        var cursor = 0f
        for (l in 0 until layersN) {
            val mem = layers[l]
            if (l > 0) {
                mem.sortBy { m ->
                    var sum = 0f
                    var c = 0
                    for (e in spec.edges) if (e.b === m) { sum += if (vertical) e.a.x else e.a.y; c++ }
                    if (c == 0) 0f else sum / c
                }
            }
            var c = (maxSpan - span[l]) / 2f
            for (m in mem) {
                if (vertical) { m.x = c + m.w / 2f; m.y = cursor + thick[l] / 2f; c += m.w + gapS }
                else { m.y = c + m.h / 2f; m.x = cursor + thick[l] / 2f; c += m.h + gapS }
            }
            cursor += thick[l] + gapL
        }
    }
}

private class Step(val node: VNode?, val edge: VEdge?)

/** The canvas: zoom with two fingers, drag empty space to move, drag a node to rearrange, tap a node to ask about it. */
class DiagramView(
    ctx: Context, val spec: VSpec,
    private val onNode: (VNode) -> Unit, private val onBlank: () -> Unit
) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private var sc = 1f
    private var tx = 0f
    private var ty = 0f
    private var fitted = false
    private var prog = 0f
    private var anim: ValueAnimator? = null
    private var cleared = false
    var selected: VNode? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val steps = ArrayList<Step>()
    private val nodeStep = HashMap<VNode, Int>()
    private val edgeStep = HashMap<VEdge, Int>()
    private var cw = 0f
    private var ch = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2F3F5.toInt(); textSize = 14f * d; textAlign = Paint.Align.CENTER }

    init {
        text.typeface = Typeface.DEFAULT
        if (spec.kind == "diagram") {
            VisualLayout.measure(spec.nodes, text, d)
            val dm = ctx.resources.displayMetrics
            val vertical = when (spec.dir) { "right", "horizontal", "lr" -> false; "down", "vertical", "tb" -> true; else -> dm.heightPixels >= dm.widthPixels }
            VisualLayout.place(spec, d, vertical)
            val ordered = spec.nodes.sortedWith(compareBy<VNode>({ rankOf(it, vertical) }, { spec.nodes.indexOf(it) }))
            for (n in ordered) {
                for (e in spec.edges) if (e.b === n && !edgeStep.containsKey(e)) { edgeStep[e] = steps.size; steps.add(Step(null, e)) }
                nodeStep[n] = steps.size
                steps.add(Step(n, null))
            }
            for (e in spec.edges) if (!edgeStep.containsKey(e)) { edgeStep[e] = steps.size; steps.add(Step(null, e)) }
        } else {
            for (i in spec.data.indices) steps.add(Step(null, null))
            when (spec.kind) {
                "pie" -> { cw = 260f * d; ch = 260f * d + spec.data.size * 24f * d + 16f * d }
                "line" -> { cw = max(300f * d, spec.data.size * 60f * d); ch = 270f * d }
                else -> { cw = max(300f * d, spec.data.size * 56f * d); ch = 290f * d }
            }
        }
    }

    private fun rankOf(n: VNode, vertical: Boolean): Float = if (vertical) n.y else n.x

    val stepCount: Int get() = steps.size

    fun play(totalMs: Long) {
        anim?.cancel()
        cleared = false
        prog = 0f
        anim = ValueAnimator.ofFloat(0f, steps.size.toFloat()).apply {
            duration = totalMs
            interpolator = LinearInterpolator()
            addUpdateListener { prog = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun clear() {
        anim?.cancel()
        cleared = true
        selected = null
        invalidate()
    }

    override fun onDetachedFromWindow() { anim?.cancel(); super.onDetachedFromWindow() }

    private fun bounds(): RectF {
        if (spec.kind != "diagram") return RectF(0f, 0f, cw, ch)
        val b = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (n in spec.nodes) {
            b.left = min(b.left, n.x - n.w / 2f); b.right = max(b.right, n.x + n.w / 2f)
            b.top = min(b.top, n.y - n.h / 2f); b.bottom = max(b.bottom, n.y + n.h / 2f)
        }
        return b
    }

    private fun fit() {
        if (width == 0 || height == 0) return
        val b = bounds()
        val bw = max(1f, b.width())
        val bh = max(1f, b.height())
        val top = 112f * d
        val bottom = 28f * d
        val side = 20f * d
        sc = min(min((width - 2 * side) / bw, (height - top - bottom) / bh), 1.3f)
        tx = (width - bw * sc) / 2f - b.left * sc
        ty = top + ((height - top - bottom) - bh * sc) / 2f - b.top * sc
        fitted = true
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); fit() }

    fun refit() { fit(); invalidate() }

    private fun withA(c: Int, f: Float): Int = (((Color.alpha(c) * f.coerceIn(0f, 1f)).toInt()) shl 24) or (c and 0xFFFFFF)

    private fun backOut(t: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val u = t - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    private fun easeOut(t: Float): Float { val u = 1f - t; return 1f - u * u * u }

    override fun onDraw(canvas: Canvas) {
        if (!fitted) fit()
        if (cleared) {
            text.textSize = 15f * d
            text.color = 0x99FFFFFF.toInt()
            canvas.drawText("Cleared. Ask Nana to draw something new.", width / 2f, height / 2f, text)
            text.textSize = 14f * d
            text.color = 0xFFF2F3F5.toInt()
            return
        }
        canvas.save()
        canvas.translate(tx, ty)
        canvas.scale(sc, sc)
        drawWorld(canvas, prog)
        canvas.restore()
    }

    fun drawWorld(canvas: Canvas, p: Float) {
        when (spec.kind) {
            "diagram" -> drawDiagram(canvas, p)
            "pie" -> drawPie(canvas, p)
            "line" -> drawLine(canvas, p)
            else -> drawBars(canvas, p)
        }
    }

    // ---------- diagram ----------
    private fun edgeEnds(e: VEdge): FloatArray {
        val dx = e.b.x - e.a.x
        val dy = e.b.y - e.a.y
        val len = max(1f, hypot(dx, dy))
        fun cut(n: VNode): Float {
            val ax = max(0.001f, abs(dx) / len)
            val ay = max(0.001f, abs(dy) / len)
            return min((n.w / 2f) / ax, (n.h / 2f) / ay)
        }
        val ca = cut(e.a) + 3f * d
        val cb = cut(e.b) + 5f * d
        val ux = dx / len
        val uy = dy / len
        return floatArrayOf(e.a.x + ux * ca, e.a.y + uy * ca, e.b.x - ux * cb, e.b.y - uy * cb)
    }

    private fun drawDiagram(canvas: Canvas, p: Float) {
        line.strokeWidth = 2.2f * d
        for (e in spec.edges) {
            val i = edgeStep[e] ?: continue
            val q = (p - i).coerceIn(0f, 1f)
            if (q <= 0f) continue
            val ends = edgeEnds(e)
            val ex = ends[0] + (ends[2] - ends[0]) * easeOut(q)
            val ey = ends[1] + (ends[3] - ends[1]) * easeOut(q)
            line.color = withA(0xFFCFD3DA.toInt(), 0.9f)
            canvas.drawLine(ends[0], ends[1], ex, ey, line)
            val ang = Math.atan2((ends[3] - ends[1]).toDouble(), (ends[2] - ends[0]).toDouble())
            val hl = 11f * d
            val hx = ex
            val hy = ey
            fill.color = withA(0xFFCFD3DA.toInt(), 0.95f)
            val path = android.graphics.Path()
            path.moveTo(hx, hy)
            path.lineTo((hx - hl * Math.cos(ang - 0.42)).toFloat(), (hy - hl * Math.sin(ang - 0.42)).toFloat())
            path.lineTo((hx - hl * Math.cos(ang + 0.42)).toFloat(), (hy - hl * Math.sin(ang + 0.42)).toFloat())
            path.close()
            canvas.drawPath(path, fill)
            if (e.label.isNotBlank() && q > 0.7f) {
                val mx = (ends[0] + ends[2]) / 2f
                val my = (ends[1] + ends[3]) / 2f
                val a = ((q - 0.7f) / 0.3f).coerceIn(0f, 1f)
                text.textSize = 12f * d
                val tw = text.measureText(e.label)
                fill.color = withA(0xFF101114.toInt(), 0.92f * a)
                canvas.drawRoundRect(RectF(mx - tw / 2f - 6f * d, my - 11f * d, mx + tw / 2f + 6f * d, my + 9f * d), 8f * d, 8f * d, fill)
                text.color = withA(0xFFE6E8EC.toInt(), a)
                canvas.drawText(e.label, mx, my + 4f * d, text)
                text.textSize = 14f * d
                text.color = 0xFFF2F3F5.toInt()
            }
        }
        for (n in spec.nodes) {
            val i = nodeStep[n] ?: continue
            val q = (p - i).coerceIn(0f, 1f)
            if (q <= 0f) continue
            drawNode(canvas, n, q)
        }
    }

    private fun drawNode(canvas: Canvas, n: VNode, q: Float) {
        val s = max(0.01f, backOut(q))
        val a = min(1f, q * 2f)
        canvas.save()
        canvas.translate(n.x, n.y)
        canvas.scale(s, s)
        val hw = n.w / 2f
        val hh = n.h / 2f
        val sel = selected === n
        fill.color = withA((n.color and 0xFFFFFF) or (0x40 shl 24), a)
        line.strokeWidth = (if (sel) 3.6f else 2.2f) * d
        line.color = withA(if (sel) 0xFFFFFFFF.toInt() else n.color, a)
        val lh = text.fontSpacing
        text.color = withA(0xFFF2F3F5.toInt(), a)
        when (n.shape) {
            "circle" -> {
                canvas.drawOval(RectF(-hw, -hh, hw, hh), fill)
                canvas.drawOval(RectF(-hw, -hh, hw, hh), line)
                drawLines(canvas, n, -(n.lines.size * lh) / 2f, lh)
            }
            "image" -> {
                val side = 120f * d
                val r = RectF(-side / 2f, -hh, side / 2f, -hh + side)
                canvas.drawRoundRect(r, 14f * d, 14f * d, fill)
                if (n.bmp != null) {
                    val bg = Paint(Paint.ANTI_ALIAS_FLAG)
                    bg.color = withA(0xFFF1F3F6.toInt(), a)
                    canvas.drawRoundRect(r, 14f * d, 14f * d, bg)
                }
                val b = n.bmp
                if (b != null) {
                    val save = canvas.save()
                    val clip = android.graphics.Path()
                    clip.addRoundRect(r, 14f * d, 14f * d, android.graphics.Path.Direction.CW)
                    canvas.clipPath(clip)
                    val sx = side / b.width
                    val sy = side / b.height
                    val k = min(sx, sy) * 0.88f
                    val dw = b.width * k
                    val dh = b.height * k
                    val dst = RectF(r.centerX() - dw / 2f, r.centerY() - dh / 2f, r.centerX() + dw / 2f, r.centerY() + dh / 2f)
                    val bp = Paint(Paint.FILTER_BITMAP_FLAG)
                    bp.alpha = (255 * a).toInt()
                    canvas.drawBitmap(b, null, dst, bp)
                    canvas.restoreToCount(save)
                }
                canvas.drawRoundRect(r, 14f * d, 14f * d, line)
                drawLines(canvas, n, -hh + side + 6f * d, lh)
            }
            else -> {
                canvas.drawRoundRect(RectF(-hw, -hh, hw, hh), 14f * d, 14f * d, fill)
                canvas.drawRoundRect(RectF(-hw, -hh, hw, hh), 14f * d, 14f * d, line)
                drawLines(canvas, n, -(n.lines.size * lh) / 2f, lh)
            }
        }
        canvas.restore()
        text.color = 0xFFF2F3F5.toInt()
    }

    private fun drawLines(canvas: Canvas, n: VNode, top: Float, lh: Float) {
        var y = top - text.ascent()
        for (l in n.lines) { canvas.drawText(l, 0f, y, text); y += lh }
    }

    // ---------- charts ----------
    private fun lbl(s: String, max: Int): String = if (s.length <= max) s else s.take(max - 1) + "…"

    private fun drawBars(canvas: Canvas, p: Float) {
        val n = spec.data.size
        val area = RectF(0f, 10f * d, cw, ch - 40f * d)
        var mx = 0.0001f
        for (v in spec.data) mx = max(mx, v.second)
        line.strokeWidth = 1.5f * d
        line.color = 0x55FFFFFF
        canvas.drawLine(area.left, area.bottom, area.right, area.bottom, line)
        val slot = cw / n
        for (i in 0 until n) {
            val q = easeOut((p - i).coerceIn(0f, 1f))
            if (q <= 0f) continue
            val v = max(0f, spec.data[i].second)
            val bh = (v / mx) * (area.height() - 24f * d) * q
            val bw = slot * 0.62f
            val x = slot * i + (slot - bw) / 2f
            fill.color = VisualSpec.PAL[i % VisualSpec.PAL.size]
            canvas.drawRoundRect(RectF(x, area.bottom - bh, x + bw, area.bottom), 6f * d, 6f * d, fill)
            text.textSize = 12f * d
            text.color = withA(0xFFE6E8EC.toInt(), q)
            canvas.drawText(fmt(spec.data[i].second), x + bw / 2f, area.bottom - bh - 6f * d, text)
            text.color = withA(0xFFB8BCC4.toInt(), q)
            canvas.drawText(lbl(spec.data[i].first, 9), x + bw / 2f, area.bottom + 18f * d, text)
        }
        text.textSize = 14f * d
        text.color = 0xFFF2F3F5.toInt()
    }

    private fun drawPie(canvas: Canvas, p: Float) {
        val n = spec.data.size
        var total = 0f
        for (v in spec.data) total += max(0f, v.second)
        if (total <= 0f) total = 1f
        val r = 118f * d
        val oval = RectF(cw / 2f - r, 6f * d, cw / 2f + r, 6f * d + 2f * r)
        var start = -90f
        for (i in 0 until n) {
            val full = max(0f, spec.data[i].second) / total * 360f
            val q = easeOut((p - i).coerceIn(0f, 1f))
            fill.color = VisualSpec.PAL[i % VisualSpec.PAL.size]
            if (q > 0f) canvas.drawArc(oval, start, full * q, true, fill)
            start += full
        }
        line.strokeWidth = 2f * d
        line.color = 0xFF101114.toInt()
        var s2 = -90f
        for (i in 0 until n) {
            val full = max(0f, spec.data[i].second) / total * 360f
            if ((p - i) > 0f) canvas.drawArc(oval, s2, full * easeOut((p - i).coerceIn(0f, 1f)), true, line)
            s2 += full
        }
        text.textSize = 13f * d
        text.textAlign = Paint.Align.LEFT
        var y = 2f * r + 34f * d
        for (i in 0 until n) {
            val q = (p - i).coerceIn(0f, 1f)
            if (q > 0f) {
                fill.color = withA(VisualSpec.PAL[i % VisualSpec.PAL.size], q)
                canvas.drawRoundRect(RectF(cw / 2f - r, y - 11f * d, cw / 2f - r + 14f * d, y + 3f * d), 4f * d, 4f * d, fill)
                text.color = withA(0xFFE6E8EC.toInt(), q)
                val pct = Math.round(max(0f, spec.data[i].second) / total * 100f)
                canvas.drawText(lbl(spec.data[i].first, 22) + "  " + fmt(spec.data[i].second) + "  (" + pct + "%)", cw / 2f - r + 22f * d, y, text)
            }
            y += 24f * d
        }
        text.textAlign = Paint.Align.CENTER
        text.textSize = 14f * d
        text.color = 0xFFF2F3F5.toInt()
    }

    private fun drawLine(canvas: Canvas, p: Float) {
        val n = spec.data.size
        var lo = 0f
        var hi = 0.0001f
        for (v in spec.data) { lo = min(lo, v.second); hi = max(hi, v.second) }
        if (hi - lo < 0.0001f) hi = lo + 1f
        val top = 24f * d
        val bot = ch - 50f * d
        line.strokeWidth = 1f * d
        line.color = 0x22FFFFFF
        for (g in 0..4) { val gy = top + (bot - top) * g / 4f; canvas.drawLine(0f, gy, cw, gy, line) }
        fun px(i: Int): Float = if (n == 1) cw / 2f else 10f * d + (cw - 20f * d) * i / (n - 1)
        fun py(v: Float): Float = bot - (v - lo) / (hi - lo) * (bot - top)
        line.strokeWidth = 3f * d
        line.color = VisualSpec.PAL[0]
        for (i in 1 until n) {
            val q = easeOut((p - i).coerceIn(0f, 1f))
            if (q <= 0f) continue
            val x0 = px(i - 1)
            val y0 = py(spec.data[i - 1].second)
            val x1 = px(i)
            val y1 = py(spec.data[i].second)
            canvas.drawLine(x0, y0, x0 + (x1 - x0) * q, y0 + (y1 - y0) * q, line)
        }
        text.textSize = 12f * d
        for (i in 0 until n) {
            val q = (p - i).coerceIn(0f, 1f)
            if (q <= 0f) continue
            fill.color = withA(0xFFFFFFFF.toInt(), q)
            canvas.drawCircle(px(i), py(spec.data[i].second), 5f * d * backOut(q), fill)
            text.color = withA(0xFFE6E8EC.toInt(), q)
            canvas.drawText(fmt(spec.data[i].second), px(i), py(spec.data[i].second) - 11f * d, text)
            text.color = withA(0xFFB8BCC4.toInt(), q)
            canvas.drawText(lbl(spec.data[i].first, 9), px(i), ch - 22f * d, text)
        }
        text.textSize = 14f * d
        text.color = 0xFFF2F3F5.toInt()
    }

    private fun fmt(v: Float): String = if (abs(v - Math.round(v)) < 0.005f) Math.round(v).toString() else String.format(java.util.Locale.US, "%.1f", v)

    /** The whole picture, finished, on a dark background, ready to be saved as a PNG. */
    fun renderBitmap(): Bitmap {
        val b = bounds()
        val m = 40f * d
        val titleH = if (spec.title.isNotBlank()) 48f * d else 0f
        val bw = max(1f, b.width())
        val bh = max(1f, b.height())
        val s = min(2f, 2600f / max(bw + 2f * m, bh + 2f * m + titleH))
        val bmp = Bitmap.createBitmap(((bw + 2f * m) * s).toInt().coerceAtLeast(1), ((bh + 2f * m + titleH) * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF101114.toInt())
        c.scale(s, s)
        c.translate(m - b.left, m + titleH - b.top)
        if (spec.title.isNotBlank()) {
            text.textAlign = Paint.Align.LEFT
            text.textSize = 20f * d
            text.typeface = Typeface.DEFAULT_BOLD
            c.drawText(spec.title, b.left, b.top - 18f * d, text)
            text.typeface = Typeface.DEFAULT
            text.textAlign = Paint.Align.CENTER
            text.textSize = 14f * d
        }
        val keep = selected
        selected = null
        drawWorld(c, steps.size.toFloat() + 1f)
        selected = keep
        return bmp
    }

    // ---------- touch ----------
    private var lx = 0f
    private var ly = 0f
    private var downX = 0f
    private var downY = 0f
    private var downT = 0L
    private var moved = false
    private var dragNode: VNode? = null

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            val ns = (sc * det.scaleFactor).coerceIn(0.25f, 5f)
            tx = det.focusX - (det.focusX - tx) * ns / sc
            ty = det.focusY - (det.focusY - ty) * ns / sc
            sc = ns
            invalidate()
            return true
        }
    })

    private fun hit(sx: Float, sy: Float): VNode? {
        if (spec.kind != "diagram" || cleared) return null
        val wx = (sx - tx) / sc
        val wy = (sy - ty) / sc
        for (n in spec.nodes.reversed()) {
            val i = nodeStep[n] ?: continue
            if (prog <= i) continue
            if (abs(wx - n.x) <= n.w / 2f && abs(wy - n.y) <= n.h / 2f) return n
        }
        return null
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (scaler.isInProgress) { dragNode = null; moved = true; return true }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lx = e.x; ly = e.y; downX = e.x; downY = e.y; downT = e.eventTime; moved = false
                dragNode = hit(e.x, e.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> { dragNode = null; moved = true }
            MotionEvent.ACTION_POINTER_UP -> {
                val i = if (e.actionIndex == 0) 1 else 0
                if (i < e.pointerCount) { lx = e.getX(i); ly = e.getY(i) }
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1) {
                if (!moved && hypot(e.x - downX, e.y - downY) > slop) moved = true
                if (moved) {
                    val dx = e.x - lx
                    val dy = e.y - ly
                    val n = dragNode
                    if (n != null) { n.x += dx / sc; n.y += dy / sc } else { tx += dx; ty += dy }
                    invalidate()
                }
                lx = e.x; ly = e.y
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && e.eventTime - downT < 400) {
                    val n = hit(e.x, e.y)
                    if (n != null) { selected = n; invalidate(); onNode(n) } else { selected = null; invalidate(); onBlank() }
                }
                dragNode = null
            }
            MotionEvent.ACTION_CANCEL -> dragNode = null
        }
        return true
    }
}

class VisualOverlay(private val ctx: Context, private val spec: VSpec, private val onClosed: () -> Unit) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val d = ctx.resources.displayMetrics.density
    private var root: FrameLayout? = null
    private var view: DiagramView? = null
    private var card: LinearLayout? = null
    private var cardTitle: TextView? = null
    private var cardBody: TextView? = null
    private var asked: VNode? = null
    private var waiting: ChatStore.Listener? = null
    private var spoke = false
    private var closed = false

    private fun dp(x: Int): Int = (x * d + 0.5f).toInt()

    private fun pill(label: String, filled: Boolean, click: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 13f
        setTextColor(if (filled) Theme.onAc else 0xFFF2F3F5.toInt())
        setPadding(dp(13), dp(8), dp(13), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            if (filled) setColor(Theme.ac) else { setColor(0x33FFFFFF); setStroke(dp(1), 0x44FFFFFF) }
        }
        setOnClickListener { click() }
    }

    private fun statusBar(): Int {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) ctx.resources.getDimensionPixelSize(id) else dp(28)
    }

    fun open() {
        val r = FrameLayout(ctx)
        r.setBackgroundColor(0xE6090A0D.toInt())
        val v = DiagramView(ctx, spec, { n -> showCard(n) }, { hideCard() })
        view = v
        r.addView(v, FrameLayout.LayoutParams(-1, -1))

        val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        fun gap() = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) }
        bar.addView(pill("Replay", false) { replay() }, gap())
        bar.addView(pill("Save image", false) { save() }, gap())
        bar.addView(pill("Clear", false) { v.clear(); hideCard() }, gap())
        bar.addView(pill("Close", true) { close() }, gap())
        r.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = statusBar() + dp(8); leftMargin = dp(12); rightMargin = dp(12) })

        if (spec.title.isNotBlank()) {
            val t = TextView(ctx).apply {
                text = spec.title
                textSize = 19f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFFF2F3F5.toInt())
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            r.addView(t, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = statusBar() + dp(60); leftMargin = dp(18); rightMargin = dp(18) })
        }

        val c = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(0xFF17181D.toInt()); setStroke(dp(1), 0x33FFFFFF) }
            visibility = View.GONE
        }
        val ct = TextView(ctx).apply { textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(0xFFF2F3F5.toInt()) }
        val cb = TextView(ctx).apply { textSize = 14f; setTextColor(0xFFCFD1D6.toInt()); setLineSpacing(0f, 1.1f); setPadding(0, dp(6), 0, dp(10)) }
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(pill("Ask Nana", true) { asked?.let { askNana(it) } })
        row.addView(pill("Hide", false) { hideCard() }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        c.addView(ct)
        c.addView(cb)
        c.addView(row)
        r.addView(c, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(32) })
        card = c; cardTitle = ct; cardBody = cb

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        r.alpha = 0f
        wm.addView(r, lp)
        root = r
        r.animate().alpha(1f).setDuration(260).start()
        loadImages()
        start()
    }

    private fun duration(): Long {
        val words = if (spec.say.isBlank()) 0 else spec.say.trim().split(Regex("\\s+")).size
        val steps = max(1, view?.stepCount ?: 1)
        return max(steps * 420L, min(9000L, words * 260L)).coerceAtLeast(1600L)
    }

    private fun start() {
        view?.play(duration())
        if (spec.say.isNotBlank()) {
            spoke = true
            main.postDelayed({ if (!closed) try { Voice.speak(ctx, spec.say) { } } catch (e: Throwable) {} }, 120)
        }
    }

    private fun replay() {
        hideCard()
        view?.refit()
        view?.play(duration())
        if (spec.say.isNotBlank()) { try { Voice.stop(); Voice.speak(ctx, spec.say) { } } catch (e: Throwable) {} ; spoke = true }
    }

    private fun showCard(n: VNode) {
        asked = n
        cardTitle?.text = n.label
        cardBody?.text = if (n.note.isNotBlank()) n.note else "Tap Ask Nana to find out what this is."
        val c = card ?: return
        if (c.visibility != View.VISIBLE) { c.alpha = 0f; c.translationY = dp(16).toFloat(); c.visibility = View.VISIBLE }
        c.animate().alpha(1f).translationY(0f).setDuration(200).start()
    }

    private fun hideCard() {
        val c = card ?: return
        if (c.visibility == View.VISIBLE) c.animate().alpha(0f).translationY(dp(16).toFloat()).setDuration(160).withEndAction { c.visibility = View.GONE }.start()
        view?.selected = null
        view?.invalidate()
    }

    private fun askNana(n: VNode) {
        val hook = ChatBus.ask
        if (hook == null) { cardBody?.text = "Nana's chat is not running right now."; return }
        cardBody?.text = "Asking Nana..."
        waiting?.let { ChatStore.removeListener(it) }
        val l = object : ChatStore.Listener {
            override fun onMessage(m: ChatStore.M) {
                if (m.role == "user") return
                val t = Rich.parse(m.text).text.trim()
                if (t.isEmpty()) return
                ChatStore.removeListener(this)
                main.post { if (!closed && asked === n) cardBody?.text = t }
            }
        }
        waiting = l
        ChatStore.addListener(l)
        main.postDelayed({ ChatStore.removeListener(l) }, 120000)
        val about = if (spec.title.isNotBlank()) " in the diagram \"" + spec.title + "\"" else " in this diagram"
        hook("What is \"" + n.label + "\"" + about + "? Answer in two short sentences, text only. Do not draw or use any tool.")
    }

    private fun save() {
        val v = view ?: return
        val bmp = try { v.renderBitmap() } catch (e: Throwable) { Toast.makeText(ctx, "Could not render the picture", Toast.LENGTH_SHORT).show(); return }
        Thread {
            val slug = spec.title.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(24).ifEmpty { "visual" }
            val name = "nana_" + slug + "_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".png"
            val ok = try {
                val f = File(ctx.cacheDir, name)
                f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                val done = NanaFiles.saveToDownloads(ctx, f, name, "image/png")
                f.delete()
                done
            } catch (e: Throwable) { false }
            main.post { Toast.makeText(ctx, if (ok) "Saved in Downloads/Nana" else "Could not save", Toast.LENGTH_SHORT).show() }
        }.start()
    }

    private val imgPool = java.util.concurrent.Executors.newFixedThreadPool(4)

    private fun fetch(u: String): Bitmap? = try {
        val cn = URL(u).openConnection() as HttpURLConnection
        cn.connectTimeout = 6000; cn.readTimeout = 8000
        cn.setRequestProperty("User-Agent", "Mozilla/5.0 NanaVisual")
        val bytes = cn.inputStream.use { it.readBytes() }
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var ss = 1
        while (o.outWidth / ss > 700) ss *= 2
        val o2 = BitmapFactory.Options(); o2.inSampleSize = ss
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
        if (b != null && b.width >= 48 && b.height >= 48) b else null
    } catch (e: Throwable) { null }

    private fun resolve(phrase: String): Bitmap? {
        val out = try { Search.run(ctx, phrase + " png transparent", "images") } catch (e: Throwable) { return null }
        val urls = Regex("image:\\s*(https?://\\S+)").findAll(out).map { it.groupValues[1] }.take(4).toList()
        for (u in urls) { if (closed) return null; val b = fetch(u); if (b != null) return b }
        return null
    }

    private fun loadImages() {
        for (n in spec.nodes) {
            if (n.shape != "image" || n.img.isBlank()) continue
            imgPool.execute {
                val bm: Bitmap? = try {
                    when {
                        n.img.startsWith("http") -> fetch(n.img)
                        n.img.startsWith("/") -> Attach.decode(File(n.img), 500)
                        else -> resolve(n.img)
                    }
                } catch (e: Throwable) { null }
                if (bm != null) main.post { n.bmp = bm; view?.invalidate() }
            }
        }
    }

    fun close() { Handler(Looper.getMainLooper()).post { cur?.close() } }
}

class VNode(val id: String, val label: String, val shape: String, val note: String, val img: String, val color: Int) {
    var x = 0f
    var y = 0f
    var w = 0f
    var h = 0f
    var bmp: Bitmap? = null
    var lines: List<String> = emptyList()
}

class VEdge(val a: VNode, val b: VNode, val label: String)

class VSpec(
    val title: String, val say: String, val kind: String,
    val nodes: List<VNode>, val edges: List<VEdge>, val data: List<Pair<String, Float>>, val dir: String
)

object VisualSpec {
    val PAL = intArrayOf(
        0xFFFF9F6E.toInt(), 0xFF7BC8F6.toInt(), 0xFFA3E3A1.toInt(), 0xFFF4A0BE.toInt(),
        0xFFC7A6FF.toInt(), 0xFFFFD36E.toInt(), 0xFF6EE0D0.toInt(), 0xFFFF8F8F.toInt()
    )

    fun parse(a: JSONObject): VSpec {
        val title = a.optString("title", "").trim()
        val say = a.optString("say", "").trim()
        val dir = a.optString("dir", "").trim().lowercase()
        val chart = a.optString("chart", "").trim().lowercase()
        if (chart == "bar" || chart == "pie" || chart == "line") {
            val data = ArrayList<Pair<String, Float>>()
            val arr = a.optJSONArray("data")
            if (arr != null) {
                for (i in 0 until min(arr.length(), 24)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val v = o.optDouble("value", Double.NaN)
                    if (!v.isNaN()) data.add(Pair(o.optString("label", (i + 1).toString()), v.toFloat()))
                }
            }
            return VSpec(title, say, chart, emptyList(), emptyList(), data, dir)
        }
        val nodes = ArrayList<VNode>()
        fun find(key: String): VNode? {
            val k = key.trim().lowercase()
            return nodes.firstOrNull { it.id.lowercase() == k || it.label.lowercase() == k }
        }
        fun make(id: String, label: String, shape: String, note: String, img: String): VNode {
            val sh = if (img.isNotBlank() && shape != "circle") "image" else shape
            val n = VNode(id, label, sh, note, img.trim(), PAL[nodes.size % PAL.size])
            nodes.add(n)
            return n
        }
        fun need(key: String): VNode? {
            if (key.isBlank()) return null
            val f = find(key)
            if (f != null) return f
            return if (nodes.size < 30) make(key.trim(), key.trim(), "box", "", "") else null
        }
        val na = a.optJSONArray("nodes")
        if (na != null) {
            for (i in 0 until na.length()) {
                if (nodes.size >= 30) break
                val v = na.opt(i)
                if (v is JSONObject) {
                    val label = v.optString("label", v.optString("id", "")).trim()
                    if (label.isEmpty()) continue
                    val id = v.optString("id", label).trim().ifEmpty { label }
                    if (find(id) == null) make(id, label, v.optString("shape", "box").lowercase(), v.optString("note", ""), v.optString("img", v.optString("image", "")))
                } else if (v is String && v.isNotBlank()) {
                    if (find(v) == null) make(v.trim(), v.trim(), "box", "", "")
                }
            }
        }
        val edges = ArrayList<VEdge>()
        fun addEdge(f: String, t: String, label: String) {
            val x = need(f)
            val y = need(t)
            if (x != null && y != null && x !== y && edges.size < 60 && edges.none { it.a === x && it.b === y }) edges.add(VEdge(x, y, label))
        }
        val ea = a.optJSONArray("edges")
        if (ea != null) {
            for (i in 0 until ea.length()) {
                val v = ea.opt(i)
                if (v is JSONObject) {
                    addEdge(v.optString("from", v.optString("source", "")), v.optString("to", v.optString("target", "")), v.optString("label", ""))
                } else if (v is String) {
                    val parts = v.split("->", "→")
                    for (j in 0 until parts.size - 1) addEdge(parts[j], parts[j + 1], "")
                }
            }
        }
        val flow = a.optString("flow", "")
        if (flow.isNotBlank()) {
            val parts = flow.split("->", "→")
            for (j in 0 until parts.size - 1) addEdge(parts[j], parts[j + 1], "")
        }
        return VSpec(title, say, "diagram", nodes, edges, emptyList(), dir)
    }
}

/** Automatic layout: layers by link direction (cycles tolerated), nodes of a layer side by side; no links = a grid. */
object VisualLayout {
    private fun wrap(s: String): List<String> {
        val out = ArrayList<String>()
        var cur = ""
        for (w in s.trim().split(Regex("\\s+"))) {
            if (cur.isEmpty()) cur = w
            else if ((cur + " " + w).length <= 14) cur = cur + " " + w
            else { out.add(cur); cur = w }
        }
        if (cur.isNotEmpty()) out.add(cur)
        if (out.size > 3) { val k = out.take(3).toMutableList(); k[2] = k[2].take(11) + "…"; return k }
        return out
    }

    fun measure(nodes: List<VNode>, p: Paint, d: Float) {
        for (n in nodes) {
            n.lines = wrap(n.label)
            var tw = 0f
            for (l in n.lines) tw = max(tw, p.measureText(l))
            val lh = p.fontSpacing
            when (n.shape) {
                "image" -> { n.w = max(104f * d, tw + 16f * d); n.h = 104f * d + n.lines.size * lh + 8f * d }
                "circle" -> { val dia = max(76f * d, max(tw + 30f * d, n.lines.size * lh + 30f * d)); n.w = dia; n.h = dia }
                else -> { n.w = max(tw + 30f * d, 84f * d); n.h = n.lines.size * lh + 22f * d }
            }
        }
    }

    private fun ranks(nodes: List<VNode>, edges: List<VEdge>): IntArray {
        val n = nodes.size
        val idx = HashMap<VNode, Int>()
        for (i in 0 until n) idx[nodes[i]] = i
        val adj = Array(n) { ArrayList<Int>() }
        for (e in edges) { val u = idx[e.a] ?: continue; val v = idx[e.b] ?: continue; adj[u].add(v) }
        val indeg = IntArray(n)
        for (u in 0 until n) for (v in adj[u]) indeg[v]++
        val state = IntArray(n)
        val order = ArrayList<Int>()
        val back = HashSet<Long>()
        fun dfs(u: Int) {
            state[u] = 1
            for (v in adj[u]) {
                if (state[v] == 1) back.add(u.toLong() * 1000L + v)
                else if (state[v] == 0) dfs(v)
            }
            state[u] = 2
            order.add(u)
        }
        for (u in 0 until n) if (indeg[u] == 0 && state[u] == 0) dfs(u)
        for (u in 0 until n) if (state[u] == 0) dfs(u)
        val r = IntArray(n)
        for (u in order.reversed()) for (v in adj[u]) if (!back.contains(u.toLong() * 1000L + v)) r[v] = max(r[v], r[u] + 1)
        return r
    }

    fun place(spec: VSpec, d: Float, vertical: Boolean) {
        val nodes = spec.nodes
        val n = nodes.size
        if (n == 0) return
        val r: IntArray
        if (spec.edges.isEmpty()) {
            val cols = max(1, ceil(sqrt(n.toDouble())).toInt())
            r = IntArray(n) { it / cols }
        } else r = ranks(nodes, spec.edges)
        var layersN = 0
        for (v in r) layersN = max(layersN, v + 1)
        val layers = Array(layersN) { ArrayList<VNode>() }
        for (i in 0 until n) layers[r[i]].add(nodes[i])
        val gapL = 70f * d
        val gapS = 26f * d
        val thick = FloatArray(layersN)
        val span = FloatArray(layersN)
        for (l in 0 until layersN) {
            var t = 0f
            var s = 0f
            for (m in layers[l]) {
                t = max(t, if (vertical) m.h else m.w)
                s += (if (vertical) m.w else m.h) + gapS
            }
            thick[l] = t
            span[l] = max(0f, s - gapS)
        }
        var maxSpan = 0f
        for (s in span) maxSpan = max(maxSpan, s)
        var cursor = 0f
        for (l in 0 until layersN) {
            val mem = layers[l]
            if (l > 0) {
                mem.sortBy { m ->
                    var sum = 0f
                    var c = 0
                    for (e in spec.edges) if (e.b === m) { sum += if (vertical) e.a.x else e.a.y; c++ }
                    if (c == 0) 0f else sum / c
                }
            }
            var c = (maxSpan - span[l]) / 2f
            for (m in mem) {
                if (vertical) { m.x = c + m.w / 2f; m.y = cursor + thick[l] / 2f; c += m.w + gapS }
                else { m.y = c + m.h / 2f; m.x = cursor + thick[l] / 2f; c += m.h + gapS }
            }
            cursor += thick[l] + gapL
        }
    }
}

private class Step(val node: VNode?, val edge: VEdge?)

/** The canvas: zoom with two fingers, drag empty space to move, drag a node to rearrange, tap a node to ask about it. */
class DiagramView(
    ctx: Context, val spec: VSpec,
    private val onNode: (VNode) -> Unit, private val onBlank: () -> Unit
) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private var sc = 1f
    private var tx = 0f
    private var ty = 0f
    private var fitted = false
    private var prog = 0f
    private var anim: ValueAnimator? = null
    private var cleared = false
    var selected: VNode? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val steps = ArrayList<Step>()
    private val nodeStep = HashMap<VNode, Int>()
    private val edgeStep = HashMap<VEdge, Int>()
    private var cw = 0f
    private var ch = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2F3F5.toInt(); textSize = 14f * d; textAlign = Paint.Align.CENTER }

    init {
        text.typeface = Typeface.DEFAULT
        if (spec.kind == "diagram") {
            VisualLayout.measure(spec.nodes, text, d)
            val dm = ctx.resources.displayMetrics
            val vertical = when (spec.dir) { "right", "horizontal", "lr" -> false; "down", "vertical", "tb" -> true; else -> dm.heightPixels >= dm.widthPixels }
            VisualLayout.place(spec, d, vertical)
            val ordered = spec.nodes.sortedWith(compareBy<VNode>({ rankOf(it, vertical) }, { spec.nodes.indexOf(it) }))
            for (n in ordered) {
                for (e in spec.edges) if (e.b === n && !edgeStep.containsKey(e)) { edgeStep[e] = steps.size; steps.add(Step(null, e)) }
                nodeStep[n] = steps.size
                steps.add(Step(n, null))
            }
            for (e in spec.edges) if (!edgeStep.containsKey(e)) { edgeStep[e] = steps.size; steps.add(Step(null, e)) }
        } else {
            for (i in spec.data.indices) steps.add(Step(null, null))
            when (spec.kind) {
                "pie" -> { cw = 260f * d; ch = 260f * d + spec.data.size * 24f * d + 16f * d }
                "line" -> { cw = max(300f * d, spec.data.size * 60f * d); ch = 270f * d }
                else -> { cw = max(300f * d, spec.data.size * 56f * d); ch = 290f * d }
            }
        }
    }

    private fun rankOf(n: VNode, vertical: Boolean): Float = if (vertical) n.y else n.x

    val stepCount: Int get() = steps.size

    fun play(totalMs: Long) {
        anim?.cancel()
        cleared = false
        prog = 0f
        anim = ValueAnimator.ofFloat(0f, steps.size.toFloat()).apply {
            duration = totalMs
            interpolator = LinearInterpolator()
            addUpdateListener { prog = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun clear() {
        anim?.cancel()
        cleared = true
        selected = null
        invalidate()
    }

    override fun onDetachedFromWindow() { anim?.cancel(); super.onDetachedFromWindow() }

    private fun bounds(): RectF {
        if (spec.kind != "diagram") return RectF(0f, 0f, cw, ch)
        val b = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (n in spec.nodes) {
            b.left = min(b.left, n.x - n.w / 2f); b.right = max(b.right, n.x + n.w / 2f)
            b.top = min(b.top, n.y - n.h / 2f); b.bottom = max(b.bottom, n.y + n.h / 2f)
        }
        return b
    }

    private fun fit() {
        if (width == 0 || height == 0) return
        val b = bounds()
        val bw = max(1f, b.width())
        val bh = max(1f, b.height())
        val top = 112f * d
        val bottom = 28f * d
        val side = 20f * d
        sc = min(min((width - 2 * side) / bw, (height - top - bottom) / bh), 1.3f)
        tx = (width - bw * sc) / 2f - b.left * sc
        ty = top + ((height - top - bottom) - bh * sc) / 2f - b.top * sc
        fitted = true
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); fit() }

    fun refit() { fit(); invalidate() }

    private fun withA(c: Int, f: Float): Int = (((Color.alpha(c) * f.coerceIn(0f, 1f)).toInt()) shl 24) or (c and 0xFFFFFF)

    private fun backOut(t: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val u = t - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    private fun easeOut(t: Float): Float { val u = 1f - t; return 1f - u * u * u }

    override fun onDraw(canvas: Canvas) {
        if (!fitted) fit()
        if (cleared) {
            text.textSize = 15f * d
            text.color = 0x99FFFFFF.toInt()
            canvas.drawText("Cleared. Ask Nana to draw something new.", width / 2f, height / 2f, text)
            text.textSize = 14f * d
            text.color = 0xFFF2F3F5.toInt()
            return
        }
        canvas.save()
        canvas.translate(tx, ty)
        canvas.scale(sc, sc)
        drawWorld(canvas, prog)
        canvas.restore()
    }

    fun drawWorld(canvas: Canvas, p: Float) {
        when (spec.kind) {
            "diagram" -> drawDiagram(canvas, p)
            "pie" -> drawPie(canvas, p)
            "line" -> drawLine(canvas, p)
            else -> drawBars(canvas, p)
        }
    }

    // ---------- diagram ----------
    private fun edgeEnds(e: VEdge): FloatArray {
        val dx = e.b.x - e.a.x
        val dy = e.b.y - e.a.y
        val len = max(1f, hypot(dx, dy))
        fun cut(n: VNode): Float {
            val ax = max(0.001f, abs(dx) / len)
            val ay = max(0.001f, abs(dy) / len)
            return min((n.w / 2f) / ax, (n.h / 2f) / ay)
        }
        val ca = cut(e.a) + 3f * d
        val cb = cut(e.b) + 5f * d
        val ux = dx / len
        val uy = dy / len
        return floatArrayOf(e.a.x + ux * ca, e.a.y + uy * ca, e.b.x - ux * cb, e.b.y - uy * cb)
    }

    private fun drawDiagram(canvas: Canvas, p: Float) {
        line.strokeWidth = 2.2f * d
        for (e in spec.edges) {
            val i = edgeStep[e] ?: continue
            val q = (p - i).coerceIn(0f, 1f)
            if (q <= 0f) continue
            val ends = edgeEnds(e)
            val ex = ends[0] + (ends[2] - ends[0]) * easeOut(q)
            val ey = ends[1] + (ends[3] - ends[1]) * easeOut(q)
            line.color = withA(0xFFCFD3DA.toInt(), 0.9f)
            canvas.drawLine(ends[0], ends[1], ex, ey, line)
            val ang = Math.atan2((ends[3] - ends[1]).toDouble(), (ends[2] - ends[0]).toDouble())
            val hl = 11f * d
            val hx = ex
            val hy = ey
            fill.color = withA(0xFFCFD3DA.toInt(), 0.95f)
            val path = android.graphics.Path()
            path.moveTo(hx, hy)
            path.lineTo((hx - hl * Math.cos(ang - 0.42)).toFloat(), (hy - hl * Math.sin(ang - 0.42)).toFloat())
            path.lineTo((hx - hl * Math.cos(ang + 0.42)).toFloat(), (hy - hl * Math.sin(ang + 0.42)).toFloat())
            path.close()
            canvas.drawPath(path, fill)
            if (e.label.isNotBlank() && q > 0.7f) {
                val mx = (ends[0] + ends[2]) / 2f
                val my = (ends[1] + ends[3]) / 2f
                val a = ((q - 0.7f) / 0.3f).coerceIn(0f, 1f)
                text.textSize = 12f * d
                val tw = text.measureText(e.label)
                fill.color = withA(0xFF101114.toInt(), 0.92f * a)
                canvas.drawRoundRect(RectF(mx - tw / 2f - 6f * d, my - 11f * d, mx + tw / 2f + 6f * d, my + 9f * d), 8f * d, 8f * d, fill)
                text.color = withA(0xFFE6E8EC.toInt(), a)
                canvas.drawText(e.label, mx, my + 4f * d, text)
                text.textSize = 14f * d
                text.color = 0xFFF2F3F5.toInt()
            }
        }
        for (n in spec.nodes) {
            val i = nodeStep[n] ?: continue
            val q = (p - i).coerceIn(0f, 1f)
            if (q <= 0f) continue
            drawNode(canvas, n, q)
        }
    }

    private fun drawNode(canvas: Canvas, n: VNode, q: Float) {
        val s = max(0.01f, backOut(q))
        val a = min(1f, q * 2f)
        canvas.save()
        canvas.translate(n.x, n.y)
        canvas.scale(s, s)
        val hw = n.w / 2f
        val hh = n.h / 2f
        val sel = selected === n
        fill.color = withA((n.color and 0xFFFFFF) or (0x40 shl 24), a)
        line.strokeWidth = (if (sel) 3.6f else 2.2f) * d
        line.color = withA(if (sel) 0xFFFFFFFF.toInt() else n.color, a)
        val lh = text.fontSpacing
        text.color = withA(0xFFF2F3F5.toInt(), a)
        when (n.shape) {
            "circle" -> {
                canvas.drawOval(RectF(-hw, -hh, hw, hh), fill)
                canvas.drawOval(RectF(-hw, -hh, hw, hh), line)
                drawLines(canvas, n, -(n.lines.size * lh) / 2f, lh)
            }
            "image" -> {
                val side = 120f * d
                val r = RectF(-side / 2f, -hh, side / 2f, -hh + side)
                canvas.drawRoundRect(r, 14f * d, 14f * d, fill)
                if (n.bmp != null) {
                    val bg = Paint(Paint.ANTI_ALIAS_FLAG)
                    bg.color = withA(0xFFF1F3F6.toInt(), a)
                    canvas.drawRoundRect(r, 14f * d, 14f * d, bg)
                }
                val b = n.bmp
                if (b != null) {
                    val save = canvas.save()
                    val clip = android.graphics.Path()
                    clip.addRoundRect(r, 14f * d, 14f * d, android.graphics.Path.Direction.CW)
                    canvas.clipPath(clip)
                    val sx = side / b.width
                    val sy = side / b.height
                    val k = min(sx, sy) * 0.88f
                    val dw = b.width * k
                    val dh = b.height * k
                    val dst = RectF(r.centerX() - dw / 2f, r.centerY() - dh / 2f, r.centerX() + dw / 2f, r.centerY() + dh / 2f)
                    val bp = Paint(Paint.FILTER_BITMAP_FLAG)
                    bp.alpha = (255 * a).toInt()
                    canvas.drawBitmap(b, null, dst, bp)
                    canvas.restoreToCount(save)
                }
                canvas.drawRoundRect(r, 14f * d, 14f * d, line)
                drawLines(canvas, n, -hh + side + 6f * d, lh)
            }
            else -> {
                canvas.drawRoundRect(RectF(-hw, -hh, hw, hh), 14f * d, 14f * d, fill)
                canvas.drawRoundRect(RectF(-hw, -hh, hw, hh), 14f * d, 14f * d, line)
                drawLines(canvas, n, -(n.lines.size * lh) / 2f, lh)
            }
        }
        canvas.restore()
        text.color = 0xFFF2F3F5.toInt()
    }

    private fun drawLines(canvas: Canvas, n: VNode, top: Float, lh: Float) {
        var y = top - text.ascent()
        for (l in n.lines) { canvas.drawText(l, 0f, y, text); y += lh }
    }

    // ---------- charts ----------
    private fun lbl(s: String, max: Int): String = if (s.length <= max) s else s.take(max - 1) + "…"

    private fun drawBars(canvas: Canvas, p: Float) {
        val n = spec.data.size
        val area = RectF(0f, 10f * d, cw, ch - 40f * d)
        var mx = 0.0001f
        for (v in spec.data) mx = max(mx, v.second)
        line.strokeWidth = 1.5f * d
        line.color = 0x55FFFFFF
        canvas.drawLine(area.left, area.bottom, area.right, area.bottom, line)
        val slot = cw / n
        for (i in 0 until n) {
            val q = easeOut((p - i).coerceIn(0f, 1f))
            if (q <= 0f) continue
            val v = max(0f, spec.data[i].second)
            val bh = (v / mx) * (area.height() - 24f * d) * q
            val bw = slot * 0.62f
            val x = slot * i + (slot - bw) / 2f
            fill.color = VisualSpec.PAL[i % VisualSpec.PAL.size]
            canvas.drawRoundRect(RectF(x, area.bottom - bh, x + bw, area.bottom), 6f * d, 6f * d, fill)
            text.textSize = 12f * d
            text.color = withA(0xFFE6E8EC.toInt(), q)
            canvas.drawText(fmt(spec.data[i].second), x + bw / 2f, area.bottom - bh - 6f * d, text)
            text.color = withA(0xFFB8BCC4.toInt(), q)
            canvas.drawText(lbl(spec.data[i].first, 9), x + bw / 2f, area.bottom + 18f * d, text)
        }
        text.textSize = 14f * d
        text.color = 0xFFF2F3F5.toInt()
    }

    private fun drawPie(canvas: Canvas, p: Float) {
        val n = spec.data.size
        var total = 0f
        for (v in spec.data) total += max(0f, v.second)
        if (total <= 0f) total = 1f
        val r = 118f * d
        val oval = RectF(cw / 2f - r, 6f * d, cw / 2f + r, 6f * d + 2f * r)
        var start = -90f
        for (i in 0 until n) {
            val full = max(0f, spec.data[i].second) / total * 360f
            val q = easeOut((p - i).coerceIn(0f, 1f))
            fill.color = VisualSpec.PAL[i % VisualSpec.PAL.size]
            if (q > 0f) canvas.drawArc(oval, start, full * q, true, fill)
            start += full
        }
        line.strokeWidth = 2f * d
        line.color = 0xFF101114.toInt()
        var s2 = -90f
        for (i in 0 until n) {
            val full = max(0f, spec.data[i].second) / total * 360f
            if ((p - i) > 0f) canvas.drawArc(oval, s2, full * easeOut((p - i).coerceIn(0f, 1f)), true, line)
            s2 += full
        }
        text.textSize = 13f * d
        text.textAlign = Paint.Align.LEFT
        var y = 2f * r + 34f * d
        for (i in 0 until n) {
            val q = (p - i).coerceIn(0f, 1f)
            if (q > 0f) {
                fill.color = withA(VisualSpec.PAL[i % VisualSpec.PAL.size], q)
                canvas.drawRoundRect(RectF(cw / 2f - r, y - 11f * d, cw / 2f - r + 14f * d, y + 3f * d), 4f * d, 4f * d, fill)
                text.color = withA(0xFFE6E8EC.toInt(), q)
                val pct = Math.round(max(0f, spec.data[i].second) / total * 100f)
                canvas.drawText(lbl(spec.data[i].first, 22) + "  " + fmt(spec.data[i].second) + "  (" + pct + "%)", cw / 2f - r + 22f * d, y, text)
            }
            y += 24f * d
        }
        text.textAlign = Paint.Align.CENTER
        text.textSize = 14f * d
        text.color = 0xFFF2F3F5.toInt()
    }

    private fun drawLine(canvas: Canvas, p: Float) {
        val n = spec.data.size
        var lo = 0f
        var hi = 0.0001f
        for (v in spec.data) { lo = min(lo, v.second); hi = max(hi, v.second) }
        if (hi - lo < 0.0001f) hi = lo + 1f
        val top = 24f * d
        val bot = ch - 50f * d
        line.strokeWidth = 1f * d
        line.color = 0x22FFFFFF
        for (g in 0..4) { val gy = top + (bot - top) * g / 4f; canvas.drawLine(0f, gy, cw, gy, line) }
        fun px(i: Int): Float = if (n == 1) cw / 2f else 10f * d + (cw - 20f * d) * i / (n - 1)
        fun py(v: Float): Float = bot - (v - lo) / (hi - lo) * (bot - top)
        line.strokeWidth = 3f * d
        line.color = VisualSpec.PAL[0]
        for (i in 1 until n) {
            val q = easeOut((p - i).coerceIn(0f, 1f))
            if (q <= 0f) continue
            val x0 = px(i - 1)
            val y0 = py(spec.data[i - 1].second)
            val x1 = px(i)
            val y1 = py(spec.data[i].second)
            canvas.drawLine(x0, y0, x0 + (x1 - x0) * q, y0 + (y1 - y0) * q, line)
        }
        text.textSize = 12f * d
        for (i in 0 until n) {
            val q = (p - i).coerceIn(0f, 1f)
            if (q <= 0f) continue
            fill.color = withA(0xFFFFFFFF.toInt(), q)
            canvas.drawCircle(px(i), py(spec.data[i].second), 5f * d * backOut(q), fill)
            text.color = withA(0xFFE6E8EC.toInt(), q)
            canvas.drawText(fmt(spec.data[i].second), px(i), py(spec.data[i].second) - 11f * d, text)
            text.color = withA(0xFFB8BCC4.toInt(), q)
            canvas.drawText(lbl(spec.data[i].first, 9), px(i), ch - 22f * d, text)
        }
        text.textSize = 14f * d
        text.color = 0xFFF2F3F5.toInt()
    }

    private fun fmt(v: Float): String = if (abs(v - Math.round(v)) < 0.005f) Math.round(v).toString() else String.format(java.util.Locale.US, "%.1f", v)

    /** The whole picture, finished, on a dark background, ready to be saved as a PNG. */
    fun renderBitmap(): Bitmap {
        val b = bounds()
        val m = 40f * d
        val titleH = if (spec.title.isNotBlank()) 48f * d else 0f
        val bw = max(1f, b.width())
        val bh = max(1f, b.height())
        val s = min(2f, 2600f / max(bw + 2f * m, bh + 2f * m + titleH))
        val bmp = Bitmap.createBitmap(((bw + 2f * m) * s).toInt().coerceAtLeast(1), ((bh + 2f * m + titleH) * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF101114.toInt())
        c.scale(s, s)
        c.translate(m - b.left, m + titleH - b.top)
        if (spec.title.isNotBlank()) {
            text.textAlign = Paint.Align.LEFT
            text.textSize = 20f * d
            text.typeface = Typeface.DEFAULT_BOLD
            c.drawText(spec.title, b.left, b.top - 18f * d, text)
            text.typeface = Typeface.DEFAULT
            text.textAlign = Paint.Align.CENTER
            text.textSize = 14f * d
        }
        val keep = selected
        selected = null
        drawWorld(c, steps.size.toFloat() + 1f)
        selected = keep
        return bmp
    }

    // ---------- touch ----------
    private var lx = 0f
    private var ly = 0f
    private var downX = 0f
    private var downY = 0f
    private var downT = 0L
    private var moved = false
    private var dragNode: VNode? = null

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            val ns = (sc * det.scaleFactor).coerceIn(0.25f, 5f)
            tx = det.focusX - (det.focusX - tx) * ns / sc
            ty = det.focusY - (det.focusY - ty) * ns / sc
            sc = ns
            invalidate()
            return true
        }
    })

    private fun hit(sx: Float, sy: Float): VNode? {
        if (spec.kind != "diagram" || cleared) return null
        val wx = (sx - tx) / sc
        val wy = (sy - ty) / sc
        for (n in spec.nodes.reversed()) {
            val i = nodeStep[n] ?: continue
            if (prog <= i) continue
            if (abs(wx - n.x) <= n.w / 2f && abs(wy - n.y) <= n.h / 2f) return n
        }
        return null
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (scaler.isInProgress) { dragNode = null; moved = true; return true }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lx = e.x; ly = e.y; downX = e.x; downY = e.y; downT = e.eventTime; moved = false
                dragNode = hit(e.x, e.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> { dragNode = null; moved = true }
            MotionEvent.ACTION_POINTER_UP -> {
                val i = if (e.actionIndex == 0) 1 else 0
                if (i < e.pointerCount) { lx = e.getX(i); ly = e.getY(i) }
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1) {
                if (!moved && hypot(e.x - downX, e.y - downY) > slop) moved = true
                if (moved) {
                    val dx = e.x - lx
                    val dy = e.y - ly
                    val n = dragNode
                    if (n != null) { n.x += dx / sc; n.y += dy / sc } else { tx += dx; ty += dy }
                    invalidate()
                }
                lx = e.x; ly = e.y
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && e.eventTime - downT < 400) {
                    val n = hit(e.x, e.y)
                    if (n != null) { selected = n; invalidate(); onNode(n) } else { selected = null; invalidate(); onBlank() }
                }
                dragNode = null
            }
            MotionEvent.ACTION_CANCEL -> dragNode = null
        }
        return true
    }
}

class VisualOverlay(private val ctx: Context, private val spec: VSpec, private val onClosed: () -> Unit) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val d = ctx.resources.displayMetrics.density
    private var root: FrameLayout? = null
    private var view: DiagramView? = null
    private var card: LinearLayout? = null
    private var cardTitle: TextView? = null
    private var cardBody: TextView? = null
    private var asked: VNode? = null
    private var waiting: ChatStore.Listener? = null
    private var spoke = false
    private var closed = false

    private fun dp(x: Int): Int = (x * d + 0.5f).toInt()

    private fun pill(label: String, filled: Boolean, click: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 13f
        setTextColor(if (filled) Theme.onAc else 0xFFF2F3F5.toInt())
        setPadding(dp(13), dp(8), dp(13), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            if (filled) setColor(Theme.ac) else { setColor(0x33FFFFFF); setStroke(dp(1), 0x44FFFFFF) }
        }
        setOnClickListener { click() }
    }

    private fun statusBar(): Int {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) ctx.resources.getDimensionPixelSize(id) else dp(28)
    }

    fun open() {
        val r = FrameLayout(ctx)
        r.setBackgroundColor(0xE6090A0D.toInt())
        val v = DiagramView(ctx, spec, { n -> showCard(n) }, { hideCard() })
        view = v
        r.addView(v, FrameLayout.LayoutParams(-1, -1))

        val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        fun gap() = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) }
        bar.addView(pill("Replay", false) { replay() }, gap())
        bar.addView(pill("Save image", false) { save() }, gap())
        bar.addView(pill("Clear", false) { v.clear(); hideCard() }, gap())
        bar.addView(pill("Close", true) { close() }, gap())
        r.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = statusBar() + dp(8); leftMargin = dp(12); rightMargin = dp(12) })

        if (spec.title.isNotBlank()) {
            val t = TextView(ctx).apply {
                text = spec.title
                textSize = 19f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFFF2F3F5.toInt())
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            r.addView(t, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = statusBar() + dp(60); leftMargin = dp(18); rightMargin = dp(18) })
        }

        val c = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(0xFF17181D.toInt()); setStroke(dp(1), 0x33FFFFFF) }
            visibility = View.GONE
        }
        val ct = TextView(ctx).apply { textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(0xFFF2F3F5.toInt()) }
        val cb = TextView(ctx).apply { textSize = 14f; setTextColor(0xFFCFD1D6.toInt()); setLineSpacing(0f, 1.1f); setPadding(0, dp(6), 0, dp(10)) }
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(pill("Ask Nana", true) { asked?.let { askNana(it) } })
        row.addView(pill("Hide", false) { hideCard() }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        c.addView(ct)
        c.addView(cb)
        c.addView(row)
        r.addView(c, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(32) })
        card = c; cardTitle = ct; cardBody = cb

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        r.alpha = 0f
        wm.addView(r, lp)
        root = r
        r.animate().alpha(1f).setDuration(260).start()
        loadImages()
        start()
    }

    private fun duration(): Long {
        val words = if (spec.say.isBlank()) 0 else spec.say.trim().split(Regex("\\s+")).size
        val steps = max(1, view?.stepCount ?: 1)
        return max(steps * 420L, min(9000L, words * 260L)).coerceAtLeast(1600L)
    }

    private fun start() {
        view?.play(duration())
        if (spec.say.isNotBlank()) {
            spoke = true
            main.postDelayed({ if (!closed) try { Voice.speak(ctx, spec.say) { } } catch (e: Throwable) {} }, 120)
        }
    }

    private fun replay() {
        hideCard()
        view?.refit()
        view?.play(duration())
        if (spec.say.isNotBlank()) { try { Voice.stop(); Voice.speak(ctx, spec.say) { } } catch (e: Throwable) {} ; spoke = true }
    }

    private fun showCard(n: VNode) {
        asked = n
        cardTitle?.text = n.label
        cardBody?.text = if (n.note.isNotBlank()) n.note else "Tap Ask Nana to find out what this is."
        val c = card ?: return
        if (c.visibility != View.VISIBLE) { c.alpha = 0f; c.translationY = dp(16).toFloat(); c.visibility = View.VISIBLE }
        c.animate().alpha(1f).translationY(0f).setDuration(200).start()
    }

    private fun hideCard() {
        val c = card ?: return
        if (c.visibility == View.VISIBLE) c.animate().alpha(0f).translationY(dp(16).toFloat()).setDuration(160).withEndAction { c.visibility = View.GONE }.start()
        view?.selected = null
        view?.invalidate()
    }

    private fun askNana(n: VNode) {
        val hook = ChatBus.ask
        if (hook == null) { cardBody?.text = "Nana's chat is not running right now."; return }
        cardBody?.text = "Asking Nana..."
        waiting?.let { ChatStore.removeListener(it) }
        val l = object : ChatStore.Listener {
            override fun onMessage(m: ChatStore.M) {
                if (m.role == "user") return
                val t = Rich.parse(m.text).text.trim()
                if (t.isEmpty()) return
                ChatStore.removeListener(this)
                main.post { if (!closed && asked === n) cardBody?.text = t }
            }
        }
        waiting = l
        ChatStore.addListener(l)
        main.postDelayed({ ChatStore.removeListener(l) }, 120000)
        val about = if (spec.title.isNotBlank()) " in the diagram \"" + spec.title + "\"" else " in this diagram"
        hook("What is \"" + n.label + "\"" + about + "? Answer in two short sentences, text only. Do not draw or use any tool.")
    }

    private fun save() {
        val v = view ?: return
        val bmp = try { v.renderBitmap() } catch (e: Throwable) { Toast.makeText(ctx, "Could not render the picture", Toast.LENGTH_SHORT).show(); return }
        Thread {
            val slug = spec.title.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(24).ifEmpty { "visual" }
            val name = "nana_" + slug + "_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".png"
            val ok = try {
                val f = File(ctx.cacheDir, name)
                f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                val done = NanaFiles.saveToDownloads(ctx, f, name, "image/png")
                f.delete()
                done
            } catch (e: Throwable) { false }
            main.post { Toast.makeText(ctx, if (ok) "Saved in Downloads/Nana" else "Could not save", Toast.LENGTH_SHORT).show() }
        }.start()
    }

    private fun loadImages() {
        for (n in spec.nodes) {
            if (n.shape != "image" || n.img.isBlank()) continue
            Thread {
                val bm: Bitmap? = try {
                    if (n.img.startsWith("http")) {
                        val cn = URL(n.img).openConnection() as HttpURLConnection
                        cn.connectTimeout = 8000; cn.readTimeout = 10000
                        val bytes = cn.inputStream.use { it.readBytes() }
                        val o = BitmapFactory.Options()
                        o.inSampleSize = if (bytes.size > 1_500_000) 2 else 1
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                    } else Attach.decode(File(n.img), 500)
                } catch (e: Throwable) { null }
                if (bm != null) main.post { n.bmp = bm; view?.invalidate() }
            }.start()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try { imgPool.shutdownNow() } catch (e: Throwable) {}
        waiting?.let { ChatStore.removeListener(it) }
        if (spoke) try { Voice.stop() } catch (e: Throwable) {}
        val r = root
        root = null
        onClosed()
        if (r == null) return
        r.animate().alpha(0f).setDuration(200).withEndAction { try { wm.removeView(r) } catch (e: Exception) {} }.start()
    }
}
