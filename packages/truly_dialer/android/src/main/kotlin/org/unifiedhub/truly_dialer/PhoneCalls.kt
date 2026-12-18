package org.unifiedhub.truly_dialer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.InCallService
import android.telecom.VideoProfile
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import java.util.IdentityHashMap
import org.unifiedhub.truly_telephony.CallEvents
import org.unifiedhub.truly_telephony.ContactBans
import org.unifiedhub.truly_telephony.ContactNames
import org.unifiedhub.truly_telephony.IncomingGates
import org.unifiedhub.truly_telephony.QuietRules
import org.unifiedhub.truly_telephony.TimedRules

/**
 * The phone's cellular calls, while this app is the default phone app.
 *
 * Android hands every call to the default phone app's [PhoneInCallService];
 * the service files them here, and the `trustedmutuals/phone` channel
 * (truly_telephony's PhoneChannel.kt, handing these calls to
 * DialerMethods.kt) reads them and drives them for the Dart in-call screen
 * (services/telephony.dart, ui/in_call_page.dart). Everything runs on the
 * main thread, where Telecom calls the service.
 *
 * truly_dialer's since the user asked, 2026-10-26 (each Play-restricted
 * permission group in one package): only an app that is the phone app
 * has this, with CALL_PHONE, READ_CALL_LOG and USE_FULL_SCREEN_INTENT. The
 * call screening it shares with texts (QuietRules, ContactBans), callers'
 * names (ContactNames) and telling our other apps of a missed call
 * (CallEvents) stay truly_telephony's.
 */
object PhoneCalls {
    private val ids = IdentityHashMap<Call, String>()
    private var nextId = 1

    /** The calls there are now, oldest first. */
    val calls = mutableListOf<Call>()

    /**
     * Hidden calls ringing now (truly_hide_block's gate, 2026-11-16): never
     * in [calls], so no screen, notification or overlay ever shows them.
     */
    val hidden: MutableSet<Call> = java.util.Collections.newSetFromMap(IdentityHashMap())

    /** The service Telecom has bound, while it has one. */
    var service: InCallService? = null

    /** Muted, and where Telecom says the sound goes (see [route]). */
    var audio: CallAudioState? = null

    /**
     * Where the call's sound really goes, as a CallAudioState route: on
     * Android 12+ the phone's communication device (what the audio system
     * plays the call through), else Telecom's [audio] route.
     *
     * Telecom's own report can stick (the user's Moto, 2026-11-21): moved
     * from Bluetooth earbuds to the speaker, it switched the sound but sat
     * waiting for the earbuds to let go, never sent a new state, and said
     * Bluetooth for the rest of the call, so the call screen ticked
     * Bluetooth with the sound on the speaker. The communication device
     * changed at once.
     */
    val route: Int
        get() {
            val told = audio?.route ?: CallAudioState.ROUTE_EARPIECE
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return told
            val am = service?.getSystemService(AudioManager::class.java) ?: return told
            val device = try {
                am.communicationDevice
            } catch (e: RuntimeException) {
                null
            } ?: return told
            return when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallAudioState.ROUTE_SPEAKER
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> CallAudioState.ROUTE_EARPIECE
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> CallAudioState.ROUTE_BLUETOOTH
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
                else -> told
            }
        }

    private val listeners = mutableSetOf<() -> Unit>()

    fun listen(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun unlisten(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun changed() {
        for (listener in listeners.toList()) listener()
    }

    fun idOf(call: Call): String = ids.getOrPut(call) { "c${nextId++}" }

    fun byId(id: String?): Call? = calls.firstOrNull { idOf(it) == id }

    fun forget(call: Call) {
        calls.remove(call)
        ids.remove(call)
    }

    @Suppress("DEPRECATION")
    fun stateOf(call: Call): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) call.details.state else call.state

    fun stateName(state: Int): String = when (state) {
        Call.STATE_NEW -> "new"
        Call.STATE_RINGING -> "ringing"
        Call.STATE_DIALING -> "dialing"
        Call.STATE_CONNECTING -> "connecting"
        Call.STATE_SELECT_PHONE_ACCOUNT -> "selectAccount"
        Call.STATE_ACTIVE -> "active"
        Call.STATE_HOLDING -> "holding"
        Call.STATE_DISCONNECTING -> "disconnecting"
        Call.STATE_DISCONNECTED -> "disconnected"
        else -> "unknown"
    }

    fun numberOf(call: Call): String = call.details.handle?.schemeSpecificPart ?: ""

    fun isIncoming(call: Call): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            call.details.callDirection == Call.Details.DIRECTION_INCOMING
        } else {
            stateOf(call) == Call.STATE_RINGING
        }

    /**
     * The Bluetooth devices the call's sound can go to (Android 9+), in the
     * order Telecom lists them, each with its name when Android lets the app
     * read it (BLUETOOTH_CONNECT on Android 12+; null otherwise) and whether
     * it is the one in use. Picked by index, since the address needs the
     * same permission.
     */
    @Suppress("MissingPermission")
    fun bluetoothDevices(): List<Map<String, Any?>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptyList()
        val state = audio ?: return emptyList()
        val active = state.activeBluetoothDevice
        return state.supportedBluetoothDevices.mapIndexed { i, device ->
            val name = try {
                device.name
            } catch (e: SecurityException) {
                null
            }
            mapOf("index" to i, "name" to name, "active" to (device == active))
        }
    }

    /**
     * Sends the call's sound to [route]: earpiece (falling back to a wired
     * headset or the earpiece, whichever there is), speaker, wired, or
     * bluetooth (the device at [index] when given, Android 9+).
     */
    fun setRoute(route: String, index: Int?) {
        val service = service ?: return
        val mask = audio?.supportedRouteMask ?: 0
        when (route) {
            "speaker" -> service.setAudioRoute(CallAudioState.ROUTE_SPEAKER)
            "wired" -> service.setAudioRoute(CallAudioState.ROUTE_WIRED_HEADSET)
            "bluetooth" -> {
                val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    audio?.supportedBluetoothDevices?.toList().orEmpty()
                } else {
                    emptyList()
                }
                val device = index?.let { devices.getOrNull(it) }
                if (device != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    service.requestBluetoothAudio(device)
                } else {
                    service.setAudioRoute(CallAudioState.ROUTE_BLUETOOTH)
                }
            }
            else -> service.setAudioRoute(
                if (mask and CallAudioState.ROUTE_EARPIECE != 0) CallAudioState.ROUTE_EARPIECE
                else CallAudioState.ROUTE_WIRED_OR_EARPIECE,
            )
        }
    }

    /** What the Dart side is told about every call, and the audio. */
    fun snapshot(context: Context): Map<String, Any?> {
        val route = when (route) {
            CallAudioState.ROUTE_SPEAKER -> "speaker"
            CallAudioState.ROUTE_BLUETOOTH -> "bluetooth"
            CallAudioState.ROUTE_WIRED_HEADSET -> "wired"
            else -> "earpiece"
        }
        val mask = audio?.supportedRouteMask ?: 0
        val routes = buildList {
            if (mask and CallAudioState.ROUTE_EARPIECE != 0) add("earpiece")
            if (mask and CallAudioState.ROUTE_SPEAKER != 0) add("speaker")
            if (mask and CallAudioState.ROUTE_BLUETOOTH != 0) add("bluetooth")
            if (mask and CallAudioState.ROUTE_WIRED_HEADSET != 0) add("wired")
        }
        return mapOf(
            "muted" to (audio?.isMuted ?: false),
            "route" to route,
            "routes" to routes,
            "bluetooth" to bluetoothDevices(),
            "calls" to calls.map { call ->
                val number = numberOf(call)
                mapOf(
                    "id" to idOf(call),
                    "number" to number,
                    "name" to (ContactNames.lookup(context, number) ?: call.details.callerDisplayName),
                    "state" to stateName(stateOf(call)),
                    "incoming" to isIncoming(call),
                    "connectedAt" to call.details.connectTimeMillis,
                    "canHold" to call.details.can(Call.Details.CAPABILITY_HOLD),
                    "disconnectReason" to call.details.disconnectCause?.description?.toString(),
                )
            },
        )
    }
}

/**
 * Bound by Telecom for every call while this app holds the dialer role.
 * Shows the in-call screen (the app's own activity, which Flutter draws) and, for a
 * call ringing in, a full-screen notification with Answer and Decline for
 * when the phone is locked or another app is in front. The ring itself is
 * Telecom's: the manifest does not claim IN_CALL_SERVICE_RINGING.
 */
class PhoneInCallService : InCallService() {
    /**
     * The screen off while the phone is at the ear: a proximity wake lock,
     * which the stock dialer holds and a third-party one must hold itself
     * (the user's phone "shut off" on a call, 2026-10-15: without it the
     * screen stays on against the cheek, and a cheek touch presses the call
     * screen's buttons). Held while a call is up and routed to the
     * earpiece; let go on speaker, a headset, Bluetooth or the call's end,
     * the screen coming back only once the sensor is clear.
     */
    private var proximity: PowerManager.WakeLock? = null

    @Suppress("DEPRECATION")
    private fun nearEar() {
        val live = PhoneCalls.calls.any {
            it.state == Call.STATE_ACTIVE || it.state == Call.STATE_DIALING || it.state == Call.STATE_CONNECTING
        }
        val earpiece = PhoneCalls.route == CallAudioState.ROUTE_EARPIECE
        if (live && earpiece) {
            if (proximity == null) {
                val pm = getSystemService(PowerManager::class.java) ?: return
                if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
                proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "truly:call").also { it.acquire() }
            }
        } else {
            proximity?.let { if (it.isHeld) it.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY) }
            proximity = null
        }
    }

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            CallNotifications.update(this@PhoneInCallService)
            CallOverlay.update(this@PhoneInCallService)
            PhoneCalls.changed()
            nearEar()
        }

        override fun onDetailsChanged(call: Call, details: Call.Details) {
            CallOverlay.update(this@PhoneInCallService)
            PhoneCalls.changed()
        }
    }

    /**
     * The sound moved (Android 12+): told like a Telecom audio change, since
     * Telecom's own can stick ([PhoneCalls.route]; the user, 2026-11-21).
     */
    private val deviceMoved: Any? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AudioManager.OnCommunicationDeviceChangedListener {
                CallNotifications.update(this)
                CallOverlay.update(this)
                PhoneCalls.changed()
                nearEar()
            }
        } else {
            null
        }

    override fun onCreate() {
        super.onCreate()
        PhoneCalls.service = this
        // The call over other apps follows whether the app's screens show.
        CallOverlay.watch(application)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(AudioManager::class.java)?.addOnCommunicationDeviceChangedListener(
                mainExecutor,
                deviceMoved as AudioManager.OnCommunicationDeviceChangedListener,
            )
        }
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(AudioManager::class.java)?.removeOnCommunicationDeviceChangedListener(
                deviceMoved as AudioManager.OnCommunicationDeviceChangedListener,
            )
        }
        proximity?.let { if (it.isHeld) it.release() }
        proximity = null
        CallNotifications.stopForeground(this)
        if (PhoneCalls.service === this) PhoneCalls.service = null
        super.onDestroy()
    }

    @android.annotation.SuppressLint("MissingPermission") // The default phone app may silence.
    override fun onCallAdded(call: Call) {
        // Do Not Disturb, or No Calls (Global): a call coming in is turned
        // down before it shows (QuietRules.kt); the phone logs it as missed.
        @Suppress("DEPRECATION")
        if (call.state == Call.STATE_RINGING && QuietRules.callsRefused(this)) {
            call.reject(false, null)
            return
        }
        // Ban Phone Calls on their contact card: turned away, and told why
        // (ContactBans.kt, 2026-10-16).
        val caller = call.details?.handle?.schemeSpecificPart
        @Suppress("DEPRECATION")
        if (call.state == Call.STATE_RINGING && ContactBans.callBanned(this, caller)) {
            call.reject(false, null)
            if (caller != null) ContactBans.replyCall(this, caller)
            return
        }
        // Blocked or hidden (truly_hide_block's gate, the user asked,
        // 2026-11-16). Blocked: turned away, nothing shown. Hidden: the
        // ringer silenced and nothing shown at all (no call screen, no
        // notification, no missed-call notice), so it rings out on their
        // side as if no one is there; the gate keeps it in the hidden log.
        @Suppress("DEPRECATION")
        if (call.state == Call.STATE_RINGING) {
            when (IncomingGates.call(this, caller, System.currentTimeMillis())) {
                "block" -> {
                    call.reject(false, null)
                    return
                }
                "hide" -> {
                    PhoneCalls.hidden.add(call)
                    try {
                        getSystemService(android.telecom.TelecomManager::class.java)?.silenceRinger()
                    } catch (e: Exception) {
                        // Not allowed after all: it rings, still unseen here.
                    }
                    return
                }
            }
        }
        // Straight to voicemail for a while, theirs or everyone's (the
        // timed rules shared by Phone, SMS and Spam Shield, TimedRules.kt;
        // the user asked, 2026-12-18): turned away before it rings, so the
        // carrier's voicemail answers, and texted the rule's reply once.
        // After Block and Hide, which give nothing away.
        @Suppress("DEPRECATION")
        if (call.state == Call.STATE_RINGING) {
            val rule = TimedRules.callRule(this, caller)
            if (rule != null) {
                call.reject(false, null)
                TimedRules.onCallTurnedAway(this, rule, caller)
                return
            }
        }
        PhoneCalls.calls.add(call)
        call.registerCallback(callback)
        // Their phone calls Silenced on their contact card (2026-10-15,
        // QuietRules.soundFor): the call shows, Telecom's ring is quieted.
        // A ringtone chosen there is the contact's own, which Telecom rings
        // itself (truly_telephony's PhoneChannel.setContactRingtone).
        // Also their calls silenced for a while (Decline's "Temporarily
        // Silence Them", the timed rule "callsilence", TimedRules.kt; the
        // user asked, 2026-12-18): the same, shown so it can be answered,
        // no ring and no vibration, a missed call if not answered.
        @Suppress("DEPRECATION")
        if (call.state == Call.STATE_RINGING &&
            (QuietRules.soundFor(this, call.details?.handle?.schemeSpecificPart, "call") == "none" ||
                TimedRules.callSilenced(this, caller))
        ) {
            try {
                getSystemService(android.telecom.TelecomManager::class.java)?.silenceRinger()
            } catch (e: Exception) {
                // Not allowed here after all: it rings as usual.
            }
        }
        CallNotifications.update(this)
        CallOverlay.update(this)
        PhoneCalls.changed()
        nearEar()
        // InCallService is one of the few things Android lets start an
        // activity from the background.
        startActivity(TrulyDialerPlugin.inCallIntent(this))
    }

    override fun onCallRemoved(call: Call) {
        // A hidden call over: no missed-call notice, no voicemail link from
        // here; the gate files it (and drops it from the call log).
        if (PhoneCalls.hidden.remove(call)) {
            IncomingGates.hiddenCallEnded(this, PhoneCalls.numberOf(call), System.currentTimeMillis())
            return
        }
        call.unregisterCallback(callback)
        // Rang out unanswered: the phone app's missed-call notice (and
        // truly_telephony's CallEvents to our voicemail app), which
        // the default phone app posts itself (the user's missed callers got
        // no voicemail link, 2026-10-24: Truly Suite Spam Blocker learns of
        // a missed call from this notice, and there was none).
        if (PhoneCalls.isIncoming(call) &&
            call.details.connectTimeMillis <= 0 &&
            call.details.disconnectCause?.code == DisconnectCause.MISSED
        ) {
            CallNotifications.missed(this, PhoneCalls.numberOf(call))
            CallEvents.missed(this, PhoneCalls.numberOf(call))
        }
        PhoneCalls.forget(call)
        CallNotifications.update(this)
        CallOverlay.update(this)
        PhoneCalls.changed()
        nearEar()
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        PhoneCalls.audio = audioState
        // Mute and Speaker on the notification and the floating call say
        // what they would do now.
        CallNotifications.update(this)
        CallOverlay.update(this)
        PhoneCalls.changed()
        nearEar()
    }
}

/** Answer, Decline and Hang up from the call notification. */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val call = PhoneCalls.byId(intent.getStringExtra(EXTRA_CALL)) ?: return
        when (intent.action) {
            ACTION_ANSWER -> {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
                context.startActivity(TrulyDialerPlugin.inCallIntent(context))
            }
            ACTION_DECLINE -> call.reject(false, null)
            // "Ring silently" (Decline's "Let it ring silently", the user
            // asked, 2026-12-18): this phone goes
            // quiet and the call's card goes, but the call is not turned
            // down; the caller hears it ring until they give up, and it is
            // then a missed call as usual.
            ACTION_LET_RING -> {
                try {
                    context.getSystemService(android.telecom.TelecomManager::class.java)?.silenceRinger()
                } catch (e: Exception) {
                    // Not allowed after all: it rings, but out of sight.
                }
                CallOverlay.leaveRinging(context, PhoneCalls.idOf(call))
                CallNotifications.update(context)
            }
            ACTION_HANG_UP -> call.disconnect()
            // From the big call notification (the user asked, 2026-10-23).
            ACTION_MUTE -> PhoneCalls.service?.setMuted(!(PhoneCalls.audio?.isMuted ?: false))
            ACTION_SPEAKER -> PhoneCalls.setRoute(
                if (PhoneCalls.route == CallAudioState.ROUTE_SPEAKER) "earpiece" else "speaker",
                null,
            )
        }
    }

    companion object {
        const val ACTION_ANSWER = "org.unifiedhub.truly_dialer.CALL_ANSWER"
        const val ACTION_DECLINE = "org.unifiedhub.truly_dialer.CALL_DECLINE"
        const val ACTION_LET_RING = "org.unifiedhub.truly_dialer.CALL_LET_RING"
        const val ACTION_HANG_UP = "org.unifiedhub.truly_dialer.CALL_HANG_UP"
        const val ACTION_MUTE = "org.unifiedhub.truly_dialer.CALL_MUTE"
        const val ACTION_SPEAKER = "org.unifiedhub.truly_dialer.CALL_SPEAKER"
        const val EXTRA_CALL = "call"
    }
}

/**
 * The one notification for calls: ringing in, or going on.
 *
 * A call going on is Android's own call card (CallStyle, the user asked,
 * 2026-10-23: "a very big notification similar to the currently playing
 * song notification" for when the app may not draw over other apps): green,
 * at the top of the notifications and kept open there, with who, the time,
 * Mute, Speaker and Hang up, and the whole card opening the call screen.
 * Android allows that card only to a foreground service, so the call
 * service runs as one for the call (type phoneCall, which only Truly Suite
 * Phone's manifest asks for); in an app without it, the plain notification
 * of before.
 */
object CallNotifications {
    private const val CHANNEL_RINGING = "calls_incoming"
    private const val CHANNEL_ONGOING = "calls_ongoing"
    private const val CHANNEL_CALL = "calls_in_progress"
    private const val CHANNEL_MISSED = "calls_missed"
    private const val ID = 7301
    private const val GREEN = 0xFF1E8E3E.toInt()

    /** The call service is a foreground service now. */
    private var foreground = false

    fun update(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannels(manager)
        // A ringing call left to ring ("Let it ring silently", a quick
        // response's minimize): no notification for it, so it rings on, out
        // of sight, until the caller gives up (then the missed-call notice).
        val shown = PhoneCalls.calls.filter { !CallOverlay.isLeftRinging(it) }
        val ringing = shown.firstOrNull { PhoneCalls.stateOf(it) == Call.STATE_RINGING }
        val live = shown.firstOrNull { PhoneCalls.stateOf(it) != Call.STATE_DISCONNECTED }
        val call = ringing ?: live
        if (call == null) {
            PhoneCalls.service?.let { stopForeground(it) }
            manager.cancel(ID)
            return
        }
        val number = PhoneCalls.numberOf(call)
        val who = ContactNames.lookup(context, number) ?: number.ifEmpty { "Unknown caller" }
        val open = PendingIntent.getActivity(
            context,
            0,
            TrulyDialerPlugin.inCallIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (ringing == null) {
            // The big call card, as a foreground service's.
            val big = try {
                bigOngoing(context, call, who, open)
            } catch (e: Exception) {
                null
            }
            if (big != null && startForeground(big)) return
            post(manager, ongoing(context, call, who, open))
            return
        }
        val notification = try {
            NotificationCompat.Builder(context, CHANNEL_RINGING)
                .setSmallIcon(android.R.drawable.sym_call_incoming)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setOngoing(true)
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .setStyle(
                    NotificationCompat.CallStyle.forIncomingCall(
                        Person.Builder().setName(who).build(),
                        action(context, CallActionReceiver.ACTION_DECLINE, call, 1),
                        action(context, CallActionReceiver.ACTION_ANSWER, call, 2),
                    ),
                )
                // Decline's "Let it ring silently" (2026-12-18); Decline here
                // stays a plain hang up.
                .addAction(0, "Ring silently", action(context, CallActionReceiver.ACTION_LET_RING, call, 6))
                .build()
        } catch (e: Exception) {
            // An older androidx or a phone that refuses CallStyle: plain.
            ongoing(context, call, who, open)
        }
        if (!post(manager, notification)) post(manager, ongoing(context, call, who, open))
    }

    /**
     * "Missed call" from [number]: Android's missed-call kind of notice,
     * the caller as a tel: person and their number in the words, so other
     * apps reading it (Truly Suite Spam Blocker's MissedCallListener) find
     * who it was. A tap opens the app. One per caller, the newest kept.
     */
    fun missed(context: Context, number: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannels(manager)
        val name = ContactNames.lookup(context, number)
        val shown = number.ifEmpty { "Unknown caller" }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(
                context,
                10,
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val caller = Person.Builder().setName(name ?: shown)
        if (number.isNotEmpty()) caller.setUri("tel:$number")
        val notice = NotificationCompat.Builder(context, CHANNEL_MISSED)
            .setSmallIcon(android.R.drawable.sym_call_missed)
            // Android's "missed_call" (NotificationCompat.CATEGORY_MISSED_CALL in
            // newer androidx).
            .setCategory("missed_call")
            .setContentTitle("Missed call")
            .setContentText(if (name != null && number.isNotEmpty()) "$name · $number" else name ?: shown)
            .addPerson(caller.build())
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .apply { if (open != null) setContentIntent(open) }
            .build()
        try {
            manager.notify(MISSED_TAG, number.hashCode(), notice)
        } catch (e: Exception) {
            // Notifications not allowed: nothing to show.
        }
    }

    /** The tag every missed-call notice is posted with ([missed]). */
    const val MISSED_TAG = "missed"

    /** Posted; false when this phone refused it (a CallStyle it does not allow). */
    private fun post(manager: NotificationManager, notification: Notification): Boolean = try {
        manager.notify(ID, notification)
        true
    } catch (e: Exception) {
        false
    }

    private fun startForeground(notification: Notification): Boolean {
        val service = PhoneCalls.service ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                service.startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            } else {
                service.startForeground(ID, notification)
            }
            foreground = true
            true
        } catch (e: Exception) {
            // Not allowed in this app (no phoneCall foreground service in its
            // manifest), or not now.
            false
        }
    }

    /** The call service a plain service again, its notification taken away. */
    fun stopForeground(service: android.app.Service) {
        if (!foreground) return
        foreground = false
        try {
            service.stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            // Not a foreground service after all.
        }
    }

    /** Android's call card for the call going on. */
    private fun bigOngoing(context: Context, call: Call, who: String, open: PendingIntent): Notification {
        val state = PhoneCalls.stateOf(call)
        val connected = call.details.connectTimeMillis
        val onHold = state == Call.STATE_HOLDING
        val muted = PhoneCalls.audio?.isMuted ?: false
        val speaker = PhoneCalls.route == CallAudioState.ROUTE_SPEAKER
        return NotificationCompat.Builder(context, CHANNEL_CALL)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setColorized(true)
            .setColor(GREEN)
            .setContentIntent(open)
            .setContentText(
                when {
                    onHold -> "On hold"
                    connected <= 0 -> "Calling…"
                    else -> null
                },
            )
            .setUsesChronometer(connected > 0 && !onHold)
            .setWhen(if (connected > 0) connected else System.currentTimeMillis())
            .setShowWhen(connected > 0 && !onHold)
            .setStyle(
                NotificationCompat.CallStyle.forOngoingCall(
                    Person.Builder().setName(who).setImportant(true).build(),
                    action(context, CallActionReceiver.ACTION_HANG_UP, call, 3),
                ),
            )
            .addAction(0, if (muted) "Unmute" else "Mute", action(context, CallActionReceiver.ACTION_MUTE, call, 4))
            .addAction(
                0,
                if (speaker) "Speaker off" else "Speaker",
                action(context, CallActionReceiver.ACTION_SPEAKER, call, 5),
            )
            .build()
    }

    private fun ongoing(context: Context, call: Call, who: String, open: PendingIntent): Notification {
        val ringing = PhoneCalls.stateOf(call) == Call.STATE_RINGING
        val builder = NotificationCompat.Builder(context, if (ringing) CHANNEL_RINGING else CHANNEL_ONGOING)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setContentTitle(who)
            .setContentText(if (ringing) "Incoming call" else "Call in progress")
            .setContentIntent(open)
        if (ringing) {
            builder.setPriority(NotificationCompat.PRIORITY_MAX)
                .setFullScreenIntent(open, true)
                .addAction(0, "Decline", action(context, CallActionReceiver.ACTION_DECLINE, call, 1))
                .addAction(0, "Ring silently", action(context, CallActionReceiver.ACTION_LET_RING, call, 6))
                .addAction(0, "Answer", action(context, CallActionReceiver.ACTION_ANSWER, call, 2))
        } else {
            builder.setUsesChronometer(call.details.connectTimeMillis > 0)
                .setWhen(call.details.connectTimeMillis)
                // Back to the call screen (the user asked, 2026-10-09).
                .addAction(0, "Open", open)
                .addAction(0, "Hang up", action(context, CallActionReceiver.ACTION_HANG_UP, call, 3))
        }
        return builder.build()
    }

    private fun action(context: Context, action: String, call: Call, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            code,
            Intent(context, CallActionReceiver::class.java)
                .setAction(action)
                .putExtra(CallActionReceiver.EXTRA_CALL, PhoneCalls.idOf(call)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun ensureChannels(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CHANNEL_RINGING) == null) {
            // Silent: Telecom plays the ringtone itself.
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_RINGING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH)
                    .apply { setSound(null, null) },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_ONGOING) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ONGOING, "Calls in progress", NotificationManager.IMPORTANCE_LOW),
            )
        }
        if (manager.getNotificationChannel(CHANNEL_MISSED) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_MISSED, "Missed calls", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        if (manager.getNotificationChannel(CHANNEL_CALL) == null) {
            // High, for the big card at the top, but silent: the call is
            // already making its sound.
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_CALL, "Call going on", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
    }
}

