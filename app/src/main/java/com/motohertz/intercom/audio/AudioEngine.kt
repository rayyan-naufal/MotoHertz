package com.motohertz.intercom.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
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
import com.motohertz.intercom.core.AudioMixer
import com.motohertz.intercom.core.ImaAdpcmCodec
import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.core.VoxDetector
import com.motohertz.intercom.core.WindHighPassFilter
import com.motohertz.intercom.data.IntercomConfig
import com.motohertz.intercom.data.MicMode
import com.motohertz.intercom.domain.AudioMeterState
import com.motohertz.intercom.domain.EarconType
import com.motohertz.intercom.domain.ThermalTier
import com.motohertz.intercom.domain.WindFilterLevel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-heat, zero-GC full-duplex voice engine v2 (16 kHz mono, 20 ms / 40 ms adaptive framing).
 *
 * TX DSP Chain (strict zero-allocation hot loop on `Process.THREAD_PRIORITY_URGENT_AUDIO`):
 * `AudioRecord (16 kHz, VOICE_COMMUNICATION)` -> [WindHighPassFilter] -> [applyGainAndLimiter]
 * -> [VoxDetector] (2-frame click-reject + 1-frame pre-roll + adaptive wind floor)
 * -> [ImaAdpcmCodec] (`encodeInto`, 20 ms normal or 40 ms Eco/RFCOMM super-frame, optional 8 kHz)
 * -> Strict DTX zero-alloc TX callback.
 *
 * RX Chain:
 * Per-`senderId` [AudioMixer] (6-peer `RingJitterBuffer` pool + waveform-decay PLC + soft-clipping
 * mixer + [EarconPlayer] direct mixing) -> `AudioTrack` (zero-spin parked via `Condition.await()`
 * at 0.0% CPU when all peers and earcons are idle).
 *
 * Telemetry:
 * - Throttled [AudioMeterState] emitted at <=15 Hz ONLY when [setMeterObserverEnabled]`(true)`
 *   (0 Hz / 0 allocations when screen off, pocket locked, or backgrounded!).
 * - Safe ~160 ms buffered Solo Mic & TWS Loopback Test mode so riders can test mic + wind filter
 *   + VOX threshold without joining a room.
 */
class AudioEngine(
    private val context: Context,
    private val router: TwsAudioRouter,
    private val codec: AudioCodec = ImaAdpcmCodec(),
    private val onEncodedPacket: ((PacketProtocol.Packet) -> Unit)? = null,
    private val onAudioTelemetry: ((rmsDb: Float, isTransmitting: Boolean, isReceiving: Boolean) -> Unit)? = null,
    private val decoderCodec: AudioCodec = if (codec is ImaAdpcmCodec) {
        ImaAdpcmCodec(codec.sampleRateHz, codec.frameSamples)
    } else {
        codec
    },
    onEncodedFrameZeroAlloc: EncodedFrameListener? = null,
    onAudioMeterUpdate: ((AudioMeterState) -> Unit)? = null,
    onTransmitStateChanged: ((isTransmitting: Boolean) -> Unit)? = null,
    onActiveSpeakersChanged: AudioMixer.ActiveSpeakersListener? = null
) {
    /**
     * Primitive SAM listener for zero-allocation, zero-boxing 20 ms / 40 ms TX dispatch.
     */
    fun interface EncodedFrameListener {
        fun onEncodedFrame(
            codecType: Byte,
            flags: Byte,
            seq: Int,
            timestampMs: Int,
            payload: ByteArray,
            payloadOffset: Int,
            payloadLength: Int
        )
    }
    private val running = AtomicBoolean(false)
    private val hardwareActive = AtomicBoolean(false)
    private val pausedForInterruption = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val pttPressed = AtomicBoolean(false)
    private val loopbackEnabled = AtomicBoolean(false)
    private val meterObserverEnabled = AtomicBoolean(false)
    private val txSeq = AtomicInteger(0)

    @Volatile
    private var meterObserverExplicitlySet: Boolean = false

    @Volatile
    private var meterIntervalMs: Long = DEFAULT_METER_INTERVAL_MS

    @Volatile
    private var micMode: MicMode = MicMode.VOX

    @Volatile
    private var micGainFactor: Float = 1.2f

    @Volatile
    private var superFrame40MsEnabled: Boolean = false

    @Volatile
    private var narrowband8kEnabled: Boolean = false

    @Volatile
    private var lastAppliedConfig: IntercomConfig? = null

    @Volatile
    private var lastRxActivityMs: Long = 0L

    @Volatile
    private var zeroAllocFrameListener: EncodedFrameListener? = onEncodedFrameZeroAlloc

    @Volatile
    private var meterListener: ((AudioMeterState) -> Unit)? = onAudioMeterUpdate

    @Volatile
    private var transmitStateListener: ((isTransmitting: Boolean) -> Unit)? = onTransmitStateChanged

    val windHighPassFilter = WindHighPassFilter(WindFilterLevel.MEDIUM)
    val voxDetector = VoxDetector()
    val audioMixer = AudioMixer(
        frameSamples = codec.frameSamples,
        clock = AudioMixer.MonotonicClock { SystemClock.elapsedRealtime() },
        onActiveSpeakersChanged = onActiveSpeakersChanged
    )
    val earconPlayer = EarconPlayer(
        mixer = audioMixer,
        onUrgentCueRouteWakeup = { router.notifyVoiceActivity() }
    )

    private var recordThread: Thread? = null
    private var playbackThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var autoGainControl: AutomaticGainControl? = null

    fun setEncodedFrameListener(listener: EncodedFrameListener?) {
        zeroAllocFrameListener = listener
    }

    fun setAudioMeterListener(listener: ((AudioMeterState) -> Unit)?) {
        meterListener = listener
    }

    fun setTransmitStateListener(listener: ((isTransmitting: Boolean) -> Unit)?) {
        transmitStateListener = listener
    }

    fun setActiveSpeakersListener(listener: AudioMixer.ActiveSpeakersListener?) {
        audioMixer.setActiveSpeakersListener(listener)
    }

    /**
     * Enables/disables throttled UI metering (`<=15 Hz` when `true`, strict `0 Hz` when `false`,
     * e.g., screen off, pocket locked, or app backgrounded).
     */
    fun setMeterObserverEnabled(enabled: Boolean) {
        meterObserverExplicitlySet = true
        meterObserverEnabled.set(enabled)
    }

    fun setMeterIntervalMs(intervalMs: Long) {
        meterIntervalMs = intervalMs.coerceIn(MIN_METER_INTERVAL_MS, MAX_METER_INTERVAL_MS)
    }

    fun setEarconsEnabled(enabled: Boolean) {
        earconPlayer.enabled = enabled
    }

    fun playEarcon(type: EarconType): Boolean {
        return if (running.get() && !pausedForInterruption.get()) {
            earconPlayer.play(type)
        } else {
            false
        }
    }

    fun setRxDucking(ducked: Boolean) {
        audioMixer.setExternalDuckGain(if (ducked) MAPS_DUCK_GAIN else 1.0f)
    }

    @Synchronized
    fun updatePreferredInputDevice(device: AudioDeviceInfo?) {
        val rec = audioRecord ?: return
        if (!hardwareActive.get()) return
        applyPreferredInputDevice(rec, device)
    }

    @Synchronized
    fun start(config: IntercomConfig): Boolean {
        lastAppliedConfig = config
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
        earconPlayer.prepare()
        codec.reset()
        if (decoderCodec !== codec) decoderCodec.reset()
        windHighPassFilter.reset()
        audioMixer.reset()
        voxDetector.reset()
        txSeq.set(0)
        pausedForInterruption.set(false)

        if (!startHardwareThreadsLocked(config)) {
            return false
        }
        running.set(true)
        return true
    }

    /**
     * Convenience entry point for Solo Mic & TWS Loopback Test from Lobby or VOX Calibrator Sheet
     * without joining a room.
     */
    @Synchronized
    fun startSoloLoopbackTest(config: IntercomConfig): Boolean {
        loopbackEnabled.set(true)
        return start(config)
    }

    @Synchronized
    fun stopSoloLoopbackTest() {
        loopbackEnabled.set(false)
        stop()
    }

    /**
     * Pauses audio hardware during incoming cellular / VoIP calls so the system dialer gets
     * exclusive TWS microphone access, while keeping the room session alive.
     */
    @Synchronized
    fun pauseForInterruption() {
        if (!running.get() || pausedForInterruption.get()) return
        pausedForInterruption.set(true)
        stopHardwareThreadsLocked()
        voxDetector.reset(resetNoiseFloor = false)
        codec.reset()
        if (decoderCodec !== codec) decoderCodec.reset()
        windHighPassFilter.reset()
    }

    /**
     * Resumes audio hardware after a cellular / VoIP call ends without restarting the network room.
     */
    @Synchronized
    fun resumeFromInterruption(): Boolean {
        if (!running.get() || !pausedForInterruption.get()) return true
        val config = lastAppliedConfig ?: return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "RECORD_AUDIO missing on resumeFromInterruption")
            return false
        }
        pausedForInterruption.set(false)
        audioMixer.reset()
        voxDetector.reset(resetNoiseFloor = false)
        codec.reset()
        if (decoderCodec !== codec) decoderCodec.reset()
        windHighPassFilter.reset()
        return startHardwareThreadsLocked(config)
    }

    fun isPausedForInterruption(): Boolean = pausedForInterruption.get()

    fun applyConfig(config: IntercomConfig) {
        lastAppliedConfig = config
        micMode = config.micMode
        micGainFactor = (config.micGainPercent / 100f).coerceIn(0.5f, 3.0f)
        windHighPassFilter.setLevel(config.windFilterLevel)
        voxDetector.thresholdDb = config.voxThresholdDb.toFloat()
        voxDetector.hangoverMs = config.voxHangoverMs.toLong()
        voxDetector.adaptiveNoiseFloor = config.adaptiveWindFloor
        voxDetector.adaptiveMarginDb = config.voxAdaptiveMarginDb.toFloat()
        earconPlayer.enabled = config.soundCuesEnabled
        if (micMode != MicMode.VOX) {
            voxDetector.reset(resetNoiseFloor = false)
        }
        val sessionId = audioRecord?.audioSessionId
        if (sessionId != null && hardwareActive.get()) {
            updateHardwareDspLive(sessionId, config)
        }
    }

    // -------------------------------------------------------------------------
    // Live hot-update methods (ZERO AudioRecord restart!)
    // -------------------------------------------------------------------------

    fun updateWindFilter(level: WindFilterLevel) {
        windHighPassFilter.setLevel(level)
    }

    fun updateVoxThresholdDbfs(thresholdDb: Float) {
        voxDetector.thresholdDb = thresholdDb
    }

    fun updateVoxThresholdDbfs(thresholdDb: Int) {
        voxDetector.thresholdDb = thresholdDb.toFloat()
    }

    fun updateVoxHangoverMs(hangoverMs: Long) {
        voxDetector.hangoverMs = hangoverMs
    }

    fun updateVoxHangoverMs(hangoverMs: Int) {
        voxDetector.hangoverMs = hangoverMs.toLong()
    }

    fun updateAdaptiveWindFloor(enabled: Boolean, marginDb: Float? = null) {
        voxDetector.adaptiveNoiseFloor = enabled
        if (marginDb != null) {
            voxDetector.adaptiveMarginDb = marginDb
        }
    }

    fun updateMicGain(gainPercent: Int) {
        micGainFactor = (gainPercent / 100f).coerceIn(0.5f, 3.0f)
    }

    fun updateSuperFrameMode(superFrame40Ms: Boolean, narrowband8k: Boolean = false) {
        superFrame40MsEnabled = superFrame40Ms
        narrowband8kEnabled = narrowband8k
    }

    fun updateThermalTier(tier: ThermalTier, activePeerCount: Int = audioMixer.activePeerCount()) {
        when (tier) {
            ThermalTier.NORMAL -> {
                meterIntervalMs = DEFAULT_METER_INTERVAL_MS // ~15 Hz
                superFrame40MsEnabled = false
                narrowband8kEnabled = false
            }

            ThermalTier.WARM -> {
                meterIntervalMs = WARM_METER_INTERVAL_MS // 8 Hz
            }

            ThermalTier.ECO -> {
                meterIntervalMs = ECO_METER_INTERVAL_MS // 4 Hz
                superFrame40MsEnabled = true
                narrowband8kEnabled = activePeerCount >= NARROWBAND_PEER_THRESHOLD
            }
        }
    }

    fun startAutoFloorCalibration(
        durationMs: Long = VoxDetector.DEFAULT_CALIBRATION_DURATION_MS,
        onComplete: (recommendedThresholdDb: Int, measuredFloorDb: Float) -> Unit
    ) {
        voxDetector.startAutoFloorCalibration(durationMs, onComplete)
    }

    fun cancelAutoFloorCalibration() {
        voxDetector.cancelAutoFloorCalibration()
    }

    fun setMicMode(mode: MicMode) {
        micMode = mode
        if (mode != MicMode.VOX) {
            voxDetector.reset(resetNoiseFloor = false)
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
        if (isMuted) {
            voxDetector.reset(resetNoiseFloor = false)
        }
    }

    fun isMuted(): Boolean = muted.get()

    fun setPttPressed(pressed: Boolean) {
        pttPressed.set(pressed)
    }

    fun isPttPressed(): Boolean = pttPressed.get()

    fun setLoopbackEnabled(enabled: Boolean) {
        loopbackEnabled.set(enabled)
        if (!enabled) {
            audioMixer.removePeer(LOOPBACK_SENDER_ID)
        }
    }

    fun isLoopbackEnabled(): Boolean = loopbackEnabled.get()

    fun removeRemotePeer(senderId: Int) {
        audioMixer.removePeer(senderId)
    }

    /**
     * Zero-allocation RX entry point pushing an encoded audio slice by `senderId` into [AudioMixer].
     */
    fun onIncomingAudioFrame(
        senderId: Int,
        codecType: Byte,
        seq: Int,
        flags: Byte,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLength: Int
    ) {
        if (!running.get() || pausedForInterruption.get()) return
        if (codecType != decoderCodec.codecType) return

        val isEndOfTalk = (flags.toInt() and PacketProtocol.FLAG_END_OF_TALK.toInt()) != 0
        if (payloadLength > 0) {
            val pushed = audioMixer.pushEncoded(
                senderId = senderId,
                seq = seq,
                adpcm = payload,
                offset = payloadOffset,
                length = payloadLength,
                isEndOfTalk = isEndOfTalk,
                codec = decoderCodec
            )
            if (pushed) {
                lastRxActivityMs = SystemClock.elapsedRealtime()
                router.notifyVoiceActivity()
            }
        } else if (isEndOfTalk) {
            audioMixer.markEndOfTalk(senderId)
        }
    }

    /**
     * Compatibility v0.2.0 RX entry point delegating to [onIncomingAudioFrame].
     */
    fun onIncomingAudioPacket(packet: PacketProtocol.Packet) {
        onIncomingAudioFrame(
            senderId = packet.senderId,
            codecType = packet.type,
            seq = packet.seq,
            flags = packet.flags,
            payload = packet.payload,
            payloadOffset = 0,
            payloadLength = packet.payload.size
        )
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        pausedForInterruption.set(false)
        stopHardwareThreadsLocked()

        audioMixer.reset()
        voxDetector.reset(resetNoiseFloor = true)
        windHighPassFilter.reset()
        codec.reset()
        if (decoderCodec !== codec) decoderCodec.reset()
    }

    private fun startHardwareThreadsLocked(config: IntercomConfig): Boolean {
        val record = createAudioRecord() ?: return false
        val track = createAudioTrack()
        if (track == null) {
            runCatching { record.release() }
            return false
        }

        audioRecord = record
        audioTrack = track
        attachHardwareDsp(record.audioSessionId, config)

        hardwareActive.set(true)
        recordThread = Thread({ captureLoop(record) }, "MotoHertz-AudioTX").apply { start() }
        playbackThread = Thread({ playbackLoop(track) }, "MotoHertz-AudioRX").apply { start() }
        return true
    }

    private fun stopHardwareThreadsLocked() {
        hardwareActive.set(false)
        audioMixer.signalWakeup()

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
                applyPreferredInputDevice(rec, router.resolvePreferredInputDevice())
            }
        }.onFailure {
            Log.e(TAG, "createAudioRecord failed", it)
        }.getOrNull()
    }

    private fun applyPreferredInputDevice(record: AudioRecord, device: AudioDeviceInfo?) {
        val ok = runCatching { record.setPreferredDevice(device) }.getOrDefault(false)
        Log.d(
            TAG,
            "AudioRecord.setPreferredDevice(name=${device?.productName ?: "default"}, type=${device?.type}) -> $ok"
        )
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
        val frameSamples = codec.frameSamples

        // Pre-allocated hot-loop buffers — 0 bytes allocated per 20 ms frame!
        var currPcm = ShortArray(frameSamples)
        var prevPcm = ShortArray(frameSamples)
        var prevReadCount = 0
        var hasPrevPcm = false

        val superFrameBuf = ShortArray(frameSamples * 2)
        var superFrameFill = 0

        val txPayloadBuf = ByteArray(ImaAdpcmCodec.MAX_SUPER_FRAME_ENCODED_BYTES)

        // ~160 ms (8-frame) pre-allocated delay ring for Solo Mic & TWS Loopback Test
        val loopbackRing = Array(LOOPBACK_DELAY_FRAMES) { ShortArray(frameSamples) }
        val loopbackLengths = IntArray(LOOPBACK_DELAY_FRAMES)
        var loopbackHead = 0
        var loopbackTail = 0
        var loopbackCount = 0
        var loopbackSeq = 0

        var wasTransmitting = false
        var lastNotifiedTx = false
        var lastNotifiedRx = false
        var lastMeterEmitMs = 0L

        // PPM meter ballistics state across 20 ms frames between <=15 Hz UI emissions
        var windowPeakRmsDb = VoxDetector.MIN_DB
        var windowPeakSampleDb = VoxDetector.MIN_DB
        var windowClipped = false
        var displayRmsDb = VoxDetector.MIN_DB
        var displayPeakDb = VoxDetector.MIN_DB

        fun encodeAndDispatch(
            pcm: ShortArray,
            sampleCount: Int,
            nowMs: Long,
            extraFlags: Byte,
            seqIncrement: Int
        ) {
            val is8k = narrowband8kEnabled
            val encodedLen = encodeIntoReuseBuffer(pcm, sampleCount, txPayloadBuf, is8k)
            if (encodedLen <= 0) return

            val seq = txSeq.getAndAdd(seqIncrement) and 0xFFFF
            var flags = (PacketProtocol.FLAG_TALKING.toInt() or extraFlags.toInt())
            if (is8k) {
                flags = flags or PacketProtocol.FLAG_SAMPLE_RATE_8K.toInt()
            }
            val flagsByte = flags.toByte()

            zeroAllocFrameListener?.onEncodedFrame(
                codec.codecType,
                flagsByte,
                seq,
                nowMs.toInt(),
                txPayloadBuf,
                0,
                encodedLen
            )
            val legacyCb = onEncodedPacket
            if (legacyCb != null) {
                legacyCb.invoke(
                    PacketProtocol.Packet(
                        type = codec.codecType,
                        flags = flagsByte,
                        seq = seq,
                        timestampMs = nowMs.toInt(),
                        payload = txPayloadBuf.copyOf(encodedLen)
                    )
                )
            }
        }

        fun emitEndOfTalkMarker(nowMs: Long) {
            val lastSeq = (txSeq.get() - 1) and 0xFFFF
            val flags = PacketProtocol.FLAG_END_OF_TALK
            zeroAllocFrameListener?.onEncodedFrame(
                codec.codecType,
                flags,
                lastSeq,
                nowMs.toInt(),
                EMPTY_BYTES,
                0,
                0
            )
            val legacyCb = onEncodedPacket
            if (legacyCb != null) {
                legacyCb.invoke(
                    PacketProtocol.Packet(
                        type = codec.codecType,
                        flags = flags,
                        seq = lastSeq,
                        timestampMs = nowMs.toInt(),
                        payload = EMPTY_BYTES
                    )
                )
            }
        }

        fun submitFrameToTx(pcm: ShortArray, count: Int, nowMs: Long) {
            if (!superFrame40MsEnabled) {
                if (superFrameFill > 0) {
                    // Switched from 40 ms -> 20 ms mid-talkspurt: flush buffered half first
                    encodeAndDispatch(superFrameBuf, superFrameFill, nowMs, 0, seqIncrement = 1)
                    superFrameFill = 0
                }
                encodeAndDispatch(pcm, count, nowMs, 0, seqIncrement = 1)
            } else {
                val copyLen = count.coerceAtMost(superFrameBuf.size - superFrameFill)
                if (copyLen > 0) {
                    System.arraycopy(pcm, 0, superFrameBuf, superFrameFill, copyLen)
                    superFrameFill += copyLen
                }
                if (superFrameFill >= frameSamples * 2) {
                    encodeAndDispatch(
                        pcm = superFrameBuf,
                        sampleCount = superFrameFill,
                        nowMs = nowMs,
                        extraFlags = PacketProtocol.FLAG_SUPER_FRAME_40MS,
                        seqIncrement = 2
                    )
                    superFrameFill = 0
                }
            }

            if (loopbackEnabled.get()) {
                if (loopbackCount >= LOOPBACK_DELAY_FRAMES) {
                    val outLen = loopbackLengths[loopbackHead]
                    audioMixer.pushPcm(
                        senderId = LOOPBACK_SENDER_ID,
                        seq = loopbackSeq and 0xFFFF,
                        pcm = loopbackRing[loopbackHead],
                        offset = 0,
                        sampleCount = outLen,
                        isEndOfTalk = false
                    )
                    loopbackSeq = (loopbackSeq + 1) and 0xFFFF
                    loopbackHead = (loopbackHead + 1) % LOOPBACK_DELAY_FRAMES
                    loopbackCount--
                }
                val dst = loopbackRing[loopbackTail]
                val copyLen = count.coerceAtMost(dst.size)
                System.arraycopy(pcm, 0, dst, 0, copyLen)
                loopbackLengths[loopbackTail] = copyLen
                loopbackTail = (loopbackTail + 1) % LOOPBACK_DELAY_FRAMES
                loopbackCount++
            }
        }

        fun flushLoopbackTail() {
            if (!loopbackEnabled.get()) {
                loopbackHead = 0
                loopbackTail = 0
                loopbackCount = 0
                return
            }
            if (loopbackCount == 0) {
                audioMixer.markEndOfTalk(LOOPBACK_SENDER_ID)
                return
            }
            while (loopbackCount > 0) {
                val isLast = (loopbackCount == 1)
                audioMixer.pushPcm(
                    senderId = LOOPBACK_SENDER_ID,
                    seq = loopbackSeq and 0xFFFF,
                    pcm = loopbackRing[loopbackHead],
                    offset = 0,
                    sampleCount = loopbackLengths[loopbackHead],
                    isEndOfTalk = isLast
                )
                loopbackSeq = (loopbackSeq + 1) and 0xFFFF
                loopbackHead = (loopbackHead + 1) % LOOPBACK_DELAY_FRAMES
                loopbackCount--
            }
        }

        try {
            record.startRecording()
            while (hardwareActive.get()) {
                val read = record.read(currPcm, 0, currPcm.size)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                        break
                    }
                    continue
                }

                // [1] Upstream 2nd-order Butterworth Wind High-Pass Filter (BEFORE Gain/VOX/Codec!)
                windHighPassFilter.processInPlace(currPcm, read)

                // [2] Linear Mic Gain + smooth +/-26,000 soft-clipping limiter
                applyGainAndLimiter(currPcm, read, micGainFactor)

                // [3] Zero-alloc VOX / PTT / Open Mic evaluation
                val nowMs = SystemClock.elapsedRealtime()
                val isMuted = muted.get()
                val rmsDb: Float
                val peakDb: Float
                val clipped: Boolean
                val shouldTransmit: Boolean
                var justOpened = false
                var needsPreRoll = false
                var justEnded = false

                when (micMode) {
                    MicMode.PTT -> {
                        rmsDb = if (isMuted) VoxDetector.MIN_DB else voxDetector.measureFrameOnly(currPcm, read, nowMs)
                        peakDb = if (isMuted) VoxDetector.MIN_DB else voxDetector.lastPeakDb
                        clipped = !isMuted && voxDetector.lastClipped
                        shouldTransmit = !isMuted && pttPressed.get()
                        if (wasTransmitting && !shouldTransmit) {
                            justEnded = true
                        }
                    }

                    MicMode.OPEN_MIC -> {
                        rmsDb = if (isMuted) VoxDetector.MIN_DB else voxDetector.measureFrameOnly(currPcm, read, nowMs)
                        peakDb = if (isMuted) VoxDetector.MIN_DB else voxDetector.lastPeakDb
                        clipped = !isMuted && voxDetector.lastClipped
                        shouldTransmit = !isMuted
                        if (wasTransmitting && !shouldTransmit) {
                            justEnded = true
                        }
                    }

                    MicMode.VOX -> {
                        if (isMuted) {
                            rmsDb = VoxDetector.MIN_DB
                            peakDb = VoxDetector.MIN_DB
                            clipped = false
                            shouldTransmit = false
                            if (wasTransmitting) {
                                justEnded = true
                            }
                        } else {
                            shouldTransmit = voxDetector.evaluateFrame(currPcm, read, nowMs)
                            rmsDb = voxDetector.lastRmsDb
                            peakDb = voxDetector.lastPeakDb
                            clipped = voxDetector.lastClipped
                            justOpened = voxDetector.justOpened
                            needsPreRoll = voxDetector.needsPreRoll
                            justEnded = voxDetector.justClosed
                        }
                    }
                }

                // Edge-triggered TX status update (zero polling spam)
                if (shouldTransmit != lastNotifiedTx) {
                    lastNotifiedTx = shouldTransmit
                    transmitStateListener?.invoke(shouldTransmit)
                }

                // [4] Strict DTX encoding with 1-frame VOX pre-roll & optional 40 ms super-frame
                if (shouldTransmit) {
                    router.notifyVoiceActivity()
                    if (justOpened && needsPreRoll && hasPrevPcm && prevReadCount > 0) {
                        submitFrameToTx(prevPcm, prevReadCount, nowMs)
                    }
                    submitFrameToTx(currPcm, read, nowMs)
                } else if (justEnded) {
                    if (superFrameFill > 0) {
                        encodeAndDispatch(
                            pcm = superFrameBuf,
                            sampleCount = superFrameFill,
                            nowMs = nowMs,
                            extraFlags = PacketProtocol.FLAG_END_OF_TALK,
                            seqIncrement = 1
                        )
                        superFrameFill = 0
                    } else {
                        emitEndOfTalkMarker(nowMs)
                    }
                    flushLoopbackTail()
                    codec.reset()
                }

                wasTransmitting = shouldTransmit

                // Zero-copy pointer swap for 1-frame VOX pre-roll ring
                val tmp = prevPcm
                prevPcm = currPcm
                currPcm = tmp
                prevReadCount = read
                hasPrevPcm = true

                // [5] Throttled UI Metering: <=15 Hz ONLY when observer enabled, 0 Hz when screen off!
                if (rmsDb > windowPeakRmsDb) windowPeakRmsDb = rmsDb
                if (peakDb > windowPeakSampleDb) windowPeakSampleDb = peakDb
                if (clipped) windowClipped = true

                val observerOn = meterObserverEnabled.get()
                val legacyCb = onAudioTelemetry
                val v2MeterCb = meterListener
                val rxActive = (nowMs - lastRxActivityMs) <= RX_ACTIVE_WINDOW_MS

                val intervalElapsed = (nowMs - lastMeterEmitMs) >= meterIntervalMs
                if (observerOn && intervalElapsed) {
                    lastMeterEmitMs = nowMs
                    displayRmsDb = maxOf(windowPeakRmsDb, displayRmsDb - METER_PPM_DECAY_STEP_DB)
                        .coerceIn(VoxDetector.MIN_DB, 0f)
                    displayPeakDb = maxOf(windowPeakSampleDb, displayPeakDb - METER_PPM_DECAY_STEP_DB)
                        .coerceIn(VoxDetector.MIN_DB, 0f)

                    if (v2MeterCb != null) {
                        val snapshot = voxDetector.snapshotMeterState(
                            isWindFiltered = windHighPassFilter.level != WindFilterLevel.OFF,
                            displayRmsDb = displayRmsDb,
                            displayPeakDb = displayPeakDb,
                            isGateOpenOverride = shouldTransmit,
                            isClippedOverride = windowClipped
                        )
                        v2MeterCb.invoke(snapshot)
                    }
                    if (legacyCb != null) {
                        legacyCb.invoke(displayRmsDb, shouldTransmit, rxActive)
                    }
                    windowPeakRmsDb = VoxDetector.MIN_DB
                    windowPeakSampleDb = VoxDetector.MIN_DB
                    windowClipped = false
                    lastNotifiedRx = rxActive
                } else if (!meterObserverExplicitlySet && legacyCb != null && intervalElapsed) {
                    // v0.2.0 IntercomService compatibility before Phase 3 calls setMeterObserverEnabled()
                    lastMeterEmitMs = nowMs
                    legacyCb.invoke(windowPeakRmsDb, shouldTransmit, rxActive)
                    windowPeakRmsDb = VoxDetector.MIN_DB
                    windowPeakSampleDb = VoxDetector.MIN_DB
                    windowClipped = false
                    lastNotifiedRx = rxActive
                } else if (legacyCb != null && (rxActive != lastNotifiedRx)) {
                    // Edge-only RX notification even when screen is off
                    lastNotifiedRx = rxActive
                    legacyCb.invoke(VoxDetector.MIN_DB, shouldTransmit, rxActive)
                }
            }

            // Ensure remote peers receive EOT cleanly if capture stops mid-talkspurt (e.g., call pause)
            if (wasTransmitting) {
                emitEndOfTalkMarker(SystemClock.elapsedRealtime())
                transmitStateListener?.invoke(false)
            }
        } catch (t: Throwable) {
            if (hardwareActive.get()) {
                Log.e(TAG, "captureLoop crashed", t)
            }
        } finally {
            runCatching { record.stop() }
        }
    }

    private fun encodeIntoReuseBuffer(
        pcm: ShortArray,
        sampleCount: Int,
        dest: ByteArray,
        narrowband8k: Boolean
    ): Int {
        val c = codec
        if (c is ImaAdpcmCodec) {
            return c.encodeInto(
                pcm = pcm,
                pcmOffset = 0,
                sampleCount = sampleCount,
                dest = dest,
                destOffset = 0,
                narrowband8k = narrowband8k
            )
        }
        val encoded = c.encode(pcm, sampleCount)
        val len = encoded.size.coerceAtMost(dest.size)
        System.arraycopy(encoded, 0, dest, 0, len)
        return len
    }

    private fun playbackLoop(track: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val outBuf = ShortArray(decoderCodec.frameSamples)
        var trackPlaying = false

        try {
            while (hardwareActive.get()) {
                val status = audioMixer.pollMixedFrame(outBuf, 0)
                if (status == AudioMixer.MixStatus.IDLE) {
                    if (trackPlaying) {
                        // In MODE_STREAM, stop() drains already-written speech cleanly without clipping tail
                        runCatching { track.stop() }
                        trackPlaying = false
                    }
                    // Strict 0.0% CPU zero-spin park until next RX packet, earcon, or shutdown
                    audioMixer.awaitNextActivity(hardwareActive)
                    continue
                }

                if (!trackPlaying) {
                    track.play()
                    trackPlaying = true
                }
                track.write(outBuf, 0, outBuf.size, AudioTrack.WRITE_BLOCKING)
            }
        } catch (t: Throwable) {
            if (hardwareActive.get()) {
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
        private const val LOOPBACK_SENDER_ID: Int = 0xFFFE
        private const val LOOPBACK_DELAY_FRAMES: Int = 8 // 160 ms safe buffered solo loopback
        private const val NARROWBAND_PEER_THRESHOLD: Int = 3

        const val DEFAULT_METER_INTERVAL_MS: Long = 67L // <=15 Hz visible
        const val WARM_METER_INTERVAL_MS: Long = 125L   // 8 Hz thermal warm
        const val ECO_METER_INTERVAL_MS: Long = 250L    // 4 Hz thermal eco
        private const val MIN_METER_INTERVAL_MS: Long = 66L
        private const val MAX_METER_INTERVAL_MS: Long = 500L
        private const val METER_PPM_DECAY_STEP_DB: Float = 2.5f

        private const val RX_ACTIVE_WINDOW_MS: Long = 350L
        private const val MAPS_DUCK_GAIN: Float = 0.5f

        private const val LIMITER_KNEE: Float = 26_000f
        private const val LIMITER_HEADROOM: Float = 6_767f
        private val EMPTY_BYTES = ByteArray(0)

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
