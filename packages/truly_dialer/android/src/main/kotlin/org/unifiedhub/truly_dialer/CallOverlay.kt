package org.unifiedhub.truly_dialer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.VideoProfile
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Chronometer
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import org.unifiedhub.truly_telephony.ContactNames

/**
 * The call drawn over other apps (the user asked, 2026-10-23: "an always
 * visible phone for incoming calls and also when we are in an active call so
 * it is easy to return to the call and do other things with your phone at
 * the same time"):
 *  - ringing: a big card at the top of the screen, whoever is calling, with
 *    Decline and Answer; the card itself opens the call screen;
 *  - in a call: a small green pill with the time (or "On hold") and who,
 *    which can be dragged anywhere (where it is left is kept); tapped, it
 *    opens Mute, Speaker, Hang up and Open call under it.
 * Shown only while the app's own screens are not in front (the call screen
 * is then), and only when the app may draw over other apps
 * (SYSTEM_ALERT_WINDOW, which only Truly Suite Phone's manifest asks for:
 * an app without it never shows this) and the user has not turned it off
 * (Phone settings). Without it, the call notification is the big call card
 * (CallNotifications).
 *
 * Plain Android views, built here: no Flutter engine runs for it, so it
 * shows at once, whatever the app is doing. Everything runs on the main
 * thread.
 */
object CallOverlay {
    private const val PREFS = "truly_call_overlay"
    private const val KEY_ON = "on"
    private const val KEY_X = "x"
    private const val KEY_Y = "y"

    private const val GREEN = 0xFF1E8E3E.toInt()
    private const val RED = 0xFFD93025.toInt()
    private const val CARD = 0xF2202124.toInt()
    private const val BUTTON = 0xFF3C4043.toInt()
    private const val LIT = 0xFF8AB4F8.toInt()

    private val main = Handler(Looper.getMainLooper())

    /** One of the app's activities is started (its screens are showing). */
    private var started = 0
    private var watching = false

    private var view: View? = null
    private var mode: String? = null
    private var params: WindowManager.LayoutParams? = null

    /** The pill's buttons showing. */
    private var expanded = false

    // The parts updated in place.
    private var nameText: TextView? = null
    private var timer: Chronometer? = null
    private var held: TextView? = null
    private var panel: LinearLayout? = null
    private var muteButton: TextView? = null
    private var speakerButton: TextView? = null

    /** Whether Android lets this app draw over other apps. */
    fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    /** Whether the app asks for it at all (its manifest has SYSTEM_ALERT_WINDOW). */
    fun available(context: Context): Boolean = try {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.GET_PERMISSIONS,
        )
        info.requestedPermissions?.contains(android.Manifest.permission.SYSTEM_ALERT_WINDOW) == true
    } catch (e: Exception) {
        false
    }

    /** The user's switch in Phone settings; on unless turned off. */
    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, true)

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        update(context)
    }

    /** Android's page where the user lets the app draw over other apps. */
    fun openSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${activity.packageName}"),
        )
        try {
            activity.startActivity(intent)
        } catch (e: Exception) {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    /** Follows the app's screens: hidden while they show, back when they go. */
    fun watch(app: Application) {
        if (watching) return
        watching = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                started++
                update(activity.applicationContext)
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                update(activity.applicationContext)
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /**
     * Ringing calls the user put out of the way (a quick response with
     * "Send, silence and minimize", the user asked, 2026-10-23): no card for
     * them while they ring on. By call id; forgotten once the call is gone.
     */
    private val leftRinging = mutableSetOf<String>()

    fun leaveRinging(context: Context, id: String) {
        leftRinging.add(id)
        update(context)
    }

    /**
     * [call] still ringing and put out of the way ([leaveRinging]; also
     * Decline's "Let it ring forever", the user asked, 2026-12-18): the
     * call notification leaves it out too.
     */
    fun isLeftRinging(call: Call): Boolean =
        PhoneCalls.stateOf(call) == Call.STATE_RINGING && PhoneCalls.idOf(call) in leftRinging

    /** Shows, changes or takes away what is drawn, for the calls there are now. */
    fun update(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { update(context) }
            return
        }
        val app = context.applicationContext
        leftRinging.retainAll(PhoneCalls.calls.map { PhoneCalls.idOf(it) }.toSet())
        val ringing = PhoneCalls.calls.firstOrNull {
            PhoneCalls.stateOf(it) == Call.STATE_RINGING && PhoneCalls.idOf(it) !in leftRinging
        }
        // A call under way; one still ringing is the card's, or left be.
        val live = PhoneCalls.calls.firstOrNull {
            val s = PhoneCalls.stateOf(it)
            s != Call.STATE_DISCONNECTED && s != Call.STATE_DISCONNECTING && s != Call.STATE_RINGING
        }
        val call = ringing ?: live
        if (call == null || started > 0 || !allowed(app) || !enabled(app)) {
            remove(app)
            if (call == null) expanded = false
            return
        }
        val want = if (ringing != null) "ringing" else "call"
        if (mode != want) {
            remove(app)
            try {
                if (want == "ringing") showRinging(app) else showCall(app)
                mode = want
            } catch (e: Exception) {
                // Taken back meanwhile, or refused by this phone.
                view = null
                mode = null
                return
            }
        }
        fill(app, call)
    }

    private fun remove(context: Context) {
        val v = view ?: return
        try {
            context.getSystemService(WindowManager::class.java)?.removeView(v)
        } catch (e: Exception) {
            // Already gone.
        }
        view = null
        mode = null
        params = null
        nameText = null
        timer = null
        held = null
        panel = null
        muteButton = null
        speakerButton = null
    }

    private fun who(context: Context, call: Call): String {
        val number = PhoneCalls.numberOf(call)
        return ContactNames.lookup(context, number)
            ?: call.details.callerDisplayName?.takeIf { it.isNotBlank() }
            ?: number.ifEmpty { "Unknown caller" }
    }

    private fun openCallScreen(context: Context) {
        try {
            context.startActivity(TrulyDialerPlugin.inCallIntent(context))
        } catch (e: Exception) {
            // Nothing to open it with.
        }
    }

    // ---------------------------------------------------------------- drawing

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private fun rounded(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun text(context: Context, size: Float, bold: Boolean = false, color: Int = 0xFFFFFFFF.toInt()) =
        TextView(context).apply {
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

    private fun button(context: Context, label: String, color: Int, onTap: () -> Unit) =
        text(context, 16f, bold = true).apply {
            text = label
            gravity = Gravity.CENTER
            background = rounded(color, dp(context, 28).toFloat())
            minHeight = dp(context, 56)
            setPadding(dp(context, 12), 0, dp(context, 12), 0)
            setOnClickListener { onTap() }
        }

    /** The incoming call's card, across the top. */
    private fun showRinging(context: Context) {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, dp(context, 24).toFloat())
            setPadding(dp(context, 20), dp(context, 16), dp(context, 20), dp(context, 16))
            elevation = dp(context, 8).toFloat()
            setOnClickListener { openCallScreen(context) }
        }
        card.addView(text(context, 14f, color = LIT).apply { text = "Incoming call" })
        nameText = text(context, 24f, bold = true).also { card.addView(it) }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(context, 14), 0, 0)
        }
        val half = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(
            button(context, "Decline", RED) { ringingCall()?.reject(false, null) },
            LinearLayout.LayoutParams(half).apply { marginEnd = dp(context, 8) },
        )
        row.addView(
            button(context, "Answer", GREEN) {
                ringingCall()?.answer(VideoProfile.STATE_AUDIO_ONLY)
            },
            LinearLayout.LayoutParams(half).apply { marginStart = dp(context, 8) },
        )
        card.addView(row)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
            y = dp(context, 32)
            horizontalMargin = 0.03f
        }
        context.getSystemService(WindowManager::class.java)!!.addView(card, lp)
        view = card
        params = lp
    }

    private fun ringingCall(): Call? =
        PhoneCalls.calls.firstOrNull { PhoneCalls.stateOf(it) == Call.STATE_RINGING }

    private fun liveCall(): Call? =
        PhoneCalls.calls.firstOrNull { PhoneCalls.stateOf(it) != Call.STATE_DISCONNECTED }

    /** The call going on: the pill, and its buttons when tapped. */
    @SuppressLint("ClickableViewAccessibility")
    private fun showCall(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val windows = context.getSystemService(WindowManager::class.java)!!
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_X, dp(context, 12))
            y = prefs.getInt(KEY_Y, dp(context, 120))
        }

        // Dragged anywhere by any part of it, the pill or the buttons under
        // it (the user, 2026-12-02: "i need a way to move them around as they
        // have covered up key icons at the top of my homescreen"; only the
        // pill moved it before, and nothing said so). A finger that moves
        // past the touch slop is a drag, taken from whatever button it
        // started on; one that does not is that button's tap. Kept on the
        // screen, and where it is left is remembered.
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val box = object : LinearLayout(context) {
            private var downX = 0f
            private var downY = 0f
            private var startX = 0
            private var startY = 0
            private var moved = false

            private fun begin(e: MotionEvent) {
                downX = e.rawX
                downY = e.rawY
                startX = lp.x
                startY = lp.y
                moved = false
            }

            /** True once the finger has gone far enough to be a drag. */
            private fun dragging(e: MotionEvent): Boolean {
                if (!moved && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) moved = true
                return moved
            }

            private fun follow(e: MotionEvent) {
                val screen = context.resources.displayMetrics
                lp.x = (startX + (e.rawX - downX)).toInt()
                    .coerceIn(0, (screen.widthPixels - width).coerceAtLeast(0))
                lp.y = (startY + (e.rawY - downY)).toInt()
                    .coerceIn(0, (screen.heightPixels - height).coerceAtLeast(0))
                try {
                    windows.updateViewLayout(this, lp)
                } catch (ex: Exception) {
                    // Gone meanwhile.
                }
            }

            override fun onInterceptTouchEvent(e: MotionEvent): Boolean = when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    begin(e)
                    false
                }
                MotionEvent.ACTION_MOVE -> dragging(e)
                else -> false
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    // Down on a gap between its parts: begun here.
                    MotionEvent.ACTION_DOWN -> begin(e)
                    MotionEvent.ACTION_MOVE -> if (dragging(e)) follow(e)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (moved) {
                        prefs.edit().putInt(KEY_X, lp.x).putInt(KEY_Y, lp.y).apply()
                    }
                }
                return true
            }
        }.apply { orientation = LinearLayout.VERTICAL }
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(GREEN, dp(context, 28).toFloat())
            setPadding(dp(context, 16), dp(context, 10), dp(context, 18), dp(context, 10))
            elevation = dp(context, 8).toFloat()
        }
        pill.addView(text(context, 20f).apply { text = "📞" })
        timer = Chronometer(context).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(context, 8), 0, 0, 0)
        }.also { pill.addView(it) }
        held = text(context, 18f, bold = true).apply {
            text = "On hold"
            setPadding(dp(context, 8), 0, 0, 0)
            visibility = View.GONE
        }.also { pill.addView(it) }
        nameText = text(context, 16f).apply {
            maxWidth = dp(context, 140)
            setPadding(dp(context, 10), 0, 0, 0)
        }.also { pill.addView(it) }
        // A grip, so it reads as something to drag.
        pill.addView(text(context, 18f, bold = true, color = 0xB3FFFFFF.toInt()).apply {
            text = "⋮⋮"
            setPadding(dp(context, 12), 0, 0, 0)
        })
        // A tap opens or closes the buttons.
        pill.setOnClickListener {
            expanded = !expanded
            panel?.visibility = if (expanded) View.VISIBLE else View.GONE
        }
        box.addView(pill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, dp(context, 20).toFloat())
            setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
            elevation = dp(context, 8).toFloat()
            visibility = if (expanded) View.VISIBLE else View.GONE
        }
        val gap = dp(context, 8)
        fun line(vararg views: View) = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEachIndexed { i, v ->
                addView(v, LinearLayout.LayoutParams(dp(context, 120), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) marginStart = gap
                })
            }
        }
        muteButton = button(context, "Mute", BUTTON) {
            val muted = PhoneCalls.audio?.isMuted ?: false
            PhoneCalls.service?.setMuted(!muted)
        }
        speakerButton = button(context, "Speaker", BUTTON) {
            val on = PhoneCalls.route == CallAudioState.ROUTE_SPEAKER
            PhoneCalls.setRoute(if (on) "earpiece" else "speaker", null)
        }
        val hangUp = button(context, "Hang up", RED) { liveCall()?.disconnect() }
        val open = button(context, "Open call", GREEN) { openCallScreen(context) }
        buttons.addView(line(muteButton!!, speakerButton!!))
        buttons.addView(line(hangUp, open), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = gap })
        buttons.addView(text(context, 13f, color = 0xB3FFFFFF.toInt()).apply {
            text = "Drag anywhere to move"
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = gap })
        panel = buttons
        box.addView(buttons, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = gap })

        windows.addView(box, lp)
        view = box
        params = lp
    }

    /** Who, the time, and the buttons' words, as the call is now. */
    private fun fill(context: Context, call: Call) {
        nameText?.text = who(context, call)
        val state = PhoneCalls.stateOf(call)
        val chronometer = timer
        if (chronometer != null) {
            val connected = call.details.connectTimeMillis
            val onHold = state == Call.STATE_HOLDING
            held?.visibility = if (onHold) View.VISIBLE else View.GONE
            if (!onHold && connected > 0) {
                chronometer.base = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - connected)
                chronometer.visibility = View.VISIBLE
                chronometer.start()
            } else if (!onHold) {
                // Still dialing or connecting.
                chronometer.stop()
                chronometer.visibility = View.GONE
                held?.text = "Calling…"
                held?.visibility = View.VISIBLE
            } else {
                chronometer.stop()
                chronometer.visibility = View.GONE
                held?.text = "On hold"
            }
        }
        val muted = PhoneCalls.audio?.isMuted ?: false
        muteButton?.apply {
            text = if (muted) "Unmute" else "Mute"
            background = rounded(if (muted) LIT else BUTTON, dp(context, 28).toFloat())
            setTextColor(if (muted) 0xFF202124.toInt() else 0xFFFFFFFF.toInt())
        }
        val speaker = PhoneCalls.route == CallAudioState.ROUTE_SPEAKER
        speakerButton?.apply {
            text = if (speaker) "Speaker off" else "Speaker"
            background = rounded(if (speaker) LIT else BUTTON, dp(context, 28).toFloat())
            setTextColor(if (speaker) 0xFF202124.toInt() else 0xFFFFFFFF.toInt())
        }
    }
}
