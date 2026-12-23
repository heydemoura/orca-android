package app.orcamobile.net

/** One of the cameras that look at a printer. Blocking; call off the main thread. */
abstract class Eye(val name: String) {
    /** How the camera's picture has to be turned. */
    open val turn: CameraTurn = CameraTurn()
    /** What tells it from another one, and from itself before its settings were changed. */
    open val id: String get() = name
    /** The camera's video where it isn't made of single pictures; null when [snapshot] and [stream] are all there is. */
    open fun film(): Film? = null
    /** A picture, or null when none comes. */
    abstract fun snapshot(): ByteArray?
    /**
     * The camera as moving pictures: every frame goes to [onFrame] until it answers false. Returns false when there are
     * none, for the caller to go on with single pictures. Call [snapshot] first: it finds the camera.
     */
    open fun stream(onFrame: (ByteArray) -> Boolean): Boolean = false
}

/**
 * A camera known by the addresses its settings give: [said] for single pictures and, for video only a browser's engine
 * plays, [service] and [video] (see [Film.of]). They are written for the printer's own web page and seldom whole.
 */
internal class WebEye(private val http: PrintHost, name: String, private val said: String?, override val turn: CameraTurn, private val service: String = "", private val video: String = "") : Eye(name) {
    private var found: String? = null
    private var sought = 0L
    override val id get() = listOf(name, said, turn, service, video).joinToString("\n")

    override fun film(): Film? = if (video.isBlank() || Film.of(service, "/") == null) null else Film.of(service, address(video.trim()))

    /** Without a host, Janus is where Mainsail looks for it: at its own port on the printer. */
    private fun address(at: String) = when {
        service != "webrtc-janus" -> http.whole(at)
        at.startsWith("ws://") || at.startsWith("wss://") -> at.replaceFirst("ws", "http").let { http.whole(it) }.replaceFirst("http", "ws")
        at.startsWith("http://") || at.startsWith("https://") -> http.whole(at)
        else -> "ws://" + java.net.URL(http.hostAddress).host + ":8188/" + at.trim('/')
    }

    /** The usual places are tried once, and the one that answers is kept. */
    override fun snapshot(): ByteArray? {
        found?.let { return http.bytes(it) }
        if (said == null) return null
        // looking for it asks several addresses that may each take their time not to answer: not at every picture
        val now = System.currentTimeMillis()
        if (sought != 0L && now - sought < 15_000) return null
        sought = now
        val tries = if (said.startsWith("http://") || said.startsWith("https://")) {
            val own = http.own(said)
            listOf(if (own == null) said else http.hostAddress + (if (own.port > 0) ":${own.port}" else "") + own.file) +
                (if (own != null) listOf(http.hostAddress + "/webcam" + own.file) else emptyList())
        } else {
            val path = if (said.startsWith("/")) said else "/$said"
            // the web page's own port, those of Creality's K1 pages, and, for the first camera only, the camera server itself
            listOf(http.hostAddress + path, http.hostAddress + ":4408" + path, http.hostAddress + ":4409" + path) +
                (if (path.startsWith("/webcam/") || path.startsWith("/webcam?")) listOf(http.hostAddress + ":8080/?action=snapshot") else emptyList())
        }
        // a web page answering in the camera's place (a printer's own page does, for any address) is not a picture
        for (url in tries) http.bytes(url)?.takeIf { Printer.isPicture(it) }?.let { found = url; return it }
        return null
    }

    /** The camera servers of such printers that give single pictures ("action=snapshot") give the same ones as an endless stream. */
    override fun stream(onFrame: (ByteArray) -> Boolean): Boolean {
        val url = found?.takeIf { it.contains("action=snapshot") }?.replace("action=snapshot", "action=stream") ?: return false
        return http.stream(url, onFrame)
    }
}
