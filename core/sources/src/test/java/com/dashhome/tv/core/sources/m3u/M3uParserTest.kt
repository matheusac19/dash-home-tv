package com.dashhome.tv.core.sources.m3u

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class M3uParserTest {

    private fun parse(text: String): Pair<List<M3uEntry>, M3uHeader> {
        val parser = M3uParser(Buffer().writeUtf8(text))
        val entries = parser.entries().toList()
        return entries to parser.header
    }

    @Test
    fun `le atributos, nome e cabecalho de EPG`() {
        val (entries, header) = parse(
            "#EXTM3U url-tvg=\"http://epg.exemplo/guia.xml,http://outro/guia.xml\"\n" +
                "#EXTINF:-1 tvg-id=\"canal.br\" tvg-name=\"Canal\" tvg-logo=\"http://img/l.png\" " +
                "tvg-chno=\"7\" group-title=\"Abertos\",Canal Um HD\n" +
                "http://servidor/live/1.ts\n",
        )
        assertEquals("http://epg.exemplo/guia.xml", header.epgUrl)
        val e = entries.single()
        assertEquals("Canal Um HD", e.name)
        assertEquals("http://servidor/live/1.ts", e.url)
        assertEquals("Abertos", e.group)
        assertEquals("canal.br", e.tvgId)
        assertEquals("http://img/l.png", e.logo)
        assertEquals(7, e.number)
        assertEquals(M3uEntry.Kind.LIVE, e.kind)
    }

    @Test
    fun `virgula dentro de atributo nao corta o nome`() {
        val (entries, _) = parse(
            "#EXTM3U\n#EXTINF:-1 group-title=\"Filmes, Séries\",Nome, com vírgula\nhttp://s/a.m3u8\n",
        )
        assertEquals("Filmes, Séries", entries.single().group)
        assertEquals("Nome, com vírgula", entries.single().name)
    }

    @Test
    fun `BOM, CRLF, diretivas e EXTGRP`() {
        val (entries, _) = parse(
            "\uFEFF#EXTM3U\r\n" +
                "#EXTINF:-1,Sem Grupo\r\n" +
                "#EXTGRP:Esportes\r\n" +
                "#EXTVLCOPT:http-user-agent=Teste\r\n" +
                "#KODIPROP:inputstream=inputstream.adaptive\r\n" +
                "\r\n" +
                "http://s/esporte.m3u8\r\n",
        )
        val e = entries.single()
        assertEquals("Sem Grupo", e.name)
        assertEquals("Esportes", e.group)
        assertEquals("http://s/esporte.m3u8", e.url)
    }

    @Test
    fun `lista sem EXTM3U e EXTINF sem URL`() {
        val (entries, header) = parse(
            "#EXTINF:-1,Perdido\n#EXTINF:-1,Certo\nhttp://s/1\n",
        )
        assertNull(header.epgUrl)
        assertEquals(listOf("Certo"), entries.map { it.name })
    }

    @Test
    fun `cabecalhos estilo Kodi saem da URL e viram cabecalhos do canal`() {
        val (entries, _) = parse("#EXTINF:-1,A\nhttp://s/a.m3u8|User-Agent=X&Referer=http://r/\n")
        val e = entries.single()
        assertEquals("http://s/a.m3u8", e.url)
        assertEquals(mapOf("User-Agent" to "X", "Referer" to "http://r/"), e.headers)
    }

    @Test
    fun `EXTVLCOPT e KODIPROP geram os mesmos cabecalhos`() {
        val (entries, _) = parse(
            "#EXTM3U\n" +
                "#EXTINF:-1,Vlc\n" +
                "#EXTVLCOPT:http-user-agent=Agente\n" +
                "#EXTVLCOPT:http-referrer=http://ref/\n" +
                "http://s/vlc.m3u8\n" +
                "#KODIPROP:inputstream.adaptive.stream_headers=User-Agent=Kodi&Origin=http://o\n" +
                "#KODIPROP:inputstream.adaptive.license_key=segredo\n" +
                "#EXTINF:-1,Kodi\n" +
                "http://s/kodi.m3u8\n",
        )
        assertEquals(mapOf("User-Agent" to "Agente", "Referer" to "http://ref/"), entries[0].headers)
        assertEquals(mapOf("User-Agent" to "Kodi", "Origin" to "http://o"), entries[1].headers)
    }

    @Test
    fun `cabecalhos da URL valem mais e nao vazam para a proxima entrada`() {
        val (entries, _) = parse(
            "#EXTINF:-1,A\n#EXTVLCOPT:http-user-agent=Diretiva\nhttp://s/a|User-Agent=Url\n" +
                "#EXTINF:-1,B\nhttp://s/b\n",
        )
        assertEquals(mapOf("User-Agent" to "Url"), entries[0].headers)
        assertEquals(emptyMap<String, String>(), entries[1].headers)
    }

    @Test
    fun `sem nome usa o ultimo segmento da URL`() {
        val (entries, _) = parse("http://s/pasta/canal.m3u8?token=1\n")
        assertEquals("canal.m3u8", entries.single().name)
    }

    @Test
    fun `classifica ao vivo, VOD e nao suportado`() {
        assertEquals(M3uEntry.Kind.LIVE, M3uParser.kindOf("http://s:80/user/pass/123"))
        assertEquals(M3uEntry.Kind.LIVE, M3uParser.kindOf("https://s/live/u/p/1.ts"))
        assertEquals(M3uEntry.Kind.LIVE, M3uParser.kindOf("http://s/hls/index.m3u8?x=1.mp4"))
        assertEquals(M3uEntry.Kind.VOD, M3uParser.kindOf("http://s/movie/u/p/99.mkv"))
        assertEquals(M3uEntry.Kind.VOD, M3uParser.kindOf("http://s/series/u/p/5.ts"))
        assertEquals(M3uEntry.Kind.VOD, M3uParser.kindOf("http://s/filmes/f.MP4"))
        assertEquals(M3uEntry.Kind.UNSUPPORTED, M3uParser.kindOf("rtmp://s/live/1"))
        assertEquals(M3uEntry.Kind.UNSUPPORTED, M3uParser.kindOf("udp://@239.0.0.1:1234"))
    }

    @Test
    fun `lista grande e lida em streaming`() {
        val sb = StringBuilder("#EXTM3U\n")
        repeat(20_000) { sb.append("#EXTINF:-1 group-title=\"G\",C$it\nhttp://s/$it.ts\n") }
        val parser = M3uParser(Buffer().writeUtf8(sb.toString()))
        assertEquals(20_000, parser.entries().count())
    }
}
