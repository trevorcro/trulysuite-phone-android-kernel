package com.trulysuite.truly_ringtones

import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * Do Not Disturb set to one [filter] for a while and put back as it was
 * after, the one copy of it (2026-11-22): [DndLift] holds it at "all"
 * while something rings (alarms, Find Your Device, DND override), and
 * truly_music's player holds it at "alarms only" while a song plays ("Silence
 * all notifications when playing"). Android lets only an app with Do Not
 * Disturb access change it; without that nothing is done.
 *
 * What it was is kept in prefs ([prefsName] / [key]), not in memory, so a
 * crash, or the process killed while it was held, is put right by the next
 * [restore] (the Media Player left "Do Not Disturb (Truly Suite Media
 * Player)" on with nothing playing, the user, 2026-11-22).
 *
 * Android 15 and later, for an app built for it ([ownModeOnly]):
 * setInterruptionFilter no longer touches the user's own Do Not Disturb;
 * it only switches the app's own mode, "Do Not Disturb (<app>)", on (any
 * filter but "all") or off ("all"). [restore] there always switches our
 * own mode off, one an earlier hold left on included; the user's own is
 * never touched.
 *
 * Call it from the main thread.
 */
class DndHold(
    private val prefsName: String,
    private val key: String,
    private val filter: Int,
) {
    companion object {
        /** Android 15+ for an app targeting it: only the app's own mode can be switched. */
        fun ownModeOnly(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 35 && context.applicationInfo.targetSdkVersion >= 35

        /** Whether the app may change Do Not Disturb (Android's "Do Not Disturb access"). */
        fun allowed(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
            return context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    /** Whether a [hold] has not been put back yet (this run or an earlier one). */
    fun holding(context: Context): Boolean = prefs(context).contains(key)

    /** Do Not Disturb at [filter], what it was kept for [restore]. */
    fun hold(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || !manager.isNotificationPolicyAccessGranted) return
        val prefs = prefs(context)
        // Already held by one never put back: keep the user's own.
        if (!prefs.contains(key)) prefs.edit().putInt(key, manager.currentInterruptionFilter).commit()
        try {
            manager.setInterruptionFilter(filter)
        } catch (e: Exception) {
            // Access taken away just now (or a work profile): as it was.
        }
    }

    /** Put back as it was before [hold]; on Android 15+ our own mode always off. */
    fun restore(context: Context) {
        val prefs = prefs(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (ownModeOnly(context)) {
            prefs.edit().remove(key).apply()
            try {
                if (manager?.isNotificationPolicyAccessGranted == true) {
                    manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                }
            } catch (e: Exception) {
                // Access taken away: nothing of ours to switch off.
            }
            return
        }
        if (!prefs.contains(key)) return
        val before = prefs.getInt(key, NotificationManager.INTERRUPTION_FILTER_ALL)
        prefs.edit().remove(key).apply()
        manager ?: return
        try {
            // Put back only while it is still as the hold left it: one the
            // user changed meanwhile is theirs.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && manager.isNotificationPolicyAccessGranted &&
                manager.currentInterruptionFilter == filter
            ) {
                manager.setInterruptionFilter(before)
            }
        } catch (e: Exception) {
            // Access taken away: Do Not Disturb stays as the user left it.
        }
    }
}
