package com.dashhome.tv.core.player

import androidx.annotation.OptIn
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import com.dashhome.tv.core.security.UrlRedactor
import java.io.PrintWriter
import java.io.StringWriter

/**
 * O log interno do Media3 (ex.: stack trace de erro de reprodução) pode conter a URL do stream,
 * que no Xtream leva usuário e senha. Este logger passa mensagem e stack trace pelo [UrlRedactor].
 */
@OptIn(UnstableApi::class)
object Media3Logging {

    /** @param verbose true nas builds de diagnóstico; false deixa só avisos e erros. */
    fun install(verbose: Boolean) {
        Log.setLogger(RedactingLogger)
        Log.setLogLevel(if (verbose) Log.LOG_LEVEL_ALL else Log.LOG_LEVEL_WARNING)
    }

    private fun redact(message: String, throwable: Throwable?): String {
        val text = UrlRedactor.redactIn(message)
        if (throwable == null) return text
        val trace = StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }.toString()
        return text + "\n" + UrlRedactor.redactIn(trace)
    }

    private object RedactingLogger : Log.Logger {
        override fun d(tag: String, message: String, throwable: Throwable?) {
            android.util.Log.d(tag, redact(message, throwable))
        }

        override fun i(tag: String, message: String, throwable: Throwable?) {
            android.util.Log.i(tag, redact(message, throwable))
        }

        override fun w(tag: String, message: String, throwable: Throwable?) {
            android.util.Log.w(tag, redact(message, throwable))
        }

        override fun e(tag: String, message: String, throwable: Throwable?) {
            android.util.Log.e(tag, redact(message, throwable))
        }
    }
}
