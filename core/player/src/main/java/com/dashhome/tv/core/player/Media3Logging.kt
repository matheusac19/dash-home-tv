package com.dashhome.tv.core.player

import androidx.annotation.OptIn
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import com.dashhome.tv.core.security.UrlRedactor

/**
 * O log interno do Media3 (ex.: stack trace de erro de reprodução) pode conter a URL do stream,
 * que no Xtream leva usuário e senha. Este logger passa tudo pelo [UrlRedactor].
 */
@OptIn(UnstableApi::class)
object Media3Logging {

    /** @param verbose true nas builds de diagnóstico; false deixa só avisos e erros. */
    fun install(verbose: Boolean) {
        Log.setLogger(RedactingLogger)
        Log.setLogLevel(if (verbose) Log.LOG_LEVEL_ALL else Log.LOG_LEVEL_WARNING)
    }

    private object RedactingLogger : Log.Logger {
        override fun d(tag: String, message: String) {
            android.util.Log.d(tag, UrlRedactor.redactIn(message))
        }

        override fun i(tag: String, message: String) {
            android.util.Log.i(tag, UrlRedactor.redactIn(message))
        }

        override fun w(tag: String, message: String) {
            android.util.Log.w(tag, UrlRedactor.redactIn(message))
        }

        override fun e(tag: String, message: String) {
            android.util.Log.e(tag, UrlRedactor.redactIn(message))
        }
    }
}
