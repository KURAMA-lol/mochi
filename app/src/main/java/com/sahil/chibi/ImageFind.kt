package com.sahil.chibi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Fast picture finder for Visual Mode. Asks Wikipedia and Wikimedia Commons at the same time (small thumbnails, no key needed),
 * then Openverse, and only then the slow web search. Results are cached, and Visual.show starts the lookups before the overlay opens.
 */
object ImageFind {
    private const val UA = "NanaApp/1.0 (Android)"
    private val pool = Executors.newCachedThreadPool()
    private val jobs = ConcurrentHashMap<String, Future<Bitmap?>>()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun get(u: String, ms: Int): ByteArray {
        val cn = URL(u).openConnection() as HttpURLConnection
        cn.connectTimeout = ms; cn.readTimeout = ms
        cn.setRequestProperty("User-Agent", UA)
        if (cn.responseCode >= 400) throw RuntimeException("HTTP " + cn.responseCode)
        return cn.inputStream.use { it.readBytes() }
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var ss = 1
        while (o.outWidth / ss > 700) ss *= 2
        val o2 = BitmapFactory.Options(); o2.inSampleSize = ss
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
        return if (b != null && b.width >= 48 && b.height >= 48) b else null
    }

    /** A direct picture link. */
    fun fetch(u: String): Bitmap? = try { decode(get(u, 6000)) } catch (e: Throwable) { null }

    private fun pic(u: String?): Bitmap {
        if (u.isNullOrEmpty()) throw RuntimeException("none")
        return decode(get(u, 6000)) ?: throw RuntimeException("bad picture")
    }

    /** Best-ranked thumbnail url from a MediaWiki "pages" object. */
    private fun bestThumb(o: JSONObject, commons: Boolean): String? {
        val pages = o.optJSONObject("query")?.optJSONObject("pages") ?: return null
        var best: String? = null
        var bi = Int.MAX_VALUE
        for (k in pages.keys()) {
            val p = pages.optJSONObject(k) ?: continue
            val t = if (commons) p.optJSONArray("imageinfo")?.optJSONObject(0)?.optString("thumburl") else p.optJSONObject("thumbnail")?.optString("source")
            val ix = p.optInt("index", 99)
            if (!t.isNullOrEmpty() && ix < bi) { bi = ix; best = t }
        }
        return best
    }

    private fun wiki(q: String): String? {
        val u = "https://en.wikipedia.org/w/api.php?action=query&format=json&generator=search&gsrlimit=6&prop=pageimages&piprop=thumbnail&pithumbsize=360&pilimit=6&gsrsearch=" + enc(q)
        return bestThumb(JSONObject(String(get(u, 5000))), false)
    }

    private fun commons(q: String): String? {
        val u = "https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search&gsrnamespace=6&gsrlimit=6&prop=imageinfo&iiprop=url&iiurlwidth=360&gsrsearch=" + enc(q + " filetype:bitmap")
        return bestThumb(JSONObject(String(get(u, 5000))), true)
    }

    private fun openverse(q: String): String? {
        val o = JSONObject(String(get("https://api.openverse.org/v1/images/?page_size=5&mature=false&q=" + enc(q), 6000)))
        val a = o.optJSONArray("results") ?: return null
        for (i in 0 until a.length()) {
            val t = a.getJSONObject(i).optString("thumbnail")
            if (t.startsWith("http")) return t
        }
        return null
    }

    private fun find(c: Context, q: String): Bitmap? {
        try {
            val first = listOf(Callable<Bitmap> { pic(wiki(q)) }, Callable<Bitmap> { pic(commons(q)) })
            return pool.invokeAny(first, 7, TimeUnit.SECONDS)
        } catch (e: Throwable) { }
        try { return pic(openverse(q)) } catch (e: Throwable) { }
        try {
            val out = Search.run(c, q + " png", "images")
            val urls = Regex("image:\\s*(https?://\\S+)").findAll(out).map { it.groupValues[1] }.take(3).toList()
            for (u in urls) { val b = fetch(u); if (b != null) return b }
        } catch (e: Throwable) { }
        return null
    }

    /** Starts (or reuses) the lookup for one phrase. */
    fun load(c: Context, phrase: String): Future<Bitmap?> {
        val q = phrase.trim()
        val key = q.lowercase()
        if (jobs.size > 40) jobs.clear()
        val old = jobs[key]
        if (old != null) {
            val dead = try { old.isDone && old.get() == null } catch (e: Throwable) { true }
            if (!dead) return old
            jobs.remove(key)
        }
        val app = c.applicationContext
        return jobs.computeIfAbsent(key) { pool.submit(Callable<Bitmap?> { find(app, q) }) }
    }

    fun prefetch(c: Context, phrases: Collection<String>) {
        for (p in phrases) if (p.isNotBlank() && !p.startsWith("http") && !p.startsWith("/")) load(c, p)
    }
}
