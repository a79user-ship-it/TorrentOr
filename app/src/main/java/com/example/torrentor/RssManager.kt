package com.example.torrentor

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RSS feeds: the feed list, the last fetched items of every feed, the
 * auto-refresh interval and the code that downloads and parses a feed.
 *
 * TorrentService calls maybeAutoRefresh() regularly, so feeds are refreshed
 * on the chosen interval even when the app screen is closed. The RSS screen
 * uses the same functions for the manual "Refresh now" button.
 */
object RssManager {

    data class RssItem(
        val title: String,
        val link: String,
        val sizeText: String,
        // the item's web page; searched for the torrent when the item is added
        val page: String = ""
    )

    data class RefreshResult(
        val feedsOk: Int,
        val feedsFailed: Int,
        val newItems: Int
    )

    // Minutes. 0 = auto refresh is off.
    val INTERVAL_OPTIONS = intArrayOf(0, 5, 15, 30, 60, 180, 360, 720, 1440)

    private const val DEFAULT_INTERVAL_MINUTES = 30
    private const val MAX_ITEMS_PER_FEED = 200

    private const val PREFS_FEEDS = "rss_feeds"
    private const val PREFS_SETTINGS = "rss_settings"
    private const val PREFS_CACHE = "rss_cache"
    private const val PREFS_AUTO = "rss_auto"
    private const val PREFS_SEEN = "rss_seen"
    private const val PREFS_ADDED = "rss_added"

    // Raised when the way feeds are read changes. The first refresh after that
    // treats what is in the feed as already known (nothing is auto-downloaded).
    private const val PARSER_VERSION = 2

    // how many "already handled" items are remembered per feed
    private const val MAX_SEEN = 2000

    // at most this many items are added automatically per refresh
    private const val MAX_AUTO_ADD_PER_REFRESH = 25

    private val refreshing = AtomicBoolean(false)
    private val seenLock = Any()

    // ---------------------------------------------------------------- feeds

    fun loadFeeds(context: Context): List<String> {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_FEEDS, Context.MODE_PRIVATE)
        val savedText = prefs.getString("feeds", "") ?: ""

        return savedText
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    fun saveFeeds(context: Context, feeds: List<String>) {
        context.applicationContext
            .getSharedPreferences(PREFS_FEEDS, Context.MODE_PRIVATE)
            .edit()
            .putString("feeds", feeds.distinct().joinToString("\n"))
            .commit()
    }

    // ---------------------------------------------------------------- items

    fun loadItems(context: Context, feed: String): List<RssItem> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE)
            .getString("items_$feed", null) ?: return emptyList()

        return try {
            val array = JSONArray(raw)
            val items = mutableListOf<RssItem>()

            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)

                items.add(
                    RssItem(
                        title = obj.optString("t", "Untitled"),
                        link = obj.optString("l", ""),
                        sizeText = obj.optString("s", ""),
                        page = obj.optString("p", "")
                    )
                )
            }

            items
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveItems(context: Context, feed: String, items: List<RssItem>) {
        val array = JSONArray()

        for (item in items.take(MAX_ITEMS_PER_FEED)) {
            array.put(
                JSONObject()
                    .put("t", item.title)
                    .put("l", item.link)
                    .put("s", item.sizeText)
                    .put("p", item.page)
            )
        }

        context.applicationContext
            .getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE)
            .edit()
            .putString("items_$feed", array.toString())
            .apply()
    }

    fun removeItems(context: Context, feed: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE)
            .edit()
            .remove("items_$feed")
            .apply()
    }

    // Removes everything stored for a feed: items, auto-download setting and
    // the list of items that were already handled.
    fun removeFeedData(context: Context, feed: String) {
        val app = context.applicationContext

        removeItems(app, feed)

        app.getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)
            .edit()
            .remove("auto_$feed")
            .remove("baseline_$feed")
            .remove("filter_$feed")
            .remove("regex_$feed")
            .commit()

        app.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .edit()
            .remove("title_$feed")
            .remove("custom_title_$feed")
            .remove("last_$feed")
            .remove("pv_$feed")
            .commit()

        synchronized(seenLock) {
            app.getSharedPreferences(PREFS_SEEN, Context.MODE_PRIVATE)
                .edit()
                .remove("seen_$feed")
                .commit()

            app.getSharedPreferences(PREFS_ADDED, Context.MODE_PRIVATE)
                .edit()
                .remove("added_$feed")
                .commit()
        }
    }

    // Clears the "Added" marks of a feed, so its items show as not added and
    // can be added again. The "already seen" list is left alone, so
    // auto-download does not pick the old items up by itself.
    fun forgetAdded(context: Context, feed: String) {
        val app = context.applicationContext
        synchronized(seenLock) {
            app.getSharedPreferences(PREFS_ADDED, Context.MODE_PRIVATE)
                .edit()
                .remove("added_$feed")
                .commit()
        }
        AppLog.init(app)
        AppLog.info("RSS: added marks cleared for $feed")
    }

    // ------------------------------------------------ per-feed information

    // The feed's own title when it has been read, otherwise the web address.
    fun feedTitle(context: Context, feed: String): String {
        val custom = loadCustomTitle(context, feed)

        if (custom.isNotBlank()) {
            return custom
        }

        val saved = context.applicationContext
            .getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getString("title_$feed", "") ?: ""

        if (saved.isNotBlank()) {
            return saved
        }

        return try {
            URL(feed).host.ifBlank { feed }
        } catch (_: Throwable) {
            feed
        }
    }

    fun lastFeedRefreshMillis(context: Context, feed: String): Long {
        return context.applicationContext
            .getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getLong("last_$feed", 0L)
    }

    // ------------------------------------- name and filter chosen by the user

    // A title typed on the Edit feed screen. Blank = use the feed's own title.
    fun loadCustomTitle(context: Context, feed: String): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getString("custom_title_$feed", "") ?: ""
    }

    fun saveCustomTitle(context: Context, feed: String, title: String) {
        val editor = context.applicationContext
            .getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .edit()

        if (title.isBlank()) {
            editor.remove("custom_title_$feed")
        } else {
            editor.putString("custom_title_$feed", title.trim())
        }

        editor.commit()
    }

    // Auto-download filter of a feed: keywords (all must be in the name) or,
    // when "regex" is on, one regular expression. Blank = every item.
    fun loadFilter(context: Context, feed: String): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)
            .getString("filter_$feed", "") ?: ""
    }

    fun loadFilterIsRegex(context: Context, feed: String): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)
            .getBoolean("regex_$feed", false)
    }

    fun saveFilter(context: Context, feed: String, filter: String, regex: Boolean) {
        val editor = context.applicationContext
            .getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)
            .edit()

        if (filter.isBlank()) {
            editor.remove("filter_$feed")
            editor.remove("regex_$feed")
        } else {
            editor.putString("filter_$feed", filter.trim())
            editor.putBoolean("regex_$feed", regex)
        }

        editor.commit()
    }

    // True when the name passes the filter. A blank filter passes everything.
    // Keywords: comma separated, case ignored, every one must be in the name.
    // Regex: found anywhere in the name, case ignored; a pattern that is not
    // valid matches nothing.
    fun matchesFilter(name: String, filter: String, regex: Boolean): Boolean {
        val text = filter.trim()

        if (text.isEmpty()) {
            return true
        }

        if (regex) {
            return try {
                Regex(text, RegexOption.IGNORE_CASE).containsMatchIn(name)
            } catch (_: Throwable) {
                false
            }
        }

        return text
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .all { name.contains(it, ignoreCase = true) }
    }

    // ---------------------------------------------- items added by the user

    private fun loadAdded(app: Context, feed: String): LinkedHashSet<String> {
        val raw = app.getSharedPreferences(PREFS_ADDED, Context.MODE_PRIVATE)
            .getString("added_$feed", "") ?: ""

        val set = LinkedHashSet<String>()

        for (part in raw.split("\n")) {
            if (part.isNotBlank()) {
                set.add(part)
            }
        }

        return set
    }

    // Ids of the items that were added to the downloads (by hand or by
    // auto-download). Used to show "Added" next to an item.
    fun addedKeys(context: Context, feed: String): Set<String> {
        return synchronized(seenLock) {
            loadAdded(context.applicationContext, feed)
        }
    }

    fun isAdded(keys: Set<String>, item: RssItem): Boolean {
        return keys.contains(fingerprint(item.link))
    }

    // The web page of an item on the torrent site, or "" when there is none.
    // Only http(s) addresses count, a magnet link is not a web page.
    fun itemWebPage(item: RssItem): String {
        val page = item.page.trim()

        if (page.startsWith("http://", ignoreCase = true) ||
            page.startsWith("https://", ignoreCase = true)
        ) {
            return page
        }

        val link = item.link.trim()

        // no page given: the link itself when it is a web address and not
        // a direct .torrent download
        if ((link.startsWith("http://", ignoreCase = true) ||
                    link.startsWith("https://", ignoreCase = true)) &&
            !link.contains(".torrent", ignoreCase = true)
        ) {
            return link
        }

        return ""
    }

    private fun markAdded(app: Context, feed: String, item: RssItem) {
        synchronized(seenLock) {
            val set = loadAdded(app, feed)
            set.add(fingerprint(item.link))

            var list = set.toList()

            if (list.size > MAX_SEEN) {
                list = list.takeLast(MAX_SEEN)
            }

            app.getSharedPreferences(PREFS_ADDED, Context.MODE_PRIVATE)
                .edit()
                .putString("added_$feed", list.joinToString("\n"))
                .commit()
        }
    }

    // The feed's web address was changed (Edit). Carries over what belongs to
    // the user's choices - the auto-download setting and the list of items
    // already added - and removes everything stored under the old address.
    // The saved items, title and "already seen" list are not carried over:
    // the first refresh of the new address reads them fresh, and with
    // auto-download on that first read only sets the starting point, so
    // nothing in the new address is downloaded automatically.
    fun moveFeedData(context: Context, oldFeed: String, newFeed: String) {
        val app = context.applicationContext
        AppLog.init(app)

        val wasAuto = isAutoDownload(app, oldFeed)

        synchronized(seenLock) {
            val oldAdded = loadAdded(app, oldFeed)

            if (oldAdded.isNotEmpty()) {
                val merged = loadAdded(app, newFeed)
                merged.addAll(oldAdded)

                var list = merged.toList()

                if (list.size > MAX_SEEN) {
                    list = list.takeLast(MAX_SEEN)
                }

                app.getSharedPreferences(PREFS_ADDED, Context.MODE_PRIVATE)
                    .edit()
                    .putString("added_$newFeed", list.joinToString("\n"))
                    .commit()
            }
        }

        if (wasAuto) {
            setAutoDownload(app, newFeed, true)
        }

        saveCustomTitle(app, newFeed, loadCustomTitle(app, oldFeed))
        saveFilter(app, newFeed, loadFilter(app, oldFeed), loadFilterIsRegex(app, oldFeed))

        removeFeedData(app, oldFeed)
        AppLog.info("RSS: feed address changed: $oldFeed -> $newFeed")
    }

    // ------------------------------------------------- auto-download setting

    fun isAutoDownload(context: Context, feed: String): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)
            .getBoolean("auto_$feed", false)
    }

    /**
     * Turns "download every new item of this feed" on or off.
     *
     * When it is turned on, the items the feed already has are marked as
     * handled, so only items that appear afterwards are downloaded. (The
     * "Add all" button is for the existing ones.) If the feed has not been
     * fetched yet, the first fetch is used as that starting point.
     */
    // The items already in the feed's list that pass its filter and have not
    // been added to the downloads yet. Used by "Also add the items already in
    // the list" when auto-download is turned on.
    fun existingToAdd(context: Context, feed: String): List<RssItem> {
        val app = context.applicationContext
        val items = loadItems(app, feed)
        val added = addedKeys(app, feed)
        val filter = loadFilter(app, feed)
        val regex = loadFilterIsRegex(app, feed)
        return items.filter { !isAdded(added, it) && matchesFilter(it.title, filter, regex) }
    }

    // Adds those items in the background. Returns how many were started.
    fun addExistingItems(context: Context, feed: String): Int {
        val app = context.applicationContext
        val list = existingToAdd(app, feed)
        if (list.isEmpty()) return 0
        Thread {
            AppLog.init(app)
            AppLog.info("RSS: $feed - adding ${list.size} existing item(s)")
            var added = 0
            var failed = 0
            for (item in list) {
                if (addItem(app, feed, item) == null) added++ else failed++
            }
            AppLog.info("RSS: $feed - existing items finished, $added added, $failed failed")
        }.start()
        return list.size
    }

    fun setAutoDownload(context: Context, feed: String, enabled: Boolean) {
        val app = context.applicationContext

        val editor = app.getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE).edit()
        editor.putBoolean("auto_$feed", enabled)

        if (enabled) {
            val cached = loadItems(app, feed)

            if (cached.isEmpty()) {
                editor.putBoolean("baseline_$feed", true)
            } else {
                markSeen(app, feed, cached)
                editor.remove("baseline_$feed")
            }
        } else {
            editor.remove("baseline_$feed")
        }

        editor.commit()
    }

    // An id for an item. Magnet links are identified by their info hash, so a
    // feed that changes the tracker list of a magnet does not look "new".
    private fun fingerprint(link: String): String {
        if (link.startsWith("magnet:", ignoreCase = true)) {
            val match = Regex("xt=urn:btih:([A-Za-z0-9]+)", RegexOption.IGNORE_CASE).find(link)

            if (match != null) {
                return "b" + match.groupValues[1].lowercase()
            }
        }

        val digest = MessageDigest.getInstance("SHA-1")
            .digest(link.toByteArray(Charsets.UTF_8))

        return "h" + digest.take(8).joinToString("") { String.format("%02x", it) }
    }

    private fun loadSeen(app: Context, feed: String): LinkedHashSet<String> {
        val raw = app.getSharedPreferences(PREFS_SEEN, Context.MODE_PRIVATE)
            .getString("seen_$feed", "") ?: ""

        val set = LinkedHashSet<String>()

        for (part in raw.split("\n")) {
            if (part.isNotBlank()) {
                set.add(part)
            }
        }

        return set
    }

    // Remembers that these items were handled (added, or present when
    // auto-download was turned on), so they are never added automatically.
    fun markSeen(context: Context, feed: String, items: List<RssItem>) {
        val app = context.applicationContext

        synchronized(seenLock) {
            val set = loadSeen(app, feed)

            for (item in items) {
                set.add(fingerprint(item.link))
            }

            var list = set.toList()

            if (list.size > MAX_SEEN) {
                list = list.takeLast(MAX_SEEN)
            }

            app.getSharedPreferences(PREFS_SEEN, Context.MODE_PRIVATE)
                .edit()
                .putString("seen_$feed", list.joinToString("\n"))
                .commit()
        }
    }

    // ----------------------------------------------------------- add to list

    /**
     * Adds one feed item to the downloads. Blocking (a .torrent file or a web
     * page is downloaded first), so call it from a background thread.
     * Returns null when the item was handed to the engine, or the reason why
     * it could not be added.
     */
    fun addItem(context: Context, feed: String, item: RssItem): String? {
        val app = context.applicationContext
        AppLog.init(app)

        try {
            val target = resolveTarget(app, item)

            if (target.magnet != null) {
                sendToService(
                    app,
                    Intent(app, TorrentService::class.java).putExtra("MAGNET", target.magnet)
                )
            } else if (target.file != null) {
                sendToService(
                    app,
                    Intent(app, TorrentService::class.java)
                        .putExtra("TORRENT_PATH", target.file.absolutePath)
                )
            } else {
                throw Exception("no torrent or magnet link found")
            }

            markSeen(app, feed, listOf(item))
            markAdded(app, feed, item)
            AppLog.info("RSS: added to downloads: ${item.title}")

            return null
        } catch (e: Throwable) {
            val reason = e.message ?: e.javaClass.simpleName
            AppLog.error("RSS: could not add ${item.title}: $reason")

            return reason
        }
    }

    // Public mirror of Target below, for a caller (the RSS screen) that
    // wants to resolve an item first and route it through the normal Add
    // Magnet/Add Torrent File screens so the user can pick files/folder,
    // rather than adding it to the engine immediately. Exactly one of
    // magnet/torrentPath is non-null on success.
    data class ResolvedItem(val magnet: String?, val torrentPath: String?)

    /**
     * Resolves one feed item to a magnet link or a downloaded .torrent file
     * - the same resolution addItem() does below - without adding it to the
     * engine or marking it seen/added. Blocking (may make an HTTP request),
     * so call it from a background thread. Throws with a human-readable
     * reason on failure, same as addItem().
     */
    fun resolveItemForSelection(context: Context, item: RssItem): ResolvedItem {
        val target = resolveTarget(context.applicationContext, item)
        return ResolvedItem(target.magnet, target.file?.absolutePath)
    }

    // Call once the item resolved by resolveItemForSelection() above has
    // actually been handed to the user's chosen file-selection screen and
    // they committed to downloading it (not merely opening that screen) -
    // this is what makes "Added" reflect real intent to download, matching
    // addItem()'s own success path below.
    fun markItemAdded(context: Context, feed: String, item: RssItem) {
        val app = context.applicationContext
        AppLog.init(app)
        markSeen(app, feed, listOf(item))
        markAdded(app, feed, item)
        AppLog.info("RSS: added to downloads: ${item.title}")
    }

    // What an item turned out to be: a magnet link or a saved .torrent file.
    private data class Target(val magnet: String?, val file: File?)

    // Finds something the engine can download for an item. The item's own
    // link is tried first, then the web page it came from.
    private fun resolveTarget(app: Context, item: RssItem): Target {
        val candidates = listOf(item.link.trim(), item.page.trim())
            .filter { it.isNotBlank() }
            .distinct()

        if (candidates.isEmpty()) {
            throw Exception("this item has no download link")
        }

        var lastReason = "no torrent or magnet link found"

        for (candidate in candidates) {
            try {
                return resolveAddress(app, candidate, 0)
            } catch (e: Exception) {
                lastReason = e.message ?: lastReason
            }
        }

        throw Exception(lastReason)
    }

    private fun resolveAddress(app: Context, address: String, depth: Int): Target {
        if (looksLikeMagnet(address)) {
            return Target(address.trim(), null)
        }

        if (!address.startsWith("http://", ignoreCase = true) &&
            !address.startsWith("https://", ignoreCase = true)
        ) {
            throw Exception("unsupported link: $address")
        }

        var current = address
        var redirects = 0

        while (true) {
            val connection = URL(current).openConnection() as HttpURLConnection
            connection.connectTimeout = 10000
            connection.readTimeout = 30000
            // redirects are followed by hand: some sites redirect to a magnet link
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "*/*")

            try {
                val code = connection.responseCode

                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw Exception("redirect without a target")

                    if (looksLikeMagnet(location)) {
                        return Target(location.trim(), null)
                    }

                    redirects++

                    if (redirects > 5) {
                        throw Exception("too many redirects")
                    }

                    current = URL(URL(current), location).toString()
                    continue
                }

                if (code !in 200..299) {
                    throw Exception("HTTP $code")
                }

                val bytes = readLimited(connection.inputStream, 6 * 1024 * 1024)

                // a .torrent file is a bencoded dictionary: starts with 'd'
                // and contains an "info" entry
                if (
                    bytes.size >= 20 &&
                    bytes[0] == 'd'.code.toByte() &&
                    String(bytes, Charsets.ISO_8859_1).contains("4:info")
                ) {
                    val dir = File(app.filesDir, "rss_torrents")
                    dir.mkdirs()

                    // In the app's own files, not the cache: the torrent list
                    // points at this file and the cache can be cleared.
                    val file = File(dir, "rss_${fingerprint(current)}.torrent")
                    file.writeBytes(bytes)

                    return Target(null, file)
                }

                // Not a torrent file: a web page. Look for the torrent in it.
                val page = String(bytes, Charsets.UTF_8)

                val magnet = findMagnet(page)

                if (magnet != null) {
                    return Target(magnet, null)
                }

                if (depth < 2) {
                    val torrentAddress = findTorrentHref(page, current)

                    if (torrentAddress != null && torrentAddress != current) {
                        return resolveAddress(app, torrentAddress, depth + 1)
                    }
                }

                throw Exception("no torrent or magnet link found on the page")
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun readLimited(input: java.io.InputStream, limit: Int): ByteArray {
        input.use { stream ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)

            while (true) {
                val read = stream.read(buffer)

                if (read < 0) break

                output.write(buffer, 0, read)

                if (output.size() > limit) {
                    throw Exception("the download is too large")
                }
            }

            return output.toByteArray()
        }
    }

    private fun sendToService(app: Context, intent: Intent) {
        ContextCompat.startForegroundService(app, intent)
    }

    // Adds the items of an auto-download feed that were not handled before.
    private fun autoDownloadNewItems(app: Context, feed: String, items: List<RssItem>) {
        val autoPrefs = app.getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)

        // first fetch after turning auto-download on: this is the starting
        // point, what is in the feed now is not downloaded
        if (autoPrefs.getBoolean("baseline_$feed", false)) {
            markSeen(app, feed, items)
            autoPrefs.edit().remove("baseline_$feed").commit()

            AppLog.info(
                "RSS: $feed - auto-download is on, ${items.size} existing item(s) are skipped"
            )

            return
        }

        val seen = synchronized(seenLock) { loadSeen(app, feed) }
        val unseen = items.filter { !seen.contains(fingerprint(it.link)) }

        // Only items that pass the feed's filter are downloaded. The others
        // are marked as handled, so a later change of the filter does not
        // suddenly download old items.
        val filter = loadFilter(app, feed)
        val regex = loadFilterIsRegex(app, feed)
        val fresh = unseen.filter { matchesFilter(it.title, filter, regex) }
        val skipped = unseen.filter { !matchesFilter(it.title, filter, regex) }

        if (skipped.isNotEmpty()) {
            markSeen(app, feed, skipped)
        }

        if (fresh.isEmpty()) {
            return
        }

        val batch = fresh.take(MAX_AUTO_ADD_PER_REFRESH)

        AppLog.info("RSS: $feed - auto-downloading ${batch.size} new item(s)")

        for (item in batch) {
            addItem(app, feed, item)
        }

        if (fresh.size > batch.size) {
            AppLog.info(
                "RSS: $feed - ${fresh.size - batch.size} more item(s) follow on the next refresh"
            )
        }
    }

    // ------------------------------------------------------------- interval

    fun intervalLabel(minutes: Int): String {
        return when {
            minutes <= 0 -> "Off"
            minutes < 60 -> "Every $minutes minutes"
            minutes == 60 -> "Every hour"
            minutes == 1440 -> "Every day"
            minutes % 60 == 0 -> "Every ${minutes / 60} hours"
            else -> "Every $minutes minutes"
        }
    }

    fun loadIntervalMinutes(context: Context): Int {
        val value = context.applicationContext
            .getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getInt("interval_minutes", DEFAULT_INTERVAL_MINUTES)

        return if (value < 0) DEFAULT_INTERVAL_MINUTES else value
    }

    fun saveIntervalMinutes(context: Context, minutes: Int) {
        context.applicationContext
            .getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .edit()
            .putInt("interval_minutes", minutes)
            .commit()
    }

    fun lastRefreshMillis(context: Context): Long {
        return context.applicationContext
            .getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getLong("last_refresh", 0L)
    }

    private fun saveLastRefresh(context: Context, millis: Long) {
        context.applicationContext
            .getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .edit()
            .putLong("last_refresh", millis)
            .commit()
    }

    // -------------------------------------------------------------- refresh

    fun isRefreshing(): Boolean = refreshing.get()

    // Fetches one feed, stores its items and handles auto-download.
    // Returns how many items are new. Throws when the feed cannot be read.
    private fun refreshOne(app: Context, feed: String, manual: Boolean): Int {
        val parsed = fetchFeed(feed)
        val items = parsed.items

        val settings = app.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)

        val known = loadItems(app, feed).map { fingerprint(it.link) }.toSet()
        val fresh = items.count { !known.contains(fingerprint(it.link)) }

        // the first read after the parser changed is a fresh start
        val parserChanged = settings.getInt("pv_$feed", 0) != PARSER_VERSION

        if (parsed.title.isNotBlank()) {
            settings.edit().putString("title_$feed", parsed.title).apply()
        }

        if (items.isEmpty()) {
            AppLog.warning("RSS: $feed has no items")
        } else {
            saveItems(app, feed, items)

            if (parserChanged) {
                markSeen(app, feed, items)
                AppLog.info("RSS: $feed - ${items.size} item(s) loaded")
            } else if (known.isEmpty()) {
                AppLog.info("RSS: $feed - ${items.size} item(s) loaded")
            } else if (fresh > 0) {
                AppLog.info("RSS: $feed - $fresh new item(s)")
            } else if (manual) {
                AppLog.info("RSS: $feed - no new items")
            }

            if (isAutoDownload(app, feed) && !parserChanged) {
                autoDownloadNewItems(app, feed, items)
            }
        }

        settings.edit()
            .putInt("pv_$feed", PARSER_VERSION)
            .putLong("last_$feed", System.currentTimeMillis())
            .commit()

        return if (parserChanged || known.isEmpty()) 0 else fresh
    }

    /**
     * Downloads every feed and stores the items. Blocking: call it from a
     * background thread. Returns null when another refresh is already running.
     *
     * A manual refresh writes a line for every feed to the Execution Log.
     * An automatic one only writes new items and errors, so the log is not
     * filled with "no new items" every few minutes.
     */
    fun refreshAll(context: Context, manual: Boolean): RefreshResult? {
        val app = context.applicationContext
        AppLog.init(app)

        if (!refreshing.compareAndSet(false, true)) {
            return null
        }

        try {
            val feeds = loadFeeds(app)

            if (feeds.isEmpty()) {
                return RefreshResult(0, 0, 0)
            }

            if (manual) {
                AppLog.info("RSS: refreshing ${feeds.size} feed(s)")
            }

            var ok = 0
            var failed = 0
            var newItems = 0

            for (feed in feeds) {
                try {
                    newItems += refreshOne(app, feed, manual)
                    ok++
                } catch (e: Throwable) {
                    failed++
                    AppLog.error(
                        "RSS: could not refresh $feed: " +
                                (e.message ?: e.javaClass.simpleName)
                    )
                }
            }

            saveLastRefresh(app, System.currentTimeMillis())

            if (manual) {
                if (failed > 0) {
                    AppLog.warning("RSS: refresh finished, $ok feed(s) ok, $failed failed")
                } else {
                    AppLog.info("RSS: refresh finished, $ok feed(s) ok")
                }
            }

            return RefreshResult(ok, failed, newItems)
        } finally {
            refreshing.set(false)
        }
    }

    /**
     * Refreshes a single feed (the Refresh button of a feed). Blocking.
     * Returns null when another refresh is already running.
     */
    fun refreshFeed(context: Context, feed: String, manual: Boolean): RefreshResult? {
        val app = context.applicationContext
        AppLog.init(app)

        if (!refreshing.compareAndSet(false, true)) {
            return null
        }

        try {
            return try {
                val fresh = refreshOne(app, feed, manual)

                if (manual) {
                    AppLog.info("RSS: refreshed ${feedTitle(app, feed)}")
                }

                RefreshResult(1, 0, fresh)
            } catch (e: Throwable) {
                AppLog.error(
                    "RSS: could not refresh $feed: " +
                            (e.message ?: e.javaClass.simpleName)
                )

                RefreshResult(0, 1, 0)
            }
        } finally {
            refreshing.set(false)
        }
    }

    /**
     * Called every few seconds by TorrentService. Starts a background refresh
     * when auto refresh is on and the interval has passed.
     */
    fun maybeAutoRefresh(context: Context) {
        val app = context.applicationContext

        val minutes = loadIntervalMinutes(app)
        if (minutes <= 0) return
        if (refreshing.get()) return

        val last = lastRefreshMillis(app)
        val now = System.currentTimeMillis()

        // not due yet (a clock set back counts as due, so it can never get stuck)
        if (last != 0L && now >= last && now - last < minutes * 60_000L) return

        if (loadFeeds(app).isEmpty()) return

        Thread {
            try {
                refreshAll(app, false)
            } catch (_: Throwable) {
            }
        }.start()
    }

    // ---------------------------------------------------------- feed parsing

    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) TorrentOr/1.0"

    data class ParsedFeed(
        val title: String,
        val items: List<RssItem>
    )

    private fun fetchFeed(feedUrl: String): ParsedFeed {
        val connection = URL(feedUrl).openConnection() as HttpURLConnection
        connection.connectTimeout = 10000
        connection.readTimeout = 15000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", USER_AGENT)

        try {
            connection.inputStream.use { input ->
                val parser = XmlPullParserFactory.newInstance().newPullParser()
                parser.setInput(input, null)
                return parseFeed(parser)
            }
        } finally {
            connection.disconnect()
        }
    }

    // Reads the text of the current element and leaves the parser on its end
    // tag (like nextText, but it also copes with child elements).
    private fun readText(parser: XmlPullParser): String {
        val builder = StringBuilder()
        var depth = 1

        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    if (builder.length < 30000) {
                        builder.append(parser.text)
                    }
                }
                XmlPullParser.END_DOCUMENT -> return builder.toString()
            }
        }

        return builder.toString()
    }

    /**
     * Reads an RSS or Atom feed. EVERY item is kept, even when its link is
     * only a web page (that page is searched for the torrent when the item is
     * added). The best download link of an item is chosen from:
     * a magnet tag, the link, an info hash, the enclosure, a .torrent address
     * or a magnet link written into the description.
     */
    private fun parseFeed(parser: XmlPullParser): ParsedFeed {
        val items = mutableListOf<RssItem>()

        var channelTitle = ""
        var inItem = false

        var title = ""
        var link = ""
        var guid = ""
        var magnetTag = ""
        var infoHash = ""
        var description = ""
        var enclosureUrl = ""
        var enclosureType = ""
        var enclosureLength = ""
        var sizeTag = ""

        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG) {
                val full = (parser.name ?: "").lowercase()
                val local = full.substringAfterLast(':')

                if (full == "item" || full == "entry") {
                    inItem = true
                    title = ""
                    link = ""
                    guid = ""
                    magnetTag = ""
                    infoHash = ""
                    description = ""
                    enclosureUrl = ""
                    enclosureType = ""
                    enclosureLength = ""
                    sizeTag = ""
                } else if (!inItem) {
                    if (full == "title" && channelTitle.isBlank()) {
                        channelTitle = readText(parser).trim()
                    }
                } else if (full == "title") {
                    title = readText(parser).trim()
                } else if (full == "link") {
                    val href = parser.getAttributeValue(null, "href")

                    if (href != null) {
                        // Atom: <link href="..." rel="..."/>
                        val rel = parser.getAttributeValue(null, "rel") ?: ""
                        val type = parser.getAttributeValue(null, "type") ?: ""

                        if (rel == "enclosure" || type.contains("torrent", ignoreCase = true)) {
                            if (enclosureUrl.isBlank()) {
                                enclosureUrl = href
                                enclosureType = type
                            }
                        } else if (link.isBlank()) {
                            link = href
                        }
                    } else {
                        link = readText(parser).trim()
                    }
                } else if (full == "guid" || full == "id") {
                    guid = readText(parser).trim()
                } else if (local == "magneturi" || local == "magnet") {
                    magnetTag = readText(parser).trim()
                } else if (local == "infohash") {
                    infoHash = readText(parser).trim()
                } else if (local == "contentlength" || local == "size") {
                    sizeTag = readText(parser).trim()
                } else if (
                    full == "description" || full == "summary" ||
                    full == "content" || local == "encoded"
                ) {
                    description += " " + readText(parser)
                } else if (full == "enclosure") {
                    val url = parser.getAttributeValue(null, "url") ?: ""

                    if (url.isNotBlank() && enclosureUrl.isBlank()) {
                        enclosureUrl = url
                        enclosureType = parser.getAttributeValue(null, "type") ?: ""
                        enclosureLength = parser.getAttributeValue(null, "length") ?: ""
                    }
                }
            } else if (eventType == XmlPullParser.END_TAG) {
                val full = (parser.name ?: "").lowercase()

                if (inItem && (full == "item" || full == "entry")) {
                    val page = when {
                        link.startsWith("http", ignoreCase = true) -> link
                        guid.startsWith("http", ignoreCase = true) -> guid
                        else -> ""
                    }

                    val best = chooseLink(
                        title, link, guid, magnetTag, infoHash,
                        description, enclosureUrl, enclosureType
                    )

                    val sizeText = when {
                        enclosureLength.isNotBlank() -> formatItemSize(enclosureLength)
                        sizeTag.isNotBlank() -> formatItemSize(sizeTag)
                        else -> ""
                    }

                    items.add(
                        RssItem(
                            title = title.ifBlank { "Untitled" },
                            link = best.ifBlank { page },
                            sizeText = sizeText,
                            page = page
                        )
                    )

                    inItem = false
                }
            }

            eventType = parser.next()
        }

        return ParsedFeed(channelTitle, items)
    }

    private fun looksLikeMagnet(text: String): Boolean {
        return text.trim().startsWith("magnet:", ignoreCase = true)
    }

    private fun looksLikeTorrentAddress(url: String): Boolean {
        val lower = url.trim().lowercase()

        return lower.startsWith("http") &&
                (lower.contains(".torrent") || lower.contains("/download"))
    }

    private fun chooseLink(
        title: String,
        link: String,
        guid: String,
        magnetTag: String,
        infoHash: String,
        description: String,
        enclosureUrl: String,
        enclosureType: String
    ): String {
        val text = description.replace("&amp;", "&")

        val hashMagnet = if (
            Regex("^[A-Fa-f0-9]{40}$").matches(infoHash.trim()) ||
            Regex("^[A-Za-z2-7]{32}$").matches(infoHash.trim())
        ) {
            "magnet:?xt=urn:btih:${infoHash.trim()}&dn=" +
                    java.net.URLEncoder.encode(title, "UTF-8")
        } else {
            ""
        }

        val enclosureIsTorrent = enclosureUrl.isNotBlank() && (
                enclosureType.contains("torrent", ignoreCase = true) ||
                        enclosureUrl.contains("torrent", ignoreCase = true) ||
                        enclosureType.isBlank()
                )

        val candidates = listOf(
            magnetTag.takeIf { looksLikeMagnet(it) } ?: "",
            link.takeIf { looksLikeMagnet(it) } ?: "",
            guid.takeIf { looksLikeMagnet(it) } ?: "",
            findMagnet(text) ?: "",
            hashMagnet,
            if (enclosureIsTorrent) enclosureUrl else "",
            link.takeIf { looksLikeTorrentAddress(it) } ?: "",
            findTorrentAddress(text) ?: "",
            guid.takeIf { looksLikeTorrentAddress(it) } ?: "",
            link.takeIf { it.startsWith("http", ignoreCase = true) } ?: "",
            enclosureUrl,
            guid.takeIf { it.startsWith("http", ignoreCase = true) } ?: ""
        )

        return candidates.firstOrNull { it.isNotBlank() }?.trim() ?: ""
    }

    // A magnet link written into text or HTML.
    private fun findMagnet(text: String): String? {
        val match = Regex(
            "magnet:\\?xt=urn:(?:btih|btmh):[A-Za-z0-9:]+[^\\s\"'<>]*",
            RegexOption.IGNORE_CASE
        ).find(text)

        return match?.value?.replace("&amp;", "&")
    }

    // A full http(s) address of a .torrent file written into text or HTML.
    private fun findTorrentAddress(text: String): String? {
        val match = Regex(
            "https?://[^\\s\"'<>]+\\.torrent(?:\\?[^\\s\"'<>]*)?",
            RegexOption.IGNORE_CASE
        ).find(text)

        return match?.value?.replace("&amp;", "&")
    }

    // href="....torrent" in a page, also relative ones.
    private fun findTorrentHref(html: String, baseUrl: String): String? {
        val match = Regex(
            "href\\s*=\\s*[\"']([^\"']+\\.torrent[^\"']*)[\"']",
            RegexOption.IGNORE_CASE
        ).find(html)

        if (match != null) {
            val href = match.groupValues[1].replace("&amp;", "&")

            return try {
                URL(URL(baseUrl), href).toString()
            } catch (_: Throwable) {
                null
            }
        }

        return findTorrentAddress(html)
    }

    private fun formatItemSize(length: String): String {
        val trimmed = length.trim()
        val bytes = trimmed.toLongOrNull()

        // e.g. "1.4 GiB" from feeds that already write the size as text
        if (bytes == null) {
            return if (trimmed.isBlank()) "" else "Size: $trimmed"
        }

        if (bytes <= 0L) return ""

        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0

        val text = when {
            gb >= 1 -> String.format("%.2f GB", gb)
            mb >= 1 -> String.format("%.2f MB", mb)
            kb >= 1 -> String.format("%.2f KB", kb)
            else -> "$bytes B"
        }

        return "Size: $text"
    }
}

/**
 * Website icons (favicons) for the RSS feed cards and the Tracker Host list.
 *
 * An icon is downloaded once per site, scaled down and kept on the phone, so
 * the lists load fast and work offline. A site without an icon (many
 * trackers are plain servers with no web page) is remembered for three days
 * and shows the normal generic icon meanwhile.
 */
object SiteIcons {
    private const val MAX_PX = 96
    private const val RETRY_MS = 3L * 24 * 60 * 60 * 1000

    private val versionCounter = java.util.concurrent.atomic.AtomicInteger(0)

    // Goes up every time a new icon is saved, so a list can tell it should
    // redraw to show it.
    fun version(): Int = versionCounter.get()

    private val memory = java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap>()
    private val pending = java.util.Collections.synchronizedSet(HashSet<String>())
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(2)

    // The host of a feed or tracker address, or "" when it should not get an
    // icon (no address, an IP address, a name without a dot).
    fun hostOf(address: String): String {
        var text = address.trim()
        val scheme = text.indexOf("://")
        if (scheme >= 0) text = text.substring(scheme + 3)
        text = text.substringBefore('/').substringBefore('?').substringBefore('#')
        text = text.substringAfterLast('@').substringBefore(':').lowercase().trim('.')
        if (text.isEmpty() || !text.contains('.')) return ""
        if (!Regex("^[a-z0-9.-]+$").matches(text)) return ""
        if (Regex("^[0-9.]+$").matches(text)) return ""
        if (text.endsWith(".local") || text.endsWith(".lan") || text.endsWith(".onion") || text.endsWith(".i2p")) return ""
        return text
    }

    private fun dir(context: Context): File {
        val d = File(context.applicationContext.filesDir, "site_icons")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun file(context: Context, host: String) = File(dir(context), host + ".png")
    private fun marker(context: Context, host: String) = File(dir(context), host + ".none")

    // The host itself, then its parent names ("tracker.example.org" ->
    // "example.org"), at most three tries.
    private fun candidates(host: String): List<String> {
        val labels = host.split('.')
        val out = ArrayList<String>()
        var i = 0
        while (i <= labels.size - 2 && out.size < 3) {
            val rest = labels.subList(i, labels.size)
            val shortSuffix = rest.size == 2 && rest[1].length == 2 &&
                rest[0] in setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne")
            if (!shortSuffix) out.add(rest.joinToString("."))
            i++
        }
        return out
    }

    // The saved icon, or null. When there is none yet (and a recent attempt
    // has not already failed) a download starts in the background.
    fun cached(context: Context, host: String): android.graphics.Bitmap? {
        if (host.isEmpty()) return null
        memory[host]?.let { return it }
        val f = file(context, host)
        if (f.exists()) {
            val bmp = try {
                android.graphics.BitmapFactory.decodeFile(f.absolutePath)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                memory[host] = bmp
                return bmp
            }
        }
        startFetch(context, host)
        return null
    }

    // The saved icon as PNG bytes for the Web UI. Waits for a download that
    // is needed, up to about eight seconds; null when the site has no icon.
    fun pngBytes(context: Context, host: String): ByteArray? {
        if (host.isEmpty()) return null
        val f = file(context, host)
        if (!f.exists()) {
            val m = marker(context, host)
            if (m.exists() && System.currentTimeMillis() - m.lastModified() < RETRY_MS) return null
            fetchNow(context, host)
        }
        return try {
            if (f.exists()) f.readBytes() else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun startFetch(context: Context, host: String) {
        val m = marker(context, host)
        if (m.exists() && System.currentTimeMillis() - m.lastModified() < RETRY_MS) return
        if (!pending.add(host)) return
        val app = context.applicationContext
        try {
            pool.execute {
                try {
                    fetchNow(app, host)
                } catch (_: Throwable) {
                } finally {
                    pending.remove(host)
                }
            }
        } catch (_: Throwable) {
            pending.remove(host)
        }
    }

    private fun fetchNow(context: Context, host: String) {
        val app = context.applicationContext
        for (c in candidates(host)) {
            val bmp = try {
                downloadIcon(c)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                try {
                    val big = maxOf(bmp.width, bmp.height)
                    val shown = if (big > MAX_PX) {
                        val scale = MAX_PX.toFloat() / big
                        android.graphics.Bitmap.createScaledBitmap(
                            bmp,
                            maxOf(1, (bmp.width * scale).toInt()),
                            maxOf(1, (bmp.height * scale).toInt()),
                            true
                        )
                    } else bmp
                    val tmp = File(dir(app), "$host.tmp")
                    java.io.FileOutputStream(tmp).use {
                        shown.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                    val target = file(app, host)
                    if (target.exists()) target.delete()
                    tmp.renameTo(target)
                    memory[host] = shown
                    marker(app, host).delete()
                    versionCounter.incrementAndGet()
                    return
                } catch (_: Throwable) {
                }
            }
        }
        // Nothing found: remember it, so the lists do not keep trying.
        try {
            val m = marker(app, host)
            m.writeText("none")
            m.setLastModified(System.currentTimeMillis())
        } catch (_: Throwable) {
        }
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 6000
        conn.readTimeout = 6000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
        )
        return conn
    }

    private fun readLimited(conn: HttpURLConnection, limit: Int): ByteArray? {
        if (conn.responseCode !in 200..299) return null
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        conn.inputStream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > limit) return null
            }
        }
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray?): android.graphics.Bitmap? {
        if (bytes == null || bytes.size < 16) return null
        val bmp: android.graphics.Bitmap = (try {
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        }) ?: return null
        return if (bmp.width >= 8 && bmp.height >= 8) bmp else null
    }

    // Tries /favicon.ico first, then the icon the home page points to.
    private fun downloadIcon(site: String): android.graphics.Bitmap? {
        val direct = try {
            val conn = open("https://$site/favicon.ico")
            try {
                decode(readLimited(conn, 512 * 1024))
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
        if (direct != null) return direct

        val html: String = (try {
            val conn = open("https://$site/")
            try {
                val bytes = readLimited(conn, 200 * 1024)
                if (bytes == null) null else String(bytes, Charsets.UTF_8)
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }) ?: return null

        val base = "https://$site/"
        for (tag in Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html)) {
            val t = tag.value
            val rel = Regex("rel\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
                .find(t)?.groupValues?.get(1)?.lowercase() ?: continue
            if (!rel.contains("icon")) continue
            val href = Regex("href\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
                .find(t)?.groupValues?.get(1) ?: continue
            val resolved = try {
                URL(URL(base), href).toString()
            } catch (_: Throwable) {
                continue
            }
            if (!resolved.startsWith("https://")) continue
            val bmp = try {
                val conn = open(resolved)
                try {
                    decode(readLimited(conn, 512 * 1024))
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) return bmp
        }
        return null
    }

    // The icon as a small rounded picture on a light tile, so dark icons
    // stay visible on the dark app background. Null when there is no icon.
    fun tile(
        context: Context,
        host: String,
        sizePx: Int,
        radiusPx: Float
    ): android.graphics.drawable.Drawable? {
        val icon = cached(context, host) ?: return null
        val out = android.graphics.Bitmap.createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.color = android.graphics.Color.parseColor("#ECEFF4")
        canvas.drawRoundRect(android.graphics.RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), radiusPx, radiusPx, paint)
        val inset = sizePx * 0.14f
        val box = sizePx - 2 * inset
        val scale = minOf(box / icon.width, box / icon.height)
        val w = icon.width * scale
        val h = icon.height * scale
        val left = (sizePx - w) / 2f
        val top = (sizePx - h) / 2f
        val bitmapPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(icon, null, android.graphics.RectF(left, top, left + w, top + h), bitmapPaint)
        val d = android.graphics.drawable.BitmapDrawable(context.resources, out)
        d.setBounds(0, 0, sizePx, sizePx)
        return d
    }
}
