package org.unifiedhub.truly_dialer

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.CallLog
import android.telecom.TelecomManager
import com.trulysuite.truly_unseen_notifications.Looking
import com.trulysuite.truly_unseen_notifications.SeenNotifications

/**
 * Missed calls seen once the app is opened (the user, 2026-11-22: "The
 * phone badges are not being removed after clicking opening the phone app
 * the badge should disappear"). The Home Screen badges each app with its
 * clearable notifications (truly_notification_access's NotificationCounts),
 * and a missed-call notice ([CallNotifications.missed], one per caller) only
 * went when it was tapped: opening the app from its icon left every one up.
 *
 * Now each time one of the app's screens comes to the front, unlocked (a
 * ringing call's screen over the lock screen is not the user looking at
 * their calls), as Android's own phone app does:
 *  - our missed-call notices are cancelled (SeenNotifications, shared with
 *    the SMS side's read conversations),
 *  - Telecom's own missed-call notice too (cancelMissedCallsNotification,
 *    allowed to the default phone app),
 *  - and the call log's missed rows are marked seen and read (NEW = 0,
 *    IS_READ = 1, with WRITE_CALL_LOG already granted; never asked for
 *    here), so other apps and the phone's own count agree.
 */
object MissedCalls {
    private var watching = false

    /** From the app's first screen on (TrulyDialerPlugin.attach). */
    fun watch(app: Application) {
        if (watching) return
        watching = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = seenIfLooking(activity)
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** [seen], unless the phone is still locked. */
    fun seenIfLooking(activity: Activity) {
        if (Looking.now(activity)) seen(activity.applicationContext)
    }

    /** Every missed call so far seen: notices off the shade, the log's rows read. */
    fun seen(context: Context) {
        SeenNotifications.cancelWhere(context) { it.tag == CallNotifications.MISSED_TAG }
        try {
            context.getSystemService(TelecomManager::class.java)?.cancelMissedCallsNotification()
        } catch (e: Exception) {
            // Not the default phone app (SecurityException): our own notices
            // went all the same.
        }
        if (context.checkSelfPermission(Manifest.permission.WRITE_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        Thread {
            try {
                context.contentResolver.update(
                    CallLog.Calls.CONTENT_URI,
                    ContentValues().apply {
                        put(CallLog.Calls.NEW, 0)
                        put(CallLog.Calls.IS_READ, 1)
                    },
                    "${CallLog.Calls.TYPE} = ${CallLog.Calls.MISSED_TYPE} AND " +
                        "(${CallLog.Calls.NEW} = 1 OR ${CallLog.Calls.IS_READ} = 0)",
                    null,
                )
            } catch (e: Exception) {
                // A call log that will not have it: the notices went still.
            }
        }.start()
    }
}
