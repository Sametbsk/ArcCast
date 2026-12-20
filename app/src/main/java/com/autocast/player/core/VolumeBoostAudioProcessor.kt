package com.autocast.player.core

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.tanh

/**
 * Real-time PCM volume booster with soft-clipping protection for ExoPlayer.
 * Works globally across all ExoPlayer sources (YouTube, local files, Live TV, Twitch/Kick, Sniffer)
 * without relying on device/HAL audio effects.
 */
@UnstableApi
class VolumeBoostAudioProcessor : BaseAudioProcessor() {

    @Volatile
    var boostPercent: Int = AppSettings.DEFAULT_AUDIO_BOOST_PERCENT

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val currentBoost = boostPercent
        val out = replaceOutputBuffer(remaining)

        if (currentBoost <= 100) {
            out.put(inputBuffer)
            out.flip()
            return
        }

        val gain = currentBoost / 100f
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> {
                var i = inputBuffer.position()
                val limit = inputBuffer.limit()
                while (i + 1 < limit) {
                    val sample = inputBuffer.getShort(i)
                    val normalized = (sample / 32768f) * gain
                    val limited = softLimit(normalized)
                    val boosted = (limited * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    out.putShort(boosted)
                    i += 2
                }
                inputBuffer.position(limit)
            }
            C.ENCODING_PCM_FLOAT -> {
                var i = inputBuffer.position()
                val limit = inputBuffer.limit()
                while (i + 3 < limit) {
                    val sample = inputBuffer.getFloat(i) * gain
                    out.putFloat(softLimit(sample))
                    i += 4
                }
                inputBuffer.position(limit)
            }
            else -> {
                out.put(inputBuffer)
            }
        }
        out.flip()
    }

    /**
     * Smooth soft-knee limiter above 0.80 so boosted audio sounds loud and clear
     * without harsh digital clipping on car speakers.
     */
    private fun softLimit(value: Float): Float {
        val a = abs(value)
        if (a <= 0.80f) return value
        val excess = (a - 0.80f) / 0.20f
        val compressed = 0.80f + 0.20f * tanh(excess.toDouble()).toFloat()
        return compressed * sign(value)
    }
}
