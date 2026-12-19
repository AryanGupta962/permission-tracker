package dev.local.permissiontester

import android.Manifest.permission.RECORD_AUDIO
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

internal const val AUDIO_SAMPLE_RATE = 16000
internal const val AUDIO_CHUNK_SAMPLES = 8000 // 0.5s at 16kHz for reliable relay delivery

private val IMA_INDEX_TABLE = intArrayOf(
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8
)

private val IMA_STEP_TABLE = intArrayOf(
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
    19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
    130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
    876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
    5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
)

/**
 * Encodes 16-bit mono PCM samples into 4-bit IMA ADPCM with a 4-byte header
 * (little-endian initial predictor, step index, reserved byte).
 */
internal fun encodeImaAdpcm(samples: ShortArray, count: Int = samples.size): ByteArray {
    if (count <= 0) return ByteArray(0)
    val encodedCount = count - 1
    val out = ByteArray(4 + (encodedCount + 1) / 2)
    var predictor = samples[0].toInt()
    var stepIndex = 0
    out[0] = (predictor and 0xFF).toByte()
    out[1] = ((predictor ushr 8) and 0xFF).toByte()
    out[2] = stepIndex.toByte()
    out[3] = 0

    var outIdx = 4
    var lowNibble = true
    var currentByte = 0

    for (i in 1 until count) {
        val sample = samples[i].toInt()
        val step = IMA_STEP_TABLE[stepIndex]
        var diff = sample - predictor
        var nibble = 0
        if (diff < 0) {
            nibble = 8
            diff = -diff
        }
        var delta = step shr 3
        if (diff >= step) {
            nibble = nibble or 4
            diff -= step
            delta += step
        }
        val halfStep = step shr 1
        if (diff >= halfStep) {
            nibble = nibble or 2
            diff -= halfStep
            delta += halfStep
        }
        val quarterStep = step shr 2
        if (diff >= quarterStep) {
            nibble = nibble or 1
            delta += quarterStep
        }

        predictor = if ((nibble and 8) != 0) predictor - delta else predictor + delta
        predictor = predictor.coerceIn(-32768, 32767)
        stepIndex = (stepIndex + IMA_INDEX_TABLE[nibble]).coerceIn(0, 88)

        if (lowNibble) {
            currentByte = nibble and 0x0F
            lowNibble = false
        } else {
            out[outIdx++] = (currentByte or ((nibble and 0x0F) shl 4)).toByte()
            lowNibble = true
        }
    }
    if (!lowNibble) {
        out[outIdx] = currentByte.toByte()
    }
    return out
}

internal fun packAudioPacket(
    samples: ShortArray,
    count: Int,
    sampleRate: Int,
    keyBytes: ByteArray,
    encoder: (ByteArray) -> String,
    time: Long = System.currentTimeMillis()
): EncryptedPacket {
    val adpcm = encodeImaAdpcm(samples, count)
    val payload = """{"t":$time,"sr":$sampleRate,"n":$count,"data":"${encoder(adpcm)}"}"""
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
    return EncryptedPacket(
        iv = encoder(cipher.iv),
        data = encoder(cipher.doFinal(payload.toByteArray()))
    )
}

internal object MicCapture {
    suspend fun stream(
        context: Context,
        shouldContinue: () -> Boolean,
        onChunk: suspend (ShortArray, Int) -> Unit
    ) {
        if (context.checkSelfPermission(RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val minBufferBytes = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufferBytes <= 0) return
        val bufferBytes = maxOf(minBufferBytes, AUDIO_CHUNK_SAMPLES * 4)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
        } catch (_: SecurityException) {
            return
        } catch (_: IllegalArgumentException) {
            return
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        val noiseSuppressor = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            else null
        }.getOrNull()
        val agc = runCatching {
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true }
            else null
        }.getOrNull()

        val chunk = ShortArray(AUDIO_CHUNK_SAMPLES)
        try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return
            while (currentCoroutineContext().isActive && shouldContinue()) {
                var offset = 0
                while (offset < AUDIO_CHUNK_SAMPLES && currentCoroutineContext().isActive && shouldContinue()) {
                    val read = recorder.read(chunk, offset, AUDIO_CHUNK_SAMPLES - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset > 0 && currentCoroutineContext().isActive && shouldContinue()) {
                    onChunk(chunk, offset)
                } else if (offset <= 0) {
                    break
                }
            }
        } finally {
            runCatching { noiseSuppressor?.release() }
            runCatching { agc?.release() }
            runCatching { recorder.stop() }
            recorder.release()
        }
    }
}
