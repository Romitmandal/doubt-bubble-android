package com.romit.doubtbubble.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

class DialTickSound(context: Context) {

    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private val tickPcm: ShortArray by lazy {
        generateMechanicalClick(
            durationMs = 8,
            primaryFreqHz = 2450.0,
            secondaryFreqHz = 4100.0,
            decayRate = 550.0,
            noiseMix = 0.22,
            peakScale = 0.78
        )
    }

    private val tockPcm: ShortArray by lazy {
        generateMechanicalClick(
            durationMs = 11,
            primaryFreqHz = 1050.0,
            secondaryFreqHz = 1720.0,
            decayRate = 380.0,
            noiseMix = 0.18,
            peakScale = 0.86
        )
    }

    private var tickTrack: AudioTrack? = null
    private var tockTrack: AudioTrack? = null
    private var lastPlayUptimeMs: Long = 0L

    @Volatile
    private var released = false

    fun playTick(volume: Float, pitchRate: Float) {
        playInternal(isHour = false, volume = volume, pitchRate = pitchRate)
    }

    fun playTock(volume: Float, pitchRate: Float) {
        playInternal(isHour = true, volume = volume, pitchRate = pitchRate)
    }

    private fun playInternal(isHour: Boolean, volume: Float, pitchRate: Float) {
        if (released) return

        val ringerMode = try {
            audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        } catch (_: Throwable) {
            AudioManager.RINGER_MODE_NORMAL
        }
        if (ringerMode != AudioManager.RINGER_MODE_NORMAL) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastPlayUptimeMs < MIN_PLAY_GAP_MS) return
        lastPlayUptimeMs = now

        val safeVolume = volume.coerceIn(0.05f, 1.0f)
        val safeRate = pitchRate.coerceIn(0.6f, 1.8f)

        try {
            executor.execute {
                if (released) return@execute
                val track = ensureTrack(isHour) ?: return@execute
                try {
                    track.stop()
                } catch (_: Throwable) {
                }
                try {
                    track.reloadStaticData()
                    track.setVolume(safeVolume)
                    try {
                        val targetRate = (SAMPLE_RATE * safeRate)
                            .roundToInt()
                            .coerceIn(SAMPLE_RATE / 2, SAMPLE_RATE * 2)
                        track.setPlaybackRate(targetRate)
                    } catch (_: Throwable) {
                    }
                    track.play()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun release() {
        if (released) return
        released = true
        try {
            executor.execute {
                releaseTrackSafe(tickTrack)
                tickTrack = null
                releaseTrackSafe(tockTrack)
                tockTrack = null
            }
        } catch (_: Throwable) {
        }
        try {
            executor.shutdown()
        } catch (_: Throwable) {
        }
    }

    private fun ensureTrack(isHour: Boolean): AudioTrack? {
        return if (isHour) {
            tockTrack ?: buildStaticTrack(tockPcm)?.also { tockTrack = it }
        } else {
            tickTrack ?: buildStaticTrack(tickPcm)?.also { tickTrack = it }
        }
    }

    private fun buildStaticTrack(pcm: ShortArray): AudioTrack? {
        return try {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                null
            } else {
                track.write(pcm, 0, pcm.size)
                track
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseTrackSafe(track: AudioTrack?) {
        if (track == null) return
        try {
            track.stop()
        } catch (_: Throwable) {
        }
        try {
            track.release()
        } catch (_: Throwable) {
        }
    }

    private fun generateMechanicalClick(
        durationMs: Int,
        primaryFreqHz: Double,
        secondaryFreqHz: Double,
        decayRate: Double,
        noiseMix: Double,
        peakScale: Double
    ): ShortArray {
        val activeSamples = ((SAMPLE_RATE * durationMs) / 1000.0).roundToInt().coerceAtLeast(1)
        val bufferSamples = maxOf(activeSamples, MIN_STATIC_SAMPLES)
        val pcm = ShortArray(bufferSamples)

        var rng = (primaryFreqHz * 1000.0).toInt() xor 0x5F3759DF
        val attackSamples = (SAMPLE_RATE * 0.0003).roundToInt().coerceAtLeast(1)

        for (i in 0 until activeSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val attack = if (i < attackSamples) i.toDouble() / attackSamples else 1.0
            val fadeOutProgress = i.toDouble() / activeSamples
            val tailWindow = if (fadeOutProgress > 0.85) {
                0.5 * (1.0 + cos(PI * (fadeOutProgress - 0.85) / 0.15))
            } else {
                1.0
            }
            val env = attack * exp(-decayRate * t) * tailWindow

            rng = rng * 1664525 + 1013904223
            val white = ((rng ushr 16) and 0xFFFF) / 32768.0 - 1.0
            val noiseEnv = exp(-decayRate * 2.4 * t)

            val tone = 0.72 * sin(2.0 * PI * primaryFreqHz * t) +
                0.28 * sin(2.0 * PI * secondaryFreqHz * t)
            val sample = (tone * env + white * noiseMix * noiseEnv * attack * tailWindow) * peakScale
            pcm[i] = (sample * Short.MAX_VALUE).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return pcm
    }

    companion object {
        private const val SAMPLE_RATE = 44100
        private const val MIN_STATIC_SAMPLES = 2048
        private const val MIN_PLAY_GAP_MS = 25L
    }
}
