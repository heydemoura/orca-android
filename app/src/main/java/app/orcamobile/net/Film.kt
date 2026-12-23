package app.orcamobile.net

/** How a camera is mounted: its picture is turned by [degrees] to the right first, then mirrored. */
data class CameraTurn(val mirrored: Boolean = false, val upsideDown: Boolean = false, val degrees: Int = 0) {
    val none: Boolean get() = !mirrored && !upsideDown && degrees == 0
}

/** Video only a browser's engine plays. [url] is a whole address. Played by `ui/FilmView.kt`. */
data class Film(val kind: Kind, val url: String) {
    enum class Kind {
        /** WebRTC as camera-streamer (Crowsnest on a Raspberry Pi) sets it up. */
        Streamer,
        /** WebRTC by an offer and its answer (WHEP), as MediaMTX and go2rtc take it. */
        Whep,
        /** WebRTC by way of a Janus server. The address is the server's (`http` or `ws`) with the number of the stream at its end. */
        Janus,
        /** A video file or an HLS list. */
        Video,
        /** A whole page with the camera in it. */
        Page,
    }

    companion object {
        /** What the services Mainsail and Fluidd name in a webcam's settings come to; null for those that give plain pictures. */
        internal fun of(service: String, url: String): Film? = when (service) {
            "webrtc-camerastreamer" -> Film(Kind.Streamer, url)
            "webrtc-mediamtx" -> Film(Kind.Whep, url.trimEnd('/') + "/whep")
            "webrtc-go2rtc" -> Film(Kind.Whep, go2rtc(url))
            "webrtc-janus" -> Film(Kind.Janus, url.trimEnd('/')).takeIf { url == "/" || it.url.substringAfterLast('/').toLongOrNull() != null }
            "hlsstream", "html-video" -> Film(Kind.Video, url)
            "iframe" -> Film(Kind.Page, url)
            else -> null
        }

        /** go2rtc's address is written in several ways, all of which end in "?src=" and the camera's name: only its place matters. */
        private fun go2rtc(url: String): String {
            val path = url.substringBefore('?'); val asked = url.substringAfter('?', "")
            val start = path.indexOf("://").let { if (it < 0) 0 else it + 3 }
            val root = when {
                path.endsWith("/api/webrtc") -> path.removeSuffix("/api/webrtc")
                path.endsWith("/api/ws") -> path.removeSuffix("/api/ws")
                path.indexOf('/', start) >= 0 -> path.substringBeforeLast('/')
                else -> path
            }
            return "$root/api/webrtc" + if (asked.isEmpty()) "" else "?$asked"
        }
    }
}
