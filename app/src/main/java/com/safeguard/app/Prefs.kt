package com.safeguard.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores all settings. The bot token, chat ID and pairing PIN are encrypted
 * with a key kept in the Android Keystore. Nothing secret is written in the code.
 */
class Prefs(context: Context) {

    private val sp: SharedPreferences = open(context.applicationContext)

    var botToken: String
        get() = sp.getString(K_TOKEN, "") ?: ""
        set(value) { sp.edit().putString(K_TOKEN, value.trim()).apply() }

    var chatId: String
        get() = sp.getString(K_CHAT, "") ?: ""
        set(value) { sp.edit().putString(K_CHAT, value.trim()).apply() }

    var pairingPin: String
        get() = sp.getString(K_PIN, "") ?: ""
        set(value) { sp.edit().putString(K_PIN, value.trim()).apply() }

    var intervalMin: Int
        get() = sp.getInt(K_INTERVAL, 5)
        set(value) { sp.edit().putInt(K_INTERVAL, value).apply() }

    var durationMin: Int
        get() = sp.getInt(K_DURATION, 120)
        set(value) { sp.edit().putInt(K_DURATION, value).apply() }

    var picoAddress: String
        get() = sp.getString(K_PICO_ADDR, "") ?: ""
        set(value) { sp.edit().putString(K_PICO_ADDR, value).apply() }

    var picoName: String
        get() = sp.getString(K_PICO_NAME, "") ?: ""
        set(value) { sp.edit().putString(K_PICO_NAME, value).apply() }

    fun isTelegramConfigured(): Boolean = botToken.isNotBlank() && chatId.isNotBlank()

    companion object {
        private const val TAG = "SafeGuardPrefs"
        private const val FILE = "safeguard_secure"
        private const val K_TOKEN = "bot_token"
        private const val K_CHAT = "chat_id"
        private const val K_PIN = "pairing_pin"
        private const val K_INTERVAL = "interval_min"
        private const val K_DURATION = "duration_min"
        private const val K_PICO_ADDR = "pico_address"
        private const val K_PICO_NAME = "pico_name"

        /** true when the encrypted store works on this phone */
        @Volatile
        var encrypted: Boolean = false

        private fun open(ctx: Context): SharedPreferences {
            return try {
                val key = MasterKey.Builder(ctx)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                val sp = EncryptedSharedPreferences.create(
                    ctx,
                    FILE,
                    key,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
                encrypted = true
                sp
            } catch (e: Exception) {
                Log.e(TAG, "Encrypted storage failed, using private plain storage", e)
                encrypted = false
                ctx.getSharedPreferences(FILE + "_plain", Context.MODE_PRIVATE)
            }
        }
    }
}
