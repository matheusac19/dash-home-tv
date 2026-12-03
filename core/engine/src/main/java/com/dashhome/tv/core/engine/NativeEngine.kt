package com.dashhome.tv.core.engine

import android.util.Log

/**
 * Ponte JNI para o motor nativo em Rust (`libdash_engine.so`).
 *
 * Todas as operações têm fallback seguro quando a biblioteca nativa não está carregada
 * (ex.: testes unitários JVM/Robolectric), garantindo que nenhum fluxo existente quebre.
 * Nenhuma URL, credencial ou cabeçalho vai para log.
 */
object NativeEngine {

    private const val TAG = "DashEngine"

    /** Resumo "agora e próximo" retornado pelo motor de EPG nativo. */
    data class NowNextProgram(
        val nowTitle: String?,
        val nowDescription: String?,
        val nowStartEpoch: Long?,
        val nowStopEpoch: Long?,
        val nextTitle: String?,
        val nextStartEpoch: Long?,
    )

    val isNativeLoaded: Boolean = try {
        System.loadLibrary("dash_engine")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    // ---------- DNS Override (1.1.1.1 / 8.8.8.8 / 9.9.9.9 + cache TTL) ----------

    fun resolveDns(host: String): List<String>? {
        if (!isNativeLoaded || host.isBlank()) return null
        return runSafe { nativeResolveDns(host)?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() } }
    }

    fun setDnsServers(serversCsv: String) {
        if (!isNativeLoaded) return
        runSafe { nativeSetDnsServers(serversCsv) }
    }

    fun clearDnsCache() {
        if (!isNativeLoaded) return
        runSafe { nativeClearDnsCache() }
    }

    /** DNS criptografado (DoH, por HTTPS) em vez de UDP, nos servidores Cloudflare/Google. */
    fun setDnsOverHttps(enabled: Boolean) {
        if (!isNativeLoaded) return
        runSafe { nativeSetDnsOverHttps(enabled) }
    }

    // ---------- Proxy HLS local resiliente ----------

    fun startProxy(): Int {
        if (!isNativeLoaded) return 0
        return runSafe { nativeStartProxy() } ?: 0
    }

    fun stopProxy() {
        if (!isNativeLoaded) return
        runSafe { nativeStopProxy() }
    }

    fun wrapProxyUrl(url: String): String? {
        if (!isNativeLoaded || url.isBlank()) return null
        return runSafe { nativeWrapProxyUrl(url) }
    }

    fun trimMemory() {
        if (!isNativeLoaded) return
        runSafe { nativeTrimMemory() }
    }

    // ---------- Stream Utils & Pluto TV ----------

    fun convertToM3u8(url: String): String {
        if (!isNativeLoaded) return fallbackConvertToM3u8(url)
        return runSafe { nativeConvertToM3u8(url) } ?: url
    }

    fun isPlutoUrl(url: String): Boolean {
        if (!isNativeLoaded) {
            val lower = url.substringBefore('|').lowercase()
            return (lower.contains("pluto.tv/") && lower.contains("/channel/")) || lower.startsWith("plutotv=")
        }
        return runSafe { nativeIsPlutoUrl(url) } ?: false
    }

    fun resolvePlutoSession(url: String): String? {
        if (!isNativeLoaded) return null
        return runSafe { nativeResolvePlutoSession(url) }
    }

    /**
     * Busca na API pública oficial da Pluto TV todos os canais gratuitos disponíveis para a
     * região do aparelho e devolve uma lista `#EXTM3U` pronta para importação (com logos e categorias).
     */
    fun fetchPlutoM3u(): String? {
        if (!isNativeLoaded) return null
        return runSafe { nativeFetchPlutoM3u() }?.takeIf { it.isNotBlank() }
    }

    // ---------- EPG & Texto ----------

    fun matchBrEpgId(channelName: String): String? {
        if (!isNativeLoaded || channelName.isBlank()) return null
        return runSafe { nativeMatchBrEpgId(channelName) }
    }

    fun importXmltv(xmlContent: String, windowStartEpoch: Long, windowEndEpoch: Long): Int {
        if (!isNativeLoaded || xmlContent.isEmpty()) return 0
        return runSafe { nativeImportXmltv(xmlContent, windowStartEpoch, windowEndEpoch) } ?: 0
    }

    /**
     * Baixa o XMLTV de [url] (texto ou .gz) em streaming no Rust e troca o guia inteiro.
     * [allowedIds] = IDs de EPG dos canais da lista (null = guarda todos, até o teto do motor).
     * Devolve quantos programas entraram, ou -1 se falhou (o guia anterior continua).
     */
    fun refreshXmltv(url: String, windowStartEpoch: Long, windowEndEpoch: Long, allowedIds: Array<String>?): Int {
        if (!isNativeLoaded || url.isBlank()) return -1
        return runSafe { nativeRefreshXmltv(url, windowStartEpoch, windowEndEpoch, allowedIds) } ?: -1
    }

    /** Grade oficial da Pluto TV para os canais `pluto.<id>` pedidos; troca o guia inteiro. */
    fun refreshPlutoGuide(channelIds: Array<String>, startEpoch: Long, hours: Int): Int {
        if (!isNativeLoaded || channelIds.isEmpty()) return -1
        return runSafe { nativeRefreshPlutoGuide(channelIds, startEpoch, hours) } ?: -1
    }

    fun clearEpg() {
        if (!isNativeLoaded) return
        runSafe { nativeClearEpg() }
    }

    fun getNowNext(channelId: String, nowEpoch: Long = System.currentTimeMillis() / 1000L): NowNextProgram? {
        if (!isNativeLoaded || channelId.isBlank()) return null
        val arr = runSafe { nativeGetNowNext(channelId, nowEpoch) } ?: return null
        if (arr.size < 6) return null
        if (arr[0] == null && arr[4] == null) return null
        return NowNextProgram(
            nowTitle = arr[0],
            nowDescription = arr[1],
            nowStartEpoch = arr[2]?.toLongOrNull(),
            nowStopEpoch = arr[3]?.toLongOrNull(),
            nextTitle = arr[4],
            nextStartEpoch = arr[5]?.toLongOrNull(),
        )
    }

    fun decodeHtmlEntities(input: String): String {
        if (!input.contains('&')) return input
        if (!isNativeLoaded) return fallbackDecodeBasicEntities(input)
        return runSafe { nativeDecodeHtmlEntities(input) } ?: input
    }

    fun cleanTitle(input: String): String {
        if (!isNativeLoaded) return input.trim().lowercase()
        return runSafe { nativeCleanTitle(input) } ?: input
    }

    fun naturalCompare(a: String, b: String): Int {
        if (!isNativeLoaded) return a.compareTo(b, ignoreCase = true)
        return runSafe { nativeNaturalCompare(a, b) } ?: a.compareTo(b, ignoreCase = true)
    }

    // ---------- Cache compactado com TTL ----------

    fun cachePut(key: String, value: String, ttlSecs: Long): Boolean {
        if (!isNativeLoaded) return false
        return runSafe { nativeCachePut(key, value, ttlSecs) } ?: false
    }

    fun cacheGet(key: String): String? {
        if (!isNativeLoaded) return null
        return runSafe { nativeCacheGet(key) }
    }

    // ---------- Desofuscadores JS ----------

    fun deobfuscateJs(source: String): String {
        if (!isNativeLoaded) return source
        return runSafe { nativeDeobfuscateJs(source) } ?: source
    }

    private inline fun <T> runSafe(block: () -> T): T? =
        try {
            block()
        } catch (t: Throwable) {
            // Nunca inclui URLs ou parâmetros no log.
            runCatching { Log.w(TAG, "Falha na chamada nativa: ${t.javaClass.simpleName}") }
            null
        }

    // Fallbacks mínimos para ambiente JVM sem .so (mantêm comportamento consistente em testes).
    internal fun fallbackConvertToM3u8(url: String): String {
        val pipeIdx = url.indexOf('|')
        val clean = if (pipeIdx >= 0) url.substring(0, pipeIdx) else url
        val suffix = if (pipeIdx >= 0) url.substring(pipeIdx) else ""
        val lower = clean.lowercase()
        if (lower.contains(".m3u8") || lower.contains("/hl") || lower.contains(".mp4") ||
            lower.contains(".avi") || lower.contains(".mkv") || clean.count { it == '/' } <= 4
        ) {
            return url
        }
        val schemeEnd = clean.indexOf("://")
        if (schemeEnd < 0) return url
        val pathStart = clean.indexOf('/', schemeEnd + 3)
        if (pathStart < 0) return url
        val origin = clean.substring(0, pathStart)
        val rawPath = clean.substring(pathStart)
        val qIdx = rawPath.indexOf('?')
        var path = if (qIdx >= 0) rawPath.substring(0, qIdx) else rawPath
        val query = if (qIdx >= 0) rawPath.substring(qIdx) else ""
        if (!path.startsWith("/live/")) path = "/live$path"
        path = if (path.lowercase().endsWith(".ts")) path.dropLast(3) + ".m3u8" else "$path.m3u8"
        return "$origin$path$query$suffix"
    }

    internal fun fallbackDecodeBasicEntities(input: String): String =
        input
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")

    // ---------- Declarações JNI ----------

    @JvmStatic private external fun nativeResolveDns(host: String): Array<String>?
    @JvmStatic private external fun nativeSetDnsServers(serversCsv: String)
    @JvmStatic private external fun nativeClearDnsCache()
    @JvmStatic private external fun nativeSetDnsOverHttps(enabled: Boolean)
    @JvmStatic private external fun nativeStartProxy(): Int
    @JvmStatic private external fun nativeStopProxy()
    @JvmStatic private external fun nativeWrapProxyUrl(url: String): String?
    @JvmStatic private external fun nativeTrimMemory()
    @JvmStatic private external fun nativeConvertToM3u8(url: String): String
    @JvmStatic private external fun nativeIsPlutoUrl(url: String): Boolean
    @JvmStatic private external fun nativeResolvePlutoSession(url: String): String?
    @JvmStatic private external fun nativeFetchPlutoM3u(): String?
    @JvmStatic private external fun nativeMatchBrEpgId(channelName: String): String?
    @JvmStatic private external fun nativeImportXmltv(xmlContent: String, windowStart: Long, windowEnd: Long): Int
    @JvmStatic private external fun nativeGetNowNext(channelId: String, nowEpoch: Long): Array<String?>?
    @JvmStatic private external fun nativeRefreshXmltv(url: String, windowStart: Long, windowEnd: Long, allowedIds: Array<String>?): Int
    @JvmStatic private external fun nativeRefreshPlutoGuide(channelIds: Array<String>, startEpoch: Long, hours: Int): Int
    @JvmStatic private external fun nativeClearEpg()
    @JvmStatic private external fun nativeDecodeHtmlEntities(input: String): String
    @JvmStatic private external fun nativeCleanTitle(input: String): String
    @JvmStatic private external fun nativeNaturalCompare(a: String, b: String): Int
    @JvmStatic private external fun nativeCachePut(key: String, value: String, ttlSecs: Long): Boolean
    @JvmStatic private external fun nativeCacheGet(key: String): String?
    @JvmStatic private external fun nativeDeobfuscateJs(source: String): String
}
