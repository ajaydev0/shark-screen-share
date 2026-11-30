package com.shark.screenshare

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import kotlin.concurrent.thread

/**
 * Captures the phone's internal/media audio (via MediaProjection, Android 10+) and emits
 * little-endian 16-bit mono PCM at [OUT_RATE] in ~20 ms chunks. Capturing happens at [CAP_RATE];
 * each pair of samples is averaged down to [OUT_RATE] to roughly halve the bandwidth.
 *
 * Only apps that allow playback capture are included — DRM-protected audio (e.g. Netflix) and
 * apps that opt out stay silent. The microphone is NOT captured.
 */
class AudioCapture(
    private val projection: MediaProjection,
    private val onPcm: (ByteArray) -> Unit,
) {
    @Volatile private var running = false
    private var worker: Thread? = null
    private var record: AudioRecord? = null

    /** @return true if internal-audio capture actually started (needs Android 10+). */
    fun start(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.w(TAG, "Internal audio capture needs Android 10+")
            return false
        }
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(CAP_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            CAP_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CAP_CHUNK * 2)

        val r = runCatching {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.onFailure { Log.w(TAG, "Internal audio capture unavailable", it) }.getOrNull()

        if (r == null) return false
        record = r
        running = true
        r.startRecording()
        Log.i(TAG, "Internal audio capture started")
        worker = thread(name = "audio-capture", isDaemon = true) { loop(r) }
        return true
    }

    fun stop() {
        running = false
        worker?.interrupt()
        worker = null
        record?.let { r ->
            runCatching { if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop() }
            runCatching { r.release() }
        }
        record = null
    }

    private fun loop(record: AudioRecord) {
        val buf = ShortArray(CAP_CHUNK)
        val out = ByteArray(OUT_CHUNK * 2)
        try {
            while (running) {
                val n = record.read(buf, 0, CAP_CHUNK)
                if (n <= 0) continue
                // Downsample pairs CAP_RATE -> OUT_RATE.
                var oi = 0
                var i = 0
                while (i + 1 < n) {
                    val avg = ((buf[i].toInt() + buf[i + 1].toInt()) / 2).coerceIn(-32768, 32767)
                    out[oi++] = (avg and 0xFF).toByte()
                    out[oi++] = ((avg shr 8) and 0xFF).toByte()
                    i += 2
                }
                if (oi > 0) onPcm(if (oi == out.size) out.copyOf() else out.copyOf(oi))
            }
        } catch (_: InterruptedException) {
            // stopping
        } catch (e: Exception) {
            Log.w(TAG, "Audio loop ended", e)
        }
    }

    private companion object {
        const val TAG = "AudioCapture"
        const val CAP_RATE = 48000
        const val OUT_RATE = 24000
        const val CAP_CHUNK = 960   // 20 ms at 48 kHz
        const val OUT_CHUNK = 480   // 20 ms at 24 kHz
    }
}
