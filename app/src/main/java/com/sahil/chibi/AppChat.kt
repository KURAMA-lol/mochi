package com.sahil.chibi

import android.content.Context

/** The Chat tab in the app. It is a second window onto ChatStore, the same conversation the overlay shows. */
object AppChat {
    @Volatile private var gen = 0

    fun state(ctx: Context, since: Int): String = ChatStore.stateJson(ctx, since)

    fun send(ctx: Context, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val app = ctx.applicationContext
        ChatStore.ensure(app)
        if (ChatStore.running) { try { Agent.stop() } catch (e: Exception) {}; ChatStore.endRun("stopped") }
        ChatStore.add(app, "user", t, "app")
        ChatStore.beginRun(t, "app")
        val g = ++gen
        Thread {
            try {
                val conf = ConfigStore.load(app)
                val snap = Compactor.build(app, conf, ChatStore.history(app, 30))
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
        ChatStore.endRun("stopped")
    }

    fun clear(ctx: Context) {
        stop()
        ChatStore.clear(ctx.applicationContext)
    }
}
