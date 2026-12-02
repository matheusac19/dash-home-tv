package com.dashhome.tv.core.sources.xtream

import com.squareup.moshi.JsonReader
import okio.BufferedSource

/**
 * Leitura em streaming das respostas da API Xtream (token a token, sem montar o JSON em memória).
 *
 * Os painéis Xtream são inconsistentes nos tipos: o mesmo campo vem como número em um servidor
 * e como string em outro (`"stream_id": 123` ou `"123"`), e respostas vazias podem vir como
 * `[]`, `{}` ou `null`. Os leitores abaixo aceitam todas essas formas.
 */
internal object XtreamParser {

    // ---------- Autenticação ----------

    fun parseAuth(source: BufferedSource): XtreamAuthResult {
        val reader = JsonReader.of(source).apply { isLenient = true }
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            return XtreamAuthResult.Failure("Resposta inesperada do servidor.")
        }
        var auth: Int? = null
        var status: String? = null
        var expires: Long? = null
        var maxConnections: Int? = null
        var formats: List<String> = emptyList()
        var sawUserInfo = false

        reader.beginObject()
        while (reader.hasNext()) {
            if (reader.nextName() != "user_info" || reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            sawUserInfo = true
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "auth" -> auth = reader.readIntOrNull()
                    "status" -> status = reader.readStringOrNull()
                    "exp_date" -> expires = reader.readLongOrNull()
                    "max_connections" -> maxConnections = reader.readIntOrNull()
                    "allowed_output_formats" -> formats = reader.readStringList()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }
        reader.endObject()

        return when {
            !sawUserInfo || auth == 0 -> XtreamAuthResult.InvalidCredentials
            status != null && !status.equals("Active", ignoreCase = true) -> XtreamAuthResult.Inactive(status)
            else -> XtreamAuthResult.Success(
                XtreamAccountInfo(
                    status = status ?: "Active",
                    expiresAtEpochSeconds = expires?.takeIf { it > 0 },
                    maxConnections = maxConnections,
                    allowedOutputFormats = formats.map { it.lowercase() },
                ),
            )
        }
    }

    // ---------- Categorias ----------

    fun parseCategories(source: BufferedSource): List<XtreamCategory> {
        val reader = JsonReader.of(source).apply { isLenient = true }
        if (reader.peek() != JsonReader.Token.BEGIN_ARRAY) {
            reader.skipValue()
            return emptyList()
        }
        val result = ArrayList<XtreamCategory>()
        reader.beginArray()
        while (reader.hasNext()) {
            readCategory(reader)?.let(result::add)
        }
        reader.endArray()
        return result
    }

    private fun readCategory(reader: JsonReader): XtreamCategory? {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var id: String? = null
        var name: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "category_id" -> id = reader.readStringOrNull()
                "category_name" -> name = reader.readStringOrNull()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (id.isNullOrBlank()) return null
        return XtreamCategory(id = id, name = name?.trim().orEmpty().ifEmpty { "Sem nome" })
    }

    // ---------- Canais ao vivo (lista grande: streaming) ----------

    /**
     * Sequência preguiçosa de canais: cada item é lido do fluxo só quando consumido.
     * Itens sem `stream_id` válido são ignorados.
     */
    fun liveStreams(source: BufferedSource): Sequence<XtreamLiveStream> = sequence {
        val reader = JsonReader.of(source).apply { isLenient = true }
        if (reader.peek() != JsonReader.Token.BEGIN_ARRAY) {
            reader.skipValue()
            return@sequence
        }
        reader.beginArray()
        while (reader.hasNext()) {
            readLiveStream(reader)?.let { yield(it) }
        }
        reader.endArray()
    }

    private fun readLiveStream(reader: JsonReader): XtreamLiveStream? {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var streamId: Long? = null
        var name: String? = null
        var categoryId: String? = null
        var categoryIds: List<String> = emptyList()
        var icon: String? = null
        var epg: String? = null
        var number: Int? = null
        var archive: Int? = null

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "stream_id" -> streamId = reader.readLongOrNull()
                "name" -> name = reader.readStringOrNull()
                "category_id" -> categoryId = reader.readStringOrNull()
                "category_ids" -> categoryIds = reader.readStringList()
                "stream_icon" -> icon = reader.readStringOrNull()
                "epg_channel_id" -> epg = reader.readStringOrNull()
                "num" -> number = reader.readIntOrNull()
                "tv_archive" -> archive = reader.readIntOrNull()
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        val id = streamId?.takeIf { it > 0 } ?: return null
        return XtreamLiveStream(
            streamId = id,
            name = name?.trim().orEmpty().ifEmpty { "Canal $id" },
            categoryId = categoryId?.takeIf { it.isNotBlank() } ?: categoryIds.firstOrNull(),
            iconUrl = icon?.trim()?.takeIf { it.startsWith("http") },
            epgChannelId = epg?.trim()?.takeIf { it.isNotEmpty() },
            number = number,
            hasArchive = (archive ?: 0) > 0,
        )
    }

    // ---------- Leitores tolerantes a tipo ----------

    private fun JsonReader.readStringOrNull(): String? = when (peek()) {
        JsonReader.Token.NULL -> {
            nextNull<Any>()
            null
        }
        JsonReader.Token.STRING, JsonReader.Token.NUMBER -> nextString()
        JsonReader.Token.BOOLEAN -> nextBoolean().toString()
        else -> {
            skipValue()
            null
        }
    }

    private fun JsonReader.readLongOrNull(): Long? {
        val raw = readStringOrNull()?.trim() ?: return null
        return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
    }

    private fun JsonReader.readIntOrNull(): Int? = readLongOrNull()?.toInt()

    /** Lê um array de escalares como strings; aceita também um escalar solto. */
    private fun JsonReader.readStringList(): List<String> {
        if (peek() != JsonReader.Token.BEGIN_ARRAY) return listOfNotNull(readStringOrNull())
        val list = ArrayList<String>()
        beginArray()
        while (hasNext()) readStringOrNull()?.let(list::add)
        endArray()
        return list
    }
}
