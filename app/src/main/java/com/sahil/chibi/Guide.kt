package com.sahil.chibi

import android.content.Context
import android.content.Intent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Lets Nana know the app: a map she loads only when asked, and a tour where Bloub flies out and taps things. */
object Guide {
    private const val FIXED = "The Nana app has a menu button (top-left) that opens a drawer: all the pages, Appearance (light/dark/black and accent colour), " +
        "Quick actions (Start Nana, Voice call, Call her, Her browser, Default assistant). A bottom tab bar switches between the main tabs. " +
        "Some tabs have sub-tabs in a bar under the page title. The floating Nana overlay has its own chat: tap her to open it, the clip adds files or photos, " +
        "the model chip picks the provider, the mic talks.\n\nPAGES:\n"

    fun map(c: Context): String {
        val m = c.getSharedPreferences("appmap", Context.MODE_PRIVATE).getString("map", "") ?: ""
        if (m.isBlank()) return "The app map is not saved yet. Ask the user to open the Nana app once, then try again."
        return FIXED + m
    }

    fun show(c: Context, q: String, press: Boolean): String {
        if (q.isBlank()) return "Error: say what to show (a tab, sub-tab, section or button)."
        var a = MainActivity.cur
        val fresh = a == null
        try {
            c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (e: Exception) { return "Error: could not open the app (" + (e.message ?: "") + ")." }
        var n = 0
        while (MainActivity.cur == null && n < 40) { Thread.sleep(150); n++ }
        a = MainActivity.cur ?: return "Error: the app did not open."
        Thread.sleep(if (fresh) 2500L else 700L)
        val latch = CountDownLatch(1)
        var res = ""
        a.guideTour(q, press) { res = it; latch.countDown() }
        latch.await(60, TimeUnit.SECONDS)
        return res.ifEmpty { "Tour did not finish." }
    }
}
