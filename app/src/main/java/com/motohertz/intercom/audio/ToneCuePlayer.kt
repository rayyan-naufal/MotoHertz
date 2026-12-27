package com.motohertz.intercom.audio

import com.motohertz.intercom.core.AudioMixer
import com.motohertz.intercom.domain.EarconType

/**
 * Thin compatibility delegator over [EarconPlayer] retained until Phase 3 migrates
 * `IntercomService` directly to [AudioEngine.playEarcon] / [EarconPlayer].
 *
 * Eliminates v0.2.0's harsh DTMF `ToneGenerator` and idle `HandlerThread` immediately while
 * preserving exact v0.2.0 method signatures.
 */
@Deprecated(
    message = "Replaced by EarconPlayer + AudioMixer; thin compat shim kept until Phase 3 removes it from IntercomService",
    replaceWith = ReplaceWith("EarconPlayer")
)
class ToneCuePlayer(
    private val earconPlayer: EarconPlayer = EarconPlayer()
) {
    enum class Cue {
        PEER_CONNECTED,
        PEER_DISCONNECTED,
        MUTED,
        UNMUTED,
        PTT_START,
        PTT_END
    }

    var enabled: Boolean
        get() = earconPlayer.enabled
        set(value) {
            earconPlayer.enabled = value
        }

    fun attachMixer(mixer: AudioMixer?) {
        earconPlayer.attachMixer(mixer)
    }

    fun start() {
        earconPlayer.prepare()
    }

    fun play(cue: Cue) {
        if (!enabled) return
        val mapped = when (cue) {
            Cue.PEER_CONNECTED -> EarconType.PEER_JOINED
            Cue.PEER_DISCONNECTED -> EarconType.LINK_DROPPED
            Cue.MUTED -> EarconType.MIC_MUTED
            Cue.UNMUTED -> EarconType.MIC_UNMUTED
            Cue.PTT_START -> EarconType.PTT_OPEN
            Cue.PTT_END -> EarconType.PTT_CLOSE
        }
        if (!earconPlayer.play(mapped)) {
            earconPlayer.previewStandalone(mapped)
        }
    }

    fun release() {
        earconPlayer.releasePreview()
    }
}
