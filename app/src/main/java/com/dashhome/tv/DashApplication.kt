package com.dashhome.tv

import android.app.Application
import android.util.Log
import com.dashhome.tv.core.player.PlayerManager

/** DI manual: um único container, sem custo de startup. */
class AppContainer(app: Application) {
    val player = PlayerManager(app)
}

class DashApplication : Application() {

    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.MEMORY_PROBE) CrashLog.install(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Fase 0: só registra, para a medição. Na Fase 2 limpa o cache de imagens aqui.
        if (BuildConfig.MEMORY_PROBE) Log.i(MemoryProbe.TAG, "onTrimMemory level=$level")
    }
}
