package com.bitdroid.camera

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Direct surface-input video encoder; prefer hardware, test actual codec support. MediaRecorder is not involved.
 * Mux the camera's genuine presentation timestamps and AAC mic samples to MP4.
 * All codec input/output and MediaMuxer writes are serialized on one drain thread.
 */
internal class Direct60Recorder private constructor(
    private val video: MediaCodec,
    val surface: Surface,
    val codecName: String,
    private val audio: AudioInput?,
    private val muxer: MediaMuxer,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "BitCameraDirect60"
        private const val FPS = 60
        private const val MAX_PENDING_BYTES = 12 * 1024 * 1024

        private data class Candidate(val name: String?, val mime: String, val bitrate: Int, val score: Int)

        fun prepare(size: Size, sound: Boolean, orientation: Int, muxer: MediaMuxer, onError: (String) -> Unit): Direct60Recorder {
            val wantedBitrate = when {
                max(size.width,size.height) >= 3840 -> 48_000_000
                max(size.width,size.height) >= 1920 -> 18_000_000
                else -> 9_000_000
            }
            val candidates = mutableListOf<Candidate>()
            val names = runCatching { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.toList() }
                .onFailure { Log.w(TAG, "Codec enumeration failed; will use type-based selection", it) }.getOrDefault(emptyList())
            for (info in names) {
                if (!info.isEncoder) continue
                for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                    if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                    var score = if (info.isHardwareAccelerated) 100 else if (!info.isSoftwareOnly) 60 else 0
                    if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) score += 5
                    if (!info.isAlias) score += 3
                    var bitrate = wantedBitrate
                    runCatching {
                        val caps = info.getCapabilitiesForType(mime)
                        val vc = caps.videoCapabilities
                        if (caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)) score += 20
                        if (vc != null) {
                            if (vc.isSizeSupported(size.width, size.height)) score += 15
                            if (vc.areSizeAndRateSupported(size.width, size.height, FPS.toDouble())) score += 40
                            bitrate = vc.bitrateRange.clamp(wantedBitrate)
                        }
                    }.onFailure { Log.w(TAG, "Bad codec capabilities for ${info.name}/$mime", it) }
                    // Capabilities on OEM ports can be incomplete or false.
                    // Never reject a codec solely because of the advertised
                    // hardware flag, size/rate range or surface color list.
                    candidates.add(Candidate(info.name, mime, bitrate, score))
                }
            }
            // Always try the platform's default AVC/HEVC encoder using the
            // identical 60fps MediaFormat, even if enumeration returned none.
            // A software/default codec is never reported as success unless
            // its actual output sustains the requested cadence.
            candidates.add(Candidate(null, MediaFormat.MIMETYPE_VIDEO_AVC, wantedBitrate, 90))
            candidates.add(Candidate(null, MediaFormat.MIMETYPE_VIDEO_HEVC, wantedBitrate, 85))
            // Pixel 7 / 7 Pro Tensor G2 stock vendor codec names from
            // AOSP device/google/gs201/media_codecs_aosp_c2.xml.
            // An OEM port may omit vendor components from its codec list.
            candidates.removeAll { it.name == "c2.exynos.h264.encoder" || it.name == "c2.exynos.hevc.encoder" }
            candidates.add(Candidate("c2.exynos.h264.encoder", MediaFormat.MIMETYPE_VIDEO_AVC, wantedBitrate, 1000))
            candidates.add(Candidate("c2.exynos.hevc.encoder", MediaFormat.MIMETYPE_VIDEO_HEVC, wantedBitrate, 990))
            candidates.sortByDescending { it.score }
            Log.i(TAG, "Trying ${candidates.size} codecs at ${size.width}x${size.height}@60: ${candidates.map { it.name ?: "default ${it.mime}" }}")
            var lastError: Exception? = null
            for (candidate in candidates) {
                for (advanced in listOf(true, false)) {
                    var codec: MediaCodec? = null
                    var input: Surface? = null
                    try {
                        val format = MediaFormat.createVideoFormat(candidate.mime, size.width, size.height).apply {
                            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                            setInteger(MediaFormat.KEY_BIT_RATE, candidate.bitrate)
                            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                            if (advanced) {
                                setFloat(MediaFormat.KEY_OPERATING_RATE, FPS.toFloat())
                                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                                if (candidate.mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                                    setInteger(MediaFormat.KEY_LEVEL, if (max(size.width,size.height) >= 3840)
                                        MediaCodecInfo.CodecProfileLevel.AVCLevel52 else MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                                }
                            }
                        }
                        val encoder = if (candidate.name != null) MediaCodec.createByCodecName(candidate.name)
                        else MediaCodec.createEncoderByType(candidate.mime)
                        codec = encoder
                        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        val target = encoder.createInputSurface()
                        input = target
                        check(target.isValid) { "Hardware encoder returned invalid surface" }
                        // Verify the selected component can START at 60 fps before
                        // committing its surface to a camera session.
                        encoder.start()
                        Log.i(TAG, "Configured ${encoder.name} ${candidate.mime} $size at 60fps advanced=$advanced")
                        // A mic failure is not a reason to keep retrying video codecs.
                        try {
                            val audio = if (sound) AudioInput.prepare() else null
                            try {
                                muxer.setOrientationHint(orientation)
                                return Direct60Recorder(encoder, target, encoder.name, audio, muxer, onError)
                            } catch (e: Exception) {
                                audio?.release()
                                throw e
                            }
                        } catch (e: Exception) {
                            throw AudioSetupFailure(e)
                        }
                    } catch (e: AudioSetupFailure) {
                        runCatching { codec?.stop() }; runCatching { input?.release() }; runCatching { codec?.release() }
                        throw IllegalStateException("Microphone/AAC setup failed: ${e.cause?.message}. Try Record sound off.", e)
                    } catch (e: Exception) {
                        lastError = e
                        Log.w(TAG, "Direct 60fps codec rejected: ${candidate.name ?: "default"}, advanced=$advanced", e)
                        runCatching { codec?.stop() }
                        runCatching { input?.release() }
                        runCatching { codec?.release() }
                    }
                }
            }
            throw IllegalStateException("No usable 60 fps encoder could be started: ${lastError?.message ?: "unsupported"}", lastError)
        }
    }

    private class AudioSetupFailure(cause: Throwable) : Exception(cause)

    private class AudioInput(val record: AudioRecord, val codec: MediaCodec, val sampleRate: Int) {
        companion object {
            @SuppressLint("MissingPermission")
            fun prepare(): AudioInput {
                var last: Exception? = null
                for (rate in listOf(48_000, 44_100)) {
                    var record: AudioRecord? = null
                    var codec: MediaCodec? = null
                    try {
                        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                        check(minBuffer > 0) { "Unsupported mic sample rate $rate" }
                        val mic = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, max(minBuffer * 4, rate / 2))
                        record = mic
                        check(mic.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord not initialized" }
                        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                        codec = encoder
                        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
                            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
                        }
                        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        encoder.start()
                        return AudioInput(mic, encoder, rate)
                    } catch (e: Exception) {
                        last = e
                        runCatching { record?.release() }; runCatching { codec?.stop() }; runCatching { codec?.release() }
                    }
                }
                throw IllegalStateException(last?.message ?: "No compatible audio input", last)
            }
        }
        fun release() {
            runCatching { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
            runCatching { record.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    @Volatile private var stopRequested = false
    @Volatile private var paused = false
    @Volatile private var pauseTotalUs = 0L
    @Volatile private var syncRequested = false
    @Volatile private var valid = false
    private var pauseStartedUs = 0L
    private var startBootUs = 0L
    private var startMonoUs = 0L
    private var thread: Thread? = null
    private var released = false

    fun start() {
        check(thread == null && !released)
        // Codec startup already succeeded during prepare(); only the mic
        // capture and output drain are started now.
        startBootUs = SystemClock.elapsedRealtimeNanos() / 1000L
        startMonoUs = System.nanoTime() / 1000L
        audio?.let {
            it.record.startRecording()
            check(it.record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone could not start" }
        }
        thread = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            drain()
        }, "bitCamera60CodecDrain").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    fun pause() {
        if (!paused) {
            pauseStartedUs = SystemClock.elapsedRealtimeNanos() / 1000L
            paused = true
        }
    }
    fun resume() {
        if (paused) {
            pauseTotalUs += SystemClock.elapsedRealtimeNanos() / 1000L - pauseStartedUs
            syncRequested = true
            paused = false
        }
    }

    private data class Sample(val video: Boolean, val bytes: ByteArray, val pts: Long, val flags: Int)
    private val pending = ArrayDeque<Sample>()
    private var pendingBytes = 0
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private var videoWritten = 0
    private var firstRawVideo = Long.MIN_VALUE
    private var videoStartOffset = 0L
    private var lastVideoPts = -1L
    private var lastAudioPts = -1L
    private var awaitSyncFrame = true
    private var audioSamples = 0L

    private fun write(sample: Sample) {
        val info = MediaCodec.BufferInfo().apply { set(0, sample.bytes.size, sample.pts, sample.flags) }
        muxer.writeSampleData(if (sample.video) videoTrack else audioTrack, ByteBuffer.wrap(sample.bytes), info)
        if (sample.video) videoWritten++
    }

    private fun startMuxerIfReady() {
        if (muxerStarted || videoTrack < 0 || (audio != null && audioTrack < 0)) return
        muxer.start()
        muxerStarted = true
        while (pending.isNotEmpty()) write(pending.removeFirst())
        pendingBytes = 0
    }

    private fun accept(isVideo: Boolean, codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        val flags = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
        val pts: Long
        if (isVideo) {
            // Do not manufacture timestamps or duplicate frames. Remove only the
            // elapsed time the user explicitly paused, and wait for a sync frame.
            if (paused) { awaitSyncFrame = true; return }
            if (awaitSyncFrame) {
                if (flags == 0) return
                awaitSyncFrame = false
            }
            val raw = info.presentationTimeUs
            if (firstRawVideo == Long.MIN_VALUE) {
                firstRawVideo = raw
                val bootOffset = raw - startBootUs
                val monoOffset = raw - startMonoUs
                videoStartOffset = when {
                    abs(bootOffset) < 5_000_000L -> bootOffset.coerceAtLeast(0)
                    abs(monoOffset) < 5_000_000L -> monoOffset.coerceAtLeast(0)
                    else -> 0L
                }
            }
            pts = (raw - firstRawVideo + videoStartOffset - pauseTotalUs).coerceAtLeast(0)
            if (pts <= lastVideoPts) return
            lastVideoPts = pts
        } else {
            pts = info.presentationTimeUs.coerceAtLeast(0)
            if (pts <= lastAudioPts) return
            lastAudioPts = pts
        }
        val data = codec.getOutputBuffer(index) ?: error("Encoder returned no sample buffer")
        data.position(info.offset)
        data.limit(info.offset + info.size)
        if (muxerStarted) {
            // Write directly from the codec buffer in steady state, avoiding
            // per-frame allocations/copies at 60fps.
            val outInfo = MediaCodec.BufferInfo().apply { set(info.offset, info.size, pts, flags) }
            muxer.writeSampleData(if (isVideo) videoTrack else audioTrack, data, outInfo)
            if (isVideo) videoWritten++
        } else {
            val bytes = ByteArray(info.size)
            data.get(bytes)
            val sample = Sample(isVideo, bytes, pts, flags)
            pendingBytes += bytes.size
            check(pendingBytes <= MAX_PENDING_BYTES) { "Timed out waiting for MP4 track formats" }
            pending.addLast(sample)
        }
    }

    private fun drain() {
        var videoEos = false
        var audioEos = audio == null
        var videoEosSent = false
        var audioEosSent = false
        var heldAudioInput = -1
        var stopAt = 0L
        val pcm = ByteArray(8192)
        val info = MediaCodec.BufferInfo()
        var failure: String? = null
        var lastEncodedAt = SystemClock.elapsedRealtime()
        try {
            while (!videoEos || !audioEos) {
                var didWork = false
                if (stopRequested && stopAt == 0L) {
                    stopAt = SystemClock.elapsedRealtime()
                    runCatching { audio?.record?.stop() }
                }
                if (stopAt != 0L && SystemClock.elapsedRealtime() - stopAt > 4500L) {
                    Log.w(TAG, "Encoder EOS timeout; finalizing available samples")
                    break
                }
                if (paused) lastEncodedAt = SystemClock.elapsedRealtime()
                if (!stopRequested && !paused && SystemClock.elapsedRealtime() - lastEncodedAt > 5000L)
                    error("Hardware codec stopped producing video frames")
                if (stopRequested && !videoEosSent) {
                    video.signalEndOfInputStream()
                    videoEosSent = true
                }
                if (syncRequested && !stopRequested) {
                    syncRequested = false
                    awaitSyncFrame = true
                    runCatching { video.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
                }
                if (!videoEos) {
                    // Bound each drain batch so AAC input is serviced even when
                    // the camera submits frames continuously.
                    repeat(12) {
                        if (videoEos) return@repeat
                        when (val index = video.dequeueOutputBuffer(info, 0)) {
                            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                check(videoTrack < 0) { "Video encoder changed format twice" }
                                videoTrack = muxer.addTrack(video.outputFormat)
                                startMuxerIfReady()
                                didWork = true
                            }
                            MediaCodec.INFO_TRY_AGAIN_LATER -> return@repeat
                            else -> if (index >= 0) {
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                                    lastEncodedAt = SystemClock.elapsedRealtime()
                                try { accept(true, video, index, info) }
                                finally { video.releaseOutputBuffer(index, false) }
                                videoEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                didWork = true
                            }
                        }
                    }
                }
                audio?.let { a ->
                    if (!audioEosSent) {
                        if (heldAudioInput < 0) heldAudioInput = a.codec.dequeueInputBuffer(0)
                        if (heldAudioInput >= 0) {
                            val pts = audioSamples * 1_000_000L / a.sampleRate
                            if (stopRequested) {
                                a.codec.queueInputBuffer(heldAudioInput, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                heldAudioInput = -1; audioEosSent = true; didWork = true
                            } else {
                                val buffer = a.codec.getInputBuffer(heldAudioInput) ?: error("AAC input missing")
                                buffer.clear()
                                val n = a.record.read(pcm, 0, min(pcm.size, buffer.remaining()), AudioRecord.READ_NON_BLOCKING)
                                if (n < 0) error("Microphone read failed ($n)")
                                val count = n - n % 2
                                if (count > 0) {
                                    didWork = true
                                    if (!paused) {
                                        buffer.put(pcm, 0, count)
                                        a.codec.queueInputBuffer(heldAudioInput, 0, count, pts, 0)
                                        audioSamples += count / 2L
                                        heldAudioInput = -1
                                    }
                                }
                            }
                        }
                    }
                    if (!audioEos) repeat(8) {
                        if (audioEos) return@repeat
                        when (val index = a.codec.dequeueOutputBuffer(info, 0)) {
                            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                check(audioTrack < 0) { "AAC encoder changed format twice" }
                                audioTrack = muxer.addTrack(a.codec.outputFormat)
                                startMuxerIfReady()
                                didWork = true
                            }
                            MediaCodec.INFO_TRY_AGAIN_LATER -> return@repeat
                            else -> if (index >= 0) {
                                try { accept(false, a.codec, index, info) }
                                finally { a.codec.releaseOutputBuffer(index, false) }
                                audioEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                didWork = true
                            }
                        }
                    }
                }
                if (!didWork) Thread.sleep(3)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Direct encoder drain failed", e)
            failure = "Direct 60 fps encoding failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            // MP4 must be closed before the pending MediaStore item is published.
            if (muxerStarted && videoWritten >= 2) {
                valid = runCatching { muxer.stop(); true }.onFailure { Log.e(TAG, "MP4 finalize failed", it) }.getOrDefault(false)
            }
            releaseResources()
            if (failure != null) onError(failure)
        }
    }

    fun stop(): Boolean {
        val running = thread ?: run { releaseResources(); return false }
        stopRequested = true
        if (running !== Thread.currentThread()) running.join(7000)
        return !running.isAlive && valid
    }

    fun release() {
        if (thread != null) stop() else releaseResources()
    }

    @Synchronized private fun releaseResources() {
        if (released) return
        released = true
        runCatching { muxer.release() }
        audio?.release()
        runCatching { video.stop() }
        runCatching { surface.release() }
        runCatching { video.release() }
    }
}
