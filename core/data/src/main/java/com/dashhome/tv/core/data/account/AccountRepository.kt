package com.dashhome.tv.core.data.account

import android.content.Context
import com.dashhome.tv.core.security.CredentialStore
import com.dashhome.tv.core.sources.m3u.M3uClient
import com.dashhome.tv.core.sources.xtream.XtreamAccount
import com.dashhome.tv.core.sources.xtream.XtreamAccountInfo
import org.json.JSONObject

/**
 * Fonte de canais do usuário (conta Xtream ou link de lista M3U) e preferências ligadas a ela.
 * - Credenciais e links (que costumam levar usuário e senha): cifrados no [CredentialStore].
 * - Dados não sensíveis (último canal, formatos, data da sincronização, ETag): SharedPreferences comuns.
 */
class AccountRepository(context: Context, private val credentials: CredentialStore) {

    /** De onde vêm os canais. Só uma fonte por vez. */
    sealed interface Source {
        data class Xtream(val account: XtreamAccount) : Source

        /** O link fica fora do toString: pode conter usuário e senha. */
        class M3u(val url: String, val epgUrl: String?) : Source {
            override fun toString(): String = "M3u(url=***)"
        }

        /**
         * Lista M3U importada de um arquivo. O conteúdo já está no banco; não dá para atualizar
         * sem o arquivo (o pendrive pode não estar ligado), então o usuário escolhe de novo.
         */
        class M3uFile(val name: String) : Source {
            override fun toString(): String = "M3uFile(***)"
        }

        /** Grade aberta padrão (Pluto TV oficial + streams públicos livres), atualizável online. */
        data object PublicFree : Source
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var cachedXtream: XtreamAccount? = null

    @Volatile
    private var cachedM3u: Source.M3u? = null

    fun source(): Source? = account()?.let { Source.Xtream(it) } ?: m3u() ?: file() ?: publicFree()

    private fun publicFree(): Source.PublicFree? =
        if (prefs.getBoolean(KEY_PUBLIC_FREE, false)) Source.PublicFree else null

    /** Conta Xtream, se a fonte atual for Xtream. */
    fun account(): XtreamAccount? {
        cachedXtream?.let { return it }
        val json = credentials.get(KEY_ACCOUNT) ?: return null
        return runCatching {
            val o = JSONObject(json)
            XtreamAccount.restore(o.getString("server"), o.getString("user"), o.getString("pass"))
        }.getOrNull().also { cachedXtream = it }
    }

    private fun m3u(): Source.M3u? {
        cachedM3u?.let { return it }
        val json = credentials.get(KEY_M3U) ?: return null
        return runCatching {
            val o = JSONObject(json)
            Source.M3u(o.getString("url"), o.optString("epg").ifEmpty { null })
        }.getOrNull().also { cachedM3u = it }
    }

    @Volatile
    private var cachedFile: Source.M3uFile? = null

    private fun file(): Source.M3uFile? {
        cachedFile?.let { return it }
        return credentials.get(KEY_FILE)?.let { Source.M3uFile(it) }.also { cachedFile = it }
    }

    fun save(account: XtreamAccount, info: XtreamAccountInfo) {
        val json = JSONObject()
            .put("server", account.serverUrl)
            .put("user", account.username)
            .put("pass", account.password)
            .toString()
        credentials.put(KEY_ACCOUNT, json)
        credentials.put(KEY_M3U, null)
        credentials.put(KEY_FILE, null)
        cachedFile = null
        cachedXtream = account
        cachedM3u = null
        prefs.edit()
            .clear()
            .putString(KEY_FORMATS, info.allowedOutputFormats.joinToString(","))
            .apply()
    }

    /** Salva a lista M3U importada com sucesso. Troca qualquer fonte anterior. */
    fun saveM3u(url: String, epgUrl: String?, validators: M3uClient.Validators) {
        val json = JSONObject().put("url", url).apply { if (epgUrl != null) put("epg", epgUrl) }.toString()
        credentials.put(KEY_M3U, json)
        credentials.put(KEY_ACCOUNT, null)
        credentials.put(KEY_FILE, null)
        cachedFile = null
        cachedM3u = Source.M3u(url, epgUrl)
        cachedXtream = null
        prefs.edit().clear().apply()
        m3uValidators = validators
    }

    /** Salva a lista importada de um arquivo ([name] é só o nome de exibição). Troca a fonte anterior. */
    fun saveM3uFile(name: String) {
        credentials.put(KEY_FILE, name)
        credentials.put(KEY_ACCOUNT, null)
        credentials.put(KEY_M3U, null)
        cachedFile = Source.M3uFile(name)
        cachedXtream = null
        cachedM3u = null
        prefs.edit().clear().apply()
    }

    /** Define a grade pública aberta (Pluto TV + streams livres) como fonte ativa. */
    fun savePublicFree() {
        credentials.put(KEY_FILE, null)
        credentials.put(KEY_ACCOUNT, null)
        credentials.put(KEY_M3U, null)
        cachedFile = null
        cachedXtream = null
        cachedM3u = null
        prefs.edit().clear().putBoolean(KEY_PUBLIC_FREE, true).apply()
    }

    /** Depois de "Atualizar lista": guarda os novos validadores e o guia indicado pela lista. */
    fun updateM3u(epgUrl: String?, validators: M3uClient.Validators) {
        val current = m3u() ?: return
        if (epgUrl != current.epgUrl) {
            val json = JSONObject().put("url", current.url).apply { if (epgUrl != null) put("epg", epgUrl) }
            credentials.put(KEY_M3U, json.toString())
            cachedM3u = Source.M3u(current.url, epgUrl)
        }
        m3uValidators = validators
    }

    /** ETag / Last-Modified da última importação. Não são sensíveis. */
    var m3uValidators: M3uClient.Validators?
        get() {
            val etag = prefs.getString(KEY_ETAG, null)
            val modified = prefs.getString(KEY_LAST_MODIFIED, null)
            return if (etag == null && modified == null) null else M3uClient.Validators(etag, modified)
        }
        private set(value) {
            prefs.edit()
                .putString(KEY_ETAG, value?.etag)
                .putString(KEY_LAST_MODIFIED, value?.lastModified)
                .apply()
        }

    fun logout() {
        credentials.put(KEY_ACCOUNT, null)
        credentials.put(KEY_M3U, null)
        credentials.put(KEY_FILE, null)
        cachedFile = null
        cachedXtream = null
        cachedM3u = null
        prefs.edit().clear().apply()
    }

    /**
     * Link de guia (XMLTV) digitado nas Configurações. Tem prioridade sobre o guia indicado pela
     * lista. Cifrado: links de guia costumam levar usuário e senha. Sobrevive à troca de lista.
     */
    var epgOverride: String?
        get() = credentials.get(KEY_EPG_OVERRIDE)?.takeIf { it.isNotBlank() }
        set(value) {
            credentials.put(KEY_EPG_OVERRIDE, value?.trim()?.takeIf { it.isNotEmpty() })
        }

    /** "Apagar lista e conta": tira tudo (fonte, guia e preferências da lista) deste aparelho. */
    fun eraseAll() {
        logout()
        credentials.put(KEY_EPG_OVERRIDE, null)
    }

    /**
     * Extensões de stream a tentar no Xtream, em ordem. TS primeiro (menor latência no live);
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
        const val KEY_M3U = "m3u_source"
        const val KEY_FILE = "m3u_file"
        const val KEY_FORMATS = "allowed_formats"
        const val KEY_LAST_CHANNEL = "last_channel"
        const val KEY_LAST_SYNC = "last_sync"
        const val KEY_ETAG = "m3u_etag"
        const val KEY_LAST_MODIFIED = "m3u_last_modified"
        const val KEY_PUBLIC_FREE = "public_free"
        const val KEY_EPG_OVERRIDE = "epg_override"
    }
}
