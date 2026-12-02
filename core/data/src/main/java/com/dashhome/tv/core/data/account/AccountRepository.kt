package com.dashhome.tv.core.data.account

import android.content.Context
import com.dashhome.tv.core.security.CredentialStore
import com.dashhome.tv.core.sources.xtream.XtreamAccount
import com.dashhome.tv.core.sources.xtream.XtreamAccountInfo
import org.json.JSONObject

/**
 * Conta do usuário e preferências ligadas a ela.
 * - Credenciais: cifradas no [CredentialStore].
 * - Dados não sensíveis (último canal, formatos, data da sincronização): SharedPreferences comuns.
 */
class AccountRepository(context: Context, private val credentials: CredentialStore) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var cached: XtreamAccount? = null

    fun account(): XtreamAccount? {
        cached?.let { return it }
        val json = credentials.get(KEY_ACCOUNT) ?: return null
        return runCatching {
            val o = JSONObject(json)
            XtreamAccount.restore(o.getString("server"), o.getString("user"), o.getString("pass"))
        }.getOrNull().also { cached = it }
    }

    fun save(account: XtreamAccount, info: XtreamAccountInfo) {
        val json = JSONObject()
            .put("server", account.serverUrl)
            .put("user", account.username)
            .put("pass", account.password)
            .toString()
        credentials.put(KEY_ACCOUNT, json)
        cached = account
        prefs.edit()
            .putString(KEY_FORMATS, info.allowedOutputFormats.joinToString(","))
            .remove(KEY_LAST_CHANNEL)
            .apply()
    }

    fun logout() {
        credentials.put(KEY_ACCOUNT, null)
        cached = null
        prefs.edit().clear().apply()
    }

    /**
     * Extensões de stream a tentar, em ordem. TS primeiro (menor latência no live);
     * HLS como alternativa se o TS falhar ou não for permitido.
     */
    fun liveExtensions(): List<String> {
        val allowed = prefs.getString(KEY_FORMATS, "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val preferred = listOf("ts", "m3u8")
        if (allowed.isEmpty()) return preferred
        return preferred.filter { it in allowed }.ifEmpty { preferred }
    }

    var lastChannelId: Long?
        get() = prefs.getLong(KEY_LAST_CHANNEL, -1L).takeIf { it > 0 }
        set(value) {
            prefs.edit().apply { if (value == null) remove(KEY_LAST_CHANNEL) else putLong(KEY_LAST_CHANNEL, value) }.apply()
        }

    var lastSyncAtMillis: Long
        get() = prefs.getLong(KEY_LAST_SYNC, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_SYNC, value).apply()
        }

    private companion object {
        const val PREFS = "dash_account"
        const val KEY_ACCOUNT = "xtream_account"
        const val KEY_FORMATS = "allowed_formats"
        const val KEY_LAST_CHANNEL = "last_channel"
        const val KEY_LAST_SYNC = "last_sync"
    }
}
