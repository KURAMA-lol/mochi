package com.sahil.chibi

/**
 * Tappable extras Nana can put in a reply, like the buttons in other AI chats.
 *   {{btn:Label|text sent as your next message}}   {{open:Label|https://link}}   {{look:term}} (inline, tap to ask about it)
 */
object Rich {
    class Btn(val label: String, val open: Boolean, val value: String)
    class Parsed(val text: String, val btns: List<Btn>)

    private val BTN = Regex("""\{\{\s*(btn|open)\s*:\s*([^|}]{1,40})\|([^}]{1,300})\}\}""")
    private val LOOK = Regex("""\{\{\s*look\s*:\s*([^}]{1,40})\}\}""")
    const val ASK = "nana-ask://"

    fun parse(raw: String): Parsed {
        if (!raw.contains("{{")) return Parsed(raw, emptyList())
        val b = ArrayList<Btn>()
        var t = BTN.replace(raw) { m ->
            if (b.size < 6) b.add(Btn(m.groupValues[2].trim(), m.groupValues[1] == "open", m.groupValues[3].trim()))
            ""
        }
        t = LOOK.replace(t) { m -> val w = m.groupValues[1].trim(); "[" + w + "](" + ASK + android.net.Uri.encode(w) + ")" }
        return Parsed(t.replace(Regex("\n{3,}"), "\n\n").trim(), b)
    }
}
