package com.dashhome.tv.core.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Guarda segredos cifrados com AES-256-GCM. A chave vive no Android Keystore (não sai do
 * hardware/TEE quando o aparelho suporta) e o texto cifrado fica em SharedPreferences privadas.
 *
 * Substitui o `security-crypto` (EncryptedSharedPreferences), que foi deprecado.
 *
 * Se o Keystore falhar (acontece em alguns boxes baratos) ou a chave for invalidada,
 * [get] devolve null e o app pede o login de novo: nunca cai para texto puro.
 */
class CredentialStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun put(key: String, value: String?) {
        if (value == null) {
            prefs.edit().remove(key).apply()
            return
        }
        val encrypted = runCatching { encrypt(value) }
            .onFailure { Log.w(TAG, "Falha ao cifrar (${it.javaClass.simpleName})") }
            .getOrNull()
        if (encrypted == null) {
            prefs.edit().remove(key).apply()
        } else {
            prefs.edit().putString(key, encrypted).apply()
        }
    }

    fun get(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return runCatching { decrypt(stored) }
            .onFailure {
                // Chave perdida/invalidada ou dado corrompido: descarta e o usuário entra de novo.
                Log.w(TAG, "Falha ao decifrar (${it.javaClass.simpleName}); apagando")
                prefs.edit().remove(key).apply()
            }
            .getOrNull()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(byteArrayOf(iv.size.toByte()) + iv + body, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        val ivSize = bytes[0].toInt()
        require(ivSize in 12..16 && bytes.size > 1 + ivSize) { "formato inválido" }
        val iv = bytes.copyOfRange(1, 1 + ivSize)
        val body = bytes.copyOfRange(1 + ivSize, bytes.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "DashCredentials"
        const val PREFS = "dash_secure"
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "dash_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
    }
}
