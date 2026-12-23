package com.romit.doubtbubble.data

import android.content.Context
import android.content.SharedPreferences
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

object McpBridgePrefs {
    private const val PREFS_NAME = "McpBridgePrefs"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val TOKEN_LENGTH = 32
    private const val TOKEN_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    private val lock = Any()
    private val secureRandom = SecureRandom()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getOrCreateToken(context: Context): String {
        synchronized(lock) {
            val sp = prefs(context)
            val existing = sp.getString(KEY_AUTH_TOKEN, null)
            if (!existing.isNullOrBlank() && existing.length >= TOKEN_LENGTH) {
                return existing
            }
            val generated = generateToken()
            sp.edit().putString(KEY_AUTH_TOKEN, generated).commit()
            return generated
        }
    }

    fun regenerateToken(context: Context): String {
        synchronized(lock) {
            val generated = generateToken()
            prefs(context).edit().putString(KEY_AUTH_TOKEN, generated).commit()
            return generated
        }
    }

    fun isValidToken(context: Context, candidate: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        val expected = getOrCreateToken(context)
        val expectedBytes = expected.toByteArray(StandardCharsets.UTF_8)
        val candidateBytes = candidate.trim().toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(expectedBytes, candidateBytes)
    }

    fun maskToken(token: String): String {
        if (token.length <= 10) return "••••••••"
        return "${token.take(4)}••••••••${token.takeLast(4)}"
    }

    private fun generateToken(): String {
        val sb = StringBuilder(TOKEN_LENGTH)
        repeat(TOKEN_LENGTH) {
            sb.append(TOKEN_ALPHABET[secureRandom.nextInt(TOKEN_ALPHABET.length)])
        }
        return sb.toString()
    }
}
