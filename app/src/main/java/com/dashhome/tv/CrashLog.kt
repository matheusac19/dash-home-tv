package com.dashhome.tv

import android.content.Context
import android.util.Log
import com.dashhome.tv.core.security.UrlRedactor
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Guarda o último crash num arquivo e o mostra na próxima abertura (builds debug e medicao).
 * Sem adb, é a forma de ver o erro no box: tirar foto da tela.
 */
object CrashLog {

    private const val FILE_NAME = "last_crash.txt"
    private const val TAG = "DashCrash"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { File(appContext.filesDir, FILE_NAME).writeText(format(thread, error)) }
            // Mantém o comportamento padrão (diálogo/encerramento do processo).
            previous?.uncaughtException(thread, error)
        }
    }

    /** Devolve o crash anterior (se houver) e apaga o arquivo. */
    fun consume(context: Context): String? {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return null
        val text = runCatching { file.readText() }.getOrNull()
        file.delete()
        if (text != null) Log.w(TAG, "Crash anterior:\n$text")
        return text
    }

    private fun format(thread: Thread, error: Throwable): String {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return "Crash em $time (thread ${thread.name}) · v${BuildConfig.VERSION_NAME}\n" +
            UrlRedactor.redactIn(trace)
    }
}
