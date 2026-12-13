package com.example.torrentor

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// Looks at the newest GitHub Release and, if it is newer than the installed
// version, offers Download Now (opens the release page) / Later / Skip this
// version. Runs at startup (silently; at most 3 pop-ups a day) and from the menu
// ("Check for updates", always answers).
object UpdateChecker {

    private const val REPO = "a79user-ship-it/TorrentOr"
    private const val PREFS = "update_check"
    // The automatic check looks at GitHub at most once an hour, and the
    // dialog is shown at most MAX_POPUPS_PER_DAY times per calendar day.
    private const val CHECK_GAP_MS = 60L * 60L * 1000L
    private const val MAX_POPUPS_PER_DAY = 3

    private class Result(
        val ok: Boolean,
        val notFound: Boolean,
        val tag: String,
        val url: String,
        val notes: String
    )

    fun check(activity: Activity, manual: Boolean) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        if (!manual) {
            val last = prefs.getLong("last_check", 0L)
            if (System.currentTimeMillis() - last < CHECK_GAP_MS) {
                // No pop-up due yet, but quietly warm the answer so a later
                // tap on "Check for updates" appears instantly.
                if (cachedResult(prefs) == null) {
                    Thread { saveCache(prefs, fetchLatest()) }.start()
                }
                return
            }
        }

        val app = activity.applicationContext
        val installed = installedVersion(app)

        // Reuse a recent answer (from the startup check or an earlier tap) so
        // the pop-up appears instantly; otherwise show a short "Checking..."
        // message right away while GitHub is being asked.
        // A tap on "Check for updates" always asks GitHub fresh; only the
        // automatic check may reuse a recent answer.
        val cached = if (manual) null else cachedResult(prefs)
        if (manual && cached == null) {
            Toast.makeText(activity, "Checking for updates\u2026", Toast.LENGTH_SHORT).show()
        }

        Thread {
            val r = cached ?: fetchLatest().also { saveCache(prefs, it) }

            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread

                if (!r.ok) {
                    if (manual) {
                        Toast.makeText(
                            activity,
                            if (r.notFound) "No releases are published yet."
                            else "Couldn't check for updates. Check your internet connection.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@runOnUiThread
                }

                prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()

                val latest = versionNumbers(r.tag)
                val newer = latest.isNotEmpty() && compare(latest, versionNumbers(installed)) > 0

                if (!newer) {
                    if (manual) {
                        showUpToDateDialog(activity, installed)
                    }
                    return@runOnUiThread
                }

                // "Skip this version" only silences the automatic check.
                if (!manual && prefs.getString("skipped_version", "") == r.tag) {
                    return@runOnUiThread
                }

                // Automatic checks: no more than 3 pop-ups per calendar day.
                if (!manual) {
                    val today = java.text.SimpleDateFormat(
                        "yyyy-MM-dd", java.util.Locale.US
                    ).format(java.util.Date())
                    if (prefs.getString("popup_day", "") != today) {
                        prefs.edit()
                            .putString("popup_day", today)
                            .putInt("popup_count", 0)
                            .apply()
                    }
                    val count = prefs.getInt("popup_count", 0)
                    if (count >= MAX_POPUPS_PER_DAY) return@runOnUiThread
                    prefs.edit().putInt("popup_count", count + 1).apply()
                }

                // Automatic check: post the notification together with the
                // pop-up, so it follows the same limit (3 times a day).
                if (!manual) {
                    postUpdateNotification(activity, r.tag)
                }

                showDialog(activity, prefs, r, installed)
            }
        }.start()
    }

    // "TorrentOr vX is available" - tapping it opens the app and shows the
    // update dialog. Needs notifications to be allowed; otherwise it is
    // simply skipped (the dialog still shows).
    private fun postUpdateNotification(context: Context, tag: String) {
        try {
            val nm = androidx.core.app.NotificationManagerCompat.from(context)
            if (!nm.areNotificationsEnabled()) return

            if (android.os.Build.VERSION.SDK_INT >= 26) {
                val channel = android.app.NotificationChannel(
                    "updates",
                    "App updates",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT
                )
                (context.getSystemService(Context.NOTIFICATION_SERVICE)
                        as android.app.NotificationManager).createNotificationChannel(channel)
            }

            val open = android.app.PendingIntent.getActivity(
                context,
                7,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("check_update", true)
                },
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                        android.app.PendingIntent.FLAG_IMMUTABLE
            )

            val version = tag.removePrefix("v").removePrefix("V")
            val n = androidx.core.app.NotificationCompat.Builder(context, "updates")
                .setSmallIcon(R.drawable.ic_stat_torrentor)
                .setColor(0xFF4FA3E8.toInt())
                .setContentTitle("TorrentOr update available")
                .setContentText("Version v$version is ready to download. Tap to see what's new.")
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()

            nm.notify(7001, n)
        } catch (_: Throwable) {
        }
    }

    // ---- Modern pop-up styling shared by both dialogs ----

    private val AMBER = android.graphics.Color.rgb(255, 193, 7)
    private val GREEN = android.graphics.Color.parseColor("#8BC34A") // lime green, same as the speed graph
    private val MUTED = android.graphics.Color.parseColor("#7B8494")

    private fun px(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()

    private fun card(activity: Activity): android.widget.LinearLayout {
        return android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#11151C"))
                cornerRadius = px(activity, 26).toFloat()
                setStroke(px(activity, 2), GREEN)
            }
            setPadding(px(activity, 22), px(activity, 24), px(activity, 22), px(activity, 16))
        }
    }

    private fun gradientTitle(activity: Activity): android.widget.TextView {
        return android.widget.TextView(activity).apply {
            text = "TorrentOr"
            textSize = 27f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.parseColor("#4FD1C5"))
            post {
                val w = paint.measureText(text.toString())
                paint.shader = android.graphics.LinearGradient(
                    0f, 0f, w, 0f,
                    android.graphics.Color.parseColor("#4FD1C5"),
                    android.graphics.Color.parseColor("#B794F6"),
                    android.graphics.Shader.TileMode.CLAMP
                )
                invalidate()
            }
        }
    }

    // "TorrentOr" gradient title with the app's planet logo on its right.
    private fun titleRow(activity: Activity): android.widget.LinearLayout {
        return android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            addView(gradientTitle(activity).apply { textSize = 30f })
            addView(
                android.widget.ImageView(activity).apply {
                    setImageResource(R.drawable.notif_planet)
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                },
                android.widget.LinearLayout.LayoutParams(px(activity, 48), px(activity, 48)).apply {
                    leftMargin = px(activity, 12)
                }
            )
        }
    }

    private fun iconCircle(activity: Activity, content: android.view.View): android.widget.FrameLayout {
        val size = px(activity, 64)
        return android.widget.FrameLayout(activity).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.parseColor("#16222B"))
                setStroke(px(activity, 1), android.graphics.Color.parseColor("#264A52"))
            }
            addView(
                content,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply {
                bottomMargin = px(activity, 10)
            }
        }
    }

    // Press feedback helpers. The pressed colour is also used for the "activated"
    // state, which is switched on at the tap and stays for a moment, so even a
    // very quick tap shows the strong colour before the action runs.
    private fun stateBg(
        normal: android.graphics.drawable.Drawable,
        makePressed: () -> android.graphics.drawable.Drawable
    ): android.graphics.drawable.StateListDrawable =
        android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), makePressed())
            addState(intArrayOf(android.R.attr.state_activated), makePressed())
            addState(intArrayOf(), normal)
        }

    private fun stateText(pressed: Int, normal: Int): android.content.res.ColorStateList =
        android.content.res.ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf(android.R.attr.state_activated),
                intArrayOf()
            ),
            intArrayOf(pressed, pressed, normal)
        )

    private fun litClick(v: android.view.View, action: () -> Unit) {
        v.setOnClickListener {
            if (v.isActivated) return@setOnClickListener
            v.isActivated = true
            v.postDelayed({
                action()
                v.isActivated = false
            }, 30L)
        }
    }

    private fun pillButton(
        activity: Activity,
        label: String,
        blackOutline: Boolean = false,
        square: Boolean = false,
        onClick: () -> Unit
    ): android.widget.TextView {
        // square = straight rectangle (no rounded corners).
        val radius = if (square) 0f else px(activity, 26).toFloat()
        val fill = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(
                android.graphics.Color.parseColor("#27B0A0"),
                android.graphics.Color.parseColor("#1F9D8E")
            )
        ).apply {
            cornerRadius = radius
            if (blackOutline) setStroke(px(activity, 3), android.graphics.Color.BLACK)
        }
        val mask = android.graphics.drawable.GradientDrawable().apply {
            setColor(android.graphics.Color.WHITE)
            cornerRadius = radius
        }
        return android.widget.TextView(activity).apply {
            text = label
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
            letterSpacing = 0.05f
            // Strong colour change while pressed: bright teal, dark text.
            background = stateBg(fill) {
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#4FC3F7"))
                    cornerRadius = radius
                    if (blackOutline) setStroke(px(activity, 3), android.graphics.Color.WHITE)
                }
            }
            setTextColor(stateText(android.graphics.Color.parseColor("#00152E"), android.graphics.Color.WHITE))
            isClickable = true
            litClick(this) { onClick() }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, px(activity, 50)
            )
            when (label) {
                "DOWNLOAD NOW" -> TabIcons.apply(this, "download", 22, 10)
                "OK" -> TabIcons.apply(this, "checkdeep", 22, 10)
            }
        }
    }

    private fun showCard(activity: Activity, dialog: android.app.Dialog, card: android.view.View) {
        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            setDimAmount(0.6f)
            setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.92f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        dialog.window?.setWindowAnimations(0)
        dialog.show()
    }

    // Manual "Check for updates" with nothing newer: same modern look as the
    // What's new pop-up - gradient header, green tick, version badge, OK.
    private fun showUpToDateDialog(activity: Activity, installed: String) {
        val dialog = android.app.Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val white = android.graphics.Color.WHITE
        val matchW = android.widget.LinearLayout.LayoutParams.MATCH_PARENT
        val wrapH = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT

        val panel = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                // Square grey box with a white outline.
                setColor(android.graphics.Color.parseColor("#3E4147"))
                cornerRadius = 0f
                // Lime green, same as the speed graph.
                setStroke(px(activity, 3), android.graphics.Color.parseColor("#8BC34A"))
            }
            setPadding(px(activity, 14), px(activity, 14), px(activity, 14), px(activity, 14))
        }

        // Gradient header with the planet and the app name.
        val hero = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    android.graphics.Color.parseColor("#073F39"),
                    android.graphics.Color.parseColor("#157A6D"),
                    android.graphics.Color.parseColor("#073F39")
                )
            ).apply {
                cornerRadius = 0f
                setStroke(px(activity, 3), android.graphics.Color.BLACK)
            }
            setPadding(px(activity, 18), px(activity, 16), px(activity, 18), px(activity, 16))
        }
        hero.addView(
            android.widget.ImageView(activity).apply {
                setImageResource(R.drawable.notif_planet)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            },
            android.widget.LinearLayout.LayoutParams(px(activity, 52), px(activity, 52)).apply {
                rightMargin = px(activity, 14)
            }
        )
        val heroText = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        heroText.addView(android.widget.TextView(activity).apply {
            text = "TorrentOr"
            setTextColor(white)
            textSize = 24f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        heroText.addView(android.widget.TextView(activity).apply {
            text = "Update check"
            setTextColor(android.graphics.Color.parseColor("#E8EEFF"))
            textSize = 13f
        })
        hero.addView(heroText, android.widget.LinearLayout.LayoutParams(0, wrapH, 1f))
        hero.addView(android.widget.TextView(activity).apply {
            text = "v$installed"
            setTextColor(white)
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(px(activity, 14), px(activity, 6), px(activity, 14), px(activity, 6))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.argb(40, 255, 255, 255))
                cornerRadius = px(activity, 20).toFloat()
                setStroke(px(activity, 1), white)
            }
        })
        panel.addView(hero, android.widget.LinearLayout.LayoutParams(matchW, wrapH))

        // Green tick circle and the message.
        val tick = android.widget.TextView(activity).apply {
            text = "\u2713"
            setTextColor(android.graphics.Color.parseColor("#0E121A"))
            textSize = 30f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(GREEN)
            }
        }
        panel.addView(
            tick,
            android.widget.LinearLayout.LayoutParams(px(activity, 64), px(activity, 64)).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                topMargin = px(activity, 22)
            }
        )
        panel.addView(android.widget.TextView(activity).apply {
            text = "You're up to date"
            setTextColor(white)
            textSize = 22f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
            setPadding(0, px(activity, 14), 0, px(activity, 4))
        })
        panel.addView(android.widget.TextView(activity).apply {
            text = "You have the newest version (v$installed)."
            setTextColor(AMBER)
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setPadding(0, 0, 0, px(activity, 14))
        })
        panel.addView(
            dearMessage(
                activity,
                "Dear user, you are using the newest version ",
                "v$installed",
                ". Thank you for using TorrentOr."
            ).apply { setPadding(px(activity, 6), 0, px(activity, 6), px(activity, 4)) },
            android.widget.LinearLayout.LayoutParams(matchW, wrapH)
        )
        // A clear sentence that says where the release notes are.
        panel.addView(
            android.widget.TextView(activity).apply {
                text = "Tap here for release notes"
                setTextColor(stateText(android.graphics.Color.parseColor("#00152E"), android.graphics.Color.parseColor("#4FD1C5")))
                // Strong colour change while pressed.
                background = stateBg(
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                ) {
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#4FC3F7"))
                        setStroke(px(activity, 3), android.graphics.Color.WHITE)
                        cornerRadius = px(activity, 8).toFloat()
                    }
                }
                textSize = 17f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
                gravity = android.view.Gravity.CENTER
                setPadding(px(activity, 6), px(activity, 12), px(activity, 6), px(activity, 12))
                isClickable = true
                isFocusable = true
                litClick(this) {
                    dialog.dismiss()
                    showInstalledNotes(activity)
                }
            },
            android.widget.LinearLayout.LayoutParams(matchW, wrapH).apply {
                bottomMargin = px(activity, 8)
            }
        )
        panel.addView(
            outlinedButton(activity, "RELEASE NOTES", "files", android.graphics.Color.parseColor("#17456F"),
                android.graphics.Color.parseColor("#4FD1C5")) {
                dialog.dismiss()
                showInstalledNotes(activity)
            },
            android.widget.LinearLayout.LayoutParams(matchW, px(activity, 52)).apply {
                bottomMargin = px(activity, 12)
            }
        )
        panel.addView(pillButton(activity, "OK", true, true) { dialog.dismiss() })

        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            setDimAmount(0.65f)
            setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        dialog.window?.setWindowAnimations(0)
        dialog.show()
    }

    // One block of release notes: a heading with its list of changes.
    private class NoteSection(val title: String, val items: ArrayList<String>)

    // Release notes are Markdown. Headings (# ..., **New**, "New:", ...) start
    // a section; bullet or plain lines under it are its items. Notes without
    // any heading become one "Changes" section.
    private fun parseSections(md: String): List<NoteSection> {
        val sections = ArrayList<NoteSection>()
        var current: NoteSection? = null
        for (raw in md.replace("\r", "").lines()) {
            var line = raw.trim()
            if (line.isEmpty() || line.startsWith("```") || line == "---" || line == "***") continue
            val isHeading = line.startsWith("#") ||
                (line.startsWith("**") && line.endsWith("**") && line.length > 4) ||
                (line.endsWith(":") && !line.startsWith("-") && !line.startsWith("*") && line.length < 40)
            line = line.trimStart('#').trim()
            line = line.replace(Regex("""^[*+-]\s+"""), "")
            line = line.replace(Regex("""\[([^\]]*)\]\([^)]*\)"""), "$1")
            line = line.replace("**", "").replace("__", "").replace("`", "").trimEnd(':').trim()
            if (line.isEmpty()) continue
            if (isHeading) {
                current = NoteSection(line, ArrayList()).also { sections.add(it) }
            } else {
                if (current == null) current = NoteSection("Changes", ArrayList()).also { sections.add(it) }
                current.items.add(line)
            }
        }
        // A heading with nothing under it is not worth a card.
        return sections.filter { it.items.isNotEmpty() }
    }

    private fun sectionColor(title: String): Int {
        val t = title.lowercase()
        return when {
            t.contains("new") || t.contains("add") || t.contains("feature") ->
                android.graphics.Color.parseColor("#8BC34A")
            t.contains("fix") || t.contains("bug") -> android.graphics.Color.parseColor("#FFC107")
            t.contains("improv") || t.contains("change") || t.contains("update") || t.contains("enhanc") ->
                android.graphics.Color.parseColor("#2F7FD6")
            else -> android.graphics.Color.parseColor("#B794F6")
        }
    }

    private fun showDialog(
        activity: Activity,
        prefs: android.content.SharedPreferences,
        r: Result,
        installed: String,
        mode: Int = 0   // 0 = update available, 1 = notes of the installed version, 2 = just updated
    ) {
        val version = r.tag.removePrefix("v").removePrefix("V")
        val dialog = android.app.Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val white = android.graphics.Color.WHITE
        val matchW = android.widget.LinearLayout.LayoutParams.MATCH_PARENT
        val wrapH = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT

        val panel = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                // Square grey box with a white outline.
                setColor(android.graphics.Color.parseColor("#3E4147"))
                cornerRadius = 0f
                // Lime green, same as the speed graph.
                setStroke(px(activity, 3), android.graphics.Color.parseColor("#8BC34A"))
            }
            setPadding(px(activity, 14), px(activity, 14), px(activity, 14), px(activity, 12))
        }

        val sections = parseSections(r.notes)

        // ---- Gradient header: planet, "What's new", version, count chips ----
        val hero = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    android.graphics.Color.parseColor("#073F39"),
                    android.graphics.Color.parseColor("#157A6D"),
                    android.graphics.Color.parseColor("#073F39")
                )
            ).apply {
                cornerRadius = 0f
                setStroke(px(activity, 3), android.graphics.Color.BLACK)
            }
            setPadding(px(activity, 18), px(activity, 16), px(activity, 18), px(activity, 16))
        }
        val heroTop = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        heroTop.addView(
            android.widget.ImageView(activity).apply {
                setImageResource(R.drawable.notif_planet)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            },
            android.widget.LinearLayout.LayoutParams(px(activity, 52), px(activity, 52)).apply {
                rightMargin = px(activity, 14)
            }
        )
        val heroText = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        heroText.addView(android.widget.TextView(activity).apply {
            text = when (mode) {
                1 -> "Release notes"
                2 -> "Updated to v$version"
                else -> "What's new"
            }
            setTextColor(white)
            textSize = 24f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        heroText.addView(android.widget.TextView(activity).apply {
            text = when (mode) {
                1 -> "TorrentOr v$version"
                2 -> "Here's what changed in this version"
                else -> "TorrentOr v$version  •  you have v$installed"
            }
            setTextColor(android.graphics.Color.parseColor("#E8EEFF"))
            textSize = 13f
        })
        heroTop.addView(heroText)
        hero.addView(heroTop)

        val chipRow = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(0, px(activity, 12), 0, 0)
        }
        for (s in sections.take(4)) {
            chipRow.addView(android.widget.TextView(activity).apply {
                text = s.items.size.toString() + " " + s.title.lowercase()
                setTextColor(white)
                textSize = 12f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(px(activity, 12), px(activity, 5), px(activity, 12), px(activity, 5))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.argb(40, 255, 255, 255))
                    cornerRadius = px(activity, 20).toFloat()
                    setStroke(px(activity, 1), white)
                }
                layoutParams = android.widget.LinearLayout.LayoutParams(wrapH, wrapH).apply {
                    rightMargin = px(activity, 8)
                }
            })
        }
        if (sections.isNotEmpty()) hero.addView(chipRow)
        panel.addView(hero, android.widget.LinearLayout.LayoutParams(matchW, wrapH))

        // Friendly message under the header (update-available box only).
        if (mode == 0) {
            val tagText = "v$version"
            val msgText = "Dear user, TorrentOr has a new version $tagText. " +
                "Please update it now for the best experience. Thanks for understanding."
            val spanned = android.text.SpannableString(msgText)
            val vs = msgText.indexOf(tagText)
            if (vs >= 0) {
                spanned.setSpan(
                    android.text.style.ForegroundColorSpan(android.graphics.Color.parseColor("#4FD1C5")),
                    vs, vs + tagText.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spanned.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    vs, vs + tagText.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            panel.addView(
                android.widget.TextView(activity).apply {
                    text = spanned
                    setTextColor(white)
                    textSize = 16f
                    gravity = android.view.Gravity.CENTER
                    setLineSpacing(0f, 1.1f)
                    setPadding(px(activity, 6), px(activity, 14), px(activity, 6), px(activity, 4))
                },
                android.widget.LinearLayout.LayoutParams(matchW, wrapH)
            )
        }

        if (mode == 1) {
            panel.addView(
                dearMessage(
                    activity,
                    "Dear user, these are the release notes of your installed version ",
                    "v$version",
                    ". Thank you for using TorrentOr."
                ).apply { setPadding(px(activity, 6), px(activity, 14), px(activity, 6), px(activity, 4)) },
                android.widget.LinearLayout.LayoutParams(matchW, wrapH)
            )
        }

        // ---- Big scrolling list of section cards ----
        val list = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, px(activity, 12), 0, px(activity, 12))
        }
        if (sections.isEmpty()) {
            list.addView(android.widget.TextView(activity).apply {
                text = "No release notes."
                setTextColor(MUTED)
                textSize = 15f
                gravity = android.view.Gravity.CENTER
                setPadding(0, px(activity, 24), 0, px(activity, 24))
            })
        }
        for (s in sections) {
            val col = sectionColor(s.title)
            val cardBox = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#2C2E33"))
                    cornerRadius = px(activity, 20).toFloat()
                    setStroke(px(activity, 1), android.graphics.Color.parseColor("#5A5E66"))
                }
                setPadding(px(activity, 16), px(activity, 14), px(activity, 16), px(activity, 10))
            }
            val head = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, px(activity, 8))
            }
            head.addView(
                android.view.View(activity).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        // "Anything else" sections get a black dot with a white edge.
                        if (col == android.graphics.Color.parseColor("#B794F6")) {
                            setColor(android.graphics.Color.BLACK)
                            setStroke(px(activity, 2), android.graphics.Color.WHITE)
                        } else {
                            setColor(col)
                        }
                    }
                },
                android.widget.LinearLayout.LayoutParams(px(activity, 14), px(activity, 14)).apply {
                    rightMargin = px(activity, 10)
                }
            )
            head.addView(android.widget.TextView(activity).apply {
                text = s.title
                setTextColor(white)
                textSize = 17f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
            cardBox.addView(head)
            for (item in s.items) {
                val row = android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    setPadding(0, px(activity, 4), 0, px(activity, 4))
                }
                row.addView(android.widget.TextView(activity).apply {
                    text = "✓"
                    // Ticks use the app's green theme colour; the dot keeps the section colour.
                    setTextColor(android.graphics.Color.parseColor("#2E7D32"))
                    textSize = 15f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setPadding(0, 0, px(activity, 10), 0)
                })
                row.addView(android.widget.TextView(activity).apply {
                    text = item
                    setTextColor(android.graphics.Color.parseColor("#E2E7EE"))
                    textSize = 15f
                    setLineSpacing(0f, 1.1f)
                }, android.widget.LinearLayout.LayoutParams(0, wrapH, 1f))
                cardBox.addView(row)
            }
            list.addView(
                cardBox,
                android.widget.LinearLayout.LayoutParams(matchW, wrapH).apply {
                    bottomMargin = px(activity, 10)
                }
            )
        }

        val scroll = android.widget.ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
            addView(list)
        }
        // The notes take all the space between the header and the buttons.
        panel.addView(scroll, android.widget.LinearLayout.LayoutParams(matchW, 0, 1f))

        val scrollHint = android.widget.TextView(activity).apply {
            text = "SCROLL FOR MORE"
            setTextColor(MUTED)
            textSize = 10f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            letterSpacing = 0.1f
            gravity = android.view.Gravity.CENTER
            setPadding(0, 0, 0, px(activity, 6))
            visibility = android.view.View.GONE
        }
        panel.addView(scrollHint)
        fun updateScrollHint() {
            val child = scroll.getChildAt(0) ?: return
            val canScroll = child.height > scroll.height
            val atBottom = scroll.scrollY + scroll.height >= child.height - px(activity, 4)
            scrollHint.visibility =
                if (canScroll && !atBottom) android.view.View.VISIBLE else android.view.View.INVISIBLE
        }
        scroll.viewTreeObserver.addOnGlobalLayoutListener { updateScrollHint() }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> updateScrollHint() }

        // "Later" and "Skip this version": big bold outlined buttons, one under
        // the other with a gap, so they are easy to see and hard to mis-tap.
        fun bigLink(label: String, icon: String, fill: Int, stroke: Int, onClick: () -> Unit) =
            android.widget.TextView(activity).apply {
                text = label
                setTextColor(android.graphics.Color.WHITE)
                textSize = 16f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                letterSpacing = 0.08f
                gravity = android.view.Gravity.CENTER
                setPadding(px(activity, 14), 0, px(activity, 14), 0)
                isClickable = true
                isFocusable = true
                // Strong colour change while pressed (bright, dark text).
                val brightFill = android.graphics.Color.parseColor("#4FC3F7")
                background = stateBg(
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(fill)
                        setStroke(px(activity, 3), android.graphics.Color.BLACK)
                        cornerRadius = px(activity, 26).toFloat()
                    }
                ) {
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(brightFill)
                        setStroke(px(activity, 3), android.graphics.Color.WHITE)
                        cornerRadius = px(activity, 26).toFloat()
                    }
                }
                setTextColor(stateText(android.graphics.Color.parseColor("#00152E"), android.graphics.Color.WHITE))
                litClick(this) { onClick() }
                TabIcons.apply(this, icon, 32, 12)
            }
        if (mode == 0) {
            panel.addView(
                pillButton(activity, "DOWNLOAD NOW", true, true) {
                    dialog.dismiss()
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.url)))
                    } catch (_: Throwable) {
                        Toast.makeText(activity, "Couldn't open the download page.", Toast.LENGTH_SHORT).show()
                    }
                }
            )

            panel.addView(
                bigLink("LATER", "clock", android.graphics.Color.parseColor("#17456F"),
                    android.graphics.Color.parseColor("#4FD1C5")) { dialog.dismiss() },
                android.widget.LinearLayout.LayoutParams(matchW, px(activity, 52)).apply {
                    topMargin = px(activity, 12)
                }
            )
            panel.addView(
                bigLink("SKIP THIS VERSION", "selectnone", android.graphics.Color.parseColor("#3A2A66"),
                    android.graphics.Color.parseColor("#B794F6")) {
                    prefs.edit().putString("skipped_version", r.tag).apply()
                    dialog.dismiss()
                },
                android.widget.LinearLayout.LayoutParams(matchW, px(activity, 52)).apply {
                    topMargin = px(activity, 12)
                }
            )
        } else {
            panel.addView(
                bigLink("CLOSE", "selectnone", android.graphics.Color.parseColor("#17456F"),
                    android.graphics.Color.parseColor("#4FD1C5")) { dialog.dismiss() },
                android.widget.LinearLayout.LayoutParams(matchW, px(activity, 52)).apply {
                    topMargin = px(activity, 12)
                }
            )
        }

        // Tall card: about 96% of the screen height, so the list keeps plenty of room.
        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            setDimAmount(0.65f)
            setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),
                (activity.resources.displayMetrics.heightPixels * 0.96f).toInt()
            )
        }
        dialog.window?.setWindowAnimations(0)
        dialog.show()
    }

    // Release notes are Markdown; show them as clean plain lines.
    private fun plainNotes(md: String): String {
        val out = ArrayList<String>()
        for (raw in md.replace("\r", "").lines()) {
            var line = raw.trim()
            if (line.startsWith("```") || line == "---" || line == "***") continue
            line = line.trimStart('#').trim()                       // headings
            line = line.replace(Regex("""^[*+-]\s+"""), "\u2022 ")      // bullets
            line = line.replace(Regex("""\[([^\]]*)\]\([^)]*\)"""), "$1") // links
            line = line.replace("**", "").replace("__", "").replace("`", "")
            out.add(line)
        }
        return out.joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    // The release notes of the version that is INSTALLED (its tag is tried as
    // "v6.68" and as "6.68"). Needs internet and a GitHub release for it.
    private fun fetchInstalledNotes(installed: String): Result {
        for (path in listOf("tags/v$installed", "tags/$installed")) {
            val r = fetchRelease(path)
            if (r.ok) return r
        }
        return Result(false, true, "", "", "")
    }

    // "Release notes" button: the notes of the installed version, any time.
    fun showInstalledNotes(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val installed = installedVersion(activity.applicationContext)
        Toast.makeText(activity, "Loading release notes\u2026", Toast.LENGTH_SHORT).show()
        Thread {
            val r = fetchInstalledNotes(installed)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (!r.ok || parseSections(r.notes).isEmpty()) {
                    Toast.makeText(
                        activity,
                        if (r.ok || r.notFound) "No release notes found for v$installed."
                        else "Couldn't load the release notes. Check your internet connection.",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    showDialog(activity, prefs, r, installed, 1)
                }
            }
        }.start()
    }

    // Once, the first time the app is opened after being updated: show what
    // changed in the version that is now installed. The very first run with
    // this feature only remembers the version. If the phone is offline the
    // box is tried again at the next start.
    fun showIfJustUpdated(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val installed = installedVersion(activity.applicationContext)
        val seen = prefs.getString("notes_seen_version", "") ?: ""
        if (seen == installed) return
        if (seen.isEmpty()) {
            prefs.edit().putString("notes_seen_version", installed).apply()
            return
        }
        Thread {
            val r = fetchInstalledNotes(installed)
            if (!r.ok && !r.notFound) return@Thread
            prefs.edit().putString("notes_seen_version", installed).apply()
            if (!r.ok || parseSections(r.notes).isEmpty()) return@Thread
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                showDialog(activity, prefs, r, installed, 2)
            }
        }.start()
    }

    // For the Web UI's "Release notes" button: same notes, as JSON.
    fun notesForWeb(ctx: Context): String {
        val installed = installedVersion(ctx)
        val r = fetchInstalledNotes(installed)
        val o = JSONObject()
        o.put("ok", r.ok)
        o.put("installed", installed)
        if (r.ok) {
            val latest = versionNumbers(r.tag)
            o.put("version", if (latest.isEmpty()) r.tag else latest.joinToString("."))
            o.put("url", r.url)
            val arr = org.json.JSONArray()
            for (sec in parseSections(r.notes)) {
                val so = JSONObject()
                so.put("title", sec.title)
                so.put("color", String.format("#%06X", 0xFFFFFF and sectionColor(sec.title)))
                val items = org.json.JSONArray()
                for (item in sec.items) items.put(item)
                so.put("items", items)
                arr.put(so)
            }
            o.put("sections", arr)
        }
        return o.toString()
    }

    // "Dear user" line with the version in bold teal.
    private fun dearMessage(
        activity: Activity, before: String, ver: String, after: String
    ): android.widget.TextView {
        val full = before + ver + after
        val sp = android.text.SpannableString(full)
        val vs = before.length
        sp.setSpan(
            android.text.style.ForegroundColorSpan(android.graphics.Color.parseColor("#4FD1C5")),
            vs, vs + ver.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sp.setSpan(
            android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
            vs, vs + ver.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return android.widget.TextView(activity).apply {
            text = sp
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setLineSpacing(0f, 1.1f)
        }
    }

    // A big bold outlined button (black outline), as in the update boxes.
    private fun outlinedButton(
        activity: Activity, label: String, icon: String, fill: Int, stroke: Int, onClick: () -> Unit
    ): android.widget.TextView = android.widget.TextView(activity).apply {
        text = label
        setTextColor(android.graphics.Color.WHITE)
        textSize = 16f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        gravity = android.view.Gravity.CENTER
        setPadding(px(activity, 14), 0, px(activity, 14), 0)
        isClickable = true
        isFocusable = true
        // Strong colour change while pressed: bright blue, dark text.
        background = stateBg(
            android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                setStroke(px(activity, 3), android.graphics.Color.BLACK)
                cornerRadius = 0f
            }
        ) {
            android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#4FC3F7"))
                setStroke(px(activity, 3), android.graphics.Color.WHITE)
                cornerRadius = 0f
            }
        }
        setTextColor(stateText(android.graphics.Color.parseColor("#00152E"), android.graphics.Color.WHITE))
        litClick(this) { onClick() }
        TabIcons.apply(this, icon, 32, 12)
    }

    // For the Web UI's "Check for updates": the same GitHub answer, the same
    // "newer than installed" rule and the same release-note sections as the
    // app's dialog, returned as JSON. It only reports; nothing is installed.
    fun checkForWeb(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val installed = installedVersion(ctx)
        // Pressed by hand, so always ask GitHub fresh (never the saved answer).
        val r = fetchLatest().also { saveCache(prefs, it) }
        val o = JSONObject()
        o.put("ok", r.ok)
        o.put("notFound", r.notFound)
        o.put("installed", installed)
        if (r.ok) {
            val latest = versionNumbers(r.tag)
            val newer = latest.isNotEmpty() && compare(latest, versionNumbers(installed)) > 0
            o.put("newer", newer)
            o.put("version", if (latest.isEmpty()) r.tag else latest.joinToString("."))
            o.put("url", r.url)
            if (newer) {
                val arr = org.json.JSONArray()
                for (sec in parseSections(r.notes)) {
                    val so = JSONObject()
                    so.put("title", sec.title)
                    so.put("color", String.format("#%06X", 0xFFFFFF and sectionColor(sec.title)))
                    val items = org.json.JSONArray()
                    for (it in sec.items) items.put(it)
                    so.put("items", items)
                    arr.put(so)
                }
                o.put("sections", arr)
            }
        }
        return o.toString()
    }

    private const val CACHE_MS = 30L * 60L * 1000L

    private fun cachedResult(prefs: android.content.SharedPreferences): Result? {
        val t = prefs.getLong("cache_time", 0L)
        val tag = prefs.getString("cache_tag", "") ?: ""
        if (tag.isEmpty() || System.currentTimeMillis() - t !in 0 until CACHE_MS) return null
        return Result(
            true, false, tag,
            prefs.getString("cache_url", "") ?: "",
            prefs.getString("cache_notes", "") ?: ""
        )
    }

    private fun saveCache(prefs: android.content.SharedPreferences, r: Result) {
        if (!r.ok) return
        prefs.edit()
            .putLong("cache_time", System.currentTimeMillis())
            .putString("cache_tag", r.tag)
            .putString("cache_url", r.url)
            .putString("cache_notes", r.notes)
            .apply()
    }

    private fun fetchLatest(): Result = fetchRelease("latest")

    // One release by its API path: "latest", or "tags/v6.68" for a given tag.
    private fun fetchRelease(apiPath: String): Result {
        val fail = Result(false, false, "", "", "")
        return try {
            val conn = URL("https://api.github.com/repos/$REPO/releases/$apiPath")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "TorrentOr")

            val code = conn.responseCode
            if (code == 404) {
                conn.disconnect()
                return Result(false, true, "", "", "")
            }
            if (code != 200) {
                conn.disconnect()
                return fail
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val j = JSONObject(body)
            val tag = j.optString("tag_name", "").ifEmpty { j.optString("name", "") }
            val url = j.optString("html_url", "https://github.com/$REPO/releases/latest")
            Result(tag.isNotEmpty(), false, tag, url, j.optString("body", ""))
        } catch (_: Throwable) {
            fail
        }
    }

    private fun installedVersion(ctx: Context): String {
        return try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
        } catch (_: Throwable) {
            "0"
        }
    }

    // "TorrentOr 3.99", "v4.01" -> [3, 99], [4, 1]
    private fun versionNumbers(text: String): List<Int> {
        val m = Regex("""\d+(?:\.\d+)*""").find(text) ?: return emptyList()
        return m.value.split(".").map { it.toIntOrNull() ?: 0 }
    }

    private fun compare(a: List<Int>, b: List<Int>): Int {
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}
