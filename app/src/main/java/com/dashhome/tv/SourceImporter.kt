package com.dashhome.tv

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.dashhome.tv.core.data.account.AccountRepository
import com.dashhome.tv.core.data.live.LiveRepository
import com.dashhome.tv.core.sources.SourceException
import com.dashhome.tv.core.sources.SourceLinks
import com.dashhome.tv.core.sources.xtream.XtreamAccount
import com.dashhome.tv.core.sources.xtream.XtreamAuthResult
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source

/**
 * "Cole o link e o app faz o resto": descobre se o link é de um painel Xtream ou de uma lista M3U,
 * importa os canais e salva a fonte. Usado pela tela de login e pelo smoke test do CI.
 *
 * [onStatus] pode ser chamado fora da thread principal (progresso do download).
 */
class SourceImporter(private val context: Context, private val container: AppContainer) {

    sealed interface Outcome {
        data class Imported(val channels: Int, val vodSkipped: Int) : Outcome
        data object NotModified : Outcome
        data class Error(val message: String) : Outcome
    }

    private val accounts get() = container.accounts
    private val live get() = container.live

    /**
     * @param link link da lista M3U, link `get.php` do Xtream ou endereço do servidor Xtream.
     * @param user/password só para Xtream; vazios = descobrir pelo link.
     */
    suspend fun importLink(link: String, user: String, password: String, onStatus: (String) -> Unit): Outcome {
        val url = try {
            SourceLinks.parse(link)
        } catch (e: IllegalArgumentException) {
            return Outcome.Error(e.message.orEmpty())
        }
        val explicitXtream = user.isNotBlank() || password.isNotEmpty()

        if (explicitXtream || SourceLinks.isXtreamLink(url)) {
            val account = try {
                XtreamAccount.fromInput(link, user, password)
            } catch (e: IllegalArgumentException) {
                return Outcome.Error(e.message.orEmpty())
            }
            onStatus(context.getString(R.string.login_checking))
            when (val auth = container.xtream.authenticate(account)) {
                is XtreamAuthResult.Success -> {
                    accounts.save(account, auth.info)
                    return syncXtream(account, onStatus)
                }
                XtreamAuthResult.InvalidCredentials -> return Outcome.Error(context.getString(R.string.login_invalid))
                is XtreamAuthResult.Inactive -> return Outcome.Error(
                    if (auth.status.equals("Expired", ignoreCase = true)) {
                        context.getString(R.string.login_expired)
                    } else {
                        context.getString(R.string.login_inactive, auth.status)
                    },
                )
                // Sem API Xtream nesse endereço: se veio só o link, tenta baixá-lo como lista M3U.
                is XtreamAuthResult.Failure -> if (explicitXtream) return Outcome.Error(auth.message)
            }
        }
        return importM3u(url.toString(), onStatus)
    }

    /**
     * Importa uma lista M3U de um arquivo escolhido pelo usuário (pendrive, armazenamento).
     * O conteúdo vai para o banco; o arquivo não é lido de novo depois.
     */
    suspend fun importFile(uri: Uri, onStatus: (String) -> Unit): Outcome {
        onStatus(context.getString(R.string.login_reading_file))
        val name = displayName(uri)
        return try {
            val result = withContext(Dispatchers.IO) {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("sem acesso ao arquivo")
                input.source().buffer().use { src -> live.syncM3uFile(src) { onStatus(progress(it)) } }
            }
            when (result) {
                LiveRepository.M3uSyncResult.NotModified -> Outcome.NotModified
                is LiveRepository.M3uSyncResult.Done -> {
                    accounts.saveM3uFile(name)
                    accounts.lastSyncAtMillis = System.currentTimeMillis()
                    if (BuildConfig.DIAGNOSTICS) {
                        Log.i(TAG, "m3u_import canais=${result.channels} vod_ignorados=${result.vodSkipped} origem=arquivo")
                    }
                    Outcome.Imported(result.channels, result.vodSkipped)
                }
            }
        } catch (e: SourceException) {
            Outcome.Error(e.message.orEmpty())
        } catch (e: IOException) {
            Outcome.Error(context.getString(R.string.login_file_unreadable))
        } catch (e: SecurityException) {
            Outcome.Error(context.getString(R.string.login_file_unreadable))
        }
    }

    /** Só o nome do arquivo (sem pasta), para mostrar na tela. */
    private fun displayName(uri: Uri): String {
        val fromProvider = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (e: RuntimeException) {
            null
        }
        return fromProvider ?: uri.lastPathSegment?.substringAfterLast('/') ?: "lista.m3u"
    }

    /** "Atualizar lista" da fonte atual. */
    suspend fun refresh(onStatus: (String) -> Unit): Outcome =
        when (val source = accounts.source()) {
            is AccountRepository.Source.Xtream -> syncXtream(source.account, onStatus)
            is AccountRepository.Source.M3u -> {
                // Só pede "mudou?" ao servidor se já há canais; senão baixa tudo.
                val validators = if (live.hasChannels()) accounts.m3uValidators else null
                try {
                    when (val r = live.syncM3u(source.url, validators) { onStatus(progress(it)) }) {
                        LiveRepository.M3uSyncResult.NotModified -> Outcome.NotModified
                        is LiveRepository.M3uSyncResult.Done -> {
                            accounts.updateM3u(r.epgUrl, r.validators)
                            accounts.lastSyncAtMillis = System.currentTimeMillis()
                            Outcome.Imported(r.channels, r.vodSkipped)
                        }
                    }
                } catch (e: SourceException) {
                    Outcome.Error(e.message.orEmpty())
                }
            }
            // O arquivo não é lido de novo (o pendrive pode não estar ligado): escolher outra vez.
            is AccountRepository.Source.M3uFile -> Outcome.Error(context.getString(R.string.status_file_refresh))
            null -> Outcome.Error(context.getString(R.string.status_no_source))
        }

    private suspend fun syncXtream(account: XtreamAccount, onStatus: (String) -> Unit): Outcome {
        onStatus(context.getString(R.string.login_downloading))
        return try {
            val result = live.sync(account) { onStatus(progress(it)) }
            accounts.lastSyncAtMillis = System.currentTimeMillis()
            Outcome.Imported(result.channels, 0)
        } catch (e: SourceException) {
            Outcome.Error(context.getString(R.string.login_sync_failed, e.message))
        }
    }

    private suspend fun importM3u(url: String, onStatus: (String) -> Unit): Outcome {
        onStatus(context.getString(R.string.login_downloading_list))
        return try {
            when (val r = live.syncM3u(url, validators = null) { onStatus(progress(it)) }) {
                // Sem validadores o servidor não tem como responder 304; tratado só por completude.
                LiveRepository.M3uSyncResult.NotModified -> Outcome.NotModified
                is LiveRepository.M3uSyncResult.Done -> {
                    accounts.saveM3u(url, r.epgUrl, r.validators)
                    accounts.lastSyncAtMillis = System.currentTimeMillis()
                    if (BuildConfig.DIAGNOSTICS) {
                        Log.i(TAG, "m3u_import canais=${r.channels} vod_ignorados=${r.vodSkipped}")
                    }
                    Outcome.Imported(r.channels, r.vodSkipped)
                }
            }
        } catch (e: SourceException) {
            Outcome.Error(e.message.orEmpty())
        }
    }

    private fun progress(count: Int) = context.getString(R.string.login_downloading_count, count)

    private companion object {
        const val TAG = "DashImport"
    }
}
