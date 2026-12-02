package com.dashhome.tv.core.sources.m3u

import java.text.Normalizer

/**
 * Heurística para listas "pobres", em que a qualidade vem só no nome ("ESPN FHD", "ESPN HD", "ESPN H265").
 * Separa a qualidade, gera uma chave para juntar as versões do mesmo canal e uma ordem de preferência.
 */
object ChannelNames {

    data class Parsed(
        /** Nome sem as marcas de qualidade. */
        val displayName: String,
        /** Chave de agrupamento: sem acento, maiúscula, só letras e números. */
        val key: String,
        /** Menor = tentar primeiro. */
        val quality: Int,
    )

    // Ordem de preferência. H.265 e 4K por último: boxes baratos de 1 GB muitas vezes não têm
    // decodificação HEVC por hardware, e começar por elas daria tela preta antes do fallback.
    const val QUALITY_FHD = 0
    const val QUALITY_HD = 1
    const val QUALITY_SD = 2
    const val QUALITY_HEVC = 3
    const val QUALITY_4K = 4

    // Expoentes usados como marca de versão alternativa ("Globo HD²").
    private const val SUPERSCRIPTS = "¹²³⁴⁵"

    // Uma marca no fim do nome, precedida de separador, opcionalmente entre colchetes/parênteses.
    private val TRAILING_TAG = Regex(
        "[\\s\\-_|.:]+[\\[(]?\\s*(FULL\\s*HD|FHD|UHD|4K|HD|SD|HQ|H\\.?265|HEVC|H\\.?264|ALT\\s*\\d*|\\d{2,3}\\s*FPS)" +
            "\\s*[\\])]?\\s*$",
        RegexOption.IGNORE_CASE,
    )
    private val SUPERSCRIPT_SUFFIX = Regex("[$SUPERSCRIPTS]+$")
    private val NON_ALNUM = Regex("[^A-Z0-9]+")
    private val DIACRITICS = Regex("\\p{Mn}+")

    fun parse(rawName: String): Parsed {
        val original = rawName.trim()
        var name = original
        val tags = ArrayList<String>(2)
        while (true) {
            name = name.replace(SUPERSCRIPT_SUFFIX, "").trimEnd()
            val m = TRAILING_TAG.find(name) ?: break
            tags += m.groupValues[1].uppercase().replace(" ", "").replace(".", "")
            name = name.substring(0, m.range.first).trimEnd()
        }
        if (name.isEmpty()) name = original // o nome era só a marca (ex.: canal "HD")

        val quality = when {
            tags.any { it == "4K" || it == "UHD" } -> QUALITY_4K
            tags.any { it == "H265" || it == "HEVC" } -> QUALITY_HEVC
            tags.any { it == "FHD" || it == "FULLHD" } -> QUALITY_FHD
            tags.any { it == "SD" } -> QUALITY_SD
            else -> QUALITY_HD
        }
        return Parsed(displayName = name, key = keyOf(name), quality = quality)
    }

    fun keyOf(name: String): String =
        Normalizer.normalize(name, Normalizer.Form.NFD)
            .replace(DIACRITICS, "")
            .uppercase()
            .replace(NON_ALNUM, " ")
            .trim()

    /**
     * Id estável do canal (FNV-1a 64 bits de grupo + chave): o mesmo canal mantém o id entre
     * atualizações da lista, então o "último canal assistido" continua valendo. Sempre > 0.
     */
    fun stableId(group: String, key: String): Long {
        var hash = FNV_OFFSET
        for (b in (group + '\u0000' + key).toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toLong() and 0xff)
            hash *= FNV_PRIME
        }
        return (hash and Long.MAX_VALUE).takeIf { it != 0L } ?: 1L
    }

    private const val FNV_OFFSET = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
    private const val FNV_PRIME = 0x100000001b3L
}
