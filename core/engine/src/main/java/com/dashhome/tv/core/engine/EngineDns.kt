package com.dashhome.tv.core.engine

import java.net.InetAddress
import okhttp3.Dns

/**
 * Resolver DNS para o `OkHttpClient` usando o motor nativo em Rust (UDP direto para
 * `1.1.1.1` / `8.8.8.8` / `9.9.9.9` com cache TTL).
 *
 * - Hosts locais (`localhost`, `.local`, sem ponto) e IPs literais não fazem consulta UDP.
 * - Qualquer falha (ou biblioteca nativa ausente) cai silenciosamente no `Dns.SYSTEM`.
 * - Nunca registra URLs ou hostnames em log.
 */
class EngineDns(
    private val fallback: Dns = Dns.SYSTEM,
    @Volatile var enabled: Boolean = true,
) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        if (enabled && NativeEngine.isNativeLoaded) {
            val resolved = NativeEngine.resolveDns(hostname)
            if (!resolved.isNullOrEmpty()) {
                val addrs = resolved.mapNotNull { ip ->
                    runCatching { InetAddress.getByName(ip) }.getOrNull()
                }
                if (addrs.isNotEmpty()) return addrs
            }
        }
        return fallback.lookup(hostname)
    }
}
