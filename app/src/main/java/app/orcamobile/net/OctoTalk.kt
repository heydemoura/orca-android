package app.orcamobile.net

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * OctoPrint's terminal. It is nowhere to be asked for: the server tells it to those that listen on the socket its own
 * page uses, the last few hundred lines first and then what comes. The socket (SockJS) can be listened to with plain
 * requests that are answered once there is news. That goes on for as long as [lines] is asked for.
 */
internal class OctoTalk(private val http: PrintHost) {
    private val said = ArrayList<ConsoleLine>()
    /** What was typed here and hasn't come by yet. */
    private val typed = ArrayList<String>()
    private var wanted = 0L
    private var listening = false
    private var heard = false
    private var barred = false
    private var trouble: PrintHostException? = null
    private var printing = false
    private var heatAsked = false

    fun typed(line: String) { synchronized(this) { typed.add(line.uppercase()); while (typed.size > 50) typed.removeAt(0) } }

    /** Blocks until the first lines are here, for some seconds at most. */
    fun lines(): List<ConsoleLine> {
        val until = System.currentTimeMillis() + 8000
        synchronized(this) {
            wanted = System.currentTimeMillis()
            if (!listening) { listening = true; heard = false; barred = false; trouble = null; kotlin.concurrent.thread(isDaemon = true, name = "terminal") { listen() } }
        }
        while (true) {
            synchronized(this) {
                trouble?.let { throw it }
                if (barred) throw PrintHostException("OctoPrint doesn't let this key read its terminal. The key's user needs the right to see it, under Access Control in OctoPrint's settings.")
                if (heard) return said.toList()
            }
            if (System.currentTimeMillis() > until) throw PrintHostException("OctoPrint doesn't tell what is said on its terminal")
            Thread.sleep(50)
        }
    }

    private fun wanted() = synchronized(this) { System.currentTimeMillis() - wanted < 8000 }

    private fun listen() {
        while (true) {
            // whoever asks after this starts the next one
            synchronized(this) { if (!wanted()) { listening = false; return } }
            try { session() } catch (e: Exception) {
                // the server forgets a listener that was away for some seconds: that alone is no trouble
                val real = (e as? PrintHostException)?.takeIf { it.code != 404 || !heard }
                    ?: (e as? java.io.IOException)?.let { PrintHostException("OctoPrint stopped telling what is said on its terminal") }
                if (real != null) synchronized(this) { trouble = real }
                Thread.sleep(1500)
            }
        }
    }

    private fun session() {
        val me = JSONObject(http.post("/api/login", JSONObject().put("passive", true)))
        val user = me.text("name"); val key = me.text("session")
        if (user.isEmpty() || key.isEmpty()) throw PrintHostException("OctoPrint shows its terminal to a user only. Make an application key for one in its settings.")
        val at = "/sockjs/%03d/%s".format(java.util.Locale.US, (0..999).random(), java.util.UUID.randomUUID().toString().replace("-", ""))
        if (!http.post("$at/xhr", "").startsWith("o")) throw PrintHostException("OctoPrint doesn't tell what is said on its terminal")
        fun tell(o: JSONObject) = http.post("$at/xhr_send", JSONArray().put(o.toString()).toString())
        tell(JSONObject().put("auth", "$user:$key"))
        tell(JSONObject().put("subscribe", JSONObject().put("state", JSONObject().put("logs", true).put("messages", false)).put("plugins", false).put("events", false)))
        while (wanted()) {
            val answer = http.post("$at/xhr", "")
            synchronized(this) { trouble = null }
            when (answer.firstOrNull()) {
                'a' -> JSONArray(answer.substring(1)).let { a -> for (i in 0 until a.length()) ((a.opt(i) as? String)?.let { JSONTokener(it).nextValue() } ?: a.opt(i)).let { it as? JSONObject }?.let(::hear) }
                'c' -> return
                else -> {}   // "h": nothing new, but still there
            }
        }
    }

    private fun hear(o: JSONObject) = synchronized(this) {
        if (o.has("reauthRequired")) throw PrintHostException("OctoPrint asked to sign in again", 404)
        val old = o.optJSONObject("history"); val news = old ?: o.optJSONObject("current") ?: return@synchronized
        news.optJSONObject("state")?.optJSONObject("flags")?.let { printing = it.optBoolean("printing") }
        val logs = news.optJSONArray("logs")
        // left out without a word for those who may not read them
        barred = logs == null
        if (logs == null) return@synchronized
        // what came before is told anew after a break
        if (old != null) said.clear()
        for (i in 0 until logs.length()) line(logs.optString(i))
        while (said.size > 300) said.removeAt(0)
        heard = true
    }

    /**
     * OctoPrint asks for temperatures and the like all the time, and tells every line of a print: what is shown is what
     * was typed here, what else is sent while nothing prints, and what the printer says beyond "ok".
     */
    private fun line(raw: String) {
        val sent = SENT.find(raw); val got = GOT.find(raw)
        val text = raw.substring((sent ?: got)?.range?.let { it.last + 1 } ?: 0).filter { !it.isISOControl() && it != '\uFFFD' }.trim()
        fun add(t: String, kind: ConsoleLine.Kind) { said.add(ConsoleLine(t, kind, System.currentTimeMillis() / 1000.0)) }
        when {
            text.isEmpty() -> {}
            sent != null -> {
                // the lines of a print are counted, also those told once it is over
                val counted = COUNTED.matchEntire(text)?.groupValues?.get(1); val line = counted ?: text
                val own = typed.remove(line.uppercase())
                if (own) heatAsked = line.equals("M105", true)
                if (own || (!printing && counted == null && !ROUTINE.containsMatchIn(line))) add(line, ConsoleLine.Kind.Sent)
            }
            got != null -> {
                if (text == "ok" || text == "wait" || text == "start" || QUIET.containsMatchIn(text)) return
                if (HEAT.containsMatchIn(text)) { if (heatAsked) add(text.removePrefix("ok").trim(), ConsoleLine.Kind.Said); heatAsked = false; return }
                add(text, if (text.startsWith("Error", true) || text.startsWith("!!")) ConsoleLine.Kind.Error else ConsoleLine.Kind.Said)
            }
            else -> { STATE.find(text)?.let { printing = it.groupValues[1] in AT_WORK }; add(text, ConsoleLine.Kind.Said) }
        }
    }

    private companion object {
        // the second form came with OctoPrint 2
        val SENT = Regex("^(Send: |>>> )")
        val GOT = Regex("^(Recv: |<<< )")
        /** A line with its number and checksum. */
        val COUNTED = Regex("N\\d+\\s+(.*?)\\s*\\*\\d+")
        val STATE = Regex("^Changing monitoring state from \".*\" to \"(.*?)\"")
        val AT_WORK = setOf("Starting", "Printing", "Pausing", "Resuming", "Finishing", "Cancelling")
        val ROUTINE = Regex("^(M105|M27|M110|M155)\\b")
        val HEAT = Regex("^(ok\\s+)?(B|C|T\\d*):\\s*-?\\d")
        val QUIET = Regex("^ok( [NPB]\\d+)+$|^(Not )?SD printing|^echo:\\s*busy")
    }
}
