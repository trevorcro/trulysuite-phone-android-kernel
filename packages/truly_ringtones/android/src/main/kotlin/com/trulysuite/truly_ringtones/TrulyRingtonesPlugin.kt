package com.trulysuite.truly_ringtones

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry

/**
 * The phone's own sounds for the Truly apps (truly_ringtones, the user
 * asked 2026-10-24: a chat's own message sound, and a real ringtone on the
 * in-app call screen), after truly_hub's RingtoneChannel (All In One's
 * MainActivity's), on a channel of its own so an app may have both:
 *
 *   trulysuite/ringtones
 *     pick({current?, ringtone}) -> {uri, title}, or null when backed out of
 *     play({uri?, ringtone})     -> plays it once (the default for null);
 *                                   a ringtone stops after a few seconds
 *     ring({uri?})               -> rings a ringtone (the default for null)
 *                                   over and over until stop
 *     stop()                     -> stops whatever plays
 *
 * Needs no permission.
 */
class TrulyRingtonesPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.ActivityResultListener {
    companion object {
        const val CHANNEL = "trulysuite/ringtones"
        const val CODE = 6527
    }

    private var channel: MethodChannel? = null
    private var app: Context? = null
    private var binding: ActivityPluginBinding? = null

    /** The Dart call waiting on the phone's sound list, if it is open. */
    private var pending: MethodChannel.Result? = null

    /** The sound playing now, stopped when another starts. */
    private var playing: Ringtone? = null

    /** Whether [playing] rings until stopped (played again as it ends). */
    private var ringing = false

    private val main = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        app = engine.applicationContext
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "pick" -> pick(
                        call.argument<String>("current"),
                        call.argument<Boolean>("ringtone") == true,
                        result,
                    )
                    "play" -> {
                        play(call.argument<String>("uri"), call.argument<Boolean>("ringtone") == true)
                        result.success(null)
                    }
                    "ring" -> {
                        ring(call.argument<String>("uri"))
                        result.success(null)
                    }
                    "stop" -> {
                        stop()
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        stop()
        channel?.setMethodCallHandler(null)
        channel = null
        app = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() = detach()

    override fun onDetachedFromActivity() = detach()

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addActivityResultListener(this)
    }

    private fun detach() {
        binding?.removeActivityResultListener(this)
        binding = null
    }

    private fun pick(current: String?, ringtone: Boolean, result: MethodChannel.Result) {
        val activity = binding?.activity
        if (pending != null || activity == null) {
            result.success(null)
            return
        }
        pending = result
        val type = if (ringtone) RingtoneManager.TYPE_RINGTONE else RingtoneManager.TYPE_NOTIFICATION
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, type)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, current?.let { Uri.parse(it) })
        }
        try {
            activity.startActivityForResult(intent, CODE)
        } catch (e: Exception) {
            pending = null
            result.success(null)
        }
    }

    private fun sound(uri: String?, type: Int, usage: Int): Ringtone? {
        val context = app ?: return null
        val target = uri?.let { Uri.parse(it) } ?: RingtoneManager.getDefaultUri(type)
        return RingtoneManager.getRingtone(context, target)?.also {
            it.audioAttributes = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        }
    }

    /**
     * Plays [uri] once, or the phone's default sound for null. A ringtone
     * is a call's, played to hear it when chosen: stopped after a few
     * seconds.
     */
    private fun play(uri: String?, ringtone: Boolean) {
        try {
            stop()
            val type = if (ringtone) RingtoneManager.TYPE_RINGTONE else RingtoneManager.TYPE_NOTIFICATION
            val played = sound(uri, type, AudioAttributes.USAGE_NOTIFICATION)?.also { it.play() }
            playing = played
            if (ringtone && played != null) {
                main.postDelayed({
                    if (playing === played) stop()
                }, 5_000)
            }
        } catch (e: Exception) {
            // A sound is a nicety; the message has arrived regardless.
        }
    }

    /**
     * Rings [uri] (the phone's default ringtone for null) as a call rings,
     * over and over, until [stop]: looping where Android can (9 and
     * later), else started again as it ends.
     */
    private fun ring(uri: String?) {
        try {
            stop()
            val rung = sound(uri, RingtoneManager.TYPE_RINGTONE,
                AudioAttributes.USAGE_NOTIFICATION_RINGTONE) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) rung.isLooping = true
            rung.play()
            playing = rung
            ringing = true
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) keepRinging(rung)
        } catch (e: Exception) {
            // The call screen still shows; it rings without a sound.
        }
    }

    private fun keepRinging(rung: Ringtone) {
        main.postDelayed({
            if (!ringing || playing !== rung) return@postDelayed
            if (!rung.isPlaying) rung.play()
            keepRinging(rung)
        }, 1_000)
    }

    private fun stop() {
        ringing = false
        try {
            playing?.stop()
        } catch (e: Exception) {
            // Already stopped.
        }
        playing = null
    }

    /** True when the result was the sound list's. */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != CODE) return false
        val waiting = pending
        pending = null
        val picked = if (resultCode == Activity.RESULT_OK && data != null) {
            @Suppress("DEPRECATION")
            data.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        } else {
            null // Backed out of.
        }
        if (picked == null) {
            waiting?.success(null)
        } else {
            val context = binding?.activity ?: app
            val title = try {
                context?.let { RingtoneManager.getRingtone(it, picked)?.getTitle(it) }
            } catch (e: Exception) {
                null
            }
            waiting?.success(mapOf("uri" to picked.toString(), "title" to title))
        }
        return true
    }
}
