package com.dashhome.tv.core.sources.xtream

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XtreamParserTest {

    private fun src(json: String) = Buffer().writeUtf8(json)

    @Test
    fun `auth ativo com tipos em string`() {
        val result = XtreamParser.parseAuth(
            src(
                """{"user_info":{"auth":1,"status":"Active","exp_date":"1798761600",
                "max_connections":"2","allowed_output_formats":["m3u8","ts","rtmp"]},
                "server_info":{"url":"x","port":"8080"}}""",
            ),
        )
        assertTrue(result is XtreamAuthResult.Success)
        val info = (result as XtreamAuthResult.Success).info
        assertEquals(1798761600L, info.expiresAtEpochSeconds)
        assertEquals(2, info.maxConnections)
        assertEquals(listOf("m3u8", "ts", "rtmp"), info.allowedOutputFormats)
    }

    @Test
    fun `auth zero e credencial invalida`() {
        assertEquals(
            XtreamAuthResult.InvalidCredentials,
            XtreamParser.parseAuth(src("""{"user_info":{"auth":0}}""")),
        )
        assertEquals(
            XtreamAuthResult.InvalidCredentials,
            XtreamParser.parseAuth(src("""{"server_info":{}}""")),
        )
    }

    @Test
    fun `conta expirada vira inativa`() {
        assertEquals(
            XtreamAuthResult.Inactive("Expired"),
            XtreamParser.parseAuth(src("""{"user_info":{"auth":"1","status":"Expired","exp_date":null}}""")),
        )
    }

    @Test
    fun `categorias aceitam id numerico e ignoram itens sem id`() {
        val cats = XtreamParser.parseCategories(
            src(
                """[{"category_id":"1","category_name":" Esportes ","parent_id":0},
                {"category_id":2,"category_name":"Notícias"},
                {"category_name":"sem id"},
                "lixo"]""",
            ),
        )
        assertEquals(listOf(XtreamCategory("1", "Esportes"), XtreamCategory("2", "Notícias")), cats)
    }

    @Test
    fun `resposta vazia em forma de objeto ou null vira lista vazia`() {
        assertTrue(XtreamParser.parseCategories(src("{}")).isEmpty())
        assertTrue(XtreamParser.parseCategories(src("null")).isEmpty())
        assertTrue(XtreamParser.liveStreams(src("{}")).toList().isEmpty())
    }

    @Test
    fun `canais toleram tipos mistos e campos extras`() {
        val list = XtreamParser.liveStreams(
            src(
                """[
                {"num":1,"name":"Canal A FHD","stream_type":"live","stream_id":101,
                 "stream_icon":"http://img/a.png","epg_channel_id":"a.br","category_id":"5",
                 "tv_archive":1,"extra":{"x":[1,2]}},
                {"num":"2","name":"Canal B","stream_id":"102","stream_icon":"","epg_channel_id":null,
                 "category_id":null,"category_ids":[7,8],"tv_archive":"0"},
                {"name":"Sem id"},
                {"stream_id":0,"name":"Id zero"},
                {"stream_id":"103.0","name":""}
                ]""",
            ),
        ).toList()

        assertEquals(listOf(101L, 102L, 103L), list.map { it.streamId })

        val a = list[0]
        assertEquals("Canal A FHD", a.name)
        assertEquals("5", a.categoryId)
        assertEquals("http://img/a.png", a.iconUrl)
        assertEquals("a.br", a.epgChannelId)
        assertEquals(1, a.number)
        assertTrue(a.hasArchive)

        val b = list[1]
        assertEquals("7", b.categoryId) // cai para o primeiro de category_ids
        assertNull(b.iconUrl)
        assertNull(b.epgChannelId)
        assertEquals(2, b.number)
        assertFalse(b.hasArchive)

        assertEquals("Canal 103", list[2].name) // nome vazio ganha um padrão
    }

    @Test
    fun `canais sao lidos sob demanda`() {
        val seq = XtreamParser.liveStreams(src("""[{"stream_id":1,"name":"a"},{"stream_id":2,"name":"b"}]"""))
        assertEquals(1L, seq.first().streamId)
    }
}
