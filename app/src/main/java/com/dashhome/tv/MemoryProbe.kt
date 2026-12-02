package com.dashhome.tv

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.dashhome.tv.core.player.PlayerManager
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Sonda de memória da Fase 0 (só nas builds debug e medicao).
 *
 * Sem adb no ambiente de desenvolvimento, a medição é feita por foto da tela: o painel
 * mostra o mesmo "App Summary" do `dumpsys meminfo` (Java, Nativo, Código, Gráficos, PSS total),
 * o pico de PSS e a memória livre do sistema. Também registra no logcat (tag [TAG]).
 */
class MemoryProbe(
    context: Context,
    /** Linha extra no painel (ex.: tempo até o 1º frame). Chamada fora da thread principal. */
    private val extraLine: () -> String? = { null },
    private val onSample: (String) -> Unit,
) {

    private val appContext = context.applicationContext
    private val activityManager = appContext.getSystemService(ActivityManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val memoryConstrained = PlayerManager.detectMemoryConstrained(appContext)
    private val startedAt = SystemClock.elapsedRealtime()

    private var executor: ScheduledExecutorService? = null

    @Volatile
    private var peakPssKb = 0

    fun start() {
        stop()
        // Uma exceção não tratada cancelaria o agendamento em silêncio.
        executor = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay(
                { runCatching { tick() }.onFailure { e -> Log.w(TAG, "Falha na amostra", e) } },
                0,
                INTERVAL_S,
                TimeUnit.SECONDS,
            )
        }
    }

    fun stop() {
        executor?.shutdownNow()
        executor = null
    }

    private fun tick() {
        val info = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val pssKb = info.totalPss
        if (pssKb > peakPssKb) peakPssKb = pssKb

        // Mesmas categorias do "App Summary" do dumpsys meminfo (valores em KB).
        val javaKb = info.stat("summary.java-heap")
        val nativeKb = info.stat("summary.native-heap")
        val codeKb = info.stat("summary.code")
        val graphicsKb = info.stat("summary.graphics")

        val system = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        val totalMemMb = system.totalMem / MB
        val availMemMb = system.availMem / MB
        val memClass = activityManager.memoryClass
        val lowRam = activityManager.isLowRamDevice
        val uptimeS = (SystemClock.elapsedRealtime() - startedAt) / 1000

        Log.i(
            TAG,
            "t_s=$uptimeS pss_kb=$pssKb peak_pss_kb=$peakPssKb java_kb=$javaKb native_kb=$nativeKb " +
                "code_kb=$codeKb graphics_kb=$graphicsKb avail_mem_mb=$availMemMb total_mem_mb=$totalMemMb " +
                "mem_class_mb=$memClass low_ram=$lowRam constrained=$memoryConstrained",
        )

        val text = buildString {
            append("PSS ${pssKb.mb()} MB  (pico ${peakPssKb.mb()} MB)   t=${uptimeS / 60}:")
            append("%02d".format(uptimeS % 60)).append('\n')
            append("Java ${javaKb.mb()} · Nativo ${nativeKb.mb()} · Código ${codeKb.mb()}")
            append(" · Gráficos ${graphicsKb.mb()} MB\n")
            append("Sistema: livre $availMemMb de $totalMemMb MB · memoryClass $memClass MB\n")
            append("lowRam $lowRam · memória apertada $memoryConstrained")
            extraLine()?.let { append('\n').append(it) }
        }
        mainHandler.post { onSample(text) }
    }

    private fun Debug.MemoryInfo.stat(key: String): Int = getMemoryStat(key)?.toIntOrNull() ?: -1

    private fun Int.mb(): String = if (this < 0) "?" else (this / 1024).toString()

    companion object {
        const val TAG = "DashSpike"
        private const val INTERVAL_S = 5L
        private const val MB = 1024L * 1024L
    }
}
