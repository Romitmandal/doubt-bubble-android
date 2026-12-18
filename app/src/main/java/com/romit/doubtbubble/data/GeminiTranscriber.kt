package com.romit.doubtbubble.data

import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object GeminiTranscriber {

    sealed class RotationResult {
        data class Success(val text: String, val usedKeyNumber: Int) : RotationResult()
        data class AllKeysExhausted(val lastCode: Int, val message: String) : RotationResult()
        data class NetworkFailure(val message: String) : RotationResult()
        data class OtherError(val message: String) : RotationResult()
    }

    private sealed class SingleAttempt {
        data class Ok(val text: String) : SingleAttempt()
        data class RotatableError(val code: Int, val message: String) : SingleAttempt()
        data class NetworkError(val message: String) : SingleAttempt()
        data class FatalError(val code: Int, val message: String) : SingleAttempt()
    }

    private const val ENDPOINT_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent"
    private const val PROMPT =
        "Transcribe this short student study doubt accurately into clean text. Preserve Hinglish (Hindi + English) and technical terms (Physics, Chemistry, Math, SST, English) exactly as spoken. Return ONLY the transcribed text with no extra commentary."
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun transcribeWithRotation(
        audioFile: File,
        keys: List<SessionPrefs.KeyEntry>,
        onKeyCooldown: (slotIndex: Int, reason: String) -> Unit,
        onKeySwitched: (fromKeyNumber: Int, toKeyNumber: Int) -> Unit,
        onComplete: (RotationResult) -> Unit
    ) {
        executor.execute {
            val result = executeRotation(audioFile, keys, onKeyCooldown, onKeySwitched)
            mainHandler.post { onComplete(result) }
        }
    }

    private fun executeRotation(
        audioFile: File,
        keys: List<SessionPrefs.KeyEntry>,
        onKeyCooldown: (slotIndex: Int, reason: String) -> Unit,
        onKeySwitched: (fromKeyNumber: Int, toKeyNumber: Int) -> Unit
    ): RotationResult {
        try {
            if (keys.isEmpty()) {
                return RotationResult.AllKeysExhausted(429, "No available Gemini keys")
            }
            if (!audioFile.exists() || audioFile.length() <= 0L) {
                return RotationResult.OtherError("No audio recorded")
            }

            val audioBytes = audioFile.readBytes()
            val audioBase64 = Base64.encodeToString(audioBytes, Base64.NO_WRAP)

            for (i in keys.indices) {
                val current = keys[i]
                when (val attempt = performSingleRequest(audioBase64, current.apiKey)) {
                    is SingleAttempt.Ok -> {
                        return RotationResult.Success(
                            text = attempt.text,
                            usedKeyNumber = current.keyNumber
                        )
                    }
                    is SingleAttempt.RotatableError -> {
                        val reason = if (attempt.code == 429) "limit hit" else "auth ${attempt.code}"
                        onKeyCooldown(current.slotIndex, reason)
                        if (i + 1 < keys.size) {
                            val next = keys[i + 1]
                            mainHandler.post {
                                onKeySwitched(current.keyNumber, next.keyNumber)
                            }
                        } else {
                            return RotationResult.AllKeysExhausted(attempt.code, attempt.message)
                        }
                    }
                    is SingleAttempt.NetworkError -> {
                        for (j in i until keys.size) {
                            onKeyCooldown(keys[j].slotIndex, "network error")
                        }
                        return RotationResult.NetworkFailure(attempt.message)
                    }
                    is SingleAttempt.FatalError -> {
                        return RotationResult.OtherError(attempt.message)
                    }
                }
            }
            return RotationResult.AllKeysExhausted(429, "All Gemini keys exhausted")
        } catch (e: Exception) {
            return RotationResult.OtherError(e.message ?: "Transcription error")
        } finally {
            try {
                if (audioFile.exists()) {
                    audioFile.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun performSingleRequest(audioBase64: String, apiKey: String): SingleAttempt {
        var conn: HttpURLConnection? = null
        try {
            val inlineData = JSONObject().apply {
                put("mime_type", "audio/mp4")
                put("data", audioBase64)
            }
            val parts = JSONArray().apply {
                put(JSONObject().apply { put("inline_data", inlineData) })
                put(JSONObject().apply { put("text", PROMPT) })
            }
            val payload = JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply { put("parts", parts) })
                })
                put("generationConfig", JSONObject().apply { put("temperature", 0.1) })
            }

            conn = (URL(ENDPOINT_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doInput = true
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader ->
                    reader.readText()
                }
            }.orEmpty()

            val isInvalidKeyError = code == 401 || (code == 400 && (
                body.contains("API_KEY_INVALID", ignoreCase = true) ||
                    body.contains("API key not valid", ignoreCase = true)
                ))
            if (code == 429 || code == 403 || isInvalidKeyError) {
                return SingleAttempt.RotatableError(code, "Gemini API error: $code")
            }
            if (code !in 200..299) {
                val errDetail = try {
                    JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
                } catch (_: Exception) {
                    ""
                }
                val msg = if (errDetail.isNotBlank()) {
                    "Gemini API error: $code ($errDetail)"
                } else {
                    "Gemini API error: $code"
                }
                return SingleAttempt.FatalError(code, msg)
            }

            val json = JSONObject(body)
            val candidates = json.optJSONArray("candidates")
            val firstCandidate = candidates?.optJSONObject(0)
            val resParts = firstCandidate?.optJSONObject("content")?.optJSONArray("parts")
            val sb = StringBuilder()
            if (resParts != null) {
                for (i in 0 until resParts.length()) {
                    val partText = resParts.optJSONObject(i)?.optString("text").orEmpty()
                    if (partText.isNotBlank()) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(partText.trim())
                    }
                }
            }
            val transcript = sb.toString().trim()
            return if (transcript.isNotBlank()) {
                SingleAttempt.Ok(transcript)
            } else {
                SingleAttempt.FatalError(code, "Empty transcription")
            }
        } catch (_: IOException) {
            return SingleAttempt.NetworkError("Network error")
        } catch (e: Exception) {
            return SingleAttempt.FatalError(-1, e.message ?: "Transcription error")
        } finally {
            conn?.disconnect()
        }
    }
}
