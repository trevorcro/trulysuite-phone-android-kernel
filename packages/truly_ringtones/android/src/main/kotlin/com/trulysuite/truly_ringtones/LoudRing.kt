package com.trulysuite.truly_ringtones

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * A sound rung as loud as the phone goes, for a service to own (Find Your
 * Device's ring, the user asked 2026-11-09): on the alarm stream, which
 * silent mode does not mute and Do Not Disturb lets through by default,
 * with that stream raised to its top and put back as it was afterwards,
 * looping, vibrating, and keeping the phone awake while it rings.
 *
 * After truly_alarms' AlarmRingService, which still has its own copy of
 * the player (see packages/CLAUDE.md, To tidy): no app builds truly_alarms
 * today, so it was left as it is rather than changed unchecked. Its Do
 * Not Disturb lift is [DndLift] here, which it calls.
 *
 * Not thread-safe: call it from the main thread.
 */
/**
 * Do Not Disturb lifted while something rings and put back as it was
 * after (moved here from truly_alarms' AlarmRingService, 2026-11-10, for
 * Find Your Device's ring too: the user asked that the ring "supersede"
 * Do Not Disturb). Android lets only an app with Do Not Disturb access
 * change it ([allowed]); without it the alarm stream still plays, except
 * under "Total silence". What it was is kept in prefs, so a crash mid-ring
 * is put right by the next [restore].
 */
object DndLift {
    /** The hold itself (DndHold.kt, 2026-11-22: shared with truly_music's "Silence all notifications when playing"). */
    private val hold = DndHold("alarm_ring", "dndBefore", NotificationManager.INTERRUPTION_FILTER_ALL)

    /** Whether the app may change Do Not Disturb (Android's "Do Not Disturb access"). */
    fun allowed(context: Context): Boolean = DndHold.allowed(context)

    /** Android's page where Do Not Disturb access is given. */
    fun openSettings(context: Context): Boolean = try {
        context.startActivity(
            android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    } catch (e: Exception) {
        false
    }

    /**
     * Android 15 and later, for an app built for it ([DndHold.ownModeOnly]):
     * setInterruptionFilter no longer touches the user's own Do Not
     * Disturb; it only switches the app's own mode. Lifting the user's is
     * then impossible, and putting back what was before turned that mode
     * ON and left it on (the user, 2026-11-22, after Truly Locate's ring
     * was stopped: "Do Not Disturb (Truly Locate) On · Managed by Truly
     * Locate"). There, nothing is lifted (the ring's alarm stream still
     * sounds through everything but Total silence), and [restore] only
     * switches our own mode off.
     */
    fun lift(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || !manager.isNotificationPolicyAccessGranted) return
        if (DndHold.ownModeOnly(context)) return
        val filter = manager.currentInterruptionFilter
        if (filter == NotificationManager.INTERRUPTION_FILTER_ALL ||
            filter == NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        ) return
        hold.hold(context)
    }

    fun restore(context: Context) = hold.restore(context)
}

class LoudRing(context: Context) {
    companion object {
        /** How long [dong]'s one strike sounds, its tail included. */
        const val DONG_MILLIS = 3200L
        private const val RATE = 44100
    }

    private val context = context.applicationContext
    private var player: MediaPlayer? = null
    private var track: AudioTrack? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var focus: AudioFocusRequest? = null
    private var volumeBefore: Int? = null
    private val main = Handler(Looper.getMainLooper())
    private var dongDone: Runnable? = null

    val ringing: Boolean get() = player != null || vibrator != null || track != null

    /**
     * Find Your Device's Loud Ping (the user asked, 2026-11-16: "makes 1
     * loud dong sound"): ONE bell strike, made here (no sound file), on the
     * alarm stream set to [volume] of its top (the sender's choice, 0.1-1),
     * with Do Not Disturb lifted as a ring does, then everything put back
     * as it was by itself; [onDone] is told on the main thread once it is.
     * No vibration, no loop.
     */
    fun dong(volume: Float = 1f, onDone: (() -> Unit)? = null) {
        stop()
        wakeLock = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "truly:loud_dong")
            ?.apply {
                setReferenceCounted(false)
                acquire(DONG_MILLIS + 2000)
            }
        DndLift.lift(context)
        loudest(volume.coerceIn(0.1f, 1f))
        requestFocus()
        try {
            val pcm = dongPcm()
            val made = AudioTrack.Builder()
                .setAudioAttributes(alarmAttributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            made.write(pcm, 0, pcm.size)
            made.play()
            track = made
        } catch (e: Exception) {
            // No audio track to be had: put everything back at once.
        }
        val done = Runnable {
            dongDone = null
            stop()
            onDone?.invoke()
        }
        dongDone = done
        main.postDelayed(done, if (track == null) 0L else DONG_MILLIS + 200)
    }

    /**
     * One church-bell "dong": a low strike (A3, 220 Hz) with a bell's
     * partials (hum, prime, minor third, fifth, octave and two upper ones),
     * each dying away at its own rate after a 4 ms attack, as loud as 16 bits
     * go at its peak.
     */
    private fun dongPcm(): ShortArray {
        val base = 220.0
        // Ratio to the strike note, loudness, seconds to fall to about a third.
        val partials = arrayOf(
            doubleArrayOf(0.5, 0.45, 1.6),
            doubleArrayOf(1.0, 1.0, 1.1),
            doubleArrayOf(1.19, 0.5, 0.7),
            doubleArrayOf(1.5, 0.35, 0.6),
            doubleArrayOf(2.0, 0.5, 0.5),
            doubleArrayOf(2.74, 0.25, 0.3),
            doubleArrayOf(4.07, 0.15, 0.2),
        )
        val count = (RATE * DONG_MILLIS / 1000).toInt()
        val wave = DoubleArray(count)
        var peak = 0.0
        for (i in 0 until count) {
            val t = i.toDouble() / RATE
            var v = 0.0
            for (p in partials) {
                v += p[1] * Math.exp(-t / p[2]) * Math.sin(2 * Math.PI * base * p[0] * t)
            }
            val attack = if (t < 0.004) t / 0.004 else 1.0
            // The last 150 ms faded to nothing, so the end makes no click.
            val tail = ((DONG_MILLIS / 1000.0 - t) / 0.15).coerceIn(0.0, 1.0)
            v *= attack * tail
            wave[i] = v
            if (Math.abs(v) > peak) peak = Math.abs(v)
        }
        val scale = if (peak > 0) 32000.0 / peak else 0.0
        return ShortArray(count) { (wave[it] * scale).toInt().toShort() }
    }

    private val alarmAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /**
     * Rings [uri] (null: the phone's alarm sound, else its ringtone or
     * notification sound) until [stop], keeping the phone awake for at most
     * [maxMillis].
     */
    fun start(uri: Uri? = null, maxMillis: Long = 10 * 60_000L) {
        stop()
        wakeLock = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "truly:loud_ring")
            ?.apply {
                setReferenceCounted(false)
                acquire(maxMillis)
            }
        // Do Not Disturb lifted while it rings, when the app may (the user
        // asked, 2026-11-10: the ring supersedes Do Not Disturb).
        DndLift.lift(context)
        loudest()
        requestFocus()
        play(uri)
        vibrate()
    }

    /** Stops the sound and the vibration, lets the phone sleep and puts the volume back. */
    fun stop() {
        player?.let {
            try { it.stop() } catch (e: Exception) {}
            it.release()
        }
        player = null
        dongDone?.let { main.removeCallbacks(it) }
        dongDone = null
        track?.let {
            try { it.stop() } catch (e: Exception) {}
            it.release()
        }
        track = null
        vibrator?.cancel()
        vibrator = null
        val audio = context.getSystemService(AudioManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focus?.let { audio?.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audio?.abandonAudioFocus(null)
            }
        } catch (e: Exception) {}
        focus = null
        volumeBefore?.let {
            try { audio?.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) } catch (e: Exception) {}
        }
        volumeBefore = null
        DndLift.restore(context)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    /**
     * The alarm stream at [share] of its top (its top for a ring; a Loud
     * Ping's sender may choose less), what it was kept for [stop].
     */
    private fun loudest(share: Float = 1f) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        try {
            val before = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            val top = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val wanted = Math.ceil(top * share.toDouble()).toInt().coerceIn(1, top)
            if (before != wanted) {
                volumeBefore = before
                audio.setStreamVolume(AudioManager.STREAM_ALARM, wanted, 0)
            }
        } catch (e: Exception) {
            // A phone that will not let its volume be set: it rings as loud as it is.
        }
    }

    private fun play(uri: Uri?) {
        val candidates = listOfNotNull(
            uri,
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM),
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE),
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_NOTIFICATION),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
        ).distinct()
        for (candidateUri in candidates) {
            val candidate = MediaPlayer()
            try {
                candidate.setAudioAttributes(alarmAttributes)
                candidate.setDataSource(context, candidateUri)
                candidate.isLooping = true
                candidate.setVolume(1f, 1f)
                candidate.prepare()
                candidate.start()
                player = candidate
                return
            } catch (e: Exception) {
                // A sound since deleted, or one this app may not read: the next.
                candidate.release()
            }
        }
    }

    private fun requestFocus() {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(alarmAttributes)
                    .build()
                    .also { audio.requestAudioFocus(it) }
            } else {
                @Suppress("DEPRECATION")
                audio.requestAudioFocus(null, AudioManager.STREAM_ALARM, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
        } catch (e: Exception) {
            // Music keeps playing under it; it still rings.
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            context.getSystemService(Vibrator::class.java)
        } ?: return
        if (!vib.hasVibrator()) return
        vibrator = vib
        val pattern = longArrayOf(0, 800, 600)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createWaveform(pattern, 0), alarmAttributes)
            } else {
                vib.vibrate(pattern, 0, alarmAttributes)
            }
        } catch (e: Exception) {
            // No vibration; the sound still plays.
        }
    }
}
