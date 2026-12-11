package com.example.torrentor

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

// Shared "serve a file while it is still downloading" logic, used by both the
// Web UI (/stream/) and the in-app player bridge (StreamServer). Before each
// chunk is read, the native side is asked to make the needed pieces urgent
// and we wait until they are on disk, so a half-downloaded file never serves
// zero-filled gaps.
object StreamSupport {

    // Files the user chose to stream despite the low-space warning.
    private val lowSpaceAllowed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun allowLowSpace(torrentIndex: Int, fileIndex: Int) {
        lowSpaceAllowed.add(torrentIndex.toString() + "/" + fileIndex.toString())
    }

    private fun isLowSpaceAllowed(torrentIndex: Int, fileIndex: Int): Boolean {
        return lowSpaceAllowed.contains(torrentIndex.toString() + "/" + fileIndex.toString())
    }

    class FileInfo(val file: File, val size: Long, val done: Long, val savePath: String)

    fun resolveFile(torrentIndex: Int, fileIndex: Int): FileInfo? {
        val savePath = try {
            TorrentNative.getTorrentSavePath(torrentIndex)
        } catch (e: Throwable) {
            ""
        }
        if (savePath.isBlank()) return null

        val prep = try {
            TorrentNative.streamPrepare(torrentIndex, fileIndex)
        } catch (e: Throwable) {
            "ERR|native error"
        }
        val prepParts = prep.split("|")
        if (prepParts.size < 3 || prepParts[0] != "OK") return null
        val size = prepParts[1].toLongOrNull() ?: return null
        val done = prepParts.getOrNull(3)?.toLongOrNull() ?: 0L

        val fileData = try {
            TorrentNative.getTorrentFilesByIndex(torrentIndex)
        } catch (e: Throwable) {
            ""
        }
        var relativePath: String? = null
        for (line in fileData.split("\n")) {
            if (line.isBlank()) continue
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) continue
            if (parts[0].toIntOrNull() == fileIndex) {
                relativePath = parts[1]
                break
            }
        }
        if (relativePath == null) return null
        return FileInfo(File(savePath, relativePath), size, done, savePath)
    }

    // Returns a human-readable problem if the phone does not have enough free
    // space to hold the rest of this file (plus a 100 MB margin), else null.
    private fun formatBytes(b: Long): String {
        val gb = b / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) String.format(java.util.Locale.US, "%.2f GB", gb)
        else String.format(java.util.Locale.US, "%d MB", b / (1024 * 1024))
    }

    fun spaceProblem(info: FileInfo): String? {
        return try {
            var dir = File(info.savePath)
            while (!dir.exists() && dir.parentFile != null) dir = dir.parentFile!!
            val free = android.os.StatFs(dir.path).availableBytes
            val missing = (info.size - info.done).coerceAtLeast(0L)
            val margin = 100L * 1024 * 1024
            if (free < missing + margin) {
                "Only " + formatBytes(free) + " free on this device. This stream may fail if space runs out."
            } else {
                null
            }
        } catch (e: Throwable) {
            null
        }
    }

    fun spaceProblem(torrentIndex: Int, fileIndex: Int): String? {
        val info = resolveFile(torrentIndex, fileIndex) ?: return null
        return spaceProblem(info)
    }

    fun contentType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "ogg", "oga", "opus" -> "audio/ogg"
            "aac" -> "audio/aac"
            "txt", "nfo", "sfv", "log", "md", "srt", "vtt", "ass", "ssa", "m3u", "cue",
            "xml", "json", "csv", "ini", "conf", "cfg", "yml", "yaml", "properties",
            "html", "htm", "css", "js", "java", "kt", "py", "sql", "gradle", "rc" -> "text/plain; charset=utf-8"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "wav" -> "audio/wav"
            else -> "application/octet-stream"
        }
    }

    private fun sendText(output: OutputStream, status: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        output.write(header.toByteArray(StandardCharsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    // Returns normally in every case; callers just close the socket after.
    fun serve(
        torrentIndex: Int,
        fileIndex: Int,
        rangeHeader: String?,
        output: OutputStream,
        asText: Boolean = false,
        headOnly: Boolean = false
    ) {
        val info = resolveFile(torrentIndex, fileIndex)
        if (info == null) {
            sendText(output, "404 Not Found", "Torrent or file not ready (metadata may still be loading)")
            return
        }

        val problem = spaceProblem(info)
        if (problem != null && info.done < info.size && info.size >= 50L * 1024 * 1024 && !isLowSpaceAllowed(torrentIndex, fileIndex)) {
            sendText(output, "507 Insufficient Storage", problem)
            return
        }

        val total = info.size
        var start = 0L
        var end = total - 1
        var partial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val rp = rangeHeader.removePrefix("bytes=").split("-", limit = 2)
            val rs = rp.getOrNull(0)?.trim()?.toLongOrNull()
            val re = rp.getOrNull(1)?.trim()?.toLongOrNull()
            if (rs != null) {
                start = rs
                end = re ?: (total - 1)
                partial = true
            } else if (re != null) {
                start = (total - re).coerceAtLeast(0)
                end = total - 1
                partial = true
            }
        }
        if (end > total - 1) end = total - 1
        if (start < 0) start = 0

        if (total > 0 && start > end) {
            output.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8))
            output.flush()
            return
        }

        val length = if (total == 0L) 0L else end - start + 1
        val header = StringBuilder()
        header.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        header.append("Content-Type: ${if (asText) "text/plain; charset=utf-8" else contentType(info.file.name)}\r\n")
        header.append("Accept-Ranges: bytes\r\n")
        header.append("Content-Length: $length\r\n")
        if (partial) header.append("Content-Range: bytes $start-$end/$total\r\n")
        header.append("Connection: close\r\n\r\n")
        output.write(header.toString().toByteArray(StandardCharsets.UTF_8))
        output.flush()

        if (length <= 0 || headOnly) return

        var pos = start
        var remaining = length
        val buffer = ByteArray(65536)
        var raf: RandomAccessFile? = null

        try {
            while (remaining > 0) {
                val chunk = if (remaining < buffer.size) remaining.toInt() else buffer.size

                // Wait (up to 60 s) for the pieces covering this chunk; give up quietly
                // so the player can retry instead of receiving corrupt bytes.
                val ready = try {
                    TorrentNative.streamWait(torrentIndex, fileIndex, pos, chunk.toLong(), 60000)
                } catch (e: Throwable) {
                    false
                }
                if (!ready) break

                if (raf == null) {
                    if (!info.file.exists()) break
                    raf = RandomAccessFile(info.file, "r")
                }
                raf.seek(pos)
                val n = raf.read(buffer, 0, chunk)
                if (n <= 0) break
                output.write(buffer, 0, n)
                pos += n
                remaining -= n
            }
            output.flush()
        } catch (e: Exception) {
            // Player closed the connection (seek/stop) - normal.
        } finally {
            try { raf?.close() } catch (_: Exception) {}
        }
    }
}


// The Library: every finished file of every torrent, found the same way for
// the app screen and the Web UI. Only files that are 100% downloaded and
// really exist on the phone are listed.
object LibraryScanner {

    class Item(
        val torrentIndex: Int,
        val fileIndex: Int,
        val relPath: String,
        val file: File,
        val size: Long,
        val modified: Long
    ) {
        val name: String = file.name
        val ext: String = file.extension.lowercase()
        val kind: String = LibraryScanner.kindOf(ext)
        val typeLabel: String = LibraryScanner.typeLabelOf(ext)
    }

    private val VIDEO = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "wmv", "flv", "ts", "mpg", "mpeg", "3gp")
    private val AUDIO = setOf("mp3", "m4a", "flac", "wav", "ogg", "oga", "aac", "opus", "wma")

    fun kindOf(ext: String): String = when {
        ext in VIDEO -> "video"
        ext in AUDIO -> "audio"
        else -> "other"
    }

    fun typeLabelOf(ext: String): String = when (ext) {
        in VIDEO -> "Video"
        in AUDIO -> "Audio"
        "apk", "xapk", "apks" -> "App"
        "nfo", "txt", "log", "md", "diz" -> "Text"
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> "Archive"
        "jpg", "jpeg", "png", "gif", "webp", "bmp" -> "Image"
        "srt", "ass", "ssa", "sub", "vtt" -> "Subtitle"
        "pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx" -> "Document"
        "iso", "img" -> "Disc image"
        "exe", "msi", "dmg" -> "Program"
        "" -> "File"
        else -> ext.uppercase()
    }

    // Everything finished, across all torrents. Slow-ish (file checks), so
    // call it off the main thread.
    fun scan(): List<Item> {
        val out = ArrayList<Item>()
        val status = try { TorrentNative.getDetailedStatus() } catch (_: Throwable) { "" }
        if (status.isBlank()) return out
        val count = status.lines().count { it.isNotBlank() }

        for (ti in 1..count) {
            try {
                val filesRaw = TorrentNative.getTorrentFilesByIndex(ti)
                if (filesRaw.isBlank() || filesRaw == "Metadata not ready" ||
                    filesRaw == "Invalid torrent" || filesRaw == "No files") continue
                val save = TorrentNative.getTorrentSavePath(ti)
                if (save.isBlank()) continue

                val percent = HashMap<Int, Int>()
                for (line in TorrentNative.getTorrentFileProgress(ti).lines()) {
                    val parts = line.split("|", limit = 5)
                    if (parts.size < 5) continue
                    val idx = parts[0].toIntOrNull() ?: continue
                    percent[idx] = parts[4].toIntOrNull() ?: 0
                }

                for (line in filesRaw.lines()) {
                    val parts = line.split("|", limit = 3)
                    if (parts.size < 3) continue
                    val fi = parts[0].toIntOrNull() ?: continue
                    if ((percent[fi] ?: 0) < 100) continue
                    val f = File(save, parts[1])
                    if (!f.isFile) continue
                    out.add(Item(ti, fi, parts[1], f, f.length(), f.lastModified()))
                }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    // ---- durations (video/audio), remembered so they are only read once
    private val durCache = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun durKey(item: Item): String =
        item.file.absolutePath + "|" + item.size + "|" + item.modified

    // -1 = not read yet, 0 = could not be read.
    fun cachedDurationMs(context: android.content.Context, item: Item): Long {
        val key = durKey(item)
        durCache[key]?.let { return it }
        val prefs = context.getSharedPreferences("library_durations", android.content.Context.MODE_PRIVATE)
        if (prefs.contains(key)) {
            val v = prefs.getLong(key, 0L)
            durCache[key] = v
            return v
        }
        return -1L
    }

    fun readDurationMs(context: android.content.Context, item: Item): Long {
        val known = cachedDurationMs(context, item)
        if (known >= 0L) return known
        val d = try {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(item.file.absolutePath)
                r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            } finally {
                try { r.release() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            0L
        }
        val key = durKey(item)
        durCache[key] = d
        context.getSharedPreferences("library_durations", android.content.Context.MODE_PRIVATE)
            .edit().putLong(key, d).apply()
        return d
    }

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return ""
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(java.util.Locale.US, "%d:%02d", m, s)
    }

    // Renames through the engine. Returns null on success, otherwise the
    // reason. The file itself is renamed a moment later by the engine.
    fun rename(torrentIndex: Int, fileIndex: Int, newName: String): String? {
        val n = newName.trim()
        if (n.isEmpty()) return "Name cannot be empty"
        if (n.contains('/') || n.contains('\\')) return "Name cannot contain / or \\"
        try {
            val filesRaw = TorrentNative.getTorrentFilesByIndex(torrentIndex)
            var rel: String? = null
            for (line in filesRaw.lines()) {
                val parts = line.split("|", limit = 3)
                if (parts.size < 3) continue
                if (parts[0].toIntOrNull() == fileIndex) { rel = parts[1]; break }
            }
            if (rel == null) return "File not found"
            val save = TorrentNative.getTorrentSavePath(torrentIndex)
            val old = File(save, rel)
            if (!old.isFile) return "File not found on the phone"
            if (old.name == n) return "That is already the name"
            if (File(old.parentFile, n).exists()) return "A file with that name already exists"
            val slash = rel.lastIndexOf('/')
            val newRel = if (slash >= 0) rel.substring(0, slash + 1) + n else n
            return if (TorrentNative.renameTorrentFile(torrentIndex, fileIndex, newRel)) null
            else "Could not rename file"
        } catch (e: Throwable) {
            return "Could not rename file"
        }
    }
}
