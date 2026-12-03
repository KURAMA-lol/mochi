package com.sahil.chibi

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
 * Secrets the user saves once (a site password, an API key). They are encrypted with a key kept in the Android Keystore.
 * Nana only ever sees the NAME. She writes {{vault:NAME}} and the real value is put in at the last moment, on the phone.
 */
object Vault {
    private const val ALIAS = "nana_vault_key"
    private val REF = Regex("\\{\\{vault:([A-Za-z0-9_.-]{1,40})\\}\\}")

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("nana_vault", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        val have = ks.getKey(ALIAS, null)
        if (have is SecretKey) return have
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return g.generateKey()
    }

    private fun enc(v: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(v.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun dec(s: String): String {
        val parts = s.split(":")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        return String(c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }

    private fun slug(n: String) = n.trim().lowercase().replace(Regex("[^a-z0-9_.-]+"), "-").trim('-').take(40)

    fun names(c: Context): List<String> = prefs(c).all.keys.filter { it.startsWith("s_") }.map { it.removePrefix("s_") }.sorted()

    fun put(c: Context, name: String, value: String): String {
        val n = slug(name)
        if (n.isEmpty()) return "Give the secret a short name, for example github-password."
        if (value.isEmpty()) return "The value is empty."
        return try {
            prefs(c).edit().putString("s_" + n, enc(value)).apply()
            AuditLog.add(c, "VAULT: saved secret " + n)
            "ok"
        } catch (e: Throwable) { "Could not save: " + (e.message ?: e.toString()).take(100) }
    }

    fun delete(c: Context, name: String) {
        prefs(c).edit().remove("s_" + slug(name)).apply()
        AuditLog.add(c, "VAULT: deleted secret " + slug(name))
    }

    /** Replaces every {{vault:NAME}} with the saved value. An unknown name stays as it is. */
    fun resolve(c: Context, text: String): String {
        if (!text.contains("{{vault:")) return text
        return REF.replace(text) { m ->
            val raw = prefs(c).getString("s_" + slug(m.groupValues[1]), null)
            if (raw == null) m.value else try { dec(raw) } catch (e: Throwable) { m.value }
        }
    }

    /** One line for the system prompt: names only, never values. */
    fun block(c: Context): String {
        val n = names(c)
        if (n.isEmpty()) return ""
        return "\n\nSAVED SECRETS (names only): " + n.joinToString(", ") + ". To type one into a login form write {{vault:NAME}} as the text of browser_type. You never see the value. Nana asks the user to Allow before a password is typed."
    }
}
