package com.dashhome.tv

import android.content.Context
import android.net.Uri
import android.os.Debug
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import com.dashhome.tv.core.data.account.AccountRepository
import com.dashhome.tv.core.data.live.LiveRepository
import com.dashhome.tv.core.engine.NativeEngine
import com.dashhome.tv.core.sources.SourceException
import com.dashhome.tv.core.sources.SourceLinks
import com.dashhome.tv.core.sources.m3u.M3uClient
import com.dashhome.tv.core.sources.xtream.XtreamAccount
import com.dashhome.tv.core.sources.xtream.XtreamAuthResult
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Buffer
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

    /** Medição da última importação (só builds de diagnóstico; null nas demais). */
    data class ImportStats(
        val channels: Int,
        val vodSkipped: Int,
        val durationMs: Long,
        val peakPssKb: Int,
        val peakJavaKb: Int,
        val peakNativeKb: Int,
    )

    @Volatile
    var lastImport: ImportStats? = null
        private set

    private val accounts get() = container.accounts
    private val live get() = container.live

    /**
     * @param link link da lista M3U, link `get.php` do Xtream ou endereço do servidor Xtream.
     * @param user/password só para Xtream; vazios = descobrir pelo link.
     */
    suspend fun importLink(link: String, user: String, password: String, onStatus: (String) -> Unit): Outcome =
        tracked("link") { resolveLink(link, user, password, onStatus) }

    private suspend fun resolveLink(link: String, user: String, password: String, onStatus: (String) -> Unit): Outcome {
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
    suspend fun importFile(uri: Uri, onStatus: (String) -> Unit): Outcome =
        tracked("arquivo") { readFile(uri, onStatus) }

    private suspend fun readFile(uri: Uri, onStatus: (String) -> Unit): Outcome {
        onStatus(context.getString(R.string.login_reading_file))
        val name = displayName(uri)
        return try {
            val result = withContext(Dispatchers.IO) {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("sem acesso ao arquivo")
                input.source().buffer().use { src ->
                    live.syncM3uFile(src, onProgress = { onStatus(progress(it)) }, onPhase = onPhase)
                }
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

    /**
     * Carrega a grade aberta padrão via motor Rust: canais gratuitos oficiais da Pluto TV (para a
     * região do aparelho) + streams públicos livres de fallback caso a Pluto TV esteja indisponível.
     */
    suspend fun importPublicFree(onStatus: (String) -> Unit): Outcome =
        tracked("publico") { loadPublicFree(onStatus) }

    private suspend fun loadPublicFree(onStatus: (String) -> Unit): Outcome {
        onStatus(context.getString(R.string.status_loading_public))
        return try {
            val result = withContext(Dispatchers.IO) {
                val plutoM3u = NativeEngine.fetchPlutoM3u()
                val combined = if (!plutoM3u.isNullOrBlank()) {
                    plutoM3u.trimEnd() + "\n" + PUBLIC_FALLBACK_ENTRIES
                } else {
                    "#EXTM3U\n" + PUBLIC_FALLBACK_ENTRIES
                }
                val buffer = Buffer().writeUtf8(combined)
                live.syncM3uFile(buffer, onProgress = { onStatus(progress(it)) }, onPhase = onPhase)
            }
            when (result) {
                LiveRepository.M3uSyncResult.NotModified -> Outcome.NotModified
                is LiveRepository.M3uSyncResult.Done -> {
                    accounts.savePublicFree()
                    accounts.lastSyncAtMillis = System.currentTimeMillis()
                    Outcome.Imported(result.channels, result.vodSkipped)
                }
            }
        } catch (e: SourceException) {
            Outcome.Error(e.message.orEmpty())
        } catch (e: IOException) {
            Outcome.Error(context.getString(R.string.status_public_failed))
        }
    }

    /** "Atualizar lista" da fonte atual. */
    suspend fun refresh(onStatus: (String) -> Unit): Outcome = tracked("atualizar") { refreshSource(onStatus) }

    private suspend fun refreshSource(onStatus: (String) -> Unit): Outcome =
        when (val source = accounts.source()) {
            is AccountRepository.Source.Xtream -> syncXtream(source.account, onStatus)
            is AccountRepository.Source.M3u -> {
                // Só pede "mudou?" ao servidor se já há canais; senão baixa tudo.
                val validators = if (live.hasChannels()) accounts.m3uValidators else null
                try {
                    when (val r = live.syncM3u(source.url, validators, { onStatus(progress(it)) }, onPhase)) {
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
            AccountRepository.Source.PublicFree, null -> loadPublicFree(onStatus)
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
            when (val r = live.syncM3u(url, null, { onStatus(progress(it)) }, onPhase)) {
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

    /**
     * Só nas builds de diagnóstico: mede a duração e o pico de PSS de uma importação.
     * No box não há adb; o painel de memória mostra esta linha ([lastImport]).
     */
    /**
     * Só diagnóstico (smoke test): lê a lista inteira sem gravar nada no banco, para separar o
     * custo de memória do leitor do custo do banco.
     */
    suspend fun parseOnlyForDiagnostics(url: String): Outcome = tracked("so_leitura") {
        onPhase(LiveRepository.PHASE_READ)
        try {
            when (val r = container.m3u.stream(url, validators = null) { }) {
                is M3uClient.Result.Done -> Outcome.Imported(r.live, r.vod)
                M3uClient.Result.NotModified -> Outcome.NotModified
            }
        } catch (e: SourceException) {
            Outcome.Error(e.message.orEmpty())
        }
    }

    private suspend fun tracked(label: String, block: suspend () -> Outcome): Outcome {
        if (!BuildConfig.DIAGNOSTICS) return block()
        val startedAt = SystemClock.elapsedRealtime()
        phase = "inicio"
        val peak = PeakPss(startedAt) { phase }
        peak.sample()
        val outcome = coroutineScope {
            val sampler = launch(Dispatchers.Default) {
                while (isActive) {
                    delay(SAMPLE_MS)
                    peak.sample()
                }
            }
            try {
                block()
            } finally {
                sampler.cancel()
            }
        }
        peak.sample()
        if (outcome is Outcome.Imported) {
            val at = peak.snapshot()
            val stats = ImportStats(
                channels = outcome.channels,
                vodSkipped = outcome.vodSkipped,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
                peakPssKb = at.totalKb,
                peakJavaKb = at.javaKb,
                peakNativeKb = at.nativeKb,
            )
            lastImport = stats
            Log.i(
                TAG,
                "import_stats rotulo=$label canais=${stats.channels} vod_ignorados=${stats.vodSkipped} " +
                    "duracao_ms=${stats.durationMs} pico_pss_kb=${stats.peakPssKb} " +
                    "pico_java_kb=${stats.peakJavaKb} pico_nativo_kb=${stats.peakNativeKb}",
            )
            // Linha do tempo (MB: PSS/Java/nativo e a etapa), para achar onde está o pico.
            Log.i(TAG, "import_timeline rotulo=$label ${peak.timeline()}")
        }
        return outcome
    }

    /** Etapa atual da importação (só diagnóstico), avisada pelo repositório. */
    @Volatile
    private var phase = "-"
    private val onPhase: (String) -> Unit = { phase = it }

    /** Amostras de memória da importação: o pico (com a parte Java e nativa) e a linha do tempo. */
    private class PeakPss(private val startedAt: Long, private val currentPhase: () -> String) {
        data class Snapshot(val totalKb: Int, val javaKb: Int, val nativeKb: Int)

        private var best = Snapshot(0, 0, 0)
        private val samples = ArrayList<String>()

        @Synchronized
        fun sample() {
            val info = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
            val now = Snapshot(info.totalPss, info.stat("summary.java-heap"), info.stat("summary.native-heap"))
            if (now.totalKb > best.totalKb) best = now
            if (samples.size < MAX_SAMPLES) {
                val t = (SystemClock.elapsedRealtime() - startedAt) / 100 / 10.0
                samples += "${t}s ${now.totalKb / 1024}/${now.javaKb / 1024}/${now.nativeKb / 1024} ${currentPhase()}"
            }
        }

        /** No máximo [TIMELINE_POINTS] pontos, espaçados por igual (e sempre o pico). */
        @Synchronized
        fun timeline(): String {
            val step = maxOf(1, (samples.size + TIMELINE_POINTS - 1) / TIMELINE_POINTS)
            return samples.filterIndexed { i, _ -> i % step == 0 || i == samples.lastIndex }.joinToString(" | ") +
                " || pico ${best.totalKb / 1024}/${best.javaKb / 1024}/${best.nativeKb / 1024}"
        }

        @Synchronized
        fun snapshot(): Snapshot = best

        private companion object {
            const val MAX_SAMPLES = 2_000
            const val TIMELINE_POINTS = 40
        }

        private fun Debug.MemoryInfo.stat(key: String): Int = getMemoryStat(key)?.toIntOrNull() ?: -1
    }

    private companion object {
        const val TAG = "DashImport"
        const val SAMPLE_MS = 250L

        /** Streams públicos livres mantidos como categoria extra e fallback caso a Pluto TV falhe. */
        val PUBLIC_FALLBACK_ENTRIES = """
            #EXTINF:-1 tvg-chno="901" group-title="Streams Públicos",Big Buck Bunny HD
            https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8
            #EXTINF:-1 tvg-chno="902" group-title="Streams Públicos",Apple Bipbop 16x9
            https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_16x9/bipbop_16x9_variant.m3u8
            #EXTINF:-1 tvg-chno="903" group-title="Streams Públicos",Apple Bipbop 4x3
            https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_4x3/bipbop_4x3_variant.m3u8
            #EXTINF:-1 tvg-chno="904" group-title="Streams Públicos",Tears of Steel
            https://demo.unified-streaming.com/k8s/features/stable/video/tears-of-steel/tears-of-steel.ism/.m3u8
        """.trimIndent()
    }
}
