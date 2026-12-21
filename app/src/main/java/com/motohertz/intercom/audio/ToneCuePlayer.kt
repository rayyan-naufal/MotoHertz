package com.motohertz.intercom.audio

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * Lightweight non-blocking tone cues played over [AudioManager.STREAM_VOICE_CALL] so riders hear
 * connection/mute/PTT state transitions inside TWS earbuds or speaker without looking at the screen.
 */
class ToneCuePlayer {

    enum class Cue {
        PEER_CONNECTED,
        PEER_DISCONNECTED,
        MUTED,
        UNMUTED,
        PTT_START,
        PTT_END
    }

    @Volatile
    var enabled: Boolean = true

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var toneGenerator: ToneGenerator? = null

    @Synchronized
    fun start() {
        if (thread != null) return
        val t = HandlerThread("MotoHertz-ToneCue").apply { start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        h.post {
            toneGenerator = runCatching {
                ToneGenerator(AudioManager.STREAM_VOICE_CALL, TONE_VOLUME_PERCENT)
            }.onFailure {
                Log.w(TAG, "ToneGenerator unavailable", it)
            }.getOrNull()
        }
    }

    fun play(cue: Cue) {
        if (!enabled) return
        val h = synchronized(this) { handler } ?: return
        h.post {
            val tg = toneGenerator ?: return@post
            runCatching {
                when (cue) {
                    Cue.PEER_CONNECTED -> {
                        tg.startTone(ToneGenerator.TONE_PROP_ACK, 120)
                    }

                    Cue.PEER_DISCONNECTED -> {
                        tg.startTone(ToneGenerator.TONE_PROP_NACK, 180)
                    }

                    Cue.MUTED -> {
                        tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 90)
                    }

                    Cue.UNMUTED -> {
                        tg.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
                    }

                    Cue.PTT_START -> {
                        tg.startTone(ToneGenerator.TONE_SUP_PIP, 60)
                    }

                    Cue.PTT_END -> {
                        tg.startTone(ToneGenerator.TONE_PROP_BEEP, 45)
                    }
                }
            }.onFailure {
                Log.w(TAG, "Failed to play cue $cue", it)
            }
        }
    }

    @Synchronized
    fun release() {
        val t = thread
        val h = handler
        thread = null
        handler = null
        if (h != null) {
            h.post {
                runCatching { toneGenerator?.release() }
                toneGenerator = null
                t?.quitSafely()
            }
        } else {
            runCatching { toneGenerator?.release() }
            toneGenerator = null
            t?.quitSafely()
        }
    }

    companion object {
        private const val TAG = "ToneCuePlayer"
        private const val TONE_VOLUME_PERCENT = 45
    }
}
