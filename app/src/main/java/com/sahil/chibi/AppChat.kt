package com.sahil.chibi

import android.content.Context

/** The Chat tab in the app. It is a second window onto ChatStore, the same conversation the overlay shows. */
object AppChat {
    @Volatile private var gen = 0

    fun state(ctx: Context, since: Int): String = ChatStore.stateJson(ctx, since)

    fun send(ctx: Context, text: String) {
        val t = text.trim()
        val atts = ChatStore.pendingAtts.toList()
        if (t.isEmpty() && atts.isEmpty()) return
        ChatStore.pendingAtts.clear()
        val app = ctx.applicationContext
        ChatStore.ensure(app)
        ChatStore.install()
        if (ChatStore.running) { try { Agent.stop() } catch (e: Exception) {}; ChatStore.cancelApproval(); ChatStore.endRun("stopped") }
        val title = if (t.isNotEmpty()) t else "your attachment"
        val g = ++gen
        // the user's bubble shows right away; attachments are read in the background first
        val shown = ChatStore.add(app, "user", t, "app", atts.map { ChatStore.Media(it.file.absolutePath, it.name, it.mime, it.size) })
        ChatStore.beginRun(title, "app")
        Thread {
            try {
                val conf0 = ConfigStore.load(app)
                val picked = ChatStore.pick?.let { id -> conf0.providers.firstOrNull { it.id == id && it.usable() } }
                val conf = if (picked != null) conf0.copy(providers = listOf(picked)) else conf0
                var hist = ChatStore.history(app, 30)
                if (atts.isNotEmpty()) {
                    val aug = try { Attach.augment(app, t, atts) } catch (e: Throwable) { t + Attach.MARK + " the attachment could not be read⟧" }
                    hist = hist.dropLast(1) + Msg("user", aug)
                }
                val snap = Compactor.build(app, conf, hist)
                val res = Agent.run(app, conf, snap, false) { _ -> }
                if (gen == g) {
                    val clean = res.text.replace(Regex("^\\s*\\[(\\w+)]\\s*"), "").trim().ifEmpty { "..." }
                    ChatStore.add(app, "assistant", clean, "app")
                    ChatStore.endRun("done")
                }
            } catch (e: Agent.Interrupted) {
                if (gen == g) { ChatStore.add(app, "assistant", "(stopped)", "app"); ChatStore.endRun("stopped") }
            } catch (e: Exception) {
                if (gen == g) { ChatStore.add(app, "assistant", "Error: " + (e.message ?: e.toString()).take(240), "app"); ChatStore.endRun("failed") }
            }
        }.start()
    }

    fun stop() {
        gen++
        try { Agent.stop() } catch (e: Exception) {}
        ChatStore.cancelApproval()
        ChatStore.endRun("stopped")
    }

    fun clear(ctx: Context) {
        stop()
        ChatStore.clear(ctx.applicationContext)
    }
}
