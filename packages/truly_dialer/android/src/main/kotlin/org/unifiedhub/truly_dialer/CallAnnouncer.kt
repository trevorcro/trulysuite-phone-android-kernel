package org.unifiedhub.truly_dialer

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log

/**
 * Something said to the user during a phone call, on the call's own audio
 * (earpiece, or the speaker when it is on): a ding, then the words, spoken
 * by the phone's text-to-speech. "Enforce Call Limit" uses it 30 seconds
 * before the limit ends the call (the user asked, 2026-10-05). Only this
 * phone hears it; an app cannot put sound into a cellular call.
 */
object CallAnnouncer {
    private const val TAG = "CallAnnouncer"

    fun say(context: Context, text: String) {
        val app = context.applicationContext
        try {
            dings()
        } catch (e: Exception) {
            Log.w(TAG, "tone", e)
        }
        if (text.isBlank()) return
        // The words after the ding.
        Handler(Looper.getMainLooper()).postDelayed({ speak(app, text) }, 700)
    }

    /**
     * Two soft dings, lower than Android's own double beep (the user asked,
     * 2026-10-17: lower pitched): A5 then E5, each fading out, on the call's
     * audio.
     */
    private fun dings() {
        val rate = 22050
        val notes = doubleArrayOf(880.0, 659.25)
        val each = (rate * 0.18).toInt()
        val gap = (rate * 0.06).toInt()
        val pcm = ShortArray(notes.size * (each + gap))
        for ((n, hz) in notes.withIndex()) {
            val start = n * (each + gap)
            for (i in 0 until each) {
                val t = i.toDouble() / rate
                val fade = minOf(1.0, t / 0.005) * Math.exp(-t * 14)
                val s = Math.sin(2 * Math.PI * hz * t) + 0.3 * Math.sin(4 * Math.PI * hz * t)
                pcm[start + i] = (0.45 * 32767 * fade * s / 1.3).toInt().toShort()
            }
        }
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(android.media.AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        track.write(pcm, 0, pcm.size)
        track.play()
        // Released once the dings have played.
        Handler(Looper.getMainLooper()).postDelayed({ track.release() }, 800)
    }

    private fun speak(context: Context, text: String) {
        var tts: TextToSpeech? = null
        tts = TextToSpeech(context) { status ->
            val engine = tts ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                engine.shutdown()
                return@TextToSpeech
            }
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onDone(utteranceId: String?) {
                    engine.shutdown()
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    engine.shutdown()
                }
            })
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "call-announce")
        }
    }
}
