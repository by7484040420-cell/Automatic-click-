package com.bipin.clicker

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

/**
 * Plays a quick 2-tone chime (or optional res/raw/order_sound.*) after an order is accepted.
 * Respects NetOffPrefs.isSoundEnabled(context) and runs off the hot dispatch path.
 */
object SoundPlayer {

    private val handler = Handler(Looper.getMainLooper())

    fun playOrderSound(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        if (!force && !NetOffPrefs.isSoundEnabled(app)) return
        handler.post {
            val resId = app.resources.getIdentifier("order_sound", "raw", app.packageName)
            if (resId != 0) {
                playCustomFile(app, resId)
            } else {
                playBuiltInChime()
            }
        }
    }

    private fun playCustomFile(context: Context, resId: Int) {
        try {
            val mp = MediaPlayer.create(context, resId) ?: return playBuiltInChime()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            mp.setOnCompletionListener { it.release() }
            mp.setOnErrorListener { p, _, _ ->
                p.release()
                true
            }
            mp.start()
        } catch (_: Exception) {
            playBuiltInChime()
        }
    }

    private fun playBuiltInChime() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 95)
            tg.startTone(ToneGenerator.TONE_CDMA_PIP, 85)
            handler.postDelayed({
                runCatching { tg.startTone(ToneGenerator.TONE_PROP_ACK, 110) }
            }, 105L)
            handler.postDelayed({
                runCatching { tg.release() }
            }, 420L)
        } catch (_: Exception) {
        }
    }
}
