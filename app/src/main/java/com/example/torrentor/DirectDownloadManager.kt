package com.example.torrentor

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

// =====================================================================
// Direct Download Engine (HTTP / HTTPS), IDM style.
//
// This file is completely separate from the libtorrent engine: it never
// touches torrentor.cpp, TorrentNative or TorrentService. It holds
//   - the data model (DirectItem / DirectSeg) and the saved state,
//   - DirectSettings (connection count, limits, retry, folder, ...),
//   - DirectDownloadManager (probe, queue, pause / resume / cancel / retry),
//   - one DirectJob per running download, with its worker threads,
//   - the foreground service + notification (DirectDownloadService.kt part
//     lives in DirectDownloadUi.kt's companion file section below).
//
// How a file is downloaded
//   1. The link is probed with "Range: bytes=0-0": redirects are followed,
//      the name comes from Content-Disposition or the URL, the size from
//      Content-Range (206) or Content-Length (200). Only a 206 answer with a
//      valid Content-Range counts as "supports ranges".
//   2. The file is pre-allocated as "<name>.part". Every segment is an
//      inclusive byte range [start, end] with a "written" pointer. Each
//      worker writes straight into the .part file at its own offset, so
//      there are no separate segment files to merge and ranges can never
//      overlap. All segment bookkeeping happens under one lock.
//   3. Custom N: N segments, N connections (as many as the server and the
//      device allow, and it says so when fewer could be opened).
//      Unlimited: starts with a few, then splits the biggest unfinished
//      range to add connections while the speed keeps improving.
//   4. Before the final rename every segment is checked: ranges must be
//      contiguous from byte 0 to the last byte and every segment's written
//      length must equal its range length. Only then is "<name>.part"
//      renamed to the real name and the download marked complete.
// =====================================================================

enum class DirectStatus { QUEUED, CHECKING, DOWNLOADING, PAUSED, COMPLETED, FAILED, CANCELLED }

class DirectException(message: String) : Exception(message)

/** One inclusive byte range of the file. end == Long.MAX_VALUE means "until the stream ends" (unknown size). */
class DirectSeg(
    @JvmField var start: Long,
    @JvmField var end: Long,
    @JvmField var next: Long,
    @JvmField var written: Long
) {
    /** The worker that currently downloads this segment (null = free). */
    @JvmField var owner: Any? = null

    /** Live values for the Peers tab (not saved). */
    @JvmField var prevW: Long = 0L
    @JvmField var bps: Long = 0L

    fun isDone(): Boolean = end != Long.MAX_VALUE && written > end
}

class DirectItem(val id: String) {
    /** "Stream while downloading": the file is downloaded in order, so a player can start before it is finished. Saved. */
    @Volatile var stream: Boolean = false

    // A single file inside a ZIP on a server: only its bytes are downloaded, then unpacked.
    @Volatile var zipEntry: Boolean = false
    @Volatile var zipPath: String = ""
    @Volatile var zipLocal: Long = 0L          // where the entry's local header is in the ZIP
    @Volatile var zipBase: Long = -1L          // where its data starts in the ZIP (found when the download starts)
    @Volatile var zipRemoteTotal: Long = -1L   // size of the whole ZIP on the server
    @Volatile var zipMethod: Int = 0           // 0 = stored, 8 = deflated
    @Volatile var zipCrc: Long = -1L
    @Volatile var zipUSize: Long = -1L         // size after unpacking
    @Volatile var zipGroup: String = ""        // the saved list of all files of that ZIP (shared by its entries)

    /** Where the player is reading now (live, not saved). The download works from here forward. */
    @Volatile var playPos: Long = 0L

    /** How many player connections are waiting for data that is not downloaded yet (live). */
    val seekWait = AtomicInteger(0)

    @Volatile var url: String = ""
    @Volatile var finalUrl: String = ""
    @Volatile var fileName: String = ""
    @Volatile var folder: String = ""
    @Volatile var total: Long = -1L
    @Volatile var acceptRanges: Boolean = false
    @Volatile var probed: Boolean = false
    @Volatile var status: DirectStatus = DirectStatus.QUEUED
    @Volatile var error: String? = null
    @Volatile var note: String? = null
    @Volatile var unlimited: Boolean = false
    @Volatile var customConn: Int = 8
    /** Speed limit of this download alone in KB per second; 0 = none (only the global limit applies). */
    @Volatile var speedLimitKBps: Int = 0
    val itemLimitLock = Any()
    var itemLimitNextNs = 0L
    /** Backup links for the same file (the link in use is [url]); the ones that failed are listed apart. */
    val mirrors = java.util.concurrent.CopyOnWriteArrayList<String>()
    val mirrorFailed = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** When it finishes: show a notification, open the file, unzip it (and delete the .zip afterwards). */
    @Volatile var finNotify: Boolean = true
    @Volatile var finOpen: Boolean = false
    @Volatile var finUnzip: Boolean = false
    @Volatile var finDelZip: Boolean = false
    /** What the unzip did, for the General tab ("" = nothing yet). */
    @Volatile var finResult: String = ""
    /** Checksum: algorithm ("" = none, "MD5", "SHA-1", "SHA-256"), the value to compare with, check when finished. */
    @Volatile var checksumAlgo: String = ""
    @Volatile var checksumExpected: String = ""
    @Volatile var checksumAuto: Boolean = false
    /** "" = not checked, "RUNNING", "OK", "BAD" or "CALC" (calculated, nothing to compare with). */
    @Volatile var checksumState: String = ""
    @Volatile var checksumCalc: String = ""
    /** True while the download waits because the network is not the allowed kind (not saved). */
    @Volatile var netPaused: Boolean = false
    /** 0 = Low, 1 = Normal, 2 = High. Higher priority starts first when downloads are waiting. */
    @Volatile var priority: Int = 1
    @Volatile var createdAt: Long = System.currentTimeMillis()
    /** Place in the queue: smaller starts first (inside the same priority). New downloads go to the end. */
    @Volatile var queueOrder: Long = System.currentTimeMillis()
    @Volatile var completedAt: Long = 0L

    // Saved: the user's note, running totals and what the server told us.
    @Volatile var comment: String = ""
    @Volatile var activeMs: Long = 0L
    @Volatile var retriesTotal: Int = 0
    @Volatile var dropsTotal: Int = 0
    @Volatile var resumes: Int = 0
    @Volatile var peakBps: Long = 0L
    @Volatile var httpCode: Int = 0
    @Volatile var serverHost: String = ""
    @Volatile var serverIp: String = ""
    @Volatile var contentType: String = ""
    @Volatile var lastModified: String = ""
    @Volatile var etag: String = ""
    @Volatile var serverHeader: String = ""
    @Volatile var redirects: String = ""

    // Live (not saved): this run's counters, the server limit found, and the graph history.
    @Volatile var serverLimit: Int = 0
    @Volatile var runStartMs: Long = 0L
    val attempts = AtomicInteger(0)
    val accepted = AtomicInteger(0)
    val dropCount = AtomicInteger(0)
    val retryCount = AtomicInteger(0)
    private val samples = ArrayList<LongArray>()

    fun addSample(speed: Long, conns: Int) {
        synchronized(samples) {
            samples.add(longArrayOf(System.currentTimeMillis(), speed, conns.toLong()))
            while (samples.size > 120) samples.removeAt(0)
        }
    }

    fun sampleList(): List<LongArray> = synchronized(samples) { ArrayList(samples) }

    fun clearSamples() { synchronized(samples) { samples.clear() } }

    fun timeActiveMs(): Long =
        activeMs + (if (runStartMs > 0L && isRunning()) System.currentTimeMillis() - runStartMs else 0L)

    val lock = Any()
    var segs: ArrayList<DirectSeg> = ArrayList()

    // Live values (not saved)
    @Volatile var activeConns: Int = 0
    @Volatile var speedBps: Long = 0L
    @Volatile var avgBps: Long = 0L
    @Volatile var etaSec: Long = -1L

    // 0 = run, 1 = pause, 2 = cancel, 3 = delete (remove entry), 4 = delete + remove the finished file
    @Volatile var stopFlag: Int = 0

    /** Connections that are open right now, so Pause can close them at once. */
    val conns: MutableSet<HttpURLConnection> = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    /** How many bytes can be read right now, one after the other, starting at `pos`. */
    fun contiguousFrom(pos: Long): Long {
        if (pos < 0L) return 0L
        synchronized(lock) {
            var p = pos
            var guard = 0
            while (guard < 100000) {
                guard++
                var hit: DirectSeg? = null
                for (s in segs) {
                    if (p >= s.start && (s.end == Long.MAX_VALUE || p <= s.end)) { hit = s; break }
                }
                if (hit == null) break
                val w = hit.written
                if (w <= p) break
                p = w
                if (!hit.isDone()) break
            }
            return p - pos
        }
    }

    /**
     * The player jumped to `pos`, which nobody has reached yet: a new range starts exactly there,
     * so the download begins at the spot the player needs. Returns true if a range was cut.
     */
    fun splitAtForSeek(pos: Long): Boolean {
        synchronized(lock) {
            for (i in segs.indices) {
                val s = segs[i]
                if (s.end == Long.MAX_VALUE || s.isDone()) continue
                if (pos < s.start || pos > s.end) continue
                val from = if (s.owner != null) s.next else s.written
                if (pos - from < 256L * 1024L) return false
                val fresh = DirectSeg(pos, s.end, pos, pos)
                s.end = pos - 1L
                segs.add(i + 1, fresh)
                return true
            }
            return false
        }
    }

    /** Cuts the unfinished ranges into small chunks, so the connections fill the file in order. Returns true if anything was cut. */
    fun chunkForStream(): Boolean {
        if (total <= 0L) return false
        synchronized(lock) {
            val chunk = DirectStream.chunkSize(total)
            var changed = false
            var i = 0
            while (i < segs.size) {
                val s = segs[i]
                if (s.end != Long.MAX_VALUE && !s.isDone()) {
                    val from = if (s.owner != null) s.next else s.written
                    if (s.end - from + 1L > chunk + chunk / 2L) {
                        val cut = from + chunk
                        val fresh = DirectSeg(cut, s.end, cut, cut)
                        s.end = cut - 1L
                        segs.add(i + 1, fresh)
                        changed = true
                    }
                }
                i++
            }
            return changed
        }
    }

    fun downloadedBytes(): Long = synchronized(lock) {
        var sum = 0L
        for (s in segs) sum += (s.written - s.start)
        if (status == DirectStatus.COMPLETED && total > 0) total else sum
    }

    fun isRunning(): Boolean =
        status == DirectStatus.CHECKING || status == DirectStatus.DOWNLOADING

    fun isActiveOrQueued(): Boolean = isRunning() || status == DirectStatus.QUEUED

    fun connectionLabel(): String =
        if (unlimited) "Unlimited" else "Custom ($customConn)"

    fun speedLimitLabel(): String = DirectFormat.limit(speedLimitKBps)

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("url", url)
        o.put("finalUrl", finalUrl)
        o.put("fileName", fileName)
        o.put("folder", folder)
        o.put("total", total)
        o.put("acceptRanges", acceptRanges)
        o.put("probed", probed)
        o.put("status", status.name)
        o.put("error", error ?: JSONObject.NULL)
        o.put("unlimited", unlimited)
        o.put("customConn", customConn)
        o.put("speedLimit", speedLimitKBps)
        val mirA = org.json.JSONArray(); for (mu in mirrors) mirA.put(mu)
        val mirF = org.json.JSONArray(); for (mu in mirrorFailed) mirF.put(mu)
        o.put("mirrors", mirA)
        o.put("mirrorFailed", mirF)
        o.put("finNotify", finNotify)
        o.put("finOpen", finOpen)
        o.put("finUnzip", finUnzip)
        o.put("finDelZip", finDelZip)
        o.put("finResult", if (finResult.startsWith("Unzipping")) "" else finResult)
        o.put("csAlgo", checksumAlgo)
        o.put("csExpected", checksumExpected)
        o.put("csAuto", checksumAuto)
        o.put("csState", if (checksumState == "RUNNING") "" else checksumState)
        o.put("csCalc", checksumCalc)
        o.put("priority", priority)
        o.put("stream", stream)
        if (zipEntry) {
            o.put("zipEntry", true)
            o.put("zipPath", zipPath)
            o.put("zipLocal", zipLocal)
            o.put("zipBase", zipBase)
            o.put("zipRemoteTotal", zipRemoteTotal)
            o.put("zipMethod", zipMethod)
            o.put("zipCrc", zipCrc)
            o.put("zipUSize", zipUSize)
            o.put("zipGroup", zipGroup)
        }
        o.put("comment", comment)
        o.put("activeMs", activeMs)
        o.put("retriesTotal", retriesTotal)
        o.put("dropsTotal", dropsTotal)
        o.put("resumes", resumes)
        o.put("peakBps", peakBps)
        o.put("httpCode", httpCode)
        o.put("serverHost", serverHost)
        o.put("serverIp", serverIp)
        o.put("contentType", contentType)
        o.put("lastModified", lastModified)
        o.put("etag", etag)
        o.put("serverHeader", serverHeader)
        o.put("redirects", redirects)
        o.put("createdAt", createdAt)
        o.put("queueOrder", queueOrder)
        o.put("completedAt", completedAt)
        val arr = JSONArray()
        synchronized(lock) {
            for (s in segs) {
                val e = JSONArray()
                e.put(s.start)
                e.put(if (s.end == Long.MAX_VALUE) -1L else s.end)
                e.put(s.written)
                arr.put(e)
            }
        }
        o.put("segs", arr)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): DirectItem {
            val item = DirectItem(o.getString("id"))
            item.url = o.optString("url", "")
            item.finalUrl = o.optString("finalUrl", "")
            item.fileName = o.optString("fileName", "download")
            item.folder = o.optString("folder", "")
            item.total = o.optLong("total", -1L)
            item.acceptRanges = o.optBoolean("acceptRanges", false)
            item.probed = o.optBoolean("probed", false)
            item.status = try {
                DirectStatus.valueOf(o.optString("status", "PAUSED"))
            } catch (e: Exception) {
                DirectStatus.PAUSED
            }
            item.error = if (o.isNull("error")) null else o.optString("error")
            item.unlimited = o.optBoolean("unlimited", false)
            item.customConn = o.optInt("customConn", 8).coerceAtLeast(1)
            item.speedLimitKBps = o.optInt("speedLimit", 0).coerceAtLeast(0)
            o.optJSONArray("mirrors")?.let { a -> for (k in 0 until a.length()) item.mirrors.add(a.getString(k)) }
            o.optJSONArray("mirrorFailed")?.let { a -> for (k in 0 until a.length()) item.mirrorFailed.add(a.getString(k)) }
            item.finNotify = o.optBoolean("finNotify", true)
            item.finOpen = o.optBoolean("finOpen", false)
            item.finUnzip = o.optBoolean("finUnzip", false)
            item.finDelZip = o.optBoolean("finDelZip", false)
            item.finResult = o.optString("finResult", "")
            item.checksumAlgo = o.optString("csAlgo", "")
            item.checksumExpected = o.optString("csExpected", "")
            item.checksumAuto = o.optBoolean("csAuto", false)
            item.checksumState = o.optString("csState", "")
            item.checksumCalc = o.optString("csCalc", "")
            item.priority = o.optInt("priority", 1).coerceIn(0, 2)
            item.stream = o.optBoolean("stream", false)
            item.zipEntry = o.optBoolean("zipEntry", false)
            if (item.zipEntry) {
                item.zipPath = o.optString("zipPath", "")
                item.zipLocal = o.optLong("zipLocal", 0L)
                item.zipBase = o.optLong("zipBase", -1L)
                item.zipRemoteTotal = o.optLong("zipRemoteTotal", -1L)
                item.zipMethod = o.optInt("zipMethod", 0)
                item.zipCrc = o.optLong("zipCrc", -1L)
                item.zipUSize = o.optLong("zipUSize", -1L)
                item.zipGroup = o.optString("zipGroup", "")
            }
            item.comment = o.optString("comment", "")
            item.activeMs = o.optLong("activeMs", 0L)
            item.retriesTotal = o.optInt("retriesTotal", 0)
            item.dropsTotal = o.optInt("dropsTotal", 0)
            item.resumes = o.optInt("resumes", 0)
            item.peakBps = o.optLong("peakBps", 0L)
            item.httpCode = o.optInt("httpCode", 0)
            item.serverHost = o.optString("serverHost", "")
            item.serverIp = o.optString("serverIp", "")
            item.contentType = o.optString("contentType", "")
            item.lastModified = o.optString("lastModified", "")
            item.etag = o.optString("etag", "")
            item.serverHeader = o.optString("serverHeader", "")
            item.redirects = o.optString("redirects", "")
            item.createdAt = o.optLong("createdAt", System.currentTimeMillis())
            item.queueOrder = o.optLong("queueOrder", item.createdAt)
            item.completedAt = o.optLong("completedAt", 0L)
            val arr = o.optJSONArray("segs")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONArray(i)
                    val s = e.getLong(0)
                    var en = e.getLong(1)
                    if (en < 0) en = Long.MAX_VALUE
                    val w = e.getLong(2).coerceAtLeast(s)
                    item.segs.add(DirectSeg(s, en, w, w))
                }
            }
            return item
        }
    }
}

/** User settings for direct downloads. */
class DirectSettings(private val ctx: Context) {
    private fun p() = ctx.getSharedPreferences("direct_downloads", Context.MODE_PRIVATE)

    /** true = "Unlimited", false = "Custom" (customConnections). */
    var unlimited: Boolean
        get() = p().getBoolean("unlimited", false)
        set(v) { p().edit().putBoolean("unlimited", v).apply() }

    /** The "Stream while downloading" tick of the Add dialog, remembered for the next download. */
    var lastStream: Boolean
        get() = p().getBoolean("last_stream", false)
        set(v) { p().edit().putBoolean("last_stream", v).apply() }

    /** Any whole number from 1 up. There is no ceiling. */
    var customConnections: Int
        get() = p().getInt("custom_conn", 8).coerceAtLeast(1)
        set(v) { p().edit().putInt("custom_conn", v.coerceAtLeast(1)).apply() }

    var maxSimultaneous: Int
        get() = p().getInt("max_sim", 3).coerceAtLeast(1)
        set(v) { p().edit().putInt("max_sim", v.coerceAtLeast(1)).apply() }

    /** KB per second for all direct downloads together; 0 = no limit. */
    var speedLimitKBps: Int
        get() = p().getInt("speed_limit_kbps", 0).coerceAtLeast(0)
        set(v) { p().edit().putInt("speed_limit_kbps", v.coerceAtLeast(0)).apply() }

    /** "follow" = the Connection screen's choice, else "both", "wifi_only" or "mobile_only". */
    var networkMode: String
        get() = p().getString("direct_network_mode", "follow") ?: "follow"
        set(v) { p().edit().putString("direct_network_mode", if (v == "both" || v == "wifi_only" || v == "mobile_only") v else "follow").apply() }

    var autoRetry: Boolean
        get() = p().getBoolean("auto_retry", true)
        set(v) { p().edit().putBoolean("auto_retry", v).apply() }

    var maxRetries: Int
        get() = p().getInt("max_retries", 5).coerceAtLeast(1)
        set(v) { p().edit().putInt("max_retries", v.coerceAtLeast(1)).apply() }

    /** Empty = use the app's normal save folder. */
    var defaultFolder: String
        get() = p().getString("default_folder", "") ?: ""
        set(v) { p().edit().putString("default_folder", v.trim()).apply() }

    var autoResume: Boolean
        get() = p().getBoolean("auto_resume", true)
        set(v) { p().edit().putBoolean("auto_resume", v).apply() }

    /** What happens when a new download finishes (each download can change it for itself). */
    var finNotify: Boolean
        get() = p().getBoolean("fin_notify", true)
        set(v) { p().edit().putBoolean("fin_notify", v).apply() }
    /** Checksum calculated for every new download when it finishes: "" = off, else MD5 / SHA-1 / SHA-256. */
    var csDefault: String
        get() = p().getString("cs_default", "") ?: ""
        set(v) { p().edit().putString("cs_default", if (v == "MD5" || v == "SHA-1" || v == "SHA-256") v else "").apply() }
    /** Which alerts to show, and whether they make a sound. */
    var notifyStarted: Boolean
        get() = p().getBoolean("n_started", true)
        set(v) { p().edit().putBoolean("n_started", v).apply() }
    var notifyDone: Boolean
        get() = p().getBoolean("n_done", true)
        set(v) { p().edit().putBoolean("n_done", v).apply() }
    var notifyFailed: Boolean
        get() = p().getBoolean("n_failed", true)
        set(v) { p().edit().putBoolean("n_failed", v).apply() }
    var notifySound: Boolean
        get() = p().getBoolean("n_sound", true)
        set(v) { p().edit().putBoolean("n_sound", v).apply() }
    var notifySilent: Boolean
        get() = p().getBoolean("n_silent", false)
        set(v) { p().edit().putBoolean("n_silent", v).apply() }
    var finOpen: Boolean
        get() = p().getBoolean("fin_open", false)
        set(v) { p().edit().putBoolean("fin_open", v).apply() }
    var finUnzip: Boolean
        get() = p().getBoolean("fin_unzip", false)
        set(v) { p().edit().putBoolean("fin_unzip", v).apply() }
    var finDelZip: Boolean
        get() = p().getBoolean("fin_delzip", false)
        set(v) { p().edit().putBoolean("fin_delzip", v).apply() }
}

class DirectProbe(
    val finalUrl: String,
    val fileName: String,
    val size: Long,
    val acceptRanges: Boolean,
    val error: String?,
    /** true when the link is a web page (HTML) and not a file */
    val isPage: Boolean = false,
    val httpCode: Int = 0,
    val contentType: String = "",
    val lastModified: String = "",
    val etag: String = "",
    val serverHeader: String = "",
    val ip: String = "",
    val redirects: List<String> = emptyList()
)

private class ContentRange(val start: Long, val end: Long, val total: Long)

object DirectDownloadManager {

    private const val UA = "Mozilla/5.0 (Linux; Android) TorrentOr"
    private const val BUF = 64 * 1024

    /** A range is never split into pieces smaller than this. */
    const val MIN_SPLIT = 256L * 1024L

    private const val OUT_DONE = 0
    private const val OUT_RETRY = 1
    private const val OUT_LIMIT = 2
    private const val OUT_FATAL = 3
    private const val OUT_STOPPED = 4
    private const val OUT_FALLBACK = 5

    private var appContext: Context? = null
    private var settingsObj: DirectSettings? = null
    private var inited = false

    val items: CopyOnWriteArrayList<DirectItem> = CopyOnWriteArrayList()
    private val jobs = ConcurrentHashMap<String, DirectJob>()
    private val main = Handler(Looper.getMainLooper())

    private val limiterLock = Any()
    private var limiterNextNs = 0L

    private var fdLimitCache = -1

    val settings: DirectSettings
        get() = settingsObj ?: throw IllegalStateException("DirectDownloadManager.init was not called")

    @Synchronized
    fun init(ctx: Context) {
        if (inited) return
        appContext = ctx.applicationContext
        settingsObj = DirectSettings(ctx.applicationContext)
        loadSaved()
        inited = true
        startNetworkWatcher(ctx.applicationContext)
        schedule()
    }

    fun isInited(): Boolean = inited

    // ------------------------------------------------------------------
    // Saved state
    // ------------------------------------------------------------------

    private fun stateDir(): File {
        val d = File(appContext!!.filesDir, "direct_downloads")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun loadSaved() {
        val files = stateDir().listFiles { f -> f.name.endsWith(".json") } ?: return
        val loaded = ArrayList<DirectItem>()
        for (f in files) {
            try {
                val item = DirectItem.fromJson(JSONObject(f.readText()))
                // Anything that was running when the app died is resumed (or
                // paused, if automatic resume is switched off).
                if (item.status == DirectStatus.QUEUED ||
                    item.status == DirectStatus.CHECKING ||
                    item.status == DirectStatus.DOWNLOADING
                ) {
                    item.status = if (settings.autoResume) DirectStatus.QUEUED else DirectStatus.PAUSED
                }
                loaded.add(item)
            } catch (e: Exception) {
                // A damaged state file is skipped; it never blocks the others.
            }
        }
        loaded.sortWith(compareBy<DirectItem>({ it.queueOrder }, { it.createdAt }))
        items.addAll(loaded)
    }

    fun save(item: DirectItem) {
        try {
            val dir = stateDir()
            val tmp = File(dir, item.id + ".json.tmp")
            val dst = File(dir, item.id + ".json")
            tmp.writeText(item.toJson().toString())
            if (!tmp.renameTo(dst)) {
                dst.delete()
                tmp.renameTo(dst)
            }
        } catch (e: Exception) {
            // Saving is best effort; the download itself carries on.
        }
    }

    private fun deleteSaved(item: DirectItem) {
        try {
            File(stateDir(), item.id + ".json").delete()
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------------
    // Names
    // ------------------------------------------------------------------

    fun sanitizeName(raw: String?): String {
        var n = (raw ?: "").replace('\\', '/').substringAfterLast('/')
        val sb = StringBuilder()
        for (ch in n) {
            if (ch.code < 32) continue
            if ("<>:\"|?*".indexOf(ch) >= 0) continue
            sb.append(ch)
        }
        n = sb.toString().trim()
        n = n.trimStart('.').trimEnd('.', ' ')
        if (n.isEmpty()) n = "download"
        if (n.length > 180) {
            val ext = if (n.contains('.')) n.substringAfterLast('.') else ""
            n = if (ext.isNotEmpty() && ext.length <= 12) n.take(160) + "." + ext else n.take(180)
        }
        return n
    }

    private fun normUrl(u: String): String = u.trim().substringBefore('#')

    /** The download already in the list for this link (cancelled ones don't count), or null. */
    fun findDuplicate(url: String, zipLocal: Long = -1L): DirectItem? {
        val n = normUrl(url)
        if (n.isEmpty()) return null
        for (it in items) {
            if (it.status == DirectStatus.CANCELLED) continue
            // A file inside a ZIP is only the same download when it is the same entry.
            if (zipLocal >= 0L) {
                if (!it.zipEntry || it.zipLocal != zipLocal) continue
            } else if (it.zipEntry) continue
            if (normUrl(it.url) == n || normUrl(it.finalUrl) == n) return it
        }
        return null
    }

    fun duplicateMessage(d: DirectItem): String = "Download already added: " + d.fileName

    fun uniqueName(folder: String, name: String, selfId: String?): String {
        fun taken(n: String): Boolean {
            if (File(folder, n).exists() || File(folder, "$n.part").exists()) return true
            for (it in items) {
                if (it.id != selfId && it.folder == folder && it.fileName == n &&
                    it.status != DirectStatus.CANCELLED
                ) return true
            }
            return false
        }
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (i < 10000) {
            val cand = "$base ($i)$ext"
            if (!taken(cand)) return cand
            i++
        }
        return base + "-" + System.currentTimeMillis() + ext
    }

    private fun nameFromDisposition(h: String?): String? {
        if (h == null) return null
        try {
            val star = Regex("filename\\*\\s*=\\s*([^']*)'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(h)
            if (star != null) {
                val cs = star.groupValues[1].trim().ifBlank { "UTF-8" }
                val enc = star.groupValues[2].trim().trim('"').replace("+", "%2B")
                val dec = URLDecoder.decode(enc, cs)
                if (dec.isNotBlank()) return dec
            }
            val quoted = Regex("filename\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(h)
            if (quoted != null && quoted.groupValues[1].isNotBlank()) return quoted.groupValues[1]
            val plain = Regex("filename\\s*=\\s*([^;]+)", RegexOption.IGNORE_CASE).find(h)
            if (plain != null && plain.groupValues[1].isNotBlank()) return plain.groupValues[1].trim()
        } catch (e: Exception) {
        }
        return null
    }

    private fun nameFromUrl(u: String): String? {
        return try {
            val path = URL(u).path ?: return null
            val last = path.substringAfterLast('/')
            if (last.isBlank()) null else URLDecoder.decode(last.replace("+", "%2B"), "UTF-8")
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    /** Opens the link, following redirects by hand (also http -> https). */
    private fun openFollow(startUrl: String, range: String?, item: DirectItem?, chain: MutableList<String>? = null): HttpURLConnection {
        var cur = startUrl
        var hops = 0
        while (hops <= 10) {
            val u = URL(cur)
            val proto = u.protocol.lowercase()
            if (proto != "http" && proto != "https") {
                throw DirectException("Unsupported link type \"$proto\". Only http and https links work.")
            }
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept-Encoding", "identity")
            c.setRequestProperty("Accept", "*/*")
            if (range != null) c.setRequestProperty("Range", range)
            item?.conns?.add(c)
            val code: Int
            try {
                code = c.responseCode
            } catch (e: Exception) {
                item?.conns?.remove(c)
                try { c.disconnect() } catch (_: Exception) {}
                throw e
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = c.getHeaderField("Location")
                item?.conns?.remove(c)
                try { c.disconnect() } catch (_: Exception) {}
                if (loc.isNullOrBlank()) throw DirectException("The server redirected without saying where to")
                cur = URL(u, loc).toString()
                chain?.add(cur)
                hops++
                continue
            }
            return c
        }
        throw DirectException("Too many redirects")
    }

    private fun parseContentRange(h: String?): ContentRange? {
        if (h == null) return null
        val m = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)", RegexOption.IGNORE_CASE).find(h.trim()) ?: return null
        val s = m.groupValues[1].toLongOrNull() ?: return null
        val e = m.groupValues[2].toLongOrNull() ?: return null
        val t = if (m.groupValues[3] == "*") -1L else (m.groupValues[3].toLongOrNull() ?: -1L)
        return ContentRange(s, e, t)
    }

    fun friendly(t: Throwable): String {
        return when (t) {
            is DirectException -> t.message ?: "Download error"
            is UnknownHostException -> "Can't reach the server (no internet connection, or the address is wrong)"
            is SocketTimeoutException -> "The connection timed out"
            is SSLException -> "The secure connection failed (" + (t.message ?: "SSL error") + ")"
            is ConnectException -> "Could not connect to the server"
            is SocketException -> "The connection was interrupted (" + (t.message ?: "socket error") + ")"
            else -> t.message ?: t.javaClass.simpleName
        }
    }

    /** Checks a link: redirects, name, size and whether the server accepts range requests. Blocking. */
    fun probe(rawUrl: String): DirectProbe {
        val url = rawUrl.trim()
        val lower = url.lowercase()
        if (!(lower.startsWith("http://") || lower.startsWith("https://"))) {
            return DirectProbe(url, "", -1L, false, "Only http:// and https:// links are supported")
        }
        try {
            val parsed = URL(url)
            if (parsed.host.isNullOrBlank()) {
                return DirectProbe(url, "", -1L, false, "That is not a valid link")
            }
        } catch (e: Exception) {
            return DirectProbe(url, "", -1L, false, "That is not a valid link")
        }
        var conn: HttpURLConnection? = null
        try {
            val chain = ArrayList<String>()
            conn = openFollow(url, "bytes=0-0", null, chain)
            val code = conn.responseCode
            val finalUrl = conn.url.toString()
            val disp = conn.getHeaderField("Content-Disposition")
            var size = -1L
            var ranges = false
            when (code) {
                206 -> {
                    val cr = parseContentRange(conn.getHeaderField("Content-Range"))
                    if (cr != null && cr.start == 0L && cr.total > 0) {
                        size = cr.total
                        ranges = true
                    }
                }
                200 -> {
                    size = conn.getHeaderFieldLong("Content-Length", -1L)
                    ranges = false
                }
                401, 403 -> return DirectProbe(finalUrl, "", -1L, false,
                    "Access denied (HTTP $code). The link may have expired or needs a login.")
                404, 410 -> return DirectProbe(finalUrl, "", -1L, false,
                    "File not found (HTTP $code). The link may have expired.")
                416 -> return DirectProbe(finalUrl, "", -1L, false,
                    "The file is empty or the server refused the request (HTTP 416)")
                429, 503 -> return DirectProbe(finalUrl, "", -1L, false,
                    "The server is busy (HTTP $code). Try again in a moment.")
                else -> return DirectProbe(finalUrl, "", -1L, false, "The server answered HTTP $code")
            }
            if (size == 0L) return DirectProbe(finalUrl, "", 0L, false, "The file is empty")
            val name = sanitizeName(nameFromDisposition(disp) ?: nameFromUrl(finalUrl) ?: nameFromUrl(url))
            val ct = (conn.contentType ?: "").lowercase()
            val page = ct.startsWith("text/html") && (disp == null || !disp.lowercase().contains("attachment"))
            val ip = try {
                java.net.InetAddress.getByName(URL(finalUrl).host).hostAddress ?: ""
            } catch (e: Exception) {
                ""
            }
            return DirectProbe(
                finalUrl, name, size, ranges, null, page, code,
                conn.contentType ?: "", conn.getHeaderField("Last-Modified") ?: "",
                conn.getHeaderField("ETag") ?: "", conn.getHeaderField("Server") ?: "", ip, chain
            )
        } catch (e: Exception) {
            return DirectProbe(url, "", -1L, false, friendly(e))
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------
    // Resources
    // ------------------------------------------------------------------

    private fun maxOpenFiles(): Int {
        if (fdLimitCache > 0) return fdLimitCache
        var v = 1024
        try {
            File("/proc/self/limits").forEachLine { line ->
                if (line.startsWith("Max open files")) {
                    val parts = line.trim().split(Regex("\\s+"))
                    val soft = parts.getOrNull(3)?.toLongOrNull()
                    if (soft != null && soft > 0) v = if (soft > 1_000_000L) 1_000_000 else soft.toInt()
                }
            }
        } catch (e: Exception) {
        }
        fdLimitCache = v
        return v
    }

    /**
     * How many connections this device can safely keep open for one download.
     * It comes from the open-file limit and the free memory of the phone, not
     * from a number picked by the app.
     */
    fun connectionBudget(): Int {
        val fdBudget = maxOf(8, maxOpenFiles() / 4)
        val rt = Runtime.getRuntime()
        val avail = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        val memBudget = maxOf(4L, avail / (320L * 1024L)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val b = minOf(fdBudget, memBudget)
        val running = maxOf(1, jobs.size)
        return maxOf(2, b / running)
    }

    /** Global speed limit shared by all workers of all direct downloads. */
    private fun throttle(bytes: Int, item: DirectItem) {
        // The limit of this download alone.
        val ik = item.speedLimitKBps
        if (ik > 0) {
            val ibps = ik * 1024L
            var iwait = 0L
            synchronized(item.itemLimitLock) {
                val now = System.nanoTime()
                if (item.itemLimitNextNs < now) item.itemLimitNextNs = now
                iwait = item.itemLimitNextNs - now
                item.itemLimitNextNs += bytes * 1_000_000_000L / ibps
            }
            if (iwait > 0) {
                try { Thread.sleep(iwait / 1_000_000L, (iwait % 1_000_000L).toInt()) } catch (e: InterruptedException) {}
            }
        }
        val kb = settings.speedLimitKBps
        if (kb <= 0) return
        val bps = kb * 1024L
        var waitNs = 0L
        synchronized(limiterLock) {
            val now = System.nanoTime()
            if (limiterNextNs < now) limiterNextNs = now
            waitNs = limiterNextNs - now
            limiterNextNs += bytes * 1_000_000_000L / bps
        }
        if (waitNs > 0) {
            try {
                Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
            } catch (e: InterruptedException) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Public controls
    // ------------------------------------------------------------------

    /** Copies what the server told us during the link check onto the download. */
    fun applyProbeInfo(item: DirectItem, p: DirectProbe) {
        item.httpCode = p.httpCode
        item.contentType = p.contentType
        item.lastModified = p.lastModified
        item.etag = p.etag
        item.serverHeader = p.serverHeader
        item.serverIp = p.ip
        item.redirects = p.redirects.joinToString("\n")
        item.serverHost = try { URL(p.finalUrl).host ?: "" } catch (e: Exception) { "" }
    }

    fun find(id: String): DirectItem? {
        for (it in items) if (it.id == id) return it
        return null
    }

    fun add(
        url: String,
        fileName: String,
        folder: String,
        probe: DirectProbe?,
        unlimited: Boolean,
        customConn: Int,
        priority: Int = 1,
        stream: Boolean = false,
        startPaused: Boolean = false
    ): DirectItem {
        val item = DirectItem(UUID.randomUUID().toString())
        item.url = url.trim()
        item.finalUrl = probe?.finalUrl ?: item.url
        item.folder = folder
        item.fileName = uniqueName(folder, sanitizeName(fileName.ifBlank { probe?.fileName ?: nameFromUrl(url) ?: "" }), null)
        if (probe != null && probe.error == null) {
            item.total = probe.size
            item.acceptRanges = probe.acceptRanges
            item.probed = true
            applyProbeInfo(item, probe)
        }
        item.unlimited = unlimited
        item.customConn = customConn.coerceAtLeast(1)
        item.priority = priority.coerceIn(0, 2)
        if (settings.csDefault.isNotEmpty() && !item.zipEntry) {
            item.checksumAlgo = settings.csDefault
            item.checksumAuto = true
        }
        item.finNotify = settings.finNotify
        item.finOpen = settings.finOpen
        item.finUnzip = settings.finUnzip
        item.finDelZip = settings.finDelZip
        // Streaming needs a server that supports ranges; when that is already known to be missing the switch stays off.
        item.stream = stream && !(item.probed && (!item.acceptRanges || item.total <= 0L))
        item.status = if (startPaused) DirectStatus.PAUSED else DirectStatus.QUEUED
        items.add(item)
        save(item)
        if (!startPaused && !quietAdd && settings.notifyStarted) appContext?.let { DirectDownloadService.notifyStarted(it, item) }
        schedule()
        return item
    }

    /** Set while a batch is added, so 100 new downloads do not give 100 "started" alerts. */
    @Volatile private var quietAdd = false

    // ------------------------------------------------------------------
    // Files inside a ZIP: the ZIP's index (central directory) is read with
    // range requests, so nothing but the index is downloaded to list them.
    // ------------------------------------------------------------------

    private fun le16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, i: Int): Long =
        (le16(b, i).toLong()) or (le16(b, i + 2).toLong() shl 16)
    private fun le64(b: ByteArray, i: Int): Long = le32(b, i) or (le32(b, i + 4) shl 32)

    /** Reads bytes [start, endIncl] of a link with a range request. Blocking. */
    fun fetchRange(url: String, start: Long, endIncl: Long): ByteArray {
        val conn = openFollow(url, "bytes=$start-$endIncl", null)
        try {
            val code = conn.responseCode
            if (code != 206) throw DirectException("The server didn't answer the range request (HTTP $code)")
            val want = (endIncl - start + 1L).toInt()
            val out = ByteArray(want)
            var n = 0
            val ins = conn.inputStream
            while (n < want) {
                val r = ins.read(out, n, want - n)
                if (r < 0) break
                n += r
            }
            if (n != want) throw DirectException("The server sent too little data")
            return out
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    /** Lists the files inside the ZIP at [url] without downloading it. Blocking; throws DirectException. */
    fun listZip(url: String, known: DirectProbe? = null): DirectZipListing {
        // The caller may pass the check it already did of this link, which saves one round trip.
        val p = known?.takeIf { it.error == null } ?: probe(url)
        if (p.error != null) throw DirectException(p.error)
        if (!p.acceptRanges || p.size <= 0L) {
            throw DirectException("This server doesn't support range requests, so the files inside can't be listed. The whole ZIP can still be downloaded.")
        }
        val total = p.size
        val target = p.finalUrl
        // One small request for the very end of the file: the end record and, for most ZIPs, the whole
        // file list. (A big guess wastes time on a slow connection: the list is usually a few KB.)
        // When the file list is bigger, it is fetched exactly, in one more request.
        var tailLen = minOf(total, 24L * 1024L)
        var tailStart = total - tailLen
        var tail = fetchRange(target, tailStart, total - 1L)
        var e = -1
        fun findEnd(): Int {
            var k = tail.size - 22
            val low = maxOf(0, tail.size - (65535 + 22))
            while (k >= low) {
                if (le32(tail, k) == 0x06054b50L) return k
                k--
            }
            return -1
        }
        e = findEnd()
        if (e < 0 && tailLen < total) {
            // A long ZIP comment can push the end record further back: look at the last 64 KB.
            tailLen = minOf(total, 66L * 1024L)
            tailStart = total - tailLen
            tail = fetchRange(target, tailStart, total - 1L)
            e = findEnd()
        }
        if (e < 0) throw DirectException("This doesn't look like a ZIP file (its index was not found at the end)")
        var cdSize = le32(tail, e + 12)
        var cdOff = le32(tail, e + 16)
        if (le16(tail, e + 10) == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOff == 0xFFFFFFFFL) {
            val loc = e - 20
            if (loc < 0 || le32(tail, loc) != 0x07064b50L) throw DirectException("This ZIP64 file has an index layout that isn't supported")
            val z64 = le64(tail, loc + 8)
            if (z64 < 0L || z64 + 56L > total) throw DirectException("This ZIP64 file has an index layout that isn't supported")
            val z = fetchRange(target, z64, z64 + 55L)
            if (le32(z, 0) != 0x06064b50L) throw DirectException("This ZIP64 file has an index layout that isn't supported")
            cdSize = le64(z, 40)
            cdOff = le64(z, 48)
        }
        if (cdOff < 0L || cdSize <= 0L || cdOff + cdSize > total) throw DirectException("The ZIP's index looks damaged")
        if (cdSize > 64L * 1024L * 1024L) throw DirectException("The ZIP has too many files to list here")
        val cd = if (cdOff >= tailStart) {
            val from = (cdOff - tailStart).toInt()
            tail.copyOfRange(from, from + cdSize.toInt())
        } else fetchRange(target, cdOff, cdOff + cdSize - 1L)
        val list = ArrayList<DirectZipEntry>()
        var skipped = 0
        var pos = 0
        while (pos + 46 <= cd.size && le32(cd, pos) == 0x02014b50L) {
            val flags = le16(cd, pos + 8)
            val method = le16(cd, pos + 10)
            val crc = le32(cd, pos + 16)
            var cs = le32(cd, pos + 20)
            var us = le32(cd, pos + 24)
            val nl = le16(cd, pos + 28)
            val xl = le16(cd, pos + 30)
            val cl = le16(cd, pos + 32)
            var lo = le32(cd, pos + 42)
            if (pos + 46 + nl + xl + cl > cd.size) break
            val nameBytes = cd.copyOfRange(pos + 46, pos + 46 + nl)
            var xp = pos + 46 + nl
            val xend = xp + xl
            while (xp + 4 <= xend) {
                val id = le16(cd, xp)
                val sz = le16(cd, xp + 2)
                if (id == 1) {
                    var q = xp + 4
                    if (us == 0xFFFFFFFFL && q + 8 <= xend) { us = le64(cd, q); q += 8 }
                    if (cs == 0xFFFFFFFFL && q + 8 <= xend) { cs = le64(cd, q); q += 8 }
                    if (lo == 0xFFFFFFFFL && q + 8 <= xend) { lo = le64(cd, q); q += 8 }
                }
                xp += 4 + sz
            }
            pos += 46 + nl + xl + cl
            val name = if (flags and 0x800 != 0) String(nameBytes, Charsets.UTF_8) else {
                try { String(nameBytes, java.nio.charset.Charset.forName("IBM437")) } catch (_: Exception) { String(nameBytes, Charsets.UTF_8) }
            }
            if (name.endsWith("/")) continue
            if ((flags and 1) != 0 || (method != 0 && method != 8) || cs <= 0L || us == 0L || lo < 0L || lo >= total) {
                skipped++
                continue
            }
            list.add(DirectZipEntry(name, cs, us, method, crc, lo))
        }
        return DirectZipListing(target, total, list, skipped)
    }

    private fun zipGroupDir(): File {
        val d = File(appContext!!.filesDir, "direct_zip_groups")
        if (!d.exists()) d.mkdirs()
        return d
    }

    /** Saves the list of all files of a ZIP, so the Files tab can show and change the selection later. */
    fun createZipGroup(url: String, l: DirectZipListing): String {
        val id = UUID.randomUUID().toString()
        val o = JSONObject()
        o.put("url", url)
        o.put("finalUrl", l.finalUrl)
        o.put("total", l.total)
        o.put("skipped", l.skipped)
        val arr = JSONArray()
        for (e in l.entries) {
            val a = JSONArray()
            a.put(e.path); a.put(e.csize); a.put(e.usize); a.put(e.method); a.put(e.crc); a.put(e.localOffset)
            arr.put(a)
        }
        o.put("entries", arr)
        try { File(zipGroupDir(), "$id.json").writeText(o.toString()) } catch (_: Exception) {}
        return id
    }

    /** The card (group) of a ZIP that is already in the list for this link, or "" when there is none. */
    fun existingZipGroup(url: String): String {
        val n = normUrl(url)
        if (n.isEmpty()) return ""
        for (it in items) {
            if (!it.zipEntry || it.zipGroup.isBlank() || it.status == DirectStatus.CANCELLED) continue
            if (normUrl(it.url) == n || normUrl(it.finalUrl) == n) {
                if (loadZipGroup(it.zipGroup) != null) return it.zipGroup
            }
        }
        return ""
    }

    /** The saved ZIP list: the link it came from and its files; null when it can't be read. */
    fun loadZipGroup(id: String): Pair<String, DirectZipListing>? {
        if (id.isBlank()) return null
        return try {
            val o = JSONObject(File(zipGroupDir(), "$id.json").readText())
            val arr = o.getJSONArray("entries")
            val list = ArrayList<DirectZipEntry>()
            for (i in 0 until arr.length()) {
                val a = arr.getJSONArray(i)
                list.add(DirectZipEntry(a.getString(0), a.getLong(1), a.getLong(2), a.getInt(3), a.getLong(4), a.getLong(5)))
            }
            Pair(o.getString("url"), DirectZipListing(o.getString("finalUrl"), o.getLong("total"), list, o.optInt("skipped", 0)))
        } catch (_: Exception) { null }
    }

    /** The downloads that exist for a ZIP's files, by the entry's place in the ZIP. */
    fun zipItems(group: String): Map<Long, DirectItem> {
        val m = HashMap<Long, DirectItem>()
        for (it in items) {
            if (it.zipEntry && it.zipGroup == group && it.status != DirectStatus.CANCELLED) m[it.zipLocal] = it
        }
        return m
    }

    /** Gives downloads of one ZIP that were added before lists were saved the list they belong to. */
    fun attachZipGroup(url: String, remoteTotal: Long, group: String) {
        for (it in items) {
            if (it.zipEntry && it.zipGroup.isBlank() && it.zipRemoteTotal == remoteTotal && normUrl(it.url) == normUrl(url)) {
                it.zipGroup = group
                save(it)
            }
        }
        notifyChanged()
    }

    /**
     * Makes the downloads match the ticked files: ticked files without a download are added,
     * unticked files whose download has not finished are stopped and removed. Returns (added, removed).
     */
    fun applyZipSelection(group: String, want: Set<Long>, template: DirectItem): Pair<Int, Int> {
        val g = loadZipGroup(group) ?: return Pair(0, 0)
        val existing = zipItems(group)
        var added = 0
        var removed = 0
        for (e in g.second.entries) {
            val has = existing[e.localOffset]
            if (want.contains(e.localOffset)) {
                if (has == null) {
                    addZipEntry(g.first, e, g.second, template.folder, template.unlimited, template.customConn, 1, group)
                    added++
                }
            } else if (has != null && has.status != DirectStatus.COMPLETED) {
                delete(has.id, false)
                removed++
            }
        }
        return Pair(added, removed)
    }

    /** A plain download of a .zip file that could be switched to downloading only chosen files of it. */
    fun canSwitchToZipFiles(item: DirectItem): Boolean {
        if (item.zipEntry || !item.acceptRanges) return false
        val nm = item.fileName.lowercase()
        val path = item.url.substringBefore('#').substringBefore('?').lowercase()
        if (!nm.endsWith(".zip") && !path.endsWith(".zip")) return false
        return item.status != DirectStatus.COMPLETED && item.status != DirectStatus.CANCELLED
    }

    /**
     * Stops the download of the whole ZIP and downloads only the chosen files of it instead.
     * They join the card of this ZIP when it already has one. Returns how many files were added.
     */
    fun switchToZipFiles(item: DirectItem, l: DirectZipListing, want: Set<Long>): Int {
        val gid = existingZipGroup(item.url).ifBlank { createZipGroup(item.url, l) }
        var n = 0
        for (e in l.entries) {
            if (!want.contains(e.localOffset)) continue
            if (findDuplicate(item.url, e.localOffset) != null) continue
            addZipEntry(item.url, e, l, item.folder, item.unlimited, item.customConn, item.priority, gid)
            n++
        }
        deleteMany(listOf(item.id), false)
        return n
    }

    /** Adds one file of a listed ZIP: its compressed bytes are downloaded, then unpacked. */
    fun addZipEntry(
        url: String,
        e: DirectZipEntry,
        listing: DirectZipListing,
        folder: String,
        unlimited: Boolean,
        customConn: Int,
        priority: Int = 1,
        group: String = ""
    ): DirectItem {
        val item = DirectItem(UUID.randomUUID().toString())
        item.url = url.trim()
        item.finalUrl = listing.finalUrl
        item.folder = folder
        val base = e.path.substringAfterLast('/').substringAfterLast('\\')
        item.fileName = uniqueName(folder, sanitizeName(base.ifBlank { "file" }), null)
        item.total = e.csize
        item.acceptRanges = true
        item.probed = true
        item.zipEntry = true
        item.zipPath = e.path
        item.zipLocal = e.localOffset
        item.zipBase = -1L
        item.zipRemoteTotal = listing.total
        item.zipMethod = e.method
        item.zipCrc = e.crc
        item.zipUSize = e.usize
        item.zipGroup = group
        item.unlimited = unlimited
        item.customConn = customConn.coerceAtLeast(1)
        item.priority = priority.coerceIn(0, 2)
        item.status = DirectStatus.QUEUED
        items.add(item)
        save(item)
        schedule()
        return item
    }

    fun pause(id: String) {
        val item = find(id) ?: return
        item.netPaused = false
        if (item.isRunning() && jobs.containsKey(id)) {
            item.stopFlag = 1
            closeConnections(item)
        } else if (item.status == DirectStatus.QUEUED) {
            item.status = DirectStatus.PAUSED
            save(item)
            notifyChanged()
        }
    }

    /** True when the server is known to support ranges, which streaming needs. Not yet checked counts as possible. */
    fun canStream(item: DirectItem): Boolean = !item.zipEntry && (!item.probed || (item.acceptRanges && item.total > 0L))

    /** Turns "Stream while downloading" on or off for one download. Returns false when it cannot be turned on. */
    fun setStream(id: String, on: Boolean): Boolean {
        val item = find(id) ?: return false
        if (on && !canStream(item)) return false
        item.stream = on
        if (on) item.chunkForStream()
        save(item)
        notifyChanged()
        return true
    }

    /**
     * The local address a video player can open for this download (it also starts a paused or failed
     * download again, because the player needs the data). Null when this download cannot be streamed.
     */
    fun streamUrl(id: String): String? {
        val item = find(id) ?: return null
        if (item.status == DirectStatus.CANCELLED) return null
        if (item.status != DirectStatus.COMPLETED) {
            if (!item.stream || !canStream(item)) return null
            if (item.status == DirectStatus.PAUSED || item.status == DirectStatus.FAILED) resume(id)
        }
        return DirectStream.urlFor(item)
    }

    fun resume(id: String) {
        val item = find(id) ?: return
        if (item.status == DirectStatus.PAUSED || item.status == DirectStatus.FAILED) {
            item.error = null
            item.stopFlag = 0
            item.status = DirectStatus.QUEUED
            save(item)
            schedule()
        }
    }

    fun retry(id: String) {
        val item = find(id) ?: return
        if (item.status == DirectStatus.FAILED || item.status == DirectStatus.CANCELLED ||
            item.status == DirectStatus.PAUSED
        ) {
            if (item.status == DirectStatus.CANCELLED) {
                synchronized(item.lock) { item.segs.clear() }
            }
            item.error = null
            item.note = null
            item.stopFlag = 0
            item.status = DirectStatus.QUEUED
            save(item)
            schedule()
        }
    }

    fun cancel(id: String) {
        val item = find(id) ?: return
        if (jobs.containsKey(id) && item.isRunning()) {
            item.stopFlag = 2
            closeConnections(item)
        } else if (item.status != DirectStatus.COMPLETED) {
            discardPartial(item)
            item.status = DirectStatus.CANCELLED
            item.error = null
            save(item)
            notifyChanged()
        }
    }

    /** Removes the entry. The partial file always goes; the finished file only when deleteFile is true. */
    fun delete(id: String, deleteFile: Boolean) {
        val item = find(id) ?: return
        if (jobs.containsKey(id) && item.isRunning()) {
            item.stopFlag = if (deleteFile) 4 else 3
            closeConnections(item)
        } else {
            removeItem(item, deleteFile)
        }
    }

    /**
     * Removes many downloads at once (all files of a ZIP). The cards leave the list straight away
     * with one refresh; the files on disk are deleted in the background.
     */
    fun deleteMany(ids: List<String>, deleteFile: Boolean) {
        val gone = ArrayList<DirectItem>()
        for (id in ids) {
            val item = find(id) ?: continue
            if (jobs.containsKey(id) && item.isRunning()) {
                item.stopFlag = if (deleteFile) 4 else 3
                closeConnections(item)
            } else {
                gone.add(item)
            }
        }
        if (gone.isEmpty()) return
        items.removeAll(gone)
        notifyChanged()
        Thread {
            for (item in gone) {
                try {
                    discardPartial(item)
                    if (deleteFile && item.status == DirectStatus.COMPLETED) File(item.folder, item.fileName).delete()
                    deleteSaved(item)
                } catch (e: Exception) {}
            }
        }.start()
    }

    private fun removeItem(item: DirectItem, deleteFile: Boolean) {
        discardPartial(item)
        if (deleteFile && item.status == DirectStatus.COMPLETED) {
            try { File(item.folder, item.fileName).delete() } catch (e: Exception) {}
        }
        items.remove(item)
        deleteSaved(item)
        notifyChanged()
    }

    private fun discardPartial(item: DirectItem) {
        try { File(item.folder, item.fileName + ".part").delete() } catch (e: Exception) {}
        synchronized(item.lock) { item.segs.clear() }
    }

    private fun closeConnections(item: DirectItem) {
        for (c in item.conns) {
            try { c.disconnect() } catch (e: Exception) {}
        }
    }

    /** Applies a new maximum-simultaneous value right away. */
    fun settingsChanged() {
        applyNetworkPolicy()
        schedule()
    }

    // ------------------------------------------------------------------
    // Batch add: many links, or a pattern like photo[01-30].jpg
    // ------------------------------------------------------------------

    class BatchResult(
        val links: List<String>,
        val invalid: Int,
        val duplicates: Int,
        val tooMany: Boolean
    )

    const val BATCH_MAX = 2000
    private val batchRange = Regex("\\[([0-9]+|[A-Za-z])-([0-9]+|[A-Za-z])\\]")

    /** Expands every [a-b] in a link (numbers keep their zero padding; single letters work too). */
    fun expandPattern(link: String, cap: Int = BATCH_MAX + 1): List<String> {
        val m = batchRange.find(link) ?: return listOf(link)
        val a = m.groupValues[1]
        val b = m.groupValues[2]
        val values = ArrayList<String>()
        val aNum = a.all { it.isDigit() }
        val bNum = b.all { it.isDigit() }
        if (aNum && bNum) {
            val x = a.toLongOrNull()
            val y = b.toLongOrNull()
            if (x == null || y == null) return listOf(link)
            val width = if (a.startsWith("0") || b.startsWith("0")) maxOf(a.length, b.length) else 0
            val step = if (x <= y) 1L else -1L
            var v = x
            while (values.size < cap) {
                values.add(if (width > 0) v.toString().padStart(width, '0') else v.toString())
                if (v == y) break
                v += step
            }
        } else if (!aNum && !bNum) {
            val x = a[0]
            val y = b[0]
            if (x.isUpperCase() != y.isUpperCase()) return listOf(link)
            val step = if (x <= y) 1 else -1
            var c = x
            while (values.size < cap) {
                values.add(c.toString())
                if (c == y) break
                c += step
            }
        } else {
            return listOf(link)
        }
        val out = ArrayList<String>()
        for (v in values) {
            val one = link.substring(0, m.range.first) + v + link.substring(m.range.last + 1)
            for (r in expandPattern(one, cap - out.size)) {
                out.add(r)
                if (out.size >= cap) return out
            }
        }
        return out
    }

    /** Reads pasted text: links separated by lines or spaces, patterns included. */
    fun parseBatch(text: String): BatchResult {
        val seen = LinkedHashSet<String>()
        var invalid = 0
        var dup = 0
        var many = false
        for (tok in text.split(Regex("\\s+"))) {
            val t = tok.trim().trimEnd(',', ';')
            if (t.isEmpty()) continue
            val low = t.lowercase()
            if (!(low.startsWith("http://") || low.startsWith("https://"))) { invalid++; continue }
            for (u in expandPattern(t)) {
                if (seen.size >= BATCH_MAX) { many = true; break }
                if (!seen.add(u)) dup++
            }
            if (many) break
        }
        val list = ArrayList<String>()
        for (u in seen) {
            if (findDuplicate(u) != null) dup++ else list.add(u)
        }
        return BatchResult(list, invalid, dup, many)
    }

    /** The file name shown for a link before it is downloaded. */
    fun batchName(u: String): String = sanitizeName(nameFromUrl(u) ?: "download")

    /** Adds all the links at once (no check per link: each one is checked when it starts). Returns how many were added. */
    fun addBatch(links: List<String>, folder: String, unlimited: Boolean, custom: Int, priority: Int, startNow: Boolean): Int {
        var n = 0
        quietAdd = true
        try {
            for (u in links) {
                if (findDuplicate(u) != null) continue
                add(u, "", folder, null, unlimited, custom, priority, false, !startNow)
                n++
            }
        } finally { quietAdd = false }
        return n
    }

    /** True when a single download that is not finished can be given a new link (a running one is paused first). */
    fun canRefreshLink(item: DirectItem): Boolean =
        item.status != DirectStatus.COMPLETED && item.status != DirectStatus.CANCELLED

    /** Stops a download (if it runs) and waits until it has really stopped. False when it did not stop in time. */
    private fun stopForRefresh(item: DirectItem): Boolean {
        if (jobs.containsKey(item.id) || item.status == DirectStatus.QUEUED) pause(item.id)
        val end = System.currentTimeMillis() + 15000L
        while (jobs.containsKey(item.id) && System.currentTimeMillis() < end) {
            try { Thread.sleep(100) } catch (e: InterruptedException) { break }
        }
        return !jobs.containsKey(item.id)
    }

    /**
     * Swaps in a new link for the same file and carries on from where it stopped (a running download is
     * paused for a moment). Returns null when done, otherwise the reason it was refused (nothing is
     * changed then). It checks the new link on the network, so never call it on the main thread.
     */
    fun refreshLink(id: String, newUrl: String): String? {
        val item = find(id) ?: return "That download no longer exists"
        if (item.zipEntry) return "This file belongs to a ZIP card. Refresh the link on the ZIP card."
        if (!canRefreshLink(item)) return "A finished download can't take a new link."
        val u = newUrl.trim()
        val p = probe(u)
        if (p.error != null) return p.error
        if (p.isPage) return "That link is a web page, not the file"
        if (item.probed && item.total > 0L && p.size > 0L && p.size != item.total) {
            return "That is a different file: " + DirectFormat.size(p.size) + " instead of " + DirectFormat.size(item.total)
        }
        if (item.downloadedBytes() > 0L && !p.acceptRanges) {
            return "That server can't continue a partly saved file (no range support)"
        }
        if (!stopForRefresh(item)) return "It did not stop in time. Try again in a moment."
        if (item.status == DirectStatus.COMPLETED) return "It finished meanwhile."
        item.url = u
        item.finalUrl = p.finalUrl
        item.serverHost = try { URL(p.finalUrl).host ?: "" } catch (e: Exception) { "" }
        if (p.etag.isNotBlank()) item.etag = p.etag
        if (p.lastModified.isNotBlank()) item.lastModified = p.lastModified
        if (p.acceptRanges) item.acceptRanges = true
        item.error = null
        item.note = "Link refreshed"
        save(item)
        resume(id)
        return null
    }

    /** True when some file of this ZIP card is not finished, so a new ZIP link can be used. */
    fun canRefreshZip(group: String): Boolean =
        items.any { it.zipEntry && it.zipGroup == group && it.status != DirectStatus.COMPLETED && it.status != DirectStatus.CANCELLED }

    /**
     * Gives a ZIP card a new link for the same ZIP. The new ZIP must have the same size and the same
     * files inside, or nothing is changed. Returns null when done, otherwise the reason.
     * Slow (network): never call it on the main thread.
     */
    fun refreshZipLink(group: String, newUrl: String): String? {
        val members = items.filter { it.zipEntry && it.zipGroup == group && it.status != DirectStatus.CANCELLED }
        if (members.isEmpty()) return "That download no longer exists"
        if (members.all { it.status == DirectStatus.COMPLETED }) return "All files of this ZIP are already finished."
        val saved = loadZipGroup(group) ?: return "The list of files of this ZIP is missing, so the new link can't be checked."
        val u = newUrl.trim()
        val p = probe(u)
        if (p.error != null) return p.error
        if (p.isPage) return "That link is a web page, not the ZIP file"
        val l = try { listZip(u, p) } catch (e: DirectException) { return e.message ?: "That link can't be read as a ZIP" } catch (e: Exception) { return "That link can't be read as a ZIP" }
        val old = saved.second
        if (l.total != old.total) return "That is a different ZIP: " + DirectFormat.size(l.total) + " instead of " + DirectFormat.size(old.total)
        val a = old.entries.map { it.path + "|" + it.localOffset + "|" + it.csize }.toSet()
        val b = l.entries.map { it.path + "|" + it.localOffset + "|" + it.csize }.toSet()
        if (a != b) return "That ZIP has different files inside"
        val before = HashMap<String, DirectStatus>()
        for (m in members) before[m.id] = m.status
        for (m in members) {
            if (m.status != DirectStatus.COMPLETED && !stopForRefresh(m)) return "It did not stop in time. Try again in a moment."
        }
        val host = try { URL(l.finalUrl).host ?: "" } catch (e: Exception) { "" }
        for (m in members) {
            m.url = u
            m.finalUrl = l.finalUrl
            m.serverHost = host
            if (m.status != DirectStatus.COMPLETED) {
                m.error = null
                m.note = "Link refreshed"
            }
            save(m)
        }
        try {
            val f = File(zipGroupDir(), "$group.json")
            val o = JSONObject(f.readText())
            o.put("url", u)
            o.put("finalUrl", l.finalUrl)
            f.writeText(o.toString())
        } catch (_: Exception) {}
        for (m in members) {
            val was = before[m.id]
            if (was == DirectStatus.DOWNLOADING || was == DirectStatus.CHECKING || was == DirectStatus.QUEUED || was == DirectStatus.FAILED) resume(m.id)
        }
        return null
    }

    // ------------------------------------------------------------------
    // Mirror links (backup sources for the same file)
    // ------------------------------------------------------------------

    const val MIRROR_MAX = 5

    fun canMirror(item: DirectItem): Boolean =
        !item.zipEntry && item.status != DirectStatus.COMPLETED && item.status != DirectStatus.CANCELLED

    /**
     * Adds a backup link. It must be the same file (same size) and, when the main link does several
     * connections or part of the file is saved, the server must support ranges. Returns null when
     * added, otherwise the reason. Checks on the network: never call it on the main thread.
     */
    fun addMirror(id: String, newUrl: String): String? {
        val item = find(id) ?: return "That download no longer exists"
        if (item.zipEntry) return "Backup links are not available for files inside a ZIP card."
        if (!canMirror(item)) return "A finished download needs no backup link."
        val u = newUrl.trim()
        if (!(u.lowercase().startsWith("http://") || u.lowercase().startsWith("https://"))) return "Enter a link that starts with http:// or https://"
        if (normUrl(u) == normUrl(item.url) || item.mirrors.any { normUrl(it) == normUrl(u) } || item.mirrorFailed.any { normUrl(it) == normUrl(u) }) {
            return "That link is already in the list."
        }
        if (item.mirrors.size >= MIRROR_MAX) return "You can have up to $MIRROR_MAX backup links."
        val p = probe(u)
        if (p.error != null) return p.error
        if (p.isPage) return "That link is a web page, not the file"
        if (item.probed && item.total > 0L && p.size > 0L && p.size != item.total) {
            return "That is a different file: " + DirectFormat.size(p.size) + " instead of " + DirectFormat.size(item.total)
        }
        if ((item.acceptRanges || item.downloadedBytes() > 0L) && !p.acceptRanges) {
            return "That server has no range support, so it could not continue a partly saved file"
        }
        item.mirrors.add(u)
        save(item)
        notifyChanged()
        return null
    }

    /** Removes a backup link (the one in use stays). */
    fun removeMirror(id: String, url: String): Boolean {
        val item = find(id) ?: return false
        val n = normUrl(url)
        var changed = false
        for (m in item.mirrors.toList()) if (normUrl(m) == n) { item.mirrors.remove(m); changed = true }
        for (m in item.mirrorFailed.toList()) if (normUrl(m) == n) { item.mirrorFailed.remove(m); changed = true }
        if (changed) { save(item); notifyChanged() }
        return changed
    }

    /** When a download failed, switches to the next backup link and carries on. True when it did. */
    private fun tryNextMirror(item: DirectItem): Boolean {
        if (item.zipEntry || item.status != DirectStatus.FAILED) return false
        val err = (item.error ?: "").lowercase()
        if (err.contains("folder") || err.contains("space") || err.contains("disk") || err.contains("storage") || err.contains("write")) return false
        val next = item.mirrors.firstOrNull { m -> item.mirrorFailed.none { normUrl(it) == normUrl(m) } && normUrl(m) != normUrl(item.url) } ?: return false
        val old = item.url
        if (item.mirrorFailed.none { normUrl(it) == normUrl(old) }) item.mirrorFailed.add(old)
        item.mirrors.remove(next)
        // The old main link becomes a failed entry in the list; the backup becomes the link in use.
        item.url = next
        item.finalUrl = next
        item.serverHost = try { URL(next).host ?: "" } catch (e: Exception) { "" }
        item.error = null
        item.note = "Switched to a backup link"
        save(item)
        return true
    }

    // ------------------------------------------------------------------
    // When finished
    // ------------------------------------------------------------------

    /** Saves what should happen when this download finishes. */
    fun setFinish(id: String, notify: Boolean, open: Boolean, unzip: Boolean, delZip: Boolean): Boolean {
        val item = find(id) ?: return false
        item.finNotify = notify
        item.finOpen = open
        item.finUnzip = unzip
        item.finDelZip = unzip && delZip
        save(item)
        notifyChanged()
        return true
    }

    private fun looksLikeZip(f: File): Boolean = try {
        java.io.FileInputStream(f).use { val b = ByteArray(4); it.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() }
    } catch (e: Exception) { false }

    /** Unzips a finished .zip next to itself into a folder named like it. Runs in the background. */
    fun unzipFinished(item: DirectItem) {
        val zip = File(item.folder, item.fileName)
        if (!zip.exists()) return
        if (!looksLikeZip(zip)) {
            item.finResult = "Not a ZIP file, nothing to unzip"
            save(item)
            notifyChanged()
            return
        }
        item.finResult = "Unzipping..."
        notifyChanged()
        val t = Thread {
            var result: String
            try {
                val base = if (item.fileName.lowercase().endsWith(".zip") && item.fileName.length > 4) item.fileName.substring(0, item.fileName.length - 4) else item.fileName + "_files"
                var target = File(item.folder, base)
                var n = 2
                while (target.exists()) { target = File(item.folder, "$base ($n)"); n++ }
                if (!target.mkdirs()) throw DirectException("Cannot create the folder " + target.name)
                val root = target.canonicalPath + File.separator
                var count = 0
                java.util.zip.ZipInputStream(java.io.BufferedInputStream(java.io.FileInputStream(zip))).use { zin ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val e = zin.nextEntry ?: break
                        val out = File(target, e.name)
                        // An entry must stay inside the new folder.
                        if (!out.canonicalPath.startsWith(root)) continue
                        if (e.isDirectory) { out.mkdirs(); continue }
                        out.parentFile?.mkdirs()
                        java.io.FileOutputStream(out).use { fo ->
                            while (true) {
                                val r = zin.read(buf)
                                if (r <= 0) break
                                fo.write(buf, 0, r)
                            }
                        }
                        count++
                    }
                }
                result = "Unzipped " + count + (if (count == 1) " file" else " files") + " into " + target.name
                if (item.finDelZip) {
                    result += if (zip.delete()) " (the .zip was deleted)" else " (the .zip could not be deleted)"
                }
            } catch (e: Exception) {
                result = "Could not unzip: " + (e.message ?: "unknown error")
            }
            item.finResult = result
            save(item)
            notifyChanged()
        }
        t.isDaemon = true
        t.start()
    }

    // ------------------------------------------------------------------
    // Checksum
    // ------------------------------------------------------------------

    fun checksumLength(algo: String): Int = when (algo) { "MD5" -> 32; "SHA-1" -> 40; "SHA-256" -> 64; else -> 0 }

    /** Saves the checksum choice. Returns null when fine, otherwise what is wrong (nothing is saved then). */
    fun setChecksum(id: String, algo: String, expected: String, auto: Boolean): String? {
        val item = find(id) ?: return "That download no longer exists"
        val a = algo.trim()
        if (a != "MD5" && a != "SHA-1" && a != "SHA-256") return "Pick MD5, SHA-1 or SHA-256"
        val e = expected.filter { !it.isWhitespace() }.lowercase()
        if (e.isNotEmpty()) {
            if (!e.all { it in '0'..'9' || it in 'a'..'f' }) return "The value may only have the letters 0-9 and a-f"
            if (e.length != checksumLength(a)) return a + " has " + checksumLength(a) + " characters, you entered " + e.length
        }
        if (auto && e.isEmpty()) return "Enter the value to compare with, so it can be checked when the download finishes"
        item.checksumAlgo = a
        item.checksumExpected = e
        item.checksumAuto = auto
        item.checksumState = ""
        item.checksumCalc = ""
        save(item)
        notifyChanged()
        return null
    }

    /** Calculates the checksum of the finished file in the background and compares it. Returns null or why not. */
    fun runChecksum(id: String): String? {
        val item = find(id) ?: return "That download no longer exists"
        if (item.status != DirectStatus.COMPLETED) return "The download is not finished yet"
        if (item.checksumAlgo.isEmpty()) return "Choose MD5, SHA-1 or SHA-256 first"
        if (item.checksumState == "RUNNING") return "It is being checked already"
        val file = File(item.folder, item.fileName)
        if (!file.exists()) return "The file is not there any more"
        item.checksumState = "RUNNING"
        item.checksumCalc = ""
        notifyChanged()
        val t = Thread {
            var state = ""
            var calc = ""
            try {
                val md = java.security.MessageDigest.getInstance(item.checksumAlgo)
                java.io.FileInputStream(file).use { ins ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                    }
                }
                val sb = StringBuilder()
                for (b in md.digest()) sb.append(String.format("%02x", b.toInt() and 0xff))
                calc = sb.toString()
                state = if (item.checksumExpected.isEmpty()) "CALC" else if (calc == item.checksumExpected) "OK" else "BAD"
            } catch (e: Exception) {
                state = ""
                calc = ""
            }
            item.checksumCalc = calc
            item.checksumState = state
            save(item)
            notifyChanged()
        }
        t.isDaemon = true
        t.start()
        return null
    }

    /** The checksum line for the Statistics tab and the details. */
    fun checksumText(item: DirectItem): String = when (item.checksumState) {
        "RUNNING" -> "Checking..."
        "OK" -> "Match (" + item.checksumAlgo + ")"
        "BAD" -> "Does not match (" + item.checksumAlgo + ")"
        "CALC" -> item.checksumAlgo + ": " + item.checksumCalc
        else -> if (item.checksumAlgo.isEmpty()) "Not set" else item.checksumAlgo + ", not checked yet"
    }

    /** Limits the speed of one download (KB/s, 0 = no limit of its own). Works while it downloads. */
    fun setSpeedLimit(id: String, kb: Int): Boolean {
        val item = find(id) ?: return false
        item.speedLimitKBps = kb.coerceIn(0, 100000000)
        save(item)
        notifyChanged()
        return true
    }

    // ------------------------------------------------------------------
    // Network rule: Wi-Fi only / mobile data only
    // ------------------------------------------------------------------

    @Volatile var netReason: String? = null
    private var netCallbackSet = false

    /** The kind of network that is allowed: "both", "wifi_only" or "mobile_only". */
    fun effectiveNetworkMode(): String {
        val m = settings.networkMode
        if (m != "follow") return m
        return try {
            appContext!!.getSharedPreferences("connection_settings", Context.MODE_PRIVATE).getString("network_mode", "both") ?: "both"
        } catch (e: Exception) { "both" }
    }

    private fun computeNetReason(): String? {
        val mode = effectiveNetworkMode()
        if (mode == "both") return null
        return try {
            val cm = appContext!!.getSystemService(android.net.ConnectivityManager::class.java) ?: return netReason
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return netReason
            val onWifi = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
            val onMobile = !onWifi && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
            if (mode == "wifi_only" && onMobile) "Paused - waiting for Wi-Fi"
            else if (mode == "mobile_only" && onWifi) "Paused - waiting for mobile data"
            else null
        } catch (e: Exception) { null }
    }

    /** Pauses what runs when the network is not an allowed one, and carries on when it is. */
    fun applyNetworkPolicy() {
        if (!inited) return
        val r = computeNetReason()
        if (r == netReason && items.none { it.netPaused }) return
        netReason = r
        if (r != null) {
            for (it in items) {
                if (it.isRunning() && jobs.containsKey(it.id)) {
                    it.netPaused = true
                    it.stopFlag = 1
                    closeConnections(it)
                }
            }
        } else {
            for (it in items) {
                if (it.netPaused && it.status == DirectStatus.PAUSED) {
                    it.netPaused = false
                    resume(it.id)
                }
            }
        }
        schedule()
        notifyChanged()
    }

    private fun startNetworkWatcher(ctx: Context) {
        if (netCallbackSet) return
        try {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                    main.post { applyNetworkPolicy() }
                }
                override fun onLost(network: android.net.Network) {
                    main.post { applyNetworkPolicy() }
                }
            })
            netCallbackSet = true
        } catch (e: Throwable) {
        }
    }

    // ------------------------------------------------------------------
    // Queue
    // ------------------------------------------------------------------

    @Synchronized
    fun setPriority(id: String, priority: Int) {
        val item = find(id) ?: return
        item.priority = priority.coerceIn(0, 2)
        save(item)
        schedule()
    }

    /**
     * Puts the queue in the given order: every inner list is the ids of one card of the
     * main list (one download, or all files of one ZIP), the first list starts first.
     * Downloads that are not named keep their relative order and go to the end.
     */
    fun reorderQueue(rowsInOrder: List<List<String>>) {
        var n = 1L
        val seen = HashSet<String>()
        for (ids in rowsInOrder) {
            for (id in ids) {
                val x = find(id) ?: continue
                if (!seen.add(id)) continue
                val v = n++
                if (x.queueOrder != v) {
                    x.queueOrder = v
                    save(x)
                }
            }
        }
        val rest = items.filter { x -> !seen.contains(x.id) }.sortedWith(compareBy<DirectItem>({ it.queueOrder }, { it.createdAt }))
        for (x in rest) {
            val v = n++
            if (x.queueOrder != v) {
                x.queueOrder = v
                save(x)
            }
        }
        schedule()
    }

    /**
     * Changes the connection setting of one download. It also works while the
     * download is running: more connections start at once, and fewer are used
     * as the current parts finish. Returns false for a finished download.
     */
    fun setConnections(id: String, unlimited: Boolean, custom: Int): Boolean {
        val item = find(id) ?: return false
        item.unlimited = unlimited
        item.customConn = custom.coerceAtLeast(1)
        save(item)
        notifyChanged()
        return true
    }

    fun setComment(id: String, text: String) {
        val item = find(id) ?: return
        item.comment = text.take(2000)
        save(item)
    }

    /** A file link found on a web page. */
    class DirectLink(val url: String, val name: String)

    private val PAGE_FILE_EXT = setOf(
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "iso", "img", "dmg", "apk", "exe", "msi", "deb", "rpm",
        "pdf", "epub", "mobi", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "txt",
        "mp3", "flac", "wav", "ogg", "m4a", "aac", "mp4", "mkv", "avi", "mov", "webm", "wmv", "flv", "m4v",
        "jpg", "jpeg", "png", "gif", "webp", "bmp"
    )

    /** Reads a web page and returns the links on it that point to files. */
    fun listPageFiles(pageUrl: String): List<DirectLink> {
        var conn: HttpURLConnection? = null
        try {
            conn = openFollow(pageUrl, null, null)
            if (conn.responseCode != 200) throw DirectException("The server answered HTTP " + conn.responseCode)
            val base = conn.url
            val out = java.io.ByteArrayOutputStream()
            val ins = conn.inputStream
            val tmp = ByteArray(16384)
            while (out.size() < 3000000) {
                val n = ins.read(tmp)
                if (n < 0) break
                out.write(tmp, 0, n)
            }
            val html = String(out.toByteArray(), Charsets.UTF_8)
            val rx = Regex("(?:href|src)\\s*=\\s*[\"']([^\"'#]+)[\"']", RegexOption.IGNORE_CASE)
            val seen = LinkedHashSet<String>()
            val list = ArrayList<DirectLink>()
            for (m in rx.findAll(html)) {
                val href = m.groupValues[1].trim()
                val low = href.lowercase()
                if (low.startsWith("javascript:") || low.startsWith("mailto:") || low.startsWith("data:")) continue
                val abs = try { URL(base, href).toString() } catch (e: Exception) { continue }
                val path = try { URL(abs).path ?: "" } catch (e: Exception) { "" }
                val last = path.substringAfterLast('/')
                val ext = last.substringAfterLast('.', "").lowercase()
                if (ext.isEmpty() || !PAGE_FILE_EXT.contains(ext)) continue
                if (!seen.add(abs)) continue
                val nm = try { URLDecoder.decode(last, "UTF-8") } catch (e: Exception) { last }
                list.add(DirectLink(abs, sanitizeName(nm)))
                if (list.size >= 500) break
            }
            return list
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun schedule() {
        if (!inited) return
        val max = settings.maxSimultaneous
        var running = 0
        for (it in items) if (it.isRunning() && jobs.containsKey(it.id)) running++
        // A network that is not allowed: nothing new starts until an allowed one is there.
        if (netReason != null) running = max
        val order = items.sortedWith(compareByDescending<DirectItem> { it.priority }.thenBy { it.queueOrder }.thenBy { it.createdAt })
        for (it in order) {
            if (running >= max) break
            if (it.status == DirectStatus.QUEUED && !jobs.containsKey(it.id)) {
                val job = DirectJob(it)
                jobs[it.id] = job
                it.stopFlag = 0
                it.status = DirectStatus.CHECKING
                running++
                val t = Thread(null, job, "dd-job-" + it.id.take(6), 512 * 1024)
                t.isDaemon = true
                t.start()
            }
        }
        if (jobs.isNotEmpty()) {
            appContext?.let { DirectDownloadService.start(it) }
        }
        notifyChanged()
    }

    private fun jobEnded(item: DirectItem) {
        jobs.remove(item.id)
        if (item.netPaused && item.status == DirectStatus.PAUSED && netReason == null) {
            item.netPaused = false
            item.error = null
            item.stopFlag = 0
            item.status = DirectStatus.QUEUED
            save(item)
        }
        when (item.stopFlag) {
            3 -> removeItem(item, false)
            4 -> removeItem(item, true)
            else -> {}
        }
        if (item.status == DirectStatus.FAILED && tryNextMirror(item)) {
            item.stopFlag = 0
            item.status = DirectStatus.QUEUED
            save(item)
            schedule()
            return
        }
        if (item.status == DirectStatus.COMPLETED && item.checksumAuto && item.checksumAlgo.isNotEmpty() && !item.zipEntry) {
            runChecksum(item.id)
        }
        if (item.status == DirectStatus.COMPLETED && !item.zipEntry) {
            if (item.finOpen) appContext?.let { DirectDownloadService.openFile(it, item) }
            if (item.finUnzip) unzipFinished(item)
        }
        if (item.status == DirectStatus.COMPLETED) {
            if (item.zipEntry && item.zipGroup.isNotBlank()) {
                // A ZIP card gives one notification, when all its files are finished.
                val ms = items.filter { it.zipEntry && it.zipGroup == item.zipGroup && it.status != DirectStatus.CANCELLED }
                if (item.finNotify && settings.notifyDone && ms.all { it.status == DirectStatus.COMPLETED }) {
                    val label = "ZIP: " + sanitizeName(nameFromUrl(item.url) ?: "files") + " (" + ms.size + (if (ms.size == 1) " file)" else " files)")
                    appContext?.let { DirectDownloadService.notifyFinished(it, item, true, label) }
                }
            } else if (item.finNotify && settings.notifyDone) appContext?.let { DirectDownloadService.notifyFinished(it, item, true) }
        } else if (item.status == DirectStatus.FAILED) {
            if (settings.notifyFailed) appContext?.let { DirectDownloadService.notifyFinished(it, item, false) }
        }
        schedule()
    }

    // Listeners (the list view and the service use these to repaint).
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    fun notifyChanged() {
        for (l in listeners) {
            try { main.post { l() } } catch (e: Exception) {}
        }
    }

    fun activeCount(): Int {
        var n = 0
        for (it in items) if (it.isActiveOrQueued()) n++
        return n
    }

    // ==================================================================
    // One running download
    // ==================================================================

    private class DirectJob(val item: DirectItem) : Runnable {

        private val workersAlive = AtomicInteger(0)
        private val pendingStarts = AtomicInteger(0)
        private val receiving = AtomicInteger(0)
        private val sessionBytes = AtomicLong(0L)
        private val workers = CopyOnWriteArrayList<Thread>()

        @Volatile private var fatal: String? = null
        @Volatile private var quiesce = false
        @Volatile private var fallbackSingle = false
        @Volatile private var activeLimit = Int.MAX_VALUE
        @Volatile private var limitChangedNs = 0L
        @Volatile private var retesting = false
        @Volatile private var peakReceiving = 0
        @Volatile private var rampTarget = 4
        @Volatile private var rampStopped = false
        @Volatile private var rampNote: String? = null
        @Volatile private var deviceNote: String? = null
        @Volatile private var resumeNote: String? = null
        @Volatile private var singleNote: String? = null
        @Volatile private var streamNote: String? = null
        @Volatile private var sizeNote: String? = null
        @Volatile private var completed = false
        private val limitLock = Any()

        private fun partFile(): File = File(item.folder, item.fileName + ".part")

        private fun maxRetries(): Int =
            if (settings.autoRetry) settings.maxRetries else 0

        override fun run() {
            try {
                execute()
            } catch (t: Throwable) {
                if (fatal == null && item.stopFlag == 0) fatal = friendly(t)
            }
            quiesceWorkers()
            afterRun()
            DirectDownloadManager.jobEnded(item)
        }

        private fun afterRun() {
            if (item.runStartMs > 0L) {
                item.activeMs += System.currentTimeMillis() - item.runStartMs
                item.runStartMs = 0L
            }
            item.retriesTotal += item.retryCount.getAndSet(0)
            item.dropsTotal += item.dropCount.get()
            item.activeConns = 0
            item.speedBps = 0L
            item.etaSec = -1L
            when {
                completed -> {
                    item.status = DirectStatus.COMPLETED
                    item.error = null
                    item.note = null
                    item.completedAt = System.currentTimeMillis()
                }
                item.stopFlag == 1 -> {
                    synchronized(item.lock) { for (s in item.segs) { s.owner = null; s.next = s.written } }
                    item.status = DirectStatus.PAUSED
                }
                item.stopFlag == 2 -> {
                    discardPartialStatic(item)
                    item.status = DirectStatus.CANCELLED
                }
                item.stopFlag == 3 || item.stopFlag == 4 -> {
                    // removed by jobEnded
                }
                else -> {
                    item.status = DirectStatus.FAILED
                    item.error = fatal ?: "The download stopped unexpectedly"
                }
            }
            save(item)
            notifyChanged()
        }

        private fun discardPartialStatic(it: DirectItem) {
            try { File(it.folder, it.fileName + ".part").delete() } catch (e: Exception) {}
            synchronized(it.lock) { it.segs.clear() }
        }

        private fun stopped(): Boolean = item.stopFlag != 0

        private fun sleepMs(ms: Long) {
            var left = ms
            while (left > 0 && !stopped() && !quiesce) {
                val step = if (left > 200) 200L else left
                try { Thread.sleep(step) } catch (e: InterruptedException) { return }
                left -= step
            }
        }

        // -------------------- preparation and main loop ------------------

        private fun execute() {
            item.status = DirectStatus.CHECKING
            item.error = null
            item.attempts.set(0)
            item.accepted.set(0)
            item.dropCount.set(0)
            item.retryCount.set(0)
            item.clearSamples()
            item.serverLimit = 0
            item.runStartMs = System.currentTimeMillis()
            save(item)
            notifyChanged()

            val folder = File(item.folder)
            if (!folder.exists() && !folder.mkdirs()) {
                throw DirectException("Cannot create the folder " + item.folder)
            }
            if (!folder.canWrite()) {
                throw DirectException("Cannot write to the folder " + item.folder)
            }

            if (!item.probed) {
                val p = probe(item.url)
                if (stopped()) return
                if (p.error != null) throw DirectException(p.error)
                item.finalUrl = p.finalUrl
                item.total = p.size
                item.acceptRanges = p.acceptRanges
                item.probed = true
                applyProbeInfo(item, p)
            }
            if (stopped()) return
            if (item.zipEntry && item.zipBase < 0L) {
                resolveZipBase()
                if (stopped()) return
            }

            // Streaming needs ranges: say so and download normally when the server has none.
            streamNote = null
            if (item.stream && (!item.acceptRanges || item.total <= 0L)) {
                item.stream = false
                streamNote = "Streaming while downloading is not possible: this server doesn't support range requests."
            }

            val part = partFile()

            // Build or repair the segment table.
            synchronized(item.lock) {
                val partMissing = !part.exists()
                if (partMissing) item.segs.clear()
                if (!item.acceptRanges || item.total <= 0L) {
                    val hadData = item.segs.any { it.written > it.start }
                    if (hadData) {
                        resumeNote = "This server can't resume a download, so it started again from the beginning."
                    }
                    item.segs.clear()
                    item.segs.add(DirectSeg(0L, if (item.total > 0L) item.total - 1L else Long.MAX_VALUE, 0L, 0L))
                } else if (item.segs.isEmpty()) {
                    buildInitialSegments()
                }
                for (s in item.segs) {
                    s.owner = null
                    s.next = s.written
                }
                // Streaming: small chunks from the start, so the first connections fill the file in order.
                if (item.stream && item.acceptRanges && item.total > 0L) item.chunkForStream()
            }

            // Disk space.
            if (item.total > 0L) {
                val have = item.downloadedBytes()
                val need = item.total - have
                val free = folder.usableSpace
                if (free < need + 1024L * 1024L) {
                    throw DirectException(
                        "Not enough storage space (needs " + DirectFormat.size(need) +
                            ", " + DirectFormat.size(free) + " free)"
                    )
                }
            }
            RandomAccessFile(part, "rw").use { raf ->
                if (item.total > 0L) {
                    if (raf.length() != item.total) raf.setLength(item.total)
                } else {
                    // Unknown size, single stream: always starts empty.
                    raf.setLength(0L)
                }
            }

            rampTarget = synchronized(item.lock) { item.segs.count { !it.isDone() } }.coerceAtLeast(1)
            val segCount = synchronized(item.lock) { item.segs.size }
            if (!item.unlimited && item.acceptRanges && item.total > 0L && segCount < item.customConn) {
                sizeNote = "This file is only big enough for $segCount connections (each one needs at least 64 KB), " +
                    "so $segCount are used. Your setting stays at ${item.customConn}."
            }
            if (item.downloadedBytes() > 0L) item.resumes++
            item.status = DirectStatus.DOWNLOADING
            save(item)
            notifyChanged()

            mainLoop()
        }

        /** Finds where the entry's data starts inside the ZIP (the local header says how long its name and extra field are). */
        private fun resolveZipBase() {
            val target = if (item.finalUrl.isNotBlank()) item.finalUrl else item.url
            val h = fetchRange(target, item.zipLocal, item.zipLocal + 29L)
            if (le32(h, 0) != 0x04034b50L) {
                throw DirectException("The ZIP changed on the server (a file was not found where it should be)")
            }
            val base = item.zipLocal + 30L + le16(h, 26) + le16(h, 28)
            if (base + item.total > item.zipRemoteTotal) {
                throw DirectException("The ZIP changed on the server (a file is longer than the ZIP)")
            }
            item.zipBase = base
            save(item)
        }

        /** Unpacks the downloaded bytes of a ZIP entry into the real file and checks size and CRC. */
        private fun unpackEntry(part: File) {
            item.note = "Unpacking the file..."
            notifyChanged()
            val usize = item.zipUSize
            val free = File(item.folder).usableSpace
            if (usize > 0L && free < usize + 1024L * 1024L) {
                throw DirectException(
                    "Not enough storage space to unpack (needs " + DirectFormat.size(usize) +
                        ", " + DirectFormat.size(free) + " free)"
                )
            }
            var finalName = item.fileName
            if (File(item.folder, finalName).exists()) finalName = uniqueName(item.folder, item.fileName, item.id)
            val dst = File(item.folder, finalName)
            val tmp = File(item.folder, "$finalName.unpack")
            val crc = java.util.zip.CRC32()
            var size = 0L
            try {
                java.io.FileInputStream(part).use { fis ->
                    val src: java.io.InputStream = if (item.zipMethod == 8) {
                        java.util.zip.InflaterInputStream(
                            java.io.SequenceInputStream(fis, java.io.ByteArrayInputStream(byteArrayOf(0))),
                            java.util.zip.Inflater(true), 65536
                        )
                    } else fis
                    java.io.FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = src.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            crc.update(buf, 0, n)
                            size += n
                        }
                    }
                }
                if (item.zipUSize >= 0L && size != item.zipUSize) {
                    throw DirectException("The file inside the ZIP is damaged (wrong size after unpacking)")
                }
                if (item.zipCrc >= 0L && crc.value != item.zipCrc) {
                    throw DirectException("The file inside the ZIP is damaged (its checksum does not match)")
                }
                if (!tmp.renameTo(dst)) throw DirectException("Could not rename the unpacked file")
            } catch (e: Exception) {
                try { tmp.delete() } catch (_: Exception) {}
                if (e is DirectException) throw e
                throw DirectException("Could not unpack the file: " + (e.message ?: e.javaClass.simpleName))
            }
            try { part.delete() } catch (_: Exception) {}
            item.fileName = finalName
            item.note = null
        }

        private fun buildInitialSegments() {
            val total = item.total
            val count: Int
            if (item.unlimited) {
                count = minOf(4L, maxOf(1L, total / (MIN_SPLIT * 2))).toInt()
            } else {
                val bySize = maxOf(1L, total / 65536L)
                count = minOf(item.customConn.toLong(), bySize, 8192L).toInt().coerceAtLeast(1)
            }
            val base = total / count
            var pos = 0L
            for (i in 0 until count) {
                val end = if (i == count - 1) total - 1L else pos + base - 1L
                item.segs.add(DirectSeg(pos, end, pos, pos))
                pos = end + 1L
            }
        }

        private fun mainLoop() {
            var lastSave = System.nanoTime()
            var lastTickNs = System.nanoTime()
            var lastTickBytes = 0L
            var ema = 0.0
            val startNs = System.nanoTime()
            var rampStartNs = startNs
            var rampStartBytes = 0L
            var nextRampNs = startNs + 3_000_000_000L
            var prevWindowSpeed = -1.0
            var noGain = 0
            var lastSampleNs = startNs

            while (true) {
                if (stopped()) return
                val f = fatal
                if (f != null) throw DirectException(f)

                if (fallbackSingle) switchToSingleConnection()

                if (allSegmentsDone()) {
                    quiesceWorkers()
                    finalizeFile()
                    return
                }

                if (item.stream && item.acceptRanges && item.total > 0L) item.chunkForStream()
                topUpWorkers()

                try { Thread.sleep(300) } catch (e: InterruptedException) { return }

                val now = System.nanoTime()

                // Statistics
                val bytesNow = sessionBytes.get()
                val dt = (now - lastTickNs) / 1e9
                if (dt > 0.0) {
                    val inst = (bytesNow - lastTickBytes) / dt
                    ema = if (ema == 0.0) inst else ema * 0.6 + inst * 0.4
                    lastTickNs = now
                    lastTickBytes = bytesNow
                }
                item.activeConns = receiving.get()
                item.speedBps = ema.toLong()
                val elapsed = (now - startNs) / 1e9
                item.avgBps = if (elapsed > 0.5) (bytesNow / elapsed).toLong() else 0L
                if (item.total > 0L && item.speedBps > 0L) {
                    val remaining = item.total - item.downloadedBytes()
                    item.etaSec = if (remaining > 0) remaining / item.speedBps else 0L
                } else {
                    item.etaSec = -1L
                }

                // Per-connection speeds, the graph history, the peak speed and the server limit found.
                if (dt > 0.0) {
                    synchronized(item.lock) {
                        for (sg in item.segs) {
                            if (sg.owner != null) {
                                val inst = (sg.written - sg.prevW).coerceAtLeast(0L) / dt
                                sg.bps = if (sg.bps == 0L) inst.toLong() else (sg.bps * 0.6 + inst * 0.4).toLong()
                            } else {
                                sg.bps = 0L
                            }
                            sg.prevW = sg.written
                        }
                    }
                }
                if (item.speedBps > item.peakBps) item.peakBps = item.speedBps
                item.serverLimit = if (activeLimit == Int.MAX_VALUE) 0 else activeLimit
                if (now - lastSampleNs >= 900_000_000L) {
                    lastSampleNs = now
                    item.addSample(item.speedBps, item.activeConns)
                }

                // Re-test the server limit now and then: it may have been
                // measured while other connections were still starting.
                synchronized(limitLock) {
                    if (activeLimit != Int.MAX_VALUE && now - limitChangedNs > 20_000_000_000L &&
                        activeLimit < connectionBudget()
                    ) {
                        activeLimit++
                        retesting = true
                        limitChangedNs = now
                        refreshNote()
                    }
                }

                // Unlimited: add connections while the speed keeps improving.
                if (item.unlimited && !rampStopped && item.acceptRanges && activeLimit == Int.MAX_VALUE &&
                    now >= nextRampNs
                ) {
                    val secs = (now - rampStartNs) / 1e9
                    val sp = if (secs > 0.0) (bytesNow - rampStartBytes) / secs else 0.0
                    val improved = prevWindowSpeed < 0.0 || sp >= prevWindowSpeed * 1.10
                    if (improved) noGain = 0 else noGain++
                    prevWindowSpeed = sp
                    if (noGain >= 2) {
                        rampStopped = true
                        rampNote = "Stopped adding connections: the speed is no longer improving."
                    } else {
                        val budget = connectionBudget()
                        if (rampTarget >= budget) {
                            rampStopped = true
                            rampNote = "Stopped adding connections: this device's limit ($budget) was reached."
                        } else {
                            val newTarget = minOf(budget.toLong(), rampTarget * 2L).toInt()
                            if (growSegments(newTarget)) {
                                rampTarget = newTarget
                            } else {
                                rampStopped = true
                                rampNote = "Stopped adding connections: the remaining data is too small to split."
                            }
                        }
                    }
                    refreshNote()
                    rampStartNs = now
                    rampStartBytes = bytesNow
                    nextRampNs = now + 3_000_000_000L
                }

                if (now - lastSave > 2_000_000_000L) {
                    save(item)
                    lastSave = now
                }
                notifyChanged()
            }
        }

        // -------------------- segments ------------------------------

        private fun allSegmentsDone(): Boolean = synchronized(item.lock) {
            item.segs.isNotEmpty() && item.segs.all { it.isDone() }
        }

        private fun claimableCount(): Int = synchronized(item.lock) {
            item.segs.count { it.owner == null && !it.isDone() }
        }

        private fun claim(owner: Any): DirectSeg? = synchronized(item.lock) {
            var found: DirectSeg? = null
            // Streaming: the free part nearest to where the player is reading comes first.
            if (item.stream && item.acceptRanges) {
                val pp = item.playPos
                var bestStart = Long.MAX_VALUE
                for (s in item.segs) {
                    if (s.owner == null && !s.isDone() && s.end >= pp && s.start < bestStart) {
                        found = s
                        bestStart = s.start
                    }
                }
            }
            if (found == null) {
                for (s in item.segs) {
                    if (s.owner == null && !s.isDone()) {
                        found = s
                        break
                    }
                }
            }
            if (found != null) {
                found.owner = owner
                found.next = found.written
            }
            found
        }

        private fun release(seg: DirectSeg, owner: Any) {
            synchronized(item.lock) {
                if (seg.owner === owner) {
                    seg.owner = null
                    seg.next = seg.written
                }
            }
        }

        /** Splits the biggest unfinished range in two. Returns false when nothing is big enough. */
        private fun splitLargest(): Boolean = synchronized(item.lock) {
            var best: DirectSeg? = null
            var bestRem = 0L
            for (s in item.segs) {
                if (s.end == Long.MAX_VALUE) continue
                val rem = s.end - s.next + 1L
                if (rem > bestRem) {
                    bestRem = rem
                    best = s
                }
            }
            if (best == null || bestRem < 2L * MIN_SPLIT) {
                false
            } else {
                val mid = best.next + bestRem / 2L
                val fresh = DirectSeg(mid, best.end, mid, mid)
                best.end = mid - 1L
                item.segs.add(item.segs.indexOf(best) + 1, fresh)
                true
            }
        }

        /** Makes sure at least `target` unfinished ranges exist, by splitting. Returns true if the target is met. */
        private fun growSegments(target: Int): Boolean {
            val before = synchronized(item.lock) { item.segs.count { !it.isDone() } }
            var guard = 0
            while (guard < 100000) {
                val unfinished = synchronized(item.lock) { item.segs.count { !it.isDone() } }
                if (unfinished >= target) return true
                if (!splitLargest()) return unfinished > before
                guard++
            }
            return true
        }

        private fun switchToSingleConnection() {
            fallbackSingle = false
            quiesceWorkersKeepRunning()
            synchronized(item.lock) {
                item.acceptRanges = false
                item.segs.clear()
                item.segs.add(DirectSeg(0L, if (item.total > 0L) item.total - 1L else Long.MAX_VALUE, 0L, 0L))
                singleNote = "The server stopped honouring range requests, so the download restarted with 1 connection."
            }
            try {
                RandomAccessFile(partFile(), "rw").use { it.setLength(if (item.total > 0L) item.total else 0L) }
            } catch (e: Exception) {
            }
            rampStopped = true
            save(item)
        }

        // -------------------- workers --------------------------------

        private fun desiredWorkers(): Int {
            val budget = connectionBudget()
            val base = if (item.unlimited) rampTarget else item.customConn
            var d = minOf(base.toLong(), budget.toLong()).toInt()
            // A player is waiting for a spot the download has not reached: one extra connection goes there.
            if (item.stream && item.acceptRanges && item.seekWait.get() > 0) d += 1
            if (!item.unlimited) {
                deviceNote = if (base > budget) {
                    "This device can safely keep only about $budget connections open (memory / open-file limit), " +
                        "so $budget are used. Your setting stays at $base."
                } else null
            }
            if (activeLimit != Int.MAX_VALUE) d = minOf(d, activeLimit)
            if (!item.acceptRanges) d = 1
            return d.coerceAtLeast(1)
        }

        private fun topUpWorkers() {
            val want = desiredWorkers()
            var alive = workersAlive.get()
            // The count was raised while downloading: split the remaining data so there are enough parts.
            if (!item.unlimited && item.acceptRanges && item.total > 0L && want > alive) {
                growSegments(want)
            }
            val spare = claimableCount() - pendingStarts.get()
            var toStart = minOf(want - alive, spare)
            while (toStart > 0) {
                spawnWorker()
                alive++
                toStart--
            }
            refreshNote()
        }

        private fun spawnWorker() {
            val w = Worker()
            workersAlive.incrementAndGet()
            pendingStarts.incrementAndGet()
            val t = Thread(null, w, "dd-w", 256 * 1024)
            t.isDaemon = true
            workers.add(t)
            t.start()
        }

        private fun refreshNote() {
            val parts = ArrayList<String>()
            if (activeLimit != Int.MAX_VALUE) {
                parts.add(
                    "The server allows only about $activeLimit ${if (activeLimit == 1) "connection" else "connections"} at once for this file." +
                        (if (item.unlimited) "" else " Your setting stays at ${item.customConn}.")
                )
            }
            deviceNote?.let { parts.add(it) }
            sizeNote?.let { parts.add(it) }
            rampNote?.let { parts.add(it) }
            if (!item.acceptRanges && item.probed) {
                parts.add("The server doesn't support range requests, so 1 connection is used.")
            }
            resumeNote?.let { parts.add(it) }
            singleNote?.let { parts.add(it) }
            streamNote?.let { parts.add(it) }
            item.note = if (parts.isEmpty()) null else parts.joinToString("\n")
        }

        private fun quiesceWorkersKeepRunning() {
            quiesce = true
            closeConnections(item)
            joinWorkers()
            quiesce = false
            workers.clear()
            workersAlive.set(0)
            pendingStarts.set(0)
            receiving.set(0)
        }

        private fun quiesceWorkers() {
            quiesce = true
            closeConnections(item)
            joinWorkers()
        }

        private fun joinWorkers() {
            for (t in workers) {
                try { t.join(4000) } catch (e: InterruptedException) {}
            }
        }

        private fun setFatal(msg: String) {
            if (fatal == null) fatal = msg
        }

        // -------------------- the worker ------------------------------

        private inner class Worker : Runnable {
            @Volatile var progressed = false
            @Volatile var lastError: String = "Download error"

            override fun run() {
                var failures = 0
                var first = true
                try {
                    while (!quiesce && !stopped() && fatal == null) {
                        if (workersAlive.get() > activeLimit) break
                        // The connection count was lowered while downloading: surplus workers stop as they finish a part.
                        val boost = if (item.stream && item.seekWait.get() > 0) 1 else 0
                        if (!item.unlimited && item.acceptRanges && workersAlive.get() > item.customConn + boost) break
                        val seg = claim(this)
                        if (first) {
                            pendingStarts.decrementAndGet()
                            first = false
                        }
                        if (seg == null) break
                        progressed = false
                        item.attempts.incrementAndGet()
                        val outcome = try {
                            download(seg)
                        } finally {
                            release(seg, this)
                        }
                        when (outcome) {
                            OUT_DONE -> failures = 0
                            OUT_STOPPED -> break
                            OUT_FALLBACK -> {
                                fallbackSingle = true
                                break
                            }
                            OUT_FATAL -> {
                                setFatal(lastError)
                                break
                            }
                            OUT_LIMIT -> {
                                // Give connections that were being accepted at the same
                                // moment time to start, then read how many the server let in.
                                sleepMs(400)
                                val accepted = maxOf(receiving.get(), peakReceiving)
                                var understood = false
                                synchronized(limitLock) {
                                    if (activeLimit == Int.MAX_VALUE) {
                                        if (accepted > 0) {
                                            activeLimit = accepted
                                            limitChangedNs = System.nanoTime()
                                            rampStopped = true
                                            understood = true
                                        }
                                    } else {
                                        understood = true
                                        if (retesting) {
                                            // The extra connection we tried was refused: back to the old limit.
                                            activeLimit = maxOf(1, activeLimit - 1)
                                            retesting = false
                                            limitChangedNs = System.nanoTime()
                                        }
                                    }
                                }
                                if (!understood) {
                                    failures++
                                    if (failures > maxRetries()) {
                                        setFatal(lastError)
                                        break
                                    }
                                }
                                sleepMs(1100)
                            }
                            else -> { // OUT_RETRY
                                item.retryCount.incrementAndGet()
                                if (progressed) failures = 0
                                failures++
                                if (failures > maxRetries()) {
                                    setFatal(lastError)
                                    break
                                }
                                sleepMs(minOf(10000L, 1000L * failures))
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!quiesce && !stopped()) setFatal(friendly(e))
                } finally {
                    if (first) pendingStarts.decrementAndGet()
                    workersAlive.decrementAndGet()
                }
            }

            private fun download(seg: DirectSeg): Int {
                val startPos = synchronized(item.lock) { seg.written }
                val bounded = seg.end != Long.MAX_VALUE
                val ranged = item.acceptRanges && item.total > 0L
                // A file inside a ZIP is read from its place in the ZIP.
                val zb = if (item.zipEntry) item.zipBase else 0L
                val range: String? =
                    if (ranged) "bytes=${startPos + zb}-" + (if (bounded) (seg.end + zb).toString() else "") else null
                val target = if (item.finalUrl.isNotBlank()) item.finalUrl else item.url

                var conn: HttpURLConnection? = null
                var raf: RandomAccessFile? = null
                var counted = false
                try {
                    val opened: HttpURLConnection = try {
                        openFollow(target, range, item)
                    } catch (e: DirectException) {
                        lastError = e.message ?: "Download error"
                        return OUT_FATAL
                    } catch (e: IOException) {
                        if (quiesce || stopped()) return OUT_STOPPED
                        lastError = friendly(e)
                        // A refused or reset connection while others are
                        // receiving normally means the server's limit.
                        val limitLike = e is ConnectException || e is SocketException ||
                            e is SocketTimeoutException || e is java.io.EOFException
                        return if (limitLike && receiving.get() > 0) OUT_LIMIT else OUT_RETRY
                    }
                    conn = opened
                    var cc: HttpURLConnection = opened
                    var code = cc.responseCode

                    if ((code == 403 || code == 404 || code == 410) && item.finalUrl.isNotBlank() &&
                        item.finalUrl != item.url
                    ) {
                        // The resolved link may have expired: resolve the original again once.
                        try {
                            item.conns.remove(cc)
                            cc.disconnect()
                            val again = openFollow(item.url, range, item)
                            conn = again
                            cc = again
                            code = again.responseCode
                            if (code == 200 || code == 206) item.finalUrl = again.url.toString()
                        } catch (e: Exception) {
                            lastError = friendly(e)
                            return OUT_RETRY
                        }
                    }

                    when {
                        code == 206 && ranged -> {
                            val cr = parseContentRange(cc.getHeaderField("Content-Range"))
                            if (cr == null || cr.start != startPos + zb) {
                                lastError = "The server sent an invalid Content-Range answer"
                                return OUT_FATAL
                            }
                            val remoteTotal = if (item.zipEntry) item.zipRemoteTotal else item.total
                            if (cr.total > 0L && remoteTotal > 0L && cr.total != remoteTotal) {
                                lastError = "The file changed on the server (its size is different now)"
                                return OUT_FATAL
                            }
                        }
                        code == 200 && !ranged -> { /* plain stream */ }
                        code == 200 && ranged -> return OUT_FALLBACK
                        code == 429 || code == 503 -> {
                            lastError = "The server is busy (HTTP $code)"
                            return OUT_LIMIT
                        }
                        code == 401 || code == 403 -> {
                            lastError = "Access denied (HTTP $code). The link may have expired or needs a login."
                            return OUT_FATAL
                        }
                        code == 404 || code == 410 -> {
                            lastError = "File not found (HTTP $code). The link may have expired."
                            return OUT_FATAL
                        }
                        code == 416 -> {
                            lastError = "The server rejected the range request (HTTP 416)"
                            return OUT_FATAL
                        }
                        else -> {
                            lastError = "The server answered HTTP $code"
                            return OUT_RETRY
                        }
                    }

                    val out = RandomAccessFile(partFile(), "rw")
                    raf = out
                    // The server accepted this connection: it counts as active from now on.
                    counted = true
                    item.accepted.incrementAndGet()
                    val nowActive = receiving.incrementAndGet()
                    if (nowActive > peakReceiving) peakReceiving = nowActive
                    val input = cc.inputStream
                    val buf = ByteArray(BUF)
                    var eof = false
                    var shrunk = false
                    while (true) {
                        if (quiesce || stopped()) return OUT_STOPPED
                        val n = input.read(buf)
                        if (n < 0) {
                            eof = true
                            break
                        }
                        if (n == 0) continue
                        var take = 0
                        var writePos = 0L
                        synchronized(item.lock) {
                            val limit = seg.end
                            val remaining = if (limit == Long.MAX_VALUE) Long.MAX_VALUE else limit - seg.next + 1L
                            take = if (remaining <= 0L) 0 else minOf(n.toLong(), remaining).toInt()
                            writePos = seg.next
                            if (take > 0) seg.next += take
                        }
                        if (take <= 0) {
                            shrunk = true
                            break
                        }
                        throttle(take, item)
                        out.seek(writePos)
                        out.write(buf, 0, take)
                        synchronized(item.lock) { seg.written += take }
                        sessionBytes.addAndGet(take.toLong())
                        progressed = true
                        if (take < n) {
                            shrunk = true
                            break
                        }
                    }
                    if (eof && !bounded) {
                        // Unknown size: the stream ended, so this is the whole file.
                        synchronized(item.lock) {
                            seg.end = seg.written - 1L
                            item.total = seg.written
                        }
                        return OUT_DONE
                    }
                    val done = synchronized(item.lock) { seg.isDone() }
                    return if (done || shrunk) OUT_DONE else {
                        lastError = "The server closed the connection early"
                        item.dropCount.incrementAndGet()
                        OUT_RETRY
                    }
                } catch (e: IOException) {
                    if (quiesce || stopped()) return OUT_STOPPED
                    val m = e.message ?: ""
                    if (m.contains("ENOSPC") || m.contains("No space left", ignoreCase = true)) {
                        lastError = "Not enough storage space"
                        return OUT_FATAL
                    }
                    lastError = friendly(e)
                    if (counted) item.dropCount.incrementAndGet()
                    return OUT_RETRY
                } catch (e: DirectException) {
                    lastError = e.message ?: "Download error"
                    return OUT_FATAL
                } catch (e: RuntimeException) {
                    // Closing a connection from another thread (Pause, Cancel) can make the network library
                    // throw a runtime error from inside a read; that is a stop, not a crash.
                    if (quiesce || stopped()) return OUT_STOPPED
                    lastError = friendly(e)
                    if (counted) item.dropCount.incrementAndGet()
                    return OUT_RETRY
                } finally {
                    if (counted) receiving.decrementAndGet()
                    try { raf?.close() } catch (_: Exception) {}
                    val cn = conn
                    if (cn != null) {
                        item.conns.remove(cn)
                        try { cn.disconnect() } catch (_: Exception) {}
                    }
                }
            }
        }

        // -------------------- finishing ------------------------------

        private fun finalizeFile() {
            val part = partFile()
            // 1. The ranges must cover the file exactly, with nothing missing and nothing overlapping.
            val problem: String? = synchronized(item.lock) {
                val sorted = item.segs.sortedBy { it.start }
                var msg: String? = null
                var expect = 0L
                for (s in sorted) {
                    if (s.start != expect) {
                        msg = "Verification failed: bytes $expect-${s.start - 1} are missing or overlap"
                        break
                    }
                    if (s.end == Long.MAX_VALUE || s.written != s.end + 1L) {
                        msg = "Verification failed: a segment is not complete"
                        break
                    }
                    expect = s.end + 1L
                }
                if (msg == null && item.total > 0L && expect != item.total) {
                    msg = "Verification failed: ${item.total - expect} bytes are missing"
                }
                msg
            }
            if (problem != null) throw DirectException(problem)

            // 2. The file on disk must have exactly the expected length.
            val expectedLen = synchronized(item.lock) {
                item.segs.maxOfOrNull { it.end + 1L } ?: 0L
            }
            RandomAccessFile(part, "rw").use { raf ->
                if (raf.length() != expectedLen) raf.setLength(expectedLen)
            }
            item.total = expectedLen

            if (item.zipEntry) {
                unpackEntry(part)
                completed = true
                return
            }

            // 3. Rename to the real name, never overwriting an existing file.
            var finalName = item.fileName
            if (File(item.folder, finalName).exists()) {
                finalName = uniqueName(item.folder, item.fileName, item.id)
            }
            val dst = File(item.folder, finalName)
            if (!part.renameTo(dst)) {
                throw DirectException("Could not rename the finished file")
            }
            item.fileName = finalName
            completed = true
        }
    }
}

/** One file inside a ZIP, as listed in its index. */
class DirectZipEntry(
    val path: String,
    val csize: Long,
    val usize: Long,
    val method: Int,
    val crc: Long,
    val localOffset: Long
)

class DirectZipListing(
    val finalUrl: String,
    val total: Long,
    val entries: List<DirectZipEntry>,
    val skipped: Int
)

class DirectHealth(
    val score: Int,
    val label: String,
    val attempts: Int,
    val answered: Int,
    val dropped: Int
)

/** Numbers for the Swarm, Pieces and Peers tabs, worked out from the real download. */
object DirectInfo {

    /** Health and score (0-100) of this download's connection to the server; null until a connection was tried. */
    fun health(item: DirectItem): DirectHealth? {
        val attempts = item.attempts.get()
        if (attempts <= 0) return null
        val ok = item.accepted.get()
        val drops = item.dropCount.get()
        val successRate = minOf(1.0, ok.toDouble() / attempts)
        val a = 50.0 * successRate
        val dropRate = if (ok > 0) drops.toDouble() / ok else if (drops > 0) 1.0 else 0.0
        val b = 25.0 * (1.0 - minOf(1.0, dropRate))
        val sp = ArrayList<Double>()
        for (x in item.sampleList()) if (x[1] > 0L) sp.add(x[1].toDouble())
        val c: Double
        if (sp.size < 5) {
            c = 25.0
        } else {
            var mean = 0.0
            for (v in sp) mean += v
            mean /= sp.size
            var varSum = 0.0
            for (v in sp) varSum += (v - mean) * (v - mean)
            val sd = Math.sqrt(varSum / sp.size)
            val cv = if (mean > 0.0) sd / mean else 1.0
            c = 25.0 * (1.0 - minOf(1.0, cv))
        }
        val score = Math.round(a + b + c).toInt().coerceIn(0, 100)
        val label = when {
            score >= 90 -> "Excellent"
            score >= 70 -> "Healthy"
            score >= 40 -> "Weak"
            else -> "Critical"
        }
        return DirectHealth(score, label, attempts, ok, drops)
    }

    /** One server holds the whole file, so this is 1.00 copies once it has answered. */
    fun availability(item: DirectItem): String {
        if (!item.probed && item.attempts.get() == 0) return "Not checked yet"
        if (item.status == DirectStatus.FAILED && item.attempts.get() > 0 && item.accepted.get() == 0) {
            return "0.00 copies (the server did not answer)"
        }
        return "1.00 copies (one server holds the whole file)"
    }

    /**
     * The file cut into `cells` equal blocks: 2 = fully downloaded, 1 = being
     * downloaded right now, 0 = missing. Null while the size is not known.
     */
    fun pieceMap(item: DirectItem, cells: Int): IntArray? {
        val total = item.total
        if (total <= 0L || cells <= 0) return null
        val out = IntArray(cells)
        if (item.status == DirectStatus.COMPLETED) {
            java.util.Arrays.fill(out, 2)
            return out
        }
        val bs = (total + cells - 1L) / cells
        synchronized(item.lock) {
            for (i in 0 until cells) {
                val a = i.toLong() * bs
                val b = minOf(total, a + bs) - 1L
                if (a > b) {
                    out[i] = 2
                    continue
                }
                var covered = 0L
                var active = false
                for (sg in item.segs) {
                    val de = sg.written - 1L
                    if (de >= sg.start) {
                        val lo = maxOf(a, sg.start)
                        val hi = minOf(b, de)
                        if (hi >= lo) covered += hi - lo + 1L
                    }
                    // "Downloading now" is the block each open connection is writing into.
                    if (sg.owner != null && sg.end != Long.MAX_VALUE && sg.written <= sg.end &&
                        sg.written >= a && sg.written <= b
                    ) {
                        active = true
                    }
                }
                out[i] = if (covered >= b - a + 1L) 2 else if (active) 1 else 0
            }
        }
        return out
    }
}

// =====================================================================
// Web UI side of the direct downloads. WebUiServer only forwards the
// requests "/api/direct/<name>" here; everything the Web UI shows comes
// from the same DirectDownloadManager the app screens use. The JSON is
// written by hand and read with a tiny parser so this part can be tested
// on its own.
// =====================================================================
object DirectWebApi {

    // ---------------- tiny JSON reader (objects, arrays, strings, numbers, booleans, null)
    private class Reader(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            if (i >= s.length) return null
            val c = s[i]
            return when {
                c == '{' -> obj()
                c == '[' -> arr()
                c == '"' -> str()
                s.startsWith("true", i) -> { i += 4; true }
                s.startsWith("false", i) -> { i += 5; false }
                s.startsWith("null", i) -> { i += 4; null }
                else -> num()
            }
        }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++
            ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (i < s.length) {
                ws()
                val k = str()
                ws()
                if (i < s.length && s[i] == ':') i++
                m[k] = value()
                ws()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == '}') { i++ }
                break
            }
            return m
        }
        fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++
            ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (i < s.length) {
                l.add(value())
                ws()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == ']') { i++ }
                break
            }
            return l
        }
        fun str(): String {
            val sb = StringBuilder()
            if (i < s.length && s[i] == '"') i++
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') break
                if (c == '\\' && i < s.length) {
                    val e = s[i++]
                    when (e) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (i + 4 <= s.length) {
                                sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: '?')
                                i += 4
                            }
                        }
                        else -> sb.append(e)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }
        fun num(): Any? {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] == '-' || s[i] == '+' || s[i] == '.' || s[i] == 'e' || s[i] == 'E')) i++
            val t = s.substring(st, i)
            if (t.isEmpty()) { i++; return null }
            return t.toLongOrNull() ?: t.toDoubleOrNull()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parse(body: String): Map<String, Any?> {
        return try {
            val v = Reader(body).value()
            if (v is Map<*, *>) v as Map<String, Any?> else emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun Map<String, Any?>.s(k: String): String = (this[k] as? String) ?: ""
    private fun Map<String, Any?>.l(k: String, d: Long): Long = (this[k] as? Number)?.toLong() ?: d
    private fun Map<String, Any?>.b(k: String, d: Boolean): Boolean = (this[k] as? Boolean) ?: d

    // ---------------- tiny JSON writer
    private fun q(v: String): String {
        val sb = StringBuilder("\"")
        for (ch in v) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> {}
                '\t' -> sb.append(' ')
                else -> if (ch.code < 0x20) sb.append(' ') else sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }

    private fun err(msg: String) = "{\"ok\":false,\"error\":" + q(msg) + "}"

    fun statusLabel(it: DirectItem): String = when (it.status) {
        DirectStatus.QUEUED -> DirectDownloadManager.netReason ?: "Queued"
        DirectStatus.CHECKING -> "Checking the link..."
        DirectStatus.DOWNLOADING -> if (it.stream) "Downloading in order" else "Downloading"
        DirectStatus.PAUSED -> if (it.netPaused) (DirectDownloadManager.netReason ?: "Paused") else "Paused"
        DirectStatus.COMPLETED -> "Completed"
        DirectStatus.FAILED -> "Failed: " + (it.error ?: "unknown error")
        DirectStatus.CANCELLED -> "Cancelled"
    }

    private fun priorityName(p: Int): String = when (p) { 2 -> "High"; 0 -> "Low"; else -> "Normal" }

    private fun summary(item: DirectItem, sb: StringBuilder) {
        val st = item.status
        val total = item.total
        val done = item.downloadedBytes()
        val running = item.isRunning()
        sb.append("\"id\":").append(q(item.id))
        sb.append(",\"name\":").append(q(item.fileName))
        sb.append(",\"url\":").append(q(item.url))
        sb.append(",\"folder\":").append(q(item.folder))
        sb.append(",\"status\":").append(q(st.name))
        sb.append(",\"statusLabel\":").append(q(statusLabel(item)))
        sb.append(",\"error\":").append(q(item.error ?: ""))
        sb.append(",\"note\":").append(q(if (st == DirectStatus.COMPLETED) "" else (item.note ?: "")))
        sb.append(",\"total\":").append(total)
        sb.append(",\"done\":").append(done)
        sb.append(",\"percent\":").append(if (total > 0) String.format(java.util.Locale.US, "%.1f", done * 100.0 / total) else "-1")
        sb.append(",\"speed\":").append(if (st == DirectStatus.DOWNLOADING) item.speedBps else 0L)
        sb.append(",\"avg\":").append(item.avgBps)
        sb.append(",\"eta\":").append(if (st == DirectStatus.DOWNLOADING) item.etaSec else -1L)
        sb.append(",\"active\":").append(if (running) item.activeConns else 0)
        sb.append(",\"connLabel\":").append(q(item.connectionLabel()))
        sb.append(",\"unlimited\":").append(item.unlimited)
        sb.append(",\"customConn\":").append(item.customConn)
        sb.append(",\"speedLimit\":").append(item.speedLimitKBps)
        sb.append(",\"speedLimitLabel\":").append(q(item.speedLimitLabel()))
        sb.append(",\"netWait\":").append(q(if (item.netPaused) (DirectDownloadManager.netReason ?: "") else ""))
        sb.append(",\"priority\":").append(item.priority)
        sb.append(",\"priorityName\":").append(q(priorityName(item.priority)))
        sb.append(",\"created\":").append(item.createdAt)
        sb.append(",\"queue\":").append(item.queueOrder)
        sb.append(",\"completed\":").append(item.completedAt)
        sb.append(",\"canPause\":").append(st == DirectStatus.DOWNLOADING || st == DirectStatus.CHECKING || st == DirectStatus.QUEUED)
        sb.append(",\"canResume\":").append(st == DirectStatus.PAUSED)
        sb.append(",\"canCancel\":").append(st == DirectStatus.DOWNLOADING || st == DirectStatus.CHECKING || st == DirectStatus.QUEUED || st == DirectStatus.PAUSED)
        sb.append(",\"canRetry\":").append(st == DirectStatus.FAILED || st == DirectStatus.CANCELLED)
        sb.append(",\"canRefresh\":").append(DirectDownloadManager.canRefreshLink(item))
        sb.append(",\"canMirror\":").append(DirectDownloadManager.canMirror(item))
        sb.append(",\"mirrors\":[")
        sb.append("{\"url\":").append(q(item.url)).append(",\"state\":\"use\"}")
        for (mu in item.mirrors) sb.append(",{\"url\":").append(q(mu)).append(",\"state\":\"backup\"}")
        for (mu in item.mirrorFailed) sb.append(",{\"url\":").append(q(mu)).append(",\"state\":\"failed\"}")
        sb.append("]")
        sb.append(",\"finNotify\":").append(item.finNotify)
        sb.append(",\"finOpen\":").append(item.finOpen)
        sb.append(",\"finUnzip\":").append(item.finUnzip)
        sb.append(",\"finDelZip\":").append(item.finDelZip)
        sb.append(",\"finResult\":").append(q(item.finResult))
        sb.append(",\"csAlgo\":").append(q(item.checksumAlgo))
        sb.append(",\"csExpected\":").append(q(item.checksumExpected))
        sb.append(",\"csAuto\":").append(item.checksumAuto)
        sb.append(",\"csState\":").append(q(item.checksumState))
        sb.append(",\"csCalc\":").append(q(item.checksumCalc))
        sb.append(",\"csText\":").append(q(DirectDownloadManager.checksumText(item)))
        sb.append(",\"canOpen\":").append(st == DirectStatus.COMPLETED)
        val live = st != DirectStatus.COMPLETED && st != DirectStatus.CANCELLED
        sb.append(",\"stream\":").append(item.stream && live)
        sb.append(",\"canStream\":").append(DirectDownloadManager.canStream(item) && live)
        sb.append(",\"canPlay\":").append(item.stream && st != DirectStatus.FAILED && st != DirectStatus.CANCELLED)
        sb.append(",\"ready\":").append(if (item.stream && live) item.contiguousFrom(0L) else -1L)
        sb.append(",\"zipEntry\":").append(item.zipEntry)
        sb.append(",\"zipGroup\":").append(q(item.zipGroup))
        sb.append(",\"zipLocal\":").append(item.zipLocal)
    }

    private fun detail(item: DirectItem, sb: StringBuilder) {
        summary(item, sb)
        // General
        sb.append(",\"probed\":").append(item.probed)
        sb.append(",\"acceptRanges\":").append(item.acceptRanges)
        // Peers = the live connections
        val segs = synchronized(item.lock) { ArrayList(item.segs) }
        segs.sortBy { it.start }
        var done = 0
        var waiting = 0
        var openNow = 0
        val rows = StringBuilder()
        var shown = 0
        for ((i, sg) in segs.withIndex()) {
            if (sg.isDone()) { done++; continue }
            if (sg.owner == null) { waiting++; continue }
            openNow++
            if (shown < 40) {
                val len = if (sg.end == Long.MAX_VALUE) -1L else sg.end - sg.start + 1L
                val have = (sg.written - sg.start).coerceAtLeast(0L)
                val pct = if (len > 0) (have * 100L / len) else 0L
                if (shown > 0) rows.append(',')
                rows.append("{\"n\":").append(i + 1)
                rows.append(",\"start\":").append(sg.start)
                rows.append(",\"end\":").append(if (len > 0) sg.end + 1L else -1L)
                rows.append(",\"pct\":").append(pct)
                rows.append(",\"speed\":").append(sg.bps).append('}')
                shown++
            }
        }
        sb.append(",\"peers\":{\"open\":").append(openNow)
        sb.append(",\"finished\":").append(done)
        sb.append(",\"waiting\":").append(waiting)
        sb.append(",\"parts\":").append(segs.size)
        sb.append(",\"rows\":[").append(rows).append("]}")
        // Trackers = the server
        val u = item.finalUrl.ifBlank { item.url }
        sb.append(",\"server\":{\"host\":").append(q(item.serverHost))
        sb.append(",\"ip\":").append(q(item.serverIp))
        sb.append(",\"https\":").append(u.lowercase().startsWith("https"))
        sb.append(",\"httpCode\":").append(item.httpCode)
        sb.append(",\"contentType\":").append(q(item.contentType))
        sb.append(",\"lastModified\":").append(q(item.lastModified))
        sb.append(",\"etag\":").append(q(item.etag))
        sb.append(",\"software\":").append(q(item.serverHeader))
        sb.append(",\"finalUrl\":").append(q(u))
        sb.append(",\"redirects\":[")
        if (item.redirects.isNotBlank()) {
            val rl = item.redirects.split("\n")
            for ((i, r) in rl.withIndex()) {
                if (i > 0) sb.append(',')
                sb.append(q(r))
            }
        }
        sb.append("]}")
        // Swarm
        val h = DirectInfo.health(item)
        sb.append(",\"swarm\":{\"availability\":").append(q(DirectInfo.availability(item)))
        if (h == null) {
            sb.append(",\"health\":null")
        } else {
            sb.append(",\"health\":{\"label\":").append(q(h.label))
            sb.append(",\"score\":").append(h.score)
            sb.append(",\"attempts\":").append(h.attempts)
            sb.append(",\"answered\":").append(h.answered)
            sb.append(",\"dropped\":").append(h.dropped).append('}')
        }
        sb.append(",\"samples\":[")
        val sm = item.sampleList()
        for ((i, x) in sm.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append('[').append(x[0]).append(',').append(x[1]).append(',').append(x[2]).append(']')
        }
        sb.append("]}")
        // Pieces
        val pm = DirectInfo.pieceMap(item, 250)
        sb.append(",\"pieces\":")
        if (pm == null) {
            sb.append("null")
        } else {
            sb.append("{\"block\":").append((item.total + pm.size - 1L) / pm.size)
            sb.append(",\"cells\":\"")
            for (c in pm) sb.append(c)
            sb.append("\"}")
        }
        // Statistics
        sb.append(",\"stats\":{\"peak\":").append(item.peakBps)
        sb.append(",\"activeMs\":").append(item.timeActiveMs())
        sb.append(",\"retries\":").append(item.retriesTotal + item.retryCount.get())
        sb.append(",\"drops\":").append(item.dropsTotal + item.dropCount.get())
        sb.append(",\"resumes\":").append(item.resumes)
        sb.append(",\"serverLimit\":").append(item.serverLimit).append('}')
        sb.append(",\"comment\":").append(q(item.comment))
    }

    private fun settingsJson(): String {
        val st = DirectDownloadManager.settings
        return "{\"unlimited\":" + st.unlimited +
            ",\"lastStream\":" + st.lastStream +
            ",\"customConnections\":" + st.customConnections +
            ",\"maxSimultaneous\":" + st.maxSimultaneous +
            ",\"speedLimitKBps\":" + st.speedLimitKBps +
            ",\"autoRetry\":" + st.autoRetry +
            ",\"maxRetries\":" + st.maxRetries +
            ",\"defaultFolder\":" + q(st.defaultFolder) +
            ",\"autoResume\":" + st.autoResume +
            ",\"csDefault\":" + q(st.csDefault) +
            ",\"nStarted\":" + st.notifyStarted + ",\"nDone\":" + st.notifyDone + ",\"nFailed\":" + st.notifyFailed +
            ",\"nSound\":" + st.notifySound + ",\"nSilent\":" + st.notifySilent +
            ",\"finNotify\":" + st.finNotify + ",\"finOpen\":" + st.finOpen +
            ",\"finUnzip\":" + st.finUnzip + ",\"finDelZip\":" + st.finDelZip +
            ",\"networkMode\":" + q(st.networkMode) +
            ",\"networkModeEffective\":" + q(DirectDownloadManager.effectiveNetworkMode()) + "}"
    }

    private fun validLink(u: String): Boolean {
        val l = u.lowercase()
        return l.startsWith("http://") || l.startsWith("https://")
    }

    /**
     * Handles "/api/direct/<name>". Returns the JSON text, or null when the name is unknown.
     * `id` is the "id" query parameter, `defaultFolder` the app's normal save folder.
     */
    fun handle(method: String, name: String, id: String?, body: String, defaultFolder: String): String? {
        try {
            when {
                method == "GET" && name == "list" -> {
                    val sb = StringBuilder("{\"ok\":true,\"items\":[")
                    var first = true
                    for (item in DirectDownloadManager.items) {
                        if (!first) sb.append(',')
                        first = false
                        sb.append('{')
                        summary(item, sb)
                        sb.append('}')
                    }
                    sb.append("],\"settings\":").append(settingsJson())
                    sb.append(",\"defaultFolder\":").append(q(DirectDownloadManager.settings.defaultFolder.ifBlank { defaultFolder }))
                    sb.append('}')
                    return sb.toString()
                }

                method == "GET" && name == "item" -> {
                    val item = DirectDownloadManager.find(id ?: "") ?: return err("That download no longer exists")
                    val sb = StringBuilder("{\"ok\":true,\"item\":{")
                    detail(item, sb)
                    sb.append("}}")
                    return sb.toString()
                }

                method == "GET" && (name == "mediainfo" || name == "mediainfolight") -> {
                    val item = DirectDownloadManager.find(id ?: "") ?: return err("That download no longer exists")
                    if (item.status != DirectStatus.COMPLETED) return err("The file is not finished yet")
                    val f = File(item.folder, item.fileName)
                    if (!f.exists()) return err("The file is not on the phone")
                    val text = (if (name == "mediainfolight") MediaInfoNative.lightReport(f.absolutePath) else MediaInfoNative.report(f.absolutePath)) ?: return err("MediaInfo could not read this file")
                    return "{\"ok\":true,\"name\":" + q(item.fileName) + ",\"text\":" + q(text) + "}"
                }

                method == "GET" && name == "settings" ->
                    return "{\"ok\":true,\"settings\":" + settingsJson() + ",\"defaultFolder\":" + q(defaultFolder) + "}"

                method == "POST" && name == "settings" -> {
                    val m = parse(body)
                    val st = DirectDownloadManager.settings
                    if (m.containsKey("unlimited")) st.unlimited = m.b("unlimited", st.unlimited)
                    if (m.containsKey("customConnections")) st.customConnections = m.l("customConnections", 8L).coerceIn(1L, 100000L).toInt()
                    if (m.containsKey("lastStream")) st.lastStream = m.b("lastStream", st.lastStream)
                    if (m.containsKey("maxSimultaneous")) st.maxSimultaneous = m.l("maxSimultaneous", 3L).coerceIn(1L, 1000L).toInt()
                    if (m.containsKey("speedLimitKBps")) st.speedLimitKBps = m.l("speedLimitKBps", 0L).coerceIn(0L, 100000000L).toInt()
                    if (m.containsKey("autoRetry")) st.autoRetry = m.b("autoRetry", st.autoRetry)
                    if (m.containsKey("maxRetries")) st.maxRetries = m.l("maxRetries", 5L).coerceIn(1L, 1000L).toInt()
                    if (m.containsKey("defaultFolder")) st.defaultFolder = m.s("defaultFolder")
                    if (m.containsKey("autoResume")) st.autoResume = m.b("autoResume", st.autoResume)
                    if (m.containsKey("networkMode")) st.networkMode = m.s("networkMode")
                    if (m.containsKey("csDefault")) st.csDefault = m.s("csDefault")
                    if (m.containsKey("nStarted")) st.notifyStarted = m.b("nStarted", st.notifyStarted)
                    if (m.containsKey("nDone")) st.notifyDone = m.b("nDone", st.notifyDone)
                    if (m.containsKey("nFailed")) st.notifyFailed = m.b("nFailed", st.notifyFailed)
                    if (m.containsKey("nSound")) st.notifySound = m.b("nSound", st.notifySound)
                    if (m.containsKey("nSilent")) st.notifySilent = m.b("nSilent", st.notifySilent)
                    if (m.containsKey("finNotify")) st.finNotify = m.b("finNotify", st.finNotify)
                    if (m.containsKey("finOpen")) st.finOpen = m.b("finOpen", st.finOpen)
                    if (m.containsKey("finUnzip")) st.finUnzip = m.b("finUnzip", st.finUnzip)
                    if (m.containsKey("finDelZip")) st.finDelZip = m.b("finDelZip", st.finDelZip)
                    DirectDownloadManager.settingsChanged()
                    return "{\"ok\":true,\"settings\":" + settingsJson() + "}"
                }

                method == "POST" && name == "probe" -> {
                    val url = parse(body).s("url").trim()
                    if (!validLink(url)) return err("Only http:// and https:// links are supported")
                    val dupP = DirectDownloadManager.findDuplicate(url)
                    if (dupP != null) return err(DirectDownloadManager.duplicateMessage(dupP))
                    val p = DirectDownloadManager.probe(url)
                    if (p.error != null) return err(p.error)
                    val sb = StringBuilder("{\"ok\":true,\"isPage\":").append(p.isPage)
                    sb.append(",\"name\":").append(q(p.fileName))
                    sb.append(",\"size\":").append(p.size)
                    sb.append(",\"acceptRanges\":").append(p.acceptRanges)
                    sb.append(",\"zipCapable\":").append(!p.isPage && p.acceptRanges && p.size > 0L &&
                        (p.fileName.lowercase().endsWith(".zip") || p.contentType.lowercase().contains("zip")))
                    sb.append(",\"finalUrl\":").append(q(p.finalUrl))
                    sb.append(",\"links\":[")
                    if (p.isPage) {
                        val links = DirectDownloadManager.listPageFiles(url)
                        for ((i, l) in links.withIndex()) {
                            if (i > 0) sb.append(',')
                            sb.append("{\"url\":").append(q(l.url)).append(",\"name\":").append(q(l.name)).append('}')
                        }
                    }
                    sb.append("]}")
                    return sb.toString()
                }

                method == "POST" && name == "batch_preview" -> {
                    val r = DirectDownloadManager.parseBatch(parse(body).s("text"))
                    val sb = StringBuilder("{\"ok\":true,\"count\":").append(r.links.size)
                    sb.append(",\"invalid\":").append(r.invalid).append(",\"duplicates\":").append(r.duplicates)
                    sb.append(",\"tooMany\":").append(r.tooMany).append(",\"names\":[")
                    var first = true
                    for (u in r.links.take(6)) {
                        if (!first) sb.append(',')
                        first = false
                        sb.append(q(DirectDownloadManager.batchName(u)))
                    }
                    sb.append("]}")
                    return sb.toString()
                }

                method == "POST" && name == "batch_add" -> {
                    val m = parse(body)
                    val r = DirectDownloadManager.parseBatch(m.s("text"))
                    if (r.links.isEmpty()) return err("No new links found")
                    val st = DirectDownloadManager.settings
                    val folder = m.s("folder").trim().ifBlank { st.defaultFolder.ifBlank { defaultFolder } }
                    val unlimited = m.b("unlimited", st.unlimited)
                    val custom = m.l("custom", st.customConnections.toLong()).coerceIn(1L, 100000L).toInt()
                    val priority = m.l("priority", 1L).coerceIn(0L, 2L).toInt()
                    val n = DirectDownloadManager.addBatch(r.links, folder, unlimited, custom, priority, m.b("start", true))
                    return "{\"ok\":true,\"added\":$n,\"skipped\":" + (r.duplicates + r.invalid) + "}"
                }

                method == "POST" && name == "add" -> {
                    val m = parse(body)
                    val list = (m["items"] as? List<*>) ?: emptyList<Any?>()
                    if (list.isEmpty()) return err("Nothing to download")
                    val st = DirectDownloadManager.settings
                    val folder = m.s("folder").trim().ifBlank { st.defaultFolder.ifBlank { defaultFolder } }
                    val unlimited = m.b("unlimited", st.unlimited)
                    val custom = m.l("custom", st.customConnections.toLong()).coerceIn(1L, 100000L).toInt()
                    val priority = m.l("priority", 1L).coerceIn(0L, 2L).toInt()
                    val wantStream = m.b("stream", false)
                    var added = 0
                    var dupes = 0
                    var dupName = ""
                    for (e in list) {
                        @Suppress("UNCHECKED_CAST")
                        val it = e as? Map<String, Any?> ?: continue
                        val u = it.s("url").trim()
                        if (!validLink(u)) continue
                        val dupA = DirectDownloadManager.findDuplicate(u)
                        if (dupA != null) {
                            dupes++
                            dupName = dupA.fileName
                            continue
                        }
                        var nm = it.s("name").trim()
                        var pr: DirectProbe? = null
                        if (nm.isBlank()) {
                            pr = DirectDownloadManager.probe(u)
                            if (pr.error != null) return err(pr.error)
                            nm = pr.fileName
                        }
                        DirectDownloadManager.add(u, nm, folder, pr, unlimited, custom, priority, wantStream)
                        added++
                    }
                    if (added == 0 && dupes > 0) {
                        return err(if (dupes == 1) "Download already added: $dupName" else "These downloads are already added")
                    }
                    if (added == 0) return err("Enter a valid http:// or https:// link")
                    return "{\"ok\":true,\"added\":$added,\"skipped\":$dupes}"
                }

                method == "POST" && name == "action" -> {
                    val m = parse(body)
                    val did = m.s("id")
                    val item = DirectDownloadManager.find(did) ?: return err("That download no longer exists")
                    when (m.s("action")) {
                        "pause" -> DirectDownloadManager.pause(did)
                        "resume" -> DirectDownloadManager.resume(did)
                        "retry" -> DirectDownloadManager.retry(did)
                        "cancel" -> DirectDownloadManager.cancel(did)
                        "delete" -> DirectDownloadManager.delete(did, m.b("deleteFile", false))
                        "priority" -> DirectDownloadManager.setPriority(did, m.l("value", 1L).coerceIn(0L, 2L).toInt())
                        "comment" -> DirectDownloadManager.setComment(did, m.s("text"))
                        "stream" -> {
                            if (!DirectDownloadManager.setStream(did, m.b("on", false))) {
                                return err("This server doesn't support range requests, so streaming isn't possible")
                            }
                        }
                        "stream_open" -> {
                            // Starts (or resumes) the download before the browser's player asks for data.
                            if (DirectDownloadManager.streamUrl(did) == null) return err("Streaming isn't on for this download")
                        }
                        "mirror_add" -> {
                            val why = DirectDownloadManager.addMirror(did, m.s("url"))
                            if (why != null) return err(why)
                        }
                        "mirror_remove" -> {
                            if (!DirectDownloadManager.removeMirror(did, m.s("url"))) return err("That link is not in the list")
                        }
                        "finish_set" -> {
                            if (!DirectDownloadManager.setFinish(did, m.b("notify", true), m.b("open", false), m.b("unzip", false), m.b("delzip", false))) {
                                return err("That download no longer exists")
                            }
                        }
                        "checksum_set" -> {
                            val why = DirectDownloadManager.setChecksum(did, m.s("algo"), m.s("expected"), m.b("auto", false))
                            if (why != null) return err(why)
                        }
                        "checksum_run" -> {
                            val why = DirectDownloadManager.runChecksum(did)
                            if (why != null) return err(why)
                        }
                        "refresh_link" -> {
                            val why = DirectDownloadManager.refreshLink(did, m.s("url"))
                            if (why != null) return err(why)
                        }
                        "speedlimit" -> {
                            val kb = m.l("kbps", 0L).coerceIn(0L, 100000000L).toInt()
                            if (!DirectDownloadManager.setSpeedLimit(did, kb)) return err("That download no longer exists")
                        }
                        "connections" -> {
                            val n = m.l("custom", item.customConn.toLong()).coerceIn(1L, 100000L).toInt()
                            if (!DirectDownloadManager.setConnections(did, m.b("unlimited", false), n)) {
                                return err("That download no longer exists")
                            }
                        }
                        else -> return err("Unknown action")
                    }
                    return "{\"ok\":true}"
                }

                method == "POST" && name == "zip_list" -> {
                    val url = parse(body).s("url").trim()
                    if (!validLink(url)) return err("Only http:// and https:// links are supported")
                    val l = DirectDownloadManager.listZip(url)
                    val sb = StringBuilder("{\"ok\":true,\"finalUrl\":").append(q(l.finalUrl))
                    sb.append(",\"total\":").append(l.total)
                    sb.append(",\"skipped\":").append(l.skipped)
                    sb.append(",\"entries\":[")
                    for ((i, e) in l.entries.sortedBy { it.path.lowercase() }.withIndex()) {
                        if (i > 0) sb.append(',')
                        sb.append("{\"path\":").append(q(e.path))
                        sb.append(",\"csize\":").append(e.csize)
                        sb.append(",\"usize\":").append(e.usize)
                        sb.append(",\"local\":").append(e.localOffset).append('}')
                    }
                    sb.append("]}")
                    return sb.toString()
                }

                method == "POST" && name == "zip_add" -> {
                    val m = parse(body)
                    val url = m.s("url").trim()
                    if (!validLink(url)) return err("Only http:// and https:// links are supported")
                    val offs = HashSet<Long>()
                    for (o in ((m["offsets"] as? List<*>) ?: emptyList<Any?>())) {
                        val n = (o as? Number)?.toLong()
                        if (n != null) offs.add(n)
                    }
                    if (offs.isEmpty()) return err("Nothing to download")
                    val st = DirectDownloadManager.settings
                    val folder = m.s("folder").trim().ifBlank { st.defaultFolder.ifBlank { defaultFolder } }
                    val unlimited = m.b("unlimited", st.unlimited)
                    val custom = m.l("custom", st.customConnections.toLong()).coerceIn(1L, 100000L).toInt()
                    val l = DirectDownloadManager.listZip(url)
                    var group = ""
                    var added = 0
                    var dupes = 0
                    for (e in l.entries) {
                        if (!offs.contains(e.localOffset)) continue
                        if (DirectDownloadManager.findDuplicate(url, e.localOffset) != null) {
                            dupes++
                            continue
                        }
                        if (group.isBlank()) group = DirectDownloadManager.existingZipGroup(url).ifBlank { DirectDownloadManager.createZipGroup(url, l) }
                        DirectDownloadManager.addZipEntry(url, e, l, folder, unlimited, custom, 1, group)
                        added++
                    }
                    if (added == 0 && dupes > 0) {
                        return err(if (dupes == 1) "Download already added" else "These downloads are already added")
                    }
                    if (added == 0) return err("Nothing to download")
                    return "{\"ok\":true,\"added\":$added,\"skipped\":$dupes}"
                }

                method == "GET" && name == "zip_files" -> {
                    val item = DirectDownloadManager.find(id ?: "") ?: return err("That download no longer exists")
                    if (!item.zipEntry) return err("This download is not a file from a ZIP")
                    val g = DirectDownloadManager.loadZipGroup(item.zipGroup)
                        ?: return "{\"ok\":true,\"legacy\":true,\"group\":" + q(item.zipGroup) + "}"
                    val have = DirectDownloadManager.zipItems(item.zipGroup)
                    val sb = StringBuilder("{\"ok\":true,\"legacy\":false,\"group\":").append(q(item.zipGroup)).append(",\"entries\":[")
                    for ((i, e) in g.second.entries.sortedBy { it.path.lowercase() }.withIndex()) {
                        if (i > 0) sb.append(',')
                        val h = have[e.localOffset]
                        sb.append("{\"path\":").append(q(e.path))
                        sb.append(",\"csize\":").append(e.csize)
                        sb.append(",\"usize\":").append(e.usize)
                        sb.append(",\"local\":").append(e.localOffset)
                        if (h == null) {
                            sb.append(",\"has\":false")
                        } else {
                            sb.append(",\"has\":true,\"status\":").append(q(h.status.name))
                            sb.append(",\"statusLabel\":").append(q(statusLabel(h)))
                            sb.append(",\"percent\":").append(if (h.total > 0L) String.format(java.util.Locale.US, "%.0f", h.downloadedBytes() * 100.0 / h.total) else "-1")
                            sb.append(",\"done\":").append(h.downloadedBytes())
                            sb.append(",\"total\":").append(h.total)
                            sb.append(",\"speed\":").append(h.speedBps)
                            sb.append(",\"eta\":").append(h.etaSec)
                        }
                        sb.append('}')
                    }
                    sb.append("]}")
                    return sb.toString()
                }

                method == "POST" && name == "zip_attach" -> {
                    val item = DirectDownloadManager.find(parse(body).s("id")) ?: return err("That download no longer exists")
                    if (!item.zipEntry) return err("This download is not a file from a ZIP")
                    val l = DirectDownloadManager.listZip(item.url)
                    val gid = DirectDownloadManager.createZipGroup(item.url, l)
                    DirectDownloadManager.attachZipGroup(item.url, item.zipRemoteTotal, gid)
                    return "{\"ok\":true}"
                }

                method == "POST" && name == "zip_switch" -> {
                    val m = parse(body)
                    val item = DirectDownloadManager.find(m.s("id")) ?: return err("That download no longer exists")
                    if (!DirectDownloadManager.canSwitchToZipFiles(item)) return err("This download can't be switched to chosen files")
                    val want = HashSet<Long>()
                    for (o in ((m["offsets"] as? List<*>) ?: emptyList<Any?>())) {
                        val n = (o as? Number)?.toLong()
                        if (n != null) want.add(n)
                    }
                    if (want.isEmpty()) return err("Tick at least one file")
                    val l = DirectDownloadManager.listZip(item.url)
                    val n = DirectDownloadManager.switchToZipFiles(item, l, want)
                    return "{\"ok\":true,\"added\":" + n + "}"
                }

                method == "POST" && name == "zip_apply" -> {
                    val m = parse(body)
                    val item = DirectDownloadManager.find(m.s("id")) ?: return err("That download no longer exists")
                    if (!item.zipEntry || item.zipGroup.isBlank()) return err("The list of this ZIP's files is not saved yet")
                    val want = HashSet<Long>()
                    for (o in ((m["offsets"] as? List<*>) ?: emptyList<Any?>())) {
                        val n = (o as? Number)?.toLong()
                        if (n != null) want.add(n)
                    }
                    val r = DirectDownloadManager.applyZipSelection(item.zipGroup, want, item)
                    return "{\"ok\":true,\"added\":" + r.first + ",\"removed\":" + r.second + "}"
                }

                method == "POST" && name == "group_action" -> {
                    val m = parse(body)
                    val g = m.s("group")
                    val members = ArrayList<DirectItem>()
                    if (g.isNotBlank()) {
                        for (x in DirectDownloadManager.items) if (x.zipEntry && x.zipGroup == g) members.add(x)
                    }
                    if (members.isEmpty()) return err("That download no longer exists")
                    when (m.s("action")) {
                        "refresh_link" -> {
                            val why = DirectDownloadManager.refreshZipLink(g, m.s("url"))
                            if (why != null) return err(why)
                        }
                        "pause" -> for (x in members) {
                            if (x.status == DirectStatus.DOWNLOADING || x.status == DirectStatus.CHECKING || x.status == DirectStatus.QUEUED) DirectDownloadManager.pause(x.id)
                        }
                        "resume" -> for (x in members) {
                            if (x.status == DirectStatus.PAUSED) DirectDownloadManager.resume(x.id)
                        }
                        "retry" -> {
                            val fails = members.filter { x -> x.status == DirectStatus.FAILED }
                            val targets = if (fails.isNotEmpty()) fails
                                else if (members.all { x -> x.status == DirectStatus.CANCELLED }) members else emptyList()
                            for (x in targets) DirectDownloadManager.retry(x.id)
                        }
                        "cancel" -> for (x in members) {
                            if (x.status == DirectStatus.DOWNLOADING || x.status == DirectStatus.CHECKING ||
                                x.status == DirectStatus.QUEUED || x.status == DirectStatus.PAUSED) DirectDownloadManager.cancel(x.id)
                        }
                        "delete" -> {
                            val df = m.b("deleteFile", false)
                            DirectDownloadManager.deleteMany(members.map { it.id }, df)
                        }
                        else -> return err("Unknown action")
                    }
                    return "{\"ok\":true}"
                }

                method == "POST" && name == "reorder" -> {
                    val m = parse(body)
                    val rows = ArrayList<List<String>>()
                    for (r in ((m["rows"] as? List<*>) ?: emptyList<Any?>())) {
                        val ids = (r as? List<*>)?.mapNotNull { x -> x as? String } ?: continue
                        rows.add(ids)
                    }
                    if (rows.isEmpty()) return err("Nothing to move")
                    DirectDownloadManager.reorderQueue(rows)
                    return "{\"ok\":true}"
                }

                method == "POST" && name == "pause_all" -> {
                    for (item in DirectDownloadManager.items) {
                        if (item.status == DirectStatus.DOWNLOADING || item.status == DirectStatus.CHECKING || item.status == DirectStatus.QUEUED) {
                            DirectDownloadManager.pause(item.id)
                        }
                    }
                    return "{\"ok\":true}"
                }

                method == "POST" && name == "resume_all" -> {
                    for (item in DirectDownloadManager.items) {
                        if (item.status == DirectStatus.PAUSED) DirectDownloadManager.resume(item.id)
                    }
                    return "{\"ok\":true}"
                }
            }
        } catch (e: Exception) {
            return err(DirectDownloadManager.friendly(e))
        }
        return null
    }
}

// =====================================================================
// Streaming while downloading: a small web server that only answers on
// this phone (127.0.0.1) and only for links that contain a secret token.
// A video player opens the link; the bytes come straight from the file
// that is still being downloaded. When the player asks for a part that is
// not there yet, it waits, and the download jumps to that spot.
// =====================================================================
object DirectStream {

    /** Size of the pieces the file is cut into for in-order downloading. */
    fun chunkSize(total: Long): Long = (total / 1500L).coerceIn(1024L * 1024L, 16L * 1024L * 1024L)

    /** How long a player may wait for data that does not arrive before the connection is closed. */
    @Volatile var stallMs: Long = 120_000L

    private val token: String = UUID.randomUUID().toString().replace("-", "").substring(0, 16)
    private var server: java.net.ServerSocket? = null

    @Volatile var port: Int = 0

    @Synchronized
    private fun ensureStarted(): Int {
        val existing = server
        if (existing != null && !existing.isClosed) return port
        val ss = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        server = ss
        port = ss.localPort
        val t = Thread({
            while (!ss.isClosed) {
                try {
                    val c = ss.accept()
                    val h = Thread({ handle(c) }, "dd-stream")
                    h.isDaemon = true
                    h.start()
                } catch (e: Exception) {
                    if (ss.isClosed) break
                }
            }
        }, "dd-stream-accept")
        t.isDaemon = true
        t.start()
        return port
    }

    fun urlFor(item: DirectItem): String {
        val p = ensureStarted()
        val name = java.net.URLEncoder.encode(item.fileName, "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$p/s/${item.id}/$token/$name"
    }

    fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts" -> "video/mp2t"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "ogg", "oga", "opus" -> "audio/ogg"
        "wav" -> "audio/wav"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        else -> "application/octet-stream"
    }

    private fun reply(out: java.io.OutputStream, status: String, text: String) {
        val b = text.toByteArray(Charsets.UTF_8)
        val h = "HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n"
        out.write(h.toByteArray(Charsets.ISO_8859_1))
        out.write(b)
        out.flush()
    }

    private fun sourceFile(item: DirectItem): File {
        val part = File(item.folder, item.fileName + ".part")
        return if (item.status != DirectStatus.COMPLETED && part.exists()) part else File(item.folder, item.fileName)
    }

    /**
     * Answers one GET or HEAD for the file of [item] on [out], waiting for data that is not
     * downloaded yet. Used by the phone-only player server above and by the Web UI's own stream route.
     * Throws when the other side closes the connection (seeking does that all the time).
     */
    fun serve(item: DirectItem, method: String, rangeHeader: String?, out: java.io.OutputStream) {
        if (item.status != DirectStatus.COMPLETED && !item.stream) {
            reply(out, "403 Forbidden", "Streaming is off for this download"); return
        }
            val total = item.total
        if (total <= 0L) { reply(out, "404 Not Found", "The size of the file is not known yet"); return }

        var start = 0L
        var end = total - 1L
        var partial = false
        val rh = rangeHeader
        if (rh != null && rh.startsWith("bytes=")) {
            val rp = rh.removePrefix("bytes=").split(",")[0].split("-", limit = 2)
            val a = rp.getOrNull(0)?.trim()?.toLongOrNull()
            val b = rp.getOrNull(1)?.trim()?.toLongOrNull()
            if (a != null) {
                start = a
                end = if (b != null) minOf(b, total - 1L) else total - 1L
                partial = true
            } else if (b != null) {
                start = (total - b).coerceAtLeast(0L)
                end = total - 1L
                partial = true
            }
        }
        if (start > end || start >= total) {
            val h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(h.toByteArray(Charsets.ISO_8859_1)); out.flush()
            return
        }

        val len = end - start + 1L
        val hd = StringBuilder()
        hd.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        hd.append("Content-Type: ").append(mimeFor(item.fileName)).append("\r\n")
        hd.append("Accept-Ranges: bytes\r\n")
        hd.append("Content-Length: ").append(len).append("\r\n")
        if (partial) hd.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
        hd.append("Connection: close\r\n\r\n")
        out.write(hd.toString().toByteArray(Charsets.ISO_8859_1))
        if (method == "HEAD") { out.flush(); return }

        var pos = start
        var waiting = false
        var lastProgress = System.currentTimeMillis()
        val buf = ByteArray(64 * 1024)
        var raf: RandomAccessFile? = null
        var rafPath = ""
        try {
            while (pos <= end) {
                val st = item.status
                val avail = if (st == DirectStatus.COMPLETED) total - pos else item.contiguousFrom(pos)
                if (avail <= 0L) {
                    // Not downloaded yet: the download works from here, and the player waits.
                    if (!waiting) {
                        waiting = true
                        item.seekWait.incrementAndGet()
                    }
                    item.playPos = pos
                    if (st != DirectStatus.COMPLETED) item.splitAtForSeek(pos)
                    if (st == DirectStatus.CANCELLED || st == DirectStatus.FAILED || DirectDownloadManager.find(item.id) == null) break
                    if (System.currentTimeMillis() - lastProgress > stallMs) break
                    out.flush()
                    try { Thread.sleep(120) } catch (e: InterruptedException) { break }
                    continue
                }
                if (waiting) {
                    waiting = false
                    item.seekWait.decrementAndGet()
                }
                val n = minOf(avail, end - pos + 1L, buf.size.toLong()).toInt()
                val f = sourceFile(item)
                if (raf == null || rafPath != f.path) {
                    try { raf?.close() } catch (_: Exception) {}
                    raf = RandomAccessFile(f, "r")
                    rafPath = f.path
                }
                raf.seek(pos)
                val r = raf.read(buf, 0, n)
                if (r <= 0) {
                    try { Thread.sleep(60) } catch (e: InterruptedException) { break }
                    continue
                }
                out.write(buf, 0, r)
                pos += r
                item.playPos = pos
                lastProgress = System.currentTimeMillis()
            }
            out.flush()
        } finally {
            if (waiting) item.seekWait.decrementAndGet()
            try { raf?.close() } catch (_: Exception) {}
        }
    }

    private fun handle(sock: java.net.Socket) {
        try {
            sock.soTimeout = 15000
            val rd = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val reqLine = rd.readLine() ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val l = rd.readLine() ?: break
                if (l.isEmpty()) break
                val c = l.indexOf(':')
                if (c > 0) headers[l.substring(0, c).trim().lowercase()] = l.substring(c + 1).trim()
            }
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            val out = java.io.BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
            sock.soTimeout = 0

            if (method != "GET" && method != "HEAD") { reply(out, "405 Method Not Allowed", "GET only"); return }
            val seg = path.split("/")
            if (seg.size < 5 || seg[1] != "s" || seg[3] != token) { reply(out, "404 Not Found", "Not found"); return }
            val item = DirectDownloadManager.find(seg[2])
            if (item == null) { reply(out, "404 Not Found", "That download no longer exists"); return }
            if (item.status != DirectStatus.COMPLETED && !item.stream) {
                reply(out, "403 Forbidden", "Streaming is off for this download"); return
            }
            serve(item, method, headers["range"], out)
        } catch (e: Exception) {
            // The player closed the connection (seeking does that all the time): nothing to do.
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }
}

object DirectFormat {
    /** "No limit", "500 KB/s" or "2 MB/s". */
    fun limit(kb: Int): String =
        if (kb <= 0) "No limit"
        else if (kb >= 1024 && kb % 1024 == 0) (kb / 1024).toString() + " MB/s"
        else "$kb KB/s"

    fun size(b: Long): String {
        if (b < 0) return "?"
        val kb = 1024.0
        val v = b.toDouble()
        return when {
            v < kb -> "$b B"
            v < kb * kb -> String.format("%.1f KB", v / kb)
            v < kb * kb * kb -> String.format("%.1f MB", v / (kb * kb))
            v < kb * kb * kb * kb -> String.format("%.2f GB", v / (kb * kb * kb))
            else -> String.format("%.2f TB", v / (kb * kb * kb * kb))
        }
    }

    fun speed(bps: Long): String = size(bps) + "/s"

    fun eta(sec: Long): String {
        if (sec < 0) return "--"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return when {
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${s}s"
            else -> "${s}s"
        }
    }
}

// =====================================================================
// Foreground service + notifications for direct downloads. It runs only
// while at least one direct download is active or queued.
// =====================================================================

class DirectDownloadService : android.app.Service() {

    companion object {
        const val CHANNEL = "direct_downloads"
        /** Finished / failed notifications use their own channel with sound (the progress channel is silent). */
        const val DONE_CHANNEL = "direct_done"
        /** Same alerts without sound or vibration (used for Silent mode or when sound is switched off). */
        const val QUIET_CHANNEL = "direct_done_quiet"
        private const val NOTIF_ID = 7421

        fun start(ctx: Context) {
            try {
                val i = android.content.Intent(ctx, DirectDownloadService::class.java)
                if (android.os.Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (e: Exception) {
                // Starting from the background can be refused by Android; the
                // download itself still runs while the app process is alive.
            }
        }

        fun ensureChannel(ctx: Context) {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                if (nm.getNotificationChannel(CHANNEL) == null) {
                    val ch = android.app.NotificationChannel(
                        CHANNEL, "Direct downloads", android.app.NotificationManager.IMPORTANCE_LOW
                    )
                    ch.description = "Progress of direct HTTP/HTTPS downloads"
                    nm.createNotificationChannel(ch)
                }
                if (nm.getNotificationChannel(DONE_CHANNEL) == null) {
                    val dc = android.app.NotificationChannel(
                        DONE_CHANNEL, "Direct downloads finished", android.app.NotificationManager.IMPORTANCE_DEFAULT
                    )
                    dc.description = "Sound when a direct download finishes or fails"
                    dc.enableVibration(true)
                    nm.createNotificationChannel(dc)
                }
                if (nm.getNotificationChannel(QUIET_CHANNEL) == null) {
                    val qc = android.app.NotificationChannel(
                        QUIET_CHANNEL, "Direct downloads alerts (silent)", android.app.NotificationManager.IMPORTANCE_LOW
                    )
                    qc.description = "Alerts without sound, used when sound is off in the Direct Download settings"
                    nm.createNotificationChannel(qc)
                }
            }
        }

        private fun openAppIntent(ctx: Context): android.app.PendingIntent {
            val i = android.content.Intent(ctx, MainActivity::class.java)
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
            return android.app.PendingIntent.getActivity(
                ctx, 0, i,
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        /** Opens a finished file. Android may refuse this while the app is in the background; then the notification opens it. */
        fun openFile(ctx: Context, item: DirectItem) {
            try {
                val i = viewIntent(ctx, item) ?: return
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
            } catch (e: Exception) {
            }
        }

        private fun viewIntent(ctx: Context, item: DirectItem): android.content.Intent? {
            val f = File(item.folder, item.fileName)
            if (!f.exists()) return null
            val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".provider", f)
            val ext = item.fileName.substringAfterLast('.', "").lowercase()
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val view = android.content.Intent(android.content.Intent.ACTION_VIEW)
            view.setDataAndType(uri, mime)
            view.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return view
        }

        fun notifyStarted(ctx: Context, item: DirectItem) {
            try {
                ensureChannel(ctx)
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                val loud = DirectDownloadManager.settings.notifySound && !DirectDownloadManager.settings.notifySilent
                val b = androidx.core.app.NotificationCompat.Builder(ctx, if (loud) DONE_CHANNEL else QUIET_CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_torrentor)
                    .setPriority(if (loud) androidx.core.app.NotificationCompat.PRIORITY_DEFAULT else androidx.core.app.NotificationCompat.PRIORITY_LOW)
                    .setDefaults(if (loud) androidx.core.app.NotificationCompat.DEFAULT_ALL else 0)
                    .setContentTitle("Download started")
                    .setContentText(item.fileName)
                    .setContentIntent(openAppIntent(ctx))
                    .setAutoCancel(true)
                    .setTimeoutAfter(15000L)
                nm.notify(8000 + (item.id.hashCode() and 0xFFFF), b.build())
            } catch (e: Exception) {
            }
        }

        fun notifyFinished(ctx: Context, item: DirectItem, ok: Boolean, label: String? = null) {
            try {
                ensureChannel(ctx)
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                val loud = DirectDownloadManager.settings.notifySound && !DirectDownloadManager.settings.notifySilent
                val b = androidx.core.app.NotificationCompat.Builder(ctx, if (loud) DONE_CHANNEL else QUIET_CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_torrentor)
                    .setPriority(if (loud) androidx.core.app.NotificationCompat.PRIORITY_DEFAULT else androidx.core.app.NotificationCompat.PRIORITY_LOW)
                    .setDefaults(if (loud) androidx.core.app.NotificationCompat.DEFAULT_ALL else 0)
                    .setContentTitle(if (ok) "Download complete" else "Download failed")
                    .setContentText(if (ok) (label ?: item.fileName) else item.fileName + " - " + (item.error ?: ""))
                    .setContentIntent(openAppIntent(ctx))
                    .setAutoCancel(true)
                if (ok && item.finOpen && !item.zipEntry) {
                    try {
                        val vi = viewIntent(ctx, item)
                        if (vi != null) {
                            b.setContentIntent(android.app.PendingIntent.getActivity(
                                ctx, 9000 + (item.id.hashCode() and 0xFFFF), vi,
                                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT))
                        }
                    } catch (e: Exception) {
                    }
                }
                nm.notify(9000 + (item.id.hashCode() and 0xFFFF), b.build())
            } catch (e: Exception) {
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (refresh()) handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: android.content.Intent?): android.os.IBinder? = null

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val n = build()
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun refresh(): Boolean {
        if (!DirectDownloadManager.isInited() || DirectDownloadManager.activeCount() == 0) {
            stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return false
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(NOTIF_ID, build())
        return true
    }

    private fun build(): android.app.Notification {
        var running = 0
        var queued = 0
        var speed = 0L
        var only: DirectItem? = null
        if (DirectDownloadManager.isInited()) {
            for (it in DirectDownloadManager.items) {
                if (it.isRunning()) {
                    running++
                    speed += it.speedBps
                    only = it
                } else if (it.status == DirectStatus.QUEUED) {
                    queued++
                }
            }
        }
        val title = if (running == 1 && only != null) only.fileName else "Direct downloads"
        val text = if (running == 1 && only != null) {
            val t = only.total
            val pct = if (t > 0) (only.downloadedBytes() * 100L / t).toInt() else -1
            (if (pct >= 0) "$pct%  " else "") + DirectFormat.speed(speed) +
                "  " + only.activeConns + " connections"
        } else {
            "$running downloading" + (if (queued > 0) ", $queued queued" else "") +
                "  " + DirectFormat.speed(speed)
        }
        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_torrentor)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(this))
            .build()
    }
}

// =====================================================================
// Screens and the list of direct downloads (all drawn in code, like the
// rest of the app).
// =====================================================================

class DirectProgressView(ctx: Context) : android.view.View(ctx) {
    private var fraction = -1f
    private var label = ""
    private val bg = android.graphics.Paint().apply { color = android.graphics.Color.BLACK }
    private val fg = android.graphics.Paint().apply { color = android.graphics.Color.parseColor("#2F7FD6") }
    private val fgEdge = android.graphics.Paint().apply {
        color = android.graphics.Color.parseColor("#4A93E0")
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val edge = android.graphics.Paint().apply {
        color = android.graphics.Color.parseColor("#2E2E2E")
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val tp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textAlign = android.graphics.Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val d = ctx.resources.displayMetrics.density

    fun set(frac: Float, text: String) {
        if (frac != fraction || text != label) {
            fraction = frac
            label = text
            invalidate()
        }
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), (26 * d).toInt())
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val wi = width.toFloat()
        val hi = height.toFloat()
        canvas.drawRect(0f, 0f, wi, hi, bg)
        // Like the torrent card: a finished download shows a plain black bar, no blue fill.
        if (fraction >= 0f && fraction < 1f) {
            val fw = wi * fraction.coerceIn(0f, 1f)
            canvas.drawRect(0f, 0f, fw, hi, fg)
            canvas.drawRect(0f, 0f, fw, hi, fgEdge)
        }
        canvas.drawRect(0f, 0f, wi, hi, edge)
        tp.textSize = 12f * d
        canvas.drawText(label, wi / 2f, hi / 2f + tp.textSize / 3f, tp)
    }
}

/** The speed / connections graph of the Swarm tab (last 2 minutes, one point every second). */
class DirectGraphView(ctx: Context) : android.view.View(ctx) {
    private var samples: List<LongArray> = emptyList()
    private val d = ctx.resources.displayMetrics.density
    private val bgP = android.graphics.Paint().apply { color = android.graphics.Color.parseColor("#2D2D2D") }
    private val speedP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.parseColor("#4CD964")
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2f * d
        strokeJoin = android.graphics.Paint.Join.ROUND
    }
    private val connP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.parseColor("#42A5F5")
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2f * d
        strokeJoin = android.graphics.Paint.Join.ROUND
    }
    private val textP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textSize = 12f * d
    }

    private val ringP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.parseColor("#4DD0E1")
        style = android.graphics.Paint.Style.STROKE
        strokeCap = android.graphics.Paint.Cap.ROUND
    }

    fun set(s: List<LongArray>) {
        samples = s
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), (170 * d).toInt())
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val wi = width.toFloat()
        val hi = height.toFloat()
        canvas.drawRect(0f, 0f, wi, hi, bgP)
        val n = samples.size
        if (n < 2) {
            textP.color = android.graphics.Color.WHITE
            // Waiting for data: a turning ring and dots that come and go.
            val t = System.currentTimeMillis()
            val cx = 22f * d
            val cy = hi / 2f
            val r = 8f * d
            ringP.strokeWidth = 2.5f * d
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, ((t / 4L) % 360L).toFloat(), 260f, false, ringP)
            val dots = ".".repeat(((t / 400L) % 4L).toInt())
            canvas.drawText("Collecting data" + dots, 40f * d, cy + 5f * d, textP)
            postInvalidateDelayed(40L)
            return
        }
        var maxS = 1L
        var maxC = 1L
        for (x in samples) {
            if (x[1] > maxS) maxS = x[1]
            if (x[2] > maxC) maxC = x[2]
        }
        val top = 24f * d
        val gh = hi - top - 8f * d
        val step = wi / 119f
        val pathS = android.graphics.Path()
        val pathC = android.graphics.Path()
        for (i in 0 until n) {
            val x = wi - (n - 1 - i) * step
            val ys = top + gh - (samples[i][1].toFloat() / maxS.toFloat()) * gh
            val yc = top + gh - (samples[i][2].toFloat() / maxC.toFloat()) * gh
            if (i == 0) {
                pathS.moveTo(x, ys)
                pathC.moveTo(x, yc)
            } else {
                pathS.lineTo(x, ys)
                pathC.lineTo(x, yc)
            }
        }
        canvas.drawPath(pathS, speedP)
        canvas.drawPath(pathC, connP)
        textP.color = android.graphics.Color.parseColor("#4CD964")
        canvas.drawText("speed (top " + DirectFormat.speed(maxS) + ")", 8f * d, 16f * d, textP)
        textP.color = android.graphics.Color.parseColor("#42A5F5")
        canvas.drawText("connections (top $maxC)", wi / 2f + 8f * d, 16f * d, textP)
    }
}

/** The Pieces tab: the file cut into blocks - blue = have, green = downloading now, grey = missing. */
class DirectPiecesView(ctx: Context) : android.widget.TextView(ctx) {
    private var cells: IntArray? = null
    private var lastW = 0
    private val have = android.graphics.Color.parseColor("#42A5F5")
    private val down = android.graphics.Color.parseColor("#4CD964")
    private val miss = android.graphics.Color.parseColor("#6B7686")

    init {
        textSize = 17f
        setTextColor(android.graphics.Color.WHITE)
        includeFontPadding = false
    }

    fun set(c: IntArray?) {
        cells = c
        rebuild()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w != lastW) { lastW = w; rebuild() }
    }

    /** Like the torrent Pieces tab: one square character per block, as many as fit on a line. */
    private fun rebuild() {
        val c = cells
        if (c == null) { text = ""; return }
        val avail = (if (width > 0) width else resources.displayMetrics.widthPixels) - paddingLeft - paddingRight
        val cw = paint.measureText("\u25A0").coerceAtLeast(1f)
        val perLine = ((avail / cw).toInt() - 1).coerceAtLeast(8)
        val sb = android.text.SpannableStringBuilder()
        for (i in c.indices) {
            val col = when (c[i]) { 2 -> have; 1 -> down; else -> miss }
            val st = sb.length
            sb.append("\u25A0")
            sb.setSpan(android.text.style.ForegroundColorSpan(col), st, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if ((i + 1) % perLine == 0 && i + 1 < c.size) sb.append("\n")
        }
        text = sb
    }
}

object DirectDownloadUi {

    /** Colours of the app's current theme. MainActivity supplies them, so these screens follow the theme. */
    class DirectTheme(val page: Int, val card: Int, val outline: Int, val darkCard: Boolean)

    @Volatile
    var themeProvider: (() -> DirectTheme)? = null

    private val AMBER = Color.parseColor("#FFC107")
    private val WHITE = Color.WHITE

    private const val K_PRIMARY = 0
    private const val K_SECONDARY = 1
    private const val K_DANGER = 2
    private const val K_ONCARD = 3
    private const val K_PURPLE = 4
    private const val K_TEAL = 5
    private const val K_MEDIA = 6

    private fun theme(): DirectTheme {
        val t = try { themeProvider?.invoke() } catch (e: Exception) { null }
        return t ?: DirectTheme(Color.parseColor("#0A2658"), Color.parseColor("#1553A6"), Color.parseColor("#3F7FD8"), true)
    }

    private fun blend(a: Int, b: Int, f: Float): Int = androidx.core.graphics.ColorUtils.blendARGB(a, b, f)

    private fun muted(): Int = blend(Color.WHITE, theme().page, 0.30f)

    // Colours for the text inside the Details tabs (no orange).
    private val LABEL_COLORS = intArrayOf(
        0xFFFFCA28.toInt(), 0xFF64B5F6.toInt(), 0xFF81C784.toInt(), 0xFFCE93D8.toInt(),
        0xFF4DD0E1.toInt(), 0xFFF48FB1.toInt(), 0xFFD4E157.toInt(), 0xFF9FA8DA.toInt()
    )

    /** The picture that goes in front of a line of a details tab, by the line's name; null when there is none. */
    private fun iconFor(label: String): String? {
        val t = label.trim().trimEnd(':').lowercase()
        return when {
            t.startsWith("link") -> "directlink"
            t.startsWith("save to") || t.startsWith("folder") -> "folder"
            t.startsWith("file") -> "files"
            t.startsWith("server limit") -> "flag"
            t.startsWith("server") || t == "host" || t.startsWith("ip address") -> "network"
            t.startsWith("protocol") -> "encryption"
            t.startsWith("http answer") -> "check"
            t.startsWith("redirects") -> "move"
            t.startsWith("dropped") -> "warning"
            t.startsWith("accepts") || t.contains("connections") -> "connection"
            t.startsWith("size") || t.startsWith("total size") -> "storage"
            t.contains("speed") -> "speed"
            t.startsWith("added") || t.startsWith("finished") || t.startsWith("last modified") || t.startsWith("eta") ||
                t.startsWith("time active") || t.startsWith("elapsed") -> "clock"
            t.startsWith("priority") -> "priority"
            t.startsWith("status") -> "general"
            t.startsWith("downloaded") -> "directlink"
            t.startsWith("progress") || t.startsWith("health") || t.startsWith("score") -> "statistics"
            t.startsWith("retries") -> "refresh"
            t.startsWith("resumes") -> "play"
            t.startsWith("parts") -> "pieces"
            t.startsWith("etag") || t.startsWith("checksum") -> "hash"
            t.startsWith("availability") -> "swarm"
            else -> null
        }
    }

    /** A picture inside a text, centred on the line. */
    private class LineIconSpan(d: android.graphics.drawable.Drawable) : android.text.style.ImageSpan(d) {
        override fun draw(
            canvas: android.graphics.Canvas, text: CharSequence?, start: Int, end: Int,
            x: Float, top: Int, y: Int, bottom: Int, paint: android.graphics.Paint
        ) {
            val b = drawable
            canvas.save()
            canvas.translate(x, (top + (bottom - top - b.bounds.height()) / 2).toFloat())
            b.draw(canvas)
            canvas.restore()
        }
    }

    /** Any text view of the details screen: the icons inside texts need one to draw against. */
    private var iconOwner: android.widget.TextView? = null

    private fun valueColor(v: String): Int {
        val t = v.trim().lowercase()
        return when {
            t.startsWith("failed") || t.startsWith("cancelled") || t.startsWith("critical") || t.startsWith("no ") || t == "no" -> 0xFFFF8A80.toInt()
            t.startsWith("completed") || t.startsWith("healthy") || t.startsWith("yes") || t.startsWith("https") || t.startsWith("206") -> 0xFF81C784.toInt()
            t.startsWith("paused") || t.startsWith("queued") || t.startsWith("weak") || t.startsWith("http (") -> 0xFFFFCA28.toInt()
            t.startsWith("downloading") || t.startsWith("checking") -> 0xFF64B5F6.toInt()
            t.startsWith("http://") || t.startsWith("https://") -> 0xFF82B1FF.toInt()
            else -> Color.WHITE
        }
    }

    /** Turns the plain text of a tab into coloured text: coloured labels, white values, green/red/blue states. */
    private fun colorize(text: String): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        fun span(from: Int, color: Int, bold: Boolean) {
            val to = sb.length
            if (to <= from) return
            sb.setSpan(android.text.style.ForegroundColorSpan(color), from, to, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), from, to, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        fun addIcon(name: String?) {
            val o = iconOwner ?: return
            if (name == null) return
            val dr = TabIcons.spanDrawable(o, name, 16) ?: return
            val p = sb.length
            sb.append("\uFFFC ")
            sb.setSpan(LineIconSpan(dr), p, p + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        var idx = 0
        val lines = text.split("\n")
        for ((n, line) in lines.withIndex()) {
            val pal = LABEL_COLORS[idx % LABEL_COLORS.size]
            val colon = line.indexOf(": ")
            val from = sb.length
            when {
                line.isBlank() -> {}
                line.startsWith("Auto-refresh:") -> {
                    val o = iconOwner
                    val pic = if (o != null) androidx.core.content.ContextCompat.getDrawable(o.context, R.drawable.ic_autorefresh) else null
                    if (o != null && pic != null) {
                        val px = (28 * o.resources.displayMetrics.density).toInt()
                        pic.setBounds(0, 0, px, px)
                        val p = sb.length
                        sb.append("\uFFFC ")
                        sb.setSpan(LineIconSpan(pic), p, p + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    val tf = sb.length
                    sb.append(line)
                    span(tf, 0xFF4FD1C5.toInt(), false)
                }
                line.startsWith("#") && line.contains("   ") -> {
                    val parts = line.split("   ").filter { it.isNotBlank() }
                    val cols = intArrayOf(0xFFFFCA28.toInt(), 0xFF4DD0E1.toInt(), 0xFF81C784.toInt(), 0xFF64B5F6.toInt())
                    for ((k, part) in parts.withIndex()) {
                        if (k > 0) sb.append("   ")
                        val f = sb.length
                        sb.append(part.trim())
                        span(f, cols[k % cols.size], k == 0)
                    }
                    idx++
                }
                line.endsWith(":") -> {
                    sb.append(line)
                    span(from, pal, true)
                    idx++
                }
                colon in 1..40 -> {
                    val key = line.substring(0, colon + 1)
                    val value = line.substring(colon + 2)
                    addIcon(iconFor(key))
                    sb.append(key)
                    span(from, pal, true)
                    sb.append(' ')
                    val vf = sb.length
                    sb.append(value)
                    span(vf, valueColor(value), false)
                    idx++
                }
                line.length > 70 && !line.startsWith("http") -> {
                    sb.append(line)
                    span(from, 0xFFC5CAE9.toInt(), false)
                }
                line.startsWith("http") -> {
                    sb.append(line)
                    span(from, 0xFF82B1FF.toInt(), false)
                }
                n == 0 -> {
                    sb.append(line)
                    span(from, 0xFF4DD0E1.toInt(), true)
                }
                else -> {
                    sb.append(line)
                    span(from, Color.WHITE, true)
                }
            }
            if (n < lines.size - 1) sb.append('\n')
        }
        return sb
    }

    // Tab chip look (one swipeable row).
    private fun styleChip(tv: android.widget.TextView, selected: Boolean) {
        val ctx = tv.context
        val bg = android.graphics.drawable.GradientDrawable()
        bg.cornerRadius = dp(ctx, 22).toFloat()
        if (selected) {
            bg.setColor(Color.parseColor("#1554AA"))
            bg.setStroke(dp(ctx, 1), Color.parseColor("#3C8CF0"))
            tv.setTextColor(Color.WHITE)
            tv.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD))
        } else {
            bg.setColor(Color.parseColor("#14FFFFFF"))
            tv.setTextColor(Color.parseColor("#C9D6F2"))
            tv.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL))
        }
        tv.background = bg
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun panelBg(ctx: Context): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(theme().page)
            cornerRadius = dp(ctx, 14).toFloat()
            setStroke(dp(ctx, 2), Color.parseColor("#9E9E9E"))
        }

    private fun fieldBg(ctx: Context): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(blend(theme().page, Color.WHITE, 0.12f))
            cornerRadius = dp(ctx, 8).toFloat()
        }

    private fun label(ctx: Context, text: String): android.widget.TextView =
        android.widget.TextView(ctx).apply {
            this.text = text
            setTextColor(AMBER)
            textSize = 12f
            setPadding(0, dp(ctx, 12), 0, dp(ctx, 4))
        }

    private fun input(ctx: Context, value: String, hint: String): android.widget.EditText =
        android.widget.EditText(ctx).apply {
            setText(value)
            this.hint = hint
            setTextColor(WHITE)
            setHintTextColor(muted())
            textSize = 15f
            background = fieldBg(ctx)
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            setSingleLine(true)
        }

    /** Gives a button its normal look and the bright colour it shows while it is pressed. */
    private fun makePressable(v: android.widget.TextView, fill: Int, text: Int, radiusDp: Int, outline: Int?) {
        val ctx = v.context
        val r = dp(ctx, radiusDp).toFloat()
        val normal = android.graphics.drawable.GradientDrawable().apply {
            setColor(fill)
            cornerRadius = r
            if (outline != null) setStroke(dp(ctx, 1), outline)
        }
        val pressed = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.parseColor("#4FC3F7"))
            cornerRadius = r
            setStroke(dp(ctx, 2), Color.WHITE)
        }
        v.background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
        v.setTextColor(
            android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                intArrayOf(Color.parseColor("#00152E"), text)
            )
        )
    }

    private fun styleButton(b: android.widget.TextView, kind: Int) {
        val t = theme()
        val ctx = b.context
        when (kind) {
            K_PRIMARY -> makePressable(b, t.card, if (t.darkCard) WHITE else Color.BLACK, 12, t.outline)
            K_DANGER -> makePressable(b, Color.parseColor("#7B1E1E"), WHITE, 12, Color.parseColor("#C25B5B"))
            K_ONCARD -> makePressable(b, blend(t.card, Color.BLACK, 0.35f), WHITE, 10, blend(t.card, Color.WHITE, 0.35f))
            K_PURPLE -> makePressable(b, Color.parseColor("#7B1FA2"), WHITE, 12, Color.parseColor("#CE93D8"))
            K_TEAL -> makePressable(b, Color.parseColor("#2E7D32"), WHITE, 12, Color.parseColor("#66BB6A"))
            K_MEDIA -> makePressable(b, Color.parseColor("#0B6E4F"), WHITE, 12, Color.parseColor("#8BC34A"))
            else -> makePressable(b, blend(t.page, Color.WHITE, 0.18f), WHITE, 12, blend(t.page, Color.WHITE, 0.35f))
        }
        b.minHeight = dp(ctx, if (kind == K_ONCARD) 36 else if (kind == K_MEDIA) 52 else 44)
    }

    private fun button(ctx: Context, text: String, kind: Int, icon: String? = null, iconDp: Int = 18): android.widget.TextView =
        android.widget.TextView(ctx).apply {
            this.text = text
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0)
            isClickable = true
            styleButton(this, kind)
            if (icon != null) {
                try { TabIcons.apply(this, icon, iconDp, 6) } catch (e: Exception) {}
            }
        }

    private fun tint(rb: android.widget.CompoundButton) {
        rb.setTextColor(WHITE)
        rb.buttonTintList = android.content.res.ColorStateList.valueOf(AMBER)
    }

    private fun toast(ctx: Context, msg: String) {
        android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** The card to scroll to once it shows (set after "Download" in the picker): an item id or "g:" + ZIP group. */
    @Volatile var pendingScrollKey: String? = null
    @Volatile var pendingScrollAt: Long = 0L

    /** MainActivity supplies the app's folder browser here, so folders are picked and never typed. */
    @Volatile
    var folderPicker: ((String, (String) -> Unit) -> Unit)? = null

    /** MainActivity lists a folder ahead of time here so the folder browser opens quickly. */
    @Volatile
    var folderWarm: ((String) -> Unit)? = null

    /** A folder field you tap to open the folder browser, plus a Choose button (and optionally a Default button). */
    private fun folderRow(
        ctx: Context,
        initial: String,
        hint: String,
        startPath: String,
        allowClear: Boolean
    ): Pair<android.widget.LinearLayout, android.widget.EditText> {
        val row = android.widget.LinearLayout(ctx)
        row.orientation = android.widget.LinearLayout.VERTICAL
        val line = android.widget.LinearLayout(ctx)
        line.orientation = android.widget.LinearLayout.HORIZONTAL
        line.gravity = android.view.Gravity.CENTER_VERTICAL
        val field = input(ctx, initial, hint)
        field.setSingleLine(false)
        field.maxLines = 3
        fun open() {
            val p = folderPicker ?: return
            val cur = field.text.toString().trim().ifBlank { startPath }
            p(cur) { path -> field.setText(path) }
        }
        val hasPicker = folderPicker != null
        if (hasPicker) {
            try { folderWarm?.invoke(initial.trim().ifBlank { startPath }) } catch (e: Exception) {}
            field.isFocusable = false
            field.isFocusableInTouchMode = false
            field.isCursorVisible = false
            field.setOnClickListener { open() }
        }
        line.addView(field, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (hasPicker) {
            val choose = button(ctx, "Choose", K_SECONDARY, "folder")
            choose.setOnClickListener { open() }
            val clp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            clp.leftMargin = dp(ctx, 8)
            line.addView(choose, clp)
        }
        row.addView(line)
        if (allowClear) {
            val clear = button(ctx, "Use the app's normal folder", K_SECONDARY, "resetgreen")
            clear.setOnClickListener { field.setText("") }
            val llp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            llp.topMargin = dp(ctx, 8)
            row.addView(clear, llp)
        }
        return Pair(row, field)
    }

    /** Connection chooser used by the Add and Settings screens. */
    /** A section of the General tab that opens and closes when its header is tapped; the header shows what is set now. */
    /** Text you can long-press to select and copy. While something is selected the screen's refresh does not replace it. */
    private class LiveText(ctx: Context) : android.widget.TextView(ctx) {
        override fun setText(text: CharSequence?, type: android.widget.TextView.BufferType?) {
            try { if (hasSelection()) return } catch (e: Exception) {}
            super.setText(text, type)
        }
    }

    private class Sec(ctx: Context, title: String, startOpen: Boolean) {
        val root = android.widget.LinearLayout(ctx)
        val body = android.widget.LinearLayout(ctx)
        val summary = android.widget.TextView(ctx)
        private val arrow = android.widget.TextView(ctx)
        private var open = startOpen

        private fun apply() {
            body.visibility = if (open) android.view.View.VISIBLE else android.view.View.GONE
            arrow.text = if (open) "\u25BC" else "\u25B6"
        }

        init {
            root.orientation = android.widget.LinearLayout.VERTICAL
            root.setPadding(0, dp(ctx, 12), 0, 0)
            val head = android.widget.LinearLayout(ctx)
            head.orientation = android.widget.LinearLayout.HORIZONTAL
            head.gravity = android.view.Gravity.CENTER_VERTICAL
            head.setPadding(dp(ctx, 14), dp(ctx, 14), dp(ctx, 14), dp(ctx, 14))
            val bg = android.graphics.drawable.GradientDrawable()
            bg.setColor(Color.argb(46, 255, 255, 255))
            bg.cornerRadius = dp(ctx, 10).toFloat()
            val bgPressed = android.graphics.drawable.GradientDrawable()
            bgPressed.setColor(Color.parseColor("#4FC3F7"))
            bgPressed.cornerRadius = dp(ctx, 10).toFloat()
            val bgStates = android.graphics.drawable.StateListDrawable()
            bgStates.addState(intArrayOf(android.R.attr.state_pressed), bgPressed)
            bgStates.addState(intArrayOf(), bg)
            head.background = bgStates
            head.isClickable = true
            arrow.setTextColor(WHITE)
            arrow.textSize = 13f
            arrow.setPadding(0, 0, dp(ctx, 10), 0)
            head.addView(arrow)
            val tv = android.widget.TextView(ctx)
            tv.text = title
            tv.setTextColor(WHITE)
            tv.textSize = 15f
            tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
            head.addView(tv, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            summary.setTextColor(AMBER)
            summary.textSize = 12f
            summary.gravity = android.view.Gravity.END
            summary.maxLines = 2
            head.addView(summary, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
            root.addView(head)
            body.orientation = android.widget.LinearLayout.VERTICAL
            body.setPadding(dp(ctx, 4), 0, dp(ctx, 4), 0)
            root.addView(body)
            head.setOnClickListener {
                open = !open
                apply()
            }
            apply()
        }
    }

    /** "No limit" or "Limit to N KB/s or MB/s", with a confirm button, for one download. */
    private class SpeedChooser(
        ctx: Context,
        kb: Int,
        savedPrefix: String,
        onConfirm: (Int) -> Unit
    ) {
        val root = android.widget.LinearLayout(ctx)
        private val noneBtn = android.widget.RadioButton(ctx)
        private val limitBtn = android.widget.RadioButton(ctx)
        private val number: android.widget.EditText
        private val unitBtn: android.widget.TextView
        private val savedText = android.widget.TextView(ctx)
        private var mb = false

        private fun kbValue(): Int? {
            val v = number.text.toString().trim().toDoubleOrNull() ?: return null
            if (v <= 0.0) return null
            val k = Math.round(if (mb) v * 1024.0 else v)
            return if (k < 1L || k > 100000000L) null else k.toInt()
        }

        init {
            root.orientation = android.widget.LinearLayout.VERTICAL
            val group = android.widget.RadioGroup(ctx)
            group.orientation = android.widget.RadioGroup.VERTICAL
            noneBtn.id = android.view.View.generateViewId()
            limitBtn.id = android.view.View.generateViewId()
            noneBtn.text = "No limit (follow the global limit)"
            limitBtn.text = "Limit to"
            tint(noneBtn)
            tint(limitBtn)
            group.addView(noneBtn)
            group.addView(limitBtn)
            root.addView(group)
            val row = android.widget.LinearLayout(ctx)
            row.orientation = android.widget.LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            mb = kb >= 1024 && kb % 1024 == 0
            val shown = if (kb <= 0) "500" else if (mb) (kb / 1024).toString() else kb.toString()
            number = input(ctx, shown, "Speed")
            number.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            row.addView(number, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            unitBtn = button(ctx, if (mb) "MB/s" else "KB/s", K_SECONDARY, null)
            val ulp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            ulp.leftMargin = dp(ctx, 8)
            row.addView(unitBtn, ulp)
            root.addView(row)
            val help = android.widget.TextView(ctx)
            help.setTextColor(muted())
            help.textSize = 11f
            help.setPadding(0, dp(ctx, 6), 0, 0)
            help.text = "Works at once, also while it downloads. The global limit in Direct Download Settings still applies on top; the slower one wins."
            root.addView(help)
            savedText.setTextColor(AMBER)
            savedText.textSize = 13f
            savedText.setTypeface(savedText.typeface, android.graphics.Typeface.BOLD)
            savedText.setPadding(0, dp(ctx, 8), 0, 0)
            root.addView(savedText)
            savedText.text = savedPrefix + DirectFormat.limit(kb)
            val confirm = button(ctx, "Confirm selection", K_SECONDARY, "check")
            val flp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            flp.topMargin = dp(ctx, 8)
            root.addView(confirm, flp)
            val refresh = {
                val on = limitBtn.isChecked
                number.isEnabled = on
                number.alpha = if (on) 1f else 0.4f
                unitBtn.isEnabled = on
                unitBtn.alpha = if (on) 1f else 0.4f
            }
            group.setOnCheckedChangeListener { _, _ -> refresh() }
            unitBtn.setOnClickListener {
                mb = !mb
                unitBtn.text = if (mb) "MB/s" else "KB/s"
            }
            if (kb > 0) limitBtn.isChecked = true else noneBtn.isChecked = true
            refresh()
            confirm.setOnClickListener {
                val k: Int
                if (noneBtn.isChecked) {
                    k = 0
                } else {
                    k = kbValue() ?: run {
                        toast(ctx, "Enter a speed above 0")
                        return@setOnClickListener
                    }
                }
                IconDialogBuilder(ctx)
                    .setTitle("Save this choice?")
                    .setMessage(savedPrefix + DirectFormat.limit(k))
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Apply") { _, _ ->
                        onConfirm(k)
                        savedText.text = savedPrefix + DirectFormat.limit(k)
                    }
                    .show()
            }
        }
    }

    private class ConnChooser(
        ctx: Context,
        unlimited: Boolean,
        custom: Int,
        savedPrefix: String? = null,
        onConfirm: ((Boolean, Int) -> Unit)? = null
    ) {
        val root = android.widget.LinearLayout(ctx)
        val unlimitedBtn = android.widget.RadioButton(ctx)
        val customBtn = android.widget.RadioButton(ctx)
        val number: android.widget.EditText
        private val hintText = android.widget.TextView(ctx)
        private val savedText = android.widget.TextView(ctx)
        private var lastCustom = custom
        private val prefix = savedPrefix ?: "Saved: "

        private fun markSaved(u: Boolean, n: Int) {
            savedText.text = prefix + (if (u) "Unlimited" else "Custom ($n)")
        }

        init {
            root.orientation = android.widget.LinearLayout.VERTICAL
            val group = android.widget.RadioGroup(ctx)
            group.orientation = android.widget.RadioGroup.VERTICAL
            unlimitedBtn.id = android.view.View.generateViewId()
            customBtn.id = android.view.View.generateViewId()
            unlimitedBtn.text = "Unlimited"
            customBtn.text = "Custom"
            tint(unlimitedBtn)
            tint(customBtn)
            group.addView(unlimitedBtn)
            group.addView(customBtn)
            root.addView(group)
            number = input(ctx, custom.toString(), "Number of connections")
            number.inputType = android.text.InputType.TYPE_CLASS_NUMBER
            root.addView(number)
            hintText.setTextColor(muted())
            hintText.textSize = 11f
            hintText.setPadding(0, dp(ctx, 6), 0, 0)
            root.addView(hintText)
            if (onConfirm != null) {
                savedText.setTextColor(AMBER)
                savedText.textSize = 13f
                savedText.setTypeface(savedText.typeface, android.graphics.Typeface.BOLD)
                savedText.setPadding(0, dp(ctx, 8), 0, 0)
                root.addView(savedText)
                markSaved(unlimited, custom)
                val confirm = button(ctx, "Confirm selection", K_SECONDARY, "check")
                val flp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                flp.topMargin = dp(ctx, 8)
                root.addView(confirm, flp)
                confirm.setOnClickListener {
                    val u = unlimitedBtn.isChecked
                    val n: Int
                    if (u) {
                        n = number.text.toString().trim().toIntOrNull()?.takeIf { it >= 1 } ?: lastCustom
                    } else {
                        n = customValue(ctx) ?: return@setOnClickListener
                    }
                    // Ask first, so a stray tap cannot change the connection choice.
                    IconDialogBuilder(ctx)
                        .setTitle("Save this choice?")
                        .setMessage(prefix + (if (u) "Unlimited" else "Custom ($n)"))
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Apply") { _, _ ->
                            lastCustom = n
                            onConfirm(u, n)
                            markSaved(u, n)
                        }
                        .show()
                }
            }
            group.setOnCheckedChangeListener { _, _ -> refresh() }
            number.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { refresh() }
            })
            if (unlimited) unlimitedBtn.isChecked = true else customBtn.isChecked = true
            refresh()
        }

        private fun refresh() {
            val isCustom = customBtn.isChecked
            number.isEnabled = isCustom
            number.alpha = if (isCustom) 1f else 0.4f
            val n = number.text.toString().trim().toIntOrNull() ?: 0
            hintText.text = if (!isCustom) {
                "No fixed limit. It starts with a few connections and adds more while the speed keeps improving. " +
                    "It stops when the server limit, this device's resources or no further gain is reached, and tells you why."
            } else if (n > 256) {
                "Very high numbers can be slow or blocked by the server. Your number is never changed silently: " +
                    "if fewer connections can be opened you will see why."
            } else {
                "Any whole number from 1 up. Your number is never changed silently: if the server or the device " +
                    "can't open that many you will see why."
            }
        }

        fun isUnlimited(): Boolean = unlimitedBtn.isChecked

        /** Returns the number or null (with a toast) if it is not a whole number of 1 or more. */
        fun customValue(ctx: Context): Int? {
            val n = number.text.toString().trim().toIntOrNull()
            if (n == null || n < 1) {
                android.widget.Toast.makeText(ctx, "Enter a connection count of 1 or more", android.widget.Toast.LENGTH_SHORT).show()
                return null
            }
            return n
        }
    }

    // -------------------------- Add Direct Link ----------------------------

    fun showAddDialog(activity: android.app.Activity, defaultFolder: String) {
        DirectDownloadManager.init(activity)
        val st = DirectDownloadManager.settings
        val ui = Handler(Looper.getMainLooper())

        val box = android.widget.LinearLayout(activity)
        box.orientation = android.widget.LinearLayout.VERTICAL
        box.setPadding(dp(activity, 20), dp(activity, 18), dp(activity, 20), dp(activity, 18))
        box.background = panelBg(activity)
        val scroll = android.widget.ScrollView(activity)
        scroll.addView(box)

        val title = android.widget.TextView(activity)
        title.text = "Add Direct Link"
        title.setTextColor(WHITE)
        title.textSize = 20f
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        box.addView(title)

        box.addView(label(activity, "URL"))
        val urlRow = android.widget.LinearLayout(activity)
        urlRow.orientation = android.widget.LinearLayout.HORIZONTAL
        urlRow.gravity = android.view.Gravity.CENTER_VERTICAL
        val urlInput = input(activity, "", "https://example.com/file.zip")
        urlInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        urlRow.addView(urlInput, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // Red x that empties the link box; only shown while the box has text.
        val clearUrlBtn = android.widget.TextView(activity)
        clearUrlBtn.text = "\u2715"
        clearUrlBtn.textSize = 20f
        clearUrlBtn.setTypeface(clearUrlBtn.typeface, android.graphics.Typeface.BOLD)
        clearUrlBtn.setTextColor(android.graphics.Color.parseColor("#FF1744"))
        clearUrlBtn.gravity = android.view.Gravity.CENTER
        clearUrlBtn.setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 4), dp(activity, 6))
        clearUrlBtn.visibility = android.view.View.GONE
        clearUrlBtn.setOnClickListener { urlInput.setText("") }
        urlRow.addView(clearUrlBtn, android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        urlInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                clearUrlBtn.visibility = if ((s?.length ?: 0) == 0) android.view.View.GONE else android.view.View.VISIBLE
            }
        })
        val pasteBtn = button(activity, "Paste", K_SECONDARY, "addfile")
        val pasteLp = android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        pasteLp.leftMargin = dp(activity, 8)
        urlRow.addView(pasteBtn, pasteLp)
        box.addView(urlRow)
        val batchBtn = button(activity, "Add many links", K_SECONDARY, "files")
        val batchLp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        batchLp.topMargin = dp(activity, 10)
        box.addView(batchBtn, batchLp)

        val statusText = android.widget.TextView(activity)
        statusText.setTextColor(muted())
        statusText.textSize = 12f
        statusText.setPadding(0, dp(activity, 6), 0, 0)
        box.addView(statusText)

        box.addView(label(activity, "Filename"))
        val nameInput = input(activity, "", "File name")
        box.addView(nameInput)

        box.addView(label(activity, "File size"))
        val sizeText = android.widget.TextView(activity)
        sizeText.setTextColor(WHITE)
        sizeText.textSize = 15f
        sizeText.text = "-"
        box.addView(sizeText)

        box.addView(label(activity, "Save location"))
        val folderPair = folderRow(activity, st.defaultFolder.ifBlank { defaultFolder }, "Folder", defaultFolder, false)
        val folderInput = folderPair.second
        box.addView(folderPair.first)

        box.addView(label(activity, "Connections per file"))
        // No "Confirm selection" button here (it sat right above Download and was pressed by mistake).
        // The choice applies to this download; the default for new downloads is set in Direct Download Settings.
        val chooser = ConnChooser(activity, st.unlimited, st.customConnections)
        box.addView(chooser.root)

        val streamParts = streamSwitchBox(activity, st.lastStream)
        val streamCb = streamParts.second
        val streamHelp = streamParts.third
        // What the user wants, kept apart from the box itself: a link that cannot stream
        // un-ticks the box, and the wish comes back when the next link can.
        var streamWanted = st.lastStream
        var streamAuto = false
        streamCb.setOnCheckedChangeListener { _, c ->
            if (!streamAuto) {
                streamWanted = c
                st.lastStream = c   // saved at once, so it stays even if the dialog is cancelled
            }
        }
        val slp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        slp.topMargin = dp(activity, 14)
        box.addView(streamParts.first, slp)
        fun streamAvailable(possible: Boolean) {
            streamAuto = true
            streamCb.isEnabled = possible
            streamCb.isChecked = possible && streamWanted
            streamAuto = false
            streamHelp.text = if (possible) STREAM_HELP else STREAM_NO_RANGES
        }

        val btnRow = android.widget.LinearLayout(activity)
        btnRow.orientation = android.widget.LinearLayout.HORIZONTAL
        btnRow.setPadding(0, dp(activity, 18), 0, 0)
        val downloadBtn = button(activity, "Download", K_PRIMARY, "directlink")
        val cancelBtn = button(activity, "Cancel", K_SECONDARY, "selectnone")
        val lp1 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp1.rightMargin = dp(activity, 6)
        val lp2 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp2.leftMargin = dp(activity, 6)
        btnRow.addView(downloadBtn, lp1)
        btnRow.addView(cancelBtn, lp2)
        box.addView(btnRow)

        val dialog = android.app.AlertDialog.Builder(activity).setView(scroll).create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        // Opens at once, without the slow fade-in (the button that opened it would stay lit meanwhile).
        dialog.window?.setWindowAnimations(0)
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        var probeResult: DirectProbe? = null
        var nameEdited = false
        var settingName = false
        var probeSeq = 0

        fun validUrl(u: String): Boolean {
            val l = u.lowercase()
            return l.startsWith("http://") || l.startsWith("https://")
        }

        val runProbe = Runnable {
            val u = urlInput.text.toString().trim()
            if (validUrl(u)) {
                probeSeq++
                val seq = probeSeq
                Thread {
                    val r = DirectDownloadManager.probe(u)
                    activity.runOnUiThread {
                        if (seq != probeSeq || !dialog.isShowing) return@runOnUiThread
                        probeResult = r
                        if (r.error != null) {
                            statusText.setTextColor(android.graphics.Color.parseColor("#FF8A80"))
                            statusText.text = r.error
                            sizeText.text = "-"
                        } else {
                            statusText.setTextColor(muted())
                            statusText.text = if (r.acceptRanges) {
                                "Link OK. The server supports multiple connections."
                            } else {
                                "Link OK. This server doesn't support range requests, so 1 connection will be used."
                            }
                            sizeText.text = if (r.size > 0) DirectFormat.size(r.size) else "Unknown"
                            streamAvailable(r.isPage || (r.acceptRanges && r.size > 0L))
                            if (!nameEdited) {
                                settingName = true
                                nameInput.setText(r.fileName)
                                settingName = false
                            }
                        }
                    }
                }.start()
            }
        }

        urlInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                probeSeq++
                probeResult = null
                streamAvailable(true)
                ui.removeCallbacks(runProbe)
                val u = s?.toString()?.trim() ?: ""
                sizeText.text = "-"
                if (u.isEmpty()) {
                    statusText.text = ""
                } else if (!validUrl(u)) {
                    statusText.setTextColor(android.graphics.Color.parseColor("#FF8A80"))
                    statusText.text = "Only http:// and https:// links are supported"
                } else {
                    val dupT = DirectDownloadManager.findDuplicate(u)
                    if (dupT != null) {
                        statusText.setTextColor(AMBER)
                        statusText.text = DirectDownloadManager.duplicateMessage(dupT)
                    } else {
                        statusText.setTextColor(muted())
                        statusText.text = "Checking link..."
                        ui.postDelayed(runProbe, 700)
                    }
                }
            }
        })
        nameInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (!settingName) nameEdited = true
            }
        })

        // A link on the clipboard is found even inside other text ("Download: https://...").
        fun clipUrl(): String? {
            return try {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = cm.primaryClip
                val txt = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(activity).toString() else ""
                val m = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE).find(txt)
                if (m != null) m.value else null
            } catch (e: Exception) {
                null
            }
        }
        var autoPasted = false
        // The same copied link is only pasted automatically once; after that (even if the box was cleared)
        // it stays on the clipboard but is not put in the box again. The Paste button still works any time.
        val autoPrefs = activity.getSharedPreferences("direct_ui", Context.MODE_PRIVATE)
        fun tryAutoPaste() {
            if (autoPasted || urlInput.text.isNotEmpty()) return
            val u = clipUrl() ?: return
            if (u == autoPrefs.getString("last_auto_paste", null)) return
            autoPasted = true
            autoPrefs.edit().putString("last_auto_paste", u).apply()
            urlInput.setText(u)
            urlInput.setSelection(urlInput.text.length)
        }

        pasteBtn.setOnClickListener {
            val u = clipUrl()
            if (u == null) {
                android.widget.Toast.makeText(activity, "There is no link on the clipboard", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                urlInput.setText(u)
                urlInput.setSelection(urlInput.text.length)
            }
        }
        cancelBtn.setOnClickListener { dialog.dismiss() }
        batchBtn.setOnClickListener {
            dialog.dismiss()
            showBatchDialog(activity, defaultFolder)
        }
        downloadBtn.setOnClickListener {
            val url = urlInput.text.toString().trim()
            if (!validUrl(url)) {
                android.widget.Toast.makeText(activity, "Enter a valid http:// or https:// link", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val dupC = DirectDownloadManager.findDuplicate(url)
            if (dupC != null) {
                val msg = DirectDownloadManager.duplicateMessage(dupC)
                statusText.setTextColor(AMBER)
                statusText.text = msg
                android.widget.Toast.makeText(activity, msg, android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val pr = probeResult
            if (pr == null && statusText.text.toString().startsWith("Checking")) {
                android.widget.Toast.makeText(activity, "Still checking the link. Wait a moment.", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val folder = folderInput.text.toString().trim().ifBlank { defaultFolder }
            var custom = st.customConnections
            if (!chooser.isUnlimited()) {
                custom = chooser.customValue(activity) ?: return@setOnClickListener
            }
            // The choice made here is remembered for the next download too.
            st.unlimited = chooser.isUnlimited()
            st.customConnections = custom
            st.lastStream = streamWanted
            showPicker(
                activity, url, pr, nameInput.text.toString().trim(), folder,
                chooser.isUnlimited(), custom, streamCb.isChecked
            ) { dialog.dismiss() }
        }
        dialog.setOnDismissListener {
            probeSeq++
            ui.removeCallbacks(runProbe)
        }

        // The copied link is pasted by itself as soon as the screen opens.
        dialog.setOnShowListener { urlInput.post { tryAutoPaste() } }
        dialog.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) tryAutoPaste()
        }
        dialog.show()
    }

    // ----------------------------- Batch add ------------------------------

    /** Many links at once: paste links (one per line) or a pattern like photo[01-30].jpg. */
    fun showBatchDialog(activity: android.app.Activity, defaultFolder: String) {
        DirectDownloadManager.init(activity)
        val st = DirectDownloadManager.settings

        val box = android.widget.LinearLayout(activity)
        box.orientation = android.widget.LinearLayout.VERTICAL
        box.setPadding(dp(activity, 20), dp(activity, 18), dp(activity, 20), dp(activity, 18))
        box.background = panelBg(activity)
        val scroll = android.widget.ScrollView(activity)
        scroll.addView(box)

        val title = android.widget.TextView(activity)
        title.text = "Add many links"
        title.setTextColor(WHITE)
        title.textSize = 20f
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        box.addView(title)

        box.addView(label(activity, "Paste links (one per line) or a pattern"))
        val text = input(activity, "", "https://site.com/photo[01-30].jpg")
        text.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_VARIATION_URI
        text.minLines = 5
        text.gravity = android.view.Gravity.TOP
        box.addView(text)
        val help = android.widget.TextView(activity)
        help.setTextColor(muted())
        help.textSize = 11f
        help.setPadding(0, dp(activity, 4), 0, 0)
        help.text = "[01-30] counts from 01 to 30 (the zeros are kept). [a-e] counts through letters. Up to " + DirectDownloadManager.BATCH_MAX + " links."
        box.addView(help)
        val pasteB = button(activity, "Paste", K_SECONDARY, "addfile")
        val plp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        plp.topMargin = dp(activity, 8)
        box.addView(pasteB, plp)

        val found = android.widget.TextView(activity)
        found.textSize = 14f
        found.setTypeface(found.typeface, android.graphics.Typeface.BOLD)
        found.setPadding(0, dp(activity, 10), 0, 0)
        box.addView(found)
        val names = android.widget.TextView(activity)
        names.setTextColor(WHITE)
        names.textSize = 13f
        box.addView(names)
        val notes = android.widget.TextView(activity)
        notes.setTextColor(AMBER)
        notes.textSize = 12f
        box.addView(notes)

        box.addView(label(activity, "Save location"))
        val folderPair = folderRow(activity, st.defaultFolder.ifBlank { defaultFolder }, "Folder", defaultFolder, false)
        val folderInput = folderPair.second
        box.addView(folderPair.first)

        box.addView(label(activity, "Connections per file"))
        // No "Confirm selection" button here (it sat right above Download and was pressed by mistake).
        // The choice applies to this download; the default for new downloads is set in Direct Download Settings.
        val chooser = ConnChooser(activity, st.unlimited, st.customConnections)
        box.addView(chooser.root)

        val startCb = android.widget.CheckBox(activity)
        startCb.text = "Start them all now"
        startCb.isChecked = true
        tint(startCb)
        startCb.setPadding(0, dp(activity, 10), 0, 0)
        box.addView(startCb)

        val addB = button(activity, "Add 0 downloads", K_PRIMARY, "directlink")
        val cancelB = button(activity, "Cancel", K_SECONDARY, "selectnone")
        val row = twoButtons(activity, addB, cancelB)
        row.setPadding(0, dp(activity, 18), 0, 0)
        box.addView(row)

        val dialog = android.app.AlertDialog.Builder(activity).setView(scroll).create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dialog.window?.setWindowAnimations(0)
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        var current: DirectDownloadManager.BatchResult? = null
        fun refresh() {
            val r = DirectDownloadManager.parseBatch(text.text.toString())
            current = r
            if (r.links.isEmpty() && text.text.isNullOrBlank()) {
                found.text = ""
                names.text = ""
                notes.text = ""
            } else {
                found.setTextColor(if (r.links.isEmpty()) Color.parseColor("#FF5252") else Color.parseColor("#66BB6A"))
                found.text = if (r.links.isEmpty()) "No new links found" else "Found " + r.links.size + (if (r.links.size == 1) " link" else " links")
                val sb = StringBuilder()
                for (u in r.links.take(6)) sb.append("\u2022  ").append(DirectDownloadManager.batchName(u)).append('\n')
                if (r.links.size > 6) sb.append("\u2026 ").append(r.links.size - 6).append(" more")
                names.text = sb.toString().trimEnd()
                val ns = ArrayList<String>()
                if (r.invalid > 0) ns.add(r.invalid.toString() + " not a link (http:// or https://), skipped")
                if (r.duplicates > 0) ns.add(r.duplicates.toString() + " already in the list or repeated, skipped")
                if (r.tooMany) ns.add("Only the first " + DirectDownloadManager.BATCH_MAX + " links are used")
                notes.text = ns.joinToString("\n")
            }
            addB.text = "Add " + r.links.size + (if (r.links.size == 1) " download" else " downloads")
            setEnabledLook(addB, r.links.isNotEmpty())
        }
        text.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refresh() }
        })
        pasteB.setOnClickListener {
            try {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = cm.primaryClip
                val t = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(activity).toString() else ""
                if (t.isBlank()) toast(activity, "The clipboard is empty") else text.setText(t)
            } catch (e: Exception) {
                toast(activity, "Could not read the clipboard")
            }
        }
        cancelB.setOnClickListener { dialog.dismiss() }
        addB.setOnClickListener {
            val r = current ?: return@setOnClickListener
            if (r.links.isEmpty()) return@setOnClickListener
            val folder = folderInput.text.toString().trim().ifBlank { defaultFolder }
            var custom = st.customConnections
            if (!chooser.isUnlimited()) {
                custom = chooser.customValue(activity) ?: return@setOnClickListener
            }
            st.unlimited = chooser.isUnlimited()
            st.customConnections = custom
            val n = DirectDownloadManager.addBatch(r.links, folder, chooser.isUnlimited(), custom, 1, startCb.isChecked)
            toast(activity, if (n == 1) "1 download added" else "$n downloads added")
            dialog.dismiss()
        }
        refresh()
        dialog.show()
    }

    // ----------------------------- Settings -------------------------------

    fun showSettingsDialog(activity: android.app.Activity, defaultFolder: String) {
        DirectDownloadManager.init(activity)
        val st = DirectDownloadManager.settings

        val box = android.widget.LinearLayout(activity)
        box.orientation = android.widget.LinearLayout.VERTICAL
        box.setPadding(dp(activity, 20), dp(activity, 18), dp(activity, 20), dp(activity, 18))
        box.background = panelBg(activity)
        val scroll = android.widget.ScrollView(activity)
        scroll.addView(box)

        val title = android.widget.TextView(activity)
        title.text = "Direct Download Settings"
        title.setTextColor(WHITE)
        title.textSize = 20f
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        box.addView(title)

        box.addView(label(activity, "Connection count (for downloads you start from now on)"))
        val chooser = ConnChooser(activity, st.unlimited, st.customConnections, "Saved: ") { u, n ->
            st.unlimited = u
            st.customConnections = n
            toast(activity, "Saved: " + (if (u) "Unlimited" else "Custom ($n)"))
        }
        box.addView(chooser.root)

        box.addView(label(activity, "Maximum simultaneous direct downloads"))
        val maxSim = input(activity, st.maxSimultaneous.toString(), "3")
        maxSim.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        box.addView(maxSim)

        box.addView(label(activity, "Global download speed limit (KB/s, 0 = no limit)"))
        val speed = input(activity, st.speedLimitKBps.toString(), "0")
        speed.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        box.addView(speed)

        box.addView(label(activity, "Download over"))
        val netGroup = android.widget.RadioGroup(activity)
        netGroup.orientation = android.widget.RadioGroup.VERTICAL
        val netKeys = arrayOf("follow", "both", "wifi_only", "mobile_only")
        val netTexts = arrayOf("Same as the Connection screen", "Wi-Fi and mobile data", "Wi-Fi only", "Mobile data only")
        val netBtns = ArrayList<android.widget.RadioButton>()
        for (i in netKeys.indices) {
            val rb = android.widget.RadioButton(activity)
            rb.id = android.view.View.generateViewId()
            rb.text = netTexts[i]
            tint(rb)
            netGroup.addView(rb)
            netBtns.add(rb)
            if (st.networkMode == netKeys[i]) rb.isChecked = true
        }
        if (netBtns.none { it.isChecked }) netBtns[0].isChecked = true
        box.addView(netGroup)
        val netHelp = android.widget.TextView(activity)
        netHelp.setTextColor(muted())
        netHelp.textSize = 11f
        netHelp.text = "When the phone is on a network that is not allowed, running downloads wait (\"Paused - waiting for Wi-Fi\") and carry on by themselves when it is back."
        box.addView(netHelp)

        box.addView(label(activity, "When a new download finishes"))
        val sNotify = android.widget.CheckBox(activity)
        sNotify.text = "Show a notification"
        sNotify.isChecked = st.finNotify
        tint(sNotify)
        box.addView(sNotify)
        val sOpen = android.widget.CheckBox(activity)
        sOpen.text = "Open the file"
        sOpen.isChecked = st.finOpen
        tint(sOpen)
        box.addView(sOpen)
        val sUnzip = android.widget.CheckBox(activity)
        sUnzip.text = "Unzip it here (ZIP files)"
        sUnzip.isChecked = st.finUnzip
        tint(sUnzip)
        box.addView(sUnzip)
        val sDel = android.widget.CheckBox(activity)
        sDel.text = "Delete the .zip after unzipping"
        sDel.isChecked = st.finDelZip
        tint(sDel)
        box.addView(sDel)
        sDel.isEnabled = sUnzip.isChecked
        sUnzip.setOnCheckedChangeListener { _, on ->
            sDel.isEnabled = on
            if (!on) sDel.isChecked = false
        }

        box.addView(label(activity, "Checksum for new downloads"))
        val csNames0 = arrayOf("", "MD5", "SHA-1", "SHA-256")
        val csTexts0 = arrayOf("Off", "MD5", "SHA-1", "SHA-256")
        val csGroup0 = android.widget.RadioGroup(activity)
        csGroup0.orientation = android.widget.RadioGroup.HORIZONTAL
        val csBtns0 = ArrayList<android.widget.RadioButton>()
        for (i in csNames0.indices) {
            val rb = android.widget.RadioButton(activity)
            rb.id = android.view.View.generateViewId()
            rb.text = csTexts0[i]
            tint(rb)
            csGroup0.addView(rb)
            csBtns0.add(rb)
            if (st.csDefault == csNames0[i]) rb.isChecked = true
        }
        if (csBtns0.none { it.isChecked }) csBtns0[0].isChecked = true
        box.addView(csGroup0)
        val csHelp0 = android.widget.TextView(activity)
        csHelp0.setTextColor(muted())
        csHelp0.textSize = 11f
        csHelp0.text = "The checksum is calculated when a download finishes. To compare it with the website's value, paste that value in the download's Checksum section."
        box.addView(csHelp0)

        box.addView(label(activity, "Notifications"))
        fun nBox(text: String, on: Boolean): android.widget.CheckBox {
            val c = android.widget.CheckBox(activity)
            c.text = text
            c.isChecked = on
            tint(c)
            box.addView(c)
            return c
        }
        val nStarted = nBox("Download started", st.notifyStarted)
        val nDone = nBox("Download completed", st.notifyDone)
        val nFailed = nBox("Download failed", st.notifyFailed)
        val nSound = nBox("Play sound for alerts", st.notifySound)
        val nSilent = nBox("Silent mode (no sound or vibration for any alert)", st.notifySilent)
        val nHelp = android.widget.TextView(activity)
        nHelp.setTextColor(muted())
        nHelp.textSize = 11f
        nHelp.text = "The live progress notification is always silent. Each download can also switch its own \"finished\" notification off in its General tab."
        box.addView(nHelp)

        val autoRetry = android.widget.CheckBox(activity)
        autoRetry.text = "Automatic retry"
        autoRetry.isChecked = st.autoRetry
        tint(autoRetry)
        box.addView(autoRetry)

        box.addView(label(activity, "Maximum retry attempts"))
        val retries = input(activity, st.maxRetries.toString(), "5")
        retries.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        box.addView(retries)

        box.addView(label(activity, "Default download folder"))
        val folderPair = folderRow(activity, st.defaultFolder, defaultFolder, defaultFolder, true)
        val folder = folderPair.second
        box.addView(folderPair.first)

        val autoResume = android.widget.CheckBox(activity)
        autoResume.text = "Automatically resume after the app restarts"
        autoResume.isChecked = st.autoResume
        tint(autoResume)
        autoResume.setPadding(0, dp(activity, 10), 0, 0)
        box.addView(autoResume)

        val btnRow = android.widget.LinearLayout(activity)
        btnRow.orientation = android.widget.LinearLayout.HORIZONTAL
        btnRow.setPadding(0, dp(activity, 18), 0, 0)
        val saveBtn = button(activity, "Save", K_PRIMARY, "save")
        val closeBtn = button(activity, "Cancel", K_SECONDARY, "selectnone")
        val lp1 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp1.rightMargin = dp(activity, 6)
        val lp2 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp2.leftMargin = dp(activity, 6)
        btnRow.addView(saveBtn, lp1)
        btnRow.addView(closeBtn, lp2)
        box.addView(btnRow)

        val dialog = android.app.AlertDialog.Builder(activity).setView(scroll).create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        // Opens at once, without the slow fade-in (the button that opened it would stay lit meanwhile).
        dialog.window?.setWindowAnimations(0)
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        closeBtn.setOnClickListener { dialog.dismiss() }
        saveBtn.setOnClickListener {
            val sim = maxSim.text.toString().trim().toIntOrNull()
            if (sim == null || sim < 1) {
                android.widget.Toast.makeText(activity, "Maximum simultaneous downloads must be 1 or more", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val limit = speed.text.toString().trim().ifBlank { "0" }.toIntOrNull()
            if (limit == null || limit < 0) {
                android.widget.Toast.makeText(activity, "Enter the speed limit in KB/s (0 = no limit)", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val rt = retries.text.toString().trim().toIntOrNull()
            if (rt == null || rt < 1) {
                android.widget.Toast.makeText(activity, "Maximum retry attempts must be 1 or more", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            var custom = st.customConnections
            if (!chooser.isUnlimited()) {
                custom = chooser.customValue(activity) ?: return@setOnClickListener
            }
            st.unlimited = chooser.isUnlimited()
            st.customConnections = custom
            st.maxSimultaneous = sim
            st.speedLimitKBps = limit
            st.autoRetry = autoRetry.isChecked
            st.maxRetries = rt
            st.defaultFolder = folder.text.toString()
            st.autoResume = autoResume.isChecked
            val ni = netBtns.indexOfFirst { it.isChecked }
            st.networkMode = netKeys[if (ni < 0) 0 else ni]
            val ci0 = csBtns0.indexOfFirst { it.isChecked }
            st.csDefault = csNames0[if (ci0 < 0) 0 else ci0]
            st.notifyStarted = nStarted.isChecked
            st.notifyDone = nDone.isChecked
            st.notifyFailed = nFailed.isChecked
            st.notifySound = nSound.isChecked
            st.notifySilent = nSilent.isChecked
            st.finNotify = sNotify.isChecked
            st.finOpen = sOpen.isChecked
            st.finUnzip = sUnzip.isChecked
            st.finDelZip = sUnzip.isChecked && sDel.isChecked
            DirectDownloadManager.settingsChanged()
            android.widget.Toast.makeText(activity, "Saved", android.widget.Toast.LENGTH_SHORT).show()
            // The screen stays open after saving; Cancel closes it.
        }
        dialog.show()
    }

    // ----------------------------- Confirmations ---------------------------

    /** Asks for a new link for a failed or paused download and swaps it in (checked first). */
    fun askRefreshLink(activity: android.app.Activity, id: String, group: String = "") {
        val item = DirectDownloadManager.find(id) ?: return
        val box = android.widget.LinearLayout(activity)
        box.orientation = android.widget.LinearLayout.VERTICAL
        box.setPadding(dp(activity, 20), dp(activity, 18), dp(activity, 20), dp(activity, 18))
        box.background = panelBg(activity)
        val title = android.widget.TextView(activity)
        title.text = "Refresh link"
        title.setTextColor(WHITE)
        title.textSize = 20f
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        box.addView(title)
        val help = android.widget.TextView(activity)
        help.setTextColor(muted())
        help.textSize = 13f
        help.setPadding(0, dp(activity, 8), 0, dp(activity, 4))
        help.text = if (group.isNotBlank())
            "Paste the new link for the same ZIP. The files carry on from where they stopped. If it is a different ZIP, or has different files inside, nothing is changed."
        else
            "Paste the new link for the same file. The download carries on from where it stopped. If it is a different file, nothing is changed."
        box.addView(help)
        val field = input(activity, "", "https://...")
        field.setSingleLine(true)
        box.addView(field)
        val status = android.widget.TextView(activity)
        status.textSize = 13f
        status.setPadding(0, dp(activity, 8), 0, 0)
        status.visibility = android.view.View.GONE
        box.addView(status)
        val useB = button(activity, "Use new link", K_PRIMARY, "check")
        val cancelB2 = button(activity, "Cancel", K_SECONDARY, "selectnone")
        val row = twoButtons(activity, useB, cancelB2)
        box.addView(row)
        val dialog = android.app.AlertDialog.Builder(activity).setView(box).create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        cancelB2.setOnClickListener { dialog.dismiss() }
        useB.setOnClickListener {
            val u = field.text.toString().trim()
            if (!(u.startsWith("http://", true) || u.startsWith("https://", true))) {
                status.setTextColor(Color.parseColor("#FF5252"))
                status.text = "Enter a link that starts with http:// or https://"
                status.visibility = android.view.View.VISIBLE
                return@setOnClickListener
            }
            setEnabledLook(useB, false)
            status.setTextColor(AMBER)
            status.text = "Checking the new link..."
            status.visibility = android.view.View.VISIBLE
            Thread {
                val why = if (group.isNotBlank()) DirectDownloadManager.refreshZipLink(group, u) else DirectDownloadManager.refreshLink(item.id, u)
                activity.runOnUiThread {
                    if (why == null) {
                        toast(activity, "Link refreshed - continuing")
                        dialog.dismiss()
                    } else {
                        status.setTextColor(Color.parseColor("#FF5252"))
                        status.text = why
                        setEnabledLook(useB, true)
                    }
                }
            }.start()
        }
        dialog.show()
    }

    fun confirmRemove(ctx: Context, id: String, after: (() -> Unit)? = null) {
        val item = DirectDownloadManager.find(id) ?: return
        val msg = if (item.status == DirectStatus.COMPLETED) {
            "Choose how you want to remove this download."
        } else {
            "Choose how you want to remove this download. The unfinished file is discarded either way."
        }
        IconDialogBuilder(ctx)
            .setTitle("Remove Download?")
            .setMessage(msg)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Remove Download Only") { _, _ ->
                DirectDownloadManager.delete(id, false)
                after?.invoke()
            }
            .setPositiveButton("Remove + File") { _, _ ->
                DirectDownloadManager.delete(id, true)
                after?.invoke()
            }
            .show()
    }

    fun confirmCancel(ctx: Context, id: String) {
        IconDialogBuilder(ctx)
            .setTitle("Cancel Download?")
            .setMessage("The unfinished file will be deleted. You can retry later, but it starts again from the beginning.")
            .setNegativeButton("Keep Downloading", null)
            .setPositiveButton("Cancel Download") { _, _ ->
                DirectDownloadManager.cancel(id)
            }
            .show()
    }

    /** Sends the link(s) to another app (messages, mail, ...), like sharing a magnet link. */
    fun shareLinks(ctx: Context, urls: List<String>) {
        val list = urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (list.isEmpty()) {
            toast(ctx, "Nothing to share")
            return
        }
        try {
            val i = android.content.Intent(android.content.Intent.ACTION_SEND)
            i.type = "text/plain"
            i.putExtra(android.content.Intent.EXTRA_TEXT, list.joinToString("\n"))
            val chooser = android.content.Intent.createChooser(i, "Share link")
            if (ctx !is android.app.Activity) chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(chooser)
        } catch (e: Exception) {
            toast(ctx, "Could not share the link")
        }
    }

    /** The exact MediaInfo report of a file (same text as MediaInfo and ruTorrent), in a full-screen window. */
    fun showMediaInfo(activity: android.app.Activity, file: File) {
        if (!file.exists() || !file.isFile) {
            toast(activity, "The file is not on the phone yet")
            return
        }
        val dens = activity.resources.displayMetrics.density
        val dlg = fullScreenDialog(activity)
        val root = android.widget.LinearLayout(activity)
        root.orientation = android.widget.LinearLayout.VERTICAL
        root.setBackgroundColor(Color.rgb(10, 22, 40))
        root.addView(topBar(activity, "Media info") { dlg.dismiss() })

        val exactB = button(activity, "Exact", K_MEDIA, "mi_exact", 22)
        val lightB = button(activity, "Light", K_MEDIA, "mi_light", 22)
        val modeRow = twoButtons(activity, exactB, lightB)
        modeRow.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 4))
        root.addView(modeRow)

        val scroll = android.widget.ScrollView(activity)
        val hscroll = android.widget.HorizontalScrollView(activity)
        val tv = android.widget.TextView(activity)
        tv.typeface = android.graphics.Typeface.MONOSPACE
        tv.textSize = 13f
        tv.setTextColor(WHITE)
        tv.setTextIsSelectable(true)
        tv.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
        tv.text = "Reading " + file.name + " ..."
        hscroll.addView(tv)
        scroll.addView(hscroll)

        // Pinch with two fingers to zoom the report in and out.
        var reportSp = 13f
        val pinch = android.view.ScaleGestureDetector(activity, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                reportSp = (reportSp * d.scaleFactor).coerceIn(6f, 44f)
                tv.textSize = reportSp
                return true
            }
        })
        val zoomLayer = object : android.widget.FrameLayout(activity) {
            override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
                pinch.onTouchEvent(ev)
                if (pinch.isInProgress || ev.pointerCount > 1) return true
                return super.dispatchTouchEvent(ev)
            }
        }
        zoomLayer.addView(scroll, android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(zoomLayer, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val copyB = button(activity, "Copy", K_SECONDARY, "copy")
        val closeB = button(activity, "Close", K_SECONDARY, "selectnone")
        val bottom = twoButtons(activity, copyB, closeB)
        bottom.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 12))
        root.addView(bottom)
        var report = ""
        copyB.setOnClickListener {
            if (report.isEmpty()) return@setOnClickListener
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Media info", report))
            toast(activity, "Copied")
        }
        closeB.setOnClickListener { dlg.dismiss() }
        dlg.setContentView(root)
        dlg.show()

        var seq = 0
        fun load(light: Boolean) {
            val mine = ++seq
            exactB.alpha = if (light) 0.55f else 1f
            lightB.alpha = if (light) 1f else 0.55f
            report = ""
            tv.text = "Reading " + file.name + " ..."
            Thread {
                val text = if (light) MediaInfoNative.lightReport(file.absolutePath) else MediaInfoNative.report(file.absolutePath)
                activity.runOnUiThread {
                    if (mine != seq) return@runOnUiThread
                    if (text == null) {
                        tv.text = if (light) "The built-in Android tools could not read this file." else "MediaInfo could not read this file."
                    } else {
                        report = text
                        tv.text = text
                    }
                }
            }.start()
        }
        exactB.setOnClickListener { load(false) }
        lightB.setOnClickListener { load(true) }
        load(false)
    }

    /** Opens a finished file with the "Open with" chooser (VLC, a music player, ...). */
    fun openFileWith(activity: android.app.Activity, folder: String, fileName: String) {
        val f = File(folder, fileName)
        if (!f.exists()) {
            toast(activity, "The file is not finished yet")
            return
        }
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(activity, activity.packageName + ".provider", f)
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val view = android.content.Intent(android.content.Intent.ACTION_VIEW)
            view.setDataAndType(uri, mime)
            view.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.startActivity(android.content.Intent.createChooser(view, "Open with"))
        } catch (e: Exception) {
            toast(activity, "Could not open the file. It is saved in $folder")
        }
    }

    /** Cancel every unfinished file of one ZIP. */
    fun confirmCancelMany(ctx: Context, ids: List<String>, after: (() -> Unit)? = null) {
        if (ids.isEmpty()) return
        IconDialogBuilder(ctx)
            .setTitle("Cancel Downloads?")
            .setMessage("The unfinished files of this ZIP (" + ids.size + ") will be deleted. Finished files stay. You can retry later, but they start again from the beginning.")
            .setNegativeButton("Keep Downloading", null)
            .setPositiveButton("Cancel Downloads") { _, _ ->
                for (x in ids) DirectDownloadManager.cancel(x)
                after?.invoke()
            }
            .show()
    }

    /** Remove every file of one ZIP from the list. */
    /** Lists the files inside the ZIP that a plain download is fetching, and switches to only the ticked ones. */
    private fun chooseZipFilesFor(activity: android.app.Activity, item: DirectItem, trigger: android.widget.TextView, triggerText: String) {
        setEnabledLook(trigger, false)
        trigger.text = "Reading the ZIP index..."
        Thread {
            var l: DirectZipListing? = null
            var err: String? = null
            try { l = DirectDownloadManager.listZip(item.url) } catch (e: Exception) { err = DirectDownloadManager.friendly(e) }
            activity.runOnUiThread {
                setEnabledLook(trigger, true)
                trigger.text = triggerText
                if (activity.isFinishing) return@runOnUiThread
                if (l == null || err != null) { toast(activity, err ?: "Could not read the ZIP"); return@runOnUiThread }
                val listing = l
                if (listing.entries.isEmpty()) { toast(activity, "No files that can be downloaded separately were found in this ZIP"); return@runOnUiThread }
                val t = theme()
                val dlg = fullScreenDialog(activity)
                val root = android.widget.LinearLayout(activity)
                root.orientation = android.widget.LinearLayout.VERTICAL
                root.setBackgroundColor(t.page)
                root.addView(topBar(activity, "Choose files") { dlg.dismiss() })
                val countV = android.widget.TextView(activity)
                countV.textSize = 14f
                countV.setTextColor(muted())
                countV.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 4))
                root.addView(countV)
                val list = android.widget.LinearLayout(activity)
                list.orientation = android.widget.LinearLayout.VERTICAL
                list.setPadding(dp(activity, 12), dp(activity, 4), dp(activity, 12), dp(activity, 8))
                val sc = android.widget.ScrollView(activity)
                sc.addView(list)
                root.addView(sc, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                val checks = LinkedHashMap<Long, android.widget.CheckBox>()
                fun update() {
                    var n = 0
                    var sz = 0L
                    for (e in listing.entries) if (checks[e.localOffset]?.isChecked == true) { n++; sz += e.csize }
                    countV.text = "Selected: $n of ${listing.entries.size}  -  to download " + DirectFormat.size(sz)
                }
                for (e in listing.entries.sortedBy { it.path.lowercase() }) {
                    val cb = android.widget.CheckBox(activity)
                    cb.text = e.path + "\n" + DirectFormat.size(e.csize) + "  (unpacked " + DirectFormat.size(e.usize) + ")"
                    cb.setTextColor(WHITE)
                    cb.textSize = 14f
                    try { cb.buttonTintList = android.content.res.ColorStateList.valueOf(AMBER) } catch (ex: Exception) {}
                    cb.setOnCheckedChangeListener { _, _ -> update() }
                    list.addView(cb)
                    checks[e.localOffset] = cb
                }
                update()
                val row1 = android.widget.LinearLayout(activity)
                row1.orientation = android.widget.LinearLayout.HORIZONTAL
                row1.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 0))
                val allB = button(activity, "All", K_SECONDARY, "selectall")
                val noneB = button(activity, "None", K_SECONDARY, "selectnone")
                val l1 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                l1.rightMargin = dp(activity, 6)
                val l2 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                l2.leftMargin = dp(activity, 6)
                row1.addView(allB, l1)
                row1.addView(noneB, l2)
                root.addView(row1)
                val applyB = button(activity, "Download selected files", K_PRIMARY, "directlink")
                val alp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                alp.setMargins(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 12))
                root.addView(applyB, alp)
                allB.setOnClickListener { for (c in checks.values) c.isChecked = true }
                noneB.setOnClickListener { for (c in checks.values) c.isChecked = false }
                applyB.setOnClickListener {
                    val want = HashSet<Long>()
                    for (off in checks.keys.toList()) { val c = checks[off] ?: continue; if (c.isChecked) want.add(off) }
                    if (want.isEmpty()) { toast(activity, "Tick at least one file"); return@setOnClickListener }
                    IconDialogBuilder(activity)
                        .setTitle("Switch to the chosen files?")
                        .setMessage("The download of the whole ZIP (" + DirectFormat.size(item.downloadedBytes()) + " so far) is stopped and removed. Only the " + want.size + " ticked " + (if (want.size == 1) "file is" else "files are") + " downloaded. The part of the whole ZIP already received is not reused.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Apply") { _, _ ->
                            val cur = DirectDownloadManager.find(item.id)
                            if (cur == null) {
                                toast(activity, "That download no longer exists")
                            } else {
                                val n = DirectDownloadManager.switchToZipFiles(cur, listing, want)
                                toast(activity, "Downloading $n " + (if (n == 1) "file" else "files") + " from the ZIP")
                            }
                            dlg.dismiss()
                        }
                        .show()
                }
                dlg.setContentView(root)
                dlg.show()
            }
        }.start()
    }

    fun confirmRemoveMany(ctx: Context, ids: List<String>, after: (() -> Unit)? = null) {
        if (ids.isEmpty()) return
        IconDialogBuilder(ctx)
            .setTitle("Remove ZIP Downloads?")
            .setMessage("Choose how you want to remove " + (if (ids.size == 1) "this download" else "these " + ids.size + " downloads") + ". Unfinished files are discarded either way.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Remove Downloads Only") { _, _ ->
                DirectDownloadManager.deleteMany(ids, false)
                after?.invoke()
            }
            .setPositiveButton("Remove + Files") { _, _ ->
                DirectDownloadManager.deleteMany(ids, true)
                after?.invoke()
            }
            .show()
    }

    /** The name of the ZIP file taken from its link. */
    private fun zipGroupTitle(url: String): String {
        var n = url.substringBefore('#').substringBefore('?').trimEnd('/').substringAfterLast('/')
        n = try { java.net.URLDecoder.decode(n.replace("+", "%2B"), "UTF-8") } catch (e: Exception) { n }
        return n.ifBlank { "ZIP file" }
    }

    private fun canPause(st: DirectStatus) =
        st == DirectStatus.DOWNLOADING || st == DirectStatus.CHECKING || st == DirectStatus.QUEUED

    private fun canResume(st: DirectStatus) = st == DirectStatus.PAUSED

    private fun canCancel(st: DirectStatus) =
        st == DirectStatus.DOWNLOADING || st == DirectStatus.CHECKING ||
            st == DirectStatus.QUEUED || st == DirectStatus.PAUSED

    private fun canRetry(st: DirectStatus) = st == DirectStatus.FAILED || st == DirectStatus.CANCELLED

    private fun priorityName(p: Int): String = when (p) { 2 -> "High"; 0 -> "Low"; else -> "Normal" }

    private fun statusLabel(it: DirectItem): String = when (it.status) {
        DirectStatus.QUEUED -> DirectDownloadManager.netReason ?: "Queued"
        DirectStatus.CHECKING -> "Checking the link..."
        DirectStatus.DOWNLOADING -> if (it.stream) "Downloading in order" else "Downloading"
        DirectStatus.PAUSED -> if (it.netPaused) (DirectDownloadManager.netReason ?: "Paused") else "Paused"
        DirectStatus.COMPLETED -> "Completed"
        DirectStatus.FAILED -> "Failed: " + (it.error ?: "unknown error")
        DirectStatus.CANCELLED -> "Cancelled"
    }

    private const val STREAM_HELP =
        "Downloads the file from the start, in order, so you can play it before it finishes. " +
            "Slower than using all connections evenly. Off by default.\n(Needs a server that supports ranges.)"
    private const val STREAM_NO_RANGES = "This server doesn't support range requests, so streaming isn't possible."

    /** The "Stream while downloading" switch with its explanation. */
    private fun streamSwitchBox(ctx: Context, checked: Boolean): Triple<android.widget.LinearLayout, android.widget.CheckBox, android.widget.TextView> {
        val t = theme()
        val box = android.widget.LinearLayout(ctx)
        box.orientation = android.widget.LinearLayout.VERTICAL
        box.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
        box.background = fieldBg(ctx)
        val cb = android.widget.CheckBox(ctx)
        val streamLabel = android.text.SpannableString("\uFFFC  Stream while downloading")
        val streamPic = TabIcons.spanDrawable(cb, "stream", 20)
        if (streamPic != null) streamLabel.setSpan(LineIconSpan(streamPic), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        cb.text = if (streamPic != null) streamLabel else "Stream while downloading"
        cb.setTextColor(WHITE)
        cb.textSize = 15f
        cb.setTypeface(cb.typeface, android.graphics.Typeface.BOLD)
        cb.isChecked = checked
        try { cb.buttonTintList = android.content.res.ColorStateList.valueOf(AMBER) } catch (e: Exception) {}
        box.addView(cb)
        val help = android.widget.TextView(ctx)
        help.text = STREAM_HELP
        help.setTextColor(muted())
        help.textSize = 12f
        help.setPadding(dp(ctx, 4), dp(ctx, 2), 0, 0)
        box.addView(help)
        return Triple(box, cb, help)
    }

    /** Opens the player on the local address of this download (the same "play with" idea as torrent streaming). */
    private fun playStream(activity: android.app.Activity, id: String) {
        val it = DirectDownloadManager.find(id) ?: return
        val url = DirectDownloadManager.streamUrl(id)
        if (url == null) {
            toast(activity, "This download cannot be streamed")
            return
        }
        try {
            val i = android.content.Intent(android.content.Intent.ACTION_VIEW)
            i.setDataAndType(android.net.Uri.parse(url), DirectStream.mimeFor(it.fileName))
            activity.startActivity(android.content.Intent.createChooser(i, "Stream with"))
        } catch (e: Exception) {
            toast(activity, "No player app found. Install a video player such as VLC or MX Player.")
        }
    }

    private fun setEnabledLook(v: android.view.View, on: Boolean) {
        if (v.isEnabled != on) v.isEnabled = on
        val a = if (on) 1f else 0.35f
        if (v.alpha != a) v.alpha = a
    }

    private fun fullScreenDialog(activity: android.app.Activity): android.app.Dialog {
        val d = android.app.Dialog(activity, android.R.style.Theme_Material_NoActionBar)
        d.window?.setWindowAnimations(0)
        d.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        d.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        return d
    }

    /** The blue top bar with the back arrow, built exactly like the Torrent Details bar. */
    private fun topBar(activity: android.app.Activity, title: String, onBack: () -> Unit): android.widget.LinearLayout {
        val dens = activity.resources.displayMetrics.density
        val bar = android.widget.LinearLayout(activity)
        bar.orientation = android.widget.LinearLayout.HORIZONTAL
        bar.gravity = android.view.Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(Color.rgb(13, 71, 161))
        bar.setPadding(8, 32, 8, 32)
        bar.elevation = 12f
        val back = android.widget.ImageView(activity)
        back.setImageDrawable(BarIconDrawable("back"))
        back.background = android.graphics.drawable.StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = 24f
                    setColor(Color.argb(110, 255, 255, 255))
                }
            )
            addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        back.setOnClickListener { onBack() }
        bar.addView(back, android.widget.LinearLayout.LayoutParams((48 * dens).toInt(), (48 * dens).toInt()))
        val tt = android.widget.TextView(activity)
        tt.text = title
        tt.textSize = 24f
        tt.setTextColor(WHITE)
        tt.setPadding(15, 0, 0, 0)
        bar.addView(tt)
        return bar
    }

    private fun twoButtons(ctx: Context, a: android.view.View, b: android.view.View): android.widget.LinearLayout {
        val row = android.widget.LinearLayout(ctx)
        row.orientation = android.widget.LinearLayout.HORIZONTAL
        row.setPadding(0, dp(ctx, 10), 0, 0)
        val l1 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        l1.rightMargin = dp(ctx, 6)
        val l2 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        l2.leftMargin = dp(ctx, 6)
        row.addView(a, l1)
        row.addView(b, l2)
        return row
    }

    // ------------------------------ Details screen -------------------------

    private val TAB_NAMES = arrayOf("General", "Files", "Peers", "Trackers", "Web Seeds", "Swarm", "Pieces", "Statistics", "Comment")
    private val TAB_ICONS = arrayOf("general", "files", "peers", "trackers", "webseeds", "swarm", "pieces", "statistics", "comment")

    private fun yesNo(b: Boolean) = if (b) "Yes" else "No"

    private fun statsText(item: DirectItem): String {
        val total = item.total
        val done = item.downloadedBytes()
        val sb = StringBuilder()
        sb.append("Status: ").append(statusLabel(item)).append('\n')
        sb.append("Downloaded: ").append(DirectFormat.size(done)).append('\n')
        sb.append("Total size: ").append(if (total > 0) DirectFormat.size(total) else "Unknown").append('\n')
        if (total > 0) sb.append("Progress: ").append(String.format("%.1f%%", done * 100.0 / total)).append('\n')
        sb.append("Connections setting: ").append(item.connectionLabel()).append('\n')
        sb.append("Speed limit: ").append(item.speedLimitLabel()).append('\n')
        if (!item.zipEntry) sb.append("Checksum: ").append(DirectDownloadManager.checksumText(item)).append('\n')
        sb.append("Active connections: ").append(if (item.isRunning()) item.activeConns.toString() else "0").append('\n')
        sb.append("Server limit found: ").append(if (item.serverLimit > 0) "about " + item.serverLimit else "none").append('\n')
        sb.append("Download speed: ").append(if (item.status == DirectStatus.DOWNLOADING) DirectFormat.speed(item.speedBps) else "0 B/s").append('\n')
        sb.append("Average speed: ").append(if (item.avgBps > 0) DirectFormat.speed(item.avgBps) else "-").append('\n')
        sb.append("Peak speed: ").append(if (item.peakBps > 0) DirectFormat.speed(item.peakBps) else "-").append('\n')
        sb.append("ETA: ").append(if (item.status == DirectStatus.DOWNLOADING) DirectFormat.eta(item.etaSec) else "--").append('\n')
        sb.append("Time active: ").append(DirectFormat.eta(item.timeActiveMs() / 1000L)).append('\n')
        sb.append("Retries: ").append(item.retriesTotal + item.retryCount.get()).append('\n')
        sb.append("Dropped connections: ").append(item.dropsTotal + item.dropCount.get()).append('\n')
        sb.append("Resumes: ").append(item.resumes).append('\n')
        sb.append("Added: ").append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(item.createdAt))).append('\n')
        if (item.status == DirectStatus.COMPLETED && item.completedAt > 0L) {
            sb.append("Finished: ").append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(item.completedAt))).append('\n')
        }
        sb.append("\nAuto-refresh: Every 1 second")
        return sb.toString()
    }

    /** Statistics of a whole ZIP: the numbers of all its files together. */
    private fun statsTextGroup(ms: List<DirectItem>, st: DirectStatus): String {
        val total = ms.filter { it.total > 0L }.sumOf { it.total }
        val done = ms.sumOf { it.downloadedBytes() }
        val dl = ms.filter { it.status == DirectStatus.DOWNLOADING }
        val speed = dl.sumOf { it.speedBps }
        val avg = dl.sumOf { it.avgBps }
        val samples = groupSamples(ms)
        var peak = 0L
        for (x in samples) if (x[1] > peak) peak = x[1]
        val sb = StringBuilder()
        sb.append("Files: ").append(ms.size).append("   Finished: ").append(ms.count { it.status == DirectStatus.COMPLETED }).append('\n')
        sb.append("Downloaded: ").append(DirectFormat.size(done)).append('\n')
        sb.append("Total size: ").append(if (total > 0) DirectFormat.size(total) else "Unknown").append('\n')
        if (total > 0) sb.append("Progress: ").append(String.format("%.1f%%", done * 100.0 / total)).append('\n')
        sb.append("Connections setting: ").append(ms[0].connectionLabel()).append('\n')
        sb.append("Speed limit: ").append(ms[0].speedLimitLabel()).append(if (ms.any { it.speedLimitKBps != ms[0].speedLimitKBps }) " (mixed)" else "").append('\n')
        sb.append("Active connections: ").append(ms.filter { it.isRunning() }.sumOf { it.activeConns }).append('\n')
        val lim = ms.maxOf { it.serverLimit }
        sb.append("Server limit found: ").append(if (lim > 0) "about $lim" else "none").append('\n')
        sb.append("Download speed: ").append(if (st == DirectStatus.DOWNLOADING) DirectFormat.speed(speed) else "0 B/s").append('\n')
        sb.append("Average speed: ").append(if (avg > 0) DirectFormat.speed(avg) else "-").append('\n')
        sb.append("Peak speed: ").append(if (peak > 0) DirectFormat.speed(peak) else "-").append('\n')
        val eta = if (speed > 0L && total > done) (total - done) / speed else -1L
        sb.append("ETA: ").append(if (st == DirectStatus.DOWNLOADING) DirectFormat.eta(eta) else "--").append('\n')
        sb.append("Time active: ").append(DirectFormat.eta(ms.maxOf { it.timeActiveMs() } / 1000L)).append('\n')
        sb.append("Retries: ").append(ms.sumOf { it.retriesTotal + it.retryCount.get() }).append('\n')
        sb.append("Dropped connections: ").append(ms.sumOf { it.dropsTotal + it.dropCount.get() }).append('\n')
        sb.append("Resumes: ").append(ms.sumOf { it.resumes }).append('\n')
        sb.append("Added: ").append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(ms.minOf { it.createdAt }))).append('\n')
        if (st == DirectStatus.COMPLETED) {
            val fin = ms.maxOf { it.completedAt }
            if (fin > 0L) sb.append("Finished: ").append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(fin))).append('\n')
        }
        sb.append("\nAuto-refresh: Every 1 second")
        return sb.toString()
    }

    /** The speed graph of a whole ZIP: at every second the speeds and connections of all its files added up. */
    private fun groupSamples(ms: List<DirectItem>): List<LongArray> {
        val lists = ms.map { it.sampleList() }
        val n = lists.maxOfOrNull { it.size } ?: 0
        val out = ArrayList<LongArray>()
        for (k in n - 1 downTo 0) {
            var t = 0L
            var sp = 0L
            var cn = 0L
            for (l in lists) {
                val idx = l.size - 1 - (n - 1 - k)
                if (idx < 0) continue
                val x = l[idx]
                if (x[0] > t) t = x[0]
                sp += x[1]
                cn += x[2]
            }
            out.add(0, longArrayOf(t, sp, cn))
        }
        return out
    }

    /** Connections and parts of all files of a ZIP together. */
    private fun peersTextGroup(ms: List<DirectItem>): String {
        var done = 0
        var waiting = 0
        var active = 0
        var total = 0
        val rows = ArrayList<String>()
        for (m in ms) {
            val segs = synchronized(m.lock) { ArrayList(m.segs) }
            segs.sortBy { it.start }
            total += segs.size
            for ((i, sg) in segs.withIndex()) {
                if (sg.isDone()) { done++; continue }
                if (sg.owner == null) { waiting++; continue }
                active++
                if (rows.size < 40) {
                    val len = if (sg.end == Long.MAX_VALUE) -1L else sg.end - sg.start + 1L
                    val have = (sg.written - sg.start).coerceAtLeast(0L)
                    val pct = if (len > 0) (have * 100L / len) else 0L
                    rows.add(m.zipPath.ifBlank { m.fileName } + "  #" + (i + 1) + "   " + pct + "%   " + DirectFormat.speed(sg.bps))
                }
            }
        }
        val running = ms.filter { it.isRunning() }.sumOf { it.activeConns }
        val sb = StringBuilder()
        sb.append("A direct download has no peers: these are its connections to the server. Each one downloads its own part of a file. This is the total of all ").append(ms.size).append(" files of the ZIP.\n\n")
        sb.append("Connections receiving data: ").append(running).append('\n')
        sb.append("Parts open now: ").append(active).append('\n')
        sb.append("Parts finished: ").append(done).append('\n')
        sb.append("Parts waiting: ").append(waiting).append('\n')
        sb.append("Parts in total: ").append(total).append("\n\n")
        if (rows.isEmpty()) {
            sb.append(if (running > 0) "No part is open at this moment." else "Not downloading right now.")
        } else {
            sb.append("Open now (file, part, done, speed):\n")
            for (r in rows) sb.append(r).append('\n')
            if (active > rows.size) sb.append("... and ").append(active - rows.size).append(" more")
        }
        return sb.toString()
    }

    private fun peersText(item: DirectItem): String {
        val segs = synchronized(item.lock) { ArrayList(item.segs) }
        segs.sortBy { it.start }
        var done = 0
        var waiting = 0
        var active = 0
        val rows = ArrayList<String>()
        for ((i, s) in segs.withIndex()) {
            if (s.isDone()) { done++; continue }
            if (s.owner == null) { waiting++; continue }
            active++
            if (rows.size < 40) {
                val len = if (s.end == Long.MAX_VALUE) -1L else s.end - s.start + 1L
                val have = (s.written - s.start).coerceAtLeast(0L)
                val pct = if (len > 0) (have * 100L / len) else 0L
                rows.add(
                    "#" + (i + 1) + "   " + DirectFormat.size(s.start) + " - " +
                        (if (len > 0) DirectFormat.size(s.end + 1L) else "?") + "   " + pct + "%   " + DirectFormat.speed(s.bps)
                )
            }
        }
        val sb = StringBuilder()
        sb.append("A direct download has no peers: these are its connections to the server. Each one downloads its own part of the file.\n\n")
        sb.append("Connections receiving data: ").append(if (item.isRunning()) item.activeConns else 0).append('\n')
        sb.append("Parts open now: ").append(active).append('\n')
        sb.append("Parts finished: ").append(done).append('\n')
        sb.append("Parts waiting: ").append(waiting).append('\n')
        sb.append("Parts in total: ").append(segs.size).append("\n\n")
        if (rows.isEmpty()) {
            sb.append(if (item.isRunning()) "No part is open at this moment." else "Not downloading right now.")
        } else {
            sb.append("Open now (part, range, done, speed):\n")
            for (r in rows) sb.append(r).append('\n')
            if (active > rows.size) sb.append("... and ").append(active - rows.size).append(" more")
        }
        return sb.toString()
    }

    private fun serverText(item: DirectItem): String {
        val u = item.finalUrl.ifBlank { item.url }
        val answer = when (item.httpCode) {
            206 -> "206 Partial Content (ranges work)"
            200 -> "200 OK"
            0 -> "not checked yet"
            else -> item.httpCode.toString()
        }
        val sb = StringBuilder()
        sb.append("A direct download has no trackers: this is the server it comes from.\n\n")
        sb.append("Host: ").append(item.serverHost.ifBlank { "-" }).append('\n')
        sb.append("IP address: ").append(item.serverIp.ifBlank { "-" }).append('\n')
        sb.append("Protocol: ").append(if (u.lowercase().startsWith("https")) "HTTPS (encrypted)" else "HTTP (not encrypted)").append('\n')
        sb.append("HTTP answer: ").append(answer).append('\n')
        sb.append("Accepts ranges (several connections): ").append(if (item.probed) yesNo(item.acceptRanges) else "-").append('\n')
        sb.append("File type: ").append(item.contentType.ifBlank { "-" }).append('\n')
        sb.append("Last modified: ").append(item.lastModified.ifBlank { "-" }).append('\n')
        sb.append("ETag: ").append(item.etag.ifBlank { "-" }).append('\n')
        sb.append("Server software: ").append(item.serverHeader.ifBlank { "-" }).append('\n')
        sb.append("Redirects: ")
        if (item.redirects.isBlank()) sb.append("none") else sb.append('\n').append(item.redirects)
        return sb.toString()
    }

    private fun sourcesText(item: DirectItem): String {
        val fin = item.finalUrl.ifBlank { item.url }
        val sb = StringBuilder()
        sb.append("Sources: 1 (this server only, no mirrors)\n\n")
        sb.append("Link you gave:\n").append(item.url).append("\n\n")
        sb.append("Link it is downloaded from:\n").append(fin)
        if (fin != item.url) {
            val n = if (item.redirects.isBlank()) 1 else item.redirects.split("\n").size
            sb.append("\n(after ").append(n).append(if (n == 1) " redirect)" else " redirects)")
        }
        return sb.toString()
    }

    private fun filesText(item: DirectItem): String {
        val total = item.total
        val done = item.downloadedBytes()
        val sb = StringBuilder()
        sb.append("1 file\n\n")
        sb.append(item.fileName).append('\n')
        if (item.zipEntry) {
            sb.append("Inside the ZIP: ").append(item.zipPath).append('\n')
            if (item.zipUSize >= 0L) sb.append("Unpacked size: ").append(DirectFormat.size(item.zipUSize)).append('\n')
        }
        sb.append(if (item.zipEntry) "Download size (packed): " else "Size: ").append(if (total > 0) DirectFormat.size(total) else "Unknown").append('\n')
        sb.append("Downloaded: ").append(DirectFormat.size(done))
        if (total > 0) sb.append("  (").append(String.format("%.1f%%", done * 100.0 / total)).append(")")
        sb.append('\n')
        sb.append("Status: ").append(statusLabel(item)).append('\n')
        if (item.status == DirectStatus.DOWNLOADING) {
            sb.append("Speed: ").append(DirectFormat.speed(item.speedBps))
            if (item.etaSec > 0L) sb.append("    ETA ").append(DirectFormat.eta(item.etaSec))
            sb.append('\n')
        }
        sb.append("Priority: ").append(priorityName(item.priority)).append('\n')
        sb.append("Folder: ").append(item.folder)
        return sb.toString()
    }

    fun showDetails(activity: android.app.Activity, startId: String, openTab: Int = 0) {
        var id = startId
        val first = DirectDownloadManager.find(id) ?: return
        // A ZIP card stands for all of its files: its General tab shows the whole ZIP, not one file.
        val groupId = if (first.zipEntry && first.zipGroup.isNotBlank()) first.zipGroup else ""
        val isGroup = groupId.isNotEmpty()
        fun gMembers(): List<DirectItem> = if (isGroup) DirectDownloadManager.zipItems(groupId).values.sortedBy { it.zipLocal } else emptyList()
        fun gStatus(l: List<DirectItem>): DirectStatus = when {
            l.any { it.status == DirectStatus.DOWNLOADING } -> DirectStatus.DOWNLOADING
            l.any { it.status == DirectStatus.CHECKING } -> DirectStatus.CHECKING
            l.any { it.status == DirectStatus.QUEUED } -> DirectStatus.QUEUED
            l.any { it.status == DirectStatus.PAUSED } -> DirectStatus.PAUSED
            l.any { it.status == DirectStatus.FAILED } -> DirectStatus.FAILED
            l.all { it.status == DirectStatus.COMPLETED } -> DirectStatus.COMPLETED
            else -> l[0].status
        }
        fun gLabel(l: List<DirectItem>, st: DirectStatus): String = when (st) {
            DirectStatus.QUEUED -> "Queued"
            DirectStatus.CHECKING -> "Checking the link..."
            DirectStatus.DOWNLOADING -> "Downloading"
            DirectStatus.PAUSED -> "Paused"
            DirectStatus.COMPLETED -> "Completed"
            DirectStatus.FAILED -> "Failed: " + (l.firstOrNull { it.status == DirectStatus.FAILED }?.error ?: "unknown error")
            DirectStatus.CANCELLED -> "Cancelled"
        }
        val t = theme()
        val dlg = fullScreenDialog(activity)

        val root = android.widget.LinearLayout(activity)
        root.orientation = android.widget.LinearLayout.VERTICAL
        root.setBackgroundColor(t.page)
        val detailsBar = topBar(activity, "Direct Download") { dlg.dismiss() }
        root.addView(detailsBar)
        // Pause / Resume and Delete stay at the top right, like the torrent screen.
        detailsBar.addView(android.view.View(activity), android.widget.LinearLayout.LayoutParams(0, 1, 1f))
        val barDens = activity.resources.displayMetrics.density
        fun barIconView(icon: BarIconDrawable): android.widget.ImageView {
            val iv = android.widget.ImageView(activity)
            iv.setImageDrawable(icon)
            val pad = (10 * barDens).toInt()
            iv.setPadding(pad, pad, pad, pad)
            val ring = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor("#4FC3F7"))
                setStroke((2 * barDens).toInt().coerceAtLeast(1), Color.WHITE)
            }
            iv.background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), ring)
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            iv.isClickable = true
            return iv
        }
        val barPauseIcon = BarIconDrawable("pause")
        val barPause = barIconView(barPauseIcon)
        val barDelete = barIconView(BarIconDrawable("trash"))
        val barSize = (48 * barDens).toInt()
        detailsBar.addView(barPause, android.widget.LinearLayout.LayoutParams(barSize, barSize))
        detailsBar.addView(barDelete, android.widget.LinearLayout.LayoutParams(barSize, barSize).apply {
            marginStart = (4 * barDens).toInt()
            marginEnd = (37 * barDens).toInt()
        })

        val scroll = android.widget.ScrollView(activity)
        val box = android.widget.LinearLayout(activity)
        box.orientation = android.widget.LinearLayout.VERTICAL
        box.setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 24))
        scroll.addView(box)
        root.addView(scroll, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fun textIn(parent: android.widget.LinearLayout, size: Float, color: Int, bold: Boolean): android.widget.TextView {
            val tv = LiveText(activity)
            tv.textSize = size
            tv.setTextColor(color)
            if (bold) tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
            tv.setTextIsSelectable(true)
            parent.addView(tv)
            return tv
        }

        // Header: always visible above the tabs.
        val nameV = textIn(box, 19f, WHITE, true)
        val statusV = textIn(box, 14f, muted(), false)
        val progress = DirectProgressView(activity)
        val plp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        plp.topMargin = dp(activity, 10)
        plp.bottomMargin = dp(activity, 8)
        box.addView(progress, plp)
        val sizeV = textIn(box, 14f, WHITE, true)
        val speedV = textIn(box, 14f, WHITE, true)
        val connV = textIn(box, 14f, WHITE, true)
        val activeV = textIn(box, 14f, WHITE, true)
        val readyV = textIn(box, 14f, WHITE, true)
        val noteV = textIn(box, 13f, muted(), false)
        noteV.setPadding(0, dp(activity, 4), 0, 0)

        // Tabs
        val tabButtons = ArrayList<android.widget.TextView>()
        val panes = ArrayList<android.widget.LinearLayout>()
        var current = 0
        // All nine tabs are always visible in a 3 x 3 grid (nothing to swipe).
        val chipRow = android.widget.GridLayout(activity)
        chipRow.columnCount = 3
        chipRow.setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4))
        val chipScroll = chipRow
        val stripBg = android.graphics.drawable.GradientDrawable()
        stripBg.cornerRadius = dp(activity, 20).toFloat()
        stripBg.setColor(Color.parseColor("#33000000"))
        chipScroll.background = stripBg
        val csLp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        csLp.topMargin = dp(activity, 12)
        csLp.bottomMargin = dp(activity, 10)
        box.addView(chipScroll, csLp)
        val content = android.widget.LinearLayout(activity)
        content.orientation = android.widget.LinearLayout.VERTICAL
        box.addView(content)

        for (i in TAB_NAMES.indices) {
            val pane = android.widget.LinearLayout(activity)
            pane.orientation = android.widget.LinearLayout.VERTICAL
            pane.visibility = if (i == 0) android.view.View.VISIBLE else android.view.View.GONE
            content.addView(pane)
            panes.add(pane)
        }

        // ---- General
        val general = panes[0]
        iconOwner = android.widget.TextView(activity)
        // A label of the General tab with its picture in front.
        fun dlabel(name: String): android.widget.TextView {
            val tv = label(activity, name)
            val ic = iconFor(name)
            if (ic != null) TabIcons.apply(tv, ic, 16, 8, true)
            return tv
        }
        // Tapping anywhere outside a selected piece of text ends the selection (Android only does it when
        // another text field is tapped).
        scroll.setOnTouchListener { _, ev ->
            if (ev.action == android.view.MotionEvent.ACTION_DOWN) {
                for (i in 0 until general.childCount) {
                    val c = general.getChildAt(i)
                    if (c is android.widget.TextView && c.isTextSelectable && c.hasSelection()) {
                        val tx = c.text
                        if (tx is android.text.Spannable) android.text.Selection.removeSelection(tx)
                        c.clearFocus()
                    }
                }
            }
            false
        }
        fun infoRow(name: String): android.widget.TextView {
            general.addView(dlabel(name))
            val v = android.widget.TextView(activity)
            v.textSize = 15f
            v.setTextColor(WHITE)
            v.setTextIsSelectable(true)
            general.addView(v)
            return v
        }
        val linkV = infoRow("Link")
        val folderV = infoRow("Save to")
        val fileLabel = dlabel(if (isGroup) "Files" else "File name")
        general.addView(fileLabel)
        val fileV = android.widget.TextView(activity)
        fileV.textSize = 15f
        fileV.setTextColor(WHITE)
        fileV.setTextIsSelectable(true)
        general.addView(fileV)
        val totalV = infoRow("Size")
        val avgV = infoRow("Average speed")
        val serverV = infoRow("Server")
        val addedV = infoRow("Added")

        // The buttons come first; the settings sit in sections that open and close.
        val btnBox = android.widget.LinearLayout(activity)
        btnBox.orientation = android.widget.LinearLayout.VERTICAL
        general.addView(btnBox)
        val connSec = Sec(activity, "Connections and speed", true)
        general.addView(connSec.root)
        val csSec = Sec(activity, "Checksum", false)
        general.addView(csSec.root)
        val finSec = Sec(activity, "When this download finishes", false)
        general.addView(finSec.root)
        val mirSec = Sec(activity, "Mirror links", false)
        general.addView(mirSec.root)
        val mirList = android.widget.LinearLayout(activity)
        mirList.orientation = android.widget.LinearLayout.VERTICAL
        mirSec.body.addView(mirList)
        val mirHelp = android.widget.TextView(activity)
        mirHelp.setTextColor(muted())
        mirHelp.textSize = 12f
        mirHelp.setPadding(0, dp(activity, 6), 0, dp(activity, 2))
        mirHelp.text = "Backup links for the same file. If the main link fails, the next one is used and the download carries on."
        mirSec.body.addView(mirHelp)
        val mirField = input(activity, "", "Paste a mirror link (https://...)")
        mirField.setSingleLine(true)
        mirSec.body.addView(mirField)
        val mirAddB = button(activity, "Add mirror", K_PRIMARY, "add")
        mirSec.body.addView(mirAddB)
        val mirMsg = android.widget.TextView(activity)
        mirMsg.textSize = 13f
        mirMsg.setPadding(0, dp(activity, 6), 0, 0)
        mirMsg.visibility = android.view.View.GONE
        mirSec.body.addView(mirMsg)
        var mirSig = ""
        fun renderMirrors(it0: DirectItem) {
            val rows = ArrayList<Pair<String, String>>()
            rows.add(Pair(it0.url, "use"))
            for (mu in it0.mirrors) rows.add(Pair(mu, "backup"))
            for (mu in it0.mirrorFailed) rows.add(Pair(mu, "failed"))
            val sig = rows.joinToString("|") { it.second + it.first }
            if (sig == mirSig) return
            mirSig = sig
            mirList.removeAllViews()
            for (r in rows) {
                val row = android.widget.LinearLayout(activity)
                row.orientation = android.widget.LinearLayout.HORIZONTAL
                row.gravity = android.view.Gravity.CENTER_VERTICAL
                row.setPadding(0, dp(activity, 4), 0, dp(activity, 4))
                val col = android.widget.LinearLayout(activity)
                col.orientation = android.widget.LinearLayout.VERTICAL
                val host = try { java.net.URL(r.first).host ?: r.first } catch (e: Exception) { r.first }
                val t1 = android.widget.TextView(activity)
                t1.text = host
                t1.setTextColor(WHITE)
                t1.textSize = 14f
                t1.maxLines = 1
                t1.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                col.addView(t1)
                val t2 = android.widget.TextView(activity)
                t2.textSize = 12f
                when (r.second) {
                    "use" -> { t2.text = "main \u2013 in use"; t2.setTextColor(0xFF4CAF50.toInt()) }
                    "backup" -> { t2.text = "backup"; t2.setTextColor(muted()) }
                    else -> { t2.text = "backup \u2013 failed"; t2.setTextColor(0xFFE53935.toInt()) }
                }
                col.addView(t2)
                row.addView(col, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                if (r.second != "use") {
                    val x = android.widget.TextView(activity)
                    x.text = "\u2715"
                    x.setTextColor(muted())
                    x.textSize = 18f
                    x.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6))
                    val xp = android.graphics.drawable.GradientDrawable()
                    xp.setColor(android.graphics.Color.parseColor("#4FC3F7"))
                    xp.cornerRadius = dp(activity, 8).toFloat()
                    val xs = android.graphics.drawable.StateListDrawable()
                    xs.addState(intArrayOf(android.R.attr.state_pressed), xp)
                    xs.addState(intArrayOf(), android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                    x.background = xs
                    x.isClickable = true
                    x.setOnClickListener {
                        Thread { DirectDownloadManager.removeMirror(it0.id, r.first) }.start()
                    }
                    row.addView(x)
                }
                mirList.addView(row)
            }
        }
        mirAddB.setOnClickListener {
            val link = mirField.text.toString().trim()
            if (link.isEmpty()) return@setOnClickListener
            setEnabledLook(mirAddB, false)
            mirMsg.setTextColor(muted())
            mirMsg.text = "Checking the link..."
            mirMsg.visibility = android.view.View.VISIBLE
            Thread {
                val why = DirectDownloadManager.addMirror(first.id, link)
                activity.runOnUiThread {
                    setEnabledLook(mirAddB, true)
                    if (why == null) {
                        mirField.setText("")
                        mirMsg.setTextColor(0xFF4CAF50.toInt())
                        mirMsg.text = "\u2713 Added"
                    } else {
                        mirMsg.setTextColor(0xFFE53935.toInt())
                        mirMsg.text = why
                    }
                }
            }.start()
        }
        if (isGroup || first.zipEntry) mirSec.root.visibility = android.view.View.GONE

        connSec.body.addView(dlabel("Priority (higher priority downloads start first)"))
        val prioRow = android.widget.LinearLayout(activity)
        prioRow.orientation = android.widget.LinearLayout.HORIZONTAL
        val prioValues = intArrayOf(2, 1, 0)
        val prioIcons = arrayOf("up", "priority", "down")
        val prioButtons = ArrayList<android.widget.TextView>()
        for (i in 0..2) {
            val b = button(activity, priorityName(prioValues[i]), K_SECONDARY, prioIcons[i], 16)
            b.setPadding(dp(activity, 6), 0, dp(activity, 6), 0)
            b.setSingleLine(true)
            b.textSize = 14f
            b.setOnClickListener {
                if (isGroup) { for (m in gMembers()) DirectDownloadManager.setPriority(m.id, prioValues[i]) }
                else DirectDownloadManager.setPriority(id, prioValues[i])
            }
            val lp = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (i > 0) lp.leftMargin = dp(activity, 8)
            prioRow.addView(b, lp)
            prioButtons.add(b)
        }
        connSec.body.addView(prioRow)
        var lastPrio = -1

        connSec.body.addView(dlabel("Connections for this download"))
        val chooser = ConnChooser(activity, first.unlimited, first.customConn, "This download: ") { u, n ->
            if (isGroup) {
                for (m in gMembers()) DirectDownloadManager.setConnections(m.id, u, n)
                toast(activity, "Applied to all files of this ZIP")
            } else if (DirectDownloadManager.setConnections(id, u, n)) {
                val fin = DirectDownloadManager.find(id)?.status == DirectStatus.COMPLETED
                toast(activity, if (fin) "Saved. It is used if you download this again" else "Applied to this download now")
            } else {
                toast(activity, "That download no longer exists")
            }
        }
        connSec.body.addView(chooser.root)

        connSec.body.addView(dlabel("Speed limit for this download"))
        val speedChooser = SpeedChooser(activity, first.speedLimitKBps, "This download: ") { k ->
            if (isGroup) {
                for (m in gMembers()) DirectDownloadManager.setSpeedLimit(m.id, k)
                toast(activity, "Applied to all files of this ZIP")
            } else if (DirectDownloadManager.setSpeedLimit(id, k)) {
                toast(activity, "Applied to this download now")
            } else {
                toast(activity, "That download no longer exists")
            }
        }
        connSec.body.addView(speedChooser.root)

        // ---- Checksum (single downloads only)
        val csBox = android.widget.LinearLayout(activity)
        csBox.orientation = android.widget.LinearLayout.VERTICAL
        val csGroup = android.widget.RadioGroup(activity)
        csGroup.orientation = android.widget.RadioGroup.HORIZONTAL
        val csNames = arrayOf("MD5", "SHA-1", "SHA-256")
        val csBtns = ArrayList<android.widget.RadioButton>()
        for (nm in csNames) {
            val rb = android.widget.RadioButton(activity)
            rb.id = android.view.View.generateViewId()
            rb.text = nm
            tint(rb)
            csGroup.addView(rb)
            csBtns.add(rb)
            if (first.checksumAlgo == nm || (first.checksumAlgo.isEmpty() && nm == "SHA-256")) rb.isChecked = true
        }
        csBox.addView(csGroup)
        val csHelp = android.widget.TextView(activity)
        csHelp.setTextColor(muted())
        csHelp.textSize = 12f
        csHelp.text = "Expected value (paste it from the website)"
        csBox.addView(csHelp)
        val csField = input(activity, first.checksumExpected, "Value to compare with")
        csField.setSingleLine(true)
        csBox.addView(csField)
        val csAuto = android.widget.CheckBox(activity)
        csAuto.text = "Check it when the download finishes"
        csAuto.isChecked = first.checksumAuto
        tint(csAuto)
        csBox.addView(csAuto)
        val csSaveB = button(activity, "Save", K_SECONDARY, "save")
        val csRunB = button(activity, "Check now", K_PRIMARY, "check")
        csBox.addView(twoButtons(activity, csSaveB, csRunB))
        val csResult = android.widget.TextView(activity)
        csResult.textSize = 14f
        csResult.setTypeface(csResult.typeface, android.graphics.Typeface.BOLD)
        csResult.setPadding(0, dp(activity, 8), 0, 0)
        csResult.visibility = android.view.View.GONE
        csBox.addView(csResult)
        csSec.body.addView(csBox)
        if (isGroup) csSec.root.visibility = android.view.View.GONE
        fun csPickedAlgo(): String {
            for (i in csBtns.indices) if (csBtns[i].isChecked) return csNames[i]
            return "SHA-256"
        }
        csSaveB.setOnClickListener {
            val why = DirectDownloadManager.setChecksum(id, csPickedAlgo(), csField.text.toString(), csAuto.isChecked)
            toast(activity, why ?: "Checksum saved")
        }
        csRunB.setOnClickListener {
            var why = DirectDownloadManager.setChecksum(id, csPickedAlgo(), csField.text.toString(), csAuto.isChecked)
            if (why == null) why = DirectDownloadManager.runChecksum(id)
            if (why != null) toast(activity, why)
        }

        // ---- When it finishes (single downloads only)
        val finBox = android.widget.LinearLayout(activity)
        finBox.orientation = android.widget.LinearLayout.VERTICAL
        val fNotify = android.widget.CheckBox(activity)
        fNotify.text = "Show a notification"
        fNotify.isChecked = first.finNotify
        tint(fNotify)
        finBox.addView(fNotify)
        val fOpen = android.widget.CheckBox(activity)
        fOpen.text = "Open the file"
        fOpen.isChecked = first.finOpen
        tint(fOpen)
        finBox.addView(fOpen)
        val fUnzip = android.widget.CheckBox(activity)
        fUnzip.text = "Unzip it here (ZIP files)"
        fUnzip.isChecked = first.finUnzip
        tint(fUnzip)
        finBox.addView(fUnzip)
        val fDel = android.widget.CheckBox(activity)
        fDel.text = "Delete the .zip after unzipping"
        fDel.isChecked = first.finDelZip
        tint(fDel)
        finBox.addView(fDel)
        fDel.isEnabled = fUnzip.isChecked
        fUnzip.setOnCheckedChangeListener { _, on ->
            fDel.isEnabled = on
            if (!on) fDel.isChecked = false
        }
        val finHelp = android.widget.TextView(activity)
        finHelp.setTextColor(muted())
        finHelp.textSize = 11f
        finHelp.setPadding(0, dp(activity, 4), 0, 0)
        finHelp.text = "Unzipped into a folder next to the file, named like the ZIP. Android may not let an app open a file while it is in the background; then the notification opens it when you tap it."
        finBox.addView(finHelp)
        val finOk = button(activity, "Confirm selection", K_SECONDARY, "check")
        val finLp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        finLp.topMargin = dp(activity, 8)
        finBox.addView(finOk, finLp)
        val finResultV = android.widget.TextView(activity)
        finResultV.setTextColor(AMBER)
        finResultV.textSize = 13f
        finResultV.setPadding(0, dp(activity, 8), 0, 0)
        finResultV.visibility = android.view.View.GONE
        finBox.addView(finResultV)
        finSec.body.addView(finBox)
        if (first.zipEntry && !isGroup) finSec.root.visibility = android.view.View.GONE
        if (isGroup) {
            // A ZIP card: its files are already unpacked, so only the notification (one, when all are done) applies.
            fOpen.visibility = android.view.View.GONE
            fUnzip.visibility = android.view.View.GONE
            fDel.visibility = android.view.View.GONE
            finHelp.text = "You get one notification when all the files of this ZIP are finished."
        }
        finOk.setOnClickListener {
            if (isGroup) {
                for (m in gMembers()) DirectDownloadManager.setFinish(m.id, fNotify.isChecked, false, false, false)
                toast(activity, "Saved. It applies to all files of this ZIP")
            } else if (DirectDownloadManager.setFinish(id, fNotify.isChecked, fOpen.isChecked, fUnzip.isChecked, fDel.isChecked)) {
                toast(activity, "Saved. It is used when this download finishes")
            } else {
                toast(activity, "That download no longer exists")
            }
        }

        val streamParts = streamSwitchBox(activity, first.stream)
        val streamCb = streamParts.second
        val streamHelp = streamParts.third
        val sblp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        sblp.topMargin = dp(activity, 14)
        connSec.body.addView(streamParts.first, sblp)
        if (isGroup) streamParts.first.visibility = android.view.View.GONE
        var streamSyncing = false
        streamCb.setOnCheckedChangeListener { _, checked ->
            if (streamSyncing) return@setOnCheckedChangeListener
            val cur = DirectDownloadManager.find(id)
            if (cur != null && cur.stream != checked) {
                if (!DirectDownloadManager.setStream(id, checked)) {
                    streamSyncing = true
                    streamCb.isChecked = false
                    streamSyncing = false
                    toast(activity, "This server doesn't support range requests, so streaming isn't possible")
                } else {
                    toast(activity, if (checked) "Now downloading in order" else "Back to the normal download")
                }
            }
        }
        val streamB = button(activity, "Stream", K_TEAL, "stream")
        val streamBlp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        streamBlp.topMargin = dp(activity, 12)
        btnBox.addView(streamB, streamBlp)
        streamB.setOnClickListener { playStream(activity, id) }

        val pauseB = button(activity, "Pause", K_SECONDARY, "pause")
        val resumeB = button(activity, "Resume", K_SECONDARY, "play")
        val retryB = button(activity, "Retry", K_SECONDARY, "refresh")
        val cancelB = button(activity, "Cancel", K_SECONDARY, "selectnone")
        val deleteB = button(activity, "Delete", K_DANGER, "trashred")
        val openB = button(activity, "Open file", K_PRIMARY, "folder")
        val copyB = button(activity, "Copy link", K_SECONDARY, "copy")
        val shareB = button(activity, "Share link", K_SECONDARY, "share")
        btnBox.addView(twoButtons(activity, pauseB, resumeB))
        btnBox.addView(twoButtons(activity, retryB, cancelB))
        val refreshB = button(activity, "Refresh link", K_SECONDARY, "directlink")
        val refreshLp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        refreshLp.topMargin = dp(activity, 10)
        btnBox.addView(refreshB, refreshLp)
        refreshB.setOnClickListener { askRefreshLink(activity, id, if (isGroup) first.zipGroup else "") }
        btnBox.addView(twoButtons(activity, openB, copyB))
        val copyNameB = button(activity, "Copy name", K_SECONDARY, "copy")
        btnBox.addView(twoButtons(activity, shareB, copyNameB))
        val infoB = button(activity, "Media info", K_MEDIA, "mediainfo", 24)
        val infoLp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        infoLp.topMargin = dp(activity, 10)
        btnBox.addView(infoB, infoLp)
        infoB.setOnClickListener {
            val cur = DirectDownloadManager.find(id) ?: return@setOnClickListener
            if (cur.status != DirectStatus.COMPLETED) {
                toast(activity, "The file is not finished yet")
                return@setOnClickListener
            }
            showMediaInfo(activity, File(cur.folder, cur.fileName))
        }
        val dlp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        dlp.topMargin = dp(activity, 10)
        general.addView(deleteB, dlp)

        barPause.setOnClickListener {
            val resuming = barPauseIcon.kind == "play"
            val ids = if (isGroup) gMembers().map { it.id } else listOf(id)
            for (x in ids) { if (resuming) DirectDownloadManager.resume(x) else DirectDownloadManager.pause(x) }
        }
        barDelete.setOnClickListener {
            if (isGroup) confirmRemoveMany(activity, gMembers().map { it.id }) { dlg.dismiss() }
            else confirmRemove(activity, id) { dlg.dismiss() }
        }
        pauseB.setOnClickListener { if (isGroup) { for (m in gMembers()) DirectDownloadManager.pause(m.id) } else DirectDownloadManager.pause(id) }
        resumeB.setOnClickListener { if (isGroup) { for (m in gMembers()) DirectDownloadManager.resume(m.id) } else DirectDownloadManager.resume(id) }
        retryB.setOnClickListener { if (isGroup) { for (m in gMembers()) DirectDownloadManager.retry(m.id) } else DirectDownloadManager.retry(id) }
        cancelB.setOnClickListener { if (isGroup) confirmCancelMany(activity, gMembers().map { it.id }) else confirmCancel(activity, id) }
        deleteB.setOnClickListener {
            if (isGroup) confirmRemoveMany(activity, gMembers().map { it.id }) { dlg.dismiss() }
            else confirmRemove(activity, id) { dlg.dismiss() }
        }
        shareB.setOnClickListener {
            val cur = DirectDownloadManager.find(id) ?: return@setOnClickListener
            shareLinks(activity, listOf(cur.url))
        }
        copyNameB.setOnClickListener {
            val cur = DirectDownloadManager.find(id) ?: return@setOnClickListener
            val nm = if (isGroup) zipGroupTitle(cur.url) else cur.fileName
            try {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("name", nm))
                toast(activity, "Name copied")
            } catch (e: Exception) {
                toast(activity, "Could not copy the name")
            }
        }
        copyB.setOnClickListener {
            val cur = DirectDownloadManager.find(id) ?: return@setOnClickListener
            try {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("link", cur.url))
                toast(activity, "Link copied")
            } catch (e: Exception) {
                toast(activity, "Could not copy the link")
            }
        }
        openB.setOnClickListener {
            val cur = DirectDownloadManager.find(id) ?: return@setOnClickListener
            val f = File(cur.folder, cur.fileName)
            if (cur.status != DirectStatus.COMPLETED || !f.exists()) {
                toast(activity, "The file is not finished yet")
                return@setOnClickListener
            }
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(activity, activity.packageName + ".provider", f)
                val ext = cur.fileName.substringAfterLast('.', "").lowercase()
                val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                val view = android.content.Intent(android.content.Intent.ACTION_VIEW)
                view.setDataAndType(uri, mime)
                view.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                activity.startActivity(android.content.Intent.createChooser(view, "Open with"))
            } catch (e: Exception) {
                toast(activity, "Could not open the file. It is saved in " + cur.folder)
            }
        }

        // ---- Files, Peers, Trackers, Web Seeds, Statistics: plain text panes
        val filesV = textIn(panes[1], 15f, WHITE, false)
        val zipBox = android.widget.LinearLayout(activity)
        zipBox.orientation = android.widget.LinearLayout.VERTICAL
        panes[1].addView(zipBox, 0)
        // Progress bar of the single file (the ZIP files have their own bars inside zipBox).
        val filesBarV = DirectProgressView(activity)
        val fbLp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        fbLp.bottomMargin = dp(activity, 8)
        panes[1].addView(filesBarV, 1, fbLp)
        val filesOpenB = button(activity, "Open with", K_PRIMARY, "folder")
        val fob = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        fob.topMargin = dp(activity, 12)
        panes[1].addView(filesOpenB, fob)
        filesOpenB.setOnClickListener { openB.performClick() }
        val filesZipTxt = "Choose files inside the ZIP"
        val filesZipB = button(activity, filesZipTxt, K_TEAL, "files")
        val fzb = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        fzb.topMargin = dp(activity, 12)
        panes[1].addView(filesZipB, fzb)
        filesZipB.visibility = android.view.View.GONE
        filesZipB.setOnClickListener {
            val cur = DirectDownloadManager.find(id) ?: return@setOnClickListener
            chooseZipFilesFor(activity, cur, filesZipB, filesZipTxt)
        }
        val peersV = textIn(panes[2], 15f, WHITE, false)
        val trackersV = textIn(panes[3], 15f, WHITE, false)
        val sourcesV = textIn(panes[4], 15f, WHITE, false)
        val statsV = textIn(panes[7], 15f, WHITE, false)

        // ---- Swarm
        val swarm = panes[5]
        val availV = textIn(swarm, 17f, WHITE, true)
        val healthV = textIn(swarm, 19f, WHITE, true)
        healthV.setPadding(0, dp(activity, 8), 0, 0)
        val scoreV = textIn(swarm, 19f, WHITE, true)
        val answeredV = textIn(swarm, 14f, WHITE, false)
        answeredV.setPadding(0, dp(activity, 8), 0, dp(activity, 10))
        val barTitle = textIn(swarm, 17f, WHITE, false)
        barTitle.text = "Graph:"
        val healthBarV = textIn(swarm, 17f, WHITE, false)
        val graphTitle = textIn(swarm, 15f, WHITE, true)
        graphTitle.setPadding(0, dp(activity, 12), 0, 0)
        graphTitle.text = "Speed (last 2 minutes):"
        val graph = DirectGraphView(activity)
        swarm.addView(graph, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        val guideV = textIn(swarm, 13f, muted(), false)
        guideV.setPadding(0, dp(activity, 10), 0, 0)
        guideV.text = "Guide:\nExcellent: 90-100   Healthy: 70-89   Weak: 40-69   Critical: 0-39\n\n" +
            "A direct download has no seeds or peers. The score is worked out from this download: " +
            "how many connections the server answered (50 points), how few were dropped (25 points) and how steady " +
            "the speed is (25 points). Availability is 1.00 copies because one server holds the whole file."

        // ---- Pieces
        val pieces = panes[6]
        val legendRow = android.widget.LinearLayout(activity)
        legendRow.orientation = android.widget.LinearLayout.HORIZONTAL
        legendRow.gravity = android.view.Gravity.CENTER_VERTICAL
        fun legendItem(color: String, label: String, last: Boolean) {
            val sw = android.view.View(activity)
            sw.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor(color))
                setStroke(dp(activity, 1), Color.parseColor("#7F8FA8"))
            }
            val swlp = android.widget.LinearLayout.LayoutParams(dp(activity, 14), dp(activity, 14))
            legendRow.addView(sw, swlp)
            val tv = android.widget.TextView(activity)
            tv.text = label
            tv.textSize = 14f
            tv.setTextColor(WHITE)
            tv.setSingleLine(true)
            val tlp2 = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            tlp2.leftMargin = dp(activity, 6)
            tlp2.rightMargin = dp(activity, if (last) 0 else 16)
            legendRow.addView(tv, tlp2)
        }
        legendItem("#42A5F5", "Have", false)
        legendItem("#4CD964", "Downloading now", false)
        legendItem("#6B7686", "Missing", true)
        pieces.addView(legendRow)
        val piecesView = DirectPiecesView(activity)
        val pvlp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        pvlp.topMargin = dp(activity, 8)
        pieces.addView(piecesView, pvlp)
        val piecesCount = textIn(pieces, 14f, WHITE, false)
        piecesCount.setPadding(0, dp(activity, 10), 0, 0)

        // ---- Comment
        val comment = panes[8]
        val commentHint = textIn(comment, 14f, muted(), false)
        commentHint.text = "Your own note about this download. It is saved with it."
        val commentEt = android.widget.EditText(activity)
        commentEt.setText(first.comment)
        commentEt.setTextColor(WHITE)
        commentEt.setHintTextColor(muted())
        commentEt.hint = "Write a note..."
        commentEt.textSize = 15f
        commentEt.minLines = 4
        commentEt.gravity = android.view.Gravity.TOP
        commentEt.background = fieldBg(activity)
        commentEt.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
        val celp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        celp.topMargin = dp(activity, 8)
        comment.addView(commentEt, celp)
        val saveNote = button(activity, "Save note", K_PRIMARY, "save")
        val snlp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        snlp.topMargin = dp(activity, 10)
        comment.addView(saveNote, snlp)
        saveNote.setOnClickListener {
            DirectDownloadManager.setComment(id, commentEt.text.toString())
            toast(activity, "Note saved")
        }

        val df = java.text.DateFormat.getDateTimeInstance()

        /** The same 18-cell health bar the torrent Swarm tab shows. */
        fun colorBar(filled: Int, label: String): CharSequence {
            val full = "\u2588".repeat(filled) + "\u2591".repeat(18 - filled)
            val sp = android.text.SpannableString(full)
            val on = Color.parseColor(when (label) { "Critical" -> "#FF5252"; "Weak" -> "#FFA726"; "Healthy" -> "#C0CA33"; else -> "#4CD964" })
            val off = Color.parseColor("#3A4150")
            for (i in full.indices) sp.setSpan(android.text.style.ForegroundColorSpan(if (i < filled) on else off), i, i + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return sp
        }

        fun healthColor(label: String): Int = Color.parseColor(
            when (label) {
                "Critical" -> "#FF5252"
                "Weak" -> "#FFC107"
                "Healthy" -> "#26C6DA"
                else -> "#4CD964"
            }
        )

        // ---- Files tab of a ZIP download: every file of the ZIP with a tick, and Apply.
        val filesBar = android.widget.LinearLayout(activity)
        filesBar.orientation = android.widget.LinearLayout.VERTICAL
        filesBar.setBackgroundColor(blend(t.page, Color.WHITE, 0.10f))
        filesBar.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 12))
        filesBar.visibility = android.view.View.GONE
        val zipCountV = android.widget.TextView(activity)
        zipCountV.textSize = 14f
        zipCountV.setTextColor(WHITE)
        zipCountV.setTypeface(zipCountV.typeface, android.graphics.Typeface.BOLD)
        filesBar.addView(zipCountV)
        val zipSelRow = android.widget.LinearLayout(activity)
        zipSelRow.orientation = android.widget.LinearLayout.HORIZONTAL
        val zAllB = button(activity, "Select all", K_SECONDARY, "selectall")
        val zNoneB = button(activity, "Select none", K_SECONDARY, "selectnone")
        val zl1 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        zl1.rightMargin = dp(activity, 6)
        val zl2 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        zl2.leftMargin = dp(activity, 6)
        zipSelRow.addView(zAllB, zl1)
        zipSelRow.addView(zNoneB, zl2)
        val zsr = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        zsr.topMargin = dp(activity, 6)
        filesBar.addView(zipSelRow, zsr)
        val zApplyB = button(activity, "Apply file selection", K_PRIMARY, "check")
        val zap = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        zap.topMargin = dp(activity, 8)
        filesBar.addView(zApplyB, zap)
        root.addView(filesBar)

        var zipBuiltFor = ""
        var zipEntries: List<DirectZipEntry> = emptyList()
        val zipChecks = LinkedHashMap<Long, android.widget.CheckBox>()
        val zipStatus = HashMap<Long, android.widget.TextView>()
        val zipOpenB = HashMap<Long, android.widget.TextView>()
        val zipBars = HashMap<Long, DirectProgressView>()

        fun zipUpdateCount() {
            var n = 0
            for (cb in zipChecks.values) if (cb.isChecked) n++
            zipCountV.text = n.toString() + " of " + zipChecks.size + " files ticked"
        }

        fun zipSyncChecks(group: String) {
            val have = DirectDownloadManager.zipItems(group)
            for (e in zipEntries) {
                val cb = zipChecks[e.localOffset] ?: continue
                cb.isChecked = have.containsKey(e.localOffset)
            }
            zipUpdateCount()
        }

        fun zipBuild(item: DirectItem) {
            zipBox.removeAllViews()
            zipChecks.clear()
            zipStatus.clear()
            zipOpenB.clear()
            zipBars.clear()
            zipBuiltFor = ""
            zipEntries = emptyList()
            if (!item.zipEntry) return
            val g = DirectDownloadManager.loadZipGroup(item.zipGroup)
            if (g == null) {
                zipBuiltFor = item.zipGroup
                val note = android.widget.TextView(activity)
                note.text = "This download was added before the list of the ZIP's files was saved."
                note.textSize = 14f
                note.setTextColor(muted())
                zipBox.addView(note)
                val showB = button(activity, "Show all files in this ZIP", K_TEAL, "files")
                val slp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                slp.topMargin = dp(activity, 10)
                slp.bottomMargin = dp(activity, 10)
                zipBox.addView(showB, slp)
                showB.setOnClickListener {
                    setEnabledLook(showB, false)
                    showB.text = "Reading the ZIP index..."
                    Thread {
                        var err: String? = null
                        try {
                            val l = DirectDownloadManager.listZip(item.url)
                            val gid = DirectDownloadManager.createZipGroup(item.url, l)
                            DirectDownloadManager.attachZipGroup(item.url, item.zipRemoteTotal, gid)
                        } catch (e: Exception) {
                            err = DirectDownloadManager.friendly(e)
                        }
                        activity.runOnUiThread {
                            if (!dlg.isShowing) return@runOnUiThread
                            if (err != null) {
                                toast(activity, err)
                                setEnabledLook(showB, true)
                                showB.text = "Show all files in this ZIP"
                            }
                        }
                    }.start()
                }
                return
            }
            zipEntries = g.second.entries.sortedBy { it.path.lowercase() }
            val head = android.widget.TextView(activity)
            head.text = zipEntries.size.toString() + " files in this ZIP"
            head.textSize = 16f
            head.setTextColor(Color.parseColor("#4DD0E1"))
            head.setTypeface(head.typeface, android.graphics.Typeface.BOLD)
            head.setPadding(0, 0, 0, dp(activity, 6))
            zipBox.addView(head)
            for (e in zipEntries) {
                val line = android.widget.LinearLayout(activity)
                line.orientation = android.widget.LinearLayout.HORIZONTAL
                line.gravity = android.view.Gravity.CENTER_VERTICAL
                line.setPadding(dp(activity, 6), dp(activity, 8), dp(activity, 8), dp(activity, 8))
                line.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(blend(t.page, Color.WHITE, 0.10f))
                    cornerRadius = dp(activity, 12).toFloat()
                }
                val cb = android.widget.CheckBox(activity)
                cb.buttonTintList = android.content.res.ColorStateList.valueOf(AMBER)
                cb.setOnCheckedChangeListener { _, _ -> zipUpdateCount() }
                line.addView(cb)
                val col = android.widget.LinearLayout(activity)
                col.orientation = android.widget.LinearLayout.VERTICAL
                val nm = android.widget.TextView(activity)
                nm.text = e.path
                nm.textSize = 15f
                nm.setTextColor(WHITE)
                nm.setTypeface(nm.typeface, android.graphics.Typeface.BOLD)
                nm.maxLines = 2
                nm.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                col.addView(nm)
                // Progress bar of this file (shown once the file is being downloaded).
                val bar = DirectProgressView(activity)
                bar.visibility = android.view.View.GONE
                val barLp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                barLp.topMargin = dp(activity, 6)
                barLp.bottomMargin = dp(activity, 4)
                col.addView(bar, barLp)
                zipBars[e.localOffset] = bar
                val sv = android.widget.TextView(activity)
                sv.textSize = 13f
                sv.setTextColor(muted())
                col.addView(sv)
                val ob = button(activity, "Open with", K_PRIMARY, "folder", 16)
                ob.textSize = 13f
                ob.maxLines = 1
                ob.visibility = android.view.View.GONE
                val oblp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                oblp.topMargin = dp(activity, 6)
                col.addView(ob, oblp)
                zipOpenB[e.localOffset] = ob
                line.addView(col, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val rlp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                rlp.topMargin = dp(activity, 6)
                zipBox.addView(line, rlp)
                line.isClickable = true
                line.setOnClickListener { if (cb.isEnabled) cb.toggle() }
                zipChecks[e.localOffset] = cb
                zipStatus[e.localOffset] = sv
            }
            zipBuiltFor = item.zipGroup
            zipSyncChecks(item.zipGroup)
        }

        fun zipRefresh(item: DirectItem) {
            if (!item.zipEntry) { filesBar.visibility = android.view.View.GONE; return }
            if (zipBuiltFor != item.zipGroup || (item.zipGroup.isBlank() && zipBox.childCount == 0)) {
                zipBuild(item)
            }
            if (zipEntries.isEmpty()) { filesBar.visibility = android.view.View.GONE; return }
            val have = DirectDownloadManager.zipItems(item.zipGroup)
            for (e in zipEntries) {
                val it = have[e.localOffset]
                val tv = zipStatus[e.localOffset] ?: continue
                val cb = zipChecks[e.localOffset] ?: continue
                val unp = DirectFormat.size(e.usize)
                val fileBar = zipBars[e.localOffset]
                if (it == null) {
                    tv.text = "Not downloading  -  $unp"
                    tv.setTextColor(muted())
                    cb.isEnabled = true
                    fileBar?.visibility = android.view.View.GONE
                } else {
                    val pct = if (it.total > 0L) String.format("  %.0f%%", it.downloadedBytes() * 100.0 / it.total) else ""
                    val label = if (it.status == DirectStatus.COMPLETED) "Completed" else statusLabel(it) + (if (it.status == DirectStatus.DOWNLOADING || it.status == DirectStatus.PAUSED) pct else "")
                    val doneB = it.downloadedBytes()
                    val sb2 = StringBuilder(label).append("  -  ").append(unp)
                    sb2.append('\n').append(DirectFormat.size(doneB))
                    if (it.total > 0L) sb2.append(" of ").append(DirectFormat.size(it.total))
                    if (it.status == DirectStatus.DOWNLOADING) {
                        sb2.append("   ↓ ").append(DirectFormat.speed(it.speedBps))
                        if (it.etaSec > 0L) sb2.append("   ETA ").append(DirectFormat.eta(it.etaSec))
                    }
                    tv.text = sb2.toString()
                    tv.setTextColor(valueColor(label))
                    if (fileBar != null) {
                        fileBar.visibility = android.view.View.VISIBLE
                        if (it.total > 0L) {
                            val fr = (doneB.toFloat() / it.total.toFloat()).coerceIn(0f, 1f)
                            fileBar.set(fr, String.format("%.1f%%", fr * 100f))
                        } else {
                            fileBar.set(-1f, if (it.status == DirectStatus.COMPLETED) "100%" else "...")
                        }
                    }
                    cb.isEnabled = it.status != DirectStatus.COMPLETED
                    if (it.status == DirectStatus.COMPLETED && !cb.isChecked) cb.isChecked = true
                }
                val ob = zipOpenB[e.localOffset]
                if (ob != null) {
                    if (it != null && it.status == DirectStatus.COMPLETED) {
                        ob.visibility = android.view.View.VISIBLE
                        val folderNow = it.folder
                        val nameNow = it.fileName
                        ob.setOnClickListener { openFileWith(activity, folderNow, nameNow) }
                    } else {
                        ob.visibility = android.view.View.GONE
                    }
                }
            }
            zipUpdateCount()
            filesBar.visibility = if (current == 1) android.view.View.VISIBLE else android.view.View.GONE
        }

        zAllB.setOnClickListener { for (cb in zipChecks.values) if (cb.isEnabled) cb.isChecked = true }
        zNoneB.setOnClickListener { for (cb in zipChecks.values) if (cb.isEnabled) cb.isChecked = false }
        zApplyB.setOnClickListener {
            val item = DirectDownloadManager.find(id) ?: return@setOnClickListener
            val g = item.zipGroup
            val have = DirectDownloadManager.zipItems(g)
            val want = HashSet<Long>()
            var removing = 0
            for (off in zipChecks.keys.toList()) {
                val cb = zipChecks[off] ?: continue
                if (cb.isChecked) want.add(off)
                else if (have[off] != null && have[off]!!.status != DirectStatus.COMPLETED) removing++
            }
            fun go() {
                val r = DirectDownloadManager.applyZipSelection(g, want, item)
                toast(activity, if (r.first == 0 && r.second == 0) "Nothing to change" else "Added ${r.first}, removed ${r.second}")
                if (DirectDownloadManager.find(id) != null) zipSyncChecks(g)
            }
            if (removing > 0) {
                android.app.AlertDialog.Builder(activity)
                    .setTitle("Remove $removing " + (if (removing == 1) "file" else "files") + "?")
                    .setMessage("Unticked files that are not finished are stopped and removed from the downloads. Finished files stay in the folder.")
                    .setPositiveButton("Apply") { _, _ -> go() }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else go()
        }

        fun refresh() {
            val gm = gMembers()
            if (isGroup && gm.isNotEmpty() && DirectDownloadManager.find(id) == null) id = gm[0].id
            val item = DirectDownloadManager.find(id)
            if (item == null || (isGroup && gm.isEmpty())) {
                if (dlg.isShowing) dlg.dismiss()
                return
            }
            val st = if (isGroup) gStatus(gm) else item.status
            nameV.text = if (isGroup) zipGroupTitle(item.url) else item.fileName
            statusV.text = if (isGroup) gLabel(gm, st) else statusLabel(item)
            val total = if (isGroup) gm.filter { it.total > 0L }.sumOf { it.total } else item.total
            val done = if (isGroup) gm.sumOf { it.downloadedBytes() } else item.downloadedBytes()
            val gSpeed = if (isGroup) gm.filter { it.status == DirectStatus.DOWNLOADING }.sumOf { it.speedBps } else item.speedBps
            val gAvg = if (isGroup) gm.filter { it.status == DirectStatus.DOWNLOADING }.sumOf { it.avgBps } else item.avgBps
            val gEta = if (isGroup) (if (gSpeed > 0L && total > done) (total - done) / gSpeed else -1L) else item.etaSec
            val gActive = if (isGroup) gm.sumOf { it.activeConns } else item.activeConns
            if (total > 0) {
                val frac = done.toFloat() / total.toFloat()
                progress.set(frac, String.format("%.1f%%", frac * 100f))
            } else {
                progress.set(-1f, if (st == DirectStatus.COMPLETED) "100%" else "...")
            }
            sizeV.text = "Size: " + (if (total > 0) DirectFormat.size(total) else "Unknown") +
                "    Downloaded: " + DirectFormat.size(done)
            if (st == DirectStatus.DOWNLOADING) {
                speedV.text = "↓ " + DirectFormat.speed(gSpeed) + "  (average " +
                    DirectFormat.speed(gAvg) + ")    ETA " + DirectFormat.eta(gEta)
                speedV.visibility = android.view.View.VISIBLE
            } else {
                speedV.visibility = android.view.View.GONE
            }
            connV.text = if (isGroup) "Files: " + gm.size + "    Finished: " + gm.count { it.status == DirectStatus.COMPLETED }
            else "Connections: " + item.connectionLabel()
            if (if (isGroup) gm.any { it.isRunning() } else item.isRunning()) {
                activeV.text = "Active connections: " + gActive
                activeV.visibility = android.view.View.VISIBLE
            } else {
                activeV.visibility = android.view.View.GONE
            }
            if (!isGroup && item.stream && st != DirectStatus.COMPLETED && st != DirectStatus.CANCELLED) {
                readyV.text = "Ready to play: first " + DirectFormat.size(item.contiguousFrom(0L))
                readyV.visibility = android.view.View.VISIBLE
            } else {
                readyV.visibility = android.view.View.GONE
            }
            val note = item.note
            if (note.isNullOrBlank() || st == DirectStatus.COMPLETED) {
                noteV.visibility = android.view.View.GONE
            } else {
                noteV.text = note
                noteV.visibility = android.view.View.VISIBLE
            }

            when (current) {
                0 -> {
                    linkV.text = item.url
                    folderV.text = item.folder
                    fileV.text = if (isGroup) gm.size.toString() + (if (gm.size == 1) " file" else " files") + " from this ZIP  (" +
                        gm.count { it.status == DirectStatus.COMPLETED } + " finished)" else item.fileName
                    totalV.text = if (total > 0) DirectFormat.size(total) else "Unknown"
                    avgV.text = if (gAvg > 0) DirectFormat.speed(gAvg) else "-"
                    serverV.text = if (!item.probed) "Not checked yet"
                    else if (item.acceptRanges) "Accepts ranges (several connections)" else "Single connection (no range support)"
                    addedV.text = df.format(java.util.Date(if (isGroup) gm.minOf { it.createdAt } else item.createdAt))
                    val prioNow = if (isGroup) gm.maxOf { it.priority } else item.priority
                    if (prioNow != lastPrio) {
                        lastPrio = prioNow
                        for (i in 0..2) {
                            styleButton(prioButtons[i], if (prioValues[i] == prioNow) K_PRIMARY else K_SECONDARY)
                            prioButtons[i].setPadding(dp(activity, 6), 0, dp(activity, 6), 0)
                        }
                    }
                    setEnabledLook(pauseB, if (isGroup) gm.any { canPause(it.status) } else canPause(st))
                    setEnabledLook(resumeB, if (isGroup) gm.any { canResume(it.status) } else canResume(st))
                    run {
                        val canP = if (isGroup) gm.any { canPause(it.status) } else canPause(st)
                        val canR = if (isGroup) gm.any { canResume(it.status) } else canResume(st)
                        val kindNow = if (!canP && canR) "play" else "pause"
                        if (barPauseIcon.kind != kindNow) { barPauseIcon.kind = kindNow; barPauseIcon.invalidateSelf() }
                        barPause.alpha = if (canP || canR) 1f else 0.35f
                    }
                    setEnabledLook(retryB, if (isGroup) gm.any { canRetry(it.status) } else canRetry(st))
                    refreshB.visibility = if (isGroup) (if (gm.any { DirectDownloadManager.canRefreshLink(it) }) android.view.View.VISIBLE else android.view.View.GONE)
                        else if (DirectDownloadManager.canRefreshLink(item)) android.view.View.VISIBLE else android.view.View.GONE
                    val rep0 = if (isGroup) gm[0] else item
                    connSec.summary.text = rep0.connectionLabel() + " \u00B7 " + rep0.speedLimitLabel() + " \u00B7 " + priorityName(prioNow)
                    val fparts = ArrayList<String>()
                    if (rep0.finNotify) fparts.add("Notification")
                    if (!isGroup && rep0.finOpen) fparts.add("Open")
                    if (!isGroup && rep0.finUnzip) fparts.add("Unzip")
                    finSec.summary.text = if (fparts.isEmpty()) "Nothing" else fparts.joinToString(" \u00B7 ")
                    if (!isGroup) csSec.summary.text = DirectDownloadManager.checksumText(item)
                    if (!isGroup && !item.zipEntry) {
                        renderMirrors(item)
                        mirSec.summary.text = if (item.mirrors.isEmpty() && item.mirrorFailed.isEmpty()) "None" else (item.mirrors.size + item.mirrorFailed.size).toString() + " backup"
                        mirSec.root.visibility = if (DirectDownloadManager.canMirror(item)) android.view.View.VISIBLE else android.view.View.GONE
                    }
                    if (!isGroup) {
                        finResultV.text = item.finResult
                        finResultV.visibility = if (item.finResult.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
                        setEnabledLook(csRunB, st == DirectStatus.COMPLETED && item.checksumState != "RUNNING")
                        when (item.checksumState) {
                            "OK" -> { csResult.setTextColor(Color.parseColor("#66BB6A")); csResult.text = "\u2713 Match - the file is intact" }
                            "BAD" -> { csResult.setTextColor(Color.parseColor("#FF5252")); csResult.text = "\u2717 Does not match - the file may be damaged\nCalculated: " + item.checksumCalc }
                            "CALC" -> { csResult.setTextColor(AMBER); csResult.text = item.checksumAlgo + ": " + item.checksumCalc }
                            "RUNNING" -> { csResult.setTextColor(AMBER); csResult.text = "Checking..." }
                            else -> csResult.text = ""
                        }
                        csResult.visibility = if (item.checksumState.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
                    }
                    setEnabledLook(cancelB, if (isGroup) gm.any { canCancel(it.status) } else canCancel(st))
                    setEnabledLook(openB, !isGroup && st == DirectStatus.COMPLETED)
                    setEnabledLook(infoB, !isGroup && st == DirectStatus.COMPLETED)
                    if (isGroup) { openB.visibility = android.view.View.GONE; infoB.visibility = android.view.View.GONE }
                    val canS = DirectDownloadManager.canStream(item)
                    streamSyncing = true
                    if (streamCb.isChecked != item.stream) streamCb.isChecked = item.stream
                    streamSyncing = false
                    streamCb.isEnabled = canS && st != DirectStatus.COMPLETED && st != DirectStatus.CANCELLED
                    streamHelp.text = if (canS) STREAM_HELP else STREAM_NO_RANGES
                    streamB.visibility = if (!isGroup && item.stream && st != DirectStatus.FAILED && st != DirectStatus.CANCELLED) android.view.View.VISIBLE else android.view.View.GONE
                }
                1 -> {
                    filesV.text = colorize(filesText(item))
                    filesV.visibility = if (item.zipEntry) android.view.View.GONE else android.view.View.VISIBLE
                    filesBarV.visibility = if (item.zipEntry) android.view.View.GONE else android.view.View.VISIBLE
                    if (!item.zipEntry) {
                        val tt = item.total
                        val dd = item.downloadedBytes()
                        if (tt > 0L) {
                            val fr = (dd.toFloat() / tt.toFloat()).coerceIn(0f, 1f)
                            filesBarV.set(fr, String.format("%.1f%%", fr * 100f))
                        } else filesBarV.set(-1f, if (st == DirectStatus.COMPLETED) "100%" else "...")
                    }
                    setEnabledLook(filesOpenB, st == DirectStatus.COMPLETED)
                    filesZipB.visibility = if (DirectDownloadManager.canSwitchToZipFiles(item)) android.view.View.VISIBLE else android.view.View.GONE
                    zipRefresh(item)
                }
                2 -> peersV.text = colorize(if (isGroup) peersTextGroup(gm) else peersText(item))
                3 -> trackersV.text = colorize(serverText(item))
                4 -> sourcesV.text = colorize(sourcesText(item))
                5 -> {
                    availV.text = "Availability: " + DirectInfo.availability(item)
                    var h = DirectInfo.health(item)
                    if (isGroup) {
                        // Worst file decides the label and score; the counts are added up.
                        val hs = gm.mapNotNull { DirectInfo.health(it) }
                        val worst = hs.minByOrNull { it.score }
                        h = if (worst == null) null else DirectHealth(worst.score, worst.label, hs.sumOf { it.attempts }, hs.sumOf { it.answered }, hs.sumOf { it.dropped })
                    }
                    if (h == null) {
                        healthV.text = "Health: no data yet"
                        healthV.setTextColor(muted())
                        scoreV.text = "Score: -"
                        scoreV.setTextColor(muted())
                        answeredV.text = "Start the download to measure it."
                        healthBarV.text = colorBar(0, "")
                    } else {
                        healthBarV.text = colorBar(when (h.label) { "Critical" -> 2; "Weak" -> 6; "Healthy" -> 12; else -> 18 }, h.label)
                        healthV.text = "Health: " + h.label
                        healthV.setTextColor(healthColor(h.label))
                        scoreV.text = "Score: " + h.score + " / 100"
                        scoreV.setTextColor(healthColor(h.label))
                        answeredV.text = "Connections that answered: " + h.answered + " of " + h.attempts +
                            "\nDropped connections: " + h.dropped
                    }
                    graph.set(if (isGroup) groupSamples(gm) else item.sampleList())
                }
                6 -> {
                    val m = DirectInfo.pieceMap(item, 250)
                    piecesView.set(m)
                    if (m == null) {
                        piecesCount.text = "The size of the file is not known yet."
                    } else {
                        var have = 0
                        var down = 0
                        var miss = 0
                        for (x in m) { if (x == 2) have++ else if (x == 1) down++ else miss++ }
                        val block = (item.total + m.size - 1L) / m.size
                        piecesCount.text = "Blocks: " + m.size + " (each about " + DirectFormat.size(block) + ")\n" +
                            "Have: " + have + "   Downloading: " + down + "   Missing: " + miss
                    }
                }
                7 -> statsV.text = colorize(if (isGroup) statsTextGroup(gm, st) else statsText(item))
            }
        }

        fun selectTab(i: Int) {
            current = i
            for (j in panes.indices) {
                panes[j].visibility = if (j == i) android.view.View.VISIBLE else android.view.View.GONE
                styleChip(tabButtons[j], j == i)
            }
            if (i != 1) filesBar.visibility = android.view.View.GONE
            refresh()
        }

        // Tab chips: a grid, all tabs visible.
        for (i in TAB_NAMES.indices) {
            val b = android.widget.TextView(activity)
            b.text = TAB_NAMES[i]
            b.textSize = 13f
            b.gravity = android.view.Gravity.CENTER
            b.maxLines = 1
            b.setPadding(dp(activity, 6), dp(activity, 9), dp(activity, 8), dp(activity, 9))
            TabIcons.apply(b, TAB_ICONS[i], 15, 5)
            styleChip(b, i == 0)
            val blp = android.widget.GridLayout.LayoutParams(android.widget.GridLayout.spec(i / 3), android.widget.GridLayout.spec(i % 3, 1f))
            blp.width = 0
            blp.setMargins(dp(activity, 3), dp(activity, 3), dp(activity, 3), dp(activity, 3))
            chipRow.addView(b, blp)
            b.setOnClickListener { selectTab(i) }
            tabButtons.add(b)
        }

        val listener: () -> Unit = { refresh() }
        dlg.setOnDismissListener { DirectDownloadManager.removeListener(listener) }
        dlg.setContentView(root)
        if (openTab > 0 && openTab < panes.size) selectTab(openTab) else refresh()
        DirectDownloadManager.addListener(listener)
        dlg.show()
        dlg.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
    }

    // ------------------------------ Choose files ---------------------------

    private class PickRow(val url: String, var name: String, var size: Long, var priority: Int, var checked: Boolean) {
        /** Set when this row is a file inside a ZIP. */
        var zip: DirectZipEntry? = null
    }

    /**
     * The screen between "Download" and the queue. It lists what will be
     * downloaded - the one file for a normal link, or the files found on a
     * web page - with a tick box and a priority for each.
     */
    private fun showPicker(
        activity: android.app.Activity,
        url: String,
        probe: DirectProbe?,
        typedName: String,
        folder: String,
        unlimited: Boolean,
        custom: Int,
        stream: Boolean,
        onDone: () -> Unit
    ) {
        val t = theme()
        val good = if (probe != null && probe.error == null) probe else null
        val pageMode = good != null && good.isPage
        val dlg = fullScreenDialog(activity)

        val root = android.widget.LinearLayout(activity)
        root.orientation = android.widget.LinearLayout.VERTICAL
        root.setBackgroundColor(t.page)
        root.addView(topBar(activity, "Choose files") { dlg.dismiss() })

        val info = android.widget.TextView(activity)
        info.textSize = 13f
        info.setTextColor(muted())
        info.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 4))
        info.text = url
        root.addView(info)

        // A ZIP link that supports ranges can be opened: its files are listed and only the ticked ones are downloaded.
        val zipCapable = good != null && !pageMode && good.acceptRanges && good.size > 0L &&
            (good.fileName.lowercase().endsWith(".zip") || good.contentType.lowercase().contains("zip"))
        val zipB = button(activity, "Choose files inside the ZIP", K_TEAL, "files")
        val zlp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        zlp.leftMargin = dp(activity, 16)
        zlp.rightMargin = dp(activity, 16)
        zlp.topMargin = dp(activity, 4)
        zlp.bottomMargin = dp(activity, 4)
        zipB.visibility = if (zipCapable) android.view.View.VISIBLE else android.view.View.GONE
        root.addView(zipB, zlp)

        val selRow = android.widget.LinearLayout(activity)
        selRow.orientation = android.widget.LinearLayout.HORIZONTAL
        selRow.setPadding(dp(activity, 16), dp(activity, 4), dp(activity, 16), dp(activity, 6))
        val allB = button(activity, "Select all", K_SECONDARY, "selectall")
        val noneB = button(activity, "Select none", K_SECONDARY, "selectnone")
        val l1 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        l1.rightMargin = dp(activity, 6)
        val l2 = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        l2.leftMargin = dp(activity, 6)
        selRow.addView(allB, l1)
        selRow.addView(noneB, l2)
        root.addView(selRow)

        val scroll = android.widget.ScrollView(activity)
        val list = android.widget.LinearLayout(activity)
        list.orientation = android.widget.LinearLayout.VERTICAL
        list.setPadding(dp(activity, 12), dp(activity, 4), dp(activity, 12), dp(activity, 12))
        scroll.addView(list)
        root.addView(scroll, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val footer = android.widget.LinearLayout(activity)
        footer.orientation = android.widget.LinearLayout.VERTICAL
        footer.setBackgroundColor(blend(t.page, Color.WHITE, 0.10f))
        footer.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 12))
        val countV = android.widget.TextView(activity)
        countV.textSize = 14f
        countV.setTextColor(WHITE)
        countV.setTypeface(countV.typeface, android.graphics.Typeface.BOLD)
        footer.addView(countV)
        val hintV = android.widget.TextView(activity)
        hintV.textSize = 12f
        hintV.setTextColor(muted())
        hintV.text = "Tap Normal / High / Low to change a file's priority."
        footer.addView(hintV)
        val goB = button(activity, "Download selected", K_PRIMARY, "directlink")
        val glp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        glp.topMargin = dp(activity, 8)
        footer.addView(goB, glp)
        val cancelPickB = button(activity, "Cancel", K_SECONDARY, "selectnone")
        val cplp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        cplp.topMargin = dp(activity, 6)
        cancelPickB.setOnClickListener { dlg.dismiss() }
        footer.addView(cancelPickB, cplp)
        root.addView(footer)

        val rows = ArrayList<PickRow>()
        var zipMode = false
        var zipListing: DirectZipListing? = null
        var zipGroupId = ""

        fun updateCount() {
            var n = 0
            var bytes = 0L
            var unknown = false
            for (r in rows) {
                if (!r.checked) continue
                n++
                val z = r.zip
                if (z != null) bytes += z.csize else if (r.size > 0) bytes += r.size else unknown = true
            }
            countV.text = n.toString() + " of " + rows.size + " selected" +
                (if (bytes > 0) "  -  " + DirectFormat.size(bytes) + (if (unknown) "+" else "") + (if (zipMode) " to download" else "") else "")
            setEnabledLook(goB, n > 0)
        }

        fun styleChip(chip: android.widget.TextView, p: Int) {
            val fill = when (p) {
                2 -> Color.parseColor("#2E7D32")
                0 -> Color.parseColor("#546E7A")
                else -> t.card
            }
            val text = if (p == 1 && !t.darkCard) Color.BLACK else WHITE
            makePressable(chip, fill, text, 14, blend(fill, Color.WHITE, 0.35f))
            chip.text = priorityName(p)
        }

        fun addRow(r: PickRow) {
            rows.add(r)
            val line = android.widget.LinearLayout(activity)
            line.orientation = android.widget.LinearLayout.HORIZONTAL
            line.gravity = android.view.Gravity.CENTER_VERTICAL
            line.setPadding(dp(activity, 6), dp(activity, 8), dp(activity, 8), dp(activity, 8))
            line.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(blend(t.page, Color.WHITE, 0.10f))
                cornerRadius = dp(activity, 12).toFloat()
            }
            val cb = android.widget.CheckBox(activity)
            cb.isChecked = r.checked
            cb.buttonTintList = android.content.res.ColorStateList.valueOf(AMBER)
            cb.setOnCheckedChangeListener { _, on ->
                r.checked = on
                updateCount()
            }
            line.addView(cb)
            val col = android.widget.LinearLayout(activity)
            col.orientation = android.widget.LinearLayout.VERTICAL
            val nm = android.widget.TextView(activity)
            nm.text = r.name
            nm.textSize = 15f
            nm.setTextColor(WHITE)
            nm.setTypeface(nm.typeface, android.graphics.Typeface.BOLD)
            nm.maxLines = 2
            nm.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            col.addView(nm)
            val sz = android.widget.TextView(activity)
            val zr = r.zip
            sz.text = if (zr != null) DirectFormat.size(r.size) + " unpacked  (" + DirectFormat.size(zr.csize) + " to download)"
            else if (r.size > 0) DirectFormat.size(r.size) else "Size is read when the download starts"
            sz.textSize = 12f
            sz.setTextColor(muted())
            col.addView(sz)
            line.addView(col, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (r.zip == null) {
                val chip = android.widget.TextView(activity)
                chip.textSize = 13f
                chip.setTypeface(chip.typeface, android.graphics.Typeface.BOLD)
                chip.gravity = android.view.Gravity.CENTER
                chip.setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 8))
                chip.isClickable = true
                styleChip(chip, r.priority)
                chip.setOnClickListener {
                    r.priority = when (r.priority) { 1 -> 2; 2 -> 0; else -> 1 }
                    styleChip(chip, r.priority)
                }
                line.addView(chip)
            }
            line.isClickable = true
            // The row of a ZIP link opens the list of files inside it (same as the purple button); the tick box still ticks it.
            val opensZip = zipCapable && r.zip == null
            if (opensZip) {
                sz.text = sz.text.toString() + "\nTap here to choose files inside the ZIP"
            }
            line.setOnClickListener {
                if (opensZip && !zipMode && zipB.text.toString() == "Choose files inside the ZIP") zipB.performClick() else if (!opensZip) cb.toggle()
            }
            val rlp = android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            rlp.topMargin = dp(activity, 6)
            list.addView(line, rlp)
            updateCount()
        }

        allB.setOnClickListener {
            for (i in 0 until list.childCount) {
                val cb = (list.getChildAt(i) as? android.widget.LinearLayout)?.getChildAt(0) as? android.widget.CheckBox
                cb?.isChecked = true
            }
        }
        noneB.setOnClickListener {
            for (i in 0 until list.childCount) {
                val cb = (list.getChildAt(i) as? android.widget.LinearLayout)?.getChildAt(0) as? android.widget.CheckBox
                cb?.isChecked = false
            }
        }

        goB.setOnClickListener {
            var added = 0
            var skipped = 0
            var lastKey = ""
            for (r in rows) {
                if (!r.checked) continue
                val z = r.zip
                if (z != null) {
                    if (DirectDownloadManager.findDuplicate(r.url, z.localOffset) != null) {
                        skipped++
                        continue
                    }
                    if (zipGroupId.isBlank()) zipGroupId = DirectDownloadManager.existingZipGroup(r.url).ifBlank { DirectDownloadManager.createZipGroup(r.url, zipListing!!) }
                    DirectDownloadManager.addZipEntry(r.url, z, zipListing!!, folder, unlimited, custom, r.priority, zipGroupId)
                    added++
                    lastKey = "g:" + zipGroupId
                    continue
                }
                if (DirectDownloadManager.findDuplicate(r.url) != null) {
                    skipped++
                    continue
                }
                val newItem = DirectDownloadManager.add(
                    r.url, r.name, folder,
                    if (pageMode) null else good,
                    unlimited, custom, r.priority, stream
                )
                added++
                lastKey = newItem.id
            }
            if (added > 0) {
                if (lastKey.isNotEmpty()) {
                    pendingScrollKey = lastKey
                    pendingScrollAt = System.currentTimeMillis()
                }
                val base = if (added == 1) "Download added" else "$added downloads added"
                toast(activity, if (skipped > 0) "$base ($skipped already added)" else base)
                dlg.dismiss()
                onDone()
            } else if (skipped > 0) {
                toast(activity, if (skipped == 1) "Download already added" else "These downloads are already added")
            }
        }

        if (pageMode) {
            val msg = android.widget.TextView(activity)
            msg.text = "Looking for files on this page..."
            msg.textSize = 14f
            msg.setTextColor(muted())
            msg.setPadding(dp(activity, 6), dp(activity, 12), dp(activity, 6), dp(activity, 12))
            list.addView(msg)
            setEnabledLook(goB, false)
            setEnabledLook(allB, false)
            setEnabledLook(noneB, false)
            countV.text = "Reading the page..."
            Thread {
                var found: List<DirectDownloadManager.DirectLink>? = null
                var err: String? = null
                try {
                    found = DirectDownloadManager.listPageFiles(url)
                } catch (e: Exception) {
                    err = DirectDownloadManager.friendly(e)
                }
                activity.runOnUiThread {
                    if (!dlg.isShowing) return@runOnUiThread
                    list.removeView(msg)
                    val links = found
                    if (err != null) {
                        msg.text = "Could not read the page: $err"
                        list.addView(msg)
                        countV.text = "0 of 0 selected"
                    } else if (links == null || links.isEmpty()) {
                        msg.text = "No downloadable files were found on this page."
                        list.addView(msg)
                        countV.text = "0 of 0 selected"
                    } else {
                        setEnabledLook(allB, true)
                        setEnabledLook(noneB, true)
                        for (l in links) addRow(PickRow(l.url, l.name, -1L, 1, true))
                    }
                }
            }.start()
        } else {
            val shownName = typedName.ifBlank { good?.fileName ?: "download" }
            if (probe != null && probe.error != null) {
                info.text = url + "\nCould not check the link (" + probe.error + "). It will be tried anyway."
            }
            addRow(PickRow(url, shownName, good?.size ?: -1L, 1, true))

            fun showWholeZip() {
                zipMode = false
                list.removeAllViews()
                rows.clear()
                addRow(PickRow(url, shownName, good?.size ?: -1L, 1, true))
                zipB.text = "Choose files inside the ZIP"
                hintV.text = "Tap Normal / High / Low to change a file's priority."
                goB.text = "Download selected"
                info.text = url
            }

            fun showZipFiles(l: DirectZipListing) {
                zipMode = true
                zipListing = l
                list.removeAllViews()
                rows.clear()
                for (e in l.entries.sortedBy { it.path.lowercase() }) {
                    val pr = PickRow(url, e.path, e.usize, 1, true)
                    pr.zip = e
                    addRow(pr)
                }
                zipB.text = "Download the whole ZIP instead"
                goB.text = "Apply: download selected files"
                hintV.text = "Only the ticked files are downloaded, not the whole ZIP. Each one is unpacked into the save folder."
                info.text = url + "\n" + l.entries.size + " files in this ZIP" +
                    (if (l.skipped > 0) " (" + l.skipped + " skipped: empty, protected by a password, or packed in a way that isn't supported)" else "")
                setEnabledLook(allB, true)
                setEnabledLook(noneB, true)
            }

            zipB.setOnClickListener {
                if (zipMode) {
                    showWholeZip()
                    return@setOnClickListener
                }
                val cached = zipListing
                if (cached != null) {
                    showZipFiles(cached)
                    return@setOnClickListener
                }
                setEnabledLook(zipB, false)
                zipB.text = "Reading the ZIP index..."
                Thread {
                    var res: DirectZipListing? = null
                    var err: String? = null
                    try {
                        res = DirectDownloadManager.listZip(url, good)
                    } catch (e: Exception) {
                        err = DirectDownloadManager.friendly(e)
                    }
                    activity.runOnUiThread {
                        if (!dlg.isShowing) return@runOnUiThread
                        setEnabledLook(zipB, true)
                        zipB.text = "Choose files inside the ZIP"
                        val l = res
                        if (err != null) {
                            toast(activity, err)
                        } else if (l == null || l.entries.isEmpty()) {
                            toast(activity, "No files can be downloaded separately from this ZIP")
                        } else {
                            showZipFiles(l)
                        }
                    }
                }.start()
            }
        }

        dlg.setContentView(root)
        dlg.show()
        dlg.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
    }

    // ----------------------------- The list --------------------------------

    /**
     * The direct downloads, one card each, shown in the main list above the
     * torrents. It repaints only the cards that changed, and only while it is
     * on screen. Tapping a card opens its Details screen.
     */
    class DirectListView(
        context: Context,
        private val cardBackground: () -> android.graphics.drawable.Drawable,
        private val darkCard: () -> Boolean
    ) : android.widget.LinearLayout(context) {

        private val cards = LinkedHashMap<String, Card>()
        private val groupCards = LinkedHashMap<String, GroupCard>()
        private val listener: () -> Unit = { sync() }

        /** The torrent filter button that is active ("All", "Downloading", ...) and the sort choice of the main screen. */
        var filterName: String = "All"
        var sortName: String = "None"
        private var shownIds: List<String> = emptyList()

        // ---- selection mode (long-press a card), like the torrent list
        /** True while the main screen is in selection mode: the same mode that torrents use. */
        var modeProvider: () -> Boolean = { false }
        val selecting: Boolean get() = modeProvider()
        private val selectedKeys = LinkedHashSet<String>()
        private var rowMap: Map<String, Row> = emptyMap()
        var onSelectionChanged: (() -> Unit)? = null
        /** Asks the main screen to switch selection mode on. */
        var onRequestMode: (() -> Unit)? = null
        /** Called when an action on the ticked Direct cards is done; the main screen leaves selection mode if nothing else is ticked. */
        var onActionDone: (() -> Unit)? = null

        fun selectedCount(): Int = selectedKeys.size

        /** Shows or hides the tick boxes to match the main screen's mode. */
        fun refreshSelectionUi() {
            val on = selecting
            if (!on && selectedKeys.isNotEmpty()) selectedKeys.clear()
            for (c in cards.values) c.setSelectState(on, selectedKeys.contains(c.id))
            for ((k, c) in groupCards) c.setSelectState(on, selectedKeys.contains(k))
        }

        private fun selectionChanged() {
            refreshSelectionUi()
            onSelectionChanged?.invoke()
        }

        private fun finishAction() {
            selectedKeys.clear()
            selectionChanged()
            onActionDone?.invoke()
        }

        private fun toggleSelect(key: String) {
            if (!selectedKeys.remove(key)) selectedKeys.add(key)
            selectionChanged()
        }

        fun startSelect(key: String): Boolean {
            if (!selecting) {
                onRequestMode?.invoke()
                if (!selecting) return false
            }
            toggleSelect(key)
            return true
        }

        fun selectAll() {
            if (!selecting) return
            selectedKeys.addAll(shownIds)
            selectionChanged()
        }

        fun selectNone() {
            if (!selecting) return
            selectedKeys.clear()
            selectionChanged()
        }

        private fun selectedMembers(): List<DirectItem> {
            val l = ArrayList<DirectItem>()
            for (k in selectedKeys) {
                val r = rowMap[k] ?: continue
                l.addAll(r.members)
            }
            return l
        }

        /** Moves the ticked cards inside the queue; priority still comes first, so a move stays inside its priority. */
        fun moveSelected(where: String) {
            if (selectedKeys.isEmpty()) return
            val before = currentQueueRows().map { it.key }
            val ordered = movedRows(where)
            if (ordered.map { it.key } == before) {
                android.widget.Toast.makeText(context, moveBlockedText(where), android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            DirectDownloadManager.reorderQueue(ordered.map { r -> r.members.sortedBy { it.queueOrder }.map { it.id } })
        }

        /** All cards in the order the queue runs them (priority first, then the place in the queue). */
        private fun currentQueueRows(): List<Row> {
            val out = ArrayList<Row>()
            for (p in intArrayOf(2, 1, 0)) out.addAll(rowMap.values.filter { rowPriority(it) == p }.sortedBy { rowQueue(it) })
            return out
        }

        /** True when this move would change anything for the ticked cards (used to grey out the menu entries). */
        fun canMove(where: String): Boolean {
            if (selectedKeys.isEmpty()) return false
            return movedRows(where).map { it.key } != currentQueueRows().map { it.key }
        }

        private fun moveBlockedText(where: String): String = when (where) {
            "top", "up" -> "Already at the top of the Direct downloads"
            else -> "Already at the bottom of the Direct downloads"
        }

        private fun movedRows(where: String): List<Row> {
            val all = rowMap.values.toList()
            val ordered = ArrayList<Row>()
            for (p in intArrayOf(2, 1, 0)) {
                val band = all.filter { rowPriority(it) == p }.sortedBy { rowQueue(it) }.toMutableList()
                val sel = band.filter { selectedKeys.contains(it.key) }
                if (sel.isNotEmpty()) {
                    when (where) {
                        "top" -> { band.removeAll(sel); band.addAll(0, sel) }
                        "bottom" -> { band.removeAll(sel); band.addAll(sel) }
                        "up" -> for (i in 1 until band.size) {
                            if (selectedKeys.contains(band[i].key) && !selectedKeys.contains(band[i - 1].key)) {
                                val t = band[i]; band[i] = band[i - 1]; band[i - 1] = t
                            }
                        }
                        "down" -> for (i in band.size - 2 downTo 0) {
                            if (selectedKeys.contains(band[i].key) && !selectedKeys.contains(band[i + 1].key)) {
                                val t = band[i]; band[i] = band[i + 1]; band[i + 1] = t
                            }
                        }
                    }
                }
                ordered.addAll(band)
            }
            return ordered
        }

        fun selectedLinks(): List<String> {
            val urls = ArrayList<String>()
            for (k in selectedKeys) {
                val r = rowMap[k] ?: continue
                urls.add(r.members[0].url)
            }
            return urls
        }

        fun shareSelectedLinks() {
            shareLinks(context, selectedLinks())
            finishAction()
        }

        fun pauseSelected() {
            for (m in selectedMembers()) if (canPause(m.status)) DirectDownloadManager.pause(m.id)
            finishAction()
        }

        fun resumeSelected() {
            for (m in selectedMembers()) {
                if (canResume(m.status) || m.status == DirectStatus.FAILED) DirectDownloadManager.resume(m.id)
            }
            finishAction()
        }

        fun cancelSelected() {
            val ids = selectedMembers().filter { canCancel(it.status) }.map { it.id }
            if (ids.isEmpty()) {
                toast(context, "Nothing to cancel")
                return
            }
            confirmCancelMany(context, ids) { finishAction() }
        }

        /** `then` runs after the user confirmed (used to remove ticked torrents too). */
        fun removeSelected(then: Runnable? = null) {
            val ids = selectedMembers().map { it.id }
            if (ids.isEmpty()) {
                toast(context, "Nothing is selected")
                return
            }
            confirmRemoveMany(context, ids) {
                if (then != null) {
                    selectedKeys.clear()
                    selectionChanged()
                    then.run()
                } else {
                    finishAction()
                }
            }
        }

        /** One line of the list: a single download, or all files chosen from one ZIP together. */
        private class Row(val key: String, val members: List<DirectItem>, val isGroup: Boolean)

        private fun liveMembers(m: List<DirectItem>): List<DirectItem> {
            val l = m.filter { it.status != DirectStatus.CANCELLED }
            return if (l.isEmpty()) m else l
        }

        private fun rowStatus(r: Row): DirectStatus {
            if (!r.isGroup) return r.members[0].status
            val l = liveMembers(r.members)
            return when {
                l.any { it.status == DirectStatus.DOWNLOADING } -> DirectStatus.DOWNLOADING
                l.any { it.status == DirectStatus.CHECKING } -> DirectStatus.CHECKING
                l.any { it.status == DirectStatus.QUEUED } -> DirectStatus.QUEUED
                l.any { it.status == DirectStatus.PAUSED } -> DirectStatus.PAUSED
                l.any { it.status == DirectStatus.FAILED } -> DirectStatus.FAILED
                l.all { it.status == DirectStatus.COMPLETED } -> DirectStatus.COMPLETED
                else -> l[0].status
            }
        }

        private fun rowSpeed(r: Row): Long {
            if (!r.isGroup) return r.members[0].speedBps
            var sp = 0L
            for (m in liveMembers(r.members)) if (m.status == DirectStatus.DOWNLOADING) sp += m.speedBps
            return sp
        }

        private fun rowTotal(r: Row): Long {
            var t = 0L
            for (m in liveMembers(r.members)) if (m.total > 0L) t += m.total
            return t
        }

        private fun rowDone(r: Row): Long {
            var d = 0L
            for (m in liveMembers(r.members)) d += m.downloadedBytes()
            return d
        }

        private fun rowName(r: Row): String =
            if (r.isGroup) zipGroupTitle(r.members[0].url) else r.members[0].fileName

        private fun rowCreated(r: Row): Long = r.members.minOf { it.createdAt }
        private fun rowPriority(r: Row): Int = r.members.maxOf { it.priority }
        private fun rowQueue(r: Row): Long = r.members.minOf { it.queueOrder }

        private fun groupLabel(r: Row): String = when (rowStatus(r)) {
            DirectStatus.QUEUED -> "Queued"
            DirectStatus.CHECKING -> "Checking the link..."
            DirectStatus.DOWNLOADING -> "Downloading"
            DirectStatus.PAUSED -> "Paused"
            DirectStatus.COMPLETED -> "Completed"
            DirectStatus.FAILED -> "Failed: " + (liveMembers(r.members).firstOrNull { it.status == DirectStatus.FAILED }?.error ?: "unknown error")
            DirectStatus.CANCELLED -> "Cancelled"
        }

        private fun rowLabel(r: Row): String = if (r.isGroup) groupLabel(r) else statusLabel(r.members[0])

        private fun matchesFilter(r: Row): Boolean {
            val st = rowStatus(r)
            val sp = rowSpeed(r)
            return when (filterName) {
                "Downloading" -> st == DirectStatus.QUEUED || st == DirectStatus.CHECKING ||
                    (st == DirectStatus.DOWNLOADING && sp > 0L)
                "Seeding" -> false
                "Paused" -> st == DirectStatus.PAUSED
                "Stalled" -> (st == DirectStatus.DOWNLOADING && sp <= 0L) || st == DirectStatus.FAILED
                "Completed" -> st == DirectStatus.COMPLETED
                else -> true
            }
        }

        private fun sorted(list: List<Row>): List<Row> {
            // "None" and queue order: the one that starts first is at the top (priority first, then the queue place).
            val base = list.sortedWith(compareByDescending<Row> { rowPriority(it) }.thenBy { rowQueue(it) })
            fun frac(x: Row): Double { val t = rowTotal(x); return if (t > 0L) rowDone(x).toDouble() / t.toDouble() else 0.0 }
            return when (sortName) {
                "Name (A-Z)" -> base.sortedBy { rowName(it).lowercase() }
                "Name (Z-A)" -> base.sortedByDescending { rowName(it).lowercase() }
                "Size (Largest First)" -> base.sortedByDescending { rowTotal(it) }
                "Size (Smallest First)" -> base.sortedBy { rowTotal(it) }
                "Date Added (Newest First)" -> list.sortedByDescending { rowCreated(it) }
                "Date Added (Oldest First)" -> list.sortedBy { rowCreated(it) }
                "Progress (Highest First)" -> base.sortedByDescending { frac(it) }
                "Progress (Lowest First)" -> base.sortedBy { frac(it) }
                "Status (A-Z)" -> base.sortedBy { rowLabel(it).lowercase() }
                "Status (Z-A)" -> base.sortedByDescending { rowLabel(it).lowercase() }
                else -> base
            }
        }

        init {
            orientation = android.widget.LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            DirectDownloadManager.addListener(listener)
            sync()
        }

        override fun onDetachedFromWindow() {
            DirectDownloadManager.removeListener(listener)
            super.onDetachedFromWindow()
        }

        fun sync() {
            if (!DirectDownloadManager.isInited()) return
            val all = ArrayList(DirectDownloadManager.items)
            val allIds = HashSet<String>()
            val rows = ArrayList<Row>()
            val byGroup = LinkedHashMap<String, ArrayList<DirectItem>>()
            for (d in all) {
                allIds.add(d.id)
                if (d.zipEntry && d.zipGroup.isNotBlank()) {
                    var l = byGroup[d.zipGroup]
                    if (l == null) {
                        l = ArrayList()
                        byGroup[d.zipGroup] = l
                    }
                    l.add(d)
                } else {
                    rows.add(Row(d.id, listOf(d), false))
                }
            }
            for ((g, l) in byGroup) rows.add(Row("g:" + g, l.sortedBy { it.zipLocal }, true))
            rowMap = rows.associateBy { it.key }
            if (selectedKeys.retainAll(rowMap.keys)) selectionChanged()
            // Cards of removed downloads go away.
            val iter = cards.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                if (!allIds.contains(e.key)) {
                    removeView(e.value.root)
                    iter.remove()
                }
            }
            val giter = groupCards.entries.iterator()
            while (giter.hasNext()) {
                val e = giter.next()
                if (!byGroup.containsKey(e.key.substring(2))) {
                    removeView(e.value.root)
                    giter.remove()
                }
            }
            val visible = sorted(rows.filter { matchesFilter(it) })
            for (r in visible) {
                if (r.isGroup) {
                    var gc = groupCards[r.key]
                    if (gc == null) {
                        gc = GroupCard(context, r.key.substring(2))
                        groupCards[r.key] = gc
                    }
                    gc.update(r.members)
                    gc.setSelectState(selecting, selectedKeys.contains(r.key))
                } else {
                    val d = r.members[0]
                    var c = cards[d.id]
                    if (c == null) {
                        c = Card(context, d)
                        cards[d.id] = c
                    }
                    c.update(d)
                    c.setSelectState(selecting, selectedKeys.contains(d.id))
                }
            }
            val order = visible.map { it.key }
            if (order != shownIds || childCount != order.size) {
                removeAllViews()
                for (key in order) {
                    val v = (cards[key]?.root ?: groupCards[key]?.root) ?: continue
                    val lp = android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                    lp.bottomMargin = dp(context, 10)
                    addView(v, lp)
                }
                shownIds = order
            }
            val want = if (childCount == 0) android.view.View.GONE else android.view.View.VISIBLE
            if (visibility != want) visibility = want
            scrollToPending()
        }

        /** After "Download" in the picker: shows the new card at the top of the main screen. */
        private fun scrollToPending() {
            val key = pendingScrollKey ?: return
            if (System.currentTimeMillis() - pendingScrollAt > 8000L) { pendingScrollKey = null; return }
            val v = (cards[key]?.root ?: groupCards[key]?.root) ?: return
            if (v.parent == null) return
            pendingScrollKey = null
            fun go(tries: Int) {
                var par = v.parent
                while (par != null && par !is android.widget.ScrollView) par = par.parent
                val sv = par as? android.widget.ScrollView
                if (sv == null || v.height == 0) {
                    if (tries > 0) v.postDelayed({ go(tries - 1) }, 150L)
                    return
                }
                val a = IntArray(2)
                val b = IntArray(2)
                v.getLocationOnScreen(a)
                sv.getChildAt(0).getLocationOnScreen(b)
                sv.smoothScrollTo(0, maxOf(0, a[1] - b[1] - dp(context, 12)))
            }
            v.postDelayed({ go(6) }, 250L)
        }

        /** One card for all files chosen from the same ZIP. */
        private inner class GroupCard(ctx: Context, val group: String) {
            val root = android.widget.LinearLayout(ctx)
            private val badge = android.widget.TextView(ctx)
            private val zipTag = android.widget.TextView(ctx)
            private val name = android.widget.TextView(ctx)
            private val statusLine = android.widget.TextView(ctx)
            private val progress = DirectProgressView(ctx)
            private val finishLine = android.widget.TextView(ctx)
            private val speedLine = android.widget.TextView(ctx)
            private val noteLine = android.widget.TextView(ctx)
            private val pauseB = actionButton(ctx, "Pause", "pause")
            private val resumeB = actionButton(ctx, "Resume", "play")
            private val retryB = actionButton(ctx, "Retry", "refresh")
            private val cancelB = actionButton(ctx, "Cancel", "selectnone")
            private val deleteB = actionButton(ctx, "Delete", "trashred")
            private var lastDark = !darkCard()
            private var lastTheme = -1
            private var members: List<DirectItem> = emptyList()
            private val selBox = android.widget.CheckBox(ctx)
            private val btnRows = ArrayList<android.view.View>()
            private var selShown = false
            private var selOn = false

            init {
                root.orientation = android.widget.LinearLayout.VERTICAL
                root.background = cardBackground()
                root.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
                root.isClickable = true

                val head = android.widget.LinearLayout(ctx)
                head.orientation = android.widget.LinearLayout.HORIZONTAL
                head.gravity = android.view.Gravity.CENTER_VERTICAL

                badge.text = "DIRECT"
                badge.textSize = 11f
                badge.setTypeface(badge.typeface, android.graphics.Typeface.BOLD)
                badge.setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                badge.setTextColor(WHITE)
                badge.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#0E47A1"))
                    cornerRadius = dp(ctx, 6).toFloat()
                }
                try { TabIcons.apply(badge, "directlink", 14, 4) } catch (e: Exception) {}
                head.addView(badge, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))

                zipTag.textSize = 11f
                zipTag.setTypeface(zipTag.typeface, android.graphics.Typeface.BOLD)
                zipTag.setTextColor(WHITE)
                zipTag.setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                zipTag.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#0277BD"))
                    cornerRadius = dp(ctx, 6).toFloat()
                }
                val tlp = android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                tlp.leftMargin = dp(ctx, 8)
                head.addView(zipTag, tlp)
                selBox.text = "Select"
                selBox.setTextColor(Color.WHITE)
                selBox.isClickable = false
                selBox.isFocusable = false
                selBox.visibility = android.view.View.GONE
                root.addView(selBox, 0)
                root.addView(head)

                name.textSize = 18f
                name.setTypeface(name.typeface, android.graphics.Typeface.BOLD)
                name.setPadding(0, dp(ctx, 6), 0, 0)
                root.addView(name)

                statusLine.textSize = 17f
                root.addView(statusLine)

                val plp = android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                plp.topMargin = dp(ctx, 8)
                plp.bottomMargin = dp(ctx, 6)
                root.addView(progress, plp)

                for (tv in listOf(finishLine, speedLine)) {
                    tv.textSize = 16f
                    root.addView(tv)
                }
                noteLine.textSize = 14f
                noteLine.setPadding(0, dp(ctx, 4), 0, 0)
                root.addView(noteLine)

                fun buttonRow(top: Int, vararg bs: android.widget.TextView) {
                    val row = android.widget.LinearLayout(ctx)
                    row.orientation = android.widget.LinearLayout.HORIZONTAL
                    row.setPadding(0, dp(ctx, top), 0, 0)
                    var first = true
                    for (b in bs) {
                        val blp = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        if (!first) blp.leftMargin = dp(ctx, 6)
                        first = false
                        row.addView(b, blp)
                    }
                    root.addView(row)
                    btnRows.add(row)
                }
                buttonRow(10, pauseB, resumeB, retryB)
                buttonRow(6, cancelB, deleteB)

                pauseB.setOnClickListener {
                    for (m in members) if (canPause(m.status)) DirectDownloadManager.pause(m.id)
                }
                resumeB.setOnClickListener {
                    for (m in members) if (canResume(m.status)) DirectDownloadManager.resume(m.id)
                }
                retryB.setOnClickListener {
                    for (m in retryTargets(members)) DirectDownloadManager.retry(m.id)
                }
                cancelB.setOnClickListener {
                    confirmCancelMany(ctx, members.filter { canCancel(it.status) }.map { it.id })
                }
                deleteB.setOnClickListener {
                    confirmRemoveMany(ctx, members.map { it.id })
                }
                root.setOnClickListener {
                    if (selecting) {
                        toggleSelect("g:" + group)
                    } else {
                        val act = ctx as? android.app.Activity
                        val first = liveMembers(members).firstOrNull()
                        if (act != null && first != null) showDetails(act, first.id)
                    }
                }
                root.setOnLongClickListener { startSelect("g:" + group) }
                applyCardLook()
            }

            private fun applySelLook() {
                selBox.visibility = if (selShown) android.view.View.VISIBLE else android.view.View.GONE
                selBox.isChecked = selOn
                root.background = cardBackground()
            }

            fun setSelectState(sel: Boolean, on: Boolean) {
                if (sel == selShown && on == selOn) return
                selShown = sel
                selOn = on
                applySelLook()
            }

            private fun retryTargets(all: List<DirectItem>): List<DirectItem> {
                val fails = all.filter { it.status == DirectStatus.FAILED }
                if (fails.isNotEmpty()) return fails
                return if (all.isNotEmpty() && all.all { it.status == DirectStatus.CANCELLED }) all else emptyList()
            }

            private fun actionButton(ctx: Context, text: String, icon: String): android.widget.TextView {
                val b = button(ctx, text, K_ONCARD, icon, 16)
                b.textSize = 13f
                b.setPadding(dp(ctx, 8), 0, dp(ctx, 8), 0)
                b.maxLines = 1
                return b
            }

            private fun applyCardLook() {
                val dark = darkCard()
                val wash = if (dark) Color.argb(95, 255, 255, 255) else Color.argb(70, 0, 0, 0)
                val mask = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = 22f
                }
                root.foreground = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(wash), null, mask
                )
                for (b in listOf(pauseB, resumeB, retryB, cancelB)) styleButton(b, K_ONCARD)
                styleButton(deleteB, K_DANGER)
                deleteB.minHeight = dp(root.context, 36)
                lastTheme = theme().card
            }

            private fun setText(tv: android.widget.TextView, text: String) {
                if (tv.text.toString() != text) tv.text = text
            }

            private fun show(v: android.view.View, on: Boolean) {
                val want = if (on) android.view.View.VISIBLE else android.view.View.GONE
                if (v.visibility != want) v.visibility = want
            }

            fun update(all: List<DirectItem>) {
                members = all
                val dark = darkCard()
                if (dark != lastDark || theme().card != lastTheme) {
                    lastDark = dark
                    val tc = if (dark) WHITE else Color.BLACK
                    for (tv in listOf(name, finishLine, speedLine, noteLine)) tv.setTextColor(tc)
                    statusLine.setTextColor(AMBER)
                    applySelLook()
                    applyCardLook()
                }
                val r = Row("g:" + group, all, true)
                val live = liveMembers(all)
                val st = rowStatus(r)
                setText(name, zipGroupTitle(all[0].url))
                setText(zipTag, "ZIP · " + live.size + (if (live.size == 1) " file" else " files"))
                setText(statusLine, groupLabel(r))
                val total = rowTotal(r)
                val done = rowDone(r)
                if (total > 0) {
                    val frac = done.toFloat() / total.toFloat()
                    progress.set(frac, String.format("%.1f%%", frac * 100f))
                } else {
                    progress.set(-1f, if (st == DirectStatus.COMPLETED) "100%" else "...")
                }
                val finished = live.count { it.status == DirectStatus.COMPLETED }
                setText(
                    finishLine,
                    finished.toString() + " of " + live.size + " finished  ·  " +
                        DirectFormat.size(done) + " of " + (if (total > 0) DirectFormat.size(total) else "?")
                )
                val sp = rowSpeed(r)
                if (live.any { it.status == DirectStatus.DOWNLOADING }) {
                    val eta = if (sp > 0L && total > done) (total - done) / sp else -1L
                    setText(speedLine, "↓ " + DirectFormat.speed(sp) + "    ETA " + DirectFormat.eta(eta))
                    show(speedLine, true)
                } else {
                    show(speedLine, false)
                }
                val failed = live.filter { it.status == DirectStatus.FAILED }
                if (failed.isNotEmpty() && st != DirectStatus.FAILED) {
                    setText(noteLine, failed.size.toString() + (if (failed.size == 1) " file failed: " else " files failed: ") + (failed[0].error ?: "unknown error"))
                    show(noteLine, true)
                } else {
                    show(noteLine, false)
                }
                setEnabledLook(pauseB, all.any { canPause(it.status) })
                setEnabledLook(resumeB, all.any { canResume(it.status) })
                show(retryB, retryTargets(all).isNotEmpty())
                setEnabledLook(cancelB, all.any { canCancel(it.status) })
                show(deleteB, true)
            }
        }

        private inner class Card(ctx: Context, item: DirectItem) {
            val id = item.id
            val root = android.widget.LinearLayout(ctx)
            private val badge = android.widget.TextView(ctx)
            private val prioTag = android.widget.TextView(ctx)
            private val streamTag = android.widget.TextView(ctx)
            private val name = android.widget.TextView(ctx)
            private val statusLine = android.widget.TextView(ctx)
            private val progress = DirectProgressView(ctx)
            private val sizeLine = android.widget.TextView(ctx)
            private val speedLine = android.widget.TextView(ctx)
            private val connLine = android.widget.TextView(ctx)
            private val activeLine = android.widget.TextView(ctx)
            private val readyLine = android.widget.TextView(ctx)
            private val noteLine = android.widget.TextView(ctx)
            private val streamB = actionButton(ctx, "Stream", "play")
            private val pauseB = actionButton(ctx, "Pause", "pause")
            private val resumeB = actionButton(ctx, "Resume", "play")
            private val retryB = actionButton(ctx, "Retry", "refresh")
            private val cancelB = actionButton(ctx, "Cancel", "selectnone")
            private val deleteB = actionButton(ctx, "Delete", "trashred")
            private var lastDark = !darkCard()
            private var lastTheme = -1
            private val selBox = android.widget.CheckBox(ctx)
            private val btnRows = ArrayList<android.view.View>()
            private var selShown = false
            private var selOn = false

            init {
                root.orientation = android.widget.LinearLayout.VERTICAL
                root.background = cardBackground()
                root.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
                root.isClickable = true

                val head = android.widget.LinearLayout(ctx)
                head.orientation = android.widget.LinearLayout.HORIZONTAL
                head.gravity = android.view.Gravity.CENTER_VERTICAL

                badge.text = "DIRECT"
                badge.textSize = 11f
                badge.setTypeface(badge.typeface, android.graphics.Typeface.BOLD)
                badge.setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                badge.setTextColor(WHITE)
                badge.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#0E47A1"))
                    cornerRadius = dp(ctx, 6).toFloat()
                }
                try { TabIcons.apply(badge, "directlink", 14, 4) } catch (e: Exception) {}
                head.addView(badge, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))

                prioTag.textSize = 11f
                prioTag.setTypeface(prioTag.typeface, android.graphics.Typeface.BOLD)
                prioTag.setTextColor(WHITE)
                prioTag.setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                prioTag.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.argb(170, 0, 0, 0))
                    cornerRadius = dp(ctx, 6).toFloat()
                }
                val tlp = android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                tlp.leftMargin = dp(ctx, 8)
                head.addView(prioTag, tlp)

                streamTag.text = "Streaming"
                streamTag.textSize = 11f
                streamTag.setTypeface(streamTag.typeface, android.graphics.Typeface.BOLD)
                streamTag.setTextColor(WHITE)
                streamTag.setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                streamTag.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#2E7D32"))
                    cornerRadius = dp(ctx, 6).toFloat()
                }
                val stlp = android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                stlp.leftMargin = dp(ctx, 8)
                head.addView(streamTag, stlp)
                selBox.text = "Select"
                selBox.setTextColor(Color.WHITE)
                selBox.isClickable = false
                selBox.isFocusable = false
                selBox.visibility = android.view.View.GONE
                root.addView(selBox, 0)
                root.addView(head)

                name.textSize = 18f
                name.setTypeface(name.typeface, android.graphics.Typeface.BOLD)
                name.setPadding(0, dp(ctx, 6), 0, 0)
                root.addView(name)

                statusLine.textSize = 17f
                root.addView(statusLine)

                val plp = android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                plp.topMargin = dp(ctx, 8)
                plp.bottomMargin = dp(ctx, 6)
                root.addView(progress, plp)

                for (tv in listOf(sizeLine, readyLine, speedLine, connLine, activeLine)) {
                    tv.textSize = 16f
                    root.addView(tv)
                }
                noteLine.textSize = 14f
                noteLine.setPadding(0, dp(ctx, 4), 0, 0)
                root.addView(noteLine)

                // Two rows of buttons, like the torrent cards: Pause / Resume (/ Retry), then Cancel / Delete.
                fun buttonRow(top: Int, vararg bs: android.widget.TextView) {
                    val row = android.widget.LinearLayout(ctx)
                    row.orientation = android.widget.LinearLayout.HORIZONTAL
                    row.setPadding(0, dp(ctx, top), 0, 0)
                    var first = true
                    for (b in bs) {
                        val blp = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        if (!first) blp.leftMargin = dp(ctx, 6)
                        first = false
                        row.addView(b, blp)
                    }
                    root.addView(row)
                    btnRows.add(row)
                }
                buttonRow(10, streamB, pauseB, resumeB, retryB)
                buttonRow(6, cancelB, deleteB)
                streamB.setOnClickListener {
                    val act = ctx as? android.app.Activity
                    if (act != null) playStream(act, id)
                }

                pauseB.setOnClickListener { DirectDownloadManager.pause(id) }
                resumeB.setOnClickListener { DirectDownloadManager.resume(id) }
                retryB.setOnClickListener { DirectDownloadManager.retry(id) }
                cancelB.setOnClickListener { confirmCancel(ctx, id) }
                deleteB.setOnClickListener { confirmRemove(ctx, id) }
                root.setOnClickListener {
                    if (selecting) {
                        toggleSelect(id)
                    } else {
                        val act = ctx as? android.app.Activity
                        if (act != null) showDetails(act, id)
                    }
                }
                root.setOnLongClickListener { startSelect(id) }
                applyCardLook()
            }

            /** The tick box and the outline shown while the list is in selection mode. */
            private fun applySelLook() {
                selBox.visibility = if (selShown) android.view.View.VISIBLE else android.view.View.GONE
                selBox.isChecked = selOn
                root.background = cardBackground()
            }

            fun setSelectState(sel: Boolean, on: Boolean) {
                if (sel == selShown && on == selOn) return
                selShown = sel
                selOn = on
                applySelLook()
            }

            private fun actionButton(ctx: Context, text: String, icon: String): android.widget.TextView {
                val b = button(ctx, text, K_ONCARD, icon, 16)
                b.textSize = 13f
                b.setPadding(dp(ctx, 8), 0, dp(ctx, 8), 0)
                b.maxLines = 1
                return b
            }

            /** Press colour for the whole card (it opens the Details screen) and the themed buttons. */
            private fun applyCardLook() {
                val dark = darkCard()
                val wash = if (dark) Color.argb(95, 255, 255, 255) else Color.argb(70, 0, 0, 0)
                val mask = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = 22f
                }
                root.foreground = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(wash), null, mask
                )
                for (b in listOf(pauseB, resumeB, retryB, cancelB)) styleButton(b, K_ONCARD)
                styleButton(deleteB, K_DANGER)
                deleteB.minHeight = dp(root.context, 36)
                styleButton(streamB, K_TEAL)
                streamB.minHeight = dp(root.context, 36)
                lastTheme = theme().card
            }

            private fun setText(tv: android.widget.TextView, text: String) {
                if (tv.text.toString() != text) tv.text = text
            }

            private fun show(v: android.view.View, on: Boolean) {
                val want = if (on) android.view.View.VISIBLE else android.view.View.GONE
                if (v.visibility != want) v.visibility = want
            }

            fun update(it: DirectItem) {
                val dark = darkCard()
                if (dark != lastDark || theme().card != lastTheme) {
                    lastDark = dark
                    val tc = if (dark) WHITE else Color.BLACK
                    for (tv in listOf(name, sizeLine, readyLine, speedLine, connLine, activeLine, noteLine)) tv.setTextColor(tc)
                    statusLine.setTextColor(AMBER)
                    applySelLook()
                    applyCardLook()
                }
                val st = it.status
                setText(name, it.fileName)
                setText(statusLine, statusLabel(it))
                setText(prioTag, priorityName(it.priority))
                show(streamTag, it.stream && st != DirectStatus.COMPLETED)
                val total = it.total
                val done = it.downloadedBytes()
                if (total > 0) {
                    val frac = done.toFloat() / total.toFloat()
                    progress.set(frac, String.format("%.1f%%", frac * 100f))
                } else {
                    progress.set(-1f, if (st == DirectStatus.COMPLETED) "100%" else "...")
                }
                if (it.stream && st != DirectStatus.COMPLETED && st != DirectStatus.CANCELLED) {
                    setText(readyLine, "Ready to play: first " + DirectFormat.size(it.contiguousFrom(0L)))
                    show(readyLine, true)
                } else {
                    show(readyLine, false)
                }
                setText(
                    sizeLine,
                    "Size: " + (if (total > 0) DirectFormat.size(total) else "Unknown") +
                        "    Downloaded: " + DirectFormat.size(done)
                )
                if (st == DirectStatus.DOWNLOADING) {
                    setText(
                        speedLine,
                        "↓ " + DirectFormat.speed(it.speedBps) + "  (average " +
                            DirectFormat.speed(it.avgBps) + ")    ETA " + DirectFormat.eta(it.etaSec)
                    )
                    show(speedLine, true)
                } else {
                    show(speedLine, false)
                }
                setText(connLine, "Connections: " + it.connectionLabel())
                if (it.isRunning()) {
                    setText(activeLine, "Active connections: " + it.activeConns)
                    show(activeLine, true)
                } else {
                    show(activeLine, false)
                }
                val note = it.note
                if (note.isNullOrBlank() || st == DirectStatus.COMPLETED) {
                    show(noteLine, false)
                } else {
                    setText(noteLine, note)
                    show(noteLine, true)
                }
                // Pause and Resume are two separate buttons, always shown; the one that
                // does not apply right now is dimmed.
                setEnabledLook(pauseB, canPause(st))
                setEnabledLook(resumeB, canResume(st))
                show(retryB, canRetry(st))
                setEnabledLook(cancelB, canCancel(st))
                show(streamB, it.stream && st != DirectStatus.FAILED && st != DirectStatus.CANCELLED)
                show(deleteB, true)
            }
        }
    }
}
