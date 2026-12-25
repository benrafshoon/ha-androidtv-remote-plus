package io.github.benrafshoon.androidtvremoteplus

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

class BridgeConfig(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val random = SecureRandom()

    @Volatile
    var pairingCode: String = generatePairingCode()
        private set

    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }

    var bearerToken: String?
        get() = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotEmpty() }
        private set(value) {
            prefs.edit().putString(KEY_TOKEN, value).apply()
        }

    val isPaired: Boolean
        get() = bearerToken != null

    fun resetPairing(): String {
        bearerToken = null
        pairingCode = generatePairingCode()
        return pairingCode
    }

    fun pairWithCode(submittedCode: String): String? {
        if (!constantTimeEquals(pairingCode, submittedCode.trim())) {
            return null
        }
        val tokenBytes = ByteArray(32).also { random.nextBytes(it) }
        val token = tokenBytes.joinToString("") { "%02x".format(it) }
        bearerToken = token
        pairingCode = generatePairingCode()
        return token
    }

    fun isAuthorized(token: String?): Boolean {
        val expected = bearerToken ?: return false
        if (token.isNullOrEmpty()) return false
        return constantTimeEquals(expected, token)
    }

    private fun generatePairingCode(): String =
        "%06d".format(random.nextInt(1_000_000))

    companion object {
        private const val PREFS_NAME = "androidtv_remote_plus"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_TOKEN = "bearer_token"

        internal fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }
}
