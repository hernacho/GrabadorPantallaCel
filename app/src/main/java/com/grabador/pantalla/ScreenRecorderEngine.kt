package com.grabador.pantalla

import android.annotation.SuppressLint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.view.Surface
import java.io.FileDescriptor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max

/**
 * Motor de grabación: video de la pantalla (MediaProjection + MediaCodec H.264) y
 * audio (AudioPlaybackCapture para el sonido interno y/o micrófono, mezclados y
 * codificados en AAC), todo muxeado a un MP4.
 */
class ScreenRecorderEngine(
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int,
    private val wantInternalAudio: Boolean,
    private val wantMic: Boolean,
    private val outputFd: FileDescriptor
) {
    companion object {
        private const val SAMPLE_RATE = 44100
        private const val CHUNK_SHORTS = 2048 // 1024 frames estéreo (~23 ms)
    }

    private class Pending(val track: Int, val data: ByteArray, val info: MediaCodec.BufferInfo)

    private val lock = Any()
    private val pending = ArrayList<Pending>()

    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var videoTrack = -1
    private var audioTrack = -1
    private var hasAudio = false

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var internalRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    @Volatile
    private var stopRequested = false
    private var startUs = 0L

    /** true si al terminar quedó un MP4 válido con datos. */
    @Volatile
    var wroteData = false
        private set

    /** Resumen de qué audio se está grabando realmente. */
    var audioSummary: String = "Solo video"
        private set

    // ---------------------------------------------------------------- inicio

    fun start() {
        startUs = System.nanoTime() / 1000
        muxer = MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        setupAudio()
        setupVideo()
        videoThread = Thread({ safely { drainVideo() } }, "rec-video").also { it.start() }
        if (hasAudio) {
            audioThread = Thread({ safely { audioLoop() } }, "rec-audio").also { it.start() }
        }
    }

    private fun setupVideo() {
        val bitrate = (width * height * 4).coerceIn(2_000_000, 8_000_000)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Si la pantalla no cambia, repite el último cuadro para no dejar huecos.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = enc.createInputSurface()
        enc.start()
        videoEncoder = enc

        virtualDisplay = projection.createVirtualDisplay(
            "GrabadorPantalla",
            width, height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface, null, null
        )
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = max(minBuf, CHUNK_SHORTS * 2) * 2
        val pcmFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        if (wantInternalAudio) {
            internalRecord = try {
                val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val rec = AudioRecord.Builder()
                    .setAudioFormat(pcmFormat)
                    .setBufferSizeInBytes(bufSize)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build()
                if (rec.state == AudioRecord.STATE_INITIALIZED) rec else { rec.release(); null }
            } catch (e: Exception) {
                null
            }
        }

        if (wantMic) {
            micRecord = try {
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) rec else { rec.release(); null }
            } catch (e: Exception) {
                null
            }
        }

        hasAudio = internalRecord != null || micRecord != null

        audioSummary = when {
            internalRecord != null && micRecord != null -> "Audio interno + micrófono"
            internalRecord != null -> "Audio interno"
            micRecord != null -> "Micrófono"
            wantInternalAudio || wantMic -> "Solo video (no se pudo iniciar el audio)"
            else -> "Solo video"
        }
        if (wantInternalAudio && internalRecord == null && micRecord != null) {
            audioSummary += " (el audio interno no estuvo disponible)"
        }
        if (wantMic && micRecord == null && internalRecord != null) {
            audioSummary += " (el micrófono no estuvo disponible)"
        }

        if (hasAudio) {
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            audioEncoder = enc
        }
    }

    // ----------------------------------------------------------------- video

    private fun drainVideo() {
        val enc = videoEncoder ?: return
        val info = MediaCodec.BufferInfo()
        var base = -1L
        while (true) {
            val idx = enc.dequeueOutputBuffer(info, 10_000)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(lock) {
                    videoTrack = muxer!!.addTrack(enc.outputFormat)
                    tryStartMuxer()
                }
                idx >= 0 -> {
                    val buf = enc.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (buf != null && info.size > 0) {
                        if (base < 0) {
                            base = if (abs(info.presentationTimeUs - startUs) < 10_000_000L) startUs
                            else info.presentationTimeUs
                        }
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        info.presentationTimeUs = max(0L, info.presentationTimeUs - base)
                        writeSample(videoTrack, buf, info)
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    // ----------------------------------------------------------------- audio

    private fun audioLoop() {
        val enc = audioEncoder ?: return
        val info = MediaCodec.BufferInfo()
        val bufA = ShortArray(CHUNK_SHORTS)
        val bufB = ShortArray(CHUNK_SHORTS)
        val bytes = ByteArray(CHUNK_SHORTS * 2)
        var totalFrames = 0L
        var basePts = -1L

        internalRecord?.startRecording()
        micRecord?.startRecording()

        while (true) {
            val stop = stopRequested
            var n = 0

            if (!stop) {
                val nA = internalRecord?.read(bufA, 0, CHUNK_SHORTS)?.coerceAtLeast(0) ?: 0
                val nB = micRecord?.read(bufB, 0, CHUNK_SHORTS)?.coerceAtLeast(0) ?: 0
                if (nA < CHUNK_SHORTS) java.util.Arrays.fill(bufA, nA, CHUNK_SHORTS, 0)
                if (nB < CHUNK_SHORTS) java.util.Arrays.fill(bufB, nB, CHUNK_SHORTS, 0)
                n = max(nA, nB)

                for (i in 0 until n) {
                    val mixed = (bufA[i].toInt() + bufB[i].toInt())
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    bytes[i * 2] = (mixed and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((mixed shr 8) and 0xFF).toByte()
                }
            }

            if (n > 0) {
                val frames = n / 2
                if (basePts < 0) {
                    val nowUs = System.nanoTime() / 1000 - startUs
                    basePts = max(0L, nowUs - frames * 1_000_000L / SAMPLE_RATE)
                }
                val pts = basePts + totalFrames * 1_000_000L / SAMPLE_RATE
                queueAudio(enc, info, bytes, n * 2, pts, 0)
                totalFrames += frames
            }

            drainAudio(enc, info, 0)

            if (stop) {
                val pts = basePts.coerceAtLeast(0L) + totalFrames * 1_000_000L / SAMPLE_RATE
                queueAudio(enc, info, bytes, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                break
            }
        }

        // Vaciar lo que queda hasta el fin de stream.
        var done = false
        var tries = 0
        while (!done && tries < 500) {
            done = drainAudio(enc, info, 10_000)
            tries++
        }
    }

    private fun queueAudio(
        enc: MediaCodec, info: MediaCodec.BufferInfo,
        data: ByteArray, size: Int, ptsUs: Long, flags: Int
    ) {
        while (true) {
            val idx = enc.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                val input = enc.getInputBuffer(idx)!!
                input.clear()
                input.put(data, 0, size)
                enc.queueInputBuffer(idx, 0, size, ptsUs, flags)
                return
            }
            drainAudio(enc, info, 0)
        }
    }

    /** Devuelve true si llegó el fin de stream. */
    private fun drainAudio(enc: MediaCodec, info: MediaCodec.BufferInfo, timeoutUs: Long): Boolean {
        while (true) {
            val idx = enc.dequeueOutputBuffer(info, timeoutUs)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(lock) {
                    audioTrack = muxer!!.addTrack(enc.outputFormat)
                    tryStartMuxer()
                }
                idx >= 0 -> {
                    val buf = enc.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        writeSample(audioTrack, buf, info)
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    // ----------------------------------------------------------------- muxer

    /** Debe llamarse con [lock] tomado. */
    private fun tryStartMuxer() {
        if (muxerStarted) return
        if (videoTrack < 0) return
        if (hasAudio && audioTrack < 0) return
        muxer!!.start()
        muxerStarted = true
        for (p in pending) {
            muxer!!.writeSampleData(p.track, ByteBuffer.wrap(p.data), p.info)
        }
        pending.clear()
    }

    private fun writeSample(track: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(lock) {
            if (muxerStarted) {
                muxer!!.writeSampleData(track, buf, info)
            } else {
                val copy = ByteArray(info.size)
                buf.get(copy)
                val infoCopy = MediaCodec.BufferInfo()
                infoCopy.set(0, info.size, info.presentationTimeUs, info.flags)
                pending.add(Pending(track, copy, infoCopy))
            }
        }
    }

    // ------------------------------------------------------------------ stop

    fun stop() {
        stopRequested = true
        try { videoEncoder?.signalEndOfInputStream() } catch (_: Exception) {}
        try { audioThread?.join(5000) } catch (_: InterruptedException) {}
        try { videoThread?.join(5000) } catch (_: InterruptedException) {}

        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}

        for (enc in listOf(videoEncoder, audioEncoder)) {
            try { enc?.stop() } catch (_: Exception) {}
            try { enc?.release() } catch (_: Exception) {}
        }
        for (rec in listOf(internalRecord, micRecord)) {
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
        }

        synchronized(lock) {
            try {
                if (muxerStarted) {
                    muxer?.stop()
                    wroteData = true
                }
            } catch (_: Exception) {
                wroteData = false
            }
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private inline fun safely(block: () -> Unit) {
        try { block() } catch (_: Throwable) {}
    }
}
