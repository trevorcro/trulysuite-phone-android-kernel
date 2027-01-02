package org.unifiedhub.truly_dialer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.PluginRegistry
import org.unifiedhub.truly_telephony.PhoneChannel
import org.unifiedhub.truly_telephony.TrulyTelephonyPlugin

/**
 * Being the phone's default phone app, as a plugin (truly_dialer; the user
 * asked, 2026-10-26: each Play-restricted permission group lives in exactly
 * one package, and an app gets it only by depending on that package).
 * Google Play allows CALL_PHONE's calls, READ_CALL_LOG and
 * USE_FULL_SCREEN_INTENT only to the phone's default phone app (or an
 * alarm app), so they are this package's manifest's alone: Truly Suite
 * Phone (through truly_phone) has it; the Hub, the SMS App and Spam Blocker
 * do not, and have none of those permissions with nothing to take out.
 *
 *   trustedmutuals/phone             truly_telephony's PhoneChannel; the
 *                                    calls and the call log answered by
 *                                    [DialerMethods] (PhoneChannel.dialer)
 *   trustedmutuals/phone/calls       a snapshot each time calls change
 *                                    (PhoneCalls.kt), registered here
 *
 * The channel names are those All In One's MainActivity has, so the Dart
 * side (truly_telephony's Telephony) is unchanged. truly_telephony's own
 * plugin still answers the roles, the opening action and the permission
 * questions. Its Kotlin is on this one's classpath: Flutter's Gradle plugin
 * adds a plugin's plugin dependencies (truly_dialer's pubspec names
 * truly_telephony) as Android dependencies of its own.
 */
class TrulyDialerPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.NewIntentListener {

    companion object {
        /**
         * Dart's listener, kept for the process: All In One's windows make
         * this channel again with each window (PlaceWindows.kt), and Dart
         * listens only once.
         */
        private var sink: EventChannel.EventSink? = null

        const val EVENTS = "trustedmutuals/phone/calls"

        /** The app's screen for a call going on (All In One's MainActivity.inCallIntent). */
        fun inCallIntent(context: Context): Intent =
            TrulyTelephonyPlugin.launchIntent(context).putExtra(TrulyTelephonyPlugin.EXTRA_IN_CALL, true)

        /** A call's screen shows over the lock screen and wakes the phone, only while there is one. */
        fun showOverLockScreen(activity: Activity, on: Boolean) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                activity.setShowWhenLocked(on)
                activity.setTurnScreenOn(on)
            }
        }
    }

    private var binding: ActivityPluginBinding? = null
    private var events: EventChannel? = null
    private var onCalls: (() -> Unit)? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        // The phone app's methods, answered on truly_telephony's channel.
        PhoneChannel.dialer = DialerMethods
        val context = engine.applicationContext
        val listener: () -> Unit = { sink?.success(PhoneCalls.snapshot(context)) }
        onCalls = listener
        events = EventChannel(engine.binaryMessenger, EVENTS).also {
            it.setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                    sink = events
                    PhoneCalls.listen(listener)
                    listener()
                }

                override fun onCancel(arguments: Any?) {
                    PhoneCalls.unlisten(listener)
                    sink = null
                }
            })
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        events?.setStreamHandler(null)
        events = null
        onCalls?.let { PhoneCalls.unlisten(it) }
        onCalls = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() = detach()

    override fun onDetachedFromActivity() = detach()

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addOnNewIntentListener(this)
        // From the app's first screen on, so the call over other apps knows
        // whether the app is showing (CallOverlay.kt, 2026-10-23).
        CallOverlay.watch(binding.activity.application)
        val activity = binding.activity
        // Opening the app sees the missed calls: their notices (and the Home
        // Screen's badge) go (MissedCalls.kt, 2026-11-22). Now as well, in
        // case this screen was resumed before the watch began.
        MissedCalls.watch(activity.application)
        MissedCalls.seenIfLooking(activity)
        if (activity.intent?.getBooleanExtra(TrulyTelephonyPlugin.EXTRA_IN_CALL, false) == true) {
            showOverLockScreen(activity, true)
        }
    }

    private fun detach() {
        binding?.removeOnNewIntentListener(this)
        binding = null
    }

    /** Opened again for a call: over the lock screen. The action itself is PhoneChannel's. */
    override fun onNewIntent(intent: Intent): Boolean {
        if (intent.getBooleanExtra(TrulyTelephonyPlugin.EXTRA_IN_CALL, false)) {
            binding?.activity?.let { showOverLockScreen(it, true) }
        }
        return false
    }
}

/**
 * The phone role's own door: Android offers the default phone app only to
 * an app with an activity for DIAL (with and without a tel: number). A
 * plugin cannot put intent filters on the app's launcher activity, so this
 * one has them and hands each intent on, as it came, to the app's own
 * screen, where truly_telephony's PhoneChannel reads it (actionOf). No
 * window of its own. truly_telephony's TelephonyLinkActivity until
 * 2026-10-26, now here with the rest of being the phone app; truly_sms's
 * SmsLinkActivity is the SMS role's (SENDTO sms:).
 */
class DialLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val came = intent
        val onward = TrulyTelephonyPlugin.launchIntent(this).apply {
            action = came?.action
            data = came?.data
            came?.extras?.let { putExtras(it) }
        }
        try {
            startActivity(onward)
        } finally {
            finish()
        }
    }
}
