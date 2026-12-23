package com.romit.doubtbubble.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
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
    private val loadedSampleIds = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var soundPool: SoundPool? = null

    @Volatile
    private var lastPlayUptimeMs: Long = 0L

    @Volatile
    private var tickSoundId: Int = 0

    @Volatile
    private var tockSoundId: Int = 0

    @Volatile
    private var released: Boolean = false

    @Volatile
    private var initInFlight: Boolean = false

    init {
        scheduleInitIfNeeded()
    }

    fun warmUp() {
        scheduleInitIfNeeded()
    }

    fun playTick(volume: Float, pitchRate: Float) {
        playInternal(isHour = false, volume = volume, pitchRate = pitchRate)
    }

    fun playTock(volume: Float, pitchRate: Float) {
        playInternal(isHour = true, volume = volume, pitchRate = pitchRate)
    }

    private fun scheduleInitIfNeeded() {
        if (released || soundPool != null || initInFlight) return
        initInFlight = true
        try {
            executor.execute {
                try {
                    initSoundPoolOnWorker()
                } finally {
                    initInFlight = false
                }
            }
        } catch (t: Throwable) {
            initInFlight = false
            Log.e(TAG, "Failed to schedule SoundPool initialization", t)
        }
    }

    private fun playInternal(isHour: Boolean, volume: Float, pitchRate: Float) {
        if (released) return

        // Follow media stream volume (USAGE_MEDIA) so ticks work reliably even when
        // the device is kept on Vibrate mode while headphones or media volume are active.
        val mediaVolume = try {
            audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 1
        } catch (_: Throwable) {
            1
        }
        if (mediaVolume <= 0) return

        val pool = soundPool
        if (pool == null) {
            scheduleInitIfNeeded()
            return
        }

        val soundId = if (isHour) tockSoundId else tickSoundId
        if (soundId == 0 || !loadedSampleIds.contains(soundId)) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastPlayUptimeMs < MIN_PLAY_GAP_MS) return

        val safeVolume = volume.coerceIn(0.50f, 1.0f)
        val safeRate = pitchRate.coerceIn(0.85f, 1.25f)

        try {
            // SoundPool.play() is non-blocking and thread-safe in native code;
            // calling directly avoids worker-thread queue lag during fast rotation.
            val streamId = pool.play(soundId, safeVolume, safeVolume, 1, 0, safeRate)
            if (streamId != 0) {
                lastPlayUptimeMs = now
            } else {
                Log.w(TAG, "SoundPool.play returned 0 (soundId=$soundId, isHour=$isHour)")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "SoundPool.play failed", t)
        }
    }

    fun release() {
        if (released) return
        released = true
        loadedSampleIds.clear()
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
                .setMaxStreams(6)
                .setAudioAttributes(attributes)
                .build()

            // Track loaded IDs in a ConcurrentHashMap set so onLoadComplete can never race
            // with tickSoundId / tockSoundId field assignment.
            pool.setOnLoadCompleteListener { _, sampleId, status ->
                if (status != 0) {
                    Log.e(TAG, "SoundPool load error sampleId=$sampleId status=$status")
                    return@setOnLoadCompleteListener
                }
                if (!released) {
                    loadedSampleIds.add(sampleId)
                }
            }

            val tickFile = File(appContext.cacheDir, TICK_WAV_NAME)
            val tickPcm = generateMechanicalClick(
                durationMs = 24,
                primaryFreqHz = 2150.0,
                secondaryFreqHz = 3650.0,
                decayRate = 165.0,
                noiseMix = 0.28,
                peakScale = 0.94
            )
            ensureWavFile(tickFile, tickPcm)

            val tockFile = File(appContext.cacheDir, TOCK_WAV_NAME)
            val tockPcm = generateMechanicalClick(
                durationMs = 30,
                primaryFreqHz = 900.0,
                secondaryFreqHz = 1480.0,
                decayRate = 128.0,
                noiseMix = 0.24,
                peakScale = 0.96
            )
            ensureWavFile(tockFile, tockPcm)

            if (released) {
                pool.release()
                return
            }

            soundPool = pool
            val loadedTick = pool.load(tickFile.absolutePath, 1)
            val loadedTock = pool.load(tockFile.absolutePath, 1)
            tickSoundId = loadedTick
            tockSoundId = loadedTock
            if (loadedTick == 0 || loadedTock == 0) {
                Log.e(TAG, "SoundPool.load returned 0 (tick=$loadedTick, tock=$loadedTock)")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize DialTickSound SoundPool", t)
        }
    }

    private fun ensureWavFile(target: File, pcm: ShortArray) {
        val expectedBytes = (44 + pcm.size * 2).toLong()
        if (target.exists() && target.length() == expectedBytes) return

        target.parentFile?.let { if (!it.exists()) it.mkdirs() }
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
            val noiseEnv = exp(-decayRate * 2.1 * t)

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
        private const val MIN_PLAY_GAP_MS = 22L
        private const val TICK_WAV_NAME = "dial_tick_v3.wav"
        private const val TOCK_WAV_NAME = "dial_tock_v3.wav"
    }
}
