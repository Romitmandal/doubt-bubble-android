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

    sealed class TranscribeResult {
        data class Success(val text: String) : TranscribeResult()
        data class RateLimited(val message: String) : TranscribeResult()
        data class NetworkError(val message: String) : TranscribeResult()
        data class ApiError(val code: Int, val message: String) : TranscribeResult()
    }

    private const val ENDPOINT_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
    private const val PROMPT =
        "Transcribe this short student study doubt accurately into clean text. Preserve Hinglish (Hindi + English) and technical terms (Physics, Chemistry, Math, SST, English) exactly as spoken. Return ONLY the transcribed text with no extra commentary."
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun transcribeAudioFile(
        audioFile: File,
        apiKey: String,
        callback: (TranscribeResult) -> Unit
    ) {
        executor.execute {
            val result = performRequest(audioFile, apiKey.trim())
            mainHandler.post { callback(result) }
        }
    }

    private fun performRequest(audioFile: File, apiKey: String): TranscribeResult {
        var conn: HttpURLConnection? = null
        try {
            if (!audioFile.exists() || audioFile.length() <= 0L) {
                return TranscribeResult.ApiError(-1, "No audio recorded")
            }

            val audioBytes = audioFile.readBytes()
            val audioBase64 = Base64.encodeToString(audioBytes, Base64.NO_WRAP)

            val inlineData = JSONObject().apply {
                put("mime_type", "audio/mp4")
                put("data", audioBase64)
            }
            val audioPart = JSONObject().apply {
                put("inline_data", inlineData)
            }
            val textPart = JSONObject().apply {
                put("text", PROMPT)
            }
            val parts = JSONArray().apply {
                put(audioPart)
                put(textPart)
            }
            val content = JSONObject().apply {
                put("parts", parts)
            }
            val contents = JSONArray().apply {
                put(content)
            }
            val generationConfig = JSONObject().apply {
                put("temperature", 0.1)
            }
            val payload = JSONObject().apply {
                put("contents", contents)
                put("generationConfig", generationConfig)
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

            if (code == 429) {
                return TranscribeResult.RateLimited("Gemini API error: 429")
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
                return TranscribeResult.ApiError(code, msg)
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
                TranscribeResult.Success(transcript)
            } else {
                TranscribeResult.ApiError(code, "Empty transcription")
            }
        } catch (_: IOException) {
            return TranscribeResult.NetworkError("Network error")
        } catch (e: Exception) {
            return TranscribeResult.ApiError(-1, e.message ?: "Transcription error")
        } finally {
            conn?.disconnect()
            try {
                if (audioFile.exists()) {
                    audioFile.delete()
                }
            } catch (_: Exception) {
            }
        }
    }
}
