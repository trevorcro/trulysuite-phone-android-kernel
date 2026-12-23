package org.unifiedhub.truly_dialer

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.telecom.CallAudioState
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.unifiedhub.truly_telephony.ContactNames
import org.unifiedhub.truly_telephony.PhoneChannel

/**
 * The phone app's methods on `trustedmutuals/phone` (the user asked,
 * 2026-10-26: each Play-restricted permission group in exactly one
 * package, an app getting it only by depending on that package): placing
 * calls (CALL_PHONE), the call log (READ_CALL_LOG), driving the calls
 * Telecom hands the default phone app (PhoneCalls.kt), the call over other
 * apps (CallOverlay.kt) and the in-call announcements (CallAnnouncer.kt).
 *
 * The channel is still truly_telephony's PhoneChannel, its name unchanged
 * (services/telephony.dart calls it as before): the roles, the opening
 * action and the permission questions are answered there, and every
 * method it does not know is handed here ([PhoneChannel.dialer], set by
 * [TrulyDialerPlugin]). In an app without truly_dialer nothing is handed
 * on, PhoneChannel answers "not implemented", and Dart gets a
 * MissingPluginException (Telephony.hasDialer false): no call is placed,
 * no log read, and the manifest asks for none of those permissions.
 *
 *   placeCall(number) -> "ok" | "denied" | "failed"
 *   calls -> the snapshot PhoneCalls.snapshot makes
 *   answer / reject / hangUp / hold / unhold (id)
 *   mute(on) / speaker(on) / route(route, index) / dtmf(id, digit)
 *   askBluetooth, announce(text)
 *   callLog(limit, offset, ask) -> list of entries, null when not allowed
 *   receivedCallsSince(since) / callTotals(since)
 *   silenceRinger / unsilenceRinger / dialVoicemail
 *   inCallDone -> the in-call screen closed: stop showing over the lock screen
 *   callOverlay -> {available, allowed, on}: the call drawn over other apps
 *   setCallOverlay(on) / openOverlaySettings
 *   minimizeCall(id) -> a ringing call left ringing, the app put away
 */
object DialerMethods : PhoneChannel.Methods {
    /** The permissions a call needs, and those the call log needs. */
    val CALL_PERMISSIONS = arrayOf(Manifest.permission.CALL_PHONE)
    val LOG_PERMISSIONS = arrayOf(Manifest.permission.READ_CALL_LOG)
    val LOG_WRITE_PERMISSIONS = arrayOf(Manifest.permission.WRITE_CALL_LOG)

    override fun handle(phone: PhoneChannel, call: MethodCall, result: MethodChannel.Result): Boolean {
        val activity = phone.activity
        val id = call.argument<String>("id")
        when (call.method) {
            "placeCall" -> placeCall(phone, call.argument<String>("number") ?: "", result)
            "calls" -> result.success(PhoneCalls.snapshot(activity))
            "answer" -> control(result) { PhoneCalls.byId(id)?.answer(VideoProfile.STATE_AUDIO_ONLY) }
            "reject" -> control(result) { PhoneCalls.byId(id)?.reject(false, null) }
            "hangUp" -> control(result) { PhoneCalls.byId(id)?.disconnect() }
            "hold" -> control(result) { PhoneCalls.byId(id)?.hold() }
            "unhold" -> control(result) { PhoneCalls.byId(id)?.unhold() }
            "dtmf" -> control(result) {
                val digit = call.argument<String>("digit")?.firstOrNull() ?: return@control
                PhoneCalls.byId(id)?.apply {
                    playDtmfTone(digit)
                    stopDtmfTone()
                }
            }
            "mute" -> control(result) { PhoneCalls.service?.setMuted(call.argument<Boolean>("on") == true) }
            "speaker" -> control(result) {
                PhoneCalls.service?.setAudioRoute(
                    if (call.argument<Boolean>("on") == true) CallAudioState.ROUTE_SPEAKER
                    else CallAudioState.ROUTE_WIRED_OR_EARPIECE,
                )
            }
            "route" -> control(result) {
                PhoneCalls.setRoute(call.argument<String>("route") ?: "earpiece", call.argument<Int>("index"))
            }
            // Android 12+ shows Bluetooth device names only with
            // BLUETOOTH_CONNECT: asked for once a device with no name shows.
            "askBluetooth" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    phone.withPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT)) {
                        PhoneCalls.changed()
                        result.success(null)
                    }
                } else {
                    result.success(null)
                }
            }
            "announce" -> control(result) {
                CallAnnouncer.say(activity, call.argument<String>("text") ?: "")
            }
            "callLog" -> callLog(
                phone,
                call.argument<Int>("limit") ?: 300,
                call.argument<Int>("offset") ?: 0,
                call.argument<Boolean>("ask") != false,
                result,
            )
            // Its own key: "id" is read as a String above, for every method.
            "deleteCall" -> deleteCall(phone, (call.argument<Number>("logId") ?: 0).toLong(), result)
            "receivedCallsSince" -> receivedCallsSince(
                phone, (call.argument<Number>("since") ?: 0).toLong(), result)
            "callTotals" -> callTotals(phone, (call.argument<Number>("since") ?: 0).toLong(), result)
            "silenceRinger" -> result.success(silenceRinger(activity, true))
            "unsilenceRinger" -> result.success(silenceRinger(activity, false))
            "dialVoicemail" -> dialVoicemail(phone, result)
            "inCallDone" -> {
                TrulyDialerPlugin.showOverLockScreen(activity, false)
                result.success(null)
            }
            // The call over other apps (CallOverlay.kt, the user asked,
            // 2026-10-23).
            "callOverlay" -> result.success(
                mapOf(
                    "available" to CallOverlay.available(activity),
                    "allowed" to CallOverlay.allowed(activity),
                    "on" to CallOverlay.enabled(activity),
                ),
            )
            "setCallOverlay" -> {
                CallOverlay.setEnabled(activity, call.argument<Boolean>("on") != false)
                result.success(null)
            }
            // A quick response sent with "Send, silence and minimize"
            // (2026-10-23), or Decline's "Let it ring silently" or
            // "Temporarily Silence Them" (2026-12-18):
            // the call rings on, out of the way, its notification gone too.
            "minimizeCall" -> {
                id?.let { CallOverlay.leaveRinging(activity, it) }
                CallNotifications.update(activity)
                activity.moveTaskToBack(true)
                result.success(null)
            }
            "openOverlaySettings" -> {
                CallOverlay.openSettings(activity)
                result.success(null)
            }
            else -> return false
        }
        return true
    }

    private fun control(result: MethodChannel.Result, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // A call that ended between the tap and here: nothing to do.
        }
        result.success(null)
    }

    // ------------------------------------------------------------------ calls

    private fun placeCall(phone: PhoneChannel, number: String, result: MethodChannel.Result) {
        if (number.isBlank()) {
            result.success("failed")
            return
        }
        val activity = phone.activity
        phone.withPermissions(CALL_PERMISSIONS) {
            if (!phone.granted(CALL_PERMISSIONS)) {
                result.success("denied")
                return@withPermissions
            }
            try {
                val telecom = activity.getSystemService(TelecomManager::class.java)
                telecom!!.placeCall(Uri.fromParts("tel", number, null), Bundle())
                result.success("ok")
            } catch (e: Exception) {
                result.success("failed")
            }
        }
    }

    /**
     * Silences (or restores) the ringer for Flip To Silence, by muting the
     * ring stream. Telecom owns the ringtone of a third-party dialer, so
     * this is best effort — it quiets the ring where the phone honours a
     * ring-stream mute. Answers whether it was done.
     */
    @SuppressLint("MissingPermission") // The default phone app may.
    private fun silenceRinger(context: Context, silent: Boolean): Boolean {
        // Telecom's own way, allowed to the default phone app (the Silence
        // button, 2026-10-06); the ring-stream mute below as well, for phones
        // that ring on regardless.
        if (silent) {
            try {
                (context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).silenceRinger()
            } catch (e: Exception) {
                // Not the default phone app: the mute alone.
            }
        }
        return try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.adjustStreamVolume(
                AudioManager.STREAM_RING,
                if (silent) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                0,
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Places a call to the voicemail box. */
    private fun dialVoicemail(phone: PhoneChannel, result: MethodChannel.Result) {
        val activity = phone.activity
        phone.withPermissions(CALL_PERMISSIONS) {
            if (!phone.granted(CALL_PERMISSIONS)) {
                result.success("denied")
                return@withPermissions
            }
            try {
                val telecom = activity.getSystemService(TelecomManager::class.java)
                telecom!!.placeCall(Uri.fromParts("voicemail", "", null), Bundle())
                result.success("ok")
            } catch (e: Exception) {
                result.success("failed")
            }
        }
    }

    // --------------------------------------------------------------- call log

    /**
     * How many calls came in after [since] (milliseconds), answered or
     * not: the Phone icon's red badge, counting since the Phone place was
     * last opened (the user asked, 2026-10-07). Never asks for permission:
     * without it, null.
     */
    private fun receivedCallsSince(phone: PhoneChannel, since: Long, result: MethodChannel.Result) {
        val activity = phone.activity
        // Only as the default phone app (Google Play, 2026-10-29).
        if (!phone.isDefaultDialer() || !phone.granted(LOG_PERMISSIONS)) {
            result.success(null)
            return
        }
        Thread {
            val count = try {
                activity.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls._ID),
                    "${CallLog.Calls.DATE} > ? AND ${CallLog.Calls.TYPE} IN (" +
                        "${CallLog.Calls.INCOMING_TYPE}, ${CallLog.Calls.MISSED_TYPE}, " +
                        "${CallLog.Calls.REJECTED_TYPE}, ${CallLog.Calls.VOICEMAIL_TYPE})",
                    arrayOf(since.toString()),
                    null,
                )?.use { it.count }
            } catch (e: Exception) {
                null
            }
            activity.runOnUiThread { result.success(count) }
        }.start()
    }

    /**
     * [ask] false for a read in the background (PhoneCallHistory, on every
     * resume): only when already allowed. Asking each time put Android's
     * permission screen up and down over and over in an app that could
     * never be allowed (Truly Suite SMS had no READ_CALL_LOG), and each
     * resume read again: the system bars flashed and the phone slowed
     * (the user saw it, 2026-10-12).
     */
    private fun callLog(phone: PhoneChannel, limit: Int, offset: Int, ask: Boolean, result: MethodChannel.Result) {
        val activity = phone.activity
        // Neither read nor asked for unless this is the default phone app
        // (Google Play's call log policy; the user asked, 2026-10-29): a
        // permission granted while it was stays granted after it is not.
        if (!phone.isDefaultDialer()) {
            result.success(null)
            return
        }
        if (!ask && !phone.granted(LOG_PERMISSIONS)) {
            result.success(null)
            return
        }
        phone.withPermissions(LOG_PERMISSIONS) {
            if (!phone.granted(LOG_PERMISSIONS)) {
                result.success(null)
                return@withPermissions
            }
            Thread {
                val entries = mutableListOf<Map<String, Any?>>()
                try {
                    activity.contentResolver.query(
                        CallLog.Calls.CONTENT_URI,
                        arrayOf(
                            CallLog.Calls._ID,
                            CallLog.Calls.NUMBER,
                            CallLog.Calls.CACHED_NAME,
                            CallLog.Calls.TYPE,
                            CallLog.Calls.DATE,
                            CallLog.Calls.DURATION,
                        ),
                        null,
                        null,
                        "${CallLog.Calls.DATE} DESC",
                    )?.use { cursor ->
                        // The first [offset] skipped: a page at a time
                        // (the Hub's newest first, 2026-10-21).
                        if (offset > 0 && !cursor.move(offset)) return@use
                        while (cursor.moveToNext() && entries.size < limit) {
                            val number = cursor.getString(1) ?: ""
                            entries.add(
                                mapOf(
                                    "id" to cursor.getLong(0),
                                    "number" to number,
                                    "name" to (cursor.getString(2)?.ifEmpty { null }
                                        ?: ContactNames.lookup(activity, number)),
                                    "type" to when (cursor.getInt(3)) {
                                        CallLog.Calls.INCOMING_TYPE -> "incoming"
                                        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                                        CallLog.Calls.MISSED_TYPE -> "missed"
                                        CallLog.Calls.REJECTED_TYPE -> "rejected"
                                        CallLog.Calls.BLOCKED_TYPE -> "blocked"
                                        CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
                                        else -> "other"
                                    },
                                    "date" to cursor.getLong(4),
                                    "duration" to cursor.getLong(5),
                                ),
                            )
                        }
                    }
                } catch (e: Exception) {
                    // Unreadable log: whatever was read so far.
                }
                activity.runOnUiThread { result.success(entries) }
            }.start()
        }
    }

    /**
     * Deletes one call from the phone's call log (the user asked, 2026-11-04),
     * asked for at the moment of use and only as the default phone app, as
     * [callLog]. Answers whether it went.
     */
    private fun deleteCall(phone: PhoneChannel, id: Long, result: MethodChannel.Result) {
        val activity = phone.activity
        if (id <= 0 || !phone.isDefaultDialer()) {
            result.success(false)
            return
        }
        phone.withPermissions(LOG_WRITE_PERMISSIONS) {
            if (!phone.granted(LOG_WRITE_PERMISSIONS)) {
                result.success(false)
                return@withPermissions
            }
            Thread {
                val gone = try {
                    activity.contentResolver.delete(
                        CallLog.Calls.CONTENT_URI,
                        "${CallLog.Calls._ID} = ?",
                        arrayOf(id.toString()),
                    ) > 0
                } catch (e: Exception) {
                    false
                }
                activity.runOnUiThread { result.success(gone) }
            }.start()
        }
    }

    /**
     * Every answered call since [since] (ms), as [number, date, seconds]:
     * the Hub's Monthly Summary (the user asked, 2026-10-07) totals them per
     * contact per month. Null when the log may not be read.
     */
    private fun callTotals(phone: PhoneChannel, since: Long, result: MethodChannel.Result) {
        val activity = phone.activity
        phone.withPermissions(LOG_PERMISSIONS) {
            if (!phone.granted(LOG_PERMISSIONS)) {
                result.success(null)
                return@withPermissions
            }
            Thread {
                val rows = mutableListOf<List<Any>>()
                try {
                    activity.contentResolver.query(
                        CallLog.Calls.CONTENT_URI,
                        arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION),
                        "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DURATION} > 0",
                        arrayOf(since.toString()),
                        null,
                    )?.use { cursor ->
                        while (cursor.moveToNext()) {
                            rows.add(listOf(cursor.getString(0) ?: "", cursor.getLong(1), cursor.getLong(2)))
                        }
                    }
                } catch (e: Exception) {
                    // Unreadable log: whatever was read so far.
                }
                activity.runOnUiThread { result.success(rows) }
            }.start()
        }
    }
}
