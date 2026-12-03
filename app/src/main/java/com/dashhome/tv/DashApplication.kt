package com.dashhome.tv

import android.app.Application
import android.content.Context
import android.util.Log
import com.dashhome.tv.core.data.DashDatabase
import com.dashhome.tv.core.data.account.AccountRepository
import com.dashhome.tv.core.data.live.LiveRepository
import com.dashhome.tv.core.engine.EngineDns
import com.dashhome.tv.core.engine.NativeEngine
import com.dashhome.tv.core.player.Media3Logging
import com.dashhome.tv.core.player.PlayerManager
import com.dashhome.tv.core.security.CredentialStore
import com.dashhome.tv.core.sources.m3u.M3uClient
import com.dashhome.tv.core.sources.xtream.XtreamClient
import com.dashhome.tv.core.ui.LogoLoader
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/** DI manual: um único container, criado sob demanda, sem custo de startup. */
class AppContainer(app: Application) {

    private val enginePrefs by lazy {
        app.getSharedPreferences(ENGINE_PREFS, Context.MODE_PRIVATE)
    }

    /** DNS nativo em Rust (1.1.1.1 / 8.8.8.8 / 9.9.9.9 + cache TTL) com fallback ao sistema. */
    val engineDns: EngineDns by lazy {
        NativeEngine.setDnsOverHttps(enginePrefs.getBoolean(KEY_DNS_DOH, false))
        EngineDns(enabled = enginePrefs.getBoolean(KEY_DNS_ENABLED, true))
    }

    /** DNS criptografado (DoH) no lugar do UDP. Desligado por padrão. */
    var dnsOverHttps: Boolean
        get() = enginePrefs.getBoolean(KEY_DNS_DOH, false)
        set(value) {
            enginePrefs.edit().putBoolean(KEY_DNS_DOH, value).apply()
            NativeEngine.setDnsOverHttps(value)
        }

    var dnsEnabled: Boolean
        get() = engineDns.enabled
        set(value) {
            engineDns.enabled = value
            enginePrefs.edit().putBoolean(KEY_DNS_ENABLED, value).apply()
            if (!value) NativeEngine.clearDnsCache()
        }

    /** Preferência do usuário: forçar Proxy HLS local sempre ativo (false = só fallback automático). */
    var forceHlsProxy: Boolean
        get() = enginePrefs.getBoolean(KEY_FORCE_HLS_PROXY, false)
        set(value) {
            enginePrefs.edit().putBoolean(KEY_FORCE_HLS_PROXY, value).apply()
            player.forceHlsProxy = value
        }

    /** Um cliente HTTP para tudo (API Xtream, listas e streams): um pool de conexões só. */
    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(engineDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(
                // Só define o User-Agent do app se a requisição ainda não tem um: listas M3U podem
                // exigir um próprio por canal (aplicado pelo PlayerManager).
                Interceptor { chain ->
                    val request = chain.request()
                    chain.proceed(
                        if (request.header("User-Agent") == null) {
                            request.newBuilder().header("User-Agent", USER_AGENT).build()
                        } else {
                            request
                        },
                    )
                },
            )
            .build()
    }

    val player by lazy {
        PlayerManager(app, httpClient).apply {
            forceHlsProxy = this@AppContainer.forceHlsProxy
        }
    }
    val accounts by lazy { AccountRepository(app, CredentialStore(app)) }
    val xtream by lazy { XtreamClient(httpClient) }
    val m3u by lazy { M3uClient(httpClient) }
    val live by lazy { LiveRepository(DashDatabase.create(app).liveDao(), xtream, m3u) }
    val importer by lazy { SourceImporter(app, this) }
    val epg by lazy { EpgRefresher(this) }

    private val logosLazy = lazy {
        val res = app.resources
        LogoLoader(
            http = httpClient,
            cacheDir = app.cacheDir,
            maxWidthPx = res.getDimensionPixelSize(com.dashhome.tv.core.ui.R.dimen.dash_logo_width),
            maxHeightPx = res.getDimensionPixelSize(com.dashhome.tv.core.ui.R.dimen.dash_logo_height),
            memoryBytes = LOGO_MEMORY_BYTES,
        )
    }

    /** Logos dos canais: cache em memória com teto ([LOGO_MEMORY_BYTES]) e em disco (20 MB). */
    val logos: LogoLoader by logosLazy

    /** Pouca memória no sistema: solta o que dá para recarregar (as logos voltam do disco). */
    fun trimMemory() {
        if (logosLazy.isInitialized()) logos.clearMemory()
        NativeEngine.trimMemory()
    }

    private companion object {
        val USER_AGENT = "DashHomeTV/${BuildConfig.VERSION_NAME} (Android TV)"
        const val LOGO_MEMORY_BYTES = 6 * 1024 * 1024
        const val ENGINE_PREFS = "dash_engine_prefs"
        const val KEY_FORCE_HLS_PROXY = "force_hls_proxy"
        const val KEY_DNS_ENABLED = "dns_enabled"
        const val KEY_DNS_DOH = "dns_doh"
    }
}

class DashApplication : Application() {

    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DIAGNOSTICS) CrashLog.install(this)
        Media3Logging.install(verbose = BuildConfig.DIAGNOSTICS)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (BuildConfig.DIAGNOSTICS) Log.i(MemoryProbe.TAG, "onTrimMemory level=$level")
        if (level >= TRIM_MEMORY_RUNNING_LOW) container.trimMemory()
    }
}
