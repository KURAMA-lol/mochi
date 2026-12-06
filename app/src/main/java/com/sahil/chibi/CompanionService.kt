package com.sahil.chibi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import android.widget.TextView
import java.util.Locale
import kotlin.math.hypot
import kotlin.random.Random

class PanelLayout(ctx: Context) : LinearLayout(ctx) {
    var onBack: (() -> Unit)? = null
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) onBack?.invoke()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

class CompanionService : Service() {

    companion object {
        const val ACT_START = "chibi.start"
        const val ACT_SUMMON = "chibi.summon"
        const val ACT_TOGGLE = "chibi.toggle"
        const val ACT_STOP = "chibi.stop"
        const val ACT_RELOAD = "chibi.reload"
        const val ACT_WAKE = "chibi.wake"
        const val ACT_CALL = "chibi.call"
        const val ACT_HANGUP = "chibi.hangup"
        @Volatile var wakeState = "off"
        @Volatile var wakeHeard = ""
        const val ACT_SAY = "chibi.say"
        const val ACT_TALK = "chibi.talk"
        const val ACT_SHOW = "chibi.show"
        const val ACT_ASK = "chibi.ask"
        const val ACT_ATTACH = "chibi.attach"
        const val ACT_BROWSER = "chibi.browser"
        const val ACT_COVER = "chibi.cover"
        private const val CH = "chibi_channel_v2"
        private const val NID = 1
        @Volatile var running = false

        fun send(ctx: Context, action: String) {
            val i = Intent(ctx, CompanionService::class.java).setAction(action)
            ctx.startForegroundService(i)
        }
    }

    private lateinit var wm: WindowManager
    private var dock: Dock? = null
    private var island: Island? = null
    private var crew: Crew? = null
    private var covered = false
    private val crewTick = object : Runnable {
        override fun run() {
            try {
                if (crew == null && Settings.canDrawOverlays(this@CompanionService)) {
                    crew = Crew(this@CompanionService, wm) { if (attached && !hidden) floatArrayOf((lp.x + lp.width / 2).toFloat(), (lp.y + lp.height).toFloat()) else null }
                }
                crew?.sync(if (covered || hidden) emptyMap() else Team.working())
            } catch (e: Throwable) {}
            main.postDelayed(this, 800)
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private lateinit var cfg: AppConfig

    private var chibi: ChibiView? = null
    private var attached = false
    private lateinit var lp: WindowManager.LayoutParams

    private var bubble: TextView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var bubbleAttached = false

    private var panel: PanelLayout? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var scroll: ScrollView? = null
    private var listCol: LinearLayout? = null
    private var input: EditText? = null
    private var beamRow: BeamRow? = null
    private var pickId: String?
        get() = ChatStore.pick
        set(v) { ChatStore.pick = v }
    private var micBtn: android.widget.ImageView? = null
    private var typing: View? = null
    private var chipRow: View? = null
    private val pending = ArrayList<Att>()
    private var strip: LinearLayout? = null
    private var stripBox: View? = null
    private var attachRow: View? = null
    private var panelOpen = false
    private var panelAttached = false
    private var preY = 0
    private var preX = 0
    private var origW = 0
    private var origH = 0

    private var hidden = false
    private var coverWas = false
    private var dragging = false
    private var moved = false
    private var longFired = false
    private var radial: RadialMenu? = null
    private var lastPowerSay = 0L
    private var panelV = -1
    private var lastGreet = 0L
    private var dead = false
    private var shownAt = 0L
    /** Short time-of-day hello when Nana is summoned (at most once per 30 min). Speaks nothing else, does nothing. */
    private fun greetNow() {
        val now = SystemClock.uptimeMillis()
        if (lastGreet != 0L && now - lastGreet < 30 * 60 * 1000L) return
        lastGreet = now
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        when {
            h in 0..4 -> say("It's so late... don't forget to sleep!", "shy")
            h in 5..11 -> say("Good morning! Ready for today?", "happy")
            h in 12..16 -> say("Good afternoon~ need anything?", "happy")
            h in 17..20 -> say("Good evening! How was your day?", "happy")
            else -> say("Getting late. Don't stay up too long!", "neutral")
        }
    }
    private val powerRx = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> island?.peek("Charging  " + Island.battery(c) + "%")
                Intent.ACTION_POWER_DISCONNECTED -> island?.peek("Unplugged  " + Island.battery(c) + "%")
                Intent.ACTION_BATTERY_LOW -> island?.peek("Battery low")
            }
            if (hidden || chibi == null) return
            val now = SystemClock.uptimeMillis()
            if (now - lastPowerSay < 8000) return
            lastPowerSay = now
            when (i.action) {
                Intent.ACTION_BATTERY_LOW -> say("Battery's low, plug me in soon!", "sad")
                Intent.ACTION_POWER_CONNECTED -> say("Charging~ ahh, that feels good.", "happy")
                Intent.ACTION_POWER_DISCONNECTED -> say("Unplugged. Back to work!", "neutral")
            }
        }
    }
    private var radialOpen = false
    private var torchOn = false
    private var downX = 0f
    private var downY = 0f
    private val btnRows = ArrayList<View>()
    private var startX = 0
    private var startY = 0

    private val history: List<Msg> get() = ChatStore.history(this, 60)
    private var foreignRun = false
    private val chatListener = object : ChatStore.Listener {
        override fun onMessage(m: ChatStore.M) {
            if (m.src == "overlay") return
            main.post {
                if (dead || listCol == null) return@post
                val shown = Attach.shown(m.text)
                if (m.media.isEmpty()) addMsg(shown, m.role == "user", if (m.src == "bg") "follow-up" else null)
                else {
                    val atts = m.media.map { Att(java.io.File(it.path), it.name, it.mime, it.size) }
                    Attach.loadThumbs(atts)
                    addMsg(shown, m.role == "user", if (m.src == "bg") "follow-up" else null, emptyList(), atts)
                }
                chipRow?.visibility = View.GONE
                if (m.role != "user" && !panelOpen) island?.peek((if (shown.isBlank() && m.media.isNotEmpty()) "Sent you " + m.media.first().name.substringAfter('_') else Rich.parse(shown).text.replace("\n", " ")).take(46))
            }
        }
        override fun onRun(on: Boolean, title: String, src: String, status: String) {
            if (src == "overlay") { if (!on && typing != null) main.post { if (typing != null) endTyping(status == "done", status.ifEmpty { "stopped" }) }; return }
            main.post {
                if (dead) return@post
                if (on) {
                    if (typing != null) endTyping(false)
                    val t = Timeline(this@CompanionService, title)
                    typing = t; foreignRun = true
                    listCol?.addView(t, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
                    scroll?.post { scroll?.fullScroll(View.FOCUS_DOWN) }
                    refreshBusy()
                } else if (foreignRun && typing != null) { foreignRun = false; endTyping(status == "done", status.ifEmpty { "stopped" }) }
            }
        }
        override fun onEvent(kind: String, text: String) { main.post { (typing as? Timeline)?.onEvent(kind, text) } }
        override fun onCleared() { main.post { if (!dead && listCol != null) { listCol?.removeAllViews(); chipRow?.visibility = View.VISIBLE; addMsg("Fresh start! What's up, ${cfg.persona.userName}?", false, null) } } }
    }
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null

    private var lastStep = 0L
    private var nextDecision = 0L
    private var nextIdleChat = 0L
    private var nextAiChat = 0L
    private var moodResetAt = 0L
    private var talkUntil = 0L
    private var lastInteract = 0L
    private var dir = 1
    private var tx = 0f
    private var ty = 0f
    private var fx = 0f
    private var fy = 0f
    private var ventStart = 0L
    private var ventMoved = false
    private var ventX = 0
    private var ventY = 0

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun screen(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun overlayLp(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }

    // ------------------------------------------------------------ lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Theme.load(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        cfg = ConfigStore.load(this)
        createChannel()
        running = true
        main.postDelayed(crewTick, 1500); Bg.start(this)
        if (Dock.enabled(this) && Settings.canDrawOverlays(this)) { dock = Dock(this, wm) { onDockAction(it) }; dock?.show() }
        if (Island.enabled(this) && Settings.canDrawOverlays(this)) { island = Island(this, wm) { onDockAction(it) }; island?.show() }
        try {
            val f = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_LOW); addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            registerReceiver(powerRx, f)
        } catch (ex: Exception) {}
        AgentBrowser.onUse = { main.post { showBrowserFloat() } }
        Agent.approver = { what -> if (ChatStore.running && ChatStore.runSrc == "app") ChatStore.askApproval(what) else requestApproval(what) }
        ChatStore.ensure(this); ChatStore.addListener(chatListener); ChatStore.install()
        // tiny-voca runs in a hidden page that needs a few seconds to start: start it now, not at the first sentence
        main.postDelayed({ try { if (!dead && Voice.engine(this) == "tiny") TinyVoca.warm(this) } catch (e: Throwable) {} }, 3500)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf(); return START_NOT_STICKY
        }
        when (intent?.action) {
            ACT_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACT_RELOAD -> { rebuildChibi() }
            ACT_WAKE -> { endWake(); scheduleWake(300) }
            ACT_CALL -> { ensureChibi(); if (hidden) showChibi(); startCall() }
            ACT_HANGUP -> endCall()
            ACT_COVER -> {
                if (intent?.getBooleanExtra("on", false) == true) {
                    coverWas = hidden; covered = true
                    if (!hidden) hideChibi()
                    island?.hide()
                } else {
                    covered = false
                    if (!coverWas) { ensureChibi(); if (hidden) showChibi() }
                    island?.show()
                }
            }
            ACT_TALK -> {
                ensureChibi()
                if (hidden) showChibi()
                if (!panelOpen) openPanel()
                main.postDelayed({ if (!listeningNow()) startListening() }, 500)
            }
            ACT_SHOW -> { ensureChibi(); if (hidden) showChibi(); greetNow() }
            ACT_ASK -> {
                ensureChibi(); if (hidden) showChibi()
                val t = intent?.getStringExtra("text") ?: ""
                if (t.isNotBlank()) {
                    if (!panelOpen) openPanel()
                    val vurl = Watch.videoUrl(t)
                    val q = if (vurl != null) "Watch this with me and react: $vurl (call the watch_video tool first, then tell me what it is about in your own words, like we watched it together)"
                    else if (t.length < 60) "Explain this simply (translate it to English if it is in another language): $t"
                    else "Summarize this in a few short points: $t"
                    sendUserText(q, false)
                }
            }
            ACT_ATTACH -> {
                ensureChibi(); if (hidden) showChibi()
                if (!panelOpen) openPanel()
                val ai = intent!!
                val doSendNow = ai.getBooleanExtra("send", false)
                val cap = ai.getStringExtra("caption") ?: ""
                Thread {
                    val atts = Attach.fromIntent(this, ai)
                    Attach.loadThumbs(atts)
                    main.post {
                        if (doSendNow && atts.isNotEmpty()) sendUserText(cap, false, atts)
                        else { pending.addAll(atts); refreshPending(); input?.requestFocus() }
                    }
                }.start()
            }
            ACT_SAY -> {
                ensureChibi(); if (hidden) showChibi()
                val t = intent?.getStringExtra("text") ?: ""
                if (t.isNotBlank()) { addMsg(t, false, null); say(t, "happy", spoken = true) }
            }
            ACT_TOGGLE -> {
                ensureChibi()
                if (hidden) showChibi() else hideChibi()
            }
            ACT_BROWSER -> { ensureChibi(); showBrowserFloat() }
            ACT_SUMMON -> {
                ensureChibi()
                if (hidden) showChibi()
                if (!panelOpen) openPanel()
            }
            else -> { ensureChibi(); if (hidden) showChibi() }
        }
        scheduleWake(1500)
        return START_STICKY
    }

    override fun onDestroy() {
        dead = true
        ChatBus.post = null
        ChatBus.ask = null
        running = false
        Call.stop()
        Ears.stopAll()
        endWake()
        AgentBrowser.onUse = null
        Agent.approver = null
        ChatStore.removeListener(chatListener)
        hideBrowserFloat()
        main.removeCallbacksAndMessages(null)
        stopListening()
        try { tts?.shutdown() } catch (ex: Exception) {}
        try { unregisterReceiver(powerRx) } catch (ex: Exception) {}
        closeRadial()
        dock?.destroy(); dock = null
        main.removeCallbacks(crewTick); try { crew?.destroy() } catch (e: Throwable) {}; crew = null
        island?.destroy(); island = null
        safeRemove(panel); safeRemove(bubble); safeRemove(chibi)
        chibi = null; attached = false; bubble = null; bubbleAttached = false; panelAttached = false; panelOpen = false
        super.onDestroy()
    }

    /** Blocks the agent thread until the user taps Allow or Deny (90 s timeout counts as Deny). */
    @Volatile private var apLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var apCard: View? = null

    private fun cancelApproval() {
        val l = apLatch; val cd = apCard
        apLatch = null; apCard = null
        main.post { if (cd != null) try { wm.removeView(cd) } catch (ex: Exception) {} }
        l?.countDown()
    }

    private fun requestApproval(what: String): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        val latch = java.util.concurrent.CountDownLatch(1)
        var allowed = false
        var card: LinearLayout? = null
        apLatch = latch
        main.post {
            try {
                val c = LinearLayout(this)
                c.orientation = LinearLayout.VERTICAL
                c.setPadding(dp(12), dp(9), dp(12), dp(10))
                c.background = liquid(Theme.panelBg, 16, Theme.alpha(Theme.ac, 0x99))
                val t = TextView(this)
                val h = TextView(this)
                h.text = "Nana asks"
                h.setTextColor(Theme.ac)
                h.textSize = 11f
                h.typeface = Typeface.DEFAULT_BOLD
                c.addView(h)
                t.text = what
                t.setTextColor(0xFFF2F3F5.toInt())
                t.textSize = 13.5f
                t.setPadding(0, dp(3), 0, 0)
                c.addView(t)
                val row = LinearLayout(this)
                row.orientation = LinearLayout.HORIZONTAL
                row.setPadding(0, dp(12), 0, 0)
                fun btn(label: String, bg: Int, fg: Int, ok: Boolean) {
                    val b = TextView(this)
                    b.text = label
                    b.gravity = Gravity.CENTER
                    b.setTextColor(fg)
                    b.typeface = Typeface.DEFAULT_BOLD
                    b.textSize = 13f
                    b.background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(10).toFloat() }
                    b.setOnClickListener {
                        allowed = ok
                        try { wm.removeView(c) } catch (ex: Exception) {}
                        card = null
                        latch.countDown()
                    }
                    val lpb = LinearLayout.LayoutParams(0, dp(34), 1f)
                    lpb.setMargins(dp(3), 0, dp(3), 0)
                    row.addView(b, lpb)
                }
                btn("Deny", 0x33FFFFFF, 0xFFF2F3F5.toInt(), false)
                btn("Allow", Theme.ac, Theme.onAc, true)
                c.addView(row)
                val (sw, sh) = screen()
                val l = WindowManager.LayoutParams(
                    dp(230), WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT
                )
                l.gravity = Gravity.TOP or Gravity.END
                l.x = dp(10)
                l.y = (sh * 0.36f).toInt()
                wm.addView(c, l)
                card = c
                apCard = c
            } catch (ex: Exception) { latch.countDown() }
        }
        val got = latch.await(90, java.util.concurrent.TimeUnit.SECONDS)
        if (!got) { main.post { card?.let { try { wm.removeView(it) } catch (ex: Exception) {} } } }
        return got && allowed
    }

    private fun safeRemove(v: View?) {
        if (v == null) return
        try { wm.removeView(v) } catch (ex: Exception) {}
    }

    // ------------------------------------------------------------ floating browser

    private var bfCard: LinearLayout? = null
    private var bfLp: WindowManager.LayoutParams? = null
    private var bfHolder: FrameLayout? = null
    private var bfBig = false
    private var bfFocusable = false

    private fun bfFlags(focusable: Boolean): Int {
        var f = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!focusable) f = f or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        return f
    }

    private fun setBfFocusable(f: Boolean) {
        val card = bfCard ?: return
        val l = bfLp ?: return
        if (bfFocusable == f) return
        bfFocusable = f
        l.flags = bfFlags(f)
        try { wm.updateViewLayout(card, l) } catch (ex: Exception) {}
    }

    /** Nana's browser as a small floating window above every app, the keyboard and the chat. */
    private fun showBrowserFloat() {
        if (bfCard != null) return
        if (!Settings.canDrawOverlays(this)) return
        val (sw, sh) = screen()
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = GradientDrawable().apply {
            setColor(Theme.panelBg); cornerRadius = dp(20).toFloat(); setStroke(dp(2), Theme.ac)
        }
        card.clipToOutline = true
        card.elevation = dp(8).toFloat()
        fun chip(t: String): TextView = TextView(this).apply {
            text = t; setTextColor(0xFFF2F3F5.toInt()); textSize = 15f; gravity = Gravity.CENTER
            background = GradientDrawable().apply { setColor(0x26FFFFFF); cornerRadius = dp(14).toFloat() }
            minWidth = dp(30); minHeight = dp(28); setPadding(dp(8), 0, dp(8), 0)
        }
        fun pillLp() = LinearLayout.LayoutParams(0, dp(28), 1f).apply { marginStart = dp(6); marginEnd = dp(6) }
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(10), dp(6), dp(8), dp(4))
        val dot = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Theme.ac) } }
        bar.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(4) })
        val back = chip("‹")
        back.textSize = 18f
        back.setOnClickListener { if (AgentBrowser.canGoBack()) AgentBrowser.goBackUi() }
        bar.addView(back)
        val pill = TextView(this).apply {
            text = "Nana's browser"; setTextColor(0xFFF2F3F5.toInt()); textSize = 12f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply { setColor(0x1AFFFFFF); cornerRadius = dp(14).toFloat() }
        }
        bar.addView(pill, pillLp())
        val size = chip("⤢")
        size.setOnClickListener { toggleBfSize() }
        bar.addView(size)
        val close = chip("✕")
        close.setOnClickListener { hideBrowserFloat() }
        bar.addView(close, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) })
        card.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val prog = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        prog.max = 100
        prog.progressTintList = android.content.res.ColorStateList.valueOf(Theme.ac)
        prog.visibility = View.INVISIBLE
        card.addView(prog, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2)))
        val holder = FrameLayout(this)
        card.addView(holder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val grip = FrameLayout(this)
        grip.addView(View(this).apply { background = GradientDrawable().apply { setColor(0x66FFFFFF); cornerRadius = dp(2).toFloat() } }, FrameLayout.LayoutParams(dp(40), dp(4), Gravity.CENTER))
        card.addView(grip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(16)))
        val w = minOf((sw * 0.8f).toInt(), dp(330))
        val h = (sh * 0.30f).toInt().coerceAtLeast(dp(200))
        val l = overlayLp(w, h, bfFlags(false))
        l.x = (sw - w) / 2
        l.y = dp(56)
        bfLp = l; bfCard = card; bfHolder = holder; bfBig = false; bfFocusable = false
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0
        bar.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = l.x; sy = l.y; setBfFocusable(false) }
                MotionEvent.ACTION_MOVE -> {
                    l.x = sx + (e.rawX - dx).toInt(); l.y = sy + (e.rawY - dy).toInt()
                    try { wm.updateViewLayout(card, l) } catch (ex: Exception) {}
                }
            }
            true
        }
        var gx = 0f; var gy = 0f; var gw = 0; var gh = 0
        grip.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { gx = e.rawX; gy = e.rawY; gw = l.width; gh = l.height; setBfFocusable(false) }
                MotionEvent.ACTION_MOVE -> {
                    l.width = (gw + (e.rawX - gx).toInt()).coerceIn(dp(220), (sw * 0.96f).toInt())
                    l.height = (gh + (e.rawY - gy).toInt()).coerceIn(dp(160), (sh * 0.85f).toInt())
                    try { wm.updateViewLayout(card, l) } catch (ex: Exception) {}
                }
            }
            true
        }
        pill.setOnClickListener {
            val et = EditText(this)
            et.setSingleLine(); et.setTextColor(0xFFF2F3F5.toInt()); et.textSize = 12f
            et.hint = "Search or type a link"; et.setHintTextColor(0x88F2F3F5.toInt())
            et.imeOptions = EditorInfo.IME_ACTION_GO; et.setPadding(dp(10), 0, dp(10), 0)
            et.background = GradientDrawable().apply { setColor(0x33FFFFFF); cornerRadius = dp(14).toFloat() }
            val at = bar.indexOfChild(pill)
            bar.removeView(pill)
            bar.addView(et, at, pillLp())
            setBfFocusable(true)
            et.requestFocus()
            et.postDelayed({ (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(et, 0) }, 150)
            et.setOnEditorActionListener { _, _, _ ->
                val s = et.text.toString().trim()
                if (s.isNotEmpty()) {
                    val u = when {
                        s.startsWith("http://") || s.startsWith("https://") -> s
                        s.contains(" ") || !s.contains(".") -> "https://duckduckgo.com/?q=" + android.net.Uri.encode(s)
                        else -> "https://" + s
                    }
                    AgentBrowser.loadUrl(this@CompanionService, u)
                }
                bar.removeView(et)
                bar.addView(pill, at, pillLp())
                true
            }
        }
        AgentBrowser.onTitle = { t, u -> pill.text = if (t.isNotBlank()) t else (android.net.Uri.parse(u).host ?: u) }
        AgentBrowser.onProgress = { p -> prog.progress = p; prog.visibility = if (p in 1..99) View.VISIBLE else View.INVISIBLE }
        val web = AgentBrowser.view(this)
        (web.parent as? android.view.ViewGroup)?.removeView(web)
        holder.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        try { val tt = web.title; if (!tt.isNullOrBlank()) pill.text = tt } catch (ex: Exception) {}
        // touching the page lets the keyboard work for it
        web.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) setBfFocusable(true)
            false
        }
        try { wm.addView(card, l) } catch (ex: Exception) { bfCard = null; bfHolder = null }
    }

    private fun toggleBfSize() {
        val l = bfLp ?: return
        val card = bfCard ?: return
        val (sw, sh) = screen()
        bfBig = !bfBig
        if (bfBig) { l.width = (sw * 0.96f).toInt(); l.height = (sh * 0.62f).toInt() }
        else { l.width = minOf((sw * 0.8f).toInt(), dp(330)); l.height = (sh * 0.30f).toInt().coerceAtLeast(dp(200)) }
        l.x = (sw - l.width) / 2
        try { wm.updateViewLayout(card, l) } catch (ex: Exception) {}
    }

    private fun hideBrowserFloat() {
        val card = bfCard ?: return
        AgentBrowser.onTitle = null; AgentBrowser.onProgress = null
        try { bfHolder?.removeAllViews() } catch (ex: Exception) {}
        try { wm.removeView(card) } catch (ex: Exception) {}
        bfCard = null; bfHolder = null
        AgentBrowser.release(this)
    }

    // ------------------------------------------------------------ notification

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        try { nm.deleteNotificationChannel("chibi_channel") } catch (ex: Exception) {}
        nm.createNotificationChannel(
            NotificationChannel(CH, "Nana companion", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun actionPi(code: Int, action: String): PendingIntent =
        PendingIntent.getForegroundService(
            this, code, Intent(this, CompanionService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        fun act(label: String, pi: PendingIntent) =
            Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_tile), label, pi).build()
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("${cfg.persona.name} is on your phone")
            .setContentText(if (Call.active) "On a call - " + Call.state else if (hidden) "Hidden - tap Show to bring her back" else "Tap her to chat")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(if (Call.active) act("Hang up", actionPi(4, ACT_HANGUP)) else act("Call", actionPi(1, ACT_CALL)))
            .addAction(act(if (hidden) "Show" else "Hide", actionPi(2, ACT_TOGGLE)))
            .addAction(act("Stop", actionPi(3, ACT_STOP)))
            .build()
    }

    private fun startFg() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NID, n, type)
        } else {
            startForeground(NID, n)
        }
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(NID, buildNotification())
    }

    // ------------------------------------------------------------ chibi window

    private fun ensureChibi() {
        if (chibi != null) return
        cfg = ConfigStore.load(this)
        val c = ChibiView(this)
        c.pixel = cfg.persona.style != "smooth"
        val w = dp((cfg.persona.size * 1.25f).toInt())
        val h = dp((cfg.persona.size * 1.45f).toInt())
        lp = overlayLp(
            w, h,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        )
        val (sw, sh) = screen()
        val st = getSharedPreferences("chibi_state", MODE_PRIVATE)
        lp.x = st.getInt("x", sw - w - dp(16))
        lp.y = sh - h
        clampPos()
        c.setOnTouchListener { _, e -> onChibiTouch(e) }
        chibi = c
        attachChibi()
        val now = SystemClock.uptimeMillis()
        lastStep = now
        lastInteract = now
        nextDecision = now + 2500
        nextIdleChat = now + 40_000
        nextAiChat = now + cfg.persona.aiChatterMin * 60_000L
        main.removeCallbacks(tick)
        main.post(tick)
        main.postDelayed({ say("Hi ${cfg.persona.userName}! Tap me anytime~", "happy") }, 1300)
        refreshNotification()
    }

    private fun attachChibi() {
        val c = chibi ?: return
        if (attached) return
        try { wm.addView(c, lp); attached = true; shownAt = SystemClock.uptimeMillis() } catch (ex: Exception) {}
    }

    private fun detachChibi() {
        val c = chibi ?: return
        if (!attached) return
        try { wm.removeView(c) } catch (ex: Exception) {}
        attached = false
    }

    private fun rebuildChibi() {
        closePanel()
        hideBubble()
        detachChibi()
        chibi?.release()
        chibi = null
        hidden = false
        panel = null
        ensureChibi()
    }

    private fun hideChibi() {
        hidden = true
        closePanel(); hideBubble(); detachChibi()
        refreshNotification()
    }

    private fun showChibi() {
        hidden = false
        attachChibi()
        refreshNotification()
    }

    private var falling = false
    private var lastTapAt = 0L
    private var kbUp = false
    private var kbSavedX = 0
    private var kbTop = 0
    private var kbCheckAt = 0L

    private fun setTouchable(t: Boolean) {
        lp.flags = if (t) lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        updateChibiPos()
    }
    private var fallV = 0f

    private fun floorY(): Int = (screen().second - lp.height).coerceAtLeast(0)

    private fun startFall() {
        if (panelOpen || lp.y >= floorY()) { falling = false; return }
        falling = true; fallV = 0f
        chibi?.action = "drag"
    }

    private fun clampPos() {
        val (sw, sh) = screen()
        lp.x = lp.x.coerceIn(-dp(10), (sw - lp.width + dp(10)).coerceAtLeast(0))
        lp.y = lp.y.coerceIn(0, (sh - lp.height).coerceAtLeast(0))
    }

    private fun updateChibiPos() {
        val c = chibi ?: return
        if (!attached) return
        try { wm.updateViewLayout(c, lp) } catch (ex: Exception) {}
        positionBubble()
    }

    private fun onChibiTouch(e: MotionEvent): Boolean {
        val c = chibi ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (radialOpen) { closeRadial(); longFired = true; moved = false; return true }
                downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y
                moved = false; longFired = false
                main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                wake()
            }
            MotionEvent.ACTION_MOVE -> {
                if (radialOpen && longFired) { radial?.feed(e.rawX, e.rawY, false); return true }
                // chat open: she stays on top of the chat and cannot be dragged away
                if (panelOpen && !radialOpen) return true
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                if (!moved && hypot(dx, dy) > ViewConfiguration.get(this).scaledTouchSlop) {
                    moved = true; dragging = true
                    main.removeCallbacks(longPress)
                    c.action = "drag"
                }
                if (moved) {
                    lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                    clampPos(); updateChibiPos()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(longPress)
                if (radialOpen && longFired) {
                    if (e.actionMasked == MotionEvent.ACTION_UP) radial?.feed(e.rawX, e.rawY, true) else radial?.cancel()
                    return true
                }
                if (moved) {
                    dragging = false
                    c.action = "idle"
                    nextDecision = SystemClock.uptimeMillis() + 2500
                    startFall()
                    getSharedPreferences("chibi_state", MODE_PRIVATE).edit()
                        .putInt("x", lp.x).apply()
                } else if (e.actionMasked == MotionEvent.ACTION_UP && !longFired) {
                    if (panelOpen) closePanel() else {
                        val nowT = SystemClock.uptimeMillis()
                        lastTapAt = nowT; val (pm, pt) = Persona.pokeLine(); say(pt, pm); chibi?.poke()
                    }
                }
            }
        }
        return true
    }

    private val longPress = Runnable {
        if (!moved && !kbUp) {
            longFired = true
            openRadial()
        }
    }

    private fun toggleTorch() {
        try {
            val cm = getSystemService(android.hardware.camera2.CameraManager::class.java)
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return
            torchOn = !torchOn
            cm.setTorchMode(id, torchOn)
            say(if (torchOn) "Torch on!" else "Torch off", "happy")
        } catch (ex: Exception) { say("Couldn't use the torch", "neutral") }
    }

    private fun openRadial() {
        Theme.load(this)
        if (radialOpen) return
        val items = listOf(
            RadialMenu.Item("chat", "Chat", R.drawable.ni_chat),
            RadialMenu.Item("talk", "Talk", R.drawable.ni_mic),
            RadialMenu.Item("screen", "My screen", R.drawable.ni_eye),
            RadialMenu.Item("notifs", "Notifications", R.drawable.ni_bell),
            RadialMenu.Item("remind", "Remind me", R.drawable.ni_alarm),
            RadialMenu.Item("torch", "Torch", R.drawable.ni_torch),
            RadialMenu.Item("browser", "Browser", R.drawable.ni_globe),
            RadialMenu.Item("settings", "Settings", R.drawable.ni_settings),
            RadialMenu.Item("hide", "Hide Nana", R.drawable.ni_hide),
            RadialMenu.Item("stop", "Stop task", R.drawable.ni_stop)
        )
        val rm = RadialMenu(this)
        rm.items = items
        rm.onClose = { closeRadial() }
        rm.onLook = { nx, ny -> chibi?.lookAt(nx, ny) }
        rm.onPick = { it2 ->
            when (it2.id) {
                "chat" -> openPanel()
                "talk" -> { openPanel(); main.postDelayed({ if (!listeningNow()) startListening() }, 500) }
                "screen" -> { openPanel(); sendUserText("What's on my screen right now?", false) }
                "notifs" -> { openPanel(); sendUserText("Read my recent notifications", false) }
                "remind" -> { openPanel(); fill("Remind me in 30 minutes to ") }
                "torch" -> toggleTorch()
                "browser" -> showBrowserFloat()
                "settings" -> startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "hide" -> hideChibi()
                "stop" -> {
                    Agent.stop(); cancelApproval()
                    endTyping(false)
                    say("Stopped.", "neutral")
                }
            }
        }
        val l = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        l.gravity = Gravity.TOP or Gravity.START
        try { wm.addView(rm, l) } catch (ex: Exception) { longFired = false; return }
        val loc = IntArray(2)
        chibi?.getLocationOnScreen(loc)
        rm.open(loc[0] + lp.width / 2f, loc[1] + lp.height * 0.45f)
        radial = rm
        radialOpen = true
        hideBubble()
        chibi?.mood = "neutral"       // eyes open (smile/wave expressions close them)
        chibi?.action = "look"
        chibi?.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
    }

    private fun closeRadial() {
        val r = radial
        radial = null
        radialOpen = false
        if (r != null) { try { wm.removeView(r) } catch (ex: Exception) {} }
        if (chibi?.action == "look") chibi?.action = "idle"
        nextDecision = SystemClock.uptimeMillis() + 2000
    }

    private fun wake() {
        lastInteract = SystemClock.uptimeMillis()
        val c = chibi ?: return
        if (c.action == "sleep") c.action = "idle"
    }

    // ------------------------------------------------------------ behaviour loop

    private val tick = object : Runnable {
        override fun run() {
            try { step() } catch (ex: Exception) {}
            main.postDelayed(this, if (hidden || !attached) 250L else 33L)
        }
    }

    private fun step() {
        val c = chibi ?: return
        c.thinking = typing != null
        if (hidden || !attached) return
        val now = SystemClock.uptimeMillis()
        val dt = (now - lastStep).coerceIn(0, 100) / 1000f
        lastStep = now

        if (talkUntil in 1..now) { c.talking = false; talkUntil = 0 }
        if (moodResetAt in 1..now) { c.mood = "neutral"; moodResetAt = 0 }
        if (dragging || panelOpen || radialOpen) return

        if (now >= nextWatchAt) { nextWatchAt = now + 8000; watchAlongTick() }

        if (now >= kbCheckAt) {
            kbCheckAt = now + 300
            val top = if (Agent.kbAside(this)) NanaAccess.inst?.imeTop() else null
            if (top != null) {
                kbTop = top
                if (!kbUp) {
                    kbUp = true; kbSavedX = lp.x; falling = false
                    hideBubble(); setTouchable(false); c.action = "idle"
                    c.animate().alpha(0.35f).setDuration(250).start()
                }
            } else if (kbUp) {
                kbUp = false
                setTouchable(true)
                c.animate().alpha(1f).setDuration(250).start()
                lp.x = kbSavedX
                fx = lp.x.toFloat(); fy = lp.y.toFloat()
                startFall()
            }
        }
        if (kbUp) {
            // keyboard is open: slide to the right edge, standing on the keyboard, and ignore touches
            val (sw, _) = screen()
            // only a see-through sliver peeks in from the right edge so she does not cover the send button or the text
            val tx2 = sw - (lp.width * 0.42f).toInt()
            val ty2 = (kbTop - (lp.height * 0.88f).toInt()).coerceAtLeast(0)
            lp.x += ((tx2 - lp.x) * 0.25f).toInt()
            lp.y += ((ty2 - lp.y) * 0.25f).toInt()
            fx = lp.x.toFloat(); fy = lp.y.toFloat()
            updateChibiPos()
            return
        }

        if (falling) {
            fallV += dp(2600) * dt
            val floor = floorY()
            var ny = lp.y + fallV * dt
            if (ny >= floor) {
                if (fallV > dp(450)) { fallV = -fallV * 0.28f; ny = floor.toFloat() }
                else { falling = false; ny = floor.toFloat(); c.action = "idle"; nextDecision = now + 1500 }
            }
            lp.y = ny.toInt(); fx = lp.x.toFloat(); fy = lp.y.toFloat()
            updateChibiPos()
            return
        }

        if (ventStart != 0L) {
            updateVent(now, c)
            return
        }
        if (c.action == "walk" || c.action == "run") {
            val speed = dp(if (c.action == "run") 170 else 75) * dt
            val dx = tx - fx
            val dy = ty - fy
            val dist = kotlin.math.hypot(dx, dy)
            if (dist > dp(3)) {
                val ang = Math.toDegrees(kotlin.math.atan2(dx.toDouble(), dy.toDouble())).toFloat()
                val a = kotlin.math.abs(ang)
                val sg = if (ang > 0) 1f else -1f
                c.yaw = if (a <= 90f) ang * (55f / 90f) else sg * (55f + (a - 90f) * (125f / 90f))
                if (kotlin.math.abs(dx) > dp(2)) c.facingRight = dx > 0
            }
            if (dist <= speed + 1f) {
                fx = tx; fy = ty
                c.action = "idle"; c.yaw = 0f
                nextDecision = now + Random.nextLong(600, 2200)
            } else {
                fx += dx / dist * speed; fy += dy / dist * speed
            }
            lp.x = fx.toInt(); lp.y = fy.toInt()
            updateChibiPos()
        }
        if (now >= nextDecision) decide(now, c)

        if (cfg.persona.idleChatter && now >= nextIdleChat && !panelOpen && c.action != "sleep") {
            val (m, t) = Persona.idleLine()
            say(t, m)
            nextIdleChat = now + Random.nextLong(70_000, 160_000)
        }
        if (cfg.persona.aiChatterMin > 0 && now >= nextAiChat && !panelOpen) {
            nextAiChat = now + cfg.persona.aiChatterMin * 60_000L
            aiChatter()
        }
    }

    private fun randomSpot(): Pair<Float, Float> {
        val (sw, sh) = screen()
        val minX = -dp(10).toFloat()
        val maxX = (sw - lp.width + dp(10)).coerceAtLeast(-dp(10)).toFloat()
        val minY = (sh - lp.height).coerceAtLeast(0).toFloat()
        val maxY = minY
        val r = Random.nextFloat()
        return when {
            r < 0.3f -> (if (Random.nextBoolean()) minX else maxX) to (if (Random.nextBoolean()) minY else maxY)
            r < 0.5f -> (if (Random.nextBoolean()) minX else maxX) to (minY + Random.nextFloat() * (maxY - minY))
            r < 0.65f -> (minX + Random.nextFloat() * (maxX - minX)) to (if (Random.nextBoolean()) minY else maxY)
            else -> (minX + Random.nextFloat() * (maxX - minX)) to (minY + Random.nextFloat() * (maxY - minY))
        }
    }

    private fun easeOutBack(x: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val t = x - 1f
        return 1f + c3 * t * t * t + c1 * t * t
    }

    private fun startVent(now: Long, c: ChibiView) {
        val (sw, sh) = screen()
        val minX = -dp(10)
        val maxX = (sw - lp.width + dp(10)).coerceAtLeast(minX)
        val maxY = (sh - lp.height).coerceAtLeast(0)
        ventX = Random.nextInt(minX, maxX + 1)
        ventY = maxY
        ventMoved = false
        ventStart = now
        c.action = "vent"
        hideBubble()
    }

    private fun updateVent(now: Long, c: ChibiView) {
        val t = (now - ventStart).toInt()
        val h = c.height.toFloat().coerceAtLeast(1f)
        val hop = h * 0.05f
        c.vsx = 1f; c.vsy = 1f
        when {
            t < 300 -> { c.vopen = t / 300f; c.vdy = 0f; c.vsy = 1f - 0.08f * (t / 300f) }
            t < 500 -> { c.vopen = 1f; c.vdy = -hop * kotlin.math.sin(Math.PI.toFloat() * (t - 300) / 200f) }
            t < 900 -> { val k = (t - 500) / 400f; c.vopen = 1f; c.vdy = h * 1.1f * k * k }
            t < 1150 -> { c.vopen = 1f - (t - 900) / 250f; c.vdy = h * 1.1f }
            t < 1450 -> {
                c.vdy = h * 1.1f
                if (!ventMoved) {
                    ventMoved = true
                    c.vopen = 0f
                    lp.x = ventX; lp.y = ventY
                    fx = lp.x.toFloat(); fy = lp.y.toFloat()
                    updateChibiPos()
                }
                if (t >= 1200) c.vopen = ((t - 1200) / 250f).coerceAtMost(1f)
            }
            t < 1850 -> { val k = (t - 1450) / 400f; c.vopen = 1f; c.vdy = h * 1.1f * (1f - (1f - (1f - k) * (1f - k))) }
            t < 2150 -> { c.vopen = 1f; c.vdy = -hop * kotlin.math.sin(Math.PI.toFloat() * (t - 1850) / 300f) }
            t < 2450 -> { c.vopen = 1f - (t - 2150) / 300f; c.vdy = 0f }
            else -> {
                c.vopen = 0f; c.vdy = 0f; c.action = "idle"; ventStart = 0L
                nextDecision = now + 1200
            }
        }
        c.invalidate()
    }

    private fun decide(now: Long, c: ChibiView) {
        c.pixel = cfg.persona.style != "smooth"
        val r = Random.nextFloat()
        var dur = Random.nextLong(2500, 5500)
        val walking = cfg.persona.walking
        when {
            !walking && r < 0.7f -> c.action = "idle"
            r < 0.10f -> c.action = "idle"
            r < 0.58f -> {
                val (x, y) = randomSpot()
                tx = x; ty = y
                fx = lp.x.toFloat(); fy = lp.y.toFloat()
                val far = kotlin.math.hypot(tx - fx, ty - fy) > screen().first * 0.6f
                c.action = if (far) "run" else "walk"
                dur = 20_000
            }
            r < 0.68f -> { c.action = "sit"; dur = Random.nextLong(4000, 9000) }
            r < 0.76f -> { c.action = "wave"; dur = 2200 }
            r < 0.86f -> {
                c.action = "sus"; dur = Random.nextLong(3000, 5000)
                if (Random.nextBoolean()) say("Hm? What was that?", "neutral")
            }
            r < 0.93f -> { c.action = "sit"; dur = Random.nextLong(3000, 6000) }
            else -> {
                if (now - lastInteract > 90_000) { c.action = "sleep"; dur = Random.nextLong(12_000, 25_000) }
                else c.action = "idle"
            }
        }
        nextDecision = now + dur
    }

    // ------------------------------------------------------------ speech bubble

    private fun say(text: String, mood: String, spoken: Boolean = false) {
        val c = chibi ?: return
        if (dead) return
        val ms = (1800 + text.length * 55L).coerceAtMost(9000)
        val now = SystemClock.uptimeMillis()
        c.mood = if (mood in Persona.MOODS) mood else "neutral"
        c.talking = true
        talkUntil = now + (ms * 0.8).toLong()
        moodResetAt = now + ms + 3000
        if (spoken) speak(text)
        if (!panelOpen && attached) {
            // the bubble waits until she is on screen, so it never appears before her
            if (c.isAttachedToWindow && c.height > 0 && SystemClock.uptimeMillis() - shownAt > 500) showBubble(text, ms)
            else main.postDelayed({
                if (!dead && chibi === c && !panelOpen && attached && c.isAttachedToWindow && c.height > 0) showBubble(text, ms)
            }, 650)
        }
    }

    private fun showBubble(text: String, ms: Long) {
        if (dead) return
        var b = bubble
        if (b == null) {
            b = TextView(this).apply {
                textSize = 14f
                setTextColor(0xFF0E2A2B.toInt())
                setPadding(dp(12), dp(8), dp(12), dp(8))
                maxWidth = dp(230)
                background = GradientDrawable().apply {
                    setColor(0xFFFFFFFF.toInt()); cornerRadius = dp(16).toFloat()
                    setStroke(dp(2), Theme.ac)
                }
            }
            bubble = b
            bubbleLp = overlayLp(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            )
        }
        b.text = text
        positionBubble()
        if (!bubbleAttached) {
            try { wm.addView(b, bubbleLp); bubbleAttached = true } catch (ex: Exception) {}
        }
        main.removeCallbacks(hideBubbleRun)
        main.postDelayed(hideBubbleRun, ms)
    }

    private val hideBubbleRun = Runnable { hideBubble() }

    private fun hideBubble() {
        main.removeCallbacks(hideBubbleRun)
        val b = bubble ?: return
        if (bubbleAttached) { try { wm.removeView(b) } catch (ex: Exception) {}; bubbleAttached = false }
    }

    private fun positionBubble() {
        val b = bubble ?: return
        val l = bubbleLp ?: return
        if (!bubbleAttached && b.text.isNullOrEmpty()) return
        b.measure(
            View.MeasureSpec.makeMeasureSpec(dp(230), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val (sw, _) = screen()
        val w = b.measuredWidth
        val h = b.measuredHeight
        l.x = (lp.x + lp.width / 2 - w / 2).coerceIn(dp(4), (sw - w - dp(4)).coerceAtLeast(dp(4)))
        l.y = if (lp.y - h + dp(10) >= 0) lp.y - h + dp(10) else lp.y + lp.height - dp(10)
        if (bubbleAttached) { try { wm.updateViewLayout(b, l) } catch (ex: Exception) {} }
    }

    // ------------------------------------------------------------ chat panel

    private fun tvBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 20f; setTextColor(0xFFFFFFFF.toInt())
        setPadding(dp(10), dp(6), dp(10), dp(6)); setOnClickListener { onClick() }
    }

    private var sendBtn: android.widget.ImageView? = null
    private var subtitle: TextView? = null
    private var orbV: OrbView? = null

    /** Liquid-glass surface: translucent base, bright top-left specular sheen and a light rim. */
    private fun liquid(base: Int, r: Int, stroke: Int = 0x38FFFFFF): android.graphics.drawable.Drawable {
        val rr = dp(r).toFloat()
        val a = GradientDrawable().apply { setColor(base); cornerRadius = rr; setStroke(dp(1), stroke) }
        val spec = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0x30FFFFFF, 0x0CFFFFFF, 0x00FFFFFF, 0x14FFFFFF)).apply { cornerRadius = rr }
        return android.graphics.drawable.LayerDrawable(arrayOf(a, spec))
    }

    private fun glass(fill: Int, stroke: Int, r: Int) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(r).toFloat(); setStroke(dp(1), stroke)
    }

    private fun iconBtn(res: Int, fill: Int, tint: Int = 0xFFFFFFFF.toInt(), onClick: () -> Unit) = android.widget.ImageView(this).apply {
        setImageResource(res); setColorFilter(tint)
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        val pd = dp(10); setPadding(pd, pd, pd, pd)
        background = glass(fill, 0x33FFFFFF, 21)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { leftMargin = dp(6) }
    }

    private fun endTyping(ok: Boolean, status: String = "stopped") {
        val t = typing; typing = null
        if (t is Timeline) {
            if (t.stepCount() > 0) t.finish(if (ok) "done" else status) else listCol?.removeView(t)
        } else if (t != null) listCol?.removeView(t)
        foreignRun = false
        ChatStore.endRun(if (ok) "done" else status)
        refreshBusy()
    }

    private fun refreshBusy() {
        val busy = typing != null
        subtitle?.text = if (busy) "working on it..." else "online"
        subtitle?.setTextColor(if (busy) Theme.ac else Theme.ac2)
        orbV?.ink = Theme.ac
        beamRow?.ink = Theme.ac
        beamRow?.active = busy || (input?.hasFocus() == true)
        orbV?.visibility = if (busy) View.VISIBLE else View.GONE
        val empty = (input?.text?.toString()?.trim() ?: "").isEmpty() && pending.isEmpty()
        sendBtn?.setImageResource(if (busy && empty) R.drawable.ni_stop else R.drawable.ni_send)
    }

    private fun md(s: String): CharSequence = Md.render(s) { u -> openUrl(u) }

    private fun openUrl(u: String) {
        if (u.startsWith(Rich.ASK)) {
            val term = android.net.Uri.decode(u.removePrefix(Rich.ASK))
            if (term.isNotBlank()) sendUserText("Tell me more about: " + term, false)
            return
        }
        if (u.startsWith(com.sahil.chibi.plugins.PluginManager.SETTINGS_LINK)) {
            try { startActivity(Intent(this, MainActivity::class.java).putExtra("open_plugins", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); closePanel() } catch (ex: Exception) {}
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            closePanel()
        } catch (ex: Exception) {}
    }

    private fun copyText(s: String) {
        try {
            (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("Nana", s))
            android.widget.Toast.makeText(this, "Copied", android.widget.Toast.LENGTH_SHORT).show()
        } catch (ex: Exception) {}
    }

    private fun shareText(s: String) {
        try {
            val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s)
            startActivity(Intent.createChooser(i, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            closePanel()
        } catch (ex: Exception) {}
    }

    private fun pickAttach(mode: String) {
        try {
            startActivity(Intent(this, when (mode) { "camera" -> CameraActivity::class.java; "gallery" -> GalleryActivity::class.java; else -> AttachActivity::class.java }).putExtra("mode", mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            closePanel()
        } catch (ex: Exception) {
            addMsg("Could not open the picker: " + (ex.message ?: ""), false, null)
        }
    }

    private fun refreshPending() {
        val s = strip ?: return
        s.removeAllViews()
        for (a in pending.toList()) {
            s.addView(TextView(this).apply {
                text = (if (a.isImage) "" else "\uD83D\uDCCE ") + a.name.take(18) + "  \u2715"
                textSize = 12f; setTextColor(0xFFF2F3F5.toInt()); gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(5), dp(10), dp(5))
                background = glass(0x1FFFFFFF, 0x33FFFFFF, 14)
                val th = a.thumb
                if (th != null) {
                    val d = android.graphics.drawable.BitmapDrawable(resources, th)
                    d.setBounds(0, 0, dp(28), dp(28))
                    setCompoundDrawables(d, null, null, null); compoundDrawablePadding = dp(6)
                }
                setOnClickListener { pending.remove(a); refreshPending() }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
            })
        }
        stripBox?.visibility = if (pending.isEmpty()) View.GONE else View.VISIBLE
        refreshBusy()
    }

    private fun clearChat() {
        ChatStore.clear(this)
        listCol?.removeAllViews()
        chipRow?.visibility = View.VISIBLE
        addMsg("Fresh start! What's up, ${cfg.persona.userName}?", false, null)
    }

    private fun chip(res: Int, label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 12.5f; setTextColor(0xFFF2F3F5.toInt())
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(11), dp(7), dp(13), dp(7))
        background = glass(0x1FFFFFFF, 0x33FFFFFF, 16)
        val d = this@CompanionService.getDrawable(res)?.mutate()
        d?.setTint(Theme.ac2); d?.setBounds(0, 0, dp(15), dp(15))
        setCompoundDrawables(d, null, null, null); compoundDrawablePadding = dp(6)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
    }

    private fun fill(text: String) {
        val et = input ?: return
        et.setText(text); et.setSelection(text.length); et.requestFocus()
    }

    private fun ghostBtn(res: Int, onClick: () -> Unit) = android.widget.ImageView(this).apply {
        setImageResource(res); setColorFilter(0xB3FFFFFF.toInt())
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        val pd = dp(8); setPadding(pd, pd, pd, pd)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
    }

    private fun buildPanel() {
        val root = PanelLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(10), dp(12), dp(12))
        root.background = liquid(Theme.alpha(Theme.panelBg, 0xEC), 28, 0x40FFFFFF)
        root.onBack = { closePanel() }

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(TextView(this).apply {
            text = cfg.persona.name; textSize = 16f; setTextColor(0xFFFFFFFF.toInt()); typeface = Typeface.DEFAULT_BOLD
        })
        val sub = TextView(this).apply { text = "online"; textSize = 11f; setTextColor(Theme.ac2); setPadding(dp(8), dp(2), 0, 0) }
        titleRow.addView(sub)
        val orb = OrbView(this)
        orb.ink = Theme.ac
        orb.visibility = View.GONE
        titleRow.addView(orb, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(6) })
        orbV = orb
        header.addView(titleRow, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(ghostBtn(R.drawable.ni_clear) { clearChat() })
        header.addView(ghostBtn(R.drawable.ni_close) { closePanel() })
        root.addView(header)

        val sc = ScrollView(this)
        sc.isVerticalScrollBarEnabled = false
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, dp(4), dp(4)) }
        sc.addView(col)
        root.addView(sc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val chipScroll = android.widget.HorizontalScrollView(this)
        chipScroll.isHorizontalScrollBarEnabled = false
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chips.addView(chip(R.drawable.ni_eye, "My screen") { sendUserText("What's on my screen right now?", false) })
        chips.addView(chip(R.drawable.ni_bell, "Notifications") { sendUserText("Read my recent notifications", false) })
        chips.addView(chip(R.drawable.ni_alarm, "Remind me") { fill("Remind me in 30 minutes to ") })
        chips.addView(chip(R.drawable.ni_search, "Search web") { fill("Search the web for ") })
        chips.addView(chip(R.drawable.ni_apps, "Open app") { fill("Open ") })
        chips.addView(chip(R.drawable.ni_battery, "Phone status") { sendUserText("What's my battery and the time?", false) })
        chipScroll.addView(chips)
        chipRow = chipScroll
        chipScroll.visibility = if (history.isEmpty()) View.VISIBLE else View.GONE
        root.addView(chipScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); rightMargin = dp(4) })

        val stripScroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; visibility = View.GONE }
        val stripCol = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stripScroll.addView(stripCol)
        root.addView(stripScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); rightMargin = dp(4) })
        val attRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
        attRow.addView(chip(R.drawable.ni_pic, "Gallery") { pickAttach("gallery") })
        attRow.addView(chip(R.drawable.ni_cam, "Camera") { pickAttach("camera") })
        attRow.addView(chip(R.drawable.ni_doc, "File") { pickAttach("file") })
        root.addView(attRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        val clip = ghostBtn(R.drawable.ni_clip) { attRow.visibility = if (attRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        strip = stripCol; stripBox = stripScroll; attachRow = attRow

        val row = BeamRow(this).apply {
            ink = Theme.ac
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(3), dp(4), dp(3))
            background = glass(0x14FFFFFF, 0x26FFFFFF, 26)
        }
        val et = EditText(this).apply {
            hint = "Message Nana"
            setHintTextColor(0x77FFFFFF); setTextColor(0xFFFFFFFF.toInt()); textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 3
            background = null
            setOnFocusChangeListener { _, f -> beamRow?.active = f || typing != null }
            setPadding(0, dp(9), dp(8), dp(9))
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEND) { doSend(false); true } else false
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { refreshBusy() }
            })
        }
        val mic = ghostBtn(R.drawable.ni_mic) { if (!listeningNow()) startListening() else stopListening() }
        val send = iconBtn(R.drawable.ni_send, Theme.ac, Theme.onAc) { if (typing != null && (input?.text?.toString()?.trim() ?: "").isEmpty() && pending.isEmpty()) stopTask() else doSend(false) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { leftMargin = dp(2) }
            background = glass(Theme.ac, 0x00000000, 18)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        row.addView(et, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(clip); row.addView(mic); row.addView(send)
        beamRow = row
        val modelChip = TextView(this).apply {
            textSize = 11.5f; setTextColor(0xCCFFFFFF.toInt())
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = glass(0x14FFFFFF, 0x26FFFFFF, 14)
            fun label() {
                val pv = pickId?.let { id -> cfg.providers.firstOrNull { it.id == id && it.usable() } }
                if (pv == null) pickId = null
                text = "\u25CF " + (pv?.let { it.name } ?: "Auto") + "  \u25BE"
            }
            label()
            setOnClickListener {
                val list = cfg.providers.filter { it.usable() }
                val ids = listOf<String?>(null) + list.map { it.id }
                pickId = ids[(ids.indexOf(pickId) + 1) % ids.size]
                label()
                Toast.makeText(this@CompanionService, if (pickId == null) "Auto: best provider picks" else "Only " + (list.firstOrNull { it.id == pickId }?.name ?: "") + " for next messages", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(modelChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); rightMargin = dp(4) })

        panelV = Theme.version
        panel = root; scroll = sc; listCol = col; input = et; micBtn = mic; sendBtn = send; subtitle = sub
        ChatBus.post = { t, fs -> if (listCol == null) false else { main.post { addMsg(t, false, null, emptyList(), fs) }; true } }
        ChatBus.ask = { t -> main.post { if (!dead) sendUserText(t, false) } }
        val (sw, sh) = screen()
        panelLp = WindowManager.LayoutParams(
            sw - dp(16), (sh * 0.5f).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(8)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= 31) {
                try { flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND; blurBehindRadius = dp(26) } catch (ex: Throwable) {}
            }
        }
        if (history.isEmpty()) addMsg("Hi ${cfg.persona.userName}, what's up?", false, null)
        else ChatStore.all(this).takeLast(16).forEach { m ->
            if (m.media.isEmpty()) addMsg(Attach.shown(m.text), m.role == "user", if (m.src == "bg") "follow-up" else null)
            else {
                val atts = m.media.map { Att(java.io.File(it.path), it.name, it.mime, it.size) }
                Attach.loadThumbs(atts)
                addMsg(Attach.shown(m.text), m.role == "user", null, emptyList(), atts)
            }
        }
        refreshPending()
        refreshBusy()
    }

    private fun onDockAction(k: String) {
        when (k) {
            "chat" -> { ensureChibi(); if (hidden) showChibi(); if (!panelOpen) openPanel() }
            "browser" -> { ensureChibi(); showBrowserFloat() }
            "screen" -> { ensureChibi(); if (!panelOpen) openPanel(); sendUserText("What's on my screen right now?", false) }
            "battery" -> { ensureChibi(); if (!panelOpen) openPanel(); sendUserText("What's my battery and the time?", false) }
            "remind" -> { ensureChibi(); if (!panelOpen) openPanel(); input?.setText("Remind me in 30 minutes to "); input?.setSelection(input?.text?.length ?: 0) }
            "settings" -> startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun openPanel() {
        if (panelOpen) return
        Theme.load(this)
        cfg = ConfigStore.load(this)
        if (panel != null && panelV != Theme.version) panel = null
        if (panel == null) buildPanel()
        hideBubble()
        dock?.hide()
        val (_, sh) = screen()
        panelSbH = statusBarH(); panelBaseH = (sh * 0.5f).toInt()
        val ph = panelLp!!.height
        preY = lp.y; preX = lp.x
        try { wm.addView(panel, panelLp); panelAttached = true } catch (ex: Exception) {}
        panelOpen = true
        // chat open: she is a bit smaller and rests on the panel's top edge
        origW = lp.width; origH = lp.height
        winOffset = 0
        chibi?.let { c0 ->
            if (attached && c0.isAttachedToWindow && c0.height > 0) {
                val cl0 = IntArray(2); c0.getLocationOnScreen(cl0); winOffset = cl0[1] - lp.y
            }
        }
        val nw = (origW * 0.78f).toInt(); val nh = (origH * 0.78f).toInt()
        lp.x += (origW - nw) / 2; lp.width = nw; lp.height = nh
        // keep her over the straight part of the chat's top border, away from its rounded corners
        run {
            val sw0 = screen().first
            val minX0 = dp(8) + dp(28)
            val maxX0 = sw0 - dp(8) - dp(28) - lp.width
            lp.x = lp.x.coerceIn(minX0, maxOf(minX0, maxX0))
        }
        lp.y = sh - ph - dp(8) - lp.height + dp(23) - winOffset
        detachChibi(); attachChibi()
        chibi?.action = "idle"
        chibi?.pose = true
        stableFrames = 0
        android.view.Choreographer.getInstance().removeFrameCallback(anchorFrame)
        android.view.Choreographer.getInstance().postFrameCallback(anchorFrame)
        wake()
        say("Yes?", "happy")
    }

    private fun statusBarH(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(28)
    }

    /** Keeps her glued to the top edge of the chat, also while the keyboard opens or closes.
     *  Runs every frame (no polling delay), so she moves together with the chat.
     *  If the keyboard leaves too little room above the chat, the chat gets a bit shorter. */
    private val anchorFrame = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!panelOpen) return
            anchorChibi()
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private var winOffset = 0   // how far her window is drawn from the y we ask for (e.g. status bar)
    private var stableFrames = 0
    private var panelSbH = 0
    private var panelBaseH = 0
    private var lastNx = Int.MIN_VALUE

    private fun anchorChibi() {
        val p = panel ?: return
        if (!panelOpen || !panelAttached || p.height <= 0) return
        val loc = IntArray(2)
        p.getLocationOnScreen(loc)
        val bottom = loc[1] + p.height
        val minTop = panelSbH + lp.height - dp(23)
        val want = minOf(panelBaseH, bottom - minTop).coerceAtLeast(dp(220))
        val pl = panelLp
        if (pl != null && kotlin.math.abs(want - pl.height) > dp(6)) {
            pl.height = want
            try { wm.updateViewLayout(p, pl) } catch (ex: Exception) {}
            return
        }
        val c = chibi ?: return
        // stay over the straight part of the top border (the corners are rounded, 28dp)
        val minX = loc[0] + dp(28)
        val maxX = loc[0] + p.width - dp(28) - lp.width
        val nx = lp.x.coerceIn(minX, maxOf(minX, maxX))
        if (nx != lp.x) { lp.x = nx; fx = nx.toFloat() }
        val ny = loc[1] + dp(23) - lp.height - winOffset
        if (ny != lp.y || nx != lastNx) {
            lastNx = nx
            stableFrames = 0
            lp.y = ny; fy = ny.toFloat(); updateChibiPos()
        } else if (stableFrames < 5) {
            stableFrames++
        } else if (c.height > 0 && c.isAttachedToWindow) {
            // she stands still: learn the real offset of her window once, so later moves need no feedback
            val cl = IntArray(2)
            c.getLocationOnScreen(cl)
            val off = cl[1] - lp.y
            if (off != winOffset) { winOffset = off; stableFrames = 0 }
        }
    }

    private fun closePanel() {
        if (!panelOpen) return
        stopListening()
        panelOpen = false
        dock?.show()
        val pv = panel
        if (pv != null && panelAttached) { try { wm.removeView(pv) } catch (ex: Exception) {}; panelAttached = false }
        android.view.Choreographer.getInstance().removeFrameCallback(anchorFrame)
        if (origW > 0) { lp.width = origW; lp.height = origH; lp.x = preX }
        lp.y = preY
        chibi?.pose = false
        panelLp?.let { it.height = (screen().second * 0.5f).toInt() }
        updateChibiPos()
        startFall()
        nextDecision = SystemClock.uptimeMillis() + 2000
    }

    /** Soft press feedback: shrinks a little under the finger and springs back. Does not swallow the click. */
    private fun pressable(v: View) {
        v.setOnTouchListener { x, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    x.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).start()
                    x.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    x.animate().scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
            }
            false
        }
    }

    /** New replies appear as if typed: the text is already laid out, the unrevealed part is see-through, so the bubble never jumps. */
    private fun reveal(t: TextView, src: CharSequence) {
        val n = src.length
        if (n < 12) return
        val on = try { Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f } catch (e: Exception) { true }
        if (!on) return
        t.setText(src, TextView.BufferType.SPANNABLE)
        val live = t.text as? android.text.Spannable ?: return
        var span: android.text.style.ForegroundColorSpan? = null
        fun upto(k: Int) {
            span?.let { live.removeSpan(it) }
            span = null
            if (k < n) {
                val sp = android.text.style.ForegroundColorSpan(0x00000000)
                live.setSpan(sp, k, n, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                span = sp
            }
        }
        upto(0)
        android.animation.ValueAnimator.ofInt(0, n).apply {
            duration = (n * 14L).coerceIn(350L, 1500L)
            startDelay = 120
            interpolator = android.view.animation.DecelerateInterpolator(1.2f)
            addUpdateListener { upto(it.animatedValue as Int) }
            addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(an: android.animation.Animator) { upto(n) } })
            start()
        }
    }

    private fun addMsg(msg0: String, user: Boolean, meta: String?, thumbs: List<android.graphics.Bitmap> = emptyList(), files: List<Att> = emptyList()) {
        val col = listCol ?: return
        for (v in btnRows) v.visibility = View.GONE
        btnRows.clear()
        val parsed = if (user) Rich.Parsed(msg0, emptyList()) else Rich.parse(msg0)
        val msg = parsed.text
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val stamp = java.text.SimpleDateFormat("h:mm a", Locale.getDefault()).format(java.util.Date())
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(3), dp(4), 0)
            visibility = View.GONE
        }
        info.addView(TextView(this).apply {
            text = if (meta != null) "$stamp \u00B7 $meta" else stamp
            textSize = 10f; setTextColor(0x77FFFFFF)
        })
        fun act(label: String, f: () -> Unit) {
            info.addView(TextView(this).apply {
                text = label; textSize = 10.5f; setTextColor(Theme.ac2)
                setPadding(dp(10), dp(6), dp(4), dp(6))
                setOnClickListener { f() }
            })
        }
        act("Copy") { copyText(msg) }
        act("Share") { shareText(msg) }
        val t = TextView(this).apply {
            setText(md(msg), TextView.BufferType.SPANNABLE)
            textSize = 15f
            setLineSpacing(0f, 1.12f)
            setLinkTextColor(Theme.ac2)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = (screen().first * 0.8f).toInt()
            setTextColor(0xFFF2F3F5.toInt())
            background = if (user) glass(0xFF2A2B30.toInt(), 0x33FFFFFF, 18) else glass(0xFF141518.toInt(), 0x22FFFFFF, 18)
            movementMethod = android.text.method.LinkMovementMethod.getInstance()
            setOnClickListener { info.visibility = if (info.visibility == View.GONE) View.VISIBLE else View.GONE }
            setOnLongClickListener { copyText(msg); true }
        }
        if (!user && meta != null && meta.startsWith("via ") && msg.length <= 600) reveal(t, md(msg))
        for (bm in thumbs) {
            box.addView(android.widget.ImageView(this).apply {
                setImageBitmap(bm)
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(14).toFloat()) }
                }
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(170), dp(130)).apply { bottomMargin = dp(4); gravity = if (user) Gravity.END else Gravity.START }
            })
        }
        for (att in files) {
            val save = { Thread { val ok = NanaFiles.saveToDownloads(this, att.file, att.name, att.mime); main.post { android.widget.Toast.makeText(this, if (ok) "Saved in Downloads/Nana" else "Could not save", android.widget.Toast.LENGTH_SHORT).show() } }.start(); Unit }
            val bm = (if (att.isImage) try { Attach.decode(att.file, 900) } catch (e: Throwable) { null } else null) ?: att.thumb
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = glass(0xFF141518.toInt(), 0x22FFFFFF, 18)
                layoutParams = LinearLayout.LayoutParams(dp(250), LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6); gravity = Gravity.START }
            }
            if (bm != null) {
                card.addView(android.widget.ImageView(this).apply {
                    setImageBitmap(bm); adjustViewBounds = true; maxHeight = dp(320)
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    outlineProvider = object : android.view.ViewOutlineProvider() { override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(12).toFloat()) } }
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
                    setOnClickListener { save() }
                })
            }
            val rowF = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = glass(0xFF1B1C20.toInt(), 0x22FFFFFF, 12)
                pressable(this)
                setOnClickListener { save() }
            }
            rowF.addView(TextView(this).apply {
                text = att.name.replace(Regex("^\\d{8,}_"), ""); textSize = 13f; setTextColor(0xFFE8E9EC.toInt())
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            rowF.addView(TextView(this).apply { text = "Save"; textSize = 13f; setTextColor(Theme.ac2); setPadding(dp(12), 0, 0, 0) })
            card.addView(rowF, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            box.addView(card)
        }
        if (msg.isNotBlank() || (thumbs.isEmpty() && files.isEmpty())) box.addView(t)
        if (parsed.btns.isNotEmpty()) {
            val hs = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
            val rowB = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(2)) }
            var bi = 0
            for (b in parsed.btns) {
                val delay = 140L + 70L * bi++
                rowB.addView(TextView(this).apply {
                    pressable(this)
                    alpha = 0f; translationY = dp(6).toFloat()
                    animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(240).start()
                    text = (if (b.open) "\u2197 " else "") + b.label
                    textSize = 13f; setTextColor(Theme.ac2)
                    setPadding(dp(13), dp(7), dp(13), dp(7))
                    background = glass(0x14FFFFFF, Theme.alpha(Theme.ac, 0x77), 16)
                    setOnClickListener {
                        hs.visibility = View.GONE; if (b.open) openUrl(b.value) else sendUserText(b.value, false)
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
            }
            hs.addView(rowB)
            box.addView(hs)
            btnRows.add(hs)
        }
        box.addView(info)
        col.addView(box, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = if (user) Gravity.END else Gravity.START; topMargin = dp(10) })
        box.alpha = 0f; box.translationY = dp(14).toFloat(); box.scaleX = 0.94f; box.scaleY = 0.94f
        box.post { box.pivotX = if (user) box.width.toFloat() else 0f; box.pivotY = box.height.toFloat() }
        box.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(320)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.1f)).start()
        scroll?.post { scroll?.smoothScrollTo(0, col.height) }
    }

    private fun doSend(voice: Boolean) {
        val et = input ?: return
        val text = et.text.toString().trim()
        if (text.isEmpty() && pending.isEmpty()) return
        et.setText("")
        val atts = pending.toList()
        pending.clear(); refreshPending()
        attachRow?.visibility = View.GONE
        sendUserText(text, voice, atts)
    }

    private val STOP = Regex("^\\s*(stop|ruk|ruko|ruk ja|cancel|rehne do|rehne de|chhod do|chod do|band kar|nahi rehne do)\\b[\\s.!]*$", RegexOption.IGNORE_CASE)

    private fun stopTask() {
        Agent.stop()
        cancelApproval()
        endTyping(false)
        addMsg("Okay, ruk gayi.", false, null)
        chibi?.mood = "neutral"
    }

    private fun sendUserText(text: String, voice: Boolean, atts: List<Att> = emptyList()) {
        wake()
        if (atts.isEmpty() && STOP.containsMatchIn(text)) {
            addMsg(text, true, null)
            if (typing != null) stopTask() else addMsg("Kuch chal hi nahi raha tha.", false, null)
            return
        }
        // a new message while she is still working interrupts the old task
        if (typing != null) { Agent.stop(); cancelApproval(); endTyping(false) }
        val extra = atts.filter { !it.isImage }.joinToString("\n") { "\uD83D\uDCCE " + it.name }
        val shown = listOf(text, extra).filter { it.isNotBlank() }.joinToString("\n")
        addMsg(shown, true, null, atts.mapNotNull { it.thumb })
        val t = Timeline(this, if (text.isNotBlank()) text else "your attachment")
        typing = t
        refreshBusy()
        listCol?.addView(t, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        chipRow?.visibility = View.GONE
        scroll?.post { scroll?.fullScroll(View.FOCUS_DOWN) }
        foreignRun = false
        ChatStore.beginRun(if (text.isNotBlank()) text else "your attachment", "overlay")
        chibi?.mood = "neutral"
        if (atts.isEmpty()) {
            ChatStore.add(this, "user", text, "overlay")
            dispatch(voice, t)
            return
        }
        Thread {
            val aug = try { Attach.augment(this, text, atts) } catch (e: Throwable) { text + Attach.MARK + " the attachment could not be read\u27E7" }
            main.post { if (typing === t) { ChatStore.add(this, "user", aug, "overlay"); dispatch(voice, t) } }
        }.start()
    }

    private fun dispatch(voice: Boolean, myTyping: View) {
        Memory.bump(this)
        val conf0 = ConfigStore.load(this)
        val picked = pickId?.let { id -> conf0.providers.firstOrNull { it.id == id && it.usable() } }
        val conf = if (picked != null) conf0.copy(providers = listOf(picked)) else conf0
        cfg = conf0
        var snapshot = Compactor.build(this, conf, history.toList())
        // a follow-up question about an earlier picture or file keeps its subject
        val fu = Attach.followUp(history)
        if (fu != null && snapshot.isNotEmpty() && snapshot.last().role == "user") {
            snapshot = snapshot.dropLast(1) + Msg("user", snapshot.last().content + "\n\n" + fu)
        }
        val snap = snapshot
        Thread {
            try {
                val res = Agent.run(this, conf, snap, voice) { _ -> }
                main.post { if (typing === myTyping) onReply(res, voice) }
            } catch (e: Agent.Interrupted) {
            } catch (e: Exception) {
                main.post { onError(e.message ?: e.toString()) }
            }
        }.start()
    }

    private fun parseMood(raw: String): Pair<String, String> {
        val m = Regex("^\\s*\\[(\\w+)]\\s*").find(raw)
        return if (m != null) m.groupValues[1].lowercase() to raw.substring(m.range.last + 1).trim()
        else "neutral" to raw.trim()
    }

    private fun onReply(res: Router.Result, voice: Boolean) {
        endTyping(true)
        val (mood, clean) = parseMood(res.text)
        if (!ChatStore.dupOfMedia(this, clean)) {
            ChatStore.add(this, "assistant", clean, "overlay")
            addMsg(clean, false, "via ${res.provider.name} · ${res.ms}ms")
        }
        if (!panelOpen) island?.peek(clean.replace("\n", " ").take(46))
        val mode = cfg.persona.ttsMode
        say(clean, mood, spoken = Call.active || mode == "always" || (mode == "voice" && voice))
        Learner.after(this, cfg, history.takeLast(8).toList()) { _ -> main.post { if (typing == null) say("Noted, I'll remember that.", "happy") } }
    }

    private fun onError(msg: String) {
        endTyping(false, "failed")
        addMsg("Error: $msg", false, null)
        say("Something went wrong...", "sad")
    }

    // ---- watch-along: opt-in; reads the on-screen text of video apps and makes one tiny remark ----
    private var nextWatchAt = 0L
    private var lastWatchAt = 0L
    private var lastWatchSig = 0
    private val watchBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val WATCH_APPS = setOf(
        "com.instagram.android", "com.instagram.lite", "com.google.android.youtube", "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill", "com.facebook.katana", "com.facebook.lite", "com.snapchat.android"
    )

    private fun watchAlongTick() {
        if (!getSharedPreferences("nana_watch", MODE_PRIVATE).getBoolean("on", false)) return
        val a = NanaAccess.inst ?: return
        val pkg = a.foregroundPkg() ?: return
        if (pkg !in WATCH_APPS) return
        if (SystemClock.uptimeMillis() - lastWatchAt < 22_000) return
        if (!watchBusy.compareAndSet(false, true)) return
        val conf = cfg
        Thread {
            try {
                val screen = a.read()
                val low = screen.lowercase()
                val video = listOf("reel", "shorts", "original audio", "for you", "remix").any { low.contains(it) }
                val priv = listOf("type a message", "message...", "password", "inbox", "send message").any { low.contains(it) }
                if (!video || priv) return@Thread
                val txt = screen.take(1800)
                val sig = txt.hashCode()
                if (sig == lastWatchSig) return@Thread
                lastWatchSig = sig
                lastWatchAt = SystemClock.uptimeMillis()
                val ask = Msg("user", "(You are watching short videos on the phone together with ${conf.persona.userName}. This is the text visible on screen right now:\n$txt\n\nGive ONE tiny natural reaction, under 14 words, about what the text tells you (caption, creator, comments). If it does not show a video or tells you nothing, reply exactly SKIP. Never mention reading the screen text.)")
                val res = Router.chat(conf, Persona.system(conf), listOf(ask), false)
                val (m, t) = parseMood(res.text)
                if (t.isBlank() || t.trim().startsWith("SKIP", true)) return@Thread
                main.post { if (!panelOpen && !hidden) say(t, m) }
            } catch (ex: Exception) {
            } finally {
                watchBusy.set(false)
            }
        }.start()
    }

    private fun aiChatter() {
        val conf = cfg
        Thread {
            try {
                val ask = Msg("user", "(Say one tiny spontaneous cute remark to ${conf.persona.userName}, under 12 words. Don't ask for a reply.)")
                val res = Router.chat(conf, Persona.system(conf), listOf(ask), false)
                main.post { val (m, t) = parseMood(res.text); say(t, m) }
            } catch (ex: Exception) {}
        }.start()
    }

    // ------------------------------------------------------------ voice

    private fun applyTts() {
        val t = tts ?: return
        try {
            t.language = Locale.forLanguageTag(cfg.persona.voiceLang)
            t.setPitch(cfg.persona.pitch.toFloat())
            t.setSpeechRate(1.08f)
        } catch (ex: Exception) {}
    }

    @Volatile private var lastSpokenText = ""

    private fun speak(text: String) {
        lastSpokenText = text
        Voice.speak(this, text) { err ->
            if (err != null) main.post { addMsg("Voice problem: $err", false, null) }
        }
    }

    // ---- live voice call (mic stays open until hang up, works over other apps) ----
    private val callHost = object : Call.Host {
        override fun onUtterance(text: String) {
            main.post {
                val x = text.replace(WAKE_HEAD, "").trim()
                if (x.isNotBlank()) sendUserText(x, true)
            }
        }
        override fun speaking(): Boolean = Voice.playing()
        override fun stopSpeaking() { Voice.stop() }
        override fun lastSpoken(): String = lastSpokenText
        override fun state(s: String) { main.post { refreshNotification() } }
        override fun ended(why: String) {
            main.post {
                refreshNotification()
                if (why.startsWith("error")) say("Call ended: " + why.removePrefix("error: "), "sad")
                else if (why == "bye") say("Bye bye!", "happy", spoken = true)
                scheduleWake(1200)
            }
        }
    }

    private fun startCall() {
        if (Call.active) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            say("I need mic permission first. Open the Nana app and tap Grant mic.", "sad"); return
        }
        if (!Speech.ready(this, "asr")) {
            say("Download the speech recognition model in Settings > Voice first.", "sad"); return
        }
        main.removeCallbacks(wakeDog)
        endWake()
        startFg()
        Call.start(this, callHost)
        refreshNotification()
        say("I'm listening.", "happy", spoken = true)
    }

    private fun endCall() { Call.stop(); Voice.stop() }

    private fun speakSystem(text: String) {
        if (!ttsReady) return
        applyTts()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "chibi")
    }

    // ---- "Hey Nana" wake word: listens in short rounds while the screen is on ----
    private var wakeSr: SpeechRecognizer? = null
    private var wakeFails = 0

    // ---- offline wake word + offline dictation (sherpa-onnx) ----
    private var localListening = false
    private val wakeDog = Runnable { startWake() }
    private val earsHost = object : Ears.Host {
        override fun onWake(keyword: String, rest: String) {
            wakeHeard = "woke on \"" + keyword.replace('_', ' ') + "\" at " + java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
            main.post { triggerWake(rest) }
        }
        override fun heard(text: String) {
            wakeHeard = "heard \"" + text.take(60) + "\" at " + java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
        }
        override fun speaking(): Boolean = Voice.playing() || (tts?.isSpeaking == true)
        override fun state(s: String) { wakeState = s }
    }
    private val WAKE_HEAD = Regex("^\\s*(?:(?:hey|hi|ok|okay)\\s+)?(?:nana|nanna|na\\s+na)\\b[,.!?\\s]*", RegexOption.IGNORE_CASE)

    private fun listeningNow(): Boolean = recognizer != null || localListening

    private fun startLocalWake() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { wakeState = "no-mic"; scheduleWake(6000); return }
        Ears.ensureWake(this, earsHost)
        main.removeCallbacks(wakeDog)
        main.postDelayed(wakeDog, 20000)
    }

    private fun startLocalListening() {
        localListening = true
        micBtn?.setColorFilter(0xFFFF6B7A.toInt()); chibi?.mood = "excited"
        Ears.listen(this, earsHost,
            { t -> main.post { if (localListening && panelOpen) input?.setText(t) } },
            { t -> main.post {
                localListening = false
                micBtn?.setColorFilter(0xFFFFFFFF.toInt())
                input?.setText("")
                val x = t.replace(WAKE_HEAD, "").trim()
                if (x.isNotBlank()) { if (!panelOpen) openPanel(); sendUserText(x, true) }
                scheduleWake(1500)
            } },
            { _ -> main.post {
                if (localListening) { localListening = false; micBtn?.setColorFilter(0xFFFFFFFF.toInt()); if (!panelOpen) say("I didn't catch that.", "neutral") }
                scheduleWake(1500)
            } })
    }

    /** Nana is also the "assistant", and its own recognition service is only a stub, so always pick a real recognizer (Google) explicitly. */
    private fun newRecognizer(): SpeechRecognizer {
        try {
            val list = packageManager.queryIntentServices(Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0)
                .map { it.serviceInfo }.filter { it.packageName != packageName }
            val pick = list.firstOrNull { it.packageName == "com.google.android.googlequicksearchbox" }
                ?: list.firstOrNull { it.packageName.contains("google") } ?: list.firstOrNull()
            if (pick != null) return SpeechRecognizer.createSpeechRecognizer(this, android.content.ComponentName(pick.packageName, pick.name))
        } catch (ex: Exception) {}
        return SpeechRecognizer.createSpeechRecognizer(this)
    }

    private fun recognizerAvailable(): Boolean = try {
        packageManager.queryIntentServices(Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0).any { it.serviceInfo.packageName != packageName }
    } catch (ex: Exception) { SpeechRecognizer.isRecognitionAvailable(this) }
    private val WAKE_STRONG = Regex("\\b(?:n[aeu]+n+[aeu]+h?|na\\s+na|nan\\s+a)\\b[,.!?\\s]*", RegexOption.IGNORE_CASE)
    private val WAKE_WEAK = Regex("\\b(?:hey|hi|hello|ok|okay)\\s+(?:anna|hanna|hannah|nina|nona|lana)\\b[,.!?\\s]*", RegexOption.IGNORE_CASE)

    /** Returns the words spoken after the wake word, or null when none of the heard alternatives had it. */
    private fun wakeMatch(list: List<String>): String? {
        for (t in list) {
            val m = WAKE_STRONG.find(t) ?: WAKE_WEAK.find(t)
            if (m != null) return t.substring(m.range.last + 1).trim()
        }
        return null
    }

    /** Same wake-up as the power button: she pops up on screen, says "Yes?" and listens (or takes the command you said right after her name). */
    private fun triggerWake(rest: String) {
        ensureChibi()
        if (hidden) showChibi()
        if (rest.length >= 3) { if (!panelOpen) openPanel(); sendUserText(rest, true) }
        else if (Speech.asrLocal(this)) { say("Yes?", "happy"); startListening() }
        else { say("Yes?", "happy"); main.postDelayed({ startListening() }, 350) }
        scheduleWake(3000)
    }

    private fun scheduleWake(delay: Long) { main.postDelayed({ startWake() }, delay) }

    private fun endWake() {
        val s = wakeSr ?: return
        wakeSr = null
        try { s.cancel(); s.destroy() } catch (ex: Exception) {}
    }

    private fun startWake() {
        if (!running) return
        if (Call.active) return
        if (!Agent.wake(this)) { Ears.stopWake(); wakeState = "off"; return }
        if (Speech.wakeLocal(this)) { endWake(); startLocalWake(); return }
        Ears.stopWake()
        if (wakeSr != null || recognizer != null) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { wakeState = "no-mic"; scheduleWake(6000); return }
        if (!recognizerAvailable()) { wakeState = "no-recognizer"; return }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) { wakeState = "screen-off"; scheduleWake(4000); return }
        if (typing != null) { wakeState = "busy"; scheduleWake(4000); return }
        val sr = newRecognizer()
        wakeSr = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { wakeState = "listening"; wakeFails = 0 }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onError(error: Int) {
                endWake()
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) { wakeState = "no-mic"; scheduleWake(6000); return }
                val quiet = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                if (quiet) { wakeFails = 0; wakeState = "listening" } else { wakeFails++; wakeState = "error:$error" }
                scheduleWake(when {
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 3000L
                    wakeFails > 5 -> 8000L
                    quiet -> 250L
                    else -> 600L
                })
            }
            override fun onResults(results: Bundle?) {
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                wakeHeard = list.firstOrNull() ?: ""
                val rest = wakeMatch(list)
                endWake()
                if (rest == null) { scheduleWake(200); return }
                triggerWake(rest)
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, cfg.persona.voiceLang)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        try { sr.startListening(i) } catch (ex: Exception) { endWake(); wakeState = "error:5"; scheduleWake(5000) }
    }

    private fun startListening() {
        if (Call.active) { addMsg("You're on a call. Just talk, or tap Hang up in the notification.", false, null); return }
        if (Speech.asrLocal(this) && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { startLocalListening(); return }
        Ears.pause(true)
        endWake()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            addMsg("I need mic permission. Open the Nana app and tap 'Grant mic'.", false, null); return
        }
        if (!recognizerAvailable()) {
            addMsg("No speech recognizer found on this phone (needs the Google app).", false, null); return
        }
        stopListening()
        val sr = newRecognizer()
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { micBtn?.setColorFilter(0xFFFF6B7A.toInt()); chibi?.mood = "excited" }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) { stopListening(); if (!panelOpen) say("I didn't catch that.", "neutral") }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                stopListening()
                input?.setText("")
                if (!text.isNullOrBlank()) { if (!panelOpen) openPanel(); sendUserText(text, true) }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!text.isNullOrBlank() && recognizer != null) input?.setText(text)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = sr
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, cfg.persona.voiceLang)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        sr.startListening(i)
    }

    private fun stopListening() {
        if (localListening) {
            localListening = false; Ears.cancelListen()
            micBtn?.setColorFilter(0xFFFFFFFF.toInt()); scheduleWake(1500); return
        }
        Ears.pause(false)
        val sr = recognizer ?: run { micBtn?.setColorFilter(0xFFFFFFFF.toInt()); return }
        recognizer = null
        try { sr.stopListening(); sr.destroy() } catch (ex: Exception) {}
        micBtn?.setColorFilter(0xFFFFFFFF.toInt())
        scheduleWake(1500)
    }
}
