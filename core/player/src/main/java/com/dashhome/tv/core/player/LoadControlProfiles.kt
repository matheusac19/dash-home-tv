package com.dashhome.tv.core.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl

/**
 * Perfis de buffer. Os valores são HIPÓTESES iniciais: a Fase 0 mede o PSS com eles
 * e o orçamento de memória final pode mudá-los.
 *
 * Como o app usa uma única instância de ExoPlayer, o LoadControl é fixo na criação.
 * O perfil VOD (buffer maior) entra na Fase 3, com um LoadControl delegador.
 */
@OptIn(UnstableApi::class)
internal object LoadControlProfiles {

    private const val MB = 1024 * 1024

    fun live(memoryConstrained: Boolean): LoadControl {
        val minBufferMs = if (memoryConstrained) 4_000 else 8_000
        val maxBufferMs = if (memoryConstrained) 12_000 else 20_000
        val targetBytes = if (memoryConstrained) 6 * MB else 12 * MB
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ minBufferMs,
                /* maxBufferMs = */ maxBufferMs,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            // Teto de bytes vale mais que a duração: em 1 GB, memória é o limite real.
            .setTargetBufferBytes(targetBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
    }
}
