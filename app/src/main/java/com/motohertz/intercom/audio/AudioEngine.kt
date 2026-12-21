package com.motohertz.intercom.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.motohertz.intercom.core.AudioCodec
import com.motohertz.intercom.core.ImaAdpcmCodec
import com.motohertz.intercom.core.JitterBuffer
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.data.IntercomConfig
import com.motohertz.intercom.data.MicMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-latency, low-CPU full-duplex voice engine using 16 kHz mono 20 ms frames.
 *
 * Key thermal optimizations:
 * - Strict DTX (Discontinuous Transmission): emits zero packets when PTT is released, muted,
 *   or VOX gate is closed.
 * - Playback thread parks on a monitor lock while the [JitterBuffer] is empty instead of
 *   spinning or feeding endless silence frames to the audio HAL.
 */
class AudioEngine(
    private val context: Context,
    private val router: TwsAudioRouter,
    private val codec: AudioCodec = ImaAdpcmCodec(),
    private val onEncodedPacket: (PacketProtocol.Packet) -> Unit,
    private val onAudioTelemetry: (rmsDb: Float, isTransmitting: Boolean, isReceiving: Boolean) -> Unit,
    private val decoderCodec: AudioCodec = if (codec is ImaAdpcmCodec) {
        ImaAdpcmCodec(codec.sampleRateHz, codec.frameSamples)
    } else {
        codec
    }
) {
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val pttPressed = AtomicBoolean(false)
    private val loopbackEnabled = AtomicBoolean(false)
    private val txSeq = AtomicInteger(0)

    @Volatile
    private var micMode: MicMode = MicMode.VOX

    @Volatile
    private var micGainFactor: Float = 1.2f

    private val voxDetector = VoxDetector()
    private val jitterBuffer = JitterBuffer(frameSamples = codec.frameSamples)
    private val playbackWakeLock = Object()

    private var recordThread: Thread? = null
    private var playbackThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var autoGainControl: AutomaticGainControl? = null

    @Volatile
    private var lastRxActivityMs: Long = 0L

    fun start(config: IntercomConfig): Boolean {
        if (running.get()) {
            applyConfig(config)
            return true
        }

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "RECORD_AUDIO permission missing; cannot start AudioEngine")
            return false
        }

        applyConfig(config)
        codec.reset()
        if (decoderCodec !== codec) decoderCodec.reset()
        jitterBuffer.reset()
        voxDetector.reset()
        txSeq.set(0)

        val record = createAudioRecord() ?: return false
        val track = createAudioTrack()
        if (track == null) {
            runCatching { record.release() }
            return false
        }

        audioRecord = record
        audioTrack = track
        attachHardwareDsp(record.audioSessionId, config)

        running.set(true)

        recordThread = Thread({ captureLoop(record) }, "MotoHertz-AudioTX").apply { start() }
        playbackThread = Thread({ playbackLoop(track) }, "MotoHertz-AudioRX").apply { start() }
        return true
    }

    fun applyConfig(config: IntercomConfig) {
        micMode = config.micMode
        micGainFactor = (config.micGainPercent / 100f).coerceIn(0.5f, 3.0f)
        voxDetector.thresholdDb = config.voxThresholdDb.toFloat()
        voxDetector.hangoverMs = config.voxHangoverMs.toLong()
        if (micMode != MicMode.VOX) {
            voxDetector.reset()
        }
        val sessionId = audioRecord?.audioSessionId
        if (sessionId != null && running.get()) {
            updateHardwareDspLive(sessionId, config)
        }
    }

    fun setMicMode(mode: MicMode) {
        micMode = mode
        if (mode != MicMode.VOX) {
            voxDetector.reset()
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
        if (isMuted) {
            voxDetector.reset()
        }
    }

    fun isMuted(): Boolean = muted.get()

    fun setPttPressed(pressed: Boolean) {
        pttPressed.set(pressed)
    }

    fun isPttPressed(): Boolean = pttPressed.get()

    fun setLoopbackEnabled(enabled: Boolean) {
        loopbackEnabled.set(enabled)
    }

    fun isLoopbackEnabled(): Boolean = loopbackEnabled.get()

    fun onIncomingAudioPacket(packet: PacketProtocol.Packet) {
        if (!running.get()) return
        if (packet.type != decoderCodec.codecType) return

        val decodeBuf = ShortArray(decoderCodec.frameSamples)
        if (packet.payload.isNotEmpty()) {
            val decoded = decoderCodec.decode(packet.payload, decodeBuf)
            if (decoded > 0) {
                jitterBuffer.push(
                    seq = packet.seq,
                    pcm = decodeBuf,
                    sampleCount = decoded,
                    isEndOfTalk = packet.isEndOfTalk
                )
                lastRxActivityMs = SystemClock.elapsedRealtime()
                router.notifyVoiceActivity()
                synchronized(playbackWakeLock) {
                    playbackWakeLock.notifyAll()
                }
            }
        } else if (packet.isEndOfTalk) {
            // End-of-talk marker without payload: mark EOT on jitter buffer and wake playback
            jitterBuffer.markEndOfTalk()
            synchronized(playbackWakeLock) {
                playbackWakeLock.notifyAll()
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        synchronized(playbackWakeLock) {
            playbackWakeLock.notifyAll()
        }

        runCatching { audioRecord?.stop() }
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }

        runCatching { recordThread?.join(500) }
        runCatching { playbackThread?.join(500) }
        recordThread = null
        playbackThread = null

        releaseHardwareDsp()

        runCatching { audioRecord?.release() }
        runCatching { audioTrack?.release() }
        audioRecord = null
        audioTrack = null

        jitterBuffer.reset()
        voxDetector.reset()
        codec.reset()
        if (decoderCodec !== codec) decoderCodec.reset()
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord? {
        val sampleRate = codec.sampleRateHz
        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            Log.e(TAG, "Invalid AudioRecord minBufferSize=$minBufBytes")
            return null
        }
        val frameBytes = codec.frameSamples * 2
        val bufferSize = maxOf(minBufBytes, frameBytes * 4)

        return runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            ).also { rec ->
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    error("AudioRecord failed to initialize")
                }
            }
        }.onFailure {
            Log.e(TAG, "createAudioRecord failed", it)
        }.getOrNull()
    }

    private fun createAudioTrack(): AudioTrack? {
        val sampleRate = codec.sampleRateHz
        val minBufBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            Log.e(TAG, "Invalid AudioTrack minBufferSize=$minBufBytes")
            return null
        }
        val frameBytes = codec.frameSamples * 2
        val bufferSize = maxOf(minBufBytes, frameBytes * 4)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        return runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build().also { track ->
                    if (track.state != AudioTrack.STATE_INITIALIZED) {
                        track.release()
                        error("AudioTrack failed to initialize")
                    }
                }
        }.onFailure {
            Log.e(TAG, "createAudioTrack failed", it)
        }.getOrNull()
    }

    @Synchronized
    private fun attachHardwareDsp(sessionId: Int, config: IntercomConfig) {
        updateHardwareDspLive(sessionId, config)
    }

    @Synchronized
    private fun updateHardwareDspLive(sessionId: Int, config: IntercomConfig) {
        if (config.hwNoiseSuppressor) {
            if (noiseSuppressor == null && NoiseSuppressor.isAvailable()) {
                noiseSuppressor = runCatching { NoiseSuppressor.create(sessionId) }.getOrNull()
            }
            runCatching { noiseSuppressor?.enabled = true }
        } else {
            runCatching { noiseSuppressor?.enabled = false }
        }

        if (config.hwEchoCanceler) {
            if (echoCanceler == null && AcousticEchoCanceler.isAvailable()) {
                echoCanceler = runCatching { AcousticEchoCanceler.create(sessionId) }.getOrNull()
            }
            runCatching { echoCanceler?.enabled = true }
        } else {
            runCatching { echoCanceler?.enabled = false }
        }

        if (config.hwAutoGain) {
            if (autoGainControl == null && AutomaticGainControl.isAvailable()) {
                autoGainControl = runCatching { AutomaticGainControl.create(sessionId) }.getOrNull()
            }
            runCatching { autoGainControl?.enabled = true }
        } else {
            runCatching { autoGainControl?.enabled = false }
        }
    }

    @Synchronized
    private fun releaseHardwareDsp() {
        runCatching { noiseSuppressor?.release() }
        runCatching { echoCanceler?.release() }
        runCatching { autoGainControl?.release() }
        noiseSuppressor = null
        echoCanceler = null
        autoGainControl = null
    }

    private fun captureLoop(record: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pcm = ShortArray(codec.frameSamples)
        var wasTransmitting = false
        var lastTelemetryMs = 0L

        try {
            record.startRecording()
            while (running.get()) {
                val read = record.read(pcm, 0, pcm.size)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                        break
                    }
                    continue
                }

                applyGainAndLimiter(pcm, read, micGainFactor)

                val nowMs = SystemClock.elapsedRealtime()
                val isMuted = muted.get()
                var rmsDb: Float
                val shouldTransmit: Boolean
                var justEnded = false

                when (micMode) {
                    MicMode.PTT -> {
                        rmsDb = VoxDetector.computeRmsDb(pcm, read)
                        shouldTransmit = !isMuted && pttPressed.get()
                        if (wasTransmitting && !shouldTransmit) {
                            justEnded = true
                        }
                    }

                    MicMode.OPEN_MIC -> {
                        rmsDb = VoxDetector.computeRmsDb(pcm, read)
                        shouldTransmit = !isMuted
                        if (wasTransmitting && !shouldTransmit) {
                            justEnded = true
                        }
                    }

                    MicMode.VOX -> {
                        if (isMuted) {
                            rmsDb = VoxDetector.MIN_DB
                            shouldTransmit = false
                            if (wasTransmitting) {
                                justEnded = true
                            }
                        } else {
                            val res = voxDetector.processFrame(pcm, read, nowMs)
                            rmsDb = res.rmsDb
                            shouldTransmit = res.isOpen
                            justEnded = res.justClosed
                        }
                    }
                }

                if (shouldTransmit) {
                    router.notifyVoiceActivity()
                    val encoded = codec.encode(pcm, read)
                    val seq = txSeq.getAndIncrement() and 0xFFFF
                    val packet = PacketProtocol.Packet(
                        type = codec.codecType,
                        flags = PacketProtocol.FLAG_TALKING,
                        seq = seq,
                        timestampMs = nowMs.toInt(),
                        payload = encoded
                    )
                    onEncodedPacket(packet)
                    if (loopbackEnabled.get()) {
                        onIncomingAudioPacket(packet)
                    }
                } else if (justEnded) {
                    val lastSeq = (txSeq.get() - 1) and 0xFFFF
                    val eotPacket = PacketProtocol.Packet(
                        type = codec.codecType,
                        flags = PacketProtocol.FLAG_END_OF_TALK,
                        seq = lastSeq,
                        timestampMs = nowMs.toInt(),
                        payload = ByteArray(0)
                    )
                    onEncodedPacket(eotPacket)
                    if (loopbackEnabled.get()) {
                        onIncomingAudioPacket(eotPacket)
                    }
                    codec.reset()
                }

                wasTransmitting = shouldTransmit

                if (nowMs - lastTelemetryMs >= TELEMETRY_INTERVAL_MS) {
                    lastTelemetryMs = nowMs
                    val rxActive = (nowMs - lastRxActivityMs) <= RX_ACTIVE_WINDOW_MS
                    onAudioTelemetry(rmsDb, shouldTransmit, rxActive)
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "captureLoop crashed", t)
            }
        } finally {
            runCatching { record.stop() }
        }
    }

    private fun playbackLoop(track: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val outBuf = ShortArray(decoderCodec.frameSamples)
        var trackPlaying = false
        var partialBufferSinceMs = 0L

        try {
            while (running.get()) {
                val status = jitterBuffer.poll(outBuf)
                if (status == JitterBuffer.PollStatus.BUFFERING) {
                    if (trackPlaying) {
                        // In MODE_STREAM, stop() drains already-written speech cleanly instead of truncating it
                        runCatching { track.stop() }
                        trackPlaying = false
                    }
                    synchronized(playbackWakeLock) {
                        if (running.get() && !jitterBuffer.isReadyToPlay()) {
                            if (jitterBuffer.size() == 0) {
                                partialBufferSinceMs = 0L
                                runCatching { playbackWakeLock.wait() }
                            } else {
                                val now = SystemClock.elapsedRealtime()
                                if (partialBufferSinceMs == 0L) {
                                    partialBufferSinceMs = now
                                }
                                val remaining = PREBUFFER_FLUSH_TIMEOUT_MS - (now - partialBufferSinceMs)
                                if (remaining <= 0L) {
                                    jitterBuffer.flushBufferedOnTimeout()
                                    partialBufferSinceMs = 0L
                                } else {
                                    runCatching { playbackWakeLock.wait(remaining) }
                                }
                            }
                        }
                    }
                    continue
                }

                partialBufferSinceMs = 0L
                if (!trackPlaying) {
                    track.play()
                    trackPlaying = true
                }
                track.write(outBuf, 0, outBuf.size, AudioTrack.WRITE_BLOCKING)
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "playbackLoop crashed", t)
            }
        } finally {
            runCatching {
                if (trackPlaying) {
                    track.pause()
                    track.flush()
                }
            }
        }
    }

    companion object {
        private const val TAG = "AudioEngine"
        private const val TELEMETRY_INTERVAL_MS = 60L
        private const val RX_ACTIVE_WINDOW_MS = 350L
        private const val PREBUFFER_FLUSH_TIMEOUT_MS = 80L
        private const val LIMITER_KNEE = 26_000f
        private const val LIMITER_HEADROOM = 6_767f

        /**
         * Applies linear gain and a smooth soft-clipping knee above +/-26000 so wind gusts or
         * shouting never wrap around 16-bit PCM.
         */
        fun applyGainAndLimiter(pcm: ShortArray, count: Int, gain: Float) {
            val len = count.coerceIn(0, pcm.size)
            if (gain == 1.0f) return
            for (i in 0 until len) {
                val scaled = pcm[i] * gain
                val limited = when {
                    scaled > LIMITER_KNEE -> {
                        val excess = scaled - LIMITER_KNEE
                        LIMITER_KNEE + (excess * LIMITER_HEADROOM) / (excess + LIMITER_HEADROOM)
                    }

                    scaled < -LIMITER_KNEE -> {
                        val excess = -scaled - LIMITER_KNEE
                        -(LIMITER_KNEE + (excess * LIMITER_HEADROOM) / (excess + LIMITER_HEADROOM))
                    }

                    else -> scaled
                }
                pcm[i] = limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
    }
}
