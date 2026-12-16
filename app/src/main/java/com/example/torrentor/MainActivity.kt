package com.example.torrentor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.os.Looper
import android.os.StatFs
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

class MainActivity : AppCompatActivity() {

    private lateinit var listLayout: LinearLayout
    private lateinit var speedGraphText: TextView
    // Modern replacement for the old block-character sparkline that used to
    // live inside speedGraphText - speedGraphText now just holds the small
    // colored "↓/↑ KB/s" readout above this drawn chart.
    private lateinit var speedGraphView: SpeedGraphView
    private val downloadSpeedHistory = mutableListOf<Int>()
    private val uploadSpeedHistory = mutableListOf<Int>()
    private val maxSpeedHistoryPoints = 30
    private val handler = Handler(Looper.getMainLooper())
    private val interval = 3000L

    // The torrent cards refresh every second. Most detail tabs stay at 3 s.
    private val listInterval = 1000L
    private var uiTick = 0

    // The list is rebuilt on every refresh. That must not happen while a
    // finger is on the screen, or a tap or a scroll gets lost.
    private var fingerDown = false
    private var fingerDownSince = 0L
    // How long the last touch was held and when it ended (see the torrent
    // card's tap handler: a press almost as long as a long-press must not
    // open the torrent).
    private var lastTouchHoldMs = 0L
    private var lastTouchUpAt = 0L

    // Own "hold to select" timer for the torrent cards. It runs from the
    // handler, not from the card view, so a list refresh that replaces the
    // card under the finger cannot lose the long-press.
    private var holdSelectRunnable: Runnable? = null
    private var holdSelectX = 0f
    private var holdSelectY = 0f
    private var holdSelectDone = false

    private fun cancelHoldSelect() {
        holdSelectRunnable?.let { handler.removeCallbacks(it) }
        holdSelectRunnable = null
    }

    // No refreshing while the app is not on screen.
    private var uiVisible = true
    // Feature 5: Custom Save Folder - this is now only the built-in
    // fallback default, used the first time the app ever runs (before any
    // prefs file exists) and whenever a prefs read genuinely comes back
    // empty. See getGlobalSaveFolder() / getSavedSaveFolderForHash() for
    // the real, user-editable values everywhere else in this file uses.
    private val savePath = "/storage/emulated/0/Download"

    private var selectMode = false
    private val selectedTorrents = mutableSetOf<Int>()
    private var skipMagnetSelection = false
    // Bumped whenever a magnet wait starts or the user leaves to the main screen,
    // so a wait that is still ticking from an earlier magnet can never open a
    // selection screen the user already cancelled.
    private var magnetWaitToken = 0
    // Index of a magnet that was added (paused) only to fetch its metadata
    // and has not been confirmed or cancelled yet. If the user leaves with
    // the system Back gesture instead of the Cancel button, that torrent
    // used to stay behind paused, and adding the same magnet again was
    // refused as "already added". -1 when nothing is pending.
    private var pendingMagnetIndex = -1
    // Bug fix: this and sortMode below used to only live in memory, so the
    // chosen filter/sort reset to "All"/"None" every time the app was
    // closed and reopened (a fresh Activity re-initializes these fields to
    // their declared defaults). Both are now persisted - see
    // torrentListViewPrefs() - and reloaded once in onCreate().
    private var activeFilter = "All"

    // Tracker Host panel (slides in from the left). null = All trackers.
    private val TRACKERLESS_KEY = "\u0001trackerless"
    private val TRACKER_ERROR_KEY = "\u0001error"
    private val TRACKER_WARNING_KEY = "\u0001warning"
    private var trackerFilter: String? = null
    private val trackerInfo = java.util.concurrent.ConcurrentHashMap<Int, TrackerInfo>()
    private var trackerInfoStamp = 0L
    private var trackerInfoCount = -1
    private val trackerRefreshing = java.util.concurrent.atomic.AtomicBoolean(false)
    private var trackerDrawerOpen = false
    private var trackerDrawerClose: (() -> Unit)? = null
    private var trackerDrawerRebuild: (() -> Unit)? = null
    private var hamburgerView: TextView? = null
    private var trackerRingView: TextView? = null

    // Press feedback for the Tracker Hosts button (three lines, TH ring and
    // label all open the same panel): everything lights up while pressed.
    private fun highlightTrackerButton(on: Boolean) {
        val amber = Color.parseColor("#FFB300")
        // While pressed, everything that changes turns white.
        hamburgerView?.setTextColor(
            if (on) Color.WHITE
            else if (trackerFilter != null) Color.parseColor("#4FD1C5") else Color.WHITE
        )
        trackerRingView?.let { ring ->
            val c = if (on) Color.WHITE else amber
            ring.setTextColor(c)
            (ring.background as? android.graphics.drawable.GradientDrawable)?.let {
                it.setStroke((2 * resources.displayMetrics.density).toInt(), c)
                it.setColor(if (on) Color.parseColor("#66FFFFFF") else Color.TRANSPARENT)
            }
        }
    }

    private val trackerTouch = android.view.View.OnTouchListener { _, ev ->
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> highlightTrackerButton(true)
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL ->
                hamburgerView?.postDelayed({ highlightTrackerButton(false) }, 350L)
        }
        false
    }
    private var searchQuery = ""

    // Bug fix: the phone's own Back button (hardware key or gesture) used
    // to just close the app on every screen, because nothing in this
    // Activity ever handled it - only the in-app "Back" buttons called
    // showMainScreen(). This flag tracks whether the torrent list (the
    // screen showMainScreen() builds) is what's currently on screen. It's
    // flipped to false by the setContentView() override below every time
    // any other screen is shown, then flipped back to true by
    // showMainScreen() itself right after its own setContentView() call.
    private var isOnMainScreen = false

    // What the phone's Back button does on a screen that sits one level
    // below another in-app screen (the RSS feed screen goes back to the
    // feed list). A screen sets nextScreenBackAction just before it calls
    // setContentView; the shared setContentView hook then makes it the
    // active one, and any other screen clears it. Null means Back goes to
    // the main screen as before.
    private var screenBackAction: (() -> Unit)? = null
    private var nextScreenBackAction: (() -> Unit)? = null

    // Which field the visible torrent list is ordered by. This only
    // changes display order; it never changes the native list index used
    // for Pause/Resume/Remove actions, since those are resolved from the
    // original (unsorted) position captured before sorting.
    private var sortMode = "None"

    private val TORRENT_SORT_MODES = arrayOf(
        "None",
        TorrentQueue.SORT_MODE,
        "Name (A-Z)",
        "Name (Z-A)",
        "Size (Largest First)",
        "Size (Smallest First)",
        "Date Added (Newest First)",
        "Date Added (Oldest First)",
        "Progress (Highest First)",
        "Progress (Lowest First)",
        "Status (A-Z)",
        "Status (Z-A)"
    )

    // Online Search remembers what you typed, the results found, and the
    // sort/filter choice, so leaving the screen (e.g. to Provider Settings)
    // and coming back doesn't lose them. Cleared only when you search again.
    private var onlineSearchQueryText = ""
    private var onlineSearchResults: List<TorrentSearchResult> = emptyList()
    private var onlineSearchHandle: OnlineSearchManager.SearchHandle? = null
    private var onlineSearchStatus = "Enter a search and tap Search."

    private var currentDetailsTab = ""
    private var currentDetailsTorrentIndex = -1
    private var currentDetailsContentText: TextView? = null
    private var currentDetailsPieceBox: LinearLayout? = null
    private var currentDetailsPieceBar: PieceBarView? = null
    private var currentDetailsAvailBar: AvailabilityBarView? = null
    private var currentDetailsAvailLabel: TextView? = null
    private var currentDetailsProgressLabel: TextView? = null
    private var currentDetailsFileListLayout: LinearLayout? = null
    // Pinned Select All / Select None / Apply bar of the Files tab (bottom of the screen).
    private var currentDetailsFilesBar: LinearLayout? = null
    private var currentDetailsFilesTopBar: LinearLayout? = null

    // Files tab state. The tick boxes the user has changed but not applied yet
    // live here so the 3-second refresh can never wipe them.
    private var filesBuiltForIndex = -1
    private var filesPendingSelection: MutableSet<Int>? = null
    private var currentDetailsActionsLayout: LinearLayout? = null
    private val filesProgressViews = mutableMapOf<Int, Pair<TextView, ProgressBar>>()
    private val filesPercentLabels = mutableMapOf<Int, TextView>()

    // Feature: per-file download speed + ETA. libtorrent only reports one
    // combined download rate for the whole torrent (used for the
    // torrent-level ETA on the General tab), never a separate rate per
    // file, so each file's own rate is estimated here instead - from how
    // many bytes it gained between one refresh tick and the next
    // (updateActiveDetailsTab() ticks every 3 seconds - see its comment).
    // Keyed by file index; cleared alongside filesProgressViews so stale
    // numbers from a previously viewed torrent are never mixed in.
    private val filesPrevProgressSnapshot = mutableMapOf<Int, Pair<Long, Long>>()

    private var networkFeaturesRefreshRunnable: Runnable? = null
    private var isNetworkFeaturesScreenActive = false

    private var connectionRefreshRunnable: Runnable? = null
    private var isConnectionScreenActive = false

    private var storageRefreshRunnable: Runnable? = null
    private var isStorageScreenActive = false

    private var globalStatsRefreshRunnable: Runnable? = null
    private var isGlobalStatsScreenActive = false

    // RSS screen and Execution Log screen refresh loops.
    private var rssUiRefreshRunnable: Runnable? = null
    private var isRssScreenActive = false

    private var logUiRefreshRunnable: Runnable? = null
    private var isLogScreenActive = false

    // Black and AMOLED only: the top bar is the Web UI's near-black, the
    // status bar above it matches, and the title gets the Web UI's
    // teal-to-purple gradient. Every other theme is unchanged.
    private var defaultStatusBarColor: Int? = null

    private fun isBlackFamilyTheme(): Boolean {
        val theme = getSharedPreferences("prefs", MODE_PRIVATE)
            .getString("theme_color", "blue")
        return theme == "black" || theme == "amoled"
    }

    private fun applyStatusBarForTheme() {
        try {
            if (defaultStatusBarColor == null) {
                defaultStatusBarColor = window.statusBarColor
            }
            // Black family: the Web UI's near-black. Every other theme: plain
            // black instead of Android's default teal strip.
            window.statusBarColor = if (isBlackFamilyTheme()) {
                Color.parseColor("#0D1016")
            } else {
                Color.BLACK
            }
        } catch (_: Throwable) {
        }
    }

    private fun bgColor(): Int {
        val theme = getSharedPreferences("prefs", MODE_PRIVATE)
            .getString("theme_color", "blue")

        return when (theme) {
            "red" -> Color.parseColor("#3A0D0D")
            "orange" -> Color.parseColor("#3B1F00")
            "black" -> Color.parseColor("#1A1A1A")
            "purple" -> Color.parseColor("#2E0854")
            "green" -> Color.parseColor("#0B3D0B")
            "amoled" -> Color.parseColor("#000000")
            "rose" -> Color.parseColor("#3D0A1E")
            "ash" -> Color.parseColor("#2A2A28")
            "darkblue" -> Color.parseColor("#081028")
            "deepblue" -> Color.parseColor("#0A2558")
            else -> Color.parseColor("#0D47A1")
        }
    }

    private fun cardColor(): Int {
        val theme = getSharedPreferences("prefs", MODE_PRIVATE)
            .getString("theme_color", "blue")

        return when (theme) {
            "red" -> Color.parseColor("#7B1E1E")
            "orange" -> Color.parseColor("#FF8C00")
            "black" -> Color.parseColor("#333333")
            "purple" -> Color.parseColor("#7B1FA2")
            "green" -> Color.parseColor("#2E7D32")
            "amoled" -> Color.parseColor("#121212")
            "rose" -> Color.parseColor("#C2185B")
            "ash" -> Color.parseColor("#6E6E66")
            "darkblue" -> Color.parseColor("#16305C")
            "deepblue" -> Color.parseColor("#1553A6")
            else -> Color.parseColor("#42A5F5")
        }
    }

    // Feature: modern look, Flud-style rounded elevated cards - a plain
    // flat setBackgroundColor(cardColor()) rectangle replaced with this
    // rounded drawable everywhere the app lists cards (torrents, search
    // results, RSS feed items), while still honoring the user's chosen
    // card color theme from cardColor() above.
    private fun roundedCardBackground(): android.graphics.drawable.GradientDrawable {
        // Every card (torrents, search results, RSS feeds...) gets a thin
        // outline in a lighter shade of the theme's card color.
        return android.graphics.drawable.GradientDrawable().apply {
            setColor(cardColor())
            cornerRadius = 22f
            setStroke(
                (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
                outlineColor()
            )
        }
    }

    // A background that changes colour while it is pressed: a light wash
    // (dark wash on a light theme) that spreads from the finger. content is
    // the normal background, or null for a row that has none.
    private fun withPressFeedback(
        content: android.graphics.drawable.Drawable?,
        radiusPx: Float,
        onDarkSurface: Boolean = false
    ): android.graphics.drawable.Drawable {
        val mask = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radiusPx
        }

        val lightTheme = !onDarkSurface &&
                androidx.core.graphics.ColorUtils.calculateLuminance(cardColor()) > 0.5
        val wash = if (lightTheme) Color.argb(70, 0, 0, 0) else Color.argb(95, 255, 255, 255)

        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(wash),
            content,
            mask
        )
    }

    private fun torrentCardBackground(): android.graphics.drawable.GradientDrawable {
        return roundedCardBackground()
    }

    // Pressed flash for the icon-style TextViews on the blue top bars (back
    // arrows, the selection bar items): a light overlay shows while pressed.
    private fun applyBarPressFlash(view: android.view.View) {
        val pressed = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 24f
            setColor(Color.argb(110, 255, 255, 255))
        }
        val normal = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        view.background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    // Every theme: buttons are filled with the theme's card color and have
    // a thin lighter outline (the Deep Blue look), instead of the default
    // faint teal tint. Used for the main screen's buttons, the buttons inside
    // each torrent card, the details tabs and the buttons on every screen.
    private fun isDeepBlueTheme(): Boolean {
        return getSharedPreferences("prefs", MODE_PRIVATE)
            .getString("theme_color", "blue") == "deepblue"
    }

    // Outline and pressed colors for the current theme. Deep Blue keeps its
    // hand-picked blues; the other themes use a lighter shade of their own
    // card color, so every theme gets the same outlined look.
    private fun outlineColor(): Int {
        return if (isDeepBlueTheme()) {
            Color.parseColor("#3F7FD8")
        } else {
            androidx.core.graphics.ColorUtils.blendARGB(cardColor(), Color.WHITE, 0.40f)
        }
    }

    // Alternating background of the file rows (Torrent details > Files): two
    // shades of the chosen theme colour, so they match every theme.
    private fun fileRowStripeColor(even: Boolean): Int {
        if (isDeepBlueTheme() || cardColor() == Color.parseColor("#42A5F5")) {
            return Color.parseColor(if (even) "#143E80" else "#10326C")
        }
        val f = if (even) 0.71f else 0.63f
        return androidx.core.graphics.ColorUtils.blendARGB(Color.BLACK, cardColor(), f)
    }

    private fun pressedFillColor(): Int {
        return if (isDeepBlueTheme()) {
            Color.parseColor("#2E74D6")
        } else {
            androidx.core.graphics.ColorUtils.blendARGB(cardColor(), Color.WHITE, 0.25f)
        }
    }

    private fun pressedOutlineColor(): Int {
        return if (isDeepBlueTheme()) {
            Color.parseColor("#7FB2F0")
        } else {
            androidx.core.graphics.ColorUtils.blendARGB(cardColor(), Color.WHITE, 0.65f)
        }
    }

    private fun deepBlueButtons(onCard: Boolean, vararg buttons: Button) {
        val density = resources.displayMetrics.density
        val strokeWidth = (1f * density).toInt().coerceAtLeast(1)
        val outline = outlineColor()

        // The teal button text is unreadable on bright cards (orange, light
        // blue, rose...), so those themes get white text instead.
        val teal = Color.parseColor("#4FD1C5")
        val whiteText = androidx.core.graphics.ColorUtils.calculateContrast(teal, cardColor()) < 3.0

        for (button in buttons) {
            val normal = android.graphics.drawable.GradientDrawable().apply {
                setColor(cardColor())
                cornerRadius = 8f * density
                setStroke(strokeWidth, outline)
            }

            // Lighter blue while the finger is down, so every press is
            // visibly acknowledged (Pause, Resume, Force Recheck...).
            val pressed = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#4FC3F7"))
                cornerRadius = 8f * density
                setStroke((2f * density).toInt().coerceAtLeast(1), Color.WHITE)
            }

            val states = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressed)
                addState(intArrayOf(), normal)
            }

            // Buttons that show an on/off state with their own text colour
            // (Network Features) keep it; the restyle must not reset it.
            if (whiteText && button.tag != "keep_text_color") {
                button.setTextColor(Color.WHITE)
            }

            // The Stream button's text is lime green, like its icon, when
            // that is readable on this theme's card colour.
            if (button.text?.toString()?.trim() == "Stream") {
                val lime = Color.parseColor("#8BC34A")
                if (androidx.core.graphics.ColorUtils.calculateContrast(lime, cardColor()) >= 3.0) {
                    button.setTextColor(lime)
                }
            }

            // Dark text on the bright pressed fill, whatever the normal colour.
            button.setTextColor(pressDarkText(button.currentTextColor))

            button.background = DeepBlueRipple(
                android.content.res.ColorStateList.valueOf(Color.parseColor("#664FD1C5")),
                states
            )
        }
    }

    // Every theme: every plain button on every screen (Settings, Web UI,
    // RSS, Notifications, Online Search, Execution Log...) gets the same
    // look as the main-screen buttons. Buttons are built in code and
    // rebuilt often, so this runs after each layout pass and only touches
    // buttons that still have the default look. Check boxes, radio buttons
    // and anything with its own custom color are left alone.
    // The text colour a plain button ends up with after the theme restyle:
    // white on themes where the teal text would be hard to read, otherwise
    // the normal button text colour.
    private fun normalButtonTextColors(): android.content.res.ColorStateList {
        val teal = Color.parseColor("#4FD1C5")
        val whiteText = androidx.core.graphics.ColorUtils.calculateContrast(teal, cardColor()) < 3.0
        return if (whiteText) {
            android.content.res.ColorStateList.valueOf(Color.WHITE)
        } else {
            Button(this).textColors
        }
    }

    private fun restyleDeepBlueTree(view: android.view.View) {
        if (view is Button && view !is CompoundButton) {
            val bg = view.background
            if (bg !is DeepBlueRipple && bg is android.graphics.drawable.RippleDrawable) {
                deepBlueButtons(true, view)
            }
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                restyleDeepBlueTree(view.getChildAt(i))
            }
        }
    }

    private fun installDeepBlueButtonWatcher() {
        window.decorView.viewTreeObserver.addOnGlobalLayoutListener {
            restyleDeepBlueTree(window.decorView)
            addMissingButtonIcons(window.decorView)
        }
    }

    // Colored icon for buttons that were built without one (Refresh, Apply,
    // Save, Enable/Disable DHT, Copy Address...), picked from the button's
    // text. Buttons that already have an icon, and ones whose text changes
    // meaning (Add/Added, Turn On/Off), are left alone.
    private fun iconNameForButtonText(text: String): String? {
        return when {
            text == "Refresh" -> "refresh"
            text == "Select All" -> "selectall"
            text == "Select None" -> "selectnone"
            text.startsWith("Apply") -> "check"
            text == "Save" || text == "Create Backup" -> "save"
            text == "Restore from Backup" -> "recheck"
            text == "Cancel" || text == "Clear Search" -> "selectnone"
            text == "Add all" || text == "Add Custom Provider" -> "plus"
            text.startsWith("Download All") || text == "Download Selected" -> "download"
            text.startsWith("Auto-download") -> "download"
            text == "Enable DHT" || text == "Enable PEX" || text == "Enable LSD" -> "check"
            text == "Disable DHT" || text == "Disable PEX" || text == "Disable LSD" -> "selectnone"
            text == "Copy Address" || text == "Copy Tailscale Address" -> "copy"
            text == "Change Default Folder" -> "edit"
            text == "Create Folder Here" -> "foldernew"
            text == "Open destination folder" -> "folder"
            text == "Choose file manager" -> "list"
            text == "Stream" -> "stream"
            text == "Open" -> "openapp"
            text == "Open Site" -> "connection"
            text == "History" -> "clock"
            text == "Remove Feed" -> "trashred"
            text == "Test" -> "speed"
            text == ".. (Up)" -> "back"
            else -> null
        }
    }

    private fun addMissingButtonIcons(view: android.view.View) {
        if (view is Button && view !is CompoundButton) {
            if (view.compoundDrawablesRelative[0] == null && view.compoundDrawables[0] == null) {
                val name = iconNameForButtonText(view.text?.toString() ?: "")

                if (name != null) {
                    TabIcons.apply(view, name, 18, 6)
                }
            }
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                addMissingButtonIcons(view.getChildAt(i))
            }
        }
    }

    private fun applyDeepBlueButtons(root: LinearLayout) {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)

            if (child is Button) {
                deepBlueButtons(false, child)
            } else if (child is LinearLayout && child.tag == "theme_row") {
                for (j in 0 until child.childCount) {
                    (child.getChildAt(j) as? Button)?.let { deepBlueButtons(false, it) }
                }
            } else if (child is HorizontalScrollView) {
                val row = child.getChildAt(0) as? LinearLayout ?: continue

                for (j in 0 until row.childCount) {
                    (row.getChildAt(j) as? Button)?.let { deepBlueButtons(false, it) }
                }
            }
        }
    }

    private fun currentThemeName(): String {
        val theme = getSharedPreferences("prefs", MODE_PRIVATE)
            .getString("theme_color", "blue")

        return when (theme) {
            "red" -> "Red"
            "orange" -> "Orange"
            "black" -> "Black"
            "purple" -> "Purple"
            "green" -> "Green"
            "amoled" -> "AMOLED"
            "rose" -> "Rose"
            "ash" -> "Ash"
            "darkblue" -> "Dark Blue"
            "deepblue" -> "Deep Blue"
            else -> "Light Blue"
        }
    }

    private val themeOrder = listOf(
        "blue", "red", "orange", "black", "purple", "green",
        "rose", "amoled", "ash", "darkblue", "deepblue"
    )

    // step = +1 goes to the next theme, -1 to the previous one; both wrap.
    // A pick-one list where the current choice is highlighted in teal, a row
    // lights up while it is pressed, and the tapped row shows its colour for a
    // moment before the dialog closes.
    private fun showHighlightChoiceDialog(
        title: String,
        options: Array<String>,
        current: String,
        showCircles: Boolean = true,
        onPick: (Int) -> Unit
    ) {
        val teal = Color.parseColor("#4FD1C5")
        var selected = options.indexOf(current)
        val density = resources.displayMetrics.density

        val adapter = object : ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1, options
        ) {
            override fun getView(
                position: Int,
                convertView: android.view.View?,
                parent: android.view.ViewGroup
            ): android.view.View {
                val isSelected = position == selected
                val tv: TextView
                if (showCircles) {
                    val radio = RadioButton(this@MainActivity)
                    // The list handles the tap; the circle only shows the state.
                    radio.isClickable = false
                    radio.isFocusable = false
                    radio.isChecked = isSelected
                    radio.buttonTintList = android.content.res.ColorStateList(
                        arrayOf(
                            intArrayOf(android.R.attr.state_checked),
                            intArrayOf()
                        ),
                        intArrayOf(teal, Color.parseColor("#CBC3D8"))
                    )
                    tv = radio
                    tv.setPadding((20 * density).toInt(), (14 * density).toInt(),
                        (24 * density).toInt(), (14 * density).toInt())
                } else {
                    tv = TextView(this@MainActivity)
                    tv.setPadding((24 * density).toInt(), (16 * density).toInt(),
                        (24 * density).toInt(), (16 * density).toInt())
                }
                tv.text = options[position]
                tv.textSize = 18f
                tv.setTextColor(if (isSelected) teal else Color.WHITE)
                if (isSelected) tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
                tv.background = android.graphics.drawable.StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        android.graphics.drawable.ColorDrawable(Color.parseColor("#664FD1C5"))
                    )
                    addState(
                        intArrayOf(),
                        android.graphics.drawable.ColorDrawable(
                            if (isSelected) Color.parseColor("#334FD1C5") else Color.TRANSPARENT
                        )
                    )
                }
                return tv
            }
        }

        val dialog = IconDialogBuilder(this)
            .setTitle(title)
            .setAdapter(adapter, null)
            .create()

        dialog.listView.setOnItemClickListener { _, _, which, _ ->
            selected = which
            adapter.notifyDataSetChanged()
            dialog.listView.postDelayed({
                dialog.dismiss()
                onPick(which)
            }, 60L)
        }
        // A thin black line between the options, edge to edge.
        dialog.listView.divider = android.graphics.drawable.ColorDrawable(Color.BLACK)
        dialog.listView.dividerHeight = maxOf(1, (2 * density).toInt())
        dialog.show()
    }

    private fun switchTheme(step: Int = 1) {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val current = prefs.getString("theme_color", "blue")

        val index = themeOrder.indexOf(current).let { if (it < 0) 0 else it }
        val next = themeOrder[(index + step + themeOrder.size) % themeOrder.size]

        prefs.edit()
            .putString("theme_color", next)
            .apply()

        // Only the colours change, so skip asking the engine for the status
        // again; the list is redrawn from the last status instead.
        reuseStatusOnce = true
        showMainScreen()
    }

    private var lastStatusText: String? = null
    private var cachedVersionName: String? = null
    private var reuseStatusOnce = false

    // Backup & Restore (v2.08)
    private var backupStatusView: TextView? = null

    // Where the main list was scrolled to, so coming back from a torrent's
    // details (or after Sort / Filter rebuilds the screen) lands in the same
    // place instead of at the top.
    private var mainScrollView: ScrollView? = null
    private var savedMainScrollY = 0

    // After choosing a Filter or Sort the list is rebuilt; instead of
    // restoring the old scroll position (which can leave the results off
    // the bottom of the screen) the page scrolls so the "Filter: ..." row
    // is at the top, with the matching torrents right beneath it.
    private var scrollToFilterNext = false

    // Pressing a filter button changes the list height. A short list (for
    // example "No torrents in Stalled") makes the page scroll up on its own,
    // and the old position was lost when the list got long again. These two
    // remember where the page was before it was squeezed, so it goes back
    // there: filterWantedScrollY is that position, filterClampedScrollY is
    // where the page actually ended up. If the page is still at the clamped
    // spot at the next press, the user has not scrolled since, so the
    // wanted position is still the right one.
    private var filterWantedScrollY = 0
    private var filterClampedScrollY = -1
    private var filterTitleView: TextView? = null

    private fun rememberMainScroll() {
        if (isOnMainScreen) {
            mainScrollView?.let { savedMainScrollY = it.scrollY }
        }
    }

    // Small "Refreshed" note after pressing Refresh, so the press visibly
    // does something (same look as the Web UI's note). Drawn over the whole
    // window near the bottom and hidden again after about 1.5 seconds.
    private var refreshNoteView: TextView? = null
    private val refreshNoteHide = Runnable {
        refreshNoteView?.visibility = android.view.View.GONE
    }

    private fun showRefreshNote() {
        val decor = window.decorView as? android.widget.FrameLayout ?: return
        val d = resources.displayMetrics.density
        var v = refreshNoteView
        if (v == null || v.parent == null) {
            v = TextView(this).apply {
                text = "Refreshed"
                textSize = 17f
                setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
                setPadding((22 * d).toInt(), (12 * d).toInt(), (22 * d).toInt(), (12 * d).toInt())
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#0D47A1"))
                    setStroke((5 * d).toInt(), Color.BLACK)
                    cornerRadius = 0f
                }
                elevation = 40 * d
            }
            decor.addView(
                v,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
                ).apply { bottomMargin = (96 * d).toInt() }
            )
            refreshNoteView = v
        }
        v.visibility = android.view.View.VISIBLE
        handler.removeCallbacks(refreshNoteHide)
        handler.postDelayed(refreshNoteHide, 1600L)
    }

    // Sticky action bar shown at the top of the main screen while
    // torrents are being selected (long-press a torrent to start).
    private var selectionBar: LinearLayout? = null
    private var mainTitleBar: android.view.View? = null
    private var selectionCountView: TextView? = null

    // The Direct download list on the main screen; it has its own selection mode (long-press a Direct card).
    private var directSelection: DirectDownloadUi.DirectListView? = null

    private fun updateSelectionBar() {
        selectionBar?.visibility = if (selectMode) android.view.View.VISIBLE else android.view.View.GONE
        // The title bar and the selection bar share the same spot: the
        // selection bar replaces the title while selecting.
        mainTitleBar?.visibility = if (selectMode) android.view.View.GONE else android.view.View.VISIBLE
        selectionCountView?.text = "${selectedTorrents.size + (directSelection?.selectedCount() ?: 0)}"
        directSelection?.refreshSelectionUi()
    }

    // A long-press on a Direct card starts the same selection mode that torrents use.
    private fun startSelectionOnly() {
        selectMode = true
        selectedTorrents.clear()
        updateSelectionBar()
        updateTorrentList()
    }

    // After an action on ticked Direct cards: leave selection mode unless torrents are still ticked.
    private fun finishDirectSelection() {
        if (selectedTorrents.isEmpty()) {
            selectMode = false
            showMainScreen()
        } else {
            updateSelectionBar()
        }
    }

    private val createBackupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) runBackupTo(uri)
        }

    private val openBackupLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) previewAndRestore(uri)
        }

    private val pickTorrent =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) {
                Toast.makeText(this, "No file selected", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }

            try {
                val filePath = copyTorrentToFiles(uri.toString())
                showTorrentFileSelection(filePath)
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, "Could not read torrent file", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Direct (HTTP/HTTPS) download engine: separate from libtorrent. This
        // loads the saved direct downloads and resumes them if that is switched on.
        try {
            DirectDownloadManager.init(applicationContext)
        } catch (e: Throwable) {
            // A problem here must never stop the torrent screen from opening.
        }

        // Folders for direct downloads are picked with the app's own folder browser.
        DirectDownloadUi.folderPicker = { start, onPicked -> showFolderPickerDialog(start, onPicked) }
        DirectDownloadUi.folderWarm = { p -> warmFolderList(p) }

        // The direct download screens use the app's theme colours.
        DirectDownloadUi.themeProvider = {
            DirectDownloadUi.DirectTheme(
                bgColor(),
                cardColor(),
                outlineColor(),
                getSharedPreferences("prefs", MODE_PRIVATE).getString("theme_color", "blue") in setOf(
                    "red", "black", "purple", "green", "amoled", "rose", "ash", "darkblue", "deepblue"
                )
            )
        }

        // Selection mode survives Android closing this screen in the
        // background (switching to other apps for a while): put the ticked
        // torrents back before the main screen is built.
        if (savedInstanceState != null && savedInstanceState.getBoolean("select_mode", false)) {
            selectMode = true
            savedInstanceState.getIntArray("selected_torrents")?.forEach { selectedTorrents.add(it) }
        }

        installDeepBlueButtonWatcher()
        warmUpFolderOpening()

        try {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                .addPrimaryClipChangedListener(clipboardChangeListener)
        } catch (_: Throwable) {
        }

        AppLog.init(applicationContext)
        AppLog.info("TorrentOr opened")

        // Quiet once-a-day check for a newer GitHub release. Opened from the
        // "update available" notification: show the dialog right away.
        val fromUpdateNotification = intent?.getBooleanExtra("check_update", false) == true
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
            { UpdateChecker.check(this, fromUpdateNotification) },
            if (fromUpdateNotification) 800L else 4000L
        )

        // First start after an update: show what changed (once per version).
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
            { UpdateChecker.showIfJustUpdated(this) },
            3000L
        )

        // HTTPS tracker certificates (must be ready before the session starts).
        CaBundle.prepare(applicationContext)

        // Bug fix: restore the torrent list's Filter and Sort choices from
        // last time, instead of leaving them at the "All"/"None" defaults
        // the fields above are declared with (see torrentListViewPrefs()).
        val listViewPrefs = torrentListViewPrefs()
        activeFilter = listViewPrefs.getString("filter", "All") ?: "All"
        trackerFilter = listViewPrefs.getString("tracker_filter", null)
        sortMode = listViewPrefs.getString("sort", "None") ?: "None"

        // Start TorrentService every time the app opens.
        // This reloads saved torrents if Android killed the native session/service.
        val serviceIntent = Intent(this, TorrentService::class.java)
        startTorrentService(serviceIntent)

        // Bug fix: route the phone's own Back button (hardware key or
        // gesture) the same way every in-app "Back" button already
        // goes - to the main torrent list - instead of letting it fall
        // through to the default behavior of closing the app. On the
        // main screen itself, Back keeps its normal behavior (exit).
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val openPeriodList = periodList
                if (openPeriodList != null && openPeriodList.visibility == android.view.View.VISIBLE) {
                    // Back closes the open Period list first.
                    openPeriodList.visibility = android.view.View.GONE
                } else if (isOnMainScreen && trackerDrawerOpen) {
                    trackerDrawerClose?.invoke()
                } else if (isOnMainScreen && selectMode) {
                    // Back closes selection first, like the X in the bar.
                    selectMode = false
                    selectedTorrents.clear()
                    showMainScreen()
                } else if (isOnMainScreen) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                } else if (screenBackAction != null) {
                    val back = screenBackAction
                    screenBackAction = null
                    back?.invoke()
                } else {
                    val orphan = pendingMagnetIndex
                    if (orphan > 0) {
                        skipMagnetSelection = true
                        try {
                            TorrentNative.removeTorrent(orphan, false)
                        } catch (_: Throwable) {
                        }
                    }
                    showMainScreen()
                }
            }
        })

        showMainScreen()
        startUiUpdates()

        // Bug fix: if Android kills the app process in the background
        // (low memory) while the task that originally opened a magnet/
        // torrent-file link is still in Recents, reopening the app later
        // makes Android recreate this Activity using that SAME original
        // ACTION_VIEW intent - the system never learns about the
        // setIntent() call below that cleared it the first time, because
        // that only updates this in-memory Activity instance, not the
        // system's own record of the task's launching intent. The result
        // was the file-selection/metadata screen reappearing for a
        // torrent that was already added, as if the link had just been
        // tapped again - worse on a device where the app gets killed in
        // the background more aggressively. savedInstanceState is
        // Android's own, reliable signal for exactly this situation: it
        // is null only on a genuinely fresh launch (a real tap on the
        // link, or a first-ever open), and non-null whenever this is a
        // recreation after the process died - so only act on the intent
        // in the first case.
        // Opening the app from the recent-apps list (or right after an
        // update) hands back the task's ORIGINAL launch intent - the old
        // magnet link or .torrent - flagged "launched from history". That is
        // not a new tap on a link, so it must not open the screen again.
        val fromHistory =
            (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (fromHistory) {
            Log.i("TorrentOrUI", "ignored old launch intent (opened from recent apps)")
        }
        if (savedInstanceState == null && !fromHistory) {
            handleIncomingIntent(intent)
        }

        ensureStorageAccess()
        ensureNotificationAccess()
    }

    // Bug fix (see isOnMainScreen above): every screen in this app shows
    // itself via setContentView(), so this is the one place that can tell
    // which screen just became visible without touching all ~17 call
    // sites individually. Defaults to "not main"; showMainScreen() flips
    // it back to true right after calling this.
    override fun setContentView(view: android.view.View?) {
        // Every screen except the main list and Torrent details (which
        // carry their own bar, tagged "has_bar") gets a back arrow pinned
        // at the top-left. It presses that screen's own "Back" button (so
        // each screen still goes where its Back always went) and that
        // button is hidden, so nobody has to scroll to the bottom to leave.
        rememberMainScroll()

        if (view == null || view.tag == "has_bar") {
            super.setContentView(view)
            isOnMainScreen = false
            screenBackAction = nextScreenBackAction
            nextScreenBackAction = null
            return
        }

        val backButton = findBackButton(view)
        // A real Back button is hidden (the arrow replaces it); the Cancel
        // buttons of the file-selection screens stay, the arrow just does
        // the same thing.
        if (backButton != null && backButton.tag != "back_button") {
            backButton.visibility = android.view.View.GONE
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(13, 71, 161))
            // Same size as the Torrent details bar on every screen.
            setPadding(8, 32, 8, 32)
            elevation = 12f

            addView(TextView(this@MainActivity).apply {
                text = "\u2190"
                textSize = 30f
                setTextColor(Color.WHITE)
                setPadding(28, 12, 28, 12)
                applyBarPressFlash(this)
                setOnClickListener {
                    if (backButton != null) {
                        backButton.performClick()
                    } else {
                        showMainScreen()
                    }
                }
            })

            addView(TextView(this@MainActivity).apply {
                text = "Back"
                textSize = 24f
                setTextColor(Color.WHITE)
                setPadding(12, 0, 0, 0)
            })
        }

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor())
            addView(topBar)
            addView(
                view,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
        }

        super.setContentView(wrapper)
        isOnMainScreen = false
        screenBackAction = nextScreenBackAction
        nextScreenBackAction = null
    }

    // The screen's own bottom "Back" button, if it has one.
    private fun findBackButton(view: android.view.View): Button? {
        if (view is Button) {
            val t = view.text?.toString() ?: ""
            if (t == "Back" || t.startsWith("Back to") || view.tag == "back_button") return view
        }

        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findBackButton(view.getChildAt(i))
                if (found != null) return found
            }
        }

        return null
    }

    // Number of dialogs with a text box that are open right now. While one
    // is open, tapping the notification must not switch screens (that would
    // close it and lose what was typed).
    private var inputDialogsOpen = 0

    private fun AlertDialog.Builder.showTracked(): AlertDialog {
        val dialog = create()
        inputDialogsOpen++
        dialog.setOnDismissListener {
            inputDialogsOpen = (inputDialogsOpen - 1).coerceAtLeast(0)
        }
        dialog.show()
        return dialog
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)

        // Tapping the TorrentOr notification always lands on the main
        // torrent list, even if another screen (Torrent details, settings,
        // search...) was open. If the list is already showing it is left
        // alone, so selection mode is not reset.
        if (intent.getBooleanExtra("check_update", false)) {
            intent.removeExtra("check_update")
            UpdateChecker.check(this, true)
        }

        if (intent.getBooleanExtra("open_main_screen", false)) {
            intent.removeExtra("open_main_screen")
            // Protection: if you are typing right now (the on-screen
            // keyboard is open over a text box that has text), or a dialog
            // with a text box is open, stay put so that input is not lost.
            // A text box that merely keeps the cursor (settings fields, a
            // finished search) does not count.
            val keyboardOpen = try {
                androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            } catch (_: Throwable) {
                false
            }
            val typing = keyboardOpen &&
                    (currentFocus as? EditText)?.text?.isNotBlank() == true
            if (!isOnMainScreen && !typing && inputDialogsOpen == 0) {
                showMainScreen()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        uiVisible = true
        updateTorrentList()
    }

    // The main screen's "Paste magnet link or hash" box, while that screen
    // is showing. Used to fill it from the clipboard (see below).
    private var mainMagnetInput: EditText? = null

    // Set whenever anything is copied to the clipboard (even the same text
    // again). Some phones keep the old "copied at" time when identical text
    // is copied twice, so that time alone cannot tell a new copy from an old
    // one; this flag can.
    private var clipboardChangedSinceOffer = false

    private val clipboardChangeListener = ClipboardManager.OnPrimaryClipChangedListener {
        clipboardChangedSinceOffer = true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)

        // Android only lets an app read the clipboard while it has focus,
        // so this is the moment to look - right after coming back from the
        // browser where the magnet link was copied.
        if (hasFocus) {
            fillMagnetFromClipboard()
        }
    }

    // The "Paste from Clipboard" button: always reads the clipboard right now
    // and puts a magnet link (or bare 40-character info-hash) into the box,
    // replacing whatever was there. Unlike the automatic paste it has no
    // "only once" or "box must be empty" rules.
    private fun pasteMagnetFromClipboardNow(input: EditText) {
        try {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip

            if (clip == null || clip.itemCount == 0) {
                Toast.makeText(this, "The clipboard is empty", Toast.LENGTH_SHORT).show()
                return
            }

            val raw = clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()

            val magnet = Regex("magnet:\\?[^\\s]+", RegexOption.IGNORE_CASE).find(raw)?.value
            val torrentLink = Regex(
                "https?://[^\\s]+\\.torrent(\\?[^\\s]*)?",
                RegexOption.IGNORE_CASE
            ).find(raw)?.value
            val value = when {
                magnet != null -> magnet
                Regex("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}").matches(raw) -> raw
                torrentLink != null -> torrentLink
                else -> null
            }

            if (value == null) {
                Toast.makeText(
                    this,
                    "No magnet link, hash or .torrent link found on the clipboard",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }

            // Remember this copy as already used, so the automatic paste does
            // not offer the same link again after it has been added.
            val copiedAt = if (android.os.Build.VERSION.SDK_INT >= 26) {
                clip.description.timestamp
            } else {
                0L
            }
            getSharedPreferences("clipboard_magnet", MODE_PRIVATE)
                .edit()
                .putString("last_offered", "$copiedAt|$value")
                .apply()
            clipboardChangedSinceOffer = false

            input.setText(value)
            input.setSelection(input.text.length)

            Toast.makeText(
                this,
                when {
                    magnet != null -> "Magnet link pasted"
                    torrentLink != null -> "Torrent link pasted"
                    else -> "Hash pasted"
                },
                Toast.LENGTH_SHORT
            ).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not read the clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    // Like qBittorrent / tTorrent: if the clipboard holds a magnet link (or
    // a bare 40-character info-hash) and the main magnet box is empty, put
    // it in the box. Each copy is only offered once, so clearing the box
    // does not make it come straight back - but copying the same link
    // again does fill it again.
    private fun fillMagnetFromClipboard() {
        val input = mainMagnetInput ?: return

        if (!input.isAttachedToWindow) return

        try {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip ?: return

            if (clip.itemCount == 0) return

            val raw = clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()

            if (raw.isEmpty() || raw.length > 20000) return

            val magnet = Regex("magnet:\\?[^\\s]+", RegexOption.IGNORE_CASE).find(raw)?.value
            val torrentLink = Regex(
                "https?://[^\\s]+\\.torrent(\\?[^\\s]*)?",
                RegexOption.IGNORE_CASE
            ).find(raw)?.value
            val value = when {
                magnet != null -> magnet
                Regex("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}").matches(raw) -> raw
                torrentLink != null -> torrentLink
                else -> return
            }

            // Text + the time it was copied. Copying the same link again
            // gives it a new time, so it fills again; leaving the app and
            // coming back WITHOUT copying anything new does not.
            val copiedAt = if (android.os.Build.VERSION.SDK_INT >= 26) {
                clip.description.timestamp
            } else {
                0L
            }
            val key = "$copiedAt|$value"

            val prefs = getSharedPreferences("clipboard_magnet", MODE_PRIVATE)

            // Same copy as last time AND nothing copied since: do not offer it
            // again. A fresh copy (even of identical text) sets the flag.
            if (prefs.getString("last_offered", "") == key && !clipboardChangedSinceOffer) return

            clipboardChangedSinceOffer = false
            prefs.edit().putString("last_offered", key).apply()

            // The box already has text: never overwrite it, but still say a
            // new magnet link / hash was copied and how to use it.
            if (input.text.isNotEmpty()) {
                val what = when {
                    magnet != null -> "Magnet link"
                    torrentLink != null -> "Torrent link"
                    else -> "Hash"
                }
                Toast.makeText(
                    this,
                    if (input.text.toString().trim() == value) "$what already in the box"
                    else "$what copied from clipboard. Tap Paste from Clipboard to use it",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            input.setText(value)
            input.setSelection(input.text.length)

            Toast.makeText(
                this,
                when {
                    magnet != null -> "Magnet link pasted from clipboard"
                    torrentLink != null -> "Torrent link pasted from clipboard"
                    else -> "Hash pasted from clipboard"
                },
                Toast.LENGTH_SHORT
            ).show()
        } catch (_: Throwable) {
            // Clipboard not readable right now - nothing to do.
        }
    }

    override fun onStop() {
        uiVisible = false
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("select_mode", selectMode)
        outState.putIntArray("selected_torrents", selectedTorrents.toIntArray())
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        // Period list open: swipes scroll the page normally and the list
        // stays; a plain tap outside the list only closes it.
        val openList = periodList
        if (openList != null && openList.visibility == android.view.View.VISIBLE && openList.isAttachedToWindow) {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    popupTapCandidate = true
                    popupDownX = ev.rawX
                    popupDownY = ev.rawY
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (popupTapCandidate) {
                        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                        val dx = ev.rawX - popupDownX
                        val dy = ev.rawY - popupDownY
                        if (dx * dx + dy * dy > slop * slop) popupTapCandidate = false
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (popupTapCandidate) {
                        popupTapCandidate = false
                        val loc = IntArray(2)
                        openList.getLocationOnScreen(loc)
                        val inside = ev.rawX >= loc[0] && ev.rawX <= loc[0] + openList.width &&
                            ev.rawY >= loc[1] && ev.rawY <= loc[1] + openList.height
                        if (!inside) {
                            // The page must not also react to this tap.
                            val cancel = android.view.MotionEvent.obtain(ev)
                            cancel.action = android.view.MotionEvent.ACTION_CANCEL
                            val result = super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                            openList.visibility = android.view.View.GONE
                            // Same bookkeeping as a normal finger-up below.
                            val upNow = System.currentTimeMillis()
                            cancelHoldSelect()
                            lastTouchHoldMs = upNow - fingerDownSince
                            lastTouchUpAt = upNow
                            fingerDown = false
                            return result
                        }
                    }
                }
                android.view.MotionEvent.ACTION_CANCEL -> popupTapCandidate = false
            }
        }

        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_MOVE -> {
                if (holdSelectRunnable != null) {
                    val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                    val dx = ev.rawX - holdSelectX
                    val dy = ev.rawY - holdSelectY
                    if (dx * dx + dy * dy > slop * slop) cancelHoldSelect()
                }
            }

            android.view.MotionEvent.ACTION_DOWN -> {
                fingerDown = true
                fingerDownSince = System.currentTimeMillis()
            }

            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> {
                val now = System.currentTimeMillis()
                cancelHoldSelect()
                lastTouchHoldMs = now - fingerDownSince
                lastTouchUpAt = now
                fingerDown = false
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        try {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                .removePrimaryClipChangedListener(clipboardChangeListener)
        } catch (_: Throwable) {
        }
        stopRssUiRefresh()
        stopLogUiRefresh()
        // Closing the app while a magnet is still fetching metadata / waiting
        // on the file list must not leave it behind in the engine (which keeps
        // running in its service) - it was never confirmed with Download.
        if (isFinishing && pendingMagnetIndex > 0) {
            try {
                TorrentNative.removeTorrent(pendingMagnetIndex, false)
            } catch (_: Throwable) {
            }
            pendingMagnetIndex = -1
        }
        super.onDestroy()
    }

    private var askedStorageAccess = false

    // The native engine writes downloads straight into the Download folder.
    // Without storage access every torrent stops with a "permission denied"
    // error and shows as Paused. Android 11+ needs "All files access",
    // older versions need the normal storage permission.
    private fun ensureStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (android.os.Environment.isExternalStorageManager()) return

            if (askedStorageAccess) return

            askedStorageAccess = true
            AppLog.warning("Storage access (all files) is not granted, downloads may fail")

            IconDialogBuilder(this)
                .setTitle("Allow storage access")
                .setMessage(
                    "TorrentOr saves downloads to your Download folder. " +
                            "On the next screen, turn on \"Allow access to manage all files\" " +
                            "for TorrentOr, then come back to the app."
                )
                .setCancelable(false)
                .setPositiveButton("Open settings") { _, _ ->
                    try {
                        startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Throwable) {
                        try {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            )
                        } catch (e2: Throwable) {
                        }
                    }
                }
                .setNegativeButton("Later", null)
                .show()
        } else {
            val readGranted =
                checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
            val writeGranted =
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED

            if (!readGranted || !writeGranted) {
                requestPermissions(
                    arrayOf(
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ),
                    1001
                )
            }
        }
    }

    // Android 13+ (API 33) requires this runtime permission before any
    // notification can be shown at all - without it, the "download
    // complete" alert from TorrentService is silently skipped by the
    // system. Older versions don't need it (granted automatically).
    private fun ensureNotificationAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

        if (!granted) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                1002
            )
        }
    }

    // FIX: Consume the intent immediately with setIntent() before processing it.
    // This prevents the dialog from appearing again if the activity is recreated
    // (e.g. after cancelling), because onCreate will then find a plain blank intent
    // with no ACTION_VIEW data.
    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        Log.i("TorrentOrUI", "handleIncomingIntent action=" + intent.action + " data=" + intent.data)

        // A new torrent file, magnet link or notification tap: close the
        // Streaming screen (the download carries on) so the screen that
        // opens next is not hidden behind it.
        if (intent.action == Intent.ACTION_VIEW ||
            !intent.getStringExtra("OPEN_TORRENT_HASH").isNullOrBlank() ||
            !intent.getStringExtra("OPEN_SCREEN").isNullOrBlank()
        ) {
            streamDialog?.dismiss()
        }

        // Tap on a torrent notification: open that torrent's details.
        val openHash = intent.getStringExtra("OPEN_TORRENT_HASH")

        if (!openHash.isNullOrBlank()) {
            intent.removeExtra("OPEN_TORRENT_HASH")
            setIntent(Intent(this, MainActivity::class.java))
            openTorrentDetailsByHash(openHash)
            return
        }

        // Tap on the low-disk-space notification: open the Storage Space screen.
        val openScreen = intent.getStringExtra("OPEN_SCREEN")

        if (!openScreen.isNullOrBlank()) {
            intent.removeExtra("OPEN_SCREEN")
            setIntent(Intent(this, MainActivity::class.java))

            if (openScreen == "storage") {
                stopNetworkFeaturesAutoRefresh()
                showStorageSpaceScreen()
            }
            return
        }

        if (intent.action != Intent.ACTION_VIEW) return

        val data = intent.data ?: return
        val uriText = data.toString()

        // Consume the intent before doing anything else
        setIntent(Intent(this, MainActivity::class.java))

        if (uriText.startsWith("magnet:")) {
            val hash = extractHashFromMagnetInput(uriText)

            if (isTorrentAlreadyAddedByHash(hash)) {
                showAlreadyAddedMessage(hash, uriText)
                return
            }

            showMagnetMetadataScreen(uriText)
            return
        }

        try {
            val filePath = copyTorrentToFiles(uriText)

            // Bug fix: unlike the magnet branch above, this path never
            // checked whether the .torrent file's hash was already added
            // before showing the file-selection screen. That's the real
            // reason "already added" torrents kept re-showing file
            // selection on reopen - the savedInstanceState guard in
            // onCreate() only stops a stale intent from being processed
            // again after the process was simply killed in the background,
            // but it can't tell that case apart from a genuinely fresh tap
            // on a .torrent file when Android relaunches the app after an
            // APK update (no saved instance state either way) - so it's
            // the already-added check itself that was missing here, not
            // the guard around it.
            val hash = try {
                TorrentNative.getTorrentFileHash(filePath)
            } catch (_: Throwable) {
                ""
            }

            if (isTorrentAlreadyAddedByHash(hash)) {
                showAlreadyAddedMessage(hash, filePath)
                return
            }

            showTorrentFileSelection(filePath)

            Toast.makeText(this, "Torrent file opened in TorrentOr", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Could not open torrent file", Toast.LENGTH_SHORT).show()
        }
    }


    private fun sendTorrentAction(
        action: String,
        torrentIndex: Int,
        deleteFiles: Boolean = false
    ) {
        val intent = Intent(this, TorrentService::class.java)
        intent.putExtra("ACTION", action)
        intent.putExtra("TORRENT_INDEX", torrentIndex)
        intent.putExtra("TORRENT_HASH", getSafeTorrentHashForAction(torrentIndex))
        intent.putExtra("TORRENT_MAGNET", getSafeTorrentMagnetForAction(torrentIndex))

        if (action == "REMOVE_TORRENT") {
            intent.putExtra("DELETE_FILES", deleteFiles)
        }

        startTorrentService(intent)
    }

    private fun showMainScreen() {
        magnetWaitToken++
        Log.i("TorrentOrUI", "showMainScreen")
        pendingMagnetIndex = -1
        rememberMainScroll()

        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopRssUiRefresh()
        stopLogUiRefresh()

        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // No top padding: the pinned title bar above now covers that
            // strip, so there is no dark gap between the bar and the list.
            setPadding(32, 0, 32, 32)
            setBackgroundColor(bgColor())
        }

        applyStatusBarForTheme()

        val title = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 26f
            setTextColor(Color.WHITE)
            if (isBlackFamilyTheme()) {
                val w = paint.measureText(text.toString())
                paint.shader = android.graphics.LinearGradient(
                    0f, 0f, w, 0f,
                    Color.parseColor("#4FD1C5"),
                    Color.parseColor("#B794F6"),
                    android.graphics.Shader.TileMode.CLAMP
                )
            }
        }

        // Theme numbers: where you are now, and which theme each arrow goes to.
        val themeCount = themeOrder.size
        val themeNow = themeOrder.indexOf(
            getSharedPreferences("prefs", MODE_PRIVATE).getString("theme_color", "blue")
        ).coerceAtLeast(0)
        // The theme numbers are bold white on every theme.
        val themeNumberColor = Color.WHITE

        val themePrevNumber = (themeNow - 1 + themeCount) % themeCount + 1
        val themeNextNumber = (themeNow + 1) % themeCount + 1

        val themeButton = Button(this).apply {
            val numberPart = "${themeNow + 1}/$themeCount"
            val full = "Switch Theme: ${currentThemeName()}  $numberPart"
            text = android.text.SpannableString(full).apply {
                setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    full.length - numberPart.length, full.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    android.text.style.ForegroundColorSpan(themeNumberColor),
                    full.length - numberPart.length, full.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            setOnClickListener { switchTheme(1) }
        }

        val themePrevButton = Button(this).apply {
            val full = "\u25C0 $themePrevNumber"
            text = android.text.SpannableString(full).apply {
                setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    2, full.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    android.text.style.ForegroundColorSpan(themeNumberColor),
                    2, full.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            minWidth = 0
            minimumWidth = 0
            setPadding(24, paddingTop, 24, paddingBottom)
            setOnClickListener { switchTheme(-1) }
        }

        val themeNextButton = Button(this).apply {
            val full = "$themeNextNumber \u25B6"
            text = android.text.SpannableString(full).apply {
                setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    0, themeNextNumber.toString().length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    android.text.style.ForegroundColorSpan(themeNumberColor),
                    0, themeNextNumber.toString().length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            minWidth = 0
            minimumWidth = 0
            setPadding(24, paddingTop, 24, paddingBottom)
            setOnClickListener { switchTheme(1) }
        }

        val themeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = "theme_row"
            addView(themePrevButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(themeButton, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ))
            addView(themeNextButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }

        val selectModeButton = Button(this).apply {
            text = if (selectMode) "Exit Select Mode" else "Select Torrents"
            setOnClickListener {
                selectMode = !selectMode
                selectedTorrents.clear()
                showMainScreen()
            }
        }

        // Feature: Select All / Select None, so bulk actions (Force Recheck
        // Selected, Force Reannounce Selected, and the others below) don't
        // require tapping every torrent's checkbox one at a time. "Select
        // All" only selects torrents currently visible under the active
        // filter/search, matching what updateTorrentList() itself shows.
        val selectAllButton = Button(this).apply {
            text = "Select All"
            isEnabled = selectMode

            setOnClickListener {
                if (!selectMode) return@setOnClickListener

                selectedTorrents.clear()
                selectedTorrents.addAll(getVisibleTorrentIndexes())
                updateTorrentList()
            }
        }

        val selectNoneButton = Button(this).apply {
            text = "Select None"
            isEnabled = selectMode

            setOnClickListener {
                if (!selectMode) return@setOnClickListener

                selectedTorrents.clear()
                updateTorrentList()
            }
        }

        val forceRecheckSelected = Button(this).apply {
            text = "Force Recheck Selected"
            isEnabled = selectMode

            setOnClickListener {
                if (selectedTorrents.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No torrents selected", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                for (index in selectedTorrents.sorted()) {
                    TorrentNative.forceRecheck(index)
                }

                Toast.makeText(
                    this@MainActivity,
                    "Force recheck started for ${selectedTorrents.size} torrent(s)",
                    Toast.LENGTH_SHORT
                ).show()

                selectedTorrents.clear()
                selectMode = false
                showMainScreen()
            }

        }

        val forceReannounceSelected = Button(this).apply {
            text = "Force Reannounce Selected"
            isEnabled = selectMode

            setOnClickListener {
                if (selectedTorrents.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No torrents selected", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                for (index in selectedTorrents.sorted()) {
                    TorrentNative.forceReannounce(index)
                }

                Toast.makeText(
                    this@MainActivity,
                    "Reannounce sent for ${selectedTorrents.size} torrent(s)",
                    Toast.LENGTH_SHORT
                ).show()

                selectedTorrents.clear()
                selectMode = false
                showMainScreen()
            }
        }

        val pauseSelected = Button(this).apply {
            text = "Pause Selected"
            isEnabled = selectMode

            setOnClickListener {
                if (selectedTorrents.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No torrents selected", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                for (index in selectedTorrents.sorted()) {
                    sendTorrentAction("PAUSE_TORRENT", index)
                }

                Toast.makeText(
                    this@MainActivity,
                    "Paused ${selectedTorrents.size} torrent(s)",
                    Toast.LENGTH_SHORT
                ).show()

                selectedTorrents.clear()
                selectMode = false
                showMainScreen()
            }
        }

        val resumeSelected = Button(this).apply {
            text = "Resume Selected"
            isEnabled = selectMode

            setOnClickListener {
                if (selectedTorrents.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No torrents selected", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                for (index in selectedTorrents.sorted()) {
                    sendTorrentAction("RESUME_TORRENT", index)
                }

                Toast.makeText(
                    this@MainActivity,
                    "Resumed ${selectedTorrents.size} torrent(s)",
                    Toast.LENGTH_SHORT
                ).show()

                selectedTorrents.clear()
                selectMode = false
                showMainScreen()
            }
        }

        val removeSelected = Button(this).apply {
            text = "Remove Selected"
            isEnabled = selectMode

            setOnClickListener {
                if (selectedTorrents.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No torrents selected", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val count = selectedTorrents.size

                IconDialogBuilder(this@MainActivity)
                    .setTitle("Remove Selected Torrents?")
                    .setMessage("Choose how you want to remove $count selected torrent(s).")
                    .setNegativeButton("Cancel", null)
                    .setNeutralButton("Remove Torrent Only") { _, _ ->
                        for (index in selectedTorrents.sortedDescending()) {
                            sendTorrentAction(
                                action = "REMOVE_TORRENT",
                                torrentIndex = index,
                                deleteFiles = false
                            )
                        }

                        Toast.makeText(
                            this@MainActivity,
                            "Removed $count torrent(s)",
                            Toast.LENGTH_SHORT
                        ).show()

                        selectedTorrents.clear()
                        selectMode = false
                        showMainScreen()
                    }
                    .setPositiveButton("Remove + Files") { _, _ ->
                        for (index in selectedTorrents.sortedDescending()) {
                            sendTorrentAction(
                                action = "REMOVE_TORRENT",
                                torrentIndex = index,
                                deleteFiles = true
                            )
                        }

                        Toast.makeText(
                            this@MainActivity,
                            "Removed $count torrent(s) and files",
                            Toast.LENGTH_SHORT
                        ).show()

                        selectedTorrents.clear()
                        selectMode = false
                        showMainScreen()
                    }
                    .show()
            }
        }

        val magnetInput = EditText(this).apply {
            hint = "Paste magnet link, hash or .torrent link"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            // Room on the right for the clear "x".
            setPadding(
                paddingLeft, paddingTop,
                (44 * resources.displayMetrics.density).toInt(), paddingBottom
            )
        }
        mainMagnetInput = magnetInput

        // Small "x" inside the box: shows only while there is text, one tap
        // empties the box and keeps the keyboard / focus ready for a new paste.
        val magnetClear = TextView(this).apply {
            text = "\u2715"
            textSize = 18f
            setTextColor(Color.rgb(0xFF, 0x17, 0x44))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            visibility = android.view.View.GONE
            contentDescription = "Clear"
            setOnClickListener {
                magnetInput.setText("")
                magnetInput.requestFocus()
            }
        }
        magnetInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                magnetClear.visibility =
                    if (s.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
            }
        })
        val magnetBox = FrameLayout(this).apply {
            addView(
                magnetInput,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            val size = (44 * resources.displayMetrics.density).toInt()
            addView(
                magnetClear,
                FrameLayout.LayoutParams(
                    size, size,
                    android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                )
            )
        }

        // Coming back to this screen from inside the app (for example after
        // Copy Hash on a torrent) gives the window no new focus event, so
        // look at the clipboard here too. Each copy is still only offered once.
        magnetInput.post { fillMagnetFromClipboard() }

        // Reads the clipboard when tapped, so it does not depend on the
        // automatic paste noticing the copy when the app regains focus.
        val pasteMagnet = Button(this).apply {
            text = "Paste from Clipboard"
            setOnClickListener { pasteMagnetFromClipboardNow(magnetInput) }
        }

        val addMagnet = Button(this).apply {
            text = "Add Magnet / Hash"
            setOnClickListener {
                var magnet = magnetInput.text.toString().trim()

                if (magnet.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Enter magnet or hash", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                // A web link to a .torrent file: download it, then continue
                // exactly like "Select Torrent File".
                if (magnet.startsWith("http://", ignoreCase = true) ||
                    magnet.startsWith("https://", ignoreCase = true)
                ) {
                    addTorrentFromLink(magnet, magnetInput)
                    return@setOnClickListener
                }

                if (!magnet.startsWith("magnet:")) {
                    magnet = TorrentNative.hashToMagnet(magnet)
                }

                val hash = extractHashFromMagnetInput(magnet)

                if (isTorrentAlreadyAddedByHash(hash)) {
                    showAlreadyAddedMessage(hash, magnet)
                    return@setOnClickListener
                }

                magnetInput.setText("")
                showMagnetMetadataScreen(magnet)
            }
        }

        val selectFile = Button(this).apply {
            text = "Select Torrent File"
            setOnClickListener { pickTorrent.launch("*/*") }
        }

        // Direct HTTP/HTTPS downloads (separate engine, see DirectDownloadManager.kt).
        val addDirectLink = Button(this).apply {
            text = "Add Direct Link"
            setOnClickListener {
                postDelayed({
                    if (!isFinishing) DirectDownloadUi.showAddDialog(this@MainActivity, getGlobalSaveFolder())
                }, 60)
            }
        }
        val directSettingsButton = Button(this).apply {
            text = "Direct Download Settings"
            setOnClickListener {
                // Let the button un-press and redraw first; building the big dialog would keep it lit.
                postDelayed({
                    if (!isFinishing) DirectDownloadUi.showSettingsDialog(this@MainActivity, getGlobalSaveFolder())
                }, 60)
            }
        }
        val directListView = DirectDownloadUi.DirectListView(
            this,
            { roundedCardBackground() },
            {
                getSharedPreferences("prefs", MODE_PRIVATE).getString("theme_color", "blue") in setOf(
                    "red", "black", "purple", "green", "amoled", "rose", "ash", "darkblue", "deepblue"
                )
            }
        )

        directListView.filterName = activeFilter
        directListView.sortName = sortMode
        directSelection = directListView
        directListView.modeProvider = { selectMode }
        directListView.onSelectionChanged = { updateSelectionBar() }
        directListView.onRequestMode = { startSelectionOnly() }
        directListView.onActionDone = { finishDirectSelection() }

        val searchBox = EditText(this).apply {
            hint = "Search torrents..."
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            setText(searchQuery)
            setSelection(text.length)

            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int
                ) {
                    // Not needed
                }

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int
                ) {
                    searchQuery = s?.toString() ?: ""
                    updateTorrentList()
                }

                override fun afterTextChanged(s: Editable?) {
                    // Not needed
                }
            })
        }

        val clearSearch = Button(this).apply {
            text = "Clear Search"
            setOnClickListener {
                searchQuery = ""
                searchBox.setText("")
                updateTorrentList()
            }
        }

        speedGraphText = TextView(this).apply {
            text = buildSpeedSummaryText()
            setTextColor(Color.WHITE)
            textSize = 14f
            // No black band: the readout is drawn on top of the graph
            // (see speedGraphFrame below), like qBittorrent's legend.
            setPadding(24, 34, 24, 0)
            setBackgroundColor(Color.TRANSPARENT)
        }

        speedGraphView = SpeedGraphView(this).apply {
            // The view paints its own rounded dark panel in onDraw(), so no
            // background/padding here - that would show as a mismatched
            // square edge behind the rounded corners. Bottom margin only,
            // to separate it from whatever comes next in the layout.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1100
            ).apply {
                setMargins(0, 0, 0, 16)
            }
            setData(downloadSpeedHistory, uploadSpeedHistory)
        }

        val pauseAll = Button(this).apply {
            text = "Pause All"
            setOnClickListener {
                val intent = Intent(this@MainActivity, TorrentService::class.java)
                intent.putExtra("ACTION", "PAUSE_ALL")
                startTorrentService(intent)
            }
        }

        val resumeAll = Button(this).apply {
            text = "Resume All"
            setOnClickListener {
                val intent = Intent(this@MainActivity, TorrentService::class.java)
                intent.putExtra("ACTION", "RESUME_ALL")
                startTorrentService(intent)
            }
        }

        val globalStatistics = Button(this).apply {
            text = "Statistics"
            setOnClickListener {
                showGlobalStatisticsScreen()
            }
        }

        val portForwardingStatus = Button(this).apply {
            text = "Port Forwarding Status"
            setOnClickListener {
                showPortForwardingStatusScreen()
            }
        }

        val networkFeatures = Button(this).apply {
            text = "Network Features"
            setOnClickListener {
                showNetworkFeaturesScreen()
            }
        }

        val connectionSettingsButton = Button(this).apply {
            text = "Connection"
            setOnClickListener {
                showConnectionSettingsScreen()
            }
        }

        val batterySettingsButton = Button(this).apply {
            text = "Battery Settings"
            setOnClickListener {
                openBatterySettings()
            }
        }

        val startOnBootButton = Button(this).apply {
            val bootPrefs = getSharedPreferences("prefs", MODE_PRIVATE)
            // Only the word On / Off and the power icon change colour: bright
            // green when On, pure red when Off, on every theme.
            // "Start on Boot:" keeps the theme's text colour.
            fun refreshLook() {
                val on = bootPrefs.getBoolean("start_on_boot", false)
                // A thin dark shadow and bold letters keep the red readable on
                // bright buttons such as Rose.
                val col = if (on) Color.rgb(0, 255, 0) else Color.rgb(255, 23, 23)
                setShadowLayer(5f, 0f, 0f, Color.parseColor("#CC000000"))
                val prefix = "Start on Boot: "
                val word = if (on) "On" else "Off"
                // Power icon (green when On, red when Off) with the green play icon
                // right next to it. Both sit in the icon slot before the text, so
                // they line up with the text exactly like the other buttons' icons.
                val sp = android.text.SpannableString(prefix + word)
                sp.setSpan(
                    android.text.style.ForegroundColorSpan(col),
                    prefix.length, sp.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sp.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    prefix.length, sp.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                text = sp
                TabIcons.applyPair(this, if (on) "poweron" else "poweroff", "playbright", 20, 5, 7)
            }
            refreshLook()
            setOnClickListener {
                val now = !bootPrefs.getBoolean("start_on_boot", false)
                bootPrefs.edit().putBoolean("start_on_boot", now).apply()
                refreshLook()
                android.widget.Toast.makeText(
                    this@MainActivity,
                    if (now) "TorrentOr will start when the phone starts" else "TorrentOr will not start with the phone",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }

        val speedLimitsButton = Button(this).apply {
            text = "Speed Limits"
            setOnClickListener {
                showSpeedLimitsScreen()
            }
        }


        val storageSpaceButton = Button(this).apply {
            text = "Storage Space"
            setOnClickListener {
                showStorageSpaceScreen()
            }
        }

        val saveFolderButton = Button(this).apply {
            text = "Save Folder"
            setOnClickListener {
                showSaveFolderScreen()
            }
        }

        val libraryButton = Button(this).apply {
            text = "Library"
            setOnClickListener {
                showLibraryScreen()
            }
        }

        val rssButton = Button(this).apply {
            text = "RSS Feeds"
            setOnClickListener {
                showRssScreen()
            }
        }

        val executionLogButton = Button(this).apply {
            text = "Execution Log"
            setOnClickListener {
                showExecutionLogScreen()
            }
        }

        val notificationSettingsButton = Button(this).apply {
            text = "Notifications"
            setOnClickListener {
                showNotificationSettingsScreen()
            }
        }

        val backupRestoreButton = Button(this).apply {
            text = "Backup & Restore"
            setOnClickListener {
                showBackupRestoreScreen()
            }
        }

        val onlineSearchButton = Button(this).apply {
            text = "Online Search"
            setOnClickListener {
                showOnlineSearchScreen()
            }
        }

        val webUiButton = Button(this).apply {
            text = "Web UI"
            setOnClickListener {
                showWebUiScreen()
            }
        }

        val filterTitle = TextView(this).apply {
            text = "Filter: $activeFilter"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 4)
        }
        filterTitleView = filterTitle

        val filterRowOne = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val filterRowTwo = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val filterButtons = LinkedHashMap<String, Button>()

        fun makeFilterButton(name: String): Button {
            return Button(this).apply {
                filterButtons[name] = this
                text = if (activeFilter == name) "[$name]" else name
                TabIcons.apply(
                    this,
                    when (name) {
                        "Downloading" -> "download"
                        "Seeding" -> "upload"
                        "Paused" -> "pause"
                        "Stalled" -> "stalled"
                        "Completed" -> "check"
                        else -> "list"
                    },
                    18,
                    6
                )
                setOnClickListener {
                    activeFilter = name
                    torrentListViewPrefs().edit().putString("filter", name).apply()
                    selectedTorrents.clear()
                    selectMode = false

                    // Only refresh what changed (button labels, the filter
                    // title and the list) instead of rebuilding the whole
                    // screen - the full rebuild flickered, most visibly when
                    // the list is empty.
                    for ((n, b) in filterButtons) {
                        b.text = if (activeFilter == n) "[$n]" else n
                    }
                    filterTitle.text = "Filter: $activeFilter"
                    directListView.filterName = activeFilter
                    directListView.sync()

                    val sv = mainScrollView
                    val wantY = if (sv == null) {
                        0
                    } else if (filterClampedScrollY >= 0 && sv.scrollY == filterClampedScrollY) {
                        filterWantedScrollY
                    } else {
                        sv.scrollY
                    }

                    updateTorrentList()

                    // The screen stays where it was, so the filter buttons
                    // do not move away from under the finger. Once the new
                    // list is laid out, go back to the remembered position
                    // (the page may have been scrolled up by a short list).
                    if (sv != null) {
                        val listener = object : android.view.View.OnLayoutChangeListener {
                            override fun onLayoutChange(
                                v: android.view.View?,
                                left: Int, top: Int, right: Int, bottom: Int,
                                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
                            ) {
                                sv.removeOnLayoutChangeListener(this)
                                sv.scrollTo(0, wantY)
                                filterWantedScrollY = wantY
                                filterClampedScrollY = sv.scrollY
                            }
                        }
                        sv.addOnLayoutChangeListener(listener)
                        // If nothing changes size there is no layout: do the
                        // same once, a moment later.
                        sv.postDelayed({
                            sv.removeOnLayoutChangeListener(listener)
                            sv.scrollTo(0, wantY)
                            filterWantedScrollY = wantY
                            filterClampedScrollY = sv.scrollY
                        }, 60)
                    }
                }
            }
        }

        filterRowOne.addView(makeFilterButton("All"))
        filterRowOne.addView(makeFilterButton("Downloading"))
        filterRowOne.addView(makeFilterButton("Seeding"))

        filterRowTwo.addView(makeFilterButton("Paused"))
        filterRowTwo.addView(makeFilterButton("Stalled"))
        filterRowTwo.addView(makeFilterButton("Completed"))

        val sortButton = Button(this).apply {
            text = "Sort: $sortMode"
            setOnClickListener {
                showHighlightChoiceDialog(
                    "Sort torrents by", TORRENT_SORT_MODES, sortMode,
                    showCircles = false
                ) { which ->
                    sortMode = TORRENT_SORT_MODES[which]
                    torrentListViewPrefs().edit().putString("sort", sortMode).apply()
                    // Stay where the screen was (showMainScreen restores the
                    // scroll position) instead of jumping to the Filter row.
                    showMainScreen()
                }
            }
        }

        listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Icons next to the button names (flat single-colour, see TabIcons.kt)
        TabIcons.apply(themeButton, "theme")
        TabIcons.apply(selectAllButton, "selectall")
        TabIcons.apply(selectNoneButton, "selectnone")
        TabIcons.apply(forceRecheckSelected, "recheck")
        TabIcons.apply(forceReannounceSelected, "reannounce")
        TabIcons.apply(pauseSelected, "pause")
        TabIcons.apply(resumeSelected, "play")
        TabIcons.apply(removeSelected, "trashred")
        TabIcons.apply(sortButton, "sort")
        TabIcons.apply(selectModeButton, "select")
        TabIcons.apply(pasteMagnet, "copy")
        TabIcons.applyBoth(addMagnet, "magnet", "hash")
        TabIcons.apply(selectFile, "addfile")
        TabIcons.apply(addDirectLink, "directlink")
        TabIcons.apply(directSettingsButton, "checklist")
        TabIcons.apply(pauseAll, "pause")
        TabIcons.apply(resumeAll, "play")
        TabIcons.apply(globalStatistics, "statistics")
        TabIcons.apply(portForwardingStatus, "portfwd")
        TabIcons.apply(networkFeatures, "network")
        TabIcons.apply(connectionSettingsButton, "connection")
        TabIcons.apply(speedLimitsButton, "speed")
        TabIcons.apply(storageSpaceButton, "storage")
        TabIcons.apply(saveFolderButton, "folder")
        // Drawn twice as large as the other icons: it holds the books, a film
        // frame and a music note, each as big as a normal icon.
        TabIcons.apply(libraryButton, "library", 44, 8)
        TabIcons.apply(rssButton, "rss")
        TabIcons.apply(executionLogButton, "log")
        TabIcons.apply(notificationSettingsButton, "comment")
        TabIcons.apply(batterySettingsButton, "battery")
        TabIcons.apply(backupRestoreButton, "save")
        TabIcons.apply(onlineSearchButton, "search")
        TabIcons.apply(webUiButton, "webui")

        root.addView(themeRow)
        root.addView(selectModeButton)
        root.addView(selectAllButton)
        root.addView(selectNoneButton)
        root.addView(forceRecheckSelected)
        root.addView(forceReannounceSelected)
        root.addView(pauseSelected)
        root.addView(resumeSelected)
        root.addView(removeSelected)
        root.addView(magnetBox)
        root.addView(pasteMagnet)
        root.addView(addMagnet)
        root.addView(selectFile)
        root.addView(addDirectLink)
        root.addView(directSettingsButton)
        root.addView(searchBox)
        root.addView(clearSearch)
        speedGraphPeriodSec = getSharedPreferences("speed_graph", MODE_PRIVATE)
            .getInt("period_sec", 60)
            .let { saved -> if (speedGraphPeriods.any { it.second == saved }) saved else 60 }
        val periodDensity = resources.displayMetrics.density
        val periodButton = TextView(this).apply {
            text = speedGraphPeriodLabel(speedGraphPeriodSec) + "  \u25BE"
            textSize = 17f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER_VERTICAL
            minHeight = (48 * periodDensity).toInt()
            setPadding((16 * periodDensity).toInt(), 0, (16 * periodDensity).toInt(), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#2D2D2D"))
                setStroke((3 * periodDensity).toInt(), Color.parseColor("#9E9E9E"))
                cornerRadius = 0f
            }
            setOnClickListener { togglePeriodList(this) }
        }
        val periodRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, (10 * periodDensity).toInt(), 0, (8 * periodDensity).toInt())
            addView(TextView(this@MainActivity).apply {
                text = "Period:"
                textSize = 17f
                setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 0, (12 * periodDensity).toInt(), 0)
            })
            addView(periodButton)
        }
        root.addView(periodRow)
        // The Period choices open right here in the page, under the button
        // (empty until opened), so they scroll with the page and are cut off
        // at the header and footer like everything else.
        val periodListBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
            // Left/right padding = the outline width, so the blue selected row
            // sits inside the black outline instead of covering it.
            setPadding((3 * periodDensity).toInt(), (4 * periodDensity).toInt(), (3 * periodDensity).toInt(), (4 * periodDensity).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#2D2D2D"))
                setStroke((3 * periodDensity).toInt(), Color.parseColor("#9E9E9E"))
                cornerRadius = 0f
            }
        }
        periodList = periodListBox
        root.addView(
            periodListBox,
            LinearLayout.LayoutParams((190 * periodDensity).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                // Pull the list up over the row's bottom padding so it touches
                // the Period button (outlines overlap) instead of floating below it.
                topMargin = -(11 * periodDensity).toInt()
                bottomMargin = (8 * periodDensity).toInt()
            }
        )
        refreshSpeedGraph()
        val speedGraphFrame = FrameLayout(this)
        // The graph keeps its own height and bottom margin; the speed text
        // floats over its top-left corner.
        speedGraphFrame.addView(speedGraphView)
        // The readout is now drawn by SpeedGraphView itself (aligned to its grid lines).
        root.addView(speedGraphFrame)
        root.addView(pauseAll)
        root.addView(resumeAll)
        root.addView(globalStatistics)
        root.addView(portForwardingStatus)
        root.addView(networkFeatures)
        root.addView(connectionSettingsButton)
        root.addView(speedLimitsButton)
        root.addView(storageSpaceButton)
        root.addView(saveFolderButton)
        root.addView(libraryButton)
        root.addView(rssButton)
        root.addView(executionLogButton)
        root.addView(notificationSettingsButton)
        root.addView(batterySettingsButton)
        root.addView(startOnBootButton)
        root.addView(backupRestoreButton)
        root.addView(onlineSearchButton)
        root.addView(webUiButton)
        root.addView(filterTitle)
        root.addView(horizontalScrollFor(filterRowOne))
        root.addView(horizontalScrollFor(filterRowTwo))
        root.addView(sortButton)
        root.addView(directListView)
        root.addView(listLayout)

        applyDeepBlueButtons(root)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        // Sticky selection bar (stays on screen while scrolling the list):
        // close, count, select all, remove, resume and a menu with the rest
        // - same actions as the Select Torrents buttons further down, plus
        // the queue position moves.
        fun barItem(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 30f
            setTextColor(Color.WHITE)
            setPadding(34, 30, 34, 30)
            applyBarPressFlash(this)
            setOnClickListener { onClick() }
        }

        val countView = TextView(this).apply {
            textSize = 30f
            setTextColor(Color.WHITE)
            setPadding(16, 0, 0, 0)
        }
        selectionCountView = countView

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(13, 71, 161))
            setPadding(12, 13, 12, 13)
            elevation = 12f

            addView(barItem("\u2715") {
                selectMode = false
                selectedTorrents.clear()
                showMainScreen()
            }.also { it.setPadding(22, 30, 22, 30) })

            // Fixed-width count (not stretched), so the icons sit further left.
            countView.minWidth = 84
            addView(
                countView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )

            // Select All / Select None use the same coloured icons as their buttons.
            fun coloredBarItem(iconName: String, onClick: () -> Unit) = barItem("\uFFFC", onClick).also { v ->
                // Narrower side padding than the plain glyph items, so the count, all
                // the icons and the three dots fit on one bar without being pushed off screen.
                v.setPadding(18, 30, 18, 30)
                val icon = TabIcons.inlineDrawable(v, iconName, 30)
                if (icon != null) {
                    val sp = android.text.SpannableString("\uFFFC")
                    sp.setSpan(
                        CenteredImageSpan(icon), 0, 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    v.text = sp
                } else {
                    v.text = when (iconName) { "selectall" -> "\u2611"; "selectnone" -> "\u2610"; "pause" -> "\u23F8"; else -> "\u25B6" }
                }
            }
            addView(coloredBarItem("selectall") { directListView.selectAll(); selectAllButton.performClick() })
            addView(coloredBarItem("selectnone") { directListView.selectNone(); selectNoneButton.performClick() })
            addView(barItem("\uFFFC") {
                val d = directListView.selectedCount() > 0
                val t = selectedTorrents.isNotEmpty()
                if (d && t) directListView.removeSelected(Runnable { removeSelected.performClick() })
                else if (d) directListView.removeSelected(null)
                else removeSelected.performClick()
            }.also { v ->
                v.setPadding(18, 30, 18, 30)
                val icon = TabIcons.inlineDrawable(v, "trashred", 30)
                if (icon != null) {
                    val sp = android.text.SpannableString("\uFFFC")
                    sp.setSpan(
                        CenteredImageSpan(icon), 0, 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    v.text = sp
                }
            })
            // A clear gap between the play icon and the three dots.
            addView(
                coloredBarItem("play") {
                    val d = directListView.selectedCount() > 0
                    if (d) directListView.resumeSelected()
                    if (!d || selectedTorrents.isNotEmpty()) resumeSelected.performClick()
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * resources.displayMetrics.density).toInt() }
            )

            addView(coloredBarItem("pause") {
                val d = directListView.selectedCount() > 0
                if (d) directListView.pauseSelected()
                if (!d || selectedTorrents.isNotEmpty()) pauseSelected.performClick()
            })
            // Flexible gap: the icons stay on the left, the three dots on the right.
            addView(android.view.View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            val menuAnchor = barItem("\u22EE") {}
            // Shift the three dots a little to the LEFT of the original spot:
            // more padding on the right pushes the dots left and widens the tap area.
            menuAnchor.setPadding(0, 30, 150, 30)
            menuAnchor.setOnClickListener {
                if (directListView.selectedCount() > 0 && selectedTorrents.isEmpty()) {
                    showIconMenu(
                        menuAnchor,
                        listOf(
                            IconMenuItem("Cancel downloads", "selectnone", true) { directListView.cancelSelected() },
                            IconMenuItem("Share link", "share", true) { directListView.shareSelectedLinks() },
                            IconMenuItem(
                                "Move...", "move", true,
                                listOf(
                                    IconMenuItem("to Top", "totop", directListView.canMove("top")) { directListView.moveSelected("top") },
                                    IconMenuItem("Up", "up", directListView.canMove("up")) { directListView.moveSelected("up") },
                                    IconMenuItem("Down", "down", directListView.canMove("down")) { directListView.moveSelected("down") },
                                    IconMenuItem("to Bottom", "tobottom", directListView.canMove("bottom")) { directListView.moveSelected("bottom") }
                                )
                            ) {}
                        )
                    )
                    return@setOnClickListener
                }
                showIconMenu(
                    menuAnchor,
                    listOf(
                        IconMenuItem("Force Recheck", "recheck", true) { forceRecheckSelected.performClick() },
                        IconMenuItem("Reannounce", "reannounce", true) { forceReannounceSelected.performClick() },
                        IconMenuItem("Share Magnet Link", "share", true) { shareSelectedMagnets() },
                        IconMenuItem("Share All Links", "share", directListView.selectedCount() > 0) { shareAllSelectedLinks(directListView.selectedLinks()) },
                        IconMenuItem("Open destination folder", "folder", true) { openSelectedDestinationFolder() },
                        // "Move..." opens a second small menu with the four moves.
                        IconMenuItem(
                            "Move...", "move", true,
                            listOf(
                                IconMenuItem("to Top", "totop", true) { moveSelectedInQueue("top") },
                                IconMenuItem("Up", "up", true) { moveSelectedInQueue("up") },
                                IconMenuItem("Down", "down", true) { moveSelectedInQueue("down") },
                                IconMenuItem("to Bottom", "tobottom", true) { moveSelectedInQueue("bottom") }
                            )
                        ) {}
                    )
                )
            }
            addView(menuAnchor)
        }
        selectionBar = bar

        // Pinned title bar in the same deep blue as the other top bars; the
        // title no longer scrolls away with the list.
        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(
                if (isBlackFamilyTheme()) Color.parseColor("#0D1016")
                else Color.rgb(13, 71, 161)
            )
            setPadding(32, 40, 96, 40)
            elevation = 12f

            // App name, with the live total speeds under it in the same
            // "[D: 0 B/s, U: 0 B/s]" style as qBittorrent's window title.
            val nameColumn = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)

                val speedView = TextView(this@MainActivity).apply {
                    textSize = 14f
                    maxLines = 1
                    gravity = android.view.Gravity.END
                    text = "[D: 0 B/s, U: 0 B/s]"
                    setTextColor(Color.WHITE)
                    setPadding(0, 4, 0, 0)
                }
                mainSpeedText = speedView

                // Free space of the download folder, right under the speeds.
                val freeView = TextView(this@MainActivity).apply {
                    textSize = 14f
                    maxLines = 1
                    gravity = android.view.Gravity.END
                    setPadding(0, 2, 0, 0)
                }
                val usedView = TextView(this@MainActivity).apply {
                    textSize = 14f
                    maxLines = 1
                    gravity = android.view.Gravity.END
                    setPadding(0, 2, 0, 0)
                }
                mainUsedPercentText = usedView
                applyFreeSpaceView(freeView)
                mainFreeSpaceText = freeView

                // Speeds on top, free space right under them, both right-aligned.
                val infoRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        speedView,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                    addView(
                        freeView,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                    addView(
                        usedView,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                }
                // Installed version, directly under the app name's first letter.
                // Read from the installed package so it always matches the build.
                val versionView = TextView(this@MainActivity).apply {
                    var v = cachedVersionName
                    if (v == null) {
                        v = try {
                            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
                        } catch (_: Throwable) {
                            ""
                        }
                        cachedVersionName = v
                    }
                    text = if (v.isBlank()) "" else "v" + v
                    textSize = 16f
                    maxLines = 1
                    includeFontPadding = false
                    setTextColor(Color.WHITE)
                    gravity = android.view.Gravity.START or android.view.Gravity.TOP
                }
                val density = resources.displayMetrics.density
                val versionHeightPx = if (versionView.text.isEmpty()) 0 else
                    versionView.paint.fontMetricsInt.let { it.descent - it.ascent }
                addView(
                    versionView,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        // Tuck it up against the bottom of the title text, and
                        // centre the "v" under the stem of the title's "T".
                        val tWidth = title.paint.measureText("T")
                        val vWidth = versionView.paint.measureText("v")
                        val shift = ((tWidth - vWidth) / 2f).toInt().coerceAtLeast(0)
                        setMargins(shift, -(4 * density).toInt(), 0, 0)
                    }
                )
                addView(
                    infoRow,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        // Lift the speed / free space / percentage block a little.
                        // (Reduced by the version line's height so the block
                        // stays exactly where it was.)
                        setMargins(
                            0,
                            -(4 * density).toInt() - versionHeightPx,
                            48,
                            0
                        )
                    }
                )
            }

            // Hamburger button: opens the Tracker Host panel (a swipe in
            // from the left edge does the same).
            addView(TextView(this@MainActivity).apply {
                text = "\u2630"
                textSize = 26f
                setTextColor(if (trackerFilter != null) Color.parseColor("#4FD1C5") else Color.WHITE)
                gravity = android.view.Gravity.CENTER
                setPadding(8, 8, 36, 8)
                setOnClickListener { trackerDrawerOpenNow() }
                setOnTouchListener(trackerTouch)
                hamburgerView = this
            })

            addView(
                nameColumn,
                LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            )

            // Three-dot menu on the right (Shutdown).
            val menuDots = TextView(this@MainActivity).apply {
                text = "\u22EE"
                textSize = 28f
                setTextColor(Color.WHITE)
                gravity = android.view.Gravity.CENTER
                // Bigger touch / lit area around the dots.
                setPadding(44, 22, 34, 22)
                // Strong colour change while pressed.
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(Color.parseColor("#4FC3F7"))
                            cornerRadius = 40f * resources.displayMetrics.density
                        }
                    )
                    addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                }
                setOnClickListener { showMainOverflowMenu(this) }
            }
            addView(menuDots)
        }
        // Amber refresh icon in the top-right corner, drawn over the bar so it
        // does not move the speed block or the three dots.
        var refreshLabelRef: TextView? = null
        val refreshIcon = TextView(this).apply {
            text = "\u21BB"
            textSize = 36f
            setTextColor(Color.parseColor("#FFB300"))
            gravity = android.view.Gravity.CENTER
            includeFontPadding = false
            setPadding(28, 0, 28, 0)
            elevation = 16f
            // Colour feedback: turns white while pressed and during the spin,
            // then goes back to amber.
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        (v as TextView).setTextColor(Color.WHITE)
                        refreshLabelRef?.setTextColor(Color.WHITE)
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> v.postDelayed({
                        (v as TextView).setTextColor(Color.parseColor("#FFB300"))
                        refreshLabelRef?.setTextColor(Color.parseColor("#FFB300"))
                    }, 600L)
                }
                false
            }
            setOnClickListener {
                animate().rotationBy(360f).setDuration(600L).start()
                trackerInfoStamp = 0L
                reuseStatusOnce = false
                updateTorrentList()
                showRefreshNote()
            }
        }
        // "Refresh" text right next to the icon (tapping it refreshes too).
        val refreshLabel = TextView(this).apply {
            text = "Refresh"
            textSize = 13f
            setTextColor(Color.parseColor("#FFB300"))
            maxLines = 1
            includeFontPadding = false
            gravity = android.view.Gravity.CENTER_VERTICAL
            elevation = 16f
            // Same colour feedback as the icon: white while pressed and during
            // the spin, then back to amber (the icon turns white with it).
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        (v as TextView).setTextColor(Color.WHITE)
                        refreshIcon.setTextColor(Color.WHITE)
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> v.postDelayed({
                        (v as TextView).setTextColor(Color.parseColor("#FFB300"))
                        refreshIcon.setTextColor(Color.parseColor("#FFB300"))
                    }, 600L)
                }
                false
            }
            setOnClickListener { refreshIcon.performClick() }
        }
        refreshLabelRef = refreshLabel
        val refreshGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            // Must be raised itself: the title bar has elevation 12, so a
            // group left at 0 is drawn underneath it (children's own
            // elevation only orders them inside this group).
            elevation = 16f
            val dp = resources.displayMetrics.density
            addView(
                refreshIcon,
                LinearLayout.LayoutParams((60 * dp).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            addView(
                refreshLabel,
                LinearLayout.LayoutParams((58 * dp).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    // Pull the text closer to the icon (the icon does not move).
                    marginStart = (-12 * dp).toInt()
                    // A bit lower than the icon's top line.
                    topMargin = (7 * dp).toInt()
                }
            )
        }
        val titleHolder = android.widget.FrameLayout(this).apply {
            addView(
                titleBar,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            val dpx = resources.displayMetrics.density
            addView(
                refreshGroup,
                android.widget.FrameLayout.LayoutParams(
                    (118 * dpx).toInt(),
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.TOP or android.view.Gravity.END
                ).apply {
                    topMargin = (3 * dpx).toInt()
                    // The icon stays where it was (centre right above the
                    // letter s of B/s, ~38.5% of the screen width from the
                    // right edge); the text now sits to its right.
                    marginEnd = (resources.displayMetrics.widthPixels * 0.385f - 30 * dpx - 58 * dpx).toInt().coerceAtLeast(0)
                }
            )
            // Small tracker symbol with "Tracker Host" under the three lines.
            // It is drawn over the bar, so the bar keeps its normal height and
            // nothing else moves.
            val trackerLabel = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                addView(
                    TextView(this@MainActivity).apply {
                        text = "TH"
                        textSize = 7f
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                        includeFontPadding = false
                        setTextColor(Color.parseColor("#FFB300"))
                        gravity = android.view.Gravity.CENTER
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(Color.TRANSPARENT)
                            setStroke((2 * dpx).toInt(), Color.parseColor("#FFB300"))
                        }
                        trackerRingView = this
                    },
                    LinearLayout.LayoutParams((18 * dpx).toInt(), (18 * dpx).toInt())
                )
                addView(TextView(this@MainActivity).apply {
                    text = "Tracker\nHosts"
                    textSize = 8f
                    includeFontPadding = false
                    maxLines = 2
                    setTextColor(Color.WHITE)
                    gravity = android.view.Gravity.CENTER
                })
                setOnClickListener { trackerDrawerOpenNow() }
                setOnTouchListener(trackerTouch)
                // The title bar has elevation 12, which draws over anything
                // with less; this keeps the label visible.
                elevation = 16f
            }
            addView(
                trackerLabel,
                android.widget.FrameLayout.LayoutParams(
                    (47 * dpx).toInt(),
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.TOP or android.view.Gravity.START
                ).apply {
                    topMargin = (74 * dpx).toInt()
                    marginStart = (4 * dpx).toInt()
                }
            )
        }
        mainTitleBar = titleHolder

        val container = LinearLayout(this).apply {
            tag = "has_bar"
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor())
            addView(titleHolder)
            addView(bar)
            addView(
                outerScroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )

            // Thin status strip pinned to the bottom: DHT / PEX / LSD
            // state dots and the total seeds and peers. Tapping the
            // DHT / PEX / LSD part opens Network Features.
            addView(
                android.view.View(this@MainActivity).apply {
                    setBackgroundColor(outlineColor())
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    maxOf(1, (1f * resources.displayMetrics.density).toInt())
                )
            )
            addView(
                TextView(this@MainActivity).apply {
                    textSize = 12.5f
                    maxLines = 1
                    gravity = android.view.Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setPadding(16, 22, 16, 22)
                    setBackgroundColor(
                        androidx.core.graphics.ColorUtils.blendARGB(bgColor(), Color.BLACK, 0.35f)
                    )
                    // Only the "DHT PEX LSD" part opens Network Features;
                    // tapping the seeds / peers part (after the "|") does nothing.
                    setOnTouchListener { v, event ->
                        if (event.action == android.view.MotionEvent.ACTION_UP) {
                            val tv = v as TextView
                            val layout = tv.layout
                            val bar = tv.text.indexOf('|')
                            if (layout != null && bar > 0) {
                                val x = event.x - tv.totalPaddingLeft + tv.scrollX
                                val offset = layout.getOffsetForHorizontal(0, x)
                                if (offset < bar) showNetworkFeaturesScreen(scrollToButtons = true)
                            }
                        }
                        true
                    }
                    mainBottomBar = this
                    updateMainBottomBarText()
                }
            )
        }

        val mainRoot = android.widget.FrameLayout(this).apply {
            tag = "has_bar"
            addView(
                container,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        buildTrackerDrawer(mainRoot)

        setContentView(mainRoot)
        isOnMainScreen = true
        screenBackAction = null
        nextScreenBackAction = null
        mainScrollView = outerScroll
        filterClampedScrollY = -1
        updateSelectionBar()
        updateTorrentList()

        val toFilter = scrollToFilterNext
        scrollToFilterNext = false
        val restoreY = savedMainScrollY
        val filterRow = filterTitleView

        if (toFilter && filterRow != null) {
            outerScroll.post { outerScroll.scrollTo(0, filterRow.top) }
        } else if (restoreY > 0) {
            outerScroll.post { outerScroll.scrollTo(0, restoreY) }
        }
    }

    // ------------------------------------------------------------------ RSS

    // The list of feeds. A tap on a feed opens that feed in its own screen.
    // -------------------------------------------------------------- Online Search

    // ------------------------------------------------------------ Library
    // Every finished file of every torrent in one list: tabs All / Video /
    // Audio / Other, sorting, search, and a long-press menu (Open, Share,
    // Rename, Delete, Show location). Rename goes through the torrent engine
    // so the torrent keeps seeing the file.
    private var libraryGen = 0

    private fun showLibraryScreen() {
        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopRssUiRefresh()
        stopLogUiRefresh()

        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        val gen = ++libraryGen
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        var items: List<LibraryScanner.Item> = emptyList()
        var shown: List<LibraryScanner.Item> = emptyList()
        var tab = "all"
        var sortKey = "date"
        var sortDesc = true
        var query = ""
        var scanning = true

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Library"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }

        val countText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 4)
        }

        val searchBox = EditText(this).apply {
            hint = "Search the library"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            isSingleLine = true
        }

        val listView = ListView(this).apply {
            divider = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(6)
            setSelector(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            cacheColorHint = Color.TRANSPARENT
        }

        fun actionLabel(item: LibraryScanner.Item): String = when {
            item.kind != "other" -> "Play"
            item.ext == "apk" -> "Install"
            else -> "Open"
        }

        fun iconFor(item: LibraryScanner.Item): String = when {
            item.kind == "video" -> "stream"
            item.kind == "audio" -> "music"
            item.ext == "apk" -> "phone"
            else -> "files"
        }

        // Buttons on this screen get a black outline (a custom background, so
        // the theme restyle leaves them alone).
        fun blackOutline(b: Button) {
            val stroke = maxOf(2, dp(2))
            val normal = android.graphics.drawable.GradientDrawable().apply {
                setColor(cardColor())
                cornerRadius = 8f * density
                setStroke(stroke, Color.BLACK)
            }
            // Strong press colour: bright sky blue fill with dark text, so the
            // press is unmistakable on the Library buttons.
            val pressedLook = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#4FC3F7"))
                cornerRadius = 8f * density
                setStroke(maxOf(3, dp(3)), Color.WHITE)
            }
            b.background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressedLook)
                addState(intArrayOf(), normal)
            }
            val normalText = normalButtonTextColors()
            b.setTextColor(
                android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_pressed),
                        intArrayOf()
                    ),
                    intArrayOf(Color.parseColor("#00152E"), normalText.defaultColor)
                )
            )
        }

        fun subLine(item: LibraryScanner.Item): String {
            val parts = mutableListOf<String>()
            parts.add(
                java.text.SimpleDateFormat("dd-MMM-yyyy", java.util.Locale.US)
                    .format(java.util.Date(item.modified))
            )
            parts.add(formatSize(item.size))
            if (item.kind != "other") {
                val dur = LibraryScanner.cachedDurationMs(this, item)
                val label = LibraryScanner.formatDuration(dur)
                if (label.isNotEmpty()) parts.add(label)
            } else {
                parts.add(item.typeLabel)
            }
            return parts.joinToString(" · ")
        }

        var reload: () -> Unit = {}

        fun renameItem(item: LibraryScanner.Item) {
            val input = EditText(this).apply {
                setText(item.name)
                setSelection(item.file.nameWithoutExtension.length)
            }

            IconDialogBuilder(this)
                .setTitle("Rename file")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Rename") { _, _ ->
                    val err = LibraryScanner.rename(
                        item.torrentIndex, item.fileIndex, input.text.toString()
                    )
                    if (err != null) {
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "Renaming...", Toast.LENGTH_SHORT).show()
                        // The engine renames the file a moment later.
                        listView.postDelayed({ reload() }, 900)
                    }
                }
                .showTracked()
        }

        fun deleteItem(item: LibraryScanner.Item) {
            IconDialogBuilder(this)
                .setTitle("Delete file?")
                .setMessage(item.name)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    val ok = try { item.file.delete() } catch (_: Throwable) { false }
                    if (ok) {
                        Toast.makeText(this, "File deleted", Toast.LENGTH_SHORT).show()
                        reload()
                    } else {
                        Toast.makeText(this, "Could not delete file", Toast.LENGTH_LONG).show()
                    }
                }
                .show()
        }

        fun showLocation(item: LibraryScanner.Item) {
            val folder = item.file.parentFile?.absolutePath ?: item.file.absolutePath
            IconDialogBuilder(this)
                .setTitle("Location")
                .setMessage(folder)
                .setNegativeButton("Close", null)
                .setPositiveButton("Copy path") { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("path", folder))
                    Toast.makeText(this, "Path copied", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        fun itemMenu(item: LibraryScanner.Item) {
            val options = listOf(
                Choice("Open", "Opens it with another app", "openapp"),
                Choice("Share", "Sends it to another app", "share"),
                Choice("Rename", "Changes the file name", "edit"),
                Choice("Delete", "Removes the file from the phone", "trashred"),
                Choice("Show location", "Shows the folder it is in", "folder")
            )
            showChoiceDialog(item.name, "File", options) { which ->
                when (which) {
                    0 -> openDownloadedFile(item.file)
                    1 -> shareDownloadedFile(item.file)
                    2 -> renameItem(item)
                    3 -> deleteItem(item)
                    4 -> showLocation(item)
                }
            }
        }

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = shown.size
            override fun getItem(position: Int): Any = shown[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(
                position: Int,
                convertView: android.view.View?,
                parent: android.view.ViewGroup?
            ): android.view.View {
                val item = shown[position]
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    // Strong colour change while the row is pressed or long-pressed.
                    val rowNormal = android.graphics.drawable.GradientDrawable().apply {
                        setColor(cardColor())
                        setStroke(2, Color.BLACK)
                    }
                    val rowPressed = android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor("#3D8BEA"))
                        setStroke(2, Color.BLACK)
                    }
                    background = android.graphics.drawable.StateListDrawable().apply {
                        addState(intArrayOf(android.R.attr.state_pressed), rowPressed)
                        addState(intArrayOf(), rowNormal)
                    }
                }

                if (item.ext == "apk") {
                    // Same phone icon as the Files tab (the app's file-type emoji).
                    row.addView(TextView(this@MainActivity).apply {
                        text = fileTypeIcon(item.name)
                        textSize = 32f
                        textScaleX = 1.4f
                        includeFontPadding = false
                        gravity = android.view.Gravity.CENTER
                        // Net width 36dp like the other icons (the extra width is
                        // negative margin), so the phone is centred in the same
                        // column and the file name lines up with the other rows.
                        layoutParams = LinearLayout.LayoutParams(dp(52), dp(40)).apply {
                            setMargins(-dp(8), 0, -dp(8), 0)
                        }
                    })
                } else if (fileTypeIcon(item.name) == "📄") {
                    // Text / document files: same page emoji as the file list in the Torrent card.
                    row.addView(TextView(this@MainActivity).apply {
                        text = fileTypeIcon(item.name)
                        textSize = 28f
                        includeFontPadding = false
                        gravity = android.view.Gravity.CENTER
                        layoutParams = LinearLayout.LayoutParams(dp(36), dp(40))
                    })
                } else {
                    row.addView(ImageView(this@MainActivity).apply {
                        setImageDrawable(
                            TabIcons.inlineDrawable(TextView(this@MainActivity), iconFor(item), 30)
                        )
                        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                    })
                }

                val texts = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), 0, dp(6), 0)
                }
                texts.addView(TextView(this@MainActivity).apply {
                    text = item.name
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                texts.addView(TextView(this@MainActivity).apply {
                    text = subLine(item)
                    textSize = 11f
                    setTextColor(Color.LTGRAY)
                })
                row.addView(
                    texts,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )

                row.addView(Button(this@MainActivity).apply {
                    text = actionLabel(item)
                    blackOutline(this)
                    isAllCaps = false
                    isFocusable = false
                    isFocusableInTouchMode = false
                    setOnClickListener { openDownloadedFile(item.file) }
                    setOnLongClickListener { itemMenu(item); true }
                })

                return row
            }
        }
        listView.adapter = adapter

        fun refilter() {
            var l = items.filter {
                when (tab) {
                    "video" -> it.kind == "video"
                    "audio" -> it.kind == "audio"
                    "other" -> it.kind == "other"
                    else -> true
                }
            }
            if (query.isNotBlank()) {
                val q = query.trim().lowercase()
                l = l.filter { it.name.lowercase().contains(q) }
            }
            val cmp: Comparator<LibraryScanner.Item> = when (sortKey) {
                "name" -> compareBy<LibraryScanner.Item> { it.name.lowercase() }
                "size" -> compareBy<LibraryScanner.Item> { it.size }
                "type" -> compareBy<LibraryScanner.Item>({ it.typeLabel }, { it.name.lowercase() })
                "duration" -> compareBy<LibraryScanner.Item> {
                    LibraryScanner.cachedDurationMs(this, it).coerceAtLeast(0L)
                }
                else -> compareBy<LibraryScanner.Item> { it.modified }
            }
            l = l.sortedWith(cmp)
            if (sortDesc) l = l.reversed()
            shown = l
            countText.text = if (scanning) "Looking for finished files..."
            else "Count: ${shown.size}"
            adapter.notifyDataSetChanged()
        }

        val tabNames = linkedMapOf("all" to "All", "video" to "Video", "audio" to "Audio", "other" to "Other")
        val tabButtons = LinkedHashMap<String, Button>()
        val sortNames = linkedMapOf(
            "date" to "Date", "name" to "Name", "size" to "Size",
            "type" to "Type", "duration" to "Duration"
        )
        val sortButtons = LinkedHashMap<String, Button>()

        fun updateChips() {
            for ((k, b) in tabButtons) {
                b.text = if (k == tab) "[${tabNames[k]}]" else tabNames[k]
            }
            for ((k, b) in sortButtons) {
                b.text = if (k == sortKey) {
                    sortNames[k] + (if (sortDesc) " ▼" else " ▲")
                } else sortNames[k]
            }
        }

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((k, label) in tabNames) {
            val b = Button(this).apply {
                text = label
                blackOutline(this)
                isAllCaps = false
                setOnClickListener {
                    tab = k
                    updateChips()
                    refilter()
                }
            }
            tabButtons[k] = b
            tabRow.addView(
                b,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }

        val sortRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((k, label) in sortNames) {
            val b = Button(this).apply {
                text = label
                blackOutline(this)
                isAllCaps = false
                setOnClickListener {
                    if (sortKey == k) {
                        sortDesc = !sortDesc
                    } else {
                        sortKey = k
                        sortDesc = (k == "date" || k == "size" || k == "duration")
                    }
                    updateChips()
                    refilter()
                }
            }
            sortButtons[k] = b
            sortRow.addView(b)
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString() ?: ""
                refilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        listView.setOnItemClickListener { _, _, position, _ ->
            shown.getOrNull(position)?.let { openDownloadedFile(it.file) }
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            shown.getOrNull(position)?.let { itemMenu(it) }
            true
        }

        fun fillDurations(list: List<LibraryScanner.Item>) {
            val media = list.filter {
                it.kind != "other" && LibraryScanner.cachedDurationMs(this, it) < 0L
            }
            if (media.isEmpty()) return
            Thread {
                var n = 0
                for (item in media) {
                    if (libraryGen != gen) break
                    LibraryScanner.readDurationMs(this, item)
                    n++
                    if (n % 20 == 0) runOnUiThread { if (libraryGen == gen) refilter() }
                }
                runOnUiThread { if (libraryGen == gen) refilter() }
            }.apply { isDaemon = true }.start()
        }

        reload = {
            scanning = true
            refilter()
            Thread {
                val found = try { LibraryScanner.scan() } catch (_: Throwable) { emptyList() }
                runOnUiThread {
                    if (libraryGen == gen) {
                        items = found
                        scanning = false
                        refilter()
                        fillDurations(found)
                    }
                }
            }.apply { isDaemon = true }.start()
        }

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener { showMainScreen() }
        }

        updateChips()

        root.addView(title)
        root.addView(tabRow)
        root.addView(horizontalScrollFor(sortRow))
        root.addView(searchBox)
        root.addView(countText)
        root.addView(
            listView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        root.addView(backButton)

        setContentView(root)
        reload()
    }

    private fun showOnlineSearchScreen() {
        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopRssUiRefresh()
        stopLogUiRefresh()

        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        // read the remembered state instead of starting blank each time
        var allResults: List<TorrentSearchResult> = onlineSearchResults
        var sortMode = SearchFilters.loadSortMode(this)
        var filters = SearchFilters.load(this)
        var searching = onlineSearchHandle != null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        val title = TextView(this).apply {
            text = "Online Search"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }

        val hintText = TextView(this).apply {
            text = "Searches multiple providers. This is separate from the search box on the main screen, which only searches torrents already in TorrentOr."
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, 12)
        }

        val queryBox = AutoCompleteTextView(this).apply {
            threshold = 1
            setAdapter(
                ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_dropdown_item_1line,
                    SearchHistory.suggestions(this@MainActivity)
                )
            )
            hint = "Search online, e.g. ubuntu 24.04"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            setText(onlineSearchQueryText)
            setSelection(text.length)

            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    onlineSearchQueryText = s?.toString() ?: ""
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        val statusText = TextView(this).apply {
            text = onlineSearchStatus
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 8)
        }

        val resultsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // (defined below, referenced by both the sort/filter buttons and search())
        var redraw: () -> Unit = {}

        fun visibleProviderNames(): List<String> {
            return OnlineSearchManager.allProviders(this).map { it.name }.distinct()
        }

        fun applySortAndFilter(): List<TorrentSearchResult> {
            val filtered = allResults.filter { filters.matches(it) }

            return SearchFilters.sort(
                filtered,
                sortMode,
                queryBox.text.toString(),
                OnlineSearchManager.favoriteNames(this)
            )
        }

        fun resultLabel(result: TorrentSearchResult): String {
            val parts = mutableListOf<String>()

            if (result.sizeText.isNotBlank()) {
                parts.add(result.sizeText)
            } else if (result.sizeBytes > 0) {
                parts.add("${result.sizeBytes / (1024 * 1024)} MB")
            }

            if (result.seeders >= 0) parts.add("Seeds: ${result.seeders}")
            if (result.leechers >= 0) parts.add("Leechers: ${result.leechers}")

            val source = if (result.alsoFoundOn.isEmpty()) {
                "Source: ${result.sourceName}"
            } else {
                "Source: ${result.sourceName} (also: ${result.alsoFoundOn.joinToString(", ")})"
            }
            parts.add(source)

            if (result.publicationDate.isNotBlank()) {
                parts.add(result.publicationDate)
            }

            val hash = result.normalizedHash()
            val hashLine = if (hash.isNotEmpty()) "\nHash: $hash" else ""

            return result.name + "\n" + parts.joinToString("  •  ") + hashLine
        }

        fun rebuildResultsList() {
            resultsLayout.removeAllViews()

            val shown = applySortAndFilter()

            if (shown.isEmpty()) {
                val emptyText = TextView(this).apply {
                    text = when {
                        searching -> "Searching..."
                        allResults.isNotEmpty() -> "No results match the current filters."
                        else -> "No results."
                    }
                    textSize = 14f
                    setTextColor(Color.LTGRAY)
                    setPadding(0, 12, 0, 12)
                }
                resultsLayout.addView(emptyText)
                return
            }

            for (result in shown) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(16, 16, 16, 16)
                    background = roundedCardBackground()

                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = 12
                    }
                }

                val label = TextView(this).apply {
                    text = resultLabel(result)
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setPadding(0, 0, 0, 8)
                }

                val buttonRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }

                val canAdd = result.magnetUri.isNotBlank() ||
                        result.torrentUrl.isNotBlank() ||
                        result.resultPageUrl.isNotBlank()

                val addButton = Button(this).apply {
                    text = when {
                        result.magnetUri.isNotBlank() || result.torrentUrl.isNotBlank() -> "Add Magnet"
                        result.resultPageUrl.isNotBlank() -> "Add (via page)"
                        else -> "Add"
                    }

                    isEnabled = canAdd

                    setOnClickListener {
                        isEnabled = false
                        val originalText = text
                        text = "..."

                        // Resolves the result (magnet link, or downloads
                        // the .torrent file) on a background thread first,
                        // then hands it to the same Add Magnet/Add Torrent
                        // File screens used everywhere else in the app, so
                        // the user picks files/folder before anything is
                        // added - it is only actually added once they
                        // commit there, not the moment this button is
                        // tapped.
                        Thread {
                            var resolved: OnlineSearchAdder.ResolvedItem? = null
                            var errorReason: String? = null

                            try {
                                resolved = OnlineSearchAdder.resolveForSelection(
                                    this@MainActivity,
                                    result
                                )
                            } catch (e: Throwable) {
                                errorReason = e.message ?: e.javaClass.simpleName
                            }

                            runOnUiThread {
                                isEnabled = true

                                val magnet = resolved?.magnet
                                val torrentPath = resolved?.torrentPath

                                when {
                                    magnet != null -> {
                                        text = originalText
                                        showMagnetMetadataScreen(magnet) {
                                            text = "Added"
                                        }
                                    }
                                    torrentPath != null -> {
                                        text = originalText
                                        showTorrentFileSelection(torrentPath) {
                                            text = "Added"
                                        }
                                    }
                                    else -> {
                                        text = originalText
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Could not add: ${errorReason ?: "unknown error"}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }
                        }.start()
                    }
                }

                val openSiteButton = Button(this).apply {
                    text = "Open Site"

                    val pageUrl = result.resultPageUrl.trim()
                    val canOpen = pageUrl.startsWith("http://", ignoreCase = true) ||
                            pageUrl.startsWith("https://", ignoreCase = true)

                    isEnabled = canOpen

                    if (canOpen) {
                        setOnClickListener {
                            try {
                                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(pageUrl))
                                startActivity(browserIntent)
                            } catch (_: Throwable) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "No app can open this link",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }

                buttonRow.addView(addButton)
                buttonRow.addView(openSiteButton)

                card.addView(label)
                card.addView(buttonRow)
                resultsLayout.addView(card)
            }
        }

        redraw = { rebuildResultsList() }

        // (assigned below; lets runSearch/cancel keep the Cancel button in sync)
        var cancelButtonRef: Button? = null

        fun runSearch() {
            val query = queryBox.text.toString().trim()

            if (query.isBlank()) {
                statusText.text = "Enter something to search for."
                onlineSearchStatus = statusText.text.toString()
                return
            }

            // A new search replaces any search still running.
            onlineSearchHandle?.cancel()
            onlineSearchHandle = null

            SearchHistory.add(this, query)
            queryBox.setAdapter(
                ArrayAdapter(
                    this,
                    android.R.layout.simple_dropdown_item_1line,
                    SearchHistory.suggestions(this)
                )
            )
            queryBox.dismissDropDown()

            searching = true
            allResults = emptyList()
            redraw()

            val providerNames = OnlineSearchManager.allProviders(this)
                .filter { OnlineSearchManager.isProviderEnabled(this, it.name) }
                .map { it.name }

            if (providerNames.isEmpty()) {
                searching = false
                statusText.text = "No providers are enabled. Use Provider Settings below."
                onlineSearchStatus = statusText.text.toString()
                redraw()
                return
            }

            val doneNames = mutableSetOf<String>()
            statusText.text = "Searching ${providerNames.size} provider(s)..."
            onlineSearchStatus = statusText.text.toString()
            onlineSearchResults = emptyList()
            cancelButtonRef?.isEnabled = true

            val newHandle = OnlineSearchManager.search(
                this,
                query,
                onProviderDone = { outcome ->
                    runOnUiThread {
                        doneNames.add(outcome.providerName)

                        statusText.text = if (outcome.error == null) {
                            "${outcome.providerName}: ${outcome.resultCount} result(s), " +
                                    "${formatMs(outcome.elapsedMs.toLong())} " +
                                    "(${doneNames.size}/${providerNames.size} providers done)"
                        } else {
                            "${outcome.providerName}: ${outcome.error}   " +
                                    "(${doneNames.size}/${providerNames.size} providers done)"
                        }
                        onlineSearchStatus = statusText.text.toString()
                    }
                },
                onAllDone = { combined ->
                    runOnUiThread {
                        searching = false
                        onlineSearchHandle = null
                        cancelButtonRef?.isEnabled = false
                        allResults = combined

                        statusText.text = if (combined.isEmpty()) {
                            "No results from any provider."
                        } else {
                            "${combined.size} result(s) from ${providerNames.size} provider(s)."
                        }
                        onlineSearchStatus = statusText.text.toString()
                        onlineSearchResults = allResults

                        redraw()
                    }
                },
                onUpdate = { partial ->
                    runOnUiThread {
                        allResults = partial
                        onlineSearchResults = partial
                        redraw()
                    }
                }
            )

            onlineSearchHandle = newHandle
        }

        fun cancelSearch() {
            val handle = onlineSearchHandle ?: return
            handle.cancel()
            onlineSearchHandle = null
            searching = false
            cancelButtonRef?.isEnabled = false
            statusText.text = "Search cancelled. ${allResults.size} result(s) found so far."
            onlineSearchStatus = statusText.text.toString()
            redraw()
        }

        val searchButton = Button(this).apply {
            text = "Search"
            setOnClickListener { runSearch() }
        }

        queryBox.setOnEditorActionListener { _, _, _ ->
            runSearch()
            true
        }

        val sortButton = Button(this).apply {
            text = "Sort: $sortMode"
            setOnClickListener {
                val options = SearchFilters.SORT_MODES.toTypedArray()

                showHighlightChoiceDialog("Sort by", options, sortMode) { which ->
                    sortMode = options[which]
                    SearchFilters.saveSortMode(this@MainActivity, sortMode)
                    text = "Sort: $sortMode"
                    redraw()
                }
            }
        }

        fun filterButtonText(): String {
            return if (filters.isActive()) "Filters (on)" else "Filters"
        }

        val filterButton = Button(this).apply {
            text = filterButtonText()
            setOnClickListener {
                showSearchFiltersDialog(filters, allResults) { newFilters ->
                    filters = newFilters
                    SearchFilters.save(this@MainActivity, filters)
                    text = filterButtonText()
                    redraw()
                }
            }
        }

        val historyButton = Button(this).apply {
            text = "History"
            setOnClickListener {
                showSearchHistoryDialog { picked ->
                    queryBox.setText(picked)
                    queryBox.setSelection(queryBox.text.length)
                    runSearch()
                }
            }
        }

        val cancelButton = Button(this).apply {
            text = "Cancel"
            isEnabled = searching
            setOnClickListener { cancelSearch() }
        }
        cancelButtonRef = cancelButton

        TabIcons.apply(searchButton, "search", 18, 6)
        TabIcons.apply(sortButton, "sort", 18, 6)
        TabIcons.apply(filterButton, "filter", 18, 6)

        val settingsButton = Button(this).apply {
            text = "Provider Settings"
            setOnClickListener {
                showOnlineSearchProviderSettings()
            }
        }
        TabIcons.apply(settingsButton, "settings", 18, 6)

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                showMainScreen()
            }
        }

        root.addView(title)
        root.addView(hintText)
        root.addView(queryBox)
        root.addView(
            horizontalScrollFor(
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(searchButton)
                    addView(cancelButton)
                    addView(sortButton)
                    addView(filterButton)
                    addView(historyButton)
                    addView(settingsButton)
                }
            )
        )
        root.addView(statusText)
        root.addView(resultsLayout)
        root.addView(backButton)

        setContentView(outerScroll)
    }

    // Advanced filters for Online Search. Empty/blank number = no limit.
    // Results with an unknown value for a field are never hidden by that
    // field's limit.
    private fun showSearchFiltersDialog(
        current: SearchFilters,
        results: List<TorrentSearchResult>,
        onApply: (SearchFilters) -> Unit
    ) {
        val builder = IconDialogBuilder(this)
        val ctx = builder.context

        var providers = current.providers
        var category = current.category
        var fileType = current.fileType

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 16)
        }

        fun numberField(label: String, value: Long): EditText {
            col.addView(TextView(ctx).apply {
                text = label
                textSize = 13f
                setPadding(0, 12, 0, 0)
            })

            return EditText(ctx).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                hint = "No limit"
                setText(if (value > 0L) value.toString() else "")
                col.addView(this)
            }
        }

        val minSeedersInput = numberField("Minimum seeders", current.minSeeders.toLong())
        val maxLeechersInput = numberField("Maximum leechers", current.maxLeechers.toLong())
        val minSizeInput = numberField("Minimum size (MB)", current.minSizeMb)
        val maxSizeInput = numberField("Maximum size (MB)", current.maxSizeMb)
        val minHealthInput = numberField(
            "Minimum availability (seeders + leechers)",
            current.minHealth.toLong()
        )

        fun providerText() = if (providers.isEmpty()) "Providers: all" else "Providers: ${providers.size} selected"
        fun categoryText() = "Category: " + category.ifBlank { "any" }
        fun typeText() = "File type: " + fileType.ifBlank { "any" }

        val providerButton = Button(ctx).apply {
            text = providerText()
            setOnClickListener {
                val names = OnlineSearchManager.allProviders(this@MainActivity).map { it.name }.distinct()
                val labels = names.map { n ->
                    val star = if (OnlineSearchManager.isFavorite(this@MainActivity, n)) "★ " else ""
                    val bad = if (OnlineSearchManager.loadStats(this@MainActivity, n).unavailable) " (unavailable)" else ""
                    star + n + bad
                }.toTypedArray()
                val checked = BooleanArray(names.size) { names[it] in providers }

                IconDialogBuilder(this@MainActivity)
                    .setTitle("Show results from (none checked = all)")
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setPositiveButton("OK") { _, _ ->
                        providers = names.filterIndexed { i, _ -> checked[i] }.toSet()
                        text = providerText()
                    }
                    .setNeutralButton("Favorites only") { _, _ ->
                        providers = OnlineSearchManager.favoriteNames(this@MainActivity)
                        text = providerText()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        val categoryButton = Button(ctx).apply {
            text = categoryText()
            setOnClickListener {
                val cats = results
                    .map { it.category.trim().ifBlank { SearchFilters.UNCATEGORIZED } }
                    .distinct().sorted()
                val options = (listOf("Any") + cats).toTypedArray()

                showChoiceDialog("Category", "Filter", options.map { Choice(it) }) { which ->
                    category = if (which == 0) "" else options[which]
                    text = categoryText()
                }
            }
        }

        val typeButton = Button(ctx).apply {
            text = typeText()
            setOnClickListener {
                val options = (listOf("Any") + SearchFilters.FILE_TYPES).toTypedArray()

                showChoiceDialog("File type (guessed from name)", "Filter", options.map { Choice(it) }) { which ->
                    fileType = if (which == 0) "" else options[which]
                    text = typeText()
                }
            }
        }

        col.addView(providerButton)
        col.addView(categoryButton)
        col.addView(typeButton)

        fun num(e: EditText): Long = e.text.toString().trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L

        builder.setTitle("Search filters")
            .setView(ScrollView(ctx).apply { addView(col) })
            .setPositiveButton("Apply") { _, _ ->
                onApply(
                    SearchFilters(
                        minSeeders = num(minSeedersInput).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        maxLeechers = num(maxLeechersInput).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        minSizeMb = num(minSizeInput),
                        maxSizeMb = num(maxSizeInput),
                        minHealth = num(minHealthInput).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        providers = providers,
                        category = category,
                        fileType = fileType
                    )
                )
            }
            .setNeutralButton("Reset") { _, _ -> onApply(SearchFilters()) }
            .setNegativeButton("Cancel", null)
            .showTracked()
    }

    // Past Online Search queries: tap one to search it again, X removes
    // one, Clear all removes everything.
    private fun showSearchHistoryDialog(onPick: (String) -> Unit) {
        val history = SearchHistory.load(this)

        if (history.isEmpty()) {
            Toast.makeText(this, "No search history yet", Toast.LENGTH_SHORT).show()
            return
        }

        val builder = IconDialogBuilder(this)
        val ctx = builder.context
        var dialog: AlertDialog? = null

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
        }

        for (q in history) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }

            val label = TextView(ctx).apply {
                text = q
                textSize = 16f
                setPadding(8, 20, 8, 20)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    dialog?.dismiss()
                    onPick(q)
                }
            }

            val removeButton = Button(ctx).apply {
                text = "✕"
                setOnClickListener {
                    SearchHistory.remove(this@MainActivity, q)
                    col.removeView(row)

                    if (col.childCount == 0) dialog?.dismiss()
                }
            }

            row.addView(label)
            row.addView(removeButton)
            col.addView(row)
        }

        builder.setTitle("Search history")
            .setView(ScrollView(ctx).apply { addView(col) })
            .setNeutralButton("Clear all") { _, _ ->
                SearchHistory.clear(this)
                Toast.makeText(this, "Search history cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)

        dialog = builder.show()
    }

    private fun showOnlineSearchProviderSettings() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Search Provider Settings"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        }

        // Collects every provider checkbox (built-in and custom) so
        // Select All / Select None below can flip them all at once. Each
        // checkbox already persists through its own setOnCheckedChangeListener,
        // which still fires when isChecked is set programmatically, so
        // these two buttons don't need their own prefs-writing logic.
        val allProviderCheckboxes = mutableListOf<CheckBox>()

        val selectAllButton = Button(this).apply {
            text = "Select All"
            TabIcons.apply(this, "selectall", 18, 6)
            setOnClickListener {
                for (box in allProviderCheckboxes) box.isChecked = true
            }
        }

        val selectNoneButton = Button(this).apply {
            text = "Select None"
            TabIcons.apply(this, "selectnone", 18, 6)
            setOnClickListener {
                for (box in allProviderCheckboxes) box.isChecked = false
            }
        }

        root.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(selectAllButton)
                addView(selectNoneButton)
            }
        )

        // One card per provider: enable checkbox, last-known health
        // (response time, last success, last error), a favorite toggle and
        // a Test button. Custom providers also get Remove.
        // Re-run every second while this screen is showing, so "last
        // success: 5 min ago" and results of searches/tests keep up in real time.
        val statusRefreshers = mutableListOf<() -> Unit>()

        fun statusLine(name: String): String {
            val st = OnlineSearchManager.loadStats(this, name)

            if (st.lastAttemptMs == 0L) return "Not tested yet"

            fun ago(ms: Long): String {
                if (ms <= 0L) return "never"
                val sec = (System.currentTimeMillis() - ms) / 1000L
                return when {
                    sec < 60 -> "just now"
                    sec < 3600 -> "${sec / 60} min ago"
                    sec < 86400 -> "${sec / 3600} h ago"
                    else -> "${sec / 86400} d ago"
                }
            }

            val head = if (st.unavailable) "UNAVAILABLE: ${st.lastError}" else "Working, ${formatMs(st.lastResponseMs.toLong())}"
            return head + "\nLast success: " + ago(st.lastSuccessMs) +
                    (if (st.unavailable) "   (response ${formatMs(st.lastResponseMs.toLong())})" else "")
        }

        fun addProviderCard(name: String, isCustom: Boolean) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16, 12, 16, 12)
                background = roundedCardBackground()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 10 }
            }

            val box = CheckBox(this).apply {
                text = name
                setTextColor(Color.WHITE)
                isChecked = OnlineSearchManager.isProviderEnabled(this@MainActivity, name)

                setOnCheckedChangeListener { _, checked ->
                    OnlineSearchManager.setProviderEnabled(this@MainActivity, name, checked)
                }
            }

            val initial = OnlineSearchManager.loadStats(this, name)

            val status = TextView(this).apply {
                text = statusLine(name)
                textSize = 12f
                setTextColor(if (initial.unavailable) Color.rgb(255, 120, 120) else Color.LTGRAY)
                setPadding(8, 0, 0, 6)
            }

            statusRefreshers.add {
                val st = OnlineSearchManager.loadStats(this@MainActivity, name)
                status.text = statusLine(name)
                status.setTextColor(if (st.unavailable) Color.rgb(255, 120, 120) else Color.LTGRAY)
            }

            val favButton = Button(this).apply {
                fun showFavState(isFav: Boolean) {
                    text = if (isFav) "Favorite" else "Not favorite"
                    TabIcons.apply(this, if (isFav) "star" else "staroff", 20, 8)
                }
                showFavState(OnlineSearchManager.isFavorite(this@MainActivity, name))
                setOnClickListener {
                    val now = !OnlineSearchManager.isFavorite(this@MainActivity, name)
                    OnlineSearchManager.setFavorite(this@MainActivity, name, now)
                    showFavState(now)
                }
            }

            val testButton = Button(this).apply {
                text = "Test"
                setOnClickListener {
                    isEnabled = false
                    text = "Testing..."
                    status.text = "Testing..."

                    OnlineSearchManager.testProvider(this@MainActivity, name) { _ ->
                        runOnUiThread {
                            isEnabled = true
                            text = "Test"
                            val st = OnlineSearchManager.loadStats(this@MainActivity, name)
                            status.text = statusLine(name)
                            status.setTextColor(
                                if (st.unavailable) Color.rgb(255, 120, 120) else Color.LTGRAY
                            )
                        }
                    }
                }
            }

            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(favButton)
                addView(testButton)

                if (isCustom) {
                    addView(Button(this@MainActivity).apply {
                        text = "Remove"
                        setOnClickListener {
                            IconDialogBuilder(this@MainActivity)
                                .setTitle("Remove search provider?")
                                .setMessage("Remove \"$name\"? This cannot be undone.")
                                .setPositiveButton("Remove") { _, _ ->
                                    OnlineSearchManager.removeCustomProvider(this@MainActivity, name)
                                    showOnlineSearchProviderSettings()
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                    })
                }
            }

            allProviderCheckboxes.add(box)
            card.addView(box)
            card.addView(status)
            card.addView(horizontalScrollFor(buttons))
            root.addView(card)
        }

        // Favorites first, then the rest in registry order.
        val builtinNames = OnlineSearchManager.BUILTIN_PROVIDERS.map { it.name }
        val orderedBuiltin = builtinNames.sortedBy {
            if (OnlineSearchManager.isFavorite(this, it)) 0 else 1
        }

        for (name in orderedBuiltin) addProviderCard(name, false)

        val customProvidersTitle = TextView(this).apply {
            text = "Custom Providers"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 20, 0, 4)
        }

        root.addView(customProvidersTitle)

        val customProviders = OnlineSearchManager.loadCustomProviders(this@MainActivity)

        if (customProviders.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "None added yet."
                textSize = 13f
                setTextColor(Color.LTGRAY)
                setPadding(0, 0, 0, 8)
            })
        } else {
            val orderedCustom = customProviders.sortedBy {
                if (OnlineSearchManager.isFavorite(this, it.name)) 0 else 1
            }

            for (provider in orderedCustom) addProviderCard(provider.name, true)
        }

        val refreshHandler = Handler(Looper.getMainLooper())

        refreshHandler.postDelayed(object : Runnable {
            override fun run() {
                // Stops by itself once another screen replaces this one.
                if (!root.isAttachedToWindow) return

                for (refresh in statusRefreshers) {
                    try {
                        refresh()
                    } catch (_: Throwable) {
                    }
                }

                refreshHandler.postDelayed(this, 1000L)
            }
        }, 1000L)

        val suggestBox = CheckBox(this).apply {
            text = "Show search suggestions from history"
            setTextColor(Color.WHITE)
            isChecked = SearchHistory.suggestionsEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                SearchHistory.setSuggestionsEnabled(this@MainActivity, checked)
            }
        }

        root.addView(suggestBox)

        val addCustomProviderButton = Button(this).apply {
            text = "Add Custom Provider"
            setOnClickListener {
                showAddCustomProviderScreen()
            }
        }

        root.addView(addCustomProviderButton)

        val timeoutLabel = TextView(this).apply {
            text = "Timeout per provider (seconds)"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 4)
        }

        val timeoutInput = EditText(this).apply {
            setText(OnlineSearchManager.loadTimeoutSeconds(this@MainActivity).toString())
            setTextColor(Color.WHITE)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }

        val saveButton = Button(this).apply {
            text = "Save"
            setOnClickListener {
                val seconds = timeoutInput.text.toString().toIntOrNull()

                if (seconds != null && seconds in 3..60) {
                    OnlineSearchManager.saveTimeoutSeconds(this@MainActivity, seconds)
                    Toast.makeText(this@MainActivity, "Saved", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Enter a number between 3 and 60",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                showOnlineSearchScreen()
            }
        }

        root.addView(title)
        root.addView(timeoutLabel)
        root.addView(timeoutInput)
        root.addView(saveButton)
        root.addView(backButton)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    // Lets the user point TorrentOr at any torrent site that has its own
    // public JSON search API, without needing a hand-written provider
    // class (see CustomSearchProvider.kt). Re-saving with the same Name
    // overwrites the existing one, so this screen doubles as "Edit".
    private fun showAddCustomProviderScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Add Custom Provider"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }

        val hintBlock = TextView(this).apply {
            text = "For a torrent site with its own public JSON search API. " +
                    "Fill in the field names that API's JSON results use - " +
                    "only Name, Search URL and Title field are required. " +
                    "Saving again with the same Name replaces it."
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, 16)
        }

        fun labeledInput(label: String, hintText: String, prefill: String = ""): EditText {
            root.addView(TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(0, 12, 0, 2)
            })

            return EditText(this).apply {
                hint = hintText
                setText(prefill)
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                root.addView(this)
            }
        }

        val nameInput = labeledInput("Name", "e.g. My Tracker")

        val urlInput = labeledInput(
            "Search URL",
            "Must contain {query}, e.g. https://example.com/api/search?q={query}"
        )

        val resultsPathInput = labeledInput(
            "Results array path (optional)",
            "e.g. results - blank if the response is itself a list"
        )

        val titleFieldInput = labeledInput("Title field", "title", "title")
        val infohashFieldInput = labeledInput("Info hash field (optional)", "infohash")
        val magnetFieldInput = labeledInput(
            "Magnet field (optional)",
            "magnet - leave blank to build it from the info hash field"
        )
        val sizeFieldInput = labeledInput("Size in bytes field (optional)", "size")
        val seedersFieldInput = labeledInput("Seeders field (optional)", "seeders")
        val leechersFieldInput = labeledInput("Leechers field (optional)", "leechers")
        val categoryFieldInput = labeledInput("Category field (optional)", "category")
        val dateFieldInput = labeledInput("Date field (optional)", "createdAt")
        val idFieldInput = labeledInput("Result id field (optional)", "id")

        val detailUrlInput = labeledInput(
            "Detail page URL template (optional)",
            "Needs {id}, e.g. https://example.com/torrent/{id}"
        )

        fun buildConfig(): CustomProviderConfig {
            return CustomProviderConfig(
                name = nameInput.text.toString().trim(),
                urlTemplate = urlInput.text.toString().trim(),
                resultsPath = resultsPathInput.text.toString().trim(),
                titleField = titleFieldInput.text.toString().trim().ifBlank { "title" },
                infohashField = infohashFieldInput.text.toString().trim(),
                magnetField = magnetFieldInput.text.toString().trim(),
                sizeField = sizeFieldInput.text.toString().trim(),
                seedersField = seedersFieldInput.text.toString().trim(),
                leechersField = leechersFieldInput.text.toString().trim(),
                categoryField = categoryFieldInput.text.toString().trim(),
                dateField = dateFieldInput.text.toString().trim(),
                idField = idFieldInput.text.toString().trim(),
                detailUrlTemplate = detailUrlInput.text.toString().trim()
            )
        }

        val testButton = Button(this).apply {
            text = "Test"
            setOnClickListener {
                val config = buildConfig()

                if (config.name.isBlank() || !config.urlTemplate.contains("{query}")) {
                    Toast.makeText(
                        this@MainActivity,
                        "Name and a Search URL containing {query} are required",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }

                isEnabled = false
                val originalText = text
                text = "Testing..."

                Thread {
                    val resultText = try {
                        val count = CustomSearchProvider(config).search("test").size
                        "Test search for \"test\" returned $count result(s)"
                    } catch (e: Throwable) {
                        "Test failed: ${e.message ?: e.javaClass.simpleName}"
                    }

                    runOnUiThread {
                        isEnabled = true
                        text = originalText
                        Toast.makeText(this@MainActivity, resultText, Toast.LENGTH_LONG).show()
                    }
                }.start()
            }
        }

        val saveButton = Button(this).apply {
            text = "Save"
            setOnClickListener {
                val config = buildConfig()

                if (config.name.isBlank()) {
                    Toast.makeText(this@MainActivity, "Enter a name", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                if (!config.urlTemplate.contains("{query}")) {
                    Toast.makeText(
                        this@MainActivity,
                        "Search URL must contain {query}",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                OnlineSearchManager.addCustomProvider(this@MainActivity, config)
                Toast.makeText(this@MainActivity, "Saved \"${config.name}\"", Toast.LENGTH_SHORT).show()
                showOnlineSearchProviderSettings()
            }
        }

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                showOnlineSearchProviderSettings()
            }
        }

        root.addView(title)
        root.addView(hintBlock)
        root.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 20, 0, 0)
                addView(testButton)
                addView(saveButton)
                addView(backButton)
            }
        )

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showRssScreen() {
        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopRssUiRefresh()
        stopLogUiRefresh()

        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "RSS Feeds"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val statusText = TextView(this).apply {
            text = "Add a feed URL to start."
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 8)
        }

        val autoRefreshText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, 4, 0, 12)
        }

        val feedsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Changes when any feed was refreshed, so the list is redrawn then.
        var shownSignature = ""

        // (the list and the refresh functions need each other)
        var redrawList: () -> Unit = {}

        fun currentSignature(): String {
            return RssManager.lastRefreshMillis(this).toString() + "|" +
                    loadRssFeeds().joinToString("|") {
                        RssManager.lastFeedRefreshMillis(this, it).toString()
                    }
        }

        fun updateAutoRefreshText() {
            val minutes = RssManager.loadIntervalMinutes(this)
            val last = RssManager.lastRefreshMillis(this)
            val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

            val lastText = if (last == 0L) "never" else format.format(Date(last))

            val nextText = when {
                minutes <= 0 -> "off"
                last == 0L -> "soon"
                else -> format.format(Date(last + minutes * 60_000L))
            }

            autoRefreshText.text =
                "Auto refresh: ${RssManager.intervalLabel(minutes)}\n" +
                        "Last refresh: $lastText\n" +
                        "Next refresh: $nextText"
        }

        // Refreshes one feed (the Refresh button of a feed card).
        fun startFeedRefresh(feed: String) {
            if (RssManager.isRefreshing()) {
                statusText.text = "A refresh is already running..."
                return
            }

            statusText.text = "Refreshing ${RssManager.feedTitle(this, feed)}..."

            Thread {
                val result = try {
                    RssManager.refreshFeed(applicationContext, feed, true)
                } catch (_: Throwable) {
                    null
                }

                runOnUiThread {
                    statusText.text = when {
                        result == null -> "Refresh could not run right now."
                        result.feedsFailed > 0 ->
                            "Could not refresh this feed. See the Execution Log."
                        result.newItems > 0 ->
                            "Refreshed: ${result.newItems} new item(s)."
                        else -> "Refreshed, no new items."
                    }

                    redrawList()
                    updateAutoRefreshText()
                }
            }.start()
        }

        fun refreshUi() {
            feedsLayout.removeAllViews()

            val feeds = loadRssFeeds()

            if (feeds.isEmpty()) {
                statusText.text = "No feeds yet. Tap Add Feed to add one."
            } else if (!RssManager.isRefreshing()) {
                statusText.text = "${feeds.size} feed(s). Tap a feed to open it."
            }

            val timeFormat = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

            for (feed in feeds) {
                val items = RssManager.loadItems(this, feed)
                val autoOn = RssManager.isAutoDownload(this, feed)
                val last = RssManager.lastFeedRefreshMillis(this, feed)

                val updatedText = if (last == 0L) {
                    "not refreshed yet"
                } else {
                    "updated ${timeFormat.format(Date(last))}"
                }

                val feedCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(16, 16, 16, 16)
                    background = withPressFeedback(roundedCardBackground(), 22f)

                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = 16
                    }

                    // a tap anywhere on the card opens the feed
                    setOnClickListener {
                        showRssFeedScreen(feed)
                    }

                    // press and hold: a small menu for this feed
                    setOnLongClickListener {
                        showIconMenu(
                            this,
                            listOf(
                                IconMenuItem("Refresh", "refreshteal", true) {
                                    startFeedRefresh(feed)
                                },
                                IconMenuItem("Open", "folder", true) {
                                    showRssFeedScreen(feed)
                                },
                                IconMenuItem("Edit", "edit", true) {
                                    showEditFeedScreen(feed)
                                },
                                IconMenuItem("Forget added items", "recheck", true) {
                                    IconDialogBuilder(this@MainActivity)
                                        .setTitle("Forget added items?")
                                        .setMessage(
                                            "The \"Added\" marks of this feed are cleared, so those " +
                                                    "items can be added again. Auto-download will not " +
                                                    "download them by itself. Torrents already in your " +
                                                    "list are not touched.\n\n$feed"
                                        )
                                        .setNegativeButton("Cancel", null)
                                        .setPositiveButton("Forget") { _, _ ->
                                            RssManager.forgetAdded(this@MainActivity, feed)
                                            Toast.makeText(
                                                this@MainActivity,
                                                "Added marks cleared",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                            refreshUi()
                                        }
                                        .show()
                                },
                                IconMenuItem("Remove", "trashred", true) {
                                    confirmRemoveFeed(feed) { refreshUi() }
                                }
                            )
                        )
                        true
                    }
                }

                val nameText = TextView(this).apply {
                    text = RssManager.feedTitle(this@MainActivity, feed)
                    textSize = 17f
                    setTextColor(Color.WHITE)
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }

                val urlText = TextView(this).apply {
                    text = feed
                    textSize = 12f
                    setTextColor(Color.LTGRAY)
                    setPadding(0, 2, 0, 4)
                }

                val infoText = TextView(this).apply {
                    text = "${items.size} item(s)  •  $updatedText"
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setPadding(0, 0, 0, 8)
                }

                val buttonRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }

                val openButton = Button(this).apply {
                    text = "Open"
                    setOnClickListener {
                        showRssFeedScreen(feed)
                    }
                }

                val refreshFeedButton = Button(this).apply {
                    text = "Refresh"
                    setOnClickListener {
                        startFeedRefresh(feed)
                    }
                }

                buttonRow.addView(openButton)
                buttonRow.addView(refreshFeedButton)

                // Website icon at the left, then the name and address.
                val iconSize = (44 * resources.displayMetrics.density).toInt()
                val iconView = android.widget.ImageView(this).apply {
                    scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                    layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                        marginEnd = (12 * resources.displayMetrics.density).toInt()
                    }
                }
                bindSiteIcon(
                    iconView,
                    SiteIcons.hostOf(feed),
                    iconSize,
                    10 * resources.displayMetrics.density,
                    TabIcons.inlineDrawable(TextView(this), "rss", 30)
                )
                val textColumn = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
                textColumn.addView(nameText)
                textColumn.addView(urlText)
                val headRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                headRow.addView(iconView)
                headRow.addView(textColumn)

                // Auto-download switch, in the colours of the current theme.
                // Tapping it asks first; it only changes when confirmed.
                val autoSwitch = ThemedSwitchView(
                    this, autoOn, bgColor(), cardColor(), outlineColor(), pressedOutlineColor()
                ).apply {
                    // Only the question changes it: the card is redrawn after.
                    setOnClickListener {
                        // The pressed look stays until the box is closed.
                        setHold(true)
                        toggleAutoDownload(feed, autoOn, true, onClosed = { setHold(false) }) {
                            refreshUi()
                        }
                    }
                }
                val autoLabel = TextView(this).apply {
                    text = "Auto-download"
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
                val autoRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, 0)
                    addView(autoLabel)
                    addView(autoSwitch)
                }

                feedCard.addView(headRow)
                feedCard.addView(infoText)
                feedCard.addView(buttonRow)
                feedCard.addView(autoRow)

                feedsLayout.addView(feedCard)
            }

            shownSignature = currentSignature()
        }

        redrawList = { refreshUi() }

        // Refreshes all feeds on a background thread, then redraws the list.
        fun startRefresh(manual: Boolean, onFinished: () -> Unit = {}) {
            if (loadRssFeeds().isEmpty()) {
                statusText.text = "No feeds yet. Tap Add Feed to add one."
                onFinished()
                return
            }

            if (RssManager.isRefreshing()) {
                statusText.text = "A refresh is already running..."
                onFinished()
                return
            }

            statusText.text = "Refreshing feeds..."

            Thread {
                val result = try {
                    RssManager.refreshAll(applicationContext, manual)
                } catch (_: Throwable) {
                    null
                }

                runOnUiThread {
                    statusText.text = when {
                        result == null -> "Refresh could not run right now."
                        result.feedsFailed > 0 ->
                            "Refresh finished: ${result.feedsOk} ok, ${result.feedsFailed} failed. See Execution Log."
                        result.newItems > 0 ->
                            "Refresh complete: ${result.newItems} new item(s)."
                        else -> "Refresh complete."
                    }

                    refreshUi()
                    updateAutoRefreshText()
                    onFinished()
                }
            }.start()
        }

        val addFeedButton = Button(this).apply {
            text = "Add Feed"
            setOnClickListener {
                showEditFeedScreen(null)
            }
        }

        val refreshButton = Button(this).apply {
            text = "Refresh all"
            setOnClickListener {
                startRefresh(true)
            }
        }

        val intervalButton = Button(this).apply {
            text = "Auto refresh: " +
                    RssManager.intervalLabel(RssManager.loadIntervalMinutes(this@MainActivity))

            setOnClickListener {
                val options = RssManager.INTERVAL_OPTIONS
                val labels = options.map { RssManager.intervalLabel(it) }.toTypedArray()

                val currentIndex = options
                    .indexOf(RssManager.loadIntervalMinutes(this@MainActivity))
                    .let { if (it < 0) 0 else it }

                IconDialogBuilder(this@MainActivity)
                    .setTitle("Refresh feeds")
                    .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                        val minutes = options[which]

                        RssManager.saveIntervalMinutes(this@MainActivity, minutes)
                        AppLog.info(
                            "RSS: auto refresh set to ${RssManager.intervalLabel(minutes)}"
                        )

                        text = "Auto refresh: ${RssManager.intervalLabel(minutes)}"
                        updateAutoRefreshText()
                        dialog.dismiss()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        TabIcons.apply(addFeedButton, "addfeed", 18, 6)
        TabIcons.apply(refreshButton, "refresh", 18, 6)
        TabIcons.apply(intervalButton, "clock", 18, 6)

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                stopRssUiRefresh()
                showMainScreen()
            }
        }

        root.addView(title)
        root.addView(statusText)
        root.addView(autoRefreshText)
        root.addView(horizontalScrollFor(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(addFeedButton)
                addView(refreshButton)
                addView(intervalButton)
            }
        ))
        root.addView(feedsLayout)
        root.addView(backButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        // Pull down from the top to refresh all feeds.
        setContentView(
            PullRefreshLayout(this, outerScroll, bgColor()) { finish ->
                startRefresh(true, finish)
            }
        )

        refreshUi()
        updateAutoRefreshText()

        // Redraw when a background refresh has fetched something new.
        isRssScreenActive = true

        val runnable = object : Runnable {
            override fun run() {
                if (!isRssScreenActive) {
                    return
                }

                try {
                    if (currentSignature() != shownSignature) {
                        refreshUi()
                    }

                    updateAutoRefreshText()
                } catch (_: Throwable) {
                    // keep the screen alive
                }

                handler.postDelayed(this, 5000L)
            }
        }

        rssUiRefreshRunnable = runnable
        handler.postDelayed(runnable, 5000L)

        // Opening the screen refreshes feeds that have not been fetched lately.
        val last = RssManager.lastRefreshMillis(this)

        if (
            loadRssFeeds().isNotEmpty() &&
            (last == 0L || System.currentTimeMillis() - last > 2 * 60_000L)
        ) {
            startRefresh(false)
        }
    }

    // One feed in its own screen: all its items, each with an Add button,
    // and the buttons for this feed (Refresh, Add all, Auto-download, Remove).
    private fun showRssFeedScreen(feed: String) {
        // Phone Back goes to the feed list, not the main screen.
        nextScreenBackAction = {
            stopRssUiRefresh()
            showRssScreen()
        }
        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopRssUiRefresh()
        stopLogUiRefresh()

        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        val title = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
        }

        val urlText = TextView(this).apply {
            text = feed
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(0, 2, 0, 4)
        }

        val hintText = TextView(this).apply {
            text = "Tip: press and hold an item to open it on the torrent website."
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, 8)
        }

        val statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 4, 0, 8)
        }

        val itemsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Every Add button gets the same width (88 dp), so they line up.
        val addButtonWidth = (88 * resources.displayMetrics.density).toInt()

        var busy = false
        var shownStamp = -1L

        // (the buttons and the list need each other)
        var redraw: () -> Unit = {}

        fun itemLabel(item: RssManager.RssItem, added: Boolean): String {
            val meta = mutableListOf<String>()

            if (item.sizeText.isNotBlank()) {
                meta.add(item.sizeText)
            }

            if (added) {
                meta.add("✔ Added")
            }

            return if (meta.isEmpty()) {
                item.title
            } else {
                item.title + "\n" + meta.joinToString("  •  ")
            }
        }

        fun idleStatus(count: Int): String {
            val last = RssManager.lastFeedRefreshMillis(this, feed)

            val updated = if (last == 0L) {
                "not refreshed yet"
            } else {
                "updated " + SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
                    .format(Date(last))
            }

            val auto = if (RssManager.isAutoDownload(this, feed)) "On" else "Off"

            return "$count item(s)  •  Auto-download: $auto  •  $updated"
        }

        val refreshButton = Button(this).apply {
            text = "Refresh"
        }

        val addAllButton = Button(this).apply {
            text = "Add all"
        }

        val autoDownloadButton = Button(this).apply {
            text = "Auto-download: Off"
        }

        val removeFeedButton = Button(this).apply {
            text = "Remove Feed"
        }

        fun startRefresh(manual: Boolean, onFinished: () -> Unit = {}) {
            if (RssManager.isRefreshing()) {
                statusText.text = "A refresh is already running..."
                onFinished()
                return
            }

            busy = true
            statusText.text = "Refreshing..."

            Thread {
                val result = try {
                    RssManager.refreshFeed(applicationContext, feed, manual)
                } catch (_: Throwable) {
                    null
                }

                runOnUiThread {
                    busy = false
                    redraw()

                    statusText.text = when {
                        result == null -> "Refresh could not run right now."
                        result.feedsFailed > 0 ->
                            "Could not refresh this feed. See the Execution Log."
                        result.newItems > 0 ->
                            "Refreshed: ${result.newItems} new item(s)."
                        else -> "Refreshed, no new items."
                    }
                    onFinished()
                }
            }.start()
        }

        fun refreshUi() {
            val keepScroll = outerScroll.scrollY

            itemsLayout.removeAllViews()

            val items = RssManager.loadItems(this, feed)
            val added = RssManager.addedKeys(this, feed)
            val autoOn = RssManager.isAutoDownload(this, feed)

            title.text = RssManager.feedTitle(this, feed)

            if (!busy) {
                statusText.text = idleStatus(items.size)
            }

            addAllButton.text = "Add all (${items.size})"
            addAllButton.isEnabled = items.isNotEmpty()
            autoDownloadButton.text = if (autoOn) "Auto-download: On" else "Auto-download: Off"

            if (items.isEmpty()) {
                val emptyText = TextView(this).apply {
                    text = "No items yet. Tap Refresh."
                    textSize = 14f
                    setTextColor(Color.LTGRAY)
                    setPadding(0, 12, 0, 12)
                }

                itemsLayout.addView(emptyText)
            }

            // Every item of the feed gets its own Add button.
            for (item in items) {
                val isAdded = RssManager.isAdded(added, item)

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(12, 10, 12, 10)
                    background = roundedCardBackground()

                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = 8
                    }
                }

                // The title takes the space that is left and wraps.
                val label = TextView(this).apply {
                    text = itemLabel(item, isAdded)
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setPadding(0, 0, 8, 0)

                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }

                val addButton = Button(this).apply {
                    text = if (isAdded) "Added" else "Add"

                    layoutParams = LinearLayout.LayoutParams(
                        addButtonWidth,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )

                    setOnClickListener {
                        isEnabled = false
                        text = "..."

                        // Resolves the item (magnet link, or downloads the
                        // .torrent file) on a background thread first, then
                        // hands it to the same Add Magnet/Add Torrent File
                        // screens used everywhere else in the app, so the
                        // user picks files/folder before anything is added -
                        // it is only actually added once they commit there,
                        // not the moment this button is tapped.
                        Thread {
                            var resolved: RssManager.ResolvedItem? = null
                            var errorReason: String? = null

                            try {
                                resolved = RssManager.resolveItemForSelection(
                                    this@MainActivity,
                                    item
                                )
                            } catch (e: Throwable) {
                                errorReason = e.message ?: e.javaClass.simpleName
                            }

                            runOnUiThread {
                                isEnabled = true

                                val magnet = resolved?.magnet
                                val torrentPath = resolved?.torrentPath

                                when {
                                    magnet != null -> {
                                        text = "Add"
                                        showMagnetMetadataScreen(magnet) {
                                            RssManager.markItemAdded(this@MainActivity, feed, item)
                                        }
                                    }
                                    torrentPath != null -> {
                                        text = "Add"
                                        showTorrentFileSelection(torrentPath) {
                                            RssManager.markItemAdded(this@MainActivity, feed, item)
                                        }
                                    }
                                    else -> {
                                        text = "Retry"
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Could not add: ${errorReason ?: "unknown error"}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }
                        }.start()
                    }
                }

                // press and hold: open the item on the torrent website
                row.setOnLongClickListener {
                    showRssItemMenu(item)
                    true
                }

                label.setOnLongClickListener {
                    showRssItemMenu(item)
                    true
                }

                row.addView(label)
                row.addView(addButton)
                itemsLayout.addView(row)
            }

            shownStamp = RssManager.lastFeedRefreshMillis(this, feed)

            // keep the place in the list when it is redrawn
            outerScroll.post {
                outerScroll.scrollTo(0, keepScroll)
            }
        }

        redraw = { refreshUi() }

        refreshButton.setOnClickListener {
            startRefresh(true)
        }

        addAllButton.setOnClickListener {
            confirmAddAllFromFeed(
                feed,
                RssManager.loadItems(this, feed),
                statusText
            ) {
                refreshUi()
            }
        }

        autoDownloadButton.setOnClickListener {
            toggleAutoDownload(feed, RssManager.isAutoDownload(this, feed)) {
                refreshUi()
            }
        }

        removeFeedButton.setOnClickListener {
            // Ask first, a removed feed and its saved items are gone.
            IconDialogBuilder(this)
                .setTitle("Remove RSS feed?")
                .setMessage("This feed and its saved items will be removed:\n\n$feed")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ ->
                    removeRssFeed(feed)
                    RssManager.removeFeedData(this, feed)
                    AppLog.info("RSS: feed removed: $feed")
                    Toast.makeText(this, "Feed removed", Toast.LENGTH_SHORT).show()

                    stopRssUiRefresh()
                    showRssScreen()
                }
                .show()
        }

        val backButton = Button(this).apply {
            text = "Back to feeds"
            setOnClickListener {
                stopRssUiRefresh()
                showRssScreen()
            }
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(refreshButton)
            addView(addAllButton)
            addView(autoDownloadButton)
            addView(removeFeedButton)
        }

        root.addView(title)
        root.addView(urlText)
        root.addView(hintText)
        root.addView(statusText)
        root.addView(horizontalScrollFor(actionRow))
        root.addView(itemsLayout)
        root.addView(backButton)

        // Pull down from the top to refresh this feed.
        setContentView(
            PullRefreshLayout(this, outerScroll, bgColor()) { finish ->
                startRefresh(true, finish)
            }
        )

        refreshUi()

        // Redraw when a background refresh has fetched something new.
        isRssScreenActive = true

        val runnable = object : Runnable {
            override fun run() {
                if (!isRssScreenActive) {
                    return
                }

                try {
                    val stamp = RssManager.lastFeedRefreshMillis(this@MainActivity, feed)

                    if (stamp != shownStamp && !busy) {
                        refreshUi()
                    }
                } catch (_: Throwable) {
                    // keep the screen alive
                }

                handler.postDelayed(this, 5000L)
            }
        }

        rssUiRefreshRunnable = runnable
        handler.postDelayed(runnable, 5000L)

        // Opening the feed refreshes it when it is empty or was not read lately.
        val last = RssManager.lastFeedRefreshMillis(this, feed)

        if (
            RssManager.loadItems(this, feed).isEmpty() ||
            System.currentTimeMillis() - last > 2 * 60_000L
        ) {
            startRefresh(false)
        }
    }

    // One row of showChoiceDialog.
    private class Choice(val label: String, val hint: String? = null, val icon: String? = null)

    // A list-style dialog that is easy to read: the title sits in its own
    // header with a teal line under it, every option is a tall row with an
    // icon and an optional grey hint, thin lines separate the rows, and
    // Cancel is its own row at the bottom.
    private fun showChoiceDialog(
        title: String,
        kind: String?,
        choices: List<Choice>,
        onPick: (Int) -> Unit
    ) {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val teal = Color.parseColor("#4FD1C5")
        var dialogRef: AlertDialog? = null

        fun line(color: Int, heightDp: Int, sideDp: Int = 0): android.view.View {
            return android.view.View(this).apply {
                setBackgroundColor(color)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    maxOf(1, dp(heightDp))
                ).apply { setMargins(dp(sideDp), 0, dp(sideDp), 0) }
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#2B2E36"))
                cornerRadius = 14f * d
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#343845"))
                val r = 14f * d
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }

        if (kind != null) {
            header.addView(TextView(this).apply {
                text = kind
                textSize = 12f
                setTextColor(Color.parseColor("#90A4AE"))
            })
        }

        header.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })

        root.addView(header)
        root.addView(line(teal, 2))

        fun makeRow(label: String, hint: String?, icon: String?, labelColor: Int, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                val sb = android.text.SpannableStringBuilder(label)
                if (!hint.isNullOrBlank()) {
                    val start = sb.length + 1
                    sb.append("\n").append(hint)
                    sb.setSpan(
                        android.text.style.RelativeSizeSpan(0.8f),
                        start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sb.setSpan(
                        android.text.style.ForegroundColorSpan(Color.parseColor("#90A4AE")),
                        start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                text = sb
                textSize = 16f
                // Label colour: normal, and white while pressed.
                setTextColor(
                    android.content.res.ColorStateList(
                        arrayOf(
                            intArrayOf(android.R.attr.state_pressed),
                            intArrayOf()
                        ),
                        intArrayOf(Color.WHITE, labelColor)
                    )
                )
                gravity = android.view.Gravity.CENTER_VERTICAL
                minHeight = dp(56)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                // Strong colour change while the row is pressed.
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        android.graphics.drawable.ColorDrawable(Color.parseColor("#3D8BEA"))
                    )
                    addState(
                        intArrayOf(),
                        android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                    )
                }
                isClickable = true
                if (icon != null) TabIcons.apply(this, icon, 26, 14, true)
                setOnClickListener { onClick() }
            }
        }

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        choices.forEachIndexed { i, c ->
            if (i > 0) list.addView(line(Color.parseColor("#4A4F5C"), 1, 16))
            list.addView(makeRow(c.label, c.hint, c.icon, Color.WHITE) {
                dialogRef?.dismiss()
                onPick(i)
            })
        }

        // A long list scrolls instead of pushing Cancel off the screen.
        val maxListHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt()
        list.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(
                (resources.displayMetrics.widthPixels * 0.8f).toInt(),
                android.view.View.MeasureSpec.AT_MOST
            ),
            android.view.View.MeasureSpec.UNSPECIFIED
        )

        root.addView(ScrollView(this).apply {
            addView(list)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                minOf(list.measuredHeight, maxListHeight).coerceAtLeast(dp(56))
            )
        })

        root.addView(line(teal, 2))
        root.addView(makeRow("Cancel", null, "selectnone", teal) { dialogRef?.dismiss() })

        val dlg = IconDialogBuilder(this).setView(root).create()
        dialogRef = dlg
        dlg.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        )
        dlg.show()
    }

    // Press and hold on a feed item: open its page on the torrent website,
    // or copy its link.
    private fun showRssItemMenu(item: RssManager.RssItem) {
        val webPage = RssManager.itemWebPage(item)

        val labels = mutableListOf<Choice>()
        val actions = mutableListOf<() -> Unit>()

        if (webPage.isNotBlank()) {
            labels.add(Choice("Open on the torrent website", "Opens the page in your browser", "connection"))
            actions.add { openWebPage(webPage) }
        }

        val copyText = item.link.ifBlank { webPage }

        if (copyText.isNotBlank()) {
            labels.add(
                if (copyText.startsWith("magnet:", ignoreCase = true)) {
                    Choice("Copy magnet link", "Copies it to the clipboard", "copy")
                } else {
                    Choice("Copy link", "Copies it to the clipboard", "copy")
                }
            )

            actions.add {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager

                clipboard.setPrimaryClip(ClipData.newPlainText("TorrentOr link", copyText))
                Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
            }
        }

        if (labels.isEmpty()) {
            Toast.makeText(this, "This item has no web page or link", Toast.LENGTH_SHORT).show()
            return
        }

        showChoiceDialog(item.title, "Feed item", labels) { which -> actions[which]() }
    }

    // Opens a web address in the browser. Only http and https are allowed,
    // because the address comes from a feed and is not to be trusted.
    private fun openWebPage(url: String) {
        val uri = try {
            Uri.parse(url)
        } catch (_: Throwable) {
            null
        }

        val scheme = uri?.scheme?.lowercase()

        if (uri == null || (scheme != "http" && scheme != "https")) {
            Toast.makeText(this, "This is not a web address", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Throwable) {
            Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRssUiRefresh() {
        isRssScreenActive = false

        rssUiRefreshRunnable?.let { runnable ->
            handler.removeCallbacks(runnable)
        }

        rssUiRefreshRunnable = null
    }

    // Marks every item of a feed as already added, so nothing in it is
    // picked up by auto-download. Returns how many items were newly marked.
    // Asks first - a removed feed and its saved items are gone.
    private fun confirmRemoveFeed(feed: String, onRemoved: () -> Unit) {
        IconDialogBuilder(this)
            .setTitle("Remove RSS feed?")
            .setMessage("This feed and its saved items will be removed:\n\n$feed")
            // Remove on the left, Cancel on the right.
            .setNegativeButton("Remove") { _, _ ->
                removeRssFeed(feed)
                RssManager.removeFeedData(this, feed)
                AppLog.info("RSS: feed removed: $feed")
                Toast.makeText(this, "Feed removed", Toast.LENGTH_SHORT).show()
                onRemoved()
            }
            .setPositiveButton("Cancel", null)
            .showTracked()
    }

    // Edit feed screen: title, address, auto-download and the keyword /
    // regular expression filter for auto-download.
    // editFeed == null means the Add feed screen: same fields, empty.
    private fun showEditFeedScreen(editFeed: String?) {
        val adding = editFeed == null
        val feed = editFeed ?: ""
        stopRssUiRefresh()

        // Phone Back goes to the feed list.
        nextScreenBackAction = { showRssScreen() }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        fun fieldLabel(text: String) = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(4, 16, 0, 0)
        }

        val heading = TextView(this).apply {
            text = if (adding) "Add feed" else "Edit feed"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }

        val titleInput = EditText(this).apply {
            hint = "(feed title, optional)"
            if (!adding) setText(RssManager.loadCustomTitle(this@MainActivity, feed))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setSingleLine(true)
        }

        val urlInput = EditText(this).apply {
            hint = "(feed url)  https://example.com/feed.xml"
            if (!adding) setText(feed)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_URI
        }

        val autoCheck = CheckBox(this).apply {
            text = "Download torrents published in this feed automatically"
            setTextColor(Color.WHITE)
            isChecked = !adding && RssManager.isAutoDownload(this@MainActivity, feed)
            setPadding(0, 12, 0, 12)
        }

        val filterInput = EditText(this).apply {
            hint = "(keyword1, keyword2)"
            if (!adding) setText(RssManager.loadFilter(this@MainActivity, feed))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
        }

        val filterHelp = TextView(this).apply {
            text = "Items will only be added if the filter matches the torrent name. " +
                    "With several keywords, every one of them must be in the name."
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(4, 2, 0, 8)
        }

        val regexCheck = CheckBox(this).apply {
            text = "Use regular expressions"
            setTextColor(Color.WHITE)
            isChecked = !adding && RssManager.loadFilterIsRegex(this@MainActivity, feed)
            setPadding(0, 12, 0, 12)
        }

        val saveButton = Button(this).apply {
            text = "Save"
            setOnClickListener {
                val newUrl = urlInput.text.toString().trim()
                val filterText = filterInput.text.toString().trim()

                if (newUrl.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Enter a feed URL", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val feeds = loadRssFeeds()

                if (newUrl != feed && feeds.contains(newUrl)) {
                    Toast.makeText(
                        this@MainActivity,
                        "Feed already added",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                if (regexCheck.isChecked && filterText.isNotEmpty()) {
                    try {
                        Regex(filterText)
                    } catch (_: Throwable) {
                        Toast.makeText(this@MainActivity, "That regular expression is not valid", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                }

                if (adding) {
                    addRssFeed(newUrl)
                    RssManager.saveCustomTitle(this@MainActivity, newUrl, titleInput.text.toString())
                    RssManager.saveFilter(this@MainActivity, newUrl, filterText, regexCheck.isChecked)
                    if (autoCheck.isChecked) {
                        RssManager.setAutoDownload(this@MainActivity, newUrl, true)
                    }
                    AppLog.info("RSS: feed added: $newUrl")
                    Toast.makeText(this@MainActivity, "Feed added", Toast.LENGTH_SHORT).show()
                    Thread {
                        try {
                            RssManager.refreshFeed(applicationContext, newUrl, true)
                        } catch (_: Throwable) {
                        }
                    }.start()
                    showRssScreen()
                    return@setOnClickListener
                }

                var target = feed

                if (newUrl != feed) {
                    saveRssFeeds(feeds.map { if (it == feed) newUrl else it })
                    RssManager.moveFeedData(this@MainActivity, feed, newUrl)
                    target = newUrl
                }

                RssManager.saveCustomTitle(this@MainActivity, target, titleInput.text.toString())
                RssManager.saveFilter(this@MainActivity, target, filterText, regexCheck.isChecked)

                if (autoCheck.isChecked != RssManager.isAutoDownload(this@MainActivity, target)) {
                    RssManager.setAutoDownload(this@MainActivity, target, autoCheck.isChecked)
                }

                Toast.makeText(this@MainActivity, "Feed saved", Toast.LENGTH_SHORT).show()

                if (newUrl != feed) {
                    // the new address has no items yet: read it now
                    Thread {
                        try {
                            RssManager.refreshFeed(applicationContext, newUrl, true)
                        } catch (_: Throwable) {
                        }
                    }.start()
                }

                showRssScreen()
            }
        }
        TabIcons.apply(saveButton, "save", 20, 8)

        val backButton = Button(this).apply {
            text = "Back to feeds"
            setOnClickListener { showRssScreen() }
        }

        root.addView(heading)
        root.addView(fieldLabel("Feed title (optional)"))
        root.addView(titleInput)
        root.addView(fieldLabel("Feed URL"))
        root.addView(urlInput)
        root.addView(autoCheck)
        root.addView(fieldLabel("Keywords"))
        root.addView(filterInput)
        root.addView(filterHelp)
        root.addView(regexCheck)
        root.addView(saveButton)
        root.addView(backButton)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun loadRssFeeds(): List<String> {
        return RssManager.loadFeeds(this)
    }

    private fun saveRssFeeds(feeds: List<String>) {
        RssManager.saveFeeds(this, feeds)
    }

    private fun addRssFeed(url: String) {
        val feeds = loadRssFeeds().toMutableList()

        if (!feeds.contains(url)) {
            feeds.add(url)
        }

        saveRssFeeds(feeds)
    }

    private fun removeRssFeed(url: String) {
        saveRssFeeds(loadRssFeeds().filterNot { it == url })
    }

    // "Add all": every item currently listed for the feed, after a question.
    private fun confirmAddAllFromFeed(
        feed: String,
        items: List<RssManager.RssItem>,
        statusText: TextView,
        onFinished: () -> Unit = {}
    ) {
        IconDialogBuilder(this)
            .setTitle("Add all items?")
            .setMessage(
                "Add all ${items.size} item(s) of this feed to your downloads?\n\n" +
                        "Items that are already in your list are skipped.\n\n$feed"
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Add all") { _, _ ->
                statusText.text = "Adding ${items.size} item(s)..."
                AppLog.info("RSS: adding all ${items.size} item(s) of $feed")

                Thread {
                    var added = 0
                    var failed = 0

                    for ((position, item) in items.withIndex()) {
                        val error = RssManager.addItem(applicationContext, feed, item)

                        if (error == null) {
                            added++
                        } else {
                            failed++
                        }

                        if (position % 5 == 4) {
                            runOnUiThread {
                                statusText.text =
                                    "Adding items... ${position + 1}/${items.size}"
                            }
                        }
                    }

                    AppLog.info("RSS: add all finished, $added added, $failed failed")

                    runOnUiThread {
                        statusText.text = if (failed == 0) {
                            "Added $added item(s)."
                        } else {
                            "Added $added item(s), $failed failed. See the Execution Log."
                        }

                        onFinished()
                    }
                }.start()
            }
            .show()
    }

    // Auto-download on/off for one feed. Turning it on asks first, because
    // from then on the app adds torrents by itself.
    private fun toggleAutoDownload(
        feed: String,
        currentlyOn: Boolean,
        confirmOff: Boolean = false,
        onClosed: () -> Unit = {},
        onDone: () -> Unit
    ) {
        if (currentlyOn) {
            val turnOff = {
                RssManager.setAutoDownload(this, feed, false)
                AppLog.info("RSS: auto-download turned off for $feed")
                Toast.makeText(this, "Auto-download turned off", Toast.LENGTH_SHORT).show()
                onDone()
            }
            if (!confirmOff) {
                turnOff()
                return
            }
            IconDialogBuilder(this)
                .setTitle("Turn off auto-download?")
                .setMessage(
                    "New items in this feed will no longer be added to your downloads " +
                            "automatically.\n\n$feed"
                )
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Turn off") { _, _ -> turnOff() }
                .setOnDismissListener { onClosed() }
                .show()
            return
        }

        val refreshNote = if (RssManager.loadIntervalMinutes(this) <= 0) {
            "\n\nAuto refresh is Off, so new items are only found when you tap Refresh now."
        } else {
            ""
        }

        // Unticked by default: only items that appear from now on. Ticked:
        // the items already in the list (that pass the filter and were not
        // added yet) are added as well.
        val pending = RssManager.existingToAdd(this, feed).size
        val totalInList = RssManager.loadItems(this, feed).size
        val density = resources.displayMetrics.density
        val existingBox = android.widget.CheckBox(this).apply {
            text = if (pending == totalInList) {
                "Also add the $pending item(s) already in the list"
            } else {
                "Also add the $pending of the $totalInList item(s) already in the list"
            }
            setTextColor(Color.WHITE)
            textSize = 14f
            buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#26A69A"))
        }
        val existingNote = TextView(this).apply {
            text = "Only items that match the feed filter. Items you already added are skipped."
            setTextColor(Color.parseColor("#9AA4B2"))
            textSize = 12f
        }
        val extra = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * density).toInt()
            setPadding(pad, (4 * density).toInt(), pad, 0)
            if (pending > 0) {
                addView(existingBox)
                addView(existingNote)
            }
        }

        IconDialogBuilder(this)
            .setTitle("Auto-download new items?")
            .setMessage(
                "Every new item that appears in this feed from now on is added to your " +
                        "downloads automatically.\n\n" +
                        "Items already in the feed are not added unless you tick the box below." +
                        refreshNote +
                        "\n\n$feed"
            )
            .setView(extra)
            .setOnDismissListener { onClosed() }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Turn on") { _, _ ->
                RssManager.setAutoDownload(this, feed, true)
                AppLog.info("RSS: auto-download turned on for $feed")
                if (pending > 0 && existingBox.isChecked) {
                    val started = RssManager.addExistingItems(this, feed)
                    Toast.makeText(
                        this,
                        "Auto-download turned on, adding $started item(s)",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, "Auto-download turned on", Toast.LENGTH_SHORT).show()
                }
                onDone()
            }
            .show()
    }

    // Execution Log, in the style of qBittorrent: timestamp, level (INFO /
    // WARNING / ERROR), colours, auto-scroll, Clear Log and Copy Log. The
    // entries are stored by AppLog, so they are still here after the app is
    // closed and opened again.
    private fun showExecutionLogScreen() {
        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopRssUiRefresh()
        stopLogUiRefresh()

        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        AppLog.init(applicationContext)

        // Bug fix: the INFO / WARNING / ERROR / Auto-scroll ticks used to
        // start out all ticked every time this screen was opened, so
        // anything unticked was forgotten as soon as the screen (or the
        // app) was closed. They are now saved the moment they change and
        // restored here - a box you unticked stays unticked.
        val logPrefs = getSharedPreferences("execution_log_settings", MODE_PRIVATE)

        val shownLevels = mutableSetOf<AppLog.Level>()

        for (level in listOf(AppLog.Level.INFO, AppLog.Level.WARNING, AppLog.Level.ERROR)) {
            if (logPrefs.getBoolean("show_" + level.name.lowercase(), true)) {
                shownLevels.add(level)
            }
        }

        var autoScroll = logPrefs.getBoolean("auto_scroll", true)
        var lastShownId = 0L

        // A small coloured icon in front of a label (used for the ticks).
        fun iconLabel(view: TextView, iconName: String, label: String, sizeDp: Int = 20): CharSequence {
            val sb = android.text.SpannableStringBuilder()
            val icon = if (iconName == "logerror") {
                val px = (sizeDp * resources.displayMetrics.density).toInt()
                androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_log_error)
                    ?.mutate()
                    ?.also { it.setBounds(0, 0, px, px) }
            } else {
                TabIcons.inlineDrawable(view, iconName, sizeDp)
            }
            if (icon != null) {
                val st = sb.length
                sb.append("\uFFFC")
                sb.setSpan(
                    CenteredImageSpan(icon), st, st + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.append(" ")
            }
            sb.append(label)
            return sb
        }

        // The four ticks are big full-width rows: the whole row is the tap
        // target, with a large tick box, a big icon and a gap between rows.
        fun styleTickRow(box: CheckBox) {
            val d = resources.displayMetrics.density
            val boxPx = (30 * d).toInt()
            val gapPx = (8 * d).toInt()
            // A tick box is always drawn flush left, ignoring the view's left
            // padding (which only pushes the text), so the row's left margin
            // is part of the drawable instead.
            val leftInsetPx = (12 * d).toInt()
            val states = android.graphics.drawable.StateListDrawable()
            states.addState(
                intArrayOf(android.R.attr.state_checked),
                BigTickDrawable(true, boxPx, gapPx, d, leftInsetPx)
            )
            states.addState(intArrayOf(), BigTickDrawable(false, boxPx, gapPx, d, leftInsetPx))
            box.setButtonDrawable(states)
            box.textSize = 18f
            box.minHeight = (46 * d).toInt()
            box.gravity = android.view.Gravity.CENTER_VERTICAL
            // background first: setting a background resets the padding
            box.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#000000"))
                setStroke((2 * d).toInt(), Color.parseColor("#2F7FD6"))
                cornerRadius = 12 * d
            }
            box.setPadding(0, 0, (12 * d).toInt(), 0)
            box.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * d).toInt() }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // tighter top/bottom so more of the log fits on screen
            setPadding(32, 12, 32, 12)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Execution Log"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 4)
        }

        val logText = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(10, 8, 10, 8)
            // Long-press to select and drag handles to extend the
            // selection, then use the system "Copy" action - lets you
            // grab one line (or a few) instead of the whole log.
            setTextIsSelectable(true)
        }

        val logScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#101418"))
            addView(logText)
        }

        val autoScrollBox = CheckBox(this).apply {
            text = iconLabel(this, "autoscroll", "Auto-scroll", 26)
            setTextColor(Color.WHITE)
            isChecked = autoScroll
            styleTickRow(this)
        }

        fun levelColor(level: AppLog.Level): Int {
            return when (level) {
                AppLog.Level.INFO -> Color.parseColor("#D0D8E0")
                AppLog.Level.WARNING -> Color.parseColor("#FFB74D")
                AppLog.Level.ERROR -> Color.parseColor("#FF5252")
            }
        }

        // Speed: only the newest lines are drawn (a very long log made the
        // screen slow to open and the ticks slow to react), and the text is
        // built off the main thread so the screen and the ticks stay quick.
        // Copy Log still copies everything.
        val maxShownLines = 500
        var rebuildToken = 0
        var appendedSinceRebuild = 0
        var polling = false

        fun buildSpanned(entries: List<AppLog.Entry>): android.text.SpannableStringBuilder {
            val builder = android.text.SpannableStringBuilder()

            for (entry in entries) {
                val start = builder.length
                builder.append(AppLog.formatLine(entry))

                builder.setSpan(
                    android.text.style.ForegroundColorSpan(levelColor(entry.level)),
                    start,
                    builder.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )

                builder.append("\n")
            }

            return builder
        }

        // Draws the newest lines again (first draw, filter change, Clear Log).
        fun rebuild(pullFirst: Boolean = false) {
            val token = ++rebuildToken
            val levels = shownLevels.toSet()

            Thread {
                try {
                    if (pullFirst) AppLog.pullEngineLog()

                    val snapshot = AppLog.snapshot()
                    val newestId = snapshot.lastOrNull()?.id ?: 0L
                    val text = buildSpanned(
                        snapshot.filter { levels.contains(it.level) }.takeLast(maxShownLines)
                    )

                    runOnUiThread {
                        if (token == rebuildToken && isLogScreenActive) {
                            lastShownId = newestId
                            appendedSinceRebuild = 0
                            logText.text = text
                        }
                    }
                } catch (_: Throwable) {
                    // keep the screen alive
                }
            }.start()
        }

        // Adds the entries written since the last check.
        fun poll() {
            if (polling) return
            polling = true

            val token = rebuildToken
            val levels = shownLevels.toSet()
            val after = lastShownId

            Thread {
                try {
                    AppLog.pullEngineLog()

                    val fresh = AppLog.snapshot().filter { it.id > after }

                    if (fresh.isNotEmpty()) {
                        val newestId = fresh.last().id
                        val shown = fresh.filter { levels.contains(it.level) }
                        val text = buildSpanned(shown)
                        val shownCount = shown.size

                        runOnUiThread {
                            if (token == rebuildToken && isLogScreenActive) {
                                lastShownId = newestId
                                appendedSinceRebuild += shownCount

                                // a screen left open for hours keeps growing,
                                // start over once as many entries were added
                                // as the screen holds
                                if (appendedSinceRebuild > maxShownLines) {
                                    rebuild()
                                } else if (text.isNotEmpty()) {
                                    logText.append(text)
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // keep the screen alive
                } finally {
                    polling = false
                }
            }.start()
        }

        // Auto-scroll: after every layout jump to the newest line.
        logScroll.viewTreeObserver.addOnGlobalLayoutListener {
            if (autoScroll) {
                logScroll.fullScroll(android.view.View.FOCUS_DOWN)
            }
        }

        autoScrollBox.setOnCheckedChangeListener { _, checked ->
            autoScroll = checked
            logPrefs.edit().putBoolean("auto_scroll", checked).apply()

            if (checked) {
                logScroll.post {
                    logScroll.fullScroll(android.view.View.FOCUS_DOWN)
                }
            }
        }

        fun makeLevelBox(label: String, level: AppLog.Level, icon: String): CheckBox {
            return CheckBox(this).apply {
                text = iconLabel(this, icon, label, 26)
                setTextColor(levelColor(level))
                isChecked = shownLevels.contains(level)
                styleTickRow(this)

                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        shownLevels.add(level)
                    } else {
                        shownLevels.remove(level)
                    }

                    logPrefs.edit()
                        .putBoolean("show_" + level.name.lowercase(), checked)
                        .apply()

                    rebuild()
                }
            }
        }

        val infoBox = makeLevelBox("INFO", AppLog.Level.INFO, "general")
        val warningBox = makeLevelBox("WARNING", AppLog.Level.WARNING, "warning")
        val errorBox = makeLevelBox("ERROR", AppLog.Level.ERROR, "logerror")

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        fun rowButton(label: String, icon: String? = null, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
                setOnClickListener { onClick() }
                if (icon != null) TabIcons.apply(this, icon, 26, 8)
            }
        }

        buttonRow.addView(
            rowButton("Clear Log", "trashred") {
                confirmClearLog {
                    AppLog.clear()
                    AppLog.info("Execution log cleared")
                    rebuild()
                }
            }
        )

        buttonRow.addView(
            rowButton("Copy Log", "copy") {
                val lines = AppLog.snapshot()
                    .filter { shownLevels.contains(it.level) }
                    .map { AppLog.formatLine(it) }

                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager

                clipboard.setPrimaryClip(
                    ClipData.newPlainText(
                        "TorrentOr execution log",
                        lines.joinToString("\n")
                    )
                )

                Toast.makeText(
                    this,
                    "Copied ${lines.size} log line(s)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )

        buttonRow.addView(
            rowButton("Back") {
                stopLogUiRefresh()
                showMainScreen()
            }
        )

        root.addView(title)
        root.addView(infoBox)
        root.addView(warningBox)
        root.addView(errorBox)
        root.addView(autoScrollBox)
        root.addView(buttonRow)

        root.addView(
            logScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        setContentView(root)

        // New lines appear while the screen is open. The screen shows at once;
        // the log text is filled in a moment later.
        isLogScreenActive = true
        logText.text = "Loading log..."
        rebuild(pullFirst = true)

        val runnable = object : Runnable {
            override fun run() {
                if (!isLogScreenActive) {
                    return
                }

                try {
                    poll()
                } catch (_: Throwable) {
                    // keep the screen alive
                }

                handler.postDelayed(this, 1000L)
            }
        }

        logUiRefreshRunnable = runnable
        handler.postDelayed(runnable, 1000L)
    }

    private fun stopLogUiRefresh() {
        isLogScreenActive = false

        logUiRefreshRunnable?.let { runnable ->
            handler.removeCallbacks(runnable)
        }

        logUiRefreshRunnable = null
    }

    // Remembers the global DHT / PEX / LSD switch so it survives a restart
    // (TorrentService sends an "off" choice back to the engine on start).
    private fun saveNetworkFeature(name: String, enabled: Boolean) {
        getSharedPreferences("network_features", MODE_PRIVATE)
            .edit()
            .putBoolean(name, enabled)
            .apply()
    }

    // Re-applies the Protocol encryption button colours (set by buildEncryptionSection,
    // called every second while the Network Features screen is open).
    private var encryptionColorsRefresh: (() -> Unit)? = null

    private fun showNetworkFeaturesScreen(scrollToButtons: Boolean = false) {
        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()

        TorrentNative.startSession(getGlobalSaveFolder())

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Network Features"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val statusText = TextView(this).apply {
            text = buildNetworkFeaturesColoredText()
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 16)
        }

        // Colours the Enable / Disable buttons from the saved on/off choice
        // (set once the buttons exist, further down).
        var updateFeatureColors: () -> Unit = {}

        fun refreshStatus() {
            statusText.text = buildNetworkFeaturesColoredText()
            updateFeatureColors()
        }

        encryptionColorsRefresh = null
        startNetworkFeaturesAutoRefresh(statusText) {
            updateFeatureColors()
            encryptionColorsRefresh?.invoke()
        }

        val dhtRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val enableDht = Button(this).apply {
            text = "Enable DHT"
            setOnClickListener {
                saveNetworkFeature("dht", true)
                TorrentNative.setDhtEnabled(true)
                refreshStatus()
                Toast.makeText(this@MainActivity, "DHT enabled", Toast.LENGTH_SHORT).show()
            }
        }

        val disableDht = Button(this).apply {
            text = "Disable DHT"
            setOnClickListener {
                saveNetworkFeature("dht", false)
                TorrentNative.setDhtEnabled(false)
                refreshStatus()
                Toast.makeText(this@MainActivity, "DHT disabled", Toast.LENGTH_SHORT).show()
            }
        }

        TabIcons.apply(enableDht, "dht")
        TabIcons.apply(disableDht, "poweroff")

        dhtRow.addView(enableDht)
        dhtRow.addView(disableDht)

        val pexRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val enablePex = Button(this).apply {
            text = "Enable PEX"
            setOnClickListener {
                saveNetworkFeature("pex", true)
                TorrentNative.setPexEnabled(true)
                refreshStatus()
                Toast.makeText(this@MainActivity, "PEX enabled", Toast.LENGTH_SHORT).show()
            }
        }

        val disablePex = Button(this).apply {
            text = "Disable PEX"
            setOnClickListener {
                saveNetworkFeature("pex", false)
                TorrentNative.setPexEnabled(false)
                refreshStatus()
                Toast.makeText(this@MainActivity, "PEX disabled", Toast.LENGTH_SHORT).show()
            }
        }

        TabIcons.apply(enablePex, "pex")
        TabIcons.apply(disablePex, "poweroff")

        pexRow.addView(enablePex)
        pexRow.addView(disablePex)

        val lsdRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val enableLsd = Button(this).apply {
            text = "Enable LSD"
            setOnClickListener {
                saveNetworkFeature("lsd", true)
                TorrentNative.setLsdEnabled(true)
                refreshStatus()
                Toast.makeText(this@MainActivity, "LSD enabled", Toast.LENGTH_SHORT).show()
            }
        }

        val disableLsd = Button(this).apply {
            text = "Disable LSD"
            setOnClickListener {
                saveNetworkFeature("lsd", false)
                TorrentNative.setLsdEnabled(false)
                refreshStatus()
                Toast.makeText(this@MainActivity, "LSD disabled", Toast.LENGTH_SHORT).show()
            }
        }

        TabIcons.apply(enableLsd, "lsd")
        TabIcons.apply(disableLsd, "poweroff")

        lsdRow.addView(enableLsd)
        lsdRow.addView(disableLsd)

        // Contact every tracker at once instead of only the first working tier.
        val announceAllRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val enableAnnounceAll = Button(this).apply {
            text = "Announce to all trackers: On"
            setOnClickListener {
                saveNetworkFeature("announce_all", true)
                TorrentNative.setAnnounceToAllEnabled(true)
                refreshStatus()
                Toast.makeText(this@MainActivity, "Announcing to all trackers", Toast.LENGTH_SHORT).show()
            }
        }

        val disableAnnounceAll = Button(this).apply {
            text = "Off"
            setOnClickListener {
                saveNetworkFeature("announce_all", false)
                TorrentNative.setAnnounceToAllEnabled(false)
                refreshStatus()
                Toast.makeText(this@MainActivity, "Announcing to the first working tier only", Toast.LENGTH_SHORT).show()
            }
        }

        TabIcons.apply(enableAnnounceAll, "announce")
        TabIcons.apply(disableAnnounceAll, "poweroff")

        announceAllRow.addView(enableAnnounceAll)
        announceAllRow.addView(disableAnnounceAll)

        // DHT / PEX / LSD / Announce-to-all buttons: when a feature is ON its Enable button's
        // whole text turns green, when it is OFF its Disable button's whole
        // text turns red; the other button keeps the normal theme colour.
        val featureButtons = listOf(
            Triple("dht", enableDht, disableDht),
            Triple("pex", enablePex, disablePex),
            Triple("lsd", enableLsd, disableLsd),
            Triple("announce_all", enableAnnounceAll, disableAnnounceAll)
        )
        // The theme restyles every plain button after the first layout pass and
        // resets its text colour, so the "normal" colour is read from the Refresh
        // button (restyled the same way) at the time the colours are applied,
        // and the colours are applied again once that pass has run.
        val fallbackButtonText = enableDht.textColors
        var referenceButton: Button? = null
        // Mark the buttons so the theme restyle leaves their text colour alone.
        for ((_, enableBtn, disableBtn) in featureButtons) {
            enableBtn.tag = "keep_text_color"
            disableBtn.tag = "keep_text_color"
        }
        // The plain label of every button, so the active one can be shown in
        // [brackets] (like the Protocol encryption buttons) as well as in colour.
        val plainLabels = HashMap<Button, String>()
        for ((_, enableBtn, disableBtn) in featureButtons) {
            plainLabels[enableBtn] = enableBtn.text.toString()
            plainLabels[disableBtn] = disableBtn.text.toString()
        }
        fun setActiveLabel(button: Button, active: Boolean) {
            val plain = plainLabels[button] ?: return
            val wanted = if (active) "[" + plain + "]" else plain
            if (button.text.toString() != wanted) button.text = wanted
        }
        updateFeatureColors = {
            val normalButtonText = normalButtonTextColors()
            val prefs = getSharedPreferences("network_features", MODE_PRIVATE)
            for ((key, enableBtn, disableBtn) in featureButtons) {
                val on = prefs.getBoolean(key, true)
                if (on) {
                    enableBtn.setTextColor(Color.parseColor("#00E676"))
                    disableBtn.setTextColor(normalButtonText)
                } else {
                    enableBtn.setTextColor(normalButtonText)
                    disableBtn.setTextColor(Color.parseColor("#FF1744"))
                }
                setActiveLabel(enableBtn, on)
                setActiveLabel(disableBtn, !on)
            }
        }
        updateFeatureColors()

        val refreshButton = Button(this).apply {
            text = "Refresh"
            setOnClickListener {
                refreshStatus()
            }
        }
        referenceButton = refreshButton

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                stopNetworkFeaturesAutoRefresh()
                showMainScreen()
            }
        }

        root.addView(title)
        root.addView(statusText)
        root.addView(dhtRow)
        root.addView(pexRow)
        root.addView(lsdRow)
        root.addView(announceAllRow)
        root.addView(buildEncryptionSection { referenceButton?.textColors })
        root.addView(refreshButton)
        root.addView(backButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(outerScroll)

        // After the first layout pass (which restyles the buttons), put the
        // on/off colours back so the screen shows each feature's state as soon
        // as it opens, not only after a button is pressed.
        outerScroll.viewTreeObserver.addOnGlobalLayoutListener(
            object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    if (outerScroll.viewTreeObserver.isAlive) {
                        outerScroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    }
                    outerScroll.post { updateFeatureColors() }
                    outerScroll.postDelayed({ updateFeatureColors() }, 150L)
                    outerScroll.postDelayed({ updateFeatureColors() }, 500L)
                }
            }
        )

        // Opened from the bottom DHT / PEX / LSD bar: jump straight down to
        // the Enable / Disable buttons instead of showing the top.
        if (scrollToButtons) {
            outerScroll.post { outerScroll.fullScroll(android.view.View.FOCUS_DOWN) }
            outerScroll.postDelayed({ outerScroll.fullScroll(android.view.View.FOCUS_DOWN) }, 200L)
        }
    }

    // Protocol encryption (like qBittorrent's "Encryption mode"), shown on the
    // Network Features screen. It hides BitTorrent traffic from ISPs that
    // throttle it; it does not hide your IP address or make you anonymous.
    private fun buildEncryptionSection(
        referenceTextColors: () -> android.content.res.ColorStateList? = { null }
    ): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 24, 0, 8)
        }

        val heading = TextView(this).apply {
            text = "Protocol encryption"
            textSize = 18f
            setTextColor(Color.WHITE)
        }

        TabIcons.apply(heading, "encryption", 26, 10, true)

        val info = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 8)
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val modeButtons = mutableListOf<Button>()
        var normalModeTextColors: android.content.res.ColorStateList? = null

        fun describe(mode: Int): String {
            return when (mode) {
                1 -> "Require: only encrypted peer connections are used. Peers without encryption are refused, so you may find fewer peers."
                2 -> "Disable: peer connections are never encrypted."
                else -> "Allow (default): connections are encrypted when the other peer supports it, otherwise they stay plain."
            }
        }

        fun refreshInfo() {
            val mode = EngineExtras.loadEncryptionMode(this)

            info.text =
                "Current mode: ${EngineExtras.encryptionLabel(mode)}\n" +
                        describe(mode) +
                        "\nA change applies to new connections."

            // The chosen mode's whole text is coloured: Allow green,
            // Require amber, Disable red. The other two keep the theme colour.
            val selectedColors = listOf("#00E676", "#FFB300", "#FF1744")
            for ((index, button) in modeButtons.withIndex()) {
                button.text = if (index == mode) {
                    "[${EngineExtras.encryptionLabel(index)}]"
                } else {
                    EngineExtras.encryptionLabel(index)
                }
                if (index == mode) {
                    button.setTextColor(Color.parseColor(selectedColors[index.coerceIn(0, 2)]))
                } else if (index == 0) {
                    // Allow when not chosen: back to the normal theme colour
                    button.setTextColor(normalButtonTextColors())
                } else if (index == 2) {
                    // Disable when not chosen: a deeper red, like its icon
                    button.setTextColor(Color.parseColor("#E53935"))
                } else {
                    // Require when not chosen: a deeper blue, like its icon
                    button.setTextColor(Color.parseColor("#2D8CFF"))
                }
            }
        }

        for (mode in 0..2) {
            val button = Button(this).apply {
                text = EngineExtras.encryptionLabel(mode)
                tag = "keep_text_color"

                setOnClickListener {
                    EngineExtras.saveEncryptionMode(this@MainActivity, mode)

                    try {
                        EngineExtras.setEncryptionMode(mode)
                    } catch (e: Throwable) {
                        AppLog.error(
                            "Could not change the encryption mode: " +
                                    e.javaClass.simpleName + " " + (e.message ?: "")
                        )
                    }

                    refreshInfo()

                    Toast.makeText(
                        this@MainActivity,
                        "Encryption: ${EngineExtras.encryptionLabel(mode)}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            // Allow = green check, Require = checklist, Disable = red X
            TabIcons.apply(
                button,
                when (mode) {
                    0 -> "check"
                    1 -> "checklist"
                    else -> "selectnone"
                },
                18,
                6
            )

            modeButtons.add(button)
            row.addView(button)
        }

        section.addView(heading)
        section.addView(info)
        section.addView(row)

        refreshInfo()
        encryptionColorsRefresh = { refreshInfo() }

        // The theme restyles plain buttons after the first layout pass and resets
        // their text colour; apply the chosen mode's colours again afterwards so
        // they show as soon as the screen opens.
        section.viewTreeObserver.addOnGlobalLayoutListener(
            object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    if (section.viewTreeObserver.isAlive) {
                        section.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    }
                    section.post {
                        referenceTextColors()?.let { normalModeTextColors = it }
                        refreshInfo()
                    }
                }
            }
        )

        return section
    }

    private fun buildNetworkFeaturesText(): String {
        TorrentNative.startSession(getGlobalSaveFolder())

        val networkStatus = try {
            TorrentNative.getNetworkFeaturesStatus()
        } catch (e: Throwable) {
            buildString {
                append("Network Features\n\n")
                append("DHT: Unknown\n")
                append("DHT nodes: --\n")
                append("DHT torrents: --\n\n")
                append("PEX: Unknown\n")
                append("PEX peers: --\n\n")
                append("LSD: Unknown")
            }
        }

        return StringBuilder()
            .append(networkStatus)
            .append("\n\n")
            .append("DHT helps find peers without trackers.\n")
            .append("PEX lets peers exchange more peer addresses.\n")
            .append("LSD finds peers on the same local network.")
            .toString()
    }

    private fun buildNetworkFeaturesColoredText(): android.text.SpannableStringBuilder {
        TorrentNative.startSession(getGlobalSaveFolder())

        val networkStatus = try {
            buildString {
                append("Network Features\n\n")
                append(TorrentNative.getDhtStatus())
                append("\n\n")
                append(TorrentNative.getPexStatus())
                append("\n\n")
                append(TorrentNative.getLsdStatus())
                append("\n\n")
                append(TorrentNative.getAnnounceToAllStatus())
            }
        } catch (e: Throwable) {
            buildString {
                append("Network Features\n\n")
                append("DHT: Unknown\n")
                append("DHT nodes: --\n")
                append("DHT torrents: --\n\n")
                append("PEX: Unknown\n")
                append("PEX peers: --\n\n")
                append("LSD: Unknown")
            }
        }

        val builder = android.text.SpannableStringBuilder()
        val lines = networkStatus.lines()

        for (line in lines) {
            if (line.isBlank()) {
                builder.append("\n")
            } else {
                appendColoredFeatureLine(builder, line)
            }
        }

        builder.append("\n")
        builder.append("Green = enabled / active / working\n")
        builder.append("Red = disabled / inactive / failed\n")
        builder.append("Yellow = waiting / unknown / zero\n\n")
        builder.append("DHT nodes shows how many DHT contacts libtorrent knows.\n")
        builder.append("DHT torrents shows if DHT is active for torrents.\n")
        builder.append("PEX peers shows peer exchange availability/discovery.\n")
        builder.append("LSD shows local network discovery status.\n")
        builder.append("Announce to all trackers contacts every tracker at once, not just the first working tier.")

        return builder
    }

    private fun appendColoredFeatureLine(
        builder: android.text.SpannableStringBuilder,
        line: String
    ) {
        val start = builder.length
        builder.append(line)
        val end = builder.length

        val lower = line.lowercase()

        val color = when {
            lower.contains("disabled") ||
                    lower.contains("inactive") ||
                    lower.contains("failed") ||
                    lower.contains("off") -> {
                Color.parseColor("#FF5252")
            }

            lower.contains("enabled") ||
                    lower.contains("active") ||
                    lower.contains("success") ||
                    lower.contains("working") ||
                    lower.contains("peers: enabled") ||
                    lower.contains("lsd: enabled") -> {
                Color.parseColor("#00E676")
            }

            Regex("nodes:\\s*[1-9]\\d*").containsMatchIn(lower) ||
                    Regex("peers.*:\\s*[1-9]\\d*").containsMatchIn(lower) -> {
                Color.parseColor("#00E676")
            }

            lower.contains("unknown") ||
                    lower.contains("waiting") ||
                    lower.contains("--") ||
                    lower.contains(": 0") -> {
                Color.parseColor("#FFD54F")
            }

            else -> {
                Color.WHITE
            }
        }

        builder.setSpan(
            android.text.style.ForegroundColorSpan(color),
            start,
            end,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        builder.append("\n")
    }

    private fun startNetworkFeaturesAutoRefresh(statusText: TextView, onTick: () -> Unit = {}) {
        stopNetworkFeaturesAutoRefresh()

        isNetworkFeaturesScreenActive = true

        val runnable = object : Runnable {
            override fun run() {
                if (!isNetworkFeaturesScreenActive) {
                    return
                }

                try {
                    statusText.text = buildNetworkFeaturesColoredText()
                } catch (_: Throwable) {
                    // Keep the screen alive even if native status is temporarily unavailable.
                }

                // The theme repaints button text white after layout passes, which
                // wipes the green/red on/off colours; put them back every tick.
                try {
                    onTick()
                } catch (_: Throwable) {
                }

                handler.postDelayed(this, 1000L)
            }
        }

        networkFeaturesRefreshRunnable = runnable
        handler.postDelayed(runnable, 1000L)
    }

    private fun stopNetworkFeaturesAutoRefresh() {
        isNetworkFeaturesScreenActive = false

        networkFeaturesRefreshRunnable?.let { runnable ->
            handler.removeCallbacks(runnable)
        }

        networkFeaturesRefreshRunnable = null
    }

    // ------------------------------------------------- Feature 4: Connection

    // Feature 3: Sequential Download & First/Last Piece Priority - same
    // prefs files TorrentService reads from on restore, keyed the same
    // way (normalizeHashForDateKey matches TorrentService's own
    // normalizeHashForKey exactly).
    private fun sequentialDownloadPrefs() =
        getSharedPreferences("sequential_download", MODE_PRIVATE)

    private fun firstLastPriorityPrefs() =
        getSharedPreferences("firstlast_priority", MODE_PRIVATE)

    // Bug fix: backs the torrent list's Filter and Sort choices (see
    // activeFilter/sortMode above), so they survive the app being closed
    // and reopened instead of silently resetting to "All"/"None".
    private fun torrentListViewPrefs() =
        getSharedPreferences("torrent_list_view", MODE_PRIVATE)

    // Feature 1: Speed Control (global limits + per-torrent override,
    // no scheduling) - same prefs files TorrentService reads from.
    // Stored in bytes/second (what the native calls take); the UI
    // itself works in KB/s, converting at the boundary.
    private fun globalSpeedLimitPrefs() =
        getSharedPreferences("global_speed_limits", MODE_PRIVATE)

    private fun torrentSpeedLimitPrefs() =
        getSharedPreferences("torrent_speed_limits", MODE_PRIVATE)

    // Low Disk Space Warning - same prefs file TorrentService reads from
    // for its own periodic check. Warn-only: this never blocks an add.
    private fun storageSettingsPrefs() =
        getSharedPreferences("storage_settings", MODE_PRIVATE)

    private fun getLowSpaceThresholdMb(): Int {
        return storageSettingsPrefs().getInt("low_space_threshold_mb", 500)
    }

    private fun getLowSpaceThresholdBytes(): Long {
        return getLowSpaceThresholdMb().toLong() * 1024L * 1024L
    }

    // ------------------------------------------------- Feature 5: Custom Save Folder
    // Same two prefs files TorrentService reads from: a global default
    // folder (used by any torrent with no override) and a per-torrent
    // override keyed by info-hash, same key format as the other
    // per-torrent prefs above (normalizeHashForDateKey).

    private fun saveFolderPrefs() =
        getSharedPreferences("save_folder_settings", MODE_PRIVATE)

    private fun getGlobalSaveFolder(): String =
        saveFolderPrefs().getString("global_save_path", savePath) ?: savePath

    private fun setGlobalSaveFolder(path: String) {
        saveFolderPrefs().edit().putString("global_save_path", path).apply()
    }

    private fun torrentSaveFolderPrefs() =
        getSharedPreferences("torrent_save_folders", MODE_PRIVATE)

    private fun getSavedSaveFolderForHash(hash: String): String? {
        if (hash.isBlank()) return null
        return torrentSaveFolderPrefs().getString(normalizeHashForDateKey(hash), null)
    }

    private fun saveSaveFolderForHash(hash: String, path: String) {
        if (hash.isBlank() || path.isBlank()) return
        torrentSaveFolderPrefs().edit()
            .putString(normalizeHashForDateKey(hash), path)
            .apply()
    }

    // Gates a "Download..." button's action behind a low-disk-space
    // check. If "Ignore low storage space" is checked, or there's
    // nothing to warn about (including a storage read error - never
    // block an add over that), onContinue runs immediately with no
    // dialog. Otherwise shows a Continue/Cancel dialog; Cancel simply
    // leaves the user on the same screen having done nothing.
    //
    // targetPath defaults to the global save folder, but Feature 5 lets a
    // screen pass the folder the torrent will actually land in (a custom
    // per-torrent folder), so the free-space check reflects where the
    // files are really going.
    // Layout helpers for the two file-selection screens: two buttons side by
    // side, a thin divider, and a bottom block that scrolls on its own if it
    // ever gets taller than half the screen (so the file list always keeps
    // room).
    // A checkbox whose label starts with a small coloured picture (used for
    // the three options on the file-selection screens).
    private fun optionCheckBox(label: String, icon: String): CheckBox {
        return CheckBox(this).apply {
            val d = TabIcons.inlineDrawable(this, icon, 22)
            if (d != null) {
                val sb = android.text.SpannableStringBuilder("\uFFFC  ")
                sb.setSpan(
                    CenteredImageSpan(d), 0, 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.append(label)
                text = sb
            } else {
                text = label
            }
            setTextColor(Color.WHITE)
            isChecked = false
        }
    }

    private fun buttonPairRow(a: android.view.View, b: android.view.View): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(a, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun pinnedDivider(): android.view.View {
        return android.view.View(this).apply {
            setBackgroundColor(outlineColor())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                3
            ).apply { setMargins(0, 8, 0, 8) }
        }
    }

    private fun cappedScroll(content: android.view.View): ScrollView {
        val activity = this
        val scrollView = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = (activity.resources.displayMetrics.heightPixels * 0.5f).toInt()
                super.onMeasure(
                    widthMeasureSpec,
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        cap,
                        android.view.View.MeasureSpec.AT_MOST
                    )
                )
            }
        }
        scrollView.addView(content)
        return scrollView
    }

    private fun confirmLowDiskSpaceThenRun(
        ignoreLowSpace: Boolean,
        targetPath: String = getGlobalSaveFolder(),
        neededBytes: Long = 0L,
        stream: Boolean = false,
        onContinue: () -> Unit
    ) {
        if (ignoreLowSpace) {
            onContinue()
            return
        }

        val free = try {
            StatFs(targetPath).availableBytes
        } catch (_: Throwable) {
            onContinue()
            return
        }

        // Warn when the download would push free space under the low-space
        // limit (not only when free space is already under it).
        if (free - neededBytes >= getLowSpaceThresholdBytes()) {
            onContinue()
            return
        }

        val needText = if (neededBytes > 0L) {
            if (stream) " The files you selected need ${formatSize(neededBytes)}."
            else " This download needs ${formatSize(neededBytes)}."
        } else ""

        val message = if (stream) {
            "Only ${formatSize(free)} free on this device.$needText " +
                    "Streaming downloads all of them, so it may fail if space runs out. Stream anyway?"
        } else {
            "Only ${formatSize(free)} free on this device.$needText " +
                    "This download may fail if space runs out. Continue anyway?"
        }

        IconDialogBuilder(this)
            .setIcon(TabIcons.inlineDrawable(TextView(this), "lowstorage", 32))
            .setTitle("Low Disk Space")
            .setMessage(message)
            .setPositiveButton(if (stream) "Stream anyway" else "Continue") { _, _ -> onContinue() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------- Feature 5: Custom Save Folder
    // Shared folder browser/creator - used by the global Save Folder
    // screen, all three add-time screens, and the per-torrent "Change"
    // button on the Details screen. Lets the user navigate anywhere on
    // device storage (TorrentOr already holds MANAGE_EXTERNAL_STORAGE) and
    // create new folders; it never deletes, renames or moves anything by
    // itself - the caller decides what onPicked does with the chosen path.
    // Folder lists seen before, so the folder picker can show them at once (main thread only).
    private val folderListCache = HashMap<String, List<File>>()

    /** Lists a folder in the background ahead of time so the folder picker opens instantly. */
    private fun warmFolderList(path: String) {
        Thread {
            try {
                val d = File(path)
                val dir = if (d.absolutePath != "/" && d.absolutePath != "/storage" && d.isDirectory && d.canRead()) d else File("/storage/emulated/0")
                val l = dir.listFiles { f -> f.isDirectory }?.sortedBy { it.name.lowercase() } ?: emptyList()
                runOnUiThread { folderListCache[dir.absolutePath] = l }
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun showFolderPickerDialog(startPath: String, onPicked: (String) -> Unit) {
        // Android does not let apps list "/" or "/storage", so a picker that
        // starts there would show no folders at all and could never leave.
        // Start at internal storage instead whenever the folder is one of those,
        // is missing, or cannot be read.
        var currentDir = File(startPath).let {
            val unreadable = it.absolutePath == "/" || it.absolutePath == "/storage" ||
                !it.isDirectory || !it.canRead()
            if (unreadable) File("/storage/emulated/0") else it
        }

        // Bug fix: this used to dismiss() the whole AlertDialog and build a
        // brand new one on every single "Up"/subfolder tap. Tearing down and
        // recreating a dialog window that fast crashed the app on some
        // devices. Now there is exactly one dialog - navigation just swaps
        // out its content views in place (pathText + folderListLayout),
        // never touching the dialog window itself.
        val pathText = TextView(this).apply {
            setPadding(0, 0, 0, 16)
            setTextIsSelectable(true)
        }

        val folderListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // This dialog (used for the default save folder and for a single
        // torrent's save folder) uses white button text; the arrows stay blue.
        val pickerBlue = Color.WHITE
        // A clear teal tint over the whole button from the moment a finger
        // touches it, kept for a moment after it lifts so a quick tap is still
        // seen. (Android's own pressed state is delayed inside a scrolling list
        // and lasts only a few milliseconds, so it was not visible.)
        // asBackground: draw the tint as the button's background instead of on top
        // of it (used for the flat dialog buttons, where the on-top version
        // did not show).
        fun pressTint(
            b: Button,
            tintColor: Int = Color.argb(0xB0, 0x4F, 0xD1, 0xC5),
            asBackground: Boolean = false
        ) {
            val tint = android.graphics.drawable.GradientDrawable().apply {
                setColor(tintColor)
                cornerRadius = 8f * resources.displayMetrics.density
            }
            val clear = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            if (asBackground) b.background = clear
            var clearTint: Runnable? = null
            b.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        clearTint?.let { v.removeCallbacks(it) }
                        if (asBackground) v.background = tint else v.foreground = tint
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        clearTint?.let { v.removeCallbacks(it) }
                        val r = Runnable {
                            if (asBackground) v.background = clear else v.foreground = null
                        }
                        clearTint = r
                        v.postDelayed(r, 180L)
                    }
                }
                false
            }
        }

        fun styleBlue(b: Button) {
            b.tag = "keep_text_color"
            b.setTextColor(pickerBlue)
            pressTint(b)
        }

        // Feature: Back/Forward folder history, browser-style. "Up" only
        // ever moves one level toward the root, so once you've gone up
        // past a folder you picked, there was no way back to it short of
        // walking all the way back down by hand. These two stacks record
        // where you've been so Back/Forward can jump straight there.
        val backStack = mutableListOf<File>()
        val forwardStack = mutableListOf<File>()

        // Real arrow pictures instead of the text characters "<" and ">".
        val backButton = Button(this).apply {
            text = ""
            contentDescription = "Back"
            TabIcons.apply(this, "arrowleftb", 26, 0)
            styleBlue(this)
        }
        val forwardButton = Button(this).apply {
            text = ""
            contentDescription = "Forward"
            TabIcons.apply(this, "arrowrightb", 26, 0)
            styleBlue(this)
        }

        var listToken = 0
        fun refreshContents() {
            try {
                pathText.text = currentDir.absolutePath
                folderListLayout.removeAllViews()

                backButton.isEnabled = backStack.isNotEmpty()
                forwardButton.isEnabled = forwardStack.isNotEmpty()
                backButton.alpha = if (backButton.isEnabled) 1f else 0.4f
                forwardButton.alpha = if (forwardButton.isEnabled) 1f else 0.4f

                val parent = currentDir.parentFile
                if (parent != null) {
                    val upRow = Button(this).apply {
                        text = "Up"
                        TabIcons.apply(this, "arrowupb", 22, 8)
                        styleBlue(this)
                        setOnClickListener {
                            backStack.add(currentDir)
                            forwardStack.clear()
                            currentDir = parent
                            refreshContents()
                        }
                    }
                    folderListLayout.addView(upRow)
                }

                // Listing a big folder (thousands of files) on the main thread made
                // the dialog slow to open, so list in the background and fill the
                // rows in when ready.
                val myToken = ++listToken
                val dirToList = currentDir
                val loading = TextView(this).apply {
                    text = "Loading…"
                    setPadding(0, 8, 0, 8)
                }
                // Folders seen before are shown at once; the fresh listing then replaces them if it differs.
                val cachedList = folderListCache[dirToList.absolutePath]
                val showedCache = cachedList != null
                var shown: List<File> = emptyList()
                lateinit var showFolders: (List<File>) -> Unit
                if (showedCache) {
                    Handler(Looper.getMainLooper()).post {
                        if (myToken == listToken && !isFinishing) showFolders(cachedList!!)
                    }
                } else {
                    folderListLayout.addView(loading)
                }
                showFolders = { subFolders ->
                        shown = subFolders
                        folderListLayout.removeAllViews()
                        val parent2 = dirToList.parentFile
                        if (parent2 != null) {
                            val upRow2 = Button(this).apply {
                                text = "Up"
                                TabIcons.apply(this, "arrowupb", 22, 8)
                                styleBlue(this)
                                setOnClickListener {
                                    backStack.add(currentDir)
                                    forwardStack.clear()
                                    currentDir = parent2
                                    refreshContents()
                                }
                            }
                            folderListLayout.addView(upRow2)
                        }
                        if (subFolders.isEmpty()) {
                            folderListLayout.addView(TextView(this).apply {
                                text = "No subfolders here"
                                setPadding(0, 8, 0, 8)
                            })
                        }
                        for (folder in subFolders) {
                            val row = Button(this).apply {
                                text = folder.name
                                styleBlue(this)
                                setOnClickListener {
                                    backStack.add(currentDir)
                                    forwardStack.clear()
                                    currentDir = folder
                                    refreshContents()
                                }
                            }
                            folderListLayout.addView(row)
                        }
                }
                Thread {
                    val fresh = try {
                        dirToList.listFiles { f -> f.isDirectory }
                            ?.sortedBy { it.name.lowercase() }
                            ?: emptyList()
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    runOnUiThread {
                        folderListCache[dirToList.absolutePath] = fresh
                        if (myToken != listToken || isFinishing) return@runOnUiThread
                        if (!showedCache || shown.map { it.name } != fresh.map { it.name }) showFolders(fresh)
                    }
                }.start()
            } catch (e: Throwable) {
                // Belt-and-braces: never let a folder-browsing hiccup take
                // the whole app down, just show what we can.
                Toast.makeText(
                    this,
                    "Could not open that folder: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        backButton.setOnClickListener {
            if (backStack.isNotEmpty()) {
                forwardStack.add(currentDir)
                currentDir = backStack.removeAt(backStack.size - 1)
                refreshContents()
            }
        }

        forwardButton.setOnClickListener {
            if (forwardStack.isNotEmpty()) {
                backStack.add(currentDir)
                currentDir = forwardStack.removeAt(forwardStack.size - 1)
                refreshContents()
            }
        }

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 8)
            addView(backButton)
            addView(forwardButton)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        val scroll = ScrollView(this).apply {
            addView(folderListLayout)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                800
            )
        }

        root.addView(navRow)
        root.addView(pathText)
        root.addView(scroll)

        refreshContents()

        // AlertDialog dismisses on any button tap by default, which used to
        // close this whole picker the moment "New Folder" was tapped.
        // Overriding the neutral button's listener after show() keeps this
        // dialog open for New Folder.
        val dialog = IconDialogBuilder(this)
            .setTitle("Choose Folder")
            .setView(root)
            .setPositiveButton("Use This Folder") { _, _ ->
                onPicked(currentDir.absolutePath)
            }
            .setNeutralButton("New Folder", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.show()

        // Use This Folder and Cancel normally close the dialog the instant the
        // finger lifts, so Android's own teal press colour could hardly be
        // seen. Wait a moment first.
        var closing = false
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { v ->
            if (closing) return@setOnClickListener
            closing = true
            v.postDelayed({
                dialog.dismiss()
                onPicked(currentDir.absolutePath)
            }, 220L)
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { v ->
            if (closing) return@setOnClickListener
            closing = true
            v.postDelayed({ dialog.dismiss() }, 220L)
        }

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            showCreateFolderDialog(currentDir) { newFolder ->
                // Land inside the folder just created, instead of leaving
                // the user to find it by hand.
                backStack.add(currentDir)
                forwardStack.clear()
                currentDir = newFolder
                refreshContents()
            }
        }
    }

    private fun showCreateFolderDialog(parentDir: File, onCreated: (File) -> Unit) {
        val input = EditText(this).apply {
            hint = "Folder name"
        }

        IconDialogBuilder(this)
            .setTitle("New Folder")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()

                if (name.isBlank() || name.contains("/") || name.contains("\\")) {
                    Toast.makeText(this, "Enter a valid folder name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                val newFolder = File(parentDir, name)

                val created = try {
                    newFolder.exists() || newFolder.mkdirs()
                } catch (_: Throwable) {
                    false
                }

                Toast.makeText(
                    this,
                    if (created) "Folder created" else "Could not create folder",
                    Toast.LENGTH_SHORT
                ).show()

                if (created) {
                    onCreated(newFolder)
                }
            }
            .setNegativeButton("Cancel", null)
            .showTracked()
    }

    // Used from the add-time file-selection screens (magnet metadata,
    // magnet file selection, .torrent file selection) where the user
    // can opt in to Sequential Download before the download even
    // starts. Always persists first, then tries the live native call -
    // for the .torrent-file-picker screen specifically, the torrent
    // handle doesn't exist yet at this point (TorrentService creates it
    // only after receiving the Intent), so the live call is expected to
    // no-op there; TorrentService re-applies every saved piece setting
    // itself each time it handles any action, so it catches up either way.
    private fun applySequentialDownloadForHash(hash: String, enabled: Boolean) {
        if (hash.isBlank()) return

        sequentialDownloadPrefs().edit()
            .putBoolean(normalizeHashForDateKey(hash), enabled)
            .apply()

        try {
            TorrentNative.setSequentialDownload(hash, enabled)
        } catch (_: Throwable) {
            // Not fatal - see note above.
        }
    }

    private fun applyFirstLastForHash(hash: String, enabled: Boolean) {
        if (hash.isBlank()) return

        firstLastPriorityPrefs().edit()
            .putBoolean(normalizeHashForDateKey(hash), enabled)
            .apply()

        try {
            TorrentNative.setFirstLastPiecePriority(hash, enabled)
        } catch (_: Throwable) {
            // Not fatal - the saved choice is applied once metadata is ready.
        }
    }

    private fun connectionPrefs() =
        getSharedPreferences("connection_settings", MODE_PRIVATE)

    // True when the active network is cellular. UPnP/NAT-PMP port mapping
    // cannot work over mobile data (carrier-grade NAT), so the Connection
    // screen shows that plainly instead of letting a real failure alert
    // read like a generic error loop.
    private fun isOnMobileData(): Boolean {
        return try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val network = cm?.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(network) ?: return false

            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        } catch (_: Throwable) {
            false
        }
    }

    // Same text as buildConnectionStatusText(), with the trailing
    // "Auto-refresh" line drawn in amber so it stands out from the status.
    private fun buildConnectionStatusStyled(): CharSequence {
        return withAutoRefreshIcon(buildConnectionStatusText())
    }

    private fun buildConnectionStatusText(): String {
        val body = buildConnectionStatusBody()
        return body.trimEnd() + "\n\nAuto-refresh: Every 1 second"
    }

    private fun buildConnectionStatusBody(): String {
        val native = try {
            TorrentNative.getConnectionStatus()
        } catch (e: Throwable) {
            Log.e("TorrentOrLT", "getConnectionStatus() threw", e)
            return "Could not load connection status: " +
                    "${e.javaClass.simpleName}: ${e.message}"
        }

        if (!isOnMobileData()) {
            return native
        }

        // Replace whatever UPnP/NAT-PMP lines came back with a single,
        // honest line - trying to map a port over mobile data just loops
        // on the same failure, which would otherwise look like a bug.
        val lines = native.lines()
        val kept = StringBuilder()
        var skipping = false

        for (line in lines) {
            if (line.startsWith("UPnP:") || line.startsWith("NAT-PMP:")) {
                skipping = true
                continue
            }

            if (skipping && (line.isBlank() || line.startsWith("Note:"))) {
                skipping = false
                continue
            }

            if (skipping) {
                continue
            }

            kept.append(line).append("\n")
        }

        kept.append("\nUPnP / NAT-PMP: not available on mobile data")

        return kept.toString()
    }

    // Bug fix support: pulls the real, currently-listening port back out of
    // buildConnectionStatusText()'s "Listening port: X" line, so the port
    // input field can show the live random port instead of the saved fixed
    // one while random-port mode is on. Returns null if that line isn't
    // there yet (native status briefly unavailable) rather than guessing.
    private fun extractLiveListenPort(statusText: String): Int? {
        val line = statusText.lineSequence()
            .firstOrNull { it.startsWith("Listening port:") }
            ?: return null

        return line.removePrefix("Listening port:").trim().toIntOrNull()
    }

    private fun showConnectionSettingsScreen() {
        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()

        TorrentNative.startSession(getGlobalSaveFolder())

        val prefs = connectionPrefs()

        var utpIn = prefs.getBoolean("utp_in", true)
        var utpOut = prefs.getBoolean("utp_out", true)
        var tcpIn = prefs.getBoolean("tcp_in", true)
        var tcpOut = prefs.getBoolean("tcp_out", true)
        var upnpEnabled = prefs.getBoolean("upnp_enabled", true)
        var natpmpEnabled = prefs.getBoolean("natpmp_enabled", true)
        var randomPortOnStart = prefs.getBoolean("random_port_on_start", false)
        val savedPort = prefs.getInt("listen_port", 6881)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Connection"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val statusText = TextView(this).apply {
            text = buildConnectionStatusStyled()
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, 16, 0, 16)
        }

        fun refreshStatus() {
            statusText.text = buildConnectionStatusStyled()
        }

        // Applies and persists every toggle together (never just the one
        // that changed), so the saved state and the live session can never
        // drift apart. Native re-validates the uTP/TCP combination too, but
        // checking here first means an invalid tap never has to silently
        // no-op without explanation.
        fun applyAndPersist(label: String) {
            val utpOn = utpIn || utpOut
            val tcpOn = tcpIn || tcpOut

            if (!utpOn && !tcpOn) {
                Toast.makeText(
                    this,
                    "At least one of uTP or TCP must stay enabled",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            prefs.edit()
                .putBoolean("utp_in", utpIn)
                .putBoolean("utp_out", utpOut)
                .putBoolean("tcp_in", tcpIn)
                .putBoolean("tcp_out", tcpOut)
                .putBoolean("upnp_enabled", upnpEnabled)
                .putBoolean("natpmp_enabled", natpmpEnabled)
                .apply()

            try {
                TorrentNative.applyConnectionSettings(
                    utpIn,
                    utpOut,
                    tcpIn,
                    tcpOut,
                    upnpEnabled,
                    natpmpEnabled,
                    prefs.getInt("listen_port", savedPort)
                )
            } catch (e: Throwable) {
                Log.e("TorrentOrLT", "applyConnectionSettings(...) threw", e)
                Toast.makeText(
                    this,
                    "Could not apply connection settings: " +
                            "${e.javaClass.simpleName}: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            // Only the UPnP multicast lock depends on crossing a Service
            // boundary (it's a system resource the Service owns so it keeps
            // working whether or not this screen is open) - everything else
            // above already took effect directly through the native call.
            val intent = Intent(this, TorrentService::class.java)
            intent.putExtra("ACTION", "CONNECTION_SETTINGS_CHANGED")
            intent.putExtra("UPNP_ENABLED", upnpEnabled)
            startTorrentService(intent)

            refreshStatus()
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        }

        fun toggleButton(
            onLabel: String,
            offLabel: String,
            getValue: () -> Boolean,
            setValue: (Boolean) -> Unit
        ): Button {
            lateinit var button: Button

            fun relabel() {
                button.text = if (getValue()) onLabel else offLabel
            }

            button = Button(this).apply {
                setOnClickListener {
                    val newValue = !getValue()
                    setValue(newValue)
                    applyAndPersist(if (newValue) "Enabled" else "Disabled")
                    relabel()
                }
            }

            relabel()
            return button
        }

        val utpInButton = toggleButton(
            "uTP Incoming: On", "uTP Incoming: Off",
            { utpIn }, { utpIn = it }
        )

        val utpOutButton = toggleButton(
            "uTP Outgoing: On", "uTP Outgoing: Off",
            { utpOut }, { utpOut = it }
        )

        val tcpInButton = toggleButton(
            "TCP Incoming: On", "TCP Incoming: Off",
            { tcpIn }, { tcpIn = it }
        )

        val tcpOutButton = toggleButton(
            "TCP Outgoing: On", "TCP Outgoing: Off",
            { tcpOut }, { tcpOut = it }
        )

        val upnpButton = toggleButton(
            "UPnP: On", "UPnP: Off",
            { upnpEnabled }, { upnpEnabled = it }
        )

        val natpmpButton = toggleButton(
            "NAT-PMP: On", "NAT-PMP: Off",
            { natpmpEnabled }, { natpmpEnabled = it }
        )

        val utpRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        utpRow.addView(utpInButton)
        utpRow.addView(utpOutButton)

        val tcpRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tcpRow.addView(tcpInButton)
        tcpRow.addView(tcpOutButton)

        val portForwardingRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        portForwardingRow.addView(upnpButton)
        portForwardingRow.addView(natpmpButton)

        // Download network: which kind of connection TorrentOr may transfer
        // on. Saved in the same prefs file as the other connection settings;
        // the Service watches the network and pauses/resumes the whole
        // session (it never touches any torrent's own paused state).
        val networkLabel = TextView(this).apply {
            text = "Download over"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 8)
        }

        val networkNote = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, 8, 0, 16)
        }

        fun refreshNetworkNote() {
            val blocked = TorrentService.networkBlockedReason
            networkNote.text =
                "When the phone is on a network that isn't allowed, all " +
                        "downloading and seeding pauses and carries on by " +
                        "itself once an allowed network is available. Your own " +
                        "pause/resume choices are kept.\n\n" +
                        (blocked ?: "Status: transferring normally")
        }

        refreshNetworkNote()

        val networkGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }

        val networkModes = listOf(
            "both" to "Wi-Fi and mobile data",
            "wifi_only" to "Wi-Fi only",
            "mobile_only" to "Mobile data only"
        )

        val currentNetworkMode = prefs.getString("network_mode", "both") ?: "both"

        for ((modeKey, modeLabel) in networkModes) {
            val radio = RadioButton(this).apply {
                id = android.view.View.generateViewId()
                text = modeLabel
                setTextColor(Color.WHITE)
                isChecked = (modeKey == currentNetworkMode)
            }
            radio.tag = modeKey
            networkGroup.addView(radio)
        }

        networkGroup.setOnCheckedChangeListener { group, checkedId ->
            val chosen = group.findViewById<RadioButton>(checkedId)?.tag as? String
                ?: return@setOnCheckedChangeListener

            prefs.edit().putString("network_mode", chosen).apply()

            val intent = Intent(this, TorrentService::class.java)
            intent.putExtra("ACTION", "NETWORK_MODE_CHANGED")
            startTorrentService(intent)

            handler.postDelayed({ refreshNetworkNote() }, 600)
        }

        val portLabel = TextView(this).apply {
            text = "Listening port"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 8)
        }

        // Bug fix: this field used to always show the saved FIXED port
        // ("listen_port"), even while random-port mode was on - so after
        // turning random mode on, it kept showing the old fixed value
        // (often 6881) forever, making it look like randomizing the port
        // did nothing, when the engine was actually listening on a
        // different port the whole time (visible only in the status text
        // above). Now, while random mode is on, this field shows that same
        // live port instead - parsed from the same "Listening port: X"
        // line buildConnectionStatusText() already produces - and falls
        // back to a plain note if that line isn't available yet.
        val portInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(
                if (randomPortOnStart) {
                    extractLiveListenPort(statusText.text.toString())?.toString()
                        ?: "Random - see status above"
                } else {
                    savedPort.toString()
                }
            )
            setTextColor(Color.WHITE)
            isEnabled = !randomPortOnStart
        }

        val randomPortCheckbox = CheckBox(this).apply {
            text = "Use a random port every time the app starts"
            setTextColor(Color.WHITE)
            isChecked = randomPortOnStart

            setOnCheckedChangeListener { _, isChecked ->
                randomPortOnStart = isChecked
                portInput.isEnabled = !isChecked

                prefs.edit()
                    .putBoolean("random_port_on_start", isChecked)
                    .apply()

                if (isChecked) {
                    portInput.setText(
                        extractLiveListenPort(statusText.text.toString())?.toString()
                            ?: "Random - see status above"
                    )

                    Toast.makeText(
                        this@MainActivity,
                        "A new random port will be used next time TorrentOr starts",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    // Bug fix: turning random mode off used to only save
                    // the flag, so the engine kept listening on the random
                    // port until the next restart. It now switches to the
                    // saved fixed port right away. Read fresh from prefs
                    // (not the screen-open snapshot in savedPort).
                    val fixedPort = prefs.getInt("listen_port", 6881)
                    portInput.setText(fixedPort.toString())
                    applyAndPersist("Fixed port $fixedPort applied")
                }
            }
        }

        val applyPortButton = Button(this).apply {
            text = "Apply Port Now"
            setOnClickListener {
                // Bug fix: while random mode is on, the port field shows
                // the live random port (read-only display), so saving it
                // here turned that random port into the "fixed" one.
                if (randomPortOnStart) {
                    Toast.makeText(
                        this@MainActivity,
                        "Turn off the random port option first",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                val typed = portInput.text.toString().trim().toIntOrNull()

                if (typed == null || typed <= 0 || typed > 65535) {
                    Toast.makeText(this@MainActivity, "Enter a port between 1 and 65535", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                prefs.edit().putInt("listen_port", typed).apply()
                applyAndPersist("Listening on port $typed")
            }
        }

        val portNote = TextView(this).apply {
            text = "Changing the port or toggling UPnP/NAT-PMP never pauses, " +
                    "resumes or re-adds any torrent."
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, 8, 0, 16)
        }

        // Keeps the port field in sync with whatever randomPortOnStart is
        // doing right now, same fallback text as the initial setText above.
        fun syncPortInputToLivePort() {
            if (randomPortOnStart) {
                portInput.setText(
                    extractLiveListenPort(statusText.text.toString())?.toString()
                        ?: "Random - see status above"
                )
            }
        }

        val refreshButton = Button(this).apply {
            text = "Refresh"
            setOnClickListener {
                refreshStatus()
                syncPortInputToLivePort()
            }
        }

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                stopConnectionAutoRefresh()
                showMainScreen()
            }
        }

        startConnectionAutoRefresh(statusText) {
            syncPortInputToLivePort()
            refreshNetworkNote()
        }

        root.addView(title)
        root.addView(statusText)
        root.addView(utpRow)
        root.addView(tcpRow)
        root.addView(portForwardingRow)
        root.addView(networkLabel)
        root.addView(networkGroup)
        root.addView(networkNote)
        root.addView(portLabel)
        root.addView(portInput)
        root.addView(randomPortCheckbox)
        root.addView(applyPortButton)
        root.addView(portNote)
        root.addView(refreshButton)
        root.addView(backButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(outerScroll)
    }

    private fun startConnectionAutoRefresh(statusText: TextView, onTick: (() -> Unit)? = null) {
        stopConnectionAutoRefresh()

        isConnectionScreenActive = true

        val runnable = object : Runnable {
            override fun run() {
                if (!isConnectionScreenActive) {
                    return
                }

                try {
                    statusText.text = buildConnectionStatusStyled()
                    onTick?.invoke()
                } catch (_: Throwable) {
                    // Keep the screen alive even if native status is temporarily unavailable.
                }

                handler.postDelayed(this, 1000L)
            }
        }

        connectionRefreshRunnable = runnable
        handler.postDelayed(runnable, 1000L)
    }

    private fun stopConnectionAutoRefresh() {
        isConnectionScreenActive = false

        connectionRefreshRunnable?.let { runnable ->
            handler.removeCallbacks(runnable)
        }

        connectionRefreshRunnable = null
    }

    // Feature 1: Speed Control - global limits only, no scheduling.
    // The UI works in KB/s; everything stored in prefs and sent to
    // native is bytes/second, converted at this boundary.
    // Feature: Web UI - view/control TorrentOr from a browser on the same
    // Wi-Fi/LAN (see WebUiServer.kt). Off by default; this screen is the
    // only place that turns it on, and it requires a username + password
    // before it will start (WebUiServer itself refuses every request
    // until both are set, so there is never an accidentally-open port).
    private fun webUiPrefs() = WebUiServer.webUiPrefs(this)

    // Best-effort local IP, for showing "http://<ip>:<port>" once the
    // server is running - just something to type into another device's
    // browser, not used for anything the server itself depends on.
    private fun getLocalIpAddress(): String? {
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()

            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue

                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (!address.isLoopbackAddress && address is java.net.Inet4Address) {
                        return address.hostAddress
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun showWebUiScreen() {
        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopConnectionAutoRefresh()

        val prefs = webUiPrefs()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Web UI"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val subtitle = TextView(this).apply {
            text = "View and control TorrentOr from a browser on the same " +
                    "Wi-Fi - add magnets, upload .torrent files and choose " +
                    "which files to download, pause/resume/remove torrents. " +
                    "Off by default; needs a username and password before " +
                    "it will turn on. If you change anything below while " +
                    "it's already on, turn it off and back on to apply it."
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val remoteAccessLabel = TextView(this).apply {
            text = "Controlling it from outside your Wi-Fi"
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 4)
        }

        val remoteAccessText = TextView(this).apply {
            text = "Use Tailscale (tailscale.com, free) instead of port forwarding - " +
                    "it works even behind CGNAT, where your ISP doesn't actually give " +
                    "you a forwardable public IP at all. Install the Tailscale app on " +
                    "this device and on whichever phone/computer you'll control it " +
                    "from, and sign in to the same Tailscale account on both. They " +
                    "then get a direct, encrypted connection to each other with no " +
                    "public exposure and nothing to configure on your router.\n\n" +
                    "Open the Tailscale app on THIS device to see its Tailscale IP " +
                    "(something like 100.x.x.x), then enter it below so this screen " +
                    "can show you the full remote address, ready to copy.\n\n" +
                    "The HTTPS option below adds another layer of encryption on top " +
                    "of whatever carries the connection (Wi-Fi or Tailscale) and is " +
                    "worth leaving on either way."
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }

        // Guards against a very easy mistake: "Copy Tailscale Address"
        // copies the FULL built address (scheme:// + ip + :port) to the
        // clipboard, and a later paste into this bare-IP field can
        // easily be that same clipboard content, not a fresh IP. Without
        // this, the address gets rebuilt by wrapping scheme:// / :port
        // around whatever's already here, so each such round-trip adds
        // one more layer ("https://https://ip:8080:8080", and so on).
        // Stripping any existing scheme/port wrapping first makes
        // rebuilding the address idempotent no matter what ends up
        // pasted in. Declared here, before first use below, since
        // Kotlin local functions aren't hoisted across a nested apply{}.
        fun sanitizeTailscaleIp(raw: String): String {
            var value = raw.trim()
            value = value.replace(Regex("^(https?://)+", RegexOption.IGNORE_CASE), "")
            value = value.replace(Regex("(:\\d+)+$"), "")
            return value.trim()
        }

        val tailscaleIpLabel = TextView(this).apply {
            text = "This device's Tailscale IP (optional)"
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 4)
        }

        val tailscaleIpInput = EditText(this).apply {
            hint = "e.g. 100.x.x.x"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            // sanitizeTailscaleIp also cleans up anything already saved
            // from before this fix existed, so a previously-corrupted
            // value self-heals the first time this screen is opened.
            setText(sanitizeTailscaleIp(prefs.getString("tailscale_ip", "") ?: ""))
        }

        // Shown only once a Tailscale IP is entered above - its own
        // selectable address + Copy button, the same pattern as the
        // regular (Wi-Fi) address below.
        val tailscaleAddressInput = TextView(this).apply {
            setTextIsSelectable(true)
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 0)
            visibility = android.view.View.GONE
        }

        val copyTailscaleAddressButton = Button(this).apply {
            text = "Copy Tailscale Address"
            visibility = android.view.View.GONE
        }

        copyTailscaleAddressButton.setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("TorrentOr Web UI (Tailscale)", tailscaleAddressInput.text.toString())
            )
            Toast.makeText(this, "Address copied", Toast.LENGTH_SHORT).show()
        }

        val httpsLabel = TextView(this).apply {
            text = "Use HTTPS"
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 4)
        }

        val httpsCheckbox = CheckBox(this).apply {
            text = "Encrypt the connection (recommended)"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("https", true)
        }

        // Saved as soon as it's changed, not only when "Turn On" is next
        // pressed - otherwise unchecking this while the server is already
        // running (or without restarting it right away) never actually
        // got saved, so the old value came right back the next time the
        // server started, including after fully closing and reopening
        // the app.
        httpsCheckbox.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("https", isChecked).apply()
        }

        val httpsHelpText = TextView(this).apply {
            text = "Each device generates its own private certificate the first " +
                    "time this is turned on - the key for it never leaves the " +
                    "device's secure storage. Since it isn't signed by a public " +
                    "authority, your browser will show a one-time \"not secure\"/" +
                    "\"certificate not trusted\" warning the first time it connects - " +
                    "that's expected, not a sign anything's wrong; choose \"Advanced\" " +
                    "> \"Proceed\" (wording varies by browser)."
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(0, 4, 0, 12)
        }

        val statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }

        // Shows the address as selectable text (tap-and-hold to select/
        // copy) plus an explicit Copy button, so it can be moved to
        // another device without retyping it by hand. A plain TextView,
        // not an EditText - calling setTextIsSelectable(true) on an
        // EditText quietly makes it focusable/editable again regardless
        // of isFocusable = false, which is how a typed-in address (e.g.
        // a Tailscale IP) could get overwritten back to the computed
        // Wi-Fi one on the next refresh; a TextView has no such
        // "selectable also means editable" trap.
        val addressInput = TextView(this).apply {
            setTextIsSelectable(true)
            setTextColor(Color.WHITE)
            visibility = android.view.View.GONE
        }

        val copyAddressButton = Button(this).apply {
            text = "Copy Address"
            visibility = android.view.View.GONE
        }

        copyAddressButton.setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("TorrentOr Web UI", addressInput.text.toString()))
            Toast.makeText(this, "Address copied", Toast.LENGTH_SHORT).show()
        }

        fun refreshStatus() {
            if (WebUiServer.isRunning()) {
                val ip = getLocalIpAddress() ?: "<this device's IP>"
                val scheme = if (WebUiServer.isHttps()) "https" else "http"
                val address = "$scheme://$ip:${WebUiServer.currentPort()}"

                statusText.text = if (WebUiServer.isHttps()) {
                    "Status: ON - open this on another device (expect a one-time " +
                            "certificate warning - see below):"
                } else {
                    "Status: ON - open this on another device on the same Wi-Fi:"
                }

                addressInput.setText(address)
                addressInput.visibility = android.view.View.VISIBLE
                copyAddressButton.visibility = android.view.View.VISIBLE

                val tailscaleIp = sanitizeTailscaleIp(tailscaleIpInput.text.toString())

                if (tailscaleIp.isNotBlank()) {
                    tailscaleAddressInput.setText(
                        "$scheme://$tailscaleIp:${WebUiServer.currentPort()}"
                    )
                    tailscaleAddressInput.visibility = android.view.View.VISIBLE
                    copyTailscaleAddressButton.visibility = android.view.View.VISIBLE
                } else {
                    tailscaleAddressInput.visibility = android.view.View.GONE
                    copyTailscaleAddressButton.visibility = android.view.View.GONE
                }
            } else {
                statusText.text = "Status: OFF"
                addressInput.visibility = android.view.View.GONE
                copyAddressButton.visibility = android.view.View.GONE
                tailscaleAddressInput.visibility = android.view.View.GONE
                copyTailscaleAddressButton.visibility = android.view.View.GONE
            }
        }

        tailscaleIpInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(s: android.text.Editable?) {
                prefs.edit().putString("tailscale_ip", sanitizeTailscaleIp(s?.toString() ?: "")).apply()
                refreshStatus()
            }
        })

        val usernameLabel = TextView(this).apply {
            text = "Username"
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 4)
        }

        val usernameInput = EditText(this).apply {
            setText(prefs.getString("username", "") ?: "")
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
        }

        val passwordLabel = TextView(this).apply {
            text = "Password"
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 4)
        }

        val passwordInput = EditText(this).apply {
            setText(prefs.getString("password", "") ?: "")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
        }

        val portLabel = TextView(this).apply {
            text = "Port"
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 4)
        }

        val portInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("port", 8080).toString())
            setTextColor(Color.WHITE)
        }

        val toggleButton = Button(this).apply {
            setPadding(0, 16, 0, 0)
        }

        fun refreshToggleButton() {
            val running = WebUiServer.isRunning()
            toggleButton.text = if (running) "Turn Off" else "Turn On"
            // Red power icon on Turn Off, green power icon on Turn On.
            TabIcons.apply(toggleButton, if (running) "poweroff" else "poweron")
        }

        toggleButton.setOnClickListener {
            if (WebUiServer.isRunning()) {
                // Stopping the server happens off the UI thread, so the
                // screen never freezes while the socket closes.
                prefs.edit().putBoolean("enabled", false).apply()
                toggleButton.isEnabled = false
                toggleButton.text = "Turning off..."
                Thread {
                    WebUiServer.stop()
                    runOnUiThread {
                        toggleButton.isEnabled = true
                        Toast.makeText(this, "Web UI turned off", Toast.LENGTH_SHORT).show()
                        refreshStatus()
                        refreshToggleButton()
                    }
                }.start()
                return@setOnClickListener
            }

            val username = usernameInput.text.toString().trim()
            val password = passwordInput.text.toString()
            val port = portInput.text.toString().toIntOrNull()

            if (username.isBlank() || password.isBlank()) {
                Toast.makeText(this, "Set a username and password first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (port == null || port !in 1024..65535) {
                Toast.makeText(this, "Enter a port between 1024 and 65535", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val useHttps = httpsCheckbox.isChecked

            prefs.edit()
                .putString("username", username)
                .putString("password", password)
                .putInt("port", port)
                .putBoolean("https", useHttps)
                .apply()

            // Starting (TLS setup, and on the very first HTTPS start the
            // RSA key generation) can take a few seconds, so it runs off
            // the UI thread while the button shows what is happening.
            toggleButton.isEnabled = false
            toggleButton.text = "Turning on..."
            Thread {
                val error = WebUiServer.start(applicationContext, port, useHttps)
                runOnUiThread {
                    toggleButton.isEnabled = true
                    if (error != null) {
                        Toast.makeText(this, "Could not start: $error", Toast.LENGTH_LONG).show()
                    } else {
                        prefs.edit().putBoolean("enabled", true).apply()
                        Toast.makeText(this, "Web UI turned on", Toast.LENGTH_SHORT).show()
                    }
                    refreshStatus()
                    refreshToggleButton()
                }
            }.start()
        }

        refreshStatus()
        refreshToggleButton()

        val backButton = Button(this).apply {
            text = "Back"
            setPadding(0, 16, 0, 0)
            setOnClickListener { showMainScreen() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(statusText)
        root.addView(addressInput)
        root.addView(copyAddressButton)
        root.addView(usernameLabel)
        root.addView(usernameInput)
        root.addView(passwordLabel)
        root.addView(passwordInput)
        root.addView(portLabel)
        root.addView(portInput)
        root.addView(httpsLabel)
        root.addView(httpsCheckbox)
        root.addView(httpsHelpText)
        root.addView(toggleButton)
        root.addView(remoteAccessLabel)
        root.addView(remoteAccessText)
        root.addView(tailscaleIpLabel)
        root.addView(tailscaleIpInput)
        root.addView(tailscaleAddressInput)
        root.addView(copyTailscaleAddressButton)
        root.addView(backButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(outerScroll)
    }

    private fun showSpeedLimitsScreen() {
        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopConnectionAutoRefresh()

        TorrentNative.startSession(getGlobalSaveFolder())

        val prefs = globalSpeedLimitPrefs()
        val savedUploadBytes = prefs.getInt("upload_limit", 0)
        val savedDownloadBytes = prefs.getInt("download_limit", 0)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Speed Limits"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val subtitle = TextView(this).apply {
            text = "Global limits only. Leave a field blank or 0 for unlimited."
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val uploadLabel = TextView(this).apply {
            text = "Upload limit (KB/s)"
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 4)
        }

        val uploadInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "Unlimited"
            setText(
                if (savedUploadBytes > 0) (savedUploadBytes / 1024).toString() else ""
            )
        }

        val downloadLabel = TextView(this).apply {
            text = "Download limit (KB/s)"
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 4)
        }

        val downloadInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "Unlimited"
            setText(
                if (savedDownloadBytes > 0) (savedDownloadBytes / 1024).toString() else ""
            )
        }

        val applyButton = Button(this).apply {
            text = "Apply"
            setOnClickListener {
                val uploadKb = uploadInput.text.toString().toIntOrNull() ?: 0
                val downloadKb = downloadInput.text.toString().toIntOrNull() ?: 0

                val uploadBytes = if (uploadKb > 0) uploadKb * 1024 else 0
                val downloadBytes = if (downloadKb > 0) downloadKb * 1024 else 0

                prefs.edit()
                    .putInt("upload_limit", uploadBytes)
                    .putInt("download_limit", downloadBytes)
                    .apply()

                try {
                    TorrentNative.applyGlobalSpeedLimits(uploadBytes, downloadBytes)
                    Toast.makeText(
                        this@MainActivity,
                        "Speed limits applied",
                        Toast.LENGTH_SHORT
                    ).show()
                } catch (e: Throwable) {
                    Log.e("TorrentOrLT", "applyGlobalSpeedLimits(...) threw", e)
                    Toast.makeText(
                        this@MainActivity,
                        "Could not apply speed limits: " +
                                "${e.javaClass.simpleName}: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener { showMainScreen() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(uploadLabel)
        root.addView(uploadInput)
        root.addView(downloadLabel)
        root.addView(downloadInput)
        root.addView(applyButton)
        root.addView(backButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(outerScroll)
    }

    private fun showPortForwardingStatusScreen() {
        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Port Forwarding Status"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val statusText = TextView(this).apply {
            text = try {
                TorrentNative.getPortForwardingStatus()
            } catch (e: Throwable) {
                "Could not load port forwarding status"
            }
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 16)
        }

        val density = resources.displayMetrics.density

        val autoRefreshNote = TextView(this).apply {
            text = "Auto-refresh: Every 1 second"
            textSize = 16f
            setTextColor(Color.parseColor("#4FD1C5"))
            autoRefreshDrawable()?.let {
                setCompoundDrawablesRelativeWithIntrinsicBounds(it, null, null, null)
            }
            compoundDrawablePadding = (8 * density).toInt()
        }

        // Reloads every second while this screen is open. It shares the
        // Global Statistics timer slot, which every other screen already
        // stops when it opens, so it can never keep running elsewhere.
        isGlobalStatsScreenActive = true

        val portRunnable = object : Runnable {
            override fun run() {
                if (!isGlobalStatsScreenActive) {
                    return
                }

                try {
                    statusText.text = TorrentNative.getPortForwardingStatus()
                } catch (_: Throwable) {
                    // Keep the screen alive even if the status is briefly unavailable.
                }

                handler.postDelayed(this, 1000L)
            }
        }

        globalStatsRefreshRunnable = portRunnable
        handler.postDelayed(portRunnable, 1000L)

        // Refresh press: the same teal spinner and sliding bar as "Fetching
        // magnet metadata", shown for a moment while the status is read again.
        val waitTeal = Color.rgb(0x4D, 0xD0, 0xC2)
        val waitSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(waitTeal)
        }
        val waitLabel = TextView(this).apply {
            text = "Refreshing..."
            textSize = 16f
            setTextColor(Color.WHITE)
        }
        val waitRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            visibility = android.view.View.GONE
            addView(waitSpinner, LinearLayout.LayoutParams(64, 64).apply { rightMargin = 24 })
            addView(waitLabel)
        }
        val waitBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(waitTeal)
            scaleY = 3f
            visibility = android.view.View.GONE
        }

        val refreshButton = Button(this).apply {
            text = "Refresh"
            setOnClickListener {
                waitRow.visibility = android.view.View.VISIBLE
                waitBar.visibility = android.view.View.VISIBLE

                handler.postDelayed({
                    statusText.text = try {
                        TorrentNative.getPortForwardingStatus()
                    } catch (e: Throwable) {
                        "Could not load port forwarding status"
                    }

                    waitRow.visibility = android.view.View.GONE
                    waitBar.visibility = android.view.View.GONE
                }, 700L)
            }
        }

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                stopGlobalStatsAutoRefresh()
                showMainScreen()
            }
        }

        root.addView(title)
        root.addView(statusText)
        root.addView(autoRefreshNote)
        root.addView(waitRow)
        root.addView(waitBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 36).apply { topMargin = 8; bottomMargin = 8 })
        root.addView(refreshButton)
        root.addView(backButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(outerScroll)
    }

    private fun showGlobalStatisticsScreen() {
        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val density = resources.displayMetrics.density

        // Heading: globe icon, statistics icon, then the title.
        val title = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 16)

            addView(TextView(this@MainActivity).apply {
                TabIcons.apply(this, "globe", 28, 0, true)
                setPadding(0, 0, (10 * density).toInt(), 0)
            })
            addView(TextView(this@MainActivity).apply {
                text = "Global Statistics"
                textSize = 24f
                setTextColor(Color.WHITE)
                TabIcons.apply(this, "statsbars", 28, 10, true)
            })
        }

        // "User statistics": user icon, statistics icon, then the words.
        val userHeading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 0)

            addView(TextView(this@MainActivity).apply {
                TabIcons.apply(this, "user", 22, 0, true)
                setPadding(0, 0, (8 * density).toInt(), 0)
            })
            addView(TextView(this@MainActivity).apply {
                text = "User statistics"
                textSize = 16f
                setTextColor(Color.WHITE)
                TabIcons.apply(this, "statsbars", 22, 8, true)
            })
        }

        val statsText = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 16)
            text = styledGlobalStats(this)
        }

        val autoRefreshNote = TextView(this).apply {
            text = "Auto-refresh: Every 1 second"
            textSize = 16f
            setTextColor(Color.parseColor("#4FD1C5"))
            autoRefreshDrawable()?.let {
                setCompoundDrawablesRelativeWithIntrinsicBounds(it, null, null, null)
            }
            compoundDrawablePadding = (8 * density).toInt()
        }

        startGlobalStatsAutoRefresh(statsText)

        val refreshButton = Button(this).apply {
            text = "Refresh"
            setOnClickListener {
                statsText.text = styledGlobalStats(statsText)
            }
        }

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                stopGlobalStatsAutoRefresh()
                showMainScreen()
            }
        }

        root.addView(title)
        root.addView(userHeading)
        root.addView(statsText)
        root.addView(autoRefreshNote)
        root.addView(refreshButton)
        root.addView(backButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(outerScroll)
    }

    private fun startGlobalStatsAutoRefresh(statsText: TextView) {
        stopGlobalStatsAutoRefresh()

        isGlobalStatsScreenActive = true

        val runnable = object : Runnable {
            override fun run() {
                if (!isGlobalStatsScreenActive) {
                    return
                }

                try {
                    statsText.text = styledGlobalStats(statsText)
                } catch (_: Throwable) {
                    // Keep the screen alive even if statistics are temporarily unavailable.
                }

                handler.postDelayed(this, 1000L)
            }
        }

        globalStatsRefreshRunnable = runnable
        handler.postDelayed(runnable, 1000L)
    }

    private fun stopGlobalStatsAutoRefresh() {
        isGlobalStatsScreenActive = false

        globalStatsRefreshRunnable?.let { runnable ->
            handler.removeCallbacks(runnable)
        }

        globalStatsRefreshRunnable = null
    }

    // The counters text with an icon in front of each line: green up-arrow
    // for upload, blue down-arrow for download, balance scale for the ratio.
    private fun styledGlobalStats(view: TextView): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        val lines = globalStatsBody().split("\n")
        for ((i, line) in lines.withIndex()) {
            val icon = when {
                line.startsWith("All-time upload") -> "upload"
                line.startsWith("All-time download") -> "download"
                line.startsWith("All-time share ratio") -> "ratio"
                else -> null
            }
            val d = if (icon != null) TabIcons.inlineDrawable(view, icon, 22) else null
            if (d != null) {
                val start = sb.length
                sb.append("\uFFFC  ")
                sb.setSpan(
                    CenteredImageSpan(d), start, start + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            sb.append(line)
            if (i < lines.size - 1) sb.append("\n")
        }
        return sb
    }

    // The counters part only: the "User statistics" heading and the
    // Auto-refresh note are drawn separately (with icons) on this screen.
    private fun globalStatsBody(): String =
        buildQBittorrentGlobalStatisticsText()
            .removePrefix("User statistics\n\n")
            .substringBefore("\n\nAuto-refresh:")

    private fun buildQBittorrentGlobalStatisticsText(): String {
        val prefs = getSharedPreferences("global_stats", MODE_PRIVATE)

        val allTimeDownload = prefs.getLong("all_time_download", 0L)
        val allTimeUpload = prefs.getLong("all_time_upload", 0L)

        val ratio = if (allTimeDownload > 0L) {
            allTimeUpload.toDouble() / allTimeDownload.toDouble()
        } else {
            0.0
        }

        return StringBuilder()
            .append("User statistics\n\n")
            .append("All-time upload:      ")
            .append(formatGiB(allTimeUpload))
            .append("\n")
            .append("All-time download:    ")
            .append(formatGiB(allTimeDownload))
            .append("\n")
            .append("All-time share ratio: ")
            .append(String.format("%.2f", ratio))
            .append("\n\nAuto-refresh: Every 1 second")
            .toString()
    }

    private fun formatGiB(bytes: Long): String {
        val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < units.size - 1) {
            value /= 1024.0
            unit++
        }
        return if (unit == 0) "${bytes} B" else String.format(java.util.Locale.US, "%.2f %s", value, units[unit])
    }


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

    // Bug fix: TorrentNative.hasTorrentHash(...) only looks at the LIVE
    // libtorrent session's currently-loaded torrents. Right at app start
    // (a fresh process after a background kill, or reopening right after
    // an APK update) that check runs here in the Activity while
    // TorrentService.restoreSavedTorrents() is still working through
    // re-adding every previously-saved torrent back into the session on
    // its own thread - so for a brief window, a torrent that is genuinely
    // already added can still report "not added yet" simply because it
    // hasn't been re-loaded into the session at that exact moment. That
    // race is what kept letting the file-selection screen reappear even
    // after the v1.87 fix added the hash check itself. This now also
    // checks the same persisted "torrent_store" entries
    // TorrentService.getSavedEntries()/saveFileEntry()/saveMagnetEntry()
    // write to - which exist the instant a torrent is first added, not
    // only once it's back in the live session - so either signal being
    // true means "already added".
    private fun isTorrentAlreadyAddedByHash(hash: String): Boolean {
        if (hash.isBlank()) {
            return false
        }

        val liveSessionHasIt = try {
            TorrentNative.hasTorrentHash(hash)
        } catch (_: Throwable) {
            false
        }

        return liveSessionHasIt || isHashInPersistedTorrentStore(hash)
    }

    private fun normalizeHashForKey(hash: String): String {
        return hash
            .trim()
            .lowercase()
            .replace(Regex("[^a-z0-9]"), "")
    }

    private fun isHashInPersistedTorrentStore(hash: String): Boolean {
        val target = normalizeHashForKey(hash)
        if (target.isBlank()) {
            return false
        }

        // A torrent the user removed keeps its old entry in the store but is
        // flagged as deleted - it must not count as "already added", or the
        // same magnet could never be added again.
        val flaggedDeleted = try {
            getSharedPreferences("deleted_torrents", MODE_PRIVATE).getBoolean(target, false)
        } catch (_: Throwable) {
            false
        }
        if (flaggedDeleted) {
            return false
        }

        val entries = try {
            getSharedPreferences("torrent_store", MODE_PRIVATE)
                .getString("entries", "")
                ?.split("\n")
                ?.filter { it.isNotBlank() }
                ?: emptyList()
        } catch (_: Throwable) {
            return false
        }

        for (entry in entries) {
            val parts = entry.split("||", limit = 4)

            val matches = when (parts.getOrNull(0)) {
                "MAGNET" -> {
                    val magnet = parts.getOrNull(1) ?: ""
                    normalizeHashForKey(extractHashFromMagnetInput(magnet)) == target
                }

                "FILE" -> {
                    // Entries saved with the hash already in them (the
                    // common case) are checked directly, with no file I/O.
                    // Older-format entries without a stored hash are
                    // skipped here rather than hashing the file again -
                    // TorrentService's own equivalent check (used once the
                    // session is actually ready) already covers those.
                    parts.size >= 4 && normalizeHashForKey(parts.getOrNull(1) ?: "") == target
                }

                else -> false
            }

            if (matches) {
                return true
            }
        }

        return false
    }

    // Adding something that is already in the list no longer just refuses:
    // when the hash and the new source (a .torrent path or a magnet) are
    // known, any trackers the new source has that the existing torrent
    // lacks are merged into it, like qBittorrent does.
    private fun showAlreadyAddedMessage(hash: String = "", source: String = "") {
        var message = "Torrent already added"

        if (hash.isNotBlank() && source.isNotBlank()) {
            val result = try {
                TorrentNative.mergeTorrentTrackers(hash, source)
            } catch (_: Throwable) {
                ""
            }

            if (result.startsWith("OK|")) {
                val added = result.split("|").getOrNull(1)?.toIntOrNull() ?: 0
                message = if (added > 0) {
                    "Torrent already added - merged $added new tracker" +
                        (if (added == 1) "" else "s")
                } else {
                    "Torrent already added - no new trackers to merge"
                }
            } else if (result == "PRIVATE") {
                message = "Torrent already added (private torrent - trackers not merged)"
            }
        }

        Toast.makeText(
            this,
            message,
            Toast.LENGTH_LONG
        ).show()
    }

    private fun showMagnetMetadataScreen(magnet: String, onAdded: (() -> Unit)? = null) {
        val hash = extractHashFromMagnetInput(magnet)

        if (isTorrentAlreadyAddedByHash(hash)) {
            showAlreadyAddedMessage(hash, magnet)
            return
        }

        skipMagnetSelection = false
        Log.i("TorrentOrUI", "showMagnetMetadataScreen")

        // Feature 5: the handle has to be created now (paused) just to
        // fetch metadata, before the user has had a chance to pick a
        // folder, so it starts in the global default. If they pick a
        // different one below, that's applied with moveTorrentStorage()
        // the moment they pick it - see currentSaveFolder below - so by
        // the time Download runs the torrent is already in the right place.
        val torrentIndex = try {
            TorrentNative.addMagnetPaused(magnet, getGlobalSaveFolder())
        } catch (e: Throwable) {
            e.printStackTrace()
            -1
        }

        if (torrentIndex <= 0) {
            Toast.makeText(this, "Could not open magnet", Toast.LENGTH_SHORT).show()
            return
        }

        pendingMagnetIndex = torrentIndex

        var currentSaveFolder = getGlobalSaveFolder()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Fetching magnet metadata..."
            textSize = 22f
            setTextColor(Color.WHITE)
        }

        val statusText = TextView(this).apply {
            text = "Please wait. File list will appear when metadata is ready."
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 24)
        }

        val saveFolderText = TextView(this).apply {
            text = "Save Folder:\n$currentSaveFolder"
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 4)
        }

        val changeSaveFolderButton = Button(this).apply {
            text = "Change Save Folder"
            saveFolderPicture(this)
            setOnClickListener {
                showFolderPickerDialog(currentSaveFolder) { newPath ->
                    val hash = getSafeTorrentHashForAction(torrentIndex)

                    if (hash.isBlank()) {
                        Toast.makeText(
                            this@MainActivity,
                            "Torrent not ready yet - try again in a moment",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@showFolderPickerDialog
                    }

                    val moved = try {
                        TorrentNative.moveTorrentStorage(hash, newPath)
                    } catch (e: Throwable) {
                        Log.e("TorrentOrLT", "moveTorrentStorage(...) threw", e)
                        false
                    }

                    if (moved) {
                        currentSaveFolder = newPath
                        saveSaveFolderForHash(hash, newPath)
                        saveFolderText.text = "Save Folder:\n$currentSaveFolder"

                        Toast.makeText(
                            this@MainActivity,
                            "Save folder updated",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Could not change save folder",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        val sequentialCheckBox = optionCheckBox("Sequential Download", "sequential")

        val firstLastCheckBox = optionCheckBox("Download first and last pieces first", "flag")

        val ignoreLowSpaceCheckBox = optionCheckBox("Ignore low storage space", "lowstorage")

        val downloadNowButton = Button(this).apply {
            text = "Download All Without Waiting"
            setOnClickListener {
                confirmLowDiskSpaceThenRun(
                    ignoreLowSpaceCheckBox.isChecked,
                    targetPath = currentSaveFolder
                ) {
                    skipMagnetSelection = true

                    applySequentialDownloadForHash(
                        getSafeTorrentHashForAction(torrentIndex),
                        sequentialCheckBox.isChecked
                    )
                    applyFirstLastForHash(
                        getSafeTorrentHashForAction(torrentIndex),
                        firstLastCheckBox.isChecked
                    )

                    saveMagnetOnly(magnet)
                    TorrentNative.resumeTorrent(torrentIndex)
                    onAdded?.invoke()

                    Toast.makeText(
                        this@MainActivity,
                        "Download started. Files will begin after metadata is ready.",
                        Toast.LENGTH_SHORT
                    ).show()

                    showMainScreen()
                }
            }
        }

        val cancelButton = Button(this).apply {
            text = "Cancel"
            tag = "back_button"
            setOnClickListener {
                Log.i("TorrentOrUI", "Cancel on magnet wait screen, index=" + torrentIndex)
                skipMagnetSelection = true
                TorrentNative.removeTorrent(torrentIndex, false)
                showMainScreen()
            }
        }

        // Waiting animation: a small spinner beside the title, a sliding
        // bar under it, and the dots after "metadata" cycling . .. ...
        val waitTeal = Color.rgb(0x4D, 0xD0, 0xC2)
        val waitSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(waitTeal)
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(waitSpinner, LinearLayout.LayoutParams(64, 64).apply { rightMargin = 24 })
            addView(title)
        }
        val waitBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(waitTeal)
            scaleY = 3f   // thicker bar
        }

        root.addView(titleRow)
        root.addView(waitBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 36).apply { topMargin = 16; bottomMargin = 16 })
        root.addView(statusText)
        root.addView(saveFolderText)
        root.addView(changeSaveFolderButton)
        root.addView(sequentialCheckBox)
        root.addView(firstLastCheckBox)
        root.addView(ignoreLowSpaceCheckBox)
        root.addView(downloadNowButton)
        root.addView(cancelButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(outerScroll)

        var dotStep = 0
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!title.isAttachedToWindow) return
                dotStep = (dotStep + 1) % 4
                title.text = "Fetching magnet metadata" + ".".repeat(dotStep)
                handler.postDelayed(this, 450L)
            }
        }, 450L)

        waitForMagnetMetadata(torrentIndex, magnet, onAdded, ++magnetWaitToken)
    }

    private fun waitForMagnetMetadata(
        torrentIndex: Int,
        magnet: String,
        onAdded: (() -> Unit)? = null,
        token: Int = magnetWaitToken
    ) {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (token != magnetWaitToken) {
                    Log.i("TorrentOrUI", "magnet wait dropped (stale)")
                    return
                }
                val files = try {
                    TorrentNative.getTorrentFilesByIndex(torrentIndex)
                } catch (e: Throwable) {
                    "Metadata not ready"
                }

                if (
                    files.isNotBlank() &&
                    files != "Metadata not ready" &&
                    files != "Invalid torrent" &&
                    files != "No files"
                ) {
                    if (skipMagnetSelection) {
                        skipMagnetSelection = false
                        return
                    }

                    Log.i("TorrentOrUI", "magnet metadata ready, opening selection for index " + torrentIndex)
                    showMagnetFileSelection(torrentIndex, magnet, files, onAdded)
                } else {
                    if (!skipMagnetSelection) {
                        handler.postDelayed(this, 2000L)
                    }
                }
            }
        }, 2000L)
    }

    private fun showMagnetFileSelection(
        torrentIndex: Int,
        magnet: String,
        fileData: String,
        onAdded: (() -> Unit)? = null
    ) {
        Log.i("TorrentOrUI", "showMagnetFileSelection index=" + torrentIndex, Throwable("caller"))
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Select files from magnet"
            textSize = 22f
            setTextColor(Color.WHITE)
        }

        val fileListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val selected = mutableSetOf<Int>()
        val allIndexes = mutableSetOf<Int>()
        val sizeByIndex = mutableMapOf<Int, Long>()
        val checkBoxes = mutableListOf<CheckBox>()

        val lines = fileData.split("\n").filter { it.isNotBlank() }

        for (line in lines) {
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) continue

            val index = parts[0].toIntOrNull() ?: continue
            val name = parts[1]
            val sizeBytes = parts[2].toLongOrNull() ?: 0L

            allIndexes.add(index)
            sizeByIndex[index] = sizeBytes
            selected.add(index)

            val checkBox = CheckBox(this).apply {
                text = "${fileTypeIcon(name)} $name (${formatSize(sizeBytes)})"
                setTextColor(Color.WHITE)
                isChecked = true

                setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) selected.add(index)
                    else selected.remove(index)
                }
            }

            checkBoxes.add(checkBox)
            fileListLayout.addView(checkBox)
        }

        val scroll = ScrollView(this).apply {
            addView(fileListLayout)
        }

        val selectButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val selectAllButton = Button(this).apply {
            text = "Select All"
            TabIcons.apply(this, "selectall", 18, 6)
            setOnClickListener {
                selected.clear()
                selected.addAll(allIndexes)

                for (checkBox in checkBoxes) {
                    checkBox.isChecked = true
                }
            }
        }

        val selectNoneButton = Button(this).apply {
            text = "Select None"
            TabIcons.apply(this, "selectnone", 18, 6)
            setOnClickListener {
                selected.clear()

                for (checkBox in checkBoxes) {
                    checkBox.isChecked = false
                }
            }
        }

        selectButtonsRow.addView(selectAllButton)
        selectButtonsRow.addView(selectNoneButton)

        // Feature 5: this torrent was already added (paused) on the
        // previous screen, so reflect whatever folder it's actually in
        // right now (the default, or whatever the user already changed it
        // to there) rather than assuming the global default.
        val initialHash = getSafeTorrentHashForAction(torrentIndex)
        var currentSaveFolder =
            getSavedSaveFolderForHash(initialHash) ?: getGlobalSaveFolder()

        val saveFolderText = TextView(this).apply {
            text = "Save Folder:\n$currentSaveFolder"
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 4)
        }

        val changeSaveFolderButton = Button(this).apply {
            text = "Change Save Folder"
            saveFolderPicture(this)
            setOnClickListener {
                showFolderPickerDialog(currentSaveFolder) { newPath ->
                    val hash = getSafeTorrentHashForAction(torrentIndex)

                    if (hash.isBlank()) {
                        Toast.makeText(
                            this@MainActivity,
                            "Torrent not ready yet - try again in a moment",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@showFolderPickerDialog
                    }

                    val moved = try {
                        TorrentNative.moveTorrentStorage(hash, newPath)
                    } catch (e: Throwable) {
                        Log.e("TorrentOrLT", "moveTorrentStorage(...) threw", e)
                        false
                    }

                    if (moved) {
                        currentSaveFolder = newPath
                        saveSaveFolderForHash(hash, newPath)
                        saveFolderText.text = "Save Folder:\n$currentSaveFolder"

                        Toast.makeText(
                            this@MainActivity,
                            "Save folder updated",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Could not change save folder",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        val sequentialCheckBox = optionCheckBox("Sequential Download", "sequential")

        val firstLastCheckBox = optionCheckBox("Download first and last pieces first", "flag")

        val ignoreLowSpaceCheckBox = optionCheckBox("Ignore low storage space", "lowstorage")

        val downloadSelected = Button(this).apply {
            text = "Download Selected"
            setOnClickListener {
                if (selected.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Select at least one file", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                confirmLowDiskSpaceThenRun(
                    ignoreLowSpaceCheckBox.isChecked,
                    targetPath = currentSaveFolder,
                    neededBytes = selected.sumOf { sizeByIndex[it] ?: 0L }
                ) {
                    val indexes = selected.sorted().joinToString(",")

                    applySequentialDownloadForHash(
                        getSafeTorrentHashForAction(torrentIndex),
                        sequentialCheckBox.isChecked
                    )
                    applyFirstLastForHash(
                        getSafeTorrentHashForAction(torrentIndex),
                        firstLastCheckBox.isChecked
                    )

                    saveMagnetOnly(magnet)
                    TorrentNative.setTorrentFilePriorities(torrentIndex, indexes)
                    saveFileSelectionForTorrent(torrentIndex, selected)
                    TorrentNative.resumeTorrent(torrentIndex)
                    onAdded?.invoke()

                    Toast.makeText(
                        this@MainActivity,
                        "Magnet download started",
                        Toast.LENGTH_SHORT
                    ).show()

                    showMainScreen()
                }
            }
        }

        val downloadAll = Button(this).apply {
            text = "Download All"
            setOnClickListener {
                confirmLowDiskSpaceThenRun(
                    ignoreLowSpaceCheckBox.isChecked,
                    targetPath = currentSaveFolder,
                    neededBytes = allIndexes.sumOf { sizeByIndex[it] ?: 0L }
                ) {
                    val indexes = allIndexes.sorted().joinToString(",")

                    applySequentialDownloadForHash(
                        getSafeTorrentHashForAction(torrentIndex),
                        sequentialCheckBox.isChecked
                    )
                    applyFirstLastForHash(
                        getSafeTorrentHashForAction(torrentIndex),
                        firstLastCheckBox.isChecked
                    )

                    saveMagnetOnly(magnet)
                    TorrentNative.setTorrentFilePriorities(torrentIndex, indexes)
                    saveFileSelectionForTorrent(torrentIndex, allIndexes)
                    TorrentNative.resumeTorrent(torrentIndex)
                    onAdded?.invoke()

                    Toast.makeText(
                        this@MainActivity,
                        "Magnet download started",
                        Toast.LENGTH_SHORT
                    ).show()

                    showMainScreen()
                }
            }
        }

        val streamNow = Button(this).apply {
            text = "Stream"
            setOnClickListener {
                val chosen: Set<Int> = if (selected.isEmpty()) allIndexes.toSet() else selected.toSet()
                val indexes = chosen.sorted().joinToString(",")

                // Streaming starts downloading every selected file, so the
                // low-space question covers the whole selection (130 GB
                // selected is a problem even if the streamed episode is
                // small). Cancelling any dialog leaves nothing added.
                confirmLowDiskSpaceThenRun(
                    ignoreLowSpaceCheckBox.isChecked,
                    targetPath = currentSaveFolder,
                    neededBytes = chosen.sumOf { sizeByIndex[it] ?: 0L },
                    stream = true
                ) {
                    launchStream(torrentIndex, chosen) {
                        applySequentialDownloadForHash(getSafeTorrentHashForAction(torrentIndex), true)

                        saveMagnetOnly(magnet)
                        TorrentNative.setTorrentFilePriorities(torrentIndex, indexes)
                        saveFileSelectionForTorrent(torrentIndex, chosen)
                        TorrentNative.resumeTorrent(torrentIndex)
                        onAdded?.invoke()
                        showMainScreen()
                    }
                }
            }
        }

        val cancel = Button(this).apply {
            text = "Cancel"
            tag = "back_button"
            setOnClickListener {
                Log.i("TorrentOrUI", "Cancel on magnet selection screen, index=" + torrentIndex)
                TorrentNative.removeTorrent(torrentIndex, false)
                showMainScreen()
            }
        }

        // Select All / Select None stay at the top; the save folder, the
        // three options and the buttons stay at the bottom; only the file
        // list in between scrolls.
        TabIcons.apply(streamNow, "stream", 18, 6)

        selectAllButton.layoutParams =
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        selectNoneButton.layoutParams =
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

        val bottomBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(saveFolderText)
            addView(changeSaveFolderButton)
            addView(sequentialCheckBox)
            addView(firstLastCheckBox)
            addView(ignoreLowSpaceCheckBox)
            addView(downloadSelected)
            addView(downloadAll)
            addView(streamNow)
            addView(cancel)
        }

        container.addView(title)
        container.addView(selectButtonsRow)
        container.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        container.addView(pinnedDivider())
        container.addView(cappedScroll(bottomBlock))

        setContentView(container)
    }

    private fun showTorrentFileSelection(filePath: String, onAdded: (() -> Unit)? = null) {
        Log.i("TorrentOrUI", "showTorrentFileSelection " + filePath, Throwable("caller"))
        try {
            val hash = TorrentNative.getTorrentFileHash(filePath)

            if (
                hash.isNotBlank() &&
                isTorrentAlreadyAddedByHash(hash)
            ) {
                showAlreadyAddedMessage(hash, filePath)
                return
            }
        } catch (_: Throwable) {
            // Continue normally if hash check is temporarily unavailable.
        }

        val fileData = try {
            TorrentNative.getTorrentFiles(filePath)
        } catch (e: Throwable) {
            e.printStackTrace()
            Toast.makeText(this, "Could not read file list", Toast.LENGTH_LONG).show()
            return
        }

        if (fileData.startsWith("ERROR") || fileData.isBlank()) {
            Toast.makeText(this, "Could not read torrent file list", Toast.LENGTH_SHORT).show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Select files"
            textSize = 22f
            setTextColor(Color.WHITE)
        }

        val fileListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val selected = mutableSetOf<Int>()
        val allIndexes = mutableSetOf<Int>()
        val sizeByIndex = mutableMapOf<Int, Long>()
        val checkBoxes = mutableListOf<CheckBox>()
        val lines = fileData.split("\n").filter { it.isNotBlank() }

        for (line in lines) {
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) continue

            val index = parts[0].toIntOrNull() ?: continue
            val name = parts[1]
            val sizeBytes = parts[2].toLongOrNull() ?: 0L

            allIndexes.add(index)
            sizeByIndex[index] = sizeBytes

            val checkBox = CheckBox(this).apply {
                text = "${fileTypeIcon(name)} $name (${formatSize(sizeBytes)})"
                setTextColor(Color.WHITE)
                isChecked = true
                selected.add(index)

                setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) selected.add(index)
                    else selected.remove(index)
                }
            }

            checkBoxes.add(checkBox)
            fileListLayout.addView(checkBox)
        }

        val scroll = ScrollView(this).apply {
            addView(fileListLayout)
        }

        val selectButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val selectAllButton = Button(this).apply {
            text = "Select All"
            TabIcons.apply(this, "selectall", 18, 6)
            setOnClickListener {
                selected.clear()
                selected.addAll(allIndexes)

                for (checkBox in checkBoxes) {
                    checkBox.isChecked = true
                }
            }
        }

        val selectNoneButton = Button(this).apply {
            text = "Select None"
            TabIcons.apply(this, "selectnone", 18, 6)
            setOnClickListener {
                selected.clear()

                for (checkBox in checkBoxes) {
                    checkBox.isChecked = false
                }
            }
        }

        selectButtonsRow.addView(selectAllButton)
        selectButtonsRow.addView(selectNoneButton)

        // Feature 5: no torrent handle exists yet here - it's only created
        // once TorrentService receives the Intent below - so this just
        // picks the folder and sends it along as an Intent extra; the
        // Service applies it at actual add time and persists it.
        var selectedSaveFolder = getGlobalSaveFolder()

        val saveFolderText = TextView(this).apply {
            text = "Save Folder:\n$selectedSaveFolder"
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 4)
        }

        val changeSaveFolderButton = Button(this).apply {
            text = "Change Save Folder"
            saveFolderPicture(this)
            setOnClickListener {
                showFolderPickerDialog(selectedSaveFolder) { newPath ->
                    selectedSaveFolder = newPath
                    saveFolderText.text = "Save Folder:\n$selectedSaveFolder"
                }
            }
        }

        val sequentialCheckBox = optionCheckBox("Sequential Download", "sequential")

        val firstLastCheckBox = optionCheckBox("Download first and last pieces first", "flag")

        val ignoreLowSpaceCheckBox = optionCheckBox("Ignore low storage space", "lowstorage")

        // The torrent handle doesn't exist yet at this point - it's only
        // created once TorrentService receives the Intent below - so this
        // only persists the choice (keyed by the file's own hash); the
        // handle-dependent live apply happens inside TorrentService once
        // it actually adds the torrent (reapplySavedPieceSettings runs on
        // every action it handles).
        fun persistSequentialDownloadChoice(enabled: Boolean) {
            val hash = try {
                TorrentNative.getTorrentFileHash(filePath)
            } catch (_: Throwable) {
                ""
            }

            if (hash.isNotBlank()) {
                sequentialDownloadPrefs().edit()
                    .putBoolean(normalizeHashForDateKey(hash), enabled)
                    .apply()
            }
        }

        fun persistFirstLastChoice(enabled: Boolean) {
            val hash = try {
                TorrentNative.getTorrentFileHash(filePath)
            } catch (_: Throwable) {
                ""
            }

            if (hash.isNotBlank()) {
                firstLastPriorityPrefs().edit()
                    .putBoolean(normalizeHashForDateKey(hash), enabled)
                    .apply()
            }
        }

        val downloadSelected = Button(this).apply {
            text = "Download Selected"
            setOnClickListener {
                if (selected.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Select at least one file", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                confirmLowDiskSpaceThenRun(
                    ignoreLowSpaceCheckBox.isChecked,
                    targetPath = selectedSaveFolder,
                    neededBytes = selected.sumOf { sizeByIndex[it] ?: 0L }
                ) {
                    val indexes = selected.sorted().joinToString(",")

                    persistSequentialDownloadChoice(sequentialCheckBox.isChecked)
                    persistFirstLastChoice(firstLastCheckBox.isChecked)

                    val intent = Intent(this@MainActivity, TorrentService::class.java)
                    intent.putExtra("TORRENT_PATH", filePath)
                    intent.putExtra("SELECTED_INDEXES", indexes)
                    intent.putExtra("SAVE_PATH", selectedSaveFolder)

                    startTorrentService(intent)
                    onAdded?.invoke()
                    showMainScreen()
                }
            }
        }

        val downloadAll = Button(this).apply {
            text = "Download All"
            setOnClickListener {
                confirmLowDiskSpaceThenRun(
                    ignoreLowSpaceCheckBox.isChecked,
                    targetPath = selectedSaveFolder,
                    neededBytes = allIndexes.sumOf { sizeByIndex[it] ?: 0L }
                ) {
                    persistSequentialDownloadChoice(sequentialCheckBox.isChecked)
                    persistFirstLastChoice(firstLastCheckBox.isChecked)

                    val intent = Intent(this@MainActivity, TorrentService::class.java)
                    intent.putExtra("TORRENT_PATH", filePath)
                    intent.putExtra("SAVE_PATH", selectedSaveFolder)
                    startTorrentService(intent)
                    onAdded?.invoke()
                    showMainScreen()
                }
            }
        }

        val streamNow = Button(this).apply {
            text = "Stream"
            setOnClickListener {
                // Streaming downloads every selected file (all of them when
                // nothing is ticked), so check the space for that total.
                val streamIndexes: Set<Int> = if (selected.isEmpty()) allIndexes.toSet() else selected.toSet()

                confirmLowDiskSpaceThenRun(
                    ignoreLowSpaceCheckBox.isChecked,
                    targetPath = selectedSaveFolder,
                    neededBytes = streamIndexes.sumOf { sizeByIndex[it] ?: 0L },
                    stream = true
                ) {
                    persistSequentialDownloadChoice(true)

                    val intent = Intent(this@MainActivity, TorrentService::class.java)
                    intent.putExtra("TORRENT_PATH", filePath)
                    if (selected.isNotEmpty()) {
                        intent.putExtra("SELECTED_INDEXES", selected.sorted().joinToString(","))
                    }
                    intent.putExtra("SAVE_PATH", selectedSaveFolder)

                    val hash = try {
                        TorrentNative.getTorrentFileHash(filePath)
                    } catch (_: Throwable) {
                        ""
                    }

                    startTorrentService(intent)
                    onAdded?.invoke()
                    showMainScreen()

                    if (hash.isBlank()) {
                        Toast.makeText(this@MainActivity, "Added - open it and tap Stream", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Adding torrent - streaming starts when it is ready", Toast.LENGTH_LONG).show()
                        streamWhenReady(hash, if (selected.isEmpty()) null else selected.toSet())
                    }
                }
            }
        }

        // Nothing has been added yet on this screen, so leaving it is a
        // plain Cancel; the top arrow does the same.
        val back = Button(this).apply {
            text = "Cancel"
            tag = "back_button"
            setOnClickListener {
                Log.i("TorrentOrUI", "Cancel on torrent file selection screen")
                showMainScreen()
            }
        }

        // Select All / Select None stay at the top; the save folder, the
        // three options and the buttons stay at the bottom; only the file
        // list in between scrolls.
        TabIcons.apply(streamNow, "stream", 18, 6)

        selectAllButton.layoutParams =
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        selectNoneButton.layoutParams =
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

        val bottomBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(saveFolderText)
            addView(changeSaveFolderButton)
            addView(sequentialCheckBox)
            addView(firstLastCheckBox)
            addView(ignoreLowSpaceCheckBox)
            addView(downloadSelected)
            addView(downloadAll)
            addView(streamNow)
            addView(back)
        }

        container.addView(title)
        container.addView(selectButtonsRow)
        container.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        container.addView(pinnedDivider())
        container.addView(cappedScroll(bottomBlock))

        setContentView(container)
    }


    private fun horizontalScrollFor(row: LinearLayout): HorizontalScrollView {
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = true
            overScrollMode = HorizontalScrollView.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(row)
        }
    }

    // Streams a torrent's biggest video (restricted to onlyIndexes when given)
    // in an external player while it downloads. Checks free space first.
    private class StreamCandidate(val idx: Int, val name: String, val size: Long, val isVideo: Boolean)

    private fun launchStream(torrentIndex: Int, onlyIndexes: Set<Int>?, beforeStart: (() -> Unit)? = null) {
        val videoExt = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "wmv", "flv", "ts", "mpg", "mpeg", "3gp")
        val audioExt = setOf("mp3", "m4a", "flac", "wav", "ogg", "oga", "aac", "opus", "wma")
        val cands = mutableListOf<StreamCandidate>()

        try {
            for (line in TorrentNative.getTorrentFilesByIndex(torrentIndex).split("\n")) {
                if (line.isBlank()) continue
                val parts = line.split("|", limit = 3)
                if (parts.size < 3) continue
                val idx = parts[0].toIntOrNull() ?: continue
                if (onlyIndexes != null && idx !in onlyIndexes) continue
                val ext = parts[1].substringAfterLast('.', "").lowercase()
                val size = parts[2].trim().toLongOrNull() ?: 0L
                val name = parts[1].substringAfterLast('/')
                if (ext in videoExt) cands.add(StreamCandidate(idx, name, size, true))
                else if (ext in audioExt) cands.add(StreamCandidate(idx, name, size, false))
            }
        } catch (_: Throwable) {
        }

        if (cands.isEmpty()) {
            Toast.makeText(this, "No video or audio file found (metadata may still be loading)", Toast.LENGTH_LONG).show()
            return
        }

        // Videos first (biggest first), then audio files in track order.
        val videos = cands.filter { it.isVideo }.sortedByDescending { it.size }
        val audios = cands.filter { !it.isVideo }.sortedBy { it.name.lowercase() }

        if (videos.size + audios.size > 1) {
            // More than one playable file (several episodes, or video plus
            // audio): let the user pick what to play.
            val list = videos + audios
            val labels = list.map {
                Choice(
                    it.name,
                    (if (it.isVideo) "Video" else "Audio") + " - " + formatSize(it.size),
                    if (it.isVideo) "stream" else "sound"
                )
            }

            showChoiceDialog("Stream which file?", "Stream", labels) { which ->
                streamCandidate(torrentIndex, list[which], beforeStart)
            }
            return
        }

        streamCandidate(torrentIndex, if (videos.isNotEmpty()) videos[0] else audios.maxByOrNull { it.size }!!, beforeStart)
    }

    private fun streamCandidate(torrentIndex: Int, c: StreamCandidate, beforeStart: (() -> Unit)? = null) {
        val problem = StreamSupport.spaceProblem(torrentIndex, c.idx)
        if (problem != null) {
            IconDialogBuilder(this)
                .setIcon(TabIcons.inlineDrawable(TextView(this), "lowstorage", 32))
                .setTitle("Low Disk Space")
                .setMessage("$problem Stream anyway?")
                .setPositiveButton("Stream anyway") { _, _ ->
                    StreamSupport.allowLowSpace(torrentIndex, c.idx)
                    beforeStart?.invoke()
                    showStreamScreen(torrentIndex, c.idx, c.name, c.isVideo)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        beforeStart?.invoke()
        showStreamScreen(torrentIndex, c.idx, c.name, c.isVideo)
    }

    // Shows any file as plain text in a text viewer or the browser, even while
    // it is still downloading (an xml, an apk, a database...).
    private fun openStreamText(torrentIndex: Int, fileIdx: Int, fileName: String) {
        val url = StreamServer.urlFor(torrentIndex, fileIdx, fileName, true)
        if (url == null) {
            Toast.makeText(this, "Could not start the stream server", Toast.LENGTH_LONG).show()
            return
        }

        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(url), "text/plain")
        }

        try {
            startActivity(Intent.createChooser(view, "View as text with"))
        } catch (_: Throwable) {
            Toast.makeText(this, "No app found to show text", Toast.LENGTH_LONG).show()
        }
    }

    private fun openStreamPlayer(torrentIndex: Int, fileIdx: Int, fileName: String, isVideo: Boolean, showNote: Boolean = true) {
        val url = StreamServer.urlFor(torrentIndex, fileIdx, fileName)
        if (url == null) {
            Toast.makeText(this, "Could not start the stream server", Toast.LENGTH_LONG).show()
            return
        }

        val view = Intent(Intent.ACTION_VIEW).apply {
            // Audio is also sent as "video/*": VLC (and some other players)
            // treat "audio/*" as "play in the background" and never open their
            // screen, but a "video/*" link opens the full player, which plays
            // audio files just the same.
            setDataAndType(Uri.parse(url), "video/*")
        }

        val chooser = Intent.createChooser(view, "Stream with")
        if (!isVideo) {
            // Players that only handle audio would be missing from a
            // video-only list, so add them (each one opens with "audio/*").
            try {
                val audioView = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(url), "audio/*")
                }
                val videoPackages = packageManager.queryIntentActivities(view, 0)
                    .map { it.activityInfo.packageName }.toSet()
                val extra = packageManager.queryIntentActivities(audioView, 0)
                    .map { it.activityInfo.packageName }
                    .distinct()
                    .filter { it !in videoPackages && it != packageName }
                    .map { pkg -> Intent(audioView).apply { setPackage(pkg) } }
                if (extra.isNotEmpty()) {
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extra.toTypedArray())
                }
            } catch (_: Throwable) {
            }
        }

        try {
            startActivity(chooser)
            // The "buffering" note only makes sense while the file is still
            // incomplete and the player was opened before the buffer was full.
            val complete = try {
                val r = TorrentNative.streamStatus(torrentIndex, fileIdx, 0L).split("|")
                r.size > 9 && r[0] == "OK" &&
                    (r[9].toLongOrNull() ?: 0L) >= (r[1].toLongOrNull() ?: Long.MAX_VALUE)
            } catch (_: Throwable) {
                false
            }
            if (showNote && !complete) {
                Toast.makeText(this, "Buffering the first pieces - this can take a moment", Toast.LENGTH_LONG).show()
            }
        } catch (_: Throwable) {
            Toast.makeText(this, "No media player app found", Toast.LENGTH_LONG).show()
        }
    }

    // The Streaming screen: shown when Stream is tapped. A ring shows how much
    // of the start of the file (plus the index at its end) is already
    // downloaded; your player opens by itself when that is ready, or earlier
    // with Play now. Below it: progress, speed, a piece map (green = done,
    // yellow = downloading now, grey = missing), completed size, peers,
    // pieces and status, refreshed every second.
    private var streamDialog: android.app.Dialog? = null

    private fun showStreamScreen(torrentIndex: Int, fileIdx: Int, fileName: String, isVideo: Boolean) {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        var launched = false

        val soft = Color.rgb(183, 201, 238)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(28), dp(18), dp(16))
            setBackgroundColor(bgColor())
        }

        root.addView(TextView(this).apply {
            text = "Streaming"
            textSize = 24f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = fileName
            textSize = 13f
            setTextColor(soft)
            setPadding(0, dp(4), 0, dp(12))
        })

        val ring = StreamBufferRingView(
            this,
            androidx.core.graphics.ColorUtils.blendARGB(bgColor(), Color.BLACK, 0.35f),
            Color.rgb(143, 211, 255)
        )
        root.addView(ring, LinearLayout.LayoutParams(dp(130), dp(130)).apply {
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            topMargin = dp(6)
        })

        val ringLabel = TextView(this).apply {
            text = if (isVideo) "Buffering the start of the video" else "Buffering the start of the audio"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        val ringSub = TextView(this).apply {
            text = "Your player opens by itself when it is ready"
            textSize = 12f
            setTextColor(soft)
            gravity = android.view.Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        }
        root.addView(ringLabel)
        root.addView(ringSub)

        val progressText = TextView(this).apply {
            text = "Download progress: 0%"
            textSize = 14f
            setTextColor(Color.WHITE)
        }
        val speedText = TextView(this).apply {
            text = ""
            textSize = 14f
            setTextColor(Color.WHITE)
        }
        val progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(progressText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(speedText)
        }
        root.addView(progressRow)

        val pieceMap = StreamPieceMapView(this)
        root.addView(pieceMap, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(26)
        ).apply { topMargin = dp(6) })

        val legend = android.text.SpannableStringBuilder().apply {
            fun square(color: Int, label: String) {
                val start = length
                append("\u25A0")
                setSpan(
                    android.text.style.ForegroundColorSpan(color), start, length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                append(" $label    ")
            }
            square(Color.rgb(46, 158, 46), "downloaded")
            square(Color.rgb(255, 235, 59), "downloading now")
            square(Color.rgb(201, 204, 209), "missing")
        }
        root.addView(TextView(this).apply {
            text = legend
            textSize = 11f
            setTextColor(soft)
            setPadding(0, dp(4), 0, dp(12))
        })

        fun infoLine(): TextView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, dp(2), 0, dp(2))
        }
        val completedText = infoLine().apply { text = "Completed: -" }
        val peersText = infoLine().apply { text = "Active peers: -" }
        val piecesText = infoLine().apply { text = "Pieces: -" }
        val statusText = infoLine().apply { text = "Status: Starting" }
        root.addView(completedText)
        root.addView(peersText)
        root.addView(piecesText)
        root.addView(statusText)

        fun styledButton(label: String): TextView = TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(20), dp(11), dp(20), dp(11))
            isClickable = true

            // Normal look and a clearly different pressed look (lighter fill,
            // thick white outline), kept for a moment after the finger lifts.
            fun look(pressed: Boolean) {
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(
                        if (pressed) androidx.core.graphics.ColorUtils.blendARGB(cardColor(), Color.WHITE, 0.45f)
                        else cardColor()
                    )
                    setStroke(if (pressed) dp(3) else dp(2), if (pressed) Color.WHITE else Color.BLACK)
                    cornerRadius = 0f
                }
                setTextColor(if (pressed) Color.BLACK else Color.WHITE)
            }
            look(false)
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> look(true)
                    android.view.MotionEvent.ACTION_UP -> v.postDelayed({ look(false) }, 250)
                    android.view.MotionEvent.ACTION_CANCEL -> look(false)
                }
                false
            }
        }
        val closeButton = styledButton("Close")
        val playButton = styledButton("Play now")
        root.addView(android.view.View(this), LinearLayout.LayoutParams(1, 0, 1f))
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            setPadding(0, dp(16), 0, 0)
            addView(closeButton)
            addView(playButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) })
        })

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgColor())
            isFillViewport = true
            addView(root)
        }
        dialog.setContentView(scroll)
        dialog.setOnDismissListener {
            running.set(false)
            if (streamDialog === dialog) streamDialog = null
        }

        fun launchPlayer(auto: Boolean = false) {
            launched = true
            ringLabel.text = "Playing in your player"
            ringSub.text = "Come back here to watch the download"
            playButton.text = "Play again"
            openStreamPlayer(torrentIndex, fileIdx, fileName, isVideo, showNote = !auto)
        }

        // A short pause so the pressed look is seen before the action runs.
        closeButton.setOnClickListener { closeButton.postDelayed({ dialog.dismiss() }, 180) }
        playButton.setOnClickListener { playButton.postDelayed({ launchPlayer() }, 180) }

        fun speedLabel(bytesPerSec: Long): String {
            return if (bytesPerSec >= 1024L * 1024L) {
                String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSec / 1048576.0)
            } else {
                String.format(java.util.Locale.US, "%.1f KB/s", bytesPerSec / 1024.0)
            }
        }

        // The head of the file that must be there before playback starts:
        // 2% of the file, between 6 MB and 24 MB (never more than the file).
        fun headFor(size: Long): Long {
            val head = maxOf(6L * 1024 * 1024, minOf(24L * 1024 * 1024, size / 50))
            return minOf(size, head)
        }

        streamDialog?.dismiss()
        streamDialog = dialog
        dialog.show()

        Thread {
            // Makes the file sequential and asks for the index at its end now,
            // since the player (which would normally do this) opens later.
            try {
                TorrentNative.streamPrepare(torrentIndex, fileIdx)
            } catch (_: Throwable) {
            }

            while (running.get()) {
                var line = ""
                try {
                    line = TorrentNative.streamStatus(torrentIndex, fileIdx, 6L * 1024 * 1024)
                    val first = line.split("|")
                    if (first.getOrNull(0) == "OK") {
                        val size = first.getOrNull(1)?.toLongOrNull() ?: 0L
                        val want = headFor(size)
                        if (want != 6L * 1024 * 1024) {
                            line = TorrentNative.streamStatus(torrentIndex, fileIdx, want)
                        }
                    }
                } catch (_: Throwable) {
                    line = "ERR|native error"
                }

                var states = ""
                try {
                    val raw = TorrentNative.getTorrentPieceStates(torrentIndex)
                    val nl = raw.indexOf('\n')
                    if (raw.startsWith("OK") && nl >= 0) states = raw.substring(nl + 1).trim()
                } catch (_: Throwable) {
                }

                val parts = line.split("|")
                runOnUiThread {
                    if (!running.get()) return@runOnUiThread

                    if (parts.getOrNull(0) != "OK" || parts.size < 13) {
                        statusText.text = "Status: " + (parts.getOrNull(1) ?: "Waiting")
                        return@runOnUiThread
                    }

                    val size = parts[1].toLongOrNull() ?: 0L
                    val firstP = parts[2].toIntOrNull() ?: 0
                    val lastP = parts[3].toIntOrNull() ?: 0
                    val have = (parts[5].toIntOrNull() ?: 0) + (parts[7].toIntOrNull() ?: 0)
                    val total = (parts[6].toIntOrNull() ?: 0) + (parts[8].toIntOrNull() ?: 0)
                    val done = parts[9].toLongOrNull() ?: 0L
                    val rate = parts[10].toLongOrNull() ?: 0L
                    val peers = parts[11]
                    val status = parts[12]

                    val pct = if (total > 0) minOf(100, have * 100 / total) else 0
                    ring.setPercent(pct)
                    if (!launched) {
                        ringLabel.text = (if (isVideo) "Buffering the start of the video" else "Buffering the start of the audio") +
                                " ($pct%)"
                    }

                    val filePct = if (size > 0) minOf(100L, done * 100 / size) else 0L
                    progressText.text = "Download progress: $filePct%"
                    speedText.text = speedLabel(rate)
                    completedText.text = "Completed: " + formatSize(done) + " / " + formatSize(size)
                    peersText.text = "Active peers: $peers"
                    piecesText.text = "Pieces: $firstP...$lastP."
                    statusText.text = "Status: $status"

                    if (states.isNotEmpty()) {
                        val from = firstP.coerceIn(0, states.length)
                        val to = (lastP + 1).coerceIn(from, states.length)
                        pieceMap.setStates(states.substring(from, to))
                    }

                    if (!launched && total > 0 && have >= total) launchPlayer(true)
                }

                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply { isDaemon = true }.start()
    }

    // Used by the .torrent file-selection screen: the torrent is only being
    // added at that point, so wait (up to ~40 s) until it shows up with its
    // file list, then start streaming.
    private fun streamWhenReady(hash: String, onlyIndexes: Set<Int>?, attempt: Int = 0) {
        val target = normalizeHashForDateKey(hash)

        var found = -1
        try {
            val count = TorrentNative.getDetailedStatus().lines().count { it.isNotBlank() }
            for (i in 1..count) {
                if (normalizeHashForDateKey(TorrentNative.getTorrentHash(i)) == target) {
                    found = i
                    break
                }
            }
        } catch (_: Throwable) {
        }

        val ready = found > 0 && try {
            TorrentNative.getTorrentFilesByIndex(found).isNotBlank()
        } catch (_: Throwable) {
            false
        }

        if (ready) {
            launchStream(found, onlyIndexes)
            return
        }

        if (attempt >= 40) {
            Toast.makeText(this, "Torrent is still loading - open it and tap Stream", Toast.LENGTH_LONG).show()
            return
        }

        Handler(Looper.getMainLooper()).postDelayed({ streamWhenReady(hash, onlyIndexes, attempt + 1) }, 1000)
    }

    private fun showTorrentDetails(torrentIndex: Int) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val torrentLine = getTorrentStatusLine(torrentIndex)
        val torrentName = extractTorrentName(torrentLine, torrentIndex)

        val title = TextView(this).apply {
            text = torrentName
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val tabRowOne = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val tabRowTwo = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val contentText = TextView(this).apply {
            text = "Select a tab"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, 24, 0, 24)
        }

        // General tab progress bar: one thin bar made of the torrent's
        // pieces (blue = have, deep green = downloading now, dark = missing; qBittorrent colours).
        val pieceBar = PieceBarView(this)
        val availBar = AvailabilityBarView(this)
        val availLabel = TextView(this).apply {
            text = "Availability"
            setTextColor(Color.rgb(157, 183, 232))
            textSize = 13f
            setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        val pieceBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
            setPadding(0, 16, 0, 0)
            addView(TextView(this@MainActivity).apply {
                text = "Progress"
                setTextColor(Color.rgb(157, 183, 232))
                textSize = 13f
                currentDetailsProgressLabel = this
            })
            addView(
                pieceBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (32 * resources.displayMetrics.density).toInt()
                ).apply { topMargin = 6 }
            )
            addView(
                barLegend(
                    Color.rgb(46, 168, 255) to "Have",
                    Color.rgb(0, 255, 106) to "Downloading",
                    Color.rgb(84, 96, 112) to "Missing",
                    Color.rgb(142, 90, 107) to "Skipped"
                )
            )
            // Availability bar (qBittorrent's grey-to-blue gradient): how
            // many connected peers have each piece.
            addView(availLabel)
            addView(
                availBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (32 * resources.displayMetrics.density).toInt()
                ).apply { topMargin = 6 }
            )
            addView(
                barLegend(
                    Color.rgb(0xFF, 0x00, 0x30) to "No peers",
                    Color.rgb(0x5C, 0x3B, 0xFF) to "Some peers",
                    Color.rgb(0x00, 0xE1, 0xFF) to "Most peers"
                )
            )
        }
        currentDetailsPieceBox = pieceBox
        currentDetailsPieceBar = pieceBar
        currentDetailsAvailBar = availBar
        currentDetailsAvailLabel = availLabel

        currentDetailsTorrentIndex = torrentIndex
        currentDetailsContentText = contentText
        currentDetailsTab = "General"

        val fileListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Sits above the text/cards; holds the Peers tab buttons.
        val actionsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        currentDetailsActionsLayout = actionsLayout

        currentDetailsFileListLayout = fileListLayout

        // Pinned bars: Select All / Select None / Apply File Selection stay on
        // screen (top and bottom) while a long file list scrolls (Files tab only).
        val filesBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
            setBackgroundColor(bgColor())
            elevation = 12f
            setPadding(8, 8, 8, 8)
        }
        currentDetailsFilesBar = filesBar
        val filesTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
            setBackgroundColor(bgColor())
            elevation = 12f
            setPadding(8, 8, 8, 8)
        }
        currentDetailsFilesTopBar = filesTopBar

        filesBuiltForIndex = -1
        filesPendingSelection = null
        filesProgressViews.clear()
        filesPercentLabels.clear()
        filesPrevProgressSnapshot.clear()

        fun clearContent() {
            filesBar.removeAllViews()
            filesBar.visibility = android.view.View.GONE
            filesTopBar.removeAllViews()
            filesTopBar.visibility = android.view.View.GONE
            actionsLayout.removeAllViews()
            fileListLayout.removeAllViews()
            contentText.text = ""
            pieceBox.visibility = android.view.View.GONE
        }

        fun showGeneralTab() {
            currentDetailsTab = "General"
            clearContent()
            showGeneralDetails(torrentIndex, contentText)
        }

        val generalButton = Button(this).apply {
            text = "General"
            setOnClickListener { showGeneralTab() }
        }

        val filesButton = Button(this).apply {
            text = "Files"
            setOnClickListener {
                currentDetailsTab = "Files"
                clearContent()
                showFilesForOpening(torrentIndex, fileListLayout, contentText)
            }
        }

        val peersButton = Button(this).apply {
            text = "Peers"
            setOnClickListener {
                currentDetailsTab = "Peers"
                clearContent()
                addPeerActionButtons(torrentIndex, actionsLayout)
                contentText.text = TorrentNative.getTorrentPeers(torrentIndex)
            }
        }

        val trackersButton = Button(this).apply {
            text = "Trackers"
            setOnClickListener {
                currentDetailsTab = "Trackers"
                clearContent()

                renderTrackersTab(torrentIndex, contentText, fileListLayout)
            }
        }

        val webSeedsButton = Button(this).apply {
            text = "Web Seeds"
            setOnClickListener {
                currentDetailsTab = "Web Seeds"
                clearContent()

                val webSeeds = try {
                    TorrentNative.getTorrentWebSeeds(torrentIndex)
                } catch (e: Throwable) {
                    "Could not load web seeds"
                }

                contentText.text = "Web Seeds\n\n" + webSeeds
            }
        }

        val swarmButton = Button(this).apply {
            text = "Swarm"
            setOnClickListener {
                currentDetailsTab = "Swarm"
                clearContent()

                contentText.text = colorSwarmHealth(try {
                    TorrentNative.getTorrentSwarmHealth(torrentIndex)
                } catch (e: Throwable) {
                    "Could not load swarm health"
                })
            }
        }

        val piecesButton = Button(this).apply {
            text = "Pieces"
            setOnClickListener {
                currentDetailsTab = "Pieces"
                clearContent()
                showPiecesDetails(torrentIndex, contentText)
            }
        }

        val statisticsButton = Button(this).apply {
            text = "Statistics"
            setOnClickListener {
                currentDetailsTab = "Statistics"
                clearContent()

                val stats = try {
                    TorrentNative.fixTimeLines(TorrentNative.getTorrentStatistics(torrentIndex), this@MainActivity, torrentIndex) +
                        "\n\nAuto-refresh: Every 1 second"
                } catch (e: Throwable) {
                    "Could not load statistics"
                }

                contentText.text = highlightTimeLines(stats)
            }
        }

        val commentButton = Button(this).apply {
            text = "Comment"
            setOnClickListener {
                currentDetailsTab = "Comment"
                clearContent()

                val comment = try {
                    TorrentNative.getTorrentComment(torrentIndex)
                } catch (e: Throwable) {
                    "Could not load torrent comment"
                }

                contentText.text =
                    "Torrent Comment\n\n" + comment
            }
        }

        TabIcons.apply(generalButton, "general", 18, 6)
        TabIcons.apply(filesButton, "files", 18, 6)
        TabIcons.apply(peersButton, "peers", 18, 6)
        TabIcons.apply(trackersButton, "trackers", 18, 6)
        TabIcons.apply(webSeedsButton, "webseeds", 18, 6)
        TabIcons.apply(swarmButton, "swarm", 18, 6)
        TabIcons.apply(piecesButton, "pieces", 18, 6)
        TabIcons.apply(statisticsButton, "statistics", 18, 6)
        TabIcons.apply(commentButton, "comment", 18, 6)

        tabRowOne.addView(generalButton)
        tabRowOne.addView(filesButton)
        tabRowOne.addView(peersButton)

        tabRowTwo.addView(trackersButton)
        tabRowTwo.addView(webSeedsButton)
        tabRowTwo.addView(swarmButton)
        tabRowTwo.addView(piecesButton)
        tabRowTwo.addView(statisticsButton)
        tabRowTwo.addView(commentButton)

        deepBlueButtons(
            false,
            generalButton, filesButton, peersButton, trackersButton,
            webSeedsButton, swarmButton, piecesButton, statisticsButton, commentButton
        )

        val actionTitle = TextView(this).apply {
            text = "Actions"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 8)
        }

        val copyMagnet = Button(this).apply {
            text = "Copy Magnet"
            setOnClickListener {
                val magnet = TorrentNative.getTorrentMagnet(torrentIndex)
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Magnet", magnet))
                Toast.makeText(this@MainActivity, "Magnet copied", Toast.LENGTH_SHORT).show()
            }
        }

        val shareMagnet = Button(this).apply {
            text = "Share Magnet"
            setOnClickListener {
                val magnet = try {
                    TorrentNative.getTorrentMagnet(torrentIndex)
                } catch (_: Throwable) {
                    ""
                }

                if (magnet.isBlank() || !magnet.startsWith("magnet:")) {
                    Toast.makeText(this@MainActivity, "Magnet not available yet", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, magnet)
                }

                try {
                    startActivity(Intent.createChooser(send, "Share magnet link"))
                } catch (_: Throwable) {
                    Toast.makeText(this@MainActivity, "Could not open the share menu", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val streamButton = Button(this).apply {
            text = "Stream"
            setOnClickListener { launchStream(torrentIndex, null) }
        }

        val copyHash = Button(this).apply {
            text = "Copy Hash"
            setOnClickListener {
                val hash = TorrentNative.getTorrentHash(torrentIndex)
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Hash", hash))
                Toast.makeText(this@MainActivity, "Hash copied", Toast.LENGTH_SHORT).show()
            }
        }

        // Hybrid / v2 torrents also get a "Copy Hash v2" button.
        val hashV2ForButton = try {
            TorrentNative.infoHashV2(
                TorrentNative.getTorrentHash(torrentIndex),
                TorrentNative.getTorrentMagnet(torrentIndex)
            )
        } catch (e: Throwable) {
            "N/A"
        }
        val copyHashV2 = Button(this).apply {
            text = "Copy Hash v2"
            setOnClickListener {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Hash v2", hashV2ForButton))
                Toast.makeText(this@MainActivity, "Hash v2 copied", Toast.LENGTH_SHORT).show()
            }
        }

        fun copyText(label: String, text: String, doneMessage: String, emptyMessage: String) {
            if (text.isBlank() || text == "Invalid torrent" || text == "Metadata not ready") {
                Toast.makeText(this, emptyMessage, Toast.LENGTH_SHORT).show()
                return
            }
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(this, doneMessage, Toast.LENGTH_SHORT).show()
        }

        val copyName = Button(this).apply {
            text = "Copy Name"
            setOnClickListener {
                val info = try {
                    TorrentNative.getTorrentCopyInfo(torrentIndex).split("\n")
                } catch (_: Throwable) {
                    emptyList()
                }
                copyText("Name", info.getOrElse(0) { "" }, "Name copied", "Name not available yet")
            }
        }

        val copyComment = Button(this).apply {
            text = "Copy Comment"
            setOnClickListener {
                val comment = try {
                    TorrentNative.getTorrentComment(torrentIndex)
                } catch (_: Throwable) {
                    ""
                }
                copyText("Comment", comment, "Comment copied", "This torrent has no comment")
            }
        }

        val copyContentPath = Button(this).apply {
            text = "Copy Content Path"
            setOnClickListener {
                val info = try {
                    TorrentNative.getTorrentCopyInfo(torrentIndex).split("\n")
                } catch (_: Throwable) {
                    emptyList()
                }
                copyText("Content path", info.getOrElse(1) { "" }, "Content path copied", "Path not available yet")
            }
        }

        val pauseButton = Button(this).apply {
            text = "Pause"
            setOnClickListener {
                val intent = Intent(this@MainActivity, TorrentService::class.java)
                intent.putExtra("ACTION", "PAUSE_TORRENT")
                intent.putExtra("TORRENT_INDEX", torrentIndex)
                intent.putExtra("TORRENT_HASH", getSafeTorrentHashForAction(torrentIndex))
                intent.putExtra("TORRENT_MAGNET", getSafeTorrentMagnetForAction(torrentIndex))
                startTorrentService(intent)

                Toast.makeText(this@MainActivity, "Torrent paused", Toast.LENGTH_SHORT).show()
                // Stay on the tab the user is on - just refresh it.
                updateActiveDetailsTab()
            }
        }

        val resumeButton = Button(this).apply {
            text = "Resume"
            setOnClickListener {
                val intent = Intent(this@MainActivity, TorrentService::class.java)
                intent.putExtra("ACTION", "RESUME_TORRENT")
                intent.putExtra("TORRENT_INDEX", torrentIndex)
                intent.putExtra("TORRENT_HASH", getSafeTorrentHashForAction(torrentIndex))
                intent.putExtra("TORRENT_MAGNET", getSafeTorrentMagnetForAction(torrentIndex))
                startTorrentService(intent)

                Toast.makeText(this@MainActivity, "Torrent resumed", Toast.LENGTH_SHORT).show()
                // Stay on the tab the user is on - just refresh it.
                updateActiveDetailsTab()
            }
        }


        // Feature 3: Sequential Download & First/Last Piece Priority.
        // Both call native directly by info-hash (never the list index,
        // which can shift) and persist in SharedPreferences the moment
        // the engine confirms the change actually took effect - never
        // optimistically, so a failed apply (e.g. metadata not ready
        // yet for first/last priority) never gets saved as if it worked.
        fun pieceSettingToggleButton(
            onLabel: String,
            offLabel: String,
            prefs: SharedPreferences,
            getEngine: (String) -> Boolean,
            setEngine: (String, Boolean) -> Boolean,
            enableMessage: String,
            disableMessage: String,
            notReadyMessage: String,
            colorState: Boolean = false
        ): Button {
            lateinit var button: Button

            fun currentHash(): String = getSafeTorrentHashForAction(torrentIndex)

            fun relabel() {
                val hash = currentHash()

                val enabled = if (hash.isBlank()) {
                    false
                } else {
                    try {
                        getEngine(hash)
                    } catch (_: Throwable) {
                        false
                    }
                }

                val label = if (enabled) onLabel else offLabel

                if (!colorState) {
                    button.text = label
                } else {
                    // "DHT: On for this torrent" - everything after the colon
                    // ("On for this torrent") is drawn bold in bright green
                    // for On, bright red for Off.
                    val spannable = android.text.SpannableString(label)
                    val start = label.indexOf(": ") + 2
                    val end = label.length
                    if (start in 2 until end) {
                        val word = label.substring(start).substringBefore(' ')
                        val color = if (word == "On") "#00E676" else "#FF1744"
                        spannable.setSpan(
                            android.text.style.ForegroundColorSpan(Color.parseColor(color)),
                            start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        spannable.setSpan(
                            android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                            start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    button.text = spannable
                }
            }

            button = Button(this).apply {
                setOnClickListener {
                    val hash = currentHash()

                    if (hash.isBlank()) {
                        Toast.makeText(
                            this@MainActivity,
                            "Torrent hash not available yet",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }

                    val currentlyEnabled = try {
                        getEngine(hash)
                    } catch (e: Throwable) {
                        Log.e("TorrentOrLT", "piece setting getEngine() threw", e)
                        false
                    }
                    val newValue = !currentlyEnabled

                    val applied = try {
                        setEngine(hash, newValue)
                    } catch (e: Throwable) {
                        Log.e("TorrentOrLT", "piece setting setEngine() threw", e)
                        false
                    }

                    if (applied) {
                        prefs.edit()
                            .putBoolean(normalizeHashForDateKey(hash), newValue)
                            .apply()

                        Toast.makeText(
                            this@MainActivity,
                            if (newValue) enableMessage else disableMessage,
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            notReadyMessage,
                            Toast.LENGTH_LONG
                        ).show()
                    }

                    relabel()
                }
            }

            relabel()
            return button
        }

        val sequentialButton = pieceSettingToggleButton(
            onLabel = "Sequential Download: On",
            offLabel = "Sequential Download: Off",
            prefs = sequentialDownloadPrefs(),
            getEngine = { h -> TorrentNative.getSequentialDownload(h) },
            setEngine = { h, v -> TorrentNative.setSequentialDownload(h, v) },
            enableMessage = "Sequential download enabled",
            disableMessage = "Sequential download disabled",
            notReadyMessage = "Could not change sequential download"
        )

        // Per-torrent DHT switch. The "enabled" value used by this helper
        // means "DHT turned OFF for this torrent", so the labels read the
        // other way round: On-label shows when it is switched off.
        val dhtButton = pieceSettingToggleButton(
            onLabel = "DHT: Off for this torrent",
            offLabel = "DHT: On for this torrent",
            prefs = getSharedPreferences("torrent_dht_disabled", MODE_PRIVATE),
            getEngine = { h -> TorrentNative.getTorrentDhtDisabled(h) },
            setEngine = { h, v -> TorrentNative.setTorrentDhtDisabled(h, v) },
            enableMessage = "DHT turned off for this torrent (takes effect on its next announce)",
            disableMessage = "DHT turned on for this torrent",
            notReadyMessage = "Could not change DHT for this torrent yet",
            colorState = true
        )

        val pexButton = pieceSettingToggleButton(
            onLabel = "PEX: Off for this torrent",
            offLabel = "PEX: On for this torrent",
            prefs = getSharedPreferences("torrent_pex_disabled", MODE_PRIVATE),
            getEngine = { h -> TorrentNative.getTorrentPexDisabled(h) },
            setEngine = { h, v -> TorrentNative.setTorrentPexDisabled(h, v) },
            enableMessage = "PEX turned off for this torrent",
            disableMessage = "PEX turned on for this torrent",
            notReadyMessage = "Could not change PEX for this torrent yet",
            colorState = true
        )

        val lsdButton = pieceSettingToggleButton(
            onLabel = "LSD: Off for this torrent",
            offLabel = "LSD: On for this torrent",
            prefs = getSharedPreferences("torrent_lsd_disabled", MODE_PRIVATE),
            getEngine = { h -> TorrentNative.getTorrentLsdDisabled(h) },
            setEngine = { h, v -> TorrentNative.setTorrentLsdDisabled(h, v) },
            enableMessage = "LSD turned off for this torrent",
            disableMessage = "LSD turned on for this torrent",
            notReadyMessage = "Could not change LSD for this torrent yet",
            colorState = true
        )

        val firstLastButton = pieceSettingToggleButton(
            onLabel = "First/Last Piece Priority: On",
            offLabel = "First/Last Piece Priority: Off",
            prefs = firstLastPriorityPrefs(),
            getEngine = { h -> TorrentNative.getFirstLastPiecePriority(h) },
            setEngine = { h, v -> TorrentNative.setFirstLastPiecePriority(h, v) },
            enableMessage = "First/last piece priority enabled",
            disableMessage = "First/last piece priority disabled",
            notReadyMessage = "Could not change this yet - the torrent's " +
                    "metadata may still be loading. Try again in a moment."
        )

        // Per-torrent "Announce to all trackers" On / Off. libtorrent has no
        // per-torrent switch for this, so while it is On the service announces
        // this torrent to every tracker again every 30 minutes (and once now).
        val announceAllPrefs = getSharedPreferences("torrent_announce_all", MODE_PRIVATE)
        val announceTorrentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val announceTorrentOn = Button(this).apply { tag = "keep_text_color" }
        val announceTorrentOff = Button(this).apply { tag = "keep_text_color" }

        fun refreshAnnounceTorrentButtons() {
            val hash = getSafeTorrentHashForAction(torrentIndex)
            // A torrent with no choice of its own follows the global switch
            // (Network Features), which is On unless turned off.
            val key = normalizeHashForDateKey(hash)
            val globalOn = getSharedPreferences("network_features", MODE_PRIVATE)
                .getBoolean("announce_all", true)
            val on = hash.isNotBlank() &&
                (if (announceAllPrefs.contains(key)) announceAllPrefs.getBoolean(key, false) else globalOn)
            announceTorrentOn.text = if (on) "[Announce to all trackers: On]" else "Announce to all trackers: On"
            announceTorrentOff.text = if (!on) "[Off]" else "Off"
            if (on) {
                announceTorrentOn.setTextColor(Color.parseColor("#00E676"))
                announceTorrentOff.setTextColor(normalButtonTextColors())
            } else {
                announceTorrentOn.setTextColor(normalButtonTextColors())
                announceTorrentOff.setTextColor(Color.parseColor("#FF1744"))
            }
        }

        announceTorrentOn.setOnClickListener {
            val hash = getSafeTorrentHashForAction(torrentIndex)
            if (hash.isBlank()) {
                Toast.makeText(this@MainActivity, "Torrent hash not available yet", Toast.LENGTH_SHORT).show()
            } else {
                announceAllPrefs.edit().putBoolean(normalizeHashForDateKey(hash), true).apply()
                val sent = try {
                    TorrentNative.announceToAllTrackers(hash)
                } catch (_: Throwable) {
                    false
                }
                Toast.makeText(
                    this@MainActivity,
                    if (sent) "Announcing to all trackers for this torrent (repeats every 30 min)"
                    else "On - will announce to all trackers when the torrent is ready",
                    Toast.LENGTH_SHORT
                ).show()
                refreshAnnounceTorrentButtons()
            }
        }
        announceTorrentOff.setOnClickListener {
            val hash = getSafeTorrentHashForAction(torrentIndex)
            if (hash.isNotBlank()) {
                announceAllPrefs.edit().putBoolean(normalizeHashForDateKey(hash), false).apply()
                Toast.makeText(this@MainActivity, "Off for this torrent: no extra announces every 30 min", Toast.LENGTH_SHORT).show()
                refreshAnnounceTorrentButtons()
            }
        }
        TabIcons.apply(announceTorrentOn, "announce", 18, 6)
        TabIcons.apply(announceTorrentOff, "poweroff", 18, 6)
        announceTorrentRow.addView(
            announceTorrentOn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        announceTorrentRow.addView(
            announceTorrentOff,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.45f)
        )
        refreshAnnounceTorrentButtons()
        announceTorrentRow.post { refreshAnnounceTorrentButtons() }

        // Feature 1: per-torrent speed limit override. 0 or blank means
        // no cap of its own for this torrent - the global limit (Speed
        // Limits screen) still applies on top, same as any other torrent.
        val savedTorrentLimits = try {
            TorrentNative.getTorrentSpeedLimits(getSafeTorrentHashForAction(torrentIndex))
        } catch (_: Throwable) {
            ""
        }

        val savedLimitParts = savedTorrentLimits.split("|")
        val savedTorrentUploadBytes = savedLimitParts.getOrNull(0)?.toIntOrNull() ?: 0
        val savedTorrentDownloadBytes = savedLimitParts.getOrNull(1)?.toIntOrNull() ?: 0

        val speedLimitLabel = TextView(this).apply {
            text = "Per-Torrent Speed Limit (KB/s, 0 or blank = use global)"
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 4)
        }

        val uploadLimitInput = EditText(this).apply {
            hint = "Upload KB/s - unlimited"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(
                if (savedTorrentUploadBytes > 0) (savedTorrentUploadBytes / 1024).toString() else ""
            )
        }

        val downloadLimitInput = EditText(this).apply {
            hint = "Download KB/s - unlimited"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(
                if (savedTorrentDownloadBytes > 0) (savedTorrentDownloadBytes / 1024).toString() else ""
            )
        }

        val applySpeedLimitButton = Button(this).apply {
            text = "Apply Torrent Speed Limit"
            setOnClickListener {
                val hash = getSafeTorrentHashForAction(torrentIndex)

                if (hash.isBlank()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Torrent hash not available yet",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                val uploadKb = uploadLimitInput.text.toString().toIntOrNull() ?: 0
                val downloadKb = downloadLimitInput.text.toString().toIntOrNull() ?: 0

                val uploadBytes = if (uploadKb > 0) uploadKb * 1024 else 0
                val downloadBytes = if (downloadKb > 0) downloadKb * 1024 else 0

                val applied = try {
                    TorrentNative.setTorrentSpeedLimits(hash, uploadBytes, downloadBytes)
                } catch (e: Throwable) {
                    Log.e("TorrentOrLT", "setTorrentSpeedLimits(...) threw", e)
                    false
                }

                if (applied) {
                    torrentSpeedLimitPrefs().edit()
                        .putString(
                            normalizeHashForDateKey(hash),
                            "$uploadBytes|$downloadBytes"
                        )
                        .apply()

                    Toast.makeText(
                        this@MainActivity,
                        "Torrent speed limit applied",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Could not apply torrent speed limit",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        val forceReannounce = Button(this).apply {
            text = "Force Reannounce"
            setOnClickListener {
                TorrentNative.forceReannounce(torrentIndex)
                Toast.makeText(this@MainActivity, "Reannounce sent", Toast.LENGTH_SHORT).show()
                updateActiveDetailsTab()
            }
        }

        val forceRecheck = Button(this).apply {
            text = "Force Recheck"
            setOnClickListener {
                TorrentNative.forceRecheck(torrentIndex)
                Toast.makeText(this@MainActivity, "Force recheck started", Toast.LENGTH_SHORT).show()
                updateActiveDetailsTab()
            }
        }

        val openFolderButton = Button(this).apply {
            text = "Open destination folder"
            setOnClickListener {
                val hash = getSafeTorrentHashForAction(torrentIndex)
                val folder = getSavedSaveFolderForHash(hash) ?: getGlobalSaveFolder()
                openDownloadFolder(folder)
            }
        }

        // Feature: lets a torrent added by magnet link or bare info-hash be
        // saved as a real .torrent file once its metadata has arrived (the
        // handle has nothing to export before then - that's the normal,
        // expected state for a magnet still resolving, not an error).
        val saveTorrentFileButton = Button(this).apply {
            text = "Save as .torrent File"
            setOnClickListener {
                val hash = getSafeTorrentHashForAction(torrentIndex)

                if (hash.isBlank()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Torrent hash not available yet",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                val destFolder = File(savePath, "Saved Torrent Files")
                destFolder.mkdirs()

                val savedPath = try {
                    TorrentNative.saveTorrentFile(hash, destFolder.absolutePath)
                } catch (e: Throwable) {
                    Log.e("TorrentOrLT", "saveTorrentFile(...) threw", e)
                    ""
                }

                if (savedPath.isNotBlank()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Saved to $savedPath",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Couldn't save yet - metadata hasn't finished " +
                                "downloading for this torrent",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        // Feature 5: moves this torrent's already-downloaded files to a
        // new folder. Unlike the add-time pickers, this one acts on a
        // torrent that may already have data on disk, so it always goes
        // through moveTorrentStorage() (never a plain prefs-only change).
        val changeSaveFolderButton = Button(this).apply {
            text = "Change Save Folder"
            saveFolderPicture(this)
            setOnClickListener {
                val hash = getSafeTorrentHashForAction(torrentIndex)

                if (hash.isBlank()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Torrent hash not available yet",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                val currentFolder = getSavedSaveFolderForHash(hash) ?: getGlobalSaveFolder()

                showFolderPickerDialog(currentFolder) { newPath ->
                    val moved = try {
                        TorrentNative.moveTorrentStorage(hash, newPath)
                    } catch (e: Throwable) {
                        Log.e("TorrentOrLT", "moveTorrentStorage(...) threw", e)
                        false
                    }

                    if (moved) {
                        saveSaveFolderForHash(hash, newPath)

                        Toast.makeText(
                            this@MainActivity,
                            "Moving files to $newPath - this may take a " +
                                    "moment for large torrents. Check the " +
                                    "Execution Log for when it's done.",
                            Toast.LENGTH_LONG
                        ).show()

                        // Stay on the tab the user is on - just refresh it.
                        updateActiveDetailsTab()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Could not change save folder",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        // Feature: Delete Torrent, right inside the detail screen - same
        // Cancel / Delete Torrent Only / Delete Torrent + Files choice as
        // the list card's existing Remove button (showRemoveDialog), just
        // worded "Delete" and reachable without going back to the list.
        val deleteButton = Button(this).apply {
            text = "Delete Torrent"
            setOnClickListener {
                showDeleteDialogFromDetails(torrentIndex)
            }
        }

        val backButton = Button(this).apply {
            text = "Back"
            setOnClickListener { showMainScreen() }
        }

        root.addView(title)
        root.addView(horizontalScrollFor(tabRowOne))
        root.addView(horizontalScrollFor(tabRowTwo))
        root.addView(pieceBox)
        root.addView(actionsLayout)
        root.addView(contentText)
        root.addView(fileListLayout)
        TabIcons.apply(copyMagnet, "magnet", 18, 6)
        TabIcons.apply(copyHash, "hash", 18, 6)
        TabIcons.apply(shareMagnet, "share", 18, 6)
        TabIcons.apply(copyHashV2, "hash", 18, 6)
        TabIcons.apply(copyName, "copy", 18, 6)
        TabIcons.apply(copyComment, "comment", 18, 6)
        TabIcons.apply(copyContentPath, "folder", 18, 6)
        TabIcons.apply(streamButton, "stream", 18, 6)
        TabIcons.apply(pauseButton, "pause", 18, 6)
        TabIcons.apply(resumeButton, "play", 18, 6)
        TabIcons.apply(deleteButton, "trashred", 18, 6)
        TabIcons.apply(sequentialButton, "sequential", 18, 6)
        TabIcons.apply(firstLastButton, "flag", 18, 6)
        TabIcons.apply(dhtButton, "network", 18, 6)
        TabIcons.apply(pexButton, "peers", 18, 6)
        TabIcons.apply(lsdButton, "connection", 18, 6)
        TabIcons.apply(applySpeedLimitButton, "speed", 18, 6)
        TabIcons.apply(forceReannounce, "reannounce", 18, 6)
        TabIcons.apply(forceRecheck, "recheck", 18, 6)
        TabIcons.apply(openFolderButton, "folder", 18, 6)
        TabIcons.apply(saveTorrentFileButton, "save", 18, 6)
        TabIcons.apply(changeSaveFolderButton, "edit", 18, 6)
        TabIcons.apply(backButton, "back", 18, 6)

        deepBlueButtons(
            true,
            copyMagnet, copyHash, copyHashV2, copyName, copyComment, copyContentPath, shareMagnet, streamButton, pauseButton, resumeButton, deleteButton,
            sequentialButton, firstLastButton, dhtButton, pexButton, lsdButton, applySpeedLimitButton,
            forceReannounce, forceRecheck, openFolderButton, announceTorrentOn, announceTorrentOff,
            saveTorrentFileButton, changeSaveFolderButton
        )

        root.addView(actionTitle)
        root.addView(copyMagnet)
        root.addView(copyHash)
        if (hashV2ForButton != "N/A") {
            root.addView(copyHashV2)
        }
        root.addView(copyName)
        root.addView(copyComment)
        root.addView(copyContentPath)
        root.addView(shareMagnet)
        root.addView(streamButton)
        root.addView(pauseButton)
        root.addView(resumeButton)
        root.addView(deleteButton)
        root.addView(sequentialButton)
        root.addView(firstLastButton)
        root.addView(dhtButton)
        root.addView(pexButton)
        root.addView(lsdButton)
        root.addView(announceTorrentRow)
        root.addView(speedLimitLabel)
        root.addView(uploadLimitInput)
        root.addView(downloadLimitInput)
        root.addView(applySpeedLimitButton)
        root.addView(forceReannounce)
        root.addView(forceRecheck)
        root.addView(openFolderButton)
        root.addView(saveTorrentFileButton)
        root.addView(changeSaveFolderButton)

        val outerScroll = ScrollView(this).apply {
            addView(root)
        }

        // Back arrow pinned at the top-left (no scrolling to the bottom to
        // leave this screen). The bottom Back button it replaces is gone.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(13, 71, 161))
            setPadding(8, 32, 8, 32)
            elevation = 12f

            // The arrow is drawn (not the text glyph) so it sits exactly in
            // the vertical centre of the bar.
            addView(android.widget.ImageView(this@MainActivity).apply {
                setImageDrawable(BarIconDrawable("back"))
                applyBarPressFlash(this)
                setOnClickListener { showMainScreen() }
            }, LinearLayout.LayoutParams(
                (48 * resources.displayMetrics.density).toInt(),
                (48 * resources.displayMetrics.density).toInt()
            ))

            addView(TextView(this@MainActivity).apply {
                text = "Torrent Details"
                textSize = 24f
                setTextColor(Color.WHITE)
                setPadding(15, 0, 0, 0)
            })

            // Pause / Resume and Delete stay in reach at the top right, so
            // they no longer need a scroll down to the Actions list.
            addView(android.view.View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))

            val dens = resources.displayMetrics.density
            fun barIconView(icon: BarIconDrawable): android.widget.ImageView {
                return android.widget.ImageView(this@MainActivity).apply {
                    setImageDrawable(icon)
                    val pad = (10 * dens).toInt()
                    setPadding(pad, pad, pad, pad)
                    val ring = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(Color.parseColor("#4FC3F7"))
                        setStroke((2 * dens).toInt().coerceAtLeast(1), Color.WHITE)
                    }
                    background = android.graphics.drawable.StateListDrawable().apply {
                        addState(intArrayOf(android.R.attr.state_pressed), ring)
                        addState(intArrayOf(android.R.attr.state_activated), ring)
                        addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                    }
                }
            }

            val pauseIcon = BarIconDrawable(
                if (getTorrentStatusLine(torrentIndex).lowercase().contains("paused")) "play" else "pause"
            )
            val pauseBarBtn = barIconView(pauseIcon)
            litClick(pauseBarBtn, 30L) {
                if (pauseIcon.kind == "play") {
                    resumeButton.performClick()
                    pauseIcon.kind = "pause"
                } else {
                    pauseButton.performClick()
                    pauseIcon.kind = "play"
                }
                pauseIcon.invalidateSelf()
            }
            val deleteBarBtn = barIconView(BarIconDrawable("trash"))
            litClick(deleteBarBtn, 30L) { deleteButton.performClick() }

            // Medium spacing: well away from the screen edge, and a clear gap
            // between the two, so each is easy to hit.
            val iconSize = (48 * dens).toInt()
            addView(pauseBarBtn, LinearLayout.LayoutParams(iconSize, iconSize))
            addView(deleteBarBtn, LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginStart = (4 * dens).toInt()
                marginEnd = (37 * dens).toInt()
            })

            // Keeps Pause / Resume in step with the torrent while this screen
            // is open (also after it is changed from the notification).
            val keepInStep = object : Runnable {
                override fun run() {
                    if (!pauseBarBtn.isAttachedToWindow) return
                    val kind = if (getTorrentStatusLine(torrentIndex).lowercase().contains("paused")) "play" else "pause"
                    if (pauseIcon.kind != kind) {
                        pauseIcon.kind = kind
                        pauseIcon.invalidateSelf()
                    }
                    pauseBarBtn.postDelayed(this, 1500L)
                }
            }
            pauseBarBtn.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: android.view.View) {
                    v.postDelayed(keepInStep, 1500L)
                }
                override fun onViewDetachedFromWindow(v: android.view.View) {}
            })
        }

        val container = LinearLayout(this).apply {
            tag = "has_bar"
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor())
            addView(topBar)
            addView(
                filesTopBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                outerScroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
            addView(
                filesBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        setContentView(container)
        showGeneralTab()
    }

    private fun showPiecesDetails(
        torrentIndex: Int,
        contentText: TextView
    ) {
        val pieceInfo = try {
            TorrentNative.getTorrentPieces(torrentIndex)
        } catch (e: Throwable) {
            "Could not load pieces"
        }

        val pieceSize = try {
            TorrentNative.getTorrentPieceSize(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        val stateText = try {
            TorrentNative.getTorrentPieceStates(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        if (stateText.startsWith("OK|")) {
            contentText.text = buildColoredPieceMap(stateText, pieceSize)
            return
        }

        contentText.text =
            if (pieceSize.isBlank()) {
                pieceInfo
            } else {
                "$pieceInfo\n\n$pieceSize"
            }
    }

    // Four-state piece map: downloaded (teal-green), downloading now
    // (amber), missing but wanted (dark grey), skipped because its file is
    // not selected (very faint grey). Same colours as the Web UI.
    private fun buildColoredPieceMap(stateText: String, pieceSize: String): CharSequence {
        val newline = stateText.indexOf('\n')
        val header = stateText.substring(0, if (newline < 0) stateText.length else newline).split("|")
        val states = if (newline < 0) "" else stateText.substring(newline + 1)

        val total = header.getOrNull(1)?.toIntOrNull() ?: states.length
        val completed = header.getOrNull(2)?.toIntOrNull() ?: 0
        val sizeBytes = header.getOrNull(3) ?: "?"
        val percent = if (total > 0) (completed.toLong() * 100L / total).toInt() else 0

        val haveColor = Color.parseColor("#4DA3FF")
        val downloadingColor = Color.parseColor("#4CD964")
        val missingColor = Color.parseColor("#6B7686")
        val skippedColor = Color.parseColor("#2C3442")

        val out = android.text.SpannableStringBuilder()

        out.append("Pieces\n\n")
        out.append("Completed: $completed / $total\n")
        out.append("Progress: $percent%\n")
        out.append("Piece size: ${formatSize(sizeBytes.toLongOrNull() ?: 0L)}\n\n")

        fun legend(color: Int, label: String) {
            val start = out.length
            out.append("\u25A0")
            out.setSpan(
                android.text.style.ForegroundColorSpan(color),
                start,
                out.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            out.append(" $label    ")
        }

        legend(haveColor, "downloaded")
        legend(downloadingColor, "downloading")
        out.append("\n")
        legend(missingColor, "missing")
        legend(skippedColor, "skipped (file not selected)")
        out.append("\n\n")

        val perLine = 40
        var runStart = out.length
        var runColor = -1

        fun closeRun() {
            if (runColor != -1 && out.length > runStart) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(runColor),
                    runStart,
                    out.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        for (p in states.indices) {
            val color = when (states[p]) {
                '2' -> haveColor
                '1' -> downloadingColor
                'x' -> skippedColor
                else -> missingColor
            }

            if (color != runColor) {
                closeRun()
                runStart = out.length
                runColor = color
            }

            out.append("\u25A0")

            if ((p + 1) % perLine == 0) {
                closeRun()
                out.append("\n")
                runStart = out.length
                runColor = -1
            }
        }

        closeRun()

        if (states.length < total) {
            out.append("\n\nShowing first ${states.length} of $total pieces.")
        }

        return out
    }

    // Auto-refresh all live tabs every 3 seconds.
    // The Files tab is only refreshed in place (progress bars), it is never
    // rebuilt here, because rebuilding throws away the user's tick boxes.
    private fun updateActiveDetailsTab() {
        val contentText = currentDetailsContentText ?: return
        val torrentIndex = currentDetailsTorrentIndex

        if (torrentIndex <= 0) {
            return
        }

        when (currentDetailsTab) {
            "General" -> showGeneralDetails(torrentIndex, contentText)
            "Peers" -> {
                contentText.text = try {
                    TorrentNative.getTorrentPeers(torrentIndex)
                } catch (e: Throwable) {
                    "Could not load peers"
                }
            }
            "Swarm" -> {
                contentText.text = colorSwarmHealth(try {
                    TorrentNative.getTorrentSwarmHealth(torrentIndex)
                } catch (e: Throwable) {
                    "Could not load swarm health"
                })
            }
            "Pieces" -> showPiecesDetails(torrentIndex, contentText)
            "Statistics" -> {
                contentText.text = highlightTimeLines(try {
                    TorrentNative.fixTimeLines(TorrentNative.getTorrentStatistics(torrentIndex), this@MainActivity, torrentIndex) +
                        "\n\nAuto-refresh: Every 1 second"
                } catch (e: Throwable) {
                    "Could not load statistics"
                })
            }
            "Comment" -> {
                contentText.text = try {
                    "Torrent Comment\n\n" + TorrentNative.getTorrentComment(torrentIndex)
                } catch (e: Throwable) {
                    "Could not load torrent comment"
                }
            }
            "Web Seeds" -> {
                contentText.text = try {
                    "Web Seeds\n\n" + TorrentNative.getTorrentWebSeeds(torrentIndex)
                } catch (e: Throwable) {
                    "Could not load web seeds"
                }
            }
            "Trackers" -> {
                renderTrackersTab(torrentIndex, contentText, currentDetailsFileListLayout)
            }
            "Files" -> {
                val fileListLayout = currentDetailsFileListLayout
                if (fileListLayout != null) {
                    if (
                        filesBuiltForIndex == torrentIndex &&
                        fileListLayout.childCount > 0
                    ) {
                        refreshFileProgressInPlace(torrentIndex)
                    } else {
                        // list not built yet (e.g. magnet metadata was not ready)
                        showFilesForOpening(
                            torrentIndex,
                            fileListLayout,
                            contentText
                        )
                    }
                }
            }
        }
    }


    private fun getTorrentAddedDate(hash: String): String {
        val key = normalizeHashForDateKey(hash)
        if (key.isBlank()) return "Unknown"

        val prefs = getSharedPreferences("torrent_dates", MODE_PRIVATE)
        val time = prefs.getLong("added_$key", 0L)

        return formatTorrentDate(time)
    }

    private fun getTorrentCompletedDate(hash: String): String {
        val key = normalizeHashForDateKey(hash)
        if (key.isBlank()) return "Not completed"

        val prefs = getSharedPreferences("torrent_dates", MODE_PRIVATE)
        val time = prefs.getLong("completed_$key", 0L)

        if (time <= 0L) {
            return "Not completed"
        }

        return formatTorrentDate(time)
    }

    private fun normalizeHashForDateKey(hash: String): String {
        return hash
            .trim()
            .lowercase()
            .replace(Regex("[^a-z0-9]"), "")
    }

    private fun formatTorrentDate(time: Long): String {
        if (time <= 0L) {
            return "Unknown"
        }

        return try {
            val formatter = SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss",
                Locale.getDefault()
            )

            formatter.format(Date(time))
        } catch (e: Throwable) {
            "Unknown"
        }
    }

    // Colour key under a bar: each entry is a coloured square plus a label.
    private fun barLegend(vararg items: Pair<Int, String>): TextView {
        val sb = android.text.SpannableStringBuilder()
        for ((i, item) in items.withIndex()) {
            // "Skipped" sits on its own line below the others.
            if (i > 0) sb.append(if (item.second == "Skipped") "\n" else "      ")
            val start = sb.length
            sb.append("\u25A0")
            sb.setSpan(
                SwatchSpan(item.first, resources.displayMetrics.density),
                start, sb.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sb.append(" ").append(item.second)
        }
        return TextView(this).apply {
            text = sb
            setTextColor(Color.rgb(190, 196, 206))
            textSize = 12f
            setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, (6 * resources.displayMetrics.density).toInt())
        }
    }

    private fun showGeneralDetails(
        torrentIndex: Int,
        contentText: TextView
    ) {
        // Progress bar of pieces (stays visible while seeding, solid blue
        // when everything is there). Hidden until the metadata is ready.
        try {
            val st = TorrentNative.getTorrentPieceStates(torrentIndex)
            val box = currentDetailsPieceBox
            val bar = currentDetailsPieceBar
            if (box != null && bar != null) {
                // "Progress: 100%" / "Progress: 50.25%" above the bar.
                bar.setLabel(pctLabel(extractPercentExact(getTorrentStatusLine(torrentIndex))))
                if (st.startsWith("OK|")) {
                    bar.setStates(st.substring(st.indexOf('\n') + 1))
                    box.visibility = android.view.View.VISIBLE
                    try {
                        currentDetailsAvailBar?.setAvailability(
                            TorrentNative.getTorrentPieceAvailability(torrentIndex)
                        )
                        // The separate copies figure (e.g. 31.027) next to the label.
                        val copies = TorrentNative.getTorrentAvailability(torrentIndex)
                        val copiesText = copies.toString()
                        val copiesNum = copiesText.trim().split(" ")[0].toDoubleOrNull()
                        val one = copiesNum != null && Math.abs(copiesNum - 1.0) < 0.005
                        currentDetailsAvailBar?.setLabel(
                            (copiesNum?.let { copiesText.trim().split(" ")[0] } ?: copiesText) +
                                if (one) " copy" else " copies"
                        )
                    } catch (_: Throwable) {
                    }
                } else if (st.startsWith("Metadata")) {
                    // Magnet with no peers yet: show empty bars.
                    bar.setStates("")
                    currentDetailsAvailBar?.setAvailability("")
                    currentDetailsAvailBar?.setLabel("0 copies")
                    box.visibility = android.view.View.VISIBLE
                } else {
                    box.visibility = android.view.View.GONE
                }
            }
        } catch (_: Throwable) {
            currentDetailsPieceBox?.visibility = android.view.View.GONE
        }

        val statusLine = getTorrentStatusLine(torrentIndex)
        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (e: Throwable) {
            "Hash not ready"
        }

        val addedDate = getTorrentAddedDate(hash)
        val completedDate = getTorrentCompletedDate(hash)

        val magnet = try {
            TorrentNative.getTorrentMagnet(torrentIndex)
        } catch (e: Throwable) {
            "Magnet not ready"
        }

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

        val pieceSize = try {
            TorrentNative.getTorrentPieceSize(torrentIndex)
        } catch (e: Throwable) {
            ""
        }

        // The tool that made the .torrent (qBittorrent, Transmission,
        // mktorrent, Deluge, rTorrent, ...), when the torrent itself says so.
        // libtorrent reads this straight from the "created by" field that
        // tool wrote into the .torrent file - TorrentOr doesn't guess it.
        //
        // It is often unavailable for a torrent added by MAGNET LINK: a
        // magnet only carries a hash, and the BitTorrent metadata exchange
        // that follows (BEP 9 / ut_metadata) only fetches the "info"
        // dictionary (file list + piece hashes) - "created by" and
        // "creation date" live outside "info", so they are never part of
        // what gets exchanged over a magnet. A .torrent FILE has both, but
        // even then some tools simply don't write this field.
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
            if (TorrentNative.isPrivateTorrent(torrentIndex)) {
                "Yes"
            } else {
                "No"
            }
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

        val name = extractTorrentName(statusLine, torrentIndex)
        val state = extractFieldAfterName(statusLine, 1)
        val progress = extractFieldAfterName(statusLine, 2)
        val download = extractFieldByPrefix(statusLine, "↓")
        val upload = extractFieldByPrefix(statusLine, "↑")
        val seeds = extractFieldByWord(statusLine, "Seeds")
        val peers = extractFieldByWord(statusLine, "Peers")
        val eta = extractEta(statusLine)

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
        text.append("ETA: ").append(eta).append("\n")
        text.append("Availability: ").append(availability).append("\n\n")

        text.append("Time\n")
        text.append("Added: ").append(addedDate).append("\n")
        text.append("Completed: ").append(completedDate).append("\n")

        val timeLines = try {
            TorrentNative.localiseLastSeen(TorrentNative.fixTimeLines(TorrentNative.getTorrentTimeLines(torrentIndex), this@MainActivity, torrentIndex))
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
        // Bug fix: swarmHealth (getTorrentSwarmHealth) already opens with
        // its own "Swarm Health" heading, so a "Swarm:" label here just
        // duplicated it - General used to show both stacked.
        text.append(swarmHealth).append("\n")
        text.append("Web Seeds: ").append(webSeedCount).append("\n")
        text.append("Private: ").append(privateTorrent).append("\n")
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

        if (pieceSize.isNotBlank()) {
            text.append(pieceSize).append("\n")
        }

        // Feature 5: this torrent's actual folder - either the one it was
        // added into, or wherever it's since been moved to.
        val currentTorrentSaveFolder =
            getSavedSaveFolderForHash(hash) ?: getGlobalSaveFolder()

        text.append("\nSave path:\n").append(currentTorrentSaveFolder).append("\n\n")
        // Like qBittorrent: v1 hash and v2 hash, "N/A" when a version is missing.
        text.append("Info Hash v1: ").append(TorrentNative.infoHashV1(hash, magnet)).append("\n")
        text.append("Info Hash v2: ").append(TorrentNative.infoHashV2(hash, magnet)).append("\n\n")
        text.append("Magnet:\n").append(magnet)

        contentText.text = colorSectionHeadings(highlightTimeLines(colorSwarmHealth(text.toString())))
    }

    private fun getTorrentStatusLine(torrentIndex: Int): String {
        val status = try {
            TorrentNative.getDetailedStatus()
        } catch (e: Throwable) {
            ""
        }

        val lines = status.lines().filter { it.isNotBlank() }

        return if (torrentIndex - 1 in lines.indices) {
            lines[torrentIndex - 1]
        } else {
            ""
        }
    }

    private fun extractTorrentName(
        statusLine: String,
        torrentIndex: Int
    ): String {
        if (statusLine.isBlank()) {
            return "Torrent $torrentIndex"
        }

        val parts = statusLine.split(" • ")

        return parts.firstOrNull()?.ifBlank {
            "Torrent $torrentIndex"
        } ?: "Torrent $torrentIndex"
    }

    private fun extractFieldAfterName(
        statusLine: String,
        fieldIndex: Int
    ): String {
        val parts = statusLine.split(" • ")

        return parts.getOrNull(fieldIndex) ?: "--"
    }

    private fun extractFieldByPrefix(
        statusLine: String,
        prefix: String
    ): String {
        val parts = statusLine.split(" • ")

        return parts.firstOrNull {
            it.trim().startsWith(prefix)
        } ?: "--"
    }

    private fun extractFieldByWord(
        statusLine: String,
        word: String
    ): String {
        val parts = statusLine.split(" • ")

        return parts.firstOrNull {
            it.trim().startsWith(word)
        }?.removePrefix(word)?.trim() ?: "--"
    }

    private fun extractEta(statusLine: String): String {
        val parts = statusLine.split(" • ")

        return parts.firstOrNull {
            it.trim().startsWith("ETA:")
        }?.removePrefix("ETA:")?.trim() ?: "--"
    }


    private fun getSavedFileSelectionForTorrent(torrentIndex: Int): Set<Int>? {
        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        if (hash.isBlank() || hash == "Hash not ready" || hash == "Invalid torrent") {
            return null
        }

        val key = normalizeHashForDateKey(hash)
        if (key.isBlank()) {
            return null
        }

        val prefs = getSharedPreferences("file_priorities", MODE_PRIVATE)
        val value = prefs.getString("selected_$key", null) ?: return null

        return value
            .split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .toSet()
    }

    private fun saveFileSelectionForTorrent(
        torrentIndex: Int,
        selectedIndexes: Set<Int>
    ) {
        val hash = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        if (hash.isBlank() || hash == "Hash not ready" || hash == "Invalid torrent") {
            return
        }

        val key = normalizeHashForDateKey(hash)
        if (key.isBlank()) {
            return
        }

        val value = selectedIndexes.sorted().joinToString(",")

        getSharedPreferences("file_priorities", MODE_PRIVATE)
            .edit()
            .putString("selected_$key", value)
            .commit()
    }


    private data class TorrentFileProgress(
        val name: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val percent: Int
    )

    private fun getTorrentFileProgressMap(torrentIndex: Int): Map<Int, TorrentFileProgress> {
        val progressData = try {
            TorrentNative.getTorrentFileProgress(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        if (
            progressData.isBlank() ||
            progressData == "Metadata not ready" ||
            progressData == "Invalid torrent" ||
            progressData == "Progress not ready" ||
            progressData == "No files"
        ) {
            return emptyMap()
        }

        val map = mutableMapOf<Int, TorrentFileProgress>()

        for (line in progressData.lines()) {
            if (line.isBlank()) continue

            val parts = line.split("|", limit = 5)
            if (parts.size < 5) continue

            val index = parts[0].toIntOrNull() ?: continue
            val name = parts[1]
            val downloaded = parts[2].toLongOrNull() ?: 0L
            val total = parts[3].toLongOrNull() ?: 0L
            val percent = (parts[4].toIntOrNull() ?: 0).coerceIn(0, 100)

            map[index] = TorrentFileProgress(
                name = name,
                downloadedBytes = downloaded,
                totalBytes = total,
                percent = percent
            )
        }

        return map
    }

    // Feature: per-file Seeds/Peers and "Uploading to" (see
    // getTorrentFileSwarm in TorrentNative.kt/torrentor.cpp for how these
    // are actually computed - from connected peers' own piece bitfields
    // and choke state, since libtorrent has no per-file counter for any
    // of this). totalSeeds/totalPeers are the same tracker-reported swarm
    // totals the main card's "Seeds X (Y)" shows - libtorrent has no such
    // total scoped to one file, so every file in a given torrent carries
    // the same pair here. uploading is genuinely per-file.
    private data class FileSwarm(
        val seeds: Int,
        val peers: Int,
        val totalSeeds: Int,
        val totalPeers: Int,
        val uploading: Int,
        // % of this file's pieces that we or a connected peer has; -1 = unknown
        val availability: Int = -1,
        // distributed copies x1000 (1234 = 1.234 copies); -1 = unknown
        val copiesMilli: Int = -1
    )

    private fun formatFileAvailability(swarm: FileSwarm?): String {
        val a = swarm?.availability ?: -1
        val c = swarm?.copiesMilli ?: -1

        val pct = if (a < 0) "Availability --" else "Availability $a%"
        val copies = if (c < 0) "Copies --" else "Copies " + String.format(java.util.Locale.US, "%.3f", c / 1000.0)

        return "$pct  •  $copies"
    }

    // Matches the main card's own "Uploading to: N peer(s)" wording
    // (st.num_uploads) so the per-file line reads the same way.
    private fun formatUploadingTo(count: Int): String {
        return "Uploading to " + count + if (count == 1) " peer" else " peers"
    }

    private fun getTorrentFileSwarmMap(torrentIndex: Int): Map<Int, FileSwarm> {
        val swarmData = try {
            TorrentNative.getTorrentFileSwarm(torrentIndex)
        } catch (_: Throwable) {
            ""
        }

        if (
            swarmData.isBlank() ||
            swarmData == "Metadata not ready" ||
            swarmData == "Invalid torrent" ||
            swarmData == "Peers not ready" ||
            swarmData == "No files"
        ) {
            return emptyMap()
        }

        val map = mutableMapOf<Int, FileSwarm>()

        for (line in swarmData.lines()) {
            if (line.isBlank()) continue

            val parts = line.split("|", limit = 8)
            if (parts.size < 6) continue

            val index = parts[0].toIntOrNull() ?: continue
            val seeds = parts[1].toIntOrNull() ?: 0
            val peers = parts[2].toIntOrNull() ?: 0
            val totalSeeds = parts[3].toIntOrNull() ?: 0
            val totalPeers = parts[4].toIntOrNull() ?: 0
            val uploading = parts[5].toIntOrNull() ?: 0
            val availability = parts.getOrNull(6)?.toIntOrNull() ?: -1
            val copiesMilli = parts.getOrNull(7)?.toIntOrNull() ?: -1

            map[index] = FileSwarm(
                seeds, peers, totalSeeds, totalPeers, uploading, availability, copiesMilli
            )
        }

        return map
    }

    private fun showFilesForOpening(
        torrentIndex: Int,
        fileListLayout: LinearLayout,
        contentText: TextView
    ) {
        // If this is only a rebuild of the same torrent's list, keep the ticks
        // the user has changed but not applied yet.
        val previousPending: Set<Int>? =
            if (filesBuiltForIndex == torrentIndex) {
                filesPendingSelection?.toSet()
            } else {
                null
            }

        fileListLayout.removeAllViews()
        currentDetailsFilesBar?.apply {
            removeAllViews()
            visibility = android.view.View.GONE
        }
        currentDetailsFilesTopBar?.apply {
            removeAllViews()
            visibility = android.view.View.GONE
        }
        filesProgressViews.clear()
        filesPercentLabels.clear()
        filesPrevProgressSnapshot.clear()
        filesBuiltForIndex = -1
        filesPendingSelection = null

        val fileData = try {
            TorrentNative.getTorrentFilesByIndex(torrentIndex)
        } catch (e: Throwable) {
            "Could not read files"
        }

        if (
            fileData.isBlank() ||
            fileData == "Metadata not ready" ||
            fileData == "Invalid torrent" ||
            fileData == "No files"
        ) {
            contentText.text = fileData
            return
        }

        val progressMap = getTorrentFileProgressMap(torrentIndex)
        val swarmMap = getTorrentFileSwarmMap(torrentIndex)

        // Feature 5: this torrent's actual folder, for locating its
        // downloaded files below - not always the global default anymore.
        val torrentHashForFiles = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }
        val torrentSaveFolder =
            getSavedSaveFolderForHash(torrentHashForFiles) ?: getGlobalSaveFolder()

        contentText.text =
            "Files\n\n" +
                    "Tick the files you want TorrentOr to download.\n" +
                    "Untick files you want to skip.\n" +
                    "Then press Apply File Selection.\n\n" +
                    "Each file shows its own download progress.\n" +
                    "Tap Open beside a file to open it.\n" +
                    "Long press Open for Share / Delete / Rename."

        val selected = mutableSetOf<Int>()
        filesPendingSelection = selected
        val allIndexes = mutableSetOf<Int>()
        val checkBoxes = mutableListOf<CheckBox>()
        val savedSelection = getSavedFileSelectionForTorrent(torrentIndex)
        val lines = fileData.split("\n").filter { it.isNotBlank() }

        // Stacked pinned bars (top and bottom of the screen): Select All and
        // Select None side by side, Apply File Selection full width below.
        fun fillPinnedBar(bar: LinearLayout) {
            bar.removeAllViews()
            val allBtn = Button(this).apply {
                text = "Select All"
                TabIcons.apply(this, "selectall", 18, 6)
                setOnClickListener {
                    selected.clear()
                    selected.addAll(allIndexes)
                    for (checkBox in checkBoxes) {
                        checkBox.isChecked = true
                    }
                }
            }
            val noneBtn = Button(this).apply {
                text = "Select None"
                TabIcons.apply(this, "selectnone", 18, 6)
                setOnClickListener {
                    selected.clear()
                    for (checkBox in checkBoxes) {
                        checkBox.isChecked = false
                    }
                }
            }
            val applyBtn = Button(this).apply {
                text = "Apply File Selection"
                TabIcons.apply(this, "check", 18, 6)
                setOnClickListener {
                    applyFilePrioritySelection(
                        torrentIndex,
                        selected,
                        fileListLayout,
                        contentText
                    )
                }
            }
            deepBlueButtons(true, allBtn, noneBtn, applyBtn)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(allBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(noneBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            bar.addView(row)
            bar.addView(
                applyBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            bar.visibility = android.view.View.VISIBLE
        }
        currentDetailsFilesTopBar?.let { fillPinnedBar(it) }
        currentDetailsFilesBar?.let { fillPinnedBar(it) }

        for (line in lines) {
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) continue

            val index = parts[0].toIntOrNull() ?: continue
            val name = parts[1]
            val sizeBytes = parts[2].toLongOrNull() ?: 0L
            val file = File(torrentSaveFolder, name)

            allIndexes.add(index)

            val shouldBeChecked =
                previousPending?.contains(index)
                    ?: savedSelection?.contains(index)
                    ?: true

            if (shouldBeChecked) {
                selected.add(index)
            }

            val progress = progressMap[index]
            val percent = progress?.percent ?: 0
            val exactPct = if (progress != null) pctOf(progress.downloadedBytes, progress.totalBytes) else 0.0
            val downloadedText = if (progress != null) {
                "${formatSize(progress.downloadedBytes)} / ${formatSize(progress.totalBytes)}"
            } else {
                "Progress not ready"
            }
            val estimate = if (progress != null) {
                estimateFileEtaAndSpeed(
                    index,
                    progress.downloadedBytes,
                    progress.totalBytes - progress.downloadedBytes
                )
            } else {
                FileEtaEstimate("--", "${formatSize(0)}/s")
            }
            val etaText = estimate.etaText
            val speedText = estimate.speedText
            val swarm = swarmMap[index]
            val swarmText = "Seeds ${swarm?.seeds ?: 0} (${swarm?.totalSeeds ?: 0})" +
                    "  Peers ${swarm?.peers ?: 0} (${swarm?.totalPeers ?: 0})" +
                    "  •  ${formatUploadingTo(swarm?.uploading ?: 0)}" +
                    "  •  ${formatFileAvailability(swarm)}"

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 8, 0, 12)
            }

            val checkBox = CheckBox(this).apply {
                text = "${fileTypeIcon(name)} $name (${formatSize(sizeBytes)})"
                setTextColor(Color.WHITE)
                isChecked = shouldBeChecked

                setOnCheckedChangeListener { _, isCheckedNow ->
                    if (isCheckedNow) {
                        selected.add(index)
                    } else {
                        selected.remove(index)
                    }
                }
            }

            checkBoxes.add(checkBox)

            val progressText = TextView(this).apply {
                text = "Progress: ${pctLabel(exactPct)}  •  $downloadedText  •  " +
                        "↓ $speedText  •  ETA: $etaText\n$swarmText"
                setTextColor(Color.WHITE)
                textSize = 13f
                setPadding(0, 0, 0, 4)
            }

            // qBittorrent-style bar: blue fill on a dark track with the
            // percentage centred on top of it.
            val progressBar = ProgressBar(
                this,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 1000
                this.progress = (exactPct * 10).toInt()
                val radius = 0f
                val strokePx = (1 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
                val track = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#0F2036"))
                    setStroke(strokePx, Color.parseColor("#2257A0"))
                    cornerRadius = radius
                }
                val fill = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#2F7FD6"))
                    setStroke(strokePx, Color.parseColor("#4A93E0"))
                    cornerRadius = radius
                }
                progressDrawable = android.graphics.drawable.LayerDrawable(
                    arrayOf(
                        track,
                        android.graphics.drawable.ClipDrawable(
                            fill, android.view.Gravity.START,
                            android.graphics.drawable.ClipDrawable.HORIZONTAL
                        )
                    )
                ).apply {
                    setId(0, android.R.id.background)
                    setId(1, android.R.id.progress)
                }
                // The app theme can tint a ProgressBar's layers; clear that so
                // the black track and blue fill show exactly as drawn.
                progressTintList = null
                progressBackgroundTintList = null
                secondaryProgressTintList = null
            }
            val percentLabel = TextView(this).apply {
                text = pctLabel(exactPct)
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER
            }
            val progressFrame = FrameLayout(this).apply {
                addView(
                    progressBar,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        (22 * resources.displayMetrics.density).toInt()
                    )
                )
                addView(
                    percentLabel,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        (22 * resources.displayMetrics.density).toInt()
                    )
                )
            }
            filesPercentLabels[index] = percentLabel
            row.setBackgroundColor(
                fileRowStripeColor(fileListLayout.childCount % 2 == 0)
            )

            val openButton = Button(this).apply {
                text = "Open"

                setOnClickListener {
                    // Read the live progress now - 'percent' above was captured
                    // when this row was built and can be long out of date.
                    val livePercent = getTorrentFileProgressMap(torrentIndex)[index]?.percent ?: percent
                    if (livePercent >= 100) {
                        openDownloadedFile(file)
                    } else {
                        openWhenDownloaded(torrentIndex, index, file, sizeBytes, livePercent)
                    }
                }

                setOnLongClickListener {
                    showFileLongPressMenu(
                        file,
                        torrentIndex,
                        fileListLayout,
                        contentText
                    )
                    true
                }
            }

            filesProgressViews[index] = Pair(progressText, progressBar)

            deepBlueButtons(true, openButton)

            // Per-file Stream button for video/audio files: plays this exact
            // file while it is still downloading.
            val fileExt = name.substringAfterLast('.', "").lowercase()
            val isVideoFile = fileExt in setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "wmv", "flv", "ts", "mpg", "mpeg", "3gp")
            val isAudioFile = fileExt in setOf("mp3", "m4a", "flac", "wav", "ogg", "oga", "aac", "opus", "wma")

            row.addView(checkBox)
            row.addView(progressText)
            row.addView(progressFrame)

            if (isVideoFile || isAudioFile) {
                val streamFileButton = Button(this).apply {
                    text = "Stream"
                    setOnClickListener {
                        streamCandidate(
                            torrentIndex,
                            StreamCandidate(index, name.substringAfterLast('/'), sizeBytes, isVideoFile)
                        )
                    }
                }
                TabIcons.apply(streamFileButton, "stream", 18, 6)
                deepBlueButtons(true, streamFileButton)

                val buttonsRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                buttonsRow.addView(openButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                buttonsRow.addView(streamFileButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(buttonsRow)
            } else {
                // Any other file (xml, apk, sqlite...): can also be viewed as
                // plain text while it is still downloading.
                val textFileButton = Button(this).apply {
                    text = "View as text"
                    setOnClickListener {
                        openStreamText(torrentIndex, index, name.substringAfterLast('/'))
                    }
                }
                TabIcons.apply(textFileButton, "log", 18, 6)
                deepBlueButtons(true, textFileButton)

                val buttonsRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                buttonsRow.addView(openButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                buttonsRow.addView(textFileButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(buttonsRow)
            }

            // The exact MediaInfo report of this file (like ruTorrent's mediainfo plugin).
            val mediaInfoButton = Button(this).apply {
                text = "Media info"
                setOnClickListener { DirectDownloadUi.showMediaInfo(this@MainActivity, file) }
            }
            TabIcons.apply(mediaInfoButton, "mediainfo", 24, 8)
            deepBlueButtons(true, mediaInfoButton)
            run {
                val d = resources.displayMetrics.density
                val normal = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#0B6E4F")); cornerRadius = 8f * d
                    setStroke((2.5f * d).toInt().coerceAtLeast(2), Color.parseColor("#8BC34A"))
                }
                val pressed = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#11895F")); cornerRadius = 8f * d
                    setStroke((2f * d).toInt().coerceAtLeast(1), Color.WHITE)
                }
                mediaInfoButton.background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed), pressed)
                    addState(intArrayOf(), normal)
                }
                mediaInfoButton.setTextColor(Color.WHITE)
                mediaInfoButton.setTypeface(mediaInfoButton.typeface, android.graphics.Typeface.BOLD)
                mediaInfoButton.minHeight = (52f * d).toInt()
            }
            row.addView(mediaInfoButton)

            fileListLayout.addView(row)
        }

        filesBuiltForIndex = torrentIndex
    }

    // Updates only the progress text/bars of an already built Files list, so
    // tick boxes, scroll position and taps are left alone.
    private fun refreshFileProgressInPlace(torrentIndex: Int) {
        val progressMap = getTorrentFileProgressMap(torrentIndex)

        if (progressMap.isEmpty()) return

        val swarmMap = getTorrentFileSwarmMap(torrentIndex)

        for ((index, views) in filesProgressViews) {
            val progress = progressMap[index] ?: continue

            val estimate = estimateFileEtaAndSpeed(
                index,
                progress.downloadedBytes,
                progress.totalBytes - progress.downloadedBytes
            )

            val swarm = swarmMap[index]
            val swarmText = "Seeds ${swarm?.seeds ?: 0} (${swarm?.totalSeeds ?: 0})" +
                    "  Peers ${swarm?.peers ?: 0} (${swarm?.totalPeers ?: 0})" +
                    "  •  ${formatUploadingTo(swarm?.uploading ?: 0)}" +
                    "  •  ${formatFileAvailability(swarm)}"

            val exactPct = pctOf(progress.downloadedBytes, progress.totalBytes)

            views.first.text =
                "Progress: ${pctLabel(exactPct)}  •  " +
                        "${formatSize(progress.downloadedBytes)} / ${formatSize(progress.totalBytes)}" +
                        "  •  ↓ ${estimate.speedText}  •  ETA: ${estimate.etaText}\n$swarmText"

            views.second.progress = (exactPct * 10).toInt()
            filesPercentLabels[index]?.text = pctLabel(exactPct)
        }
    }

    private fun applyFilePrioritySelection(
        torrentIndex: Int,
        selected: Set<Int>,
        fileListLayout: LinearLayout,
        contentText: TextView
    ) {
        if (selected.isEmpty()) {
            IconDialogBuilder(this)
                .setTitle("No files selected")
                .setMessage("This will pause downloading all files in this torrent. Continue?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Apply") { _, _ ->
                    applyFilePrioritySelectionNow(
                        torrentIndex,
                        selected,
                        fileListLayout,
                        contentText
                    )
                }
                .show()

            return
        }

        applyFilePrioritySelectionNow(
            torrentIndex,
            selected,
            fileListLayout,
            contentText
        )
    }

    private fun applyFilePrioritySelectionNow(
        torrentIndex: Int,
        selected: Set<Int>,
        fileListLayout: LinearLayout,
        contentText: TextView
    ) {
        val indexes = selected.sorted().joinToString(",")

        try {
            TorrentNative.setTorrentFilePriorities(torrentIndex, indexes)
            saveFileSelectionForTorrent(torrentIndex, selected)

            Toast.makeText(
                this,
                "File selection applied",
                Toast.LENGTH_SHORT
            ).show()

            showFilesForOpening(torrentIndex, fileListLayout, contentText)
        } catch (e: Throwable) {
            Toast.makeText(
                this,
                "Could not apply file selection",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // Feature 5: builds the "primary:relative/path" (or "VOLUME-ID:path"
    // for an SD card) document authority string ACTION_OPEN_DOCUMENT_TREE
    // expects, from a plain absolute path like the ones torrents are saved
    // to. Returns null for a path this can't translate (not under
    // /storage/...), in which case the caller falls back to the plain
    // Download folder, same as before this feature existed.
    private fun buildDocumentAuthorityForPath(path: String): String? {
        val normalized = path.trim().trimEnd('/')
        if (!normalized.startsWith("/storage/")) return null

        val afterStorage = normalized.removePrefix("/storage/")
        val segments = afterStorage.split("/", limit = 2)
        val volume = segments.getOrNull(0) ?: return null
        val relative = segments.getOrNull(1) ?: ""

        val volumeId = if (volume == "emulated") {
            // "/storage/emulated/0/X/Y" -> volume "primary", relative "X/Y"
            val afterEmulated = relative.split("/", limit = 2)
            val rest = afterEmulated.getOrNull(1) ?: ""
            return if (rest.isBlank()) "primary:" else "primary:$rest"
        } else {
            volume
        }

        return if (relative.isBlank()) "$volumeId:" else "$volumeId:$relative"
    }

    // The file managers that accept "show this folder", per folder. Looking
    // them up asks Android about every installed app, which is slow, so it is
    // done off the screen thread and remembered.
    private val folderViewerCache = java.util.concurrent.ConcurrentHashMap<String, List<Intent>>()

    private fun probeFolderViewers(path: String): List<Intent> {
        folderViewerCache[path]?.let { return it }
        val result: List<Intent> = try {
            // File managers ask for a folder in different ways (document
            // link or plain path, and different type names), so every way
            // is tried and the managers that accept any of them are merged.
            val viewAuthority = buildDocumentAuthorityForPath(path) ?: "primary:Download"
            val docUri = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                viewAuthority
            )
            val fileUri = Uri.fromFile(File(path))

            val variants = listOf(
                Pair(docUri, DocumentsContract.Document.MIME_TYPE_DIR),
                Pair(docUri, "resource/folder"),
                Pair(fileUri, "resource/folder"),
                Pair(fileUri, "inode/directory"),
                Pair(fileUri, DocumentsContract.Document.MIME_TYPE_DIR)
            )

            val found = LinkedHashMap<String, Intent>()
            for ((uri, mime) in variants) {
                val probe = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                }
                for (ri in packageManager.queryIntentActivities(probe, 0)) {
                    val ai = ri.activityInfo ?: continue
                    if (ai.packageName == packageName) continue
                    if (!found.containsKey(ai.packageName)) {
                        found[ai.packageName] = Intent(probe).setClassName(ai.packageName, ai.name)
                    }
                }
            }
            found.values.toList()
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
        folderViewerCache[path] = result
        return result
    }

    // Opens the "Open with" list of file managers for a folder, or the
    // file manager screen when none accepts a folder request.
    private fun showFolderChooser(path: String, list: List<Intent>) {
        if (list.isEmpty()) {
            showFileManagerPicker(path)
            return
        }
        try {
            val chooser = Intent.createChooser(list[0], "Open destination folder")
            if (list.size > 1) {
                chooser.putExtra(
                    Intent.EXTRA_INITIAL_INTENTS,
                    list.drop(1).toTypedArray()
                )
            }
            // Some managers need a plain file path; Android normally
            // refuses to hand one out, so allow it for this one call.
            val oldPolicy = android.os.StrictMode.getVmPolicy()
            try {
                android.os.StrictMode.setVmPolicy(
                    android.os.StrictMode.VmPolicy.Builder().build()
                )
                startActivity(chooser)
            } finally {
                android.os.StrictMode.setVmPolicy(oldPolicy)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            showFileManagerPicker(path)
        }
    }

    private fun openDownloadFolder(path: String = getGlobalSaveFolder()) {
        // A file manager saved with "Always use the one I pick" opens at once.
        val saved = getSharedPreferences("file_manager_pref", MODE_PRIVATE)
            .getString("package", null)
        if (saved != null) {
            showFileManagerPicker(path)
            return
        }

        // Already looked up (the app does this in the background when it
        // starts): open straight away.
        val cached = folderViewerCache[path]
        if (cached != null) {
            showFolderChooser(path, cached)
            return
        }

        // Otherwise look it up off the screen thread, so the app stays smooth.
        Thread {
            val list = probeFolderViewers(path)
            runOnUiThread { showFolderChooser(path, list) }
        }.start()
    }

    // Done once in the background when the app opens, so the first tap on
    // "Open destination folder" is quick too.
    private fun warmUpFolderOpening() {
        Thread {
            try {
                if (fileManagerCache == null) {
                    fileManagerCache = findInstalledFileManagers()
                }
                probeFolderViewers(getGlobalSaveFolder())
            } catch (_: Throwable) {
            }
        }.start()
    }

    // Names/packages of well-known file managers, plus any launcher app whose
    // name says "file", "explorer" or "commander".
    private fun findInstalledFileManagers(): List<Pair<String, android.content.pm.ResolveInfo>> {
        val known = setOf(
            "com.cxinventor.file.explorer", "com.estrongs.android.pop",
            "com.mixplorer", "pl.solidexplorer2", "nextapp.fx",
            "com.google.android.apps.nbu.files", "com.coloros.filemanager",
            "com.oplus.filemanager", "com.alphainventor.filemanager",
            "com.lonelycatgames.Xplore", "com.ghisler.android.TotalCommander",
            "bin.mt.plus", "com.amaze.filemanager", "com.mi.android.globalFileexplorer",
            "org.openintents.filemanager", "com.speedsoftware.rootexplorer",
            "com.android.documentsui", "com.google.android.documentsui"
        )
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val out = mutableListOf<Pair<String, android.content.pm.ResolveInfo>>()
        val seen = HashSet<String>()
        for (ri in packageManager.queryIntentActivities(launcher, 0)) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == packageName || !seen.add(pkg)) continue
            val label = ri.loadLabel(packageManager).toString()
            val low = label.lowercase()
            val looksLikeManager = pkg in known ||
                    low.contains("file") || low.contains("explorer") || low.contains("commander")
            if (looksLikeManager) out.add(Pair(label, ri))
        }
        return out.sortedBy { it.first.lowercase() }
    }

    // Lists the installed file managers. Picking one copies the folder's path
    // and opens that app (a manager cannot be told which folder to show).
    private var fileManagerCache: List<Pair<String, android.content.pm.ResolveInfo>>? = null

    private fun showFileManagerPicker(path: String, chooseOnly: Boolean = false) {
        val cached = fileManagerCache
        if (cached != null) {
            openSavedOrPick(path, cached, chooseOnly)
            return
        }
        // Looking through every installed app takes a moment: do it off the
        // screen thread once, and remember the answer.
        Thread {
            val found = try {
                findInstalledFileManagers()
            } catch (_: Throwable) {
                emptyList()
            }
            runOnUiThread {
                fileManagerCache = found
                openSavedOrPick(path, found, chooseOnly)
            }
        }.start()
    }

    // If a file manager was saved with "Always use this one" and is still
    // installed, open it straight away; otherwise show the list.
    private fun openSavedOrPick(
        path: String,
        managers: List<Pair<String, android.content.pm.ResolveInfo>>,
        chooseOnly: Boolean = false
    ) {
        val saved = getSharedPreferences("file_manager_pref", MODE_PRIVATE)
            .getString("package", null)
        val match = managers.firstOrNull { it.second.activityInfo.packageName == saved }
        if (!chooseOnly && saved != null && match != null) {
            launchFileManager(path, match.first, match.second)
        } else {
            showFileManagerPickerNow(path, managers, chooseOnly)
        }
    }

    // Opens the folder in the chosen file manager, and copies its path as a
    // backup for managers that ignore the folder.
    private fun launchFileManager(
        path: String,
        label: String,
        ri: android.content.pm.ResolveInfo
    ) {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Folder path", path))

            // Many managers open the folder they are given when started
            // straight at their main screen with the folder as data.
            // Ones that ignore it just open normally.
            val direct = Intent(Intent.ACTION_VIEW).apply {
                setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                setDataAndType(Uri.fromFile(File(path)), "resource/folder")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val oldPolicy = android.os.StrictMode.getVmPolicy()
            var started = false
            try {
                android.os.StrictMode.setVmPolicy(
                    android.os.StrictMode.VmPolicy.Builder().build()
                )
                startActivity(direct)
                started = true
            } catch (_: Exception) {
            } finally {
                android.os.StrictMode.setVmPolicy(oldPolicy)
            }
            if (started) {
                Toast.makeText(this, "Folder path copied", Toast.LENGTH_SHORT).show()
                return
            }

            val launch = packageManager.getLaunchIntentForPackage(ri.activityInfo.packageName)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                Toast.makeText(this, "Folder path copied", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Could not open $label", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Could not open $label", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showFileManagerPickerNow(
        path: String,
        managers: List<Pair<String, android.content.pm.ResolveInfo>>,
        chooseOnly: Boolean = false
    ) {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val teal = Color.parseColor("#2EC4B6")
        val cardColor = Color.rgb(38, 42, 52)
        val currentPkg = getSharedPreferences("file_manager_pref", MODE_PRIVATE)
            .getString("package", null)
        val iconHelper = TextView(this)

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(10))
        }

        var dlg: android.app.AlertDialog? = null
        val dialog = android.app.AlertDialog.Builder(this)
            .setView(ScrollView(this).apply { addView(list) })
            .create()
        dialog.window?.setWindowAnimations(0)
        dlg = dialog
        // Rounded dark dialog.
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(28, 30, 38))
                cornerRadius = 20f * d
            }
        )

        list.addView(TextView(this).apply {
            text = if (chooseOnly) "Choose file manager" else "Open folder with"
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(4), 0, 0, dp(4))
            TabIcons.apply(this, if (chooseOnly) "list" else "folder", 24, 10)
        })

        list.addView(TextView(this).apply {
            text = if (chooseOnly) {
                "Used when you tap Open destination folder."
            } else {
                "Pick a file manager. The folder path is copied so you can go to it:\n$path"
            }
            setTextColor(Color.rgb(184, 188, 200))
            textSize = 13f
            setPadding(dp(4), 0, 0, dp(14))
        })

        // One rounded card row: icon, full name, optional trailing view.
        fun card(
            label: String,
            appIcon: android.graphics.drawable.Drawable?,
            iconName: String?,
            trailing: android.view.View?,
            selected: Boolean,
            onTap: () -> Unit
        ): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(cardColor)
                    cornerRadius = 14f * d
                    if (selected) setStroke(dp(2), teal)
                }
                isClickable = true
                setOnClickListener { onTap() }
            }
            val iconDrawable = appIcon
                ?: iconName?.let { TabIcons.inlineDrawable(iconHelper, it, 26) }
            if (iconDrawable != null) {
                row.addView(
                    android.widget.ImageView(this).apply { setImageDrawable(iconDrawable) },
                    LinearLayout.LayoutParams(dp(40), dp(40))
                )
            }
            row.addView(
                TextView(this).apply {
                    text = label
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    setPadding(dp(14), 0, dp(8), 0)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (trailing != null) row.addView(trailing)
            list.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )
            return row
        }

        fun chevron(): android.view.View = TextView(this).apply {
            text = "\u203A"
            setTextColor(Color.rgb(108, 114, 130))
            textSize = 24f
        }

        // Selected = teal tick, not selected = empty ring.
        fun radio(on: Boolean): android.view.View = android.widget.ImageView(this).apply {
            if (on) {
                setImageDrawable(TabIcons.inlineDrawable(iconHelper, "check", 24))
            } else {
                setImageDrawable(android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(2), Color.rgb(108, 114, 130))
                    setSize(dp(22), dp(22))
                })
            }
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
        }

        // Set by the "Always use the one I pick" switch (opening a folder only).
        var alwaysOn = false

        for ((label, ri) in managers) {
            val pkg = ri.activityInfo.packageName
            val isCurrent = chooseOnly && pkg == currentPkg
            card(
                label,
                ri.loadIcon(packageManager),
                null,
                if (chooseOnly) radio(isCurrent) else chevron(),
                isCurrent
            ) {
                dlg?.dismiss()
                if (chooseOnly || alwaysOn) {
                    getSharedPreferences("file_manager_pref", MODE_PRIVATE).edit()
                        .putString("package", pkg).apply()
                }
                if (chooseOnly) {
                    Toast.makeText(this, "$label will be used", Toast.LENGTH_SHORT).show()
                } else {
                    launchFileManager(path, label, ri)
                }
            }
        }

        if (managers.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No file manager apps found."
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding(dp(4), dp(4), 0, dp(10))
            })
        }

        if (!chooseOnly) {
            val sw = android.widget.Switch(this).apply {
                isChecked = false
                thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                trackTintList = android.content.res.ColorStateList.valueOf(Color.rgb(90, 96, 112))
                setOnCheckedChangeListener { _, on ->
                    alwaysOn = on
                    trackTintList = android.content.res.ColorStateList.valueOf(
                        if (on) teal else Color.rgb(90, 96, 112)
                    )
                }
            }
            val pinRow = card("Always use the one I pick", null, "star", sw, false) {
                sw.isChecked = !sw.isChecked
            }
            (pinRow.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
            card("System folder screen", null, "storage", chevron(), false) {
                dlg?.dismiss()
                openFolderWithSystemPicker(path)
            }
        } else {
            val askRow = card(
                "Ask me each time", null, "list",
                radio(currentPkg == null), currentPkg == null
            ) {
                dlg?.dismiss()
                getSharedPreferences("file_manager_pref", MODE_PRIVATE).edit().clear().apply()
                Toast.makeText(this, "The list will show each time", Toast.LENGTH_SHORT).show()
            }
            (askRow.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        }

        // Cancel: teal text button with an X icon, bottom right.
        val cancel = TextView(this).apply {
            text = "Cancel"
            setTextColor(teal)
            textSize = 15f
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            TabIcons.apply(this, "selectnone", 20, 8)
            isClickable = true
            setOnClickListener { dlg?.dismiss() }
        }
        list.addView(
            cancel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = android.view.Gravity.END
                topMargin = dp(6)
            }
        )

        dialog.show()
    }

    private fun openFolderWithSystemPicker(path: String) {
        try {
            val authority = buildDocumentAuthorityForPath(path) ?: "primary:Download"

            val folderUri = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                authority
            )

            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                putExtra("android.provider.extra.INITIAL_URI", folderUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            }

            startActivity(Intent.createChooser(intent, "Open Download folder"))
        } catch (e: Exception) {
            e.printStackTrace()

            try {
                val fallback = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(
                        Uri.parse("content://com.android.externalstorage.documents/root/primary"),
                        "resource/folder"
                    )
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                startActivity(Intent.createChooser(fallback, "Open folder"))
            } catch (e2: Exception) {
                e2.printStackTrace()
                Toast.makeText(
                    this,
                    "No file manager found to open folder",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // Open on a file that is still downloading: bump this file to the front of
    // the queue, wait for all of its pieces (small files only), then open it,
    // so an .nfo/.sfv/image never opens half-empty.
    private fun openWhenDownloaded(torrentIndex: Int, fileIndex: Int, file: File, size: Long, percent: Int) {
        val limit = 100L * 1024 * 1024
        if (size > limit) {
            Toast.makeText(
                this,
                "This file is only $percent% downloaded. Large files can't be opened early - use Stream for video/audio.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        Toast.makeText(this, "Fetching this file first, then opening it...", Toast.LENGTH_LONG).show()

        Thread {
            var ready = false
            val t0 = System.currentTimeMillis()
            AppLog.info("Open early: " + file.name + " (" + size + " B, " + percent + "%) - preparing")
            try {
                val prep = TorrentNative.streamPrepare(torrentIndex, fileIndex)
                AppLog.info("Open early: prepare returned in " + (System.currentTimeMillis() - t0) + " ms: " + prep.take(60))
                if (prep.startsWith("OK")) {
                    ready = TorrentNative.streamWait(torrentIndex, fileIndex, 0L, size, 180000)
                }
            } catch (_: Throwable) {
            }
            AppLog.info("Open early: " + file.name + (if (ready) " ready" else " NOT ready") + " after " + (System.currentTimeMillis() - t0) + " ms")

            runOnUiThread {
                if (ready) {
                    openDownloadedFile(file)
                } else {
                    Toast.makeText(
                        this,
                        "Could not finish fetching this file yet (no peers have it?). Try again in a moment.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun openDownloadedFile(file: File) {
        try {
            if (!file.exists()) {
                Toast.makeText(
                    this,
                    "File not found:\n${file.absolutePath}",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            val uri: Uri = FileProvider.getUriForFile(
                this,
                "${packageName}.provider",
                file
            )

            val mimeType = getMimeType(file)

            // An .apk goes straight to the system installer: wrapping it in an
            // "Open with" list makes Android drop the install request. If this
            // app is not yet allowed to install apps, open that Settings screen.
            if (file.extension.equals("apk", ignoreCase = true)) {
                if (!packageManager.canRequestPackageInstalls()) {
                    Toast.makeText(
                        this,
                        "Allow TorrentOr to install apps, then tap the file again",
                        Toast.LENGTH_LONG
                    ).show()
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                    )
                    return
                }

                val install = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(install)
                return
            }

            // Video and audio go to the player by real file path: players such
            // as VLC then know the file name and show it. (The shared-link
            // form makes them show "Unknown".) Everything else keeps the
            // shared link, which needs no storage access in the other app.
            val isMedia = mimeType.startsWith("video/") || mimeType.startsWith("audio/")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                if (isMedia) {
                    setDataAndType(Uri.fromFile(file), mimeType)
                } else {
                    setDataAndType(uri, mimeType)
                }
                putExtra("title", file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            // Android normally refuses to hand out a plain file path; allow it
            // for this one call.
            val oldPolicy = android.os.StrictMode.getVmPolicy()
            try {
                android.os.StrictMode.setVmPolicy(
                    android.os.StrictMode.VmPolicy.Builder().build()
                )
                startActivity(Intent.createChooser(intent, "Open with"))
            } finally {
                android.os.StrictMode.setVmPolicy(oldPolicy)
            }
        } catch (e: Exception) {
            e.printStackTrace()

            Toast.makeText(
                this,
                "Error opening file:\n${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showFileLongPressMenu(
        file: File,
        torrentIndex: Int,
        fileListLayout: LinearLayout,
        contentText: TextView
    ) {
        val options = listOf(
            Choice("Open", "Opens it with another app", "openapp"),
            Choice("Share", "Sends it to another app", "share"),
            Choice("Delete", "Removes the file from the phone", "trashred"),
            Choice("Rename", "Changes the file name", "edit")
        )

        showChoiceDialog(file.name, "File", options) { which ->
                when (which) {
                    0 -> openDownloadedFile(file)
                    1 -> shareDownloadedFile(file)
                    2 -> deleteDownloadedFile(
                        file,
                        torrentIndex,
                        fileListLayout,
                        contentText
                    )
                    3 -> renameDownloadedFile(
                        file,
                        torrentIndex,
                        fileListLayout,
                        contentText
                    )
                }
        }
    }

    private fun shareDownloadedFile(file: File) {
        try {
            if (!file.exists()) {
                Toast.makeText(
                    this,
                    "File not found:\n${file.absolutePath}",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            val uri: Uri = FileProvider.getUriForFile(
                this,
                "${packageName}.provider",
                file
            )

            val mimeType = getMimeType(file)

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            startActivity(
                Intent.createChooser(intent, "Share with")
            )
        } catch (e: Exception) {
            e.printStackTrace()

            Toast.makeText(
                this,
                "Error sharing file:\n${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun deleteDownloadedFile(
        file: File,
        torrentIndex: Int,
        fileListLayout: LinearLayout,
        contentText: TextView
    ) {
        if (!file.exists()) {
            Toast.makeText(
                this,
                "File not found:\n${file.absolutePath}",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        IconDialogBuilder(this)
            .setTitle("Delete file?")
            .setMessage(file.name)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                try {
                    val deleted = file.delete()

                    if (deleted) {
                        Toast.makeText(
                            this,
                            "File deleted",
                            Toast.LENGTH_SHORT
                        ).show()

                        showFilesForOpening(
                            torrentIndex,
                            fileListLayout,
                            contentText
                        )
                    } else {
                        Toast.makeText(
                            this,
                            "Could not delete file",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()

                    Toast.makeText(
                        this,
                        "Error deleting file:\n${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .show()
    }

    private fun renameDownloadedFile(
        file: File,
        torrentIndex: Int,
        fileListLayout: LinearLayout,
        contentText: TextView
    ) {
        if (!file.exists()) {
            Toast.makeText(
                this,
                "File not found:\n${file.absolutePath}",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val input = EditText(this).apply {
            setText(file.name)
            setSelectAllOnFocus(false)
            setSelection(file.nameWithoutExtension.length)
        }

        IconDialogBuilder(this)
            .setTitle("Rename file")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text.toString().trim()

                if (newName.isEmpty()) {
                    Toast.makeText(
                        this,
                        "Name cannot be empty",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setPositiveButton
                }

                if (
                    newName.contains("/") ||
                    newName.contains("\\")
                ) {
                    Toast.makeText(
                        this,
                        "Name cannot contain / or \\",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setPositiveButton
                }

                val parent = file.parentFile

                if (parent == null) {
                    Toast.makeText(
                        this,
                        "Could not rename file",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }

                val newFile = File(parent, newName)

                if (newFile.exists()) {
                    Toast.makeText(
                        this,
                        "A file with that name already exists",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }

                try {
                    val renamed = file.renameTo(newFile)

                    if (renamed) {
                        Toast.makeText(
                            this,
                            "File renamed",
                            Toast.LENGTH_SHORT
                        ).show()

                        showFilesForOpening(
                            torrentIndex,
                            fileListLayout,
                            contentText
                        )
                    } else {
                        Toast.makeText(
                            this,
                            "Could not rename file",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()

                    Toast.makeText(
                        this,
                        "Error renaming file:\n${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .showTracked()
    }

    private fun getMimeType(file: File): String {
        val extension = file.extension.lowercase()

        val fromMap = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(extension)

        if (!fromMap.isNullOrBlank()) {
            return fromMap
        }

        return when (extension) {
            "mp4", "mkv", "avi", "mov", "webm", "m4v" -> "video/*"
            "mp3", "flac", "wav", "aac", "m4a", "ogg" -> "audio/*"
            "jpg", "jpeg", "png", "webp", "gif" -> "image/*"
            "txt", "srt", "ass", "ssa", "nfo", "log", "json", "xml" -> "text/*"
            "pdf" -> "application/pdf"
            "apk" -> "application/vnd.android.package-archive"
            else -> "*/*"
        }
    }

    // Feature: a small emoji icon per file in the Files tab, based on
    // extension - video/audio/text-document/executable each get their own,
    // everything else falls back to a plain file icon. This is a simple
    // prefix on the existing checkbox label text, not a real ImageView,
    // consistent with the rest of the app's fully text-based UI (■/□ piece
    // map, ↓/↑ speed readout, etc).
    private fun fileTypeIcon(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "mkv", "avi", "mov", "webm", "m4v", "wmv", "flv",
            "ts", "mpg", "mpeg", "3gp" -> "🎬"

            "mp3", "flac", "wav", "aac", "m4a", "ogg", "wma", "opus" -> "🎵"

            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic" -> "🖼️"

            "txt", "srt", "ass", "ssa", "nfo", "log", "json", "xml",
            "md", "csv", "pdf", "doc", "docx", "rtf" -> "📄"

            "apk" -> "📱"

            "exe", "msi", "bat", "sh", "jar", "deb", "dmg",
            "run" -> "⚙️"

            "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> "📦"

            else -> "📁"
        }
    }

    private fun isFingerDown(): Boolean {
        // (a missing "finger up" event must not stop refreshing for good)
        return fingerDown && System.currentTimeMillis() - fingerDownSince < 5000L
    }

    private fun startUiUpdates() {
        handler.post(object : Runnable {
            override fun run() {
                if (uiVisible) {
                    // torrent cards: every second, but not while touching
                    if (!isFingerDown()) {
                        updateTorrentList()
                    }

                    // detail tabs are heavier: every third round (3 s) -
                    // except Peers, Files, Trackers, General, Statistics and Swarm,
                    // which the user wants live at 1 s (peer connections and
                    // speeds, per-file progress, the running time lines).
                    uiTick++

                    if (currentDetailsTab == "Peers" || currentDetailsTab == "Files" ||
                        currentDetailsTab == "Trackers" || currentDetailsTab == "General" ||
                        currentDetailsTab == "Statistics" || currentDetailsTab == "Swarm"
                    ) {
                        updateActiveDetailsTab()
                    } else if (uiTick % 3 == 0) {
                        updateActiveDetailsTab()
                    }
                }

                handler.postDelayed(this, listInterval)
            }
        })
    }

    // Live total speeds under the app name in the main screen's title bar,
    // written like qBittorrent's window title: "[D: 0 B/s, U: 0 B/s]" in
    // plain white.
    private var mainSpeedText: TextView? = null
    private var mainFreeSpaceText: TextView? = null
    private var mainUsedPercentText: TextView? = null
    private var lastFreeSpaceCheckMs = 0L

    // Bottom status strip: "● DHT  ● PEX  ● LSD | seeds: 7 · peers: 42".
    // The dots are green when the feature is on and red when it is off (the
    // global switch from Network Features); seeds and peers are the totals
    // connected right now across all torrents.
    private var mainBottomBar: TextView? = null
    private var barSeeds = 0
    private var barPeers = 0

    private fun updateMainBottomBarText() {
        val view = mainBottomBar ?: return
        val prefs = getSharedPreferences("network_features", MODE_PRIVATE)
        val sb = android.text.SpannableStringBuilder()

        fun feature(key: String, label: String) {
            val on = prefs.getBoolean(key, true)
            val start = sb.length
            sb.append("\u25CF")
            sb.setSpan(
                android.text.style.ForegroundColorSpan(
                    Color.parseColor(if (on) "#00E676" else "#FF1744")
                ),
                start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sb.append(" ").append(label)
        }

        feature("dht", "DHT")
        sb.append("   ")
        feature("pex", "PEX")
        sb.append("   ")
        feature("lsd", "LSD")
        sb.append("   |   seeds: $barSeeds ")
        val dotStart = sb.length
        sb.append("\u25CF")
        sb.setSpan(
            android.text.style.ForegroundColorSpan(Color.parseColor("#8000FF")),
            dotStart, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append(" peers: $barPeers")
        view.text = sb
    }

    // Adds up "Seeds N (M)" and "Peers N (M)" (the connected counts) from
    // every torrent line of the engine status.
    private fun updateMainBottomBar(status: String) {
        var seeds = 0
        var peers = 0

        if (status != "No torrents" && status != "Engine not ready") {
            val seedRegex = Regex(" \u2022 Seeds (\\d+) \\(")
            val peerRegex = Regex(" \u2022 Peers (\\d+) \\(")

            for (line in status.lines()) {
                seedRegex.findAll(line).lastOrNull()?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.let { seeds += it }
                peerRegex.findAll(line).lastOrNull()?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.let { peers += it }
            }
        }

        barSeeds = seeds
        barPeers = peers
        updateMainBottomBarText()
    }

    private fun formatBarSpeed(kb: Int): String {
        val v = kb.coerceAtLeast(0)
        return when {
            v <= 0 -> "0 B/s"
            v < 1024 -> "$v KB/s"
            v < 1024 * 1024 -> String.format("%.1f MB/s", v / 1024.0)
            v < 1024L * 1024L * 1024L -> String.format("%.2f GB/s", v / 1024.0 / 1024.0)
            else -> String.format("%.2f TB/s", v / 1024.0 / 1024.0 / 1024.0)
        }
    }

    // Exact total speeds in bytes per second, kept only for the title bar so
    // speeds below 1 KB/s show as e.g. "500 B/s" instead of "0 B/s".
    private var titleDownBytes = 0L
    private var titleUpBytes = 0L

    private fun formatBarBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b <= 0L -> "0 B/s"
            b < 1024L -> "$b B/s"
            else -> formatBarSpeed((b / 1024L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }

    private fun updateMainSpeedText(downloadKb: Int, uploadKb: Int) {
        val view = mainSpeedText ?: return
        view.text = "[D: " + formatBarBytes(titleDownBytes) + ", U: " + formatBarBytes(titleUpBytes) + "]"

        // Refresh the free space about once a second.
        val now = System.currentTimeMillis()
        if (now - lastFreeSpaceCheckMs >= 900L) {
            lastFreeSpaceCheckMs = now
            mainFreeSpaceText?.let { applyFreeSpaceView(it) }
        }
    }

    // Sets "Free space: 1.18 GB" and "98.9% used" on the header, using exactly the
    // same numbers and formatting as the Storage Space tab, and colors both
    // lines red when the free space is below the Low Space Warning Threshold
    // from that screen (default 500 MB); white otherwise.
    private fun applyFreeSpaceView(view: TextView) {
        var freeText = "--"
        var usedText = ""
        var low = false
        try {
            val stat = StatFs(getGlobalSaveFolder())
            val total = stat.totalBytes
            val free = stat.availableBytes
            freeText = formatSize(free)
            if (total > 0L) {
                val usedPercent = ((total - free).toDouble() / total.toDouble()) * 100.0
                usedText = String.format("%.1f", usedPercent) + "% used"
            }
            low = free < getLowSpaceThresholdBytes()
        } catch (_: Throwable) {
        }

        val color = if (low) Color.parseColor("#FF5252") else Color.WHITE
        view.text = "Free space: " + freeText
        view.setTextColor(color)

        mainUsedPercentText?.let {
            it.text = usedText
            it.setTextColor(color)
            it.visibility = if (usedText.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        }
    }

    private fun addSpeedSample(downloadKb: Int, uploadKb: Int) {
        updateMainSpeedText(downloadKb, uploadKb)
        downloadSpeedHistory.add(downloadKb.coerceAtLeast(0))
        uploadSpeedHistory.add(uploadKb.coerceAtLeast(0))

        while (downloadSpeedHistory.size > maxSpeedHistoryPoints) {
            downloadSpeedHistory.removeAt(0)
        }

        while (uploadSpeedHistory.size > maxSpeedHistoryPoints) {
            uploadSpeedHistory.removeAt(0)
        }

        if (::speedGraphText.isInitialized) {
            speedGraphText.text = buildSpeedSummaryText()
        }

        if (::speedGraphView.isInitialized) {
            refreshSpeedGraph(downloadKb, uploadKb)
        }
    }

    // ---- speed graph Period choice (1 minute ... 24 hours) ----
    private val speedGraphPeriods = listOf(
        "1 Minute" to 60,
        "5 Minutes" to 300,
        "30 Minutes" to 1800,
        "3 Hours" to 10800,
        "6 Hours" to 21600,
        "12 Hours" to 43200,
        "24 Hours" to 86400
    )
    private var speedGraphPeriodSec = 60
    private var speedGraphLastDown = 0
    // The Period choices: a list inside the page, right under the button.
    private var periodList: LinearLayout? = null
    private var popupTapCandidate = false
    private var popupDownX = 0f
    private var popupDownY = 0f
    private var speedGraphLastUp = 0

    private fun speedGraphPeriodLabel(sec: Int): String =
        speedGraphPeriods.firstOrNull { it.second == sec }?.first ?: "1 Minute"

    private fun refreshSpeedGraph(liveDown: Int = speedGraphLastDown, liveUp: Int = speedGraphLastUp) {
        speedGraphLastDown = liveDown
        speedGraphLastUp = liveUp
        if (!::speedGraphView.isInitialized) return
        val snap = try {
            SpeedHistory.snapshot(applicationContext, speedGraphPeriodSec, 240)
        } catch (_: Throwable) {
            null
        }
        if (snap == null) {
            speedGraphView.setData(downloadSpeedHistory, uploadSpeedHistory, liveDown, liveUp)
        } else {
            speedGraphView.setData(snap.first.toList(), snap.second.toList(), liveDown, liveUp)
        }
    }

    private fun togglePeriodList(anchor: TextView) {
        val box = periodList ?: return
        if (box.visibility == android.view.View.VISIBLE) {
            box.visibility = android.view.View.GONE
            return
        }
        val d = resources.displayMetrics.density
        box.removeAllViews()
        for ((label, sec) in speedGraphPeriods) {
            val selected = sec == speedGraphPeriodSec
            val item = TextView(this).apply {
                text = label
                textSize = 18f
                setTextColor(Color.WHITE)
                if (selected) {
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setBackgroundColor(Color.parseColor("#2F7FD6"))
                }
                gravity = android.view.Gravity.CENTER_VERTICAL
                minHeight = (50 * d).toInt()
                setPadding((18 * d).toInt(), 0, (18 * d).toInt(), 0)
                setOnClickListener {
                    speedGraphPeriodSec = sec
                    getSharedPreferences("speed_graph", MODE_PRIVATE)
                        .edit().putInt("period_sec", sec).apply()
                    anchor.text = label + "  \u25BE"
                    refreshSpeedGraph()
                    box.visibility = android.view.View.GONE
                }
            }
            box.addView(item)
        }
        // Line the list up under the button (not under the "Period:" label).
        (box.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.leftMargin = anchor.left
            box.layoutParams = lp
        }
        box.visibility = android.view.View.VISIBLE
    }

    // The old block-character sparkline (▁▂▃▄▅▆▇█, built by a removed
    // buildSparkline() function) is now the drawn SpeedGraphView above this
    // text - this just builds the small colored "↓/↑ KB/s" readout line
    // that sits on top of it, in the same teal/orange as the graph's two
    // lines so it reads as one piece.
    private fun buildSpeedSummaryText(): CharSequence {
        val latestDown = downloadSpeedHistory.lastOrNull() ?: 0
        val latestUp = uploadSpeedHistory.lastOrNull() ?: 0

        val downPart = "↓ " + formatBarSpeed(latestDown).replace("0 B/s", "0 KB/s")
        val upPart = "↑ " + formatBarSpeed(latestUp).replace("0 B/s", "0 KB/s")
        val text = "$downPart  $upPart"

        val builder = android.text.SpannableStringBuilder(text)

        builder.setSpan(
            android.text.style.ForegroundColorSpan(Color.parseColor("#8BC34A")),
            0,
            downPart.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        val upStart = text.length - upPart.length
        builder.setSpan(
            android.text.style.ForegroundColorSpan(Color.parseColor("#42A5F5")),
            upStart,
            text.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        // Numbers drawn bold and narrow so the 0 is a tall oval, like the
        // sketch (condensed bold sans-serif).
        fun styleNumber(partStart: Int, number: String) {
            val st = text.indexOf(number, partStart)
            if (st < 0) return
            builder.setSpan(
                android.text.style.TypefaceSpan("sans-serif-condensed"),
                st, st + number.length,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            builder.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                st, st + number.length,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        styleNumber(0, latestDown.toString())
        styleNumber(upStart, latestUp.toString())

        return builder
    }

    // The per-torrent card line now shows speeds auto-scaled (e.g. "2.14
    // MB/s" instead of always "2190 KB/s"), so this parses whichever unit
    // is present and converts back to KB/s (what addSpeedSample/the speed
    // graph work in) instead of assuming "KB/s" literally.
    private fun speedUnitToKb(value: Double, unit: String): Int {
        val kb = when (unit) {
            "B" -> value / 1024.0
            "KB" -> value
            "MB" -> value * 1024.0
            "GB" -> value * 1024.0 * 1024.0
            "TB" -> value * 1024.0 * 1024.0 * 1024.0
            else -> 0.0
        }
        return kb.toInt()
    }

    private fun speedUnitToBytes(value: Double, unit: String): Long {
        val mult = when (unit) {
            "B" -> 1.0
            "KB" -> 1024.0
            "MB" -> 1024.0 * 1024.0
            "GB" -> 1024.0 * 1024.0 * 1024.0
            "TB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            else -> 0.0
        }
        return (value * mult).toLong()
    }

    private fun extractTotalSpeedsFromStatus(status: String): Pair<Int, Int> {
        var totalDown = 0
        var totalUp = 0
        var downBytes = 0L
        var upBytes = 0L

        val downRegex = Regex("""↓\s*([\d.]+)\s*(B|KB|MB|GB|TB)/s""")
        val upRegex = Regex("""↑\s*([\d.]+)\s*(B|KB|MB|GB|TB)/s""")

        for (line in status.lines()) {
            downRegex.find(line)?.let { match ->
                val value = match.groupValues.getOrNull(1)?.toDoubleOrNull()
                val unit = match.groupValues.getOrNull(2)
                if (value != null && unit != null) {
                    totalDown += speedUnitToKb(value, unit)
                    downBytes += speedUnitToBytes(value, unit)
                }
            }

            upRegex.find(line)?.let { match ->
                val value = match.groupValues.getOrNull(1)?.toDoubleOrNull()
                val unit = match.groupValues.getOrNull(2)
                if (value != null && unit != null) {
                    totalUp += speedUnitToKb(value, unit)
                    upBytes += speedUnitToBytes(value, unit)
                }
            }
        }

        titleDownBytes = downBytes
        titleUpBytes = upBytes
        return Pair(totalDown, totalUp)
    }

    private fun startSelectionWith(torrentIndex: Int) {
        selectMode = true
        selectedTorrents.clear()
        selectedTorrents.add(torrentIndex)
        updateSelectionBar()
        updateTorrentList()
    }

    private fun updateTorrentList() {
        if (!::listLayout.isInitialized) return

        // Select All / Select None change selectedTorrents without going
        // through a checkbox, so keep the bar's count in step here.
        updateSelectionBar()

        // The "No torrents ..." message is only redrawn when its text
        // changes. Rebuilding it every second (the list refresh interval)
        // made the screen flicker whenever a filter matched nothing.
        fun showEmptyMessage(msg: String) {
            if (listLayout.childCount == 1 && listLayout.getChildAt(0).tag == msg) return
            listLayout.removeAllViews()
            listLayout.addView(TextView(this).apply {
                tag = msg
                text = msg
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding(0, 24, 0, 0)
            })
        }

        val cachedStatus = lastStatusText
        val reuse = reuseStatusOnce && cachedStatus != null
        reuseStatusOnce = false

        val status = if (reuse) {
            cachedStatus!!
        } else {
            try {
                TorrentNative.getDetailedStatus()
            } catch (e: Exception) {
                "Engine not ready"
            }
        }
        lastStatusText = status

        updateMainBottomBar(status)

        if (!reuse) {
            if (status == "No torrents" || status == "Engine not ready") {
                titleDownBytes = 0L
                titleUpBytes = 0L
                addSpeedSample(0, 0)
            } else {
                val speeds = extractTotalSpeedsFromStatus(status)
                addSpeedSample(speeds.first, speeds.second)
            }
        }

        if (status == "No torrents" || status == "Engine not ready") {
            showEmptyMessage(status)
            return
        }

        val allLines = status.lines().filter { it.isNotBlank() }
        maybeRefreshTrackerInfo(allLines.size)
        val filteredLines = sortTorrentLines(
            allLines.withIndex().filter { item ->
                torrentMatchesFilter(item.value, item.index + 1)
            }
        )

        if (filteredLines.isEmpty()) {
            showEmptyMessage(
                if (trackerFilter != null) {
                    "No torrents in $activeFilter for this tracker"
                } else {
                    "No torrents in $activeFilter"
                }
            )
            return
        }

        listLayout.removeAllViews()

        // Ratio / size / uploaded for every card in one native call.
        val cardStatLines = try {
            TorrentNative.getTorrentCardStats().lines().filter { it.isNotBlank() }
        } catch (_: Throwable) {
            emptyList()
        }

        for (item in filteredLines) {
            val position = item.index
            val line = item.value
            val torrentIndex = position + 1

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(20, 20, 20, 20)
                background = torrentCardBackground()

                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 16
                }
            }

            // ETA stays on every card, finished torrents included.
            val shownLine = line

            val label = TextView(this).apply {
                text = colourStatus(shownLine)
                setTextColor(Color.WHITE)
                textSize = 15f
            }

            if (selectMode) {
                val checkBox = CheckBox(this).apply {
                    text = "Select"
                    setTextColor(Color.WHITE)
                    isChecked = selectedTorrents.contains(torrentIndex)

                    setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) selectedTorrents.add(torrentIndex)
                        else selectedTorrents.remove(torrentIndex)
                        updateSelectionBar()
                    }
                }

                card.addView(checkBox)

                // Tap anywhere on the card to tick or untick it (the small
                // box is no longer the only target).
                val pressedSelectCard = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#44FFFFFF"))
                    cornerRadius = 22f
                }
                card.foreground = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed), pressedSelectCard)
                    addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                }
                card.setOnClickListener { checkBox.isChecked = !checkBox.isChecked }
            } else {
                // The whole card lightens while it is pressed, so a tap on a
                // torrent is visibly acknowledged (every theme).
                val pressedCard = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#44FFFFFF"))
                    cornerRadius = 22f
                }

                card.foreground = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed), pressedCard)
                    addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                }

                // Hold on the card for a third of a second (without moving) and
                // selecting starts, even if the system's own long-press never
                // fires. The listener only watches; it never eats the touch.
                card.setOnTouchListener { _, ev ->
                    if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                        cancelHoldSelect()
                        holdSelectDone = false
                        holdSelectX = ev.rawX
                        holdSelectY = ev.rawY
                        val r = Runnable {
                            holdSelectRunnable = null
                            if (fingerDown && !selectMode) {
                                holdSelectDone = true
                                startSelectionWith(torrentIndex)
                            }
                        }
                        holdSelectRunnable = r
                        handler.postDelayed(r, 350L)
                    }
                    false
                }

                card.setOnClickListener {
                    if (holdSelectDone) {
                        holdSelectDone = false
                        return@setOnClickListener
                    }
                    // A press held almost as long as a long-press but let go
                    // a hair early would otherwise open the torrent. Anything
                    // held longer than a quick tap starts selecting instead.
                    val justReleased = System.currentTimeMillis() - lastTouchUpAt < 150L
                    if (justReleased && lastTouchHoldMs > 350L) {
                        startSelectionWith(torrentIndex)
                    } else {
                        showTorrentDetails(torrentIndex)
                    }
                }

                // Long-press a torrent to start selecting (like the picture):
                // selection mode turns on with this torrent already ticked.
                card.setOnLongClickListener {
                    startSelectionWith(torrentIndex)
                    true
                }
            }

            // qBittorrent-style bar: square, blue fill on a dark track,
            // percentage centred on top.
            val progressBar = qbProgressBar(extractPercentExact(line))

            val buttonRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val pause = Button(this).apply {
                text = "Pause"
                setOnClickListener {
                    sendTorrentAction("PAUSE_TORRENT", torrentIndex)
                    updateTorrentList()
                }
            }

            val resume = Button(this).apply {
                text = "Resume"
                setOnClickListener {
                    sendTorrentAction("RESUME_TORRENT", torrentIndex)
                    updateTorrentList()
                }
            }

            val remove = Button(this).apply {
                text = "Remove"
                setOnClickListener {
                    showRemoveDialog(torrentIndex)
                }
            }

            TabIcons.apply(pause, "pause", 18, 6)
            TabIcons.apply(resume, "play", 18, 6)
            TabIcons.apply(remove, "trashred", 18, 6)
            buttonRow.addView(pause)
            buttonRow.addView(resume)
            buttonRow.addView(remove)

            // Feature: Force Recheck / Force Reannounce right on the main
            // card, instead of only inside Select Torrents mode or the
            // torrent's own General tab - a second row, same as
            // pause/resume/remove above, so five buttons don't get
            // squeezed into one line.
            val buttonRow2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val forceRecheck = Button(this).apply {
                text = "Force Recheck"
                setOnClickListener {
                    TorrentNative.forceRecheck(torrentIndex)
                    Toast.makeText(this@MainActivity, "Force recheck started", Toast.LENGTH_SHORT).show()
                    updateTorrentList()
                }
            }

            val forceReannounce = Button(this).apply {
                text = "Force Reannounce"
                setOnClickListener {
                    TorrentNative.forceReannounce(torrentIndex)
                    Toast.makeText(this@MainActivity, "Reannounce sent", Toast.LENGTH_SHORT).show()
                    updateTorrentList()
                }
            }

            TabIcons.apply(forceRecheck, "recheck", 18, 6)
            TabIcons.apply(forceReannounce, "reannounce", 18, 6)
            deepBlueButtons(true, pause, resume, remove, forceRecheck, forceReannounce)
            buttonRow2.addView(forceRecheck)
            buttonRow2.addView(forceReannounce)

            card.addView(label)
            card.addView(progressBar)
            card.addView(buttonRow)
            card.addView(buttonRow2)

            // Bottom line of the card: Share ratio, Size and Uploaded.
            val cardStats = cardStatLines.getOrNull(position)?.split("|")
            if (cardStats != null && cardStats.size == 3) {
                // One line only. Share ratio sits at the left edge and Uploaded
                // at the right edge; Size takes all the room between them and
                // is centred in it, so it is exactly midway between the two.
                // Size shrinks a little on a narrow screen instead of wrapping.
                // Labels: amber on the dark card colours, black on the light ones
                // (the default blue card and orange), where amber can't be read.
                // Values: bold white.
                val cardTheme = getSharedPreferences("prefs", MODE_PRIVATE)
                    .getString("theme_color", "blue")
                val darkCardThemes = setOf(
                    "red", "black", "purple", "green", "amoled", "rose", "ash", "darkblue", "deepblue"
                )
                val statLabelColor = if (cardTheme in darkCardThemes) {
                    Color.parseColor("#FFC107")
                } else {
                    Color.BLACK
                }
                fun statCell(label: String, value: String, g: Int, flexible: Boolean): TextView = TextView(this).apply {
                    val sp = android.text.SpannableString(label + value)
                    sp.setSpan(
                        android.text.style.ForegroundColorSpan(statLabelColor),
                        0, label.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sp.setSpan(
                        android.text.style.ForegroundColorSpan(Color.WHITE),
                        label.length, sp.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sp.setSpan(
                        android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                        0, sp.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    text = sp
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    gravity = g
                    maxLines = 1
                    setHorizontallyScrolling(false)
                    if (flexible && android.os.Build.VERSION.SDK_INT >= 26) {
                        setAutoSizeTextTypeUniformWithConfiguration(
                            9, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP
                        )
                    }
                    layoutParams = if (flexible) {
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    } else {
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    }
                }
                val statRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 12, 0, 0)
                }
                statRow.addView(statCell("Share ratio: ", cardStats[0], android.view.Gravity.START, false))
                statRow.addView(statCell("Size: ", cardStats[1], android.view.Gravity.CENTER_HORIZONTAL, true))
                statRow.addView(statCell("Uploaded: ", cardStats[2], android.view.Gravity.END, false))
                card.addView(statRow)
            }

            listLayout.addView(card)
        }
    }

    // Red round "!" shown in front of a torrent whose files are missing.
    private fun dangerIconDrawable(sizeDp: Int = 18): android.graphics.drawable.Drawable {
        val px = (sizeDp * resources.displayMetrics.density).toInt()
        val bmp = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.parseColor("#E53935")
        canvas.drawCircle(px / 2f, px / 2f, px / 2f, paint)
        paint.color = Color.WHITE
        paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
        paint.textAlign = android.graphics.Paint.Align.CENTER
        paint.textSize = px * 0.78f
        val baseline = px / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText("!", px / 2f, baseline, paint)
        val d = android.graphics.drawable.BitmapDrawable(resources, bmp)
        d.setBounds(0, 0, px, px)
        return d
    }

    // Torrent list line: "Stalled" in amber; "Missing files" in red with a
    // red "!" icon in front and an amber hint underneath.
    private fun colourStatus(line: String): CharSequence {
        val missingKey = " \u2022 Missing files"
        val stalledKey = " \u2022 Stalled"
        val missing = line.contains(missingKey)
        val stalledAt = line.indexOf(stalledKey)
        // The state word (Downloading, Seeding, Paused, Completed, Stalled ...) is the first part after " \u2022 ".
        val stateKey = " \u2022 "
        val stateStart = line.indexOf(stateKey).let { if (it < 0) -1 else it + 3 }
        var stateEnd = if (stateStart < 0) -1 else line.indexOf(stateKey, stateStart)
        if (stateStart >= 0 && stateEnd < 0) {
            stateEnd = line.indexOf('\n', stateStart)
            if (stateEnd < 0) stateEnd = line.length
        }
        if (!missing && stateStart < 0) return line

        val hint = "Files were deleted or moved. Try Force Recheck."
        val prefix = if (missing) "\uFFFC  " else ""
        val suffix = if (missing) "\n" + hint else ""
        val out = android.text.SpannableStringBuilder(prefix + line + suffix)
        val plain = out.toString()

        if (missing) {
            out.setSpan(
                CenteredImageSpan(dangerIconDrawable()), 0, 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val at = plain.indexOf(missingKey) + 3
            out.setSpan(
                android.text.style.ForegroundColorSpan(Color.parseColor("#FF5252")),
                at, at + "Missing files".length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val hintStart = plain.length - hint.length
            out.setSpan(
                android.text.style.ForegroundColorSpan(Color.parseColor("#FFC107")),
                hintStart, plain.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        } else if (stateStart >= 0 && stateEnd > stateStart) {
            // Every state is shown in amber.
            out.setSpan(
                android.text.style.ForegroundColorSpan(Color.parseColor("#FFC107")),
                stateStart + prefix.length, stateEnd + prefix.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return out
    }

    // ---------------- Tracker Host panel ----------------

    private fun trackerHostOf(url: String): String {
        val m = Regex("^[A-Za-z][A-Za-z0-9+.-]*://(?:[^/@]*@)?(\\[[^\\]]+\\]|[^/:?#]+)").find(url.trim())
        return m?.groupValues?.get(1)?.lowercase() ?: ""
    }

    // Reads the per-tracker status text the Trackers tab already shows.
    private fun parseTrackerInfo(text: String): TrackerInfo? {
        if (!text.startsWith("Tracker Status")) return null
        val hosts = LinkedHashSet<String>()
        var error = false
        var warning = false
        for (block in text.split("URL: ").drop(1)) {
            val first = block.lineSequence().firstOrNull() ?: continue
            val host = trackerHostOf(first)
            if (host.isNotEmpty()) hosts.add(host)
            val status = block.lineSequence()
                .firstOrNull { it.startsWith("Status: ") }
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
        return TrackerInfo(hosts, error, warning)
    }

    // Refreshes the per-torrent tracker table in the background: when the
    // number of torrents changes, and otherwise every 20 seconds.
    private fun maybeRefreshTrackerInfo(count: Int) {
        if (count <= 0) return
        val now = System.currentTimeMillis()
        val interval = if (trackerDrawerOpen) 1000L else 20000L
        if (count == trackerInfoCount && now - trackerInfoStamp < interval) return
        if (!trackerRefreshing.compareAndSet(false, true)) return
        trackerInfoCount = count

        Thread {
            try {
                val fresh = HashMap<Int, TrackerInfo>()
                for (i in 1..count) {
                    try {
                        parseTrackerInfo(TorrentNative.getTorrentTrackerStatus(i))?.let { fresh[i] = it }
                    } catch (_: Throwable) {
                    }
                }
                for (k in trackerInfo.keys.toList()) {
                    if (k > count) trackerInfo.remove(k)
                }
                trackerInfo.putAll(fresh)
                trackerInfoStamp = System.currentTimeMillis()
                runOnUiThread {
                    if (isOnMainScreen) {
                        val key = trackerFilter
                        val gone = key != null &&
                            key != TRACKERLESS_KEY && key != TRACKER_ERROR_KEY &&
                            key != TRACKER_WARNING_KEY &&
                            trackerInfo.isNotEmpty() &&
                            trackerInfo.values.none { key in it.hosts }
                        if (gone) {
                            // The remembered tracker has no torrents any more.
                            trackerFilter = null
                            torrentListViewPrefs().edit().remove("tracker_filter").apply()
                            hamburgerView?.setTextColor(Color.WHITE)
                        }
                        trackerDrawerRebuild?.invoke()
                        // Not while a finger is on the list: rebuilding the cards under
                        // a press loses the long-press (the 1 s refresh catches up).
                        if ((trackerFilter != null || gone) && !isFingerDown()) updateTorrentList()
                    }
                }
            } catch (_: Throwable) {
            } finally {
                trackerRefreshing.set(false)
            }
        }.start()
    }

    private fun trackerMatches(torrentIndex: Int): Boolean {
        val key = trackerFilter ?: return true
        val info = trackerInfo[torrentIndex] ?: return false
        return when (key) {
            TRACKERLESS_KEY -> info.hosts.isEmpty()
            TRACKER_ERROR_KEY -> info.error
            TRACKER_WARNING_KEY -> info.warning
            else -> key in info.hosts
        }
    }

    // Puts a website's icon into an ImageView. Shows the fallback picture
    // until the icon has been downloaded (a few seconds the first time),
    // then swaps it in.
    private fun bindSiteIcon(
        img: android.widget.ImageView,
        host: String,
        sizePx: Int,
        radiusPx: Float,
        fallback: android.graphics.drawable.Drawable?
    ) {
        val first = SiteIcons.tile(this, host, sizePx, radiusPx)
        if (first != null) {
            img.setImageDrawable(first)
            return
        }
        img.setImageDrawable(fallback)
        if (host.isEmpty()) return
        var tries = 0
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val check = object : Runnable {
            override fun run() {
                tries++
                val t = SiteIcons.tile(this@MainActivity, host, sizePx, radiusPx)
                if (t != null) {
                    img.setImageDrawable(t)
                } else if (tries < 12 && img.isAttachedToWindow) {
                    handler.postDelayed(this, 1500)
                }
            }
        }
        handler.postDelayed(check, 1500)
    }

    private fun pinDrawable(color: Int, sizeDp: Int = 18): android.graphics.drawable.Drawable {
        val px = (sizeDp * resources.displayMetrics.density).toInt()
        val bmp = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.color = color
        val cx = px / 2f
        val cy = px * 0.38f
        val r = px * 0.32f
        val path = android.graphics.Path()
        path.addCircle(cx, cy, r, android.graphics.Path.Direction.CW)
        path.moveTo(cx - r * 0.82f, cy + r * 0.55f)
        path.lineTo(cx, px * 0.96f)
        path.lineTo(cx + r * 0.82f, cy + r * 0.55f)
        path.close()
        canvas.drawPath(path, paint)
        paint.color = Color.parseColor("#0D1016")
        canvas.drawCircle(cx, cy, r * 0.38f, paint)
        val d = android.graphics.drawable.BitmapDrawable(resources, bmp)
        d.setBounds(0, 0, px, px)
        return d
    }

    private fun trackerDrawerOpenNow() {
        trackerDrawerOpenFn?.invoke()
    }
    private var trackerDrawerOpenFn: (() -> Unit)? = null

    private fun buildTrackerDrawer(root: android.widget.FrameLayout) {
        val density = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val panelW = minOf((300 * density).toInt(), (screenW * 0.82f).toInt())
        trackerDrawerOpen = false

        val scrim = android.view.View(this).apply {
            setBackgroundColor(Color.parseColor("#99000000"))
            visibility = android.view.View.GONE
            alpha = 0f
            setOnClickListener { trackerDrawerClose?.invoke() }
        }
        root.addView(
            scrim,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (28 * density).toInt(), 0, (24 * density).toInt())
        }
        val panel = android.widget.ScrollView(this).apply {
            setBackgroundColor(
                androidx.core.graphics.ColorUtils.blendARGB(bgColor(), Color.BLACK, 0.45f)
            )
            elevation = 24f
            visibility = android.view.View.GONE
            translationX = -panelW.toFloat()
            addView(list)
        }
        root.addView(
            panel,
            android.widget.FrameLayout.LayoutParams(
                panelW,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        fun close() {
            if (!trackerDrawerOpen) return
            trackerDrawerOpen = false
            scrim.animate().alpha(0f).setDuration(160).withEndAction {
                scrim.visibility = android.view.View.GONE
            }.start()
            panel.animate().translationX(-panelW.toFloat()).setDuration(180).withEndAction {
                panel.visibility = android.view.View.GONE
            }.start()
        }

        var lastSig = ""

        fun rebuild() {
            val infos = trackerInfo.values.toList()
            val total = maxOf(trackerInfo.size, trackerInfoCount)
            val counts = java.util.TreeMap<String, Int>()
            for (info in infos) for (h in info.hosts) counts[h] = (counts[h] ?: 0) + 1

            // Nothing changed since the last redraw: leave the list alone
            // (this runs every second while the panel is open).
            val sig = "$total|${infos.count { it.hosts.isEmpty() }}|${infos.count { it.error }}|" +
                "${infos.count { it.warning }}|$trackerFilter|${SiteIcons.version()}|" +
                counts.entries.joinToString(",") { it.key + "=" + it.value }
            if (sig == lastSig) return
            lastSig = sig

            list.removeAllViews()

            list.addView(TextView(this).apply {
                text = "TRACKER HOSTS"
                textSize = 13f
                setTextColor(Color.parseColor("#4FD1C5"))
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                letterSpacing = 0.08f
                setPadding((18 * density).toInt(), 0, 0, (10 * density).toInt())
            })

            fun row(label: String, count: Int, key: String?, pinColor: Int, iconHost: String = "") {
                val selected = trackerFilter == key
                list.addView(TextView(this).apply {
                    text = "$label ($count)"
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    compoundDrawablePadding = (12 * density).toInt()
                    val siteIcon = if (iconHost.isEmpty()) null else
                        SiteIcons.tile(this@MainActivity, SiteIcons.hostOf(iconHost), (22 * density).toInt(), 5 * density)
                    setCompoundDrawablesRelative(siteIcon ?: pinDrawable(pinColor), null, null, null)
                    setPadding((18 * density).toInt(), (12 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
                    setBackgroundColor(if (selected) Color.parseColor("#1F4A52") else Color.TRANSPARENT)
                    setOnClickListener {
                        trackerFilter = key
                        torrentListViewPrefs().edit().putString("tracker_filter", key).apply()
                        selectedTorrents.clear()
                        selectMode = false
                        // Same jump as the Downloading / Paused buttons: land
                        // on the torrent list (or its "No torrents" message).
                        scrollToFilterNext = true
                        showMainScreen()
                    }
                })
            }

            row("All", total, null, Color.parseColor("#CFD8DC"))
            row("Trackerless", infos.count { it.hosts.isEmpty() }, TRACKERLESS_KEY, Color.parseColor("#78909C"))
            row("Tracker error", infos.count { it.error }, TRACKER_ERROR_KEY, Color.parseColor("#EF5350"))
            row("Warning", infos.count { it.warning }, TRACKER_WARNING_KEY, Color.parseColor("#FFA726"))
            for ((host, n) in counts) {
                row(host, n, host, Color.parseColor("#42A5F5"), host)
            }

            if (infos.isEmpty()) {
                list.addView(TextView(this).apply {
                    text = "Loading trackers\u2026"
                    textSize = 13f
                    setTextColor(Color.parseColor("#7B8494"))
                    setPadding((18 * density).toInt(), (12 * density).toInt(), 0, 0)
                })
            }
        }

        fun open() {
            if (trackerDrawerOpen) return
            trackerDrawerOpen = true
            lastSig = ""
            trackerInfoStamp = 0L
            rebuild()
            scrim.visibility = android.view.View.VISIBLE
            panel.visibility = android.view.View.VISIBLE
            scrim.animate().alpha(1f).setDuration(160).start()
            panel.animate().translationX(0f).setDuration(180).start()
            maybeRefreshTrackerInfo(trackerInfoCount)
        }

        // Swipe left to close the panel.
        var downX = 0f
        panel.setOnTouchListener { _, ev ->
            when (ev.action) {
                android.view.MotionEvent.ACTION_DOWN -> downX = ev.rawX
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (downX - ev.rawX > 60 * density) close()
                }
            }
            false
        }

        // Narrow strip at the left edge, below the title bar: swiping right
        // from it opens the panel.
        val edge = android.view.View(this).apply {
            var startX = 0f
            var fired = false
            setOnTouchListener { _, ev ->
                when (ev.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        startX = ev.rawX
                        fired = false
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        if (!fired && ev.rawX - startX > 28 * density) {
                            fired = true
                            open()
                        }
                    }
                }
                true
            }
        }
        root.addView(
            edge,
            android.widget.FrameLayout.LayoutParams((20 * density).toInt(), android.widget.FrameLayout.LayoutParams.MATCH_PARENT).apply {
                topMargin = (76 * density).toInt()
            }
        )
        root.post {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val top = (76 * density).toInt()
                root.systemGestureExclusionRects = listOf(
                    android.graphics.Rect(0, top, (24 * density).toInt(), top + (200 * density).toInt())
                )
            }
        }

        trackerDrawerClose = { close() }
        trackerDrawerRebuild = { if (trackerDrawerOpen) rebuild() }
        trackerDrawerOpenFn = { open() }
    }

    private fun torrentMatchesFilter(line: String, torrentIndex: Int = -1): Boolean {
        if (!trackerMatches(torrentIndex)) return false

        val lower = line.lowercase()
        val query = searchQuery.trim().lowercase()

        if (query.isNotBlank() && !lower.contains(query)) {
            return false
        }

        val percent = extractPercent(line)

        return when (activeFilter) {
            "Downloading" -> lower.contains("downloading")
            "Seeding" -> lower.contains("seeding")
            "Paused" -> lower.contains("paused") || lower.contains("missing files")
            "Stalled" -> lower.contains("stalled")
            "Completed" -> percent >= 100 || lower.contains("seeding")
            else -> true
        }
    }

    // Bug fix: "Select All" (in Select Torrents mode) called this function
    // but it didn't exist anywhere in the file, so the whole screen failed
    // to compile and none of the Select All / Select None / Force Recheck
    // Selected / Force Reannounce Selected / Remove Selected buttons ever
    // made it into a build - the only way to act on more than one torrent
    // was ticking each checkbox by hand. Mirrors the exact same
    // filter/search logic updateTorrentList() uses, so "Select All" only
    // selects torrents actually visible under the active filter right now.
    private fun getVisibleTorrentIndexes(): Set<Int> {
        val status = try {
            TorrentNative.getDetailedStatus()
        } catch (_: Exception) {
            return emptySet()
        }

        if (status == "No torrents" || status == "Engine not ready") {
            return emptySet()
        }

        val allLines = status.lines().filter { it.isNotBlank() }

        return allLines.withIndex()
            .filter { item -> torrentMatchesFilter(item.value, item.index + 1) }
            .map { it.index + 1 }
            .toSet()
    }

    private fun getSafeTorrentHashForAction(torrentIndex: Int): String {
        return try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun getSafeTorrentMagnetForAction(torrentIndex: Int): String {
        return try {
            TorrentNative.getTorrentMagnet(torrentIndex)
        } catch (_: Throwable) {
            ""
        }
    }

    // Restored: the card's Remove button asks Cancel / Remove Torrent Only /
    // Remove Torrent + Files, same as the "Remove Selected" bulk dialog,
    // instead of silently doing "Remove Only" with no confirmation.
    private fun showRemoveDialog(torrentIndex: Int) {
        fun removeTorrent(deleteFiles: Boolean) {
            val intent = Intent(this, TorrentService::class.java)
            intent.putExtra("ACTION", "REMOVE_TORRENT")
            intent.putExtra("TORRENT_INDEX", torrentIndex)
            intent.putExtra("TORRENT_HASH", getSafeTorrentHashForAction(torrentIndex))
            intent.putExtra("TORRENT_MAGNET", getSafeTorrentMagnetForAction(torrentIndex))
            intent.putExtra("DELETE_FILES", deleteFiles)
            startTorrentService(intent)

            Toast.makeText(
                this,
                if (deleteFiles) "Torrent and files removed" else "Torrent removed",
                Toast.LENGTH_SHORT
            ).show()
            showMainScreen()
        }

        IconDialogBuilder(this)
            .setTitle("Remove Torrent?")
            .setMessage("Choose how you want to remove this torrent.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Remove Torrent Only") { _, _ ->
                removeTorrent(false)
            }
            .setPositiveButton("Remove + Files") { _, _ ->
                removeTorrent(true)
            }
            .show()
    }

    // Feature: Delete Torrent button inside the detail screen. Same
    // underlying action as showRemoveDialog above (REMOVE_TORRENT with an
    // optional DELETE_FILES flag), just under "Delete" wording and closing
    // the detail screen back to the list afterward, since the torrent it
    // was showing no longer exists.
    private fun showDeleteDialogFromDetails(torrentIndex: Int) {
        fun deleteTorrent(deleteFiles: Boolean) {
            val intent = Intent(this, TorrentService::class.java)
            intent.putExtra("ACTION", "REMOVE_TORRENT")
            intent.putExtra("TORRENT_INDEX", torrentIndex)
            intent.putExtra("TORRENT_HASH", getSafeTorrentHashForAction(torrentIndex))
            intent.putExtra("TORRENT_MAGNET", getSafeTorrentMagnetForAction(torrentIndex))
            intent.putExtra("DELETE_FILES", deleteFiles)
            startTorrentService(intent)

            Toast.makeText(
                this,
                if (deleteFiles) "Torrent and files deleted" else "Torrent deleted",
                Toast.LENGTH_SHORT
            ).show()
            showMainScreen()
        }

        val deleteDialog = IconDialogBuilder(this)
            .setTitle("Delete Torrent?")
            .setMessage("Choose how you want to delete this torrent.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Delete Torrent Only") { _, _ ->
                deleteTorrent(false)
            }
            .setPositiveButton("Delete + Files") { _, _ ->
                deleteTorrent(true)
            }
            .create()
        // Opens at once, without the slow fade-in.
        deleteDialog.window?.setWindowAnimations(0)
        deleteDialog.show()
    }

    private fun qbProgressBar(percent: Double): FrameLayout {
        val density = resources.displayMetrics.density
        val strokePx = density.toInt().coerceAtLeast(1)
        val bar = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 1000
            // A finished torrent shows a plain black bar (no blue fill).
            progress = if (percent >= 100.0) 0 else (percent * 10).toInt()
            val track = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#0A0A0A"))
                setStroke(strokePx, Color.parseColor("#2E2E2E"))
            }
            val fill = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#2F7FD6"))
                setStroke(strokePx, Color.parseColor("#4A93E0"))
            }
            progressDrawable = android.graphics.drawable.LayerDrawable(
                arrayOf(
                    track,
                    android.graphics.drawable.ClipDrawable(
                        fill, android.view.Gravity.START,
                        android.graphics.drawable.ClipDrawable.HORIZONTAL
                    )
                )
            ).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            // Clear any theme tint so the black track / blue fill show as drawn.
            progressTintList = null
            progressBackgroundTintList = null
            secondaryProgressTintList = null
        }
        val label = TextView(this).apply {
            text = pctLabel(percent)
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
        }
        val h = (22 * density).toInt()
        return FrameLayout(this).apply {
            addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h))
            addView(label, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h))
        }
    }

    private fun extractPercentExact(line: String): Double {
        val match = Regex("""(\d+(?:\.\d+)?)%""").find(line)
        return match?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
    }

    private fun extractPercent(line: String): Int = extractPercentExact(line).toInt()

    // Exact percent with one decimal, rounded DOWN so 99.96% is 99.9%;
    // 100 only when every byte is there.
    private fun pctOf(done: Long, total: Long): Double {
        if (total <= 0L) return 0.0
        if (done >= total) return 100.0
        return Math.floor(done * 10000.0 / total) / 100.0
    }

    // "11.58%" / "99.96%" / "100%".
    // Always two decimals, rounded down (11.58%, 99.96%), so "100%" only shows
    // when the download is really complete.
    private fun pctLabel(p: Double): String =
        if (p >= 100.0) "100%"
        else String.format(java.util.Locale.US, "%.2f%%", Math.floor(p * 100.0 + 1e-6) / 100.0)

    // ---- Sort helpers --------------------------------------------------
    // The visible list is one plain-text status line per torrent (built
    // natively in getDetailedStatus). Sorting only reorders how those
    // lines are displayed; the IndexedValue.index each line carries is
    // always the original native-list position, which is what Pause /
    // Resume / Remove send back as TORRENT_INDEX. So sorting here can
    // never point an action at the wrong torrent.

    private fun extractNameForSort(line: String): String {
        return line.substringBefore(" • ").trim()
    }

    // The 2nd " • "-separated field is the state text built natively
    // ("Downloading", "Seeding", "Paused", "Paused (queued)",
    // "Paused (error: ...)"). Used as-is for "Status (A-Z)".
    private fun extractStatusForSort(line: String): String {
        val parts = line.split(" • ")
        return parts.getOrNull(1)?.trim() ?: ""
    }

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

    // Reads the "Size <done> <unit> / <total> <unit>" segment and returns
    // the *total* size in bytes, so "Size" sorting reflects how big the
    // torrent is rather than how far along it happens to be.
    private fun extractTotalSizeBytes(line: String): Double {
        val match = Regex(
            """Size\s+[\d.]+\s*(?:B|KB|MB|GB|TB)\s*/\s*([\d.]+)\s*(B|KB|MB|GB|TB)"""
        ).find(line) ?: return 0.0

        val value = match.groupValues[1].toDoubleOrNull() ?: return 0.0
        return value * unitMultiplier(match.groupValues[2])
    }

    // Raw epoch millis behind getTorrentAddedDate's formatted string, keyed
    // the same way (normalizeHashForDateKey), so "Date Added" sorting can
    // compare instants instead of parsing the display text back apart.
    private fun getTorrentAddedTimestamp(hash: String): Long {
        val key = normalizeHashForDateKey(hash)
        if (key.isBlank()) return 0L

        val prefs = getSharedPreferences("torrent_dates", MODE_PRIVATE)
        return prefs.getLong("added_$key", 0L)
    }

    // sortedBy/sortedByDescending are stable, so torrents tied on the
    // chosen field keep their existing relative order instead of jumping
    // around on every refresh. torrentIndex (position + 1) is the same
    // 1-based index Pause/Resume/Remove already use to look up the hash.
    private fun sortTorrentLines(
        lines: List<IndexedValue<String>>
    ): List<IndexedValue<String>> {
        return when (sortMode) {
            TorrentQueue.SORT_MODE -> {
                val rank = TorrentQueue.rankMap(this)
                lines.sortedBy {
                    rank[TorrentQueue.normalize(
                        getSafeTorrentHashForAction(it.index + 1)
                    )] ?: Int.MAX_VALUE
                }
            }

            "Name (A-Z)" ->
                lines.sortedBy { extractNameForSort(it.value).lowercase() }

            "Name (Z-A)" ->
                lines.sortedByDescending { extractNameForSort(it.value).lowercase() }

            "Size (Largest First)" ->
                lines.sortedByDescending { extractTotalSizeBytes(it.value) }

            "Size (Smallest First)" ->
                lines.sortedBy { extractTotalSizeBytes(it.value) }

            "Date Added (Newest First)" ->
                lines.sortedByDescending {
                    getTorrentAddedTimestamp(
                        getSafeTorrentHashForAction(it.index + 1)
                    )
                }

            "Date Added (Oldest First)" ->
                lines.sortedBy {
                    getTorrentAddedTimestamp(
                        getSafeTorrentHashForAction(it.index + 1)
                    )
                }

            "Progress (Highest First)" ->
                lines.sortedByDescending { extractPercent(it.value) }

            "Progress (Lowest First)" ->
                lines.sortedBy { extractPercent(it.value) }

            "Status (A-Z)" ->
                lines.sortedBy { extractStatusForSort(it.value).lowercase() }

            "Status (Z-A)" ->
                lines.sortedByDescending { extractStatusForSort(it.value).lowercase() }

            else -> lines
        }
    }

    private fun addTorrentFromLink(link: String, input: EditText) {
        Toast.makeText(this, "Downloading .torrent file...", Toast.LENGTH_SHORT).show()

        Thread {
            try {
                val bytes = TorrentLinkFetcher.fetch(link)
                val tmp = File(cacheDir, "link_${java.lang.System.currentTimeMillis()}.torrent")
                tmp.writeBytes(bytes)

                runOnUiThread {
                    try {
                        val path = copyTorrentToFiles(Uri.fromFile(tmp).toString())
                        tmp.delete()
                        input.setText("")
                        showTorrentFileSelection(path)
                    } catch (e: Throwable) {
                        Toast.makeText(this, "Could not read torrent file", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Could not download: ${e.message ?: "unknown error"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun copyTorrentToFiles(uriString: String): String {
        val uri = uriString.toUri()

        val file = File(
            filesDir,
            "torrent_${java.lang.System.currentTimeMillis()}.torrent"
        )

        contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: throw Exception("Cannot open torrent file")

        return file.absolutePath
    }

    // Colours the Tracker tab: a summary line, a coloured dot on each
    // tracker's URL line, and the Status value (plus its Message / Last
    // error lines when something is wrong) in the status colour. The text
    // itself is never changed, so TorrentNotifier (which reads the raw
    // native text) is unaffected.
    // Kind of one tracker block: 0 working, 1 updating, 2 error, 3 not
    // contacted, 4 warning, 5 failing, 6 off (DHT / PeX / LSD switched off).
    private fun trackerKindOf(lines: List<String>): Int {
        val status = lines.firstOrNull { it.startsWith("Status: ") }
            ?.removePrefix("Status: ") ?: ""
        val hasLastError = lines.any { it.startsWith("Last error: ") }
        val verified = lines.any { it == "Verified: Yes" }

        return when {
            status.startsWith("Error") -> 2
            status.startsWith("Updating") -> 1
            status.startsWith("Failing") -> 5
            status.startsWith("Off") -> 6
            status.startsWith("Working") ->
                if ((hasLastError && !verified) || hasTrackerWarning(lines)) 4 else 0
            else -> 3
        }
    }

    // A real tracker (it has a Tier line; DHT/PeX/LSD do not) that answered
    // but sent its own message, such as "Require passkey or authkey". That is
    // a warning, not a healthy tracker, so it is shown amber instead of green.
    private fun hasTrackerWarning(lines: List<String>): Boolean {
        if (lines.none { it.startsWith("Tier: ") }) return false
        val message = lines.firstOrNull { it.startsWith("Message: ") }
            ?.removePrefix("Message: ")?.trim() ?: return false
        val quiet = setOf("", "Announce OK", "No tracker message yet", "No message from the tracker")
        return message !in quiet
    }

    // ---- Themed pop-up box (grey fill, outline follows the theme) ----

    private fun showThemedBox(
        title: String,
        body: android.view.View,
        positiveText: String?,
        onPositive: (() -> Boolean)?
    ): AlertDialog {
        val density = resources.displayMetrics.density
        val pad = (18 * density).toInt()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#3E4147"))
                cornerRadius = 0f
                setStroke((2 * density).toInt().coerceAtLeast(2), outlineColor())
            }
        }

        box.addView(TextView(this).apply {
            text = title
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, (10 * density).toInt())
        })
        box.addView(body)

        val dialog = IconDialogBuilder(this).setView(box).create()

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            setPadding(0, (14 * density).toInt(), 0, 0)
        }

        val cancel = Button(this).apply {
            text = if (positiveText == null) "Close" else "Cancel"
            setOnClickListener { dialog.dismiss() }
        }
        deepBlueButtons(true, cancel)
        buttons.addView(cancel)

        if (positiveText != null && onPositive != null) {
            val ok = Button(this).apply {
                text = positiveText
                setOnClickListener {
                    if (onPositive()) dialog.dismiss()
                }
            }
            deepBlueButtons(true, ok)
            buttons.addView(
                ok,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = (10 * density).toInt() }
            )
        }

        box.addView(buttons)

        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        )
        dialog.show()
        return dialog
    }

    // Redraws the Trackers tab now, and again shortly after, because the
    // engine applies a tracker change a moment after the call returns.
    private fun refreshTrackersSoon(torrentIndex: Int, contentText: TextView, cards: LinearLayout) {
        renderTrackersTab(torrentIndex, contentText, cards)
        for (delay in longArrayOf(400L, 1200L)) {
            cards.postDelayed({
                if (currentDetailsTab == "Trackers" && currentDetailsTorrentIndex == torrentIndex) {
                    renderTrackersTab(torrentIndex, contentText, cards)
                }
            }, delay)
        }
    }

    private fun themedInput(hint: String): EditText {
        return EditText(this).apply {
            this.hint = hint
            setHintTextColor(Color.parseColor("#9AA0A8"))
            setTextColor(Color.WHITE)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
    }

    private fun torrentHashFor(torrentIndex: Int): String {
        val h = try {
            TorrentNative.getTorrentHash(torrentIndex)
        } catch (_: Throwable) {
            ""
        }
        return if (h.isBlank() || h == "Hash not ready" || h == "Invalid torrent") "" else h
    }

    private fun addTrackerActionButtons(
        torrentIndex: Int,
        contentText: TextView,
        cards: LinearLayout
    ) {
        val addButton = Button(this).apply {
            text = "Add Tracker"
            setOnClickListener { showAddTrackerBox(torrentIndex, contentText, cards) }
        }
        deepBlueButtons(true, addButton)
        TabIcons.apply(addButton, "addtracker", 18, 6)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(addButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(android.view.View(this), LinearLayout.LayoutParams(0, 1, 1f))
        cards.addView(row)
    }

    private fun showAddTrackerBox(torrentIndex: Int, contentText: TextView, cards: LinearLayout) {
        val hash = torrentHashFor(torrentIndex)
        if (hash.isBlank()) {
            Toast.makeText(this, "Torrent not ready yet", Toast.LENGTH_SHORT).show()
            return
        }

        val density = resources.displayMetrics.density

        // Tall multi-line box: paste one tracker or a whole list.
        val input = EditText(this).apply {
            hint = "udp://tracker.example.org:1337/announce"
            setHintTextColor(Color.parseColor("#9AA0A8"))
            setTextColor(Color.WHITE)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    android.text.InputType.TYPE_TEXT_VARIATION_URI
            minLines = 6
            maxLines = 10
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            isVerticalScrollBarEnabled = true
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(input)
        col.addView(TextView(this).apply {
            text = "Paste one tracker or a whole list. Blank lines are ignored."
            textSize = 13f
            setTextColor(Color.parseColor("#C5CAD1"))
            setPadding(0, (6 * density).toInt(), 0, 0)
        })

        showThemedBox("Add Trackers", col, "Add") {
            val urls = input.text.toString()
                .split(Regex("[\\s,]+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()

            if (urls.isEmpty()) {
                Toast.makeText(this, "Paste at least one tracker address", Toast.LENGTH_SHORT).show()
                false
            } else {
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

                val parts = mutableListOf<String>()
                parts.add("Added $added")
                if (existed > 0) parts.add("$existed already there")
                if (invalid > 0) parts.add("$invalid invalid")
                Toast.makeText(this, parts.joinToString(", "), Toast.LENGTH_LONG).show()

                if (added > 0) refreshTrackersSoon(torrentIndex, contentText, cards)

                // Keep the box open only if nothing at all was accepted, so a
                // typo can be fixed without pasting again.
                added > 0 || existed > 0
            }
        }
    }

    private fun showRemoveTrackerConfirm(
        torrentIndex: Int,
        url: String,
        contentText: TextView,
        cards: LinearLayout
    ) {
        val hash = torrentHashFor(torrentIndex)
        if (hash.isBlank()) {
            Toast.makeText(this, "Torrent not ready yet", Toast.LENGTH_SHORT).show()
            return
        }

        val body = TextView(this).apply {
            text = url
            textSize = 14f
            setTextColor(Color.WHITE)
        }

        showThemedBox("Remove this tracker?", body, "Remove") {
            val result = try {
                TorrentNative.removeTorrentTracker(hash, url)
            } catch (_: Throwable) {
                "ERROR|Could not remove the tracker"
            }
            if (result == "OK") {
                Toast.makeText(this, "Tracker removed", Toast.LENGTH_SHORT).show()
                refreshTrackersSoon(torrentIndex, contentText, cards)
                true
            } else {
                Toast.makeText(this, result.removePrefix("ERROR|"), Toast.LENGTH_LONG).show()
                false
            }
        }
    }

    private fun addPeerActionButtons(torrentIndex: Int, holder: LinearLayout) {
        val addPeer = Button(this).apply {
            text = "Add Peer"
            setOnClickListener { showAddPeerBox(torrentIndex) }
        }
        deepBlueButtons(true, addPeer)
        TabIcons.apply(addPeer, "addpeer", 23, 6)
        holder.addView(addPeer)
    }

    private fun showAddPeerBox(torrentIndex: Int) {
        val hash = torrentHashFor(torrentIndex)
        if (hash.isBlank()) {
            Toast.makeText(this, "Torrent not ready yet", Toast.LENGTH_SHORT).show()
            return
        }

        val density = resources.displayMetrics.density
        val input = themedInput("203.0.113.7:51413")
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(input)
        col.addView(TextView(this).apply {
            text = "IP:port  (IPv6 as [address]:port)"
            textSize = 13f
            setTextColor(Color.parseColor("#C5CAD1"))
            setPadding(0, (6 * density).toInt(), 0, 0)
        })

        showThemedBox("Add Peer", col, "Add") {
            val text = input.text.toString().trim()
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

            if (ip.isBlank() || port !in 1..65535) {
                Toast.makeText(this, "Type it as IP:port, for example 203.0.113.7:51413", Toast.LENGTH_LONG).show()
                false
            } else {
                val result = try {
                    TorrentNative.addTorrentPeer(hash, ip, port)
                } catch (_: Throwable) {
                    "ERROR|Could not add the peer"
                }
                if (result == "OK") {
                    Toast.makeText(this, "Connecting to $ip:$port", Toast.LENGTH_LONG).show()
                    true
                } else {
                    Toast.makeText(this, result.removePrefix("ERROR|"), Toast.LENGTH_LONG).show()
                    false
                }
            }
        }
    }

    private fun trackerKindColor(kind: Int): Int = Color.parseColor(
        when (kind) {
            0 -> "#00E676"
            1 -> "#4DA3FF"
            2 -> "#FF8A80"
            4 -> "#FFB300"
            5 -> "#FFA726"
            6 -> "#FF1744"
            else -> "#8A93A3"
        }
    )

    // Trackers tab, drawn as rounded cards: DHT / PeX / LSD first, then every
    // real tracker. Each card has the name in bold, the status or tracker
    // message on the left (red/orange when something is wrong) and "Peers: N"
    // on the right. A summary line stays above the cards.
    private fun renderTrackersTab(
        torrentIndex: Int,
        contentText: TextView,
        cards: LinearLayout?
    ) {
        val raw = try {
            TorrentNative.getTorrentTrackerStatus(torrentIndex)
        } catch (e: Throwable) {
            try {
                "Trackers\n\n" + TorrentNative.getTorrentTrackers(torrentIndex)
            } catch (e2: Throwable) {
                "Could not load tracker status"
            }
        }

        cards?.removeAllViews()

        if (cards != null) {
            addTrackerActionButtons(torrentIndex, contentText, cards)
        }

        if (!raw.startsWith("Tracker Status\n\n")) {
            contentText.text = raw
            return
        }

        val special = setOf("DHT", "PeX", "LSD")

        fun nameOf(block: List<String>): String =
            block.firstOrNull { it.startsWith("URL: ") }?.removePrefix("URL: ") ?: ""

        val all = raw.split("\n\n").drop(1).filter { it.isNotBlank() }.map { it.split("\n") }
        val ordered = all.filter { nameOf(it) in special } + all.filter { nameOf(it) !in special }
        val kinds = ordered.map { trackerKindOf(it) }

        // Summary line (counts per kind), same look as before.
        val summary = android.text.SpannableStringBuilder()
        val labels = listOf(
            0 to "working", 1 to "updating", 4 to "warning",
            5 to "failing", 2 to "error", 6 to "off", 3 to "not contacted"
        )
        var first = true
        for ((kind, label) in labels) {
            val n = kinds.count { it == kind }
            if (n == 0) continue
            if (!first) summary.append("   ")
            first = false
            val start = summary.length
            summary.append("\u25CF $n $label")
            summary.setSpan(
                android.text.style.ForegroundColorSpan(trackerKindColor(kind)),
                start, summary.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            summary.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                start, summary.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        contentText.text = summary

        if (cards == null) return

        val density = resources.displayMetrics.density
        val cardBg = androidx.core.graphics.ColorUtils.blendARGB(bgColor(), Color.BLACK, 0.45f)

        // Only trackers the user added can be removed; the ones that came
        // with the torrent get no bin.
        val userAdded: Set<String> = try {
            TorrentNative.getTorrentUserTrackerUrls(torrentIndex)
                .split("\n").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        } catch (_: Throwable) {
            emptySet()
        }

        for ((i, block) in ordered.withIndex()) {
            val kind = kinds[i]
            val color = trackerKindColor(kind)
            val name = nameOf(block)
            val isSpecial = name in special

            fun field(prefix: String): String =
                block.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix) ?: ""

            val status = field("Status: ")
            val message = field("Message: ")
            val lastError = field("Last error: ")

            var peers = "Peers: 0"
            val reports = field("Tracker reports: ")
            val reported = Regex("Peers (\\d+)").find(reports)?.groupValues?.get(1)
            if (reported != null) peers = "Peers: $reported"
            val own = field("Peers: ")
            if (own.isNotBlank()) peers = "Peers: $own"

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(cardBg)
                    cornerRadius = 14f * density
                    setStroke(maxOf(1, (1.2f * density).toInt()), outlineColor())
                }
                setPadding(
                    (14 * density).toInt(), (12 * density).toInt(),
                    (14 * density).toInt(), (12 * density).toInt()
                )
            }

            val nameView = TextView(this).apply {
                text = name
                textSize = 18f
                setTextColor(Color.WHITE)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }

            if (isSpecial || name !in userAdded) {
                card.addView(nameView)
            } else {
                // Small bin at the top right of every real tracker card.
                val binSize = (40 * density).toInt()
                val bin = TextView(this).apply {
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor("#2A1519"))
                        cornerRadius = 8f * density
                        setStroke(maxOf(1, (1.5f * density).toInt()), Color.parseColor("#EF5350"))
                    }
                    setOnClickListener {
                        showRemoveTrackerConfirm(torrentIndex, name, contentText, cards)
                    }
                }
                TabIcons.apply(bin, "trashred", 20, 0)
                bin.setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)

                val titleRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                titleRow.addView(
                    nameView,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                titleRow.addView(
                    bin,
                    LinearLayout.LayoutParams(binSize, binSize).apply {
                        marginStart = (8 * density).toInt()
                    }
                )
                card.addView(titleRow)
            }

            val left = android.text.SpannableStringBuilder()

            fun addLeft(str: String, col: Int, bold: Boolean) {
                if (str.isBlank()) return
                if (left.isNotEmpty()) left.append("\n")
                val start = left.length
                left.append(str)
                left.setSpan(
                    android.text.style.ForegroundColorSpan(col),
                    start, left.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                if (bold) {
                    left.setSpan(
                        android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                        start, left.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }

            val quietMessages = setOf("Announce OK", "No tracker message yet", "No message from the tracker")

            when {
                isSpecial -> addLeft(status, color, true)
                kind == 0 -> {
                    addLeft("Working", color, true)
                    if (message !in quietMessages) addLeft(message, Color.parseColor("#B0BEC5"), false)
                }
                kind == 1 || kind == 3 -> addLeft(status, color, true)
                else -> {
                    addLeft(if (kind == 4 && status.startsWith("Working")) "Warning" else status, color, true)
                    if (message !in quietMessages) addLeft(message, color, false)
                    addLeft(lastError, color, false)
                }
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (6 * density).toInt(), 0, 0)
            }

            row.addView(
                TextView(this).apply {
                    text = left
                    textSize = 16f
                    setPadding(0, 0, (10 * density).toInt(), 0)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )

            row.addView(TextView(this).apply {
                text = peers
                textSize = 16f
                setTextColor(Color.WHITE)
            })

            card.addView(row)

            if (isSpecial) {
                if (message.isNotBlank()) {
                    card.addView(TextView(this).apply {
                        text = message
                        textSize = 14f
                        setTextColor(if (kind == 6) color else Color.parseColor("#B0BEC5"))
                        setPadding(0, (4 * density).toInt(), 0, 0)
                    })
                }
            } else {
                val details = listOf(
                    field("Tier: ").takeIf { it.isNotBlank() }?.let { "Tier $it" },
                    field("Fails: ").takeIf { it.isNotBlank() }?.let { "Fails $it" },
                    field("Source: ").takeIf { it.isNotBlank() }
                ).filterNotNull()

                if (details.isNotEmpty()) {
                    card.addView(TextView(this).apply {
                        text = details.joinToString("  \u00B7  ")
                        textSize = 12f
                        setTextColor(Color.parseColor("#8A93A3"))
                        setPadding(0, (6 * density).toInt(), 0, 0)
                    })
                }
            }

            cards.addView(
                card,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * density).toInt() }
            )
        }
    }

    private fun colorTrackerStatus(text: String): CharSequence {
        if (!text.startsWith("Tracker Status\n\n")) return text

        val green = Color.parseColor("#4CD964")
        val blue = Color.parseColor("#4DA3FF")
        val orange = Color.parseColor("#FFA726")
        val red = Color.parseColor("#FF5252")
        val grey = Color.parseColor("#8A93A3")

        // 0 working, 1 updating, 2 error, 3 not contacted, 4 warning, 5 failing
        fun kindOf(lines: List<String>): Int {
            val status = lines.firstOrNull { it.startsWith("Status: ") }
                ?.substring("Status: ".length) ?: ""
            val hasLastError = lines.any { it.startsWith("Last error: ") }
            val verified = lines.any { it == "Verified: Yes" }
            // An old "Last error" on a verified tracker is just leftover
            // history from an earlier attempt - still green.
            return when {
                status.startsWith("Error") -> 2
                status.startsWith("Updating") -> 1
                status.startsWith("Failing") -> 5
                status.startsWith("Off") -> 6
                status.startsWith("Working") -> if (hasLastError && !verified) 4 else 0
                else -> 3
            }
        }

        fun colorOf(kind: Int): Int = when (kind) {
            0 -> green
            1 -> blue
            2, 6 -> red
            4, 5 -> orange
            else -> grey
        }

        val blocks = text.split("\n\n").drop(1).filter { it.isNotBlank() }.map { it.split("\n") }
        val kinds = blocks.map { kindOf(it) }

        val out = android.text.SpannableStringBuilder()

        fun add(str: String, color: Int?, bold: Boolean) {
            val start = out.length
            out.append(str)
            if (color != null) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(color),
                    start,
                    out.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (bold) {
                out.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    start,
                    out.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        add("Tracker Status\n", null, false)

        val labels = listOf(0 to "working", 1 to "updating", 4 to "warning", 5 to "failing", 2 to "error", 6 to "off", 3 to "not contacted")
        var first = true
        for ((kind, label) in labels) {
            val n = kinds.count { it == kind }
            if (n == 0) continue
            if (!first) add("   ", null, false)
            first = false
            add("\u25CF", colorOf(kind), false)
            add(" $n $label", colorOf(kind), true)
        }
        out.append("\n\n")

        for ((b, lines) in blocks.withIndex()) {
            val kind = kinds[b]
            val color = colorOf(kind)

            for ((l, line) in lines.withIndex()) {
                when {
                    line.startsWith("URL: ") -> {
                        add("\u25CF ", color, false)
                        add(line, null, true)
                    }
                    line.startsWith("Status: ") -> {
                        add("Status: ", null, false)
                        add(line.substring("Status: ".length), color, true)
                    }
                    (kind == 2 || kind == 4 || kind == 5 || kind == 6) &&
                        (line.startsWith("Message: ") || line.startsWith("Last error: ")) ->
                        add(line, color, false)
                    else -> add(line, null, false)
                }
                if (l < lines.size - 1) out.append("\n")
            }

            out.append("\n\n")
        }

        return out
    }

    // Shows the time lines (Elapsed / Time active / Seeding time / Time to
    // complete) in purple on the General and Statistics tabs. Display only;
    // the text itself is unchanged.
    // The picture in front of "Change Save Folder" (res/drawable-nodpi/ic_savefolder.png).
    private fun saveFolderPicture(button: Button) {
        val d = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_savefolder)
            ?: return
        TabIcons.applyPicture(button, d, 26, 8)
    }

    // The "Auto-refresh: Every 1 second" picture (res/drawable-nodpi/ic_autorefresh.png).
    private fun autoRefreshDrawable(sizeDp: Int = 30): android.graphics.drawable.Drawable? {
        val d = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_autorefresh)
            ?: return null
        val px = (sizeDp * resources.displayMetrics.density).toInt()
        d.setBounds(0, 0, px, px)
        return d
    }

    // Puts the picture in front of the "Auto-refresh: Every 1 second" line of
    // a text and draws that line in teal. Text without the line is unchanged.
    private fun withAutoRefreshIcon(text: CharSequence): android.text.SpannableStringBuilder {
        val out = if (text is android.text.SpannableStringBuilder) {
            text
        } else {
            android.text.SpannableStringBuilder(text)
        }
        val label = "Auto-refresh: Every 1 second"
        val idx = out.toString().lastIndexOf(label)
        if (idx < 0) return out
        val icon = autoRefreshDrawable() ?: return out

        out.setSpan(
            android.text.style.ForegroundColorSpan(Color.parseColor("#4FD1C5")),
            idx, idx + label.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        out.insert(idx, "\uFFFC ")
        out.setSpan(
            CenteredImageSpan(icon), idx, idx + 1,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return out
    }

    private fun mediumWeight(sb: android.text.SpannableStringBuilder, start: Int, end: Int) {
        if (android.os.Build.VERSION.SDK_INT >= 28 && end > start) {
            sb.setSpan(
                android.text.style.TypefaceSpan(
                    android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false)
                ),
                start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    // General tab section headings: Transfer (cyan), Time (purple, like the
    // time lines under it) and Information (amber).
    private fun colorSectionHeadings(text: CharSequence): CharSequence {
        val out = if (text is android.text.SpannableStringBuilder) {
            text
        } else {
            android.text.SpannableStringBuilder(text)
        }
        val plain = out.toString()
        // All three headings share one soft periwinkle colour, with a thin
        // line under each. (The purple time lines below are unchanged.)
        val headingColor = "#FFC107"
        val headings = mapOf(
            "Transfer" to headingColor,
            "Time" to headingColor,
            "Information" to headingColor
        )
        var lineStart = 0
        while (lineStart <= plain.length) {
            var lineEnd = plain.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = plain.length
            val color = headings[plain.substring(lineStart, lineEnd)]
            if (color != null && lineEnd > lineStart) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(Color.parseColor(color)),
                    lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                out.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                out.setSpan(
                    android.text.style.RelativeSizeSpan(1.2f),
                    lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                // Thin line along the bottom of the heading's line: pure
                // white, so it shows on every theme.
                val lineColor = Color.WHITE
                out.setSpan(
                    object : android.text.style.LineBackgroundSpan {
                        override fun drawBackground(
                            canvas: android.graphics.Canvas, paint: android.graphics.Paint,
                            left: Int, right: Int, top: Int, baseline: Int, bottom: Int,
                            text: CharSequence, start: Int, end: Int, lineNumber: Int
                        ) {
                            val old = paint.color
                            paint.color = lineColor
                            val t = resources.displayMetrics.density.coerceAtLeast(1f)
                            canvas.drawRect(left.toFloat(), bottom - t, right.toFloat(), bottom.toFloat(), paint)
                            paint.color = old
                        }
                    },
                    lineStart, minOf(lineEnd + 1, plain.length), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (lineEnd >= plain.length) break
            lineStart = lineEnd + 1
        }
        return out
    }

    private fun highlightTimeLines(text: CharSequence): CharSequence {
        val labels = listOf("Elapsed: ", "Time active: ", "Seeding time: ", "Time to complete: ")
        val out = if (text is android.text.SpannableStringBuilder) {
            text
        } else {
            android.text.SpannableStringBuilder(text)
        }

        val color = Color.parseColor("#B794F6")
        var lineStart = 0
        var inTrackerHosts = false
        val plain = out.toString()

        while (lineStart <= plain.length) {
            var lineEnd = plain.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = plain.length

            val line = plain.substring(lineStart, lineEnd)

            if (line.startsWith("Status: Missing files")) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(Color.parseColor("#FF5252")),
                    lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            } else if (line.startsWith("Files were deleted or moved.")) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(Color.parseColor("#FFC107")),
                    lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            if (labels.any { line.startsWith(it) }) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(color),
                    lineStart,
                    lineEnd,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            // General tab tracker lines: teal labels, the white text a bit
            // bolder (medium weight; plain white on phones older than Android 9).
            val trackerLabel = when {
                line.startsWith("Tracker host: ") -> "Tracker host: "
                line.startsWith("Tracker URL: ") -> "Tracker URL: "
                else -> null
            }
            if (trackerLabel != null) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(Color.parseColor("#4FD1C5")),
                    lineStart, lineStart + trackerLabel.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                mediumWeight(out, lineStart, lineEnd)
                inTrackerHosts = false
            } else if (line.startsWith("All tracker hosts:")) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(Color.parseColor("#4FD1C5")),
                    lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                out.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                inTrackerHosts = true
            } else if (inTrackerHosts && line.startsWith("\u2022 ")) {
                mediumWeight(out, lineStart, lineEnd)
            } else {
                inTrackerHosts = false
            }

            // Status colours for the network lines in Statistics.
            val netColor: String? = when {
                line.startsWith("Listening port: ") ->
                    if (line.contains("(not forwarded)")) "#FFD54F" else "#4CD964"
                line.startsWith("Incoming connections: ") -> {
                    val n = line.removePrefix("Incoming connections: ")
                        .substringBefore(" ").toIntOrNull() ?: 0
                    if (n > 0) "#4CD964" else "#9AA3B2"
                }
                line.startsWith("Reachable: Yes") -> "#4CD964"
                line.startsWith("Reachable: Probably") -> "#FFD54F"
                line.startsWith("Reachable: No") -> "#FF5252"
                line.startsWith("Reachable: Unknown") -> "#9AA3B2"
                else -> null
            }
            if (netColor != null) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(Color.parseColor(netColor)),
                    lineStart,
                    lineEnd,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            lineStart = lineEnd + 1
        }

        return withAutoRefreshIcon(out)
    }

    // Colours the Swarm Health text: the "Health:" word and the bar follow
    // the health level (red / orange / lime / green); the empty part of the
    // bar is dim grey. Anything unexpected is returned unchanged.
    private fun colorSwarmHealth(text: String): CharSequence {
        val level = Regex("Health: (Critical|Weak|Healthy|Excellent)").find(text)?.groupValues?.get(1)
            ?: return text

        val levelColor = Color.parseColor(
            when (level) {
                "Critical" -> "#FF5252"
                "Weak" -> "#FFA726"
                "Healthy" -> "#C0CA33"
                else -> "#4CD964"
            }
        )
        val emptyColor = Color.parseColor("#3A4150")

        val out = android.text.SpannableStringBuilder(text)

        val healthMatch = Regex("Health: $level").find(text)
        if (healthMatch != null) {
            out.setSpan(
                android.text.style.ForegroundColorSpan(levelColor),
                healthMatch.range.first + "Health: ".length,
                healthMatch.range.last + 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        val graphMatch = Regex("[\\u2588\\u2591]{6,}").find(text)
        if (graphMatch != null) {
            for (i in graphMatch.range) {
                out.setSpan(
                    android.text.style.ForegroundColorSpan(
                        if (text[i] == '\u2588') levelColor else emptyColor
                    ),
                    i,
                    i + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        return out
    }

    private fun formatSize(bytes: Long): String {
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

    // A time taken, in the unit that fits: 850 ms, 1.1 s, 1 min 5 s,
    // 1 h 2 min, 1 d 3 h.
    private fun formatMs(ms: Long): String {
        if (ms < 1000) return "$ms ms"
        val tenths = (ms + 50) / 100
        if (tenths < 600) {
            return (tenths / 10).toString() + "." + (tenths % 10) + " s"
        }
        val secs = (ms + 500) / 1000
        val mins = secs / 60
        val hrs = mins / 60
        val days = hrs / 24
        return when {
            days > 0 -> if (hrs % 24 == 0L) "$days d" else "$days d ${hrs % 24} h"
            hrs > 0 -> if (mins % 60 == 0L) "$hrs h" else "$hrs h ${mins % 60} min"
            secs % 60 == 0L -> "$mins min"
            else -> "$mins min ${secs % 60} s"
        }
    }

    // Same day/hour/minute rollover as the native formatEta() used for the
    // torrent-level ETA (torrentor.cpp), kept in Kotlin because this one
    // only ever gets a Kotlin-side estimate (see estimateFileEtaAndSpeed
    // below) - there is nothing to ask libtorrent for here.
    private fun formatEtaSeconds(seconds: Long): String {
        if (seconds <= 0) return "--"

        val mins = seconds / 60
        val hrs = mins / 60
        val days = hrs / 24

        return when {
            days > 0 -> "${days}d ${hrs % 24}h"
            hrs > 0 -> "${hrs}h ${mins % 60}m"
            else -> "${mins}m"
        }
    }

    // Feature: per-file download speed + ETA (see filesPrevProgressSnapshot
    // above for why both are estimated here rather than read from
    // libtorrent - it has no per-file rate at all, upload or download,
    // only one combined rate for the whole torrent). Call this once per
    // file per refresh tick - it both returns the estimate and updates the
    // snapshot used for the next call, so it must not be called more than
    // once per tick for the same index or the rate will be thrown off.
    private data class FileEtaEstimate(val etaText: String, val speedText: String)

    private fun estimateFileEtaAndSpeed(
        index: Int,
        downloadedBytes: Long,
        remainingBytes: Long
    ): FileEtaEstimate {
        val now = System.currentTimeMillis()
        val previous = filesPrevProgressSnapshot[index]
        filesPrevProgressSnapshot[index] = Pair(downloadedBytes, now)

        if (previous == null) {
            // First tick seen for this file - no rate to measure yet.
            return FileEtaEstimate("--", "${formatSize(0)}/s")
        }

        val (prevBytes, prevTime) = previous
        val deltaBytes = downloadedBytes - prevBytes
        val deltaSeconds = (now - prevTime) / 1000.0

        // Not actively downloading right now (paused, stalled, or no
        // peers for this file specifically) - 0 B/s and "--" rather than
        // a stale or divide-by-zero number.
        val bytesPerSecond = if (deltaBytes > 0 && deltaSeconds > 0.0) {
            deltaBytes / deltaSeconds
        } else {
            0.0
        }

        val speedText = "${formatSize(bytesPerSecond.toLong())}/s"

        val etaText = if (remainingBytes <= 0 || bytesPerSecond <= 0.0) {
            "--"
        } else {
            formatEtaSeconds((remainingBytes / bytesPerSecond).toLong())
        }

        return FileEtaEstimate(etaText, speedText)
    }

    private fun saveMagnetOnly(magnet: String) {
        val intent = Intent(this, TorrentService::class.java)
        intent.putExtra("ACTION", "SAVE_MAGNET_ONLY")
        intent.putExtra("MAGNET", magnet)
        startTorrentService(intent)
    }

    // ------------------------------------------------- Feature 5: Custom Save Folder
    private fun showSaveFolderScreen() {
        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Save Folder"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        fun infoText(): String =
            "New torrents are saved here by default, unless you pick a " +
                    "different folder for that one torrent when you add it " +
                    "(or change it later from its Details screen).\n\n" +
                    "Current default folder:\n${getGlobalSaveFolder()}"

        val info = TextView(this).apply {
            text = infoText()
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(0, 0, 0, 16)
        }

        val changeButton = Button(this).apply {
            text = "Change Default Folder"
            setOnClickListener {
                showFolderPickerDialog(getGlobalSaveFolder()) { newPath ->
                    setGlobalSaveFolder(newPath)

                    Toast.makeText(
                        this@MainActivity,
                        "Default save folder updated. This only affects new torrents.",
                        Toast.LENGTH_LONG
                    ).show()

                    info.text = infoText()
                }
            }
        }

        val openDestButton = Button(this).apply {
            text = "Open destination folder"
            setOnClickListener { openDownloadFolder(getGlobalSaveFolder()) }
        }

        val chooseManagerButton = Button(this).apply {
            text = "Choose file manager"
            setOnClickListener {
                showFileManagerPicker(getGlobalSaveFolder(), true)
            }
        }

        val newFolderButton = Button(this).apply {
            text = "Create Folder Here"
            setOnClickListener {
                showCreateFolderDialog(File(getGlobalSaveFolder())) {
                    info.text = infoText()
                }
            }
        }

        val back = Button(this).apply {
            text = "Back"
            setOnClickListener { showMainScreen() }
        }

        root.addView(title)
        root.addView(info)
        root.addView(changeButton)
        root.addView(openDestButton)
        root.addView(chooseManagerButton)
        root.addView(newFolderButton)
        root.addView(back)

        val scroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(scroll)
    }

    // Opens the details screen of the torrent with this info-hash (used
    // when a notification is tapped). Does nothing if it is not (yet) in
    // the live session.
    private fun openTorrentDetailsByHash(hash: String) {
        val target = normalizeHashForKey(hash)
        if (target.isBlank()) return

        val status = try {
            TorrentNative.getDetailedStatus()
        } catch (_: Throwable) {
            ""
        }

        val count = status.lines().count { it.isNotBlank() }

        for (i in 1..count) {
            val h = try {
                TorrentNative.getTorrentHash(i)
            } catch (_: Throwable) {
                ""
            }

            if (normalizeHashForKey(h) == target) {
                showTorrentDetails(i)
                return
            }
        }
    }

    // Notification Settings: which alerts to show, per-torrent progress
    // notifications, update frequency, sound/silent, per-torrent off switch.
    // Move to Top / Up / Down / To Bottom for the selected torrents.
    private fun moveSelectedInQueue(dir: String) {
        if (selectedTorrents.isEmpty()) {
            Toast.makeText(this, "No torrents selected", Toast.LENGTH_SHORT).show()
            return
        }

        val status = try {
            TorrentNative.getDetailedStatus()
        } catch (_: Throwable) {
            ""
        }

        if (status.isBlank() || status == "No torrents" || status == "Engine not ready") {
            return
        }

        val count = status.lines().count { it.isNotBlank() }

        val all = (1..count).map { getSafeTorrentHashForAction(it) }
        val selected = selectedTorrents.map { getSafeTorrentHashForAction(it) }.toSet()
        val visible = getVisibleTorrentIndexes().map { getSafeTorrentHashForAction(it) }.toSet()

        val changed = TorrentQueue.move(this, dir, all, selected, visible)

        if (sortMode != TorrentQueue.SORT_MODE) {
            sortMode = TorrentQueue.SORT_MODE
            torrentListViewPrefs().edit().putString("sort", sortMode).apply()
            Toast.makeText(this, "Sort set to Queue Order", Toast.LENGTH_SHORT).show()
            showMainScreen()
            return
        }

        if (!changed) {
            Toast.makeText(this, "Already there", Toast.LENGTH_SHORT).show()
        }

        updateTorrentList()
    }

    private fun setBackupStatus(text: String) {
        runOnUiThread { backupStatusView?.text = text }
    }

    private fun showBackupRestoreScreen() {
        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopRssUiRefresh()
        stopLogUiRefresh()

        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        root.addView(TextView(this).apply {
            text = "Backup & Restore"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        })

        root.addView(TextView(this).apply {
            text = "A backup is one .zip file with your torrent list, per-torrent " +
                "settings (file selection, speed limits, save folders, paused state), " +
                "all app settings (connection, notifications, search providers, RSS, " +
                "Web UI) and libtorrent progress data so torrents continue without a " +
                "full recheck.\n\nDownloaded files themselves are not included."
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, 16)
        })

        val status = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(255, 200, 120))
            setPadding(0, 12, 0, 12)
        }
        backupStatusView = status

        root.addView(Button(this).apply {
            text = "Create Backup"
            TabIcons.apply(this, "save", 18, 6)
            setOnClickListener {
                val stamp = java.text.SimpleDateFormat(
                    "yyyyMMdd-HHmmss", java.util.Locale.US
                ).format(java.util.Date())
                try {
                    createBackupLauncher.launch("TorrentOr-backup-$stamp.zip")
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "No file picker available", Toast.LENGTH_LONG).show()
                }
            }
        })

        root.addView(Button(this).apply {
            text = "Restore from Backup"
            TabIcons.apply(this, "folder", 18, 6)
            setOnClickListener {
                try {
                    openBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "No file picker available", Toast.LENGTH_LONG).show()
                }
            }
        })

        root.addView(status)

        root.addView(Button(this).apply {
            text = "Back"
            setOnClickListener {
                backupStatusView = null
                showMainScreen()
            }
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun appVersionLabel(): String {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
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

    private fun runBackupTo(uri: Uri) {
        setBackupStatus("Creating backup...")

        Thread {
            var tmp: File? = null
            try {
                // Make sure the newest progress is on disk first.
                try {
                    TorrentNative.saveResumeData(2500)
                } catch (_: Throwable) {
                }

                tmp = File(cacheDir, "backup_tmp.zip")
                tmp.outputStream().use { out ->
                    BackupManager.createBackup(this, out, appVersionLabel())
                }

                val out = contentResolver.openOutputStream(uri, "wt")
                    ?: throw java.io.IOException("Could not open the chosen file for writing")

                out.use { o ->
                    tmp.inputStream().use { it.copyTo(o) }
                    o.flush()
                }

                val kb = (tmp.length() + 1023) / 1024
                setBackupStatus("Backup saved ($kb KB).")
                runOnUiThread {
                    Toast.makeText(this, "Backup saved", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                setBackupStatus("Backup failed: ${e.message ?: e.javaClass.simpleName}")
                AppLog.warning("Backup failed: ${e.message}")
            } finally {
                try {
                    tmp?.delete()
                } catch (_: Exception) {
                }
            }
        }.start()
    }

    private fun previewAndRestore(uri: Uri) {
        setBackupStatus("Reading backup...")

        Thread {
            try {
                val preview = contentResolver.openInputStream(uri)?.use {
                    BackupManager.readPreview(this, it)
                } ?: throw BackupManager.BackupException("Could not open the chosen file.")

                runOnUiThread { showRestoreChoiceDialog(uri, preview) }
            } catch (e: BackupManager.BackupException) {
                setBackupStatus("Cannot restore: ${e.message}")
            } catch (e: Exception) {
                setBackupStatus("Cannot read the backup: ${e.message ?: e.javaClass.simpleName}")
            }
        }.start()
    }

    private fun showRestoreChoiceDialog(uri: Uri, p: BackupManager.Preview) {
        setBackupStatus("")

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }

        box.addView(TextView(this).apply {
            text = "Created: ${BackupManager.formatDate(p.createdAt)}\n" +
                "App version: ${p.appVersion}\n" +
                "Torrents: ${p.torrentCount}\n" +
                "Progress data: ${p.resumeCount} torrent(s)\n" +
                "Settings groups: ${p.settingsFileCount}"
            textSize = 14f
        })

        val group = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, 16, 0, 0)
        }
        val mergeRadio = RadioButton(this).apply {
            id = android.view.View.generateViewId()
            text = "Merge - add missing torrents and settings, keep what is here"
        }
        val replaceRadio = RadioButton(this).apply {
            id = android.view.View.generateViewId()
            text = "Replace - make this device match the backup"
        }
        group.addView(mergeRadio)
        group.addView(replaceRadio)
        mergeRadio.isChecked = true
        box.addView(group)

        IconDialogBuilder(this)
            .setTitle("Restore backup")
            .setView(box)
            .setPositiveButton("Restore") { _, _ ->
                if (replaceRadio.isChecked) {
                    IconDialogBuilder(this)
                        .setTitle("Replace everything?")
                        .setMessage(
                            "All torrents currently in TorrentOr will be removed from " +
                                "the app (their downloaded files stay on disk) and " +
                                "settings will be overwritten by the backup."
                        )
                        .setPositiveButton("Replace") { _, _ -> runRestore(uri, true) }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    runRestore(uri, false)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runRestore(uri: Uri, replace: Boolean) {
        setBackupStatus("Restoring...")

        Thread {
            try {
                val result = contentResolver.openInputStream(uri)?.use {
                    BackupManager.restore(this, it, replace)
                } ?: throw BackupManager.BackupException("Could not open the chosen file.")

                runOnUiThread {
                    try {
                        startTorrentService(
                            Intent(this, TorrentService::class.java).apply {
                                putExtra("ACTION", "RESTORE_RELOAD")
                                putExtra("REPLACE", replace)
                            }
                        )
                    } catch (e: Exception) {
                        AppLog.warning("Restore: could not reach the service: ${e.message}")
                    }

                    val msg = StringBuilder()
                    msg.append(if (replace) "Mode: Replace\n" else "Mode: Merge\n")
                    msg.append("Torrents in backup: ${result.torrentsInBackup}\n")
                    msg.append("Added: ${result.torrentsAdded}\n")
                    if (!replace) msg.append("Already present: ${result.torrentsAlreadyPresent}\n")
                    if (result.torrentsSkipped > 0) {
                        msg.append("Skipped (.torrent file missing): ${result.torrentsSkipped}\n")
                    }
                    msg.append("Progress data restored: ${result.resumeFiles}\n")
                    msg.append("Settings groups: ${result.settingsFiles}")

                    IconDialogBuilder(this)
                        .setTitle("Restore complete")
                        .setMessage(msg.toString())
                        .setPositiveButton("OK", null)
                        .show()

                    // Stay on the Backup & Restore screen.
                    backupStatusView?.text =
                        "Restore complete (" + (if (replace) "Replace" else "Merge") + "): " +
                            result.torrentsAdded + " torrent(s) added."
                }
            } catch (e: BackupManager.BackupException) {
                setBackupStatus("Restore failed: ${e.message}")
            } catch (e: Exception) {
                setBackupStatus("Restore failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }.start()
    }

    private fun showNotificationSettingsScreen() {
        stopNetworkFeaturesAutoRefresh()
        stopStorageAutoRefresh()
        stopGlobalStatsAutoRefresh()
        stopRssUiRefresh()
        stopLogUiRefresh()

        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null
        currentDetailsFileListLayout = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        fun heading(text: String) = TextView(this).apply {
            this.text = text
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 6)
        }

        fun note(text: String) = TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, 6)
        }

        fun check(
            text: String,
            initial: Boolean,
            icon: String? = null,
            onChange: (Boolean) -> Unit
        ) = CheckBox(this).apply {
            this.text = text
            if (icon != null) {
                // The icon sits between the box and the label.
                val d = TabIcons.inlineDrawable(this, icon, 22)
                if (d != null) {
                    val sb = android.text.SpannableStringBuilder("\uFFFC  ")
                    sb.setSpan(
                        CenteredImageSpan(d), 0, 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sb.append(text)
                    this.text = sb
                }
            }
            setTextColor(Color.WHITE)
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }

        root.addView(TextView(this).apply {
            text = "Notification Settings"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        })

        root.addView(note(
            "The ongoing \"TorrentOr is running\" notification is not affected by anything here."
        ))

        val permissionNote = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(255, 170, 120))
            setPadding(0, 4, 0, 4)
        }

        val systemSettingsButton = Button(this).apply {
            text = "Open Android notification settings"
            setOnClickListener {
                try {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                    )
                } catch (_: Throwable) {
                }
            }
        }

        val blocked = !androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()

        if (blocked) {
            permissionNote.text = "Notifications are currently blocked for TorrentOr in Android settings, so none of these will show."
            root.addView(permissionNote)
        }

        TabIcons.apply(systemSettingsButton, "bell", 18, 6)
        root.addView(systemSettingsButton)

        root.addView(heading("Notification types"))

        for (type in NotificationSettings.EVENT_TYPES) {
            val typeIcon = when {
                type.label.startsWith("Download started") -> "download"
                type.label.startsWith("Download completed") -> "check"
                type.label.startsWith("Download failed") -> "selectnone"
                type.label.startsWith("Torrent paused") -> "pause"
                type.label.startsWith("Torrent resumed") -> "play"
                type.label.startsWith("Seeding started") -> "upload"
                type.label.startsWith("Low storage") -> "lowstorage"
                type.label.contains("error", ignoreCase = true) -> "trackers"
                else -> null
            }
            root.addView(check(type.label, NotificationSettings.isTypeEnabled(this, type.id), typeIcon) {
                NotificationSettings.setTypeEnabled(this, type.id, it)
            })
        }

        root.addView(heading("Progress notifications"))
        root.addView(note(
            "One live notification per downloading torrent with progress, speeds, " +
                    "size, ETA and Pause/Resume, Stop and Open buttons. Stop pauses the " +
                    "torrent and hides its notification until it runs again."
        ))

        root.addView(check(
            "Show a progress notification for each torrent",
            NotificationSettings.progressEnabled(this),
            "statistics"
        ) { NotificationSettings.setProgressEnabled(this, it) })

        val intervalButton = Button(this).apply {
            text = "Update every ${NotificationSettings.intervalSeconds(this@MainActivity)} s"
            setOnClickListener {
                val options = NotificationSettings.INTERVAL_CHOICES_SECONDS
                    .map { "$it seconds" }.toTypedArray()

                showChoiceDialog("Progress update frequency", "Notifications", options.map { Choice(it, null, "clock") }) { which ->
                    val sec = NotificationSettings.INTERVAL_CHOICES_SECONDS[which]
                    NotificationSettings.setIntervalSeconds(this@MainActivity, sec)
                    text = "Update every $sec s"
                }
            }
        }

        TabIcons.apply(intervalButton, "clock", 18, 6)
        root.addView(intervalButton)

        root.addView(heading("Sound"))

        root.addView(check("Play sound for alerts", NotificationSettings.soundEnabled(this), "sound") {
            NotificationSettings.setSoundEnabled(this, it)
        })
        root.addView(check(
            "Silent mode (no sound or vibration for any alert)",
            NotificationSettings.silentMode(this),
            "mute"
        ) { NotificationSettings.setSilentMode(this, it) })
        root.addView(note("Progress notifications are always silent."))

        root.addView(heading("Per torrent"))

        val perTorrentButton = Button(this).apply {
            text = "Choose torrents to notify about"
            setOnClickListener {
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

                val names = mutableListOf<String>()
                val hashes = mutableListOf<String>()

                for (i in lines.indices) {
                    val h = try {
                        TorrentNative.getTorrentHash(i + 1)
                    } catch (_: Throwable) {
                        ""
                    }

                    if (normalizeHashForKey(h).isBlank() || h.startsWith("ERROR") ||
                        h == "Hash not ready" || h == "Invalid torrent"
                    ) continue

                    names.add(extractTorrentName(lines[i], i + 1))
                    hashes.add(h)
                }

                if (names.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No torrents yet", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val checked = BooleanArray(names.size) {
                    !NotificationSettings.isTorrentDisabled(this@MainActivity, hashes[it])
                }

                // Each name gets the magnet icon in front of it.
                val probe = TextView(this@MainActivity)
                val iconNames: Array<CharSequence> = Array(names.size) { idx ->
                    val d = TabIcons.inlineDrawable(probe, "magnet", 22)
                    if (d == null) {
                        names[idx]
                    } else {
                        val sb = android.text.SpannableStringBuilder("\uFFFC  ")
                        sb.setSpan(
                            CenteredImageSpan(d), 0, 1,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        sb.append(names[idx])
                        sb
                    }
                }

                IconDialogBuilder(this@MainActivity)
                    .setTitle("Notify about (unchecked = off)")
                    .setMultiChoiceItems(iconNames, checked) { _, which, isChecked ->
                        NotificationSettings.setTorrentDisabled(
                            this@MainActivity, hashes[which], !isChecked
                        )
                    }
                    .setPositiveButton("Done", null)
                    .show()
            }
        }

        TabIcons.apply(perTorrentButton, "select", 18, 6)
        root.addView(perTorrentButton)
        root.addView(note("Unchecked torrents get no progress or alert notifications at all."))

        root.addView(Button(this).apply {
            text = "Back"
            setOnClickListener { showMainScreen() }
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showStorageSpaceScreen() {
        currentDetailsTab = ""
        currentDetailsTorrentIndex = -1
        currentDetailsContentText = null

        stopNetworkFeaturesAutoRefresh()
        stopGlobalStatsAutoRefresh()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(bgColor())
        }

        val title = TextView(this).apply {
            text = "Storage Space"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        }

        val info = TextView(this).apply {
            text = buildStorageSpaceText()
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 16)
        }

        startStorageAutoRefresh(info)

        val refresh = Button(this).apply {
            text = "Refresh"
            setOnClickListener {
                info.text = buildStorageSpaceText()
            }
        }

        val thresholdLabel = TextView(this).apply {
            text = "Low Space Warning Threshold (MB)"
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 4)
        }

        val thresholdInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(getLowSpaceThresholdMb().toString())
        }

        val applyThresholdButton = Button(this).apply {
            text = "Apply Threshold"
            setOnClickListener {
                val mb = thresholdInput.text.toString().toIntOrNull()

                if (mb == null || mb <= 0) {
                    Toast.makeText(
                        this@MainActivity,
                        "Enter a threshold greater than 0",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                storageSettingsPrefs().edit()
                    .putInt("low_space_threshold_mb", mb)
                    .putLong("low_space_saved_at", System.currentTimeMillis())
                    .apply()

                Toast.makeText(
                    this@MainActivity,
                    "Low space threshold set to $mb MB",
                    Toast.LENGTH_SHORT
                ).show()

                info.text = buildStorageSpaceText()
            }
        }

        val back = Button(this).apply {
            text = "Back"
            setOnClickListener {
                stopStorageAutoRefresh()
                showMainScreen()
            }
        }

        root.addView(title)
        root.addView(info)
        root.addView(refresh)
        root.addView(thresholdLabel)
        root.addView(thresholdInput)
        root.addView(applyThresholdButton)
        root.addView(back)

        val scroll = ScrollView(this).apply {
            addView(root)
        }

        setContentView(scroll)
    }

    // Feature: the Free Space figure (and the warning line below it) turns
    // red the moment free space reaches the configured Low Space Warning
    // Threshold, instead of only the plain-text "⚠ LOW SPACE WARNING" line
    // that was already there - a value that's impossible to miss at a
    // glance rather than one more line of text to read. Returns a
    // SpannableStringBuilder instead of a plain String so the red can be
    // applied to just that figure; TextView.text accepts either.
    private fun buildStorageSpaceText(): android.text.SpannableStringBuilder {
        // Feature 5: individual torrents can now live in different custom
        // folders (see the Save Folder screen and the per-torrent picker on
        // each add screen) - this still monitors the global default
        // folder's volume, a reasonable approximation since custom folders
        // usually end up on the same storage partition.
        val monitoredPath = getGlobalSaveFolder()
        val builder = android.text.SpannableStringBuilder()

        try {
            val stat = StatFs(monitoredPath)

            val total = stat.totalBytes
            val free = stat.availableBytes
            val used = total - free
            val usedPercent = if (total > 0L) {
                (used.toDouble() / total.toDouble()) * 100.0
            } else {
                0.0
            }

            val thresholdMb = getLowSpaceThresholdMb()
            val isLow = free < getLowSpaceThresholdBytes()

            builder.append("Save Path:\n$monitoredPath\n\n")
            builder.append("Free Space: ")
            appendStorageSpan(builder, formatSize(free), isLow)
            builder.append("\n")
            builder.append("Used Space: ${formatSize(used)}\n")
            builder.append("Total Space: ${formatSize(total)}\n")
            builder.append("Used: ${String.format("%.1f", usedPercent)}%\n")
            builder.append("Low Space Warning Threshold: $thresholdMb MB")

            if (isLow) {
                builder.append("\n")
                appendStorageSpan(
                    builder,
                    "⚠ LOW SPACE WARNING - free space is below the " +
                            "$thresholdMb MB threshold",
                    true
                )
            }

            builder.append("\n\nAuto-refresh: Every 1 second")
        } catch (e: Throwable) {
            builder.clear()
            builder.append("Could not read storage space\n\n$monitoredPath")
        }

        return withAutoRefreshIcon(builder)
    }

    private fun appendStorageSpan(
        builder: android.text.SpannableStringBuilder,
        text: String,
        red: Boolean
    ) {
        val start = builder.length
        builder.append(text)

        if (red) {
            builder.setSpan(
                android.text.style.ForegroundColorSpan(Color.parseColor("#FF5252")),
                start,
                builder.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun startStorageAutoRefresh(info: TextView) {
        stopStorageAutoRefresh()

        isStorageScreenActive = true

        val runnable = object : Runnable {
            override fun run() {
                if (!isStorageScreenActive) {
                    return
                }

                try {
                    info.text = buildStorageSpaceText()
                } catch (_: Throwable) {
                    // Keep screen alive even if storage temporarily cannot be read.
                }

                handler.postDelayed(this, 1000L)
            }
        }

        storageRefreshRunnable = runnable
        handler.postDelayed(runnable, 1000L)
    }

    private fun stopStorageAutoRefresh() {
        isStorageScreenActive = false

        storageRefreshRunnable?.let { runnable ->
            handler.removeCallbacks(runnable)
        }

        storageRefreshRunnable = null
    }


    // Share the magnet links of the selected torrents through the share
    // sheet, one link per line. Torrents without a magnet link yet (metadata
    // not loaded) are skipped and counted in a short note.
    private fun openSelectedDestinationFolder() {
        if (selectedTorrents.size != 1) {
            Toast.makeText(
                this,
                "Select exactly one torrent to open its folder",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val hash = getSafeTorrentHashForAction(selectedTorrents.first())
        openDownloadFolder(getSavedSaveFolderForHash(hash) ?: getGlobalSaveFolder())
    }

    private fun shareSelectedMagnets() {
        if (selectedTorrents.isEmpty()) {
            Toast.makeText(this, "No torrents selected", Toast.LENGTH_SHORT).show()
            return
        }

        val magnets = mutableListOf<String>()
        var skipped = 0

        for (index in selectedTorrents.sorted()) {
            val magnet = try {
                TorrentNative.getTorrentMagnet(index)
            } catch (_: Throwable) {
                ""
            }

            if (magnet.startsWith("magnet:")) {
                magnets.add(magnet)
            } else {
                skipped++
            }
        }

        if (magnets.isEmpty()) {
            Toast.makeText(this, "No magnet links ready yet", Toast.LENGTH_SHORT).show()
            return
        }

        if (skipped > 0) {
            Toast.makeText(
                this,
                "${magnets.size} of ${magnets.size + skipped} shared, $skipped not ready",
                Toast.LENGTH_SHORT
            ).show()
        }

        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, magnets.joinToString("\n"))
        }

        try {
            startActivity(Intent.createChooser(send, "Share magnet link"))
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not open the share menu", Toast.LENGTH_SHORT).show()
        }
    }

    // Torrents and direct downloads are both ticked: one message with every
    // magnet link and every download link.
    private fun shareAllSelectedLinks(directLinks: List<String>) {
        val links = mutableListOf<String>()
        var skipped = 0
        for (index in selectedTorrents.sorted()) {
            val magnet = try { TorrentNative.getTorrentMagnet(index) } catch (_: Throwable) { "" }
            if (magnet.startsWith("magnet:")) links.add(magnet) else skipped++
        }
        links.addAll(directLinks)
        val list = links.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (list.isEmpty()) {
            Toast.makeText(this, "No links ready yet", Toast.LENGTH_SHORT).show()
            return
        }
        if (skipped > 0) {
            Toast.makeText(this, "${list.size} shared, $skipped not ready", Toast.LENGTH_SHORT).show()
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, list.joinToString("\n"))
        }
        try {
            startActivity(Intent.createChooser(send, "Share links"))
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not open the share menu", Toast.LENGTH_SHORT).show()
        }
    }

    // A dark popup menu whose rows each have a coloured icon (the stock
    // PopupMenu cannot show icons). A row with enabled = false is dimmed and
    // does nothing.
    private class IconMenuItem(
        val label: String,
        val icon: String?,
        val enabled: Boolean,
        val sub: List<IconMenuItem>? = null,
        val action: () -> Unit
    )

    private fun showIconMenu(
        anchor: android.view.View,
        items: List<IconMenuItem>,
        parent: android.widget.PopupWindow? = null
    ) {
        val d = resources.displayMetrics.density

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(28, 30, 38))
                cornerRadius = 14f * d
            }
            setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
        }

        val popup = android.widget.PopupWindow(
            card,
            (250 * d).toInt(),
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true
        )
        popup.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        popup.elevation = 16f * d
        popup.animationStyle = 0

        for (item in items) {
            val row = TextView(this).apply {
                text = item.label
                textSize = 17f
                setTextColor(if (item.enabled) Color.WHITE else Color.parseColor("#6B7280"))
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((20 * d).toInt(), (13 * d).toInt(), (20 * d).toInt(), (13 * d).toInt())
                alpha = 1f

                if (item.enabled) {
                    // This menu is always dark, so the press colour is a light wash.
                    background = withPressFeedback(null, 10f * d, true)
                    val rowRef = this
                    var tapped = false
                    setOnClickListener {
                        val sub = item.sub
                        if (sub != null) {
                            // Second small menu right under this one.
                            showIconMenu(rowRef, sub, popup)
                        } else if (!tapped) {
                            tapped = true
                            // Show the chosen row in the press colour for a
                            // moment before the menu closes, so a quick tap
                            // is still seen.
                            rowRef.background = android.graphics.drawable.GradientDrawable().apply {
                                setColor(Color.argb(110, 255, 255, 255))
                                cornerRadius = 10f * d
                            }
                            rowRef.postDelayed({
                                popup.dismiss()
                                parent?.dismiss()
                                item.action()
                            }, 170)
                        }
                    }
                }
            }

            val icon = item.icon
            if (icon != null) {
                // Not the light-blue-theme black version: this menu is dark.
                TabIcons.apply(row, icon, 22, 14, true, false)
            }
            if (item.sub != null) {
                // Little arrow at the right edge: this item opens another menu.
                val cd = row.compoundDrawablesRelative
                row.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    cd[0], null, ChevronDrawable((18 * d).toInt(), Color.parseColor("#9AA0AA")), null
                )
            }

            card.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        // Where to put the menu so every row is on screen. A popup window
        // does not scroll or move by itself, so a menu opened low on the
        // screen used to run off the bottom and hide its last rows.
        val margin = (8 * d).toInt()
        val frame = android.graphics.Rect()
        anchor.getWindowVisibleDisplayFrame(frame)

        val popupWidth = (250 * d).toInt()
        card.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(popupWidth, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
        )
        val menuHeight = card.measuredHeight

        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val anchorTop = loc[1]
        val anchorBottom = loc[1] + anchor.height
        val availableHeight = frame.height() - 2 * margin

        var x = loc[0] + anchor.width - popupWidth
        if (x < margin) x = margin

        if (menuHeight > availableHeight) {
            // Taller than the screen: the menu scrolls inside its own window.
            popup.contentView = ScrollView(this).apply { addView(card) }
            popup.height = availableHeight
            popup.showAtLocation(
                anchor.rootView,
                android.view.Gravity.TOP or android.view.Gravity.START,
                x,
                frame.top + margin
            )
        } else if (anchorBottom + menuHeight <= frame.bottom - margin) {
            // Fits under the anchor, as before.
            popup.showAsDropDown(anchor, 0, 0, android.view.Gravity.END)
        } else if (anchorTop - menuHeight >= frame.top + margin) {
            // No room below: open it above the anchor.
            popup.showAtLocation(
                anchor.rootView,
                android.view.Gravity.TOP or android.view.Gravity.START,
                x,
                anchorTop - menuHeight
            )
        } else {
            // No room either way: sit at the bottom of the screen.
            popup.showAtLocation(
                anchor.rootView,
                android.view.Gravity.TOP or android.view.Gravity.START,
                x,
                frame.bottom - margin - menuHeight
            )
        }
    }

    // ---- Three-dot menu on the main screen header + Shutdown ----

    // Opens Android's battery setting for TorrentOr so it can keep running at full
    // speed with the screen off. If the app is not yet exempt, shows the system
    // "Allow always running in the background?" prompt; if it already is, opens the
    // app's own settings page (Battery lives there). Phone brands differ, so every
    // step falls back to the next one.
    private fun openBatterySettings() {
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                        ).setData(android.net.Uri.parse("package:$packageName"))
                    )
                    return
                } catch (_: Throwable) {
                }
            }
            startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                ).setData(android.net.Uri.parse("package:$packageName"))
            )
            android.widget.Toast.makeText(
                this,
                "Open Battery and choose Unrestricted / Allow background activity",
                android.widget.Toast.LENGTH_LONG
            ).show()
        } catch (e: Throwable) {
            android.widget.Toast.makeText(
                this,
                "Could not open battery settings. Open Settings > Apps > TorrentOr > Battery.",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    // Keeps the strong pressed colour on screen for a moment after a quick tap
    // (the "activated" state), then runs the action.
    private fun litClick(v: android.view.View, delayMs: Long = 30L, action: () -> Unit) {
        v.setOnClickListener {
            if (v.isActivated) return@setOnClickListener
            v.isActivated = true
            v.postDelayed({
                action()
                v.isActivated = false
            }, delayMs)
        }
    }

    // Text colour list: dark while pressed / activated (on the bright press
    // fill), the given colour otherwise.
    private fun pressDarkText(normal: Int): android.content.res.ColorStateList {
        val dark = Color.parseColor("#00152E")
        return android.content.res.ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf(android.R.attr.state_activated),
                intArrayOf()
            ),
            intArrayOf(dark, dark, normal)
        )
    }

    private fun showMainOverflowMenu(anchor: android.view.View) {
        val d = resources.displayMetrics.density

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(0, 0, 0))
                cornerRadius = 20f * d
            }
            setPadding((8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
        }

        val popup = android.widget.PopupWindow(
            card,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true
        )
        popup.elevation = 16f * d
        popup.animationStyle = 0

        val shutdownRow = TextView(this).apply {
            text = "Shutdown"
            textSize = 22f
            setTextColor(pressDarkText(Color.WHITE))
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((22 * d).toInt(), (10 * d).toInt(), (26 * d).toInt(), (10 * d).toInt())
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor("#4FC3F7"))
                        setStroke((3 * d).toInt(), Color.WHITE)
                        cornerRadius = 13f * d
                    }
                )
                addState(
                    intArrayOf(android.R.attr.state_activated),
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor("#4FC3F7"))
                        setStroke((3 * d).toInt(), Color.WHITE)
                        cornerRadius = 13f * d
                    }
                )
                addState(
                    intArrayOf(),
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.rgb(13, 71, 161))
                        cornerRadius = 13f * d
                    }
                )
            }
            litClick(this) {
                popup.dismiss()
                confirmShutdown()
            }
        }
        TabIcons.apply(shutdownRow, "powerred", 54, 18, true)

        val rowParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(0, 0, 0, 0)
        }

        val updateRow = TextView(this).apply {
            text = "Check for updates"
            textSize = 22f
            setTextColor(pressDarkText(Color.WHITE))
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((22 * d).toInt(), (10 * d).toInt(), (26 * d).toInt(), (10 * d).toInt())
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor("#4FC3F7"))
                        setStroke((3 * d).toInt(), Color.WHITE)
                        cornerRadius = 13f * d
                    }
                )
                addState(
                    intArrayOf(android.R.attr.state_activated),
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.parseColor("#4FC3F7"))
                        setStroke((3 * d).toInt(), Color.WHITE)
                        cornerRadius = 13f * d
                    }
                )
                addState(
                    intArrayOf(),
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.rgb(13, 71, 161))
                        cornerRadius = 13f * d
                    }
                )
            }
            litClick(this) {
                popup.dismiss()
                UpdateChecker.check(this@MainActivity, true)
            }
        }
        TabIcons.apply(updateRow, "updatearrow", 54, 18, true)
        card.addView(
            updateRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, (6 * d).toInt()) }
        )
        card.addView(shutdownRow, rowParams)

        popup.showAsDropDown(anchor, (-28 * d).toInt(), 0, android.view.Gravity.END)
    }

    private fun confirmShutdown() {
        // Two big buttons, one under the other with a clear gap: Cancel on
        // top, Shut down at the bottom, so a stray tap is hard to make.
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(6), dp(22), dp(18))
            // Without this the padding clips the black line short of the edges.
            clipToPadding = false
            clipChildren = false
        }
        content.addView(TextView(this).apply {
            text = "Your torrents are saved first. Downloads, seeding and the Web UI stop " +
                    "until you open TorrentOr again."
            textSize = 17f
            setTextColor(Color.WHITE)
        })

        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Shut down TorrentOr?")
            .setView(content)
            .create()
        dialog.window?.setWindowAnimations(0)

        fun bigButton(label: String, icon: String, fill: Int, stroke: Int, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label.uppercase()
                textSize = 19f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                letterSpacing = 0.08f
                setTextColor(Color.WHITE)
                gravity = android.view.Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(dp(16), 0, dp(16), 0)
                // Strong colour change while pressed (bright red for the red
                // button, bright blue for the blue one).
                // Same bright press colour for every button (red ones too),
                // with dark text on it while pressed.
                val pressedFill = Color.parseColor("#4FC3F7")
                setTextColor(pressDarkText(Color.WHITE))
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(pressedFill)
                            setStroke(dp(3), Color.WHITE)
                            cornerRadius = dp(14).toFloat()
                        }
                    )
                    addState(
                        intArrayOf(android.R.attr.state_activated),
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(pressedFill)
                            setStroke(dp(3), Color.WHITE)
                            cornerRadius = dp(14).toFloat()
                        }
                    )
                    addState(
                        intArrayOf(),
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(fill)
                            setStroke(dp(2), stroke)
                            cornerRadius = dp(14).toFloat()
                        }
                    )
                }
                litClick(this) { onClick() }
                TabIcons.apply(this, icon, 38, 14)
            }

        val shutDownBtn = bigButton(
            "Shut down", "poweroff", Color.rgb(90, 29, 32), Color.rgb(255, 90, 95)
        ) {
            dialog.dismiss()
            shutdownApp()
        }
        val cancelBtn = bigButton(
            "Cancel", "selectnone", Color.rgb(13, 71, 161), Color.rgb(79, 209, 197)
        ) {
            dialog.dismiss()
        }

        // Cancel on top (where a quick tap lands first), Shut down below it
        // with a wide gap.
        content.addView(
            cancelBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(60)).apply {
                topMargin = dp(20)
            }
        )
        // A clear line between the two buttons.
        content.addView(
            android.view.View(this).apply { setBackgroundColor(Color.BLACK) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3)).apply {
                topMargin = dp(15)
                // Reach both edges of the box (the content has 22 dp padding).
                leftMargin = -dp(22)
                rightMargin = -dp(22)
            }
        )
        content.addView(
            shutDownBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(60)).apply {
                topMargin = dp(15)
            }
        )

        dialog.show()
    }

    // "Do you really want to clear the log?" - same big stacked look as the
    // Shut down box: Cancel on top, the black line, then Clear log below.
    private fun confirmClearLog(onConfirm: () -> Unit) {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(6), dp(22), dp(18))
            clipToPadding = false
            clipChildren = false
        }
        content.addView(TextView(this).apply {
            text = "Every line in the log will be deleted from this phone. This can't be undone."
            textSize = 17f
            setTextColor(Color.WHITE)
        })

        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Do you really want to clear the log?")
            .setView(content)
            .create()
        dialog.window?.setWindowAnimations(0)

        fun bigButton(label: String, icon: String, fill: Int, stroke: Int, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label.uppercase()
                textSize = 19f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                letterSpacing = 0.08f
                setTextColor(Color.WHITE)
                gravity = android.view.Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(dp(16), 0, dp(16), 0)
                // Strong colour change while pressed (bright red for the red
                // button, bright blue for the blue one).
                // Same bright press colour for every button (red ones too),
                // with dark text on it while pressed.
                val pressedFill = Color.parseColor("#4FC3F7")
                setTextColor(pressDarkText(Color.WHITE))
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(pressedFill)
                            setStroke(dp(3), Color.WHITE)
                            cornerRadius = dp(14).toFloat()
                        }
                    )
                    addState(
                        intArrayOf(android.R.attr.state_activated),
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(pressedFill)
                            setStroke(dp(3), Color.WHITE)
                            cornerRadius = dp(14).toFloat()
                        }
                    )
                    addState(
                        intArrayOf(),
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(fill)
                            setStroke(dp(2), stroke)
                            cornerRadius = dp(14).toFloat()
                        }
                    )
                }
                litClick(this) { onClick() }
                TabIcons.apply(this, icon, 38, 14)
            }

        val cancelBtn = bigButton(
            "Cancel", "selectnone", Color.rgb(13, 71, 161), Color.rgb(79, 209, 197)
        ) {
            dialog.dismiss()
        }
        val clearBtn = bigButton(
            "Clear log", "trashred", Color.rgb(90, 29, 32), Color.rgb(255, 90, 95)
        ) {
            dialog.dismiss()
            onConfirm()
        }

        content.addView(
            cancelBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(60)).apply {
                topMargin = dp(20)
            }
        )
        content.addView(
            android.view.View(this).apply { setBackgroundColor(Color.BLACK) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3)).apply {
                topMargin = dp(15)
                leftMargin = -dp(22)
                rightMargin = -dp(22)
            }
        )
        content.addView(
            clearBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(60)).apply {
                topMargin = dp(15)
            }
        )

        dialog.show()
    }

    // Saves every torrent's resume data, turns off the Web UI, stops the
    // service (which removes the notification) and ends the process so the
    // engine really stops. Everything is restored the next time the app opens.
    //
    // The app stays on screen behind a "Shutting down" box until everything
    // is saved, and the process is ended a split second after the window
    // closes. That way there is almost no moment where the app looks closed
    // but its process is still dying - opening the app again in that gap
    // used to start it inside the dying process, so it opened and closed.
    private fun shutdownApp() {
        AppLog.info("Shutdown requested from the main screen")

        try {
            android.app.AlertDialog.Builder(this)
                .setMessage("Shutting down TorrentOr...")
                .setCancelable(false)
                .show()
        } catch (_: Throwable) {
        }

        Thread {
            try {
                TorrentNative.saveResumeData(2500)
            } catch (_: Throwable) {
            }

            runOnUiThread {
                try {
                    WebUiServer.stop()
                } catch (_: Throwable) {
                }

                try {
                    stopService(Intent(this, TorrentService::class.java))
                } catch (_: Throwable) {
                }
            }

            // Let the system register the service stop (so it is not
            // restarted), then close the window and end the process at once.
            try {
                Thread.sleep(700)
            } catch (_: InterruptedException) {
            }

            runOnUiThread { finishAndRemoveTask() }

            try {
                Thread.sleep(150)
            } catch (_: InterruptedException) {
            }

            android.os.Process.killProcess(android.os.Process.myPid())
        }.start()
    }

    private fun startTorrentService(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}


// Marks a button that already has the Deep Blue look.
private class DeepBlueRipple(
    color: android.content.res.ColorStateList,
    content: android.graphics.drawable.Drawable
) : android.graphics.drawable.RippleDrawable(color, content, null)


// One thin bar for the General tab, drawn from the piece states
// ('2' have, '1' downloading now, '0' missing, 'x' skipped). Each pixel
// column covers a range of pieces: all there = blue, any downloading =
// green, some there = a lighter blue in proportion, none = dark track.
// Round buffering indicator for the Streaming screen: a ring that fills as
// the start of the file arrives, with the percentage in the middle.
private class StreamBufferRingView(
    context: android.content.Context,
    private val trackColor: Int,
    private val arcColor: Int
) : android.view.View(context) {

    private var percent = 0
    private val d = resources.displayMetrics.density
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val rect = android.graphics.RectF()

    fun setPercent(p: Int) {
        val clamped = p.coerceIn(0, 100)
        if (clamped != percent) {
            percent = clamped
            invalidate()
        }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val stroke = 10f * d
        val size = minOf(width, height).toFloat()
        val left = (width - size) / 2f + stroke / 2f
        val top = (height - size) / 2f + stroke / 2f
        rect.set(left, top, left + size - stroke, top + size - stroke)

        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.color = trackColor
        canvas.drawArc(rect, 0f, 360f, false, paint)

        paint.color = arcColor
        canvas.drawArc(rect, -90f, 360f * percent / 100f, false, paint)

        paint.style = android.graphics.Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textSize = 26f * d
        paint.isFakeBoldText = true
        paint.textAlign = android.graphics.Paint.Align.CENTER
        val y = height / 2f - (paint.ascent() + paint.descent()) / 2f
        canvas.drawText("$percent%", width / 2f, y, paint)
    }
}

// Piece map for the Streaming screen: grey = missing, green = downloaded,
// yellow = downloading now. One character per piece (2 = have,
// 1 = downloading, anything else = missing).
private class StreamPieceMapView(context: android.content.Context) : android.view.View(context) {

    private var states = ""
    private val paint = android.graphics.Paint()
    private val missing = Color.rgb(201, 204, 209)
    private val haveColor = Color.rgb(46, 158, 46)
    private val downloading = Color.rgb(255, 235, 59)

    fun setStates(newStates: String) {
        if (newStates != states) {
            states = newStates
            invalidate()
        }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = width
        val h = height.toFloat()

        paint.color = missing
        canvas.drawRect(0f, 0f, w.toFloat(), h, paint)

        val n = states.length
        if (n == 0 || w <= 0) return

        for (x in 0 until w) {
            val from = (x.toLong() * n / w).toInt()
            var to = ((x + 1).toLong() * n / w).toInt()
            if (to <= from) to = from + 1
            if (to > n) to = n

            var have = 0
            var dl = 0
            for (i in from until to) {
                when (states[i]) {
                    '2' -> have++
                    '1' -> dl++
                }
            }

            if (dl > 0) {
                paint.color = downloading
            } else if (have > 0) {
                val share = have.toFloat() / (to - from)
                paint.color = androidx.core.graphics.ColorUtils.blendARGB(
                    missing, haveColor, maxOf(0.35f, share)
                )
            } else {
                continue
            }
            canvas.drawRect(x.toFloat(), 0f, x + 1f, h, paint)
        }
    }
}

class PieceBarView(context: android.content.Context) : android.view.View(context) {

    private var states: String = ""

    // High-contrast colours: have = bright blue, downloading = neon green,
    // missing = grey, white outline. Lit cells are widened by one pixel on
    // each side so single pieces stay visible.
    private val trackPaint = android.graphics.Paint().apply {
        color = Color.rgb(84, 96, 112)
    }
    private val borderPaint = android.graphics.Paint().apply {
        color = Color.rgb(236, 239, 241)
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val cellPaint = android.graphics.Paint()

    private val haveRgb = intArrayOf(46, 168, 255)
    private val dlRgb = intArrayOf(0, 255, 106)

    private var label: String = ""

    // Text drawn in the middle of the bar.
    fun setLabel(text: String) {
        if (text != label) {
            label = text
            invalidate()
        }
    }

    fun setStates(newStates: String) {
        if (newStates != states) {
            states = newStates
            invalidate()
        }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)

        val w = width
        val h = height.toFloat()

        canvas.drawRect(0f, 0f, w.toFloat(), h, trackPaint)

        val n = states.length

        if (n > 0 && w > 0) {
            val cols = IntArray(w)

            for (x in 0 until w) {
                val from = (x.toLong() * n / w).toInt()
                var to = ((x + 1).toLong() * n / w).toInt()
                if (to <= from) to = from + 1
                if (to > n) to = n

                var have = 0
                var downloading = 0
                var skipped = 0

                for (i in from until to) {
                    when (states[i]) {
                        '2' -> have++
                        '1' -> downloading++
                        'x' -> skipped++
                    }
                }

                if (have == 0 && downloading == 0) {
                    // Pieces of unticked (skipped) files get their own darker colour.
                    if (skipped > 0 && skipped == to - from) {
                        cellPaint.color = Color.rgb(142, 90, 107)
                        canvas.drawRect(x.toFloat(), 0f, x + 1f, h, cellPaint)
                    }
                    continue
                }

                val count = (to - from).toFloat()
                val a = have / count
                val b = downloading / count
                cols[x] = Color.rgb(
                    maxOf(haveRgb[0] * a, dlRgb[0] * b).toInt().coerceIn(0, 255),
                    maxOf(haveRgb[1] * a, dlRgb[1] * b).toInt().coerceIn(0, 255),
                    maxOf(haveRgb[2] * a, dlRgb[2] * b).toInt().coerceIn(0, 255)
                )
            }

            // Draw lit cells, plus one pixel either side where it is still empty.
            for (x in 0 until w) {
                if (cols[x] == 0) continue
                cellPaint.color = cols[x]
                canvas.drawRect(x.toFloat(), 0f, x + 1f, h, cellPaint)
                if (x > 0 && cols[x - 1] == 0) {
                    canvas.drawRect(x - 1f, 0f, x.toFloat(), h, cellPaint)
                }
                if (x < w - 1 && cols[x + 1] == 0) {
                    canvas.drawRect(x + 1f, 0f, x + 2f, h, cellPaint)
                }
            }
        }

        canvas.drawRect(1f, 1f, w - 1f, h - 1f, borderPaint)
        drawBarLabel(canvas, w.toFloat(), h, label)
    }
}

// Availability bar for the General tab. Each pixel's average peer count is
// scaled between the torrent's lowest and highest count and painted on a
// red (nobody has it) -> purple -> bright blue (well seeded) scale.
// A piece nobody has is solid red. No peer has anything at all: bar stays red.
class AvailabilityBarView(context: android.content.Context) : android.view.View(context) {

    private var data: String = ""

    private val trackPaint = android.graphics.Paint().apply { color = Color.BLACK }
    private val borderPaint = android.graphics.Paint().apply {
        color = Color.rgb(236, 239, 241)
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val cellPaint = android.graphics.Paint()

    private val low = intArrayOf(0xFF, 0x00, 0x30)
    private val mid = intArrayOf(0x5C, 0x3B, 0xFF)
    private val high = intArrayOf(0x00, 0xE1, 0xFF)

    private var label: String = ""

    // Text drawn in the middle of the bar.
    fun setLabel(text: String) {
        if (text != label) {
            label = text
            invalidate()
        }
    }

    fun setAvailability(newData: String) {
        if (newData != data) {
            data = newData
            invalidate()
        }
    }

    private fun valueOf(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'z' -> c - 'a' + 10
        else -> 0
    }

    private fun scale(t: Float): Int {
        val (a, b, f) = if (t < 0.5f) Triple(low, mid, t / 0.5f) else Triple(mid, high, (t - 0.5f) / 0.5f)
        return Color.rgb(
            (a[0] + (b[0] - a[0]) * f).toInt().coerceIn(0, 255),
            (a[1] + (b[1] - a[1]) * f).toInt().coerceIn(0, 255),
            (a[2] + (b[2] - a[2]) * f).toInt().coerceIn(0, 255)
        )
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)

        val w = width
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w.toFloat(), h, trackPaint)

        val n = data.length
        if (n == 0) cellPaint.color = scale(0f)
        if (n == 0) canvas.drawRect(0f, 0f, w.toFloat(), h, cellPaint)
        var max = 0
        var minPositive = Int.MAX_VALUE
        for (ch in data) {
            val v = valueOf(ch)
            if (v > max) max = v
            if (v in 1 until minPositive) minPositive = v
        }

        if (n > 0 && w > 0) {
            val floor = if (max > 0) minPositive * 0.6f else 0f
            for (x in 0 until w) {
                val from = (x.toLong() * n / w).toInt()
                var to = ((x + 1).toLong() * n / w).toInt()
                if (to <= from) to = from + 1
                if (to > n) to = n

                var sum = 0
                for (i in from until to) sum += valueOf(data[i])
                val avg = sum.toFloat() / (to - from)

                val t = if (max <= 0 || avg <= 0f) 0f
                else ((avg - floor) / (max - floor)).coerceIn(0f, 1f)

                cellPaint.color = scale(t)
                canvas.drawRect(x.toFloat(), 0f, x + 1f, h, cellPaint)
            }
        }

        canvas.drawRect(1f, 1f, w - 1f, h - 1f, borderPaint)
        drawBarLabel(canvas, w.toFloat(), h, label)
    }
}

// An inline picture centred on its line of text (the Auto-refresh icon).
// A small right-pointing triangle, used as the "opens another menu" arrow.
private class ChevronDrawable(private val sizePx: Int, color: Int) :
    android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = android.graphics.Paint.Style.FILL
    }

    init {
        setBounds(0, 0, sizePx, sizePx)
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: android.graphics.Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val path = android.graphics.Path()
        path.moveTo(bounds.left + w * 0.3f, bounds.top + h * 0.2f)
        path.lineTo(bounds.left + w * 0.8f, bounds.top + h * 0.5f)
        path.lineTo(bounds.left + w * 0.3f, bounds.top + h * 0.8f)
        path.close()
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

private class CenteredImageSpan(d: android.graphics.drawable.Drawable) :
    android.text.style.ImageSpan(d) {

    override fun draw(
        canvas: android.graphics.Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: android.graphics.Paint
    ) {
        val b = drawable
        canvas.save()
        val transY = top + (bottom - top - b.bounds.height()) / 2
        canvas.translate(x, transY.toFloat())
        b.draw(canvas)
        canvas.restore()
    }
}

// Tracker hosts of one torrent, plus whether any of its trackers is failing.
internal class TrackerInfo(
    val hosts: Set<String>,
    val error: Boolean,
    val warning: Boolean
)

// Legend swatch: a small filled square inside a separate dashed outline,
// so dark colours (like the grey for missing pieces) stay visible.
class SwatchSpan(private val fill: Int, private val density: Float) : android.text.style.ReplacementSpan() {

    // Outer dashed box: 18dp, dash 3.5dp + gap 2.5dp = 6dp, so every side
    // (72dp round) holds exactly 3 full dash+gap pairs and all four sides match.
    private val outer = 18f * density
    private val inner = 9f * density
    private val stroke = 1.5f * density

    override fun getSize(
        paint: android.graphics.Paint,
        text: CharSequence?,
        start: Int,
        end: Int,
        fm: android.graphics.Paint.FontMetricsInt?
    ): Int {
        // Make the line tall enough for the whole box, so the bottom (and top)
        // dashes are not clipped by the text view.
        if (fm != null) {
            val need = (outer + stroke * 2f + 2f * density).toInt()
            val have = fm.descent - fm.ascent
            if (need > have) {
                val extra = need - have
                val up = extra / 2
                val down = extra - up
                fm.ascent -= up
                fm.top = minOf(fm.top, fm.ascent)
                fm.descent += down
                fm.bottom = maxOf(fm.bottom, fm.descent)
            }
        }
        return (outer + 6f * density).toInt()
    }

    override fun draw(
        canvas: android.graphics.Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: android.graphics.Paint
    ) {
        val cy = (top + bottom) / 2f
        val half = stroke / 2f
        val ol = x + 2f * density + half
        val ot = cy - outer / 2f + half
        val side = outer - stroke
        val il = ol + (side - inner) / 2f
        val it = cy - inner / 2f
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.style = android.graphics.Paint.Style.FILL
        p.color = fill
        canvas.drawRect(il, it, il + inner, it + inner, p)
        p.style = android.graphics.Paint.Style.STROKE
        p.strokeWidth = stroke
        p.color = Color.rgb(236, 239, 241)
        p.pathEffect = android.graphics.DashPathEffect(floatArrayOf(3.5f * density, 2.5f * density), 0f)
        canvas.drawRect(ol, ot, ol + side, ot + side, p)
    }
}

// Icons for the buttons of the app's dialogs. Every dialog is made with
// IconDialogBuilder; when it is shown, each button whose label is in the
// table below gets a small coloured icon in front of its text. A label that
// is not in the table is left exactly as it was.
private object DialogIcons {
    fun names(label: String): List<String> = when (label.trim().lowercase()) {
        "cancel", "close" -> listOf("selectnone")
        "later" -> listOf("clockalert")
        "remove", "delete", "remove torrent only", "delete torrent only", "clear all" -> listOf("trashred")
        "remove download only", "delete download only", "remove downloads only", "delete downloads only" -> listOf("trashred")
        "remove + files", "delete + files", "remove + file", "delete + file" -> listOf("trashred", "folder")
        "cancel download", "cancel downloads" -> listOf("selectnone")
        "keep downloading" -> listOf("check")
        "ok", "done", "continue", "apply", "use this folder", "turn on" -> listOf("check")
        "stream anyway" -> listOf("stream")
        "add", "add all", "create" -> listOf("plus")
        "new folder" -> listOf("foldernew")
        "restore", "reset", "replace" -> listOf("refresh")
        "rename" -> listOf("edit")
        "save" -> listOf("save")
        "shut down" -> listOf("poweroff")
        "open settings" -> listOf("settings")
        "favorites only" -> listOf("star")
        else -> emptyList()
    }

    fun decorate(button: android.widget.Button?) {
        if (button == null) return
        val current = button.text ?: return
        if (current is android.text.Spanned) return
        val names = names(current.toString())
        if (names.isEmpty()) return

        val sb = android.text.SpannableStringBuilder()
        for (name in names) {
            val icon = TabIcons.inlineDrawable(button, name, 20) ?: continue
            val start = sb.length
            sb.append("\uFFFC")
            sb.setSpan(
                CenteredImageSpan(icon),
                start,
                start + 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sb.append(" ")
        }
        if (sb.isEmpty()) return
        sb.append(current)
        button.text = sb
    }
}

internal class IconDialogBuilder(context: android.content.Context) :
    AlertDialog.Builder(context) {

    private var positiveListener: android.content.DialogInterface.OnClickListener? = null
    private var negativeListener: android.content.DialogInterface.OnClickListener? = null
    private var neutralListener: android.content.DialogInterface.OnClickListener? = null

    // The click listeners are kept here so the dialog's own buttons can show
    // the strong pressed colour for a moment before the dialog closes.
    override fun setPositiveButton(
        text: CharSequence?,
        listener: android.content.DialogInterface.OnClickListener?
    ): AlertDialog.Builder {
        positiveListener = listener
        return super.setPositiveButton(text, null)
    }

    override fun setNegativeButton(
        text: CharSequence?,
        listener: android.content.DialogInterface.OnClickListener?
    ): AlertDialog.Builder {
        negativeListener = listener
        return super.setNegativeButton(text, null)
    }

    override fun setNeutralButton(
        text: CharSequence?,
        listener: android.content.DialogInterface.OnClickListener?
    ): AlertDialog.Builder {
        neutralListener = listener
        return super.setNeutralButton(text, null)
    }

    private fun lightUp(
        dialog: AlertDialog,
        which: Int,
        listener: android.content.DialogInterface.OnClickListener?
    ) {
        val button = dialog.getButton(which) ?: return
        val d = button.resources.displayMetrics.density
        val pressedBg = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.parseColor("#4FC3F7"))
            cornerRadius = 8f * d
            setStroke((2f * d).toInt().coerceAtLeast(1), Color.WHITE)
        }
        val states = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressedBg)
            addState(intArrayOf(android.R.attr.state_activated), pressedBg)
            addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        // A theme tint on the dialog button would turn the bright fill grey.
        button.backgroundTintList = null
        button.stateListAnimator = null
        button.isAllCaps = false
        button.background = states
        val dark = Color.parseColor("#00152E")
        val normalText = button.textColors.defaultColor
        button.setTextColor(
            android.content.res.ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_pressed),
                    intArrayOf(android.R.attr.state_activated),
                    intArrayOf()
                ),
                intArrayOf(dark, dark, normalText)
            )
        )
        button.setOnClickListener {
            if (button.isActivated) return@setOnClickListener
            button.isActivated = true
            button.postDelayed({
                dialog.dismiss()
                listener?.onClick(dialog, which)
            }, 30L)
        }
    }

    override fun create(): AlertDialog {
        val dialog = super.create()
        // Opens at once, without the slow fade-in.
        dialog.window?.setWindowAnimations(0)
        dialog.setOnShowListener {
            DialogIcons.decorate(dialog.getButton(AlertDialog.BUTTON_POSITIVE))
            DialogIcons.decorate(dialog.getButton(AlertDialog.BUTTON_NEGATIVE))
            DialogIcons.decorate(dialog.getButton(AlertDialog.BUTTON_NEUTRAL))
            lightUp(dialog, AlertDialog.BUTTON_POSITIVE, positiveListener)
            lightUp(dialog, AlertDialog.BUTTON_NEGATIVE, negativeListener)
            lightUp(dialog, AlertDialog.BUTTON_NEUTRAL, neutralListener)
        }
        return dialog
    }
}


// Pull down from the top of a screen to refresh, like in a browser. A small
// round arrow and a label open under the top bar while pulling ("Pull to
// refresh", then "Release to refresh"); after letting go a spinner and
// "Refreshing..." stay until onRefresh calls finish. It only starts when the
// list is already scrolled to the very top, so normal scrolling is unchanged.
private class PullRefreshLayout(
    context: android.content.Context,
    private val scroll: android.widget.ScrollView,
    private val bg: Int,
    private val onRefresh: (finish: () -> Unit) -> Unit
) : LinearLayout(context) {

    private val d = resources.displayMetrics.density
    private val maxPull = (96 * d).toInt()
    private val threshold = (64 * d).toInt()
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private val header = LinearLayout(context)
    private val arrow = TextView(context)
    private val spinner = android.widget.ProgressBar(
        context, null, android.R.attr.progressBarStyleSmall
    )
    private val label = TextView(context)

    private var startX = 0f
    private var startY = 0f
    private var pulling = false
    private var refreshing = false
    private var headerHeight = 0
    private var animator: android.animation.ValueAnimator? = null

    init {
        orientation = VERTICAL
        setBackgroundColor(bg)

        header.orientation = VERTICAL
        header.gravity = android.view.Gravity.CENTER
        header.clipChildren = true

        val chip = android.widget.FrameLayout(context).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor("#ECEFF4"))
            }
        }
        arrow.apply {
            textSize = 18f
            setTextColor(bg)
            gravity = android.view.Gravity.CENTER
            text = "\u2193"
        }
        spinner.apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(bg)
            visibility = android.view.View.GONE
        }
        val chipSize = (34 * d).toInt()
        chip.addView(
            arrow,
            android.widget.FrameLayout.LayoutParams(chipSize, chipSize)
        )
        chip.addView(
            spinner,
            android.widget.FrameLayout.LayoutParams(
                (22 * d).toInt(), (22 * d).toInt(), android.view.Gravity.CENTER
            )
        )
        label.apply {
            textSize = 12f
            setTextColor(Color.parseColor("#D0D8E8"))
            text = "Pull to refresh"
            setPadding(0, (4 * d).toInt(), 0, 0)
        }
        header.addView(chip, LinearLayout.LayoutParams(chipSize, chipSize))
        header.addView(
            label,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0))
        addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun setHeaderHeight(h: Int) {
        headerHeight = h
        val lp = header.layoutParams
        lp.height = h
        header.layoutParams = lp
    }

    private fun animateTo(target: Int, then: () -> Unit = {}) {
        animator?.cancel()
        val a = android.animation.ValueAnimator.ofInt(headerHeight, target)
        a.duration = 180
        a.addUpdateListener { setHeaderHeight(it.animatedValue as Int) }
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                then()
            }
        })
        animator = a
        a.start()
    }

    private fun showHint(ready: Boolean) {
        arrow.text = if (ready) "\u2191" else "\u2193"
        label.text = if (ready) "Release to refresh" else "Pull to refresh"
    }

    private fun startRefreshing() {
        refreshing = true
        arrow.visibility = android.view.View.GONE
        spinner.visibility = android.view.View.VISIBLE
        label.text = "Refreshing..."
        animateTo(threshold)
        var finished = false
        onRefresh {
            post {
                if (!finished) {
                    finished = true
                    animateTo(0) {
                        refreshing = false
                        spinner.visibility = android.view.View.GONE
                        arrow.visibility = android.view.View.VISIBLE
                        showHint(false)
                    }
                }
            }
        }
    }

    override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (refreshing) return false
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                startX = ev.x
                startY = ev.y
                pulling = false
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dy = ev.y - startY
                val dx = ev.x - startX
                if (!pulling && dy > slop && dy > Math.abs(dx) &&
                    !scroll.canScrollVertically(-1)
                ) {
                    pulling = true
                    startY = ev.y
                    animator?.cancel()
                    showHint(false)
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_MOVE -> if (pulling) {
                val pull = ((ev.y - startY) * 0.5f).toInt().coerceIn(0, maxPull)
                setHeaderHeight(pull)
                showHint(pull >= threshold)
                return true
            }
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> if (pulling) {
                pulling = false
                if (ev.actionMasked == android.view.MotionEvent.ACTION_UP && headerHeight >= threshold) {
                    startRefreshing()
                } else {
                    animateTo(0)
                }
                return true
            }
        }
        return pulling || super.onTouchEvent(ev)
    }
}

// The Auto-download switch on the RSS feed cards, drawn in the colours of the
// current theme: an outlined pill (the same outline the cards have) with ON /
// OFF written inside. ON is a lighter shade of the theme's card colour with a
// bright outline and a white knob, OFF is a dark track with a light knob. While it is pressed the
// outline gets brighter and thicker, the track lighter and the knob larger,
// like the pressed colours of the other buttons.
private class ThemedSwitchView(
    context: android.content.Context,
    private val checked: Boolean,
    private val bg: Int,
    private val card: Int,
    private val outline: Int,
    private val pressedOutline: Int
) : android.view.View(context) {

    private val d = resources.displayMetrics.density
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val rect = android.graphics.RectF()
    private val onTrack = androidx.core.graphics.ColorUtils.blendARGB(card, Color.WHITE, 0.30f)
    private val onText = androidx.core.graphics.ColorUtils.blendARGB(bg, Color.BLACK, 0.20f)
    private val onLine = androidx.core.graphics.ColorUtils.blendARGB(card, Color.WHITE, 0.85f)
    private val offTrack = androidx.core.graphics.ColorUtils.blendARGB(bg, Color.BLACK, 0.35f)

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Auto-download " + if (checked) "on" else "off"
    }

    // The pressed look stays on screen for a little while after the finger
    // lifts, so it is easy to see.
    private var linger = false
    private var hold = false
    private val endLinger = Runnable { linger = false; invalidate() }

    override fun setPressed(pressed: Boolean) {
        val was = isPressed
        super.setPressed(pressed)
        removeCallbacks(endLinger)
        if (pressed) {
            linger = false
        } else if (was) {
            linger = true
            postDelayed(endLinger, 700)
        }
        invalidate()
    }

    // Keeps the pressed look for as long as the confirm box is open.
    fun setHold(on: Boolean) {
        hold = on
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(endLinger)
        super.onDetachedFromWindow()
    }

    // The switch itself is 64x34dp; 4dp of room is kept all round so the
    // glow ring shown while pressed is not cut off.
    private val pad = 4 * d

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((72 * d).toInt(), (42 * d).toInt())
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = 64f * d
        val h = 34f * d
        val down = isPressed || linger || hold
        canvas.save()
        canvas.translate(pad, pad)

        // Pressed look is bold: colours flip (ON gets a pale track with a
        // dark track with white knob, OFF gets a lighter track with a white knob), the
        // outline turns white and thick, and a soft white ring glows around.
        val lineW = (if (down) 4f else 2f) * d
        val track = when {
            checked && down -> androidx.core.graphics.ColorUtils.blendARGB(card, Color.BLACK, 0.75f)
            checked -> onTrack
            down -> androidx.core.graphics.ColorUtils.blendARGB(card, Color.WHITE, 0.55f)
            else -> offTrack
        }
        val line = when {
            down -> Color.WHITE
            checked -> onLine
            else -> outline
        }

        if (down) {
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = 3f * d
            paint.color = Color.argb(115, 255, 255, 255)
            rect.set(-2.5f * d, -2.5f * d, w + 2.5f * d, h + 2.5f * d)
            canvas.drawRoundRect(rect, (h + 5f * d) / 2, (h + 5f * d) / 2, paint)
        }

        rect.set(lineW / 2, lineW / 2, w - lineW / 2, h - lineW / 2)
        paint.style = android.graphics.Paint.Style.FILL
        paint.color = track
        canvas.drawRoundRect(rect, h / 2, h / 2, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = lineW
        paint.color = line
        canvas.drawRoundRect(rect, h / 2, h / 2, paint)

        val margin = 5 * d
        val knobR = (if (down) 12.5f else 12f) * d
        val cx = if (checked) w - margin - 12 * d else margin + 12 * d
        paint.style = android.graphics.Paint.Style.FILL
        paint.color = when {
            checked -> Color.WHITE
            down -> Color.WHITE
            else -> outline
        }
        canvas.drawCircle(cx, h / 2, knobR, paint)

        paint.color = when {
            checked && down -> Color.WHITE
            checked -> onText
            down -> onText
            else -> outline
        }
        paint.style = android.graphics.Paint.Style.FILL
        paint.textSize = 11f * d
        paint.isFakeBoldText = true
        paint.textAlign = android.graphics.Paint.Align.CENTER
        val textX = if (checked) 18 * d else w - 18 * d
        val textY = h / 2 - (paint.ascent() + paint.descent()) / 2
        canvas.drawText(if (checked) "ON" else "OFF", textX, textY, paint)
        canvas.restore()
    }
}

// Big tick box used by the Execution Log rows: a rounded teal box with a
// check mark when ticked, an empty outlined box when not. The extra width
// after the box is the gap before the icon and label.
private class BigTickDrawable(
    private val checked: Boolean,
    private val boxPx: Int,
    private val gapPx: Int,
    private val density: Float,
    private val leftInsetPx: Int = 0
) : android.graphics.drawable.Drawable() {

    private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
    }
    private val rect = android.graphics.RectF()
    private val path = android.graphics.Path()

    override fun getIntrinsicWidth(): Int = leftInsetPx + boxPx + gapPx
    override fun getIntrinsicHeight(): Int = boxPx

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val left = (b.left + leftInsetPx).toFloat()
        val top = b.top + (b.height() - boxPx) / 2f
        val size = boxPx.toFloat()
        val radius = 5f * density

        if (checked) {
            rect.set(left, top, left + size, top + size)
            fillPaint.color = Color.parseColor("#4FD1C5")
            canvas.drawRoundRect(rect, radius, radius, fillPaint)

            path.reset()
            path.moveTo(left + size * 0.22f, top + size * 0.53f)
            path.lineTo(left + size * 0.43f, top + size * 0.73f)
            path.lineTo(left + size * 0.79f, top + size * 0.30f)
            strokePaint.color = Color.parseColor("#0D47A1")
            strokePaint.strokeWidth = 3.5f * density
            strokePaint.strokeCap = android.graphics.Paint.Cap.ROUND
            strokePaint.strokeJoin = android.graphics.Paint.Join.ROUND
            canvas.drawPath(path, strokePaint)
        } else {
            val inset = 1.5f * density
            rect.set(left + inset, top + inset, left + size - inset, top + size - inset)
            fillPaint.color = Color.parseColor("#0B2F73")
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            strokePaint.color = Color.parseColor("#4FD1C5")
            strokePaint.strokeWidth = 2.5f * density
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}


// Plain white icons for the Torrent details bar (pause, play, trash). They
// repaint dark while their button is pressed or lit, on the cyan circle.
internal class BarIconDrawable(var kind: String) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private var tint = Color.WHITE
    // True while pressed/activated: the coloured icons turn into a dark
    // silhouette on the cyan press circle.
    private val lit: Boolean get() = tint != Color.WHITE

    override fun isStateful(): Boolean = true

    override fun onStateChange(state: IntArray): Boolean {
        val isLit = state.contains(android.R.attr.state_pressed) ||
            state.contains(android.R.attr.state_activated)
        // The icons keep their own colours (red bin, yellow pause, green play) while pressed;
        // the light-blue circle behind them is the only press feedback.
        val c = Color.WHITE
        if (c == tint) return false
        tint = c
        invalidateSelf()
        return true
    }

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val u = minOf(b.width(), b.height()) / 48f
        val ox = b.left + (b.width() - 48f * u) / 2f
        val oy = b.top + (b.height() - 48f * u) / 2f
        paint.color = tint
        paint.style = android.graphics.Paint.Style.FILL
        fun rect(l: Float, t: Float, r: Float, bt: Float, rad: Float = 0f) {
            canvas.drawRoundRect(
                android.graphics.RectF(ox + l * u, oy + t * u, ox + r * u, oy + bt * u),
                rad * u, rad * u, paint
            )
        }
        when (kind) {
            "pause" -> {
                if (!lit) paint.color = Color.parseColor("#FFC107")
                rect(13f, 10f, 21f, 38f, 2f)
                rect(27f, 10f, 35f, 38f, 2f)
            }
            "play" -> {
                if (!lit) paint.color = Color.parseColor("#66BB6A")
                val path = android.graphics.Path().apply {
                    moveTo(ox + 15f * u, oy + 9f * u)
                    lineTo(ox + 15f * u, oy + 39f * u)
                    lineTo(ox + 39f * u, oy + 24f * u)
                    close()
                }
                canvas.drawPath(path, paint)
            }
            "back" -> {
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = 1.9f * u
                paint.strokeCap = android.graphics.Paint.Cap.ROUND
                paint.strokeJoin = android.graphics.Paint.Join.ROUND
                val path = android.graphics.Path().apply {
                    moveTo(ox + 41f * u, oy + 24f * u)
                    lineTo(ox + 24f * u, oy + 24f * u)
                    moveTo(ox + 31f * u, oy + 17f * u)
                    lineTo(ox + 24f * u, oy + 24f * u)
                    lineTo(ox + 31f * u, oy + 31f * u)
                }
                canvas.drawPath(path, paint)
            }
            else -> {
                // Red bin: body, light edges, grey base, rim and dark opening
                // (same shapes as the Web UI's bin). Dark silhouette when pressed.
                val k = 2f * u
                fun px(v: Float) = ox + v * k
                fun py(v: Float) = oy + v * k
                fun fillPath(color: String, build: android.graphics.Path.() -> Unit) {
                    paint.color = if (lit) tint else Color.parseColor(color)
                    canvas.drawPath(android.graphics.Path().apply(build), paint)
                }
                fun fillOval(color: String, cx: Float, cy: Float, rx: Float, ry: Float) {
                    paint.color = if (lit) tint else Color.parseColor(color)
                    canvas.drawOval(
                        android.graphics.RectF(px(cx - rx), py(cy - ry), px(cx + rx), py(cy + ry)),
                        paint
                    )
                }
                fillPath("#C4504E") {
                    moveTo(px(4.6f), py(7.4f)); lineTo(px(6.9f), py(20.2f))
                    lineTo(px(17.1f), py(20.2f)); lineTo(px(19.4f), py(7.4f)); close()
                }
                if (!lit) {
                    fillPath("#F28B82") {
                        moveTo(px(5.4f), py(8f)); lineTo(px(7.5f), py(19.6f))
                        lineTo(px(8.6f), py(19.6f)); lineTo(px(6.5f), py(8f)); close()
                    }
                    fillPath("#E57373") {
                        moveTo(px(18.6f), py(8f)); lineTo(px(16.6f), py(19.6f))
                        lineTo(px(15.7f), py(19.6f)); lineTo(px(17.7f), py(8f)); close()
                    }
                }
                fillPath("#90A4AE") {
                    moveTo(px(6.9f), py(18.6f)); lineTo(px(17.1f), py(18.6f))
                    lineTo(px(16.95f), py(20.1f))
                    quadTo(px(16.8f), py(21.3f), px(15.6f), py(21.3f))
                    lineTo(px(8.4f), py(21.3f))
                    quadTo(px(7.2f), py(21.3f), px(7.05f), py(20.1f)); close()
                }
                fillOval("#B0BEC5", 12f, 6f, 7.6f, 2.5f)
                if (!lit) fillOval("#6E2A2C", 12f, 6f, 6.4f, 1.7f)
            }
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}


// Bold white text centred in a bar, with a dark outline so it reads on any
// colour (blue, green, red, purple).
private val barLabelFill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.WHITE
    typeface = android.graphics.Typeface.DEFAULT_BOLD
    textAlign = android.graphics.Paint.Align.CENTER
}
private val barLabelEdge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.parseColor("#CC000000")
    typeface = android.graphics.Typeface.DEFAULT_BOLD
    textAlign = android.graphics.Paint.Align.CENTER
    style = android.graphics.Paint.Style.STROKE
}

private fun drawBarLabel(canvas: android.graphics.Canvas, w: Float, h: Float, text: String) {
    if (text.isEmpty()) return
    val size = h * 0.5f
    barLabelFill.textSize = size
    barLabelEdge.textSize = size
    barLabelEdge.strokeWidth = size * 0.18f
    val y = h / 2f - (barLabelFill.ascent() + barLabelFill.descent()) / 2f
    canvas.drawText(text, w / 2f, y, barLabelEdge)
    canvas.drawText(text, w / 2f, y, barLabelFill)
}
