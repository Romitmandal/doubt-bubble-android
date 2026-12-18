package com.romit.doubtbubble.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

class DialTickSound(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private var soundPool: SoundPool? = null
    private var lastPlayUptimeMs: Long = 0L

    @Volatile
    private var tickSoundId: Int = 0

    @Volatile
    private var tockSoundId: Int = 0

    @Volatile
    private var tickLoaded: Boolean = false

    @Volatile
    private var tockLoaded: Boolean = false

    @Volatile
    private var released: Boolean = false

    init {
        try {
            executor.execute { initSoundPoolOnWorker() }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to schedule SoundPool initialization", t)
        }
    }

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
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to read ringerMode", t)
            AudioManager.RINGER_MODE_NORMAL
        }
        if (ringerMode != AudioManager.RINGER_MODE_NORMAL) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastPlayUptimeMs < MIN_PLAY_GAP_MS) return
        lastPlayUptimeMs = now

        val safeVolume = volume.coerceIn(0.35f, 1.0f)
        val safeRate = pitchRate.coerceIn(0.85f, 1.25f)

        try {
            executor.execute {
                if (released) return@execute
                val pool = soundPool ?: run {
                    initSoundPoolOnWorker()
                    soundPool
                } ?: return@execute

                val soundId = if (isHour) tockSoundId else tickSoundId
                val isLoaded = if (isHour) tockLoaded else tickLoaded
                if (soundId == 0 || !isLoaded) return@execute

                try {
                    val streamId = pool.play(soundId, safeVolume, safeVolume, 1, 0, safeRate)
                    if (streamId == 0) {
                        Log.e(TAG, "SoundPool.play returned 0 (soundId=$soundId, isHour=$isHour)")
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "SoundPool.play failed", t)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to enqueue dial sound playback", t)
        }
    }

    fun release() {
        if (released) return
        released = true
        tickLoaded = false
        tockLoaded = false
        tickSoundId = 0
        tockSoundId = 0

        try {
            executor.execute {
                try {
                    soundPool?.release()
                } catch (t: Throwable) {
                    Log.e(TAG, "Error releasing SoundPool", t)
                } finally {
                    soundPool = null
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to schedule SoundPool release", t)
        }
        try {
            executor.shutdown()
        } catch (t: Throwable) {
            Log.e(TAG, "Error shutting down sound executor", t)
        }
    }

    private fun initSoundPoolOnWorker() {
        if (released || soundPool != null) return
        try {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val pool = SoundPool.Builder()
                .setMaxStreams(4)
                .setAudioAttributes(attributes)
                .build()

            pool.setOnLoadCompleteListener { _, sampleId, status ->
                if (status != 0) {
                    Log.e(TAG, "SoundPool load error sampleId=$sampleId status=$status")
                    return@setOnLoadCompleteListener
                }
                when (sampleId) {
                    tickSoundId -> tickLoaded = true
                    tockSoundId -> tockLoaded = true
                }
            }

            val tickFile = File(appContext.cacheDir, TICK_WAV_NAME)
            val tickPcm = generateMechanicalClick(
                durationMs = 19,
                primaryFreqHz = 2100.0,
                secondaryFreqHz = 3600.0,
                decayRate = 185.0,
                noiseMix = 0.25,
                peakScale = 0.88
            )
            ensureWavFile(tickFile, tickPcm)

            val tockFile = File(appContext.cacheDir, TOCK_WAV_NAME)
            val tockPcm = generateMechanicalClick(
                durationMs = 25,
                primaryFreqHz = 920.0,
                secondaryFreqHz = 1480.0,
                decayRate = 140.0,
                noiseMix = 0.22,
                peakScale = 0.94
            )
            ensureWavFile(tockFile, tockPcm)

            soundPool = pool
            tickSoundId = pool.load(tickFile.absolutePath, 1)
            tockSoundId = pool.load(tockFile.absolutePath, 1)
            if (tickSoundId == 0 || tockSoundId == 0) {
                Log.e(TAG, "SoundPool.load returned 0 (tick=$tickSoundId, tock=$tockSoundId)")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize DialTickSound SoundPool", t)
        }
    }

    private fun ensureWavFile(target: File, pcm: ShortArray) {
        val expectedBytes = (44 + pcm.size * 2).toLong()
        if (target.exists() && target.length() == expectedBytes) return

        val tmp = File(target.parentFile, "${target.name}.tmp")
        writeWavFile(tmp, pcm)
        if (!tmp.renameTo(target)) {
            writeWavFile(target, pcm)
            tmp.delete()
        }
    }

    private fun writeWavFile(file: File, pcm: ShortArray) {
        val dataSize = pcm.size * 2
        val totalChunkSize = 36 + dataSize
        val header = ByteArray(44)

        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        writeIntLe(header, 4, totalChunkSize)
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()

        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        writeIntLe(header, 16, 16)
        writeShortLe(header, 20, 1)
        writeShortLe(header, 22, 1)
        writeIntLe(header, 24, SAMPLE_RATE)
        writeIntLe(header, 28, SAMPLE_RATE * 2)
        writeShortLe(header, 32, 2)
        writeShortLe(header, 34, 16)

        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        writeIntLe(header, 40, dataSize)

        val pcmBytes = ByteArray(dataSize)
        for (i in pcm.indices) {
            val sample = pcm[i].toInt()
            pcmBytes[i * 2] = (sample and 0xFF).toByte()
            pcmBytes[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
        }

        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(pcmBytes)
            out.flush()
        }
    }

    private fun writeIntLe(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeShortLe(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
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
        val pcm = ShortArray(activeSamples)

        var rng = (primaryFreqHz * 1000.0).toInt() xor 0x5F3759DF
        val attackSamples = (SAMPLE_RATE * 0.0005).roundToInt().coerceAtLeast(1)

        for (i in 0 until activeSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val attack = if (i < attackSamples) i.toDouble() / attackSamples else 1.0
            val progress = i.toDouble() / activeSamples
            val tailWindow = if (progress > 0.85) {
                0.5 * (1.0 + cos(PI * (progress - 0.85) / 0.15))
            } else {
                1.0
            }
            val env = attack * exp(-decayRate * t) * tailWindow

            rng = rng * 1664525 + 1013904223
            val white = ((rng ushr 16) and 0xFFFF) / 32768.0 - 1.0
            val noiseEnv = exp(-decayRate * 2.2 * t)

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
        private const val TAG = "DialTickSound"
        private const val SAMPLE_RATE = 44100
        private const val MIN_PLAY_GAP_MS = 25L
        private const val TICK_WAV_NAME = "dial_tick_v2.wav"
        private const val TOCK_WAV_NAME = "dial_tock_v2.wav"
    }
}
