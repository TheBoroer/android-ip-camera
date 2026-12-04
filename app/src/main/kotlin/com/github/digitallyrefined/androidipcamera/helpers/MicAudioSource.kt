package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import androidx.preference.PreferenceManager
import java.io.IOException
import kotlin.math.abs

/**
 * Shared microphone capture for the RTSP audio tracks: one AudioRecord feeding an AAC-LC encoder
 * and, when [opus] is set, an Opus encoder with the same samples. Encoded frames go to
 * [onAccessUnit] tagged with their codec, with presentation time in µs on System.nanoTime.
 * Honours the same audio_gain control as the HTTP audio routes.
 */
internal class MicAudioSource(
    private val context: Context,
    private val opus: Boolean,
    private val onLog: (String) -> Unit,
    private val onAccessUnit: (RtspAudioCodec, ByteArray, Long) -> Unit
) : RtspAudioSource {
    companion object {
        /** Opus only takes 8, 12, 16, 24 or 48 kHz; AAC is happy at 48 kHz too. */
        private const val SAMPLE_RATE = 48_000
        val FORMAT = AacFormat(sampleRate = SAMPLE_RATE, channels = 1)
        private const val AAC_BIT_RATE = 64_000
        private const val OPUS_BIT_RATE = 32_000
        /**
         * 20 ms per read. That is exactly one Opus frame, so every Opus output buffer is a single
         * packet (RTP carries one per packet); the AAC encoder regroups samples into its own frames.
         */
        private const val SAMPLES_PER_READ = 960
        /** Re-anchor the sample-count clock if it drifts this far from the system clock. */
        private const val MAX_DRIFT_NS = 100_000_000L

        private fun opusFormat(): MediaFormat =
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, FORMAT.channels).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, OPUS_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, SAMPLES_PER_READ * 2 * 4)
            }

        /** True when the phone has an Opus encoder (Android 10 and later ship one). Checked once. */
        val opusSupported: Boolean by lazy {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(opusFormat()) != null
            } catch (_: Exception) {
                false
            }
        }
    }

    @Volatile private var running = false
    private var thread: Thread? = null

    override fun start() {
        running = true
        thread = Thread({ captureLoop() }, "RtspAudio").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        try { thread?.join(1_000) } catch (_: InterruptedException) {}
        thread = null
    }

    private fun captureLoop() {
        var record: AudioRecord? = null
        var aac: MediaCodec? = null
        var opusCodec: MediaCodec? = null
        try {
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) throw IOException("Invalid AudioRecord buffer size: $minBuffer")
            record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, SAMPLES_PER_READ * 2 * 4)
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException("AudioRecord could not be initialized")

            val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, FORMAT.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, SAMPLES_PER_READ * 2 * 4)
            }
            aac = startEncoder(aacFormat)
            if (opus) {
                // AAC still works without it, so a failing Opus encoder only costs the Opus track.
                opusCodec = try {
                    startEncoder(opusFormat())
                } catch (e: Exception) {
                    onLog("RTSP Opus audio unavailable: ${e.message}")
                    null
                }
            }
            record.startRecording()

            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val pcm = ByteArray(SAMPLES_PER_READ * 2)
            val aacInfo = MediaCodec.BufferInfo()
            val opusInfo = MediaCodec.BufferInfo()
            var anchorNs = 0L
            var samples = 0L
            while (running) {
                val read = record.read(pcm, 0, pcm.size)
                if (read < 0) throw IOException("AudioRecord.read failed: $read")
                if (read == 0) continue
                val count = read / 2

                // Timestamps from the sample count stay evenly spaced; the clock only re-anchors
                // them when capture stalls or drifts.
                val capturedNs = System.nanoTime() - count * 1_000_000_000L / SAMPLE_RATE
                val expectedNs = anchorNs + samples * 1_000_000_000L / SAMPLE_RATE
                if (samples == 0L || abs(expectedNs - capturedNs) > MAX_DRIFT_NS) {
                    anchorNs = capturedNs
                    samples = 0
                }
                val ptsUs = (anchorNs + samples * 1_000_000_000L / SAMPLE_RATE) / 1000
                samples += count

                val gain = prefs.getString("audio_gain", "1.0")?.toFloatOrNull() ?: 1.0f
                if (gain != 1.0f) applyGain(pcm, read, gain)

                feed(aac, pcm, read, ptsUs)
                drain(aac, aacInfo, RtspAudioCodec.AAC)
                opusCodec?.let {
                    feed(it, pcm, read, ptsUs)
                    drain(it, opusInfo, RtspAudioCodec.OPUS)
                }
            }
        } catch (e: SecurityException) {
            onLog("RTSP audio unavailable: microphone permission not granted")
        } catch (e: Exception) {
            if (running) onLog("RTSP audio stopped: ${e.message}")
        } finally {
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            for (codec in listOfNotNull(aac, opusCodec)) {
                try { codec.stop() } catch (_: Exception) {}
                try { codec.release() } catch (_: Exception) {}
            }
        }
    }

    private fun startEncoder(format: MediaFormat): MediaCodec {
        val codec = MediaCodec.createEncoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
        return codec
    }

    private fun feed(codec: MediaCodec, pcm: ByteArray, length: Int, ptsUs: Long) {
        val input = codec.dequeueInputBuffer(10_000)
        if (input < 0) return
        val buffer = codec.getInputBuffer(input)
        if (buffer != null && buffer.capacity() >= length) {
            buffer.clear()
            buffer.put(pcm, 0, length)
            codec.queueInputBuffer(input, 0, length, ptsUs, 0)
        } else {
            codec.queueInputBuffer(input, 0, 0, ptsUs, 0)
        }
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, kind: RtspAudioCodec) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index < 0) continue // output format / buffers changed
            try {
                // Codec config (AAC's AudioSpecificConfig, Opus's OpusHead) travels in the SDP or
                // not at all, never as media.
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val buffer = codec.getOutputBuffer(index)
                if (!isConfig && buffer != null && info.size > 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val accessUnit = ByteArray(info.size)
                    buffer.get(accessUnit)
                    onAccessUnit(kind, accessUnit, info.presentationTimeUs)
                }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
        }
    }

    /** In-place gain on 16-bit little-endian PCM, clamped to avoid wrap-around. */
    private fun applyGain(buffer: ByteArray, length: Int, gain: Float) {
        var i = 0
        while (i + 1 < length) {
            val sample = ((buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xff)).toShort()
            val amplified = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buffer[i] = amplified.toByte()
            buffer[i + 1] = (amplified shr 8).toByte()
            i += 2
        }
    }
}
