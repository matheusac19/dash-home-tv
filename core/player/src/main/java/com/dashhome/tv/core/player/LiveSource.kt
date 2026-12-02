package com.dashhome.tv.core.player

/**
 * Uma fonte tocável: URL e, se a lista exigir, cabeçalhos HTTP (User-Agent, Referer...).
 * Os cabeçalhos valem para todas as requisições do item (manifesto, segmentos, chaves), como no Kodi.
 * Tanto a URL quanto os cabeçalhos podem ter credenciais: nunca vão para log.
 */
class LiveSource(val url: String, val headers: Map<String, String> = emptyMap()) {
    override fun toString(): String = "LiveSource(***)"
}
