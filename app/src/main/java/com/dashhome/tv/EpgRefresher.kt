package com.dashhome.tv

import android.os.SystemClock
import android.util.Log
import com.dashhome.tv.core.data.account.AccountRepository
import com.dashhome.tv.core.engine.NativeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Mantém o guia de programação (EPG) do motor Rust em dia com a fonte de canais ativa:
 * - link de guia das Configurações, se houver (vale para qualquer fonte);
 * - canais públicos: grade oficial da Pluto TV;
 * - lista M3U: o XMLTV indicado pela própria lista (`url-tvg` / `x-tvg-url`);
 * - conta Xtream: o `xmltv.php` do servidor.
 *
 * O download e a leitura acontecem no Rust, em streaming, guardando só os canais da lista numa
 * janela curta (1 h para trás e [WINDOW_HOURS] para frente), com teto de programas no motor.
 * Logs só com contagens e tempos: o link do guia costuma levar usuário e senha.
 */
class EpgRefresher(private val container: AppContainer) {

    private val mutex = Mutex()

    @Volatile
    private var lastRefreshAt = 0L
    @Volatile
    private var lastSourceKey: String? = null

    /** Quantos programas o último guia trouxe (0 = sem guia). */
    @Volatile
    var programs = 0
        private set

    /**
     * Atualiza o guia se a fonte mudou ou se passou [REFRESH_MS]. [force] ignora o prazo
     * (lista reimportada, link de guia trocado). Devolve true se o guia mudou.
     */
    suspend fun refreshIfStale(force: Boolean = false): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val source = container.accounts.source()
            val override = container.accounts.epgOverride
            val key = sourceKey(source, override)
            val now = SystemClock.elapsedRealtime()
            val fresh = key == lastSourceKey && lastRefreshAt != 0L && now - lastRefreshAt < REFRESH_MS
            if (!force && fresh) return@withContext false

            val started = SystemClock.elapsedRealtime()
            val nowSec = System.currentTimeMillis() / 1000L
            val ids = container.live.epgChannelIds()
            val origin: String
            val count = when {
                key == null -> {
                    origin = "nenhum"
                    NativeEngine.clearEpg()
                    0
                }
                override != null -> {
                    origin = "link"
                    xmltv(override, nowSec, ids)
                }
                source is AccountRepository.Source.PublicFree -> {
                    origin = "pluto"
                    val plutoIds = ids.filter { it.startsWith(PLUTO_PREFIX) }.toTypedArray()
                    NativeEngine.refreshPlutoGuide(plutoIds, nowSec - BACK_SECONDS, WINDOW_HOURS)
                }
                source is AccountRepository.Source.M3u -> {
                    origin = "lista"
                    source.epgUrl?.let { xmltv(it, nowSec, ids) } ?: 0
                }
                source is AccountRepository.Source.Xtream -> {
                    origin = "xtream"
                    xmltv(source.account.xmltvUrl().toString(), nowSec, ids)
                }
                else -> {
                    origin = "nenhum"
                    0
                }
            }
            lastSourceKey = key
            // Falhou (rede, servidor): tenta de novo em [RETRY_MS], não só daqui a 3 h.
            lastRefreshAt = SystemClock.elapsedRealtime() - if (count < 0) REFRESH_MS - RETRY_MS else 0L
            if (count >= 0) programs = count
            // Só contagens e tempo: nunca o link (costuma levar usuário e senha).
            Log.i(
                TAG,
                "epg_stats origem=$origin canais=${ids.size} programas=$count " +
                    "ms=${SystemClock.elapsedRealtime() - started}",
            )
            count > 0
        }
    }

    /** Lista apagada ou trocada por outra sem guia: some com o guia antigo. */
    fun clear() {
        NativeEngine.clearEpg()
        programs = 0
        lastSourceKey = null
        lastRefreshAt = 0L
    }

    private fun xmltv(url: String, nowSec: Long, ids: List<String>): Int =
        NativeEngine.refreshXmltv(
            url,
            nowSec - BACK_SECONDS,
            nowSec + WINDOW_HOURS * 3_600L,
            // Lista sem nenhum tvg-id: guarda o guia todo (até o teto do motor).
            ids.takeIf { it.isNotEmpty() }?.toTypedArray(),
        )

    /**
     * Identifica a origem do guia sem guardar o link em texto (fica só o hash). Inclui a data da
     * última importação: lista reimportada (outros canais) pede guia novo.
     */
    private fun sourceKey(source: AccountRepository.Source?, override: String?): String? {
        val origin = when {
            override != null -> "link:${override.hashCode()}"
            source is AccountRepository.Source.PublicFree -> "pluto"
            source is AccountRepository.Source.M3u -> source.epgUrl?.let { "lista:${it.hashCode()}" }
            source is AccountRepository.Source.Xtream -> "xtream:${source.account.hashCode()}"
            else -> null
        } ?: return null
        return "$origin@${container.accounts.lastSyncAtMillis}"
    }

    companion object {
        const val TAG = "DashEpg"
        private const val PLUTO_PREFIX = "pluto."
        private const val WINDOW_HOURS = 12
        private const val BACK_SECONDS = 3_600L
        /** Guia de 12 h atualizado a cada 3 h: sempre sobra "Agora" e "A seguir". */
        const val REFRESH_MS = 3 * 60 * 60 * 1000L
        const val RETRY_MS = 10 * 60 * 1000L
    }
}
