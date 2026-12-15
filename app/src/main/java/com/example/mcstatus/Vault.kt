package com.example.mcstatus

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps this phone's tracker access key encrypted with a key that lives in the Android Keystore
 * (it can't be copied off the phone). Stored in its own prefs file, which backups never include,
 * and the app is not allowed in Android cloud backups either (allowBackup=false).
 */
object Vault {
    private const val ALIAS = "mcstatus_vault"
    private const val PREFS = "vault"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun put(ctx: Context, name: String, value: String?) {
        val p = ctx.getSharedPreferences(PREFS, 0).edit()
        if (value.isNullOrEmpty()) { p.remove(name).commit(); return }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, secretKey())
        val out = c.iv + c.doFinal(value.toByteArray(Charsets.UTF_8))
        p.putString(name, Base64.encodeToString(out, Base64.NO_WRAP)).commit()
    }

    fun get(ctx: Context, name: String): String {
        val s = ctx.getSharedPreferences(PREFS, 0).getString(name, null) ?: return ""
        return runCatching {
            val b = Base64.decode(s, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, b, 0, 12))
            String(c.doFinal(b, 12, b.size - 12), Charsets.UTF_8)
        }.getOrDefault("")
    }
}
