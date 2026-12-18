package com.tplayer.mediaplayer.playback

import java.net.URI

object PlaybackPolicy {
    val streamSchemes = setOf("https", "http", "rtsp")
    fun validateStream(value: String): String? = try {
        require(value.length in 1..32768 && value.none { it.code < 32 })
        val uri = URI(value.trim())
        when {
            uri.scheme?.lowercase() !in streamSchemes -> "Supported streams: HTTPS and RTSP. HTTP is blocked by the secure default."
            uri.scheme.equals("http", true) -> "Unencrypted HTTP is disabled. Use an HTTPS source."
            uri.host.isNullOrBlank() -> "Enter a complete stream URL with a host."
            uri.userInfo != null -> "Do not store passwords inside stream URLs."
            else -> null
        }
    } catch (_: Exception) { "Enter a valid URL." }
    fun queueError(uris: List<String>, titles: List<String>, mimes: List<String>): String? {
        if (uris.isEmpty() || uris.size > 1000) return "Choose between 1 and 1000 files. Split larger playlists."
        if (titles.size != uris.size || mimes.size != uris.size) return "Playlist metadata does not match its files."
        var chars = 0L
        for (index in uris.indices) {
            if (uris[index].length !in 1..32768 || titles[index].length > 1024 || mimes[index].length > 128) return "A playlist entry is too large."
            chars += uris[index].length + titles[index].length + mimes[index].length
            if (chars > 100000) return "Playlist metadata is too large for Android. Play a smaller selection."
        }
        return null
    }
    data class QueueWindow(val items: List<QueueEntry>, val index: Int)

    /** Preserve visible order, including previous files, within the existing Android IPC budget. */
    fun queueWindow(candidates: List<QueueEntry>, selected: QueueEntry): QueueWindow {
        val ordered = candidates.distinctBy { it.uri }
        val at = ordered.indexOfFirst { it.uri == selected.uri }
        if (at < 0) return QueueWindow(listOf(selected), 0)
        fun cost(entry: QueueEntry) = entry.uri.length.toLong() + entry.title.length + entry.mimeType.length
        fun valid(entry: QueueEntry) = entry.uri.length in 1..32768 && entry.title.length <= 1024 && entry.mimeType.length <= 128
        var chars = cost(selected)
        var first = at
        var end = at + 1
        while (first > 0 && at - first < 200) {
            val previous = ordered[first - 1]
            if (!valid(previous) || chars + cost(previous) > 20000) break
            chars += cost(previous); first--
        }
        while (end < ordered.size && end - first < 1000) {
            val next = ordered[end]
            if (!valid(next) || chars + cost(next) > 100000) break
            chars += cost(next); end++
        }
        // If we're near the end, use remaining capacity for earlier tracks.
        while (first > 0 && end - first < 1000) {
            val previous = ordered[first - 1]
            if (!valid(previous) || chars + cost(previous) > 100000) break
            chars += cost(previous); first--
        }
        return QueueWindow(ordered.subList(first, end).map { if (it.uri == selected.uri) selected else it }, at - first)
    }

    // Classification is for discovery/queueing, not a guarantee that a device can decode the file.
    enum class MediaKind { AUDIO, VIDEO }
    private val audioExtensions = setOf("mp3", "m4a", "m4b", "m4p", "aac", "adts", "flac", "wav", "wave", "ogg", "oga",
        "opus", "spx", "amr", "awb", "ac3", "eac3", "ec3", "ac4", "dts", "dtshd", "truehd", "thd", "wma", "aiff", "aif",
        "aifc", "alac", "ape", "mp2", "mpa", "mka", "au", "snd", "caf", "wv", "tta", "tak", "mpc", "ra", "mid", "midi", "mod", "s3m", "xm", "it")
    private val videoExtensions = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "mpeg", "mpg", "mpe", "ts", "mts", "m2ts", "m2v",
        "3gp", "3g2", "flv", "f4v", "wmv", "asf", "ogv", "vob", "rm", "rmvb", "divx", "mxf", "hevc", "h264", "h265")
    fun mediaKind(title: String, mime: String): MediaKind? {
        val type = mime.substringBefore(';').trim().lowercase(java.util.Locale.ROOT)
        if (type == "vnd.android.document/directory") return null
        if (type.startsWith("audio/")) return MediaKind.AUDIO
        if (type.startsWith("video/")) return MediaKind.VIDEO
        val extension = title.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        return when {
            extension in audioExtensions || type in setOf("application/ogg", "application/x-flac") -> MediaKind.AUDIO
            extension in videoExtensions -> MediaKind.VIDEO
            else -> null
        }
    }
    fun isPlayableFile(title: String, mime: String): Boolean = mediaKind(title, mime) != null
    fun resumePosition(position: Long, duration: Long): Long = when {
        position < 0 -> 0
        duration > 0 && position >= duration - 3000 -> 0
        else -> position
    }
    fun validLoop(a: Long, b: Long): Boolean = a >= 0 && b > a && b - a >= 500
}
