package com.sahil.chibi

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Brings a picture, video or file from the internet into the chat, so Nana can send it to the user. */
object MediaFetch {
    private const val MAX = 60L * 1024 * 1024

    private fun extFor(mime: String): String = when {
        mime.contains("jpeg") || mime.contains("jpg") -> ".jpg"
        mime.contains("png") -> ".png"
        mime.contains("webp") -> ".webp"
        mime.contains("gif") -> ".gif"
        mime.contains("mp4") -> ".mp4"
        mime.contains("webm") -> ".webm"
        mime.contains("pdf") -> ".pdf"
        mime.contains("mpeg") && mime.startsWith("audio") -> ".mp3"
        mime.contains("json") -> ".json"
        mime.startsWith("text/") -> ".txt"
        else -> ""
    }

    fun fetch(c: Context, url: String, name: String, caption: String): String {
        val u0 = url.trim()
        if (!(u0.startsWith("http://") || u0.startsWith("https://"))) return "Error: needs a full http(s) link."
        val ext = u0.substringBefore('#').substringBefore('?').substringAfterLast('/', "").substringAfterLast('.', "").lowercase()
        val others = setOf("mp4", "webm", "mov", "mkv", "m4v", "mp3", "m4a", "wav", "ogg", "opus", "pdf", "zip", "apk", "txt", "csv", "json", "docx", "xlsx", "pptx", "gif")
        if (ext !in others && !(u0.startsWith("https://") && ext in setOf("jpg", "jpeg", "png", "webp"))) return "Skipped: that is not a direct https image link ending in .jpg, .png or .webp. Do not show a photo for this; draw it with visual_show instead."
        var cur = u0
        var con: HttpURLConnection? = null
        try {
            var hops = 0
            while (true) {
                con = URL(cur).openConnection() as HttpURLConnection
                con.instanceFollowRedirects = false
                con.connectTimeout = 15000; con.readTimeout = 45000
                con.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36")
                con.setRequestProperty("Accept", "*/*")
                val code = con.responseCode
                if (code in 300..399 && hops < 5) {
                    val loc = con.getHeaderField("Location") ?: break
                    cur = URL(URL(cur), loc).toString(); con.disconnect(); hops++
                    continue
                }
                break
            }
            val cn = con!!
            if (cn.responseCode !in 200..299) return "Error: the link answered HTTP " + cn.responseCode + "."
            val len = cn.contentLengthLong
            if (len > MAX) return "Error: that file is bigger than 60 MB."
            var mime = (cn.contentType ?: "").substringBefore(';').trim().lowercase()
            var base = name.trim().ifEmpty { URL(cur).path.substringAfterLast('/').substringBefore('?') }.ifEmpty { "file" }
            base = base.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60)
            if (!base.contains('.')) base += extFor(mime)
            if (mime.isEmpty() || mime == "application/octet-stream") mime = Attach.guessMime(base)
            val f = File(ChatStore.mediaDir(c), System.currentTimeMillis().toString() + "_" + base)
            var total = 0L
            cn.inputStream.use { ins -> f.outputStream().use { o ->
                val buf = ByteArray(32768)
                while (true) { val n = ins.read(buf); if (n < 0) break; total += n; if (total > MAX) { f.delete(); return "Error: that file is bigger than 60 MB." }; o.write(buf, 0, n) }
            } }
            if (total == 0L) { f.delete(); return "Error: the link gave an empty file." }
            if (mime.startsWith("text/html") && total < 400000) { f.delete(); return "Error: that link is a web page, not a picture or file. Find the direct image link first." }
            ChatStore.addMedia(c, caption, listOf(f))
            return "Shown in the chat: " + f.name.substringAfter('_') + " (" + (if (total < 1048576) (total / 1024 + 1).toString() + " KB" else "%.1f MB".format(total / 1048576.0)) + "). Do not repeat the link; add a short word if needed."
        } catch (e: Exception) {
            return "Error: " + (e.message ?: e.toString()).take(120)
        } finally { try { con?.disconnect() } catch (e: Exception) {} }
    }
}
