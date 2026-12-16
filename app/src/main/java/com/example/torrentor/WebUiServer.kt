package com.example.torrentor

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.StatFs
import android.util.Base64
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Security
import java.security.cert.Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.security.cert.X509Certificate

/**
 * Feature: Web UI - a small built-in HTTP(S) server so TorrentOr can be
 * viewed and controlled from a browser on the same Wi-Fi/LAN, or from
 * outside it (see the "Web UI" screen for the remote-access and security
 * notes shown there) - no separate app, no cloud account (plain
 * java.net sockets, one short-lived thread per request). Off by
 * default; turned on/off and configured (username, password, port,
 * HTTPS) from that screen. Every route requires HTTP Basic Auth against
 * the saved username/password - a request with none saved yet, or the
 * wrong ones, is refused.
 *
 * Request parsing reads headers as raw bytes (1 byte = 1 char, same as
 * HTTP's own header syntax - never a multi-byte text decoder), then reads
 * exactly Content-Length raw bytes for the body. That is what lets this
 * same server accept a binary .torrent upload (handleUploadTorrent) and a
 * small JSON body (handleAdd, handleAddTorrentPath) through one code
 * path without corrupting either.
 *
 * HTTPS (optional, see start()): rather than ship one fixed certificate
 * with the app (which every install would then share, including its
 * private key), each device generates its OWN self-signed certificate
 * the first time HTTPS is turned on, and keeps it in a small PKCS12
 * keystore file inside this app's own private storage (never shared
 * with any other app). An earlier version tried to generate this key
 * straight in AndroidKeyStore, but that combination doesn't reliably
 * work for a plain javax.net.ssl TLS server across real devices, so the
 * key pair and certificate (built with Bouncy Castle, a well-established
 * pure-Java crypto library with no native code) are generated and held
 * as an ordinary software key instead - still private to this app, just
 * not hardware-backed. Being self-signed, a browser will show a
 * one-time "not private"/"certificate not trusted" warning to click
 * through on each new device that connects; that warning is expected
 * and is about this being self-signed, not a sign anything is wrong.
 */
object WebUiServer {

    private const val TLS_KEYSTORE_FILE = "webui_tls_keystore.p12"
    private const val TLS_KEY_ALIAS = "webui_tls"

    // Only protects the keystore FILE's own internal format - that file
    // already lives in this app's private storage, which the OS already
    // keeps other apps out of, so this does not need to be a secret.
    private val TLS_KEYSTORE_PASSWORD = "torrentor-webui".toCharArray()

    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    @Volatile private var running = false
    private var appContext: Context? = null
    @Volatile private var boundPort = 0
    @Volatile private var usingHttps = false

    fun isRunning(): Boolean = running

    fun currentPort(): Int = boundPort

    fun isHttps(): Boolean = usingHttps

    fun webUiPrefs(context: Context) =
        context.applicationContext.getSharedPreferences("web_ui", Context.MODE_PRIVATE)

    // Feature: magnet file selection. A torrent added via
    // /api/add_magnet_metadata exists in libtorrent (it has to, to fetch
    // metadata) but must not show up as a card in the list - the user
    // should only ever see it appear once they press Download. Tracked
    // by (normalized) info-hash, never by list index, since index is
    // just a position in g_handles and shifts whenever any torrent
    // anywhere in the list is removed - see the project's standing rule
    // on this. buildStatusJson() filters these out; handleConfirmMagnet
    // clears the entry (now a real torrent) and so does removing it
    // (handleTorrentAction's REMOVE_TORRENT - the magnet flow's own
    // Cancel button goes through that same route).
    private val pendingMagnetHashes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // Returns null on success, or an error message (e.g. "port already in use").
    // If useHttps is true but setting up the self-signed certificate fails
    // for any reason, this falls back to plain HTTP rather than refusing
    // to start the server at all - isHttps() afterward tells you which one
    // actually came up.
    fun start(context: Context, port: Int, useHttps: Boolean = false): String? {
        if (running) return null

        val app = context.applicationContext
        appContext = app

        var https = false

        val socket = try {
            if (useHttps) {
                try {
                    val created = createHttpsServerSocket(app, port)
                    https = true
                    created
                } catch (e: Throwable) {
                    AppLog.error(
                        "Web UI: could not set up HTTPS (${e.message ?: e.javaClass.simpleName}), " +
                                "starting with plain HTTP instead"
                    )
                    ServerSocket(port)
                }
            } else {
                ServerSocket(port)
            }
        } catch (e: Throwable) {
            val message = e.message ?: "Could not open port $port"
            AppLog.error("Web UI: could not start on port $port: $message")
            return message
        }

        serverSocket = socket
        boundPort = port
        usingHttps = https
        running = true

        serverThread = Thread {
            while (running) {
                val client = try {
                    socket.accept()
                } catch (_: Throwable) {
                    null
                } ?: break

                Thread {
                    try {
                        handleClient(app, client)
                    } catch (_: Throwable) {
                        // One bad/odd request must never take the server down.
                    } finally {
                        try {
                            client.close()
                        } catch (_: Throwable) {
                        }
                    }
                }.start()
            }
        }

        serverThread?.isDaemon = true
        serverThread?.start()

        AppLog.info("Web UI: started on port $port (${if (https) "HTTPS" else "HTTP"})")
        return null
    }

    // Builds (and, on first use, generates) a self-signed TLS server
    // socket, from a key+certificate kept in this app's own PKCS12
    // keystore file. See the class doc above for why this generates its
    // own key rather than shipping one fixed key with the app, and for
    // why it's a plain software key rather than an AndroidKeyStore one.
    private fun createHttpsServerSocket(context: Context, port: Int): ServerSocket {
        val keyManagers = getOrCreateHttpsKeyManagers(context)

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(keyManagers, null, null)

        // createServerSocket(port) binds immediately to all interfaces,
        // the same as plain ServerSocket(port) above.
        return sslContext.serverSocketFactory.createServerSocket(port)
    }

    // Every IP address a browser might actually type into its address
    // bar to reach this device right now: loopback, every non-loopback
    // IPv4 address on any interface (the Wi-Fi IP, most commonly), and
    // the saved Tailscale IP if one is set. Modern browsers (Chrome
    // included) ignore a certificate's CN entirely for hostname
    // matching and only trust its Subject Alternative Name list - a
    // SAN-less cert (what this used to generate) is rejected outright,
    // with no "proceed anyway" option, which is exactly the "handshake
    // failed / connection refused" bug this fixes.
    private fun currentSanAddresses(context: Context): Set<String> {
        val addresses = mutableSetOf("127.0.0.1")

        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()

            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue

                val ifaceAddresses = iface.inetAddresses
                while (ifaceAddresses.hasMoreElements()) {
                    val address = ifaceAddresses.nextElement()
                    if (!address.isLoopbackAddress && address is java.net.Inet4Address) {
                        address.hostAddress?.let { addresses.add(it) }
                    }
                }
            }
        } catch (_: Throwable) {
        }

        val tailscaleIp = webUiPrefs(context)
            .getString("tailscale_ip", "")
            ?.trim()

        if (!tailscaleIp.isNullOrBlank()) {
            addresses.add(tailscaleIp)
        }

        return addresses
    }

    // True only if every address in requiredAddresses is already covered
    // by the stored certificate's own SAN list - i.e. the cert on disk
    // is still good enough and doesn't need regenerating.
    private fun certCoversAddresses(certificate: X509Certificate, requiredAddresses: Set<String>): Boolean {
        val sanEntries = try {
            certificate.subjectAlternativeNames
        } catch (_: Throwable) {
            null
        } ?: return false

        val covered = mutableSetOf<String>()
        for (entry in sanEntries) {
            val value = (entry as? List<*>)?.getOrNull(1) as? String
            if (value != null) covered.add(value)
        }

        return requiredAddresses.all { covered.contains(it) }
    }

    private fun getOrCreateHttpsKeyManagers(context: Context): Array<KeyManager> {
        val keystoreFile = File(context.filesDir, TLS_KEYSTORE_FILE)
        val keyStore = KeyStore.getInstance("PKCS12")
        val requiredAddresses = currentSanAddresses(context)

        var needsGeneration = !keystoreFile.exists()

        if (!needsGeneration) {
            try {
                FileInputStream(keystoreFile).use { keyStore.load(it, TLS_KEYSTORE_PASSWORD) }

                val existingCert = keyStore.getCertificate(TLS_KEY_ALIAS) as? X509Certificate

                if (existingCert == null || !certCoversAddresses(existingCert, requiredAddresses)) {
                    // Missing an address this device can now be reached at
                    // (a new Tailscale IP was just entered, or the Wi-Fi IP
                    // changed) - the old cert would just fail the same way
                    // again, so replace it with one that covers what's
                    // needed now.
                    needsGeneration = true
                }
            } catch (_: Throwable) {
                needsGeneration = true
            }
        }

        if (needsGeneration) {
            keyStore.load(null, TLS_KEYSTORE_PASSWORD)

            // Android ships its own cut-down security provider already
            // registered under the name "BC" (unrelated to this app),
            // which has no X.509 CertificateFactory of its own - asking
            // for "BC" then fails with "X.509 not found" unless the real
            // Bouncy Castle provider (from the bcprov/bcpkix dependency)
            // replaces it first.
            if (Security.getProvider("BC") !is BouncyCastleProvider) {
                Security.removeProvider("BC")
                Security.insertProviderAt(BouncyCastleProvider(), 1)
            }

            val keyPairGenerator = KeyPairGenerator.getInstance("RSA")
            keyPairGenerator.initialize(2048)
            val keyPair = keyPairGenerator.generateKeyPair()

            val subject = X500Name("CN=TorrentOr")
            val serial = BigInteger.valueOf(System.currentTimeMillis())
            val notBefore = Date()
            val notAfter = Date(notBefore.time + 30L * 365 * 24 * 60 * 60 * 1000)

            val certBuilder = JcaX509v3CertificateBuilder(
                subject, serial, notBefore, notAfter, subject, keyPair.public
            )

            val sanNames = requiredAddresses.map { GeneralName(GeneralName.iPAddress, it) }.toMutableList()
            sanNames.add(GeneralName(GeneralName.dNSName, "localhost"))
            certBuilder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(sanNames.toTypedArray()))

            val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
            val certHolder = certBuilder.build(signer)
            val certificate = JcaX509CertificateConverter().setProvider("BC").getCertificate(certHolder)

            keyStore.setKeyEntry(
                TLS_KEY_ALIAS,
                keyPair.private,
                TLS_KEYSTORE_PASSWORD,
                arrayOf<Certificate>(certificate)
            )

            FileOutputStream(keystoreFile).use { keyStore.store(it, TLS_KEYSTORE_PASSWORD) }
        }

        val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keyManagerFactory.init(keyStore, TLS_KEYSTORE_PASSWORD)
        return keyManagerFactory.keyManagers
    }

    fun stop() {
        if (!running && serverSocket == null) return

        running = false
        usingHttps = false

        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }

        serverSocket = null
        serverThread = null
        boundPort = 0

        AppLog.info("Web UI: stopped")
    }

    // ---------------------------------------------------------- request handling

    private val handshakeLogLock = Any()
    private var handshakeFailCount = 0
    private var lastHandshakeLogMs = 0L

    private fun handleClient(context: Context, client: Socket) {
        client.soTimeout = 20000

        // For an HTTPS connection, force the TLS handshake here (rather
        // than letting it happen lazily on first read/write) and log the
        // real reason if it fails - a failure here was previously
        // swallowed silently by the generic catch around this whole
        // function, which is why a broken handshake just looked like a
        // closed connection with no clue in the Execution Log.
        if (client is javax.net.ssl.SSLSocket) {
            try {
                client.startHandshake()
            } catch (e: Throwable) {
                // A browser that does not trust the certificate opens several
                // connections at once and every one fails. Log the first one
                // in full, then at most one note a minute with a count, so
                // the Execution Log is not flooded.
                var note: String? = null
                synchronized(handshakeLogLock) {
                    handshakeFailCount++
                    val now = System.currentTimeMillis()
                    if (now - lastHandshakeLogMs > 60_000L) {
                        val count = handshakeFailCount
                        handshakeFailCount = 0
                        lastHandshakeLogMs = now
                        note = "Web UI: HTTPS handshake failed (${e.javaClass.simpleName}: " +
                                "${e.message ?: "no message"})" +
                                (if (count > 1) " - $count failed handshakes since the last note, " +
                                        "usually a browser that does not trust the certificate" else "")
                    }
                }
                note?.let { AppLog.error(it) }
                return
            }
        }

        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()

        val requestLine = readHeaderLine(input) ?: return
        val requestParts = requestLine.split(" ")
        if (requestParts.size < 2) return

        val method = requestParts[0]
        val fullPath = requestParts[1]
        val path = fullPath.substringBefore("?")
        val query = if (fullPath.contains("?")) fullPath.substringAfter("?") else ""

        val headers = mutableMapOf<String, String>()

        while (true) {
            val line = readHeaderLine(input) ?: break
            if (line.isEmpty()) break

            val separator = line.indexOf(":")
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase()] =
                    line.substring(separator + 1).trim()
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = if (contentLength > 0) readExactBytes(input, contentLength) else ByteArray(0)

        if (!isAuthorized(context, headers["authorization"])) {
            sendUnauthorized(output)
            return
        }

        try {
            when {
                method == "GET" && path == "/" ->
                    sendHtml(output, INDEX_HTML.replace("__APP_VERSION__", webAppVersionName(context)))

                method == "GET" && path == "/api/status" ->
                    sendJson(output, buildStatusJson(context))

                // Feature: "Global Statistics" - same "global_stats"
                // prefs TorrentService writes to and MainActivity's own
                // Statistics screen (buildQBittorrentGlobalStatisticsText)
                // reads, so it's always the same numbers as the app.
                method == "GET" && path == "/api/global_statistics" ->
                    handleGlobalStatistics(context, output)

                // Feature: "Storage Space" tab - same figures, same
                // "storage_settings" threshold pref and same red-below-
                // threshold rule as the app's own Storage Space screen.
                method == "GET" && path == "/api/storage_space" ->
                    handleStorageSpace(context, output)

                // Port Forwarding Status screen (same text as the app's)
                // and the file Rename / Delete of the long-press menu.
                method == "GET" && path == "/api/port_forwarding" ->
                    handlePortForwarding(output)

                // "Check for updates": reports only, never installs.
                method == "GET" && path == "/api/check_update" ->
                    handleCheckUpdate(context, output)

                method == "GET" && path == "/api/release_notes" ->
                    handleReleaseNotes(context, output)

                // Speed graph history for the Period choice (same recorded
                // history the app's own graph uses).
                method == "GET" && path == "/api/speed_history" ->
                    handleSpeedHistory(context, parseQueryParam(query, "period"), output)

                method == "GET" && path == "/api/library" ->
                    sendJson(output, buildLibraryJson(context))

                method == "POST" && path == "/api/library_rename" ->
                    handleLibraryRename(String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/torrent_file_rename" ->
                    handleFileRename(String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "GET" && path == "/api/mediainfo" ->
                    handleMediaInfo(
                        parseQueryParam(query, "index")?.toIntOrNull(),
                        parseQueryParam(query, "file")?.toIntOrNull(),
                        parseQueryParam(query, "mode") == "light",
                        output
                    )

                method == "POST" && path == "/api/torrent_file_delete" ->
                    handleFileDelete(String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/storage_threshold" ->
                    handleSetStorageThreshold(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: "Execution Log" - same AppLog entries the
                // app's own Execution Log screen shows (shared process,
                // same in-memory/on-disk log), filtered by level.
                method == "GET" && path == "/api/execution_log" ->
                    handleExecutionLog(context, parseQueryParam(query, "levels"), output)

                method == "POST" && path == "/api/execution_log/clear" ->
                    handleExecutionLogClear(output)

                // Feature: Online Search - same OnlineSearchManager/
                // OnlineSearchAdder the app's own Online Search screen
                // uses (same providers, same enabled/disabled prefs),
                // just driven from the Web UI instead of an Activity.
                method == "POST" && path == "/api/online_search" ->
                    handleOnlineSearch(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "GET" && path == "/api/online_search_poll" ->
                    handleOnlineSearchPoll(parseQueryParam(query, "id"), parseQueryParam(query, "v"), output)

                method == "POST" && path == "/api/online_search_cancel" ->
                    handleOnlineSearchCancel(output)

                method == "GET" && path == "/api/online_search_history" ->
                    handleOnlineSearchHistory(context, output)

                method == "POST" && path == "/api/online_search_history_remove" -> {
                    SearchHistory.remove(
                        context,
                        extractJsonStringField(String(bodyBytes, StandardCharsets.UTF_8), "query") ?: ""
                    )
                    handleOnlineSearchHistory(context, output)
                }

                method == "POST" && path == "/api/online_search_history_clear" -> {
                    SearchHistory.clear(context)
                    handleOnlineSearchHistory(context, output)
                }

                method == "GET" && path == "/api/online_search_providers" ->
                    handleOnlineSearchProviders(context, output)

                method == "POST" && path == "/api/online_search_provider_set" ->
                    handleOnlineSearchProviderSet(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/online_search_provider_test" ->
                    handleOnlineSearchProviderTest(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: Notification Settings - same NotificationSettings
                // prefs the app's own Notifications screen uses.
                method == "GET" && path == "/api/notification_settings" ->
                    handleNotificationSettingsGet(context, output)

                method == "GET" && path == "/api/backup" ->
                    handleBackupDownload(context, output)

                method == "POST" && path == "/api/restore_preview" ->
                    handleRestorePreview(context, bodyBytes, output)

                method == "POST" && path == "/api/restore" ->
                    handleRestore(context, query, bodyBytes, output)

                method == "POST" && path == "/api/queue_move" ->
                    handleQueueMove(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/notification_settings" ->
                    handleNotificationSettingsSet(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/online_search_resolve" ->
                    handleOnlineSearchResolve(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: RSS Feeds - same RssManager the app's own RSS
                // screen uses (same stored feed list, cached items,
                // auto-download settings and auto-refresh interval).
                method == "GET" && path == "/api/rss/feeds" ->
                    handleRssFeeds(context, output)

                method == "POST" && path == "/api/rss/add_feed" ->
                    handleRssAddFeed(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/rss/save_feed" ->
                    handleRssSaveFeed(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/rss/remove_feed" ->
                    handleRssRemoveFeed(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/rss/refresh" ->
                    handleRssRefresh(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/rss/set_auto" ->
                    handleRssSetAuto(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/rss/add_existing" ->
                    handleRssAddExisting(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/rss/forget_added" ->
                    handleRssForgetAdded(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "GET" && path == "/api/rss/items" ->
                    handleRssItems(context, parseQueryParam(query, "feed"), output)

                method == "POST" && path == "/api/rss/resolve_item" ->
                    handleRssResolveItem(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/rss/mark_added" ->
                    handleRssMarkAdded(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "GET" && path == "/api/rss/interval" ->
                    handleRssGetInterval(context, output)

                method == "POST" && path == "/api/rss/interval" ->
                    handleRssSetInterval(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: Save Folder - same "save_folder_settings" (global
                // default) and "torrent_save_folders" (per-torrent override)
                // prefs the app's own Save Folder screen and per-torrent
                // "Change Save Folder" button use. A per-torrent change
                // always goes through moveTorrentStorage(), same as the app.
                method == "GET" && path == "/api/save_folder" ->
                    handleGetSaveFolderApi(context, output)

                method == "POST" && path == "/api/save_folder" ->
                    handleSetSaveFolder(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "GET" && path == "/api/torrent_save_folder" ->
                    handleGetTorrentSaveFolder(context, parseQueryParam(query, "index")?.toIntOrNull(), output)

                method == "POST" && path == "/api/torrent_save_folder" ->
                    handleSetTorrentSaveFolder(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: graphical folder picker for the Save Folder
                // panels - lists subfolders of a path, and creates a new
                // one, same plain File browsing as the app's own
                // showFolderPickerDialog/showCreateFolderDialog.
                method == "GET" && path == "/api/browse_folder" ->
                    handleBrowseFolder(context, parseQueryParam(query, "path"), output)

                method == "POST" && path == "/api/create_folder" ->
                    handleCreateFolder(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: direct (HTTP/HTTPS) downloads. All the logic is in
                // DirectWebApi (DirectDownloadManager.kt), the same engine the
                // app's Direct Download screens use; this only forwards.
                method == "GET" && path == "/api/direct/file" ->
                    handleDirectFile(context, parseQueryParam(query, "id"), headers["range"], output)

                method == "GET" && path == "/api/direct/stream" ->
                    handleDirectStream(context, parseQueryParam(query, "id"), headers["range"], output)

                path.startsWith("/api/direct/") && (method == "GET" || method == "POST") ->
                    handleDirectApi(
                        context, method, path.removePrefix("/api/direct/"),
                        parseQueryParam(query, "id"), String(bodyBytes, StandardCharsets.UTF_8), output
                    )

                method == "POST" && path == "/api/add" ->
                    handleAdd(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/upload_torrent" ->
                    handleUploadTorrent(context, bodyBytes, output)

                method == "POST" && path == "/api/fetch_torrent_url" ->
                    handleFetchTorrentUrl(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/add_torrent_path" ->
                    handleAddTorrentPath(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: file selection for magnets, the magnet-link
                // equivalent of upload_torrent/add_torrent_path above -
                // fetch metadata (paused), let the browser poll until the
                // file list is ready, then confirm which files to
                // download. See MainActivity's showMagnetMetadataScreen/
                // showMagnetFileSelection for the in-app version this
                // mirrors.
                method == "POST" && path == "/api/add_magnet_metadata" ->
                    handleAddMagnetMetadata(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "GET" && (path == "/api/magnet_files" || path == "/api/torrent_files") ->
                    handleFilesList(context, parseQueryParam(query, "index")?.toIntOrNull(), output)

                method == "POST" && path == "/api/confirm_magnet" ->
                    handleConfirmMagnet(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: the Web UI's "Peers" tab - the per-peer list
                // (IP, client software, TCP/uTP, progress, speeds) for
                // this whole torrent, same as MainActivity's own Peers
                // screen. Reuses TorrentNative.getTorrentPeers as-is,
                // which already returns a ready-to-display text block.
                method == "GET" && path == "/api/torrent_peers" ->
                    handleTorrentPeers(parseQueryParam(query, "index")?.toIntOrNull(), output)

                // Feature: "Trackers" and "Web Seeds" tabs - same text
                // MainActivity's own Trackers/Web Seeds buttons show,
                // built exactly the same way (same fallback chain).
                method == "GET" && path == "/api/torrent_trackers" ->
                    handleTorrentTrackers(parseQueryParam(query, "index")?.toIntOrNull(), output)

                method == "POST" && path == "/api/torrent_tracker_add" ->
                    handleTrackerAdd(String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/torrent_tracker_remove" ->
                    handleTrackerRemove(String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/torrent_peer_add" ->
                    handlePeerAdd(String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "GET" && path == "/api/tracker_hosts" ->
                    handleTrackerHosts(output)

                // Website icon of a feed or tracker host (saved on the phone).
                method == "GET" && path == "/api/siteicon" ->
                    handleSiteIcon(context, parseQueryParam(query, "host"), output)

                method == "GET" && path == "/api/torrent_webseeds" ->
                    handleTorrentWebSeeds(parseQueryParam(query, "index")?.toIntOrNull(), output)

                // Feature: "Statistics" and "Comment" tabs - same text
                // MainActivity's own Statistics/Comment buttons show.
                method == "GET" && path == "/api/torrent_statistics" ->
                    handleTorrentStatistics(context, parseQueryParam(query, "index")?.toIntOrNull(), output)

                method == "GET" && path == "/api/torrent_comment" ->
                    handleTorrentComment(parseQueryParam(query, "index")?.toIntOrNull(), output)

                // Feature: "General", "Pieces" and "Swarm Health" tabs -
                // same text MainActivity's own General/Pieces/Swarm
                // buttons show (General also mirrors showGeneralDetails'
                // exact field list and sourcing, including the
                // "torrent_dates" Added/Completed lines).
                method == "GET" && path == "/api/torrent_general" ->
                    handleTorrentGeneral(context, parseQueryParam(query, "index")?.toIntOrNull(), output)

                method == "GET" && path == "/api/torrent_pieces" ->
                    handleTorrentPieces(parseQueryParam(query, "index")?.toIntOrNull(), output)

                method == "GET" && path == "/api/torrent_piece_availability" -> {
                    val idx = parseQueryParam(query, "index")?.toIntOrNull()
                    if (idx == null) {
                        sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
                    } else {
                        val avail = try {
                            TorrentNative.getTorrentPieceAvailability(idx)
                        } catch (_: Throwable) {
                            ""
                        }
                        val copies = try {
                            TorrentNative.getTorrentAvailability(idx)
                        } catch (_: Throwable) {
                            "0"
                        }
                        sendJson(output, "{\"ok\":true,\"avail\":${jsonString(avail)},\"copies\":${jsonString(copies)}}")
                    }
                }

                method == "GET" && path == "/api/torrent_swarmhealth" ->
                    handleTorrentSwarmHealth(parseQueryParam(query, "index")?.toIntOrNull(), output)

                // Feature: the app's torrent-detail action buttons (Copy Magnet,
                // Copy Hash, Sequential Download, First/Last Piece Priority,
                // Save as .torrent File) for the Web UI's General tab.
                method == "GET" && path == "/api/torrent_info" ->
                    handleTorrentInfo(parseQueryParam(query, "index")?.toIntOrNull(), output)

                method == "GET" && path == "/api/torrent_piece_settings" ->
                    handleGetPieceSettings(parseQueryParam(query, "index")?.toIntOrNull(), output)

                method == "POST" && path == "/api/torrent_piece_settings" ->
                    handleSetPieceSettings(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                method == "POST" && path == "/api/save_torrent_file" ->
                    handleSaveTorrentFile(String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: Force Recheck / Force Reannounce - same native
                // calls as MainActivity's own buttons. Fire-and-forget,
                // like the app's own versions (no return value to report).
                method == "POST" && path.startsWith("/api/force_recheck/") ->
                    handleForceAction(
                        "recheck",
                        path.removePrefix("/api/force_recheck/").toIntOrNull(),
                        output
                    )

                method == "POST" && path.startsWith("/api/force_reannounce/") ->
                    handleForceAction(
                        "reannounce",
                        path.removePrefix("/api/force_reannounce/").toIntOrNull(),
                        output
                    )

                // Feature: change which files download on a torrent that's
                // already been added (not just at add-time) - the Web UI
                // equivalent of MainActivity's "Apply File Selection"
                // button in its Files tab. Reuses the exact same native
                // call and the same "file_priorities" prefs file, so a
                // selection made here is picked up by the app too.
                method == "POST" && path == "/api/set_file_priorities" ->
                    handleSetFilePriorities(context, String(bodyBytes, StandardCharsets.UTF_8), output)

                // Feature: view/play/download a torrent's files from the
                // browser. /stream is for inline viewing (a <video>/
                // <audio> element, a text viewer, an <img>) and sets
                // Content-Disposition: inline; /download forces a save-
                // to-device prompt instead. Both support byte-range
                // requests (handleFileServe), which is what lets a video
                // or audio element seek, rather than only ever play from
                // the start.
                // Free-space check the Stream button runs before starting playback.
                method == "GET" && path == "/api/stream_check" -> {
                    val tIdx = parseQueryParam(query, "index")?.toIntOrNull()
                    val fIdx = parseQueryParam(query, "file")?.toIntOrNull()
                    val problem = if (tIdx != null && fIdx != null) {
                        StreamSupport.spaceProblem(tIdx, fIdx)
                    } else {
                        "Bad request"
                    }
                    if (problem == null) {
                        sendJson(output, "{\"ok\":true}")
                    } else {
                        sendJson(output, "{\"ok\":false,\"low\":true,\"error\":\"" + problem.replace("\"", "'") + "\"}")
                    }
                }

                // The user confirmed "Stream anyway" on the low-space prompt.
                method == "GET" && path == "/api/stream_allow" -> {
                    val tIdx = parseQueryParam(query, "index")?.toIntOrNull()
                    val fIdx = parseQueryParam(query, "file")?.toIntOrNull()
                    if (tIdx != null && fIdx != null) {
                        StreamSupport.allowLowSpace(tIdx, fIdx)
                        sendJson(output, "{\"ok\":true}")
                    } else {
                        sendJson(output, "{\"ok\":false}")
                    }
                }

                // Live numbers for the Streaming screen (buffering %, piece map,
                // speed, peers). prepare=1 on the first call makes the file
                // sequential and asks for its index at the end.
                method == "GET" && path == "/api/stream_status" -> {
                    val tIdx = parseQueryParam(query, "index")?.toIntOrNull()
                    val fIdx = parseQueryParam(query, "file")?.toIntOrNull()
                    if (tIdx == null || fIdx == null) {
                        sendJson(output, "{\"ok\":false,\"error\":\"Bad request\"}")
                    } else {
                        sendJson(output, streamStatusJson(tIdx, fIdx, parseQueryParam(query, "prepare") == "1"))
                    }
                }

                // Index of an added torrent by info-hash (used after adding an
                // uploaded .torrent so the Web UI can start streaming it).
                method == "GET" && path == "/api/torrent_index" -> {
                    val wanted = normalizeHash(parseQueryParam(query, "hash") ?: "")
                    val found = if (wanted.isBlank()) null else findTorrentIndexByHash(wanted)
                    if (found != null) {
                        sendJson(output, "{\"ok\":true,\"index\":$found}")
                    } else {
                        sendJson(output, "{\"ok\":false}")
                    }
                }

                method == "GET" && path.startsWith("/stream/") ->
                    handleStreamOrDownload(path.removePrefix("/stream/"), headers["range"], false, output)

                method == "GET" && path.startsWith("/download/") ->
                    handleStreamOrDownload(path.removePrefix("/download/"), headers["range"], true, output)

                method == "POST" && path == "/api/pause_all" ->
                    handleAllAction(context, "PAUSE_ALL", output)

                method == "POST" && path == "/api/resume_all" ->
                    handleAllAction(context, "RESUME_ALL", output)

                method == "POST" && path.startsWith("/api/pause/") ->
                    handleTorrentAction(
                        context,
                        "PAUSE_TORRENT",
                        path.removePrefix("/api/pause/").toIntOrNull(),
                        false,
                        output
                    )

                method == "POST" && path.startsWith("/api/resume/") ->
                    handleTorrentAction(
                        context,
                        "RESUME_TORRENT",
                        path.removePrefix("/api/resume/").toIntOrNull(),
                        false,
                        output
                    )

                method == "POST" && path.startsWith("/api/remove/") ->
                    handleTorrentAction(
                        context,
                        "REMOVE_TORRENT",
                        path.removePrefix("/api/remove/").toIntOrNull(),
                        query.contains("files=1") || query.contains("files=true"),
                        output
                    )

                else -> sendNotFound(output)
            }
        } catch (e: Throwable) {
            sendServerError(output, e.message ?: e.javaClass.simpleName)
        }
    }

    // Reads one line as raw bytes, one byte mapped to one char (the same
    // byte-for-byte rule HTTP's own header syntax uses) - never a
    // multi-byte text decoder, which would risk reading past where the
    // headers end and into a binary body. Returns null only at end of
    // stream with nothing read at all.
    private fun readHeaderLine(input: InputStream): String? {
        val buffer = StringBuilder()
        var any = false

        while (true) {
            val b = input.read()
            if (b == -1) return if (any) buffer.toString() else null
            any = true

            if (b == '\n'.code) {
                if (buffer.isNotEmpty() && buffer[buffer.length - 1] == '\r') {
                    buffer.deleteCharAt(buffer.length - 1)
                }
                return buffer.toString()
            }

            buffer.append(b.toChar())
        }
    }

    // Reads exactly `length` raw bytes - used for the request body, so a
    // binary .torrent upload comes through byte-for-byte rather than
    // through any char-based decoding.
    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var readSoFar = 0

        while (readSoFar < length) {
            val n = input.read(buffer, readSoFar, length - readSoFar)
            if (n == -1) break
            readSoFar += n
        }

        return if (readSoFar == length) buffer else buffer.copyOf(readSoFar)
    }

    private fun isAuthorized(context: Context, authHeader: String?): Boolean {
        val prefs = webUiPrefs(context)
        val savedUser = prefs.getString("username", "") ?: ""
        val savedPass = prefs.getString("password", "") ?: ""

        // Nothing saved yet = nothing gets in, rather than leaving the
        // door open until the user has actually chosen credentials.
        if (savedUser.isBlank() || savedPass.isBlank()) return false

        if (authHeader == null || !authHeader.startsWith("Basic ")) return false

        val decoded = try {
            String(
                Base64.decode(authHeader.removePrefix("Basic ").trim(), Base64.DEFAULT),
                StandardCharsets.UTF_8
            )
        } catch (_: Throwable) {
            return false
        }

        val separator = decoded.indexOf(":")
        if (separator < 0) return false

        val user = decoded.substring(0, separator)
        val pass = decoded.substring(separator + 1)

        return user == savedUser && pass == savedPass
    }

    // ---------------------------------------------------------- status JSON

    // Parses the same " • "-separated line getDetailedStatus() builds for
    // the app's own torrent list (see torrentor.cpp), rather than adding
    // a second native function - one source of truth for what a torrent
    // row says.
    // Mirrors MainActivity.unitMultiplier/extractTotalSizeBytes exactly -
    // used for the Web UI's own "Size (Largest/Smallest First)" sort,
    // same as the app's.
    private fun unitMultiplier(unit: String): Double {
        return when (unit.uppercase()) {
            "B" -> 1.0
            "KB" -> 1024.0
            "MB" -> 1024.0 * 1024.0
            "GB" -> 1024.0 * 1024.0 * 1024.0
            "TB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            else -> 1.0
        }
    }

    private fun extractTotalSizeBytes(sizeField: String): Long {
        val match = Regex(
            """[\d.]+\s*(?:B|KB|MB|GB|TB)\s*/\s*([\d.]+)\s*(B|KB|MB|GB|TB)"""
        ).find(sizeField) ?: return 0L

        val value = match.groupValues[1].toDoubleOrNull() ?: return 0L
        return (value * unitMultiplier(match.groupValues[2])).toLong()
    }

    // Mirrors MainActivity.getTorrentAddedTimestamp exactly - same
    // "torrent_dates" prefs, same normalizeHash key - for the Web UI's
    // own "Date Added" sort.
    private fun getTorrentAddedTimestamp(context: Context, hash: String): Long {
        val key = normalizeHash(hash)
        if (key.isBlank()) return 0L
        return context.getSharedPreferences("torrent_dates", Context.MODE_PRIVATE)
            .getLong("added_$key", 0L)
    }

    private fun buildStatusJson(context: Context): String {
        val raw = try {
            TorrentNative.getDetailedStatus()
        } catch (_: Throwable) {
            ""
        }

        val torrents = StringBuilder("[")
        var first = true

        // Self-cleaning: a hash removed by cancelling the magnet flow
        // (or by any other means) stops existing among the torrents
        // below and gets dropped from pendingMagnetHashes at the end of
        // this function - no action site has to remember to clean it up
        // itself, and a later re-add of the exact same magnet is never
        // stuck hidden by a stale leftover entry.
        val stillPendingHashes = mutableSetOf<String>()
        val queueRank = TorrentQueue.rankMap(context)

        // Ratio / size / uploaded per torrent (same order as the status lines).
        val cardStatLines = try {
            TorrentNative.getTorrentCardStats().lines().filter { it.isNotBlank() }
        } catch (_: Throwable) {
            emptyList()
        }
        var cardStatPos = 0

        if (raw.isNotBlank() && raw != "No torrents" && raw != "No active torrents") {
            var index = 1

            for (line in raw.lines()) {
                if (line.isBlank()) {
                    index++
                    continue
                }

                val cardStat = cardStatLines.getOrNull(cardStatPos)?.split("|")
                cardStatPos++
                val statRatio = cardStat?.getOrNull(0) ?: "--"
                val statSize = cardStat?.getOrNull(1) ?: "--"
                val statUploaded = cardStat?.getOrNull(2) ?: "--"

                val fields = line.split(" • ")
                val name = fields.getOrNull(0) ?: "Torrent $index"
                val state = fields.getOrNull(1) ?: ""
                val percent = fields.getOrNull(2)?.removeSuffix("%")?.toDoubleOrNull() ?: 0.0
                val downSpeed = fields.getOrNull(3)?.removePrefix("↓ ") ?: ""
                val upSpeed = fields.getOrNull(4)?.removePrefix("↑ ") ?: ""
                val size = fields.getOrNull(5)?.removePrefix("Size ") ?: ""
                val seeds = fields.getOrNull(6)?.removePrefix("Seeds ") ?: ""
                val peers = fields.getOrNull(7)?.removePrefix("Peers ") ?: ""
                val eta = fields.getOrNull(8) ?: ""

                if (pendingMagnetHashes.isNotEmpty()) {
                    val hash = normalizeHash(
                        try {
                            TorrentNative.getTorrentHash(index)
                        } catch (_: Throwable) {
                            ""
                        }
                    )

                    if (pendingMagnetHashes.contains(hash)) {
                        stillPendingHashes.add(hash)
                        index++
                        continue
                    }
                }

                if (!first) torrents.append(",")
                first = false

                // totalBytes backs the Web UI's own "Size" sort - same
                // idea as MainActivity.extractTotalSizeBytes: parse the
                // total (second) number out of the "x / y" size text.
                val totalBytes = run {
                    val match = Regex("([\\d.]+)\\s*(B|KB|MB|GB|TB)\\s*/\\s*([\\d.]+)\\s*(B|KB|MB|GB|TB)")
                        .find(size)
                    if (match == null) {
                        0L
                    } else {
                        val amount = match.groupValues[3].toDoubleOrNull() ?: 0.0
                        val unit = match.groupValues[4]
                        val multiplier = when (unit) {
                            "B" -> 1L
                            "KB" -> 1024L
                            "MB" -> 1024L * 1024L
                            "GB" -> 1024L * 1024L * 1024L
                            "TB" -> 1024L * 1024L * 1024L * 1024L
                            else -> 1L
                        }
                        (amount * multiplier).toLong()
                    }
                }

                // addedTimestamp backs the Web UI's own "Date Added"
                // sort - same "torrent_dates" prefs (by hash) as
                // MainActivity.getTorrentAddedTimestamp.
                val addedTimestamp = run {
                    val hash = try {
                        TorrentNative.getTorrentHash(index)
                    } catch (_: Throwable) {
                        ""
                    }
                    val key = normalizeHash(hash)
                    if (key.isBlank()) {
                        0L
                    } else {
                        context.getSharedPreferences("torrent_dates", Context.MODE_PRIVATE)
                            .getLong("added_$key", 0L)
                    }
                }

                // queuePos backs the "Queue Order" sort (same saved order
                // as the app's own To Top/Up/Down/To Bottom buttons).
                val queuePos = run {
                    val h = try {
                        TorrentNative.getTorrentHash(index)
                    } catch (_: Throwable) {
                        ""
                    }
                    queueRank[TorrentQueue.normalize(h)] ?: 1000000
                }

                torrents.append("{")
                torrents.append("\"index\":").append(index).append(",")
                torrents.append("\"name\":").append(jsonString(name)).append(",")
                torrents.append("\"state\":").append(jsonString(state)).append(",")
                torrents.append("\"percent\":").append(percent).append(",")
                torrents.append("\"downSpeed\":").append(jsonString(downSpeed)).append(",")
                torrents.append("\"upSpeed\":").append(jsonString(upSpeed)).append(",")
                torrents.append("\"size\":").append(jsonString(size)).append(",")
                torrents.append("\"seeds\":").append(jsonString(seeds)).append(",")
                torrents.append("\"peers\":").append(jsonString(peers)).append(",")
                torrents.append("\"eta\":").append(jsonString(eta)).append(",")
                torrents.append("\"ratio\":").append(jsonString(statRatio)).append(",")
                torrents.append("\"totalSizeText\":").append(jsonString(statSize)).append(",")
                torrents.append("\"uploaded\":").append(jsonString(statUploaded)).append(",")
                torrents.append("\"addedTimestamp\":").append(addedTimestamp).append(",")
                torrents.append("\"queuePos\":").append(queuePos).append(",")
                torrents.append("\"totalBytes\":").append(totalBytes)
                torrents.append("}")

                index++
            }
        }

        if (pendingMagnetHashes.isNotEmpty()) {
            pendingMagnetHashes.retainAll(stillPendingHashes)
        }

        torrents.append("]")
        val featurePrefs = context.getSharedPreferences("network_features", Context.MODE_PRIVATE)
        val dhtOn = featurePrefs.getBoolean("dht", true)
        val pexOn = featurePrefs.getBoolean("pex", true)
        val lsdOn = featurePrefs.getBoolean("lsd", true)
        var freeText = "--"
        var freeLow = false
        var freeBytesNum = 0L
        var thresholdBytesNum = 0L
        var usedPctText = ""
        try {
            val freeStat = StatFs(getGlobalSaveFolder(context))
            val freeBytes = freeStat.availableBytes
            val totalBytes = freeStat.totalBytes
            val thresholdMb = context.getSharedPreferences("storage_settings", Context.MODE_PRIVATE)
                .getInt("low_space_threshold_mb", 500)
            freeLow = freeBytes < thresholdMb.toLong() * 1024L * 1024L
            freeBytesNum = freeBytes
            thresholdBytesNum = thresholdMb.toLong() * 1024L * 1024L
            // Same size formatting as the Storage Space view.
            freeText = formatStorageSize(freeBytes)
            if (totalBytes > 0) {
                val usedPct = (totalBytes - freeBytes).toDouble() / totalBytes.toDouble() * 100.0
                usedPctText = String.format("%.1f", usedPct) + "% used"
            }
        } catch (_: Throwable) {
        }
        return "{\"torrents\":$torrents,\"dht\":$dhtOn,\"pex\":$pexOn,\"lsd\":$lsdOn" +
                ",\"free\":" + jsonString(freeText) + ",\"usedPct\":" + jsonString(usedPctText) + ",\"low\":" + freeLow +
                ",\"freeBytes\":" + freeBytesNum + ",\"thresholdBytes\":" + thresholdBytesNum +
                ",\"pausedReason\":" + jsonString(TorrentService.networkBlockedReason ?: "") +
                ",\"appBuild\":" + jsonString(webAppVersionName(context)) + "}"
    }

    private fun jsonString(value: String): String {
        val escaped = StringBuilder()

        for (ch in value) {
            when (ch) {
                '"' -> escaped.append("\\\"")
                '\\' -> escaped.append("\\\\")
                '\n' -> escaped.append("\\n")
                '\r' -> {}
                else -> if (ch.code < 0x20) escaped.append(' ') else escaped.append(ch)
            }
        }

        return "\"$escaped\""
    }

    // ---------------------------------------------------------- actions

    // Feature: "Global Statistics" - mirrors MainActivity's
    // buildQBittorrentGlobalStatisticsText/formatGiB exactly: reads the
    // same "global_stats" prefs counters TorrentService accumulates
    // (all_time_download/all_time_upload), same GiB formatting, same
    // ratio calculation (0.0 when nothing's been downloaded yet).
    private fun handleGlobalStatistics(context: Context, output: OutputStream) {
        val prefs = context.getSharedPreferences("global_stats", Context.MODE_PRIVATE)

        val allTimeDownload = prefs.getLong("all_time_download", 0L)
        val allTimeUpload = prefs.getLong("all_time_upload", 0L)

        val ratio = if (allTimeDownload > 0L) {
            allTimeUpload.toDouble() / allTimeDownload.toDouble()
        } else {
            0.0
        }

        fun formatGiB(bytes: Long): String {
            val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
            var value = bytes.toDouble()
            var unit = 0
            while (value >= 1024.0 && unit < units.size - 1) {
                value /= 1024.0
                unit++
            }
            return if (unit == 0) "${bytes} B" else String.format(java.util.Locale.US, "%.2f %s", value, units[unit])
        }

        val text = StringBuilder()
            .append("User statistics\n\n")
            .append("All-time upload:      ").append(formatGiB(allTimeUpload)).append("\n")
            .append("All-time download:    ").append(formatGiB(allTimeDownload)).append("\n")
            .append("All-time share ratio: ").append(String.format("%.2f", ratio))
            .toString()

        sendJson(output, "{\"ok\":true,\"text\":${jsonString(text)}}")
    }

    // Feature: "Storage Space" - mirrors MainActivity.buildStorageSpaceText()
    // exactly: monitors the global default save folder's volume, same
    // StatFs figures, same size formatting, same "free < threshold" rule.
    // The page builds the text (and applies the red) from these fields.
    private fun formatStorageSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"

        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0

        return when {
            gb >= 1 -> String.format("%.2f GB", gb)
            mb >= 1 -> String.format("%.2f MB", mb)
            kb >= 1 -> String.format("%.2f KB", kb)
            else -> "$bytes B"
        }
    }

    private fun handleStorageSpace(context: Context, output: OutputStream) {
        val path = getGlobalSaveFolder(context)

        val thresholdMb = context.getSharedPreferences("storage_settings", Context.MODE_PRIVATE)
            .getInt("low_space_threshold_mb", 500)

        try {
            val stat = StatFs(path)

            val total = stat.totalBytes
            val free = stat.availableBytes
            val used = total - free
            val usedPercent = if (total > 0L) {
                (used.toDouble() / total.toDouble()) * 100.0
            } else {
                0.0
            }

            val isLow = free < thresholdMb.toLong() * 1024L * 1024L

            sendJson(
                output,
                "{\"ok\":true" +
                        ",\"path\":" + jsonString(path) +
                        ",\"free\":" + jsonString(formatStorageSize(free)) +
                        ",\"used\":" + jsonString(formatStorageSize(used)) +
                        ",\"total\":" + jsonString(formatStorageSize(total)) +
                        ",\"usedPercent\":" + jsonString(String.format("%.1f", usedPercent)) +
                        ",\"thresholdMb\":" + thresholdMb +
                        ",\"low\":" + (if (isLow) "true" else "false") +
                        "}"
            )
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"path\":" + jsonString(path) + "}")
        }
    }

    private fun handleSetStorageThreshold(context: Context, body: String, output: OutputStream) {
        val mb = (extractJsonStringField(body, "mb") ?: "").trim().toIntOrNull()

        if (mb == null || mb <= 0) {
            sendJson(output, "{\"ok\":false,\"error\":\"Enter a threshold greater than 0\"}")
            return
        }

        context.getSharedPreferences("storage_settings", Context.MODE_PRIVATE)
            .edit()
            .putInt("low_space_threshold_mb", mb)
            .apply()

        sendJson(output, "{\"ok\":true}")
    }

    // Feature: "Execution Log" - same AppLog store the app's own
    // Execution Log screen reads (AppLog.init is idempotent, so this is
    // safe to call from here too), filtered by level the same way
    // (shownLevels), formatted with the same AppLog.formatLine. levels
    // is a comma-separated list like "info,warning,error"; missing or
    // blank means all three, matching the screen's all-checked default.
    private fun handleExecutionLog(context: Context, levelsParam: String?, output: OutputStream) {
        AppLog.init(context.applicationContext)
        AppLog.pullEngineLog()

        val requested = (levelsParam ?: "info,warning,error")
            .split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .toSet()

        val levels = AppLog.Level.values().filter {
            requested.isEmpty() || requested.contains(it.name.lowercase())
        }.toSet()

        val text = AppLog.exportText(levels)
        sendJson(output, "{\"ok\":true,\"text\":${jsonString(text)}}")
    }

    private fun handleExecutionLogClear(output: OutputStream) {
        AppLog.clear()
        AppLog.info("Execution log cleared")
        sendJson(output, "{\"ok\":true}")
    }

    // Feature: Online Search - runs every enabled provider (same
    // registry/enabled-prefs as the app's own Online Search screen)
    // through OnlineSearchManager.search, blocking this connection's own
    // thread until onAllDone fires (each provider already runs on its
    // own thread with its own timeout inside that function, so this
    // never blocks longer than that - the extra margin below is just a
    // safety net against a bug in that logic, not the normal case).
    // ------------------------------------------------ notification settings

    private fun handleNotificationSettingsGet(context: Context, output: OutputStream) {
        val json = StringBuilder("{\"ok\":true,\"types\":[")
        json.append(NotificationSettings.EVENT_TYPES.joinToString(",") { t ->
            "{\"id\":" + jsonString(t.id) +
                    ",\"label\":" + jsonString(t.label) +
                    ",\"enabled\":" + NotificationSettings.isTypeEnabled(context, t.id) + "}"
        })
        json.append("],\"progress\":").append(NotificationSettings.progressEnabled(context))
        json.append(",\"interval\":").append(NotificationSettings.intervalSeconds(context))
        json.append(",\"intervals\":[")
            .append(NotificationSettings.INTERVAL_CHOICES_SECONDS.joinToString(","))
            .append("]")
        json.append(",\"sound\":").append(NotificationSettings.soundEnabled(context))
        json.append(",\"silent\":").append(NotificationSettings.silentMode(context))
        json.append(",\"torrents\":[")

        val status = try {
            TorrentNative.getDetailedStatus()
        } catch (_: Throwable) {
            ""
        }

        val lines = if (status == "No torrents" || status == "No active torrents") {
            emptyList()
        } else {
            status.lines().filter { it.isNotBlank() }
        }

        val items = ArrayList<String>()

        for (i in lines.indices) {
            val h = try {
                TorrentNative.getTorrentHash(i + 1)
            } catch (_: Throwable) {
                ""
            }

            if (h.isBlank() || h.startsWith("ERROR") || h == "Hash not ready" || h == "Invalid torrent") continue

            val name = lines[i].split(" \u2022 ").firstOrNull()?.trim().orEmpty().ifBlank { "Torrent" }

            items.add(
                "{\"hash\":" + jsonString(h) +
                        ",\"name\":" + jsonString(name) +
                        ",\"enabled\":" + !NotificationSettings.isTorrentDisabled(context, h) + "}"
            )
        }

        json.append(items.joinToString(","))
        json.append("]}")
        sendJson(output, json.toString())
    }

    // Body: {"field":"type:<id>"|"progress"|"interval"|"sound"|"silent"|"torrent:<hash>","value":"..."}
    private fun handleNotificationSettingsSet(context: Context, body: String, output: OutputStream) {
        val field = extractJsonStringField(body, "field") ?: ""
        val value = extractJsonStringField(body, "value") ?: ""
        val on = value == "true"

        when {
            field.startsWith("type:") -> {
                val id = field.removePrefix("type:")

                if (NotificationSettings.EVENT_TYPES.none { it.id == id }) {
                    sendJson(output, "{\"ok\":false,\"error\":\"Unknown type\"}")
                    return
                }

                NotificationSettings.setTypeEnabled(context, id, on)
            }
            field == "progress" -> NotificationSettings.setProgressEnabled(context, on)
            field == "sound" -> NotificationSettings.setSoundEnabled(context, on)
            field == "silent" -> NotificationSettings.setSilentMode(context, on)
            field == "interval" -> {
                val sec = value.toIntOrNull()

                if (sec == null || sec !in NotificationSettings.INTERVAL_CHOICES_SECONDS) {
                    sendJson(output, "{\"ok\":false,\"error\":\"Invalid interval\"}")
                    return
                }

                NotificationSettings.setIntervalSeconds(context, sec)
            }
            field.startsWith("torrent:") ->
                NotificationSettings.setTorrentDisabled(context, field.removePrefix("torrent:"), !on)
            else -> {
                sendJson(output, "{\"ok\":false,\"error\":\"Unknown field\"}")
                return
            }
        }

        sendJson(output, "{\"ok\":true}")
    }

    // One running (or last finished) web search. The browser starts it with
    // POST /api/online_search and then polls /api/online_search_poll, so
    // results show up as each provider answers instead of all at the end.
    private class WebSearchJob(val id: String, val query: String) {
        @Volatile var handle: OnlineSearchManager.SearchHandle? = null
        @Volatile var results: List<TorrentSearchResult> = emptyList()
        @Volatile var done = false
        @Volatile var cancelled = false
        @Volatile var version = 0
        @Volatile var total = 0
        val outcomes = java.util.concurrent.CopyOnWriteArrayList<OnlineSearchManager.ProviderOutcome>()
    }

    @Volatile
    private var webSearchJob: WebSearchJob? = null

    private fun searchResultJson(r: TorrentSearchResult): String {
        val json = StringBuilder("{")
        json.append("\"name\":").append(jsonString(r.name)).append(",")
        json.append("\"sourceName\":").append(jsonString(r.sourceName)).append(",")
        json.append("\"sizeBytes\":").append(r.sizeBytes).append(",")
        json.append("\"sizeText\":").append(jsonString(r.sizeText)).append(",")
        json.append("\"seeders\":").append(r.seeders).append(",")
        json.append("\"leechers\":").append(r.leechers).append(",")
        json.append("\"publicationDate\":").append(jsonString(r.publicationDate)).append(",")
        json.append("\"dateMillis\":").append(r.dateMillis()).append(",")
        json.append("\"category\":").append(jsonString(r.category)).append(",")
        json.append("\"fileType\":").append(jsonString(r.fileType())).append(",")
        json.append("\"infoHash\":").append(jsonString(r.normalizedHash())).append(",")
        json.append("\"magnetUri\":").append(jsonString(r.magnetUri)).append(",")
        json.append("\"torrentUrl\":").append(jsonString(r.torrentUrl)).append(",")
        json.append("\"resultPageUrl\":").append(jsonString(r.resultPageUrl)).append(",")
        json.append("\"alsoFoundOn\":[")
        json.append(r.alsoFoundOn.joinToString(",") { jsonString(it) })
        json.append("]}")
        return json.toString()
    }

    private fun handleOnlineSearch(context: Context, body: String, output: OutputStream) {
        val query = extractJsonStringField(body, "query") ?: ""

        if (query.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Empty query\"}")
            return
        }

        // A new search replaces any search still running.
        webSearchJob?.let {
            it.cancelled = true
            it.handle?.cancel()
        }

        val job = WebSearchJob(System.currentTimeMillis().toString(), query.trim())
        job.total = OnlineSearchManager.allProviders(context)
            .count { OnlineSearchManager.isProviderEnabled(context, it.name) }
        webSearchJob = job

        SearchHistory.add(context, query)

        if (job.total == 0) {
            job.done = true
            sendJson(output, "{\"ok\":true,\"jobId\":" + jsonString(job.id) + "}")
            return
        }

        job.handle = OnlineSearchManager.search(
            context,
            query,
            onProviderDone = { outcome -> job.outcomes.add(outcome) },
            onUpdate = { partial ->
                job.results = partial
                job.version = job.version + 1
            },
            onAllDone = { combined ->
                job.results = combined
                job.version = job.version + 1
                job.done = true
            }
        )

        sendJson(output, "{\"ok\":true,\"jobId\":" + jsonString(job.id) + "}")
    }

    private fun handleOnlineSearchPoll(id: String?, since: String?, output: OutputStream) {
        val job = webSearchJob

        if (job == null || job.id != id) {
            sendJson(output, "{\"ok\":true,\"stale\":true,\"done\":true}")
            return
        }

        val sinceVersion = since?.toIntOrNull() ?: -1
        val version = job.version
        val json = StringBuilder("{\"ok\":true,\"done\":")
        json.append(job.done || job.cancelled)
        json.append(",\"cancelled\":").append(job.cancelled)
        json.append(",\"total\":").append(job.total)
        json.append(",\"version\":").append(version)
        json.append(",\"providers\":[")
        json.append(job.outcomes.joinToString(",") { o ->
            "{\"name\":" + jsonString(o.providerName) +
                    ",\"count\":" + o.resultCount +
                    ",\"ms\":" + o.elapsedMs +
                    ",\"error\":" + (if (o.error == null) "null" else jsonString(o.error)) + "}"
        })
        json.append("]")

        if (version != sinceVersion) {
            json.append(",\"results\":[")
            json.append(job.results.joinToString(",") { searchResultJson(it) })
            json.append("]")
        }

        json.append("}")
        sendJson(output, json.toString())
    }

    private fun handleOnlineSearchCancel(output: OutputStream) {
        webSearchJob?.let {
            it.cancelled = true
            it.handle?.cancel()
        }
        sendJson(output, "{\"ok\":true}")
    }

    private fun handleOnlineSearchHistory(context: Context, output: OutputStream) {
        val list = SearchHistory.load(context)
        sendJson(
            output,
            "{\"ok\":true,\"suggestions\":" + SearchHistory.suggestionsEnabled(context) +
                    ",\"history\":[" + list.joinToString(",") { jsonString(it) } + "]}"
        )
    }

    private fun providerJson(context: Context, name: String, custom: Boolean): String {
        val st = OnlineSearchManager.loadStats(context, name)
        return "{\"name\":" + jsonString(name) +
                ",\"custom\":" + custom +
                ",\"enabled\":" + OnlineSearchManager.isProviderEnabled(context, name) +
                ",\"favorite\":" + OnlineSearchManager.isFavorite(context, name) +
                ",\"unavailable\":" + st.unavailable +
                ",\"tested\":" + (st.lastAttemptMs > 0L) +
                ",\"lastResponseMs\":" + st.lastResponseMs +
                ",\"lastSuccessMs\":" + st.lastSuccessMs +
                ",\"lastError\":" + jsonString(st.lastError) + "}"
    }

    private fun handleOnlineSearchProviders(context: Context, output: OutputStream) {
        val builtin = OnlineSearchManager.BUILTIN_PROVIDERS.map { it.name }
        val custom = OnlineSearchManager.loadCustomProviders(context).map { it.name }
        val all = builtin.map { Pair(it, false) } + custom.map { Pair(it, true) }

        sendJson(
            output,
            "{\"ok\":true,\"providers\":[" +
                    all.joinToString(",") { providerJson(context, it.first, it.second) } + "]}"
        )
    }

    // Body: {"name":"...","field":"enabled"|"favorite","value":"true"|"false"}
    private fun handleOnlineSearchProviderSet(context: Context, body: String, output: OutputStream) {
        val name = extractJsonStringField(body, "name") ?: ""
        val field = extractJsonStringField(body, "field") ?: ""
        val value = (extractJsonStringField(body, "value") ?: "") == "true"

        val known = OnlineSearchManager.allProviders(context).any { it.name == name }

        if (!known) {
            sendJson(output, "{\"ok\":false,\"error\":\"Unknown provider\"}")
            return
        }

        when (field) {
            "enabled" -> OnlineSearchManager.setProviderEnabled(context, name, value)
            "favorite" -> OnlineSearchManager.setFavorite(context, name, value)
            else -> {
                sendJson(output, "{\"ok\":false,\"error\":\"Unknown field\"}")
                return
            }
        }

        sendJson(output, "{\"ok\":true}")
    }

    private fun handleOnlineSearchProviderTest(context: Context, body: String, output: OutputStream) {
        val name = extractJsonStringField(body, "name") ?: ""
        val latch = CountDownLatch(1)

        OnlineSearchManager.testProvider(context, name) { latch.countDown() }

        val timeoutSeconds = try {
            OnlineSearchManager.loadTimeoutSeconds(context)
        } catch (_: Throwable) {
            12
        }

        latch.await((timeoutSeconds + 10).toLong(), TimeUnit.SECONDS)

        val custom = OnlineSearchManager.loadCustomProviders(context).any { it.name == name }
        sendJson(output, "{\"ok\":true,\"provider\":" + providerJson(context, name, custom) + "}")
    }

    // Feature: resolves one online-search result to either a magnet
    // link or a downloaded .torrent file (OnlineSearchAdder.
    // resolveForSelection - the same resolution the app's own "Add"
    // button does), WITHOUT adding it yet, so the browser can route it
    // through the normal magnet/file-selection flow and let the user
    // pick files before anything is actually added.
    private fun handleOnlineSearchResolve(context: Context, body: String, output: OutputStream) {
        val result = TorrentSearchResult(
            name = extractJsonStringField(body, "name") ?: "",
            sourceName = extractJsonStringField(body, "sourceName") ?: "",
            magnetUri = extractJsonStringField(body, "magnetUri") ?: "",
            torrentUrl = extractJsonStringField(body, "torrentUrl") ?: "",
            resultPageUrl = extractJsonStringField(body, "resultPageUrl") ?: ""
        )

        val resolved = try {
            OnlineSearchAdder.resolveForSelection(context, result)
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "Could not resolve")}}")
            return
        }

        val magnet = resolved.magnet
        val torrentPath = resolved.torrentPath

        if (!magnet.isNullOrBlank()) {
            sendJson(output, "{\"ok\":true,\"kind\":\"magnet\",\"magnet\":${jsonString(magnet)}}")
            return
        }

        if (!torrentPath.isNullOrBlank()) {
            val fileData = try {
                TorrentNative.getTorrentFiles(torrentPath)
            } catch (e: Throwable) {
                sendJson(output, "{\"ok\":false,\"error\":\"could not read resolved torrent file\"}")
                return
            }

            if (fileData.isBlank() || fileData.startsWith("ERROR")) {
                sendJson(output, "{\"ok\":false,\"error\":\"not a valid .torrent file\"}")
                return
            }

            val resolvedHash = try {
                TorrentNative.getTorrentFileHash(torrentPath)
            } catch (_: Throwable) {
                ""
            }

            sendJson(
                output,
                "{\"ok\":true,\"kind\":\"torrent\",\"path\":${jsonString(torrentPath)}," +
                    "\"hash\":${jsonString(resolvedHash)},\"files\":${buildFilesJsonArray(fileData)}}"
            )
            return
        }

        sendJson(output, "{\"ok\":false,\"error\":\"This result has no magnet link or .torrent file\"}")
    }

    // ---------------------------------------------------------------------
    // Feature: RSS Feeds - same RssManager the app's own RSS screen reads
    // from and writes to (shared SharedPreferences), so feeds/items/auto-
    // download settings and the auto-refresh interval stay in sync with
    // the app no matter which one changed them last.

    private fun handleRssFeeds(context: Context, output: OutputStream) {
        val feeds = RssManager.loadFeeds(context)
        val json = StringBuilder("[")

        feeds.forEachIndexed { i, feed ->
            if (i > 0) json.append(",")
            val items = RssManager.loadItems(context, feed)
            json.append("{")
            json.append("\"feed\":").append(jsonString(feed)).append(",")
            json.append("\"title\":").append(jsonString(RssManager.feedTitle(context, feed))).append(",")
            json.append("\"lastRefresh\":").append(RssManager.lastFeedRefreshMillis(context, feed)).append(",")
            json.append("\"autoDownload\":").append(RssManager.isAutoDownload(context, feed)).append(",")
            json.append("\"customTitle\":").append(jsonString(RssManager.loadCustomTitle(context, feed))).append(",")
            json.append("\"filter\":").append(jsonString(RssManager.loadFilter(context, feed))).append(",")
            json.append("\"filterRegex\":").append(RssManager.loadFilterIsRegex(context, feed)).append(",")
            json.append("\"itemCount\":").append(items.size).append(",")
            json.append("\"pendingCount\":").append(RssManager.existingToAdd(context, feed).size)
            json.append("}")
        }
        json.append("]")

        val minutes = RssManager.loadIntervalMinutes(context)
        sendJson(
            output,
            "{\"ok\":true,\"feeds\":$json,\"refreshing\":${RssManager.isRefreshing()}," +
                "\"lastRefresh\":${RssManager.lastRefreshMillis(context)}," +
                "\"intervalMinutes\":$minutes," +
                "\"intervalLabel\":${jsonString(RssManager.intervalLabel(minutes))}}"
        )
    }

    private fun handleRssAddFeed(context: Context, body: String, output: OutputStream) {
        val url = (extractJsonStringField(body, "url") ?: "").trim()

        if (url.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Enter a feed URL\"}")
            return
        }

        val feeds = RssManager.loadFeeds(context)

        if (feeds.contains(url)) {
            sendJson(output, "{\"ok\":false,\"error\":\"That feed is already added\"}")
            return
        }

        RssManager.saveFeeds(context, feeds + url)
        sendJson(output, "{\"ok\":true}")
    }

    // The app's Add feed / Edit feed screen: "old" empty = add a new feed,
    // otherwise edit that feed (its address may change). Same checks and
    // the same saved fields as MainActivity.showEditFeedScreen.
    private fun handleRssSaveFeed(context: Context, body: String, output: OutputStream) {
        val old = (extractJsonStringField(body, "old") ?: "").trim()
        val newUrl = (extractJsonStringField(body, "url") ?: "").trim()
        val title = extractJsonStringField(body, "title") ?: ""
        val filter = (extractJsonStringField(body, "filter") ?: "").trim()
        val regex = extractJsonStringField(body, "regex") == "true"
        val auto = extractJsonStringField(body, "auto") == "true"
        val adding = old.isEmpty()

        if (newUrl.isEmpty()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Enter a feed URL\"}")
            return
        }

        val feeds = RssManager.loadFeeds(context)

        if (newUrl != old && feeds.contains(newUrl)) {
            sendJson(output, "{\"ok\":false,\"error\":\"Feed already added\"}")
            return
        }

        if (!adding && !feeds.contains(old)) {
            sendJson(output, "{\"ok\":false,\"error\":\"That feed no longer exists\"}")
            return
        }

        if (regex && filter.isNotEmpty()) {
            try {
                Regex(filter)
            } catch (_: Throwable) {
                sendJson(output, "{\"ok\":false,\"error\":\"That regular expression is not valid\"}")
                return
            }
        }

        var target = newUrl

        if (adding) {
            RssManager.saveFeeds(context, feeds + newUrl)
            RssManager.saveCustomTitle(context, newUrl, title)
            RssManager.saveFilter(context, newUrl, filter, regex)
            if (auto) RssManager.setAutoDownload(context, newUrl, true)
            AppLog.info("RSS: feed added: $newUrl")
        } else {
            if (newUrl != old) {
                RssManager.saveFeeds(context, feeds.map { if (it == old) newUrl else it })
                RssManager.moveFeedData(context, old, newUrl)
            }

            RssManager.saveCustomTitle(context, target, title)
            RssManager.saveFilter(context, target, filter, regex)

            if (auto != RssManager.isAutoDownload(context, target)) {
                RssManager.setAutoDownload(context, target, auto)
            }
        }

        // a new address has no items yet: read it now
        if (adding || newUrl != old) {
            val appContext = context.applicationContext
            Thread {
                try {
                    RssManager.refreshFeed(appContext, newUrl, true)
                } catch (_: Throwable) {
                }
            }.start()
        }

        sendJson(output, "{\"ok\":true,\"adding\":$adding}")
    }

    private fun handleRssRemoveFeed(context: Context, body: String, output: OutputStream) {
        val feed = extractJsonStringField(body, "feed") ?: ""

        if (feed.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing feed\"}")
            return
        }

        RssManager.saveFeeds(context, RssManager.loadFeeds(context).filter { it != feed })
        RssManager.removeFeedData(context, feed)
        sendJson(output, "{\"ok\":true}")
    }

    private fun handleRssRefresh(context: Context, body: String, output: OutputStream) {
        val feed = (extractJsonStringField(body, "feed") ?: "").trim()

        val result = if (feed.isBlank()) {
            RssManager.refreshAll(context, true)
        } else {
            RssManager.refreshFeed(context, feed, true)
        }

        if (result == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"A refresh is already running\"}")
            return
        }

        sendJson(
            output,
            "{\"ok\":true,\"feedsOk\":${result.feedsOk},\"feedsFailed\":${result.feedsFailed}," +
                "\"newItems\":${result.newItems}}"
        )
    }

    private fun handleRssSetAuto(context: Context, body: String, output: OutputStream) {
        val feed = extractJsonStringField(body, "feed") ?: ""
        // Sent as the string "true"/"false", not a JSON boolean - same
        // convention the rest of this file uses (e.g. confirm_magnet's
        // "index") so extractJsonStringField (which only matches quoted
        // string values) can read it.
        val enabled = extractJsonStringField(body, "enabled") == "true"

        if (feed.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing feed\"}")
            return
        }

        RssManager.setAutoDownload(context, feed, enabled)
        sendJson(output, "{\"ok\":true}")
    }

    private fun handleRssForgetAdded(context: Context, body: String, output: OutputStream) {
        val feed = (extractJsonStringField(body, "feed") ?: "").trim()
        if (feed.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing feed\"}")
            return
        }
        RssManager.forgetAdded(context, feed)
        sendJson(output, "{\"ok\":true}")
    }

    private fun handleRssAddExisting(context: Context, body: String, output: OutputStream) {
        val feed = (extractJsonStringField(body, "feed") ?: "").trim()
        if (feed.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing feed\"}")
            return
        }
        val started = RssManager.addExistingItems(context, feed)
        sendJson(output, "{\"ok\":true,\"count\":$started}")
    }

    private fun handleRssItems(context: Context, feed: String?, output: OutputStream) {
        if (feed.isNullOrBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing feed\"}")
            return
        }

        val items = RssManager.loadItems(context, feed)
        val added = RssManager.addedKeys(context, feed)
        val json = StringBuilder("[")

        items.forEachIndexed { i, item ->
            if (i > 0) json.append(",")
            json.append("{")
            json.append("\"title\":").append(jsonString(item.title)).append(",")
            json.append("\"link\":").append(jsonString(item.link)).append(",")
            json.append("\"sizeText\":").append(jsonString(item.sizeText)).append(",")
            json.append("\"page\":").append(jsonString(item.page)).append(",")
            json.append("\"webPage\":").append(jsonString(RssManager.itemWebPage(item))).append(",")
            json.append("\"added\":").append(RssManager.isAdded(added, item))
            json.append("}")
        }
        json.append("]")

        sendJson(output, "{\"ok\":true,\"items\":$json}")
    }

    private fun rssItemFromBody(body: String): RssManager.RssItem {
        return RssManager.RssItem(
            title = extractJsonStringField(body, "title") ?: "",
            link = extractJsonStringField(body, "link") ?: "",
            sizeText = extractJsonStringField(body, "sizeText") ?: "",
            page = extractJsonStringField(body, "page") ?: ""
        )
    }

    // Mirrors handleOnlineSearchResolve above - resolves an RSS item to a
    // magnet link or downloaded .torrent file WITHOUT adding it or marking
    // it seen/added yet (RssManager.resolveItemForSelection), so the Web UI
    // can route it into the same magnet/file-selection flow as everything
    // else; markItemAdded below is only called once the user actually
    // commits to downloading it.
    private fun handleRssResolveItem(context: Context, body: String, output: OutputStream) {
        val item = rssItemFromBody(body)

        val resolved = try {
            RssManager.resolveItemForSelection(context, item)
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "Could not resolve")}}")
            return
        }

        val magnet = resolved.magnet
        val torrentPath = resolved.torrentPath

        if (!magnet.isNullOrBlank()) {
            sendJson(output, "{\"ok\":true,\"kind\":\"magnet\",\"magnet\":${jsonString(magnet)}}")
            return
        }

        if (!torrentPath.isNullOrBlank()) {
            val fileData = try {
                TorrentNative.getTorrentFiles(torrentPath)
            } catch (e: Throwable) {
                sendJson(output, "{\"ok\":false,\"error\":\"could not read resolved torrent file\"}")
                return
            }

            if (fileData.isBlank() || fileData.startsWith("ERROR")) {
                sendJson(output, "{\"ok\":false,\"error\":\"not a valid .torrent file\"}")
                return
            }

            val resolvedHash = try {
                TorrentNative.getTorrentFileHash(torrentPath)
            } catch (_: Throwable) {
                ""
            }

            sendJson(
                output,
                "{\"ok\":true,\"kind\":\"torrent\",\"path\":${jsonString(torrentPath)}," +
                    "\"hash\":${jsonString(resolvedHash)},\"files\":${buildFilesJsonArray(fileData)}}"
            )
            return
        }

        sendJson(output, "{\"ok\":false,\"error\":\"This item has no magnet link or .torrent file\"}")
    }

    private fun handleRssMarkAdded(context: Context, body: String, output: OutputStream) {
        val feed = extractJsonStringField(body, "feed") ?: ""

        if (feed.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing feed\"}")
            return
        }

        RssManager.markItemAdded(context, feed, rssItemFromBody(body))
        sendJson(output, "{\"ok\":true}")
    }

    private fun handleRssGetInterval(context: Context, output: OutputStream) {
        val minutes = RssManager.loadIntervalMinutes(context)
        sendJson(
            output,
            "{\"ok\":true,\"minutes\":$minutes,\"label\":${jsonString(RssManager.intervalLabel(minutes))}}"
        )
    }

    private fun handleRssSetInterval(context: Context, body: String, output: OutputStream) {
        val minutes = extractJsonStringField(body, "minutes")?.toIntOrNull()

        if (minutes == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad interval\"}")
            return
        }

        RssManager.saveIntervalMinutes(context, minutes)
        sendJson(output, "{\"ok\":true,\"label\":${jsonString(RssManager.intervalLabel(minutes))}}")
    }

    // ---------------------------------------------------------------------
    // Feature: Save Folder - same "save_folder_settings" (global default,
    // already read by getGlobalSaveFolder() above) and "torrent_save_
    // folders" (per-torrent override) prefs the app's own Save Folder
    // screen and per-torrent "Change Save Folder" button use, same
    // per-torrent key shape (normalizeHash matches normalizeHashForDateKey).
    // A per-torrent change always goes through moveTorrentStorage(), same
    // as the app - never a plain prefs-only change on an existing torrent.

    private fun torrentSaveFolderPrefs(context: Context) =
        context.getSharedPreferences("torrent_save_folders", Context.MODE_PRIVATE)

    private fun getSavedSaveFolderForHash(context: Context, hash: String): String? {
        val key = normalizeHash(hash)
        if (key.isBlank()) return null
        return torrentSaveFolderPrefs(context).getString(key, null)
    }

    private fun handleGetSaveFolderApi(context: Context, output: OutputStream) {
        sendJson(output, "{\"ok\":true,\"path\":${jsonString(getGlobalSaveFolder(context))}}")
    }

    private fun handleSetSaveFolder(context: Context, body: String, output: OutputStream) {
        val path = (extractJsonStringField(body, "path") ?: "").trim()

        if (path.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Enter a folder path\"}")
            return
        }

        context.getSharedPreferences("save_folder_settings", Context.MODE_PRIVATE)
            .edit()
            .putString("global_save_path", path)
            .apply()

        sendJson(output, "{\"ok\":true}")
    }

    private fun usableTorrentHash(hash: String): Boolean {
        return hash.isNotBlank() &&
                hash != "Hash not ready" &&
                hash != "Invalid torrent" &&
                !hash.startsWith("ERROR")
    }

    // Magnet link and info-hash for the Copy Magnet / Copy Hash buttons.
    private fun handleTorrentInfo(torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad torrent index\"}", status = "400 Bad Request")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        val magnet = try {
            TorrentNative.getTorrentMagnet(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        val copyInfo = try {
            TorrentNative.getTorrentCopyInfo(torrentIndex)
        } catch (_: Throwable) {
            ""
        }
        val copyName = copyInfo.substringBefore("\n", "")
        val copyPath = if (copyInfo.contains("\n")) copyInfo.substringAfter("\n") else ""
        val copyComment = try {
            TorrentNative.getTorrentComment(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        sendJson(
            output,
            "{\"ok\":true,\"hash\":" + jsonString(hash) + ",\"magnet\":" + jsonString(magnet) +
                ",\"name\":" + jsonString(copyName) + ",\"contentPath\":" + jsonString(copyPath) +
                ",\"comment\":" + jsonString(copyComment) +
                ",\"hashV1\":" + jsonString(TorrentNative.infoHashV1(hash, magnet)) +
                ",\"hashV2\":" + jsonString(TorrentNative.infoHashV2(hash, magnet)) + "}"
        )
    }

    // Sequential Download / First-Last Piece Priority - same engine calls
    // and same prefs files ("sequential_download" / "firstlast_priority",
    // key = lowercase letters and digits of the info-hash) as the app's
    // own General tab buttons, so the service re-applies them on restart.
    private fun pieceSettingKey(hash: String): String {
        return hash.trim().lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    private fun handleGetPieceSettings(torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad torrent index\"}", status = "400 Bad Request")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        if (!usableTorrentHash(hash)) {
            sendJson(output, "{\"ok\":true,\"sequential\":false,\"firstLast\":false,\"dhtOff\":false,\"pexOff\":false,\"lsdOff\":false,\"announceAll\":false}")
            return
        }

        val sequential = try {
            TorrentNative.getSequentialDownload(hash)
        } catch (_: Throwable) {
            false
        }

        val firstLast = try {
            TorrentNative.getFirstLastPiecePriority(hash)
        } catch (_: Throwable) {
            false
        }

        val dhtOff = try {
            TorrentNative.getTorrentDhtDisabled(hash)
        } catch (_: Throwable) {
            false
        }

        val pexOff = try {
            TorrentNative.getTorrentPexDisabled(hash)
        } catch (_: Throwable) {
            false
        }

        val lsdOff = try {
            TorrentNative.getTorrentLsdDisabled(hash)
        } catch (_: Throwable) {
            false
        }

        // A torrent with no choice of its own follows the global switch
        // (Network Features), which is On unless turned off - same as the app.
        val announceAll = try {
            val announcePrefs = appContext?.getSharedPreferences("torrent_announce_all", Context.MODE_PRIVATE)
            val announceKey = pieceSettingKey(hash)
            if (announcePrefs != null && announcePrefs.contains(announceKey)) {
                announcePrefs.getBoolean(announceKey, false)
            } else {
                appContext?.getSharedPreferences("network_features", Context.MODE_PRIVATE)
                    ?.getBoolean("announce_all", true) ?: true
            }
        } catch (_: Throwable) {
            false
        }

        sendJson(output, "{\"ok\":true,\"sequential\":$sequential,\"firstLast\":$firstLast,\"dhtOff\":$dhtOff,\"pexOff\":$pexOff,\"lsdOff\":$lsdOff,\"announceAll\":$announceAll}")
    }

    private fun handleSetPieceSettings(context: Context, body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()
        val setting = (extractJsonStringField(body, "setting") ?: "").trim()
        val enabled = extractJsonStringField(body, "enabled") == "true"

        if (torrentIndex == null || (setting != "sequential" && setting != "firstlast" && setting != "dht" && setting != "pex" && setting != "lsd" && setting != "announceall")) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad request\"}", status = "400 Bad Request")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        if (!usableTorrentHash(hash)) {
            sendJson(output, "{\"ok\":false,\"error\":\"Torrent hash not available yet\"}")
            return
        }

        if (setting == "announceall") {
            val ed = context.getSharedPreferences("torrent_announce_all", Context.MODE_PRIVATE).edit()
            if (enabled) {
                ed.putBoolean(pieceSettingKey(hash), true)
            } else {
                ed.putBoolean(pieceSettingKey(hash), false)
            }
            ed.apply()
            if (enabled) {
                try {
                    TorrentNative.announceToAllTrackers(hash)
                } catch (_: Throwable) {
                }
            }
            sendJson(output, "{\"ok\":true,\"enabled\":$enabled}")
            return
        }

        val applied = try {
            if (setting == "sequential") {
                TorrentNative.setSequentialDownload(hash, enabled)
            } else if (setting == "dht") {
                // "enabled" here means DHT is turned OFF for this torrent.
                TorrentNative.setTorrentDhtDisabled(hash, enabled)
            } else if (setting == "pex") {
                TorrentNative.setTorrentPexDisabled(hash, enabled)
            } else if (setting == "lsd") {
                TorrentNative.setTorrentLsdDisabled(hash, enabled)
            } else {
                TorrentNative.setFirstLastPiecePriority(hash, enabled)
            }
        } catch (_: Throwable) {
            false
        }

        if (!applied) {
            sendJson(
                output,
                "{\"ok\":false,\"error\":\"Could not change this yet - the torrent's metadata may still be loading. Try again in a moment.\"}"
            )
            return
        }

        val prefsName = when (setting) {
            "sequential" -> "sequential_download"
            "dht" -> "torrent_dht_disabled"
            "pex" -> "torrent_pex_disabled"
            "lsd" -> "torrent_lsd_disabled"
            else -> "firstlast_priority"
        }
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(pieceSettingKey(hash), enabled)
            .apply()

        sendJson(output, "{\"ok\":true,\"enabled\":$enabled}")
    }

    // Save as .torrent File - same folder the app uses
    // (Download/Saved Torrent Files on the phone).
    private fun handleSaveTorrentFile(body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()

        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad torrent index\"}", status = "400 Bad Request")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        if (!usableTorrentHash(hash)) {
            sendJson(output, "{\"ok\":false,\"error\":\"Torrent hash not available yet\"}")
            return
        }

        val destFolder = File("/storage/emulated/0/Download", "Saved Torrent Files")
        destFolder.mkdirs()

        val savedPath = try {
            TorrentNative.saveTorrentFile(hash, destFolder.absolutePath)
        } catch (_: Throwable) {
            ""
        }

        if (savedPath.isNotBlank()) {
            sendJson(output, "{\"ok\":true,\"path\":" + jsonString(savedPath) + "}")
        } else {
            sendJson(
                output,
                "{\"ok\":false,\"error\":\"Couldn't save yet - metadata hasn't finished downloading for this torrent\"}"
            )
        }
    }

    private fun handleGetTorrentSaveFolder(context: Context, torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad torrent index\"}", status = "400 Bad Request")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        val path = getSavedSaveFolderForHash(context, hash) ?: getGlobalSaveFolder(context)
        sendJson(output, "{\"ok\":true,\"path\":${jsonString(path)}}")
    }

    private fun handleSetTorrentSaveFolder(context: Context, body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()
        val path = (extractJsonStringField(body, "path") ?: "").trim()

        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad torrent index\"}", status = "400 Bad Request")
            return
        }

        if (path.isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Enter a folder path\"}")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        if (normalizeHash(hash).isBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Torrent hash not available yet\"}")
            return
        }

        val moved = try {
            TorrentNative.moveTorrentStorage(hash, path)
        } catch (_: Throwable) {
            false
        }

        if (moved) {
            torrentSaveFolderPrefs(context).edit().putString(normalizeHash(hash), path).apply()
            sendJson(output, "{\"ok\":true}")
        } else {
            sendJson(output, "{\"ok\":false,\"error\":\"Could not change save folder\"}")
        }
    }

    // ---------------------------------------------------------------------
    // Feature: a graphical folder picker for the Web UI's Save Folder
    // panels - same plain java.io.File browsing MainActivity's own
    // showFolderPickerDialog does (no SAF/DocumentFile involved there
    // either), just driven from a web page instead of an AlertDialog:
    // list of subfolders to tap into, Up, and New Folder.

    private fun handleBrowseFolder(context: Context, pathParam: String?, output: OutputStream) {
        var dir = File(pathParam ?: "")
        if (!dir.isDirectory) {
            dir = File(getGlobalSaveFolder(context)).let {
                if (it.isDirectory) it else File("/storage/emulated/0")
            }
        }

        val subfolders = try {
            dir.listFiles { f -> f.isDirectory }
                ?.sortedBy { it.name.lowercase() }
                ?.map { it.name }
                ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }

        val json = StringBuilder("[")
        subfolders.forEachIndexed { i, name ->
            if (i > 0) json.append(",")
            json.append(jsonString(name))
        }
        json.append("]")

        sendJson(
            output,
            "{\"ok\":true,\"path\":${jsonString(dir.absolutePath)}," +
                "\"parent\":${dir.parentFile?.absolutePath?.let { jsonString(it) } ?: "null"}," +
                "\"subfolders\":$json}"
        )
    }

    private fun handleCreateFolder(context: Context, body: String, output: OutputStream) {
        val parentPath = extractJsonStringField(body, "parentPath") ?: ""
        val name = (extractJsonStringField(body, "name") ?: "").trim()

        if (name.isBlank() || name.contains("/") || name.contains("\\")) {
            sendJson(output, "{\"ok\":false,\"error\":\"Enter a valid folder name\"}")
            return
        }

        val parent = File(parentPath)
        if (!parent.isDirectory) {
            sendJson(output, "{\"ok\":false,\"error\":\"Parent folder no longer exists\"}")
            return
        }

        val newFolder = File(parent, name)

        if (newFolder.exists() && !newFolder.isDirectory) {
            sendJson(output, "{\"ok\":false,\"error\":\"A file with that name already exists\"}")
            return
        }

        if (!newFolder.exists() && !newFolder.mkdirs()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Could not create that folder\"}")
            return
        }

        sendJson(output, "{\"ok\":true,\"path\":${jsonString(newFolder.absolutePath)}}")
    }

    private fun handleAllAction(context: Context, action: String, output: OutputStream) {
        val intent = Intent(context, TorrentService::class.java)
        intent.putExtra("ACTION", action)
        startTorrentService(context, intent)
        sendJson(output, "{\"ok\":true}")
    }

    private fun handleTorrentAction(
        context: Context,
        action: String,
        torrentIndex: Int?,
        deleteFiles: Boolean,
        output: OutputStream
    ) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad torrent index\"}", status = "400 Bad Request")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        val magnet = try {
            TorrentNative.getTorrentMagnet(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        val intent = Intent(context, TorrentService::class.java)
        intent.putExtra("ACTION", action)
        intent.putExtra("TORRENT_INDEX", torrentIndex)
        intent.putExtra("TORRENT_HASH", hash)
        intent.putExtra("TORRENT_MAGNET", magnet)

        if (action == "REMOVE_TORRENT") {
            intent.putExtra("DELETE_FILES", deleteFiles)
        }

        startTorrentService(context, intent)
        AppLog.info("Web UI: $action on torrent $torrentIndex")
        sendJson(output, "{\"ok\":true}")
    }

    // Adds a magnet link only, every file selected - the same as the
    // app's own quick "Add Magnet / Hash" box on the main screen.
    private fun handleAdd(context: Context, body: String, output: OutputStream) {
        val raw = extractJsonStringField(body, "magnet")?.trim()

        if (raw.isNullOrBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing magnet\"}", status = "400 Bad Request")
            return
        }

        val magnet = if (raw.startsWith("magnet:", ignoreCase = true)) {
            raw
        } else {
            TorrentNative.hashToMagnet(raw)
        }

        val intent = Intent(context, TorrentService::class.java)
        intent.putExtra("MAGNET", magnet)
        startTorrentService(context, intent)

        AppLog.info("Web UI: magnet added")
        sendJson(output, "{\"ok\":true}")
    }

    // A web link to a .torrent file: downloaded here on the phone, then
    // handled exactly like an uploaded file (same JSON answer).
    private fun handleFetchTorrentUrl(context: Context, body: String, output: OutputStream) {
        val url = (extractJsonStringField(body, "url") ?: "").trim()

        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            sendJson(output, "{\"ok\":false,\"error\":\"not a web link\"}", status = "400 Bad Request")
            return
        }

        val bytes = try {
            TorrentLinkFetcher.fetch(url)
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "Download failed")}}")
            return
        }

        handleUploadTorrent(context, bytes, output)
    }

    // Feature: upload a .torrent file from the browser. The raw bytes are
    // saved to a temp file under the app's own files dir, then read back
    // with the same native call (getTorrentFiles) the app's own file-
    // selection screen uses, so the browser can show a tick-box list and
    // the user picks which files to actually download before anything is
    // added - this does NOT add the torrent yet, see handleAddTorrentPath.
    private fun handleUploadTorrent(context: Context, bytes: ByteArray, output: OutputStream) {
        if (bytes.isEmpty()) {
            sendJson(output, "{\"ok\":false,\"error\":\"empty upload\"}", status = "400 Bad Request")
            return
        }

        val dir = File(context.filesDir, "webui_uploads")
        dir.mkdirs()

        val file = File(dir, "webui_${System.currentTimeMillis()}.torrent")

        try {
            file.writeBytes(bytes)
        } catch (e: Throwable) {
            sendServerError(output, "could not save upload: ${e.message ?: e.javaClass.simpleName}")
            return
        }

        val fileData = try {
            TorrentNative.getTorrentFiles(file.absolutePath)
        } catch (e: Throwable) {
            sendServerError(output, "could not read torrent: ${e.message ?: e.javaClass.simpleName}")
            return
        }

        if (fileData.isBlank() || fileData.startsWith("ERROR")) {
            sendJson(output, "{\"ok\":false,\"error\":\"not a valid .torrent file\"}", status = "400 Bad Request")
            return
        }

        // Already in the list: merge any new trackers instead of refusing.
        val uploadedHash = try {
            TorrentNative.getTorrentFileHash(file.absolutePath)
        } catch (_: Throwable) {
            ""
        }

        if (uploadedHash.isNotBlank() && isTorrentAlreadyAddedByHash(uploadedHash)) {
            val mergeMessage = mergeTrackersMessage(uploadedHash, file.absolutePath)
            try {
                file.delete()
            } catch (_: Throwable) {
            }
            sendJson(
                output,
                "{\"ok\":false,\"alreadyAdded\":true,\"error\":\"Torrent already added\",\"message\":${jsonString(mergeMessage)}}",
                status = "409 Conflict"
            )
            return
        }

        AppLog.info("Web UI: .torrent uploaded (${file.name})")

        sendJson(
            output,
            "{\"ok\":true,\"path\":${jsonString(file.absolutePath)},\"hash\":${jsonString(uploadedHash)},\"files\":${buildFilesJsonArray(fileData)}}"
        )
    }

    // Feature: file selection for a magnet link. Fetches metadata only
    // (paused, same as MainActivity.showMagnetMetadataScreen) so the
    // browser can poll handleFilesList until the file list is ready and
    // let the user pick which ones to download - handleConfirmMagnet
    // does the actual download start. This does NOT persist or resume
    // anything yet, so cancelling just means removing this torrent (the
    // existing /api/remove/{index} route already does that).
    private fun handleAddMagnetMetadata(context: Context, body: String, output: OutputStream) {
        val raw = extractJsonStringField(body, "magnet")?.trim()

        if (raw.isNullOrBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing magnet\"}", status = "400 Bad Request")
            return
        }

        val magnet = if (raw.startsWith("magnet:", ignoreCase = true)) {
            raw
        } else {
            TorrentNative.hashToMagnet(raw)
        }

        val requestedHash = normalizeHash(extractHashFromMagnetInput(magnet))

        // Bug fix: a magnet from a flaky source (RSS, Online Search) can
        // sit forever with its metadata fetch never finishing - slow/dead
        // peers, no seeders yet, etc. That half-added torrent is still
        // hidden behind pendingMagnetHashes (see addMagnetPaused below),
        // so hasTorrentHash() sees it as real and every later attempt to
        // add the SAME item was refused as "Torrent already added" -
        // forever, with no way to retry, which is what "torrents refuse
        // to add" from RSS/Online Search traced back to. If this exact
        // hash is still only pending (never confirmed), reconnect to
        // that SAME paused torrent instead of refusing the add, so the
        // Web UI can resume waiting on it.
        if (requestedHash.isNotBlank() && pendingMagnetHashes.contains(requestedHash)) {
            val existingIndex = findTorrentIndexByHash(requestedHash)

            if (existingIndex != null) {
                AppLog.info("Web UI: reconnecting to a pending magnet fetch (torrent $existingIndex)")
                sendJson(output, "{\"ok\":true,\"index\":$existingIndex,\"magnet\":${jsonString(magnet)}}")
                return
            }

            // The hash was marked pending but no such torrent exists any
            // more (removed from elsewhere, or a transient lookup
            // failure) - the flag is stale, so drop it and add fresh
            // below rather than refusing forever.
            pendingMagnetHashes.remove(requestedHash)
        }

        // Same check MainActivity.showMagnetMetadataScreen does before
        // it ever calls addMagnetPaused - pulls the hash straight out of
        // the magnet text itself (no torrent handle needed yet) and
        // checks it against every torrent already added. Without this,
        // "re-adding" a torrent that's already downloading opens a
        // SECOND handle for the same hash, which addMagnetPaused pauses
        // - so the real, already-running download stops the instant its
        // paused twin is created, and starts fetching metadata it
        // already has as if from scratch.
        if (isTorrentAlreadyAddedByHash(requestedHash)) {
            val mergeMessage = mergeTrackersMessage(requestedHash, magnet)
            sendJson(
                output,
                "{\"ok\":false,\"alreadyAdded\":true,\"error\":\"Torrent already added\",\"message\":${jsonString(mergeMessage)}}",
                status = "409 Conflict"
            )
            return
        }

        val torrentIndex = try {
            TorrentNative.addMagnetPaused(magnet, getGlobalSaveFolder(context))
        } catch (e: Throwable) {
            -1
        }

        if (torrentIndex <= 0) {
            sendJson(output, "{\"ok\":false,\"error\":\"could not open magnet\"}", status = "400 Bad Request")
            return
        }

        // A magnet link's info-hash is known immediately (it's part of
        // the magnet URI itself), so this is available well before
        // metadata/file-list is - that's exactly why it's safe to hide
        // this torrent by hash starting right now.
        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        val key = normalizeHash(hash)
        if (key.isNotBlank()) {
            pendingMagnetHashes.add(key)
        }

        AppLog.info("Web UI: fetching magnet metadata (torrent $torrentIndex)")
        sendJson(output, "{\"ok\":true,\"index\":$torrentIndex,\"magnet\":${jsonString(magnet)}}")
    }

    // Shared by /api/magnet_files (while metadata is still being
    // fetched) and /api/torrent_files (an already fully-added torrent,
    // for browsing/playing/downloading its files) - both just need "is
    // the file list ready, and if so what is it" for one torrent index.
    private fun handleFilesList(context: Context, torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val fileData = try {
            TorrentNative.getTorrentFilesByIndex(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        if (fileData.isBlank() ||
            fileData == "Metadata not ready" ||
            fileData == "Invalid torrent" ||
            fileData == "No files"
        ) {
            sendJson(output, "{\"ok\":true,\"ready\":false,\"files\":[]}")
            return
        }

        sendJson(output, "{\"ok\":true,\"ready\":true,\"files\":${buildFilesJsonArrayWithProgress(context, torrentIndex, fileData)}}")
    }

    // Feature: per-peer list (IP, client software, TCP/uTP, progress,
    // speeds) for one torrent - MainActivity's own Peers screen in text
    // form. TorrentNative.getTorrentPeers already returns a ready-to-
    // display block ("Invalid torrent"/"No peers" included), so this is
    // just wrapped as JSON rather than reparsed.
    private fun handleTorrentPeers(torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val text = try {
            TorrentNative.getTorrentPeers(torrentIndex)
        } catch (e: Throwable) {
            "Could not load peers"
        }

        sendJson(output, "{\"ok\":true,\"text\":${jsonString(text)}}")
    }

    // Feature: "Trackers" tab - mirrors MainActivity's trackersButton
    // exactly: try getTorrentTrackerStatus first (the detailed per-
    // tracker status block), and only if that throws, fall back to the
    // plain URL list (getTorrentTrackers) under a "Trackers\n\n" header;
    // if even that throws, the same "Could not load tracker status".
    private fun handleTorrentTrackers(torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val text = try {
            TorrentNative.getTorrentTrackerStatus(torrentIndex)
        } catch (e: Throwable) {
            try {
                "Trackers\n\n" + TorrentNative.getTorrentTrackers(torrentIndex)
            } catch (e2: Throwable) {
                "Could not load tracker status"
            }
        }

        // Trackers the user added (only these get a remove bin).
        val user = try {
            TorrentNative.getTorrentUserTrackerUrls(torrentIndex)
                .split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        } catch (_: Throwable) {
            emptyList()
        }

        sendJson(
            output,
            "{\"ok\":true,\"text\":${jsonString(text)},\"user\":[${user.joinToString(",") { jsonString(it) }}]}"
        )
    }

    // Add one or many trackers (paste a list). Same native call the app uses.
    private fun handleTrackerAdd(body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()
        val urls = (extractJsonStringField(body, "urls") ?: "")
            .split(Regex("[\\s,]+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        if (torrentIndex == null || urls.isEmpty()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Paste at least one tracker address\"}", status = "400 Bad Request")
            return
        }

        val hash = try { TorrentNative.getTorrentHash(torrentIndex) } catch (_: Throwable) { "" }

        if (!usableTorrentHash(hash)) {
            sendJson(output, "{\"ok\":false,\"error\":\"Torrent hash not available yet\"}")
            return
        }

        var added = 0
        var existed = 0
        var invalid = 0

        for (url in urls) {
            val result = try {
                TorrentNative.addTorrentTracker(hash, url)
            } catch (_: Throwable) {
                "ERROR|Could not add the tracker"
            }
            when {
                result == "OK" -> added++
                result == "EXISTS" -> existed++
                else -> invalid++
            }
        }

        sendJson(output, "{\"ok\":true,\"added\":$added,\"existed\":$existed,\"invalid\":$invalid}")
    }

    // Remove one tracker the user added earlier (the engine refuses others).
    private fun handleTrackerRemove(body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()
        val url = (extractJsonStringField(body, "url") ?: "").trim()

        if (torrentIndex == null || url.isEmpty()) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad request\"}", status = "400 Bad Request")
            return
        }

        val hash = try { TorrentNative.getTorrentHash(torrentIndex) } catch (_: Throwable) { "" }

        if (!usableTorrentHash(hash)) {
            sendJson(output, "{\"ok\":false,\"error\":\"Torrent hash not available yet\"}")
            return
        }

        val result = try {
            TorrentNative.removeTorrentTracker(hash, url)
        } catch (_: Throwable) {
            "ERROR|Could not remove the tracker"
        }

        if (result == "OK") {
            sendJson(output, "{\"ok\":true}")
        } else {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(result.removePrefix("ERROR|"))}}")
        }
    }

    // Connect to a peer by hand: "IP:port" (IPv6 as [address]:port).
    private fun handlePeerAdd(body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()
        val text = (extractJsonStringField(body, "address") ?: "").trim()

        var ip = ""
        var port = -1

        if (text.startsWith("[")) {
            val close = text.indexOf("]")
            if (close > 1 && text.length > close + 2 && text[close + 1] == ':') {
                ip = text.substring(1, close)
                port = text.substring(close + 2).toIntOrNull() ?: -1
            }
        } else if (text.count { it == ':' } == 1) {
            ip = text.substringBefore(":")
            port = text.substringAfter(":").toIntOrNull() ?: -1
        }

        if (torrentIndex == null || ip.isBlank() || port !in 1..65535) {
            sendJson(output, "{\"ok\":false,\"error\":\"Type it as IP:port, for example 203.0.113.7:51413\"}")
            return
        }

        val hash = try { TorrentNative.getTorrentHash(torrentIndex) } catch (_: Throwable) { "" }

        if (!usableTorrentHash(hash)) {
            sendJson(output, "{\"ok\":false,\"error\":\"Torrent hash not available yet\"}")
            return
        }

        val result = try {
            TorrentNative.addTorrentPeer(hash, ip, port)
        } catch (_: Throwable) {
            "ERROR|Could not add the peer"
        }

        if (result == "OK") {
            sendJson(output, "{\"ok\":true}")
        } else {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(result.removePrefix("ERROR|"))}}")
        }
    }

    // Feature: Tracker Host sidebar - one entry per torrent with the tracker
    // hosts it uses and whether any tracker is in error / warning. Built
    // from the same getTorrentTrackerStatus text the app's own panel parses.
    private val trackerHostRegex =
        Regex("^[A-Za-z][A-Za-z0-9+.-]*://(?:[^/@]*@)?(\\[[^\\]]+\\]|[^/:?#]+)")
    @Volatile private var trackerHostsJson: String = ""
    @Volatile private var trackerHostsStamp: Long = 0L

    private fun handleSiteIcon(context: Context, host: String?, output: OutputStream) {
        val clean = SiteIcons.hostOf(host ?: "")
        val bytes = if (clean.isEmpty()) null else SiteIcons.pngBytes(context, clean)
        if (bytes == null) {
            sendNotFound(output)
            return
        }
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/png\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: max-age=86400\r\n" +
                "Connection: close\r\n" +
                "\r\n"
        output.write(header.toByteArray(StandardCharsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun handleTrackerHosts(output: OutputStream) {
        val now = System.currentTimeMillis()
        if (trackerHostsJson.isNotEmpty() && now - trackerHostsStamp < 900L) {
            sendJson(output, trackerHostsJson)
            return
        }

        val raw = try {
            TorrentNative.getDetailedStatus()
        } catch (_: Throwable) {
            ""
        }
        val count = if (raw.isBlank() || raw == "No torrents" || raw == "No active torrents") 0 else raw.lines().size

        val sb = StringBuilder("{\"ok\":true,\"items\":[")
        var first = true
        for (i in 1..count) {
            val text = try {
                TorrentNative.getTorrentTrackerStatus(i)
            } catch (_: Throwable) {
                continue
            }
            if (!text.startsWith("Tracker Status")) continue

            val hosts = LinkedHashSet<String>()
            var error = false
            var warning = false
            for (block in text.split("URL: ").drop(1)) {
                val line = block.lineSequence().firstOrNull() ?: continue
                val host = trackerHostRegex.find(line.trim())?.groupValues?.get(1)?.lowercase(Locale.US) ?: ""
                if (host.isNotEmpty()) hosts.add(host)
                val status = block.lineSequence().firstOrNull { it.startsWith("Status: ") }
                    ?.removePrefix("Status: ")?.trim() ?: ""
                if (status == "Error / Failed") error = true
                if (status == "Failing") warning = true
                // A real tracker (has a Tier line) that answered but sent its own
                // message, such as "Require passkey or authkey", is a warning too.
                if (status.startsWith("Working") &&
                    block.lineSequence().any { it.startsWith("Tier: ") }
                ) {
                    val msg = block.lineSequence()
                        .firstOrNull { it.startsWith("Message: ") }
                        ?.removePrefix("Message: ")?.trim() ?: ""
                    if (msg !in setOf("", "Announce OK", "No tracker message yet", "No message from the tracker")) {
                        warning = true
                    }
                }
            }

            if (!first) sb.append(',')
            first = false
            sb.append("{\"i\":").append(i).append(",\"h\":[")
            sb.append(hosts.joinToString(",") { jsonString(it) })
            sb.append("],\"e\":").append(if (error) 1 else 0)
            sb.append(",\"w\":").append(if (warning) 1 else 0).append('}')
        }
        sb.append("]}")

        trackerHostsJson = sb.toString()
        trackerHostsStamp = now
        sendJson(output, trackerHostsJson)
    }

    // Feature: "Web Seeds" tab - mirrors MainActivity's webSeedsButton
    // exactly: getTorrentWebSeeds under a "Web Seeds\n\n" header.
    private fun handleTorrentWebSeeds(torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val webSeeds = try {
            TorrentNative.getTorrentWebSeeds(torrentIndex)
        } catch (e: Throwable) {
            "Could not load web seeds"
        }

        sendJson(output, "{\"ok\":true,\"text\":${jsonString("Web Seeds\n\n" + webSeeds)}}")
    }

    // Feature: "Statistics" tab - mirrors MainActivity's statisticsButton
    // exactly: TorrentNative.getTorrentStatistics as-is, no extra header.
    private fun handleTorrentStatistics(context: Context, torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val stats = try {
            TorrentNative.fixTimeLines(TorrentNative.getTorrentStatistics(torrentIndex), context, torrentIndex)
        } catch (e: Throwable) {
            "Could not load statistics"
        }

        sendJson(output, "{\"ok\":true,\"text\":${jsonString(stats)}}")
    }

    // Feature: "Comment" tab - mirrors MainActivity's commentButton
    // exactly: "Torrent Comment\n\n" + getTorrentComment.
    private fun handleReleaseNotes(context: Context, output: OutputStream) {
        val json = try {
            UpdateChecker.notesForWeb(context.applicationContext)
        } catch (e: Throwable) {
            "{\"ok\":false,\"installed\":\"\"}"
        }

        sendJson(output, json)
    }

    private fun handleSpeedHistory(context: Context, periodParam: String?, output: OutputStream) {
        val allowed = intArrayOf(60, 300, 1800, 10800, 21600, 43200, 86400)
        val requested = periodParam?.toIntOrNull() ?: 60
        val period = if (allowed.contains(requested)) requested else 60
        val json = try {
            val snap = SpeedHistory.snapshot(context.applicationContext, period, 240)
            "{\"ok\":true,\"period\":" + period +
                ",\"down\":[" + snap.first.joinToString(",") +
                "],\"up\":[" + snap.second.joinToString(",") + "]}"
        } catch (e: Throwable) {
            "{\"ok\":false}"
        }
        sendJson(output, json)
    }

    private fun handleCheckUpdate(context: Context, output: OutputStream) {
        val json = try {
            UpdateChecker.checkForWeb(context.applicationContext)
        } catch (e: Throwable) {
            "{\"ok\":false,\"notFound\":false,\"installed\":\"\"}"
        }

        sendJson(output, json)
    }

    private fun handlePortForwarding(output: OutputStream) {
        val text = try {
            TorrentNative.getPortForwardingStatus()
        } catch (e: Throwable) {
            "Could not load port forwarding status"
        }

        sendJson(output, "{\"ok\":true,\"text\":${jsonString(text)}}")
    }

    // The downloaded file on the phone for one torrent file, found the
    // same way handleFileServe does (save path + the file's own relative
    // path from the torrent, never a path the browser supplies).
    private fun resolveDownloadedFile(torrentIndex: Int, fileIndex: Int): File? {
        val savePath = try {
            TorrentNative.getTorrentSavePath(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        if (savePath.isBlank()) return null

        val fileData = try {
            TorrentNative.getTorrentFilesByIndex(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        for (line in fileData.split("\n")) {
            if (line.isBlank()) continue

            val parts = line.split("|", limit = 3)
            if (parts.size < 3) continue

            if (parts[0].toIntOrNull() == fileIndex) {
                val file = File(savePath, parts[1])
                val root = try { File(savePath).canonicalPath } catch (e: Exception) { return null }
                val real = try { file.canonicalPath } catch (e: Exception) { return null }
                if (!real.startsWith(root + File.separator)) return null
                return file
            }
        }

        return null
    }

    // Same checks as the app's own Rename file box.
    // ---------------------------------------------------------- Library

    private val libraryDurationRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    // Every finished file of every torrent (same scan as the app's Library
    // screen). Durations come from the shared cache; any that are missing are
    // read in the background, so a later refresh shows them.
    private fun buildLibraryJson(context: Context): String {
        val items = try { LibraryScanner.scan() } catch (_: Throwable) { emptyList() }
        val sb = StringBuilder("[")
        var firstItem = true
        val missing = ArrayList<LibraryScanner.Item>()

        for (item in items) {
            val dur = if (item.kind != "other") LibraryScanner.cachedDurationMs(context, item) else 0L
            if (item.kind != "other" && dur < 0L) missing.add(item)
            if (!firstItem) sb.append(",")
            firstItem = false
            sb.append("{\"t\":").append(item.torrentIndex)
            sb.append(",\"f\":").append(item.fileIndex)
            sb.append(",\"name\":").append(jsonString(item.name))
            sb.append(",\"size\":").append(item.size)
            sb.append(",\"mod\":").append(item.modified)
            sb.append(",\"kind\":").append(jsonString(item.kind))
            sb.append(",\"ext\":").append(jsonString(item.ext))
            sb.append(",\"type\":").append(jsonString(item.typeLabel))
            sb.append(",\"dur\":").append(if (dur > 0L) dur else 0L)
            sb.append("}")
        }
        sb.append("]")

        if (missing.isNotEmpty() && libraryDurationRunning.compareAndSet(false, true)) {
            Thread {
                try {
                    for (item in missing) {
                        LibraryScanner.readDurationMs(context, item)
                    }
                } catch (_: Throwable) {
                } finally {
                    libraryDurationRunning.set(false)
                }
            }.apply { isDaemon = true }.start()
        }

        return sb.toString()
    }

    private fun handleLibraryRename(body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()
        val fileIndex = extractJsonStringField(body, "file")?.toIntOrNull()
        val newName = extractJsonStringField(body, "name") ?: ""

        if (torrentIndex == null || fileIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad request\"}", status = "400 Bad Request")
            return
        }

        val error = LibraryScanner.rename(torrentIndex, fileIndex, newName)

        if (error == null) {
            sendJson(output, "{\"ok\":true}")
        } else {
            sendJson(output, "{\"ok\":false,\"error\":" + jsonString(error) + "}")
        }
    }

    private fun handleFileRename(body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()
        val fileIndex = extractJsonStringField(body, "file")?.toIntOrNull()
        val newName = (extractJsonStringField(body, "name") ?: "").trim()

        if (torrentIndex == null || fileIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad request\"}", status = "400 Bad Request")
            return
        }

        if (newName.isEmpty()) {
            sendJson(output, "{\"ok\":false,\"error\":\"Name cannot be empty\"}")
            return
        }

        if (newName.contains("/") || newName.contains("\\")) {
            sendJson(output, "{\"ok\":false,\"error\":\"Name cannot contain / or \\\\\"}")
            return
        }

        val file = resolveDownloadedFile(torrentIndex, fileIndex)

        if (file == null || !file.exists() || !file.isFile) {
            sendJson(output, "{\"ok\":false,\"error\":\"File not found on the phone (is it downloaded yet?)\"}")
            return
        }

        val parent = file.parentFile

        if (parent == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"Could not rename file\"}")
            return
        }

        val newFile = File(parent, newName)

        if (newFile.exists()) {
            sendJson(output, "{\"ok\":false,\"error\":\"A file with that name already exists\"}")
            return
        }

        val renamed = try { file.renameTo(newFile) } catch (e: Exception) { false }

        if (renamed) {
            sendJson(output, "{\"ok\":true}")
        } else {
            sendJson(output, "{\"ok\":false,\"error\":\"Could not rename file\"}")
        }
    }

    // The exact MediaInfo report of one file of a torrent (same text as the MediaInfo program).
    private fun handleMediaInfo(torrentIndex: Int?, fileIndex: Int?, light: Boolean, output: OutputStream) {
        if (torrentIndex == null || fileIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad request\"}", status = "400 Bad Request")
            return
        }
        val file = resolveDownloadedFile(torrentIndex, fileIndex)
        if (file == null || !file.exists() || !file.isFile) {
            sendJson(output, "{\"ok\":false,\"error\":\"File not found on the phone (is it downloaded yet?)\"}")
            return
        }
        val text = if (light) MediaInfoNative.lightReport(file.absolutePath) else MediaInfoNative.report(file.absolutePath)
        if (text == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"MediaInfo could not read this file\"}")
            return
        }
        sendJson(output, "{\"ok\":true,\"name\":${jsonString(file.name)},\"text\":${jsonString(text)}}")
    }

    private fun handleFileDelete(body: String, output: OutputStream) {
        val torrentIndex = extractJsonStringField(body, "index")?.toIntOrNull()
        val fileIndex = extractJsonStringField(body, "file")?.toIntOrNull()

        if (torrentIndex == null || fileIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"bad request\"}", status = "400 Bad Request")
            return
        }

        val file = resolveDownloadedFile(torrentIndex, fileIndex)

        if (file == null || !file.exists() || !file.isFile) {
            sendJson(output, "{\"ok\":false,\"error\":\"File not found on the phone (is it downloaded yet?)\"}")
            return
        }

        val deleted = try { file.delete() } catch (e: Exception) { false }

        if (deleted) {
            sendJson(output, "{\"ok\":true}")
        } else {
            sendJson(output, "{\"ok\":false,\"error\":\"Could not delete file\"}")
        }
    }

    private fun handleTorrentComment(torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val comment = try {
            TorrentNative.getTorrentComment(torrentIndex)
        } catch (e: Throwable) {
            "Could not load torrent comment"
        }

        sendJson(output, "{\"ok\":true,\"text\":${jsonString("Torrent Comment\n\n" + comment)}}")
    }

    // Feature: "Pieces" tab - mirrors MainActivity.showPiecesDetails
    // exactly: getTorrentPieces, plus getTorrentPieceSize appended when
    // it isn't blank.
    private fun handleTorrentPieces(torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val pieceSize = try {
            TorrentNative.getTorrentPieceSize(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        // Four-state map (downloaded / downloading / missing / skipped),
        // drawn as a coloured grid by the page. Falls back to the plain
        // text map if the engine can't give states yet.
        val stateText = try {
            TorrentNative.getTorrentPieceStates(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        if (stateText.startsWith("OK|")) {
            val newline = stateText.indexOf('\n')
            val header = stateText.substring(0, if (newline < 0) stateText.length else newline).split("|")
            val states = if (newline < 0) "" else stateText.substring(newline + 1)
            val total = header.getOrNull(1)?.toIntOrNull() ?: states.length
            val completed = header.getOrNull(2)?.toIntOrNull() ?: 0
            val sizeBytes = header.getOrNull(3) ?: "?"
            val percent = if (total > 0) (completed.toLong() * 100L / total).toInt() else 0

            val sizeLong = sizeBytes.toLongOrNull() ?: 0L
            val sizeReadable = when {
                sizeLong >= 1024L * 1024L * 1024L -> String.format("%.2f GB", sizeLong / (1024.0 * 1024.0 * 1024.0))
                sizeLong >= 1024L * 1024L -> String.format("%.2f MB", sizeLong / (1024.0 * 1024.0))
                sizeLong >= 1024L -> String.format("%.2f KB", sizeLong / 1024.0)
                else -> "$sizeLong B"
            }

            var text = "Pieces\n\nCompleted: $completed / $total\nProgress: $percent%\nPiece size: $sizeReadable"
            if (states.length < total) text += "\n\nShowing first ${states.length} of $total pieces."

            sendJson(
                output,
                "{\"ok\":true,\"text\":${jsonString(text)},\"states\":${jsonString(states)}}"
            )
            return
        }

        val pieceInfo = try {
            TorrentNative.getTorrentPieces(torrentIndex)
        } catch (e: Throwable) {
            "Could not load pieces"
        }

        val text = if (pieceSize.isBlank()) pieceInfo else "$pieceInfo\n\n$pieceSize"
        sendJson(output, "{\"ok\":true,\"text\":${jsonString(text)}}")
    }

    // Feature: "Swarm Health" tab - mirrors MainActivity's swarmButton
    // exactly: TorrentNative.getTorrentSwarmHealth as-is (it already
    // carries its own "Swarm Health" heading).
    private fun handleTorrentSwarmHealth(torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val text = try {
            TorrentNative.getTorrentSwarmHealth(torrentIndex)
        } catch (e: Throwable) {
            "Could not load swarm health"
        }

        sendJson(output, "{\"ok\":true,\"text\":${jsonString(text)}}")
    }

    // Feature: "General" tab - mirrors MainActivity.showGeneralDetails
    // field-for-field: same native getters, same "torrent_dates" prefs
    // lookup for Added/Completed (by hash, same normalizeHash this file
    // already uses elsewhere - never list index), and the same status-
    // line parsing (split on " • ") for the fields getDetailedStatus
    // carries inline rather than through their own getter.
    private fun handleTorrentGeneral(context: Context, torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        val statusLine = run {
            val status = try {
                TorrentNative.getDetailedStatus()
            } catch (e: Throwable) {
                ""
            }
            val lines = status.lines().filter { it.isNotBlank() }
            if (torrentIndex - 1 in lines.indices) lines[torrentIndex - 1] else ""
        }

        fun fieldAfterName(fieldIndex: Int): String =
            statusLine.split(" • ").getOrNull(fieldIndex) ?: "--"

        fun fieldByPrefix(prefix: String): String =
            statusLine.split(" • ").firstOrNull { it.trim().startsWith(prefix) } ?: "--"

        fun fieldByWord(word: String): String =
            statusLine.split(" • ").firstOrNull { it.trim().startsWith(word) }
                ?.removePrefix(word)?.trim() ?: "--"

        fun eta(): String =
            statusLine.split(" • ").firstOrNull { it.trim().startsWith("ETA:") }
                ?.removePrefix("ETA:")?.trim() ?: "--"

        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (e: Throwable) {
            "Hash not ready"
        }

        fun formatTorrentDate(time: Long): String {
            if (time <= 0L) return "Unknown"
            return try {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(time))
            } catch (e: Throwable) {
                "Unknown"
            }
        }

        fun datePrefsValue(prefix: String): String {
            val key = normalizeHash(hash)
            if (key.isBlank()) return if (prefix == "completed") "Not completed" else "Unknown"
            val time = context.getSharedPreferences("torrent_dates", Context.MODE_PRIVATE)
                .getLong("${prefix}_$key", 0L)
            if (prefix == "completed" && time <= 0L) return "Not completed"
            return formatTorrentDate(time)
        }

        val addedDate = datePrefsValue("added")
        val completedDate = datePrefsValue("completed")

        val trackerHost = try {
            TorrentNative.getTorrentTrackerHost(torrentIndex)
        } catch (e: Throwable) {
            "Unknown tracker"
        }

        val totalSize = try {
            TorrentNative.getTorrentTotalSize(torrentIndex)
        } catch (e: Throwable) {
            "Size not ready"
        }

        val availability = try {
            TorrentNative.getTorrentAvailability(torrentIndex)
        } catch (e: Throwable) {
            "Availability unknown"
        }

        val swarmHealth = try {
            TorrentNative.getTorrentSwarmHealth(torrentIndex)
        } catch (e: Throwable) {
            "Swarm health unavailable"
        }

        val webSeedCount = try {
            TorrentNative.getTorrentWebSeedCount(torrentIndex)
        } catch (e: Throwable) {
            "0"
        }

        val creatorRaw = try {
            TorrentNative.getTorrentCreator(torrentIndex)
        } catch (e: Throwable) {
            "Unknown"
        }

        val creator = if (creatorRaw.isBlank() || creatorRaw.equals("Unknown", ignoreCase = true)) {
            "Unknown (not in this torrent's metadata - magnet-added torrents usually can't carry this field, and some tools don't write it either)"
        } else {
            creatorRaw
        }

        val createdDateRaw = try {
            TorrentNative.getTorrentCreationDate(torrentIndex)
        } catch (e: Throwable) {
            "Unknown"
        }

        val createdDate = if (createdDateRaw.isBlank() || createdDateRaw.equals("Unknown", ignoreCase = true)) {
            "Unknown (same reason as Creator, above)"
        } else {
            createdDateRaw
        }

        val privateTorrent = try {
            if (TorrentNative.isPrivateTorrent(torrentIndex)) "Yes" else "No"
        } catch (e: Throwable) {
            "Unknown"
        }

        val source = try {
            TorrentNative.getTorrentSource(torrentIndex)
        } catch (e: Throwable) {
            "Unknown"
        }

        val encoding = try {
            TorrentNative.getTorrentEncoding(torrentIndex)
        } catch (e: Throwable) {
            "Unknown"
        }

        val name = statusLine.split(" • ").firstOrNull()?.ifBlank { "Torrent $torrentIndex" } ?: "Torrent $torrentIndex"
        val state = fieldAfterName(1)
        val progress = fieldAfterName(2)
        val download = fieldByPrefix("↓")
        val upload = fieldByPrefix("↑")
        val seeds = fieldByWord("Seeds")
        val peers = fieldByWord("Peers")

        // Downloaded / Uploaded / Ratio / Connections come from the same native
        // statistics the Statistics tab uses; the limits from the torrent's own
        // speed limits ("upload|download" in bytes per second, 0 = unlimited).
        val statsForGeneral = try {
            TorrentNative.getTorrentStatistics(torrentIndex)
        } catch (e: Throwable) {
            ""
        }
        fun statValue(label: String): String =
            statsForGeneral.lines().firstOrNull { it.startsWith("$label: ") }
                ?.removePrefix("$label: ")?.trim()?.ifBlank { null } ?: "--"
        val limitParts = try {
            TorrentNative.getTorrentSpeedLimits(hash).split("|")
        } catch (e: Throwable) {
            emptyList()
        }
        fun limitText(raw: String?): String {
            val v = raw?.toLongOrNull() ?: return "--"
            return if (v <= 0L) "unlimited" else "${v / 1024} KB/s"
        }
        val uploadLimitText = limitText(limitParts.getOrNull(0))
        val downloadLimitText = limitText(limitParts.getOrNull(1))

        val text = StringBuilder()
        text.append("General\n\n")
        text.append("Name:\n").append(name).append("\n\n")

        text.append("Transfer\n")
        text.append("Status: ").append(state).append("\n")
        if (state.startsWith("Missing files")) {
            text.append("Files were deleted or moved. Try Force Recheck, or remove the torrent and add it again.\n")
        }
        text.append("Progress: ").append(progress).append("\n")
        text.append("Download Speed: ").append(download).append("\n")
        text.append("Upload Speed: ").append(upload).append("\n")
        text.append("Downloaded: ").append(statValue("Downloaded")).append("\n")
        text.append("Uploaded: ").append(statValue("Uploaded")).append("\n")
        text.append("Share ratio: ").append(statValue("Ratio")).append("\n")
        text.append("Download limit: ").append(downloadLimitText).append("\n")
        text.append("Upload limit: ").append(uploadLimitText).append("\n")
        text.append("Connections: ").append(statValue("Connections")).append("\n")
        text.append("Seeds: ").append(seeds).append("\n")
        text.append("Peers: ").append(peers).append("\n")
        text.append("ETA: ").append(eta()).append("\n")
        text.append("Availability: ").append(availability).append("\n\n")

        text.append("Time\n")
        text.append("Added: ").append(addedDate).append("\n")
        text.append("Completed: ").append(completedDate).append("\n")

        val timeLines = try {
            TorrentNative.localiseLastSeen(TorrentNative.fixTimeLines(TorrentNative.getTorrentTimeLines(torrentIndex), context, torrentIndex))
        } catch (_: Throwable) {
            ""
        }

        if (timeLines.isNotBlank()) {
            text.append(timeLines).append("\n")
        }

        text.append("\nInformation\n")
        text.append("Created with: ").append(creator).append("\n")
        text.append("Created on: ").append(createdDate).append("\n")
        text.append(trackerHost).append("\n")
        text.append("Total size: ").append(totalSize).append("\n")
        text.append(swarmHealth).append("\n")
        text.append("Web Seeds: ").append(webSeedCount).append("\n")
        text.append("Private: ").append(privateTorrent).append("\n")
        val magnetForHashes = try {
            TorrentNative.getTorrentMagnet(torrentIndex)
        } catch (_: Throwable) {
            ""
        }
        text.append("Info Hash v1: ").append(TorrentNative.infoHashV1(hash, magnetForHashes)).append("\n")
        text.append("Info Hash v2: ").append(TorrentNative.infoHashV2(hash, magnetForHashes)).append("\n")
        val peerSources = try {
            TorrentNative.getTorrentPeerSources(torrentIndex)
        } catch (e: Throwable) {
            ""
        }
        if (peerSources.isNotBlank()) {
            text.append(peerSources).append("\n")
        }
        text.append("Source: ").append(source).append("\n")
        text.append("Encoding: ").append(encoding).append("\n")

        sendJson(output, "{\"ok\":true,\"text\":${jsonString(text.toString())}}")
    }

    // Feature: Force Recheck / Force Reannounce - same native calls as
    // MainActivity's own buttons (both fire-and-forget, no return value).
    // Move to Top/Up/Down/Bottom - same TorrentQueue the app's own buttons
    // use. Body: {"dir":"top|up|down|bottom","selected":"1,2","visible":"1,2,3"}
    // (native 1-based indexes, resolved to hashes here).
    // ---- Backup & Restore (same BackupManager as the app's own screen) ----

    // Just the version name, e.g. "v4.77", for the Web UI title.
    private fun webAppVersionName(context: Context): String {
        return try {
            "v" + (context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "")
        } catch (_: Exception) {
            ""
        }
    }

    private fun webAppVersionLabel(context: Context): String {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION") info.versionCode.toLong()
            }
            "${info.versionName} ($code)"
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun handleBackupDownload(context: Context, output: OutputStream) {
        try {
            try {
                TorrentNative.saveResumeData(2500)
            } catch (_: Throwable) {
            }

            val bos = java.io.ByteArrayOutputStream()
            BackupManager.createBackup(context, bos, webAppVersionLabel(context))
            val bytes = bos.toByteArray()

            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date())

            val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/zip\r\n" +
                    "Content-Disposition: attachment; filename=\"TorrentOr-backup-$stamp.zip\"\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
            output.write(header.toByteArray(StandardCharsets.UTF_8))
            output.write(bytes)
            output.flush()
        } catch (e: Throwable) {
            sendServerError(output, e.message ?: "Backup failed")
        }
    }

    private fun handleRestorePreview(context: Context, body: ByteArray, output: OutputStream) {
        try {
            if (body.isEmpty()) {
                sendJson(output, "{\"ok\":false,\"error\":\"No file received\"}")
                return
            }

            val p = BackupManager.readPreview(context, java.io.ByteArrayInputStream(body))

            sendJson(
                output,
                "{\"ok\":true," +
                    "\"createdAt\":${jsonString(BackupManager.formatDate(p.createdAt))}," +
                    "\"appVersion\":${jsonString(p.appVersion)}," +
                    "\"torrents\":${p.torrentCount}," +
                    "\"resume\":${p.resumeCount}," +
                    "\"settings\":${p.settingsFileCount}}"
            )
        } catch (e: BackupManager.BackupException) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "Invalid backup")}}")
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "Could not read backup")}}")
        }
    }

    private fun handleRestore(context: Context, query: String, body: ByteArray, output: OutputStream) {
        try {
            if (body.isEmpty()) {
                sendJson(output, "{\"ok\":false,\"error\":\"No file received\"}")
                return
            }

            val replace = query.split("&").any { it == "mode=replace" }

            val r = BackupManager.restore(context, java.io.ByteArrayInputStream(body), replace)

            val intent = Intent(context, TorrentService::class.java)
            intent.putExtra("ACTION", "RESTORE_RELOAD")
            intent.putExtra("REPLACE", replace)
            startTorrentService(context, intent)

            sendJson(
                output,
                "{\"ok\":true," +
                    "\"replace\":$replace," +
                    "\"inBackup\":${r.torrentsInBackup}," +
                    "\"added\":${r.torrentsAdded}," +
                    "\"alreadyPresent\":${r.torrentsAlreadyPresent}," +
                    "\"skipped\":${r.torrentsSkipped}," +
                    "\"resume\":${r.resumeFiles}," +
                    "\"settings\":${r.settingsFiles}}"
            )
        } catch (e: BackupManager.BackupException) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "Restore failed")}}")
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "Restore failed")}}")
        }
    }

    private fun handleQueueMove(context: Context, body: String, output: OutputStream) {
        val dir = extractJsonStringField(body, "dir") ?: ""

        fun hashes(field: String): List<String> =
            (extractJsonStringField(body, field) ?: "")
                .split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .map {
                    try {
                        TorrentNative.getTorrentHash(it)
                    } catch (_: Throwable) {
                        ""
                    }
                }

        try {
            val raw = TorrentNative.getDetailedStatus()
            val count = if (raw.isBlank() || raw == "No torrents" || raw == "Engine not ready") {
                0
            } else {
                raw.lines().count { it.isNotBlank() }
            }

            val all = (1..count).map {
                try {
                    TorrentNative.getTorrentHash(it)
                } catch (_: Throwable) {
                    ""
                }
            }

            val changed = TorrentQueue.move(
                context,
                dir,
                all,
                hashes("selected").toSet(),
                hashes("visible").toSet()
            )

            sendJson(output, "{\"ok\":true,\"changed\":$changed}")
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "failed")}}")
        }
    }

    private fun handleForceAction(kind: String, torrentIndex: Int?, output: OutputStream) {
        if (torrentIndex == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        try {
            if (kind == "recheck") {
                TorrentNative.forceRecheck(torrentIndex)
            } else {
                TorrentNative.forceReannounce(torrentIndex)
            }
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "failed")}}", status = "500 Internal Server Error")
            return
        }

        sendJson(output, "{\"ok\":true}")
    }

    // Reads the saved "selected_<hash>" CSV from the same "file_priorities"
    // prefs file MainActivity.saveFileSelectionForTorrent/
    // getSavedFileSelectionForTorrent use, so a selection made in the app
    // or the Web UI is picked up by both. Null means "nothing saved yet",
    // which (matching MainActivity.showFilesForOpening exactly) means
    // every file defaults to selected.
    private fun getSavedFileSelectionForTorrent(context: Context, torrentIndex: Int): Set<Int>? {
        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        val key = normalizeHash(hash)
        if (key.isBlank()) return null

        val value = context.getSharedPreferences("file_priorities", Context.MODE_PRIVATE)
            .getString("selected_$key", null) ?: return null

        return value.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
    }

    // Same shape as buildFilesJsonArray, plus each file's own download
    // percent (TorrentNative.getTorrentFileProgress), its Seeds/Peers
    // swarm counts (TorrentNative.getTorrentFileSwarm - same figures
    // MainActivity's Files tab shows inline per file), and whether it's
    // currently selected to download (for the Web UI's own "Priority"
    // tab checkboxes). A magnet still mid file-selection (not yet
    // confirmed - see pendingMagnetHashes) has no real progress/swarm
    // data yet, so this falls back to 0 for every file rather than
    // failing the whole list; that's also what getTorrentFileProgress/
    // getTorrentFileSwarm themselves return for anything not ready yet.
    private fun buildFilesJsonArrayWithProgress(context: Context, torrentIndex: Int, fileData: String): String {
        val progressByIndex = mutableMapOf<Int, Int>()
        val exactPercentByIndex = mutableMapOf<Int, Double>()
        val downloadedByIndex = mutableMapOf<Int, Long>()

        val progressData = try {
            TorrentNative.getTorrentFileProgress(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        for (line in progressData.split("\n")) {
            if (line.isBlank()) continue

            val parts = line.split("|", limit = 5)
            if (parts.size < 5) continue

            val fileIndex = parts[0].toIntOrNull() ?: continue
            val percent = parts[4].toIntOrNull() ?: continue

            progressByIndex[fileIndex] = percent
            downloadedByIndex[fileIndex] = parts[2].toLongOrNull() ?: 0L

            // Exact percent with one decimal, rounded down (100 only when done).
            val doneBytes = parts[2].toLongOrNull() ?: 0L
            val totalBytes = parts[3].toLongOrNull() ?: 0L
            exactPercentByIndex[fileIndex] = when {
                totalBytes <= 0L -> 0.0
                doneBytes >= totalBytes -> 100.0
                else -> Math.floor(doneBytes * 1000.0 / totalBytes) / 10.0
            }
        }

        data class Swarm(
            val seeds: Int,
            val peers: Int,
            val totalSeeds: Int,
            val totalPeers: Int,
            val availability: Int,
            val copiesMilli: Int,
            val uploading: Int
        )
        val swarmByIndex = mutableMapOf<Int, Swarm>()

        val swarmData = try {
            TorrentNative.getTorrentFileSwarm(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        for (line in swarmData.split("\n")) {
            if (line.isBlank()) continue

            val parts = line.split("|", limit = 8)
            if (parts.size < 6) continue

            val fileIndex = parts[0].toIntOrNull() ?: continue
            val seeds = parts[1].toIntOrNull() ?: 0
            val peers = parts[2].toIntOrNull() ?: 0
            val totalSeeds = parts[3].toIntOrNull() ?: 0
            val totalPeers = parts[4].toIntOrNull() ?: 0
            val availability = parts.getOrNull(6)?.toIntOrNull() ?: -1
            val copiesMilli = parts.getOrNull(7)?.toIntOrNull() ?: -1

            val uploading = parts[5].toIntOrNull() ?: 0

            swarmByIndex[fileIndex] = Swarm(seeds, peers, totalSeeds, totalPeers, availability, copiesMilli, uploading)
        }

        val savedSelection = getSavedFileSelectionForTorrent(context, torrentIndex)

        val filesJson = StringBuilder("[")
        var first = true

        for (line in fileData.split("\n")) {
            if (line.isBlank()) continue

            val parts = line.split("|", limit = 3)
            if (parts.size < 3) continue

            val index = parts[0].toIntOrNull() ?: continue
            val name = parts[1]
            val size = parts[2].toLongOrNull() ?: 0L
            val percent = exactPercentByIndex[index] ?: (progressByIndex[index] ?: 0).toDouble()
            val swarm = swarmByIndex[index]
            val selected = savedSelection?.contains(index) ?: true

            if (!first) filesJson.append(",")
            first = false

            filesJson.append("{\"index\":").append(index)
                .append(",\"name\":").append(jsonString(name))
                .append(",\"size\":").append(size)
                .append(",\"percent\":").append(percent)
                .append(",\"downloaded\":").append(downloadedByIndex[index] ?: 0L)
                .append(",\"uploading\":").append(swarm?.uploading ?: 0)
                .append(",\"seeds\":").append(swarm?.seeds ?: 0)
                .append(",\"peers\":").append(swarm?.peers ?: 0)
                .append(",\"totalSeeds\":").append(swarm?.totalSeeds ?: 0)
                .append(",\"totalPeers\":").append(swarm?.totalPeers ?: 0)
                .append(",\"availability\":").append(swarm?.availability ?: -1)
                .append(",\"copiesMilli\":").append(swarm?.copiesMilli ?: -1)
                .append(",\"selected\":").append(selected)
                .append("}")
        }

        filesJson.append("]")
        return filesJson.toString()
    }

    // Feature: lets the user change which files download on a torrent
    // that's already been added - not just at add-time. Mirrors
    // MainActivity.applyFilePrioritySelectionNow exactly: sets the file
    // priorities natively, then saves the selection to the same
    // "file_priorities" prefs file (by hash, never list index - see the
    // pendingMagnetHashes comment above for why) so it survives and is
    // shared with the app's own Files tab.
    private fun handleSetFilePriorities(context: Context, body: String, output: OutputStream) {
        val index = extractJsonStringField(body, "index")?.toIntOrNull()
        val selected = extractJsonStringField(body, "selected") ?: ""

        if (index == null) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index\"}", status = "400 Bad Request")
            return
        }

        try {
            TorrentNative.setTorrentFilePriorities(index, selected)
        } catch (e: Throwable) {
            sendJson(output, "{\"ok\":false,\"error\":${jsonString(e.message ?: "Could not apply file selection")}}", status = "500 Internal Server Error")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(index)
        } catch (_: Throwable) {
            ""
        }

        val key = normalizeHash(hash)
        if (key.isNotBlank()) {
            context.getSharedPreferences("file_priorities", Context.MODE_PRIVATE)
                .edit()
                .putString("selected_$key", selected)
                .commit()
        }

        sendJson(output, "{\"ok\":true}")
    }

    // Feature: confirms a magnet's file selection and actually starts
    // the download - the same two steps MainActivity's "Download
    // Selected"/"Download All" buttons do for a magnet: set file
    // priorities (only when a subset was picked - leaving every file at
    // its default priority is what "download all" means here, same as
    // the .torrent-file flow's SELECTED_INDEXES being omitted) and
    // persist the magnet (SAVE_MAGNET_ONLY, exactly what
    // MainActivity.saveMagnetOnly() sends) plus the selection (written
    // to the same "file_priorities" prefs file
    // saveFileSelectionForTorrent() uses) so this torrent survives an
    // app restart like any other, before resuming it.
    private fun handleConfirmMagnet(context: Context, body: String, output: OutputStream) {
        val index = extractJsonStringField(body, "index")?.toIntOrNull()
        val magnet = extractJsonStringField(body, "magnet")
        val selected = extractJsonStringField(body, "selected")

        if (index == null || magnet.isNullOrBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing index or magnet\"}", status = "400 Bad Request")
            return
        }

        val hash = try {
            TorrentNative.getTorrentHash(index)
        } catch (_: Throwable) {
            ""
        }

        val key = normalizeHash(hash)

        // Confirmed - this torrent is real now, so it's allowed to show
        // up in the list from here on.
        if (key.isNotBlank()) {
            pendingMagnetHashes.remove(key)
        }

        if (!selected.isNullOrBlank()) {
            try {
                TorrentNative.setTorrentFilePriorities(index, selected)
            } catch (_: Throwable) {
            }

            if (key.isNotBlank()) {
                context.getSharedPreferences("file_priorities", Context.MODE_PRIVATE)
                    .edit()
                    .putString("selected_$key", selected)
                    .commit()
            }
        }

        val saveIntent = Intent(context, TorrentService::class.java)
        saveIntent.putExtra("ACTION", "SAVE_MAGNET_ONLY")
        saveIntent.putExtra("MAGNET", magnet)
        startTorrentService(context, saveIntent)

        try {
            TorrentNative.resumeTorrent(index)
        } catch (_: Throwable) {
        }

        AppLog.info("Web UI: magnet download confirmed (torrent $index)")
        sendJson(output, "{\"ok\":true}")
    }

    // Same numbers as the app's Streaming screen. The head of the file that
    // must be there before playback is 2% of it, between 6 and 24 MB.
    private fun streamStatusJson(tIdx: Int, fIdx: Int, prepare: Boolean): String {
        if (prepare) {
            try {
                TorrentNative.streamPrepare(tIdx, fIdx)
            } catch (_: Throwable) {
            }
        }

        val base = 6L * 1024 * 1024
        var line = try {
            TorrentNative.streamStatus(tIdx, fIdx, base)
        } catch (_: Throwable) {
            "ERR|native error"
        }
        var parts = line.split("|")

        if (parts.getOrNull(0) == "OK") {
            val size = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            val head = minOf(size, maxOf(base, minOf(24L * 1024 * 1024, size / 50)))
            if (head != base) {
                line = try {
                    TorrentNative.streamStatus(tIdx, fIdx, head)
                } catch (_: Throwable) {
                    "ERR|native error"
                }
                parts = line.split("|")
            }
        }

        if (parts.getOrNull(0) != "OK" || parts.size < 13) {
            val why = (parts.getOrNull(1) ?: "Waiting").replace("\"", "'")
            return "{\"ok\":false,\"error\":\"$why\"}"
        }

        val first = parts[2].toIntOrNull() ?: 0
        val last = parts[3].toIntOrNull() ?: 0

        var states = ""
        try {
            val raw = TorrentNative.getTorrentPieceStates(tIdx)
            val nl = raw.indexOf('\n')
            if (raw.startsWith("OK") && nl >= 0) {
                val all = raw.substring(nl + 1).trim()
                val from = first.coerceIn(0, all.length)
                val to = (last + 1).coerceIn(from, all.length)
                states = all.substring(from, to)
            }
        } catch (_: Throwable) {
        }

        val have = (parts[5].toIntOrNull() ?: 0) + (parts[7].toIntOrNull() ?: 0)
        val total = (parts[6].toIntOrNull() ?: 0) + (parts[8].toIntOrNull() ?: 0)

        return "{\"ok\":true,\"size\":" + parts[1] +
                ",\"first\":" + first +
                ",\"last\":" + last +
                ",\"have\":" + have +
                ",\"total\":" + total +
                ",\"done\":" + parts[9] +
                ",\"rate\":" + parts[10] +
                ",\"peers\":" + (parts[11].toIntOrNull() ?: 0) +
                ",\"status\":\"" + parts[12].replace("\"", "'") + "\"" +
                ",\"states\":\"" + states.replace("\"", "").replace("\\", "") + "\"}"
    }

    // Parses "index/fileIndex" (what's left of the URL after /stream/ or
    // /download/) and hands off to handleFileServe.
    private fun handleStreamOrDownload(
        pathSuffix: String,
        rangeHeader: String?,
        attachment: Boolean,
        output: OutputStream
    ) {
        val segments = pathSuffix.split("/")
        val torrentIndex = segments.getOrNull(0)?.toIntOrNull()
        val fileIndex = segments.getOrNull(1)?.toIntOrNull()

        if (torrentIndex == null || fileIndex == null) {
            sendNotFound(output)
            return
        }

        // Video/audio played inline go through StreamSupport, which waits
        // for the needed pieces, so playback works while the file is still
        // downloading (and behaves exactly like before when it is complete).
        if (!attachment) {
            val shownName = segments.getOrNull(2)?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: ""
            // "View as text": any file, shown as plain text.
            if (shownName.endsWith(".astext")) {
                StreamSupport.serve(torrentIndex, fileIndex, rangeHeader, output, true)
                return
            }
            val ct = StreamSupport.contentType(shownName)
            if (ct.startsWith("video/") || ct.startsWith("audio/") || ct.startsWith("image/") || ct.startsWith("text/")) {
                StreamSupport.serve(torrentIndex, fileIndex, rangeHeader, output)
                return
            }
        }

        handleFileServe(torrentIndex, fileIndex, rangeHeader, attachment, output)
    }

    // Feature: serves one file's actual bytes straight off disk, with
    // HTTP byte-range support (what lets a browser's <video>/<audio>
    // element seek instead of only ever starting from byte 0, and what
    // lets a stalled download resume where it left off). The file's
    // real location is save_path (read live from the handle, see
    // getTorrentSavePath in torrentor.cpp) plus its own relative path
    // from getTorrentFilesByIndex - never a path the browser supplies
    // itself, so this can't be used to read arbitrary files on the
    // device. A file that hasn't finished downloading yet (or doesn't
    // exist on disk at all) is reported as 404 rather than serving
    // whatever partial/garbage bytes happen to be there.
    private fun handleFileServe(
        torrentIndex: Int,
        fileIndex: Int,
        rangeHeader: String?,
        attachment: Boolean,
        output: OutputStream
    ) {
        val savePath = try {
            TorrentNative.getTorrentSavePath(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        if (savePath.isBlank()) {
            sendNotFound(output)
            return
        }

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

        if (relativePath == null) {
            sendNotFound(output)
            return
        }

        val file = File(savePath, relativePath)

        if (!file.exists() || !file.isFile) {
            sendJson(output, "{\"ok\":false,\"error\":\"file not downloaded yet\"}", status = "404 Not Found")
            return
        }

        val totalLength = file.length()
        var start = 0L
        var end = totalLength - 1
        var partial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val rangeParts = rangeHeader.removePrefix("bytes=").split("-", limit = 2)
            val rangeStart = rangeParts.getOrNull(0)?.toLongOrNull()
            val rangeEnd = rangeParts.getOrNull(1)?.toLongOrNull()

            if (rangeStart != null) {
                start = rangeStart
                end = rangeEnd ?: (totalLength - 1)
                partial = true
            } else if (rangeEnd != null) {
                // "bytes=-500" means "the last 500 bytes".
                start = (totalLength - rangeEnd).coerceAtLeast(0)
                end = totalLength - 1
                partial = true
            }
        }

        if (end > totalLength - 1) end = totalLength - 1
        if (start < 0) start = 0

        if (totalLength > 0 && start > end) {
            val header = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    "Content-Range: bytes */$totalLength\r\n" +
                    "Connection: close\r\n\r\n"
            output.write(header.toByteArray(StandardCharsets.UTF_8))
            output.flush()
            return
        }

        val length = if (totalLength == 0L) 0L else end - start + 1
        val disposition = if (attachment) "attachment" else "inline"
        val safeFileName = file.name.replace("\"", "'")

        val headerBuilder = StringBuilder()
        headerBuilder.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        headerBuilder.append("Content-Type: ${guessContentType(file.name)}\r\n")
        headerBuilder.append("Accept-Ranges: bytes\r\n")
        headerBuilder.append("Content-Disposition: $disposition; filename=\"$safeFileName\"\r\n")
        headerBuilder.append("Content-Length: $length\r\n")

        if (partial) {
            headerBuilder.append("Content-Range: bytes $start-$end/$totalLength\r\n")
        }

        headerBuilder.append("Connection: close\r\n\r\n")
        output.write(headerBuilder.toString().toByteArray(StandardCharsets.UTF_8))

        if (length > 0) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buffer = ByteArray(65536)
                var remaining = length

                while (remaining > 0) {
                    val toRead = if (remaining < buffer.size) remaining.toInt() else buffer.size
                    val n = raf.read(buffer, 0, toRead)
                    if (n == -1) break
                    output.write(buffer, 0, n)
                    remaining -= n
                }
            }
        }

        output.flush()
    }

    private fun handleDirectApi(
        context: Context,
        method: String,
        name: String,
        id: String?,
        body: String,
        output: OutputStream
    ) {
        DirectDownloadManager.init(context.applicationContext)
        val result = DirectWebApi.handle(method, name, id, body, getGlobalSaveFolder(context))
        if (result == null) sendNotFound(output) else sendJson(output, result)
    }

    // A direct download that is streamed while it downloads (or is finished), for the browser's own player.
    private fun handleDirectStream(context: Context, id: String?, rangeHeader: String?, output: OutputStream) {
        DirectDownloadManager.init(context.applicationContext)
        val item = DirectDownloadManager.find(id ?: "")
        if (item == null || (item.status != DirectStatus.COMPLETED && !item.stream)) {
            sendJson(output, "{\"ok\":false,\"error\":\"streaming is not on for this download\"}", status = "404 Not Found")
            return
        }
        try {
            DirectStream.serve(item, "GET", rangeHeader, output)
        } catch (e: Exception) {
            // The browser closed the connection (seeking does that).
        }
    }

    // A finished direct download, sent to the browser (with Range support).
    // Only the file of a COMPLETED direct download in the list can be fetched.
    private fun handleDirectFile(context: Context, id: String?, rangeHeader: String?, output: OutputStream) {
        DirectDownloadManager.init(context.applicationContext)
        val item = DirectDownloadManager.find(id ?: "")
        if (item == null || item.status != DirectStatus.COMPLETED) {
            sendJson(output, "{\"ok\":false,\"error\":\"file not downloaded yet\"}", status = "404 Not Found")
            return
        }
        val file = File(item.folder, item.fileName)
        if (!file.isFile) {
            sendJson(output, "{\"ok\":false,\"error\":\"the file is no longer on the device\"}", status = "404 Not Found")
            return
        }

        val totalLength = file.length()
        var start = 0L
        var end = totalLength - 1
        var partial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val rangeParts = rangeHeader.removePrefix("bytes=").split("-", limit = 2)
            val rangeStart = rangeParts.getOrNull(0)?.toLongOrNull()
            val rangeEnd = rangeParts.getOrNull(1)?.toLongOrNull()
            if (rangeStart != null) {
                start = rangeStart
                end = rangeEnd ?: (totalLength - 1)
                partial = true
            } else if (rangeEnd != null) {
                start = (totalLength - rangeEnd).coerceAtLeast(0)
                end = totalLength - 1
                partial = true
            }
        }
        if (end > totalLength - 1) end = totalLength - 1
        if (start < 0) start = 0

        if (totalLength > 0 && start > end) {
            val header = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    "Content-Range: bytes */$totalLength\r\n" +
                    "Connection: close\r\n\r\n"
            output.write(header.toByteArray(StandardCharsets.UTF_8))
            output.flush()
            return
        }

        val length = if (totalLength == 0L) 0L else end - start + 1
        val safeFileName = file.name.replace("\"", "'")
        val h = StringBuilder()
        h.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        h.append("Content-Type: ${guessContentType(file.name)}\r\n")
        h.append("Accept-Ranges: bytes\r\n")
        h.append("Content-Disposition: attachment; filename=\"$safeFileName\"\r\n")
        h.append("Content-Length: $length\r\n")
        if (partial) h.append("Content-Range: bytes $start-$end/$totalLength\r\n")
        h.append("Connection: close\r\n\r\n")
        output.write(h.toString().toByteArray(StandardCharsets.UTF_8))

        if (length > 0) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buffer = ByteArray(65536)
                var remaining = length
                while (remaining > 0) {
                    val toRead = if (remaining < buffer.size) remaining.toInt() else buffer.size
                    val n = raf.read(buffer, 0, toRead)
                    if (n == -1) break
                    output.write(buffer, 0, n)
                    remaining -= n
                }
            }
        }
        output.flush()
    }

    private fun guessContentType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg", "oga" -> "audio/ogg"
            "txt", "nfo", "srt", "vtt", "log", "md" -> "text/plain; charset=utf-8"
            "pdf" -> "application/pdf"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }
    }

    // The default download folder, the same SharedPreferences
    // MainActivity.getGlobalSaveFolder() reads - read directly here
    // rather than through MainActivity, since a Web UI request may
    // arrive with no Activity around at all.
    private fun getGlobalSaveFolder(context: Context): String {
        return context.getSharedPreferences("save_folder_settings", Context.MODE_PRIVATE)
            .getString("global_save_path", "/storage/emulated/0/Download")
            ?: "/storage/emulated/0/Download"
    }

    // Mirrors MainActivity.normalizeHashForDateKey() - same per-torrent
    // SharedPreferences key shape, used here so a Web UI file selection
    // for a magnet is found the same way an in-app one would be.
    private fun normalizeHash(hash: String): String {
        return hash.trim().lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    // Mirrors MainActivity.extractHashFromMagnetInput() exactly - pulls
    // the info-hash straight out of magnet text, no torrent handle
    // involved, so it can be checked against existing torrents before
    // anything is added.
    private fun extractHashFromMagnetInput(value: String): String {
        val text = value.trim()

        val btihIndex = text.indexOf("btih:", ignoreCase = true)
        if (btihIndex >= 0) {
            val start = btihIndex + "btih:".length
            val end = text.indexOf("&", start)

            return if (end >= 0) {
                text.substring(start, end).trim().lowercase()
            } else {
                text.substring(start).trim().lowercase()
            }
        }

        TorrentNative.v2HashFromMagnet(text)?.let { return it }

        return text
            .removePrefix("magnet:?xt=urn:")
            .removePrefix("btih:")
            .trim()
            .lowercase()
    }

    // Finds a torrent's index by its info-hash, used by
    // handleAddMagnetMetadata to reconnect a repeated add to the SAME
    // already-paused torrent instead of refusing it outright. Same
    // per-index getTorrentHash() walk buildStatusJson's loop does,
    // bounded by the same line count getDetailedStatus() gives it.
    private fun findTorrentIndexByHash(hash: String): Int? {
        if (hash.isBlank()) return null

        val raw = try {
            TorrentNative.getDetailedStatus()
        } catch (_: Throwable) {
            ""
        }

        if (raw.isBlank() || raw == "No torrents" || raw == "No active torrents") {
            return null
        }

        for (index in 1..raw.lines().size) {
            val candidate = try {
                normalizeHash(TorrentNative.getTorrentHash(index))
            } catch (_: Throwable) {
                ""
            }

            if (candidate == hash) return index
        }

        return null
    }

    // Merges the new source's trackers (a .torrent path or a magnet) into
    // the torrent that is already added, and says what happened in words.
    private fun mergeTrackersMessage(hash: String, source: String): String {
        val result = try {
            TorrentNative.mergeTorrentTrackers(hash, source)
        } catch (_: Throwable) {
            ""
        }

        if (result.startsWith("OK|")) {
            val added = result.split("|").getOrNull(1)?.toIntOrNull() ?: 0
            return if (added > 0) {
                "Torrent already added - merged $added new tracker" + (if (added == 1) "" else "s")
            } else {
                "Torrent already added - no new trackers to merge"
            }
        }

        if (result == "PRIVATE") {
            return "Torrent already added (private torrent - trackers not merged)"
        }

        return "Torrent already added"
    }

    // Mirrors MainActivity.isTorrentAlreadyAddedByHash().
    private fun isTorrentAlreadyAddedByHash(hash: String): Boolean {
        if (hash.isBlank()) {
            return false
        }

        return try {
            TorrentNative.hasTorrentHash(hash)
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildFilesJsonArray(fileData: String): String {
        val filesJson = StringBuilder("[")
        var first = true

        for (line in fileData.split("\n")) {
            if (line.isBlank()) continue

            val parts = line.split("|", limit = 3)
            if (parts.size < 3) continue

            val index = parts[0].toIntOrNull() ?: continue
            val name = parts[1]
            val size = parts[2].toLongOrNull() ?: 0L

            if (!first) filesJson.append(",")
            first = false

            filesJson.append("{\"index\":").append(index)
                .append(",\"name\":").append(jsonString(name))
                .append(",\"size\":").append(size)
                .append("}")
        }

        filesJson.append("]")
        return filesJson.toString()
    }

    private fun parseQueryParam(query: String, key: String): String? {
        for (pair in query.split("&")) {
            if (pair.isBlank()) continue

            val parts = pair.split("=", limit = 2)
            if (parts.getOrNull(0) == key) {
                val raw = parts.getOrNull(1) ?: return ""

                return try {
                    URLDecoder.decode(raw, "UTF-8")
                } catch (_: Throwable) {
                    raw
                }
            }
        }

        return null
    }

    // Feature: actually adds the .torrent a prior /api/upload_torrent
    // call saved, with either every file (selected blank/absent) or just
    // the ticked ones - the same TORRENT_PATH/SELECTED_INDEXES Intent the
    // app's own "Download Selected"/"Download All" buttons send.
    private fun handleAddTorrentPath(context: Context, body: String, output: OutputStream) {
        val path = extractJsonStringField(body, "path")
        val selected = extractJsonStringField(body, "selected")

        if (path.isNullOrBlank()) {
            sendJson(output, "{\"ok\":false,\"error\":\"missing path\"}", status = "400 Bad Request")
            return
        }

        // Sequential Download / first-and-last-pieces choices from the file
        // selection screen: saved by info-hash in the same prefs the app
        // uses, and TorrentService applies them once the torrent is added.
        val wantSequential = extractJsonStringField(body, "sequential") == "true"
        val wantFirstLast = extractJsonStringField(body, "firstlast") == "true"

        if (wantSequential || wantFirstLast) {
            val fileHash = try {
                TorrentNative.getTorrentFileHash(path)
            } catch (_: Throwable) {
                ""
            }
            val prefKey = fileHash.trim().lowercase().replace(Regex("[^a-z0-9]"), "")

            if (prefKey.isNotBlank()) {
                if (wantSequential) {
                    context.getSharedPreferences("sequential_download", Context.MODE_PRIVATE)
                        .edit().putBoolean(prefKey, true).apply()
                }
                if (wantFirstLast) {
                    context.getSharedPreferences("firstlast_priority", Context.MODE_PRIVATE)
                        .edit().putBoolean(prefKey, true).apply()
                }
            }
        }

        val intent = Intent(context, TorrentService::class.java)
        intent.putExtra("TORRENT_PATH", path)

        if (!selected.isNullOrBlank()) {
            intent.putExtra("SELECTED_INDEXES", selected)
        }

        startTorrentService(context, intent)

        AppLog.info("Web UI: .torrent added from upload")
        sendJson(output, "{\"ok\":true}")
    }

    // Minimal, dependency-free extraction of one top-level string field
    // from a small JSON body like {"magnet":"..."} - this server never
    // needs anything more than a couple of flat fields, so pulling in a
    // real JSON parser would be overkill.
    private fun extractJsonStringField(json: String, field: String): String? {
        val pattern = Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val match = pattern.find(json) ?: return null

        return match.groupValues[1]
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\\\", "\\")
    }

    private fun startTorrentService(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    // ---------------------------------------------------------- HTTP responses

    private fun sendHtml(output: OutputStream, html: String) {
        writeResponse(output, "200 OK", "text/html; charset=utf-8", html.toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendJson(output: OutputStream, json: String, status: String = "200 OK") {
        writeResponse(output, status, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendNotFound(output: OutputStream) {
        writeResponse(output, "404 Not Found", "text/plain; charset=utf-8", "Not found".toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendServerError(output: OutputStream, message: String) {
        val json = "{\"ok\":false,\"error\":${jsonString(message)}}"
        writeResponse(output, "500 Internal Server Error", "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendUnauthorized(output: OutputStream) {
        val bytes = "Authentication required".toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 401 Unauthorized\r\n" +
                "WWW-Authenticate: Basic realm=\"TorrentOr\"\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
        output.write(header.toByteArray(StandardCharsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun writeResponse(output: OutputStream, status: String, contentType: String, bytes: ByteArray) {
        val header = "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n" +
                "\r\n"
        output.write(header.toByteArray(StandardCharsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    // ---------------------------------------------------------- page

    private val INDEX_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>TorrentOr</title>
<style>
  /* Modern dark theme: neutral graphite surfaces (same family as the speed
     graph panel), teal as the main accent and purple as the secondary one
     (the same two colors the download/upload graph uses), soft borders and
     shadows instead of flat blocks, rounded cards, and gentle hover/focus
     transitions. Every color is a custom property, so the whole palette
     can still be swapped in one place. Style only - no markup or script
     depends on anything in here. */
  :root {
    color-scheme: dark;
    --bg: #0D1016;
    --bg-glow: rgba(79, 209, 197, 0.07);
    --surface: #171B23;
    --surface-alt: #11151C;
    --border: rgba(255, 255, 255, 0.07);
    --border-strong: rgba(255, 255, 255, 0.14);
    --accent: #4FD1C5;
    --accent-soft: rgba(79, 209, 197, 0.14);
    --accent-soft-hover: rgba(79, 209, 197, 0.24);
    --accent-2: #B794F6;
    --accent-dim: rgba(255, 255, 255, 0.07);
    --danger: #F2777A;
    --danger-soft: rgba(242, 119, 122, 0.14);
    --danger-soft-hover: rgba(242, 119, 122, 0.24);
    --text: #E6EAF0;
    --text-dim: rgba(230, 234, 240, 0.62);
    --fill: #4FD1C5;
    --track: rgba(255, 255, 255, 0.07);
    --radius: 16px;
    --shadow: 0 6px 24px rgba(0, 0, 0, 0.35);
  }
  * { box-sizing: border-box; }
  html { -webkit-text-size-adjust: 100%; }
  body {
    margin: 0 auto;
    max-width: 1100px;
    font-family: Inter, -apple-system, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
    font-size: 15px;
    line-height: 1.45;
    background:
      radial-gradient(900px 420px at 85% -10%, var(--bg-glow), transparent 70%),
      var(--bg);
    background-attachment: fixed;
    color: var(--text);
    padding: 20px 16px 40px;
    -webkit-font-smoothing: antialiased;
  }
  h1 {
    font-size: 26px;
    font-weight: 700;
    letter-spacing: -0.02em;
    margin: 0 0 18px;
    background: linear-gradient(90deg, var(--accent), var(--accent-2));
    -webkit-background-clip: text;
    background-clip: text;
    color: transparent;
    display: inline-block;
  }
  .row { display: flex; gap: 8px; margin-bottom: 14px; flex-wrap: wrap; align-items: center; }
  input[type=text], input[type=number], input[type=password], select, textarea {
    flex: 1;
    min-width: 200px;
    padding: 11px 14px;
    border-radius: 12px;
    border: 1px solid var(--border);
    background: var(--surface-alt);
    color: var(--text);
    font-size: 14px;
    font-family: inherit;
    outline: none;
    transition: border-color 0.15s, box-shadow 0.15s;
  }
  select { flex: 0 1 auto; min-width: 0; cursor: pointer; }
  /* The add box: the clear (x) button is hidden while it is empty, so the
     placeholder may use that room, and it is a little smaller so the whole
     hint shows on a phone. */
  #magnetInput:placeholder-shown { padding-right: 12px !important; text-overflow: ellipsis; }
  #magnetInput::placeholder { font-size: 11.5px; letter-spacing: -0.1px; }
  input[type=text]:focus, input[type=number]:focus, input[type=password]:focus,
  select:focus, textarea:focus {
    border-color: var(--accent);
    box-shadow: 0 0 0 3px var(--accent-soft);
  }
  input::placeholder { color: var(--text-dim); }
  input[type=file] { color: var(--text); flex: 1; min-width: 200px; }
  input[type=checkbox] { accent-color: var(--accent); }
  #logTickRows input[type=checkbox] { -webkit-appearance: none; appearance: none; border-radius: 6px; border: 2px solid #4FD1C5; background: #0B2F73; position: relative; cursor: pointer; }
  #logTickRows input[type=checkbox]:checked { background: #4FD1C5; }
  #logTickRows input[type=checkbox]:checked::after { content: ''; position: absolute; left: 31%; top: 8%; width: 26%; height: 54%; border: solid #0D47A1; border-width: 0 3.5px 3.5px 0; transform: rotate(45deg); }
  button {
    padding: 10px 15px;
    border-radius: 12px;
    border: 1px solid transparent;
    background: var(--accent-soft);
    color: var(--accent);
    font-size: 14px;
    font-weight: 600;
    font-family: inherit;
    cursor: pointer;
    transition: background 0.15s, transform 0.1s, border-color 0.15s;
  }
  #libraryPanel button { border: 2px solid #000; }
  #libraryPanel button.webPressed, #webBoxOverlay button.webPressed, #filesPanel button.webPressed, #libraryPanel button:active, #webBoxOverlay button:active, #filesPanel button:active { background: #4FC3F7 !important; color: #00152E !important; border-color: #FFFFFF !important; box-shadow: 0 0 0 3px #FFFFFF !important; transition: none !important; transform: none !important; }
  #webBoxOverlay button.danger.webPressed, #webBoxOverlay button.danger:active, #filesPanel button.danger.webPressed, #filesPanel button.danger:active { background: #FF1744 !important; color: #FFFFFF !important; border-color: #FFFFFF !important; box-shadow: 0 0 0 3px #FFFFFF !important; transition: none !important; transform: none !important; }
  #libraryPanel button.webPressed svg, #webBoxOverlay button.webPressed svg, #filesPanel button.webPressed svg { opacity: 1; }
  #libraryPanel button.webPressed *, #webBoxOverlay button.webPressed *, #filesPanel button.webPressed * { color: inherit; }
  .webChoiceRow:active, .webChoiceRow.pressed { background: #3D8BEA; color: #FFFFFF !important; }
  #libraryPanel .libRow.libHold { background: #3D8BEA !important; }
  #libraryPanel button:active { background: #81C7FF; color: #0B2557; border-color: #000; }
  #libraryPanel button:active .ico { filter: none; }
  #libraryBtn .ico { width: 37px; height: 37px; }
  label[data-icon] .ico { width: 20px; height: 20px; vertical-align: -5px; margin: 0 6px 0 8px; }
  button .ico { width: 16px; height: 16px; vertical-align: -3px; margin-right: 7px; flex-shrink: 0; }
  .rowIcon { display: inline-flex; }
  .rowIcon .ico { width: 18px; height: 18px; margin: 0; }
  .nIco { display: inline-flex; align-items: center; vertical-align: middle; margin: 0 6px 0 4px; }
  .nIco .ico { width: 20px; height: 20px; }
  @media (hover: hover) { button:hover { background: var(--accent-soft-hover); } }
  button:active { transform: scale(0.97); }
  button:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
  #streamInfoOverlay button:active, #streamInfoOverlay button.pressedNow {
    background: #4FD1C5 !important; color: #0B1F33 !important; border-color: #FFFFFF !important;
    box-shadow: 0 0 0 3px rgba(255, 255, 255, 0.6) !important; transform: scale(0.95);
  }
  button.secondary {
    background: var(--accent-dim);
    color: var(--text);
    border-color: var(--border);
  }
  @media (hover: hover) { button.secondary:hover { background: rgba(255, 255, 255, 0.12); border-color: var(--border-strong); } }
  button.danger { background: var(--danger-soft); color: var(--danger); }
  @media (hover: hover) { button.danger:hover { background: var(--danger-soft-hover); } }
  button:disabled { opacity: 0.45; cursor: not-allowed; }
  /* Choose Folder box: clear, bold white text on every button and line. */
  #folderPickerOverlay button,
  #folderPickerOverlay .meta,
  #folderPickerOverlay .name,
  #folderPickerOverlay input { color: #FFFFFF; font-weight: 700; }
  #folderPickerOverlay .meta { font-size: 14px; }
  #folderPickerOverlay button svg { vertical-align: -5px; flex-shrink: 0; }
  /* The browser's own tap highlight (a blue box over what you press) is off
     everywhere; the teal press tint below is the page's own feedback. */
  html, body, * { -webkit-tap-highlight-color: transparent; }
  /* Pressed colour for every tappable thing: a teal tint laid over whatever
     the element's own colour is (works on black and dark buttons too), red
     tint for the red buttons, a softer tint on big cards. Set by the
     press-feedback script near the end of the page. */
  .pressedNow { box-shadow: inset 0 0 0 999px rgba(79, 209, 197, 0.34) !important; }
  .pressedNow.pressedDanger { box-shadow: inset 0 0 0 999px rgba(255, 90, 95, 0.34) !important; }
  .pressedNow.pressedSoft { box-shadow: inset 0 0 0 999px rgba(79, 209, 197, 0.16) !important; }
  select:active { box-shadow: inset 0 0 0 999px rgba(79, 209, 197, 0.30); }
  input[type=file]::file-selector-button:active { background: #4FD1C5; color: #0D47A1; }
  .card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 16px;
    margin-bottom: 14px;
    box-shadow: var(--shadow);
    transition: border-color 0.15s;
  }
  @media (hover: hover) { .card:hover { border-color: var(--border-strong); } }
  .name { font-weight: 600; font-size: 15px; margin-bottom: 6px; word-break: break-word; color: var(--text); }
  .meta { font-size: 13px; color: var(--text-dim); margin-bottom: 6px; }
  .bar {
    position: relative;
    height: 20px;
    border-radius: 0;
    background: #0A0A0A;
    border: 1px solid #2E2E2E;
    overflow: hidden;
    margin: 10px 0 12px;
  }
  .fbar { background: #0F2036; border-color: #2257A0; }
  .fill {
    height: 100%;
    border-radius: 0;
    background: #2F7FD6;
    transition: width 0.4s ease;
  }
  .barText {
    position: absolute;
    left: 0; right: 0; top: 0; bottom: 0;
    display: flex;
    align-items: center;
    justify-content: center;
    font-size: 12px;
    font-weight: 700;
    color: #fff;
    text-shadow: 0 0 2px rgba(0,0,0,0.7);
    pointer-events: none;
  }
  .actions { display: flex; gap: 8px; flex-wrap: wrap; margin-top: 8px; }
  .actions button { padding: 8px 12px; font-size: 13px; }
  .empty { color: var(--text-dim); padding: 32px 0; text-align: center; }
  .dTags { display: flex; gap: 8px; margin-bottom: 8px; flex-wrap: wrap; }
  .dTag { display: inline-flex; align-items: center; gap: 6px; padding: 4px 10px; border-radius: 8px; font-size: 12px; font-weight: 700; color: #fff; background: #1A1E27; border: 1px solid var(--border-strong); }
  .dTagBlue { background: #1450B8; border-color: #1450B8; }
  .dTag svg { width: 16px; height: 16px; margin: 0; }
  .dPieces i { display: block; aspect-ratio: 1 / 1; }
  .status { font-size: 12px; color: var(--text-dim); margin-top: 24px; text-align: center; }
  #uploadPanel { display: none; z-index: 40; }
  /* File-selection panel: Select All / Select None stay at the top, the
     options and buttons stay at the bottom, only the file list scrolls. */
  #uploadPanel { overflow: hidden; }
  #uploadLayout { display: flex; flex-direction: column; height: 100%; min-height: 0; }
  #uploadFileList { flex: 1 1 auto; min-height: 0; overflow-y: auto; margin: 8px 0; -webkit-overflow-scrolling: touch; }
  #uploadBottom .actions { flex-direction: column; flex-wrap: nowrap; }
  #uploadBottom .actions button { width: 100%; padding: 5px 12px; }
  #uploadBottom .actions { gap: 5px; margin-top: 4px; }
  #uploadBottom label { margin: 1px 0 !important; padding: 2px 0; line-height: 1.25; }
  /* less empty space under Cancel: the file list gets the room */
  #uploadPanel { padding-bottom: 52px !important; }
  #uploadBottom { flex: 0 0 auto; max-height: 50vh; overflow-y: auto; border-top: 2px solid #1565C0; padding-top: 6px; }
  #uploadFileList label { display: block; font-size: 14px; padding: 4px 0; }
  pre { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 13px; }
  ::-webkit-scrollbar { width: 10px; height: 10px; }
  ::-webkit-scrollbar-thumb { background: rgba(255, 255, 255, 0.14); border-radius: 999px; }
  ::-webkit-scrollbar-track { background: transparent; }

  /* Feature: every secondary screen (Files, the Add Torrent file
     picker, and each of the feature panels below) opens as its own
     full-screen "window" over the main torrent list instead of being
     inserted inline into the page, which used to push the list further
     and further down as more panels were opened. Nothing here changes
     how a panel is shown/hidden (still plain style.display toggling,
     same JS as before) - it only changes what "shown" looks like. */
  .overlayPanel {
    position: fixed;
    inset: 0;
    background:
      radial-gradient(900px 420px at 85% -10%, var(--bg-glow), transparent 70%),
      var(--bg);
    z-index: 30;
    overflow: auto;
    padding: 20px 16px;
    margin: 0;
    border-radius: 0;
    border: none;
    box-shadow: none;
  }
  .overlayHeader {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 8px;
    margin-bottom: 14px;
  }
  .overlayHeader .name { margin: 0; font-size: 18px; }
  /* The title bar with Close / Back stays on screen while the panel scrolls
     (just below the floating + Add / Refresh buttons). */
  .overlayPanel .overlayHeader {
    position: sticky;
    top: 54px;
    z-index: 40;
    background: var(--bg);
    padding: 8px 0;
    margin-top: -8px;
    margin-bottom: 6px;
  }

  /* Floating "+ Add" button: shown on every full-screen panel (Files tabs,
     Statistics, RSS...) so a torrent can be added from anywhere. It sits in
     extra room at the top of each panel and opens the same magnet / file
     rows in a small window. */
  .metaSpin { display: inline-block; width: 16px; height: 16px; margin-right: 10px; vertical-align: -2px;
    border: 3px solid rgba(77,208,194,0.25); border-top-color: #4DD0C2; border-radius: 50%;
    animation: metaSpin 0.9s linear infinite; }
  .metaDots { display: inline-block; width: 1.3em; text-align: left; }
  .metaBar { position: relative; height: 10px; margin-top: 10px; border-radius: 5px; background: #242B33; overflow: hidden; }
  .metaBar > i { position: absolute; top: 0; bottom: 0; width: 30%; border-radius: 5px; background: #1565E0;
    animation: metaSlide 1.3s ease-in-out infinite; }
  @keyframes metaSpin { to { transform: rotate(360deg); } }
  @keyframes metaSlide { 0% { left: -30%; } 100% { left: 100%; } }
  /* bottom padding keeps the last buttons clear of the fixed status bar */
  /* The 62px of room for the floating + Add / Refresh buttons is a spacer, not
     padding, so the sticky title bar below measures from the panel's very top. */
  .overlayPanel { padding-top: 0 !important; padding-bottom: 96px; }
  .overlayPanel::before { content: ''; display: block; height: 62px; }
  /* The file-selection panel sizes itself to its padding box: keep it as before. */
  #uploadPanel { padding-top: 62px !important; }
  #uploadPanel::before { display: none; }
  /* Solid band behind the floating + Add / Refresh buttons so the list never
     shows through them while a panel scrolls. */
  #floatStrip { position: fixed; top: 0; left: 0; right: 0; height: 56px; z-index: 59; display: none;
    background: var(--bg); pointer-events: none; }
  #floatAddBtn {
    position: fixed; top: 12px; left: 16px; z-index: 60; display: none;
    padding: 8px 14px; font-size: 14px;
  }
  /* Refresh button on every full-screen panel (top right, same look and
     press feedback as the one in the main page header). */
  #floatRefreshBtn { position: fixed; top: 10px; right: 16px; z-index: 60; display: none; align-items: center; gap: 8px;
    background: #1D2530; border: 1px solid #2C3644; border-radius: 20px; padding: 8px 14px; font-size: 15px;
    font-weight: 600; cursor: pointer; margin: 0; box-shadow: none; min-width: 0; }
  #floatRefreshBtn svg { width: 20px; height: 20px; fill: #FFB300; }
  #floatRefreshBtn .lbl { color: #FFB300; }
  #floatRefreshBtn.spin svg { animation: metaSpin 0.6s linear 1; }
  #floatRefreshBtn:active svg, #floatRefreshBtn.spin svg { fill: #FFFFFF; }
  #floatRefreshBtn:active .lbl, #floatRefreshBtn.spin .lbl { color: #FFFFFF; }
  @media (max-width: 380px) { #floatRefreshBtn { padding: 6px 9px; gap: 4px; font-size: 12px; } #floatRefreshBtn svg { width: 18px; height: 18px; } }
  /* Selection bar: top row = cancel + count, bottom row = four big buttons.
     App-blue band, full width; the buttons keep their normal colours. */
  #selectActionsRow { background: #0D47A1; margin: 0 -16px 14px -16px; padding: 12px 16px; flex-wrap: wrap !important; gap: 10px 8px !important; }
  #selectActionsRow .selBreak { display: none; }
  #selectActionsRow .selBarBtn { min-height: 56px; font-size: 16px; border-radius: 14px; margin: 0; padding: 8px 10px;
    white-space: nowrap; background-color: var(--bg); background-image: linear-gradient(var(--accent-dim), var(--accent-dim)); }
  #selectActionsRow #selCancelBtn { width: 56px; flex: none; }
  #selectActionsRow #selMoreBtn { width: 72px; flex: none; }
  #selectActionsRow .selTxt { flex: 2.2 1 0; min-width: 0; display: flex; flex-direction: column; align-items: center;
    justify-content: center; gap: 3px; font-size: 14px; padding: 6px 4px; line-height: 1.1; }
  #selectActionsRow .selTxt svg { width: 20px; height: 20px; margin: 0; }
  #selectActionsRow .selIco { flex: 1.2 1 0; min-width: 0; }
  @media (max-width: 340px) { #selectActionsRow .selTxt { font-size: 12px; } }
  #selCount { color: #FFFFFF !important; }
  #selectActionsRow .selBarBtn svg { width: 24px; height: 24px; margin-right: 6px; }
  #selectActionsRow button[data-icon="pause"].selBarBtn svg,
  #selectActionsRow button[data-icon="play"].selBarBtn svg { margin-right: 0; }
  #selCount { flex: 1 1 calc(100% - 152px) !important; font-size: 18px; font-weight: 700; white-space: nowrap; min-width: 0; overflow: hidden; text-overflow: ellipsis; flex: 0 1 auto; color: #ECEFF1; }
  #selMoreMenu, #selMoveMenu { display: none; position: absolute; right: 16px; top: 100%; margin-top: 4px; border-top: 3px solid #0D47A1 !important; width: 270px; max-width: 92vw;
    background: #151B24; border: 1px solid #2C3644; border-radius: 14px; padding: 8px;
    flex-direction: column; gap: 6px; box-shadow: 0 8px 24px #000a; z-index: 26;
    max-height: calc(100vh - 150px); overflow-y: auto; }
  #selMoreMenu button, #selMoveMenu button { display: flex; align-items: center; width: 100%; justify-content: flex-start; text-align: left; margin: 0; }
  #selMoveBtn::after { content: "\25B8"; margin-left: auto; color: #90A4AE; }
  #selMoveMenu { margin-top: 0; }
  /* [ ] around the active filter's name */
  .fbr { color: #1565E0; }
  #addModal {
    display: none; position: fixed; inset: 0; background: #000a; z-index: 70;
    align-items: center; justify-content: center;
  }
  #addModal .card { max-width: 520px; width: 92%; }

  /* Bottom status strip: DHT / PEX / LSD state dots + total seeds and peers. */
  body { padding-bottom: 46px; }
  #statusBar {
    position: fixed; left: 0; right: 0; bottom: 0; z-index: 40;
    display: flex; justify-content: center; align-items: center; gap: 14px;
    padding: 9px 12px; font-size: 13px; color: var(--text);
    background: var(--surface-alt); border-top: 1px solid var(--border-strong);
    white-space: nowrap; overflow: hidden;
  }
  #statusBar .sbSep { color: #8A93A3; }
  #freeSpace { font-size: 14px; margin: 0 0 8px 0; white-space: pre-line; }
  #freeSpace.low { color: #FF5252; }
  /* Title, speeds and free space stay on screen while the page scrolls. */
  #pinHeader { position: sticky; top: 0; z-index: 29; background: var(--bg); margin: 0 -16px; padding: 4px 16px 2px; }
  #trkBtn { background: none; border: none; color: #9AA4B2; font-size: 26px; line-height: 1; padding: 0; cursor: pointer; vertical-align: middle; }
  #trkBtnWrap { display: flex; flex-direction: column; align-items: center; margin-right: 10px; cursor: pointer; }
  #trkBtnWrap .thRing { width: 22px; height: 22px; border: 2px solid #FFB300; border-radius: 50%; color: #FFB300;
    font-size: 9px; font-weight: 700; display: flex; align-items: center; justify-content: center; margin-top: 2px; }
  #trkBtnWrap .thTxt { font-size: 10px; line-height: 1.1; color: #C5CAD1; text-align: center; margin-top: 2px; }
  #trkBtn.on { color: #4FD1C5; }
  #trkTitleRow { display: flex; align-items: center; }
  #refreshBtn { margin-left: auto; display: inline-flex; align-items: center; gap: 8px; background: #1D2530;
    color: #ECEFF1; border: 1px solid #2C3644; border-radius: 22px; padding: 10px 20px; font-size: 17px;
    font-weight: 600; cursor: pointer; }
  #refreshBtn svg { width: 24px; height: 24px; fill: #FFB300; }
  #refreshBtn.spin svg { animation: metaSpin 0.6s linear 1; }
  #refreshBtn .lbl { color: #FFB300; }
  /* Same press feedback as the app: icon and text turn white while pressed
     and during the spin, then go back to amber. */
  #refreshBtn:active svg, #refreshBtn.spin svg { fill: #FFFFFF; }
  #refreshBtn:active .lbl, #refreshBtn.spin .lbl { color: #FFFFFF; }
  @media (max-width: 380px) { #refreshBtn { padding: 6px 9px; gap: 4px; font-size: 12px; } #refreshBtn svg { width: 18px; height: 18px; } #updateBtn { padding: 5px 10px !important; gap: 6px !important; } #updateBtn svg { width: 22px !important; height: 22px !important; } #updateBtn .lbl { font-size: 12px !important; } }
  #topRightBtns { margin-left: auto; display: flex; flex-direction: column; align-items: stretch; gap: 6px; }
  #topRightBtns #refreshBtn { margin-left: 0; }
  /* "Check for updates" under Refresh, same pill look, label on two lines. */
  #updateBtn { display: inline-flex; align-items: center; justify-content: center; gap: 10px; width: auto; margin: 0;
    background: #1D2530; border: 1px solid #2C3644; border-radius: 22px; padding: 11px 22px; cursor: pointer; }
  #updateBtn svg { width: 30px; height: 30px; flex: none; }
  #updateBtn .lbl { color: #4FD1C5; font-size: 17px; font-weight: 600; line-height: 1.15; text-align: left; }
  #updateBtn:active, #updateBtn.webPressed { background: #3D8BEA !important; border-color: #FFFFFF !important; transition: none !important; }
  #updateBtn:active .lbl, #updateBtn.webPressed .lbl { color: #FFFFFF !important; }
  .notesLink:active, .notesLink.webPressed { background: #3D8BEA; color: #FFFFFF !important; }
  #trkTitleRow h1 { margin: 0; }
  /* Name with the version right under its first letter (like the app). */
  #titleGroup { display: flex; flex-direction: column; align-items: flex-start; align-self: center; }
  #trkScrim { display: none; position: fixed; inset: 0; background: #0009; z-index: 80; }
  #trkPanel { position: fixed; top: 0; bottom: 0; left: 0; width: 280px; max-width: 85vw; background: #11151C;
    border-right: 1px solid rgba(255,255,255,0.12); z-index: 81; overflow-y: auto; transform: translateX(-105%);
    transition: transform .2s ease; padding: 14px 0; }
  #trkPanel.open { transform: translateX(0); }
  #trkPanel h2 { font-size: 18px; margin: 0 16px 10px 16px; color: #4FD1C5; }
  .trkRow { display: flex; align-items: center; gap: 10px; padding: 11px 16px; cursor: pointer; font-size: 15px; }
  @media (hover: hover) { .trkRow:hover { background: rgba(255,255,255,0.06); } }
  .trkRow.sel { background: #1F4A52; }
  .trkRow .nm { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .trkRow .ct { color: #9AA4B2; }
  .trkRow svg { flex: none; }
  .siteIco { position: relative; display: inline-flex; flex: none; align-items: center; justify-content: center; }
  .siteIco svg { width: 70%; height: 70%; }
  .siteIco img { position: absolute; left: 0; top: 0; width: 100%; height: 100%; box-sizing: border-box; padding: 14%; object-fit: contain; background: #ECEFF4; border-radius: 22%; opacity: 0; }
  .siteIco img.ok { opacity: 1; }
  .rssAutoRow { display: flex; align-items: center; justify-content: space-between; margin: 4px 0 10px; font-size: 14px; cursor: pointer; -webkit-tap-highlight-color: transparent; -webkit-touch-callout: none; user-select: none; -webkit-user-select: none; }
  .rssAutoRow, .rssAutoRow * { -webkit-tap-highlight-color: transparent; outline: none; }
  html, body, body * { -webkit-tap-highlight-color: transparent; }
  #rssFeedList .rssCard, #rssFeedList .rssCard * { -webkit-user-select: none; user-select: none; -webkit-touch-callout: none; }
  .swt { width: 64px; height: 34px; border-radius: 17px; box-sizing: border-box; background: #0F141C; border: 2px solid #8A93A6; position: relative; flex: none; transition: background 0.2s 0.7s, border-color 0.2s 0.7s, box-shadow 0.2s 0.7s; }
  .swt b { position: absolute; top: 0; bottom: 0; right: 9px; display: flex; align-items: center; font-size: 11px; font-weight: 600; color: #8A93A6; }
  .swt i { position: absolute; top: 3px; left: 3px; width: 24px; height: 24px; border-radius: 50%; background: #8A93A6; transition: left 0.15s, width 0.1s, height 0.1s, top 0.1s; }
  .rssAutoRow.nodelay .swt { transition: background 0.15s, border-color 0.15s, box-shadow 0.15s; }
  .swt.on { background: #67C1B8; border-color: #D4F3EF; }
  .swt.on b { right: auto; left: 10px; color: #0F3B37; }
  .swt.on i { left: 33px; background: #FFFFFF; }
  .rssAutoRow:active .swt, .rssAutoRow.hold .swt { transition: background 0.1s, border-color 0.1s, box-shadow 0.1s; border-width: 4px; border-color: #FFFFFF; background: #DCE4F4; box-shadow: 0 0 0 4px rgba(255,255,255,0.85), 0 0 16px 8px rgba(255,255,255,0.55); }
  .rssAutoRow:active .swt b, .rssAutoRow.hold .swt b { color: #0F141C; }
  .rssAutoRow:active .swt i, .rssAutoRow.hold .swt i { background: #FFFFFF; }
  .rssAutoRow:active .swt i, .rssAutoRow.hold .swt i { width: 24px; height: 24px; top: 1px; left: 3px; }
  .rssAutoRow:active .swt.on, .rssAutoRow.hold .swt.on { background: #010A09; }
  .rssAutoRow:active .swt.on b, .rssAutoRow.hold .swt.on b { color: #FFFFFF; }
  .rssAutoRow:active .swt.on i, .rssAutoRow.hold .swt.on i { background: #FFFFFF; }
  .rssAutoRow:active .swt.on i, .rssAutoRow.hold .swt.on i { left: 29px; }
  .rssHead { display: flex; align-items: center; gap: 12px; margin-bottom: 6px; }
  .rssHead .rssTxt { flex: 1; min-width: 0; }
  .rssHead .rssTxt .name { margin-bottom: 2px; }
  .rssHead .rssTxt .meta { margin-bottom: 0; }


details.dSec { border: 1px solid rgba(255,255,255,0.18); border-radius: 10px; margin: 12px 0; padding: 0 12px 10px; }
details.dSec > summary { cursor: pointer; font-weight: bold; padding: 12px 0; display: flex; justify-content: space-between; gap: 10px; list-style: none; }
details.dSec > summary::-webkit-details-marker { display: none; }
details.dSec > summary > span:first-child::before { content: '\25B6\00a0\00a0'; font-size: 12px; }
details.dSec[open] > summary > span:first-child::before { content: '\25BC\00a0\00a0'; }
details.dSec > summary .dSecSum { color: #FFC107; font-weight: normal; font-size: 12px; text-align: right; }
</style>
</head>
<body>
  <div id="trkScrim"></div>
  <div id="trkPanel"><h2>Trackers</h2><div id="trkRows"></div></div>

  <div id="pinHeader">
  <div id="trkTitleRow"><div id="trkBtnWrap"><button id="trkBtn" type="button" aria-label="Tracker hosts">&#9776;</button><span class="thRing">TH</span><span class="thTxt">Tracker<br>Hosts</span></div><div id="titleGroup"><h1>TorrentOr</h1><span id="appVersion" style="margin-left:4px;align-self:flex-start;padding-bottom:0;font-size:16px;font-weight:600;color:var(--text);">__APP_VERSION__</span></div><div id="topRightBtns"><button id="refreshBtn" type="button" aria-label="Refresh"><svg viewBox="0 0 24 24"><path d="M17.65 6.35A7.958 7.958 0 0 0 12 4c-4.42 0-7.99 3.58-7.99 8s3.57 8 7.99 8c3.73 0 6.84-2.55 7.73-6h-2.08A5.99 5.99 0 0 1 12 18c-3.31 0-6-2.69-6-6s2.69-6 6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z"/></svg><span class="lbl">Refresh</span></button><button id="updateBtn" type="button" aria-label="Check for updates"><svg viewBox="0 0 24 24" fill="none" stroke-linecap="round" stroke-linejoin="round"><path d="M12 2.5v11" stroke="#43A047" stroke-width="2.8"/><path d="M7 9l5 5 5-5" stroke="#43A047" stroke-width="2.8"/><path d="M5 20.2h14" stroke="#ECEFF1" stroke-width="4"/><path d="M5 20.2h14" stroke="#0A2558" stroke-width="2.4"/><path d="M5 20.2h8.6" stroke="#43A047" stroke-width="2.4"/></svg><span class="lbl">Check for<br>updates</span></button></div></div>

  <!-- Feature: multi-select batch actions - same five operations as the
       app's own Select Torrents mode (Force Recheck/Reannounce/Pause/
       Resume/Remove Selected), looping the same single-torrent calls
       the app itself loops over selectedTorrents. Hidden until Select
       Torrents is turned on. -->
  <div class="row" id="selectActionsRow" style="display:none;align-items:center;position:sticky;top:0;z-index:25;">
    <button class="secondary selBarBtn" id="selCancelBtn" aria-label="Cancel selection" title="Cancel selection">&#10005;</button>
    <span id="selCount">0 selected</span>
    <button class="secondary selBarBtn" id="selMoreBtn" aria-label="More actions" title="More actions">&#8943;</button>
    <button class="secondary selBarBtn selTxt" data-icon="selectall" onclick="selectAllVisibleTorrents()">Select All</button>
    <button class="secondary selBarBtn selTxt" data-icon="selectnone" onclick="selectNoneTorrents()">Select None</button>
    <button class="secondary selBarBtn selIco" data-icon="play" aria-label="Resume selected" title="Resume selected" onclick="batchAction('resume')"></button>
    <button class="secondary selBarBtn selIco" data-icon="pause" aria-label="Pause selected" title="Pause selected" onclick="batchAction('pause')"></button>
    <div id="selMoreMenu">
      <button class="secondary" data-icon="recheck" onclick="batchAction('recheck')">Force Recheck Selected</button>
      <button class="secondary" data-icon="reannounce" onclick="batchAction('reannounce')">Force Reannounce Selected</button>
      <button class="secondary" data-icon="share" onclick="shareSelectedMagnets()">Share Magnet Link</button>
      <button class="secondary" data-icon="share" onclick="shareSelectedDirectLinks()">Share Direct Link</button>
      <button class="secondary" id="selShareAllBtn" data-icon="share" onclick="shareAllSelectedLinks()" style="display:none;">Share All Links</button>
      <button class="secondary" id="selMoveBtn" data-icon="move">Move</button>
      <button class="danger" data-icon="trashred" onclick="batchRemove(false)">Remove Selected</button>
      <button class="danger" data-icon="trashred" onclick="batchRemove(true)">Remove Selected + Files</button>
    </div>
    <div id="selMoveMenu">
      <button class="secondary" data-icon="movetop" onclick="queueMove('top')">Move To Top</button>
      <button class="secondary" data-icon="moveup" onclick="queueMove('up')">Move Up</button>
      <button class="secondary" data-icon="movedown" onclick="queueMove('down')">Move Down</button>
      <button class="secondary" data-icon="movebottom" onclick="queueMove('bottom')">Move To Bottom</button>
    </div>
  </div>

  <!-- Feature: the same modern download/upload speed graph as the app's
       main screen (SpeedGraphView) - rounded dark panel, grid, two
       smooth gradient-filled lines - fed by sampling /api/status every
       second (summing every torrent's speed) rather than a native
       history API, since the app's own graph works the same way. -->
  <div id="speedSummary" class="meta" style="margin-bottom:2px;"></div>
  <div id="freeSpace">Free space: --</div>
  </div>
  <div id="pauseReason" style="display:none;font-size:14px;color:#FFB300;margin:0 0 8px 0;"></div>
  <div id="periodRow" style="display:flex;flex-wrap:wrap;align-items:center;gap:0 12px;margin:0 0 12px 0;padding:8px 14px;background:#2D2D2D;border-radius:0;position:relative;">
    <span style="font-weight:700;font-size:17px;color:var(--text);">Period:</span>
    <div id="periodBtn" role="button" tabindex="0" aria-haspopup="listbox" style="cursor:pointer;user-select:none;background:#2D2D2D;border:4px solid #9E9E9E;border-radius:0;color:#fff;font-size:17px;font-weight:700;padding:10px 16px;min-height:26px;">1 Minute &#9662;</div>
    <div id="periodMenu" role="listbox" style="display:none;flex:0 0 auto;box-sizing:border-box;width:52.8vw;min-width:190px;max-width:300px;margin-top:-4px;background:#2D2D2D;border:4px solid #9E9E9E;border-radius:0;padding:4px 0;"></div>
  </div>
  <canvas id="speedGraphCanvas" width="600" height="450" style="width:100%;height:450px;display:block;margin-bottom:12px;"></canvas>

  <div class="row">
    <div style="position:relative;flex:1;min-width:200px;display:flex;">
      <input type="text" id="magnetInput" placeholder="Paste magnet, hash or .torrent link" autocomplete="off" autocapitalize="off" spellcheck="false" style="padding-right:38px;">
      <button type="button" id="magnetClearBtn" title="Clear" style="display:none;position:absolute;right:6px;top:50%;transform:translateY(-50%);padding:2px 9px;background:none;border:0;box-shadow:none;min-width:0;font-size:20px;font-weight:bold;line-height:1;color:#FF1744;">&times;</button>
    </div>
    <button id="addBtn">Add</button>
  </div>
  <div style="margin:-3px 0 14px 0;">
    <button type="button" id="pasteBtn" class="secondary">Paste from Clipboard</button>
    <span id="pasteMsg" class="meta" style="margin-left:8px;"></span>
  </div>

  <div class="row">
    <input type="file" id="torrentFileInput" accept=".torrent">
    <button id="uploadBtn">Upload .torrent</button>
  </div>

  <div class="overlayPanel" id="uploadPanel">
   <div id="uploadLayout">
    <div class="name" id="uploadPanelTitle">Select files</div>
    <div class="actions">
      <button class="secondary" onclick="setAllFileChecks(true)">Select All</button>
      <button class="secondary" onclick="setAllFileChecks(false)">Select None</button>
    </div>
    <div id="uploadFileList"></div>
    <div id="uploadBottom">
    <label data-icon="sequential" style="display:block;margin:6px 0 4px 0;"><input type="checkbox" id="uploadSeqChk"> Sequential Download</label>
    <label data-icon="flag" style="display:block;margin:4px 0;"><input type="checkbox" id="uploadFirstLastChk"> Download first and last pieces first</label>
    <label data-icon="lowstorage" style="display:block;margin:4px 0 4px 0;"><input type="checkbox" id="ignoreLowSpaceChk"> Ignore low storage space</label>
    <div class="actions">
      <button onclick="submitUpload(true)">Download Selected</button>
      <button onclick="submitUpload(false)">Download All</button>
      <button class="secondary" id="uploadStreamBtn" onclick="submitUpload(true, true)">Stream</button>
      <button class="secondary" onclick="cancelUpload()">Cancel</button>
    </div>
    </div>
   </div>
  </div>

  <div class="row">
    <button id="pauseAllBtn" class="secondary">Pause All</button>
    <button id="resumeAllBtn" class="secondary">Resume All</button>
    <button id="selectModeBtn" class="secondary">Select Torrents</button>
    <button class="secondary mainSelBtn" data-icon="selectall" onclick="selectAllVisibleTorrents()" disabled>Select All</button>
    <button class="secondary mainSelBtn" data-icon="selectnone" onclick="selectNoneTorrents()" disabled>Select None</button>
    <button class="secondary mainSelBtn" data-icon="recheck" onclick="batchAction('recheck')" disabled>Force Recheck Selected</button>
    <button class="secondary mainSelBtn" data-icon="reannounce" onclick="batchAction('reannounce')" disabled>Force Reannounce Selected</button>
    <button class="secondary mainSelBtn" data-icon="pause" onclick="batchAction('pause')" disabled>Pause Selected</button>
    <button class="secondary mainSelBtn" data-icon="play" onclick="batchAction('resume')" disabled>Resume Selected</button>
    <button class="danger mainSelBtn" data-icon="trashred" onclick="batchRemove(false)" disabled>Remove Selected</button>
    <button id="globalStatsBtn" class="secondary">Global Statistics</button>
    <button id="storageBtn" class="secondary">Storage Space</button>
    <button id="portFwdBtn" class="secondary">Port Forwarding Status</button>
    <button id="executionLogBtn" class="secondary">Execution Log</button>
    <button id="notificationsBtn" class="secondary">Notifications</button>
    <button id="backupBtn" class="secondary">Backup &amp; Restore</button>
    <button id="onlineSearchBtn" class="secondary">Online Search</button>
    <button id="libraryBtn" class="secondary">Library</button>
    <button id="rssBtn" class="secondary">RSS Feeds</button>
    <button id="saveFolderBtn" class="secondary">Save Folder</button>
  </div>

  <!-- Feature: "Save Folder" - same "save_folder_settings" prefs the
       app's own Save Folder screen reads/writes. Only the global
       default lives here; a per-torrent override is set from that
       torrent's General tab (Change Save Folder), same split as the
       app. Hidden until the Save Folder button is pressed. -->
  <div class="overlayPanel" id="saveFolderPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Save Folder</div>
      <button class="secondary" onclick="closeSaveFolder()">Close</button>
    </div>
    <div class="meta">New torrents are saved here by default, unless a different folder is picked for that one torrent.</div>
    <div class="meta" id="saveFolderCurrent"><span class="metaSpin"></span>Loading...</div>
    <div class="actions">
      <button id="saveFolderApplyBtn">Change Default Folder</button>
    </div>
  </div>

  <!-- Feature: a graphical folder picker, same plain-folder browsing as
       the app's own "Choose Folder" dialog (Up, tap a subfolder to go
       in, New Folder, Use This Folder) - shared by the global Save
       Folder panel above and the per-torrent "Change Save Folder"
       control on a torrent's General tab. Hidden until opened. -->
  <div id="folderPickerOverlay" style="display:none;position:fixed;inset:0;background:#000a;z-index:50;align-items:center;justify-content:center;">
    <div class="card" style="max-width:480px;width:92%;max-height:80vh;display:flex;flex-direction:column;">
      <div class="name">Choose Folder</div>
      <div class="row">
        <button class="secondary" id="folderPickerBackBtn" aria-label="Back"><svg viewBox="0 0 24 24" width="30" height="30" fill="none" stroke="#1F5BFF" stroke-width="3" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M20 12H5"/><path d="M11 5l-7 7 7 7"/></svg></button>
        <button class="secondary" id="folderPickerForwardBtn" aria-label="Forward"><svg viewBox="0 0 24 24" width="30" height="30" fill="none" stroke="#1F5BFF" stroke-width="3" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 12h15"/><path d="M13 5l7 7-7 7"/></svg></button>
      </div>
      <div class="meta" id="folderPickerPath" style="word-break:break-all;"></div>
      <div id="folderPickerList" style="overflow:auto;flex:1;margin:8px 0;"></div>
      <div class="row">
        <input type="text" id="folderPickerNewNameInput" placeholder="New folder name" style="display:none;">
        <button class="secondary" id="folderPickerNewFolderBtn">New Folder</button>
      </div>
      <div class="actions">
        <button id="folderPickerUseBtn">Use This Folder</button>
        <button class="secondary" id="folderPickerCancelBtn">Cancel</button>
      </div>
    </div>
  </div>

  <!-- Feature: "RSS Feeds" - same RssManager the app's own RSS screen
       uses (feed list, cached items, auto-download, auto-refresh
       interval). Hidden until the RSS Feeds button is pressed. -->
  <div class="overlayPanel" id="rssPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">RSS Feeds</div>
      <button class="secondary" onclick="closeRss()">Close</button>
    </div>
    <div class="row">
      <select id="rssIntervalSelect"></select>
      <button class="secondary" id="rssRefreshAllBtn" data-icon="refresh">Refresh All</button>
    </div>
    <div class="meta" id="rssStatus"></div>
    <div class="actions">
      <button id="rssAddFeedBtn" data-icon="addfeed">Add Feed</button>
    </div>
    <div id="rssFeedList"></div>
  </div>

  <!-- Library: every finished file of every torrent -->
  <div class="overlayPanel" id="libraryPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Library</div>
      <button class="secondary" onclick="closeLibrary()">Close</button>
    </div>
    <div class="actions" id="libraryTabs"></div>
    <div class="actions" id="librarySorts"></div>
    <div class="row" style="margin-top:8px;">
      <input type="text" id="librarySearch" placeholder="Search the library" style="flex:1;min-width:0;" oninput="renderLibrary()">
      <button class="secondary" data-icon="refresh" onclick="loadLibrary()">Refresh</button>
    </div>
    <div class="meta" id="libraryCount"></div>
    <div id="libraryList"></div>
  </div>

  <!-- One feed in its own window (like the app's feed screen) -->
  <div class="overlayPanel" id="rssFeedPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name" id="rssFeedTitle"></div>
      <button class="secondary" onclick="closeRssFeed()">Back</button>
    </div>
    <div class="meta" id="rssFeedUrl" style="word-break:break-all;"></div>
    <div class="meta">Tip: press and hold an item to open it on the torrent website.</div>
    <div class="meta" id="rssFeedStatus"></div>
    <div class="actions">
      <button class="secondary" id="rssFeedRefreshBtn" onclick="rssWindowRefresh()">Refresh</button>
      <button class="secondary" id="rssFeedAddAllBtn" onclick="rssWindowAddAll()">Add all</button>
      <button class="secondary" id="rssFeedAutoBtn" onclick="rssWindowToggleAuto()">Auto-download: Off</button>
      <button class="danger" onclick="rssWindowRemove()">Remove Feed</button>
    </div>
    <div id="rssFeedItems"></div>
  </div>

  <!-- Add feed / Edit feed screen (same fields as the app) -->
  <div class="overlayPanel" id="rssEditPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name" id="rssEditHeading">Add feed</div>
      <button class="secondary" onclick="closeRssEdit()">Back</button>
    </div>
    <div class="meta" style="margin-top:8px;">Feed title (optional)</div>
    <input type="text" id="rssEditTitle" placeholder="(feed title, optional)" style="width:100%;box-sizing:border-box;">
    <div class="meta" style="margin-top:12px;">Feed URL</div>
    <input type="text" id="rssEditUrl" placeholder="(feed url)  https://example.com/feed.xml" style="width:100%;box-sizing:border-box;">
    <label class="meta" style="display:block;margin:14px 0;"><input type="checkbox" id="rssEditAuto"> Download torrents published in this feed automatically</label>
    <div class="meta">Keywords</div>
    <input type="text" id="rssEditFilter" placeholder="(keyword1, keyword2)" style="width:100%;box-sizing:border-box;">
    <div class="meta" style="font-size:13px;">Items will only be added if the filter matches the torrent name. With several keywords, every one of them must be in the name.</div>
    <label class="meta" style="display:block;margin:14px 0;"><input type="checkbox" id="rssEditRegex"> Use regular expressions</label>
    <div class="meta" id="rssEditMsg" style="color:#FFB300;min-height:1px;"></div>
    <div class="actions">
      <button id="rssEditSaveBtn" onclick="rssEditSave()">Save</button>
      <button class="secondary" onclick="closeRssEdit()">Back to feeds</button>
    </div>
  </div>

  <!-- Feature: direct (HTTP / HTTPS) downloads, same engine as the app's
       Direct Download screens. -->
  <div class="card" id="directBox">
    <div class="name">Direct download (HTTP / HTTPS)</div>
    <div class="row">
      <div style="position:relative;flex:1;min-width:200px;display:flex;">
        <input type="text" id="directUrlInput" placeholder="Paste a direct link (https://...)" autocomplete="off" autocapitalize="off" spellcheck="false" style="padding-right:38px;">
        <button type="button" id="directUrlClearBtn" title="Clear" style="display:none;position:absolute;right:6px;top:50%;transform:translateY(-50%);padding:2px 9px;background:none;border:0;box-shadow:none;min-width:0;font-size:20px;font-weight:bold;line-height:1;color:#FF1744;">&times;</button>
      </div>
    </div>
    <div class="actions">
      <button id="directAddBtn">Add Direct Link</button>
      <button class="secondary" id="directPasteBtn">Paste from Clipboard</button>
      <button class="secondary" id="directSettingsBtn">Direct Download Settings</button>
    </div>
    <div class="meta" id="directMsg" style="margin-top:8px;min-height:1px;"></div>
  </div>

  <!-- Feature: search/filter/sort the torrents already in TorrentOr -
       same idea as the app's own search box + Filter row + Sort button
       on the main screen (searchQuery/activeFilter/sortMode), applied
       client-side against the same /api/status fields the cards
       themselves are built from. This is separate from Online Search
       below, same distinction the app's own hint text makes. -->
  <div class="row">
    <input type="text" id="torrentSearchInput" placeholder="Search torrents already added">
    <button class="secondary" id="clearTorrentSearchBtn">Clear</button>
  </div>
  <div class="row" style="flex-wrap:wrap;">
    <button class="secondary" data-filter="All" onclick="setActiveFilter('All')">All</button>
    <button class="secondary" data-filter="Downloading" onclick="setActiveFilter('Downloading')">Downloading</button>
    <button class="secondary" data-filter="Seeding" onclick="setActiveFilter('Seeding')">Seeding</button>
    <button class="secondary" data-filter="Paused" onclick="setActiveFilter('Paused')">Paused</button>
    <button class="secondary" data-filter="Stalled" onclick="setActiveFilter('Stalled')">Stalled</button>
    <button class="secondary" data-filter="Completed" onclick="setActiveFilter('Completed')">Completed</button>
    <button class="secondary" data-filter="Direct" onclick="setActiveFilter('Direct')">Direct</button>
  </div>
  <div class="row">
    <span id="sortModeIcon" class="rowIcon"></span>
    <select id="sortModeSelect">
      <option value="None">Sort: None</option>
      <option value="Queue Order">Sort: Queue Order</option>
      <option value="Name (A-Z)">Sort: Name (A-Z)</option>
      <option value="Name (Z-A)">Sort: Name (Z-A)</option>
      <option value="Size (Largest First)">Sort: Size (Largest First)</option>
      <option value="Size (Smallest First)">Sort: Size (Smallest First)</option>
      <option value="Date Added (Newest First)">Sort: Date Added (Newest First)</option>
      <option value="Date Added (Oldest First)">Sort: Date Added (Oldest First)</option>
      <option value="Progress (Highest First)">Sort: Progress (Highest First)</option>
      <option value="Progress (Lowest First)">Sort: Progress (Lowest First)</option>
      <option value="Status (A-Z)">Sort: Status (A-Z)</option>
      <option value="Status (Z-A)">Sort: Status (Z-A)</option>
    </select>
  </div>

  <!-- Feature: "Execution Log" - same AppLog entries (INFO/WARNING/
       ERROR) the app's own Execution Log screen shows. Hidden until
       the Execution Log button is pressed. -->
  <div class="overlayPanel" id="executionLogPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Execution Log</div>
      <button class="secondary" onclick="closeExecutionLog()">Close</button>
    </div>
    <div id="logTickRows" style="margin:0 0 6px 0;">
      <label style="display:flex;align-items:center;gap:12px;min-height:46px;padding:0 12px;margin:0 0 8px 0;border:2px solid #2F7FD6;border-radius:12px;background:#000000;font-size:18px;cursor:pointer;"><input type="checkbox" id="logLevelInfo" checked style="width:26px;height:26px;margin:0;flex:none;"> INFO</label>
      <label style="display:flex;align-items:center;gap:12px;min-height:46px;padding:0 12px;margin:0 0 8px 0;border:2px solid #2F7FD6;border-radius:12px;background:#000000;font-size:18px;cursor:pointer; color:#FFC107;"><input type="checkbox" id="logLevelWarning" checked style="width:26px;height:26px;margin:0;flex:none;"> WARNING</label>
      <label style="display:flex;align-items:center;gap:12px;min-height:46px;padding:0 12px;margin:0 0 8px 0;border:2px solid #2F7FD6;border-radius:12px;background:#000000;font-size:18px;cursor:pointer; color:#FF5252;"><input type="checkbox" id="logLevelError" checked style="width:26px;height:26px;margin:0;flex:none;"> ERROR</label>
      <label style="display:flex;align-items:center;gap:12px;min-height:46px;padding:0 12px;margin:0 0 8px 0;border:2px solid #2F7FD6;border-radius:12px;background:#000000;font-size:18px;cursor:pointer;"><input type="checkbox" id="logAutoScroll" checked style="width:26px;height:26px;margin:0;flex:none;"> Auto-scroll</label>
    </div>
    <pre id="executionLogText" style="white-space:pre-wrap;max-height:360px;overflow:auto;background:#0003;padding:8px;border-radius:6px;"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></pre>
    <div class="actions">
      <button class="secondary" data-icon="trashred" onclick="clearExecutionLog()">Clear Log</button>
      <button class="secondary" data-icon="copy" onclick="copyExecutionLog()">Copy Log</button>
    </div>
  </div>

  <!-- Feature: Notification Settings - same options as the app's own
       Notifications screen (NotificationSettings). -->
  <div class="overlayPanel" id="notificationsPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Notification Settings</div>
      <button class="secondary" onclick="closeNotifications()">Close</button>
    </div>
    <div class="meta">The ongoing "TorrentOr is running" notification is not affected by anything here. These notifications appear on the phone.</div>
    <div id="notificationsBody"></div>
  </div>

  <!-- Backup & Restore - same ZIP format and logic as the app's own
       Backup & Restore screen (BackupManager). -->
  <div class="overlayPanel" id="backupPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Backup &amp; Restore</div>
      <button class="secondary" onclick="closeBackup()">Close</button>
    </div>
    <div class="meta">A backup is one .zip with your torrent list, per-torrent settings, all app settings and libtorrent progress data. Downloaded files are not included. A backup made here can be restored in the app and the other way round.</div>
    <div class="row">
      <button id="backupCreateBtn">Create Backup (download)</button>
    </div>
    <div class="meta" style="margin-top:14px;">Restore from a backup file:</div>
    <div class="row">
      <span class="nIco" id="bkIco" style="margin-left:0"></span><input type="file" id="backupFileInput" accept=".zip,application/zip">
    </div>
    <div id="backupPreview" class="meta"></div>
    <div id="backupRestoreControls" style="display:none;">
      <div class="row">
        <label><input type="radio" name="backupMode" value="merge" checked> Merge - add missing torrents and settings, keep what is here</label>
      </div>
      <div class="row">
        <label><input type="radio" name="backupMode" value="replace"> Replace - make this device match the backup</label>
      </div>
      <div class="row">
        <button id="backupRestoreBtn">Restore</button>
      </div>
    </div>
    <div id="backupStatus" class="meta"></div>
  </div>

  <!-- Feature: Online Search - same multi-provider search as the app's
       own Online Search screen (OnlineSearchManager), separate from the
       "already added" search above. Hidden until the Online Search
       button is pressed. -->
  <div class="overlayPanel" id="onlineSearchPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Online Search</div>
      <button class="secondary" onclick="closeOnlineSearch()">Close</button>
    </div>
    <div class="meta">Searches multiple providers. This is separate from the search box above, which only searches torrents already in TorrentOr.</div>
    <div class="row">
      <input type="text" id="onlineSearchInput" list="osSuggestions" autocomplete="off" placeholder="Search online, e.g. ubuntu 24.04">
      <datalist id="osSuggestions"></datalist>
      <button id="onlineSearchGoBtn">Search</button>
      <button id="onlineSearchCancelBtn" class="secondary" disabled>Cancel</button>
    </div>
    <div class="row">
      <select id="onlineSearchSortSelect">
        <option value="Relevance">Sort: Relevance</option>
        <option value="Seeders" selected>Sort: Seeders</option>
        <option value="Leechers">Sort: Leechers</option>
        <option value="Best ratio">Sort: Best ratio</option>
        <option value="Largest">Sort: Largest</option>
        <option value="Smallest">Sort: Smallest</option>
        <option value="Newest">Sort: Newest</option>
        <option value="Oldest">Sort: Oldest</option>
        <option value="Provider">Sort: Provider</option>
        <option value="Name">Sort: Name</option>
      </select>
      <button id="osFiltersBtn" class="secondary">Filters</button>
      <button id="osHistoryBtn" class="secondary">History</button>
      <button id="osProvidersBtn" class="secondary" data-icon="settings">Providers</button>
    </div>
    <div id="osFiltersBox" class="card" style="display:none;">
      <div class="meta">Empty = no limit. Results with an unknown value for a field are not hidden by that field's limit.</div>
      <div class="row">
        <input type="number" min="0" id="osMinSeeders" placeholder="Min seeders">
        <input type="number" min="0" id="osMaxLeechers" placeholder="Max leechers">
      </div>
      <div class="row">
        <input type="number" min="0" id="osMinSize" placeholder="Min size (MB)">
        <input type="number" min="0" id="osMaxSize" placeholder="Max size (MB)">
      </div>
      <div class="row">
        <input type="number" min="0" id="osMinHealth" placeholder="Min availability (seeders + leechers)">
      </div>
      <div class="row">
        <select id="osCategory"><option value="">Category: any</option></select>
        <select id="osFileType">
          <option value="">File type: any</option>
          <option>Video</option><option>Audio</option><option>Books</option>
          <option>Games</option><option>Software</option><option>Other</option>
        </select>
      </div>
      <div class="meta">Providers (none checked = all):</div>
      <div id="osProviderChecks"></div>
      <div class="actions">
        <button class="secondary" id="osFavOnlyBtn">Favorites only</button>
        <button class="secondary" id="osResetFiltersBtn">Reset filters</button>
      </div>
    </div>
    <div id="osHistoryBox" class="card" style="display:none;"></div>
    <div id="osProvidersBox" class="card" style="display:none;"></div>
    <div class="meta" id="onlineSearchStatus">Enter a search and tap Search.</div>
    <div id="onlineSearchResults"></div>
  </div>


  <!-- Feature: "Global Statistics" - same all-time upload/download/
       share ratio the app's own Statistics screen shows (same
       "global_stats" prefs, written by TorrentService). Hidden until
       the Global Statistics button is pressed. -->
  <div class="overlayPanel" id="globalStatsPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Global Statistics</div>
      <button class="secondary" onclick="closeGlobalStats()">Close</button>
    </div>
    <pre id="globalStatsText" style="white-space:pre-wrap;background:#0003;padding:8px;border-radius:6px;"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></pre>
  </div>

  <!-- Feature: "Storage Space" - same text, same red "below threshold"
       rule and same Low Space Warning Threshold setting as the app's own
       Storage Space screen, refreshed every 3 seconds while open. -->
  <div class="overlayPanel" id="portFwdPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Port Forwarding Status</div>
      <button class="secondary" onclick="closePortFwd()">Close</button>
    </div>
    <div id="portFwdInfo" style="white-space:pre-wrap;font-size:16px;padding:16px 0;"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></div>
    <div style="color:#4FD1C5;font-size:16px;padding-bottom:12px;"><img id="portFwdIcon" alt="" style="width:30px;height:30px;vertical-align:middle;margin-right:8px;">Auto-refresh: Every 1 second</div>
    <div class="actions">
      <button class="secondary" onclick="loadPortFwd()">Refresh</button>
    </div>
  </div>

  <div class="overlayPanel" id="storagePanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Storage Space</div>
      <button class="secondary" onclick="closeStorage()">Close</button>
    </div>
    <div id="storageInfo" style="white-space:pre-wrap;font-size:16px;padding:16px 0;"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></div>
    <div class="actions">
      <button class="secondary" onclick="loadStorage()">Refresh</button>
    </div>
    <div class="meta" style="margin-top:24px;">Low Space Warning Threshold (MB)</div>
    <div class="row">
      <input type="number" id="storageThresholdInput" min="1">
      <button onclick="applyStorageThreshold()">Apply Threshold</button>
    </div>
  </div>

  <div class="overlayPanel" id="directAddPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Add Direct Link</div>
      <button class="secondary" onclick="closeDirectAdd()">Close</button>
    </div>
    <div class="meta">Link</div>
    <div class="row"><input type="text" id="dAddUrl" placeholder="https://..." autocomplete="off" autocapitalize="off" spellcheck="false"></div>
    <div class="meta" id="dAddStatus" style="min-height:18px;"></div>
    <div class="actions" style="margin:6px 0;"><button class="secondary" id="dAddManyBtn">Add many links</button></div>
    <div class="actions" id="dAddZipRow" style="display:none;margin:6px 0;"><button id="dAddZipBtn" style="background:#2E7D32;border-color:#66BB6A;color:#fff;">Choose files inside the ZIP</button></div>
    <div id="dAddZipBox" style="display:none;"></div>
    <div id="dAddPageBox" style="display:none;"></div>
    <div id="dAddFileBox">
      <div class="meta">File name</div>
      <div class="row"><input type="text" id="dAddName" placeholder="(from the link)"></div>
      <div class="meta">Size: <b id="dAddSize" style="color:var(--text);">-</b></div>
    </div>
    <div class="meta" style="margin-top:12px;">Save location</div>
    <div class="row">
      <input type="text" id="dAddFolder" readonly style="cursor:pointer;">
      <button class="secondary" id="dAddFolderBtn">Choose</button>
    </div>
    <div class="meta">Connections per file</div>
    <div id="dAddConn"></div>
    <div id="dAddOptsBox">
    <label class="meta" style="display:block;margin:14px 0 4px;color:var(--text);font-weight:bold;"><input type="checkbox" id="dAddStream"> Stream while downloading</label>
    <div class="meta" id="dAddStreamHelp"></div>
    <div class="meta" style="margin-top:12px;">Priority</div>
    <div class="actions" id="dAddPrio"></div>
    </div>
    <div class="actions" style="margin-top:18px;">
      <button id="dAddGoBtn">Download</button>
      <button class="secondary" onclick="closeDirectAdd()">Cancel</button>
    </div>
  </div>

  <div class="overlayPanel" id="directBatchPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Add many links</div>
      <button class="secondary" onclick="closeDirectBatch()">Close</button>
    </div>
    <div class="meta">Paste links (one per line) or a pattern</div>
    <div class="row"><textarea id="dBatchText" rows="6" placeholder="https://site.com/photo[01-30].jpg" autocapitalize="off" spellcheck="false" style="width:100%;box-sizing:border-box;"></textarea></div>
    <div class="meta" style="font-size:11px;">[01-30] counts from 01 to 30 (the zeros are kept). [a-e] counts through letters. Up to 2000 links.</div>
    <div class="meta" id="dBatchFound" style="font-weight:bold;margin-top:8px;"></div>
    <div id="dBatchNames" style="white-space:pre-wrap;font-size:13px;"></div>
    <div class="meta" id="dBatchNotes" style="color:#FFC107;white-space:pre-wrap;"></div>
    <div class="meta" style="margin-top:12px;">Save location</div>
    <div class="row">
      <input type="text" id="dBatchFolder" readonly style="cursor:pointer;">
      <button class="secondary" id="dBatchFolderBtn">Choose</button>
    </div>
    <div class="meta">Connections per file</div>
    <div id="dBatchConn"></div>
    <label class="meta" style="display:block;margin:12px 0;"><input type="checkbox" id="dBatchStart" checked> Start them all now</label>
    <div class="actions" style="margin-top:12px;">
      <button id="dBatchGo">Add 0 downloads</button>
      <button class="secondary" onclick="closeDirectBatch()">Cancel</button>
    </div>
  </div>

  <div class="overlayPanel" id="directPlayPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name" id="dPlayName" style="word-break:break-all;"></div>
      <button class="secondary" onclick="closeDirectPlay()">Close</button>
    </div>
    <div id="dPlayHost"></div>
    <div class="meta" id="dPlayNote" style="margin-top:10px;"></div>
    <div class="actions">
      <button class="secondary" id="dPlayCopy">Copy stream link (for VLC)</button>
    </div>
  </div>

  <div class="overlayPanel" id="directSettingsPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Direct Download Settings</div>
      <button class="secondary" onclick="closeDirectSettings()">Close</button>
    </div>
    <div class="meta">Connections per file</div>
    <div id="dSetConn"></div>
    <div class="meta" style="margin-top:14px;">Maximum simultaneous downloads</div>
    <div class="row"><input type="number" id="dSetMaxSim" min="1"></div>
    <div class="meta">Speed limit for all direct downloads together, in KB/s (0 = no limit)</div>
    <div class="row"><input type="number" id="dSetSpeed" min="0"></div>
    <label class="meta" style="display:block;margin:10px 0;"><input type="checkbox" id="dSetAutoRetry"> Retry automatically when a connection fails</label>
    <div class="meta">Maximum retries</div>
    <div class="row"><input type="number" id="dSetMaxRetries" min="1"></div>
    <label class="meta" style="display:block;margin:10px 0;"><input type="checkbox" id="dSetAutoResume"> Resume unfinished downloads when the app starts</label>
    <div class="meta" style="margin-top:12px;">Notifications</div>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetNStarted"> Download started</label>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetNDone"> Download completed</label>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetNFailed"> Download failed</label>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetNSound"> Play sound for alerts</label>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetNSilent"> Silent mode (no sound or vibration for any alert)</label>
    <div class="meta" style="font-size:11px;">The live progress notification is always silent. Each download can also switch its own "finished" notification off in its General tab.</div>
    <div class="meta" style="margin-top:12px;">Checksum for new downloads</div>
    <div class="row"><select id="dSetCs">
      <option value="">Off</option>
      <option value="MD5">MD5</option>
      <option value="SHA-1">SHA-1</option>
      <option value="SHA-256">SHA-256</option>
    </select></div>
    <div class="meta" style="font-size:11px;">The checksum is calculated when a download finishes. To compare it with the website's value, paste that value in the download's Checksum section.</div>
    <div class="meta" style="margin-top:12px;">When a new download finishes</div>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetFinNotify"> Show a notification</label>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetFinOpen"> Open the file</label>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetFinUnzip"> Unzip it here (ZIP files)</label>
    <label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dSetFinDel"> Delete the .zip after unzipping</label>
    <div class="meta">Download over</div>
    <div class="row"><select id="dSetNet">
      <option value="follow">Same as the Connection screen</option>
      <option value="both">Wi-Fi and mobile data</option>
      <option value="wifi_only">Wi-Fi only</option>
      <option value="mobile_only">Mobile data only</option>
    </select></div>
    <div class="meta" style="font-size:11px;">When the phone is on a network that is not allowed, running downloads wait ("Paused - waiting for Wi-Fi") and carry on by themselves when it is back.</div>
    <div class="meta">Default download folder</div>
    <div class="row">
      <input type="text" id="dSetFolder" readonly style="cursor:pointer;">
      <button class="secondary" id="dSetFolderBtn">Choose</button>
    </div>
    <div class="actions"><button class="secondary" id="dSetFolderClear">Use the app's normal folder</button></div>
    <div class="actions" style="margin-top:18px;">
      <button id="dSetSaveBtn">Save settings</button>
      <button class="secondary" onclick="closeDirectSettings()">Close</button>
    </div>
    <div class="meta" id="dSetMsg" style="margin-top:10px;min-height:18px;color:#4FD1C5;"></div>
  </div>

  <div class="overlayPanel" id="directDetailsPanel" style="display:none;">
    <div class="overlayHeader">
      <div class="name">Direct Download</div>
      <span id="dHdrAct" style="display:flex;gap:8px;margin-left:auto;margin-right:8px;"></span>
      <button class="secondary" onclick="closeDirectDetails()">Close</button>
    </div>
    <div id="dDetHead"></div>
    <div id="dDetTabs" style="margin:12px 0;display:grid;grid-template-columns:repeat(3,1fr);gap:6px;padding:6px;border-radius:20px;background:rgba(0,0,0,0.2);"></div>
    <div id="dDetBody"></div>
  </div>

  <div id="directList"></div>

  <div id="list"></div>

  <!-- Deliberately OUTSIDE #list: #list is fully rebuilt by render()
       every 1 second, which would destroy this panel (and interrupt any
       playing video/audio) once a second if it lived inside a torrent's
       card. Only one torrent's files are shown here at a time. -->
  <div class="overlayPanel" id="filesPanel" style="display:none;"></div>

  <div class="status" id="statusLine"><span class="metaSpin"></span>Loading...</div>

<script>
const ICONS = {"openapp":[["M10 4H5a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2h13a2 2 0 0 0 2-2v-5",null,"#64B5F6",2.2],["M14 3h7v7M21 3l-9 9",null,"#8BC34A",2.4]],"mi_exact":[["M2.5 12a9.5 9.5 0 1 0 19 0a9.5 9.5 0 1 0 -19 0z",null,"#FFFFFF",1.9],["M7.4 12a4.6 4.6 0 1 0 9.2 0a4.6 4.6 0 1 0 -9.2 0z",null,"#C5E86C",1.9],["M11 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0z","#C5E86C","#C5E86C",1],["M12 2.5v3M12 18.5v3M2.5 12h3M18.5 12h3",null,"#FFFFFF",1.9]],"mi_light":[["M13.5 1.5L4.5 13.5h6.5l-1.5 9 9.5-12.5H12.5z","#C5E86C","#C5E86C",1.9]],"mediainfo":[["M4.5 1h12a3.5 3.5 0 0 1 3.5 3.5v12a3.5 3.5 0 0 1-3.5 3.5h-12A3.5 3.5 0 0 1 1 16.5v-12A3.5 3.5 0 0 1 4.5 1z",null,"#FFFFFF",1.9],["M8.6 6.2v8.6l7-4.3z","#C5E86C","#C5E86C",1.2],["M27.5 1h12a3.5 3.5 0 0 1 3.5 3.5v12a3.5 3.5 0 0 1-3.5 3.5h-12a3.5 3.5 0 0 1-3.5-3.5v-12A3.5 3.5 0 0 1 27.5 1z",null,"#FFFFFF",1.9],["M30.8 15.3V7.3l6-1.4v8.2",null,"#C5E86C",1.9],["M27 15.5a1.9 1.9 0 1 0 3.8 0a1.9 1.9 0 1 0 -3.8 0z","#C5E86C","#C5E86C",0.8],["M33.1 14.3a1.9 1.9 0 1 0 3.8 0a1.9 1.9 0 1 0 -3.8 0z","#C5E86C","#C5E86C",0.8],["M50.5 1h12a3.5 3.5 0 0 1 3.5 3.5v12a3.5 3.5 0 0 1-3.5 3.5h-12a3.5 3.5 0 0 1-3.5-3.5v-12A3.5 3.5 0 0 1 50.5 1z",null,"#FFFFFF",1.9],["M51.5 7h10M51.5 10.5h10M51.5 14h6.5",null,"#C5E86C",1.9],["M61.4 16.8a4.6 4.6 0 1 0 9.2 0a4.6 4.6 0 1 0 -9.2 0z","#0B6E4F","#C5E86C",1.9],["M69.3 20.1l3.2 3.2",null,"#C5E86C",2.3]],"resetgreen":[["M20.5 15a9 9 0 1 1-2.1-9.4L22 9",null,"#66BB6A",2.6],["M22 3v6h-6",null,"#66BB6A",2.6]],"directlink":[["M6.5 19.5a4.5 4.5 0 0 1 -0.6 -8.96A6 6 0 0 1 17.5 9.2 5.2 5.2 0 0 1 17 19.5z",null,"#FFFFFF",3.2],["M6.5 19.5a4.5 4.5 0 0 1 -0.6 -8.96A6 6 0 0 1 17.5 9.2 5.2 5.2 0 0 1 17 19.5z","#1565C0",null,0],["M12 10v7.4",null,"#FFFFFF",2.4],["M8.9 14.4l3.1 3.1 3.1-3.1",null,"#FFFFFF",2.4]],"library":[["M2.91 1.391h7.272a0.909 0.909 0 0 1 0.909 0.909v5.454a0.909 0.909 0 0 1 -0.909 0.909h-7.272a0.909 0.909 0 0 1 -0.909 -0.909v-5.454a0.909 0.909 0 0 1 0.909 -0.909z","#26C6DA",null,0],["M3.819 2.3h5.454v5.454h-5.454z","#E0F7FA",null,0],["M2.546 2.027h0.727v0.727h-0.727z","#E0F7FA",null,0],["M9.818 2.027h0.727v0.727h-0.727z","#E0F7FA",null,0],["M2.546 3.663h0.727v0.727h-0.727z","#E0F7FA",null,0],["M9.818 3.663h0.727v0.727h-0.727z","#E0F7FA",null,0],["M2.546 5.3h0.727v0.727h-0.727z","#E0F7FA",null,0],["M9.818 5.3h0.727v0.727h-0.727z","#E0F7FA",null,0],["M2.546 6.936h0.727v0.727h-0.727z","#E0F7FA",null,0],["M9.818 6.936h0.727v0.727h-0.727z","#E0F7FA",null,0],["M5.864 3.482v3.091l2.5 -1.545z","#26C6DA",null,0],["M16.09 7.754V1.845l4.545 -0.909v5.909",null,"#FFB300",1.091],["M13.591 7.754a1.273 1.273 0 1 0 2.545 0a1.273 1.273 0 1 0 -2.545 0z","#FFB300",null,0],["M18.136 6.845a1.273 1.273 0 1 0 2.545 0a1.273 1.273 0 1 0 -2.545 0z","#FFB300",null,0],["M7.5 21.134V12.1A0.7 0.7 0 0 1 8.2 11.4H9.4A0.7 0.7 0 0 1 10.1 12.1V21.134z","#EF5350",null,0],["M10.7 21.134V10.799999999999999A0.7 0.7 0 0 1 11.399999999999999 10.1H12.6A0.7 0.7 0 0 1 13.299999999999999 10.799999999999999V21.134z","#42A5F5",null,0],["M13.9 21.134V12.1A0.7 0.7 0 0 1 14.6 11.4H15.8A0.7 0.7 0 0 1 16.5 12.1V21.134z","#66BB6A",null,0],["M8.0 14.2h1.6",null,"#FFFFFF",0.789],["M11.2 12.9h1.6",null,"#FFFFFF",0.789],["M14.4 14.2h1.6",null,"#FFFFFF",0.789],["M4.764 21.98h14.473",null,"#FFCA28",1.127]],"books":[["M2 2h8a1 1 0 0 1 1 1v6a1 1 0 0 1 -1 1h-8a1 1 0 0 1 -1 -1v-6a1 1 0 0 1 1 -1z","#26C6DA",null,0],["M3 3h6v6H3z","#E0F7FA",null,0],["M1.6 2.7h0.8v0.8h-0.8z","#E0F7FA",null,0],["M9.6 2.7h0.8v0.8h-0.8z","#E0F7FA",null,0],["M1.6 4.5h0.8v0.8h-0.8z","#E0F7FA",null,0],["M9.6 4.5h0.8v0.8h-0.8z","#E0F7FA",null,0],["M1.6 6.3h0.8v0.8h-0.8z","#E0F7FA",null,0],["M9.6 6.3h0.8v0.8h-0.8z","#E0F7FA",null,0],["M1.6 8.1h0.8v0.8h-0.8z","#E0F7FA",null,0],["M9.6 8.1h0.8v0.8h-0.8z","#E0F7FA",null,0],["M5.25 4.3v3.4l2.75-1.7z","#26C6DA",null,0],["M16.5 9V2.5l5-1V8",null,"#AB47BC",1.2],["M13.75 9a1.4 1.4 0 1 0 2.8 0a1.4 1.4 0 1 0 -2.8 0z","#AB47BC",null,0],["M18.75 8a1.4 1.4 0 1 0 2.8 0a1.4 1.4 0 1 0 -2.8 0z","#AB47BC",null,0],["M7.75 16.25a0.75 0.75 0 0 1 0.75 -0.75h1.25a0.75 0.75 0 0 1 0.75 0.75V22h-2.75z","#EF5350",null,0],["M11 15a0.75 0.75 0 0 1 0.75 -0.75h1.25a0.75 0.75 0 0 1 0.75 0.75V22h-2.75z","#42A5F5",null,0],["M14.25 16.75a0.75 0.75 0 0 1 0.75 -0.75h1.25a0.75 0.75 0 0 1 0.75 0.75V22h-2.75z","#66BB6A",null,0],["M8.5 16.75h1.6",null,"#FFFFFF",0.7],["M11.65 15.5h1.6",null,"#FFFFFF",0.7],["M14.9 17.25h1.6",null,"#FFFFFF",0.7],["M7 22.75h10",null,"#FFCA28",1]],"phone":[["M8.5 1.2h7a2.3 2.3 0 0 1 2.3 2.3v17a2.3 2.3 0 0 1 -2.3 2.3h-7a2.3 2.3 0 0 1 -2.3 -2.3v-17a2.3 2.3 0 0 1 2.3 -2.3z","#757575",null,0],["M8.5 2.8h7a1.5 1.5 0 0 1 1.5 1.5v15.4a1.5 1.5 0 0 1 -1.5 1.5h-7a1.5 1.5 0 0 1 -1.5 -1.5v-15.4a1.5 1.5 0 0 1 1.5 -1.5z","#000000",null,0],["M10.4 2.1h3.2",null,"#424242",0.5],["M7.9 4.5h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#E6C07B",null,0],["M10.35 4.5h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#FFB300",null,0],["M12.8 4.5h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#F48FB1",null,0],["M15.25 4.5h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#2196F3",null,0],["M7.9 7h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#26C6A6",null,0],["M10.35 7h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#81D4FA",null,0],["M12.8 7h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#FFB300",null,0],["M15.25 7h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#E6C07B",null,0],["M7.9 9.5h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#FFB300",null,0],["M10.35 9.5h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#F48FB1",null,0],["M12.8 9.5h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#26C6A6",null,0],["M15.25 9.5h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#2196F3",null,0],["M7.9 12h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#2196F3",null,0],["M10.35 12h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#81D4FA",null,0],["M7.9 18.2h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#81D4FA",null,0],["M10.35 18.2h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#2196F3",null,0],["M12.8 18.2h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#26C6A6",null,0],["M15.25 18.2h1a0.45 0.45 0 0 1 0.45 0.45v1a0.45 0.45 0 0 1 -0.45 0.45h-1a0.45 0.45 0 0 1 -0.45 -0.45v-1a0.45 0.45 0 0 1 0.45 -0.45z","#F48FB1",null,0]],"music":[["M9 18V5l10-2v13",null,"#FFB300",2.4],["M3.5 18a2.8 2.8 0 1 0 5.6 0a2.8 2.8 0 1 0 -5.6 0z","#FFB300",null,0],["M13.5 16a2.8 2.8 0 1 0 5.6 0a2.8 2.8 0 1 0 -5.6 0z","#FFB300",null,0]],"announce":[["M4.9 4.9a10.4 10.4 0 0 0 0 14.2",null,"#FFD54F",2.2],["M19.1 4.9a10.4 10.4 0 0 1 0 14.2",null,"#FFD54F",2.2],["M7.9 7.9a6.2 6.2 0 0 0 0 8.2",null,"#FFB300",2.4],["M16.1 7.9a6.2 6.2 0 0 1 0 8.2",null,"#FFB300",2.4],["M9.4 12a2.6 2.6 0 1 0 5.2 0a2.6 2.6 0 1 0 -5.2 0z","#FFB300",null,0]],"poweroff":[["M7 6.3a8 8 0 1 0 10 0",null,"#FF1717",2.8],["M12 2.8v8.4",null,"#FF1717",2.8]],"move":[["M12 3v18",null,"#42A5F5",2.6],["M7 8l5-5 5 5",null,"#66BB6A",2.6],["M7 16l5 5 5-5",null,"#42A5F5",2.6]],"ratio":[["M8 21h8",null,"#78909C",2.4],["M12 4v17",null,"#78909C",2.4],["M4 7.5h16",null,"#42A5F5",2.4],["M4 7.5l-2.5 7.5M4 7.5l2.5 7.5",null,"#AB47BC",1.4],["M20 7.5l-2.5 7.5M20 7.5l2.5 7.5",null,"#AB47BC",1.4],["M1.5 15h5a2.5 2.5 0 0 1-5 0z","#AB47BC",null,0],["M17.5 15h5a2.5 2.5 0 0 1-5 0z","#AB47BC",null,0]],"sound":[["M3 9h4l5-4v14l-5-4H3z","#42A5F5",null,0],["M15.5 9a4.5 4.5 0 0 1 0 6",null,"#42A5F5",2.2],["M18.3 6.3a8.5 8.5 0 0 1 0 11.4",null,"#90CAF9",2.2]],"mute":[["M3 9h4l5-4v14l-5-4H3z","#78909C",null,0],["M15 9.5l6 6",null,"#EF5350",2.4],["M21 9.5l-6 6",null,"#EF5350",2.4]],"movetop":[["M5 4h14",null,"#66BB6A",2.6],["M12 20V9",null,"#66BB6A",3],["M6.5 14l5.5-5.5 5.5 5.5",null,"#66BB6A",3]],"moveup":[["M12 20V5",null,"#42A5F5",3],["M6.5 10.5L12 5l5.5 5.5",null,"#42A5F5",3]],"movedown":[["M12 4v15",null,"#42A5F5",3],["M6.5 13.5L12 19l5.5-5.5",null,"#42A5F5",3]],"movebottom":[["M5 20h14",null,"#66BB6A",2.6],["M12 4v11",null,"#66BB6A",3],["M6.5 10l5.5 5.5 5.5-5.5",null,"#66BB6A",3]],"addpeer":[["M5.5 8a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0 -7 0z","#42A5F5",null,0],["M2 21v-2a5 5 0 0 1 5-5h4a5 5 0 0 1 5 5v2z","#1E88E5",null,0],["M13 16a5 5 0 1 0 10 0a5 5 0 1 0 -10 0z","#66BB6A",null,0],["M18 13.2v5.6",null,"#FFFFFF",1.9],["M15.2 16h5.6",null,"#FFFFFF",1.9]],"addtracker":[["M2 10a8 8 0 1 0 16 0a8 8 0 1 0 -16 0z","#EF5350",null,0],["M5 10a5 5 0 1 0 10 0a5 5 0 1 0 -10 0z","#FFFFFF",null,0],["M7.8 10a2.2 2.2 0 1 0 4.4 0a2.2 2.2 0 1 0 -4.4 0z","#EF5350",null,0],["M12.5 18a5.5 5.5 0 1 0 11 0a5.5 5.5 0 1 0 -11 0z","#66BB6A",null,0],["M18 15.2v5.6",null,"#FFFFFF",1.9],["M15.2 18h5.6",null,"#FFFFFF",1.9]],"general":[["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#42A5F5",null,0],["M12 11v6",null,"#FFFFFF",2.6],["M12 7h.01",null,"#FFFFFF",3.4]],"files":[["M6 2h8l6 6v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z","#64B5F6",null,0],["M14 2v6h6z","#1E88E5",null,0],["M8 13h8",null,"#FFFFFF",2],["M8 17h6",null,"#FFFFFF",2]],"priority":[["M5 3v18",null,"#90A4AE",2.2],["M12 3v18",null,"#90A4AE",2.2],["M19 3v18",null,"#90A4AE",2.2],["M1.8 15a3.2 3.2 0 1 0 6.4 0a3.2 3.2 0 1 0 -6.4 0z","#EF5350",null,0],["M8.8 8a3.2 3.2 0 1 0 6.4 0a3.2 3.2 0 1 0 -6.4 0z","#4DA3FF",null,0],["M15.8 14a3.2 3.2 0 1 0 6.4 0a3.2 3.2 0 1 0 -6.4 0z","#42A5F5",null,0]],"peers":[["M14 7a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z","#90CAF9",null,0],["M13 20v-1a4 4 0 0 1 4-4h1a4 4 0 0 1 4 4v1z","#90CAF9",null,0],["M5.5 8a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0 -7 0z","#42A5F5",null,0],["M2 21v-2a5 5 0 0 1 5-5h4a5 5 0 0 1 5 5v2z","#1E88E5",null,0]],"trackers":[["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#EF5350",null,0],["M6 12a6 6 0 1 0 12 0a6 6 0 1 0 -12 0z","#FFFFFF",null,0],["M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z","#EF5350",null,0]],"webseeds":[["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#42A5F5",null,0],["M7 6c2-1 3 1 5 1s1 3-1 3-1 2-3 2-3-2-2-4 1-2 1-2z","#66BB6A",null,0],["M14 14c2 0 4 1 4 3s-2 3-3 3-2-2-2-3 0-3 1-3z","#66BB6A",null,0]],"stalled":[["M7 20V5",null,"#FFFFFF",5.4],["M3 9l4-4 4 4",null,"#FFFFFF",5.4],["M17 4v15",null,"#FFFFFF",5.4],["M13 15l4 4 4-4",null,"#FFFFFF",5.4],["M7 20V5",null,"#78909C",2.8],["M3 9l4-4 4 4",null,"#78909C",2.8],["M17 4v15",null,"#8BC34A",2.8],["M13 15l4 4 4-4",null,"#8BC34A",2.8]],"swarm":[["M2 12h5l3-8 4 16 3-8h5",null,"#26A69A",2.6]],"pieces":[["M5 3h4a2 2 0 0 1 2 2v4a2 2 0 0 1 -2 2h-4a2 2 0 0 1 -2 -2v-4a2 2 0 0 1 2 -2z","#EF5350",null,0],["M15 3h4a2 2 0 0 1 2 2v4a2 2 0 0 1 -2 2h-4a2 2 0 0 1 -2 -2v-4a2 2 0 0 1 2 -2z","#4DA3FF",null,0],["M15 13h4a2 2 0 0 1 2 2v4a2 2 0 0 1 -2 2h-4a2 2 0 0 1 -2 -2v-4a2 2 0 0 1 2 -2z","#66BB6A",null,0],["M5 13h4a2 2 0 0 1 2 2v4a2 2 0 0 1 -2 2h-4a2 2 0 0 1 -2 -2v-4a2 2 0 0 1 2 -2z","#42A5F5",null,0]],"statistics":[["M4.5 11h2a1.5 1.5 0 0 1 1.5 1.5v7a1.5 1.5 0 0 1 -1.5 1.5h-2a1.5 1.5 0 0 1 -1.5 -1.5v-7a1.5 1.5 0 0 1 1.5 -1.5z","#42A5F5",null,0],["M11 3h2a1.5 1.5 0 0 1 1.5 1.5v15a1.5 1.5 0 0 1 -1.5 1.5h-2a1.5 1.5 0 0 1 -1.5 -1.5v-15a1.5 1.5 0 0 1 1.5 -1.5z","#FFA726",null,0],["M17.5 8h2a1.5 1.5 0 0 1 1.5 1.5v10a1.5 1.5 0 0 1 -1.5 1.5h-2a1.5 1.5 0 0 1 -1.5 -1.5v-10a1.5 1.5 0 0 1 1.5 -1.5z","#66BB6A",null,0]],"settings":[["M12 2.5v3",null,"#90A4AE",3],["M12 18.5v3",null,"#90A4AE",3],["M2.5 12h3",null,"#90A4AE",3],["M18.5 12h3",null,"#90A4AE",3],["M5.3 5.3l2.1 2.1",null,"#90A4AE",3],["M16.6 16.6l2.1 2.1",null,"#90A4AE",3],["M18.7 5.3l-2.1 2.1",null,"#90A4AE",3],["M7.4 16.6l-2.1 2.1",null,"#90A4AE",3],["M5.5 12a6.5 6.5 0 1 0 13 0a6.5 6.5 0 1 0 -13 0z",null,"#78909C",3],["M9.5 12a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0z","#FFA726",null,0]],"comment":[["M4 3h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H10l-5 4.5V17H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z","#FFB300",null,0],["M7 8h10",null,"#FFFFFF",2],["M7 12h6",null,"#FFFFFF",2]],"pause":[["M6.5 3h2a1.5 1.5 0 0 1 1.5 1.5v15a1.5 1.5 0 0 1 -1.5 1.5h-2a1.5 1.5 0 0 1 -1.5 -1.5v-15a1.5 1.5 0 0 1 1.5 -1.5z","#FFA726",null,0],["M15.5 3h2a1.5 1.5 0 0 1 1.5 1.5v15a1.5 1.5 0 0 1 -1.5 1.5h-2a1.5 1.5 0 0 1 -1.5 -1.5v-15a1.5 1.5 0 0 1 1.5 -1.5z","#FFA726",null,0]],"play":[["M7 4.5v15l13-7.5z","#66BB6A","#66BB6A",2.4]],"stream":[["M4 3h16a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2h-16a2 2 0 0 1 -2 -2v-10a2 2 0 0 1 2 -2z","#8BC34A",null,0],["M10 7v6l5-3z","#FFFFFF",null,0],["M8 21h8",null,"#8BC34A",2.6],["M12 17v4",null,"#8BC34A",2.4]],"select":[["M6 3h12a3 3 0 0 1 3 3v12a3 3 0 0 1 -3 3h-12a3 3 0 0 1 -3 -3v-12a3 3 0 0 1 3 -3z","#66BB6A",null,0],["M7.5 12.5l3 3 6-7",null,"#FFFFFF",2.6]],"trashred":[["M4.6 7.4L6.9 20.2H17.1L19.4 7.4z","#C4504E",null,0],["M5.4 8L7.5 19.6H8.6L6.5 8z","#F28B82",null,0],["M18.6 8L16.6 19.6H15.7L17.7 8z","#E57373",null,0],["M6.9 18.6H17.1L16.95 20.1Q16.8 21.3 15.6 21.3H8.4Q7.2 21.3 7.05 20.1z","#90A4AE",null,0],["M4.4 6a7.6 2.5 0 1 0 15.2 0a7.6 2.5 0 1 0 -15.2 0z","#B0BEC5",null,0],["M5.6 6a6.4 1.7 0 1 0 12.8 0a6.4 1.7 0 1 0 -12.8 0z","#6E2A2C",null,0]],"trash":[["M4.6 7.4L6.9 20.2H17.1L19.4 7.4z","#4A6591",null,0],["M5.4 8L7.5 19.6H8.6L6.5 8z","#8FB8E8",null,0],["M18.6 8L16.6 19.6H15.7L17.7 8z","#7FA6D6",null,0],["M6.9 18.6H17.1L16.95 20.1Q16.8 21.3 15.6 21.3H8.4Q7.2 21.3 7.05 20.1z","#90A4AE",null,0],["M4.4 6a7.6 2.5 0 1 0 15.2 0a7.6 2.5 0 1 0 -15.2 0z","#B0BEC5",null,0],["M5.6 6a6.4 1.7 0 1 0 12.8 0a6.4 1.7 0 1 0 -12.8 0z","#34476B",null,0]],"portfwd":[["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#FFA726",null,0],["M7 12h9",null,"#FFFFFF",2.4],["M12.5 8l4 4-4 4",null,"#FFFFFF",2.4]],"network":[["M2.5 9.5a14 14 0 0 1 19 0",null,"#90CAF9",2.4],["M5.5 13a9.5 9.5 0 0 1 13 0",null,"#42A5F5",2.4],["M8.8 16.2a5 5 0 0 1 6.4 0",null,"#1E88E5",2.4],["M10.1 19.8a1.9 1.9 0 1 0 3.8 0a1.9 1.9 0 1 0 -3.8 0z","#1E88E5",null,0]],"connection":[["M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71",null,"#42A5F5",2.6],["M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71",null,"#FFA726",2.6]],"speed":[["M13 2L4 14h7l-1 8 10-12h-7l1-8z","#4DA3FF","#FFA000",1]],"warning":[["M12 2.5L23 21H1z","#FFC107","#0B2557",1.2],["M12 9.5v6",null,"#3E2723",2.2],["M12 18.2h.01",null,"#3E2723",2.6]],"autoscroll":[["M12 4v14",null,"#66BB6A",3],["M6.5 12.5L12 18l5.5-5.5",null,"#66BB6A",3],["M5 21h14",null,"#B0BEC5",2.4]],"updatearrow":[["M12 2.5v11",null,"#43A047",2.8],["M7 9l5 5 5-5",null,"#43A047",2.8],["M5 20.2h14",null,"#ECEFF1",4],["M5 20.2h14",null,"#0A2558",2.4],["M5 20.2h8.6",null,"#43A047",2.4]],"lowstorage":[["M2 11V8a3.5 3.5 0 0 1 3.5 -3.5h10A3.5 3.5 0 0 1 19 8v3z","#B0BEC5",null,0],["M2 11h17v5.5a3.5 3.5 0 0 1 -3.5 3.5h-10A3.5 3.5 0 0 1 2 16.5z","#78909C",null,0],["M4.6 15.6a1.2 1.2 0 1 0 2.4 0a1.2 1.2 0 1 0 -2.4 0z","#EF5350",null,0],["M9.5 15.6h6",null,"#CFD8DC",1.6],["M17.2 10.2L23.4 21.4H11z","#FFC107","#0B2557",1.5],["M17.2 14v3.6",null,"#3E2723",1.7],["M17.2 19.6h.01",null,"#3E2723",2]],"storage":[["M5 6h14a3 3 0 0 1 3 3v6a3 3 0 0 1 -3 3h-14a3 3 0 0 1 -3 -3v-6a3 3 0 0 1 3 -3z","#78909C",null,0],["M2 12V9a3 3 0 0 1 3-3h14a3 3 0 0 1 3 3v3z","#B0BEC5",null,0],["M5.9 15.2a1.1 1.1 0 1 0 2.2 0a1.1 1.1 0 1 0 -2.2 0z","#66BB6A",null,0],["M10.5 15.2h6",null,"#CFD8DC",1.8]],"foldernew":[["M1.5 5.5a2 2 0 0 1 2-2h5l2 2.5h8.5a2 2 0 0 1 2 2V17a2 2 0 0 1-2 2H3.5a2 2 0 0 1-2-2z","#FFA726",null,0],["M1.5 9a2 2 0 0 1 2-2h15a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H3.5a2 2 0 0 1-2-2z","#FFCA28",null,0],["M12.2 16.6a5.6 5.6 0 1 0 11.2 0a5.6 5.6 0 1 0 -11.2 0z","#2F7FD6","#8EC1FF",1.2],["M17.8 13.7v5.8",null,"#FFFFFF",2.1],["M14.9 16.6h5.8",null,"#FFFFFF",2.1]],"folder":[["M2 6a2 2 0 0 1 2-2h5l2 2.5h9a2 2 0 0 1 2 2V18a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2z","#FFA726",null,0],["M2 10a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2z","#4DA3FF",null,0]],"rss":[["M7 2h10a5 5 0 0 1 5 5v10a5 5 0 0 1 -5 5h-10a5 5 0 0 1 -5 -5v-10a5 5 0 0 1 5 -5z","#FFA726",null,0],["M6.5 11a6.5 6.5 0 0 1 6.5 6.5",null,"#FFFFFF",2.2],["M6.5 6a11.5 11.5 0 0 1 11.5 11.5",null,"#FFFFFF",2.2],["M5.7 17a1.8 1.8 0 1 0 3.6 0a1.8 1.8 0 1 0 -3.6 0z","#FFFFFF",null,0]],"log":[["M5 4h14a3 3 0 0 1 3 3v10a3 3 0 0 1 -3 3h-14a3 3 0 0 1 -3 -3v-10a3 3 0 0 1 3 -3z","#37474F",null,0],["M6 9l3.5 3L6 15",null,"#66BB6A",2.2],["M12 16h6",null,"#B0BEC5",2.2]],"search":[["M3 10.5a7.5 7.5 0 1 0 15 0a7.5 7.5 0 1 0 -15 0z","#E3F2FD","#42A5F5",2.6],["M16 16l5.5 5.5",null,"#EF5350",3]],"webui":[["M4 3h16a2 2 0 0 1 2 2v9a2 2 0 0 1 -2 2h-16a2 2 0 0 1 -2 -2v-9a2 2 0 0 1 2 -2z","#5C6BC0",null,0],["M5 5h14a1 1 0 0 1 1 1v7a1 1 0 0 1 -1 1h-14a1 1 0 0 1 -1 -1v-7a1 1 0 0 1 1 -1z","#E8EAF6",null,0],["M12 16v4",null,"#7986CB",2.4],["M8 21h8",null,"#7986CB",2.6]],"magnet":[["M5 5v7a7 7 0 0 0 14 0V5",null,"#EF5350",4.6],["M5 4.5v3.2",null,"#B0BEC5",4.6],["M19 4.5v3.2",null,"#B0BEC5",4.6],["M10.2 1.5l-1.6 3h2l-1.2 3",null,"#4DA3FF",1.6],["M14.2 1.5l-1.6 3h2l-1.2 3",null,"#4DA3FF",1.6]],"recheck":[["M4 12a8 8 0 0 1 14-5.3",null,"#42A5F5",2.6],["M18.5 3v4.5H14",null,"#42A5F5",2.6],["M20 12a8 8 0 0 1-14 5.3",null,"#66BB6A",2.6],["M5.5 21v-4.5H10",null,"#66BB6A",2.6]],"reannounce":[["M22 2L2 9.5l7.5 3 3 7.5z","#42A5F5",null,0],["M22 2L9.5 12.5l3 7.5z","#1E88E5",null,0]],"sort":[["M3 6h18",null,"#EF5350",3],["M3 12h13",null,"#FFA726",3],["M3 18h8",null,"#66BB6A",3]],"filter":[["M3 4h18l-7 8.5V20l-4-2v-5.5z","#AB47BC",null,0]],"list":[["M9 6h12",null,"#FFFFFF",5],["M9 12h12",null,"#FFFFFF",5],["M9 18h12",null,"#FFFFFF",5],["M2.8 6a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0z","#FFFFFF","#FFFFFF",2.2],["M2.8 12a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0z","#FFFFFF","#FFFFFF",2.2],["M2.8 18a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0z","#FFFFFF","#FFFFFF",2.2],["M9 6h12",null,"#90A4AE",2.4],["M9 12h12",null,"#90A4AE",2.4],["M9 18h12",null,"#90A4AE",2.4],["M2.8 6a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0z","#EF5350",null,0],["M2.8 12a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0z","#4DA3FF",null,0],["M2.8 18a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0z","#66BB6A",null,0]],"download":[["M12 3v12",null,"#FFFFFF",5.6],["M6.5 10l5.5 5.5 5.5-5.5",null,"#FFFFFF",5.6],["M4 16v3a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-3",null,"#FFFFFF",5.2],["M12 3v12",null,"#8BC34A",3],["M6.5 10l5.5 5.5 5.5-5.5",null,"#8BC34A",3],["M4 16v3a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-3",null,"#78909C",2.6]],"upload":[["M12 15V3",null,"#FFFFFF",5.6],["M6.5 8.5L12 3l5.5 5.5",null,"#FFFFFF",5.6],["M4 16v3a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-3",null,"#FFFFFF",5.2],["M12 15V3",null,"#42A5F5",3],["M6.5 8.5L12 3l5.5 5.5",null,"#42A5F5",3],["M4 16v3a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-3",null,"#78909C",2.6]],"check":[["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#66BB6A",null,0],["M7 12.5l3.5 3.5 6.5-7",null,"#FFFFFF",2.8]],"checkdeep":[["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#2E7D32",null,0],["M7 12.5l3.5 3.5 6.5-7",null,"#FFFFFF",2.8]],"copy":[["M5 3h8a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2v-8a2 2 0 0 1 2 -2z","#90CAF9",null,0],["M11 9h8a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2v-8a2 2 0 0 1 2 -2z","#42A5F5",null,0]],"hash":[["M4 9h16",null,"#FFA726",2.6],["M4 15h16",null,"#FFA726",2.6],["M10 3L8 21",null,"#AB47BC",2.6],["M16 3l-2 18",null,"#AB47BC",2.6]],"sequential":[["M5 6l6 6-6 6",null,"#90CAF9",3],["M12 6l6 6-6 6",null,"#1E88E5",3]],"flag":[["M5 22V3",null,"#78909C",2.6],["M5 4h14l-3 4.5 3 4.5H5z","#EF5350",null,0]],"edit":[["M15.5 4.5l4 4L8 20l-4-4z","#4DA3FF",null,0],["M15.5 4.5l2-2a2.1 2.1 0 0 1 3 0l1 1a2.1 2.1 0 0 1 0 3l-2 2z","#EF5350",null,0],["M4 16l4 4-5 1z","#8D6E63",null,0]],"save":[["M5 3h12l4 4v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z","#42A5F5",null,0],["M7 3h8v6H7z","#E3F2FD",null,0],["M7 14h10v7H7z","#E3F2FD",null,0],["M12 4.5v3",null,"#1E88E5",1.8]],"back":[["M20 12H5",null,"#FFA726",3],["M11 5l-7 7 7 7",null,"#FFA726",3]],"theme":[["M21 12.8A9 9 0 1 1 11.2 3 7 7 0 0 0 21 12.8z","#4DA3FF",null,0],["M17 2v4",null,"#4DA3FF",1.6],["M15 4h4",null,"#4DA3FF",1.6]],"selectall":[["M2 13l4 4 8-9",null,"#66BB6A",2.8],["M10 15l2 2 9-11",null,"#42A5F5",2.8]],"selectnone":[["M1 12a11 11 0 1 0 22 0a11 11 0 1 0 -22 0z","#FF5A5F",null,0],["M8.6 8.6l6.8 6.8",null,"#FFFFFF",2.2],["M15.4 8.6l-6.8 6.8",null,"#FFFFFF",2.2]],"addfile":[["M6 2h8l6 6v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z","#64B5F6",null,0],["M14 2v6h6z","#1E88E5",null,0],["M11.5 17a5 5 0 1 0 10 0a5 5 0 1 0 -10 0z","#66BB6A",null,0],["M16.5 14.5v5",null,"#FFFFFF",2],["M14 17h5",null,"#FFFFFF",2]],"addfeed":[["M7 2h10a5 5 0 0 1 5 5v10a5 5 0 0 1 -5 5h-10a5 5 0 0 1 -5 -5v-10a5 5 0 0 1 5 -5z","#FFA726",null,0],["M6.5 11a6.5 6.5 0 0 1 6.5 6.5",null,"#FFFFFF",2.2],["M6.5 6a11.5 11.5 0 0 1 11.5 11.5",null,"#FFFFFF",2.2],["M5.7 17a1.8 1.8 0 1 0 3.6 0a1.8 1.8 0 1 0 -3.6 0z","#FFFFFF",null,0],["M13 18a5 5 0 1 0 10 0a5 5 0 1 0 -10 0z","#66BB6A",null,0],["M18 15.5v5",null,"#FFFFFF",2],["M15.5 18h5",null,"#FFFFFF",2]],"refresh":[["M20.5 15a9 9 0 1 1-2.1-9.4L22 9",null,"#26A69A",2.6],["M22 3v6h-6",null,"#FFA726",2.6]],"clock":[["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#E3F2FD","#42A5F5",2],["M12 6.5V12l3.5 2.5",null,"#FFA726",2.4]],"checklist":[["M4.9 8.2L7.4 10.7L11.2 6.4",null,"#22B14C",2.4],["M12.8 8.7H18.8",null,"#42A5F5",2.2],["M7.6 12.9h.01",null,"#42A5F5",2.2],["M10.8 12.9H18.8",null,"#42A5F5",2.2],["M7.6 17.2h.01",null,"#42A5F5",2.2],["M10.8 17.2H18.8",null,"#42A5F5",2.2]],"plus":[["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#66BB6A",null,0],["M12 7v10",null,"#FFFFFF",2.6],["M7 12h10",null,"#FFFFFF",2.6]],"share":[["M8.6 10.7l6.8-4",null,"#90A4AE",2],["M8.6 13.3l6.8 4",null,"#90A4AE",2],["M15 5a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z","#42A5F5",null,0],["M3 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z","#66BB6A",null,0],["M15 19a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z","#AB47BC",null,0]],"encryption":[["M12 4.5V2.2",null,"#2E7D32",1.4],["M12 19.5v2.3",null,"#2E7D32",1.4],["M4.5 12H2.2",null,"#2E7D32",1.4],["M19.5 12h2.3",null,"#2E7D32",1.4],["M10.5 2a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0z","#2E7D32",null,0],["M10.5 22a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0z","#2E7D32",null,0],["M0.7 12a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0z","#2E7D32",null,0],["M20.3 12a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0z","#2E7D32",null,0],["M4.5 12a7.5 7.5 0 1 0 15 0a7.5 7.5 0 1 0 -15 0z","#1E88E5",null,0],["M9.8 11.5V9.8a2.2 2.2 0 0 1 4.4 0V11.5",null,"#FFFFFF",1.8],["M8.5 11.5h7a1 1 0 0 1 1 1v4a1 1 0 0 1 -1 1h-7a1 1 0 0 1 -1 -1v-4a1 1 0 0 1 1 -1z","#FFFFFF",null,0],["M12 13.6v1.6",null,"#1E88E5",1.4]]};
const SAVEFOLDER_IMG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAFAAAABQCAYAAACOEfKtAAAn20lEQVR42t2deZxlVXXvv2vvc+69NVfP3UwyNiBEBcSJICo+4xBjotK+6EuiRsyLiYk+0eRFE0TzjEaCxocTfhLiHCFOQWOMKKCBoAKCSCMN3c3Qc3V1zXWHc/Ze74+9z3BvV4NJXt7nk1efT1HVt+4995611/BbvzUg/Fu+LlXDGcgF6xCAmwBu5D/f17PizymUe1AuE/8f92aXqrngBk34//3rUk24VM3P+nR5zGeoCtdi2CKueOhxV88cz+jk6UY4SYWjvGdCHU0DDQAPGAjHqeE1RlDvEGNR78F51AgiAkj8HIoiCIqKoKrhcVVAUASDBw9qJFxTPcYLIuFtw/spKhaDoqq1O1UwBu/De/ckYR5hj2Zs6y7Obt3/+lU7y/u+Ri0X4RHRRxPPo2vUNWoRcYB73NVTpzU3rH0V8IJsntPy2fZItjiLn5vBLy3iej3wHpG67AkSkerfEv/hNUgt/FPR8h4lPhHQ4mI1KZR/1r7rhhd41IeLGtH4/iCqiCiq4bMoBpOm2NERzPgakvFVtIYn2yd+We/2juvyfQf+dtcWeaCUQU15fnYNjC/c9MHdx42detSl4nll75G9rflb/oGlu2+lt/eh3C/PefI83p9EaUjtdwb+LdVbSu3tVUFMFJqu/DGF6n1QUB+vqbXr+Erg5XW0en55sj48JgI2wY5OSrrphHTo8U9n9NwX0Dhm3ZLzXN39yX2X7b3stIOPJkQ5oh+4TPKTPrewJV07+uHuQ7vXTn3q/bp4x3czuh1Dc0RoNEVMA2wSb15ARePvUt50+Ram9m4DN14XrPqB1x32mmjmg4LW6pqq0ZFQGD/ggwrWBaoefI66DHpdpbestIb8yFnPSVf/6iWSbFr3UGfv4sV7f3vsW4VMHluA8Yknfq7ze8na5l/OfOnTTH3qgz1cZmVkHGwjCKzUOotiCsvUICgjfQIyJpqj0m/ghaClXw59Gqo/k6vuu3bpAjwa/Gm4mDpQ1eAYvUipqYWxI7geujjtpTni1/z62xsjz36J6021f2Pvbw9/diVNlJXM9nGfXH5lunHoswc+dnk2/5WPi6zaYLAN1DsVCRqnmCICSNQKEBuuWQq4eBcZ0KKoSZWarmyyxe+FrI9oQPoowvT1xzQKTMLjPjrKQmMVfB4+Wt4VXZhxEy9/ixl/6etNb//Si/f/3ujXuVRNHe6YPmx3Ef6YK/efbCaHrpr+wqfc/Fc+LrJmk8FYUE8hvD7zFKlMthBMeaq1myi+y7vxlTBLVaj5LfXxocKkdVA9i9ceQXi6wuEVjthoOGwrpfsp78uGl9pUZXK9nbv2cp3/1pcx60Y+vfq9jxzDO9E6zKkEeAaCiMrq9e9rP/DwyMznr3Ayuc6gEs3PVL5OpEQeIYBGYaknmIkPAlKn4MJJ48PvPtf4nJofctJnSqoBgBQC78MidVegikYtIgIorZ/FYZqpVeCJYVyMBJcThSgGJAn3q6iMrzZzn//TLN99YFW6/pj3IqKcUR2bKbVvi7hVV0yf4Ty/NHvNBxzqLCYJnyCcjg5YjxgLxoIxGr/B2Pi4AWOLx1WMQYxRLZ8nijGoMWiQXiFUp9RATSXowvm7KopqzYep1yiXeFg6IODo4woTrjBSoXkShQliRIt/Jw3Fdezc373fKVy05n1Tp7JFXKGFSU2QPl21+lW9PQeTztbv9WRozNZOvQ90GSu4PMfNLkLuoglr3enXwF+fH6yipwh4D9bC+KiaNEVdhOClXYiW11MfgXYRrnQAsggl6C3An9cVrHvwMemP4PFbxIQn+wwZmqD3kxtcb990Q1avfSVwaSGzIMB34rgMFC5s3/kd6C4LzTGJ+KwSHh6xgpudYWhslLO2PFdOeMYZJBNj4Z6jeZgQ31BVTEQRAuHxWkDotdvs/P5W7vjKjSzNHMSsmgxC9C4GpEFMiQTT0hXgS6FYhVDrf5cqxymyq/K6OiBcCVpY+lgrGAtL09K+69vaes6W5wOXFjJLIjzXsffsWpN32Nzb/kNIGqYvUGghPPDThzjzv5wnz//QJXRPOp6HDsDiQtAVT+Xvi3uuZwu2LgsNEPKkl72MMy/5dbn+d97D/d+6Ve36tfhcwfRpRHVFdbUIXrvpehAqDqluutTvJWqy1mBSHagXN1M/vKRl8h0/EHfels1j79m1ZkFkGlVJuBYDONc4+nhd9hP+4COepCm1CwvqVQz4QzNy+gvP58KvfIgbfgo/vqJLNk3/SZbYr2YuVoJbMv1PFQn++vizHsdTrr0Sed1bZds138Ru2IB3vQDKMbVj6cM4WoMpWsmwEF6fuUZAXQ/Z5aHUjzsCBK1FbQmJZ9JADz7sfNtP0Dj6eGCaLZiEe26UeMMb804mfmk2F5PaflCqaK8nI+smOePKP+Frt6Hbr+mKNCy2OYBsAnCV6vBEjVVBpaYK2qdDD97SY2aPlWd8/HIyzdl57TfUrD8qOALx0cOZQElENSlDrwyAZ9GaNvUdany+rSToPQN+vsqgBvNxY9Glg95lmbXN5iYAHo8kBSkmhgntdtFeGzH1qKsiRvDzs7phy8tlx9Batn+1i2laFUE0gwIViQI2uvlSy7yoCxooRUAfQHOtYcPCTq/f+7zl3I98QDAqO79wHTA0oNKmSNEGkoC6ufsBgF33l7b25hbGx5FGU4LPNSEVJaaiUksEfYjS2murdtv44eaqw9gYhSZZDt4p1lY2FsxC8Dm9U0/mwW3AIjAWQDuqiDWKelEFcZFrokyhItcScKa6wjCqHMs5SJrC0sOOH15jOfuKv+TJv/qLyKE5MpOgqvgiJ9N+ayxBjwjOKxpxvY/43Id3iixP+CxZL+Pg3fey+6s3sHhgSmViMroCGwONaHET5WmIDXlzlqNK6zABOjBa4Kv+rJ+CGJpxRtwM4D2amxIjq3MFOxI+olcpgqhWDlqlDKoR5dShjoBNlYWdTm/9tJETnvkC0uMqhOIqZFdA5oD4ip++CsTegfNRqXz1nMLCvULzqXD0K3ex94//UBa+dztMrA7gXZKoqSXeKvPq4HK1MKZ+AVoDztRk1k/sCeTaa+doD8g9ZA68Kl4F50XUEwjSiL8EwRRov34kBeiXFTFaQyDfp7r1U0uRNIwMay1+ljClJP0UXEGrFuC7gDNlfFDUF6ob0PwJ6xh981ViDlyE2/4gMjIen1+n3w5PHdWvIEDn60xSDXuUibZHuw7NgMwJmSrOo86r9U6cc+rns8B4ONXyk0SuoQ/TFPDImtodRh3xPqA1U6eitVDbiiVVT3n9wktojQdU7f83BJZ1OBHbTIMnfWCKxe5Rai98g3DfGwQ/rKW7VUM/Hgw+WAfS71KAPi9o4YFcM9hpOJLcQw70eiAimucY9bj5DmMjXi44p8WqVtJ3BnWtG4QZYkQCL1+5TNVB+qqW1xY0WUyXa25ACl5BI/bTepBWjyDMtb3ccOccc4esmImW+iSFvQfxE09EJlZDty2kwxqE12e/JZeudfutC9AI6lUP599Uo6v2ol0PXTB5T0VUjMvIZttccGaTv/n9Yzh+Q9rHT/wHf8kKbMGjfnk8jxzo8brLt3P97YdI1o6KT1XptKAxAu39qr4lGKd9JC/aF+tZyQd6H11dn9FXL7EW9Z1cdB7l4KLQUNzCsq6ZzORv33IiQ8NNdh7IEPG1Sk51sUFwIUeSSbSRlalUKUOa1IU3mJLJQDZX+5ocbXH1JSfz5FffLPsfbMPYmDA2DrMLSraMaY6h6qLfUQXbjytF8CsWlUqGqs6CRHEbI87Nky4sc+oaz+S5BmkZ2gdFLnzaeroTTR6ayWg0pMiY+6iFOn2qj84lRwQ+YL3Ukws5Aqcuj0qxFo/tamesWdXklf/taK6/5SDpZIofEpw7R3bf9gMO7d2HTKyPl0wjRVYFkwKn+8MEWNB4fdrjVIyKP3SQ8395C6971ytoHauyv3MCU5nVpRxZyOBPHnSBII9v5CIL4hG8ajwbjRSq9BElUgpHyqpmnbYboGZL7FiwV1KP8FrPfKUGYzVymNHaDuSMPOVUnvCMU1EgMY6Ri/8a257i3o9+jBv+4q9gdFW8H1uSrFLEqpU00JX/KVTGYwy4mVnO/cULufjLH+XmKbjh1oxDi6Iuz1EfnmlFAg7T4hBiCl0AtVIStciqVOBEKcuOxesHyWXVkMgF+Vav876mpLGyGagflUj9KR7EqKhUKMP7LLBkMQCIyRgaXccTL/5jTp7rsO3jnxGzaoMGbCwxAusgKzpQF+7zm16995hGwgV//Ea+PQtfu7WrqU1oGUVTQV2BjQNwVxczAUTVV6xRyDv7Cec+8y2JZq0V1URVVAbZexEtQXN8TpVySUyZKdLmiJqtoEarQ1WFVKg+XkBTvbkut9zUZM3TLya55su4LAuEavhAWrravFS1mgBzpG4vIoLv9mRkwxoOHr2JH25DLZbEgsuQUlNKglcpheZVcCWwEB8FAgg+YDlTUUel7UqQhqgXdaio77NqREVLzfLxhb6Pc1FKjdJK7mVSoX3Vgb5ytoZEvSEwNbUGHV4N09OQpLVKf1l4PDwKY4kUmanctii9POeBBcdSG8QreS8IQV2MCl7FF0Gizsj7gkQW1VwRiuepqENnuoIrnKav0cMxUoy34ieoFdW8ak0Xtc/v9QFc0VIT66RMH+6p1/htZLACXlZ3YFncwmI4hKqAL6UJ+4qV6AsifZyUesQYsoVF5g4t4GUtmgdXgCP8rtoXtCl8WFFbKhKSHDyiGrQK74QtJ6hsHIY8Knzh1hKB6TZct13JYytGMEVRrRX+wsmgEjxbcFWmclGqhS+srLTo/lBUMBLK1SVHG/23Rfz0AejOQTIUBWgGmOvqyOsa6Ktmkqogrssd8ulZZALxGWosaBZrQMUZegUXzU+lFCAu3IlXQXzgVWfb8JzjVD73YmGgjtLnjl/xd8o1W5XxISXzUtWJYjlaQ7CIDUxBM9QMFDTjYxJLCaqipdQN4gbL1QbIgOndkC9DOlJjvKVKdx67uUirnCXLpHPwEKwBl6ngJWhfSI9LdkM0mJ+6qIEeKYQaGJugEa6jTAYZS7cnasoPpWVO3moKk8ZBWyExZUW0hIFSNhSpkegTRSQcajhHDBItQAnUJVqosSjqQouIRk1QDGKjTz30EBKj9GH+QfvLwUlNZvUIXYskOe39B0hPA3qKpoR82FfFfKn9Tq3kiw8mqzHPFqPQ8drpIIZEE1HMYFdHLMplPQ89Vd/VGGoDLNWyx0YFI6q+SEsiDhogLQQVclATGXFRUaQQI9JoQgO068A5fA+Y2dHPcg+mc1q50uSI3RIhOqmiku/bTyuJJmnizyCYkqzRPEQJjZBFfRSmI/Si+Gg/mQ8avAJf3If9nIfMQ26rgCVRDi5qndHg6yJuLaSDaKC6irw1VrQK2qEI65oOkW+7DX/gPppnvxQdasKig4WHQ8G771P6yvsdQYA1H9jnmNTvPyC2qGlLzb8VmpijIWhE83LxOXkskGggur0oZB7vHpsn0MxB14u2CkpdYrk0IHChasAqexDj5xdBAj3sK23x9f5CB+mw+p13Suu6V7F2pMPDd17D0G9dQ94pBJiu0EpSVXcB2FuvUOgAgaAmIE1jJZ+aCmaqwf9pHoXnRMlENStNWsq/Z4UgPT4PvKHPHPRy8dljtyJ7r5A5NFdwirjY1pp7fBZ+4nwgipyigZsE71VdHkoHZgzTGiMZGiNpjpE0RknSUZJkQhqjqbitN3P2E+G2e36NczZsp/3x38C2Z6A3GzRQB7Sv6ueQI5hwzCs06L2qCjYhOziF9sC7gBOkjLIq5NFX+5Djal4GkcDKuQhgfPiJ87j8Z2ChXGC9NTPiVTBWYtwQxAWvV/i1ivJxqG1iWmNIe16Wd9yEPngbTD8A7RnQLECS1hrYeCrc8y1O/M0mduxHfPofz+flz/4uW790MYl0cUhF9hZtrxWgjL/cXhNgvVoWmiWDo0gSyWdm6C0uITIUbkoFsoAHKTy8augM8zGl874iN70vqXbJHOTmsC7Bw5gZ55A8PldEtY6MJQZep31ErTQnYWm/LH/3o7D1S6wbn+ZJPzfO5vMm2XjUEM0h6HUN+/ds56Gdt3PPVJdzztvAFEvaW3+vfOZbz+Llz/w2O7YvkYw1xfmi1mOln+WOH3PTOXpYLlwiMpHQg2gMbn6OfGEeMSP4rlMEMREH1oJIVDml8Ovqg1llmUe8IurQbkbes33c32GdGoDLPNrJ6HXBxc4pa4WiZUIKjQzwG0lHpPujz6M3/wXnntnhVR9+Ime/8EmMbszxLANdDJ4Ug2U1KZvoLKe0meJg3qWXq44ctVU++U/P5pUXfp9HHj5AMmJxmkeAWWOLVqqJlJCkRMZRjtbi28u4uRmwm/A9RWysSUsZRFAfGyVKWsyTdx0+d4ynXjweq55u4hgxK5PLWjOHYckZtRmpBadGxAiLPcjUkjZszHw8aCLGQPfrl7D60Jd584efzpNfs5apZI/emW8Vt9wjUbSBoSlIIl6tqqTitNUwWNJgqYlhrt3TiRMfkKu+fi6vfu4t7D8wix026r0FI1Hv9QhA2leW3Zc1GgvdLtnUQXRt7NDwgcEu/GGhcmWLn1dc5mjg+PqbhmTzRkOeayRIlGYi5LnWvUoJ+I1Aljve++vruPQVPpQmgw9kesHz3D+bZmrJa5IaPBaDo/v3b2Dz2lt5y/d/gYXNs1w3ezdDkjCSJDTFamoUJ0KG0xRIDJoAXRfgjxD4SWMbcqi9rKsev0M+9LWn8IbnfZ/puUUxQ5aS9inIyyPSWf38byzK5mTTU5j1oT+SNKajvkKX6kG8D0Sn86FLtp1L1vNsnGiG6nmtMSDLtJboF01TWrq0yVHL6vHwAu8UYxMOzrXpLvUQZ1HxiG1I75tv5eT13+c111/ALSOP0N7bY7I1Qlu85D2lYYTUGGklSkKiVj1JbHRKrGLUIPjoSryqTdm+2Na1Z++RP/vaWbz1xbexsNhF0sLxakh7DwsddoBy1/56Qz69D29C0dr7qseRAvP5mAZlKrjA3DgPL3r3Aa793hxYS7ur9LLwfVgr88BJ5rnS6ynLHY+xCTfeNcf5b9nO7EKGkKNmhPzOTzPZ/QbP/eJTuMEcYO805NJktg0L3tIbb9KdaEm7lTCXJcxnVjrNhriRprjhlCUsC2pYxLLgDfMqzPbApS32k+kjx+2lMWnwWXGT/X3/h/OBXmt/6weP7uDeUC51VR926Tt9BV1CU6LiHSTWkKVWt/yv3XLVG3tc/KJ1dHv5Yf3ielg9JJh37pThVsp1Nx/kFe/aSTsdIh0z6tUiMztFf/QJzrn6DO5Zl7F4EB1vpCjI8JqEznTOw9+aY/+3Z5jb2qZzMHzAkbUN1p2ecvJzx+S0F01iEqN4j3MOMNIcTXRhwckdH57jpvfP0J3qIWmO+lRj2y+4lXJhqSV7g2HZGNVDU6IuaKC1Va3BqESOLGC88FNFfGA9kmaKmRzW1//5Lpk61OGPfu1Yur38sCmRwYJq7pWhVsqnv7GbV79nOzo2QdpqqGYO0xqT7K6/Y+MzOiy+YC1TexcZTVNpj1rtzOXs+Oge9nx6P+2dDbAbYXQzNIdBUp2ZmpddN+9k+7cPcdyLVwdW3Yna8ZZ4B3d9YVZuec8hpn+8DKaD2BzVYZW+uHAkHzjILhXUh0nEz0wFqgeLZlpl4wVNH4MKqniJbtbHd0tTGuvGePtH93FwNuOKN55Iljmcr8iEqkstXHKomfLBz+3gzR/Yjl27GtNsBN7AJujyFOy5keE/PIY9PY/1Cd3xBrPXTcm+yx6g9+AorH865ozTVcaOFuyIgkXVYVKLv+sajn7qvWTDVrttlcZIQ3Z/b4EfvGsfu67vAouYRjt0gjAURztEVKPk/Eom7AfMqa8rLIX5Keh2EGkIuQMb+XFHCci81yIqR5BILBQZUZvS2DTOBz4zpYdme/LXbz8NY7xmeeipKYSHQKuZcOnHfsq7PrKTZOMaJW2WHbpCIvn++0hXTdF50llkC0I62uLQn+5g/srdsPZczNnnQ+tYsCNo0lCxaWjTdV7VZPileVafO0KPEdn/4Bz3vG8H93+2A3mKSfehzqEuVTVNwSSBshZbT+VWEKBZwY4KbGITdHEWXZwF3Yj4vGiyKSl8wYfCWlGJc8XPWFC0iaqmNI+a4JNfOajTh34kX/izJ8hwy9DuOEQEa4Q0tbzxvXdy5Wd2kR61Bt9oIWIigI0FogPb4DhhaXwY21QW33Mf7U/sR05+Cax/JppMIkkTbCpiU8WkYAxGDJotAsssLHa5+f07ufdP95IvrEdOvwg59D38vgdUkglRn0rsBI4FltjtPeAD62SCFs310le1Jcyodpbwc4dCiTSMf4g4LbvJVVXLsZCQ9IvmTgTFGMGYMBfhxNI8ZhVfu3FOn/fff8DBmYyhVkojNYgRXvXWf+HKTz4UhGdb8fQNRsLBe+dgaT+6uoFf1aJ93RTtT+xBNr8U1j9PSVcj6TDSmiQZ24hprRaxaTUkZEeRk57Jj989z91va5NPvAD7tDepbHwuvrMQRhzSNYxu3ICY4XpXsRbci1+JzvKFZiqoFC2atVm3rIPMTsFqAmFQH3osVNd5KdK3QLN72l0PuSNpKEZVRKw6LI2jJuTmH0/zrNf+C9d96BzWrmqy5S238o83HaJx7AbNbVPE2kjHQ6/tQJ3YllPyjtBM8YtC94ptsO4ZsP4CFTssJC2ktQZZ2kHvR9+AtSeRnPAiVB2CiBhUjnmhyPhmJEnQ5gZIxgTv1WRT4nWE089exc+/djWf+M057DD4Ah5oJY7DOhMM/f0f/RHZgM/Qub2YteByH7gGB4JHVaUsa3mPeIeqJ+s5Tl4HE0OGHXt7stRRrCBqDaoNmpvW6D27p+Vpv3kLIw1h566M5nEb1EmKtRZjbSjh2lw2n9Rkcclx//6OSGMMP5/RveZh/MMpcu6FYFpCMo5tNske+CLcdzUv+MW13PGjr3EgnSQ57tmoawMipjmhuvZJgo/pVzKqsrxLxHXwTPCG953OLVMPl8W1QJVqvfF7JQ5mpQnEQldDaPYzu2KzVuDhQolNo7+LGEe9GqPaa+f65OOFu65Yx22Xb+KDrxmnN9Wms5zTbSu9DnTbRhiZ4MDssO7cm8DYBN22Je+JZB3odlV7+5flTb80yR1XnsLdHz+NZ51q0fHTkLuU/H13wrHnQeMoNY1V2GyK7LtvZ8Ps1Xzis8/lE9c9jWMeb9Cph+MwtgstCyZBbEMlaUAyqmZoEmbvJu943vSup7L6POW+ny7UU9q+jhzvH7W5aGCeq6wvGJjZXbLL1halsLJwrWVRicCkHLOqwXAzNIafcWzKkx+fkA6n8SPFxh0/hOiooBrNwkgojBusqHTnlXNPDi3JzUbKsZM5NI9Fjr0YWdwD65+KHVol+Z7v4Lb+Fb/0yxt4x/9+GRyzk++7A8zNeUgaaNYGl4e2VrGIbamkTcQtSPf2D8KOz/A/3/ccnvy2Eb7t97L4gBBNrNKzssi0chSuVVB80YlSVaWMhfk9mCLzyL2UVypaEsplCKF7tdvO8ECv63nCiS1++LGTjqDwUu/F1YHyNy5HO92MRjOl23FhImHVE1RWPwXjpiW/7S+Y5Hb+5KoLuPDicR7gdl1s9zC+KbOHQFKDUY+aBpgEfIZb2C1+9w/h/i9zykkzvO3rz2P1C9Fvzj4iS5qy9wdtwKHeFKVRLcnpFckER0lha9khXVNJk+AX9iPdLEIKHxUvMs1l30sl4EZiMRgaaYjEjz4pXUee/aWwMBRvMUAz8aAGaYyJ33sz/idX8ZwLx3jbR34F2byPm9o/0iYNGo0h2rNeGzosuu0z9B78JtixwEq7WRqNWc7cbHnJ5afxtNc+nW0T+/j69CEYHdGHvrMgC/e2kYYHTVVE+nrOVwwiffN7hVIUAcV7xaSi7Wl8dx50CHWZUnahaa25O4wkmFS4+/4l7ntwgTUTKc75/kl+ZYV2y/qsVfW4ajiA+SXHHffNI62UbNunGN7/Fd78/qfxrEs28hN/L0tLHR1NhmgjLOeexmjKX17/dKbv67H/wWWW53skaYN1R53AUaePMnp6i33JPN9Y3qZzh6DnhpjzhnuvmoW8Cy2tRl+LqamBINJXFy4GzaXa/iA1DVTtzIlfPojICZB1ygS64PkgBC31imkYvX+3kye85m5G0x7eO6Qox6nWWlw8A+s34pywr+pbXjHGsJwJHR1H2tsYW/h73n/Ti0if0uPvF37CqEm1aYeYj9eWyJ3NH79Hh49PZRNNEsbwWBbJ9cduHweWu9LNRJUGSx1or0rZ+cVZmb7uENLogk8hiVlItVjlCGxMieu0NrhMfwdO1ob5AzByMr6Xi0nSULX0WrSNBT+oYVAlGRrWXs/IoV4nBoxYh/RQa6zo38KhKOqkmgcWRXyY0rRg0ha6BF5TbpCHaTgYzkZ0ual0XJgUFcBG/KhLMKW5Zr5H5sFjyFXwWDxD2vbKUge6Ey3237HAtkt2ISyHU7ONUnjl3KnqkVs7ylrS4LPEihhV9Zn6uYeE8fPBOdVYfA4y9yEca+xiwqiSkKRDkDarvrySdSgyxdhOIHHSCZWyqTH0jUhp1Kqoz2DVaSzuPY8vvvDbPO+bT8I/MZXl2VxtKhjxJFIV04I+JoROE8i9J/eGroNuDlmS0l2TsP/Gednx+p24/XNI2kZlOGQvhAxGpFwldIQgkhR0livn0rRcnRMjgG1Ifv8XSTa8EkwzzHSIFGyCRrAZ2wWobfOwVUnfDOx1EY+KCppobPqj5NhRKRsjJY4jxfKlOfkVZPfOcf0Lf8jPf/NsJk5rip/PtJFabLw/07LkuZJn4aPmCrlaMiNkTUs+bFjY25V9H9jFgQ/th+V5JF0ODIxphuK6seVmEghkiT9yFKaoO9VSwDDHrzkizUl03w1kP/gD5MTfE0mHwoS8FhSordpvywneyFJoMXodetGKmQ6JI0tlRljN1YUHYg9vSOnycBjG4M1q5PTfonuv5ZZfuYdzrtvMyPFNWVrI1aahitb5aRcZQsxkA2+FzAtZR7V9sCfL27vM3rjA7D/Mkj+4AHZJJekBQ4gdAhsFGJZTxKbDMhPxKwnQq0miHbtqZjWk8Iqx4BORxirVhz4qOvUddOxJYEfqneL9/Y+ywuqmcsVVvRKn/XPTMjhETrUOgcJHZ6jmyFhCe2ePO166nZ/76mk0NzXFLznUwh2/dj/Z7h6No5tIK8yWu8VcsqkMf6gHdIEekvZUvUFlBGwrCNCksb0jib2z0UcbCz4wo/1kgtKVpInYFFw3rh8wxRhoCOfiFNNAmutVOztg6e6iICKHTSv8K4dg/q3DNApIksryttX8+GU/ZfMXH09jY4Pu/i75vJLPzJDP5FqraIVwmvh4XkZVW2Fc1DRVTANMKpgGiI2vi77bNoWkBYalSoBnlM03U6QtaI4bXdyHlM01QerShxEtYtahfrUIgTiQcrxKH2VSo6K7+yWjfXMeesQNEdVfpUj0NUddVyWdk/ZW5b4tW3ncV5+AE4tb9CA9FZPHKUwRsKpYkAYqSchMTIpIWpmsJFqblA+soM+UkQ1COgRtDgCwFU24J36ixbmHZHQi04mjEmYf9CTN2q2ZYmsEKlZE8zD5KHkxDRI7KmsrMFSPoDpVfi0DShu6GsqG0jgVIoowOP0kVRkwRyQNQmwsSedu4aFX38fEazfhlwMQVhqCpNGKLCI29IKLRSSR4nHiY3EEv4IBIuB6MHGMldR0dWl2Z5xY14TL4l3s+qeHOfOiR9h01omy4wZfjCZK3Oqj5cBkAmoJexRSVLWYtpCqo0EGFt+VO5eK8c2+1KhafKfx5MOvUjXqFK38cbGJgjoRXCj/mQxMirqOStqWzj9P0fmXBZBO0DDbAkkRkwpiNQjOVAHC2Djyb6jFMq2vosBlnk1nW014iH++ZjcAl6EJiMadWT09U78jm59/ot76YS07r8ubM/G+406VouGzz2Tre5bisoWqXalmo4e1FFXzsIV26mEpXh/NVmgfJgefhYM1DdS1FekI9OIKp5FaRE200rSUcmNRfbNckcmIr4/RitqGmlN+AYXvcvtvZcWSthBEro2vXWpfLZtOeB1Hn2vY/QNoTVT7ruLpBIBvRFZcXyYDJEvfSPpAwfmwuCOPEjeqKcNibFGVMC3jFJOBb0gQZCPAHXWIWMUkqCRRwGlthZWpFk1otd8lNAC7WAN2QTs7c8jR5xo2nYgutf+m8H8V0XVtXGX058O3IFwvF/5BgncuRth60/PAKGH921bVq3DSEkwk7qKSRMJjCeVYffG7pMHUSl+UVOZVXAMjSIJKGgKCKV7XEMyQYIeCtqXjSDKBpJOQjgvJCGKHwQ4H1to2pRBkcK79BIEMLuTxXnCZs8/5g8Qk3MDlwzdzqRquDWvwzOAeJH9w35vlcad15fzfNzq/P/Itrn+bGtW6uGr9ZlV1LrcTFEvLCiFrbQ+M1Jd9hZJRv8KZauy+fK4E4C31RWhGw3caTXUIkmFIRoNAzbBgWoJplAeqUQvL9SJaG+QLzY0B6hhBF/Z5e/7vSrL5zEzmDvwPENg6uHwM4DLxXIThQ5t+oou9N5rn/3ZinvIbXuf3Vcu7ig2Q3mkx2hkb0Wt7l2rTglKfztOq8l7GFb/CarzaLr/BUSTqyxLre3hMEKSxAfCbBEz0dyYpggQVy1nbZEmtDlv2J8c2orl9JOe+yjd/+fcTWepekl2+4U4u8rbQvoFFKsDWy5RLNdF3J7cl5709M2dd+DxxVvz9380hN5K0pLpBaphO+yyg1t0utR2B/YdQp/xUa5t8IyVUrvnsE5qUoai+sag+YywiA65Y6qPmhzFA1NxTARC6C9BZ9I3n/K4M/dd3pLqYv3v57c33cqkmfOTRNljSv8myeWn7tUy0PqQ77xzJv/auzO+6C0mahsZwLdE2tdZWK7W1wXGJl9ba6GWwgaR+81Lla7WIHleplI5e6hWJw5aQ1Sa9B3ZpHb5fS8quKO9D1bG7BHnXJ8f+HEO/8o7Unnpuz8933jL/1qErj7SI9jG3+KaX7HuCHLXhCnpcqPfegLv9b9U/ckcmnRlVFRMKrTZinWI9Eyuyt7X50p9hjbX2rx5RPfLzdLAUO7jBt845FiRTXAOqTjGojKyR9ISzktbTtkjzSc/GN7gp2zP31vk/mvzhv36L74AQAexl+hIzyu9Kj5/X+fkWB+9Hpx5AF/ZCdyFiMakmw0UOAyVSXxtaDFmXE+qm2C/Ut6muwtza7ywGdtWq92VQUK3WDNawZ20Xg2CSBIbGSVYdhdlwMnbTSZiJ0bZJ+V6+kH/80O+kX/r37ZGmtlv1nWhhmo13zJ2io+PPIuHJ4tkMrEUZtgZT+Gxqa8LExE12Wq0nLZSr2CwktTEvqclJfZTrgCKKVt6tRvgUk8fV4uDayhfpN4DQlJywZAwHPNyP4/scmvvnqbdMPlCa+DuRx9qv/7PsF37s1eiPv7TBcat/9ms96tcpcMr9cP+R/7zi3045Be6//7EfAxjbpOy4Xrn9quxI/6OFR9O6f5sA629QwR//H/t/QOD/xf984N91P/8XtEblP6/0hH8vb/l/APa7o9ndIRsJAAAAAElFTkSuQmCC';
function pictureIcon(src) {
  return '<img class="ico" src="' + src + '" alt="" style="width:22px;height:22px;vertical-align:-6px;">';
}
var ICON_W = { mediainfo: 75 };
function iconSvg(name) {
  const layers = ICONS[name];
  if (!layers) return '';
  let d = '';
  for (const l of layers) {
    d += '<path d="' + l[0] + '" fill="' + (l[1] || 'none') + '" stroke="' + (l[2] || 'none') + '" stroke-width="' + l[3] + '"' + (l[4] ? ' transform="' + l[4] + '"' : '') + '/>';
  }
  const wide = (typeof ICON_W !== 'undefined' && ICON_W[name]) || 24;
  const sz = wide === 24 ? '' : ' style="width:' + Math.round(22 * wide / 24) + 'px;height:22px;"';
  return '<svg class="ico" viewBox="0 0 ' + wide + ' 24"' + sz + ' stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + d + '</svg>';
}
function setBtnLabel(btn, iconName, label) {
  btn.innerHTML = iconSvg(iconName) + label;
}
ICONS.savephone = ICONS.phone.map(function(l) { return [l[0], l[1], l[2], l[3], 'translate(-3.2 1) scale(0.88)']; }).concat([
  ["M19 7v9", null, "#4CD964", 2.4],
  ["M15.4 13l3.6 3.6 3.6-3.6", null, "#4CD964", 2.4]
]);
ICONS.globe = [["M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0z","#1E5BD6",null,0],["M2 12h20",null,"#FFFFFF",1.5],["M12 2a4.6 10 0 1 0 0 20a4.6 10 0 1 0 0 -20z",null,"#FFFFFF",1.5],["M12 2v20",null,"#FFFFFF",1.5],["M4.2 6.8h15.6",null,"#FFFFFF",1.3],["M4.2 17.2h15.6",null,"#FFFFFF",1.3]];
(function() {
  const map = {
    pauseAllBtn: ['pause', 'Pause All'],
    resumeAllBtn: ['play', 'Resume All'],
    selectModeBtn: ['select', 'Select Torrents'],
    globalStatsBtn: ['statistics', 'Global Statistics'],
    storageBtn: ['storage', 'Storage Space'],
    portFwdBtn: ['portfwd', 'Port Forwarding Status'],
    executionLogBtn: ['log', 'Execution Log'],
    notificationsBtn: ['comment', 'Notifications'],
    backupBtn: ['save', 'Backup & Restore'],
    onlineSearchBtn: ['search', 'Online Search'],
    libraryBtn: ['library', 'Library'],
    rssBtn: ['rss', 'RSS Feeds'],
    saveFolderBtn: ['folder', 'Save Folder'],
    uploadBtn: ['addfile', 'Upload .torrent']
  };
  const filterIcons = { All: 'list', Downloading: 'download', Seeding: 'upload', Paused: 'pause', Stalled: 'stalled', Completed: 'check', Direct: 'globe' };
  document.querySelectorAll('[data-filter]').forEach(function(btn) {
    setBtnLabel(btn, filterIcons[btn.dataset.filter] || 'list', btn.textContent);
  });
  document.querySelectorAll('label[data-icon]').forEach(function(lb) {
    const inp = lb.querySelector('input');
    if (inp) inp.insertAdjacentHTML('afterend', iconSvg(lb.dataset.icon));
  });
  document.querySelectorAll('button[data-icon]').forEach(function(btn) {
    setBtnLabel(btn, btn.dataset.icon, btn.textContent);
  });
  const sortIco = document.getElementById('sortModeIcon');
  if (sortIco) sortIco.innerHTML = iconSvg('sort');
  for (const id in map) {
    const el = document.getElementById(id);
    if (el) setBtnLabel(el, map[id][0], map[id][1]);
  }

  // Add button: magnet icon before the label and a hash icon after it,
  // like the app's "Add Magnet / Hash" button.
  const addBtnEl = document.getElementById('addBtn');
  if (addBtnEl) {
    addBtnEl.innerHTML = iconSvg('magnet') + 'Add' +
      iconSvg('hash').replace('class="ico"', 'class="ico" style="margin:0 0 0 7px;"');
  }
})();

async function api(path, options) {
  const res = await fetch(path, options);
  if (res.status === 401) {
    document.getElementById('statusLine').textContent = 'Login required - reload the page.';
    throw new Error('unauthorized');
  }
  return res;
}

function escapeHtml(text) {
  const div = document.createElement('div');
  div.textContent = text == null ? '' : String(text);
  return div.innerHTML;
}

// One-decimal percent like qBittorrent ("11.5%", "99.9%"); "100%" only when done.
function fmtPct(p) {
  p = Number(p) || 0;
  if (p >= 100) return '100%';
  return (Math.floor(p * 100 + 1e-6) / 100).toFixed(2) + '%';
}

function formatSize(bytes) {
  bytes = Number(bytes) || 0;
  if (bytes >= 1073741824) return (bytes / 1073741824).toFixed(2) + ' GB';
  if (bytes >= 1048576) return (bytes / 1048576).toFixed(2) + ' MB';
  if (bytes >= 1024) return (bytes / 1024).toFixed(2) + ' KB';
  return bytes + ' B';
}

// Phone back button support: pressing back while the upload/select
// panel or the files browser is open should close that panel, not leave
// the page. Opening either panel pushes one history entry; closing it
// (by any means - Cancel, a successful submit, or the Close button)
// pops that same entry with history.back() so the stack doesn't grow a
// dead entry per open/close cycle. suppressNextPopstate distinguishes
// "we popped it ourselves by calling history.back() after an in-page
// close" from "the user actually pressed the phone's back button",
// since both fire the same popstate event.
let panelHistoryPushed = false;
let suppressNextPopstate = false;

// Menus and dialog boxes count too, so the phone's Back button always has a
// history step to undo and just closes the box.
function anyDialogOpen() {
  if (document.getElementById('webChoiceOverlay') || document.getElementById('webBoxOverlay') ||
      document.getElementById('removeChoiceOverlay')) return true;
  const fp = document.getElementById('folderPickerOverlay');
  return !!(fp && fp.style.display === 'flex');
}

function anyPanelOpen() {
  if (openFilesIndex !== null || selectMode || anyDialogOpen()) return true;
  let any = false;
  document.querySelectorAll('.overlayPanel').forEach(function(p) {
    if (getComputedStyle(p).display !== 'none') any = true;
  });
  return any;
}

// Keeps one history entry in step with "some full-screen view is open"
// (torrent tabs, Backup, Statistics, RSS, ...), so the phone's back button
// closes the view instead of leaving the page. Runs a moment after any
// open / close, so switching straight from one view to another does not pop
// the entry in between.
// history.back() (used to pop the entry pushed for an open panel / select
// mode) would otherwise also "restore" an old scroll position and make the
// page jump when a panel or select mode closes.
try { history.scrollRestoration = 'manual'; } catch (e) {}

function syncPanelHistory() {
  const open = anyPanelOpen();
  if (open && !panelHistoryPushed) {
    panelHistoryPushed = true;
    try { history.pushState({ webuiPanel: true }, ''); } catch (e) {}
  } else if (!open && panelHistoryPushed) {
    panelHistoryPushed = false;
    suppressNextPopstate = true;
    try { history.back(); } catch (e) {}
  }
}
setInterval(syncPanelHistory, 250);

function notePanelOpened() {
  if (panelHistoryPushed) return;
  panelHistoryPushed = true;
  try { history.pushState({ webuiPanel: true }, ''); } catch (e) {}
}

function notePanelsMaybeClosed() {
  setTimeout(syncPanelHistory, 150);
}

window.addEventListener('popstate', function() {
  if (suppressNextPopstate) {
    suppressNextPopstate = false;
    return;
  }

  // The phone's actual back button, with a panel open - close it here
  // instead of letting the browser navigate away from the page.
  panelHistoryPushed = false;

  // A menu or dialog box (file menu, Remove / Rename / Delete boxes, ...)
  // is on top: Back closes just that and stays on the screen behind it.
  const removeBox = document.getElementById('removeChoiceOverlay');
  const topBox = document.getElementById('webChoiceOverlay') || document.getElementById('webBoxOverlay');
  const pickerBox = document.getElementById('folderPickerOverlay');
  const pickerShown = !!(pickerBox && pickerBox.style.display === 'flex');
  if (removeBox || topBox || pickerShown) {
    if (removeBox) {
      const c = document.getElementById('rmCancelBtn');
      if (c) c.click(); else removeBox.remove();
    } else if (topBox) {
      topBox.remove();
    } else {
      closeFolderPicker();
    }
    panelHistoryPushed = true;
    try { history.pushState({ webuiPanel: true }, ''); } catch (e) {}
    return;
  }

  const uploadWasOpen = document.getElementById('uploadPanel').style.display === 'block';

  if (uploadWasOpen) {
    cancelUpload();
  }

  // Inside one RSS feed (or its Add / Edit feed screen): Back goes one step
  // back to the feed list, like the app, instead of leaving RSS altogether.
  // The next Back then closes the list. If the file-selection panel was
  // open on top, that one only closes the panel and stays in the feed.
  const rssFeedWin = document.getElementById('rssFeedPanel');
  const rssEditWin = document.getElementById('rssEditPanel');
  const rssEditShown = rssEditWin && rssEditWin.style.display === 'block';
  const rssFeedShown = rssFeedWin && rssFeedWin.style.display === 'block';

  if (rssEditShown || rssFeedShown) {
    if (!uploadWasOpen) {
      if (rssEditShown) closeRssEdit(); else closeRssFeed();
    }
    panelHistoryPushed = true;
    try { history.pushState({ webuiPanel: true }, ''); } catch (e) {}
    return;
  }

  // Selection mode: Back leaves it (same as the Cancel button) - but only
  // when nothing else is open on top. With Storage, RSS, a torrent's panel
  // and so on open, Back just closes that screen and the selection (and its
  // blue bar) is still there when you are back on the list.
  let otherScreenOpen = openFilesIndex !== null || uploadWasOpen;
  document.querySelectorAll('.overlayPanel').forEach(function(p) {
    if (getComputedStyle(p).display !== 'none') otherScreenOpen = true;
  });
  const addModalOpen = document.getElementById('addModal');
  if (addModalOpen && addModalOpen.style.display === 'flex') otherScreenOpen = true;
  if (selectMode && !otherScreenOpen) document.getElementById('selectModeBtn').click();

  // The small Add window sits on top of everything: close it first.
  const addModalEl = document.getElementById('addModal');
  if (addModalEl && addModalEl.style.display === 'flex') {
    const cb = document.getElementById('addModalCloseBtn');
    if (cb) cb.click();
  }

  if (openFilesIndex !== null) {
    toggleFiles(openFilesIndex);
  }

  // Any other full-screen view (Backup, Statistics, RSS, ...).
  try { closeAllFeaturePanels(); } catch (e) {}
});

// Bottom strip: "DHT PEX LSD | seeds: 7 . peers: 42". The dots are green
// when the global switch is on and red when it is off; seeds and peers are
// the connected counts added up over every torrent.
function updateFreeSpace(data) {
  const el = document.getElementById('freeSpace');
  if (!el || typeof data.free !== 'string') return;
  el.textContent = 'Free space: ' + data.free + (data.usedPct ? '\n' + data.usedPct : '');
  el.className = data.low ? 'low' : '';
  // Read-only note: why every transfer is paused (the download network
  // setting). Hidden when everything is running normally.
  const pr = document.getElementById('pauseReason');
  if (pr) {
    const reason = typeof data.pausedReason === 'string' ? data.pausedReason : '';
    pr.textContent = reason;
    pr.style.display = reason ? 'block' : 'none';
  }
  window.__freeLow = !!data.low;
  window.__freeText = data.free;
  window.__freeBytes = Number(data.freeBytes || 0);
  window.__thresholdBytes = Number(data.thresholdBytes || 0);
}

function updateStatusBar(data) {
  const el = document.getElementById('statusBar');
  if (!el) return;
  let seeds = 0;
  let peers = 0;
  (data.torrents || []).forEach(function(t) {
    const s = parseInt(String(t.seeds || '').split(' ')[0], 10);
    const p = parseInt(String(t.peers || '').split(' ')[0], 10);
    if (!isNaN(s)) seeds += s;
    if (!isNaN(p)) peers += p;
  });
  function dot(on, label) {
    return '<span><span style="color:' + (on ? '#00E676' : '#FF1744') + ';">&#9679;</span> ' + label + '</span>';
  }
  el.innerHTML = dot(data.dht !== false, 'DHT') + dot(data.pex !== false, 'PEX') + dot(data.lsd !== false, 'LSD') +
    '<span class="sbSep">|</span><span>seeds: ' + seeds + ' <span style="color:#8000FF;">&#9679;</span> peers: ' + peers + '</span>';
}

let refreshOk = true;
async function refresh() {
  try {
    const res = await api('/api/status');
    const data = await res.json();
    refreshOk = true;
    // The app was updated while this page stayed open: load the new page.
    if (data.appBuild) {
      if (!window.__appBuild) {
        window.__appBuild = data.appBuild;
      } else if (window.__appBuild !== data.appBuild) {
        location.reload();
        return;
      }
    }
    // The Library covers the whole page: do not rebuild the hidden torrent
    // list every second while it is open (that made scrolling stutter).
    if (typeof libraryOpen !== 'undefined' && libraryOpen) return;
    const torrents = data.torrents || [];
    render(torrents);
    updateHdrPause();
    updateStatusBar(data);
    updateFreeSpace(data);
    document.getElementById('statusLine').textContent =
      torrents.length + ' torrent(s) - updated ' + new Date().toLocaleTimeString();

    sampleGlobalSpeed(torrents);

    if (openFilesIndex !== null && openFilesTab === 'swarmhealth') {
      sampleSwarmHealth(torrents, openFilesIndex);
    }

    if (globalStatsOpen) loadGlobalStatistics();
    if (executionLogOpen) loadExecutionLog();
  } catch (e) {
    // Already reported above, or a transient network hiccup - leave the
    // list as it was rather than flashing it empty.
    refreshOk = false;
  }

  refreshFilesPanelProgress();
}

// ---------------------------------------------------------------------
// Feature: modern speed graph (main screen) - same design as the app's
// own SpeedGraphView: rounded dark panel, light grid, two smooth
// gradient-filled lines (teal download / orange upload). The app builds
// its history by sampling getDetailedStatus every second and summing
// each torrent's own speed (extractTotalSpeedsFromStatus/
// speedUnitToKb) - there's no native "speed history" API, so this does
// the exact same thing against /api/status instead.
// ---------------------------------------------------------------------

let downloadSpeedHistory = [];
let uploadSpeedHistory = [];
const maxSpeedHistoryPoints = 30; // matches the app's own history length

function speedUnitToKb(value, unit) {
  switch (unit) {
    case 'B': return value / 1024;
    case 'KB': return value;
    case 'MB': return value * 1024;
    case 'GB': return value * 1024 * 1024;
    case 'TB': return value * 1024 * 1024 * 1024;
    default: return 0;
  }
}

function parseSpeedToKb(speedStr) {
  const match = /([\d.]+)\s*(B|KB|MB|GB|TB)\/s/.exec(speedStr || '');
  if (!match) return 0;
  return speedUnitToKb(parseFloat(match[1]), match[2]);
}

// Exact speed in bytes per second from a text like "500 B/s" or "12.5 KB/s",
// for the title line (so speeds below 1 KB/s still show, like the app).
function parseSpeedToBytes(speedStr) {
  const match = /([\d.]+)\s*(B|KB|MB|GB|TB)\/s/.exec(speedStr || '');
  if (!match) return 0;
  const mult = { B: 1, KB: 1024, MB: 1048576, GB: 1073741824, TB: 1099511627776 };
  return parseFloat(match[1]) * (mult[match[2]] || 0);
}

// Same wording as the app's title bar: "0 B/s", "500 B/s", "12 KB/s", "1.5 MB/s".
function formatTitleSpeed(bytes) {
  const b = Math.max(0, Math.round(bytes));
  if (b <= 0) return '0 B/s';
  if (b < 1024) return b + ' B/s';
  const kb = Math.floor(b / 1024);
  if (kb < 1024) return kb + ' KB/s';
  if (kb < 1024 * 1024) return (kb / 1024).toFixed(1) + ' MB/s';
  if (kb < 1024 * 1024 * 1024) return (kb / 1024 / 1024).toFixed(2) + ' GB/s';
  return (kb / 1024 / 1024 / 1024).toFixed(2) + ' TB/s';
}

function sampleGlobalSpeed(torrents) {
  let totalDown = 0;
  let totalUp = 0;
  let totalDownBytes = 0;
  let totalUpBytes = 0;

  torrents.forEach(function(t) {
    totalDown += parseSpeedToKb(t.downSpeed);
    totalUp += parseSpeedToKb(t.upSpeed);
    totalDownBytes += parseSpeedToBytes(t.downSpeed);
    totalUpBytes += parseSpeedToBytes(t.upSpeed);
  });

  downloadSpeedHistory.push(Math.max(0, Math.round(totalDown)));
  uploadSpeedHistory.push(Math.max(0, Math.round(totalUp)));

  while (downloadSpeedHistory.length > maxSpeedHistoryPoints) downloadSpeedHistory.shift();
  while (uploadSpeedHistory.length > maxSpeedHistoryPoints) uploadSpeedHistory.shift();

  const summaryEl = document.getElementById('speedSummary');
  if (summaryEl) {
    summaryEl.innerHTML =
      '<span style="color:#8BC34A;">[D: ' + formatTitleSpeed(totalDownBytes) + ',</span>' +
      '&nbsp;<span style="color:#42A5F5;">U: ' + formatTitleSpeed(totalUpBytes) + ']</span>';
  }

  speedLiveDown = downloadSpeedHistory[downloadSpeedHistory.length - 1] || 0;
  speedLiveUp = uploadSpeedHistory[uploadSpeedHistory.length - 1] || 0;
  redrawSpeedGraph();
  if (Date.now() - speedHistFetchedAt > 900) fetchSpeedHistory();
}

// ---- Period choice (1 minute ... 24 hours), like the app and qBittorrent ----
const SPEED_PERIODS = [['1 Minute', 60], ['5 Minutes', 300], ['30 Minutes', 1800], ['3 Hours', 10800], ['6 Hours', 21600], ['12 Hours', 43200], ['24 Hours', 86400]];
let speedPeriodSec = 60;
try {
  const savedPeriod = parseInt(localStorage.getItem('speedPeriodSec') || '60', 10);
  if (SPEED_PERIODS.some(function(p) { return p[1] === savedPeriod; })) speedPeriodSec = savedPeriod;
} catch (e) {}
let speedHistDown = null;
let speedHistUp = null;
let speedHistFetchedAt = 0;
let speedHistFetching = false;
let speedLiveDown = 0;
let speedLiveUp = 0;

function redrawSpeedGraph() {
  const d = speedHistDown || downloadSpeedHistory;
  const u = speedHistUp || uploadSpeedHistory;
  drawLineAreaGraph('speedGraphCanvas', d, u, '#8BC34A', '#42A5F5', {
    downNum: speedNumberText(speedLiveDown), downUnit: speedUnitText(speedLiveDown),
    upNum: speedNumberText(speedLiveUp), upUnit: speedUnitText(speedLiveUp)
  });
}

async function fetchSpeedHistory() {
  if (speedHistFetching) return;
  speedHistFetching = true;
  const asked = speedPeriodSec;
  try {
    const res = await api('/api/speed_history?period=' + asked);
    const data = await res.json();
    if (data && data.ok && asked === speedPeriodSec) {
      speedHistDown = data.down;
      speedHistUp = data.up;
      speedHistFetchedAt = Date.now();
      redrawSpeedGraph();
    }
  } catch (e) {
  } finally {
    speedHistFetching = false;
  }
}

function setupPeriodMenu() {
  const btn = document.getElementById('periodBtn');
  const menu = document.getElementById('periodMenu');
  if (!btn || !menu) return;

  function labelFor(sec) {
    for (let i = 0; i < SPEED_PERIODS.length; i++) {
      if (SPEED_PERIODS[i][1] === sec) return SPEED_PERIODS[i][0];
    }
    return '1 Minute';
  }

  function paintButton() {
    btn.innerHTML = labelFor(speedPeriodSec) + ' &#9662;';
  }

  function buildMenu() {
    menu.innerHTML = '';
    SPEED_PERIODS.forEach(function(p) {
      const item = document.createElement('div');
      item.setAttribute('role', 'option');
      item.textContent = p[0];
      const selected = p[1] === speedPeriodSec;
      item.style.cssText = 'cursor:pointer;color:#fff;font-size:18px;padding:13px 18px;' +
        (selected ? 'background:#2F7FD6;font-weight:700;' : '');
      item.addEventListener('click', function(ev) {
        ev.stopPropagation();
        speedPeriodSec = p[1];
        try { localStorage.setItem('speedPeriodSec', String(p[1])); } catch (e) {}
        speedHistDown = null;
        speedHistUp = null;
        speedHistFetchedAt = 0;
        paintButton();
        menu.style.display = 'none';
        redrawSpeedGraph();
        fetchSpeedHistory();
      });
      menu.appendChild(item);
    });
  }

  btn.addEventListener('click', function(ev) {
    ev.stopPropagation();
    if (menu.style.display === 'none') {
      buildMenu();
      menu.style.display = 'block';
      // Same size as the app's list, left edge under the button; the speed
      // graph below it is pushed down while it is open.
      const rowPadLeft = parseFloat(getComputedStyle(menu.parentNode).paddingLeft) || 0;
      menu.style.marginLeft = Math.max(0, btn.offsetLeft - rowPadLeft) + 'px';
    } else {
      menu.style.display = 'none';
    }
  });
  document.addEventListener('click', function() { menu.style.display = 'none'; });
  // Touching or scrolling inside the open menu must not close it.
  menu.addEventListener('click', function(ev) { ev.stopPropagation(); });
  paintButton();
  fetchSpeedHistory();
}
setupPeriodMenu();

// Speeds are KB/s here. Show the unit that fits (steps of 1024), like the app.
function speedNumberText(kb) {
  const v = Math.max(0, kb);
  if (v < 1024) return String(v);
  if (v < 1024 * 1024) return (v / 1024).toFixed(1);
  if (v < 1024 * 1024 * 1024) return (v / 1024 / 1024).toFixed(2);
  return (v / 1024 / 1024 / 1024).toFixed(2);
}
function speedUnitText(kb) {
  const v = Math.max(0, kb);
  if (v < 1024) return 'KB/s';
  if (v < 1024 * 1024) return 'MB/s';
  if (v < 1024 * 1024 * 1024) return 'GB/s';
  return 'TB/s';
}

// Shared drawing routine for both the main speed graph and the per-
// torrent Swarm Health graph - a direct Canvas port of the app's
// SpeedGraphView.onDraw: rounded dark panel (#1C1F26), a light grid
// (#2A2E37), and two gradient-filled lines, the second series drawn
// first so the (usually larger) first series' line/fill sits on top.
function drawLineAreaGraph(canvasId, seriesA, seriesB, colorA, colorB, readout) {
  const canvas = document.getElementById(canvasId);
  if (!canvas) return;

  // Match the canvas's drawing buffer to its displayed CSS size so the
  // graph stays crisp regardless of device pixel density/layout width.
  const displayWidth = canvas.clientWidth || canvas.width;
  const displayHeight = canvas.clientHeight || canvas.height;
  if (canvas.width !== displayWidth) canvas.width = displayWidth;
  if (canvas.height !== displayHeight) canvas.height = displayHeight;

  const ctx = canvas.getContext('2d');
  const w = canvas.width;
  const h = canvas.height;
  if (!ctx || w <= 0 || h <= 0) return;

  ctx.clearRect(0, 0, w, h);

  const cornerRadius = 0;
  ctx.fillStyle = '#2D2D2D';
  roundRectPath(ctx, 0, 0, w, h, cornerRadius);
  ctx.fill();

  // qBittorrent-style dashed grid. With a speed readout, the first
  // horizontal line runs through the middle of the digits and the first two
  // vertical lines through the download and upload "0", so each 0 sits on a
  // grid crossing.
  ctx.strokeStyle = '#585858';
  ctx.lineWidth = 1;
  ctx.setLineDash([5, 4]);

  const READOUT_Y = 0.12;
  const rowTop = readout ? READOUT_Y : 0.06;
  const rowStep = readout ? 0.13 : 0.1175;
  for (let i = 0; i < 7; i++) {
    if (readout && i === 0) continue;   // drawn as four arms around each 0, below
    const y = readout ? h * (rowTop + rowStep * i) : Math.round(h * (rowTop + rowStep * i)) + 0.5;
    ctx.beginPath();
    ctx.moveTo(0, y);
    ctx.lineTo(w, y);
    ctx.stroke();
  }

  let gridX = [];
  let rd = null;
  if (readout) {
    const fs = 15;
    ctx.font = fs + 'px Roboto, "Segoe UI", Arial, sans-serif';
    const gap = ctx.measureText(' ').width;
    // Arrows are drawn as shapes (see below), digit height and 7px wide.
    const arrowD = 7;
    const arrowU = 7;
    const dNumW = ctx.measureText(readout.downNum).width;
    const uNumW = ctx.measureText(readout.upNum).width;
    const dUnitW = ctx.measureText(readout.downUnit).width;
    let downCenter = w * 0.068;
    downCenter = Math.max(downCenter, 8 + arrowD + gap + dNumW / 2);
    const downEnd = downCenter + dNumW / 2 + gap + dUnitW;
    const minUp = downEnd + gap * 1.5 + arrowU + gap + uNumW / 2;
    const upCenter = Math.max(w * (0.068 + 0.155), minUp);
    gridX.push(downCenter);
    for (let gx = upCenter; gx < w; gx += w * 0.155) gridX.push(gx);
    rd = { downCenter: downCenter, upCenter: upCenter, gap: gap, arrowD: arrowD, arrowU: arrowU, dNumW: dNumW, uNumW: uNumW, fs: fs };
  } else {
    for (let i = 0; i < 7; i++) gridX.push(w * (0.068 + 0.155 * i));
  }
  gridX.forEach(function(gx, gi) {
    if (readout && gi < 2) return;      // the two zero columns: drawn as arms below
    const x = readout ? gx : Math.round(gx) + 0.5;
    ctx.beginPath();
    ctx.moveTo(x, 0);
    ctx.lineTo(x, h);
    ctx.stroke();
  });

  // The first horizontal line and the two zero columns are grid lines too,
  // but each is cut open around the middle of its 0: four arms (left, right,
  // up, down) that start ARM_GAP from the centre and run outward, so a dash
  // always touches the 0 and the arms never meet.
  const ARM_GAP = 1.4;
  if (rd) {
    const gy = h * READOUT_Y;
    const midX = (rd.downCenter + rd.upCenter) / 2;
    function gridArm(x1, y1, x2, y2) {
      ctx.beginPath();
      ctx.moveTo(x1, y1);
      ctx.lineTo(x2, y2);
      ctx.stroke();
    }
    gridArm(rd.downCenter + ARM_GAP, gy, midX, gy);
    gridArm(rd.downCenter - ARM_GAP, gy, 0, gy);
    gridArm(rd.upCenter + ARM_GAP, gy, w, gy);
    gridArm(rd.upCenter - ARM_GAP, gy, midX, gy);
    [rd.downCenter, rd.upCenter].forEach(function(cx) {
      gridArm(cx, gy - ARM_GAP, cx, 0);
      gridArm(cx, gy + ARM_GAP, cx, h);
    });
  }
  ctx.setLineDash([]);

  if (seriesA.length >= 2 || seriesB.length >= 2) {
    const maxValue = Math.max(1, ...seriesA, ...seriesB);

    // seriesB (upload / peers) drawn first, seriesA (download / seeds) on top.
    drawGraphSeries(ctx, seriesB, maxValue, w, h, colorB || '#42A5F5');
    drawGraphSeries(ctx, seriesA, maxValue, w, h, colorA || '#8BC34A');
  }

  if (rd) {
    ctx.font = rd.fs + 'px Roboto, "Segoe UI", Arial, sans-serif';
    ctx.textBaseline = 'alphabetic';
    // Real height of a digit, so the middle of the digits sits exactly on
    // the first horizontal grid line.
    const zm = ctx.measureText('0');
    const digitH = zm.actualBoundingBoxAscent || rd.fs * 0.72;
    const lineY = h * READOUT_Y;
    const baseY = lineY + digitH / 2;

    function arrowShape(down, cx, color) {
      const top = lineY - digitH / 2;
      const bot = lineY + digitH / 2;
      const hw = 3.2;
      ctx.strokeStyle = color;
      ctx.lineWidth = 1.3;
      ctx.lineCap = 'round';
      ctx.lineJoin = 'round';
      ctx.beginPath();
      ctx.moveTo(cx, top);
      ctx.lineTo(cx, bot);
      if (down) {
        ctx.moveTo(cx - hw, bot - hw);
        ctx.lineTo(cx, bot);
        ctx.lineTo(cx + hw, bot - hw);
      } else {
        ctx.moveTo(cx - hw, top + hw);
        ctx.lineTo(cx, top);
        ctx.lineTo(cx + hw, top + hw);
      }
      ctx.stroke();
    }

    function block(down, arrowW, num, numW, unit, center, color) {
      ctx.fillStyle = color;
      // Centre the drawn digits (ink), not the advance width, on the crossing.
      const nm = ctx.measureText(num);
      const inkL = nm.actualBoundingBoxLeft || 0;
      const inkR = nm.actualBoundingBoxRight || numW;
      const inkW = inkL + inkR;
      const numLeft = center - (inkR - inkL) / 2;
      arrowShape(down, numLeft - rd.gap - arrowW / 2, color);
      ctx.fillText(num, numLeft, baseY);
      ctx.fillText(unit, numLeft + numW + rd.gap, baseY);
    }
    block(true, rd.arrowD, readout.downNum, rd.dNumW, readout.downUnit, rd.downCenter, '#8BC34A');
    block(false, rd.arrowU, readout.upNum, rd.uNumW, readout.upUnit, rd.upCenter, '#42A5F5');

    // The short inner part of each of the four arms is drawn again on top of
    // the digits, so it shows inside and across the "0" (the long part of the
    // arms is part of the grid and stays behind the text).
    ctx.strokeStyle = '#585858';
    ctx.lineWidth = 1;
    ctx.lineCap = 'butt';
    [rd.downCenter, rd.upCenter].forEach(function(cx) {
      ctx.beginPath();
      ctx.moveTo(cx + ARM_GAP, lineY); ctx.lineTo(cx + ARM_GAP + 5, lineY);
      ctx.moveTo(cx - ARM_GAP, lineY); ctx.lineTo(cx - ARM_GAP - 5, lineY);
      ctx.moveTo(cx, lineY + ARM_GAP); ctx.lineTo(cx, lineY + ARM_GAP + 5);
      ctx.moveTo(cx, lineY - ARM_GAP); ctx.lineTo(cx, lineY - ARM_GAP - 5);
      ctx.stroke();
    });
  }
}

function roundRectPath(ctx, x, y, w, h, r) {
  ctx.beginPath();
  ctx.moveTo(x + r, y);
  ctx.arcTo(x + w, y, x + w, y + h, r);
  ctx.arcTo(x + w, y + h, x, y + h, r);
  ctx.arcTo(x, y + h, x, y, r);
  ctx.arcTo(x, y, x + w, y, r);
  ctx.closePath();
}

function drawGraphSeries(ctx, values, maxValue, w, h, colorHex) {
  if (values.length < 2) return;

  const topPadding = h * 0.12;
  const usableHeight = h - topPadding;
  const stepX = w / Math.max(1, values.length - 1);

  function yFor(value) {
    const ratio = value / maxValue;
    return h - ratio * usableHeight;
  }

  const r = parseInt(colorHex.substr(1, 2), 16);
  const g = parseInt(colorHex.substr(3, 2), 16);
  const b = parseInt(colorHex.substr(5, 2), 16);

  const gradient = ctx.createLinearGradient(0, 0, 0, h);
  gradient.addColorStop(0, 'rgba(' + r + ',' + g + ',' + b + ',0.5)');
  gradient.addColorStop(1, 'rgba(' + r + ',' + g + ',' + b + ',0)');

  ctx.beginPath();
  ctx.moveTo(0, h);
  values.forEach(function(value, index) {
    ctx.lineTo(index * stepX, yFor(value));
  });
  ctx.lineTo((values.length - 1) * stepX, h);
  ctx.closePath();
  ctx.fillStyle = gradient;
  ctx.fill();

  ctx.beginPath();
  ctx.lineJoin = 'round';
  ctx.lineCap = 'round';
  ctx.lineWidth = 3;
  ctx.strokeStyle = colorHex;
  values.forEach(function(value, index) {
    const x = index * stepX;
    const y = yFor(value);
    if (index === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
  });
  ctx.stroke();
}

// Feature: Swarm Health graph (per-torrent Seeds/Peers over the last
// ~30 seconds) - the app's swarm health screen is text-only, so this is
// new, drawn with the exact same style as the speed graph above for a
// consistent look. Sampled from the same /api/status torrents array
// refresh() already has, rather than a separate fetch.
let swarmHealthHistory = { seeds: [], peers: [] };

function sampleSwarmHealth(torrents, torrentIndex) {
  const t = torrents.find(function(x) { return x.index === torrentIndex; });
  const seeds = t ? (parseInt(t.seeds, 10) || 0) : 0;
  const peers = t ? (parseInt(t.peers, 10) || 0) : 0;

  swarmHealthHistory.seeds.push(seeds);
  swarmHealthHistory.peers.push(peers);

  while (swarmHealthHistory.seeds.length > maxSpeedHistoryPoints) swarmHealthHistory.seeds.shift();
  while (swarmHealthHistory.peers.length > maxSpeedHistoryPoints) swarmHealthHistory.peers.shift();

  drawSwarmHealthGraph();
}

function drawSwarmHealthGraph() {
  drawLineAreaGraph('swarmHealthCanvas', swarmHealthHistory.seeds, swarmHealthHistory.peers, '#4CD964', '#4DA3FF');
}

// Keeps the open file browser's per-file percent/progress bars moving
// every second, without touching anything else in that panel - updates
// two elements per row in place rather than calling toggleFiles() again,
// which would re-render the whole panel and cut off a playing video/
// audio element or an open text/image viewer sitting in that row.
async function refreshFilesPanelProgress() {
  if (openFilesIndex === null) return;

  if (openFilesTab === 'swarmhealth') {
    // The seeds/peers sample itself is taken in refresh() (it already
    // has the /api/status torrents array) - this just keeps the text
    // block below the graph current.
    loadTextTab(openFilesIndex, openFilesTab);
    return;
  }

  if (openFilesTab === 'general' || openFilesTab === 'peers' || openFilesTab === 'pieces' ||
      openFilesTab === 'trackers' || openFilesTab === 'webseeds' ||
      openFilesTab === 'statistics' || openFilesTab === 'comment') {
    loadTextTab(openFilesIndex, openFilesTab);
    return;
  }

  try {
    const res = await api('/api/torrent_files?index=' + openFilesIndex);
    const data = await res.json();
    if (openFilesIndex === null || !data.ok || !data.ready) return;

    lastFilesList = data.files || [];

    lastFilesList.forEach(function(f) {
      const rowId = 'frow_' + openFilesIndex + '_' + f.index;
      const percent = Number(f.percent) || 0;

      const textEl = document.getElementById('ptext_' + rowId);
      const barEl = document.getElementById('pbar_' + rowId);

      // One sample per file per tick, shared by whichever tab is showing.
      const info = fileInfoParts(openFilesIndex, f, true);

      if (textEl) textEl.textContent = info.progress;
      if (barEl) barEl.style.width = percent + '%';
      const barTextEl = document.getElementById('pbt_' + rowId);
      if (barTextEl) barTextEl.textContent = fmtPct(percent);

      const availEl = document.getElementById('pavail_' + rowId);
      if (availEl) availEl.textContent = info.swarm;

      // Priority tab's own Seeds/Peers text, if that tab happens to be
      // open right now - checkboxes are never touched here, only this
      // text, so an in-progress selection the user hasn't applied yet
      // is never disturbed by this 1-second poll.
      const swarmEl = document.getElementById('pswarm_' + rowId);
      if (swarmEl) swarmEl.textContent = info.progress + '\n' + info.swarm;
    });
  } catch (e) {
    // Transient hiccup - leave the panel as it was, same as the main list.
  }
}

// Feature: multi-select ("Select Torrents" mode) - same idea as the
// app's own selectMode/selectedTorrents: a checkbox per card while the
// mode is on, and a row of batch buttons (Force Recheck/Reannounce/
// Pause/Resume/Remove Selected) that loop the same single-torrent
// calls the app itself loops over selectedTorrents.
let selectMode = false;
let selectedTorrents = new Set();
let lastTorrents = [];

// Feature: search/filter/sort the torrents already in TorrentOr - same
// idea as the app's own activeFilter/searchQuery/sortMode, applied here
// against the same fields the cards are built from (state/percent/name/
// addedTimestamp), mirroring torrentMatchesFilter()/sortTorrentLines().
let activeFilter = 'All';
let torrentSearchQuery = '';
let sortMode = 'None';

// The active filter's name is shown in [brackets], like in the app.
function updateFilterLabels() {
  document.querySelectorAll('[data-filter]').forEach(function(btn) {
    const name = btn.dataset.filter;
    const on = (name === activeFilter);
    const svg = btn.querySelector('svg');
    if (!svg) return;
    while (svg.nextSibling) btn.removeChild(svg.nextSibling);
    if (on) {
      const l = document.createElement('span');
      l.className = 'fbr';
      l.textContent = '[';
      const r = document.createElement('span');
      r.className = 'fbr';
      r.textContent = ']';
      btn.appendChild(l);
      btn.appendChild(document.createTextNode(name));
      btn.appendChild(r);
    } else {
      btn.appendChild(document.createTextNode(name));
    }
  });
}

function setActiveFilter(filter) {
  activeFilter = filter;
  document.querySelectorAll('[data-filter]').forEach(function(btn) {
    btn.style.outline = (btn.dataset.filter === filter) ? '2px solid #4FD1C5' : 'none';
  });
  updateFilterLabels();
  render(lastTorrents);
  if (typeof renderDirectCards === 'function') renderDirectCards();
}
updateFilterLabels();

// Mirrors torrentMatchesFilter(line): text search first, then status.
function torrentMatchesFilter(t) {
  const query = torrentSearchQuery.trim().toLowerCase();
  if (query && t.name.toLowerCase().indexOf(query) === -1) return false;

  if (!trackerMatches(t)) return false;

  const state = (t.state || '').toLowerCase();
  const percent = t.percent || 0;

  switch (activeFilter) {
    case 'Downloading': return state.indexOf('downloading') !== -1;
    case 'Seeding': return state.indexOf('seeding') !== -1;
    case 'Paused': return state.indexOf('paused') !== -1 || state.indexOf('missing files') !== -1;
    case 'Stalled': return state.indexOf('stalled') !== -1;
    case 'Completed': return percent >= 100 || state.indexOf('seeding') !== -1;
    case 'Direct': return false;
    default: return true;
  }
}

// Mirrors sortTorrentLines(): sorts a copy, never mutates t.index, so
// every action button still targets the real native index regardless
// of on-screen order. JS's Array.sort is stable in all current engines,
// same guarantee the app gets from Kotlin's sortedBy/sortedByDescending.
function sortTorrents(torrents) {
  const list = torrents.slice();

  function byName(a, b) { return a.name.toLowerCase().localeCompare(b.name.toLowerCase()); }
  function bySize(a, b) { return (a.totalBytes || 0) - (b.totalBytes || 0); }
  function byAdded(a, b) { return (a.addedTimestamp || 0) - (b.addedTimestamp || 0); }
  function byProgress(a, b) { return (a.percent || 0) - (b.percent || 0); }
  function byStatus(a, b) { return (a.state || '').toLowerCase().localeCompare((b.state || '').toLowerCase()); }

  switch (sortMode) {
    case 'Queue Order': return list.sort(function(a, b) { return (a.queuePos === undefined ? 1000000 : a.queuePos) - (b.queuePos === undefined ? 1000000 : b.queuePos); });
    case 'Name (A-Z)': return list.sort(byName);
    case 'Name (Z-A)': return list.sort(function(a, b) { return byName(b, a); });
    case 'Size (Largest First)': return list.sort(function(a, b) { return bySize(b, a); });
    case 'Size (Smallest First)': return list.sort(bySize);
    case 'Date Added (Newest First)': return list.sort(function(a, b) { return byAdded(b, a); });
    case 'Date Added (Oldest First)': return list.sort(byAdded);
    case 'Progress (Highest First)': return list.sort(function(a, b) { return byProgress(b, a); });
    case 'Progress (Lowest First)': return list.sort(byProgress);
    case 'Status (A-Z)': return list.sort(byStatus);
    case 'Status (Z-A)': return list.sort(function(a, b) { return byStatus(b, a); });
    default: return list;
  }
}

document.getElementById('torrentSearchInput').addEventListener('input', function(e) {
  torrentSearchQuery = e.target.value;
  render(lastTorrents);
});
document.getElementById('clearTorrentSearchBtn').addEventListener('click', function() {
  torrentSearchQuery = '';
  document.getElementById('torrentSearchInput').value = '';
  render(lastTorrents);
});
document.getElementById('sortModeSelect').addEventListener('change', function(e) {
  sortMode = e.target.value;
  render(lastTorrents);
  if (typeof renderDirectCards === 'function') renderDirectCards();
});

// ---- Tracker Host sidebar (same behaviour as the app's tracker panel) ----
let trackerInfo = {};          // native index -> {h:[hosts], e, w}
let trackerFilter = null;      // null | '#trackerless' | '#error' | '#warning' | host
try { trackerFilter = localStorage.getItem('tracker_filter') || null; } catch (e) {}
let trkOpen = false;
let trkLastFetch = 0;
let trkFetching = false;

function trackerMatches(t) {
  if (!trackerFilter) return true;
  const info = trackerInfo[t.index];
  if (!info) return false;
  if (trackerFilter === '#trackerless') return info.h.length === 0;
  if (trackerFilter === '#error') return !!info.e;
  if (trackerFilter === '#warning') return !!info.w;
  return info.h.indexOf(trackerFilter) !== -1;
}

// Website icon on top of a fallback picture. The icon is fetched by the app
// (saved on the phone); if the site has none the image is removed and the
// fallback stays.
const siteOk = {};
function siteIcon(host, size, fallback) {
  if (!host || String(host).indexOf('.') < 0) return fallback;
  const ok = siteOk[host] ? ' ok' : '';
  return '<span class="siteIco" style="width:' + size + 'px;height:' + size + 'px;">' + fallback +
    '<img class="siteImg' + ok + '" data-host="' + escapeHtml(host) + '" alt="" src="/api/siteicon?host=' + encodeURIComponent(host) + '"></span>';
}
document.addEventListener('load', function(e) {
  const t = e.target;
  if (t && t.classList && t.classList.contains('siteImg')) {
    t.classList.add('ok');
    siteOk[t.getAttribute('data-host')] = true;
  }
}, true);
document.addEventListener('error', function(e) {
  const t = e.target;
  if (t && t.classList && t.classList.contains('siteImg')) t.remove();
}, true);
function rssHostOf(url) {
  const m = /^[a-z][a-z0-9+.-]*:\/\/(?:[^\/@]*@)?([^\/:?#]+)/i.exec(String(url || '').trim());
  return m ? m[1].toLowerCase() : '';
}

function trkPin(color) {
  return '<svg width="18" height="18" viewBox="0 0 24 24"><path fill="' + color + '" d="M12 2a7 7 0 0 0-7 7c0 5 7 13 7 13s7-8 7-13a7 7 0 0 0-7-7zm0 9.5A2.5 2.5 0 1 1 12 6.500a2.5 2.5 0 0 1 0 5z"/></svg>';
}

function setTrackerFilter(f) {
  trackerFilter = f;
  try {
    if (f) localStorage.setItem('tracker_filter', f); else localStorage.removeItem('tracker_filter');
  } catch (e) {}
  document.getElementById('trkBtn').classList.toggle('on', !!f);
  renderTrackerPanel();
  render(lastTorrents);
}

function renderTrackerPanel() {
  const counts = { all: 0, none: 0, err: 0, warn: 0 };
  const hosts = {};
  lastTorrents.forEach(function(t) {
    counts.all++;
    const info = trackerInfo[t.index];
    if (!info) return;
    if (info.h.length === 0) counts.none++;
    if (info.e) counts.err++;
    if (info.w) counts.warn++;
    info.h.forEach(function(h) { hosts[h] = (hosts[h] || 0) + 1; });
  });
  if (trackerFilter && trackerFilter.charAt(0) !== '#' && !hosts[trackerFilter] && Object.keys(trackerInfo).length > 0) {
    trackerFilter = null;
    try { localStorage.removeItem('tracker_filter'); } catch (e) {}
    document.getElementById('trkBtn').classList.remove('on');
    render(lastTorrents);
  }
  function row(key, color, label, n, iconHost) {
    const sel = (trackerFilter === key) || (key === null && !trackerFilter);
    return '<div class="trkRow' + (sel ? ' sel' : '') + '" data-key="' + (key === null ? '' : escapeHtml(key)) + '">' +
      (iconHost ? siteIcon(iconHost, 22, trkPin(color)) : trkPin(color)) + '<span class="nm">' + escapeHtml(label) + '</span><span class="ct">(' + n + ')</span></div>';
  }
  let html = row(null, '#CFD8DC', 'All', counts.all) +
    row('#trackerless', '#78909C', 'Trackerless', counts.none) +
    row('#error', '#EF5350', 'Tracker error', counts.err) +
    row('#warning', '#FFA726', 'Warning', counts.warn);
  Object.keys(hosts).sort().forEach(function(h) { html += row(h, '#42A5F5', h, hosts[h], h); });
  document.getElementById('trkRows').innerHTML = html;
}

async function fetchTrackerHosts() {
  if (trkFetching) return;
  trkFetching = true;
  try {
    const r = await fetch('/api/tracker_hosts');
    const j = await r.json();
    if (j && j.ok) {
      const m = {};
      j.items.forEach(function(it) { m[it.i] = { h: it.h, e: it.e, w: it.w }; });
      trackerInfo = m;
      trkLastFetch = Date.now();
      renderTrackerPanel();
      if (trackerFilter) render(lastTorrents);
    }
  } catch (e) {}
  trkFetching = false;
}

function openTrackerPanel(open) {
  trkOpen = open;
  document.getElementById('trkPanel').classList.toggle('open', open);
  document.getElementById('trkScrim').style.display = open ? 'block' : 'none';
  if (open) { renderTrackerPanel(); fetchTrackerHosts(); }
}

document.getElementById('trkBtn').addEventListener('click', function() { openTrackerPanel(!trkOpen); });
document.getElementById('trkBtnWrap').addEventListener('click', function(e) { if (e.target && e.target.id === 'trkBtn') return; openTrackerPanel(!trkOpen); });
document.getElementById('trkScrim').addEventListener('click', function() { openTrackerPanel(false); });
document.getElementById('trkRows').addEventListener('click', function(ev) {
  let el = ev.target;
  while (el && !(el.classList && el.classList.contains('trkRow'))) el = el.parentNode;
  if (!el) return;
  const key = el.getAttribute('data-key');
  setTrackerFilter(key ? key : null);
  openTrackerPanel(false);
  const listEl = document.getElementById('list');
  if (listEl && listEl.scrollIntoView) listEl.scrollIntoView({ block: 'start', behavior: 'smooth' });
});
// swipe in from the left edge
(function() {
  let sx = null, sy = 0;
  document.addEventListener('touchstart', function(e) {
    const t = e.touches[0];
    sx = (t.clientX < 24) ? t.clientX : null; sy = t.clientY;
  }, { passive: true });
  document.addEventListener('touchend', function(e) {
    if (sx === null) return;
    const t = e.changedTouches[0];
    if (t.clientX - sx > 60 && Math.abs(t.clientY - sy) < 50) openTrackerPanel(true);
    sx = null;
  }, { passive: true });
})();
document.getElementById('trkBtn').classList.toggle('on', !!trackerFilter);
setInterval(function() {
  if (Date.now() - trkLastFetch > (trkOpen ? 900 : 20000)) fetchTrackerHosts();
}, 1000);
fetchTrackerHosts();

function syncMainSelButtons() {
  document.querySelectorAll('.mainSelBtn').forEach(function(b) { b.disabled = !selectMode; });
}

function render(torrents) {
  lastTorrents = torrents;
  syncMainSelButtons();
  // Don't rebuild the cards in the middle of a long-press, or the touch
  // events would be lost with the old card (see enterSelectModeWith below).
  if (longPressActive) return;
  const list = document.getElementById('list');
  const visible = sortTorrents(torrents.filter(torrentMatchesFilter));

  if (torrents.length === 0) {
    list.innerHTML = '<div class="empty">No torrents yet</div>';
    return;
  }
  if (visible.length === 0) {
    list.innerHTML = '<div class="empty">No torrents match the current filter/search</div>';
    return;
  }

  list.innerHTML = visible.map(function(t) {
    const checkbox = selectMode
      ? '<label class="meta"><input type="checkbox" class="selectCheck" data-index="' + t.index + '"' +
          (selectedTorrents.has(t.index) ? ' checked' : '') +
          ' onchange="toggleTorrentSelected(' + t.index + ', this.checked)"> Select</label>'
      : '';

    const stLow = String(t.state || '').toLowerCase();
    const isMissing = stLow.indexOf('missing files') === 0;
    const isStalled = stLow.indexOf('stalled') === 0;
    const dangerIcon = isMissing
      ? '<span style="display:inline-block;width:16px;height:16px;border-radius:50%;background:#E53935;color:#fff;font-size:12px;font-weight:bold;text-align:center;line-height:16px;margin-right:6px;vertical-align:middle;">!</span>'
      : '';
    const stateHtml = isMissing
      ? '<span style="color:#FF5252;font-weight:bold;">' + escapeHtml(t.state) + '</span>'
      : '<span style="color:#FFC107;font-weight:bold;">' + escapeHtml(t.state) + '</span>';
    const missingHint = isMissing
      ? '<div class="meta" style="color:#FFC107;">Files were deleted or moved. Try Force Recheck.</div>'
      : '';

    return '<div class="card" data-tindex="' + t.index + '">' +
      checkbox +
      '<div class="name">' + dangerIcon + escapeHtml(t.name) + '</div>' +
      '<div class="meta">' + stateHtml + ' &middot; ' + fmtPct(t.percent) + ' &middot; &darr; ' +
        escapeHtml(t.downSpeed) + ' &middot; &uarr; ' + escapeHtml(t.upSpeed) + ' &middot; ' + escapeHtml(t.size) + '</div>' +
      '<div class="meta">Seeds ' + escapeHtml(t.seeds) + ' &middot; Peers ' + escapeHtml(t.peers) +
        ' &middot; ' + escapeHtml(t.eta) + '</div>' +
      missingHint +
      '<div class="bar"><div class="fill" style="width:' + (Number(t.percent) >= 100 ? 0 : t.percent) + '%"></div><span class="barText">' + fmtPct(t.percent) + '</span></div>' +
      '<div class="actions">' +
        '<button onclick="doAction(\'pause\', ' + t.index + ')">' + iconSvg('pause') + 'Pause</button>' +
        '<button onclick="doAction(\'resume\', ' + t.index + ')">' + iconSvg('play') + 'Resume</button>' +
        '<button class="secondary" onclick="toggleFiles(' + t.index + ')">' + iconSvg('files') + 'Files</button>' +
        '<button class="secondary" onclick="streamTorrent(' + t.index + ')">' + iconSvg('stream') + 'Stream</button>' +
        // Feature: Force Recheck / Force Reannounce right on this card,
        // matching the app's own main torrent card - reuses the exact
        // same server endpoints (/api/force_recheck/<index> and
        // /api/force_reannounce/<index>) the bulk "Select Torrents"
        // actions already call, just for this one torrent's index
        // instead of looping over a selected set.
        '<button class="secondary" onclick="doAction(\'force_recheck\', ' + t.index + ')">' + iconSvg('recheck') + 'Force Recheck</button>' +
        '<button class="secondary" onclick="doAction(\'force_reannounce\', ' + t.index + ')">' + iconSvg('reannounce') + 'Force Reannounce</button>' +
        '<button class="danger" onclick="doRemove(' + t.index + ', false)">' + iconSvg('trashred') + 'Remove</button>' +
        '<button class="danger" onclick="doRemove(' + t.index + ', true)">' + iconSvg('trashred') + 'Remove + Files</button>' +
      '</div>' +
      '<div class="meta" style="display:flex;justify-content:space-between;gap:8px;margin-top:10px;font-size:12.5px;white-space:nowrap;">' +
        '<span><b style="color:#FFC107;">Share ratio: </b><b style="color:#FFFFFF;">' + escapeHtml(t.ratio || '--') + '</b></span>' +
        '<span><b style="color:#FFC107;">Size: </b><b style="color:#FFFFFF;">' + escapeHtml(t.totalSizeText || '--') + '</b></span>' +
        '<span><b style="color:#FFC107;">Uploaded: </b><b style="color:#FFFFFF;">' + escapeHtml(t.uploaded || '--') + '</b></span>' +
      '</div>' +
    '</div>';
  }).join('');
}

async function doAction(action, index) {
  await api('/api/' + action + '/' + index, { method: 'POST' });
  refresh();
}

async function doRemove(index, deleteFiles) {
  const message = deleteFiles
    ? 'Remove this torrent AND delete its downloaded files?'
    : 'Remove this torrent? Downloaded files are kept.';
  if (!confirm(message)) return;
  await api('/api/remove/' + index + (deleteFiles ? '?files=1' : ''), { method: 'POST' });
  refresh();
}

function toggleTorrentSelected(index, checked) {
  if (checked) selectedTorrents.add(index); else selectedTorrents.delete(index);
  const cnt = document.getElementById('selCount');
  if (cnt) cnt.textContent = (selectedTorrents.size + dSelected.size) + ' selected';
}

// Feature: Select All / Select None, same as the app's own Select All /
// Select None buttons. "Select All" only selects torrents actually
// visible under the active filter/search right now - same list render()
// builds cards from - not every torrent in the app.
function selectAllVisibleTorrents() {
  if (!selectMode) return;

  const visible = sortTorrents(lastTorrents.filter(torrentMatchesFilter));
  selectedTorrents = new Set(visible.map(function(t) { return t.index; }));
  dSelected = new Set(dSortList(dRows.filter(directVisible)).map(function(r) { return r.id; }));
  render(lastTorrents);
  renderDirectCards();
}

function selectNoneTorrents() {
  if (!selectMode) return;

  selectedTorrents.clear();
  dSelected.clear();
  render(lastTorrents);
  renderDirectCards();
}

// Long-press a torrent card to start selecting (the Select Torrents
// button does the same without a torrent ticked). The selection bar
// stays pinned at the top of the page while scrolling.
var longPressActive = false;
var longPressTimer = null;
var pressStartTime = 0;

function enterSelectModeWith(index) {
  selectMode = true;
  selectedTorrents = new Set([index]);
  dSelected = new Set();
  setBtnLabel(document.getElementById('selectModeBtn'), 'select', 'Exit Select Mode');
  document.getElementById('selectActionsRow').style.display = 'flex';
  render(lastTorrents);
  renderDirectCards();
}

(function() {
  const listEl = document.getElementById('list');

  function cancelPress() {
    longPressActive = false;
    if (longPressTimer) { clearTimeout(longPressTimer); longPressTimer = null; }
  }

  listEl.addEventListener('touchstart', function(e) {
    pressStartTime = Date.now();
    if (selectMode) return;
    if (e.target.closest('button, a, input, video, audio')) return;
    const card = e.target.closest('.card[data-tindex]');
    if (!card) return;

    const index = Number(card.dataset.tindex);
    longPressActive = true;
    longPressTimer = setTimeout(function() {
      longPressTimer = null;
      longPressActive = false;
      enterSelectModeWith(index);
    }, 420);
  }, { passive: true });

  ['touchend', 'touchmove', 'touchcancel'].forEach(function(ev) {
    listEl.addEventListener(ev, cancelPress, { passive: true });
  });

  // Tapping the card itself (not a button, link or the select box) opens
  // that torrent's panel, the same one the Files button opens.
  listEl.addEventListener('click', function(e) {
    if (selectMode) {
      // Selecting: a tap anywhere on the card ticks or unticks it.
      if (e.target.closest('button, a, input, label, video, audio, select, textarea')) return;
      const selTxt = window.getSelection ? String(window.getSelection()) : '';
      if (selTxt) return;
      const selCard = e.target.closest('.card[data-tindex]');
      if (!selCard) return;
      const selBox = selCard.querySelector('.selectCheck');
      if (selBox) {
        selBox.checked = !selBox.checked;
        toggleTorrentSelected(Number(selCard.dataset.tindex), selBox.checked);
      }
      return;
    }
    if (e.target.closest('button, a, input, label, video, audio, select, textarea')) return;
    const sel = window.getSelection ? String(window.getSelection()) : '';
    if (sel) return;
    const card = e.target.closest('.card[data-tindex]');
    if (!card) return;
    // A press held longer than a quick tap that did not become a long-press
    // (released just before the timer) must not open the torrent.
    const held = pressStartTime ? (Date.now() - pressStartTime) : 0;
    pressStartTime = 0;
    // Held longer than a quick tap: that was meant as a long-press, so start
    // selecting instead of doing nothing (or opening the torrent).
    if (held > 380) { enterSelectModeWith(Number(card.dataset.tindex)); return; }
    toggleFiles(Number(card.dataset.tindex));
  });
})();

// Selection bar: Cancel, live count and the "more actions" menu.
(function() {
  const more = document.getElementById('selMoreBtn');
  const menu = document.getElementById('selMoreMenu');
  const moveMenu = document.getElementById('selMoveMenu');
  const moveBtn = document.getElementById('selMoveBtn');
  function closeMenu() { menu.style.display = 'none'; moveMenu.style.display = 'none'; }
  more.addEventListener('click', function(e) {
    e.stopPropagation();
    moveMenu.style.display = 'none';
    // "Share All Links" only when torrents and direct downloads are both ticked.
    document.getElementById('selShareAllBtn').style.display = (selectedTorrents.size > 0 && dSelected.size > 0) ? 'flex' : 'none';
    menu.style.display = (menu.style.display === 'flex') ? 'none' : 'flex';
  });
  // "Move" opens a second small menu right under the main one.
  moveBtn.addEventListener('click', function(e) {
    e.stopPropagation();
    if (moveMenu.style.display === 'flex') { moveMenu.style.display = 'none'; return; }
    moveMenu.style.display = 'flex';
    // Under the main menu when it fits above the footer strip; otherwise it
    // opens over the main menu (it is shorter, so it never sticks out).
    const fits = menu.getBoundingClientRect().bottom + 6 + moveMenu.offsetHeight <= window.innerHeight - 56;
    moveMenu.style.top = fits ? (menu.offsetTop + menu.offsetHeight + 6) + 'px' : menu.offsetTop + 'px';
  });
  menu.addEventListener('click', function() { closeMenu(); });
  moveMenu.addEventListener('click', function() { closeMenu(); });
  document.addEventListener('click', function(e) {
    if (menu.style.display === 'flex' && !menu.contains(e.target) && !moveMenu.contains(e.target)) closeMenu();
  });
  document.getElementById('selCancelBtn').addEventListener('click', function() {
    closeMenu();
    if (selectMode) document.getElementById('selectModeBtn').click();
  });
  setInterval(function() {
    if (!selectMode) { closeMenu(); return; }
    document.getElementById('selCount').textContent = (selectedTorrents.size + dSelected.size) + ' selected';
  }, 200);
})();

// Leaving select mode hides the blue selection bar, which makes the page
// shorter; the browser then scrolls the page up to fit and the view jumps
// by about the height of the bar. Run the change, then hold the page at its
// old height (and scroll position) until the user scrolls up far enough that
// the shorter page fits.
function keepScrollWhile(change) {
  const y = window.scrollY;
  const before = document.documentElement.scrollHeight;
  change();
  const after = document.documentElement.scrollHeight;
  if (after < before) {
    document.body.style.minHeight = before + 'px';
    window.scrollTo(0, y);
    const onScroll = function() {
      if (window.scrollY + window.innerHeight <= after) {
        document.body.style.minHeight = '';
        window.removeEventListener('scroll', onScroll);
      }
    };
    window.addEventListener('scroll', onScroll, { passive: true });
  }
}

document.getElementById('selectModeBtn').addEventListener('click', function() {
  const apply = function() {
    selectMode = !selectMode;
    selectedTorrents.clear();
    dSelected.clear();
    setBtnLabel(document.getElementById('selectModeBtn'), 'select', selectMode ? 'Exit Select Mode' : 'Select Torrents');
    document.getElementById('selectActionsRow').style.display = selectMode ? 'flex' : 'none';
    render(lastTorrents);
    renderDirectCards();
  };
  if (selectMode) keepScrollWhile(apply); else apply();
});

// Force Recheck / Force Reannounce / Pause / Resume Selected - same
// sequential loop over the selected indexes (ascending order; unlike
// Remove, none of these change the list, so order doesn't matter) the
// app itself does, just calling the Web UI's own single-torrent
// endpoints instead of the native functions directly.
// Move to Top / Up / Down / To Bottom for the selected torrents - the
// server keeps the order (shared with the app) and "Queue Order" sort
// shows it, so switch to that sort if another one is active.
async function queueMove(dir) {
  if (dSelected.size > 0) await dQueueMove(dir);
  if (selectedTorrents.size === 0) { if (dSelected.size === 0) alert('No torrents selected'); return; }

  const visible = sortTorrents(lastTorrents.filter(torrentMatchesFilter)).map(function(t) { return t.index; });

  try {
    await api('/api/queue_move', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        dir: dir,
        selected: Array.from(selectedTorrents).join(','),
        visible: visible.join(',')
      })
    });
  } catch (e) {}

  if (sortMode !== 'Queue Order') {
    sortMode = 'Queue Order';
    document.getElementById('sortModeSelect').value = 'Queue Order';
  }

  refresh();
}

async function batchAction(kind) {
  const dSel = (kind === 'pause' || kind === 'resume') ? dSelectedRows() : [];
  if (selectedTorrents.size === 0 && dSel.length === 0) { alert('No torrents selected'); return; }

  const endpoints = {
    recheck: '/api/force_recheck/',
    reannounce: '/api/force_reannounce/',
    pause: '/api/pause/',
    resume: '/api/resume/'
  };
  const endpoint = endpoints[kind];
  if (!endpoint) return;

  const indexes = Array.from(selectedTorrents).sort(function(a, b) { return a - b; });

  for (const r of dSel) await dRowAct(r, kind);
  for (const index of indexes) {
    try { await api(endpoint + index, { method: 'POST' }); } catch (e) {}
  }

  selectedTorrents.clear();
  dSelected.clear();
  selectMode = false;
  setBtnLabel(document.getElementById('selectModeBtn'), 'select', 'Select Torrents');
  document.getElementById('selectActionsRow').style.display = 'none';
  refresh();
  directRefresh();
}

// Remove Selected - same "Cancel / Remove Torrent Only / Remove +
// Files" choice as the app's AlertDialog, and the same descending-
// index removal order the app uses (sortedDescending), since removing
// a lower index first would shift every index above it still waiting
// to be removed in this same loop.
async function batchRemove(deleteFiles) {
  const dSel = dSelectedRows();
  if (selectedTorrents.size === 0 && dSel.length === 0) { alert('No torrents selected'); return; }

  const count = selectedTorrents.size + dSel.length;
  const noun = dSel.length > 0 ? 'item(s)' : 'torrent(s)';
  const message = deleteFiles
    ? 'Remove ' + count + ' selected ' + noun + ' AND delete their downloaded files?'
    : 'Remove ' + count + ' selected ' + noun + '? Downloaded files are kept.';
  if (!confirm(message)) return;

  for (const r of dSel) await dRowAct(r, 'delete', deleteFiles);

  const indexes = Array.from(selectedTorrents).sort(function(a, b) { return b - a; });

  for (const index of indexes) {
    try {
      await api('/api/remove/' + index + (deleteFiles ? '?files=1' : ''), { method: 'POST' });
    } catch (e) {}
  }

  selectedTorrents.clear();
  dSelected.clear();
  selectMode = false;
  setBtnLabel(document.getElementById('selectModeBtn'), 'select', 'Select Torrents');
  document.getElementById('selectActionsRow').style.display = 'none';
  refresh();
  directRefresh();
}

// Each of Global Statistics/Execution Log/Online Search/Save Folder/RSS
// Feeds is now a full-screen overlay (see .overlayPanel), so opening
// one closes any other that's already open first - otherwise two could
// end up stacked with no way to see or close the one underneath.
function closeAllFeaturePanels() {
  closeGlobalStats();
  closeStorage();
  closePortFwd();
  closeExecutionLog();
  closeOnlineSearch();
  closeNotifications();
  closeBackup();
  closeSaveFolder();
  closeRss();
  closeLibrary();
  if (typeof closeDirectPanels === 'function') closeDirectPanels();

  // Also close the torrent Files/details overlay, same reason - it is
  // itself a full-screen overlay (see .overlayPanel) that would
  // otherwise sit stacked underneath whichever of the above opens next.
  // The file-selection (Add) overlay is left alone here: it is an
  // active add-in-progress the user may not want silently cancelled,
  // and opening a feature panel over it, while unusual, does not
  // corrupt anything.
  if (openFilesIndex !== null) {
    openFilesIndex = null;
    const panel = document.getElementById('filesPanel');
    panel.style.display = 'none';
    panel.innerHTML = '';
    notePanelsMaybeClosed();
  }
}

// Feature: "Global Statistics" panel - same all-time upload/download/
// share ratio text as the app's own Statistics screen, refreshed every
// second alongside everything else while the panel is open.
let globalStatsOpen = false;

document.getElementById('globalStatsBtn').addEventListener('click', function() {
  if (globalStatsOpen) closeGlobalStats(); else openGlobalStats();
});

function openGlobalStats() {
  closeAllFeaturePanels();
  globalStatsOpen = true;
  document.getElementById('globalStatsPanel').style.display = 'block';
  loadGlobalStatistics();
}

function closeGlobalStats() {
  globalStatsOpen = false;
  document.getElementById('globalStatsPanel').style.display = 'none';
}

// Same text as before, with an icon in front of each All-time line.
function renderGlobalStats(el, text) {
  const icons = { 'All-time upload': 'upload', 'All-time download': 'download', 'All-time share ratio': 'ratio' };
  const html = String(text).split('\n').map(function(line) {
    let ic = '';
    Object.keys(icons).forEach(function(k) {
      if (line.indexOf(k) === 0) ic = '<span class="nIco" style="margin-left:0">' + iconSvg(icons[k]) + '</span>';
    });
    return ic + escapeHtml(line);
  }).join('\n');
  el.innerHTML = html;
}

async function loadGlobalStatistics() {
  if (!globalStatsOpen) return;
  try {
    const res = await api('/api/global_statistics');
    const data = await res.json();
    const el = document.getElementById('globalStatsText');
    if (el) renderGlobalStats(el, (data.ok ? data.text : 'Could not load statistics') || 'No statistics yet');
  } catch (e) {
    const el = document.getElementById('globalStatsText');
    if (el) el.textContent = 'Could not load statistics';
  }
}

// ---------------------------------------------------------------------
// Feature: "Storage Space" panel - same text as the app's own Storage
// Space screen (Save Path, Free/Used/Total Space, Used %, threshold), with
// the Free Space figure and the warning line in red (#FF5252, same red as
// the app) whenever free space is below the Low Space Warning Threshold.
// Refreshed every 3 seconds while open, same as the app.
let portFwdOpen = false;
let portFwdTimer = null;

document.getElementById('portFwdBtn').addEventListener('click', function() {
  if (portFwdOpen) closePortFwd(); else openPortFwd();
});

function openPortFwd() {
  closeAllFeaturePanels();
  portFwdOpen = true;
  document.getElementById('portFwdPanel').style.display = 'block';
  document.getElementById('portFwdIcon').src = AUTO_REFRESH_ICON;
  loadPortFwd();
  if (portFwdTimer) clearInterval(portFwdTimer);
  portFwdTimer = setInterval(function() { loadPortFwd(true); }, 1000);
}

function closePortFwd() {
  portFwdOpen = false;
  if (portFwdTimer) { clearInterval(portFwdTimer); portFwdTimer = null; }
  document.getElementById('portFwdPanel').style.display = 'none';
}

async function loadPortFwd(silent) {
  const el = document.getElementById('portFwdInfo');
  if (!el) return;
  if (!silent) el.innerHTML = '<span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div>';
  try {
    const res = await api('/api/port_forwarding');
    const data = await res.json();
    if (!portFwdOpen) return;
    el.textContent = (data.ok ? data.text : 'Could not load port forwarding status') || 'Could not load port forwarding status';
  } catch (e) {
    el.textContent = 'Could not load port forwarding status';
  }
}

let storageOpen = false;
let storageTimer = null;
let storageThresholdLoaded = false;

document.getElementById('storageBtn').addEventListener('click', function() {
  if (storageOpen) closeStorage(); else openStorage();
});

function openStorage() {
  closeAllFeaturePanels();
  storageOpen = true;
  storageThresholdLoaded = false;
  document.getElementById('storagePanel').style.display = 'block';
  loadStorage();
  if (storageTimer) clearInterval(storageTimer);
  storageTimer = setInterval(loadStorage, 1000);
}

function closeStorage() {
  storageOpen = false;
  if (storageTimer) { clearInterval(storageTimer); storageTimer = null; }
  document.getElementById('storagePanel').style.display = 'none';
}

const AUTO_REFRESH_ICON = 'data:image/png;base64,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';

async function loadStorage() {
  if (!storageOpen) return;
  const el = document.getElementById('storageInfo');
  try {
    const res = await api('/api/storage_space');
    const data = await res.json();
    if (!storageOpen) return;

    if (!data.ok) {
      el.textContent = 'Could not read storage space\n\n' + (data.path || '');
      return;
    }

    const red = function(text) {
      return '<span style="color:#FF5252;">' + escapeHtml(text) + '</span>';
    };

    let html = 'Save Path:\n' + escapeHtml(data.path) + '\n\n' +
      'Free Space: ' + (data.low ? red(data.free) : escapeHtml(data.free)) + '\n' +
      'Used Space: ' + escapeHtml(data.used) + '\n' +
      'Total Space: ' + escapeHtml(data.total) + '\n' +
      'Used: ' + escapeHtml(data.usedPercent) + '%\n' +
      'Low Space Warning Threshold: ' + escapeHtml(data.thresholdMb) + ' MB';

    if (data.low) {
      html += '\n' + red('\u26A0 LOW SPACE WARNING - free space is below the ' + data.thresholdMb + ' MB threshold');
    }

    html += '\n\n<span style="color:#4FD1C5;"><img src="' + AUTO_REFRESH_ICON + '" style="width:30px;height:30px;vertical-align:middle;margin-right:8px;">Auto-refresh: Every 1 second</span>';
    el.innerHTML = html;

    // Fill the threshold box once per opening, never on later refreshes,
    // so a number being typed isn't overwritten every 3 seconds.
    if (!storageThresholdLoaded) {
      document.getElementById('storageThresholdInput').value = data.thresholdMb;
      storageThresholdLoaded = true;
    }
  } catch (e) {
    el.textContent = 'Could not read storage space';
  }
}

async function applyStorageThreshold() {
  const mb = document.getElementById('storageThresholdInput').value.trim();
  try {
    const res = await api('/api/storage_threshold', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mb: mb })
    });
    const data = await res.json();
    if (!data.ok) { alert(data.error || 'Could not set the threshold'); return; }
    alert('Low space threshold set to ' + mb + ' MB');
    loadStorage();
  } catch (e) {
    alert('Could not set the threshold');
  }
}

// ---------------------------------------------------------------------
// Feature: "Execution Log" - same AppLog entries (INFO/WARNING/ERROR)
// the app's own Execution Log screen shows, with the same level
// checkboxes, Clear Log and Copy Log. Refreshed every second alongside
// everything else while the panel is open, same as Global Statistics.
let executionLogOpen = false;
let lastExecutionLogText = null;

// Icons next to the INFO / WARNING / ERROR / Auto-scroll ticks, like the app.
(function() {
  const icons = { logLevelInfo: 'general', logLevelWarning: 'warning', logLevelError: 'selectnone', logAutoScroll: 'autoscroll' };
  Object.keys(icons).forEach(function(id) {
    const box = document.getElementById(id);
    if (!box || !box.parentNode) return;
    const span = document.createElement('span');
    span.innerHTML = (id === 'logLevelError')
      ? '<img alt="" style="width:26px;height:26px;flex:none;display:block;" src="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAYAAACqaXHeAAANKUlEQVR42s1ba2wc13X+zr13Znd2SVFhRMlwHMtJBLgm5dqNFCVNETRp3R9BkqI2nAZOUjdOHBWp3bjv/HGruknQoujDqZMGsILaTZMWfaB21SA1YAdy0aJuI0umLZGyLMmSSDrUy5RI7szsPO45/XFnyRUlkst9EB1gfnB5d+89557znTehS48ABEATkC98qBTiG254B9Vq7yabvJtZRoTlJli7WQj9kmU+REDGSwlSE1IXlFKn4elx5fmHeGDwUHDq1AkwN+9jAFgCpBvnpi4RrgiwDaLTjX27JEk+Kjn/rAhv91k2KHFEsDgOMQApdicBVME93fhdpZAQ1aD0uPL0D2y573vB+fMvEJEU+2oA3CkjqEPidYPwy8PDg5Uzp+7hPP+MtnanEQYESABkBCF32AbDiJbsLY4QWfwTZASqVJzSKoXceKMqKH/bu3HoOzR64sLSM6wbA4oLAwF86bbbNganjj9A9eQLvuW3QQQhQeAOpa5F7Br2aTCFIdAVgEgRUm3OoVJ+PNn6rsc2jI5eaGIq95wBCxxXCvHG/vt0FP6+l9mbMhEkBEvuIAo9eMQRyJ7A+ERIS/6PuNr3leDNS98EM/YD5kPNGNRtBghgCMjjoaF36drcY16WfThnRkLICxUmrMNTSIb1BcbTCmmptD8ZHHpww8TE+FpVgtYKdPPV8idKafpXHvNgDb298ZYYIbBVwGSembfV6heDmbknBaIKjJWOGdCsX7Gnv1wWfjgVQQpYtQjabaDPkq2lfTBnwBqBLmuFeqn050GU/JYwU0Hgij+sWiJeRCJDT5TZPhyJ2BSQtojXGjDGEW8FyIvXivvMGLdmjY8CtCVIZDkv1+u/GZfMPxzcvds00bB2CWiIPUQ4Kpm/r1j7iQjIBPCondsWgdimTYMSqFx2e9VjIE4Xror04nfaUIusCnix531v/N777trx+ON2JXWg1by60NdPVKz9TAhkBHhtiXruflHfeSf0xz4GNbIdtHkzUKm4ncIIcu4ceOwI7L59sE//q/uu6ZgJ/1xJ8o+LyNqcpsLdxHxJf1k0pKaRhhqy5tcjCTVJOLRJ8ueek1af/JlnJBzc6L5rSNrZu6aRiobUKqVHm2lqyc4DwFzg3y1u86ymwW0xwCgJiSR/5t8dZWkqkmUi1rqX2b2Nv7PMrRGR/OmnJAQk9FRbDAg1JNJIxZDU+iv3NdO2rAoUHp5cHhjYGoRzoyTSn7lFqi3ASy3U+96D8gs/BPLcgVwrV5BbwBjUd9wOPvQy4Ck0B0RrMZMGYFIqTd66cceGszNHxZlzXs4KEBGJF4d7SyIDqQMP1a6ZEwBq+61r1OPCnRIBjWx3SqtUu34+ZQB8y4G6NP/XsmePKmIvuooBDQ+qFpTurXJ+RwjkHdn5xpNlV9v8VsEzyzreXgE6JORVm78v+tqf/iotxiiLDCg4wrJt2waVZX+Uibu8ztw0d+s8NbWQG2j91I7v8sYb7qqk49BfpyxMcfLI3O3bhoqonJolQBMg4dmpBwO216fOxe2YAQRAJs44/VeqNUKkcIqSBDI50bGXuKAKBA7yfFCfnP7twhwqAFAFJ6zseOeASrOHUulA768iBJDpacj5c60TUqyR6WnI2bMLeNCFRycCUWnyK/Pbt28hwO4p5FITINHx858KmDenBEa3GKAJqMWQ06fXzAA+fQqoZ4BRXWEAAZQTbNnaAfrRxGcB4A8KBljZs0chTT/PLNLVsE5rl804dmztEnDsWEcWYDl0sSyCOP6s7N7tAbCKAImeeOInPLa3x8Wxux62Hnt17RHeq692+xggQNUJEljeFu/b935yQR2A+dlf8KwFqP3c2ori3GBAK+ZQuTXy2rGuAOC1eKusFY7m7nLbaQ2x2c8VmEXdZgABkBMnnCe3Wqgr4kygzcEnT3bLBF7FYhEQAT8jIkaFu358K2X59rQp2dl1CZichFy8uPqNNvT/7DnI1FQ3LcAVapAIgNzeXNu162Ylp6Z2lvO8mrtwsesSAEPAbA3y+uuFAPLqDDt5AgjjrlmApY8lcCXPPZp+470KzDuUk//u73SFJXi1dQk4Ot4LC9AsBgJmoF7fqSjLRsC9of0K5Bkba33t4cO9Pg4JC4jtsBLLN3GXymQr3uqRw6vHBMX/eGysVwC4wAALAFl+o0Kabs57zAACwMdfc9HdcjGBiPtfFEFOHF8dLzr1CgGA7SYFSB+jBybwCsIAmZyCTE4ujwMNADxzGnL2XJGa6Z1qsgBCVFFirS/UQ20TAYyGJNnKLnFRPZajRyE5A0b3GAUAyjKtesnlpUUQPvzKCgwobuaVV1r3GjutizNDQZuM1oEHAMCjLy1PXINJjTW9vhgGUCpZpQjzarHg2KPN2Dl1Y2NFmKyvETprIM/BR8d7bQEWQw7mWInRF00LNbRuJEf49ZOQ6emrEb5hKicmIGcmeg6ARbYYYsybikCnGwFYb4FQAbUYPD52tYg3LMD4GCTJHAD2VgKkqOVPKPFL4729/kUnRwDwy6OOuKUMEFkZI7rMAAJAxowr8sxBIdU7R2gJzPP/vHB14bNIhPKBA+sCgCIgaA3eMHBQ0dtvejEyJjYC1VMgtAxSBPvscy7b63kOB5gBz4OcOQ37/PMgRT3zABfiM4GKfT+Xd277X1U+cOAUjDfmYx1wQBNkdh7JXXeCX3qpaJ8i8KFDSO66E5irFSnangIglwCI8Y73/ckPjhoikvC6zc9RHO2ESHcywiuZQ0PgFw+h/pPvhRoZcbo/PgYkucsd9Pj2AbDSRBSU99NOyhyx/QNPW2MAgcY6gCEASJLBHhqFfellSJIX7RhqPRqLlHge2b6BpwDACED46ldfDHffPxak2XDsMkOqZ5YgtVBbhqDvuANqeNjJ5NgR8LPPgi/OgNqsBK9B/FWk9ek+kf9spIEMAISbN/26lIzUFLJ26/ErN0toqQGSPPiA8PnzVzVF8PS0JJ+/X2pwa3txhppCJr6WaNPgnkbThCuMAJRvfcffxpVgxhPorlsDrSGZhf+l34X/2NdBQ0OuXtj00nXXwX98L7wvPgjJbFvNUqt5fxrQdd+vBUF1bwMPCMBCh2W4ZegPK7OXfy9Ms5yoxZaSVnQ+Z6jhW1B+5chi8XOpvru6BGAZ8cgtkBMn3f10SR1EkFeNNmEQ/GXfbO2hRjuAAoAPFlKQeaVH4yC44LuiKXdN7wXQn/70YjboWmCntctSeB7MPZ90lrBLoCiAGIKq+/4cMv7joiAsC+XxRrl449TUjIAe9solBQZ3MyeofuyWhaBotfVqeLi7HiHDlsplZT3zlb4omkZTm4xqyg9YAXTl0uzeSOv/qnrasHSxVJYkLbta0ugM6UJMIAJb8bSJPG+0emn+0cacwXI9QkKA6CT/XBoEkacI3CkgFkTYF/67teZHIhcvdAv4iJAZk0k4fx8B2T8tCf1puXb4WqV8b5Xkb+I4yYTaaJBsZgADNPgWlI+Mg7ZscdnhRstsQ9Tz3MUE09OIt48Aly93nhcQZJVyyatZ+2v9Sf71a3WSq2ukyqwApi+qfzu0/BdBpewJI+u0PMYXZ5B88h4grLlAqCENDavgeUAYIvnUPZCZS213iTblWLNKJfAikW8VxJuW2+jFtZJpAIgH+v5RNlSlRm12iy44QkpqgMS33Sr5008Jz84uekHz85L/2z6Jb7+tcIRUZw4PIZW39Eu0ofp9AXTxUjvN0nQQ0CN9wb+UgY+GUZxRJ+qgFZA6/KEbrgdtvdEV6iYnIRNFN5mvAMudCFxWrVa8hNT+0lztIwDqK7XNUwvt8jgImJH+yt+Vme+O6kkuIpqozQRKw7ZnS4j0VEfVIBEIiGw1KJu6yPdnwvrH3wZESztD2x2YAAESVUqPBlo/VI/ryJmtog4HJhrMEOnI4xOBVVrrwPeQZPnefWn+hV90WKZWG6Ray8iMmxopeZ/TWn3NY66GSZaD0L40dG7jBYCtlnyTkUqyNP2das6PNV9a14amrpgbAm4tb6h+wxB9IA0jZJZzqHUemmJYY5Qp+T5S4EAc1h/YCBxY60ClWkMlSQiw+wHTDxw2c+FPJ0QPUV/1XLUSGCMgYeRdiyGWieeFkWsQVauBoUowk1j+0uGw/lMF8YbWOFZLHQxOCgFSA67zNm38DTDu99NkkOMYMYNBYBBUIRXUgRchEDAEqqxJ6VIJqfFmIfKknav9WQWYbJxpXQYnlxudDd/+1us9+L8sUfxLfpLcgiQFrEUsADtmCBaxxO3d7AleOSkqYJACVJkA8jzA85B63nEi+m4tqj85WK+faYTyH+xgmJq6PTz94o4d3siFCx8A5z+PKP4Q0uTmcp6XkGcAixsUa4gPN7VuFSNCppEb9HzExmTk+6+pkv+8YrvPTF/4D3LjyP8/hqdXG58XEYX3v2c4Deu75NKlHRxHw2C5UfJ8SGxeoXJZQwRIM0vGRAJ5U3nehCoF4xyUDym//EP/7rvH6JFH8iXzTExdwpr/AzrFY+gGNjliAAAAAElFTkSuQmCC">'
      : iconSvg(icons[id]);
    const sv = span.querySelector('svg');
    if (sv) { sv.style.width = '26px'; sv.style.height = '26px'; sv.style.flex = 'none'; }
    box.parentNode.insertBefore(span, box.nextSibling);
  });
})();

document.getElementById('executionLogBtn').addEventListener('click', function() {
  if (executionLogOpen) closeExecutionLog(); else openExecutionLog();
});

function openExecutionLog() {
  closeAllFeaturePanels();
  executionLogOpen = true;
  document.getElementById('executionLogPanel').style.display = 'block';
  loadExecutionLog();
}

function closeExecutionLog() {
  executionLogOpen = false;
  document.getElementById('executionLogPanel').style.display = 'none';
}

// The INFO / WARNING / ERROR / Auto-scroll ticks are remembered in this
// browser (localStorage), so a box you unticked stays unticked after the
// panel - or the whole page - is closed and opened again. Wrapped in
// try/catch because some private-browsing modes block storage; the
// boxes then simply behave as before.
['logLevelInfo', 'logLevelWarning', 'logLevelError', 'logAutoScroll'].forEach(function(id) {
  const box = document.getElementById(id);

  try {
    const saved = localStorage.getItem('torrentor_execlog_' + id);
    if (saved === 'false') box.checked = false;
    else if (saved === 'true') box.checked = true;
  } catch (e) {}

  box.addEventListener('change', function() {
    try { localStorage.setItem('torrentor_execlog_' + id, box.checked ? 'true' : 'false'); } catch (e) {}
    if (executionLogOpen) loadExecutionLog();
  });
});

async function loadExecutionLog() {
  if (!executionLogOpen) return;

  const levels = [];
  if (document.getElementById('logLevelInfo').checked) levels.push('info');
  if (document.getElementById('logLevelWarning').checked) levels.push('warning');
  if (document.getElementById('logLevelError').checked) levels.push('error');

  const el = document.getElementById('executionLogText');
  try {
    const res = await api('/api/execution_log?levels=' + encodeURIComponent(levels.join(',')));
    const data = await res.json();
    if (el) {
      // Only redraw when the text really changed, so a big log is not laid
      // out again every second.
      const newText = (data.ok ? data.text : '') || 'No log entries yet';
      if (newText !== lastExecutionLogText) {
        el.textContent = newText;
        lastExecutionLogText = newText;
      }
      if (document.getElementById('logAutoScroll').checked) el.scrollTop = el.scrollHeight;
    }
  } catch (e) {
    if (el) el.textContent = 'Could not load execution log';
  }
}

async function clearExecutionLog() {
  if (!confirm('Clear the execution log?')) return;
  try { await api('/api/execution_log/clear', { method: 'POST' }); } catch (e) {}
  loadExecutionLog();
}

async function copyExecutionLog() {
  const el = document.getElementById('executionLogText');
  const text = el ? el.textContent : '';
  try {
    await navigator.clipboard.writeText(text);
  } catch (e) {
    alert('Could not copy - your browser may not allow clipboard access here');
  }
}

// ---------------------------------------------------------------------
// Feature: "Notifications" - same settings as the app's Notifications
// screen (NotificationSettings prefs on the phone).
// ---- Backup & Restore ----
var backupFileBytes = null;

document.getElementById('backupBtn').addEventListener('click', function() {
  const panel = document.getElementById('backupPanel');
  if (panel.style.display === 'block') closeBackup(); else openBackup();
});

function openBackup() {
  closeAllFeaturePanels();
  document.getElementById('backupPanel').style.display = 'block';
  document.getElementById('backupStatus').textContent = '';
}

function closeBackup() {
  document.getElementById('backupPanel').style.display = 'none';
}

function setBackupStatus(text) {
  document.getElementById('backupStatus').textContent = text;
}

document.getElementById('backupCreateBtn').addEventListener('click', async function() {
  setBackupStatus('Creating backup...');
  try {
    const res = await api('/api/backup');
    if (!res.ok) { setBackupStatus('Backup failed'); return; }
    const blob = await res.blob();
    const a = document.createElement('a');
    const url = URL.createObjectURL(blob);
    const d = new Date();
    const pad = function(n) { return (n < 10 ? '0' : '') + n; };
    a.href = url;
    a.download = 'TorrentOr-backup-' + d.getFullYear() + pad(d.getMonth() + 1) + pad(d.getDate()) +
      '-' + pad(d.getHours()) + pad(d.getMinutes()) + pad(d.getSeconds()) + '.zip';
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    setTimeout(function() { URL.revokeObjectURL(url); }, 10000);
    setBackupStatus('Backup downloaded (' + Math.round(blob.size / 1024) + ' KB).');
  } catch (e) {
    setBackupStatus('Backup failed');
  }
});

document.getElementById('backupFileInput').addEventListener('change', async function() {
  const file = this.files && this.files[0];
  backupFileBytes = null;
  document.getElementById('backupRestoreControls').style.display = 'none';
  document.getElementById('backupPreview').textContent = '';
  if (!file) return;

  setBackupStatus('Reading backup...');
  try {
    const bytes = await file.arrayBuffer();
    const res = await api('/api/restore_preview', {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: bytes
    });
    const data = await res.json();

    if (!data.ok) {
      setBackupStatus('Cannot restore: ' + (data.error || 'invalid backup'));
      return;
    }

    backupFileBytes = bytes;
    document.getElementById('backupPreview').textContent =
      'Created: ' + data.createdAt + '  |  App version: ' + data.appVersion +
      '  |  Torrents: ' + data.torrents + '  |  Progress data: ' + data.resume +
      '  |  Settings groups: ' + data.settings;
    document.getElementById('backupRestoreControls').style.display = 'block';
    setBackupStatus('');
  } catch (e) {
    setBackupStatus('Could not read the backup');
  }
});

document.getElementById('backupRestoreBtn').addEventListener('click', async function() {
  if (!backupFileBytes) return;

  const replace = document.querySelector('input[name="backupMode"]:checked').value === 'replace';

  if (replace && !confirm('Replace everything? All torrents currently in TorrentOr are removed from the app (their downloaded files stay on disk) and settings are overwritten by the backup.')) {
    return;
  }

  setBackupStatus('Restoring...');
  try {
    const res = await api('/api/restore?mode=' + (replace ? 'replace' : 'merge'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: backupFileBytes
    });
    const data = await res.json();

    if (!data.ok) {
      setBackupStatus('Restore failed: ' + (data.error || 'unknown error'));
      return;
    }

    let msg = 'Restore complete (' + (data.replace ? 'Replace' : 'Merge') + '). Torrents in backup: ' +
      data.inBackup + ', added: ' + data.added;
    if (!data.replace) msg += ', already present: ' + data.alreadyPresent;
    if (data.skipped > 0) msg += ', skipped (.torrent file missing): ' + data.skipped;
    msg += ', progress data restored: ' + data.resume + '.';
    setBackupStatus(msg);

    backupFileBytes = null;
    document.getElementById('backupRestoreControls').style.display = 'none';
    document.getElementById('backupFileInput').value = '';
    setTimeout(function() { try { refresh(); } catch (e) {} }, 1500);
  } catch (e) {
    setBackupStatus('Restore failed');
  }
});

let notificationsOpen = false;
let notificationSettings = null;

document.getElementById('notificationsBtn').addEventListener('click', function() {
  if (notificationsOpen) closeNotifications(); else openNotifications();
});

function openNotifications() {
  closeAllFeaturePanels();
  notificationsOpen = true;
  document.getElementById('notificationsPanel').style.display = 'block';
  loadNotificationSettings();
}

function closeNotifications() {
  notificationsOpen = false;
  document.getElementById('notificationsPanel').style.display = 'none';
}

async function loadNotificationSettings() {
  try {
    const res = await api('/api/notification_settings');
    const data = await res.json();
    if (!data.ok) return;
    notificationSettings = data;
    renderNotificationSettings();
  } catch (e) {
    document.getElementById('notificationsBody').innerHTML = '<div class="empty">Could not load settings</div>';
  }
}

async function setNotificationField(field, value) {
  try {
    await api('/api/notification_settings', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ field: field, value: String(value) })
    });
  } catch (e) {}
  loadNotificationSettings();
}

function renderNotificationSettings() {
  const d = notificationSettings;
  if (!d) return;

  function box(label, checked, field, icon) {
    const ic = icon ? '<span class="nIco">' + iconSvg(icon) + '</span>' : ' ';
    return '<label style="display:block;margin:6px 0;"><input type="checkbox"' + (checked ? ' checked' : '') +
      ' onchange="setNotificationField(\'' + field + '\', this.checked)">' + ic + escapeHtml(label) + '</label>';
  }

  function typeIcon(label) {
    const l = label.toLowerCase();
    if (l.indexOf('download started') === 0) return 'download';
    if (l.indexOf('download completed') === 0) return 'check';
    if (l.indexOf('download failed') === 0) return 'selectnone';
    if (l.indexOf('torrent paused') === 0) return 'pause';
    if (l.indexOf('torrent resumed') === 0) return 'play';
    if (l.indexOf('seeding started') === 0) return 'upload';
    if (l.indexOf('low storage') === 0) return 'lowstorage';
    if (l.indexOf('error') >= 0) return 'trackers';
    return null;
  }

  let html = '<div class="card"><div class="name">Notification types</div>';
  d.types.forEach(function(t) { html += box(t.label, t.enabled, 'type:' + t.id, typeIcon(t.label)); });
  html += '</div>';

  html += '<div class="card"><div class="name">Progress notifications</div>' +
    '<div class="meta">One live notification per downloading torrent with progress, speeds, size, ETA and Pause/Resume, Stop and Open buttons. Stop pauses the torrent and hides its notification until it runs again.</div>' +
    box('Show a progress notification for each torrent', d.progress, 'progress', 'statistics') +
    '<div class="row"><select onchange="setNotificationField(\'interval\', this.value)">' +
    d.intervals.map(function(s) {
      return '<option value="' + s + '"' + (s === d.interval ? ' selected' : '') + '>Update every ' + s + ' s</option>';
    }).join('') + '</select></div></div>';

  html += '<div class="card"><div class="name">Sound</div>' +
    box('Play sound for alerts', d.sound, 'sound', 'sound') +
    box('Silent mode (no sound or vibration for any alert)', d.silent, 'silent', 'mute') +
    '<div class="meta">Progress notifications are always silent.</div></div>';

  html += '<div class="card"><div class="name">Per torrent</div>' +
    '<div class="meta">Unchecked torrents get no progress or alert notifications at all.</div>';
  if (!d.torrents.length) {
    html += '<div class="meta">No torrents yet.</div>';
  } else {
    d.torrents.forEach(function(t, i) {
      html += '<label style="display:block;margin:6px 0;"><input type="checkbox"' + (t.enabled ? ' checked' : '') +
        ' onchange="setTorrentNotification(' + i + ', this.checked)"><span class="nIco">' + iconSvg('magnet') + '</span>' + escapeHtml(t.name) + '</label>';
    });
  }
  html += '</div>';

  document.getElementById('notificationsBody').innerHTML = html;
}

function setTorrentNotification(i, enabled) {
  const t = notificationSettings && notificationSettings.torrents[i];
  if (!t) return;
  setNotificationField('torrent:' + t.hash, enabled);
}

// ---------------------------------------------------------------------
// Feature: "Online Search" - same multi-provider search as the app's
// own Online Search screen (OnlineSearchManager), with the same sort
// modes, provider filter, and Add flow that resolves a result (without
// adding it yet) and routes it into the SAME magnet/file-selection
// flow as every other add path in this Web UI.
let onlineSearchResults = [];
let onlineSearchOpen = false;
let onlineSearchJobId = null;
let onlineSearchVersion = -1;
let onlineSearchTimer = null;
let onlineSearchPolling = false;
let onlineSearchProvidersInfo = [];
const OS_FILTER_KEY = 'torrentor_os_filters';
const OS_SORT_KEY = 'torrentor_os_sort';

function osDefaultFilters() {
  return { minSeeders: 0, maxLeechers: 0, minSizeMb: 0, maxSizeMb: 0, minHealth: 0, providers: [], category: '', fileType: '' };
}

function osLoadFilters() {
  try {
    const o = JSON.parse(localStorage.getItem(OS_FILTER_KEY) || '{}');
    const f = osDefaultFilters();
    f.minSeeders = Math.max(0, parseInt(o.minSeeders) || 0);
    f.maxLeechers = Math.max(0, parseInt(o.maxLeechers) || 0);
    f.minSizeMb = Math.max(0, parseInt(o.minSizeMb) || 0);
    f.maxSizeMb = Math.max(0, parseInt(o.maxSizeMb) || 0);
    f.minHealth = Math.max(0, parseInt(o.minHealth) || 0);
    f.providers = Array.isArray(o.providers) ? o.providers : [];
    f.category = o.category || '';
    f.fileType = o.fileType || '';
    return f;
  } catch (e) {
    return osDefaultFilters();
  }
}

let osFilters = osLoadFilters();

function osSaveFilters() {
  try { localStorage.setItem(OS_FILTER_KEY, JSON.stringify(osFilters)); } catch (e) {}
}

function osFiltersActive() {
  const f = osFilters;
  return f.minSeeders > 0 || f.maxLeechers > 0 || f.minSizeMb > 0 || f.maxSizeMb > 0 ||
    f.minHealth > 0 || f.providers.length > 0 || !!f.category || !!f.fileType;
}

document.getElementById('onlineSearchBtn').addEventListener('click', function() {
  if (onlineSearchOpen) closeOnlineSearch(); else openOnlineSearch();
});

function openOnlineSearch() {
  closeAllFeaturePanels();
  onlineSearchOpen = true;
  document.getElementById('onlineSearchPanel').style.display = 'block';
  osRefreshHistory(false);
  osLoadProviders();
}

function closeOnlineSearch() {
  onlineSearchOpen = false;
  document.getElementById('onlineSearchPanel').style.display = 'none';
}

(function() {
  try {
    const saved = localStorage.getItem(OS_SORT_KEY);
    const sel = document.getElementById('onlineSearchSortSelect');
    if (saved && Array.from(sel.options).some(function(o) { return o.value === saved; })) sel.value = saved;
  } catch (e) {}
})();

document.getElementById('onlineSearchGoBtn').addEventListener('click', function() { runOnlineSearch(); });
document.getElementById('onlineSearchCancelBtn').addEventListener('click', cancelOnlineSearch);
document.getElementById('onlineSearchInput').addEventListener('keydown', function(e) {
  if (e.key === 'Enter') runOnlineSearch();
});
document.getElementById('onlineSearchSortSelect').addEventListener('change', function() {
  try { localStorage.setItem(OS_SORT_KEY, this.value); } catch (e) {}
  renderOnlineSearchResults();
});

function osToggleBox(id, loader) {
  const el = document.getElementById(id);
  const show = el.style.display === 'none';
  ['osFiltersBox', 'osHistoryBox', 'osProvidersBox'].forEach(function(other) {
    document.getElementById(other).style.display = 'none';
  });
  if (show) {
    el.style.display = 'block';
    if (loader) loader();
  }
}

document.getElementById('osFiltersBtn').addEventListener('click', function() {
  osToggleBox('osFiltersBox', osFillFilterControls);
});
document.getElementById('osHistoryBtn').addEventListener('click', function() {
  osToggleBox('osHistoryBox', function() { osRefreshHistory(true); });
});
document.getElementById('osProvidersBtn').addEventListener('click', function() {
  osToggleBox('osProvidersBox', osLoadProviders);
});

function osProviderNames() {
  const names = onlineSearchProvidersInfo.map(function(p) { return p.name; });
  onlineSearchResults.forEach(function(r) {
    if (names.indexOf(r.sourceName) === -1) names.push(r.sourceName);
  });
  return names;
}

function osFillFilterControls() {
  const f = osFilters;
  document.getElementById('osMinSeeders').value = f.minSeeders || '';
  document.getElementById('osMaxLeechers').value = f.maxLeechers || '';
  document.getElementById('osMinSize').value = f.minSizeMb || '';
  document.getElementById('osMaxSize').value = f.maxSizeMb || '';
  document.getElementById('osMinHealth').value = f.minHealth || '';
  document.getElementById('osFileType').value = f.fileType;
  osUpdateCategoryOptions();

  const box = document.getElementById('osProviderChecks');
  box.innerHTML = osProviderNames().map(function(n, i) {
    const info = onlineSearchProvidersInfo.filter(function(p) { return p.name === n; })[0];
    const star = info && info.favorite ? '★ ' : '';
    const bad = info && info.unavailable ? ' (unavailable)' : '';
    return '<label style="display:inline-block;margin:4px 12px 4px 0;">' +
      '<input type="checkbox" data-osprov="' + i + '"' + (f.providers.indexOf(n) !== -1 ? ' checked' : '') + '> ' +
      escapeHtml(star + n + bad) + '</label>';
  }).join('');

  Array.from(box.querySelectorAll('input[data-osprov]')).forEach(function(cb) {
    cb.addEventListener('change', osReadFilterControls);
  });
}

function osUpdateCategoryOptions() {
  const sel = document.getElementById('osCategory');
  const current = osFilters.category;
  const cats = Array.from(new Set(onlineSearchResults.map(function(r) {
    return (r.category || '').trim() || 'Uncategorized';
  }))).sort();
  if (current && cats.indexOf(current) === -1) cats.push(current);
  sel.innerHTML = '<option value="">Category: any</option>' + cats.map(function(c) {
    return '<option value="' + escapeHtml(c) + '">Category: ' + escapeHtml(c) + '</option>';
  }).join('');
  sel.value = current;
}

function osReadFilterControls() {
  function num(id) { return Math.max(0, parseInt(document.getElementById(id).value) || 0); }
  const names = osProviderNames();
  const chosen = [];
  Array.from(document.querySelectorAll('#osProviderChecks input[data-osprov]')).forEach(function(cb) {
    if (cb.checked) chosen.push(names[parseInt(cb.getAttribute('data-osprov'))]);
  });

  osFilters = {
    minSeeders: num('osMinSeeders'),
    maxLeechers: num('osMaxLeechers'),
    minSizeMb: num('osMinSize'),
    maxSizeMb: num('osMaxSize'),
    minHealth: num('osMinHealth'),
    providers: chosen,
    category: document.getElementById('osCategory').value,
    fileType: document.getElementById('osFileType').value
  };
  osSaveFilters();
  osUpdateFiltersButton();
  renderOnlineSearchResults();
}

['osMinSeeders', 'osMaxLeechers', 'osMinSize', 'osMaxSize', 'osMinHealth'].forEach(function(id) {
  document.getElementById(id).addEventListener('input', osReadFilterControls);
});
document.getElementById('osCategory').addEventListener('change', osReadFilterControls);
document.getElementById('osFileType').addEventListener('change', osReadFilterControls);
document.getElementById('osResetFiltersBtn').addEventListener('click', function() {
  osFilters = osDefaultFilters();
  osSaveFilters();
  osFillFilterControls();
  osUpdateFiltersButton();
  renderOnlineSearchResults();
});
document.getElementById('osFavOnlyBtn').addEventListener('click', function() {
  osFilters.providers = onlineSearchProvidersInfo.filter(function(p) { return p.favorite; }).map(function(p) { return p.name; });
  osSaveFilters();
  osFillFilterControls();
  osUpdateFiltersButton();
  renderOnlineSearchResults();
});

function osUpdateFiltersButton() {
  document.getElementById('osFiltersBtn').textContent = osFiltersActive() ? 'Filters (on)' : 'Filters';
}
osUpdateFiltersButton();

async function osRefreshHistory(render) {
  try {
    const res = await api('/api/online_search_history');
    const data = await res.json();
    if (!data.ok) return;
    window.__osHistory = data.history || [];

    const dl = document.getElementById('osSuggestions');
    dl.innerHTML = data.suggestions ? window.__osHistory.map(function(q) {
      return '<option value="' + escapeHtml(q) + '"></option>';
    }).join('') : '';

    if (render) osRenderHistory();
  } catch (e) {}
}

function osRenderHistory() {
  const box = document.getElementById('osHistoryBox');
  const list = window.__osHistory || [];
  if (list.length === 0) { box.innerHTML = '<div class="meta">No search history yet.</div>'; return; }

  box.innerHTML = list.map(function(q, i) {
    return '<div class="row"><button class="secondary" style="flex:1;text-align:left;" onclick="osHistoryRun(' + i + ')">' +
      escapeHtml(q) + '</button><button class="secondary" onclick="osHistoryRemove(' + i + ')">✕</button></div>';
  }).join('') + '<div class="actions"><button class="secondary" onclick="osHistoryClear()">Clear all</button></div>';
}

function osHistoryRun(i) {
  const q = (window.__osHistory || [])[i];
  if (!q) return;
  document.getElementById('osHistoryBox').style.display = 'none';
  runOnlineSearch(q);
}

async function osHistoryRemove(i) {
  const q = (window.__osHistory || [])[i];
  if (q === undefined) return;
  try {
    await api('/api/online_search_history_remove', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ query: q })
    });
  } catch (e) {}
  osRefreshHistory(true);
}

async function osHistoryClear() {
  try { await api('/api/online_search_history_clear', { method: 'POST' }); } catch (e) {}
  osRefreshHistory(true);
}

// A time taken, in the unit that fits: 850 ms, 1.1 s, 1 min 5 s, 1 h 2 min.
function osFmtMs(ms) {
  ms = Number(ms) || 0;
  if (ms < 1000) return ms + ' ms';
  const tenths = Math.floor((ms + 50) / 100);
  if (tenths < 600) return Math.floor(tenths / 10) + '.' + (tenths % 10) + ' s';
  const secs = Math.floor((ms + 500) / 1000);
  const mins = Math.floor(secs / 60);
  const hrs = Math.floor(mins / 60);
  const days = Math.floor(hrs / 24);
  if (days > 0) return days + ' d' + (hrs % 24 ? ' ' + (hrs % 24) + ' h' : '');
  if (hrs > 0) return hrs + ' h' + (mins % 60 ? ' ' + (mins % 60) + ' min' : '');
  return mins + ' min' + (secs % 60 ? ' ' + (secs % 60) + ' s' : '');
}

function osAgo(ms) {
  if (!ms) return 'never';
  const sec = Math.floor((Date.now() - ms) / 1000);
  if (sec < 60) return 'just now';
  if (sec < 3600) return Math.floor(sec / 60) + ' min ago';
  if (sec < 86400) return Math.floor(sec / 3600) + ' h ago';
  return Math.floor(sec / 86400) + ' d ago';
}

async function osLoadProviders() {
  try {
    const res = await api('/api/online_search_providers');
    const data = await res.json();
    if (!data.ok) return;
    onlineSearchProvidersInfo = (data.providers || []).slice().sort(function(a, b) {
      return (b.favorite ? 1 : 0) - (a.favorite ? 1 : 0);
    });
    osRenderProviders();
  } catch (e) {}
}

function osRenderProviders() {
  const box = document.getElementById('osProvidersBox');
  box.innerHTML = onlineSearchProvidersInfo.map(function(p, i) {
    let status;
    if (!p.tested) status = 'Not tested yet';
    else if (p.unavailable) status = 'UNAVAILABLE: ' + p.lastError + ' (response ' + osFmtMs(p.lastResponseMs) + ') - last success ' + osAgo(p.lastSuccessMs);
    else status = 'Working, ' + osFmtMs(p.lastResponseMs) + ' - last success ' + osAgo(p.lastSuccessMs);

    return '<div class="card"><label><input type="checkbox" onchange="osProviderToggle(' + i + ', \'enabled\', this.checked)"' +
      (p.enabled ? ' checked' : '') + '> <b>' + escapeHtml(p.name) + '</b></label>' +
      '<div class="meta"' + (p.unavailable ? ' style="color:#ff7878;"' : '') + '>' + escapeHtml(status) + '</div>' +
      '<div class="actions">' +
        '<button class="secondary" onclick="osProviderToggle(' + i + ', \'favorite\', ' + (!p.favorite) + ')">' + (p.favorite ? '★ Favorite' : '☆ Favorite') + '</button>' +
        '<button class="secondary" id="osTestBtn' + i + '" onclick="osProviderTest(' + i + ')">Test</button>' +
      '</div></div>';
  }).join('');
}

async function osProviderToggle(i, field, value) {
  const p = onlineSearchProvidersInfo[i];
  if (!p) return;
  try {
    await api('/api/online_search_provider_set', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: p.name, field: field, value: String(value) })
    });
  } catch (e) {}
  osLoadProviders();
}

let osTesting = false;

// Keeps "last success: N min ago" and results of searches/tests current
// while the Providers box is open.
setInterval(function() {
  const box = document.getElementById('osProvidersBox');
  if (onlineSearchOpen && box && box.style.display !== 'none' && !osTesting) osLoadProviders();
}, 2000);

async function osProviderTest(i) {
  const p = onlineSearchProvidersInfo[i];
  if (!p) return;
  osTesting = true;
  const btn = document.getElementById('osTestBtn' + i);
  if (btn) { btn.disabled = true; btn.innerHTML = '<span class="metaSpin"></span>Testing...'; }
  try {
    const res = await api('/api/online_search_provider_test', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: p.name })
    });
    const data = await res.json();
    if (data.ok && data.provider) {
      onlineSearchProvidersInfo[i] = data.provider;
    }
  } catch (e) {}
  osTesting = false;
  osRenderProviders();
}

function osStopPolling() {
  if (onlineSearchTimer) { clearInterval(onlineSearchTimer); onlineSearchTimer = null; }
  document.getElementById('onlineSearchCancelBtn').disabled = true;
}

async function runOnlineSearch(queryOverride) {
  const input = document.getElementById('onlineSearchInput');
  if (typeof queryOverride === 'string') input.value = queryOverride;
  const query = input.value.trim();
  const statusEl = document.getElementById('onlineSearchStatus');
  if (!query) { statusEl.textContent = 'Enter a search and tap Search.'; return; }

  osStopPolling();
  onlineSearchResults = [];
  onlineSearchVersion = -1;
  onlineSearchJobId = null;
  setBusyText(statusEl, 'Searching...', true);
  renderOnlineSearchResults();

  try {
    const res = await api('/api/online_search', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ query: query })
    });
    const data = await res.json();
    if (!data.ok) { statusEl.textContent = data.error || 'Search failed'; return; }

    onlineSearchJobId = data.jobId;
    document.getElementById('onlineSearchCancelBtn').disabled = false;
    onlineSearchTimer = setInterval(pollOnlineSearch, 700);
    pollOnlineSearch();
    osRefreshHistory(false);
  } catch (e) {
    statusEl.textContent = 'Search failed';
  }
}

async function pollOnlineSearch() {
  if (!onlineSearchJobId || onlineSearchPolling) return;
  onlineSearchPolling = true;
  const statusEl = document.getElementById('onlineSearchStatus');

  try {
    const res = await api('/api/online_search_poll?id=' + encodeURIComponent(onlineSearchJobId) + '&v=' + onlineSearchVersion);
    const d = await res.json();

    if (d.stale) { osStopPolling(); return; }

    if (d.results) {
      onlineSearchResults = d.results;
      onlineSearchVersion = d.version;
      osUpdateCategoryOptions();
      renderOnlineSearchResults();
    }

    const finished = (d.providers || []).length;
    const failed = (d.providers || []).filter(function(p) { return p.error; })
      .map(function(p) { return p.name + ' (' + p.error + ')'; });
    let text = onlineSearchResults.length + ' result(s) - ' + finished + '/' + d.total + ' providers done';
    if (failed.length) text += ' - failed: ' + failed.join(', ');
    if (d.total === 0) text = 'No providers are enabled. Use Providers above.';
    if (d.done) statusEl.textContent = 'Done: ' + text; else setBusyText(statusEl, 'Searching: ' + text, true);

    if (d.done) osStopPolling();
  } catch (e) {
  } finally {
    onlineSearchPolling = false;
  }
}

async function cancelOnlineSearch() {
  osStopPolling();
  try { await api('/api/online_search_cancel', { method: 'POST' }); } catch (e) {}
  document.getElementById('onlineSearchStatus').textContent =
    'Search cancelled. ' + onlineSearchResults.length + ' result(s) found so far.';
}

function osMatches(r) {
  const f = osFilters;
  if (f.providers.length) {
    const inSet = f.providers.indexOf(r.sourceName) !== -1 ||
      (r.alsoFoundOn || []).some(function(n) { return f.providers.indexOf(n) !== -1; });
    if (!inSet) return false;
  }
  if (f.minSeeders > 0 && r.seeders >= 0 && r.seeders < f.minSeeders) return false;
  if (f.maxLeechers > 0 && r.leechers >= 0 && r.leechers > f.maxLeechers) return false;
  if (r.sizeBytes > 0) {
    const mb = Math.floor(r.sizeBytes / 1048576);
    if (f.minSizeMb > 0 && mb < f.minSizeMb) return false;
    if (f.maxSizeMb > 0 && mb > f.maxSizeMb) return false;
  }
  if (f.minHealth > 0 && (r.seeders >= 0 || r.leechers >= 0)) {
    if (Math.max(r.seeders, 0) + Math.max(r.leechers, 0) < f.minHealth) return false;
  }
  if (f.category) {
    const c = (r.category || '').trim() || 'Uncategorized';
    if (c.toLowerCase() !== f.category.toLowerCase()) return false;
  }
  if (f.fileType && r.fileType !== f.fileType) return false;
  return true;
}

function osRelevance(query, name) {
  const words = query.toLowerCase().split(/[^a-z0-9]+/).filter(function(w) { return w; });
  if (!words.length) return 0;
  const n = name.toLowerCase();
  const nWords = n.split(/[^a-z0-9]+/).filter(function(w) { return w; });
  let score = 0;
  words.forEach(function(w) {
    if (nWords.indexOf(w) !== -1) score += 1;
    else if (n.indexOf(w) !== -1) score += 0.6;
  });
  score /= words.length;
  if (n.indexOf(words.join(' ')) !== -1) score += 0.5;
  if (n.indexOf(words[0]) === 0) score += 0.1;
  return score;
}

// Same ordering rules as the app: unknown values (-1 / 0) always last,
// ties broken by seeders then name.
function osSort(list, mode, query, favorites) {
  const rel = {};
  function relOf(r) {
    const k = r.name;
    if (rel[k] === undefined) rel[k] = osRelevance(query, r.name);
    return rel[k];
  }
  function ratio(r) { return r.seeders < 0 ? -1 : r.seeders / (Math.max(r.leechers, 0) + 1); }
  function ascUnknownLast(x, y) {
    if (x <= 0 && y <= 0) return 0;
    if (x <= 0) return 1;
    if (y <= 0) return -1;
    return x - y;
  }

  list.sort(function(a, b) {
    let c = 0;
    switch (mode) {
      case 'Relevance': c = relOf(b) - relOf(a); break;
      case 'Leechers': c = b.leechers - a.leechers; break;
      case 'Best ratio': c = ratio(b) - ratio(a); break;
      case 'Largest': c = (b.sizeBytes || 0) - (a.sizeBytes || 0); break;
      case 'Smallest': c = ascUnknownLast(a.sizeBytes || 0, b.sizeBytes || 0); break;
      case 'Newest': c = (b.dateMillis || 0) - (a.dateMillis || 0); break;
      case 'Oldest': c = ascUnknownLast(a.dateMillis || 0, b.dateMillis || 0); break;
      case 'Provider': {
        const fa = favorites.indexOf(a.sourceName) !== -1 ? 0 : 1;
        const fb = favorites.indexOf(b.sourceName) !== -1 ? 0 : 1;
        c = fa !== fb ? fa - fb : a.sourceName.toLowerCase().localeCompare(b.sourceName.toLowerCase());
        break;
      }
      case 'Name': c = a.name.toLowerCase().localeCompare(b.name.toLowerCase()); break;
      default: c = b.seeders - a.seeders;
    }
    if (c !== 0) return c;
    c = b.seeders - a.seeders;
    if (c !== 0) return c;
    return a.name.toLowerCase().localeCompare(b.name.toLowerCase());
  });
  return list;
}

function renderOnlineSearchResults() {
  const sort = document.getElementById('onlineSearchSortSelect').value;
  const favorites = onlineSearchProvidersInfo.filter(function(p) { return p.favorite; }).map(function(p) { return p.name; });

  let list = onlineSearchResults.filter(osMatches);
  list = osSort(list, sort, document.getElementById('onlineSearchInput').value, favorites);

  const container = document.getElementById('onlineSearchResults');
  if (list.length === 0) {
    container.innerHTML = '<div class="empty">' +
      (onlineSearchResults.length ? 'No results match the current filters' : 'No results') + '</div>';
    window.__onlineSearchVisible = [];
    return;
  }

  container.innerHTML = list.map(function(r, i) {
    const bits = [];
    if (r.sizeText) bits.push(escapeHtml(r.sizeText));
    else if (r.sizeBytes > 0) bits.push(Math.floor(r.sizeBytes / 1048576) + ' MB');
    if (r.seeders >= 0) bits.push('Seeds ' + r.seeders);
    if (r.leechers >= 0) bits.push('Leechers ' + r.leechers);
    if (r.sourceName) {
      bits.push(escapeHtml(r.sourceName) +
        ((r.alsoFoundOn || []).length ? ' (also: ' + escapeHtml(r.alsoFoundOn.join(', ')) + ')' : ''));
    }
    if (r.publicationDate) bits.push(escapeHtml(r.publicationDate));

    const canAdd = !!(r.magnetUri || r.torrentUrl || r.resultPageUrl);

    return '<div class="card">' +
      '<div class="name">' + escapeHtml(r.name) + '</div>' +
      '<div class="meta">' + bits.join(' &middot; ') + '</div>' +
      (r.infoHash ? '<div class="meta">Hash: ' + escapeHtml(r.infoHash) + '</div>' : '') +
      '<div class="actions">' +
        '<button' + (canAdd ? '' : ' disabled') + ' onclick="onlineSearchAdd(' + i + ')">Add</button>' +
        (r.resultPageUrl ? '<button class="secondary" onclick="openOnlineSearchResultPage(' + i + ')">Open Page</button>' : '') +
      '</div>' +
    '</div>';
  }).join('');

  // Stash the filtered/sorted list so onlineSearchAdd(i) can look up the
  // same result the user is looking at, regardless of filters or sort.
  window.__onlineSearchVisible = list;
}

// Looked up by index rather than inlining the URL into an onclick
// attribute - the URL can itself contain a double quote (or just needs
// JSON.stringify, which emits one), which would otherwise terminate
// the onclick="..." attribute early and corrupt that card's HTML (and
// push every button after it out of place too).
function openOnlineSearchResultPage(i) {
  const result = (window.__onlineSearchVisible || [])[i];
  if (!result || !result.resultPageUrl) return;
  window.open(result.resultPageUrl, '_blank');
}

async function onlineSearchAdd(i) {
  const result = (window.__onlineSearchVisible || [])[i];
  if (!result) return;

  try {
    const res = await api('/api/online_search_resolve', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: result.name,
        sourceName: result.sourceName,
        magnetUri: result.magnetUri,
        torrentUrl: result.torrentUrl,
        resultPageUrl: result.resultPageUrl
      })
    });
    const data = await res.json();
    if (!data.ok) {
      alert('Could not add: ' + (data.error || 'unknown error'));
      return;
    }

    if (data.kind === 'magnet') {
      await addMagnetByValue(data.magnet);
    } else if (data.kind === 'torrent') {
      openUploadFilesForPath(data.path, data.files || [], data.hash);
    }
  } catch (e) {
    alert('Could not add result');
  }
}

// ---------------------------------------------------------------------
// Feature: "Save Folder" - same "save_folder_settings" prefs the app's
// own Save Folder screen reads/writes. Changing it only affects new
// torrents, same as the app (a per-torrent override is set from that
// torrent's General tab instead - see changeTorrentSaveFolder below).
let saveFolderOpen = false;
let saveFolderCurrentPath = '';

document.getElementById('saveFolderBtn').addEventListener('click', function() {
  if (saveFolderOpen) closeSaveFolder(); else openSaveFolder();
});

function openSaveFolder() {
  closeAllFeaturePanels();
  saveFolderOpen = true;
  document.getElementById('saveFolderPanel').style.display = 'block';
  loadSaveFolder();
}

function closeSaveFolder() {
  saveFolderOpen = false;
  document.getElementById('saveFolderPanel').style.display = 'none';
}

async function loadSaveFolder() {
  const el = document.getElementById('saveFolderCurrent');
  try {
    const res = await api('/api/save_folder');
    const data = await res.json();
    saveFolderCurrentPath = data.ok ? data.path : '';
    el.textContent = 'Current default folder: ' + saveFolderCurrentPath;
  } catch (e) {
    el.textContent = 'Could not load the current folder';
  }
}

document.getElementById('saveFolderApplyBtn').addEventListener('click', function() {
  openFolderPicker(saveFolderCurrentPath, async function(path) {
    try {
      const res = await api('/api/save_folder', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ path: path })
      });
      const data = await res.json();
      if (!data.ok) { alert('Could not update: ' + (data.error || 'unknown error')); return; }
      alert('Default save folder updated. This only affects new torrents.');
      loadSaveFolder();
    } catch (e) {
      alert('Could not update the save folder');
    }
  });
});

// ---------------------------------------------------------------------
// Feature: a graphical folder picker - same plain folder browsing as
// the app's own "Choose Folder" dialog (Up row, tap a subfolder to go
// in, Back/Forward history, New Folder), shared by the global Save
// Folder panel above and the per-torrent "Change Save Folder" control.
let folderPickerCurrentPath = '';
let folderPickerOnPicked = null;
let folderPickerBackStack = [];
let folderPickerForwardStack = [];
// Rows are looked up by index rather than inlining the folder path into
// the onclick="..." attribute - a path can contain characters (and
// JSON.stringify always adds its own quotes) that would terminate the
// attribute early and corrupt the picker's HTML, the same bug fixed in
// Online Search's "Open Page" button and the RSS item list.
let folderPickerRowPaths = [];

function openFolderPicker(startPath, onPicked) {
  folderPickerOnPicked = onPicked;
  folderPickerBackStack = [];
  folderPickerForwardStack = [];
  document.getElementById('folderPickerOverlay').style.display = 'flex';
  document.getElementById('folderPickerNewNameInput').style.display = 'none';
  navigateFolderPicker(startPath || '');
}

function closeFolderPicker() {
  document.getElementById('folderPickerOverlay').style.display = 'none';
  folderPickerOnPicked = null;
}

async function navigateFolderPicker(path) {
  try {
    const res = await api('/api/browse_folder?path=' + encodeURIComponent(path));
    const data = await res.json();
    if (!data.ok) return;

    folderPickerCurrentPath = data.path;
    document.getElementById('folderPickerPath').textContent = data.path;

    const list = document.getElementById('folderPickerList');
    const rows = [];
    folderPickerRowPaths = [];

    if (data.parent) {
      folderPickerRowPaths.push(data.parent);
      rows.push('<button class="secondary" style="display:block;width:100%;margin-bottom:4px;" onclick="folderPickerGoToIndex(' + (folderPickerRowPaths.length - 1) + ')"><svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="#1F5BFF" stroke-width="3" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 19V5"/><path d="M6 11l6-6 6 6"/></svg> Up</button>');
    }

    if ((data.subfolders || []).length === 0) {
      rows.push('<div class="meta">No subfolders here</div>');
    } else {
      data.subfolders.forEach(function(name) {
        const childPath = data.path.replace(/\/+$/, '') + '/' + name;
        folderPickerRowPaths.push(childPath);
        rows.push('<button class="secondary" style="display:block;width:100%;margin-bottom:4px;text-align:left;" onclick="folderPickerGoToIndex(' + (folderPickerRowPaths.length - 1) + ')">' + escapeHtml(name) + '</button>');
      });
    }

    list.innerHTML = rows.join('');

    document.getElementById('folderPickerBackBtn').disabled = folderPickerBackStack.length === 0;
    document.getElementById('folderPickerForwardBtn').disabled = folderPickerForwardStack.length === 0;
  } catch (e) {}
}

function folderPickerGoToIndex(i) {
  const path = folderPickerRowPaths[i];
  if (path === undefined) return;
  folderPickerBackStack.push(folderPickerCurrentPath);
  folderPickerForwardStack = [];
  navigateFolderPicker(path);
}

// Still used by the New Folder flow, which has the freshly-created
// path straight from the server response rather than from a rendered
// row, so there is no HTML attribute involved to corrupt.
function folderPickerGoTo(path) {
  folderPickerBackStack.push(folderPickerCurrentPath);
  folderPickerForwardStack = [];
  navigateFolderPicker(path);
}

document.getElementById('folderPickerBackBtn').addEventListener('click', function() {
  if (folderPickerBackStack.length === 0) return;
  folderPickerForwardStack.push(folderPickerCurrentPath);
  navigateFolderPicker(folderPickerBackStack.pop());
});

document.getElementById('folderPickerForwardBtn').addEventListener('click', function() {
  if (folderPickerForwardStack.length === 0) return;
  folderPickerBackStack.push(folderPickerCurrentPath);
  navigateFolderPicker(folderPickerForwardStack.pop());
});

document.getElementById('folderPickerNewFolderBtn').addEventListener('click', async function() {
  const input = document.getElementById('folderPickerNewNameInput');

  if (input.style.display === 'none') {
    input.style.display = '';
    input.value = '';
    input.focus();
    return;
  }

  const name = input.value.trim();
  if (!name) return;

  try {
    const res = await api('/api/create_folder', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ parentPath: folderPickerCurrentPath, name: name })
    });
    const data = await res.json();
    if (!data.ok) { alert('Could not create folder: ' + (data.error || 'unknown error')); return; }
    input.style.display = 'none';
    folderPickerGoTo(data.path);
  } catch (e) {
    alert('Could not create folder');
  }
});

document.getElementById('folderPickerUseBtn').addEventListener('click', function() {
  const onPicked = folderPickerOnPicked;
  const path = folderPickerCurrentPath;
  closeFolderPicker();
  if (onPicked) onPicked(path);
});

document.getElementById('folderPickerCancelBtn').addEventListener('click', function() {
  // While the New Folder name box is open, Cancel only closes that box.
  const nameInput = document.getElementById('folderPickerNewNameInput');
  if (nameInput.style.display !== 'none') {
    nameInput.style.display = 'none';
    nameInput.value = '';
    return;
  }
  closeFolderPicker();
});

// ---------------------------------------------------------------------
// Feature: RSS Feeds - same RssManager the app's own RSS screen uses
// (feed list, cached items, auto-download, auto-refresh interval), so
// anything done here shows up in the app too and vice versa.
let rssOpen = false;
let rssFeeds = [];
let rssWindowFeed = null;   // feed URL shown in its own window
let rssEditFeed = null;     // null = Add feed screen, else the feed being edited
let rssSuppressClickUntil = 0;
let rssItemsByFeed = {};

const RSS_INTERVAL_OPTIONS = [0, 5, 15, 30, 60, 180, 360, 720, 1440];
const RSS_INTERVAL_LABELS = {
  0: 'Off', 5: 'Every 5 minutes', 15: 'Every 15 minutes', 30: 'Every 30 minutes',
  60: 'Every hour', 180: 'Every 3 hours', 360: 'Every 6 hours', 720: 'Every 12 hours', 1440: 'Every day'
};

(function initRssIntervalSelect() {
  const select = document.getElementById('rssIntervalSelect');
  select.innerHTML = RSS_INTERVAL_OPTIONS.map(function(m) {
    return '<option value="' + m + '">' + RSS_INTERVAL_LABELS[m] + '</option>';
  }).join('');
})();

// ------------------------------------------------------------ Library
let libraryOpen = false;
let libraryItems = [];
let libraryTab = 'all';
let librarySort = 'date';
let libraryDesc = true;

function openLibrary() {
  closeAllFeaturePanels();
  libraryOpen = true;
  document.getElementById('libraryPanel').style.display = 'block';
  renderLibraryChips();
  loadLibrary();
}

function closeLibrary() {
  libraryOpen = false;
  const p = document.getElementById('libraryPanel');
  if (p) p.style.display = 'none';
  try { refresh(); } catch (e) {}
}

function loadLibrary() {
  document.getElementById('libraryCount').textContent = 'Looking for finished files...';
  fetch('/api/library')
    .then(function(r) { return r.json(); })
    .then(function(list) { libraryItems = list; renderLibrary(); })
    .catch(function() {
      document.getElementById('libraryCount').textContent = 'Could not load the library';
    });
}

function renderLibraryChips() {
  const tabs = [['all', 'All'], ['video', 'Video'], ['audio', 'Audio'], ['other', 'Other']];
  const sorts = [['date', 'Date'], ['name', 'Name'], ['size', 'Size'], ['type', 'Type'], ['duration', 'Duration']];
  let t = '';
  for (let i = 0; i < tabs.length; i++) {
    const on = libraryTab === tabs[i][0];
    t += '<button class="' + (on ? '' : 'secondary') + '" onclick="setLibraryTab(\'' + tabs[i][0] + '\')">' +
      (on ? '[' + tabs[i][1] + ']' : tabs[i][1]) + '</button>';
  }
  document.getElementById('libraryTabs').innerHTML = t;
  let s = '';
  for (let i = 0; i < sorts.length; i++) {
    const on = librarySort === sorts[i][0];
    s += '<button class="' + (on ? '' : 'secondary') + '" onclick="setLibrarySort(\'' + sorts[i][0] + '\')">' +
      sorts[i][1] + (on ? (libraryDesc ? ' ▼' : ' ▲') : '') + '</button>';
  }
  document.getElementById('librarySorts').innerHTML = s;
}

function setLibraryTab(k) {
  libraryTab = k;
  renderLibraryChips();
  renderLibrary();
}

function setLibrarySort(k) {
  if (librarySort === k) {
    libraryDesc = !libraryDesc;
  } else {
    librarySort = k;
    libraryDesc = (k === 'date' || k === 'size' || k === 'duration');
  }
  renderLibraryChips();
  renderLibrary();
}

function libraryDuration(ms) {
  if (!ms || ms <= 0) return '';
  const total = Math.floor(ms / 1000);
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  const two = function(n) { return (n < 10 ? '0' : '') + n; };
  return h > 0 ? h + ':' + two(m) + ':' + two(s) : m + ':' + two(s);
}

function libraryDate(ms) {
  const d = new Date(ms);
  const mon = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'][d.getMonth()];
  return (d.getDate() < 10 ? '0' : '') + d.getDate() + '-' + mon + '-' + d.getFullYear();
}

function libraryIcon(it) {
  if (it.kind === 'video') return 'stream';
  if (it.kind === 'audio') return 'music';
  if (it.ext === 'apk') return 'phone';
  return 'files';
}

function libraryActionLabel(it) {
  if (it.kind !== 'other') return 'Play';
  if (it.ext === 'apk') return 'Install';
  return 'Open';
}

function libraryVisible() {
  const q = String((document.getElementById('librarySearch') || {}).value || '').trim().toLowerCase();
  let list = libraryItems.filter(function(it) {
    if (libraryTab !== 'all' && it.kind !== libraryTab) return false;
    if (q && it.name.toLowerCase().indexOf(q) < 0) return false;
    return true;
  });
  list.sort(function(a, b) {
    let r = 0;
    if (librarySort === 'name') r = a.name.toLowerCase().localeCompare(b.name.toLowerCase());
    else if (librarySort === 'size') r = a.size - b.size;
    else if (librarySort === 'type') r = a.type.localeCompare(b.type) || a.name.toLowerCase().localeCompare(b.name.toLowerCase());
    else if (librarySort === 'duration') r = a.dur - b.dur;
    else r = a.mod - b.mod;
    return libraryDesc ? -r : r;
  });
  return list;
}

function renderLibrary() {
  const list = libraryVisible();
  window.__libraryShown = list;
  document.getElementById('libraryCount').textContent = 'Count: ' + list.length;
  let html = '';
  for (let i = 0; i < list.length; i++) {
    const it = list[i];
    const sub = [libraryDate(it.mod), formatSize(it.size)];
    if (it.kind !== 'other') {
      const d = libraryDuration(it.dur);
      if (d) sub.push(d);
    } else {
      sub.push(it.type);
    }
    html += '<div class="card libRow" data-i="' + i + '" onclick="libraryRowTap(' + i + ')" style="display:flex;align-items:center;gap:10px;margin-bottom:8px;cursor:pointer;">' +
      '<div style="flex:0 0 auto;width:30px;display:flex;align-items:center;justify-content:center;">' + (it.ext === 'apk' ? iconSvg('phone').replace('<svg class="ico"', '<svg class="ico" preserveAspectRatio="none" style="width:53px;height:38px;margin:0 -12px;flex:none;"') : (fileTypeIcon(it.name) === '\u{1F4C4}' ? '<span style="font-size:27px;line-height:1;">\u{1F4C4}</span>' : iconSvg(libraryIcon(it)).replace('class="ico"', 'class="ico" style="width:30px;height:30px;margin:0;"'))) + '</div>' +
      '<div style="flex:1;min-width:0;"><div class="name" style="word-break:break-word;">' + escapeHtml(it.name) + '</div>' +
      '<div class="meta">' + escapeHtml(sub.join(' · ')) + '</div></div>' +
      '<div style="flex:0 0 auto;display:flex;flex-direction:column;gap:6px;">' +
      '<button onclick="event.stopPropagation();libraryOpenItem(' + i + ')">' + libraryActionLabel(it) + '</button>' +
      '<button class="secondary" onclick="event.stopPropagation();libraryMenu(' + i + ')">More</button></div></div>';
  }
  document.getElementById('libraryList').innerHTML = html;
}

(function() {
  let timer = null, hold = null, fired = false, sx = 0, sy = 0;
  function clearAll() {
    if (timer) { clearTimeout(timer); timer = null; }
    if (hold) { hold.classList.remove('libHold'); hold = null; }
  }
  function rowOf(t) {
    while (t && t !== document) {
      if (t.classList && t.classList.contains('libRow')) return t;
      t = t.parentNode;
    }
    return null;
  }
  document.addEventListener('touchstart', function(e) {
    const row = rowOf(e.target);
    if (!row || e.target.closest('button')) return;
    clearAll();
    fired = false;
    sx = e.touches[0].clientX; sy = e.touches[0].clientY;
    row.classList.add('libHold');
    hold = row;
    timer = setTimeout(function() {
      timer = null; fired = true; window.__libLongAt = Date.now();
      const i = parseInt(row.getAttribute('data-i'), 10);
      if (!isNaN(i)) libraryMenu(i);
      setTimeout(clearAll, 250);
    }, 500);
  }, { passive: true });
  document.addEventListener('touchmove', function(e) {
    if (!hold) return;
    const dx = Math.abs(e.touches[0].clientX - sx), dy = Math.abs(e.touches[0].clientY - sy);
    if (dx > 10 || dy > 10) clearAll();
  }, { passive: true });
  document.addEventListener('touchend', function() { if (!fired) clearAll(); }, { passive: true });
  document.addEventListener('touchcancel', clearAll, { passive: true });
  document.addEventListener('contextmenu', function(e) {
    const row = rowOf(e.target);
    if (row) {
      e.preventDefault();
      const i = parseInt(row.getAttribute('data-i'), 10);
      if (!isNaN(i) && !fired) libraryMenu(i);
    }
  });
})();

function libraryEnc(it) {
  return encodeURIComponent(it.name).replace(/'/g, '%27');
}

function libraryRowTap(i) {
  if (Date.now() - (window.__libLongAt || 0) < 900) return;
  libraryOpenItem(i);
}

function libraryOpenItem(i) {
  const it = (window.__libraryShown || [])[i];
  if (!it) return;
  const base = it.t + '/' + it.f + '/' + libraryEnc(it);
  const textExt = ['nfo', 'txt', 'log', 'md', 'diz', 'srt', 'vtt', 'ass', 'ssa', 'sub', 'sfv', 'm3u', 'cue',
    'xml', 'json', 'csv', 'ini', 'conf', 'cfg', 'yml', 'yaml', 'properties', 'html', 'htm', 'css', 'js'];
  const imageExt = ['jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp'];
  let url;
  if (it.kind !== 'other') url = '/stream/' + base;
  else if (textExt.indexOf(it.ext) >= 0) url = '/stream/' + base + '.astext';
  else if (imageExt.indexOf(it.ext) >= 0) url = '/stream/' + base;
  else url = '/download/' + base;
  window.open(url, '_blank');
}

function libraryMenu(i) {
  const it = (window.__libraryShown || [])[i];
  if (!it) return;
  const choices = [
    { label: 'Open', hint: 'Opens it in the browser', icon: 'openapp' },
    { label: 'Download', hint: 'Saves a copy to this device', icon: 'download' },
    { label: 'Share', hint: 'Sends a link to another app', icon: 'share' },
    { label: 'Rename', hint: 'Changes the file name', icon: 'edit' },
    { label: 'Delete', hint: 'Removes the file from the phone', icon: 'trashred' }
  ];
  webChoice('File', it.name, choices, function(which) {
    if (which === 0) {
      libraryOpenItem(i);
    } else if (which === 1) {
      window.open('/download/' + it.t + '/' + it.f + '/' + libraryEnc(it), '_blank');
    } else if (which === 2) {
      const absolute = location.origin + '/download/' + it.t + '/' + it.f + '/' + libraryEnc(it);
      if (navigator.share) {
        navigator.share({ title: it.name, url: absolute }).catch(function() {});
      } else {
        webBox('Share', false, '', 'Copy this link and send it from any app.', 'Close', function() { return true; });
        const inp = document.querySelector('#webBoxOverlay input');
        if (inp) { inp.value = absolute; inp.select(); }
      }
    } else if (which === 3) {
      webBox('Rename file', false, 'File name', '', 'Rename', async function(value) {
        const name = String(value || '').trim();
        if (!name) return 'Name cannot be empty';
        const res = await api('/api/library_rename', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ index: String(it.t), file: String(it.f), name: name })
        });
        const data = await res.json();
        if (!data.ok) return data.error || 'Could not rename file';
        setTimeout(loadLibrary, 900);
        return true;
      });
      const inp = document.querySelector('#webBoxOverlay input');
      if (inp) {
        inp.value = it.name;
        inp.focus();
        const dot = it.name.lastIndexOf('.');
        try { inp.setSelectionRange(0, dot > 0 ? dot : it.name.length); } catch (e) {}
      }
    } else if (which === 4) {
      webBox('Delete file?', null, '', it.name, 'Delete', async function() {
        const res = await api('/api/torrent_file_delete', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ index: String(it.t), file: String(it.f) })
        });
        const data = await res.json();
        if (!data.ok) return data.error || 'Could not delete file';
        loadLibrary();
        return true;
      });
    }
  });
}

document.getElementById('libraryBtn').addEventListener('click', function() {
  if (libraryOpen) closeLibrary(); else openLibrary();
});

document.getElementById('rssBtn').addEventListener('click', function() {
  if (rssOpen) closeRss(); else openRss();
});

function openRss() {
  closeAllFeaturePanels();
  rssOpen = true;
  document.getElementById('rssPanel').style.display = 'block';
  loadRssFeeds();
}

function closeRss() {
  rssOpen = false;
  rssWindowFeed = null;
  document.getElementById('rssPanel').style.display = 'none';
  document.getElementById('rssFeedPanel').style.display = 'none';
  document.getElementById('rssEditPanel').style.display = 'none';
}

document.getElementById('rssIntervalSelect').addEventListener('change', async function(e) {
  try {
    await api('/api/rss/interval', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ minutes: String(e.target.value) })
    });
  } catch (e) {}
});

document.getElementById('rssRefreshAllBtn').addEventListener('click', async function() {
  setBusyText(document.getElementById('rssStatus'), 'Refreshing...');
  try {
    const res = await api('/api/rss/refresh', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ feed: '' })
    });
    const data = await res.json();
    document.getElementById('rssStatus').textContent = data.ok
      ? (data.feedsOk + ' feed(s) ok, ' + data.feedsFailed + ' failed, ' + data.newItems + ' new item(s)')
      : (data.error || 'Refresh failed');
  } catch (e) {
    document.getElementById('rssStatus').textContent = 'Refresh failed';
  }
  loadRssFeeds();
});

document.getElementById('rssAddFeedBtn').addEventListener('click', function() { openRssEdit(null); });

async function loadRssFeeds() {
  if (!rssOpen) return;
  try {
    const res = await api('/api/rss/feeds');
    const data = await res.json();
    if (!data.ok) return;

    rssFeeds = data.feeds || [];
    document.getElementById('rssIntervalSelect').value = String(data.intervalMinutes);
    if (data.refreshing) setBusyText(document.getElementById('rssStatus'), 'Refreshing...');
    else document.getElementById('rssStatus').textContent = (rssFeeds.length === 0 ? 'No feeds yet' : '');

    renderRssFeeds();
  } catch (e) {}
}

function rssFeedByUrl(url) {
  for (let k = 0; k < rssFeeds.length; k++) {
    if (rssFeeds[k].feed === url) return k;
  }
  return -1;
}

function renderRssFeeds() {
  const container = document.getElementById('rssFeedList');

  container.innerHTML = rssFeeds.map(function(f, i) {
    const last = f.lastRefresh ? new Date(f.lastRefresh).toLocaleString() : 'not refreshed yet';

    // A tap anywhere on the card opens the feed; press and hold gives the
    // small menu. The buttons keep their own taps.
    return '<div class="card rssCard" data-rss-index="' + i + '" style="cursor:pointer;">' +
      '<div class="rssHead">' + siteIcon(rssHostOf(f.feed), 44, iconSvg('rss')) +
        '<div class="rssTxt"><div class="name">' + escapeHtml(f.title) + '</div>' +
        '<div class="meta" style="word-break:break-all;">' + escapeHtml(f.feed) + '</div></div></div>' +
      '<div class="meta">' + f.itemCount + ' item(s) &bull; updated ' + escapeHtml(last) + '</div>' +
      '<div class="rssAutoRow" data-rss-auto="' + i + '"><span>Auto-download</span>' +
        '<span class="swt' + (f.autoDownload ? ' on' : '') + '"><b>' + (f.autoDownload ? 'ON' : 'OFF') + '</b><i></i></span></div>' +
      '<div class="actions">' +
        '<button class="secondary" onclick="event.stopPropagation();rssOpenFeed(' + i + ')">Open</button>' +
        '<button class="secondary" onclick="event.stopPropagation();rssRefreshFeed(' + i + ')">' + iconSvg('refresh') + 'Refresh</button>' +
      '</div>' +
    '</div>';
  }).join('');

  if (rssWindowFeed !== null) renderRssFeedWindow();
}

// Taps and long presses on the feed cards and on the items of an open feed.
(function() {
  let pressTimer = null;
  let startX = 0;
  let startY = 0;

  function stop() {
    if (pressTimer) { clearTimeout(pressTimer); pressTimer = null; }
  }

  function target(e) {
    if (!e.target || !e.target.closest) return null;
    const feedList = document.getElementById('rssFeedList');
    const itemList = document.getElementById('rssFeedItems');
    if (e.target.closest('.rssAutoRow')) return null;
    const card = e.target.closest('.rssCard');
    if (card && feedList && feedList.contains(card)) return { kind: 'feed', el: card };
    const row = e.target.closest('.rssItemRow');
    if (row && itemList && itemList.contains(row)) return { kind: 'item', el: row };
    return null;
  }

  function fire(t) {
    rssSuppressClickUntil = Date.now() + 900;
    if (t.kind === 'feed') rssFeedMenu(Number(t.el.getAttribute('data-rss-index')));
    else rssItemMenu(Number(t.el.getAttribute('data-item-index')));
  }

  document.addEventListener('touchstart', function(e) {
    stop();
    const t = target(e);
    if (!t || !e.touches || e.touches.length !== 1) return;
    startX = e.touches[0].clientX;
    startY = e.touches[0].clientY;
    pressTimer = setTimeout(function() { pressTimer = null; fire(t); }, 550);
  }, { passive: true });

  document.addEventListener('touchmove', function(e) {
    if (!pressTimer || !e.touches || !e.touches[0]) return;
    if (Math.abs(e.touches[0].clientX - startX) > 10 || Math.abs(e.touches[0].clientY - startY) > 10) stop();
  }, { passive: true });
  document.addEventListener('touchend', stop, { passive: true });
  document.addEventListener('touchcancel', stop, { passive: true });

  document.addEventListener('contextmenu', function(e) {
    const t = target(e);
    if (!t) return;
    e.preventDefault();
    stop();
    if (!document.getElementById('webChoiceOverlay')) fire(t);
  });

  document.getElementById('rssFeedList').addEventListener('click', function(e) {
    if (Date.now() < rssSuppressClickUntil) return;
    const auto = e.target.closest ? e.target.closest('.rssAutoRow') : null;
    if (auto) {
      // The pressed look stays on the switch while the confirm box is open.
      auto.classList.remove('nodelay');
      auto.classList.add('hold');
      const holdTimer = setInterval(function() {
        if (!document.getElementById('webBoxOverlay')) {
          clearInterval(holdTimer);
          // Back to normal right away (no fade delay) once the box is closed.
          auto.classList.add('nodelay');
          auto.classList.remove('hold');
        }
      }, 50);
      rssCardAuto(Number(auto.getAttribute('data-rss-auto')));
      return;
    }
    const card = e.target.closest ? e.target.closest('.rssCard') : null;
    if (!card) return;
    rssOpenFeed(Number(card.getAttribute('data-rss-index')));
  });
})();

// The "turn on auto-download" question, with the box that also adds the items
// already in the list. applyFn(alsoExisting) does the work.
function rssAutoOnBox(f, applyFn) {
  const refreshOff = document.getElementById('rssIntervalSelect').value === '0';
  webBox('Auto-download new items?', null, '',
    'Every new item that appears in this feed from now on is added to your downloads automatically. ' +
    'Items already in the feed are not added unless you tick the box below.' +
    (refreshOff ? ' Auto refresh is Off, so new items are only found when you tap Refresh now.' : '') +
    ' ' + f.feed,
    'Turn on',
    async function() {
      const chk = document.getElementById('webAutoExisting');
      await applyFn(!!(chk && chk.checked));
      return true;
    });
  const n = f.pendingCount || 0;
  if (n > 0) {
    const ov = document.getElementById('webBoxOverlay');
    const box = ov ? ov.firstChild : null;
    if (box && box.lastChild) {
      const wrap = document.createElement('label');
      wrap.style.cssText = 'display:flex;align-items:center;gap:10px;background:#2C2E33;padding:10px 12px;margin-top:12px;cursor:pointer;font-size:14px;';
      wrap.innerHTML = '<input type="checkbox" id="webAutoExisting" style="width:20px;height:20px;margin:0;flex:none;"><span>' + (n === f.itemCount ? 'Also add the ' + n + ' item(s) already in the list' : 'Also add the ' + n + ' of the ' + f.itemCount + ' item(s) already in the list') + '</span>';
      const note = document.createElement('div');
      note.style.cssText = 'font-size:12px;color:#9AA4B2;margin-top:6px;';
      note.textContent = 'Only items that match the feed filter. Items you already added are skipped.';
      box.insertBefore(wrap, box.lastChild);
      box.insertBefore(note, box.lastChild);
    }
  }
}

async function rssAddExistingNow(feed) {
  try {
    await api('/api/rss/add_existing', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ feed: feed })
    });
  } catch (e) {}
}

// The Auto-download switch on a feed card. Asks first, both ways; the switch
// only changes when the question is confirmed.
function rssCardAuto(i) {
  const f = rssFeeds[i];
  if (!f) return;
  const turnOn = !f.autoDownload;

  async function apply(alsoExisting) {
    try {
      await api('/api/rss/set_auto', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ feed: f.feed, enabled: turnOn ? 'true' : 'false' })
      });
    } catch (e) {}
    if (turnOn && alsoExisting) await rssAddExistingNow(f.feed);
    await loadRssFeeds();
  }

  if (turnOn) {
    rssAutoOnBox(f, apply);
  } else {
    webBox('Turn off auto-download?', null, '',
      'New items in this feed will no longer be added to your downloads automatically. ' + f.feed,
      'Turn off',
      async function() { await apply(false); return true; });
  }
}

// Press and hold a feed card: Refresh / Open / Edit / Remove (as in the app).
function rssFeedMenu(i) {
  const f = rssFeeds[i];
  if (!f) return;
  webChoice('RSS feed', f.title, [
    { label: 'Refresh', hint: '', icon: 'refresh' },
    { label: 'Open', hint: '', icon: 'folder' },
    { label: 'Edit', hint: '', icon: 'edit' },
    { label: 'Forget added items', hint: '', icon: 'recheck' },
    { label: 'Remove', hint: '', icon: 'trashred' }
  ], function(which) {
    if (which === 0) rssRefreshFeed(i);
    else if (which === 1) rssOpenFeed(i);
    else if (which === 2) openRssEdit(f.feed);
    else if (which === 3) rssConfirmForgetAdded(f.feed);
    else if (which === 4) rssConfirmRemove(f.feed);
  });
}

// Clears the "Added" marks of a feed (after a question).
function rssConfirmForgetAdded(feed) {
  webBox('Forget added items?', null, '',
    'The "Added" marks of this feed are cleared, so those items can be added again. ' +
    'Auto-download will not download them by itself. Torrents already in your list are not touched. ' + feed,
    'Forget',
    async function() {
      try {
        await api('/api/rss/forget_added', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ feed: feed })
        });
      } catch (e) {}
      delete rssItemsByFeed[feed];
      await loadRssFeeds();
      if (rssWindowFeed === feed) await rssToggleItemsReload(feed);
      return true;
    });
}

// Press and hold an item: open its page / copy its link.
function rssItemMenu(i) {
  if (rssWindowFeed === null) return;
  const item = (rssItemsByFeed[rssWindowFeed] || [])[i];
  if (!item) return;

  const choices = [];
  const actions = [];

  if (item.webPage) {
    choices.push({ label: 'Open on the torrent website', hint: 'Opens the page in a new tab', icon: 'connection' });
    actions.push(function() { window.open(item.webPage, '_blank'); });
  }

  const link = item.link || item.webPage || '';

  if (link) {
    const isMagnet = link.toLowerCase().indexOf('magnet:') === 0;
    choices.push({ label: isMagnet ? 'Copy magnet link' : 'Copy link', hint: 'Copies it to the clipboard', icon: 'copy' });
    actions.push(async function() {
      const ok = await copyText(link);
      if (ok) document.getElementById('rssFeedStatus').textContent = 'Link copied';
      else window.prompt('Copy this manually:', link);
    });
  }

  if (choices.length === 0) {
    document.getElementById('rssFeedStatus').textContent = 'This item has no web page or link';
    return;
  }

  webChoice('Feed item', item.title, choices, function(which) { actions[which](); });
}

// ---- the feed in its own window -------------------------------------
async function rssOpenFeed(i) {
  const f = rssFeeds[i];
  if (!f) return;

  rssWindowFeed = f.feed;
  document.getElementById('rssPanel').style.display = 'none';
  document.getElementById('rssEditPanel').style.display = 'none';
  document.getElementById('rssFeedPanel').style.display = 'block';
  window.scrollTo(0, 0);

  renderRssFeedWindow();
  rssWindowIdleStatus();

  if (!rssItemsByFeed[f.feed]) await rssToggleItemsReload(f.feed);
}

function closeRssFeed() {
  rssWindowFeed = null;
  document.getElementById('rssFeedPanel').style.display = 'none';
  document.getElementById('rssPanel').style.display = 'block';
  loadRssFeeds();
}

function rssWindowIdleStatus() {
  const k = rssFeedByUrl(rssWindowFeed);
  if (k < 0) return;
  const f = rssFeeds[k];
  const last = f.lastRefresh ? new Date(f.lastRefresh).toLocaleString() : 'not refreshed yet';
  document.getElementById('rssFeedStatus').textContent =
    f.itemCount + ' item(s) • Auto-download: ' + (f.autoDownload ? 'On' : 'Off') + ' • ' + (f.lastRefresh ? 'updated ' + last : last);
}

function renderRssFeedWindow() {
  const k = rssFeedByUrl(rssWindowFeed);
  if (k < 0) { closeRssFeed(); return; }

  const f = rssFeeds[k];
  const items = rssItemsByFeed[f.feed];

  document.getElementById('rssFeedTitle').textContent = f.title;
  document.getElementById('rssFeedUrl').textContent = f.feed;
  document.getElementById('rssFeedRefreshBtn').innerHTML = iconSvg('refresh') + 'Refresh';
  document.getElementById('rssFeedAutoBtn').textContent = 'Auto-download: ' + (f.autoDownload ? 'On' : 'Off');

  const addAll = document.getElementById('rssFeedAddAllBtn');
  addAll.textContent = 'Add all (' + (items ? items.length : f.itemCount) + ')';
  addAll.disabled = !items || items.length === 0;

  const list = document.getElementById('rssFeedItems');

  if (!items) {
    list.innerHTML = '<div class="meta"><span class="metaSpin"></span>Loading items...<div class="metaBar"><i></i></div></div>';
    return;
  }

  if (items.length === 0) {
    list.innerHTML = '<div class="meta" style="padding:12px 0;">No items yet. Tap Refresh.</div>';
    return;
  }

  list.innerHTML = items.map(function(item, n) {
    const meta = [];
    if (item.sizeText) meta.push(escapeHtml(item.sizeText));
    if (item.added) meta.push('✔ Added');

    return '<div class="card rssItemRow" data-item-index="' + n + '" style="display:flex;align-items:center;gap:10px;margin:8px 0;">' +
      '<div style="flex:1;min-width:0;">' +
        '<div class="name" style="font-size:15px;word-break:break-word;">' + escapeHtml(item.title) + '</div>' +
        (meta.length ? '<div class="meta">' + meta.join(' &bull; ') + '</div>' : '') +
      '</div>' +
      '<button style="width:88px;flex:none;" onclick="rssAddItem(' + k + ', ' + n + ')">' + (item.added ? 'Added' : 'Add') + '</button>' +
    '</div>';
  }).join('');
}

async function rssToggleItemsReload(feed) {
  try {
    const res = await api('/api/rss/items?feed=' + encodeURIComponent(feed));
    const data = await res.json();
    rssItemsByFeed[feed] = data.ok ? (data.items || []) : [];
  } catch (e) {}
  renderRssFeeds();
}

// Refreshes one feed, with the same messages as the app.
async function rssDoRefresh(feed) {
  const k = rssFeedByUrl(feed);
  const title = k >= 0 ? rssFeeds[k].title : 'feed';
  const stats = [document.getElementById('rssStatus'), document.getElementById('rssFeedStatus')];
  stats.forEach(function(el) { setBusyText(el, 'Refreshing ' + title + '...', true); });

  let msg;
  try {
    const res = await api('/api/rss/refresh', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ feed: feed })
    });
    const data = await res.json();
    if (!data.ok) msg = data.error || 'Refresh could not run right now.';
    else if (data.feedsFailed > 0) msg = 'Could not refresh this feed. See the Execution Log.';
    else if (data.newItems > 0) msg = 'Refreshed: ' + data.newItems + ' new item(s).';
    else msg = 'Refreshed, no new items.';
  } catch (e) {
    msg = 'Refresh could not run right now.';
  }

  delete rssItemsByFeed[feed];
  await loadRssFeeds();
  if (rssWindowFeed === feed) await rssToggleItemsReload(feed);
  stats.forEach(function(el) { el.textContent = msg; });
}

function rssRefreshFeed(i) {
  const f = rssFeeds[i];
  if (f) rssDoRefresh(f.feed);
}

function rssWindowRefresh() {
  if (rssWindowFeed !== null) rssDoRefresh(rssWindowFeed);
}

function rssWindowAddAll() {
  const k = rssFeedByUrl(rssWindowFeed);
  if (k >= 0) rssAddAll(k);
}

// Auto-download on/off. Turning it on asks first, because from then on the
// app adds torrents by itself.
function rssWindowToggleAuto() {
  const k = rssFeedByUrl(rssWindowFeed);
  if (k < 0) return;
  const f = rssFeeds[k];

  async function setAuto(on, alsoExisting) {
    try {
      await api('/api/rss/set_auto', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ feed: f.feed, enabled: on ? 'true' : 'false' })
      });
    } catch (e) {}
    if (on && alsoExisting) await rssAddExistingNow(f.feed);
    await loadRssFeeds();
    rssWindowIdleStatus();
    document.getElementById('rssFeedStatus').textContent = 'Auto-download turned ' + (on ? 'on' : 'off');
  }

  if (f.autoDownload) { setAuto(false); return; }

  rssAutoOnBox(f, function(alsoExisting) { return setAuto(true, alsoExisting); });
}

function rssWindowRemove() {
  if (rssWindowFeed !== null) rssConfirmRemove(rssWindowFeed);
}

function rssConfirmRemove(feed) {
  webBox('Remove RSS feed?', null, '',
    'This feed and its saved items will be removed: ' + feed,
    'Remove',
    async function() {
      try {
        await api('/api/rss/remove_feed', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ feed: feed })
        });
      } catch (e) {}

      delete rssItemsByFeed[feed];
      if (rssWindowFeed === feed) {
        rssWindowFeed = null;
        document.getElementById('rssFeedPanel').style.display = 'none';
        document.getElementById('rssPanel').style.display = 'block';
      }
      await loadRssFeeds();
      document.getElementById('rssStatus').textContent = 'Feed removed';
      return true;
    }, true);
}

// ---- Add feed / Edit feed screen -------------------------------------
function openRssEdit(feed) {
  rssEditFeed = feed;
  const k = feed ? rssFeedByUrl(feed) : -1;
  const f = k >= 0 ? rssFeeds[k] : null;

  document.getElementById('rssEditHeading').textContent = f ? 'Edit feed' : 'Add feed';
  document.getElementById('rssEditTitle').value = f ? (f.customTitle || '') : '';
  document.getElementById('rssEditUrl').value = f ? f.feed : '';
  document.getElementById('rssEditAuto').checked = !!(f && f.autoDownload);
  document.getElementById('rssEditFilter').value = f ? (f.filter || '') : '';
  document.getElementById('rssEditRegex').checked = !!(f && f.filterRegex);
  document.getElementById('rssEditMsg').textContent = '';
  document.getElementById('rssEditSaveBtn').innerHTML = iconSvg('save') + 'Save';

  document.getElementById('rssPanel').style.display = 'none';
  document.getElementById('rssFeedPanel').style.display = 'none';
  document.getElementById('rssEditPanel').style.display = 'block';
  window.scrollTo(0, 0);
}

async function closeRssEdit() {
  rssEditFeed = null;
  rssWindowFeed = null;
  document.getElementById('rssEditPanel').style.display = 'none';
  document.getElementById('rssFeedPanel').style.display = 'none';
  document.getElementById('rssPanel').style.display = 'block';
  await loadRssFeeds();
}

async function rssEditSave() {
  const msg = document.getElementById('rssEditMsg');
  const url = document.getElementById('rssEditUrl').value.trim();
  msg.textContent = '';

  if (!url) { msg.textContent = 'Enter a feed URL'; return; }

  const adding = rssEditFeed === null;

  try {
    const res = await api('/api/rss/save_feed', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        old: rssEditFeed || '',
        url: url,
        title: document.getElementById('rssEditTitle').value,
        auto: document.getElementById('rssEditAuto').checked ? 'true' : 'false',
        filter: document.getElementById('rssEditFilter').value,
        regex: document.getElementById('rssEditRegex').checked ? 'true' : 'false'
      })
    });
    const data = await res.json();
    if (!data.ok) { msg.textContent = data.error || 'Could not save the feed'; return; }
  } catch (e) {
    msg.textContent = 'Could not save the feed';
    return;
  }

  await closeRssEdit();
  document.getElementById('rssStatus').textContent = adding ? 'Feed added' : 'Feed saved';
}

// Resolves an RSS item (without adding it yet) and routes it into the
// SAME magnet/file-selection flow as the manual Add box and Online
// Search Add button, exactly like RssManager.resolveItemForSelection is
// used in the app - nothing is handed to the engine until the user
// commits to downloading it, at which point rssMarkAdded below is
// called so "Added" reflects real intent, same as the app.
async function rssAddItem(feedIndex, i) {
  const feed = rssFeeds[feedIndex].feed;
  const item = (rssItemsByFeed[feed] || [])[i];
  if (!item) return;

  try {
    const res = await api('/api/rss/resolve_item', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ feed: feed, title: item.title, link: item.link, sizeText: item.sizeText, page: item.page })
    });
    const data = await res.json();
    if (!data.ok) { alert('Could not add: ' + (data.error || 'unknown error')); return; }

    // Only marked "Added" once the user actually submits the file-
    // selection panel (pendingSubmitCallback, consumed by submitUpload),
    // not the moment the panel opens - mirrors the app only calling
    // RssManager.markItemAdded from inside that screen's own success path.
    pendingSubmitCallback = function() { rssMarkAdded(feed, item); };

    if (data.kind === 'magnet') {
      const added = await addMagnetByValue(data.magnet);
      if (!added) pendingSubmitCallback = null;
    } else if (data.kind === 'torrent') {
      openUploadFilesForPath(data.path, data.files || [], data.hash);
    }
  } catch (e) {
    alert('Could not add item');
  }
}

async function rssMarkAdded(feed, item) {
  try {
    await api('/api/rss/mark_added', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ feed: feed, title: item.title, link: item.link, sizeText: item.sizeText, page: item.page })
    });
  } catch (e) {}
  rssToggleItemsReload(feed);
}

async function rssAddAll(feedIndex) {
  const feed = rssFeeds[feedIndex].feed;
  const items = (rssItemsByFeed[feed] || []).filter(function(it) { return !it.added; });
  if (items.length === 0) { alert('Nothing new to add'); return; }

  webBox('Add all items?', null, '',
    'Add all ' + items.length + ' item(s) of this feed to your downloads? Items that are already in your list are skipped. ' + feed,
    'Add all',
    async function() { rssRunAddAll(feed, items); return true; });
}

async function rssRunAddAll(feed, items) {
  for (const item of items) {
    try {
      const res = await api('/api/rss/resolve_item', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ feed: feed, title: item.title, link: item.link, sizeText: item.sizeText, page: item.page })
      });
      const data = await res.json();
      if (data.ok && data.kind === 'magnet') {
        await addMagnetByValue(data.magnet);
        await submitUpload(false);
        await rssMarkAdded(feed, item);
      } else if (data.ok && data.kind === 'torrent') {
        openUploadFilesForPath(data.path, data.files || [], data.hash);
        await submitUpload(false);
        await rssMarkAdded(feed, item);
      }
    } catch (e) {}
  }
}

function rssOpenItemPage(feedIndex, i) {
  const feed = rssFeeds[feedIndex].feed;
  const item = (rssItemsByFeed[feed] || [])[i];
  if (!item || !item.webPage) return;
  window.open(item.webPage, '_blank');
}

document.getElementById('addBtn').addEventListener('click', async function() {
  const input = document.getElementById('magnetInput');
  const magnet = input.value.trim();
  if (!magnet) return;
  // A web link to a .torrent file: the phone downloads it, then the same
  // file-selection panel as "Upload .torrent" opens.
  if (/^https?:\/\//i.test(magnet)) {
    try {
      const res = await api('/api/fetch_torrent_url', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ url: magnet })
      });
      const data = await res.json();
      if (!data.ok) {
        alert(data.alreadyAdded ? (data.message || 'Torrent already added') : 'Could not add: ' + (data.error || 'unknown error'));
        if (data.alreadyAdded) input.value = '';
        return;
      }
      openUploadFilesForPath(data.path, data.files || [], data.hash);
      input.value = '';
    } catch (e) {
      alert('Could not download the link');
    }
    return;
  }
  const ok = await addMagnetByValue(magnet);
  if (ok) input.value = '';
});

// Shared by the manual "Add" box above and the Online Search "Add"
// button below - both just need to hand a magnet URI to the SAME
// metadata-fetch + file-selection flow (add_magnet_metadata, then
// pollMagnetFiles/renderUploadFiles), never add directly.
async function addMagnetByValue(magnet) {
  if (!magnet) return false;

  try {
    const res = await api('/api/add_magnet_metadata', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ magnet: magnet })
    });
    const data = await res.json();
    if (!data.ok) {
      alert(data.alreadyAdded ? (data.message || 'Torrent already added') : 'Could not add: ' + (data.error || 'unknown error'));
      return false;
    }

    pendingMode = 'magnet';
    pendingMagnetIndex = data.index;
    pendingMagnetValue = data.magnet;

    startMetaAnim();
    document.getElementById('uploadFileList').innerHTML = '';
    document.getElementById('uploadPanel').style.display = 'block';
    notePanelOpened();

    pollMagnetFiles();
    return true;
  } catch (e) {
    return false;
  }
}

// Shared by the file-upload box above and the Online Search "Add"
// button below for a result that resolves to a .torrent file instead
// of a magnet - both already have a server-side path + file list, so
// this just opens the same file-selection panel they use.
function openUploadFilesForPath(path, files, hash) {
  pendingMode = 'torrent';
  pendingUploadPath = path;
  window.__pendingTorrentHash = hash || null;
  document.getElementById('uploadPanelTitle').textContent = 'Select files';
  renderUploadFiles(files || []);
  document.getElementById('uploadPanel').style.display = 'block';
  notePanelOpened();
}

// Waiting animation for "Fetching magnet metadata": spinner + cycling
// dots + a sliding bar. Whatever later sets the title's textContent wipes
// these elements, which also ends the dots timer by itself.
function startMetaAnim() {
  const t = document.getElementById('uploadPanelTitle');
  t.innerHTML = '<span class="metaSpin"></span>Fetching magnet metadata' +
    '<span id="metaDots" class="metaDots"></span><div class="metaBar"><i></i></div>';
  let step = 0;
  const timer = setInterval(function() {
    const d = document.getElementById('metaDots');
    if (!d) { clearInterval(timer); return; }
    step = (step + 1) % 4;
    d.textContent = '...'.substring(0, step);
  }, 450);
}

let pendingMode = null; // 'torrent' | 'magnet'
let pendingUploadPath = null;
let pendingMagnetIndex = null;
let pendingMagnetValue = null;
let magnetPollTimer = null;

function pollMagnetFiles() {
  api('/api/magnet_files?index=' + pendingMagnetIndex)
    .then(function(res) { return res.json(); })
    .then(function(data) {
      if (pendingMode !== 'magnet') return; // cancelled while this was in flight

      if (data.ok && data.ready) {
        document.getElementById('uploadPanelTitle').textContent = 'Select files';
        renderUploadFiles(data.files || []);
      } else {
        magnetPollTimer = setTimeout(pollMagnetFiles, 2000);
      }
    })
    .catch(function() {
      magnetPollTimer = setTimeout(pollMagnetFiles, 2000);
    });
}

document.getElementById('uploadBtn').addEventListener('click', async function() {
  const input = document.getElementById('torrentFileInput');
  const file = input.files && input.files[0];
  if (!file) { alert('Choose a .torrent file first'); return; }

  try {
    const bytes = await file.arrayBuffer();
    const res = await api('/api/upload_torrent', {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: bytes
    });
    const data = await res.json();

    if (!data.ok) {
      if (data.alreadyAdded) {
        alert(data.message || 'Torrent already added');
        input.value = '';
      } else {
        alert('Could not read torrent: ' + (data.error || 'unknown error'));
      }
      return;
    }

    pendingMode = 'torrent';
    pendingUploadPath = data.path;
    window.__pendingTorrentHash = data.hash || null;
    document.getElementById('uploadPanelTitle').textContent = 'Select files';
    renderUploadFiles(data.files || []);
    document.getElementById('uploadPanel').style.display = 'block';
    notePanelOpened();
  } catch (e) {
    alert('Upload failed');
  }
});

function renderUploadFiles(files) {
  window.__uploadFiles = files;
  window.__uploadSizes = {};
  files.forEach(function(f) { window.__uploadSizes[String(f.index)] = Number(f.size || 0); });
  const streamBtn = document.getElementById('uploadStreamBtn');
  if (streamBtn) streamBtn.style.display =
    (pendingMode === 'magnet' || (pendingMode === 'torrent' && window.__pendingTorrentHash)) ? '' : 'none';
  const list = document.getElementById('uploadFileList');
  list.innerHTML = files.map(function(f) {
    return '<label><input type="checkbox" class="fileCheck" data-index="' + f.index +
      '" checked> ' + fileTypeIcon(f.name) + ' ' + escapeHtml(f.name) + ' (' + formatSize(f.size) + ')</label>';
  }).join('');
}

function setAllFileChecks(checked) {
  document.querySelectorAll('.fileCheck').forEach(function(c) {
    c.checked = checked;
  });
}

async function submitUpload(selectedOnly, streamAfter) {
  if (pendingMode === 'torrent' && !pendingUploadPath) return;
  if (pendingMode === 'magnet' && !pendingMagnetIndex) return;

  let selected = '';

  if (selectedOnly) {
    const checks = document.querySelectorAll('.fileCheck:checked');
    const indexes = Array.from(checks).map(function(c) { return c.dataset.index; });
    if (indexes.length === 0 && !streamAfter) { alert('Select at least one file'); return; }
    // Stream with nothing ticked streams from every file (same as the app).
    selected = indexes.join(',');
  }

  // Same low-disk-space warning the app shows, unless the box is ticked.
  const ignoreBox = document.getElementById('ignoreLowSpaceChk');
  // Warn when the download would push free space under the low-space limit.
  const sizes = window.__uploadSizes || {};
  let needed = 0;
  if (selected) {
    selected.split(',').forEach(function(i) { needed += (sizes[i] || 0); });
  } else {
    Object.keys(sizes).forEach(function(i) { needed += sizes[i]; });
  }
  if (window.__freeBytes && (window.__freeBytes - needed) < (window.__thresholdBytes || 0) &&
      !(ignoreBox && ignoreBox.checked)) {
    const ok = confirm('Low Disk Space\n\nOnly ' + (window.__freeText || 'a little') +
      ' free on this device. ' +
      (streamAfter ? 'The files you selected need ' : 'This download needs ') + formatSize(needed) +
      (streamAfter ? '. Streaming downloads all of them, so it may fail if space runs out. Stream anyway?'
                   : ' and may fail if space runs out. Continue anyway?'));
    if (!ok) return;
  }

  const streamIndex = pendingMagnetIndex;
  const uploadMode = pendingMode;
  const uploadHash = window.__pendingTorrentHash;

  // Stream: pick the file and answer any low-space question BEFORE the
  // torrent is added, so cancelling leaves nothing added.
  let streamFileIndex = null;
  if (streamAfter) {
    const chosenList = selected ? selected.split(',') : null;
    const pool = (window.__uploadFiles || []).filter(function(f) {
      return !chosenList || chosenList.indexOf(String(f.index)) >= 0;
    });
    const bySize = function(a, b) { return Number(b.size || 0) - Number(a.size || 0); };
    const vids = pool.filter(function(f) { return fileKind(f.name) === 'video'; }).sort(bySize);
    const auds = pool.filter(function(f) { return fileKind(f.name) === 'audio'; }).sort(bySize);
    const pick = vids.length ? vids[0] : (auds.length ? auds[0] : null);
    if (!pick) { alert('No video or audio file found to stream.'); return; }
    streamFileIndex = pick.index;
    if (uploadMode === 'magnet') try {
      const r = await api('/api/stream_check?index=' + streamIndex + '&file=' + pick.index);
      const d = await r.json();
      if (!d.ok) {
        if (d.low) {
          if (!confirm('Low Disk Space\n\n' + (d.error || 'There may not be enough room for this file.') + '\n\nStream anyway?')) return;
          await api('/api/stream_allow?index=' + streamIndex + '&file=' + pick.index);
        } else {
          alert(d.error || 'Cannot stream right now.');
          return;
        }
      }
    } catch (e) {}
  }

  if (pendingMode === 'magnet') {
    await api('/api/confirm_magnet', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ index: String(pendingMagnetIndex), magnet: pendingMagnetValue, selected: selected })
    });
  } else {
    await api('/api/add_torrent_path', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ path: pendingUploadPath, selected: selected,
        sequential: (streamAfter || (document.getElementById('uploadSeqChk') || {}).checked) ? 'true' : 'false',
        firstlast: (document.getElementById('uploadFirstLastChk') || {}).checked ? 'true' : 'false' })
    });
  }

  // Lets a caller (RSS's Add button) know the user actually committed to
  // downloading this, as opposed to just opening the file-selection
  // panel - mirrors the app only calling RssManager.markItemAdded from
  // inside the file-selection screen's own success callback, not the
  // moment the screen opens.
  const callback = pendingSubmitCallback;
  pendingSubmitCallback = null;

  // Stream: turn on sequential download first so the start of the file
  // arrives first, then open the same stream panel the torrent card uses.
  if (pendingMode === 'magnet' && streamIndex) {
    const wantSeq = streamAfter || !!(document.getElementById('uploadSeqChk') || {}).checked;
    const wantFirstLast = !!(document.getElementById('uploadFirstLastChk') || {}).checked;
    const setPiece = async function(setting) {
      try {
        await api('/api/torrent_piece_settings', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ index: String(streamIndex), setting: setting, enabled: 'true' })
        });
      } catch (e) {}
    };
    if (wantSeq) await setPiece('sequential');
    if (wantFirstLast) await setPiece('firstlast');
  }

  // The magnet / hash box is emptied once the torrent is really added.
  const magnetBox = document.getElementById('magnetInput');
  if (magnetBox) magnetBox.value = '';

  resetUploadState();
  refresh();
  if (callback) callback();
  if (streamAfter && streamIndex) streamTorrent(streamIndex, streamFileIndex);

  // Uploaded .torrent: the torrent is added by the service a moment later,
  // so look it up by hash, then open the same stream panel.
  if (streamAfter && uploadMode === 'torrent' && uploadHash && streamFileIndex !== null) {
    for (let k = 0; k < 25; k++) {
      try {
        const r = await api('/api/torrent_index?hash=' + encodeURIComponent(uploadHash));
        const d = await r.json();
        if (d.ok) { streamTorrent(d.index, streamFileIndex); break; }
      } catch (e) {}
      await new Promise(function(res) { setTimeout(res, 700); });
    }
  }
}

let pendingSubmitCallback = null;

// Silent cleanup after a successful submit - unlike cancelUpload(), this
// never removes a paused magnet torrent, since submitUpload() either
// already confirmed it or it was never a magnet to begin with.
function resetUploadState() {
  if (magnetPollTimer) { clearTimeout(magnetPollTimer); magnetPollTimer = null; }
  pendingMode = null;
  pendingUploadPath = null;
  pendingMagnetIndex = null;
  pendingMagnetValue = null;
  document.getElementById('uploadPanel').style.display = 'none';
  document.getElementById('torrentFileInput').value = '';
  notePanelsMaybeClosed();
}

async function cancelUpload() {
  // For a magnet, this torrent was never shown as a card (the server
  // hides it by hash while it's still pending confirmation - see
  // pendingMagnetHashes), so cancelling actually removes it: nothing
  // was ever visibly "added" for the user to see, and nothing should be
  // left behind either.
  if (pendingMode === 'magnet' && pendingMagnetIndex) {
    try { await api('/api/remove/' + pendingMagnetIndex, { method: 'POST' }); } catch (e) {}
  }
  pendingSubmitCallback = null;
  resetUploadState();
  refresh();
}

let openFilesIndex = null;
let openFilesTab = 'files'; // 'files' | 'priority' | 'general' | 'peers' | 'swarmhealth' | 'pieces' | 'trackers' | 'webseeds' | 'statistics' | 'comment'
let lastFilesList = [];

async function toggleFiles(index) {
  const panel = document.getElementById('filesPanel');

  if (openFilesIndex === index) {
    openFilesIndex = null;
    panel.style.display = 'none';
    panel.innerHTML = '';
    notePanelsMaybeClosed();
    return;
  }

  closeAllFeaturePanels();

  openFilesIndex = index;
  openFilesTab = 'general';
  lastFilesList = [];
  panel.style.display = 'block';
  panel.innerHTML = '<div class="name">Files</div><div class="empty"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></div>';
  notePanelOpened();

  try {
    const res = await api('/api/torrent_files?index=' + index);
    const data = await res.json();

    if (openFilesIndex !== index) return; // closed/switched while this was in flight

    if (!data.ok || !data.ready) {
      panel.innerHTML = '<div class="name">Files</div>' +
        '<div class="empty">Not ready yet - still fetching metadata.</div>' +
        '<div class="actions"><button class="secondary" onclick="toggleFiles(' + index + ')">Close</button></div>';
      return;
    }

    lastFilesList = data.files || [];
    renderFilesPanel();
  } catch (e) {
    panel.innerHTML = '<div class="name">Files</div><div class="empty">Could not load files.</div>';
  }
}

// Feature: tab switcher inside the file browser - "Files" (browse/play/
// view/download, unchanged) and "Priority" (choose which files should
// download, even after this torrent was already added, plus each file's
// Seeds/Peers - the Web UI equivalent of MainActivity's "Apply File
// Selection" button and its per-file swarm line). Switching tabs always
// re-renders the panel, which closes any open video/audio/text/image
// viewer - same as closing the whole panel would.
function switchFilesTab(tab) {
  openFilesTab = tab;
  renderFilesPanel();
}

// Pinned Select All / Select None / Apply File Selection bar of the file
// selection tab: stacked (two rows), pinned at the top and again at the
// bottom (above the footer strip) while the list scrolls.
function filePinBar(index, pos) {
  // Sticky offsets are measured from the panel's content box, which excludes
  // its 96px bottom padding: -50px puts the bottom bar just above the status
  // strip, and 56px keeps the top bar below the floating + Add / Refresh buttons.
  const where = (pos === 'top') ? 'top:56px;' : 'bottom:-50px;';
  return '<div style="position:sticky;' + where + 'z-index:35;background:var(--bg);padding:6px 0;margin:0;">' +
    '<div class="actions" style="margin:0 0 6px 0;flex-wrap:nowrap;">' +
      '<button class="secondary" style="flex:1;" onclick="setAllPriorityChecks(true)">' + iconSvg('selectall') + 'Select All</button>' +
      '<button class="secondary" style="flex:1;" onclick="setAllPriorityChecks(false)">' + iconSvg('selectnone') + 'Select None</button>' +
    '</div>' +
    '<div class="actions" style="margin:0;flex-wrap:nowrap;">' +
      '<button style="flex:2;" onclick="applyFilePriorities(' + index + ')">Apply File Selection</button>' +
      '<button class="secondary" style="flex:1;" onclick="toggleFiles(' + index + ')">Close</button>' +
    '</div>' +
  '</div>';
}

function renderFilesPanel() {
  const panel = document.getElementById('filesPanel');
  const index = openFilesIndex;
  if (index === null) return;

  const tabs = '<div class="actions" style="margin-bottom:8px;flex-wrap:wrap;">' +
    '<button class="' + (openFilesTab === 'general' ? '' : 'secondary') + '" onclick="switchFilesTab(\'general\')">' + iconSvg('general') + 'General</button>' +
    '<button class="' + (openFilesTab === 'files' ? '' : 'secondary') + '" onclick="switchFilesTab(\'files\')">' + iconSvg('files') + 'Files</button>' +
    '<button class="' + (openFilesTab === 'priority' ? '' : 'secondary') + '" onclick="switchFilesTab(\'priority\')">' + iconSvg('priority') + 'Priority &amp; Peers</button>' +
    '<button class="' + (openFilesTab === 'peers' ? '' : 'secondary') + '" onclick="switchFilesTab(\'peers\')">' + iconSvg('peers') + 'Peers</button>' +
    '<button class="' + (openFilesTab === 'swarmhealth' ? '' : 'secondary') + '" onclick="switchFilesTab(\'swarmhealth\')">' + iconSvg('swarm') + 'Swarm Health</button>' +
    '<button class="' + (openFilesTab === 'pieces' ? '' : 'secondary') + '" onclick="switchFilesTab(\'pieces\')">' + iconSvg('pieces') + 'Pieces</button>' +
    '<button class="' + (openFilesTab === 'trackers' ? '' : 'secondary') + '" onclick="switchFilesTab(\'trackers\')">' + iconSvg('trackers') + 'Trackers</button>' +
    '<button class="' + (openFilesTab === 'webseeds' ? '' : 'secondary') + '" onclick="switchFilesTab(\'webseeds\')">' + iconSvg('webseeds') + 'Web Seeds</button>' +
    '<button class="' + (openFilesTab === 'statistics' ? '' : 'secondary') + '" onclick="switchFilesTab(\'statistics\')">' + iconSvg('statistics') + 'Statistics</button>' +
    '<button class="' + (openFilesTab === 'comment' ? '' : 'secondary') + '" onclick="switchFilesTab(\'comment\')">' + iconSvg('comment') + 'Comment</button>' +
  '</div>';

  // Plain-text tabs - same shape as the app's own General/Peers/Swarm/
  // Pieces/Trackers/Web Seeds/Statistics/Comment screens: one endpoint
  // per tab, result shown as-is in a <pre>.
  const textTabEndpoints = {
    general: '/api/torrent_general',
    peers: '/api/torrent_peers',
    swarmhealth: '/api/torrent_swarmhealth',
    pieces: '/api/torrent_pieces',
    trackers: '/api/torrent_trackers',
    webseeds: '/api/torrent_webseeds',
    statistics: '/api/torrent_statistics',
    comment: '/api/torrent_comment'
  };

  let body;
  if (openFilesTab === 'priority') {
    const rows = lastFilesList.map(function(f) { return renderPriorityRow(index, f); }).join('');
    // The action buttons sit above the list and stay pinned while
    // scrolling, so a long file list never has to be scrolled to the end.
    body = filePinBar(index, 'top') + rows + filePinBar(index, 'bottom');
  } else if (openFilesTab === 'swarmhealth') {
    // Feature: a small live Seeds/Peers graph above the swarm health
    // text - the app has no such graph (swarm health is text-only
    // there), built in the same visual style as the app's own
    // download/upload SpeedGraphView (rounded dark panel, grid, two
    // smooth gradient-filled lines) so it reads as part of the same app.
    body = '<canvas id="swarmHealthCanvas" width="600" height="420" style="width:100%;height:420px;display:block;margin-bottom:8px;"></canvas>' +
      '<pre id="tabText" style="white-space:pre-wrap;max-height:300px;overflow:auto;background:#0003;padding:8px;border-radius:6px;"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></pre>';
  } else if (openFilesTab === 'pieces') {
    body = '<pre id="tabText" style="white-space:pre-wrap;background:#0003;padding:8px;border-radius:6px;"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></pre>' +
      '<div class="meta" style="margin-top:8px;">' +
        '<span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#4DA3FF;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> downloaded &nbsp; ' +
        '<span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#4CD964;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> downloading &nbsp; ' +
        '<span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#6B7686;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> missing &nbsp; ' +
        '<span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#2C3442;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> skipped (file not selected)' +
      '</div>' +
      '<canvas id="piecesCanvas" width="600" height="10" style="width:100%;display:block;margin-top:6px;"></canvas>';
  } else if (textTabEndpoints[openFilesTab]) {
    // General tab: the piece progress bar goes above the text (hidden
    // until the pieces are known; it stays visible while seeding).
    const generalBar = (openFilesTab === 'general')
      ? '<div id="generalBarBox" style="display:none;margin-bottom:8px;">' +
          '<div id="generalProgressLabel" class="meta" style="margin-bottom:4px;">Progress</div>' +
          '<canvas id="generalPieceBar" width="600" height="34" style="width:100%;height:34px;display:block;"></canvas>' +
          '<div class="meta" style="margin:4px 0 0;font-size:12px;"><span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#2EA8FF;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> Have&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;<span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#00FF6A;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> Downloading&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;<span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#546070;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> Missing<br><span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#8E5A6B;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> Skipped</div>' +
          '<div id="generalAvailLabel" class="meta" style="margin:10px 0 4px;">Availability</div>' +
          '<canvas id="generalAvailBar" width="600" height="34" style="width:100%;height:34px;display:block;"></canvas>' +
          '<div class="meta" style="margin:4px 0 0;font-size:12px;"><span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#FF0030;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> No peers&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;<span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#5C3BFF;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> Some peers&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;<span style="display:inline-block;width:9px;height:9px;margin:0 8px 0 7px;background:#00E1FF;outline:1.5px dashed #ECEFF1;outline-offset:3px;"></span> Most peers</div>' +
        '</div>'
      : '';
    const tabActions = (openFilesTab === 'trackers')
      ? '<div class="actions" style="margin:0 0 8px 0;"><button class="secondary" onclick="openAddTrackers(' + index + ')">' + iconSvg('addtracker') + 'Add Tracker</button></div>'
      : (openFilesTab === 'peers')
        ? '<div class="actions" style="margin:0 0 8px 0;"><button class="secondary" onclick="openAddPeer(' + index + ')">' + iconSvg('addpeer') + 'Add Peer</button></div>'
        : '';
    body = generalBar + tabActions + '<pre id="tabText" style="white-space:pre-wrap;max-height:360px;overflow:auto;background:#0003;padding:8px;border-radius:6px;"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></pre>';
  } else {
    body = '<div class="actions" style="position:sticky;top:56px;z-index:5;background:var(--bg);padding:8px 0;margin:0;">' +
        '<button class="secondary" onclick="toggleFiles(' + index + ')">Close</button>' +
      '</div>' +
      lastFilesList.map(function(f) { return renderFileRow(index, f); }).join('');
  }

  const forceButtons = (openFilesTab === 'general')
    ? '<div class="actions" style="margin-top:8px;">' +
        '<button class="secondary" onclick="forceAction(' + index + ', \'recheck\')">' + iconSvg('recheck') + 'Force Recheck</button>' +
        '<button class="secondary" onclick="forceAction(' + index + ', \'reannounce\')">' + iconSvg('reannounce') + 'Force Reannounce</button>' +
      '</div>'
    : '';

  // Feature: the app's torrent-detail action buttons, on the General tab.
  const detailActions = (openFilesTab === 'general')
    ? '<div class="meta" style="margin-top:12px;">Actions</div>' +
      '<div class="actions">' +
        '<button class="secondary" onclick="copyTorrentInfo(' + index + ', \'magnet\')">' + iconSvg('magnet') + 'Copy Magnet</button>' +
        '<button class="secondary" onclick="shareTorrentMagnet(' + index + ')">' + iconSvg('share') + 'Share Magnet</button>' +
        '<button class="secondary" onclick="copyTorrentInfo(' + index + ', \'hash\')">' + iconSvg('hash') + 'Copy Hash</button>' +
        '<button class="secondary" id="copyHashV2Btn" style="display:none;" onclick="copyTorrentInfo(' + index + ', \'hashv2\')">' + iconSvg('hash') + 'Copy Hash v2</button>' +
        '<button class="secondary" onclick="copyTorrentInfo(' + index + ', \'name\')">' + iconSvg('copy') + 'Copy Name</button>' +
        '<button class="secondary" onclick="copyTorrentInfo(' + index + ', \'comment\')">' + iconSvg('comment') + 'Copy Comment</button>' +
        '<button class="secondary" onclick="copyTorrentInfo(' + index + ', \'path\')">' + iconSvg('folder') + 'Copy Content Path</button>' +
        '<button onclick="doAction(\'pause\', ' + index + ')">' + iconSvg('pause') + 'Pause</button>' +
        '<button onclick="doAction(\'resume\', ' + index + ')">' + iconSvg('play') + 'Resume</button>' +
        '<button class="danger" onclick="deleteTorrentFromDetails(' + index + ')">' + iconSvg('trashred') + 'Delete Torrent</button>' +
      '</div>' +
      '<div class="actions">' +
        '<button class="secondary" id="seqBtn" onclick="togglePieceSetting(' + index + ', \'sequential\')">' + iconSvg('sequential') + 'Sequential Download: ...</button>' +
        '<button class="secondary" id="firstLastBtn" onclick="togglePieceSetting(' + index + ', \'firstlast\')">' + iconSvg('flag') + 'First/Last Piece Priority: ...</button>' +
        '<button class="secondary" id="dhtBtn" onclick="togglePieceSetting(' + index + ', \'dht\')">' + iconSvg('network') + 'DHT: ...</button>' +
        '<button class="secondary" id="pexBtn" onclick="togglePieceSetting(' + index + ', \'pex\')">' + iconSvg('peers') + 'PEX: ...</button>' +
        '<button class="secondary" id="lsdBtn" onclick="togglePieceSetting(' + index + ', \'lsd\')">' + iconSvg('connection') + 'LSD: ...</button>' +
      '</div>' +
      '<div class="actions" style="flex-wrap:nowrap;">' +
        '<button class="secondary" id="annOnBtn" style="flex:1;" onclick="setAnnounceAll(' + index + ', true)">' + iconSvg('announce') + 'Announce to all trackers: On</button>' +
        '<button class="secondary" id="annOffBtn" style="flex:0 0 auto;" onclick="setAnnounceAll(' + index + ', false)">' + iconSvg('poweroff') + 'Off</button>' +
      '</div>' +
      '<div class="actions">' +
        '<button class="secondary" onclick="saveTorrentFileFromDetails(' + index + ')">' + iconSvg('save') + 'Save as .torrent File</button>' +
        '<button class="secondary" onclick="showTorrentFolder(' + index + ')">' + iconSvg('folder') + 'Open Folder</button>' +
      '</div>'
    : '';

  // Feature: per-torrent "Change Save Folder" - same moveTorrentStorage()
  // call the app's own General/Details screen button makes, since this
  // torrent may already have data on disk (never a plain prefs-only
  // change). Lives on the General tab, same place the app puts it.
  const saveFolderRow = (openFilesTab === 'general')
    ? '<div class="meta" style="margin-top:8px;" id="torrentSaveFolderText"><span class="metaSpin"></span>Loading current folder...</div>' +
      '<div class="actions">' +
        '<button class="secondary" onclick="changeTorrentSaveFolder(' + index + ')">' + pictureIcon(SAVEFOLDER_IMG) + 'Change Save Folder</button>' +
      '</div>'
    : '';

  // Priority and Files tabs carry Close at the top (above); the other
  // tabs keep it at the bottom.
  // The text tabs (General, Peers, ...) now carry Close at the top too,
  // pinned while scrolling, so it is always in reach.
  const topClose = (openFilesTab === 'priority' || !(textTabEndpoints[openFilesTab] || openFilesTab === 'swarmhealth'))
    ? ''
    : '<div class="actions" style="position:sticky;top:56px;z-index:5;background:var(--bg);padding:8px 0;margin:0;"><button class="secondary" onclick="toggleFiles(' + index + ')">Close</button></div>';

  // Title row: Pause / Resume and Delete stay in reach at the top right.
  const hdrRow = '<div style="display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:8px;">' +
    '<div class="name" style="margin:0;">Files</div>' +
    '<div class="actions" style="margin:0;flex-wrap:nowrap;">' +
      '<button class="secondary" id="hdrPauseBtn" onclick="toggleTorrentPause(' + index + ')">' + hdrPauseInner(index) + '</button>' +
      '<button class="secondary" aria-label="Delete torrent" title="Delete torrent" onclick="deleteTorrentFromDetails(' + index + ')">' + HDR_TRASH_SVG + '</button>' +
    '</div></div>';
  panel.innerHTML = hdrRow + topClose + tabs + body + forceButtons + detailActions + saveFolderRow;

  if (openFilesTab === 'swarmhealth') {
    swarmHealthHistory = { seeds: [], peers: [] };
    drawSwarmHealthGraph();
  }

  if (openFilesTab === 'general') {
    loadTorrentSaveFolder(index);
    loadPieceSettings(index);
    revealHashV2Button(index);
  }

  if (textTabEndpoints[openFilesTab]) loadTextTab(index, openFilesTab);
}

// Feature: Force Recheck / Force Reannounce - same native calls as
// MainActivity's own buttons. Fire-and-forget (no result to show beyond
// the General tab's own Status field changing), so this just re-loads
// General afterwards, same as the app calling showGeneralTab().
async function forceAction(index, kind) {
  try {
    await api('/api/force_' + kind + '/' + index, { method: 'POST' });
  } catch (e) {}

  if (openFilesIndex === index) {
    openFilesTab = 'general';
    renderFilesPanel();
  }
}

// Feature: per-torrent "Change Save Folder" - shows the folder this
// torrent is currently saved to (its own override if one was set,
// otherwise the global default - same as getSavedSaveFolderForHash() ?:
// getGlobalSaveFolder() in the app) and moves it on request, picked
// graphically through the same folder browser as the global Save
// Folder panel (openFolderPicker).
let torrentSaveFolderCurrentPath = '';

async function loadTorrentSaveFolder(index) {
  const el = document.getElementById('torrentSaveFolderText');
  if (!el) return;
  try {
    const res = await api('/api/torrent_save_folder?index=' + index);
    const data = await res.json();
    if (data.ok) {
      torrentSaveFolderCurrentPath = data.path;
      el.textContent = 'Save Folder: ' + data.path;
    }
  } catch (e) {}
}

function changeTorrentSaveFolder(index) {
  openFolderPicker(torrentSaveFolderCurrentPath, function(path) {
    applyTorrentSaveFolder(index, path);
  });
}

async function applyTorrentSaveFolder(index, path) {
  try {
    const res = await api('/api/torrent_save_folder', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ index: String(index), path: path })
    });
    const data = await res.json();
    if (!data.ok) { alert('Could not change save folder: ' + (data.error || 'unknown error')); return; }
    torrentSaveFolderCurrentPath = path;
    const el = document.getElementById('torrentSaveFolderText');
    if (el) el.textContent = 'Save Folder: ' + path;
    alert('Moving files to ' + path + ' - this may take a moment for large torrents. Check the Execution Log for when it\'s done.');
  } catch (e) {
    alert('Could not change save folder');
  }
}

// Feature: General-tab action buttons (Copy Magnet / Copy Hash, Delete,
// Sequential Download, First/Last Piece Priority, Save as .torrent File,
// Open Folder) - same actions as the app's torrent detail screen.
function copyText(text) {
  if (navigator.clipboard && window.isSecureContext) {
    return navigator.clipboard.writeText(text).then(function() { return true; }).catch(function() { return false; });
  }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    const ok = document.execCommand('copy');
    document.body.removeChild(ta);
    return Promise.resolve(ok);
  } catch (e) {
    return Promise.resolve(false);
  }
}

// "Copy Hash v2" only appears for hybrid / v2 torrents (those that have one).
async function revealHashV2Button(index) {
  try {
    const res = await api('/api/torrent_info?index=' + index);
    const data = await res.json();
    const btn = document.getElementById('copyHashV2Btn');
    if (btn && data.ok && data.hashV2 && data.hashV2 !== 'N/A') btn.style.display = '';
  } catch (e) {}
}

async function copyTorrentInfo(index, what) {
  try {
    const res = await api('/api/torrent_info?index=' + index);
    const data = await res.json();
    const texts = { magnet: data.magnet, hashv2: data.hashV2, hash: data.hash, name: data.name, comment: data.comment, path: data.contentPath };
    const labels = { magnet: 'Magnet copied', hashv2: 'Hash v2 copied', hash: 'Hash copied', name: 'Name copied', comment: 'Comment copied', path: 'Content path copied' };
    const text = texts[what];
    if (!data.ok || !text || text === 'N/A') { alert(what === 'comment' ? 'This torrent has no comment' : 'Not available yet'); return; }
    const ok = await copyText(text);
    if (ok) alert(labels[what] || 'Copied');
    else window.prompt('Copy this manually:', text);
  } catch (e) {
    alert('Could not load the torrent info');
  }
}

// Share the magnet link through the browser's share sheet (phones and
// some desktop browsers, HTTPS pages only). Where sharing is not available
// the link is copied instead.
// Selection menu "Share Magnet Link": the magnet links of every selected
// torrent, one per line (same as the app). Torrents whose magnet is not
// ready yet are skipped and reported.
async function shareSelectedMagnets() {
  if (selectedTorrents.size === 0) { alert('No torrents selected'); return; }

  const indexes = Array.from(selectedTorrents).sort(function(a, b) { return a - b; });
  const magnets = [];
  let skipped = 0;

  for (const index of indexes) {
    try {
      const res = await api('/api/torrent_info?index=' + index);
      const data = await res.json();
      if (data.ok && data.magnet && String(data.magnet).indexOf('magnet:') === 0) magnets.push(data.magnet);
      else skipped++;
    } catch (e) {
      skipped++;
    }
  }

  if (magnets.length === 0) { alert('No magnet links ready yet'); return; }

  const text = magnets.join('\n');

  if (navigator.share) {
    try {
      await navigator.share({ title: 'Magnet links', text: text });
    } catch (e) {
      // closed without sharing
    }
  } else {
    const ok = await copyText(text);
    if (ok) alert('Sharing is not available in this browser - ' + magnets.length + ' magnet link(s) copied instead');
    else window.prompt('Copy this manually:', text);
  }

  if (skipped > 0) alert(magnets.length + ' of ' + (magnets.length + skipped) + ' shared, ' + skipped + ' not ready');
}

async function shareTorrentMagnet(index) {
  try {
    const res = await api('/api/torrent_info?index=' + index);
    const data = await res.json();
    if (!data.ok || !data.magnet) { alert('Not available yet'); return; }
    if (navigator.share) {
      try {
        await navigator.share({ title: 'Magnet link', text: data.magnet });
      } catch (e) {
        // closed without sharing
      }
      return;
    }
    const ok = await copyText(data.magnet);
    if (ok) alert('Sharing is not available in this browser - magnet copied instead');
    else window.prompt('Copy this manually:', data.magnet);
  } catch (e) {
    alert('Could not load the torrent info');
  }
}

// One box with three clear choices. Closing it any other way (tapping
// outside it, the Back key, Escape) counts as Cancel, so nothing is removed
// unless a Remove button was pressed.
function askRemoveChoice() {
  return new Promise(function(resolve) {
    const back = document.createElement('div');
    back.id = 'removeChoiceOverlay';
    back.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;background:rgba(0,0,0,0.6);z-index:100000;display:flex;align-items:center;justify-content:center;padding:16px;';
    const card = document.createElement('div');
    card.style.cssText = 'background:#2B2E36;border-radius:14px;padding:20px;max-width:420px;width:100%;color:#fff;box-sizing:border-box;';
    card.innerHTML =
      '<div style="font-size:20px;font-weight:bold;margin-bottom:6px;">Delete this torrent?</div>' +
      '<div style="color:#B0BEC5;margin-bottom:16px;">Cancel keeps everything.</div>' +
      '<div style="display:flex;flex-direction:column;gap:10px;">' +
        '<button class="secondary" id="rmCancelBtn">' + iconSvg('selectnone') + 'Cancel</button>' +
        '<button class="danger" id="rmKeepBtn">' + iconSvg('trashred') + 'Remove torrent only (keep files)</button>' +
        '<button class="danger" id="rmFilesBtn">' + iconSvg('trashred') + 'Remove + delete files</button>' +
      '</div>';
    back.appendChild(card);
    document.body.appendChild(back);

    function finish(choice) {
      document.removeEventListener('keydown', onKey);
      if (back.parentNode) back.parentNode.removeChild(back);
      resolve(choice);
    }
    function onKey(e) { if (e.key === 'Escape') finish('cancel'); }
    document.addEventListener('keydown', onKey);
    back.addEventListener('click', function(e) { if (e.target === back) finish('cancel'); });
    card.querySelector('#rmCancelBtn').addEventListener('click', function() { finish('cancel'); });
    card.querySelector('#rmKeepBtn').addEventListener('click', function() { finish('keep'); });
    card.querySelector('#rmFilesBtn').addEventListener('click', function() { finish('files'); });
  });
}

const HDR_PAUSE_SVG = '<svg viewBox="0 0 24 24" width="20" height="20" style="vertical-align:middle;margin-right:6px;fill:#FFC107;"><rect x="6" y="4" width="4" height="16" rx="1"/><rect x="14" y="4" width="4" height="16" rx="1"/></svg>';
const HDR_PLAY_SVG = '<svg viewBox="0 0 24 24" width="20" height="20" style="vertical-align:middle;margin-right:6px;fill:#66BB6A;"><path d="M7 4.5v15l13-7.5z"/></svg>';
const HDR_TRASH_SVG = '<svg viewBox="0 0 24 24" width="22" height="22" style="vertical-align:middle;">' +
  '<path d="M4.6 7.4L6.9 20.2H17.1L19.4 7.4z" fill="#C4504E"/>' +
  '<path d="M5.4 8L7.5 19.6H8.6L6.5 8z" fill="#F28B82"/>' +
  '<path d="M18.6 8L16.6 19.6H15.7L17.7 8z" fill="#E57373"/>' +
  '<path d="M6.9 18.6H17.1L16.95 20.1Q16.8 21.3 15.6 21.3H8.4Q7.2 21.3 7.05 20.1z" fill="#90A4AE"/>' +
  '<path d="M4.4 6a7.6 2.5 0 1 0 15.2 0a7.6 2.5 0 1 0 -15.2 0z" fill="#B0BEC5"/>' +
  '<path d="M5.6 6a6.4 1.7 0 1 0 12.8 0a6.4 1.7 0 1 0 -12.8 0z" fill="#6E2A2C"/></svg>';

function isTorrentPausedNow(index) {
  const t = (lastTorrents || []).find(function(x) { return x.index === index; });
  return !!t && (t.state || '').toLowerCase().indexOf('paused') !== -1;
}

function hdrPauseInner(index) {
  return isTorrentPausedNow(index) ? (HDR_PLAY_SVG + 'Resume') : (HDR_PAUSE_SVG + 'Pause');
}

function updateHdrPause() {
  const b = document.getElementById('hdrPauseBtn');
  if (!b || openFilesIndex === null) return;
  const html = hdrPauseInner(openFilesIndex);
  if (b.innerHTML !== html) b.innerHTML = html;
}

async function toggleTorrentPause(index) {
  const paused = isTorrentPausedNow(index);
  try { await api((paused ? '/api/resume/' : '/api/pause/') + index, { method: 'POST' }); } catch (e) {}
  try { await refresh(); } catch (e) {}
  updateHdrPause();
}

async function deleteTorrentFromDetails(index) {
  const choice = await askRemoveChoice();
  if (choice === 'cancel') return;
  const withFiles = choice === 'files';
  await api('/api/remove/' + index + (withFiles ? '?files=1' : ''), { method: 'POST' });
  if (openFilesIndex === index) toggleFiles(index);
  refresh();
}

function featureState(off) {
  return off
    ? '<span style="color:#FF1744;font-weight:bold;">Off for this torrent</span>'
    : '<span style="color:#00E676;font-weight:bold;">On for this torrent</span>';
}

function setPieceButtons(sequential, firstLast, dhtOff, pexOff, lsdOff) {
  const px = document.getElementById('pexBtn');
  const ls = document.getElementById('lsdBtn');
  if (px) setBtnLabel(px, 'peers', 'PEX: ' + featureState(pexOff));
  if (ls) setBtnLabel(ls, 'connection', 'LSD: ' + featureState(lsdOff));
  const seq = document.getElementById('seqBtn');
  const fl = document.getElementById('firstLastBtn');
  const dh = document.getElementById('dhtBtn');
  if (dh) setBtnLabel(dh, 'network', 'DHT: ' + featureState(dhtOff));
  if (seq) setBtnLabel(seq, 'sequential', 'Sequential Download: ' + (sequential ? 'On' : 'Off'));
  if (fl) setBtnLabel(fl, 'flag', 'First/Last Piece Priority: ' + (firstLast ? 'On' : 'Off'));
}

let pieceSettingState = { sequential: false, firstLast: false, dhtOff: false, pexOff: false, lsdOff: false };

let announceAllOn = false;

function showAnnounceAll() {
  const on = document.getElementById('annOnBtn');
  const off = document.getElementById('annOffBtn');
  if (on) {
    setBtnLabel(on, 'announce', announceAllOn ? '<span style="color:#00E676;font-weight:bold;">[Announce to all trackers: On]</span>' : 'Announce to all trackers: On');
  }
  if (off) {
    setBtnLabel(off, 'poweroff', !announceAllOn ? '<span style="color:#FF1744;font-weight:bold;">[Off]</span>' : 'Off');
  }
}

async function setAnnounceAll(index, enabled) {
  try {
    const res = await api('/api/torrent_piece_settings', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ index: String(index), setting: 'announceall', enabled: String(enabled) })
    });
    const data = await res.json();
    if (!data.ok) { alert(data.error || 'Could not change this setting'); return; }
    announceAllOn = enabled;
    showAnnounceAll();
  } catch (e) {
    alert('Could not change this setting');
  }
}

async function loadPieceSettings(index) {
  try {
    const res = await api('/api/torrent_piece_settings?index=' + index);
    const data = await res.json();
    if (!data.ok || openFilesIndex !== index) return;
    pieceSettingState = { sequential: !!data.sequential, firstLast: !!data.firstLast, dhtOff: !!data.dhtOff, pexOff: !!data.pexOff, lsdOff: !!data.lsdOff };
    setPieceButtons(pieceSettingState.sequential, pieceSettingState.firstLast, pieceSettingState.dhtOff, pieceSettingState.pexOff, pieceSettingState.lsdOff);
    announceAllOn = !!data.announceAll;
    showAnnounceAll();
  } catch (e) {}
}

async function togglePieceSetting(index, setting) {
  const key = setting === 'sequential' ? 'sequential' : (setting === 'dht' ? 'dhtOff' : (setting === 'pex' ? 'pexOff' : (setting === 'lsd' ? 'lsdOff' : 'firstLast')));
  const newValue = !pieceSettingState[key];
  try {
    const res = await api('/api/torrent_piece_settings', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ index: String(index), setting: setting, enabled: String(newValue) })
    });
    const data = await res.json();
    if (!data.ok) { alert(data.error || 'Could not change this setting'); return; }
    pieceSettingState[key] = newValue;
    setPieceButtons(pieceSettingState.sequential, pieceSettingState.firstLast, pieceSettingState.dhtOff, pieceSettingState.pexOff, pieceSettingState.lsdOff);
  } catch (e) {
    alert('Could not change this setting');
  }
}

async function saveTorrentFileFromDetails(index) {
  try {
    const res = await api('/api/save_torrent_file', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ index: String(index) })
    });
    const data = await res.json();
    if (!data.ok) { alert(data.error || 'Could not save the .torrent file'); return; }
    alert('Saved to ' + data.path);
  } catch (e) {
    alert('Could not save the .torrent file');
  }
}

// A browser cannot open a folder on the phone, so this shows where the
// torrent's files are saved.
async function showTorrentFolder(index) {
  try {
    const res = await api('/api/torrent_save_folder?index=' + index);
    const data = await res.json();
    if (!data.ok) { alert('Could not read the save folder'); return; }
    alert('This torrent is saved in:\n' + data.path);
  } catch (e) {
    alert('Could not read the save folder');
  }
}

// Fetches one of the plain-text tabs (Peers/Trackers/Web Seeds) and
// shows it as-is in the #tabText <pre> - same text MainActivity's own
// equivalent screens show, not reparsed into a table.
async function loadTextTab(index, tab) {
  const endpoints = {
    general: '/api/torrent_general',
    peers: '/api/torrent_peers',
    swarmhealth: '/api/torrent_swarmhealth',
    pieces: '/api/torrent_pieces',
    trackers: '/api/torrent_trackers',
    webseeds: '/api/torrent_webseeds',
    statistics: '/api/torrent_statistics',
    comment: '/api/torrent_comment'
  };
  const endpoint = endpoints[tab];
  if (!endpoint) return;

  try {
    const res = await api(endpoint + '?index=' + index);
    const data = await res.json();
    const el = document.getElementById('tabText');
    if (!el || openFilesIndex !== index || openFilesTab !== tab) return;
    if (tab === 'trackers' && data.ok) {
      el.innerHTML = colorTrackerText(data.text || '', data.user || []);
    } else if ((tab === 'swarmhealth' || tab === 'general') && data.ok) {
      el.innerHTML = colorTimeLinesHtml(colorSwarmText(data.text || ''));
    } else if (tab === 'statistics' && data.ok) {
      el.innerHTML = colorTimeLinesHtml(escapeHtml(data.text || ''));
    } else {
      el.textContent = (data.ok ? data.text : 'Could not load') || 'Nothing to show';
    }
    if (tab === 'pieces') drawPieceMap(data.states || '');
    if (tab === 'general') loadGeneralPieceBar(index);
  } catch (e) {
    const el = document.getElementById('tabText');
    if (el && openFilesIndex === index && openFilesTab === tab) el.textContent = 'Could not load';
  }
}

// Small themed pop-up box (grey, outline follows the theme). multiline:
// true = textarea, false = one-line input, null = no input (just a
// question). onOk(text) returns a promise of true to close the box, or a
// string to show as a message and keep it open.
function webBox(title, multiline, placeholder, hint, okLabel, onOk, actionFirst) {
  const old = document.getElementById('webBoxOverlay');
  if (old) old.remove();
  const ov = document.createElement('div');
  ov.id = 'webBoxOverlay';
  ov.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;background:rgba(0,0,0,0.6);z-index:9999;display:flex;align-items:center;justify-content:center;padding:16px;';
  const box = document.createElement('div');
  box.style.cssText = 'background:#3E4147;border:2px solid var(--border-strong);border-radius:0;padding:18px;width:100%;max-width:460px;color:#fff;box-sizing:border-box;';
  const h = document.createElement('div');
  h.textContent = title;
  h.style.cssText = 'font-weight:bold;font-size:20px;margin-bottom:10px;';
  box.appendChild(h);
  let input = null;
  if (multiline !== null) {
    input = document.createElement(multiline ? 'textarea' : 'input');
    if (multiline) input.rows = 7;
    input.placeholder = placeholder || '';
    input.style.cssText = 'width:100%;box-sizing:border-box;background:#2C2E33;color:#fff;border:1px solid #5A5E66;padding:8px;font-size:15px;';
    box.appendChild(input);
  }
  if (hint) {
    const hn = document.createElement('div');
    hn.textContent = hint;
    hn.style.cssText = 'font-size:13px;color:#C5CAD1;margin-top:6px;word-break:break-all;';
    box.appendChild(hn);
  }
  const msg = document.createElement('div');
  msg.style.cssText = 'font-size:14px;color:#FFB300;margin-top:8px;min-height:1px;';
  box.appendChild(msg);
  const row = document.createElement('div');
  row.style.cssText = 'display:flex;justify-content:flex-end;gap:10px;margin-top:14px;';
  const cancel = document.createElement('button');
  cancel.className = 'secondary';
  cancel.innerHTML = iconSvg('selectnone') + 'Cancel';
  cancel.onclick = function() {
    cancel.classList.add('webPressed');
    setTimeout(function() { ov.remove(); }, 260);
  };
  const ok = document.createElement('button');
  // Same icons as the app's dialog buttons (by label).
  const okIcons = { 'remove': 'trashred', 'delete': 'trashred', 'rename': 'edit', 'save': 'save', 'close': 'selectnone' };
  const okIcon = okIcons[String(okLabel).toLowerCase()];
  ok.innerHTML = (okIcon ? iconSvg(okIcon) : '') + escapeHtml(okLabel);
  if (okIcon === 'trashred') ok.className = 'danger';
  ok.onclick = async function() {
    ok.classList.add('webPressed');
    await new Promise(function(res) { setTimeout(res, 260); });
    ok.classList.remove('webPressed');
    ok.disabled = true;
    try {
      const r = await onOk(input ? input.value : '');
      if (r === true) { ov.remove(); return; }
      msg.textContent = (typeof r === 'string') ? r : '';
    } catch (e) {
      msg.textContent = 'Something went wrong';
    }
    ok.disabled = false;
  };
  if (actionFirst) {
    row.appendChild(ok);
    row.appendChild(cancel);
  } else {
    row.appendChild(cancel);
    row.appendChild(ok);
  }
  box.appendChild(row);
  ov.appendChild(box);
  document.body.appendChild(ov);
  if (input) input.focus();
}

// ---- Check for updates (reports only; installing is done in the app) ----
// Big stacked buttons with a black outline, like the app's update box.
function showUpdateDialog(titleText, subText, bodyEl, buttons, hero) {
  const old = document.getElementById('webBoxOverlay');
  if (old) old.remove();
  const ov = document.createElement('div');
  ov.id = 'webBoxOverlay';
  ov.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;background:rgba(0,0,0,0.6);z-index:9999;display:flex;align-items:center;justify-content:center;padding:16px;';
  const box = document.createElement('div');
  box.style.cssText = 'background:#3E4147;border:3px solid #8BC34A;padding:16px;width:100%;max-width:460px;max-height:92vh;display:flex;flex-direction:column;color:#fff;box-sizing:border-box;';
  if (hero) {
    const hd = document.createElement('div');
    hd.style.cssText = 'background:linear-gradient(90deg,#073F39,#157A6D 50%,#073F39);border:3px solid #000;border-radius:0;padding:12px 16px;';
    const ht = document.createElement('div');
    ht.textContent = titleText;
    ht.style.cssText = 'font-weight:bold;font-size:22px;color:#fff;';
    hd.appendChild(ht);
    if (subText) {
      const sub = document.createElement('div');
      sub.textContent = subText;
      sub.style.cssText = 'font-size:13px;color:#E8EEFF;margin-top:3px;';
      hd.appendChild(sub);
    }
    box.appendChild(hd);
  } else {
    const h = document.createElement('div');
    h.innerHTML = iconSvg('updatearrow') + escapeHtml(titleText);
    h.style.cssText = 'font-weight:bold;font-size:20px;display:flex;align-items:center;gap:10px;';
    box.appendChild(h);
    if (subText) {
      const sub = document.createElement('div');
      sub.textContent = subText;
      sub.style.cssText = 'font-size:13px;color:#C5CAD1;margin-top:4px;';
      box.appendChild(sub);
    }
  }
  const body = document.createElement('div');
  body.style.cssText = 'margin-top:12px;overflow-y:auto;font-size:15px;min-height:1px;';
  if (bodyEl) body.appendChild(bodyEl);
  box.appendChild(body);
  const col = document.createElement('div');
  col.style.cssText = 'display:flex;flex-direction:column;gap:14px;margin-top:16px;';
  buttons.forEach(function(b) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.style.cssText = 'display:flex;align-items:center;justify-content:center;gap:12px;width:100%;height:54px;margin:0;' +
      'border-radius:0;border:3px solid #000;color:#fff;font-weight:700;font-size:16px;letter-spacing:1.2px;cursor:pointer;' +
      'background:' + (b.purple ? 'linear-gradient(90deg,#27B0A0,#1F9D8E)' : '#17456F') + ';';
    btn.innerHTML = iconSvg(b.icon) + escapeHtml(String(b.label).toUpperCase());
    const sv = btn.querySelector('svg');
    if (sv) { sv.style.width = '30px'; sv.style.height = '30px'; sv.style.flex = 'none'; sv.style.margin = '0'; }
    btn.onclick = function(ev) { setTimeout(function() { b.onClick(ev); }, 30); };
    col.appendChild(btn);
  });
  box.appendChild(col);
  ov.appendChild(box);
  document.body.appendChild(ov);
  return ov;
}

function dearNote(before, ver, after) {
  const note = document.createElement('div');
  note.style.cssText = 'text-align:center;font-size:16px;line-height:1.4;color:#fff;padding:2px 6px 12px;';
  note.appendChild(document.createTextNode(before));
  const vSpan = document.createElement('span');
  vSpan.textContent = ver;
  vSpan.style.cssText = 'font-weight:bold;color:#4FD1C5;';
  note.appendChild(vSpan);
  note.appendChild(document.createTextNode(after));
  return note;
}

function buildNotesList(sections) {
  const list = document.createElement('div');
  if (!sections || !sections.length) {
    const d = document.createElement('div');
    d.style.cssText = 'color:#E8EAED;line-height:1.4;';
    d.textContent = 'No release notes were published for this version.';
    list.appendChild(d);
  }
  (sections || []).forEach(function(sec) {
    const color = /^#[0-9A-Fa-f]{6}$/.test(sec.color) ? (sec.color.toUpperCase() === '#2F7FD6' ? '#5BA4F0' : sec.color) : '#B794F6';
    const card = document.createElement('div');
    card.style.cssText = 'background:#2C2E33;border-left:4px solid ' + color + ';padding:10px 12px;margin-bottom:8px;';
    const t = document.createElement('div');
    t.textContent = sec.title;
    t.style.cssText = 'font-weight:bold;font-size:15px;margin-bottom:4px;color:' + color + ';';
    card.appendChild(t);
    (sec.items || []).forEach(function(item) {
      const li = document.createElement('div');
      li.textContent = '\u2022 ' + item;
      li.style.cssText = 'font-size:14px;color:#E8EAED;line-height:1.4;margin-top:3px;';
      card.appendChild(li);
    });
    list.appendChild(card);
  });
  return list;
}

async function openReleaseNotes() {
  const closeBox = function() { const o = document.getElementById('webBoxOverlay'); if (o) o.remove(); };
  const closeBtn = { label: 'Close', icon: 'selectnone', onClick: closeBox };
  const wait = document.createElement('div');
  wait.style.cssText = 'color:#C5CAD1;';
  setBusyText(wait, 'Loading release notes...', true);
  const ov = showUpdateDialog('Release notes', '', wait, [closeBtn], false);
  let data = null;
  try {
    const res = await api('/api/release_notes');
    data = await res.json();
  } catch (e) {
    data = { ok: false };
  }
  if (!document.body.contains(ov)) return;
  if (!data || !data.ok || !(data.sections || []).length) {
    const d = document.createElement('div');
    d.style.cssText = 'color:#E8EAED;line-height:1.4;';
    d.textContent = 'No release notes found for v' + ((data && data.installed) || '') + '. They need internet and a GitHub release for this version.';
    showUpdateDialog('Release notes', '', d, [closeBtn], false);
    return;
  }
  const notesList = buildNotesList(data.sections);
  notesList.insertBefore(dearNote('Dear user, these are the release notes of your installed version ', 'v' + data.version, '. Thank you for using TorrentOr.'), notesList.firstChild);
  showUpdateDialog('Release notes', 'TorrentOr v' + data.version, notesList, [closeBtn], true);
}

async function openUpdateCheck() {
  const closeBtn = function() {
    return { label: 'Close', icon: 'selectnone', onClick: function() { const o = document.getElementById('webBoxOverlay'); if (o) o.remove(); } };
  };
  const okBtn = function() {
    return { label: 'OK', icon: 'checkdeep', purple: true, onClick: function() { const o = document.getElementById('webBoxOverlay'); if (o) o.remove(); } };
  };
  const wait = document.createElement('div');
  wait.style.cssText = 'color:#C5CAD1;';
  setBusyText(wait, 'Checking for updates...', true);
  const ov = showUpdateDialog('Check for updates', '', wait, [closeBtn()], false);
  let data = null;
  try {
    const res = await api('/api/check_update');
    data = await res.json();
  } catch (e) {
    data = { ok: false, notFound: false };
  }
  if (!document.body.contains(ov)) return;

  const msg = function(text) {
    const d = document.createElement('div');
    d.style.cssText = 'color:#E8EAED;line-height:1.4;';
    d.textContent = text;
    return d;
  };

  if (!data || !data.ok) {
    showUpdateDialog("Couldn't check", '', msg(data && data.notFound ? 'No releases are published yet.' : "Couldn't check for updates. Check the phone's internet connection."), [closeBtn()], false);
    return;
  }
  if (!data.newer) {
    const upBody = document.createElement('div');
    upBody.appendChild(dearNote('Dear user, you are using the newest version ', 'v' + data.installed, '. Thank you for using TorrentOr.'));
    upBody.appendChild(msg('Installed: v' + data.installed + '. This is the newest release.'));
    const notesLink = document.createElement('div');
    notesLink.textContent = 'Click here for release notes';
    notesLink.className = 'notesLink';
    notesLink.style.cssText = 'text-align:center;font-size:17px;font-weight:bold;color:#4FD1C5;text-decoration:underline;cursor:pointer;padding:14px 6px 12px;border-radius:8px;';
    notesLink.onclick = function() { setTimeout(openReleaseNotes, 30); };
    upBody.appendChild(notesLink);
    showUpdateDialog("You're up to date", '', upBody, [{ label: 'Release notes', icon: 'files', onClick: openReleaseNotes }, okBtn()], false);
    return;
  }

  const list = document.createElement('div');
  const sections = data.sections || [];
  if (!sections.length) {
    list.appendChild(msg('No release notes were published for this version.'));
  }
  sections.forEach(function(sec) {
    const color = /^#[0-9A-Fa-f]{6}$/.test(sec.color) ? (sec.color.toUpperCase() === '#2F7FD6' ? '#5BA4F0' : sec.color) : '#B794F6';
    const card = document.createElement('div');
    card.style.cssText = 'background:#2C2E33;border-left:4px solid ' + color + ';padding:10px 12px;margin-bottom:8px;';
    const t = document.createElement('div');
    t.textContent = sec.title;
    t.style.cssText = 'font-weight:bold;font-size:15px;margin-bottom:4px;color:' + color + ';';
    card.appendChild(t);
    (sec.items || []).forEach(function(item) {
      const li = document.createElement('div');
      li.textContent = '\u2022 ' + item;
      li.style.cssText = 'font-size:14px;color:#E8EAED;line-height:1.4;margin-top:3px;';
      card.appendChild(li);
    });
    list.appendChild(card);
  });

  // Friendly message under the header, above the release notes.
  const note = document.createElement('div');
  note.style.cssText = 'text-align:center;font-size:16px;line-height:1.4;color:#fff;padding:2px 6px 12px;';
  const vTag = 'v' + data.version;
  note.appendChild(document.createTextNode('Dear user, TorrentOr has a new version '));
  const vSpan = document.createElement('span');
  vSpan.textContent = vTag;
  vSpan.style.cssText = 'font-weight:bold;color:#4FD1C5;';
  note.appendChild(vSpan);
  note.appendChild(document.createTextNode('. Please update it now for the best experience. Thanks for understanding.'));
  list.insertBefore(note, list.firstChild);

  const buttons = [];
  if (/^https:\/\/github\.com\//.test(data.url || '')) {
    buttons.push({ label: 'Open release page', icon: 'download', purple: true, onClick: function() { window.open(data.url, '_blank', 'noopener'); } });
  }
  buttons.push(closeBtn());
  showUpdateDialog("What's new", 'TorrentOr v' + data.version + '  \u2022  you have v' + data.installed, list, buttons, true);
}

document.getElementById('updateBtn').addEventListener('click', openUpdateCheck);

function openAddTrackers(index) {
  webBox('Add Trackers', true, 'udp://tracker.example.org:1337/announce',
    'Paste one tracker or a whole list. Blank lines are ignored.', 'Add',
    async function(text) {
      const urls = text.split(/[\s,]+/).filter(function(u) { return u; });
      if (!urls.length) return 'Paste at least one tracker address';
      const res = await api('/api/torrent_tracker_add', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ index: String(index), urls: urls.join(' ') })
      });
      const data = await res.json();
      if (!data.ok) return data.error || 'Could not add';
      const parts = ['Added ' + data.added];
      if (data.existed > 0) parts.push(data.existed + ' already there');
      if (data.invalid > 0) parts.push(data.invalid + ' invalid');
      if (data.added > 0 || data.existed > 0) {
        loadTextTab(index, 'trackers');
        setTimeout(function() { loadTextTab(index, 'trackers'); }, 600);
        setTimeout(function() { loadTextTab(index, 'trackers'); }, 1500);
        return true;
      }
      return parts.join(', ');
    });
}

function openAddPeer(index) {
  webBox('Add Peer', false, '203.0.113.7:51413',
    'IP:port  (IPv6 as [address]:port)', 'Add',
    async function(text) {
      const res = await api('/api/torrent_peer_add', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ index: String(index), address: text.trim() })
      });
      const data = await res.json();
      if (!data.ok) return data.error || 'Could not add the peer';
      setTimeout(function() { loadTextTab(index, 'peers'); }, 1500);
      return true;
    });
}

let removableTrackers = [];
function removeTrackerAt(i) {
  const url = removableTrackers[i];
  const index = openFilesIndex;
  if (!url || index === null || index === undefined) return;
  webBox('Remove this tracker?', null, '', url, 'Remove', async function() {
    const res = await api('/api/torrent_tracker_remove', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ index: String(index), url: url })
    });
    const data = await res.json();
    if (!data.ok) return data.error || 'Could not remove the tracker';
    loadTextTab(index, 'trackers');
    setTimeout(function() { loadTextTab(index, 'trackers'); }, 600);
    setTimeout(function() { loadTextTab(index, 'trackers'); }, 1500);
    return true;
  });
}

// Tracker tab: summary line, a coloured dot on each URL line and the
// Status value (and Message / Last error when wrong) in the status colour.
// Display only - the text from the server is not changed.
function colorTrackerText(text, removable) {
  removableTrackers = removable || [];
  function esc(t) {
    return t.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }

  if (text.indexOf('Tracker Status\n\n') !== 0) return esc(text);

  const palette = { 0: '#00E676', 1: '#4DA3FF', 2: '#FF8A80', 3: '#8A93A3', 4: '#FFB300', 5: '#FFA726', 6: '#FF1744' };
  const names = { 0: 'working', 1: 'updating', 4: 'warning', 5: 'failing', 2: 'error', 6: 'off', 3: 'not contacted' };

  const allBlocks = text.split('\n\n').slice(1).filter(function(b) { return b.trim() !== ''; })
    .map(function(b) { return b.split('\n'); });

  function field(lines, prefix) {
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].indexOf(prefix) === 0) return lines[i].substring(prefix.length);
    }
    return '';
  }
  function isSpecial(lines) {
    const n = field(lines, 'URL: ');
    return n === 'DHT' || n === 'PeX' || n === 'LSD';
  }
  function kindOf(lines) {
    const status = field(lines, 'Status: ');
    const hasLastError = field(lines, 'Last error: ') !== '';
    const verified = lines.indexOf('Verified: Yes') >= 0;
    if (status.indexOf('Error') === 0) return 2;
    if (status.indexOf('Updating') === 0) return 1;
    if (status.indexOf('Failing') === 0) return 5;
    if (status.indexOf('Off') === 0) return 6;
    if (status.indexOf('Working') === 0) return ((hasLastError && !verified) || hasTrackerWarning(lines)) ? 4 : 0;
    return 3;
  }
  // A real tracker (has a Tier line) that answered with its own message,
  // such as "Require passkey or authkey": a warning, shown amber.
  function hasTrackerWarning(lines) {
    if (lines.every(function(l) { return l.indexOf('Tier: ') !== 0; })) return false;
    const m = field(lines, 'Message: ').trim();
    return ['', 'Announce OK', 'No tracker message yet', 'No message from the tracker'].indexOf(m) < 0;
  }

  // DHT / PeX / LSD first, then every real tracker - each one a rounded card.
  const ordered = allBlocks.filter(isSpecial).concat(allBlocks.filter(function(l) { return !isSpecial(l); }));
  const kinds = ordered.map(kindOf);

  const summary = [0, 1, 4, 5, 2, 6, 3].map(function(kind) {
    const n = kinds.filter(function(k) { return k === kind; }).length;
    if (n === 0) return '';
    return '<span style="color:' + palette[kind] + ';font-weight:bold;">&#9679; ' + n + ' ' + names[kind] + '</span>';
  }).filter(function(x) { return x !== ''; }).join('&nbsp;&nbsp;&nbsp;');

  const quiet = ['Announce OK', 'No tracker message yet', 'No message from the tracker'];

  function line(str, color, bold) {
    if (!str) return '';
    return '<div style="color:' + color + ';' + (bold ? 'font-weight:bold;' : '') + '">' + esc(str) + '</div>';
  }

  const cards = ordered.map(function(lines, i) {
    const kind = kinds[i];
    const color = palette[kind];
    const name = field(lines, 'URL: ');
    const special = isSpecial(lines);
    const status = field(lines, 'Status: ');
    const message = field(lines, 'Message: ');
    const lastError = field(lines, 'Last error: ');

    let peers = 'Peers: 0';
    const rep = field(lines, 'Tracker reports: ');
    const pm = rep.match(/Peers (\d+)/);
    if (pm) peers = 'Peers: ' + pm[1];
    const own = field(lines, 'Peers: ');
    if (own !== '') peers = 'Peers: ' + own;

    let left = '';
    if (special) {
      left = line(status, color, true);
    } else if (kind === 0) {
      left = line('Working', color, true);
      if (quiet.indexOf(message) < 0) left += line(message, '#B0BEC5', false);
    } else if (kind === 1 || kind === 3) {
      left = line(status, color, true);
    } else {
      left = line(kind === 4 && status.indexOf('Working') === 0 ? 'Warning' : status, color, true);
      if (quiet.indexOf(message) < 0) left += line(message, color, false);
      left += line(lastError, color, false);
    }

    let extra = '';
    if (special) {
      if (message) extra = '<div style="margin-top:4px;font-size:14px;color:' + (kind === 6 ? color : '#B0BEC5') + ';">' + esc(message) + '</div>';
    } else {
      const details = [];
      if (field(lines, 'Tier: ')) details.push('Tier ' + field(lines, 'Tier: '));
      if (field(lines, 'Fails: ')) details.push('Fails ' + field(lines, 'Fails: '));
      if (field(lines, 'Source: ')) details.push(field(lines, 'Source: '));
      if (details.length) extra = '<div style="margin-top:6px;font-size:12px;color:#8A93A3;">' + esc(details.join('  \u00B7  ')) + '</div>';
    }

    return '<div style="white-space:normal;background:rgba(0,0,0,0.35);border:1px solid var(--border-strong);border-radius:14px;padding:10px 14px;margin:0 0 6px 0;">' +
      '<div style="display:flex;align-items:flex-start;gap:8px;">' +
      '<div style="font-weight:bold;font-size:17px;word-break:break-all;flex:1;min-width:0;">' + esc(name) + '</div>' +
      ((!special && removableTrackers.indexOf(name) >= 0)
        ? '<button class="secondary" title="Remove tracker" style="min-width:0;padding:6px 10px;border-color:#EF5350;" onclick="removeTrackerAt(' + removableTrackers.indexOf(name) + ')">' + iconSvg('trashred') + '</button>'
        : '') +
      '</div>' +
      '<div style="display:flex;justify-content:space-between;gap:10px;margin-top:6px;font-size:16px;">' +
      '<div style="min-width:0;word-break:break-word;">' + left + '</div><div style="white-space:nowrap;">' + esc(peers) + '</div></div>' +
      extra + '</div>';
  }).join('');

  return '<div style="white-space:normal;margin-bottom:8px;">' + summary + '</div>' + cards;
}

// Purple for the time lines on the General and Statistics tabs
// (Elapsed / Time active / Seeding time / Time to complete).
function colorTimeLinesHtml(html) {
  const headingColors = { 'Transfer': '#FFC107', 'Time': '#FFC107', 'Information': '#FFC107' };
  return html.split('\n').map(function(line) {
    if (headingColors[line]) {
      return '<span style="display:inline-block;width:100%;color:' + headingColors[line] + ';font-weight:bold;font-size:1.2em;border-bottom:1px solid #FFFFFF;">' + line + '</span>';
    }
    if (/^(Elapsed|Time active|Seeding time|Time to complete): /.test(line)) {
      return '<span style="color:#B794F6;">' + line + '</span>';
    }
    // Status colours for the network lines in Statistics.
    var netColor = null;
    if (line.indexOf('Listening port: ') === 0) {
      netColor = line.indexOf('(not forwarded)') >= 0 ? '#FFD54F' : '#4CD964';
    } else if (line.indexOf('Incoming connections: ') === 0) {
      netColor = (parseInt(line.substring(22), 10) || 0) > 0 ? '#4CD964' : '#9AA3B2';
    } else if (line.indexOf('Reachable: Yes') === 0) {
      netColor = '#4CD964';
    } else if (line.indexOf('Reachable: Probably') === 0) {
      netColor = '#FFD54F';
    } else if (line.indexOf('Reachable: No') === 0) {
      netColor = '#FF5252';
    } else if (line.indexOf('Reachable: Unknown') === 0) {
      netColor = '#9AA3B2';
    }
    if (netColor) {
      return '<span style="color:' + netColor + ';">' + line + '</span>';
    }
    return line;
  }).join('\n');
}

// Swarm Health text with the Health word and the bar coloured by level.
function colorSwarmText(text) {
  function esc(t) {
    return t.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }

  const m = text.match(/Health: (Critical|Weak|Healthy|Excellent)/);
  if (!m) return esc(text);

  const colors = { Critical: '#FF5252', Weak: '#FFA726', Healthy: '#C0CA33', Excellent: '#4CD964' };
  const color = colors[m[1]];

  return text.split('\n').map(function(line) {
    if (line.indexOf('Health: ') === 0) {
      return 'Health: <span style="color:' + color + ';font-weight:bold;">' + esc(m[1]) + '</span>';
    }
    if (line.length >= 6 && line.replace(/[\u2588\u2591]/g, '') === '') {
      const filled = line.replace(/\u2591/g, '').length;
      return '<span style="color:' + color + ';">' + line.substring(0, filled) + '</span>' +
             '<span style="color:#3A4150;">' + line.substring(filled) + '</span>';
    }
    return esc(line);
  }).join('\n');
}

// General tab: one thin bar drawn from the piece states, like the app's.
// Each pixel column covers a range of pieces: all there = blue, any
// downloading = green, some there = lighter blue in proportion, none =
// dark track.
async function loadGeneralPieceBar(index) {
  try {
    const res = await api('/api/torrent_pieces?index=' + index);
    const data = await res.json();
    const box = document.getElementById('generalBarBox');
    if (!box || openFilesIndex !== index || openFilesTab !== 'general') return;
    const pt = (lastTorrents || []).find(function(x) { return x.index === index; });
    window.__pieceBarLabel = pt ? fmtPct(pt.percent) : '';
    if (data.ok && data.states) {
      box.style.display = 'block';
      drawGeneralPieceBar(data.states);
      loadGeneralAvailBar(index);
    } else {
      // Metadata not known yet (magnet with no peers): empty bars.
      box.style.display = 'block';
      drawGeneralPieceBar('');
      window.__availBarLabel = '0 copies';
      drawGeneralAvailBar('');
    }
  } catch (e) {}
}

async function loadGeneralAvailBar(index) {
  try {
    const res = await api('/api/torrent_piece_availability?index=' + index);
    const data = await res.json();
    if (openFilesIndex !== index || openFilesTab !== 'general') return;
    if (data.ok) {
      const copiesNumText = String(data.copies || '0').trim().split(' ')[0];
      const copiesNum = parseFloat(copiesNumText);
      window.__availBarLabel = copiesNumText + (Math.abs(copiesNum - 1) < 0.005 ? ' copy' : ' copies');
      drawGeneralAvailBar(data.avail || '');
    }
  } catch (e) {}
}

// Availability: pixel average scaled between the torrent's lowest and
// highest peer count, red (none) -> purple -> bright blue (most).
// Bold white text centred in a bar, with a dark outline (same as the app).
function drawGeneralBarText(ctx, w, h, dpr, text) {
  if (!text) return;
  const size = Math.round(h * 0.5);
  ctx.font = 'bold ' + size + 'px sans-serif';
  ctx.textAlign = 'center';
  ctx.textBaseline = 'middle';
  ctx.lineJoin = 'round';
  ctx.lineWidth = size * 0.18;
  ctx.strokeStyle = 'rgba(0,0,0,0.8)';
  ctx.strokeText(text, w / 2, h / 2 + dpr);
  ctx.fillStyle = '#FFFFFF';
  ctx.fillText(text, w / 2, h / 2 + dpr);
}

function drawGeneralAvailBar(avail) {
  const canvas = document.getElementById('generalAvailBar');
  if (!canvas) return;

  const dpr = window.devicePixelRatio || 1;
  const w = Math.floor((canvas.clientWidth || 300) * dpr);
  const h = Math.floor(34 * dpr);
  canvas.width = w;
  canvas.height = h;

  const ctx = canvas.getContext('2d');
  ctx.fillStyle = '#000';
  ctx.fillRect(0, 0, w, h);

  function val(c) {
    const code = c.charCodeAt(0);
    if (code >= 48 && code <= 57) return code - 48;
    if (code >= 97 && code <= 122) return code - 97 + 10;
    return 0;
  }

  const LOW = [255, 0, 48], MID = [92, 59, 255], HIGH = [0, 225, 255];
  function scale(t) {
    const a = t < 0.5 ? LOW : MID;
    const b = t < 0.5 ? MID : HIGH;
    const f = t < 0.5 ? t / 0.5 : (t - 0.5) / 0.5;
    return 'rgb(' + [0, 1, 2].map(function(k) { return Math.round(a[k] + (b[k] - a[k]) * f); }).join(',') + ')';
  }

  const n = avail.length;
  let max = 0;
  let minPos = 1000;
  for (let i = 0; i < n; i++) {
    const v = val(avail.charAt(i));
    if (v > max) max = v;
    if (v > 0 && v < minPos) minPos = v;
  }
  const floor = max > 0 ? minPos * 0.6 : 0;

  if (n > 0 && w > 0) {
    for (let x = 0; x < w; x++) {
      const from = Math.floor(x * n / w);
      let to = Math.floor((x + 1) * n / w);
      if (to <= from) to = from + 1;
      if (to > n) to = n;
      let sum = 0;
      for (let i = from; i < to; i++) sum += val(avail.charAt(i));
      const avg = sum / (to - from);
      const t = (max <= 0 || avg <= 0) ? 0 : Math.min(1, Math.max(0, (avg - floor) / (max - floor)));
      ctx.fillStyle = scale(t);
      ctx.fillRect(x, 0, 1, h);
    }
  } else {
    ctx.fillStyle = scale(0);
    ctx.fillRect(0, 0, w, h);
  }

  ctx.strokeStyle = '#ECEFF1';
  ctx.lineWidth = 2 * dpr;
  ctx.strokeRect(dpr, dpr, w - 2 * dpr, h - 2 * dpr);
  drawGeneralBarText(ctx, w, h, dpr, window.__availBarLabel);
}

function drawGeneralPieceBar(states) {
  const canvas = document.getElementById('generalPieceBar');
  if (!canvas) return;

  const dpr = window.devicePixelRatio || 1;
  const cssW = canvas.clientWidth || 300;
  const cssH = 34;
  const w = Math.floor(cssW * dpr);
  const h = Math.floor(cssH * dpr);
  canvas.width = w;
  canvas.height = h;

  const ctx = canvas.getContext('2d');
  // have = bright blue, downloading = neon green, missing = grey.
  const HAVE = [46, 168, 255], DL = [0, 255, 106];
  ctx.fillStyle = 'rgb(84,96,112)';
  ctx.fillRect(0, 0, w, h);

  const n = states.length;
  if (n > 0 && w > 0) {
    const cols = new Array(w).fill(null);
    for (let x = 0; x < w; x++) {
      const from = Math.floor(x * n / w);
      let to = Math.floor((x + 1) * n / w);
      if (to <= from) to = from + 1;
      if (to > n) to = n;

      let have = 0;
      let downloading = 0;
      let skipped = 0;
      for (let i = from; i < to; i++) {
        const c = states.charAt(i);
        if (c === '2') have++;
        else if (c === '1') downloading++;
        else if (c === 'x') skipped++;
      }
      if (have === 0 && downloading === 0) {
        // Pieces of unticked (skipped) files get their own darker colour.
        if (skipped > 0 && skipped === to - from) {
          ctx.fillStyle = 'rgb(142,90,107)';
          ctx.fillRect(x, 0, 1, h);
        }
        continue;
      }

      const count = to - from;
      const a = have / count;
      const b = downloading / count;
      const rgb = [0, 1, 2].map(function(k) {
        return Math.round(Math.max(HAVE[k] * a, DL[k] * b));
      });
      cols[x] = 'rgb(' + rgb[0] + ',' + rgb[1] + ',' + rgb[2] + ')';
    }
    // Lit pixels are widened by one pixel each side so single pieces show.
    for (let x = 0; x < w; x++) {
      if (!cols[x]) continue;
      ctx.fillStyle = cols[x];
      ctx.fillRect(x, 0, 1, h);
      if (x > 0 && !cols[x - 1]) ctx.fillRect(x - 1, 0, 1, h);
      if (x < w - 1 && !cols[x + 1]) ctx.fillRect(x + 1, 0, 1, h);
    }
  }

  ctx.strokeStyle = '#ECEFF1';
  ctx.lineWidth = 2 * dpr;
  ctx.strokeRect(dpr, dpr, w - 2 * dpr, h - 2 * dpr);
  drawGeneralBarText(ctx, w, h, dpr, window.__pieceBarLabel);
}

// Four-state piece map on a canvas: one square per piece.
function drawPieceMap(states) {
  const canvas = document.getElementById('piecesCanvas');
  if (!canvas) return;

  const n = states.length;
  const cell = 8;
  const gap = 2;
  const step = cell + gap;
  const cols = Math.max(1, Math.floor((canvas.clientWidth || 300) / step));
  const rows = Math.max(1, Math.ceil(n / cols));
  const dpr = window.devicePixelRatio || 1;

  canvas.width = Math.floor(cols * step * dpr);
  canvas.height = Math.floor(rows * step * dpr);
  canvas.style.height = (rows * step) + 'px';

  const ctx = canvas.getContext('2d');
  ctx.scale(dpr, dpr);

  const colors = { '2': '#4DA3FF', '1': '#4CD964', '0': '#6B7686', 'x': '#2C3442' };

  for (let p = 0; p < n; p++) {
    ctx.fillStyle = colors[states[p]] || colors['0'];
    ctx.fillRect((p % cols) * step, Math.floor(p / cols) * step, cell, cell);
  }
}

function setAllPriorityChecks(checked) {
  document.querySelectorAll('.priorityCheck').forEach(function(c) {
    c.checked = checked;
  });
}

async function applyFilePriorities(torrentIndex) {
  const checks = document.querySelectorAll('.priorityCheck');
  const checkedIndexes = Array.from(checks)
    .filter(function(c) { return c.checked; })
    .map(function(c) { return c.dataset.index; });

  if (checkedIndexes.length === 0 &&
      !confirm('This will pause downloading all files in this torrent. Continue?')) {
    return;
  }

  try {
    await api('/api/set_file_priorities', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ index: String(torrentIndex), selected: checkedIndexes.join(',') })
    });
  } catch (e) {}

  // Re-fetch so progress/percent reflects the new selection right away,
  // then stay on the Priority tab showing the just-applied state.
  try {
    const res = await api('/api/torrent_files?index=' + torrentIndex);
    const data = await res.json();
    if (openFilesIndex === torrentIndex && data.ok && data.ready) {
      lastFilesList = data.files || [];
    }
  } catch (e) {}

  if (openFilesIndex === torrentIndex) renderFilesPanel();
  refresh();
}

function fileKind(name) {
  const ext = (name.split('.').pop() || '').toLowerCase();
  if (['mp4', 'm4v', 'webm', 'mkv', 'avi', 'mov'].indexOf(ext) !== -1) return 'video';
  if (['mp3', 'm4a', 'flac', 'wav', 'ogg', 'oga', 'aac', 'opus'].indexOf(ext) !== -1) return 'audio';
  if (['txt', 'nfo', 'srt', 'vtt', 'log', 'md', 'xml', 'json', 'csv', 'ini', 'conf', 'cfg', 'yml', 'yaml', 'properties', 'html', 'htm', 'css', 'js', 'java', 'kt', 'py', 'sql', 'gradle', 'rc'].indexOf(ext) !== -1) return 'text';
  if (['jpg', 'jpeg', 'png', 'gif', 'webp'].indexOf(ext) !== -1) return 'image';
  return 'other';
}

// Same per-extension icon set as the app's own Files tab/file-selection
// screens (MainActivity.fileTypeIcon) - a plain emoji prefix, not an
// image, consistent with how the app itself does it.
function fileTypeIcon(name) {
  const ext = (name.split('.').pop() || '').toLowerCase();

  if (['mp4', 'mkv', 'avi', 'mov', 'webm', 'm4v', 'wmv', 'flv', 'ts', 'mpg', 'mpeg', '3gp'].indexOf(ext) !== -1) {
    return '\u{1F3AC}'; // 🎬
  }
  if (['mp3', 'flac', 'wav', 'aac', 'm4a', 'ogg', 'wma', 'opus'].indexOf(ext) !== -1) {
    return '\u{1F3B5}'; // 🎵
  }
  if (['jpg', 'jpeg', 'png', 'webp', 'gif', 'bmp', 'heic'].indexOf(ext) !== -1) {
    return '\u{1F5BC}\u{FE0F}'; // 🖼️
  }
  if (['txt', 'srt', 'ass', 'ssa', 'nfo', 'log', 'json', 'xml', 'md', 'csv', 'pdf', 'doc', 'docx', 'rtf'].indexOf(ext) !== -1) {
    return '\u{1F4C4}'; // 📄
  }
  if (['exe', 'msi', 'apk', 'bat', 'sh', 'jar', 'deb', 'dmg', 'run'].indexOf(ext) !== -1) {
    if (ext === 'apk') {
      // the same phone icon as the app
      return iconSvg('phone').replace('<svg class="ico"', '<svg class="ico" style="width:16px;height:16px;vertical-align:-3px;margin:0;"');
    }
    return '\u{2699}\u{FE0F}'; // ⚙️
  }
  if (['zip', 'rar', '7z', 'tar', 'gz', 'bz2', 'xz'].indexOf(ext) !== -1) {
    return '\u{1F4E6}'; // 📦
  }

  return '\u{1F4C1}'; // 📁
}

// Long press (or right-click) on a file in the Files tab opens the same
// menu as the app's long press on Open: Open / Share / Delete / Rename.
(function() {
  let pressTimer = null;
  let startX = 0;
  let startY = 0;

  function cardOf(target) {
    const panel = document.getElementById('filesPanel');
    if (!panel || openFilesTab !== 'files' || !target || !target.closest) return null;
    const card = target.closest('.card[data-file-index]');
    return (card && panel.contains(card)) ? card : null;
  }

  function stop() {
    if (pressTimer) { clearTimeout(pressTimer); pressTimer = null; }
  }

  document.addEventListener('touchstart', function(e) {
    stop();
    const card = cardOf(e.target);
    if (!card || !e.touches || e.touches.length !== 1) return;
    startX = e.touches[0].clientX;
    startY = e.touches[0].clientY;
    pressTimer = setTimeout(function() {
      pressTimer = null;
      showFileMenu(card);
    }, 550);
  }, { passive: true });

  document.addEventListener('touchmove', function(e) {
    if (!pressTimer || !e.touches || !e.touches[0]) return;
    if (Math.abs(e.touches[0].clientX - startX) > 10 || Math.abs(e.touches[0].clientY - startY) > 10) stop();
  }, { passive: true });
  document.addEventListener('touchend', stop, { passive: true });
  document.addEventListener('touchcancel', stop, { passive: true });

  document.addEventListener('contextmenu', function(e) {
    const card = cardOf(e.target);
    if (!card) return;
    e.preventDefault();
    stop();
    showFileMenu(card);
  });
})();

function webChoice(kind, title, choices, onPick) {
  const old = document.getElementById('webChoiceOverlay');
  if (old) return;
  const ov = document.createElement('div');
  ov.id = 'webChoiceOverlay';
  ov.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;background:rgba(0,0,0,0.6);z-index:9998;display:flex;align-items:center;justify-content:center;padding:16px;';
  const box = document.createElement('div');
  box.style.cssText = 'background:#2B2D33;border-radius:16px;width:100%;max-width:460px;color:#fff;box-sizing:border-box;overflow:hidden;';
  const head = document.createElement('div');
  head.style.cssText = 'background:#353840;padding:16px 20px;border-bottom:3px solid #4DD0C2;';
  head.innerHTML = '<div style="font-size:14px;color:#AAB2BD;">' + escapeHtml(kind) + '</div>' +
    '<div style="font-size:20px;font-weight:bold;word-break:break-all;margin-top:2px;">' + escapeHtml(title) + '</div>';
  box.appendChild(head);
  const list = document.createElement('div');
  list.style.cssText = 'max-height:55vh;overflow:auto;padding:0;';
  choices.forEach(function(c, i) {
    const row = document.createElement('div');
    row.className = 'webChoiceRow';
    row.style.cssText = 'display:flex;align-items:center;gap:16px;padding:16px 20px;cursor:pointer;' + (i > 0 ? 'border-top:1px solid #444850;' : '');
    row.innerHTML = '<span style="width:34px;height:34px;display:inline-flex;align-items:center;justify-content:center;flex:none;">' + iconSvg(c.icon).replace('class="ico"', 'class="ico" style="width:32px;height:32px;margin:0;"') + '</span>' +
      '<span><div style="font-size:20px;">' + escapeHtml(c.label) + '</div>' +
      '<div style="font-size:15px;color:#AAB2BD;">' + escapeHtml(c.hint) + '</div></span>';
    row.onclick = function() { ov.remove(); onPick(i); };
    list.appendChild(row);
  });
  box.appendChild(list);
  const cancel = document.createElement('div');
  cancel.style.cssText = 'display:flex;align-items:center;gap:16px;padding:16px 20px;border-top:3px solid #4DD0C2;cursor:pointer;color:#4DD0C2;font-size:22px;';
  cancel.innerHTML = '<span style="width:34px;height:34px;display:inline-flex;align-items:center;justify-content:center;flex:none;">' + iconSvg('selectnone').replace('class="ico"', 'class="ico" style="width:34px;height:34px;margin:0;"') + '</span>Cancel';
  cancel.className = 'webChoiceRow';
  cancel.onclick = function() { ov.remove(); };
  box.appendChild(cancel);
  ov.onclick = function(e) { if (e.target === ov) ov.remove(); };
  function choiceRowOf(t) {
    while (t && t !== ov) {
      if (t.classList && t.classList.contains('webChoiceRow')) return t;
      t = t.parentNode;
    }
    return null;
  }
  function clearChoicePress() {
    const all = ov.querySelectorAll('.webChoiceRow.pressed');
    for (let k = 0; k < all.length; k++) all[k].classList.remove('pressed');
  }
  ov.addEventListener('touchstart', function(e) {
    const r = choiceRowOf(e.target);
    if (r) r.classList.add('pressed');
  }, { passive: true });
  ov.addEventListener('touchmove', clearChoicePress, { passive: true });
  ov.addEventListener('touchend', function() { setTimeout(clearChoicePress, 120); }, { passive: true });
  ov.addEventListener('touchcancel', clearChoicePress, { passive: true });
  ov.appendChild(box);
  document.body.appendChild(ov);
}

(function() {
  let pressedBtn = null, clearTimer = null;
  function release() {
    if (clearTimer) { clearTimeout(clearTimer); clearTimer = null; }
    if (pressedBtn) { pressedBtn.classList.remove('webPressed'); pressedBtn = null; }
  }
  function begin(e) {
    const t = e.target;
    if (!t || !t.closest) return;
    const b = t.closest('button');
    if (!b) return;
    if (!b.closest('#libraryPanel') && !b.closest('#webBoxOverlay') && !b.closest('#filesPanel') && b.id !== 'updateBtn') return;
    release();
    pressedBtn = b;
    b.classList.add('webPressed');
  }
  function end() {
    if (!pressedBtn) return;
    clearTimer = setTimeout(release, 350);
  }
  document.addEventListener('touchstart', begin, { passive: true });
  document.addEventListener('touchend', end, { passive: true });
  document.addEventListener('touchcancel', release, { passive: true });
  document.addEventListener('touchmove', release, { passive: true });
  document.addEventListener('mousedown', begin);
  document.addEventListener('mouseup', end);
})();

async function reloadFilesList(index) {
  try {
    const res = await api('/api/torrent_files?index=' + index);
    const data = await res.json();
    if (openFilesIndex !== index) return;
    if (data.ok && data.ready) {
      lastFilesList = data.files || [];
      renderFilesPanel();
    }
  } catch (e) {}
}

function showFileMenu(card) {
  const index = openFilesIndex;
  const fileIndex = Number(card.getAttribute('data-file-index'));
  if (index === null || !isFinite(fileIndex)) return;

  let f = null;
  for (let i = 0; i < lastFilesList.length; i++) {
    if (lastFilesList[i].index === fileIndex) { f = lastFilesList[i]; break; }
  }
  if (!f) return;

  const baseName = String(f.name || '').split('/').pop();
  const streamUrl = '/stream/' + index + '/' + f.index + '/' + encodeURIComponent(baseName).replace(/'/g, '%27');
  const downloadUrl = '/download/' + index + '/' + f.index;

  const choices = [
    { label: 'Open', hint: 'Opens it in the browser', icon: 'openapp' },
    { label: 'Share', hint: 'Sends it to another app', icon: 'share' },
    { label: 'Delete', hint: 'Removes the file from the phone', icon: 'trashred' },
    { label: 'Rename', hint: 'Changes the file name', icon: 'edit' }
  ];

  webChoice('File', baseName, choices, function(which) {
    if (which === 0) {
      window.open(streamUrl, '_blank');
    } else if (which === 1) {
      const absolute = location.origin + downloadUrl;
      if (navigator.share) {
        navigator.share({ title: baseName, url: absolute }).catch(function() {});
      } else {
        webBox('Share', false, '', 'Copy this link and send it from any app.', 'Close', function() { return true; });
        const inp = document.querySelector('#webBoxOverlay input');
        if (inp) { inp.value = absolute; inp.select(); }
      }
    } else if (which === 2) {
      webBox('Delete file?', null, '', baseName, 'Delete', async function() {
        const res = await api('/api/torrent_file_delete', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ index: String(index), file: String(f.index) })
        });
        const data = await res.json();
        if (!data.ok) return data.error || 'Could not delete file';
        reloadFilesList(index);
        return true;
      });
    } else if (which === 3) {
      webBox('Rename file', false, 'File name', '', 'Rename', async function(value) {
        const name = String(value || '').trim();
        if (!name) return 'Name cannot be empty';
        const res = await api('/api/torrent_file_rename', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ index: String(index), file: String(f.index), name: name })
        });
        const data = await res.json();
        if (!data.ok) return data.error || 'Could not rename file';
        reloadFilesList(index);
        return true;
      });
      const inp = document.querySelector('#webBoxOverlay input');
      if (inp) {
        inp.value = baseName;
        inp.focus();
        const dot = baseName.lastIndexOf('.');
        try { inp.setSelectionRange(0, dot > 0 ? dot : baseName.length); } catch (e) {}
      }
    }
  });
}

// The exact MediaInfo report of a file (same text as the MediaInfo program), in a window with Copy and Close.
async function showMediaInfoPanel(url) {
  const back = document.createElement('div');
  back.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;z-index:9000;background:rgba(0,0,0,0.65);display:flex;align-items:center;justify-content:center;';
  const box = document.createElement('div');
  box.style.cssText = 'background:#0A1628;border:1px solid #1E4FA3;border-radius:12px;width:min(96vw,900px);max-height:92vh;display:flex;flex-direction:column;overflow:hidden;';
  const tabCss = 'flex:1;padding:9px 6px;border:1px solid #4A7BAF;border-radius:8px;color:#fff;font-weight:bold;cursor:pointer;';
  box.innerHTML = '<div style="background:#0D47A1;padding:12px 16px;font-size:20px;font-weight:bold;color:#fff;">Media info</div>' +
    '<div style="display:flex;gap:8px;padding:10px 12px 0 12px;"><button id="miExact" style="' + tabCss + '">' + iconSvg('mi_exact') + 'Exact</button><button id="miLight" style="' + tabCss + '">' + iconSvg('mi_light') + 'Light</button></div>' +
    '<pre id="miText" style="margin:0;padding:12px 14px;overflow:auto;flex:1 1 auto;white-space:pre;font-size:13px;color:#fff;font-family:monospace;user-select:text;">Reading the file...</pre>' +
    '<div class="actions" style="padding:10px 12px;"><button class="secondary" id="miCopy">Copy</button><button class="secondary" id="miClose">Close</button></div>';
  back.appendChild(box);
  document.body.appendChild(back);
  const pre = box.querySelector('#miText');
  pre.style.touchAction = 'pan-x pan-y';
  let miSize = 13, pinchDist = 0;
  function miDist(t) { const dx = t[0].clientX - t[1].clientX, dy = t[0].clientY - t[1].clientY; return Math.sqrt(dx * dx + dy * dy); }
  pre.addEventListener('touchstart', function(e) { if (e.touches.length === 2) pinchDist = miDist(e.touches); }, { passive: true });
  pre.addEventListener('touchmove', function(e) {
    if (e.touches.length !== 2 || !pinchDist) return;
    e.preventDefault();
    const d = miDist(e.touches);
    miSize = Math.max(6, Math.min(44, miSize * d / pinchDist));
    pinchDist = d;
    pre.style.fontSize = miSize + 'px';
  }, { passive: false });
  pre.addEventListener('touchend', function(e) { if (e.touches.length < 2) pinchDist = 0; }, { passive: true });
  pre.addEventListener('wheel', function(e) {
    if (!e.ctrlKey) return;
    e.preventDefault();
    miSize = Math.max(6, Math.min(44, miSize * (e.deltaY < 0 ? 1.1 : 1 / 1.1)));
    pre.style.fontSize = miSize + 'px';
  }, { passive: false });
  let report = '';
  let seq = 0;
  box.querySelector('#miClose').onclick = function() { back.remove(); };
  back.addEventListener('click', function(e) { if (e.target === back) back.remove(); });
  box.querySelector('#miCopy').onclick = async function() {
    if (!report) return;
    const ok = await copyText(report);
    if (ok) dToast('Copied'); else window.prompt('Copy this manually:', report);
  };
  async function load(light) {
    const mine = ++seq;
    box.querySelector('#miExact').style.background = light ? '#1B3A5C' : '#2A5A8C';
    box.querySelector('#miLight').style.background = light ? '#2A5A8C' : '#1B3A5C';
    report = '';
    pre.textContent = 'Reading the file...';
    let u = url;
    if (light) u = url.indexOf('/api/direct/mediainfo') === 0 ? url.replace('/api/direct/mediainfo', '/api/direct/mediainfolight') : url + '&mode=light';
    try {
      const res = await api(u);
      const d = await res.json();
      if (mine !== seq) return;
      if (d.ok) { report = d.text; pre.textContent = d.text; }
      else pre.textContent = d.error || 'MediaInfo could not read this file';
    } catch (e) {
      if (mine === seq) pre.textContent = 'Could not reach the phone';
    }
  }
  box.querySelector('#miExact').onclick = function() { load(false); };
  box.querySelector('#miLight').onclick = function() { load(true); };
  load(false);
}

function renderFileRow(torrentIndex, f) {
  const rowId = 'frow_' + torrentIndex + '_' + f.index;
  const baseName = String(f.name || '').split('/').pop();
  const streamUrl = '/stream/' + torrentIndex + '/' + f.index + '/' + encodeURIComponent(baseName).replace(/'/g, '%27');
  const downloadUrl = '/download/' + torrentIndex + '/' + f.index;
  const kind = fileKind(f.name);

  let actionBtn = '';
  if (kind === 'video' || kind === 'audio') {
    if ((Number(f.percent) || 0) < 100) {
      actionBtn = '<button onclick="streamTorrent(' + torrentIndex + ', ' + f.index + ')">Stream</button>';
    } else {
      actionBtn = '<button onclick="playMedia(\'' + rowId + '\', \'' + streamUrl + '\', \'' + kind + '\')">Play</button>';
    }
  } else if (kind === 'text') {
    actionBtn = '<button onclick="viewText(\'' + rowId + '\', \'' + streamUrl + '\')">View</button>';
  } else if (kind === 'image') {
    actionBtn = '<button onclick="viewImage(\'' + rowId + '\', \'' + streamUrl + '\')">View</button>';
  } else {
    // apk, sqlite, anything else: show the start of it as plain text
    const asTextUrl = '/stream/' + torrentIndex + '/' + f.index + '/' + encodeURIComponent(baseName + '.astext').replace(/'/g, '%27');
    actionBtn = '<button class="secondary" onclick="viewText(\'' + rowId + '\', \'' + asTextUrl + '\', true)">View as text</button>';
  }

  const percent = Number(f.percent) || 0;
  const info = fileInfoParts(torrentIndex, f, true);

  // ptext_/pbar_ get updated in place every second (see
  // refreshFilesPanelProgress) rather than by re-rendering the whole
  // row - a full re-render would wipe out whatever's sitting in the
  // #rowId viewer slot below (a playing <video>/<audio>, an open text
  // view), the same reason the files panel itself lives outside the
  // auto-refreshed torrent list.
  return '<div class="card" style="margin:8px 0;" data-file-index="' + f.index + '">' +
    '<div class="meta">' + fileTypeIcon(f.name) + ' ' + escapeHtml(f.name) + ' (' + formatSize(f.size) + ')</div>' +
    '<div class="meta" id="ptext_' + rowId + '">' + escapeHtml(info.progress) + '</div>' +
    '<div class="meta" id="pavail_' + rowId + '">' + escapeHtml(info.swarm) + '</div>' +
    '<div class="bar fbar"><div class="fill" id="pbar_' + rowId + '" style="width:' + percent + '%"></div><span class="barText" id="pbt_' + rowId + '">' + fmtPct(percent) + '</span></div>' +
    '<div class="actions">' + actionBtn +
      '<button class="secondary" onclick="window.location.href=\'' + downloadUrl + '\'">Download</button>' +
      '<button class="secondary" style="background:#0B6E4F;border:3px solid #8BC34A;color:#fff;font-weight:bold;font-size:16px;padding:12px 18px;" onclick="showMediaInfoPanel(\'/api/mediainfo?index=' + torrentIndex + '&file=' + f.index + '\')">' + iconSvg('mediainfo') + 'Media info</button>' +
    '</div>' +
    '<div id="' + rowId + '"></div>' +
  '</div>';
}

// Priority tab row: a checkbox (checked = will download, unchecked =
// skip - same binary choice MainActivity.setTorrentFilePriorities
// supports, there's no tiered Low/Normal/High at the native level) plus
// this file's Seeds/Peers, same figures the app's own Files tab shows
// inline. Defaults to f.selected, which the server derives from the
// saved "file_priorities" prefs (or "everything selected" if nothing
// was ever saved for this torrent) - never from list index.
function renderPriorityRow(torrentIndex, f) {
  const rowId = 'frow_' + torrentIndex + '_' + f.index;
  const checked = f.selected !== false;
  const info = fileInfoParts(torrentIndex, f, true);

  return '<div class="card" style="margin:8px 0;" data-file-index="' + f.index + '">' +
    '<label class="meta">' +
      '<input type="checkbox" class="priorityCheck" data-index="' + f.index + '"' + (checked ? ' checked' : '') + '> ' +
      fileTypeIcon(f.name) + ' ' + escapeHtml(f.name) + ' (' + formatSize(f.size) + ')' +
    '</label>' +
    '<div class="meta" style="white-space:pre-line;" id="pswarm_' + rowId + '">' +
      escapeHtml(info.progress + '\n' + info.swarm) +
    '</div>' +
  '</div>';
}

// Same two lines as the app's own Files tab for each file:
//   Progress: P%  |  done / total  |  down speed  |  ETA
//   Seeds a (b)  Peers c (d)  |  Uploading to N peers  |  Availability  |  Copies
// libtorrent has no per-file rate, so (like the app) speed and ETA are
// estimated from how many bytes of the file arrived since the last
// sample. update = true takes a new sample; call it once per file per
// refresh tick.
var fileRateSamples = {};

function formatFileEta(seconds) {
  if (seconds <= 0) return '--';
  const mins = Math.floor(seconds / 60);
  const hrs = Math.floor(mins / 60);
  const days = Math.floor(hrs / 24);
  if (days > 0) return days + 'd ' + (hrs % 24) + 'h';
  if (hrs > 0) return hrs + 'h ' + (mins % 60) + 'm';
  return mins + 'm';
}

function fileInfoParts(torrentIndex, f, update) {
  const key = torrentIndex + '_' + f.index;
  const now = Date.now();
  const size = Number(f.size) || 0;
  const downloaded = Number(f.downloaded) || 0;
  const remaining = size - downloaded;
  const prev = fileRateSamples[key];

  if (update) fileRateSamples[key] = { bytes: downloaded, time: now };

  let bytesPerSecond = 0;
  if (prev && (now - prev.time) < 6000) {
    const deltaBytes = downloaded - prev.bytes;
    const deltaSeconds = (now - prev.time) / 1000;
    if (deltaBytes > 0 && deltaSeconds > 0) bytesPerSecond = deltaBytes / deltaSeconds;
  }

  const eta = (remaining <= 0 || bytesPerSecond <= 0) ? '--' : formatFileEta(Math.floor(remaining / bytesPerSecond));
  const uploading = Number(f.uploading) || 0;
  const sep = '  \u2022  ';

  return {
    progress: 'Progress: ' + fmtPct(f.percent) + sep +
      formatSize(downloaded) + ' / ' + formatSize(size) + sep +
      '\u2193 ' + formatSize(Math.floor(bytesPerSecond)) + '/s' + sep + 'ETA: ' + eta,
    swarm: 'Seeds ' + (Number(f.seeds) || 0) + ' (' + (Number(f.totalSeeds) || 0) + ')' +
      '  Peers ' + (Number(f.peers) || 0) + ' (' + (Number(f.totalPeers) || 0) + ')' +
      sep + 'Uploading to ' + uploading + (uploading === 1 ? ' peer' : ' peers') +
      sep + fileAvailabilityText(f)
  };
}

// % of this file's pieces that we or a connected peer has (-1 = unknown).
function fileAvailabilityText(f) {
  const a = (f.availability === undefined || f.availability === null) ? -1 : Number(f.availability);
  const c = (f.copiesMilli === undefined || f.copiesMilli === null) ? -1 : Number(f.copiesMilli);
  return (a < 0 ? 'Availability --' : 'Availability ' + a + '%') +
    '  \u2022  ' + (c < 0 ? 'Copies --' : 'Copies ' + (c / 1000).toFixed(3));
}

// Closes whichever viewer (video/audio/text/image) is currently open in
// this file row. Setting innerHTML = '' also removes any <video>/<audio>
// element in there, which stops playback - no separate pause step needed.
function closeViewer(rowId) {
  const el = document.getElementById(rowId);
  if (el) el.innerHTML = '';
}

function hideButton(rowId) {
  return '<div class="actions"><button class="secondary" onclick="closeViewer(\'' + rowId + '\')">Hide</button></div>';
}

// Stream button on a torrent card: picks the biggest video (else audio) file,
// checks free space, then plays it in a panel at the bottom of the page while
// it is still downloading.
function closeStreamPanel() {
  const old = document.getElementById('streamPanel');
  if (old) old.remove();
}

// Low-space confirmation: shows the warning with "Stream anyway" / "Cancel".
function askStreamAnyway(status, box, message, onConfirm) {
  status.textContent = '\u26A0 Low disk space - ' + (message || 'there may not be enough room for this file.');
  box.innerHTML = '<div class="actions"><button id="streamAnywayBtn">' + iconSvg('stream') + 'Stream anyway</button>' +
    '<button class="secondary" id="streamCancelBtn">Cancel</button></div>';
  document.getElementById('streamAnywayBtn').addEventListener('click', onConfirm);
  document.getElementById('streamCancelBtn').addEventListener('click', function() {
    box.innerHTML = '';
    status.textContent = 'Streaming cancelled.';
  });
}

// Streaming screen (same idea as the app): a ring that fills while the start
// of the file arrives, a piece map (green = downloaded, yellow = downloading
// now, grey = missing) and live numbers. The player starts by itself when the
// start is buffered, or earlier with Play now, and the numbers stay visible.
function closeStreamScreen() {
  const old = document.getElementById('streamInfoOverlay');
  if (old) old.remove();
}

function streamSpeedText(bps) {
  const n = Number(bps) || 0;
  return n >= 1048576 ? (n / 1048576).toFixed(1) + ' MB/s' : (n / 1024).toFixed(1) + ' KB/s';
}

function drawStreamMap(canvas, states) {
  const w = canvas.clientWidth || 300;
  const h = canvas.clientHeight || 26;
  if (canvas.width !== w) canvas.width = w;
  if (canvas.height !== h) canvas.height = h;
  const g = canvas.getContext('2d');
  g.fillStyle = '#C9CCD1';
  g.fillRect(0, 0, w, h);
  const n = states.length;
  if (!n) return;
  for (let x = 0; x < w; x++) {
    const from = Math.floor(x * n / w);
    let to = Math.floor((x + 1) * n / w);
    if (to <= from) to = from + 1;
    if (to > n) to = n;
    let have = 0;
    let dl = 0;
    for (let i = from; i < to; i++) {
      const c = states.charAt(i);
      if (c === '2') have++;
      else if (c === '1') dl++;
    }
    if (dl > 0) {
      g.fillStyle = '#FFEB3B';
    } else if (have > 0) {
      g.fillStyle = 'rgba(46,158,46,' + Math.max(0.35, have / (to - from)).toFixed(2) + ')';
    } else {
      continue;
    }
    g.fillRect(x, 0, 1, h);
  }
}

function openStreamScreen(index, fileIndex, baseName, url, kind) {
  closeStreamScreen();
  const word = kind === 'video' ? 'video' : 'audio';
  const ov = document.createElement('div');
  ov.id = 'streamInfoOverlay';
  ov.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;z-index:9000;background:#0F141C;color:#fff;overflow:auto;padding:18px 16px 16px;box-sizing:border-box;';
  ov.innerHTML =
    '<div style="max-width:520px;margin:0 auto;">' +
      '<div style="font-size:24px;font-weight:600;">Streaming</div>' +
      '<div style="font-size:13px;color:#B7C9EE;word-break:break-all;margin:4px 0 12px;">' + escapeHtml(baseName) + '</div>' +
      '<div id="siPlayer" style="display:flex;flex-direction:column;align-items:center;">' +
        '<svg width="130" height="130" viewBox="0 0 120 120">' +
          '<circle cx="60" cy="60" r="48" fill="none" stroke="#1D2633" stroke-width="10"></circle>' +
          '<circle id="siArc" cx="60" cy="60" r="48" fill="none" stroke="#4FD1C5" stroke-width="10" stroke-dasharray="0 302" transform="rotate(-90 60 60)"></circle>' +
          '<text id="siPct" x="60" y="68" text-anchor="middle" font-size="24" font-weight="700" fill="#FFFFFF">0%</text>' +
        '</svg>' +
      '</div>' +
      '<div id="siLabel" style="text-align:center;font-size:16px;margin-top:8px;">Buffering the start of the ' + word + '</div>' +
      '<div id="siSub" style="text-align:center;font-size:12px;color:#B7C9EE;margin-bottom:16px;">It starts by itself when it is ready</div>' +
      '<div style="display:flex;justify-content:space-between;font-size:14px;"><span id="siProg">Download progress: 0%</span><span id="siSpeed"></span></div>' +
      '<canvas id="siMap" style="width:100%;height:26px;display:block;margin-top:6px;background:#C9CCD1;"></canvas>' +
      '<div style="font-size:11px;color:#B7C9EE;margin:4px 0 12px;">' +
        '<span style="color:#2E9E2E;">&#9632;</span> downloaded &nbsp; ' +
        '<span style="color:#FFEB3B;">&#9632;</span> downloading now &nbsp; ' +
        '<span style="color:#C9CCD1;">&#9632;</span> missing</div>' +
      '<div id="siDone" style="font-size:14px;margin:2px 0;">Completed: -</div>' +
      '<div id="siPeers" style="font-size:14px;margin:2px 0;">Active peers: -</div>' +
      '<div id="siPieces" style="font-size:14px;margin:2px 0;">Pieces: -</div>' +
      '<div id="siStatus" style="font-size:14px;margin:2px 0 16px;">Status: Starting</div>' +
      '<div style="display:flex;justify-content:flex-end;gap:10px;">' +
        '<button class="secondary" id="siClose">Close</button>' +
        '<button id="siPlay">Play now</button>' +
      '</div>' +
    '</div>';
  document.body.appendChild(ov);

  let launched = false;

  function launch() {
    if (launched) return;
    launched = true;
    const slot = document.getElementById('siPlayer');
    const label = document.getElementById('siLabel');
    const sub = document.getElementById('siSub');
    if (!slot) return;
    slot.innerHTML = '<' + (kind === 'video' ? 'video' : 'audio') + ' id="streamEl" controls autoplay playsinline style="width:100%;max-height:300px;background:#000;" src="' + url + '"></' + (kind === 'video' ? 'video' : 'audio') + '>';
    label.textContent = 'Starting playback...';
    sub.textContent = 'The numbers below keep updating while you watch';
    const play = document.getElementById('siPlay');
    if (play) play.style.display = 'none';
    const el = document.getElementById('streamEl');
    el.addEventListener('waiting', function() { label.textContent = 'Buffering...'; });
    el.addEventListener('stalled', function() { label.textContent = 'Waiting for more data from peers...'; });
    el.addEventListener('playing', function() { label.textContent = 'Playing'; });
    el.addEventListener('error', function() {
      label.textContent = 'This browser cannot play this file (MKV and some codecs are not supported). Use the Stream button in the app instead.';
    });
  }

  // A short pause so the pressed look is seen before the action runs.
  // The file-selection screen of a newly added torrent must not be hidden
  // behind this screen: keep it out of the way while that panel is open.
  const hideWatch = setInterval(function() {
    const me = document.getElementById('streamInfoOverlay');
    if (!me) { clearInterval(hideWatch); return; }
    const up = document.getElementById('uploadPanel');
    const open = up && window.getComputedStyle(up).display !== 'none';
    me.style.display = open ? 'none' : 'block';
  }, 250);

  document.getElementById('siClose').addEventListener('click', function() { setTimeout(closeStreamScreen, 180); });
  document.getElementById('siPlay').addEventListener('click', function() { setTimeout(launch, 180); });

  async function loop(first) {
    if (!document.getElementById('streamInfoOverlay')) return;
    try {
      const res = await api('/api/stream_status?index=' + index + '&file=' + fileIndex + (first ? '&prepare=1' : ''));
      const d = await res.json();
      if (!document.getElementById('streamInfoOverlay')) return;
      if (d.ok) {
        const pct = d.total > 0 ? Math.min(100, Math.floor(d.have * 100 / d.total)) : 0;
        const arc = document.getElementById('siArc');
        const pctEl = document.getElementById('siPct');
        if (arc) arc.setAttribute('stroke-dasharray', (302 * pct / 100).toFixed(1) + ' 302');
        if (pctEl) pctEl.textContent = pct + '%';
        const label = document.getElementById('siLabel');
        if (label && !launched) label.textContent = 'Buffering the start of the ' + word + ' (' + pct + '%)';
        const filePct = d.size > 0 ? Math.min(100, Math.floor(d.done * 100 / d.size)) : 0;
        document.getElementById('siProg').textContent = 'Download progress: ' + filePct + '%';
        document.getElementById('siSpeed').textContent = streamSpeedText(d.rate);
        document.getElementById('siDone').textContent = 'Completed: ' + formatSize(d.done) + ' / ' + formatSize(d.size);
        document.getElementById('siPeers').textContent = 'Active peers: ' + d.peers;
        document.getElementById('siPieces').textContent = 'Pieces: ' + d.first + '...' + d.last + '.';
        document.getElementById('siStatus').textContent = 'Status: ' + d.status;
        drawStreamMap(document.getElementById('siMap'), d.states || '');
        if (!launched && d.total > 0 && d.have >= d.total) launch();
      } else {
        const st = document.getElementById('siStatus');
        if (st) st.textContent = 'Status: ' + (d.error || 'Waiting');
      }
    } catch (e) {}
    setTimeout(function() { loop(false); }, 1000);
  }
  loop(true);
}

async function streamTorrent(index, preFile) {
  closeStreamPanel();
  const panel = document.createElement('div');
  panel.id = 'streamPanel';
  panel.style.cssText = 'position:fixed;left:8px;right:8px;bottom:8px;z-index:60;background:#161b22;border:1px solid #30363d;border-radius:12px;padding:12px;box-shadow:0 4px 20px #000a;';
  panel.innerHTML = '<div class="name">Stream</div><div class="meta" id="streamStatus">Looking for a video file...</div>' +
    '<div id="streamBox"></div>' +
    '<div class="actions"><button class="secondary" onclick="closeStreamPanel()">Close</button></div>';
  document.body.appendChild(panel);

  const status = document.getElementById('streamStatus');
  const box = document.getElementById('streamBox');

  try {
    const res = await api('/api/torrent_files?index=' + index);
    const data = await res.json();
    if (!data.ok || !data.ready) {
      status.textContent = 'Not ready yet - still fetching metadata. Try again in a moment.';
      return;
    }

    const videos = [];
    const audios = [];
    (data.files || []).forEach(function(f) {
      const k = fileKind(f.name);
      if (k === 'video') videos.push({ f: f, kind: k });
      else if (k === 'audio') audios.push({ f: f, kind: k });
    });
    videos.sort(function(a, b) { return Number(b.f.size || 0) - Number(a.f.size || 0); });
    audios.sort(function(a, b) { return String(a.f.name).toLowerCase() < String(b.f.name).toLowerCase() ? -1 : 1; });

    if (videos.length === 0 && audios.length === 0) {
      status.textContent = 'No video or audio file found in this torrent.';
      return;
    }

    const playFile = async function(best) {
      const chk = await api('/api/stream_check?index=' + index + '&file=' + best.f.index);
      const chkData = await chk.json();

      const baseName = String(best.f.name || '').split('/').pop();
      const url = '/stream/' + index + '/' + best.f.index + '/' + encodeURIComponent(baseName).replace(/'/g, '%27');

      const begin = function() {
        closeStreamPanel();
        openStreamScreen(index, best.f.index, baseName, url, best.kind);
      };

      if (chkData.ok) {
        begin();
      } else if (chkData.low) {
        askStreamAnyway(status, box, chkData.error, async function() {
          await api('/api/stream_allow?index=' + index + '&file=' + best.f.index);
          box.innerHTML = '';
          begin();
        });
      } else {
        status.textContent = chkData.error || 'Cannot stream right now.';
      }
    };

    if (preFile !== undefined && preFile !== null) {
      const preset = videos.concat(audios).filter(function(c) { return c.f.index === preFile; })[0];
      if (preset) { await playFile(preset); return; }
    }

    if (videos.length + audios.length > 1) {
      // More than one playable file (several episodes, or video plus audio): let the user choose.
      status.textContent = 'This torrent has several files. Choose what to stream:';
      box.innerHTML = '';
      const list = document.createElement('div');
      list.style.cssText = 'max-height:220px;overflow:auto;margin:8px 0;';
      videos.concat(audios).forEach(function(c) {
        const b = document.createElement('button');
        b.className = 'secondary';
        b.style.cssText = 'display:block;width:100%;text-align:left;margin:4px 0;';
        b.textContent = (c.kind === 'video' ? '\u{1F3AC} ' : '\u{1F3B5} ') + String(c.f.name || '').split('/').pop() + ' (' + formatSize(c.f.size) + ')';
        b.addEventListener('click', function() {
          list.remove();
          playFile(c);
        });
        list.appendChild(b);
      });
      box.appendChild(list);
      return;
    }

    await playFile(videos.length > 0 ? videos[0] : audios.slice().sort(function(a, b) { return Number(b.f.size || 0) - Number(a.f.size || 0); })[0]);
  } catch (e) {
    status.textContent = 'Could not start streaming.';
  }
}

function startPlayback(rowId, url, kind) {
  const el = document.getElementById(rowId);
  if (kind === 'video') {
    el.innerHTML = '<video controls autoplay style="width:100%;max-height:360px;" src="' + url + '"></video>' + hideButton(rowId);
  } else {
    el.innerHTML = '<audio controls autoplay style="width:100%;" src="' + url + '"></audio>' + hideButton(rowId);
  }
}

async function playMedia(rowId, url, kind) {
  const el = document.getElementById(rowId);
  const m = /^\/stream\/(\d+)\/(\d+)/.exec(url);
  if (!m) { startPlayback(rowId, url, kind); return; }

  try {
    const chk = await api('/api/stream_check?index=' + m[1] + '&file=' + m[2]);
    const chkData = await chk.json();
    if (chkData.ok || !chkData.low) { startPlayback(rowId, url, kind); return; }

    el.innerHTML = '<div class="meta" id="pmStatus"></div><div id="pmBox"></div>';
    askStreamAnyway(document.getElementById('pmStatus'), document.getElementById('pmBox'), chkData.error, async function() {
      await api('/api/stream_allow?index=' + m[1] + '&file=' + m[2]);
      startPlayback(rowId, url, kind);
    });
  } catch (e) {
    startPlayback(rowId, url, kind);
  }
}

// Status line with the same teal spinner as "Fetching magnet metadata".
function setBusyText(el, text, withBar) {
  if (el) el.innerHTML = '<span class="metaSpin"></span>' + escapeHtml(text) +
    (withBar ? '<div class="metaBar"><i></i></div>' : '');
}

async function viewText(rowId, url, partOnly) {
  if (partOnly) { viewTextChunk(rowId, url, true); return; }
  const el = document.getElementById(rowId);
  el.innerHTML = '<div class="empty"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></div>';
  try {
    const res = await fetch(url);
    const text = await res.text();
    el.innerHTML = '<pre style="white-space:pre-wrap;max-height:360px;overflow:auto;background:#0003;padding:8px;border-radius:6px;">' +
      escapeHtml(text) + '</pre>' + hideButton(rowId);
  } catch (e) {
    el.innerHTML = '<div class="empty">Could not load file.</div>' + hideButton(rowId);
  }
}

// "View as text" for any file (apk, sqlite...): 1 MB at a time, so a huge
// file can never freeze the page. "Load more" adds the next 1 MB.
const textViewState = {};

async function viewTextChunk(rowId, url, reset) {
  const el = document.getElementById(rowId);
  if (!el) return;
  const CHUNK = 1048576;
  let st = textViewState[rowId];
  if (reset || !st) {
    st = { url: url, next: 0, total: 0, text: '' };
    textViewState[rowId] = st;
    el.innerHTML = '<div class="empty"><span class="metaSpin"></span>Loading...<div class="metaBar"><i></i></div></div>';
  }

  try {
    const res = await fetch(st.url, { headers: { 'Range': 'bytes=' + st.next + '-' + (st.next + CHUNK - 1) } });
    const range = res.headers.get('Content-Range');
    const m = range ? /\/(\d+)$/.exec(range) : null;
    const chunk = await res.text();
    st.text += chunk;
    if (m) {
      st.total = Number(m[1]);
      st.next += CHUNK;
    } else {
      // the whole file came back at once
      st.total = chunk.length;
      st.next = st.total;
    }
    renderTextChunk(rowId);
  } catch (e) {
    el.innerHTML = '<div class="empty">Could not load file.</div>' + hideButton(rowId);
  }
}

function renderTextChunk(rowId) {
  const el = document.getElementById(rowId);
  const st = textViewState[rowId];
  if (!el || !st) return;
  const shown = Math.min(st.next, st.total);
  const more = st.next < st.total;
  el.innerHTML =
    '<div class="empty">Showing ' + formatSize(shown) + ' of ' + formatSize(st.total) + ' as text.</div>' +
    '<pre style="white-space:pre-wrap;max-height:360px;overflow:auto;background:#0003;padding:8px;border-radius:6px;">' +
    escapeHtml(st.text) + '</pre>' +
    '<div class="actions">' +
      (more ? '<button onclick="viewTextChunk(\'' + rowId + '\', \'\', false)">Load more</button>' : '') +
    '</div>' + hideButton(rowId);
}

function viewImage(rowId, url) {
  const el = document.getElementById(rowId);
  el.innerHTML = '<img src="' + url + '" style="max-width:100%;max-height:360px;">' + hideButton(rowId);
}

document.getElementById('pauseAllBtn').addEventListener('click', async function() {
  await api('/api/pause_all', { method: 'POST' });
  refresh();
});

document.getElementById('resumeAllBtn').addEventListener('click', async function() {
  await api('/api/resume_all', { method: 'POST' });
  refresh();
});

refresh();
setInterval(refresh, 1000);

// Coming back to the browser (it was minimised or on another tab): bring the
// list up to date at once instead of waiting for the next timer tick, and
// load the page fresh if the browser kept an old copy in its back-forward
// cache.
document.addEventListener('visibilitychange', function() {
  if (!document.hidden) refresh();
});
window.addEventListener('pageshow', function(e) {
  if (e.persisted) location.reload();
});

// Keep the open screen across a page reload: a torrent's panel (with its
// tab), or Global Statistics, Storage, Execution Log, Notifications,
// Backup, Online Search, Save Folder or RSS. Remembered in this browser
// tab only (sessionStorage) and restored once, right after the page starts.
const VIEW_KEY = 'torrentor_wui_view';
const VIEW_PANELS = [
  ['globalStatsPanel', 'openGlobalStats'],
  ['storagePanel', 'openStorage'],
  ['portFwdPanel', 'openPortFwd'],
  ['executionLogPanel', 'openExecutionLog'],
  ['notificationsPanel', 'openNotifications'],
  ['backupPanel', 'openBackup'],
  ['onlineSearchPanel', 'openOnlineSearch'],
  ['saveFolderPanel', 'openSaveFolder'],
  ['rssPanel', 'openRss']
];
let viewRestoreDone = false;

function currentViewState() {
  if (openFilesIndex !== null) {
    return { kind: 'torrent', index: openFilesIndex, tab: openFilesTab, y: window.scrollY || 0 };
  }
  for (let i = 0; i < VIEW_PANELS.length; i++) {
    const el = document.getElementById(VIEW_PANELS[i][0]);
    if (el && el.style.display === 'block') {
      return { kind: 'panel', fn: VIEW_PANELS[i][1], y: window.scrollY || 0 };
    }
  }
  return null;
}

function saveViewState() {
  if (!viewRestoreDone) return;
  try {
    const v = currentViewState();
    if (v) sessionStorage.setItem(VIEW_KEY, JSON.stringify(v));
    else sessionStorage.removeItem(VIEW_KEY);
  } catch (e) {}
}
setInterval(saveViewState, 400);
window.addEventListener('pagehide', saveViewState);

async function restoreViewState() {
  try {
    const raw = sessionStorage.getItem(VIEW_KEY);
    if (raw) {
      const v = JSON.parse(raw);
      if (v && v.kind === 'torrent' && typeof v.index === 'number' && openFilesIndex === null) {
        await toggleFiles(v.index);
        if (v.tab && v.tab !== 'files' && openFilesIndex === v.index) switchFilesTab(v.tab);
      } else if (v && v.kind === 'panel' && typeof window[v.fn] === 'function') {
        window[v.fn]();
      }
      if (v && v.y) setTimeout(function() { window.scrollTo(0, v.y); }, 700);
    }
  } catch (e) {}
  viewRestoreDone = true;
}
// Old saved format (no kind) is treated as a torrent panel.
(function() {
  try {
    const raw = sessionStorage.getItem(VIEW_KEY);
    if (raw) {
      const v = JSON.parse(raw);
      if (v && !v.kind && typeof v.index === 'number') {
        v.kind = 'torrent';
        sessionStorage.setItem(VIEW_KEY, JSON.stringify(v));
      }
    }
  } catch (e) {}
})();
setTimeout(restoreViewState, 300);

// Keep Select Torrents mode (and the ticked torrents) across a page reload,
// e.g. when the browser reloads this tab after you were on another tab.
// Remembered in this browser tab only (sessionStorage).
const SEL_KEY = 'torrentor_wui_sel';
let selRestoreDone = false;
function saveSelState() {
  if (!selRestoreDone) return;
  try {
    if (selectMode) sessionStorage.setItem(SEL_KEY, JSON.stringify({ items: Array.from(selectedTorrents) }));
    else sessionStorage.removeItem(SEL_KEY);
  } catch (e) {}
}
(function() {
  try {
    const raw = sessionStorage.getItem(SEL_KEY);
    if (raw) {
      const v = JSON.parse(raw);
      if (v && Array.isArray(v.items)) {
        selectMode = true;
        selectedTorrents = new Set(v.items.map(Number));
        setBtnLabel(document.getElementById('selectModeBtn'), 'select', 'Exit Select Mode');
        document.getElementById('selectActionsRow').style.display = 'flex';
        document.getElementById('selCount').textContent = selectedTorrents.size + ' selected';
        syncMainSelButtons();
      }
    }
  } catch (e) {}
  selRestoreDone = true;
})();
setInterval(saveSelState, 300);
window.addEventListener('pagehide', saveSelState);
document.addEventListener('visibilitychange', function() { if (document.hidden) saveSelState(); });

// Press feedback: whatever you press (buttons, tick rows, menu items, popup
// rows, torrent cards...) tints teal while the finger is down and for a
// moment after, so every tap visibly registers. Red buttons tint red.
(function() {
  var SEL = 'button, [role="button"], [role="option"], [onclick], label, summary, a[href], .trkRow, .rssCard, .card[data-tindex]';
  var cur = null, pendingEl = null, addTimer = null, shownAt = 0;
  function isBig(el) {
    var r = el.getBoundingClientRect();
    return r.width * r.height > 0.5 * window.innerWidth * window.innerHeight;
  }
  function pressable(t) {
    var el = (t && t.nodeType === 1) ? t : (t ? t.parentElement : null);
    var n = 0;
    // Anything inside the Auto-download row (the switch and its knob) has its
    // own press look, so no teal tint there.
    if (el && el.closest && el.closest('.rssAutoRow')) return null;
    while (el && el !== document.body && el !== document.documentElement && n < 8) {
      var hit = el.matches(SEL);
      if (!hit) {
        try { hit = window.getComputedStyle(el).cursor === 'pointer'; } catch (e) { hit = false; }
      }
      if (hit) return isBig(el) ? null : el;
      el = el.parentElement;
      n++;
    }
    return null;
  }
  function clearNow() {
    if (addTimer) { clearTimeout(addTimer); addTimer = null; }
    pendingEl = null;
    if (cur) {
      cur.classList.remove('pressedNow');
      cur.classList.remove('pressedDanger');
      cur.classList.remove('pressedSoft');
      cur = null;
    }
  }
  function apply(el) {
    cur = el;
    shownAt = Date.now();
    el.classList.add('pressedNow');
    if (el.classList.contains('danger') || el.getAttribute('data-icon') === 'trashred') el.classList.add('pressedDanger');
    if (el.matches('.card[data-tindex], .rssCard')) el.classList.add('pressedSoft');
  }
  document.addEventListener('pointerdown', function(e) {
    if (e.pointerType === 'mouse' && e.button !== 0) return;
    clearNow();
    var el = pressable(e.target);
    if (!el || el.disabled) return;
    pendingEl = el;
    addTimer = setTimeout(function() { addTimer = null; if (pendingEl) apply(pendingEl); }, 30);
  }, true);
  function release() {
    if (addTimer) {
      clearTimeout(addTimer);
      addTimer = null;
      if (pendingEl) apply(pendingEl);
    }
    var el = cur;
    if (!el) return;
    var wait = Math.max(0, 150 - (Date.now() - shownAt));
    setTimeout(function() { if (cur === el) clearNow(); }, wait);
  }
  document.addEventListener('pointerup', release, true);
  document.addEventListener('pointercancel', clearNow, true);
  window.addEventListener('scroll', clearNow, true);
})();

const AUTO_ICONS = {
  'Refresh': 'refresh', 'Refresh All': 'refresh',
  'Apply': 'check', 'Apply Threshold': 'check', 'Use This Folder': 'check',
  'Create Backup (download)': 'save', 'Restore': 'recheck',
  'Cancel': 'selectnone', 'Clear': 'selectnone', 'Clear all': 'selectnone', 'Reset filters': 'selectnone',
  'Clear Log': 'trashred', 'Copy Log': 'copy', 'Paste from Clipboard': 'copy',
  'Add All': 'plus',
  'Download All': 'download', 'Download Selected': 'download', 'Download': 'download',
  'Change Default Folder': 'edit', 'New Folder': 'foldernew', 'Create Folder Here': 'foldernew',
  'History': 'clock', 'Test': 'speed', 'Open Page': 'connection',
  'Select All': 'selectall', 'Select None': 'selectnone',
  'Pause Selected': 'pause', 'Resume Selected': 'play',
  'Remove Selected': 'trashred', 'Remove Selected + Files': 'trashred',
  'Force Recheck Selected': 'recheck', 'Force Reannounce Selected': 'reannounce',
  'Filters': 'filter', 'Providers': 'settings', 'Search': 'search', 'View': 'files', 'Play': 'play', 'Stream': 'stream'
};
function addMissingIcons() {
  document.querySelectorAll('button').forEach(function(btn) {
    if (btn.querySelector('svg')) return;
    const label = btn.textContent.trim();
    if (!Object.prototype.hasOwnProperty.call(AUTO_ICONS, label)) return;
    const name = AUTO_ICONS[label];
    if (!ICONS[name]) return;
    btn.innerHTML = iconSvg(name) + btn.innerHTML;
  });
}
addMissingIcons();
setInterval(addMissingIcons, 500);
(function() { var bi = document.getElementById('bkIco'); if (bi) bi.innerHTML = iconSvg('addfile'); })();
// ---- Clear "x" inside the magnet / hash box ----------------------------
(function() {
  const magnet = document.getElementById('magnetInput');
  const clearBtn = document.getElementById('magnetClearBtn');
  if (!magnet || !clearBtn) return;
  function sync() { clearBtn.style.display = magnet.value ? '' : 'none'; }
  magnet.addEventListener('input', sync);
  clearBtn.addEventListener('click', function() {
    magnet.value = '';
    sync();
    magnet.focus();
  });
  setInterval(sync, 300);   // also covers the box being filled / emptied by code
  sync();
})();

// The browser may refill form boxes after a reload or Back; never keep an
// old magnet / hash in the box.
window.addEventListener('pageshow', function() {
  const box = document.getElementById('magnetInput');
  if (box) box.value = '';
});

// Refresh button in the header: reload the torrent list and the tracker
// information right now (both also refresh by themselves on a timer).
document.getElementById('refreshBtn').addEventListener('click', async function() {
  const btn = this;
  btn.classList.remove('spin');
  void btn.offsetWidth;
  btn.classList.add('spin');
  refreshOk = true;
  try { await Promise.all([refresh(), fetchTrackerHosts()]); } catch (e) { refreshOk = false; }
  setTimeout(function() { btn.classList.remove('spin'); }, 700);
  if (refreshOk) showRefreshToast('Refreshed', false);
  else showRefreshToast("Couldn't reach the phone", true);
});

// Short message at the bottom of the page after pressing Refresh, so the
// press visibly did (or did not) work.
let refreshToastTimer = null;
function showRefreshToast(text, bad) {
  let el = document.getElementById('refreshToast');
  if (!el) {
    el = document.createElement('div');
    el.id = 'refreshToast';
    el.style.cssText = 'position:fixed;left:50%;bottom:72px;transform:translateX(-50%);z-index:100000;' +
      'padding:12px 22px;border-radius:0;font-size:18px;font-weight:700;color:#FFFFFF;' +
      'pointer-events:none;opacity:0;transition:opacity 0.2s;max-width:86vw;text-align:center;';
    document.body.appendChild(el);
  }
  el.textContent = text;
  el.style.background = bad ? '#5A1D20' : '#0D47A1';
  el.style.border = '5px solid ' + (bad ? '#FF5A5F' : '#000000');
  el.style.opacity = '1';
  if (refreshToastTimer) clearTimeout(refreshToastTimer);
  refreshToastTimer = setTimeout(function() { el.style.opacity = '0'; }, 1600);
}

// ---- "Paste from Clipboard" button (same idea as the app's) ------------
// One tap reads the clipboard; a magnet link or an info hash goes into the
// box. It never runs by itself. If the browser does not allow reading the
// clipboard on this address, the box is focused so the text can be pasted
// by long-pressing it.
(function() {
  const btn = document.getElementById('pasteBtn');
  const msg = document.getElementById('pasteMsg');
  const magnet = document.getElementById('magnetInput');
  if (!btn || !magnet) return;
  let msgTimer = null;
  function say(text) {
    msg.textContent = text;
    if (msgTimer) clearTimeout(msgTimer);
    msgTimer = setTimeout(function() { msg.textContent = ''; }, 4000);
  }
  function looksLikeTorrent(t) {
    return /^magnet:\?/i.test(t) || /^https?:\/\/\S+\.torrent(\?\S*)?$/i.test(t) || (t.length === 40 && !/[^0-9a-fA-F]/.test(t)) || (t.length === 32 && !/[^A-Za-z2-7]/.test(t));
  }
  btn.addEventListener('click', async function() {
    if (!navigator.clipboard || !navigator.clipboard.readText) {
      magnet.focus();
      say('Long-press the box and tap Paste');
      return;
    }
    try {
      const text = ((await navigator.clipboard.readText()) || '').trim();
      if (!text) { say('The clipboard is empty'); return; }
      if (!looksLikeTorrent(text)) { say("Clipboard doesn't contain a magnet link, hash or .torrent link"); return; }
      magnet.value = text;
      magnet.dispatchEvent(new Event('input'));
      say('Pasted');
    } catch (e) {
      magnet.focus();
      say('Long-press the box and tap Paste');
    }
  });
})();

// ---- Floating "+ Add" on every full-screen panel -----------------------
// The magnet / .torrent rows normally live at the top of the main page. On
// any other screen (Files, General, Statistics, RSS, ...) a "+ Add" button
// appears at the top; it moves those same rows into a small window (so the
// existing Add / Upload code keeps working untouched) and puts them back
// afterwards.
(function() {
  const magnet = document.getElementById('magnetInput');
  const fileIn = document.getElementById('torrentFileInput');
  if (!magnet || !fileIn) return;
  const rowA = magnet.closest('.row');
  const rowB = fileIn.closest('.row');
  const anchor = document.createElement('div');
  rowA.parentNode.insertBefore(anchor, rowA);

  const floatStrip = document.createElement('div');
  floatStrip.id = 'floatStrip';
  document.body.appendChild(floatStrip);

  const floatBtn = document.createElement('button');
  floatBtn.id = 'floatAddBtn';
  floatBtn.textContent = '+ Add';
  document.body.appendChild(floatBtn);

  // Refresh (icon + text) at the top right of every full-screen panel: a
  // copy of the header button that presses it, so it does the same thing.
  const headerRefresh = document.getElementById('refreshBtn');
  let floatRefresh = null;
  if (headerRefresh) {
    floatRefresh = headerRefresh.cloneNode(true);
    floatRefresh.id = 'floatRefreshBtn';
    floatRefresh.classList.remove('spin');
    document.body.appendChild(floatRefresh);
    floatRefresh.addEventListener('click', function() {
      floatRefresh.classList.remove('spin');
      void floatRefresh.offsetWidth;
      floatRefresh.classList.add('spin');
      headerRefresh.click();
      setTimeout(function() { floatRefresh.classList.remove('spin'); }, 700);
    });
  }

  const modal = document.createElement('div');
  modal.id = 'addModal';
  modal.innerHTML =
    '<div class="card">' +
    '<div class="overlayHeader"><div class="name">Add Torrent</div>' +
    '<button class="secondary" id="addModalCloseBtn">Close</button></div>' +
    '<div id="addModalBody"></div></div>';
  document.body.appendChild(modal);
  const body = document.getElementById('addModalBody');

  function isOpen() { return modal.style.display === 'flex'; }

  function openAdd() {
    body.appendChild(rowA);
    body.appendChild(rowB);
    modal.style.display = 'flex';
    floatBtn.style.display = 'none';
  }

  function closeAdd() {
    if (!isOpen()) return;
    anchor.parentNode.insertBefore(rowA, anchor.nextSibling);
    anchor.parentNode.insertBefore(rowB, rowA.nextSibling);
    modal.style.display = 'none';
  }

  floatBtn.addEventListener('click', openAdd);
  document.getElementById('addModalCloseBtn').addEventListener('click', closeAdd);
  modal.addEventListener('click', function(e) { if (e.target === modal) closeAdd(); });

  // Close once something was really submitted (not on an empty click).
  document.getElementById('addBtn').addEventListener('click', function() {
    if (isOpen() && magnet.value.trim() !== '') setTimeout(closeAdd, 400);
  });
  document.getElementById('uploadBtn').addEventListener('click', function() {
    if (isOpen() && fileIn.files && fileIn.files.length > 0) setTimeout(closeAdd, 400);
  });

  // Show the buttons only while some full-screen panel is open.
  function updateFloatButtons() {
    if (isOpen()) {
      floatBtn.style.display = 'none';
      floatStrip.style.display = 'none';
      if (floatRefresh) floatRefresh.style.display = 'none';
      return;
    }
    let any = false;
    document.querySelectorAll('.overlayPanel').forEach(function(p) {
      if (getComputedStyle(p).display !== 'none') any = true;
    });
    floatBtn.style.display = any ? 'block' : 'none';
    floatStrip.style.display = any ? 'block' : 'none';
    if (floatRefresh) floatRefresh.style.display = any ? 'inline-flex' : 'none';
  }
  setInterval(updateFloatButtons, 300);

})();

// =====================================================================
// Direct downloads (HTTP / HTTPS). Same engine as the app's Direct
// Download screens; every call goes to /api/direct/<name>.
// =====================================================================
let directItems = [];
let dStreamWanted = false;
let directSettings = { lastStream: false, unlimited: false, customConnections: 8, maxSimultaneous: 3, speedLimitKBps: 0, autoRetry: true, maxRetries: 5, defaultFolder: '', autoResume: true, networkMode: 'follow' };
let directDefaultFolder = '';
let directBusy = false;
let directDetailsId = null;
let directDetailsGroup = '';
let directTab = 0;
let dCardOrder = null;
let dSelected = new Set();
let dSuppressClickUntil = 0;
let dDetBuilt = false;
let dDetItem = null;
let dRadioSeq = 0;
const D_TABS = [['General', 'general'], ['Files', 'files'], ['Peers', 'peers'], ['Trackers', 'trackers'], ['Web Seeds', 'webseeds'], ['Swarm', 'swarm'], ['Pieces', 'pieces'], ['Statistics', 'statistics'], ['Comment', 'comment']];

function dSize(b) {
  b = Number(b) || 0;
  if (b < 1024) return b + ' B';
  const u = ['KB', 'MB', 'GB', 'TB'];
  let v = b, i = -1;
  do { v = v / 1024; i++; } while (v >= 1024 && i < 3);
  return (v >= 100 ? v.toFixed(0) : (v >= 10 ? v.toFixed(1) : v.toFixed(2))) + ' ' + u[i];
}
function dSpeed(b) { return dSize(b) + '/s'; }
function dEta(sec) {
  sec = Number(sec);
  if (!(sec >= 0)) return '--';
  const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = Math.floor(sec % 60);
  if (h > 0) return h + 'h ' + m + 'm';
  if (m > 0) return m + 'm ' + s + 's';
  return s + 's';
}
function dDate(ms) { return ms > 0 ? new Date(ms).toLocaleString() : '-'; }
function dPct(it) {
  const p = Number(it.percent);
  if (!(p >= 0)) return it.status === 'COMPLETED' ? '100%' : '...';
  return p >= 100 ? '100%' : p.toFixed(1) + '%';
}
function dPrioName(n) { return n === 2 ? 'High' : (n === 0 ? 'Low' : 'Normal'); }

async function dApi(name, body) {
  const opts = (body === undefined) ? undefined : { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) };
  const res = await api('/api/direct/' + name, opts);
  return res.json();
}

let dToastTimer = null;
function dToast(msg) {
  let el = document.getElementById('dToast');
  if (!el) {
    el = document.createElement('div');
    el.id = 'dToast';
    el.style.cssText = 'position:fixed;left:50%;bottom:70px;transform:translateX(-50%);background:#2B2E36;color:#fff;padding:10px 18px;border-radius:12px;z-index:100001;max-width:86%;text-align:center;box-shadow:0 6px 24px rgba(0,0,0,0.5);';
    document.body.appendChild(el);
  }
  el.textContent = msg;
  el.style.display = 'block';
  if (dToastTimer) clearTimeout(dToastTimer);
  dToastTimer = setTimeout(function() { el.style.display = 'none'; }, 2600);
}

// ---------------- the list on the main page ----------------
const D_STREAM_HELP = 'Downloads the file from the start, in order, so you can play it before it finishes. Slower than using all connections evenly. Off by default. (Needs a server that supports ranges.)';
const D_STREAM_NO_RANGES = "This server doesn't support range requests, so streaming isn't possible.";

function dSortList(list) {
  // None / Queue Order: the one that starts first is at the top (priority first, then the place in the queue).
  const base = list.slice().sort(function(a, b) {
    const pa = a.priority || 0, pb = b.priority || 0;
    if (pa !== pb) return pb - pa;
    return (a.queue || 0) - (b.queue || 0);
  });
  const byDate = function(desc) { return list.slice().sort(function(a, b) { return desc ? b.created - a.created : a.created - b.created; }); };
  const pct = function(x) { return x.percent >= 0 ? x.percent : 0; };
  const nm = function(x) { return String(x.name).toLowerCase(); };
  const stt = function(x) { return String(x.statusLabel).toLowerCase(); };
  switch (sortMode) {
    case 'Name (A-Z)': return base.sort(function(a, b) { return nm(a).localeCompare(nm(b)); });
    case 'Name (Z-A)': return base.sort(function(a, b) { return nm(b).localeCompare(nm(a)); });
    case 'Size (Largest First)': return base.sort(function(a, b) { return (b.total || 0) - (a.total || 0); });
    case 'Size (Smallest First)': return base.sort(function(a, b) { return (a.total || 0) - (b.total || 0); });
    case 'Date Added (Newest First)': return byDate(true);
    case 'Date Added (Oldest First)': return byDate(false);
    case 'Progress (Highest First)': return base.sort(function(a, b) { return pct(b) - pct(a); });
    case 'Progress (Lowest First)': return base.sort(function(a, b) { return pct(a) - pct(b); });
    case 'Status (A-Z)': return base.sort(function(a, b) { return stt(a).localeCompare(stt(b)); });
    case 'Status (Z-A)': return base.sort(function(a, b) { return stt(b).localeCompare(stt(a)); });
    default: return base;
  }
}

function directVisible(it) {
  if (typeof trackerFilter !== 'undefined' && trackerFilter) return false;
  const q = (typeof torrentSearchQuery === 'string' ? torrentSearchQuery : '').trim().toLowerCase();
  if (q && String(it.searchText || it.name).toLowerCase().indexOf(q) === -1) return false;
  switch (activeFilter) {
    case 'Downloading': return it.status === 'CHECKING' || it.status === 'QUEUED' || (it.status === 'DOWNLOADING' && it.speed > 0);
    case 'Stalled': return (it.status === 'DOWNLOADING' && !(it.speed > 0)) || it.status === 'FAILED';
    case 'Paused': return it.status === 'PAUSED';
    case 'Completed': return it.status === 'COMPLETED';
    case 'All': case 'Direct': return true;
    default: return false;
  }
}

function dCardHtml(it) {
  return '<div class="card dcard" data-did="' + escapeHtml(it.id) + '">' +
    '<label class="meta dSelLabel" style="display:none;"><input type="checkbox" class="dSelCheck"> Select</label>' +
    '<div class="dTags"><span class="dTag dTagBlue">' + iconSvg('directlink') + 'DIRECT</span><span class="dTag" data-f="prio"></span><span class="dTag" data-f="stag" style="background:#2E7D32;display:none;">Streaming</span></div>' +
    '<div class="name" data-f="name"></div>' +
    '<div class="meta" data-f="status"></div>' +
    '<div class="bar"><div class="fill" data-f="fill"></div><span class="barText" data-f="pct"></span></div>' +
    '<div class="meta" data-f="ready" style="display:none;"></div>' +
    '<div class="meta" data-f="line1"></div>' +
    '<div class="meta" data-f="line2"></div>' +
    '<div class="meta" data-f="note" style="color:#FFC107;"></div>' +
    '<div class="actions">' +
      '<button data-act="stream" style="background:#2E7D32;border-color:#66BB6A;color:#fff;">' + iconSvg('stream') + 'Stream</button>' +
      '<button data-act="pause">' + iconSvg('pause') + 'Pause</button>' +
      '<button data-act="resume">' + iconSvg('play') + 'Resume</button>' +
      '<button class="secondary" data-act="details">' + iconSvg('general') + 'Details</button>' +
      '<button class="secondary" data-act="retry">' + iconSvg('refresh') + 'Retry</button>' +
      '<button class="secondary" data-act="save">' + iconSvg('savephone') + 'Save to this device</button>' +
      '<button class="secondary" data-act="cancel">' + iconSvg('selectnone') + 'Cancel</button>' +
      '<button class="danger" data-act="delete">' + iconSvg('trashred') + 'Delete</button>' +
    '</div>' +
  '</div>';
}

function dSetText(el, text) { if (el && el.textContent !== text) el.textContent = text; }

// ---- all files chosen from one ZIP are one card
let dRows = [];

function dZipTitle(url) {
  let n = String(url || '').split('#')[0].split('?')[0];
  while (n.length > 0 && n.charAt(n.length - 1) === '/') n = n.slice(0, -1);
  n = n.substring(n.lastIndexOf('/') + 1);
  try { n = decodeURIComponent(n.replace(/\+/g, '%2B')); } catch (e) {}
  return n || 'ZIP file';
}

function dMakeGroupRow(g, members) {
  members = members.slice().sort(function(a, b) { return a.zipLocal - b.zipLocal; });
  let live = members.filter(function(m) { return m.status !== 'CANCELLED'; });
  if (live.length === 0) live = members;
  const has = function(st) { return live.some(function(m) { return m.status === st; }); };
  let status;
  if (has('DOWNLOADING')) status = 'DOWNLOADING';
  else if (has('CHECKING')) status = 'CHECKING';
  else if (has('QUEUED')) status = 'QUEUED';
  else if (has('PAUSED')) status = 'PAUSED';
  else if (has('FAILED')) status = 'FAILED';
  else if (live.every(function(m) { return m.status === 'COMPLETED'; })) status = 'COMPLETED';
  else status = live[0].status;
  let total = 0, done = 0, speed = 0, finished = 0;
  let created = members[0].created;
  members.forEach(function(m) { if (m.created < created) created = m.created; });
  live.forEach(function(m) {
    if (m.total > 0) total += m.total;
    done += m.done;
    if (m.status === 'DOWNLOADING') speed += m.speed;
    if (m.status === 'COMPLETED') finished++;
  });
  const failed = live.filter(function(m) { return m.status === 'FAILED'; });
  const failErr = failed.length > 0 ? (failed[0].error || 'unknown error') : '';
  const labels = { QUEUED: 'Queued', CHECKING: 'Checking the link...', DOWNLOADING: 'Downloading', PAUSED: 'Paused', COMPLETED: 'Completed', CANCELLED: 'Cancelled' };
  const statusLabel = status === 'FAILED' ? 'Failed: ' + failErr : (labels[status] || status);
  const allCancelled = members.every(function(m) { return m.status === 'CANCELLED'; });
  return {
    isGroup: true, id: 'g:' + g, group: g, members: members, live: live,
    name: dZipTitle(members[0].url),
    searchText: dZipTitle(members[0].url) + ' ' + members.map(function(m) { return m.name; }).join(' '),
    status: status, statusLabel: statusLabel,
    total: total, done: done, speed: speed, finished: finished,
    percent: total > 0 ? Math.round(done * 1000 / total) / 10 : -1,
    eta: (speed > 0 && total > done) ? Math.floor((total - done) / speed) : -1,
    created: created, failedCount: failed.length, failedError: failErr,
    priority: members.reduce(function(m, x) { return Math.max(m, x.priority || 0); }, 0),
    queue: members.reduce(function(m, x) { return Math.min(m, x.queue || 0); }, members[0].queue || 0),
    canPause: members.some(function(m) { return m.canPause; }),
    canResume: members.some(function(m) { return m.canResume; }),
    canCancel: members.some(function(m) { return m.canCancel; }),
    canRetry: failed.length > 0 || allCancelled
  };
}

function dBuildRows(items) {
  const rows = [];
  const groups = {};
  const order = [];
  items.forEach(function(it) {
    if (it.zipEntry && it.zipGroup) {
      if (!groups[it.zipGroup]) { groups[it.zipGroup] = []; order.push(it.zipGroup); }
      groups[it.zipGroup].push(it);
    } else {
      rows.push(it);
    }
  });
  order.forEach(function(g) { rows.push(dMakeGroupRow(g, groups[g])); });
  return rows;
}

function dGroupCardHtml(g) {
  return '<div class="card dcard" data-did="' + escapeHtml(g.id) + '">' +
    '<label class="meta dSelLabel" style="display:none;"><input type="checkbox" class="dSelCheck"> Select</label>' +
    '<div class="dTags"><span class="dTag dTagBlue">' + iconSvg('directlink') + 'DIRECT</span><span class="dTag" data-f="ztag" style="background:#0277BD;"></span></div>' +
    '<div class="name" data-f="name"></div>' +
    '<div class="meta" data-f="status"></div>' +
    '<div class="bar"><div class="fill" data-f="fill"></div><span class="barText" data-f="pct"></span></div>' +
    '<div class="meta" data-f="line1"></div>' +
    '<div class="meta" data-f="line2"></div>' +
    '<div class="meta" data-f="note" style="color:#FFC107;"></div>' +
    '<div class="actions">' +
      '<button data-act="pause">' + iconSvg('pause') + 'Pause</button>' +
      '<button data-act="resume">' + iconSvg('play') + 'Resume</button>' +
      '<button class="secondary" data-act="details">' + iconSvg('files') + 'Files</button>' +
      '<button class="secondary" data-act="retry">' + iconSvg('refresh') + 'Retry</button>' +
      '<button class="secondary" data-act="cancel">' + iconSvg('selectnone') + 'Cancel</button>' +
      '<button class="danger" data-act="delete">' + iconSvg('trashred') + 'Delete</button>' +
    '</div>' +
  '</div>';
}

function dUpdateGroupCard(card, g) {
  const f = function(n) { return card.querySelector('[data-f="' + n + '"]'); };
  dSetText(f('name'), g.name);
  dSetText(f('ztag'), 'ZIP · ' + g.live.length + (g.live.length === 1 ? ' file' : ' files'));
  const st = f('status');
  dSetText(st, g.statusLabel);
  st.style.color = g.status === 'FAILED' ? '#FF5252' : '#FFC107';
  const fill = f('fill');
  const w = (g.percent >= 0 && g.percent < 100) ? g.percent : 0;
  if (fill.style.width !== w + '%') fill.style.width = w + '%';
  dSetText(f('pct'), dPct(g));
  dSetText(f('line1'), g.finished + ' of ' + g.live.length + ' finished  ·  ' + dSize(g.done) + ' of ' + (g.total > 0 ? dSize(g.total) : '?'));
  const l2 = f('line2');
  if (g.live.some(function(m) { return m.status === 'DOWNLOADING'; })) {
    dSetText(l2, '↓ ' + dSpeed(g.speed) + '   ETA ' + dEta(g.eta));
    l2.style.display = '';
  } else {
    l2.style.display = 'none';
  }
  const n = f('note');
  const note = (g.failedCount > 0 && g.status !== 'FAILED') ? g.failedCount + (g.failedCount === 1 ? ' file failed: ' : ' files failed: ') + g.failedError : '';
  dSetText(n, note);
  n.style.display = note ? '' : 'none';
  const show = function(act, on, enabled) {
    const b = card.querySelector('[data-act="' + act + '"]');
    if (!b) return;
    b.style.display = on ? '' : 'none';
    b.disabled = !enabled;
    b.style.opacity = enabled ? '' : '0.4';
  };
  show('pause', true, g.canPause);
  show('resume', true, g.canResume);
  show('details', true, true);
  show('retry', g.canRetry, g.canRetry);
  show('cancel', true, g.canCancel);
  show('delete', true, true);
}

async function dGroupAct(g, action, extra) {
  const body = { group: g.group, action: action };
  if (extra) for (const k in extra) body[k] = extra[k];
  const d = await dApi('group_action', body);
  if (!d.ok) dToast(d.error || 'Failed');
  directRefresh();
}

function dGroupCardAction(id, act) {
  const g = dRows.find(function(x) { return x.id === id; });
  if (!g) return;
  if (act === 'pause' || act === 'resume' || act === 'retry') dGroupAct(g, act);
  else if (act === 'details') openDirectDetails(g.live[0].id, 1);
  else if (act === 'cancel') {
    webChoice('Direct download', g.name, [
      { icon: 'selectnone', label: 'Cancel the unfinished files', hint: 'Stops them and deletes the parts already downloaded. Finished files stay.' },
      { icon: 'play', label: 'Keep downloading', hint: 'Nothing changes' }
    ], function(which) { if (which === 0) dGroupAct(g, 'cancel'); });
  } else if (act === 'delete') {
    webChoice('Direct download', g.name, [
      { icon: 'trashred', label: 'Remove from the list only', hint: 'Finished files stay on the device' },
      { icon: 'trashred', label: 'Remove + delete the finished files', hint: 'Unfinished files are discarded either way' }
    ], function(which) { dGroupAct(g, 'delete', { deleteFile: which === 1 }); });
  }
}

function dUpdateCard(card, it) {
  const f = function(n) { return card.querySelector('[data-f="' + n + '"]'); };
  dSetText(f('name'), it.name);
  const st = f('status');
  dSetText(st, it.statusLabel);
  st.style.color = it.status === 'FAILED' ? '#FF5252' : '#FFC107';
  const p = f('prio');
  dSetText(p, it.priorityName);
  const fill = f('fill');
  const w = (it.percent >= 0 && it.percent < 100) ? it.percent : 0;
  if (fill.style.width !== w + '%') fill.style.width = w + '%';
  dSetText(f('pct'), dPct(it));
  let l1 = 'Size: ' + (it.total > 0 ? dSize(it.total) : 'Unknown') + '   Downloaded: ' + dSize(it.done);
  if (it.status === 'DOWNLOADING') l1 += '   ↓ ' + dSpeed(it.speed) + '   ETA ' + dEta(it.eta);
  dSetText(f('line1'), l1);
  dSetText(f('line2'), 'Connections: ' + it.connLabel + (it.active > 0 ? '   Active: ' + it.active : ''));
  const stg = f('stag');
  if (stg) stg.style.display = it.stream ? '' : 'none';
  const rd = f('ready');
  if (rd) {
    dSetText(rd, it.stream ? 'Ready to play: first ' + dSize(it.ready) : '');
    rd.style.display = it.stream ? '' : 'none';
  }
  const n = f('note');
  dSetText(n, it.note || '');
  n.style.display = it.note ? '' : 'none';
  const show = function(act, on, enabled) {
    const b = card.querySelector('[data-act="' + act + '"]');
    if (!b) return;
    b.style.display = on ? '' : 'none';
    b.disabled = !enabled;
    b.style.opacity = enabled ? '' : '0.4';
  };
  show('stream', it.canPlay, true);
  show('pause', true, it.canPause);
  show('resume', true, it.canResume);
  show('details', true, true);
  show('retry', it.canRetry, it.canRetry);
  show('save', it.canOpen, it.canOpen);
  show('cancel', true, it.canCancel);
  show('delete', true, true);
}

function renderDirectCards() {
  const host = document.getElementById('directList');
  if (!host) return;
  dRows = dBuildRows(directItems);
  const vis = dSortList(dRows.filter(directVisible));
  const key = vis.map(function(i) { return i.id; }).join(',');
  if (key !== dCardOrder) {
    dCardOrder = key;
    host.innerHTML = vis.map(function(r) { return r.isGroup ? dGroupCardHtml(r) : dCardHtml(r); }).join('');
  }
  vis.forEach(function(it) {
    const card = host.querySelector('[data-did="' + it.id + '"]');
    if (!card) return;
    if (it.isGroup) dUpdateGroupCard(card, it); else dUpdateCard(card, it);
  });
  dSyncSelection(host);
}

// Tick boxes of the Direct cards follow the page's selection mode (the one torrents use).
function dSyncSelection(host) {
  if (!selectMode && dSelected.size > 0) dSelected.clear();
  const have = {};
  dRows.forEach(function(r) { have[r.id] = true; });
  Array.from(dSelected).forEach(function(id) { if (!have[id]) dSelected.delete(id); });
  host.querySelectorAll('.dcard').forEach(function(card) {
    const lab = card.querySelector('.dSelLabel');
    if (!lab) return;
    lab.style.display = selectMode ? '' : 'none';
    const cb = lab.querySelector('input');
    const on = dSelected.has(card.dataset.did);
    if (cb.checked !== on) cb.checked = on;
  });
}

function dSelectedRows() {
  return dRows.filter(function(r) { return dSelected.has(r.id); });
}

async function directRefresh() {
  if (directBusy) return;
  directBusy = true;
  try {
    const d = await dApi('list');
    if (d && d.ok) {
      directItems = d.items;
      directSettings = d.settings;
      directDefaultFolder = d.defaultFolder;
      renderDirectCards();
    }
    if (directDetailsId) await directDetailsTick();
  } catch (e) {
  } finally {
    directBusy = false;
  }
}

function directAskDelete(it) {
  webChoice('Direct download', it.name, [
    { icon: 'trashred', label: 'Remove from the list only', hint: 'The downloaded file stays on the device' },
    { icon: 'trashred', label: 'Remove + delete the file', hint: 'Deletes the downloaded file too' }
  ], async function(which) {
    await dApi('action', { id: it.id, action: 'delete', deleteFile: which === 1 });
    if (directDetailsId === it.id) closeDirectDetails();
    directRefresh();
  });
}

function directAskCancel(it) {
  webChoice('Direct download', it.name, [
    { icon: 'selectnone', label: 'Cancel this download', hint: 'Stops it and deletes the part already downloaded' },
    { icon: 'play', label: 'Keep downloading', hint: 'Nothing changes' }
  ], async function(which) {
    if (which !== 0) return;
    await dApi('action', { id: it.id, action: 'cancel' });
    directRefresh();
  });
}

function dSaveToDevice(id) {
  const a = document.createElement('a');
  a.href = '/api/direct/file?id=' + encodeURIComponent(id);
  a.download = '';
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
}

async function dSimpleAct(id, action) {
  const d = await dApi('action', { id: id, action: action });
  if (!d.ok) dToast(d.error || 'Failed');
  directRefresh();
}

function dCardAction(id, act) {
  if (String(id).indexOf('g:') === 0) { dGroupCardAction(id, act); return; }
  const it = directItems.find(function(x) { return x.id === id; });
  if (!it) return;
  if (act === 'pause' || act === 'resume' || act === 'retry') dSimpleAct(id, act);
  else if (act === 'details') openDirectDetails(id);
  else if (act === 'stream') directPlay(id);
  else if (act === 'save') dSaveToDevice(id);
  else if (act === 'cancel') directAskCancel(it);
  else if (act === 'delete') directAskDelete(it);
}

document.getElementById('directList').addEventListener('click', function(e) {
  const b = e.target.closest ? e.target.closest('button[data-act]') : null;
  if (!b || b.disabled) return;
  const card = b.closest('.dcard');
  if (card) dCardAction(card.dataset.did, b.dataset.act);
});

// ---------------- Direct cards in the selection mode (same mode as torrents) ----------------
function toggleDirectSelected(id, on) {
  if (on === undefined) on = !dSelected.has(id);
  if (on) dSelected.add(id); else dSelected.delete(id);
  renderDirectCards();
  const cnt = document.getElementById('selCount');
  if (cnt) cnt.textContent = (selectedTorrents.size + dSelected.size) + ' selected';
}

function enterSelectModeWithDirect(id) {
  selectMode = true;
  selectedTorrents = new Set();
  dSelected = new Set([id]);
  dSuppressClickUntil = Date.now() + 700;
  setBtnLabel(document.getElementById('selectModeBtn'), 'select', 'Exit Select Mode');
  document.getElementById('selectActionsRow').style.display = 'flex';
  render(lastTorrents);
  renderDirectCards();
}

(function() {
  const host = document.getElementById('directList');
  let timer = null;
  function cancel() { if (timer) { clearTimeout(timer); timer = null; } }
  host.addEventListener('touchstart', function(e) {
    if (selectMode) return;
    if (e.target.closest('button, a, input, video, audio')) return;
    const card = e.target.closest('.dcard[data-did]');
    if (!card) return;
    const id = card.dataset.did;
    timer = setTimeout(function() { timer = null; enterSelectModeWithDirect(id); }, 420);
  }, { passive: true });
  ['touchend', 'touchmove', 'touchcancel'].forEach(function(ev) { host.addEventListener(ev, cancel, { passive: true }); });
  host.addEventListener('change', function(e) {
    const cb = e.target.closest ? e.target.closest('.dSelCheck') : null;
    if (!cb) return;
    const card = cb.closest('.dcard');
    if (card) toggleDirectSelected(card.dataset.did, cb.checked);
  });
  host.addEventListener('click', function(e) {
    if (Date.now() < dSuppressClickUntil) return;
    if (e.target.closest('button, a, input, label, video, audio, select, textarea, summary, details')) return;
    const selTxt = window.getSelection ? String(window.getSelection()) : '';
    if (selTxt) return;
    const card = e.target.closest('.dcard[data-did]');
    if (!card) return;
    // Selecting: a tap ticks or unticks the card. Otherwise a tap opens it, like a torrent card.
    if (selectMode) toggleDirectSelected(card.dataset.did);
    else dCardAction(card.dataset.did, 'details');
  });
})();

async function dRowAct(r, action, deleteFile) {
  try {
    if (r.isGroup) await dApi('group_action', { group: r.group, action: action, deleteFile: !!deleteFile });
    else await dApi('action', { id: r.id, action: action, deleteFile: !!deleteFile });
  } catch (e) {}
}

// Move the ticked Direct cards in the queue; priority still comes first, so a move stays inside its priority.
async function dQueueMove(dir) {
  const isSel = function(r) { return dSelected.has(r.id); };
  const ordered = [];
  [2, 1, 0].forEach(function(p) {
    const band = dRows.filter(function(r) { return (r.priority || 0) === p; }).sort(function(a, b) { return (a.queue || 0) - (b.queue || 0); });
    let out = band;
    if (band.some(isSel)) {
      if (dir === 'top') out = band.filter(isSel).concat(band.filter(function(r) { return !isSel(r); }));
      else if (dir === 'bottom') out = band.filter(function(r) { return !isSel(r); }).concat(band.filter(isSel));
      else if (dir === 'up') {
        for (let i = 1; i < out.length; i++) {
          if (isSel(out[i]) && !isSel(out[i - 1])) { const t = out[i]; out[i] = out[i - 1]; out[i - 1] = t; }
        }
      } else if (dir === 'down') {
        for (let i = out.length - 2; i >= 0; i--) {
          if (isSel(out[i]) && !isSel(out[i + 1])) { const t = out[i]; out[i] = out[i + 1]; out[i + 1] = t; }
        }
      }
    }
    out.forEach(function(r) { ordered.push(r); });
  });
  const cur = [];
  [2, 1, 0].forEach(function(p) {
    dRows.filter(function(r) { return (r.priority || 0) === p; }).sort(function(a, b) { return (a.queue || 0) - (b.queue || 0); }).forEach(function(r) { cur.push(r.id); });
  });
  if (ordered.map(function(r) { return r.id; }).join('|') === cur.join('|')) {
    dToast((dir === 'top' || dir === 'up') ? 'Already at the top of the Direct downloads' : 'Already at the bottom of the Direct downloads');
    return;
  }
  const rows = ordered.map(function(r) {
    return (r.isGroup ? r.members : [r]).slice().sort(function(a, b) { return (a.queue || 0) - (b.queue || 0); }).map(function(m) { return m.id; });
  });
  try { await dApi('reorder', { rows: rows }); } catch (e) {}
  directRefresh();
}

// Torrents and direct downloads are both ticked: one message with every magnet link and every download link.
async function shareAllSelectedLinks() {
  const links = [];
  let skipped = 0;
  const indexes = Array.from(selectedTorrents).sort(function(a, b) { return a - b; });
  for (const index of indexes) {
    try {
      const res = await api('/api/torrent_info?index=' + index);
      const data = await res.json();
      if (data.ok && data.magnet && String(data.magnet).indexOf('magnet:') === 0) links.push(data.magnet);
      else skipped++;
    } catch (e) { skipped++; }
  }
  dSelectedRows().forEach(function(r) {
    const u = r.isGroup ? r.members[0].url : r.url;
    if (u) links.push(u);
  });
  const list = links.filter(function(u, i) { return links.indexOf(u) === i; });
  if (list.length === 0) { alert('No links ready yet'); return; }
  const text = list.join('\n');
  if (navigator.share) {
    try { await navigator.share({ title: 'Links', text: text }); } catch (e) {}
  } else {
    const ok = await copyText(text);
    if (ok) alert('Sharing is not available in this browser - ' + list.length + ' link(s) copied instead');
    else window.prompt('Copy this manually:', text);
  }
  if (skipped > 0) alert(list.length + ' shared, ' + skipped + ' not ready');
}

async function shareSelectedDirectLinks() {
  const rows = dSelectedRows();
  if (rows.length === 0) { alert('No direct downloads selected'); return; }
  const urls = [];
  rows.forEach(function(r) {
    const u = r.isGroup ? r.members[0].url : r.url;
    if (u && urls.indexOf(u) === -1) urls.push(u);
  });
  const text = urls.join('\n');
  if (navigator.share) {
    try { await navigator.share({ title: 'Download links', text: text }); } catch (e) {}
  } else {
    const ok = await copyText(text);
    if (ok) alert('Sharing is not available in this browser - ' + urls.length + ' link(s) copied instead');
    else alert(text);
  }
}

// ---------------- the connection chooser (Confirm selection) ----------------
function dLimitText(kb) {
  kb = Number(kb) || 0;
  if (kb <= 0) return 'No limit';
  if (kb >= 1024 && kb % 1024 === 0) return (kb / 1024) + ' MB/s';
  return kb + ' KB/s';
}

function dSpeedChooser(host, kb, prefix, onConfirm) {
  const name = 'dRadio' + (++dRadioSeq);
  kb = Number(kb) || 0;
  let mb = kb >= 1024 && kb % 1024 === 0;
  host.innerHTML =
    '<div class="row" style="margin-bottom:6px;flex-wrap:wrap;">' +
      '<label class="meta" style="margin:0;"><input type="radio" name="' + name + '" value="n"> No limit (follow the global limit)</label>' +
    '</div>' +
    '<div class="row" style="margin-bottom:6px;">' +
      '<label class="meta" style="margin:0;"><input type="radio" name="' + name + '" value="l"> Limit to</label>' +
      '<input type="number" min="0" step="any" class="dSpdNum" style="max-width:120px;min-width:90px;flex:0 0 auto;">' +
      '<button class="dSpdUnit" style="flex:0 0 auto;"></button>' +
    '</div>' +
    '<div class="meta" style="font-size:11px;">Works at once, also while it downloads. The global limit in Direct Download Settings still applies on top; the slower one wins.</div>' +
    '<div class="meta dSpdSaved" style="color:#FFC107;font-weight:bold;"></div>' +
    '<div class="actions"><button class="dSpdOk">' + iconSvg('check') + 'Confirm selection</button></div>';
  const radios = host.querySelectorAll('input[type=radio]');
  const num = host.querySelector('.dSpdNum');
  const unit = host.querySelector('.dSpdUnit');
  const saved = host.querySelector('.dSpdSaved');
  radios[0].checked = kb <= 0;
  radios[1].checked = kb > 0;
  num.value = kb <= 0 ? '500' : String(mb ? kb / 1024 : kb);
  unit.textContent = mb ? 'MB/s' : 'KB/s';
  function refresh() {
    const on = radios[1].checked;
    num.disabled = !on; unit.disabled = !on;
    num.style.opacity = on ? '' : '0.4'; unit.style.opacity = on ? '' : '0.4';
  }
  radios[0].addEventListener('change', refresh);
  radios[1].addEventListener('change', refresh);
  unit.addEventListener('click', function() { mb = !mb; unit.textContent = mb ? 'MB/s' : 'KB/s'; });
  refresh();
  saved.textContent = prefix + dLimitText(kb);
  host.querySelector('.dSpdOk').addEventListener('click', async function() {
    let k = 0;
    if (radios[1].checked) {
      const v = parseFloat(num.value);
      if (!(v > 0)) { dToast('Enter a speed above 0'); return; }
      k = Math.max(1, Math.round(mb ? v * 1024 : v));
    }
    if (!confirm('Save this choice?\n\n' + prefix + dLimitText(k))) return;
    const ok = await onConfirm(k);
    if (ok !== false) saved.textContent = prefix + dLimitText(k);
  });
}

function dConnChooser(host, unlimited, custom, prefix, onConfirm) {
  const name = 'dRadio' + (++dRadioSeq);
  host.innerHTML =
    '<div class="row" style="margin-bottom:6px;">' +
      '<label class="meta" style="margin:0;"><input type="radio" name="' + name + '" value="u"> Unlimited</label>' +
      '<label class="meta" style="margin:0 0 0 14px;"><input type="radio" name="' + name + '" value="c"> Custom</label>' +
      '<input type="number" min="1" step="1" class="dConnNum" style="max-width:120px;min-width:90px;flex:0 0 auto;">' +
    '</div>' +
    '<div class="meta dConnHint"></div>' +
    '<div class="meta dConnSaved" style="color:#FFC107;font-weight:bold;"></div>' +
    '<div class="actions"><button class="dConnOk">' + iconSvg('check') + 'Confirm selection</button></div>';
  const radios = host.querySelectorAll('input[type=radio]');
  const num = host.querySelector('.dConnNum');
  const hint = host.querySelector('.dConnHint');
  const saved = host.querySelector('.dConnSaved');
  let last = Math.max(1, Number(custom) || 8);
  radios[0].checked = !!unlimited;
  radios[1].checked = !unlimited;
  num.value = String(last);
  function isUnl() { return radios[0].checked; }
  function refreshHint() {
    num.disabled = isUnl();
    num.style.opacity = isUnl() ? '0.4' : '';
    hint.textContent = isUnl()
      ? 'Unlimited: the app sets no limit. It opens as many connections as the server and the device allow.'
      : 'Custom: exactly this many connections (any whole number from 1 up). If the server allows fewer, it tells you and your number stays.';
  }
  function markSaved(u, n) { saved.textContent = prefix + (u ? 'Unlimited' : 'Custom (' + n + ')'); }
  radios[0].addEventListener('change', refreshHint);
  radios[1].addEventListener('change', refreshHint);
  refreshHint();
  markSaved(!!unlimited, last);
  if (!onConfirm) {
    // No Confirm button (Add / Batch dialogs): the choice is used by the download itself.
    host.querySelector('.dConnOk').parentElement.style.display = 'none';
    saved.style.display = 'none';
  }
  host.querySelector('.dConnOk').addEventListener('click', async function() {
    if (!onConfirm) return;
    const u = isUnl();
    let n = parseInt(num.value, 10);
    if (!u && !(n >= 1)) { dToast('Enter a whole number of 1 or more'); return; }
    if (u && !(n >= 1)) n = last;
    if (!confirm('Save this choice?\n\n' + prefix + (u ? 'Unlimited' : 'Custom (' + n + ')'))) return;
    if (!u) last = n;
    const ok = await onConfirm(u, n);
    if (ok !== false) markSaved(u, n);
  });
  return {
    isUnlimited: isUnl,
    value: function() {
      const n = parseInt(num.value, 10);
      return n >= 1 ? n : last;
    }
  };
}

// ---------------- Add Direct Link ----------------
let dAddProbeTimer = null;
let dAddProbeSeq = 0;
let dAddPrio = 1;
let dAddChooser = null;
let dAddLinks = [];
let dAddZipCapable = false;
let dAddZip = null;

function dValidUrl(u) { return /^https?:\/\//i.test(u); }

// ---------------- choosing files inside a ZIP (Add panel) ----------------
function dZipSizeText(e) { return 'to download ' + dSize(e.csize) + '  ·  unpacked ' + dSize(e.usize); }

function dAddZipReset() {
  dAddZipCapable = false;
  dAddZip = null;
  const row = document.getElementById('dAddZipRow');
  const box = document.getElementById('dAddZipBox');
  if (!row || !box) return;
  row.style.display = 'none';
  box.style.display = 'none';
  box.innerHTML = '';
  document.getElementById('dAddOptsBox').style.display = '';
  setBtnLabel(document.getElementById('dAddZipBtn'), 'files', 'Choose files inside the ZIP');
  setBtnLabel(document.getElementById('dAddGoBtn'), 'directlink', 'Download');
  document.getElementById('dAddGoBtn').disabled = false;
}

function dAddZipClose() {
  dAddZip = null;
  const box = document.getElementById('dAddZipBox');
  box.style.display = 'none';
  box.innerHTML = '';
  document.getElementById('dAddFileBox').style.display = '';
  document.getElementById('dAddOptsBox').style.display = '';
  setBtnLabel(document.getElementById('dAddZipBtn'), 'files', 'Choose files inside the ZIP');
  setBtnLabel(document.getElementById('dAddGoBtn'), 'directlink', 'Download');
  document.getElementById('dAddGoBtn').disabled = false;
}

function dAddZipCount() {
  let n = 0, all = 0, bytes = 0;
  document.querySelectorAll('#dAddZipList input').forEach(function(c) {
    all++;
    if (c.checked) { n++; bytes += Number(c.dataset.csize) || 0; }
  });
  const el = document.getElementById('dAddZipCount');
  if (el) el.textContent = n + ' of ' + all + ' selected' + (bytes > 0 ? '  -  ' + dSize(bytes) + ' to download' : '');
  const go = document.getElementById('dAddGoBtn');
  if (go && dAddZip) go.disabled = (n === 0);
}

function dAddZipRender() {
  const d = dAddZip;
  const box = document.getElementById('dAddZipBox');
  box.style.display = '';
  box.innerHTML =
    '<div class="meta" style="color:#4DD0E1;font-weight:bold;font-size:16px;">' + d.entries.length + ' files in this ZIP' +
    (d.skipped > 0 ? ' (' + d.skipped + ' skipped: empty, protected by a password, or packed in a way that is not supported)' : '') + '</div>' +
    '<div class="meta">Only the ticked files are downloaded, not the whole ZIP. Each one is unpacked into the save folder.</div>' +
    '<div style="position:sticky;top:0;z-index:3;background:var(--bg);padding:8px 0;">' +
      '<div class="actions" style="margin:0 0 6px 0;"><button class="secondary" id="dAddZipAll">' + iconSvg('selectall') + 'Select All</button>' +
      '<button class="secondary" id="dAddZipNone">' + iconSvg('selectnone') + 'Select None</button></div>' +
      '<div class="meta" id="dAddZipCount" style="color:var(--text);font-weight:bold;"></div>' +
    '</div>' +
    '<div id="dAddZipList"></div>';
  const list = document.getElementById('dAddZipList');
  d.entries.forEach(function(e) {
    const lb = document.createElement('label');
    lb.style.cssText = 'display:flex;align-items:flex-start;gap:10px;margin:6px 0;padding:8px 10px;border-radius:12px;background:var(--surface-alt);';
    lb.innerHTML = '<input type="checkbox" data-off="' + e.local + '" data-csize="' + e.csize + '" checked style="margin-top:4px;">' +
      '<span style="word-break:break-all;"><b>' + escapeHtml(e.path) + '</b><br><span class="meta">' + escapeHtml(dZipSizeText(e)) + '</span></span>';
    list.appendChild(lb);
  });
  list.addEventListener('change', dAddZipCount);
  document.getElementById('dAddZipAll').onclick = function() { list.querySelectorAll('input').forEach(function(c) { c.checked = true; }); dAddZipCount(); };
  document.getElementById('dAddZipNone').onclick = function() { list.querySelectorAll('input').forEach(function(c) { c.checked = false; }); dAddZipCount(); };
  document.getElementById('dAddFileBox').style.display = 'none';
  document.getElementById('dAddOptsBox').style.display = 'none';
  setBtnLabel(document.getElementById('dAddZipBtn'), 'files', 'Download the whole ZIP instead');
  setBtnLabel(document.getElementById('dAddGoBtn'), 'directlink', 'Download selected files');
  dAddZipCount();
}

async function dAddZipOpen() {
  const u = document.getElementById('dAddUrl').value.trim();
  const btn = document.getElementById('dAddZipBtn');
  btn.disabled = true;
  setBtnLabel(btn, 'files', 'Reading the ZIP index...');
  let d;
  try { d = await dApi('zip_list', { url: u }); } catch (e) { d = { ok: false, error: 'Could not read the ZIP' }; }
  btn.disabled = false;
  if (u !== document.getElementById('dAddUrl').value.trim()) return;
  if (!d.ok) {
    setBtnLabel(btn, 'files', 'Choose files inside the ZIP');
    dToast(d.error || 'Could not read the ZIP');
    return;
  }
  if (!d.entries || d.entries.length === 0) {
    setBtnLabel(btn, 'files', 'Choose files inside the ZIP');
    dToast('No files that can be downloaded separately were found in this ZIP');
    return;
  }
  dAddZip = d;
  dAddZipRender();
}

function dPrioButtons(host, current, onPick) {
  host.innerHTML = '';
  [[2, 'High', 'moveup'], [1, 'Normal', 'priority'], [0, 'Low', 'movedown']].forEach(function(p) {
    const b = document.createElement('button');
    b.className = (p[0] === current) ? '' : 'secondary';
    b.innerHTML = iconSvg(p[2]) + p[1];
    b.addEventListener('click', function() {
      onPick(p[0]);
      dPrioButtons(host, p[0], onPick);
    });
    host.appendChild(b);
  });
}

function openDirectAdd(url) {
  closeAllFeaturePanels();
  document.getElementById('directAddPanel').style.display = 'block';
  document.getElementById('dAddUrl').value = url || '';
  document.getElementById('dAddName').value = '';
  document.getElementById('dAddSize').textContent = '-';
  document.getElementById('dAddStatus').textContent = '';
  document.getElementById('dAddPageBox').style.display = 'none';
  document.getElementById('dAddFileBox').style.display = '';
  document.getElementById('dAddFolder').value = directDefaultFolder || '';
  dAddPrio = 1;
  dAddLinks = [];
  dAddZipReset();
  dStreamWanted = !!directSettings.lastStream;
  dAddStreamState(true);
  dPrioButtons(document.getElementById('dAddPrio'), 1, function(v) { dAddPrio = v; });
  dAddChooser = dConnChooser(document.getElementById('dAddConn'), directSettings.unlimited, directSettings.customConnections, '', null);
  if (url) dAddProbeSoon();
}

let dBatchChooser = null;
let dBatchSeq = 0;
let dBatchTimer = null;
let dBatchCount = 0;

function openDirectBatch() {
  closeAllFeaturePanels();
  document.getElementById('directBatchPanel').style.display = 'block';
  document.getElementById('dBatchText').value = '';
  document.getElementById('dBatchFolder').value = directDefaultFolder || '';
  document.getElementById('dBatchStart').checked = true;
  dBatchRefresh();
  dBatchChooser = dConnChooser(document.getElementById('dBatchConn'), directSettings.unlimited, directSettings.customConnections, '', null);
}

function closeDirectBatch() {
  document.getElementById('directBatchPanel').style.display = 'none';
  dBatchSeq++;
  if (dBatchTimer) { clearTimeout(dBatchTimer); dBatchTimer = null; }
}

function dBatchSoon() {
  if (dBatchTimer) clearTimeout(dBatchTimer);
  dBatchTimer = setTimeout(dBatchRefresh, 300);
}

async function dBatchRefresh() {
  const seq = ++dBatchSeq;
  const text = document.getElementById('dBatchText').value;
  const found = document.getElementById('dBatchFound');
  const names = document.getElementById('dBatchNames');
  const notes = document.getElementById('dBatchNotes');
  const go = document.getElementById('dBatchGo');
  if (!text.trim()) {
    found.textContent = ''; names.textContent = ''; notes.textContent = '';
    dBatchCount = 0; setBtnLabel(go, 'directlink', 'Add 0 downloads'); dSetEnabled('dBatchGo', false);
    return;
  }
  const d = await dApi('batch_preview', { text: text });
  if (seq !== dBatchSeq || !d.ok) return;
  dBatchCount = d.count;
  found.style.color = d.count > 0 ? '#66BB6A' : '#FF5252';
  found.textContent = d.count > 0 ? 'Found ' + d.count + (d.count === 1 ? ' link' : ' links') : 'No new links found';
  let t = d.names.map(function(n) { return '\u2022  ' + n; }).join('\n');
  if (d.count > 6) t += '\n\u2026 ' + (d.count - 6) + ' more';
  names.textContent = t;
  const ns = [];
  if (d.invalid > 0) ns.push(d.invalid + ' not a link (http:// or https://), skipped');
  if (d.duplicates > 0) ns.push(d.duplicates + ' already in the list or repeated, skipped');
  if (d.tooMany) ns.push('Only the first 2000 links are used');
  notes.textContent = ns.join('\n');
  setBtnLabel(go, 'directlink', 'Add ' + d.count + (d.count === 1 ? ' download' : ' downloads'));
  dSetEnabled('dBatchGo', d.count > 0);
}

function dAddStreamState(possible) {
  const cb = document.getElementById('dAddStream');
  cb.disabled = !possible;
  // The tick follows what the user wants; a link that cannot stream un-ticks it and it comes back for the next link.
  cb.checked = possible && dStreamWanted;
  document.getElementById('dAddStreamHelp').textContent = possible ? D_STREAM_HELP : D_STREAM_NO_RANGES;
}

document.getElementById('dAddStream').addEventListener('change', function() {
  if (this.disabled) return;
  dStreamWanted = this.checked;
  // Saved at once, so it stays even if the panel is closed without pressing Download.
  directSettings.lastStream = dStreamWanted;
  dApi('settings', { lastStream: dStreamWanted }).catch(function() {});
});

function closeDirectAdd() {
  document.getElementById('directAddPanel').style.display = 'none';
  dAddProbeSeq++;
  if (dAddProbeTimer) { clearTimeout(dAddProbeTimer); dAddProbeTimer = null; }
}

function dAddProbeSoon() {
  dAddProbeSeq++;
  if (dAddProbeTimer) clearTimeout(dAddProbeTimer);
  const st = document.getElementById('dAddStatus');
  const u = document.getElementById('dAddUrl').value.trim();
  document.getElementById('dAddSize').textContent = '-';
  document.getElementById('dAddPageBox').style.display = 'none';
  document.getElementById('dAddFileBox').style.display = '';
  dAddLinks = [];
  dAddZipReset();
  dAddStreamState(true);
  if (!u) { st.textContent = ''; return; }
  if (!dValidUrl(u)) { st.style.color = '#FF8A80'; st.textContent = 'Only http:// and https:// links are supported'; return; }
  st.style.color = '';
  st.textContent = 'Checking link...';
  dAddProbeTimer = setTimeout(dAddProbeNow, 700);
}

async function dAddProbeNow() {
  const seq = dAddProbeSeq;
  const u = document.getElementById('dAddUrl').value.trim();
  const st = document.getElementById('dAddStatus');
  let d;
  try { d = await dApi('probe', { url: u }); } catch (e) { d = { ok: false, error: 'Could not check the link' }; }
  if (seq !== dAddProbeSeq) return;
  if (!d.ok) { st.style.color = '#FF8A80'; st.textContent = d.error || 'Could not check the link'; return; }
  st.style.color = '';
  if (d.isPage) {
    dAddLinks = d.links || [];
    document.getElementById('dAddFileBox').style.display = 'none';
    const box = document.getElementById('dAddPageBox');
    box.style.display = '';
    if (dAddLinks.length === 0) {
      st.textContent = 'This is a web page and no downloadable file links were found on it.';
      box.innerHTML = '';
      return;
    }
    st.textContent = 'This is a web page. Choose the files to download (' + dAddLinks.length + ' found).';
    box.innerHTML = '<div class="actions" style="margin-bottom:8px;"><button class="secondary" id="dAddAll">' + iconSvg('selectall') + 'Select All</button>' +
      '<button class="secondary" id="dAddNone">' + iconSvg('selectnone') + 'Select None</button></div>' +
      '<div id="dAddLinkList" style="max-height:40vh;overflow:auto;"></div>';
    const list = document.getElementById('dAddLinkList');
    dAddLinks.forEach(function(l, i) {
      const lb = document.createElement('label');
      lb.className = 'meta';
      lb.style.cssText = 'display:block;margin:6px 0;word-break:break-all;';
      lb.innerHTML = '<input type="checkbox" data-i="' + i + '" checked> ' + escapeHtml(l.name);
      list.appendChild(lb);
    });
    document.getElementById('dAddAll').onclick = function() { list.querySelectorAll('input').forEach(function(c) { c.checked = true; }); };
    document.getElementById('dAddNone').onclick = function() { list.querySelectorAll('input').forEach(function(c) { c.checked = false; }); };
  } else {
    dAddStreamState(!!d.acceptRanges && d.size > 0);
    if (d.zipCapable) {
      dAddZipCapable = true;
      document.getElementById('dAddZipRow').style.display = '';
      setBtnLabel(document.getElementById('dAddZipBtn'), 'files', 'Choose files inside the ZIP');
    }
    st.textContent = d.acceptRanges ? 'Link OK. The server supports multiple connections.' : 'Link OK. This server does not support range requests, so 1 connection will be used.';
    document.getElementById('dAddSize').textContent = d.size > 0 ? dSize(d.size) : 'Unknown';
    const nm = document.getElementById('dAddName');
    if (!nm.dataset.edited) nm.value = d.name;
  }
}

async function dAddGo() {
  const u = document.getElementById('dAddUrl').value.trim();
  if (!dValidUrl(u)) { dToast('Enter a valid http:// or https:// link'); return; }
  if (dAddZip) {
    const offs = [];
    document.querySelectorAll('#dAddZipList input').forEach(function(c) { if (c.checked) offs.push(Number(c.dataset.off)); });
    if (offs.length === 0) { dToast('Choose at least one file'); return; }
    const zunl = dAddChooser.isUnlimited();
    const zcust = dAddChooser.value();
    const zbtn = document.getElementById('dAddGoBtn');
    zbtn.disabled = true;
    try {
      const zd = await dApi('zip_add', { url: u, offsets: offs, folder: document.getElementById('dAddFolder').value.trim(), unlimited: zunl, custom: zcust });
      if (!zd.ok) { dToast(zd.error || 'Could not add the download'); return; }
      try { await dApi('settings', { unlimited: zunl, customConnections: zcust }); } catch (e) {}
      closeDirectAdd();
      document.getElementById('directUrlInput').value = '';
      dToast(zd.added > 1 ? zd.added + ' downloads added' : 'Download added');
      directRefresh();
    } catch (e) {
      dToast('Could not add the download');
    } finally {
      zbtn.disabled = false;
    }
    return;
  }
  const items = [];
  if (document.getElementById('dAddPageBox').style.display !== 'none' && dAddLinks.length > 0) {
    document.querySelectorAll('#dAddLinkList input').forEach(function(c) {
      if (c.checked) items.push({ url: dAddLinks[Number(c.dataset.i)].url, name: dAddLinks[Number(c.dataset.i)].name });
    });
    if (items.length === 0) { dToast('Choose at least one file'); return; }
  } else {
    items.push({ url: u, name: document.getElementById('dAddName').value.trim() });
  }
  const unl = dAddChooser.isUnlimited();
  const cust = dAddChooser.value();
  const body = { items: items, folder: document.getElementById('dAddFolder').value.trim(), unlimited: unl, custom: cust, priority: dAddPrio, stream: document.getElementById('dAddStream').checked };
  const btn = document.getElementById('dAddGoBtn');
  btn.disabled = true;
  try {
    const d = await dApi('add', body);
    if (!d.ok) { dToast(d.error || 'Could not add the download'); return; }
    // The choice made here is remembered for the next download too.
    try { await dApi('settings', { unlimited: unl, customConnections: cust, lastStream: dStreamWanted }); } catch (e) {}
    closeDirectAdd();
    document.getElementById('directUrlInput').value = '';
    dToast(d.added > 1 ? d.added + ' downloads added' : 'Download added');
    directRefresh();
  } catch (e) {
    dToast('Could not add the download');
  } finally {
    btn.disabled = false;
  }
}

document.getElementById('dAddUrl').addEventListener('input', dAddProbeSoon);
document.getElementById('dAddName').addEventListener('input', function() { this.dataset.edited = '1'; });
document.getElementById('dAddGoBtn').addEventListener('click', dAddGo);
document.getElementById('dAddManyBtn').addEventListener('click', openDirectBatch);
document.getElementById('dBatchText').addEventListener('input', dBatchSoon);
document.getElementById('dBatchGo').addEventListener('click', async function() {
  if (dBatchCount <= 0) return;
  const unl = dBatchChooser ? dBatchChooser.isUnlimited() : directSettings.unlimited;
  const cust = dBatchChooser ? dBatchChooser.value() : directSettings.customConnections;
  const d = await dApi('batch_add', { text: document.getElementById('dBatchText').value, folder: document.getElementById('dBatchFolder').value.trim(),
    unlimited: unl, custom: cust, start: document.getElementById('dBatchStart').checked });
  if (d.ok) { dToast(d.added + (d.added === 1 ? ' download added' : ' downloads added')); closeDirectBatch(); directRefresh(); }
  else dToast(d.error || 'Could not add');
});
(function() {
  function pickBatchFolder() {
    const f = document.getElementById('dBatchFolder');
    openFolderPicker(f.value || directDefaultFolder, function(path) { f.value = path; });
  }
  document.getElementById('dBatchFolder').addEventListener('click', pickBatchFolder);
  document.getElementById('dBatchFolderBtn').addEventListener('click', pickBatchFolder);
})();
document.getElementById('dAddZipBtn').addEventListener('click', function() { if (dAddZip) dAddZipClose(); else dAddZipOpen(); });
(function() {
  function pickFolder() {
    const f = document.getElementById('dAddFolder');
    openFolderPicker(f.value || directDefaultFolder, function(path) { f.value = path; });
  }
  document.getElementById('dAddFolder').addEventListener('click', pickFolder);
  document.getElementById('dAddFolderBtn').addEventListener('click', pickFolder);
})();

// ---------------- the box on the main page ----------------
(function() {
  const msg = document.getElementById('directMsg');
  let t = null;
  function say(text) {
    msg.textContent = text;
    if (t) clearTimeout(t);
    t = setTimeout(function() { msg.textContent = ''; }, 4000);
  }
  document.getElementById('directAddBtn').addEventListener('click', function() {
    const u = document.getElementById('directUrlInput').value.trim();
    if (u && !dValidUrl(u)) { say('Only http:// and https:// links are supported'); return; }
    openDirectAdd(u);
  });
  document.getElementById('directPasteBtn').addEventListener('click', async function() {
    const input = document.getElementById('directUrlInput');
    if (!navigator.clipboard || !navigator.clipboard.readText) {
      input.focus();
      say('Long-press the box and tap Paste');
      return;
    }
    try {
      const text = ((await navigator.clipboard.readText()) || '');
      const m = text.match(/https?:\/\/[^\s"'<>]+/i);
      if (!m) { say(text.trim() ? 'There is no http(s) link on the clipboard' : 'The clipboard is empty'); return; }
      input.value = m[0];
      say('Pasted');
    } catch (e) {
      input.focus();
      say('Long-press the box and tap Paste');
    }
  });
  document.getElementById('directSettingsBtn').addEventListener('click', openDirectSettings);
  (function() {
    const box = document.getElementById('directUrlInput');
    const x = document.getElementById('directUrlClearBtn');
    if (!box || !x) return;
    const sync = function() { x.style.display = box.value ? '' : 'none'; };
    box.addEventListener('input', sync);
    x.addEventListener('click', function() {
      box.value = '';
      box.dispatchEvent(new Event('input', { bubbles: true }));
      sync();
      box.focus();
    });
    setInterval(sync, 300);
    sync();
  })();
  const ico = function(id, name, label) { const b = document.getElementById(id); if (b) setBtnLabel(b, name, label); };
  ico('directAddBtn', 'directlink', 'Add Direct Link');
  ico('directPasteBtn', 'copy', 'Paste from Clipboard');
  ico('directSettingsBtn', 'checklist', 'Direct Download Settings');
  ico('dAddFolderBtn', 'folder', 'Choose');
  ico('dBatchFolderBtn', 'folder', 'Choose');
  ico('dAddManyBtn', 'files', 'Add many links');
  ico('dSetFolderBtn', 'folder', 'Choose');
  ico('dSetFolderClear', 'resetgreen', "Use the app's normal folder");
  ico('dAddGoBtn', 'directlink', 'Download');
  ico('dSetSaveBtn', 'save', 'Save settings');
})();

// ---------------- Direct Download Settings ----------------
let dSetChooser = null;
async function openDirectSettings() {
  closeAllFeaturePanels();
  document.getElementById('directSettingsPanel').style.display = 'block';
  document.getElementById('dSetMsg').textContent = '';
  try {
    const d = await dApi('settings');
    if (d.ok) { directSettings = d.settings; directDefaultFolder = d.defaultFolder || directDefaultFolder; }
  } catch (e) {}
  const s = directSettings;
  dSetChooser = dConnChooser(document.getElementById('dSetConn'), s.unlimited, s.customConnections, 'Saved: ', async function(u, n) {
    const d = await dApi('settings', { unlimited: u, customConnections: n });
    if (d.ok) { directSettings = d.settings; dToast('Saved'); return true; }
    dToast(d.error || 'Could not save');
    return false;
  });
  document.getElementById('dSetMaxSim').value = s.maxSimultaneous;
  document.getElementById('dSetSpeed').value = s.speedLimitKBps;
  document.getElementById('dSetAutoRetry').checked = !!s.autoRetry;
  document.getElementById('dSetMaxRetries').value = s.maxRetries;
  document.getElementById('dSetAutoResume').checked = !!s.autoResume;
  document.getElementById('dSetNet').value = s.networkMode || 'follow';
  document.getElementById('dSetCs').value = s.csDefault || '';
  document.getElementById('dSetNStarted').checked = s.nStarted !== false;
  document.getElementById('dSetNDone').checked = s.nDone !== false;
  document.getElementById('dSetNFailed').checked = s.nFailed !== false;
  document.getElementById('dSetNSound').checked = s.nSound !== false;
  document.getElementById('dSetNSilent').checked = !!s.nSilent;
  document.getElementById('dSetFinNotify').checked = s.finNotify !== false;
  document.getElementById('dSetFinOpen').checked = !!s.finOpen;
  document.getElementById('dSetFinUnzip').checked = !!s.finUnzip;
  document.getElementById('dSetFinDel').checked = !!s.finDelZip;
  document.getElementById('dSetFolder').value = s.defaultFolder || '';
  document.getElementById('dSetFolder').placeholder = directDefaultFolder || '';
}
function closeDirectSettings() { document.getElementById('directSettingsPanel').style.display = 'none'; }

(function() {
  function pick() {
    const f = document.getElementById('dSetFolder');
    openFolderPicker(f.value || directDefaultFolder, function(path) { f.value = path; });
  }
  document.getElementById('dSetFolder').addEventListener('click', pick);
  document.getElementById('dSetFolderBtn').addEventListener('click', pick);
  document.getElementById('dSetFolderClear').addEventListener('click', function() { document.getElementById('dSetFolder').value = ''; });
  document.getElementById('dSetSaveBtn').addEventListener('click', async function() {
    const body = {
      unlimited: dSetChooser ? dSetChooser.isUnlimited() : directSettings.unlimited,
      customConnections: dSetChooser ? dSetChooser.value() : directSettings.customConnections,
      maxSimultaneous: parseInt(document.getElementById('dSetMaxSim').value, 10) || 1,
      speedLimitKBps: parseInt(document.getElementById('dSetSpeed').value, 10) || 0,
      autoRetry: document.getElementById('dSetAutoRetry').checked,
      maxRetries: parseInt(document.getElementById('dSetMaxRetries').value, 10) || 1,
      autoResume: document.getElementById('dSetAutoResume').checked,
      networkMode: document.getElementById('dSetNet').value,
      csDefault: document.getElementById('dSetCs').value,
      nStarted: document.getElementById('dSetNStarted').checked,
      nDone: document.getElementById('dSetNDone').checked,
      nFailed: document.getElementById('dSetNFailed').checked,
      nSound: document.getElementById('dSetNSound').checked,
      nSilent: document.getElementById('dSetNSilent').checked,
      finNotify: document.getElementById('dSetFinNotify').checked,
      finOpen: document.getElementById('dSetFinOpen').checked,
      finUnzip: document.getElementById('dSetFinUnzip').checked,
      finDelZip: document.getElementById('dSetFinUnzip').checked && document.getElementById('dSetFinDel').checked,
      defaultFolder: document.getElementById('dSetFolder').value.trim()
    };
    const d = await dApi('settings', body);
    const msg = document.getElementById('dSetMsg');
    if (d.ok) { directSettings = d.settings; msg.textContent = 'Settings saved'; directRefresh(); }
    else msg.textContent = d.error || 'Could not save';
  });
})();

// ---------------- Details (nine tabs) ----------------
const D_LABEL_COLORS = ['#FFCA28', '#64B5F6', '#81C784', '#CE93D8', '#4DD0E1', '#F48FB1', '#D4E157', '#9FA8DA'];
let dRowIdx = 0;

function dValueColor(v) {
  const t = String(v).trim().toLowerCase();
  if (t.indexOf('failed') === 0 || t.indexOf('cancelled') === 0 || t.indexOf('critical') === 0 || t === 'no' || t.indexOf('no ') === 0) return '#FF8A80';
  if (t.indexOf('completed') === 0 || t.indexOf('healthy') === 0 || t.indexOf('yes') === 0 || t.indexOf('https') === 0 || t.indexOf('206') === 0) return '#81C784';
  if (t.indexOf('paused') === 0 || t.indexOf('queued') === 0 || t.indexOf('weak') === 0 || t.indexOf('http (') === 0) return '#FFCA28';
  if (t.indexOf('downloading') === 0 || t.indexOf('checking') === 0) return '#64B5F6';
  if (t.indexOf('http://') === 0 || t.indexOf('https://') === 0) return '#82B1FF';
  return '';
}

// The picture in front of a line of a details tab, by the line's name ('' when there is none).
function dIconFor(label) {
  let t = String(label).trim();
  while (t.endsWith(':')) t = t.slice(0, -1);
  t = t.toLowerCase();
  const sw = function(p) { return t.indexOf(p) === 0; };
  if (sw('link')) return 'directlink';
  if (sw('save to') || sw('folder')) return 'folder';
  if (sw('file')) return 'files';
  if (sw('server limit')) return 'flag';
  if (sw('server') || t === 'host' || sw('ip address')) return 'network';
  if (sw('protocol')) return 'encryption';
  if (sw('http answer')) return 'check';
  if (sw('redirects')) return 'move';
  if (sw('dropped')) return 'warning';
  if (sw('accepts') || t.indexOf('connections') >= 0) return 'connection';
  if (sw('size') || sw('total size')) return 'storage';
  if (t.indexOf('speed') >= 0) return 'speed';
  if (sw('added') || sw('finished') || sw('last modified') || sw('eta') || sw('time active') || sw('elapsed')) return 'clock';
  if (sw('priority')) return 'priority';
  if (sw('status')) return 'general';
  if (sw('downloaded')) return 'directlink';
  if (sw('progress') || sw('health') || sw('score')) return 'statistics';
  if (sw('retries')) return 'refresh';
  if (sw('resumes')) return 'play';
  if (sw('parts')) return 'pieces';
  if (sw('etag') || sw('checksum')) return 'hash';
  if (sw('availability')) return 'swarm';
  return '';
}
function dLineIcon(label) {
  const n = dIconFor(label);
  if (!n) return '';
  return iconSvg(n).replace('class="ico"', 'class="ico" style="width:17px;height:17px;margin:0 7px 0 0;vertical-align:-3px;"');
}

function dRow(label, value) {
  const c = D_LABEL_COLORS[dRowIdx % D_LABEL_COLORS.length];
  dRowIdx++;
  const vc = dValueColor(value);
  return '<div class="meta" style="margin-top:8px;color:' + c + ';font-weight:bold;">' + dLineIcon(label) + escapeHtml(label) + '</div><div style="word-break:break-all;user-select:text;' + (vc ? 'color:' + vc + ';' : '') + '">' + escapeHtml(value) + '</div>';
}

let dPendingTab = 0;
function openDirectDetails(id, tab) {
  closeAllFeaturePanels();
  directDetailsId = id;
  directTab = 0;
  dPendingTab = tab || 0;
  dDetBuilt = false;
  dDetItem = null;
  document.getElementById('dDetHead').innerHTML = '';
  document.getElementById('dDetBody').innerHTML = '';
  document.getElementById('dDetTabs').innerHTML = '';
  document.getElementById('directDetailsPanel').style.display = 'block';
  directDetailsTick();
}

function closeDirectDetails() {
  directDetailsId = null;
  directDetailsGroup = '';
  dDetBuilt = false;
  document.getElementById('directDetailsPanel').style.display = 'none';
}

function closeDirectPanels() {
  closeDirectAdd();
  closeDirectBatch();
  closeDirectSettings();
  closeDirectDetails();
  closeDirectPlay();
}

function closeDirectPlay() {
  const host = document.getElementById('dPlayHost');
  if (host) host.innerHTML = '';
  const p = document.getElementById('directPlayPanel');
  if (p) p.style.display = 'none';
}

async function directPlay(id) {
  const it = directItems.find(function(x) { return x.id === id; }) || dDetItem;
  if (!it) return;
  let d;
  try { d = await dApi('action', { id: id, action: 'stream_open' }); } catch (e) { d = { ok: false, error: 'Could not start streaming' }; }
  if (!d.ok) { dToast(d.error || 'Could not start streaming'); return; }
  closeAllFeaturePanels();
  const url = '/api/direct/stream?id=' + encodeURIComponent(id);
  const audio = /[.](mp3|m4a|aac|flac|ogg|oga|opus|wav)$/i.test(it.name);
  document.getElementById('dPlayName').textContent = it.name;
  document.getElementById('dPlayHost').innerHTML = audio
    ? '<audio controls autoplay style="width:100%;" src="' + url + '"></audio>'
    : '<video controls autoplay playsinline style="width:100%;max-height:70vh;background:#000;" src="' + url + '"></video>';
  document.getElementById('dPlayNote').textContent =
    'It plays while the file downloads in order. Your browser plays MP4, WebM and common audio; for MKV and other formats use Copy stream link in VLC (Open Network Stream).';
  document.getElementById('dPlayCopy').onclick = async function() {
    const link = location.origin + url;
    try { await navigator.clipboard.writeText(link); dToast('Stream link copied'); }
    catch (e) { window.prompt('Copy the stream link:', link); }
  };
  document.getElementById('directPlayPanel').style.display = 'block';
}

let dStreamBusy = false;

function dBuildDetails(it) {
  dDetBuilt = true;
  document.getElementById('dDetHead').innerHTML =
    '<div class="name" id="dhName" style="font-size:20px;word-break:break-all;"></div>' +
    '<div class="meta" id="dhStatus"></div>' +
    '<div class="bar"><div class="fill" id="dhFill"></div><span class="barText" id="dhPct"></span></div>' +
    '<div class="meta" id="dhSize" style="color:var(--text);font-weight:bold;"></div>' +
    '<div class="meta" id="dhSpeed" style="color:var(--text);font-weight:bold;"></div>' +
    '<div class="meta" id="dhConn" style="color:var(--text);font-weight:bold;"></div>' +
    '<div class="meta" id="dhReady" style="color:var(--text);font-weight:bold;"></div>' +
    '<div class="meta" id="dhNote" style="color:#FFC107;"></div>';
  const tabs = document.getElementById('dDetTabs');
  tabs.innerHTML = '';
  D_TABS.forEach(function(t, i) {
    const b = document.createElement('button');
    b.dataset.tab = String(i);
    b.style.cssText = 'border-radius:16px;padding:9px 4px;white-space:nowrap;font-size:13px;min-width:0;display:flex;align-items:center;justify-content:center;gap:4px;';
    b.innerHTML = iconSvg(t[1]) + t[0];
    b.addEventListener('click', function() { dSelectTab(i); });
    tabs.appendChild(b);
  });
  const body = document.getElementById('dDetBody');
  body.innerHTML = '';
  for (let i = 0; i < D_TABS.length; i++) {
    const p = document.createElement('div');
    p.id = 'dPane' + i;
    p.style.display = 'none';
    body.appendChild(p);
  }
  // General (built once, updated in place so typing is never interrupted)
  document.getElementById('dPane0').innerHTML =
'<div id="dgInfo"></div>' +
    '<div class="actions" style="margin-top:12px;">' +
      '<button id="dgPlay" style="background:#2E7D32;border-color:#66BB6A;color:#fff;">' + iconSvg('stream') + 'Stream</button>' +
    '</div>' +
    '<div class="actions" style="margin-top:14px;">' +
      '<button id="dgPause">' + iconSvg('pause') + 'Pause</button>' +
      '<button id="dgResume">' + iconSvg('play') + 'Resume</button>' +
      '<button class="secondary" id="dgRetry">' + iconSvg('refresh') + 'Retry</button>' +
      '<button class="secondary" id="dgCancel">' + iconSvg('selectnone') + 'Cancel</button>' +
    '</div>' +
    '<div class="actions" id="dgRefreshRow" style="display:none;">' +
      '<button class="secondary" id="dgRefresh">' + iconSvg('directlink') + 'Refresh link</button>' +
    '</div>' +
    '<div id="dgRefreshBox" style="display:none;margin-top:8px;">' +
      '<div class="meta">Paste the new link for the same file. The download carries on from where it stopped. If it is a different file, nothing is changed.</div>' +
      '<div class="row"><input type="text" id="dgRefreshUrl" placeholder="https://..."></div>' +
      '<div class="meta" id="dgRefreshMsg" style="font-weight:bold;"></div>' +
      '<div class="actions"><button id="dgRefreshGo">' + iconSvg('check') + 'Use new link</button>' +
      '<button class="secondary" id="dgRefreshCancel">' + iconSvg('selectnone') + 'Cancel</button></div>' +
    '</div>' +
    '<div class="actions">' +
      '<button class="secondary" id="dgSave">' + iconSvg('savephone') + 'Save to this device</button>' +
      '<button class="secondary" id="dgCopy">' + iconSvg('copy') + 'Copy link</button>' +
      '<button class="secondary" id="dgCopyName">' + iconSvg('copy') + 'Copy name</button>' +
      '<button class="secondary" id="dgInfo" style="background:#0B6E4F;border:3px solid #8BC34A;color:#fff;font-weight:bold;font-size:16px;padding:12px 18px;">' + iconSvg('mediainfo') + 'Media info</button>' +
    '</div>' +
    '<details class="dSec" id="dgSecConn" open><summary><span>Connections and speed</span><span class="dSecSum" id="dgSumConn"></span></summary>' +
    '<div class="meta" style="margin-top:14px;">Priority (higher priority downloads start first)</div>' +
    '<div class="actions" id="dgPrio"></div>' +
    '<div class="meta" style="margin-top:14px;">Connections for this download</div>' +
    '<div id="dgConn"></div>' +
    '<div class="meta" style="margin-top:14px;">Speed limit for this download</div>' +
    '<div id="dgSpeed"></div>' +
    '<label class="meta" style="display:block;margin:14px 0 4px;color:var(--text);font-weight:bold;"><input type="checkbox" id="dgStream"> ' + iconSvg('stream').replace('class="ico"', 'class="ico" style="width:20px;height:20px;margin:0 6px 0 2px;vertical-align:-4px;"') + 'Stream while downloading</label>' +
    '<div class="meta" id="dgStreamHelp"></div>' +
    '</details>' +
    '<details class="dSec" id="dgSecCs"><summary><span>Checksum</span><span class="dSecSum" id="dgSumCs"></span></summary>' +
    '<div id="dgCsWrap">' +
      '<div class="row" style="margin-bottom:6px;">' +
        '<label class="meta" style="margin:0;"><input type="radio" name="dgCsAlgo" value="MD5"> MD5</label>' +
        '<label class="meta" style="margin:0 0 0 14px;"><input type="radio" name="dgCsAlgo" value="SHA-1"> SHA-1</label>' +
        '<label class="meta" style="margin:0 0 0 14px;"><input type="radio" name="dgCsAlgo" value="SHA-256"> SHA-256</label>' +
      '</div>' +
      '<div class="meta" style="font-size:11px;">Expected value (paste it from the website)</div>' +
      '<div class="row"><input type="text" id="dgCsExp" placeholder="Value to compare with" style="width:100%;box-sizing:border-box;"></div>' +
      '<label class="meta" style="display:block;margin:8px 0;"><input type="checkbox" id="dgCsAuto"> Check it when the download finishes</label>' +
      '<div class="actions"><button class="secondary" id="dgCsSave">' + iconSvg('save') + 'Save</button>' +
      '<button id="dgCsRun">' + iconSvg('check') + 'Check now</button></div>' +
      '<div class="meta" id="dgCsRes" style="font-weight:bold;white-space:pre-wrap;"></div>' +
    '</div>' +
    '</details>' +
    '<details class="dSec" id="dgSecFin"><summary><span>When this download finishes</span><span class="dSecSum" id="dgSumFin"></span></summary>' +
    '<div id="dgFinWrap">' +
      '<label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dgFinNotify"> Show a notification</label>' +
      '<label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dgFinOpen"> Open the file</label>' +
      '<label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dgFinUnzip"> Unzip it here (ZIP files)</label>' +
      '<label class="meta" style="display:block;margin:4px 0;"><input type="checkbox" id="dgFinDel"> Delete the .zip after unzipping</label>' +
      '<div class="meta" id="dgFinHelp" style="font-size:11px;"></div>' +
      '<div class="actions"><button id="dgFinOk">' + iconSvg('check') + 'Confirm selection</button></div>' +
      '<div class="meta" id="dgFinRes" style="color:#FFC107;"></div>' +
    '</div>' +
    '</details>' +
    '<details class="dSec" id="dgSecMir"><summary><span>Mirror links</span><span class="dSecSum" id="dgSumMir"></span></summary>' +
      '<div id="dgMirList"></div>' +
      '<div class="meta" style="font-size:11px;margin:6px 0;">Backup links for the same file. If the main link fails, the next one is used and the download carries on.</div>' +
      '<input type="text" id="dgMirUrl" placeholder="Paste a mirror link (https://...)" style="width:100%;box-sizing:border-box;">' +
      '<div class="actions"><button id="dgMirAdd">' + iconSvg('add') + 'Add mirror</button></div>' +
      '<div class="meta" id="dgMirMsg"></div>' +
    '</details>' +
    '<div class="actions" style="margin-top:14px;">' +
      '<button class="danger" id="dgDelete">' + iconSvg('trashred') + 'Delete</button>' +
    '</div>';
  const id = it.id;
  directDetailsGroup = (it.zipEntry && it.zipGroup) ? it.zipGroup : '';
  document.getElementById('dgPlay').onclick = function() { directPlay(id); };
  document.getElementById('dgStream').onchange = async function() {
    const cb = this;
    dStreamBusy = true;
    const d = await dApi('action', { id: id, action: 'stream', on: cb.checked });
    if (!d.ok) { cb.checked = false; dToast(d.error || 'Could not change streaming'); }
    else dToast(cb.checked ? 'Now downloading in order' : 'Back to the normal download');
    dStreamBusy = false;
    directRefresh();
  };
  document.getElementById('dgPause').onclick = function() { if (dDetItem && dDetItem.groupRow) dGroupAct(dDetItem.groupRow, 'pause'); else dSimpleAct(directDetailsId, 'pause'); };
  document.getElementById('dgResume').onclick = function() { if (dDetItem && dDetItem.groupRow) dGroupAct(dDetItem.groupRow, 'resume'); else dSimpleAct(directDetailsId, 'resume'); };
  document.getElementById('dgRetry').onclick = function() { if (dDetItem && dDetItem.groupRow) dGroupAct(dDetItem.groupRow, 'retry'); else dSimpleAct(directDetailsId, 'retry'); };
  document.getElementById('dgRefresh').onclick = function() {
    document.getElementById('dgRefreshBox').style.display = '';
    document.getElementById('dgRefreshMsg').textContent = '';
    document.getElementById('dgRefreshUrl').focus();
  };
  document.getElementById('dgMirAdd').onclick = async function() {
    const msg = document.getElementById('dgMirMsg');
    const u = document.getElementById('dgMirUrl').value.trim();
    if (!/^https?:\/\//i.test(u)) { msg.style.color = '#FF5252'; msg.textContent = 'Enter a link that starts with http:// or https://'; return; }
    msg.style.color = '#FFC107'; msg.textContent = 'Checking the link...';
    const d = await dApi('action', { id: directDetailsId, action: 'mirror_add', url: u });
    if (d.ok) {
      document.getElementById('dgMirUrl').value = '';
      msg.style.color = '#4CAF50'; msg.textContent = '\u2713 Added';
      directRefresh();
    } else { msg.style.color = '#FF5252'; msg.textContent = d.error || 'Could not add that link'; }
  };
  document.getElementById('dgRefreshCancel').onclick = function() { document.getElementById('dgRefreshBox').style.display = 'none'; };
  document.getElementById('dgRefreshGo').onclick = async function() {
    const msg = document.getElementById('dgRefreshMsg');
    const u = document.getElementById('dgRefreshUrl').value.trim();
    if (!/^https?:\/\//i.test(u)) { msg.style.color = '#FF5252'; msg.textContent = 'Enter a link that starts with http:// or https://'; return; }
    msg.style.color = '#FFC107'; msg.textContent = 'Checking the new link...';
    const grp = (dDetItem && dDetItem.groupRow) ? dDetItem.groupRow : null;
    const d = grp ? await dApi('group_action', { group: grp.group, action: 'refresh_link', url: u })
                  : await dApi('action', { id: directDetailsId, action: 'refresh_link', url: u });
    if (d.ok) {
      document.getElementById('dgRefreshBox').style.display = 'none';
      document.getElementById('dgRefreshUrl').value = '';
      dToast('Link refreshed - continuing');
      directRefresh();
    } else { msg.style.color = '#FF5252'; msg.textContent = d.error || 'Could not use that link'; }
  };
  document.getElementById('dgCancel').onclick = function() {
    if (dDetItem && dDetItem.groupRow) dGroupCardAction(dDetItem.groupRow.id, 'cancel');
    else if (dDetItem) directAskCancel(dDetItem);
  };
  document.getElementById('dgDelete').onclick = function() {
    if (dDetItem && dDetItem.groupRow) dGroupCardAction(dDetItem.groupRow.id, 'delete');
    else if (dDetItem) directAskDelete(dDetItem);
  };
  document.getElementById('dgSave').onclick = function() { dSaveToDevice(id); };
  document.getElementById('dgInfo').onclick = function() { showMediaInfoPanel('/api/direct/mediainfo?id=' + encodeURIComponent(id)); };
  document.getElementById('dgCopy').onclick = async function() {
    const link = dDetItem ? dDetItem.url : '';
    try { await navigator.clipboard.writeText(link); dToast('Link copied'); }
    catch (e) { window.prompt('Copy the link:', link); }
  };
  document.getElementById('dgCopyName').onclick = async function() {
    const nm = dDetItem ? dDetItem.name : '';
    try { await navigator.clipboard.writeText(nm); dToast('Name copied'); }
    catch (e) { window.prompt('Copy the name:', nm); }
  };
  dPrioButtons(document.getElementById('dgPrio'), it.priority, async function(v) {
    const ids = (dDetItem && dDetItem.groupRow) ? dDetItem.groupRow.live.map(function(m) { return m.id; }) : [directDetailsId];
    for (const x of ids) await dApi('action', { id: x, action: 'priority', value: v });
    directRefresh();
  });
  dConnChooser(document.getElementById('dgConn'), it.unlimited, it.customConn, 'This download: ', async function(u, n) {
    const ids = (dDetItem && dDetItem.groupRow) ? dDetItem.groupRow.live.map(function(m) { return m.id; }) : [directDetailsId];
    let d = { ok: true };
    for (const x of ids) { d = await dApi('action', { id: x, action: 'connections', unlimited: u, custom: n }); if (!d.ok) break; }
    if (d.ok) { dToast(ids.length > 1 ? 'Applied to all files of this ZIP' : 'Applied to this download now'); directRefresh(); return true; }
    dToast(d.error || 'Could not apply');
    return false;
  });
  (function() {
    document.getElementById('dgFinNotify').checked = !!it.finNotify;
    document.getElementById('dgFinOpen').checked = !!it.finOpen;
    document.getElementById('dgFinUnzip').checked = !!it.finUnzip;
    document.getElementById('dgFinDel').checked = !!it.finDelZip;
    const syncDel = function() {
      const u = document.getElementById('dgFinUnzip').checked;
      document.getElementById('dgFinDel').disabled = !u;
      if (!u) document.getElementById('dgFinDel').checked = false;
    };
    syncDel();
    document.getElementById('dgFinUnzip').onchange = syncDel;
    document.getElementById('dgFinOk').onclick = async function() {
      const grp = (dDetItem && dDetItem.groupRow) ? dDetItem.groupRow : null;
      const ids = grp ? grp.live.map(function(m) { return m.id; }) : [directDetailsId];
      let d = { ok: true };
      for (const x of ids) {
        d = await dApi('action', { id: x, action: 'finish_set',
          notify: document.getElementById('dgFinNotify').checked,
          open: grp ? false : document.getElementById('dgFinOpen').checked,
          unzip: grp ? false : document.getElementById('dgFinUnzip').checked,
          delzip: grp ? false : document.getElementById('dgFinDel').checked });
        if (!d.ok) break;
      }
      dToast(d.ok ? (grp ? 'Saved. It applies to all files of this ZIP' : 'Saved. It is used when this download finishes') : (d.error || 'Could not save'));
    };
  })();
  (function() {
    const algo = it.csAlgo || 'SHA-256';
    document.querySelectorAll('input[name=dgCsAlgo]').forEach(function(r) { r.checked = (r.value === algo); });
    document.getElementById('dgCsExp').value = it.csExpected || '';
    document.getElementById('dgCsAuto').checked = !!it.csAuto;
    function body() {
      let a = 'SHA-256';
      document.querySelectorAll('input[name=dgCsAlgo]').forEach(function(r) { if (r.checked) a = r.value; });
      return { id: directDetailsId, action: 'checksum_set', algo: a, expected: document.getElementById('dgCsExp').value, auto: document.getElementById('dgCsAuto').checked };
    }
    document.getElementById('dgCsSave').onclick = async function() {
      const d = await dApi('action', body());
      dToast(d.ok ? 'Checksum saved' : (d.error || 'Could not save'));
    };
    document.getElementById('dgCsRun').onclick = async function() {
      let d = await dApi('action', body());
      if (d.ok) d = await dApi('action', { id: directDetailsId, action: 'checksum_run' });
      if (!d.ok) dToast(d.error || 'Could not check');
      else directRefresh();
    };
  })();
  dSpeedChooser(document.getElementById('dgSpeed'), it.speedLimit, 'This download: ', async function(k) {
    const ids = (dDetItem && dDetItem.groupRow) ? dDetItem.groupRow.live.map(function(m) { return m.id; }) : [directDetailsId];
    let d = { ok: true };
    for (const x of ids) { d = await dApi('action', { id: x, action: 'speedlimit', kbps: k }); if (!d.ok) break; }
    if (d.ok) { dToast(ids.length > 1 ? 'Applied to all files of this ZIP' : 'Applied to this download now'); directRefresh(); return true; }
    dToast(d.error || 'Could not apply');
    return false;
  });
  // Comment (built once)
  document.getElementById('dPane8').innerHTML =
    '<div class="meta">Your own note about this download. It is saved with it.</div>' +
    '<div class="row"><textarea id="dComment" rows="5" placeholder="Write a note..." style="width:100%;box-sizing:border-box;"></textarea></div>' +
    '<div class="actions"><button id="dCommentSave">' + iconSvg('save') + 'Save note</button></div>';
  document.getElementById('dComment').value = it.comment || '';
  document.getElementById('dCommentSave').onclick = async function() {
    const d = await dApi('action', { id: id, action: 'comment', text: document.getElementById('dComment').value });
    dToast(d.ok ? 'Note saved' : (d.error || 'Could not save'));
  };
  dZipBuiltFor = '';
  const firstTab = dPendingTab;
  dPendingTab = 0;
  dSelectTab(firstTab);
}

function dSelectTab(i) {
  directTab = i;
  for (let j = 0; j < D_TABS.length; j++) {
    const p = document.getElementById('dPane' + j);
    if (p) p.style.display = (j === i) ? 'block' : 'none';
  }
  document.querySelectorAll('#dDetTabs button').forEach(function(b) {
    const on = Number(b.dataset.tab) === i;
    b.className = on ? '' : 'secondary';
  });
  if (dDetItem) dFillTab(dDetItem);
}

async function directDetailsTick() {
  const id = directDetailsId;
  if (!id) return;
  let d;
  try { d = await dApi('item?id=' + encodeURIComponent(id)); } catch (e) { return; }
  if (id !== directDetailsId) return;
  if (!d.ok) {
    // A file of the ZIP was unticked: carry on with another file of the same ZIP.
    if (directDetailsGroup) {
      const gr = dRows.find(function(r) { return r.isGroup && r.group === directDetailsGroup; });
      if (gr && gr.live.length > 0) { directDetailsId = gr.live[0].id; return; }
    }
    closeDirectDetails(); dToast(d.error || 'That download no longer exists'); return;
  }
  const view = dGroupView(d.item);
  // Peers, Swarm and Statistics of a ZIP add up all of its files.
  if (view.groupRow && (directTab === 2 || directTab === 5 || directTab === 7)) {
    const items = [];
    for (const m of view.groupRow.live) {
      if (m.id === id) { items.push(d.item); continue; }
      try { const r = await dApi('item?id=' + encodeURIComponent(m.id)); if (r.ok) items.push(r.item); } catch (e) { }
    }
    if (id !== directDetailsId) return;
    dGroupMerge(view, items);
  }
  dDetItem = view;
  if (!dDetBuilt) dBuildDetails(view);
  dFillHdrAct(view);
  dFillHead(view);
  dFillTab(view);
}

// Pause / Resume and Delete stay in the header of the details screen (like the app's blue bar).
function dFillHdrAct(it) {
  const act = document.getElementById('dHdrAct');
  if (!act) return;
  if (!act.dataset.init) {
    act.dataset.init = '1';
    act.innerHTML = '<button class="secondary" id="dHdrPause" style="padding:6px 10px;"></button>' +
      '<button class="secondary" id="dHdrDelete" style="padding:6px 10px;" title="Delete">' + iconSvg('trashred') + '</button>';
    document.getElementById('dHdrPause').onclick = function() {
      const cur = dDetItem;
      if (!cur) return;
      const act2 = document.getElementById('dHdrPause').dataset.k === 'play' ? 'resume' : 'pause';
      if (cur.groupRow) dGroupAct(cur.groupRow, act2); else dSimpleAct(directDetailsId, act2);
    };
    document.getElementById('dHdrDelete').onclick = function() {
      if (dDetItem && dDetItem.groupRow) dGroupCardAction(dDetItem.groupRow.id, 'delete');
      else if (dDetItem) directAskDelete(dDetItem);
    };
  }
  const pb = document.getElementById('dHdrPause');
  const want = (!it.canPause && it.canResume) ? 'play' : 'pause';
  if (pb.dataset.k !== want) { pb.dataset.k = want; pb.innerHTML = iconSvg(want); pb.title = want === 'play' ? 'Resume' : 'Pause'; }
  pb.style.opacity = (it.canPause || it.canResume) ? '' : '0.35';
}

// A ZIP stands for all of its files: its General tab shows the totals of the whole ZIP, not one file.
function dGroupView(it) {
  if (!(it.zipEntry && it.zipGroup)) return it;
  const gr = dRows.find(function(r) { return r.isGroup && r.group === it.zipGroup; });
  if (!gr) return it;
  const v = Object.assign({}, it);
  let avg = 0, active = 0;
  gr.live.forEach(function(m) { if (m.status === 'DOWNLOADING') avg += (m.avg || 0); active += (m.active || 0); });
  v.groupRow = gr;
  v.name = gr.name; v.status = gr.status; v.statusLabel = gr.statusLabel;
  v.total = gr.total; v.done = gr.done; v.percent = gr.percent; v.speed = gr.speed; v.eta = gr.eta;
  v.avg = avg; v.active = active; v.created = gr.created; v.priority = gr.priority; v.priorityName = dPrioName(gr.priority);
  v.canPause = gr.canPause; v.canResume = gr.canResume; v.canCancel = gr.canCancel; v.canRetry = gr.canRetry;
  v.canOpen = false; v.canStream = false; v.stream = false; v.canPlay = false;
  v.connLabel = 'Files: ' + gr.live.length + '    Finished: ' + gr.finished;
  v.filesLine = gr.live.length + (gr.live.length === 1 ? ' file' : ' files') + ' from this ZIP  (' + gr.finished + ' finished)';
  return v;
}

function dGroupMerge(v, items) {
  const p = { open: 0, finished: 0, waiting: 0, parts: 0, rows: [] };
  let peak = 0, activeMs = 0, retries = 0, drops = 0, resumes = 0, limit = 0, created = v.created, completed = 0;
  let worst = null, att = 0, ans = 0, drp = 0;
  items.forEach(function(m) {
    p.open += m.peers.open; p.finished += m.peers.finished; p.waiting += m.peers.waiting; p.parts += m.peers.parts;
    m.peers.rows.forEach(function(r) { if (p.rows.length < 40) { const c = Object.assign({}, r); c.file = m.name; p.rows.push(c); } });
    const s = m.stats;
    if (s.activeMs > activeMs) activeMs = s.activeMs;
    retries += s.retries; drops += s.drops; resumes += s.resumes;
    if (s.serverLimit > limit) limit = s.serverLimit;
    if (m.completed > completed) completed = m.completed;
    const h = m.swarm.health;
    if (h) { att += h.attempts; ans += h.answered; drp += h.dropped; if (!worst || h.score < worst.score) worst = h; }
  });
  // Graph: add up the samples of all files, newest at the end.
  let n = 0;
  items.forEach(function(m) { if (m.swarm.samples.length > n) n = m.swarm.samples.length; });
  const samples = [];
  for (let k = 0; k < n; k++) {
    let t = 0, sp = 0, cn = 0;
    items.forEach(function(m) {
      const sm = m.swarm.samples;
      const idx = sm.length - n + k;
      if (idx < 0) return;
      if (sm[idx][0] > t) t = sm[idx][0];
      sp += sm[idx][1]; cn += sm[idx][2];
    });
    if (sp > peak) peak = sp;
    samples.push([t, sp, cn]);
  }
  v.peers = p;
  v.swarm = Object.assign({}, items.length ? items[0].swarm : { availability: '' }, {
    health: worst ? { label: worst.label, score: worst.score, attempts: att, answered: ans, dropped: drp } : null,
    samples: samples
  });
  v.stats = { peak: peak, activeMs: activeMs, retries: retries, drops: drops, resumes: resumes, serverLimit: limit };
  v.completed = completed;
}

function dSet(id, text) { const el = document.getElementById(id); if (el && el.textContent !== text) el.textContent = text; }
function dSetEnabled(id, on) { const b = document.getElementById(id); if (b) { b.disabled = !on; b.style.opacity = on ? '' : '0.4'; } }

function dFillHead(it) {
  dSet('dhName', it.name);
  const st = document.getElementById('dhStatus');
  dSet('dhStatus', it.statusLabel);
  if (st) st.style.color = it.status === 'FAILED' ? '#FF5252' : '#FFC107';
  const w = (it.percent >= 0 && it.percent < 100) ? it.percent : 0;
  const fill = document.getElementById('dhFill');
  if (fill && fill.style.width !== w + '%') fill.style.width = w + '%';
  dSet('dhPct', dPct(it));
  dSet('dhSize', 'Size: ' + (it.total > 0 ? dSize(it.total) : 'Unknown') + '    Downloaded: ' + dSize(it.done));
  const sp = document.getElementById('dhSpeed');
  if (it.status === 'DOWNLOADING') {
    dSet('dhSpeed', '↓ ' + dSpeed(it.speed) + '  (average ' + dSpeed(it.avg) + ')    ETA ' + dEta(it.eta));
    sp.style.display = '';
  } else sp.style.display = 'none';
  dSet('dhConn', (it.groupRow ? '' : 'Connections: ') + it.connLabel + (it.active > 0 ? '    Active connections: ' + it.active : ''));
  const rdy = document.getElementById('dhReady');
  if (rdy) {
    dSet('dhReady', it.stream ? 'Ready to play: first ' + dSize(it.ready) : '');
    rdy.style.display = it.stream ? '' : 'none';
  }
  const nt = document.getElementById('dhNote');
  dSet('dhNote', it.note || '');
  nt.style.display = it.note ? '' : 'none';
}

function dHealthColor(label) {
  return label === 'Critical' ? '#FF5252' : (label === 'Weak' ? '#FFC107' : (label === 'Healthy' ? '#26C6DA' : '#4CD964'));
}

function dDrawGraph(canvas, samples) {
  canvas._s = samples;
  const dpr = window.devicePixelRatio || 1;
  const w = canvas.clientWidth || 300, h = 170;
  canvas.width = Math.round(w * dpr);
  canvas.height = Math.round(h * dpr);
  const g = canvas.getContext('2d');
  g.scale(dpr, dpr);
  g.fillStyle = '#2D2D2D';
  g.fillRect(0, 0, w, h);
  if (samples.length < 2) {
    g.fillStyle = '#FFFFFF';
    g.font = '13px sans-serif';
    // Waiting for data: a turning ring and dots that come and go.
    const tm = Date.now();
    const ang = (tm / 4) % 360 * Math.PI / 180;
    g.strokeStyle = '#4DD0E1';
    g.lineWidth = 2.5;
    g.lineCap = 'round';
    g.beginPath();
    g.arc(22, h / 2, 8, ang, ang + 260 * Math.PI / 180);
    g.stroke();
    g.fillText('Collecting data' + '...'.slice(0, Math.floor(tm / 400) % 4), 40, h / 2 + 5);
    canvas._s = samples;
    if (!canvas._anim) {
      canvas._anim = setInterval(function() {
        if (!canvas.isConnected || canvas._s.length >= 2) { clearInterval(canvas._anim); canvas._anim = 0; return; }
        dDrawGraph(canvas, canvas._s);
      }, 50);
    }
    return;
  }
  let maxS = 1, maxC = 1;
  samples.forEach(function(x) { if (x[1] > maxS) maxS = x[1]; if (x[2] > maxC) maxC = x[2]; });
  const top = 24, gh = h - top - 8, step = w / 119;
  function line(idx, max, color) {
    g.strokeStyle = color;
    g.lineWidth = 2;
    g.lineJoin = 'round';
    g.beginPath();
    samples.forEach(function(x, i) {
      const px = w - (samples.length - 1 - i) * step;
      const py = top + gh - (x[idx] / max) * gh;
      if (i === 0) g.moveTo(px, py); else g.lineTo(px, py);
    });
    g.stroke();
  }
  line(1, maxS, '#4CD964');
  line(2, maxC, '#42A5F5');
  g.font = '12px sans-serif';
  g.fillStyle = '#4CD964';
  g.fillText('speed (top ' + dSpeed(maxS) + ')', 8, 16);
  g.fillStyle = '#42A5F5';
  g.fillText('connections (top ' + maxC + ')', w / 2 + 8, 16);
}

// ---------------- Files tab of a download that comes from a ZIP ----------------
let dZipBuiltFor = '';
let dZipBusy = false;
let dZipEntries = [];
let dZipEls = {};
let dZipHave = {};

async function dZipTab(it) {
  if (dZipBusy) return;
  dZipBusy = true;
  try {
    const pane = document.getElementById('dPane1');
    let d;
    try { d = await dApi('zip_files?id=' + encodeURIComponent(it.id)); } catch (e) { return; }
    if (directTab !== 1 || it.id !== directDetailsId) return;
    if (!d || !d.ok) { if (d && d.error) pane.innerHTML = '<div class="meta">' + escapeHtml(d.error) + '</div>'; return; }
    if (d.legacy) { dZipLegacy(pane, it); return; }
    if (dZipBuiltFor !== d.group) dZipBuild(pane, d);
    dZipUpdate(d);
  } finally {
    dZipBusy = false;
  }
}

function dCanSwitchZip(it) {
  if (it.zipEntry || !it.acceptRanges) return false;
  if (it.status === 'COMPLETED' || it.status === 'CANCELLED') return false;
  const path = String(it.url || '').split('#')[0].split('?')[0].toLowerCase();
  const nm = String(it.name || '').toLowerCase();
  return nm.endsWith('.zip') || path.endsWith('.zip');
}

async function dSwitchZipOpen(it, btn) {
  if (document.getElementById('dSwitchOverlay')) return;
  btn.disabled = true;
  setBtnLabel(btn, 'files', 'Reading the ZIP index...');
  let d;
  try { d = await dApi('zip_list', { url: it.url }); } catch (e) { d = { ok: false, error: 'Could not read the ZIP' }; }
  btn.disabled = false;
  setBtnLabel(btn, 'files', 'Choose files inside the ZIP');
  if (!d.ok) { dToast(d.error || 'Could not read the ZIP'); return; }
  if (!d.entries || d.entries.length === 0) { dToast('No files that can be downloaded separately were found in this ZIP'); return; }
  const ov = document.createElement('div');
  ov.id = 'dSwitchOverlay';
  ov.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;background:rgba(0,0,0,0.6);z-index:9998;display:flex;align-items:center;justify-content:center;padding:16px;';
  const box = document.createElement('div');
  box.style.cssText = 'background:#2B2D33;border-radius:16px;width:100%;max-width:560px;max-height:90vh;color:#fff;box-sizing:border-box;display:flex;flex-direction:column;overflow:hidden;';
  box.innerHTML = '<div style="background:#353840;padding:14px 18px;border-bottom:3px solid #4DB6AC;font-size:20px;font-weight:bold;">Choose files</div>' +
    '<div id="dSwCount" style="padding:10px 18px;color:#AAB2BD;"></div>' +
    '<div id="dSwList" style="overflow:auto;padding:0 18px;flex:1 1 auto;"></div>' +
    '<div class="actions" style="padding:10px 18px;"><button id="dSwAll"></button><button id="dSwNone"></button></div>' +
    '<div class="actions" style="padding:0 18px 14px;"><button id="dSwGo"></button><button id="dSwCancel" class="secondary"></button></div>';
  ov.appendChild(box);
  document.body.appendChild(ov);
  const list = document.getElementById('dSwList');
  const cbs = [];
  d.entries.forEach(function(e) {
    const lab = document.createElement('label');
    lab.style.cssText = 'display:flex;gap:10px;align-items:flex-start;padding:8px 0;border-bottom:1px solid #444850;cursor:pointer;';
    const cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.style.cssText = 'flex:none;margin-top:4px;';
    const tx = document.createElement('span');
    tx.style.cssText = 'word-break:break-all;';
    tx.innerHTML = escapeHtml(e.path) + '<br><span style="color:#AAB2BD;font-size:13px;">' + escapeHtml(dSize(e.csize) + '  (unpacked ' + dSize(e.usize) + ')') + '</span>';
    lab.appendChild(cb); lab.appendChild(tx);
    list.appendChild(lab);
    cbs.push({ cb: cb, e: e });
    cb.addEventListener('change', upd);
  });
  function upd() {
    let n = 0, sz = 0;
    cbs.forEach(function(x) { if (x.cb.checked) { n++; sz += x.e.csize; } });
    document.getElementById('dSwCount').textContent = 'Selected: ' + n + ' of ' + cbs.length + '  -  to download ' + dSize(sz);
  }
  upd();
  setBtnLabel(document.getElementById('dSwAll'), 'selectall', 'All');
  setBtnLabel(document.getElementById('dSwNone'), 'selectnone', 'None');
  setBtnLabel(document.getElementById('dSwGo'), 'directlink', 'Download selected files');
  setBtnLabel(document.getElementById('dSwCancel'), 'selectnone', 'Cancel');
  document.getElementById('dSwAll').onclick = function() { cbs.forEach(function(x) { x.cb.checked = true; }); upd(); };
  document.getElementById('dSwNone').onclick = function() { cbs.forEach(function(x) { x.cb.checked = false; }); upd(); };
  document.getElementById('dSwCancel').onclick = function() { ov.remove(); };
  ov.onclick = function(ev) { if (ev.target === ov) ov.remove(); };
  document.getElementById('dSwGo').onclick = async function() {
    const want = [];
    cbs.forEach(function(x) { if (x.cb.checked) want.push(x.e.local); });
    if (want.length === 0) { dToast('Tick at least one file'); return; }
    if (!confirm('Switch to the chosen files?\n\nThe download of the whole ZIP (' + dSize(it.done) + ' so far) is stopped and removed. Only the ' + want.length + ' ticked file(s) are downloaded. The part of the whole ZIP already received is not reused.')) return;
    let r;
    try { r = await dApi('zip_switch', { id: it.id, offsets: want }); } catch (e) { r = { ok: false, error: 'Could not switch' }; }
    if (!r.ok) { dToast(r.error || 'Could not switch'); return; }
    ov.remove();
    dToast('Downloading ' + r.added + ' file(s) from the ZIP');
    closeDirectDetails();
    directRefresh();
  };
}

function dZipLegacy(pane, it) {
  if (pane.dataset.legacy === '1') return;
  pane.dataset.legacy = '1';
  dZipBuiltFor = '';
  pane.innerHTML = '<div class="meta">This download was added before the list of the ZIP\'s files was saved.</div>' +
    '<div class="actions"><button id="dZipShowAll" style="background:#2E7D32;border-color:#66BB6A;color:#fff;"></button></div>';
  const b = document.getElementById('dZipShowAll');
  setBtnLabel(b, 'files', 'Show all files in this ZIP');
  b.onclick = async function() {
    b.disabled = true;
    setBtnLabel(b, 'files', 'Reading the ZIP index...');
    let r;
    try { r = await dApi('zip_attach', { id: it.id }); } catch (e) { r = { ok: false, error: 'Could not read the ZIP' }; }
    if (!r.ok) {
      dToast(r.error || 'Could not read the ZIP');
      b.disabled = false;
      setBtnLabel(b, 'files', 'Show all files in this ZIP');
      return;
    }
    pane.dataset.legacy = '';
    directRefresh();
  };
}

function dZipCount() {
  let n = 0;
  dZipEntries.forEach(function(e) { const el = dZipEls[e.local]; if (el && el.cb.checked) n++; });
  const c = document.getElementById('dZipCount');
  if (c) c.textContent = n + ' of ' + dZipEntries.length + ' selected';
}

function dZipBuild(pane, d) {
  pane.dataset.legacy = '';
  dZipBuiltFor = d.group;
  dZipEntries = d.entries;
  dZipEls = {};
  dZipHave = {};
  pane.innerHTML =
    '<div style="font-size:16px;font-weight:bold;color:#4DD0E1;">' + d.entries.length + ' files in this ZIP</div>' +
    '<div id="dZipList"></div>' +
    '<div style="position:sticky;bottom:0;z-index:3;background:var(--bg);border-top:1px solid var(--border-strong);padding:10px 0 4px;margin-top:10px;">' +
      '<div class="meta" id="dZipCount" style="color:var(--text);font-weight:bold;"></div>' +
      '<div class="actions" style="margin:6px 0;"><button class="secondary" id="dZipAll">' + iconSvg('selectall') + 'Select All</button>' +
      '<button class="secondary" id="dZipNone">' + iconSvg('selectnone') + 'Select None</button></div>' +
      '<div class="actions" style="margin:0;"><button id="dZipApply">' + iconSvg('download') + 'Apply file selection</button></div>' +
    '</div>';
  const list = document.getElementById('dZipList');
  d.entries.forEach(function(e) {
    const lb = document.createElement('label');
    lb.style.cssText = 'display:flex;align-items:flex-start;gap:10px;margin:6px 0;padding:8px 10px;border-radius:12px;background:var(--surface-alt);';
    lb.innerHTML = '<input type="checkbox" style="margin-top:4px;"' + (e.has ? ' checked' : '') + '>' +
      '<span style="word-break:break-all;flex:1;min-width:0;"><b>' + escapeHtml(e.path) + '</b>' +
      '<div class="bar dZipBar" style="display:none;margin:6px 0 4px;"><div class="fill dZipFill"></div><span class="barText dZipPct"></span></div>' +
      '<span class="dZipSt" style="white-space:pre-line;"></span></span>';
    list.appendChild(lb);
    const cb = lb.querySelector('input');
    cb.addEventListener('change', dZipCount);
    dZipEls[e.local] = { cb: cb, st: lb.querySelector('.dZipSt'), bar: lb.querySelector('.dZipBar'), fill: lb.querySelector('.dZipFill'), pct: lb.querySelector('.dZipPct') };
  });
  document.getElementById('dZipAll').onclick = function() { dZipEntries.forEach(function(e) { const el = dZipEls[e.local]; if (el && !el.cb.disabled) el.cb.checked = true; }); dZipCount(); };
  document.getElementById('dZipNone').onclick = function() { dZipEntries.forEach(function(e) { const el = dZipEls[e.local]; if (el && !el.cb.disabled) el.cb.checked = false; }); dZipCount(); };
  document.getElementById('dZipApply').onclick = dZipApply;
}

function dZipUpdate(d) {
  dZipHave = {};
  d.entries.forEach(function(e) {
    const el = dZipEls[e.local];
    if (!el) return;
    const unp = 'unpacked ' + dSize(e.usize);
    let text, color;
    if (!e.has) {
      text = 'Not downloading  -  ' + unp;
      color = '';
      el.cb.disabled = false;
      if (el.bar) el.bar.style.display = 'none';
    } else {
      dZipHave[e.local] = e;
      const pct = (e.percent >= 0 && (e.status === 'DOWNLOADING' || e.status === 'PAUSED')) ? '  ' + e.percent + '%' : '';
      const label = e.status === 'COMPLETED' ? 'Completed' : e.statusLabel + pct;
      text = label + '  -  ' + unp + '\n' + dSize(e.done || 0) + (e.total > 0 ? ' of ' + dSize(e.total) : '');
      if (e.status === 'DOWNLOADING') {
        text += '   \u2193 ' + dSpeed(e.speed || 0);
        if (e.eta > 0) text += '   ETA ' + dEta(e.eta);
      }
      color = dValueColor(label);
      if (el.bar) {
        el.bar.style.display = '';
        const pc = Number(e.percent);
        const wd = (pc >= 0 && pc < 100) ? pc : 0;
        if (el.fill.style.width !== wd + '%') el.fill.style.width = wd + '%';
        const pt = pc >= 0 ? (pc >= 100 ? '100%' : pc.toFixed(0) + '%') : (e.status === 'COMPLETED' ? '100%' : '...');
        if (el.pct.textContent !== pt) el.pct.textContent = pt;
      }
      el.cb.disabled = (e.status === 'COMPLETED');
      if (e.status === 'COMPLETED') el.cb.checked = true;
    }
    if (el.st.textContent !== text) el.st.textContent = text;
    el.st.style.color = color || 'var(--text-dim)';
  });
  dZipCount();
}

async function dZipApply() {
  const id = directDetailsId;
  if (!id) return;
  const want = [];
  let removing = 0;
  dZipEntries.forEach(function(e) {
    const el = dZipEls[e.local];
    if (!el) return;
    if (el.cb.checked) want.push(e.local);
    else { const h = dZipHave[e.local]; if (h && h.status !== 'COMPLETED') removing++; }
  });
  const go = async function() {
    let r;
    try { r = await dApi('zip_apply', { id: id, offsets: want }); } catch (e) { r = { ok: false, error: 'Could not apply' }; }
    if (!r.ok) { dToast(r.error || 'Could not apply'); return; }
    dToast((r.added === 0 && r.removed === 0) ? 'Nothing to change' : 'Added ' + r.added + ', removed ' + r.removed);
    dZipBuiltFor = '';
    directRefresh();
  };
  if (removing > 0) {
    webChoice('Direct download', 'Remove ' + removing + (removing === 1 ? ' file?' : ' files?'), [
      { icon: 'trashred', label: 'Apply', hint: 'Unticked files that are not finished are stopped and removed. Finished files stay in the folder.' }
    ], function(which) { if (which === 0) go(); });
  } else {
    go();
  }
}

function dFillTab(it) {
  const pane = document.getElementById('dPane' + directTab);
  if (!pane) return;
  dRowIdx = 0;
  if (directTab === 0) {
    const sv = !it.probed ? 'Not checked yet' : (it.acceptRanges ? 'Accepts ranges (several connections)' : 'Single connection (no range support)');
    const html = dRow('Link', it.url) + dRow('Save to', it.folder) + (it.groupRow ? dRow('Files', it.filesLine) : dRow('File name', it.name)) +
      dRow('Size', it.total > 0 ? dSize(it.total) : 'Unknown') + dRow('Average speed', it.avg > 0 ? dSpeed(it.avg) : '-') +
      dRow('Server', sv) + dRow('Added', dDate(it.created));
    const info = document.getElementById('dgInfo');
    if (info.dataset.html !== html) { info.dataset.html = html; info.innerHTML = html; }
    dSetEnabled('dgPause', it.canPause);
    dSetEnabled('dgResume', it.canResume);
    dSetEnabled('dgRetry', it.canRetry);
    const canRef = it.groupRow ? it.groupRow.live.some(function(m) { return m.canRefresh; }) : (!it.zipEntry && it.canRefresh);
    document.getElementById('dgRefreshRow').style.display = canRef ? '' : 'none';
    if (!canRef) document.getElementById('dgRefreshBox').style.display = 'none';
    document.getElementById('dgSecCs').style.display = (it.groupRow || it.zipEntry) ? 'none' : '';
    document.getElementById('dgSecFin').style.display = (it.zipEntry && !it.groupRow) ? 'none' : '';
    ['dgFinOpen', 'dgFinUnzip', 'dgFinDel'].forEach(function(n) { document.getElementById(n).parentElement.style.display = it.groupRow ? 'none' : 'block'; });
    document.getElementById('dgFinHelp').textContent = it.groupRow
      ? 'You get one notification when all the files of this ZIP are finished.'
      : 'Unzipped into a folder next to the file, named like the ZIP. Android may not let an app open a file while it is in the background; then the notification opens it when you tap it.';
    const sumC = (it.unlimited ? 'Unlimited' : 'Custom (' + it.customConn + ')') + ' \u00B7 ' + dLimitText(it.speedLimit) + ' \u00B7 ' + (it.priorityName || '');
    const sumF = [it.finNotify ? 'Notification' : '', (!it.groupRow && it.finOpen) ? 'Open' : '', (!it.groupRow && it.finUnzip) ? 'Unzip' : ''].filter(Boolean).join(' \u00B7 ') || 'Nothing';
    const sumK = it.groupRow ? '' : (it.csText || '');
    [['dgSumConn', sumC], ['dgSumFin', sumF], ['dgSumCs', sumK]].forEach(function(p) {
      const e = document.getElementById(p[0]);
      if (e && e.textContent !== p[1]) e.textContent = p[1];
    });
    const secM = document.getElementById('dgSecMir');
    const showM = !it.groupRow && !it.zipEntry && it.canMirror;
    secM.style.display = showM ? '' : 'none';
    if (showM) {
      const rows = it.mirrors || [];
      const sigM = rows.map(function(r) { return r.state + r.url; }).join('|');
      const lst = document.getElementById('dgMirList');
      if (lst.dataset.sig !== sigM) {
        lst.dataset.sig = sigM;
        lst.textContent = '';
        rows.forEach(function(r) {
          const row = document.createElement('div');
          row.style.cssText = 'display:flex;align-items:center;padding:4px 0;';
          const col = document.createElement('div');
          col.style.cssText = 'flex:1;min-width:0;';
          const a = document.createElement('div');
          let host = r.url;
          try { host = new URL(r.url).host; } catch (e) {}
          a.textContent = host; a.title = r.url;
          a.style.cssText = 'overflow:hidden;text-overflow:ellipsis;white-space:nowrap;';
          const b = document.createElement('div');
          b.className = 'meta';
          b.textContent = r.state === 'use' ? 'main \u2013 in use' : (r.state === 'failed' ? 'backup \u2013 failed' : 'backup');
          b.style.color = r.state === 'use' ? '#4CAF50' : (r.state === 'failed' ? '#FF5252' : '');
          col.appendChild(a); col.appendChild(b); row.appendChild(col);
          if (r.state !== 'use') {
            const x = document.createElement('span');
            x.textContent = '\u2715'; x.style.cssText = 'cursor:pointer;padding:6px 10px;opacity:.7;';
            x.onclick = async function() { await dApi('action', { id: directDetailsId, action: 'mirror_remove', url: r.url }); directRefresh(); };
            row.appendChild(x);
          }
          lst.appendChild(row);
        });
      }
      const sm = document.getElementById('dgSumMir');
      const nm = rows.filter(function(r) { return r.state !== 'use'; }).length;
      const txt = nm ? nm + ' backup' : 'None';
      if (sm.textContent !== txt) sm.textContent = txt;
    }
    const finR = document.getElementById('dgFinRes');
    if (finR.textContent !== (it.finResult || '')) finR.textContent = it.finResult || '';
    dSetEnabled('dgCsRun', it.status === 'COMPLETED' && it.csState !== 'RUNNING');
    const csr = document.getElementById('dgCsRes');
    let csT = '', csC = '#FFC107';
    if (it.csState === 'OK') { csT = '\u2713 Match - the file is intact'; csC = '#66BB6A'; }
    else if (it.csState === 'BAD') { csT = '\u2717 Does not match - the file may be damaged\nCalculated: ' + it.csCalc; csC = '#FF5252'; }
    else if (it.csState === 'CALC') csT = it.csAlgo + ': ' + it.csCalc;
    else if (it.csState === 'RUNNING') csT = 'Checking...';
    if (csr.textContent !== csT) csr.textContent = csT;
    csr.style.color = csC;
    dSetEnabled('dgCancel', it.canCancel);
    dSetEnabled('dgSave', it.canOpen);
    const sCb = document.getElementById('dgStream');
    if (sCb && !dStreamBusy) {
      if (sCb.checked !== !!it.stream) sCb.checked = !!it.stream;
      sCb.disabled = !it.canStream;
      dSet('dgStreamHelp', (it.canStream || it.stream) ? D_STREAM_HELP : D_STREAM_NO_RANGES);
    }
    const pb = document.getElementById('dgPlay');
    if (pb) pb.style.display = it.canPlay ? '' : 'none';
    // Streaming makes no sense for a whole ZIP: hide that part.
    const stBox = document.getElementById('dgStream');
    if (stBox && stBox.parentElement) stBox.parentElement.style.display = it.groupRow ? 'none' : '';
    const stHelp = document.getElementById('dgStreamHelp');
    if (stHelp) stHelp.style.display = it.groupRow ? 'none' : '';
    const saveB = document.getElementById('dgSave');
    if (saveB) saveB.style.display = it.groupRow ? 'none' : '';
    const infoB = document.getElementById('dgInfo');
    if (infoB) infoB.style.display = it.groupRow ? 'none' : '';
    const sb = document.getElementById('dgPrio');
    const want = String(it.priority);
    if (sb.dataset.p !== want) { sb.dataset.p = want; dPrioButtons(sb, it.priority, async function(v) { await dApi('action', { id: it.id, action: 'priority', value: v }); directRefresh(); }); }
  } else if (directTab === 1 && it.zipEntry) {
    dZipTab(it);
  } else if (directTab === 1) {
    const fw = (it.percent >= 0 && it.percent < 100) ? it.percent : 0;
    pane.innerHTML = '<div style="font-size:16px;font-weight:bold;color:#4DD0E1;">1 file</div>' +
      '<div class="bar" style="margin:8px 0;"><div class="fill" style="width:' + fw + '%"></div><span class="barText">' + dPct(it) + '</span></div>' +
      dRow('File', it.name) +
      dRow('Size', it.total > 0 ? dSize(it.total) : 'Unknown') +
      dRow('Downloaded', dSize(it.done) + (it.percent >= 0 ? '  (' + it.percent + '%)' : '')) +
      dRow('Status', it.statusLabel) +
      (it.status === 'DOWNLOADING' ? dRow('Speed', dSpeed(it.speed) + '    ETA ' + dEta(it.eta)) : '') +
      dRow('Priority', it.priorityName) + dRow('Folder', it.folder) +
      (dCanSwitchZip(it) ? '<div class="actions"><button id="dSwitchZipBtn" style="background:#2E7D32;border-color:#66BB6A;color:#fff;"></button></div>' : '');
    const sz = document.getElementById('dSwitchZipBtn');
    if (sz) {
      setBtnLabel(sz, 'files', 'Choose files inside the ZIP');
      sz.onclick = function() { dSwitchZipOpen(it, sz); };
    }
  } else if (directTab === 2) {
    const p = it.peers;
    let h = '<div class="meta">A direct download has no peers: these are its connections to the server. Each one downloads its own part of the file.' + (it.groupRow ? ' This is the total of all ' + it.groupRow.live.length + ' files of the ZIP.' : '') + '</div>' +
      dRow('Connections receiving data', String(it.active)) + dRow('Parts open now', String(p.open)) +
      dRow('Parts finished', String(p.finished)) + dRow('Parts waiting', String(p.waiting)) + dRow('Parts in total', String(p.parts));
    if (p.rows.length === 0) {
      h += '<div class="meta" style="margin-top:12px;">' + (it.active > 0 ? 'No part is open at this moment.' : 'Not downloading right now.') + '</div>';
    } else {
      h += '<div class="meta" style="margin-top:12px;">Open now (part, range, done, speed):</div><div style="font-family:monospace;font-size:13px;overflow-x:auto;white-space:pre;">';
      p.rows.forEach(function(r) {
        h += '<span style="color:#FFCA28;font-weight:bold;">' + escapeHtml((r.file ? r.file + '  ' : '') + '#' + r.n) + '</span>   ' +
          '<span style="color:#4DD0E1;">' + escapeHtml(dSize(r.start) + ' - ' + (r.end >= 0 ? dSize(r.end) : '?')) + '</span>   ' +
          '<span style="color:#81C784;">' + escapeHtml(r.pct + '%') + '</span>   ' +
          '<span style="color:#64B5F6;">' + escapeHtml(dSpeed(r.speed)) + '</span>\n';
      });
      h += '</div>';
      if (p.open > p.rows.length) h += '<div class="meta">... and ' + (p.open - p.rows.length) + ' more</div>';
    }
    pane.innerHTML = h;
  } else if (directTab === 3) {
    const s = it.server;
    const ans = s.httpCode === 206 ? '206 Partial Content (ranges work)' : (s.httpCode === 200 ? '200 OK' : (s.httpCode === 0 ? 'not checked yet' : String(s.httpCode)));
    let h = '<div class="meta">A direct download has no trackers: this is the server it comes from.</div>' +
      dRow('Host', s.host || '-') + dRow('IP address', s.ip || '-') +
      dRow('Protocol', s.https ? 'HTTPS (encrypted)' : 'HTTP (not encrypted)') + dRow('HTTP answer', ans) +
      dRow('Accepts ranges (several connections)', it.probed ? (it.acceptRanges ? 'Yes' : 'No') : '-') +
      dRow('File type', s.contentType || '-') + dRow('Last modified', s.lastModified || '-') +
      dRow('ETag', s.etag || '-') + dRow('Server software', s.software || '-');
    h += dRow('Redirects', s.redirects.length === 0 ? 'none' : s.redirects.join('\n'));
    pane.innerHTML = h;
  } else if (directTab === 4) {
    const s = it.server;
    let h = '<div style="font-size:16px;font-weight:bold;color:#4DD0E1;">Sources: 1 (this server only, no mirrors)</div>' +
      dRow('Link you gave', it.url) + dRow('Link it is downloaded from', s.finalUrl);
    if (s.finalUrl !== it.url) {
      const n = s.redirects.length || 1;
      h += '<div class="meta" style="margin-top:6px;">(after ' + n + (n === 1 ? ' redirect)' : ' redirects)') + '</div>';
    }
    pane.innerHTML = h;
  } else if (directTab === 5) {
    const sw = it.swarm;
    if (!document.getElementById('dswGraph')) {
      pane.innerHTML = '<div id="dswAvail" style="font-size:17px;font-weight:bold;"></div>' +
        '<div id="dswHealth" style="font-size:19px;font-weight:bold;margin-top:8px;"></div>' +
        '<div id="dswScore" style="font-size:19px;font-weight:bold;"></div>' +
        '<div id="dswAns" style="margin:8px 0 12px;"></div>' +
        '<div style="font-size:17px;margin-bottom:4px;">Graph:</div>' +
        '<div id="dswBar" style="display:flex;gap:2px;margin-bottom:14px;"></div>' +
        '<div style="font-weight:bold;margin-bottom:6px;">Speed (last 2 minutes):</div>' +
        '<canvas id="dswGraph" style="width:100%;height:170px;display:block;"></canvas>' +
        '<div class="meta" style="margin-top:12px;">Guide:<br>Excellent: 90-100 &nbsp; Healthy: 70-89 &nbsp; Weak: 40-69 &nbsp; Critical: 0-39<br><br>' +
        'A direct download has no seeds or peers. The score is worked out from this download: how many connections the server answered (50 points), how few were dropped (25 points) and how steady the speed is (25 points). Availability is 1.00 copies because one server holds the whole file.</div>';
    }
    dSet('dswAvail', 'Availability: ' + sw.availability);
    const h = sw.health;
    const he = document.getElementById('dswHealth'), sc = document.getElementById('dswScore');
    if (!h) {
      dSet('dswHealth', 'Health: no data yet'); he.style.color = '';
      dSet('dswScore', 'Score: -'); sc.style.color = '';
      dSet('dswAns', 'Start the download to measure it.');
    } else {
      dSet('dswHealth', 'Health: ' + h.label); he.style.color = dHealthColor(h.label);
      dSet('dswScore', 'Score: ' + h.score + ' / 100'); sc.style.color = dHealthColor(h.label);
      dSet('dswAns', 'Connections that answered: ' + h.answered + ' of ' + h.attempts + ' • Dropped connections: ' + h.dropped);
    }
    const barOn = !h ? 0 : (h.label === 'Critical' ? 2 : (h.label === 'Weak' ? 6 : (h.label === 'Healthy' ? 12 : 18)));
    const barCol = !h ? '#4CD964' : (h.label === 'Critical' ? '#FF5252' : (h.label === 'Weak' ? '#FFA726' : (h.label === 'Healthy' ? '#C0CA33' : '#4CD964')));
    const barEl = document.getElementById('dswBar');
    const barSig = barOn + barCol;
    if (barEl.dataset.sig !== barSig) {
      barEl.dataset.sig = barSig;
      let bh = '';
      for (let k = 0; k < 18; k++) bh += '<i style="flex:1;height:22px;background:' + (k < barOn ? barCol : '#3A4150') + ';"></i>';
      barEl.innerHTML = bh;
    }
    dDrawGraph(document.getElementById('dswGraph'), sw.samples);
  } else if (directTab === 6) {
    const pc = it.pieces;
    if (!pc) {
      pane.innerHTML = '<div class="meta">The size of the file is not known yet.</div>';
      return;
    }
    let have = 0, down = 0, miss = 0, cells = '';
    for (let i = 0; i < pc.cells.length; i++) {
      const c = pc.cells.charAt(i);
      if (c === '2') have++; else if (c === '1') down++; else miss++;
      cells += '<span style="color:' + (c === '2' ? '#42A5F5' : (c === '1' ? '#4CD964' : '#6B7686')) + ';">\u25A0</span>';
    }
    const sw = function(c, t) { return '<span style="display:inline-block;width:14px;height:14px;background:' + c + ';border:1px solid #7F8FA8;vertical-align:-2px;margin-right:6px;"></span>' + t; };
    pane.innerHTML = '<div class="meta" style="color:#fff;">' + sw('#42A5F5', 'Have') + ' &nbsp;&nbsp;&nbsp; ' + sw('#4CD964', 'Downloading now') + ' &nbsp;&nbsp;&nbsp; ' + sw('#6B7686', 'Missing') + '</div>' +
      '<div style="font-size:17px;line-height:1.25;word-break:break-all;margin:10px 0;" class="dPiecesTxt">' + cells + '</div>' +
      '<div>Blocks: ' + pc.cells.length + ' (each about ' + dSize(pc.block) + ')<br>Have: ' + have + ' &nbsp; Downloading: ' + down + ' &nbsp; Missing: ' + miss + '</div>';
  } else if (directTab === 7) {
    const s = it.stats;
    const rows = [
      ['Status', it.statusLabel], ['Downloaded', dSize(it.done)], ['Total size', it.total > 0 ? dSize(it.total) : 'Unknown'],
      ['Progress', it.percent >= 0 ? it.percent + '%' : '-'], ['Connections setting', it.connLabel], ['Speed limit', dLimitText(it.speedLimit)],
      ['Active connections', String(it.active)], ['Server limit found', s.serverLimit > 0 ? 'about ' + s.serverLimit : 'none'],
      ['Download speed', dSpeed(it.speed)], ['Average speed', it.avg > 0 ? dSpeed(it.avg) : '-'],
      ['Peak speed', s.peak > 0 ? dSpeed(s.peak) : '-'], ['ETA', it.status === 'DOWNLOADING' ? dEta(it.eta) : '--'],
      ['Time active', dEta(s.activeMs / 1000)], ['Retries', String(s.retries)], ['Dropped connections', String(s.drops)],
      ['Resumes', String(s.resumes)], ['Added', dDate(it.created)]
    ];
    if (!it.groupRow && !it.zipEntry) rows.splice(6, 0, ['Checksum', it.csText]);
    if (it.status === 'COMPLETED' && it.completed > 0) rows.push(['Finished', dDate(it.completed)]);
    pane.innerHTML = rows.map(function(r) { return dRow(r[0], r[1]); }).join('') +
      '<div style="color:#4FD1C5;margin-top:14px;"><img src="' + AUTO_REFRESH_ICON + '" style="width:28px;height:28px;vertical-align:middle;margin-right:8px;">Auto-refresh: Every 1 second</div>';
  }
}

(function() {
  const cb = document.getElementById('dAddStream');
  if (cb) cb.insertAdjacentHTML('afterend', iconSvg('stream').replace('class="ico"', 'class="ico" style="width:20px;height:20px;margin:0 6px 0 2px;vertical-align:-4px;"'));
})();
setInterval(directRefresh, 1000);
directRefresh();

// Search box and filter: the direct cards follow them like the torrent cards do.
document.getElementById('torrentSearchInput').addEventListener('input', renderDirectCards);
document.getElementById('clearTorrentSearchBtn').addEventListener('click', renderDirectCards);

</script>
  <div id="statusBar"></div>
</body>
</html>
""".trimIndent()
}
