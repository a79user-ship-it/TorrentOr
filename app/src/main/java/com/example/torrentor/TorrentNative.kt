package com.example.torrentor

object TorrentNative {

    private fun plural(n: Long, one: String, many: String): String {
        return n.toString() + " " + (if (n == 1L) one else many)
    }

    // Same wording as the native duration text ("12 minutes 11 seconds").
    private fun spelledDuration(seconds: Long): String {
        if (seconds <= 0L) return "0 seconds"
        val d = seconds / 86400
        val h = (seconds % 86400) / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return when {
            d > 0 -> plural(d, "day", "days") + " " + plural(h, "hour", "hours") + " " +
                plural(m, "minute", "minutes") + " " + plural(s, "second", "seconds")
            h > 0 -> plural(h, "hour", "hours") + " " + plural(m, "minute", "minutes") + " " +
                plural(s, "second", "seconds")
            m > 0 -> plural(m, "minute", "minutes") + " " + plural(s, "second", "seconds")
            else -> plural(s, "second", "seconds")
        }
    }

    // The native text sometimes has no "Time to complete" line (the torrent
    // counts as finished from the moment it was added) and then "Elapsed"
    // keeps running for ever. The app's own record of when the torrent was
    // added and when it finished is used instead: "Elapsed" stops at
    // completion and "Time to complete" is added.
    fun fixTimeLines(text: String, context: android.content.Context, torrentIndex: Int): String {
        try {
            val lines = text.split("\n").toMutableList()

            fun firstTimeLine(): Int {
                for (i in lines.indices) {
                    val l = lines[i]
                    if (l.startsWith("Elapsed: ") || l.startsWith("Time active: ") ||
                        l.startsWith("Seeding time: ")) return i
                }
                return -1
            }

            // The engine already has the line: just move it to the top of
            // the purple lines.
            val existing = lines.indexOfFirst { it.startsWith("Time to complete: ") }
            if (existing >= 0) {
                val line = lines.removeAt(existing)
                val at = firstTimeLine()
                if (at < 0) return text
                lines.add(at, line)
                return lines.joinToString("\n")
            }

            val hash = getTorrentHash(torrentIndex)
            val key = hash.trim().lowercase().replace(Regex("[^a-z0-9]"), "")
            if (key.isBlank()) return text

            val prefs = context.getSharedPreferences("torrent_dates", android.content.Context.MODE_PRIVATE)
            val added = prefs.getLong("added_" + key, 0L)
            val completed = prefs.getLong("completed_" + key, 0L)
            if (added <= 0L || completed <= added) return text

            val dur = spelledDuration((completed - added) / 1000L)

            val elapsedAt = lines.indexOfFirst { it.startsWith("Elapsed: ") }
            if (elapsedAt >= 0) lines[elapsedAt] = "Elapsed: " + dur

            val at = firstTimeLine()
            if (at < 0) return text
            lines.add(at, "Time to complete: " + dur)
            return lines.joinToString("\n")
        } catch (_: Throwable) {
            return text
        }
    }

    // The native time lines carry "Last Seen Complete: @<epoch seconds>";
    // show it as the device's local date and time ("Never" when 0).
    fun localiseLastSeen(text: String): String {
        return Regex("Last Seen Complete: @(\\d+)").replace(text) { m ->
            val secs = m.groupValues[1].toLongOrNull() ?: 0L
            val shown = if (secs <= 0L) {
                "Never"
            } else {
                java.text.SimpleDateFormat("dd/MM/yyyy, HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date(secs * 1000L))
            }
            "Last Seen Complete: $shown"
        }
    }

    // A bare 40-char (v1) or 64-char (v2) hex hash, or a 32-char base32 v1
    // hash, becomes a magnet link; anything else already starting with
    // "magnet:" is returned as is.
    fun hashToMagnet(value: String): String {
        val v = value.trim()
        if (v.startsWith("magnet:", ignoreCase = true)) return v
        if (Regex("[0-9a-fA-F]{64}").matches(v)) return "magnet:?xt=urn:btmh:1220" + v.lowercase()
        if (Regex("1220[0-9a-fA-F]{64}").matches(v)) return "magnet:?xt=urn:btmh:" + v.lowercase()
        return "magnet:?xt=urn:btih:" + v
    }

    // "Info Hash v1" / "Info Hash v2" for the General tab: the hash when the
    // torrent has it, otherwise "N/A". Hybrid torrents have both.
    fun infoHashV1(hash: String, magnet: String): String {
        val m = Regex("btih:([0-9a-fA-F]{40})", RegexOption.IGNORE_CASE).find(magnet)
        if (m != null) return m.groupValues[1].lowercase()
        val h = hash.trim().lowercase()
        return if (Regex("[0-9a-f]{40}").matches(h)) h else "N/A"
    }

    fun infoHashV2(hash: String, magnet: String): String {
        v2HashFromMagnet(magnet)?.let { return it }
        val h = hash.trim().lowercase()
        return if (Regex("[0-9a-f]{64}").matches(h)) h else "N/A"
    }

    // The 64-hex SHA-256 (v2) info hash inside a magnet link, or null.
    fun v2HashFromMagnet(text: String): String? {
        val m = Regex("btmh:1220([0-9a-fA-F]{64})", RegexOption.IGNORE_CASE).find(text)
        return m?.groupValues?.get(1)?.lowercase()
    }

    init {
        System.loadLibrary("torrent-rasterbar")
        System.loadLibrary("torrentor")
    }

    external fun startSession(savePath: String)
    external fun addMagnet(magnet: String, savePath: String)
    external fun addMagnetPaused(magnet: String, savePath: String): Int
    external fun addTorrentFile(path: String, savePath: String)
    external fun addTorrentFilePaused(path: String, savePath: String)

    external fun addTorrentFileSelected(path: String, savePath: String, selectedIndexes: String)
    external fun addTorrentFileSelectedPaused(path: String, savePath: String, selectedIndexes: String)

    external fun setTorrentFilePriorities(index: Int, selectedIndexes: String)
    external fun getTorrentFiles(path: String): String
    external fun getDetailedStatus(): String
    // One line per torrent (same order as getDetailedStatus): "ratio|total size|uploaded".
    external fun getTorrentCardStats(): String

    external fun pauseAll()
    external fun resumeAll()
    external fun pauseTorrent(index: Int)
    external fun resumeTorrent(index: Int)
    external fun removeTorrent(index: Int, deleteFiles: Boolean)
    external fun removeAllTorrents(deleteFiles: Boolean)

    external fun getTorrentFilesByIndex(index: Int): String
    // Library: renames one file through the engine (newPath is relative to the
    // save folder). Returns false when the torrent or file is not available.
    external fun renameTorrentFile(index: Int, fileIndex: Int, newPath: String): Boolean
    // The absolute folder this torrent's files are (or will be) saved
    // into right now - read straight from the live libtorrent handle
    // (handle.status().save_path), so it's always accurate even after a
    // moveTorrentStorage() call. Empty string if the index is invalid.
    // Used by the Web UI to find a file's real path on disk for
    // streaming/downloading it (WebUiServer.kt).
    external fun getTorrentSavePath(index: Int): String
    external fun getTorrentFileProgress(index: Int): String
    // Per-file Seeds/Peers, the file-scoped equivalent of the torrent-level
    // Seeds/Peers count. Computed from currently connected peers' own
    // piece bitfields (libtorrent has no per-file counter for this), so
    // like the torrent-level count, it reflects only peers this device is
    // actually connected to right now, not the whole swarm. One line per
    // file: "index|seeds|peers|totalSeeds|totalPeers|uploading". totalSeeds/
    // totalPeers are the torrent's tracker-reported swarm size (same
    // numbers the main card's "Seeds X (Y)" already shows), repeated on
    // every file line since libtorrent has no per-file equivalent of that
    // total. uploading is the file-scoped version of the main card's
    // "Uploading to: N peer(s)" - connected peers we haven't choked that
    // still lack at least one piece of this file.
    external fun getTorrentFileSwarm(index: Int): String
    external fun getTorrentTrackers(index: Int): String
    external fun getTorrentTrackerStatus(index: Int): String
    external fun getTorrentWebSeeds(index: Int): String
    external fun getTorrentWebSeedCount(index: Int): String
    external fun getTorrentTrackerHost(index: Int): String
    external fun getTorrentTotalSize(index: Int): String
    external fun getTorrentPeers(index: Int): String
    external fun getTorrentPeerSources(index: Int): String
    external fun getTorrentMagnet(index: Int): String
    external fun getTorrentHash(index: Int): String
    external fun getTorrentComment(index: Int): String
    external fun getTorrentCreator(index: Int): String
    external fun getTorrentCreationDate(index: Int): String
    external fun isPrivateTorrent(index: Int): Boolean
    external fun getTorrentEncoding(index: Int): String
    external fun getTorrentSource(index: Int): String
    external fun getTorrentAvailability(index: Int): String
    external fun getTorrentPieceAvailability(index: Int): String
    external fun getTorrentSwarmHealth(index: Int): String
    external fun hasTorrentHash(hash: String): Boolean
    external fun getTorrentFileHash(path: String): String

    // Merges trackers from a .torrent path or magnet into an already-added
    // torrent: "OK|added|skipped", "PRIVATE" or "ERROR|message".
    external fun mergeTorrentTrackers(hash: String, source: String): String
    external fun addTorrentTracker(hash: String, url: String): String
    external fun removeTorrentTracker(hash: String, url: String): String
    external fun getTorrentTrackerUrls(index: Int): String
    external fun getTorrentUserTrackerUrls(index: Int): String
    external fun getTorrentCopyInfo(index: Int): String
    external fun addTorrentPeer(hash: String, ip: String, port: Int): String
    // Writes the torrent's metadata out as a real .torrent file into
    // destFolder (created if needed) and returns the full saved path, or
    // "" if the hash wasn't found or the torrent has no metadata yet (a
    // magnet link still resolving - not an error, just not ready).
    external fun saveTorrentFile(hash: String, destFolder: String): String
    external fun forceRecheck(index: Int)
    external fun forceReannounce(index: Int)
    external fun announceToAllTrackers(hash: String): Boolean
    external fun getTorrentPieces(index: Int): String
    external fun getTorrentPieceSize(index: Int): String

    // "OK|total|completed|pieceSize\n<one char per piece>" (2 = have,
    // 1 = downloading, 0 = missing, x = skipped) or a plain message.
    external fun getTorrentPieceStates(index: Int): String
    external fun getTorrentStatistics(index: Int): String

    // "Time active: ..." plus "Seeding time: ..." once seeding (General tab).
    external fun getTorrentTimeLines(index: Int): String
    external fun getGlobalStatistics(): String
    external fun getPortForwardingStatus(): String
    external fun getDhtStatus(): String
    external fun setDhtEnabled(enabled: Boolean)
    external fun getPexStatus(): String
    external fun setPexEnabled(enabled: Boolean)
    external fun getLsdStatus(): String
    external fun setLsdEnabled(enabled: Boolean)
    external fun setAnnounceToAllEnabled(enabled: Boolean)
    external fun getAnnounceToAllStatus(): String
    external fun getNetworkFeaturesStatus(): String

    // Feature 4: Connection settings (uTP/TCP/UPnP/NAT-PMP/listen port).
    // Safe to call before or after startSession() - see applyConnectionSettings
    // in torrentor.cpp for exactly how each case is handled.
    external fun applyConnectionSettings(
        utpIn: Boolean,
        utpOut: Boolean,
        tcpIn: Boolean,
        tcpOut: Boolean,
        upnpEnabled: Boolean,
        natpmpEnabled: Boolean,
        listenPort: Int
    )

    external fun getConnectionStatus(): String

    // Feature 3: Sequential Download & First/Last Piece Priority.
    // Identified by info-hash (never list index) per the project's
    // persistence rules. Each setter/getter returns false - never
    // throws - when the hash isn't found, or (first/last priority only)
    // when the torrent's metadata isn't ready yet; it never crashes.
    external fun setSequentialDownload(hash: String, enabled: Boolean): Boolean
    external fun streamPrepare(index: Int, fileIndex: Int): String
    external fun streamWait(index: Int, fileIndex: Int, offset: Long, length: Long, timeoutMs: Int): Boolean

    // Live numbers for the Streaming screen (read only). "OK|fileSize|firstPiece|
    // lastPiece|pieceLength|headHave|headTotal|tailHave|tailTotal|fileDone|
    // downRate|peers|status" or "ERR|reason".
    external fun streamStatus(index: Int, fileIndex: Int, headBytes: Long): String
    external fun getSequentialDownload(hash: String): Boolean
    external fun setTorrentDhtDisabled(hash: String, disabled: Boolean): Boolean
    external fun getTorrentDhtDisabled(hash: String): Boolean
    external fun setTorrentPexDisabled(hash: String, disabled: Boolean): Boolean
    external fun getTorrentPexDisabled(hash: String): Boolean
    external fun setTorrentLsdDisabled(hash: String, disabled: Boolean): Boolean
    external fun getTorrentLsdDisabled(hash: String): Boolean
    external fun setFirstLastPiecePriority(hash: String, enabled: Boolean): Boolean
    external fun getFirstLastPiecePriority(hash: String): Boolean

    // Feature 1: Speed Control (global limits + per-torrent override,
    // no scheduling). All limits are bytes/second; 0 means unlimited.
    // The per-torrent pair is identified by info-hash (never list
    // index) and returns "" from the getter / false from the setter -
    // never throws - when the hash isn't found.
    external fun applyGlobalSpeedLimits(uploadLimit: Int, downloadLimit: Int)

    // Network policy: pauses/resumes every transfer (not individual torrents).
    external fun setNetworkPaused(paused: Boolean)

    // Fast-resume data (which pieces are already on disk), so a restart or
    // restore does not have to re-check every file.
    external fun setResumeDataDir(dir: String)
    external fun saveResumeData(waitMs: Int): Int
    external fun getGlobalSpeedLimits(): String
    external fun setTorrentSpeedLimits(hash: String, uploadLimit: Int, downloadLimit: Int): Boolean
    external fun getTorrentSpeedLimits(hash: String): String

    // Feature 5: Custom Save Folder. Moves an already-added torrent's files
    // to a new folder. Identified by info-hash (never list index). The move
    // runs asynchronously in libtorrent - this call only issues it and
    // returns false - never throws - when the hash isn't found or newPath
    // is empty; success/failure is reported as an Execution Log line once
    // libtorrent finishes the move.
    external fun moveTorrentStorage(hash: String, newPath: String): Boolean
}

// Downloads a .torrent file from an http(s) link (used by the app and the
// Web UI). http links are tried as https first, because Android blocks
// plain http. Throws with a short message the user can read.
object TorrentLinkFetcher {

    fun fetch(link: String): ByteArray {
        val first = link.trim()
        val attempts = if (first.startsWith("http://", ignoreCase = true)) {
            listOf("https://" + first.substring(7), first)
        } else {
            listOf(first)
        }

        var last: Exception? = null

        for (u in attempts) {
            try {
                return fetchOne(u)
            } catch (e: Exception) {
                last = e
            }
        }

        throw last ?: Exception("Download failed")
    }

    private fun fetchOne(start: String): ByteArray {
        var url = start

        for (hop in 0..5) {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", "TorrentOr")
            c.setRequestProperty("Accept", "application/x-bittorrent,*/*")

            try {
                val code = c.responseCode

                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: throw Exception("Bad redirect")
                    if (loc.startsWith("magnet:", ignoreCase = true)) {
                        throw Exception("That link points to a magnet link - paste the magnet link instead")
                    }
                    url = java.net.URL(java.net.URL(url), loc).toString()
                    continue
                }

                if (code != 200) {
                    throw Exception("The server answered $code")
                }

                val max = 10 * 1024 * 1024
                val out = java.io.ByteArrayOutputStream()

                c.inputStream.use { ins ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > max) throw Exception("The file is too large for a .torrent")
                    }
                }

                val bytes = out.toByteArray()

                // A .torrent file is a bencoded dictionary, so it starts with 'd'.
                if (bytes.isEmpty() || bytes[0] != 'd'.code.toByte()) {
                    throw Exception("That link isn't a .torrent file")
                }

                return bytes
            } finally {
                c.disconnect()
            }
        }

        throw Exception("Too many redirects")
    }
}
