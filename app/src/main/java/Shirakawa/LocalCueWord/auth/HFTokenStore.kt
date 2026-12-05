package Shirakawa.LocalCueWord.auth

import android.content.Context

class HFTokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("hf_auth", Context.MODE_PRIVATE)

    fun getToken(): String? = SecureStore.getSecret(prefs, KEY_TOKEN).ifEmpty { null }

    fun saveToken(token: String) {
        SecureStore.putSecret(prefs, KEY_TOKEN, token.trim())
    }

    fun clear() {
        prefs.edit().remove(KEY_TOKEN).apply()
    }

    companion object { private const val KEY_TOKEN = "hf_token" }
}
