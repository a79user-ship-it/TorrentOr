package com.example.torrentor

/**
 * The exact MediaInfo report (MediaArea's MediaInfoLib), the same text the
 * MediaInfo program and ruTorrent's mediainfo plugin show.
 * The native code lives in libmediainfo_jni.so, separate from the torrent engine.
 */
object MediaInfoNative {
    @Volatile private var state = 0   // 0 = not tried, 1 = loaded, -1 = missing

    @JvmStatic external fun inform(path: String, complete: Boolean): String
    @JvmStatic external fun version(): String

    private fun load(): Boolean {
        if (state == 0) {
            state = try {
                System.loadLibrary("mediainfo_jni")
                1
            } catch (_: Throwable) {
                -1
            }
        }
        return state == 1
    }

    /** The report for a file, or null when the library is missing or the file cannot be read. */
    fun report(path: String, complete: Boolean = false): String? {
        if (!load()) return null
        return try {
            val text = inform(path, complete)
            if (text.isBlank()) null else text
        } catch (_: Throwable) {
            null
        }
    }

    fun libraryVersion(): String {
        if (!load()) return ""
        return try { version() } catch (_: Throwable) { "" }
    }

    /**
     * The light report: only Android's own media tools (no native library), so it is
     * quick and always available, but shows less than the exact MediaInfo report.
     */
    fun lightReport(path: String): String? {
        val sb = StringBuilder()
        val file = java.io.File(path)
        fun line(k: String, v: String?) {
            if (!v.isNullOrBlank()) sb.append(k.padEnd(32)).append(": ").append(v).append('\n')
        }
        fun dur(ms: Long): String {
            val sec = ms / 1000
            val h = sec / 3600
            val m = (sec % 3600) / 60
            val r = sec % 60
            return if (h > 0) "%d h %02d min %02d s".format(h, m, r) else if (m > 0) "%d min %02d s".format(m, r) else "%d s %03d ms".format(r, ms % 1000)
        }
        fun size(b: Long): String = when {
            b >= 1L shl 30 -> "%.2f GiB".format(b / 1073741824.0)
            b >= 1L shl 20 -> "%.1f MiB".format(b / 1048576.0)
            else -> "%.1f KiB".format(b / 1024.0)
        }
        try {
            sb.append("General\n")
            line("Complete name", path)
            line("File size", size(file.length()))
            var durationMs = 0L
            try {
                val r = android.media.MediaMetadataRetriever()
                try {
                    r.setDataSource(path)
                    line("Format", r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_MIMETYPE))
                    durationMs = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    if (durationMs > 0) line("Duration", dur(durationMs))
                    val br = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
                    if (br != null && br > 0) line("Overall bit rate", "%d kb/s".format(br / 1000))
                    line("Title", r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE))
                    line("Album", r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM))
                    line("Performer", r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST))
                    line("Genre", r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_GENRE))
                    line("Recorded date", r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE))
                } finally {
                    try { r.release() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}

            val ex = android.media.MediaExtractor()
            try {
                ex.setDataSource(path)
                var v = 0; var a = 0; var t = 0
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(android.media.MediaFormat.KEY_MIME) ?: ""
                    fun int(k: String): Int? = if (f.containsKey(k)) try { f.getInteger(k) } catch (_: Throwable) { null } else null
                    fun lng(k: String): Long? = if (f.containsKey(k)) try { f.getLong(k) } catch (_: Throwable) { null } else null
                    sb.append('\n')
                    when {
                        mime.startsWith("video/") -> {
                            v++
                            sb.append(if (v > 1) "Video #$v\n" else "Video\n")
                            line("ID", (i + 1).toString())
                            line("Format", mime.removePrefix("video/"))
                            val w = int(android.media.MediaFormat.KEY_WIDTH)
                            val h = int(android.media.MediaFormat.KEY_HEIGHT)
                            if (w != null) line("Width", "$w pixels")
                            if (h != null) line("Height", "$h pixels")
                            val fr = int(android.media.MediaFormat.KEY_FRAME_RATE)
                            if (fr != null && fr > 0) line("Frame rate", "$fr FPS")
                            val b = int(android.media.MediaFormat.KEY_BIT_RATE)
                            if (b != null && b > 0) line("Bit rate", "%d kb/s".format(b / 1000))
                            val d = lng(android.media.MediaFormat.KEY_DURATION)
                            if (d != null && d > 0) line("Duration", dur(d / 1000))
                        }
                        mime.startsWith("audio/") -> {
                            a++
                            sb.append(if (a > 1) "Audio #$a\n" else "Audio\n")
                            line("ID", (i + 1).toString())
                            line("Format", mime.removePrefix("audio/"))
                            val ch = int(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                            if (ch != null) line("Channel(s)", "$ch channels")
                            val sr = int(android.media.MediaFormat.KEY_SAMPLE_RATE)
                            if (sr != null) line("Sampling rate", "%.1f kHz".format(sr / 1000.0))
                            val b = int(android.media.MediaFormat.KEY_BIT_RATE)
                            if (b != null && b > 0) line("Bit rate", "%d kb/s".format(b / 1000))
                            val d = lng(android.media.MediaFormat.KEY_DURATION)
                            if (d != null && d > 0) line("Duration", dur(d / 1000))
                            line("Language", if (f.containsKey(android.media.MediaFormat.KEY_LANGUAGE)) f.getString(android.media.MediaFormat.KEY_LANGUAGE) else null)
                        }
                        else -> {
                            t++
                            sb.append(if (t > 1) "Text #$t\n" else "Text\n")
                            line("ID", (i + 1).toString())
                            line("Format", mime.substringAfter('/'))
                            line("Language", if (f.containsKey(android.media.MediaFormat.KEY_LANGUAGE)) f.getString(android.media.MediaFormat.KEY_LANGUAGE) else null)
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { ex.release() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            return null
        }
        val out = sb.toString()
        return if (out.lines().count { it.contains(" : ") } <= 2) null else out
    }
}
