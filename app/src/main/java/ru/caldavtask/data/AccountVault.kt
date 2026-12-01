package ru.caldavtask.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SavedAccount(val server: String, val login: String, val password: String)

class AccountVault(context: Context) {
    private val preferences = context.getSharedPreferences("accounts", Context.MODE_PRIVATE)
    private val alias = "caldavtask.credentials.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun load(): List<SavedAccount> {
        val entries = JSONArray(preferences.getString("entries", "[]"))
        return (0 until entries.length()).map { i ->
            val entry = entries.getJSONObject(i)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(entry.getString("iv"), Base64.NO_WRAP)))
            val password = String(cipher.doFinal(Base64.decode(entry.getString("secret"), Base64.NO_WRAP)), Charsets.UTF_8)
            SavedAccount(entry.getString("server"), entry.getString("login"), password)
        }
    }
    fun save(account: SavedAccount) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val item = JSONObject().put("server", account.server).put("login", account.login)
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("secret", Base64.encodeToString(cipher.doFinal(account.password.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP))
        val entries = JSONArray(preferences.getString("entries", "[]")); val result = JSONArray()
        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            if (e.optString("server") != account.server || e.optString("login") != account.login) result.put(e)
        }
        result.put(item)
        check(preferences.edit().putString("entries", result.toString()).commit()) { "Unable to save account" }
    }
}
