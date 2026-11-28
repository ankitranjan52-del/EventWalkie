package com.finemark.eventwalkie.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Low-latency voice capture & playback engine using Android's hardware DSP
 * (NoiseSuppressor + AcousticEchoCanceler) and 8-bit u-law compression to cut
 * wireless packet size in half with minimal CPU overhead.
 */
class LowLatencyAudioEngine(
    private val scope: CoroutineScope,
    private val onEncodedAudioFrame: (ByteArray) -> Unit
) {
    companion object {
        const val SAMPLE_RATE = 8000 // 8 kHz voice band (crisp speech, tiny packets)
        const val FRAME_SAMPLES = 320 // 40ms frames -> 320 bytes compressed
    }

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var recordJob: Job? = null

    @Volatile
    private var isRecording = false

    @SuppressLint("MissingPermission")
    fun prepare() {
        val minRecBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SAMPLES * 4)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minRecBuf
        ).also { rec ->
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
            }
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }
        }

        val minPlayBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SAMPLES * 4)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minPlayBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    fun startTransmitting() {
        if (isRecording) return
        val rec = audioRecord ?: return
        isRecording = true
        rec.startRecording()

        recordJob = scope.launch(Dispatchers.IO) {
            val pcmBuffer = ShortArray(FRAME_SAMPLES)
            val ulawBuffer = ByteArray(FRAME_SAMPLES)
            while (isActive && isRecording) {
                val read = rec.read(pcmBuffer, 0, FRAME_SAMPLES)
                if (read > 0) {
                    for (i in 0 until read) {
                        ulawBuffer[i] = linearToUlaw(pcmBuffer[i])
                    }
                    onEncodedAudioFrame(ulawBuffer.copyOf(read))
                }
            }
        }
    }

    fun stopTransmitting() {
        isRecording = false
        recordJob?.cancel()
        recordJob = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
    }

    fun playIncomingFrame(ulawData: ByteArray) {
        val track = audioTrack ?: return
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            track.play()
        }
        val pcm = ShortArray(ulawData.size)
        for (i in ulawData.indices) {
            pcm[i] = ulawToLinear(ulawData[i])
        }
        track.write(pcm, 0, pcm.size)
    }

    fun release() {
        stopTransmitting()
        noiseSuppressor?.release()
        echoCanceler?.release()
        audioRecord?.release()
        audioTrack?.release()
        audioRecord = null
        audioTrack = null
    }

    // Standard ITU-T G.711 u-law encoder (16-bit PCM -> 8-bit)
    private fun linearToUlaw(sample: Short): Byte {
        val bias = 0x84
        val clip = 32635
        var s = sample.toInt()
        val sign = if (s < 0) {
            s = -s
            0x80
        } else {
            0
        }
        if (s > clip) s = clip
        s += bias
        var exponent = 7
        var expMask = 0x4000
        while (exponent > 0 && (s and expMask) == 0) {
            exponent--
            expMask = expMask shr 1
        }
        val mantissa = (s shr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv().toByte()
    }

    // Standard ITU-T G.711 u-law decoder (8-bit -> 16-bit PCM)
    private fun ulawToLinear(ulawByte: Byte): Short {
        val ulaw = ulawByte.toInt().inv() and 0xFF
        val sign = ulaw and 0x80
        val exponent = (ulaw shr 4) and 0x07
        val mantissa = ulaw and 0x0F
        var sample = ((mantissa shl 3) + 0x84) shl exponent
        sample -= 0x84
        return (if (sign != 0) -sample else sample).toShort()
    }
}
