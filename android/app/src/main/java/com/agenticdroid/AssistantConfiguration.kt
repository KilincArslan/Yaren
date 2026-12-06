package com.agenticdroid

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class AssistantConfiguration(context: Context) {
    private val prefs = context.getSharedPreferences("assistant_configuration", Context.MODE_PRIVATE)

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(WAKE_WORD, false)
        set(value) { prefs.edit().putBoolean(WAKE_WORD, value).apply() }

    val wakeWordChanges = booleanChanges(WAKE_WORD, false)

    var edgeShortcutEnabled: Boolean
        get() = prefs.getBoolean(EDGE_SHORTCUT, true)
        set(value) { prefs.edit().putBoolean(EDGE_SHORTCUT, value).apply() }

    val edgeShortcutChanges = booleanChanges(EDGE_SHORTCUT, true)

    val edgeOnRight: Boolean get() = prefs.getBoolean("edge_on_right", true)
    val edgeHeight: Float get() = prefs.getFloat("edge_height", .58f).coerceIn(0f, 1f)

    fun saveEdgePosition(onRight: Boolean, height: Float) {
        prefs.edit().putBoolean("edge_on_right", onRight)
            .putFloat("edge_height", height.coerceIn(0f, 1f)).apply()
    }

    private fun booleanChanges(key: String, initial: Boolean) = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == key || changed == null) trySend(prefs.getBoolean(key, initial))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(prefs.getBoolean(key, initial))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    var speakResponses: Boolean
        get() = prefs.getBoolean("speak_responses", true)
        set(value) { prefs.edit().putBoolean("speak_responses", value).apply() }

    var continueVoiceConversation: Boolean
        get() = prefs.getBoolean("continue_voice_conversation", true)
        set(value) { prefs.edit().putBoolean("continue_voice_conversation", value).apply() }

    fun connection(): Pair<String, String>? {
        val url = prefs.getString("gateway_url", null) ?: return null
        val sealed = prefs.getString("gateway_session", null) ?: return null
        return runCatching {
            val bytes = Base64.decode(sealed, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyStore().getKey(KEY_ALIAS, null) as SecretKey,
                GCMParameterSpec(128, bytes, 0, IV_LENGTH))
            cipher.updateAAD(url.encodeToByteArray())
            url to cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH).decodeToString()
        }.getOrNull()
    }

    fun saveConnection(url: String, code: String): Boolean {
        if (connection() == (url to code)) return true
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
            cipher.updateAAD(url.encodeToByteArray())
            check(cipher.iv.size == IV_LENGTH)
            val sealed = cipher.iv + cipher.doFinal(code.encodeToByteArray())
            prefs.edit()
                .putString("gateway_url", url)
                .putString("gateway_session", Base64.encodeToString(sealed, Base64.NO_WRAP))
                .commit()
        }.getOrDefault(false)
    }

    private fun encryptionKey(): SecretKey {
        (keyStore().getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    private fun keyStore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private companion object {
        const val WAKE_WORD = "wake_word"
        const val EDGE_SHORTCUT = "edge_shortcut"
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "agenticdroid.gateway.session"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
    }
}
