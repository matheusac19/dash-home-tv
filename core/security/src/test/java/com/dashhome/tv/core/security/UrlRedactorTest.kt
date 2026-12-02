package com.dashhome.tv.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class UrlRedactorTest {

    @Test
    fun `xtream live com prefixo esconde usuario e senha`() {
        assertEquals(
            "http://srv.example:8080/live/***/***/123.ts",
            UrlRedactor.redact("http://srv.example:8080/live/joao/s3nha/123.ts"),
        )
    }

    @Test
    fun `xtream live sem prefixo mantem so o ultimo segmento`() {
        assertEquals(
            "http://srv.example:8080/…/123",
            UrlRedactor.redact("http://srv.example:8080/joao/s3nha/123"),
        )
    }

    @Test
    fun `xtream timeshift preserva duracao e inicio`() {
        assertEquals(
            "http://srv.example/timeshift/***/***/60/2026-12-02:20-00/7.ts",
            UrlRedactor.redact("http://srv.example/timeshift/joao/s3nha/60/2026-12-02:20-00/7.ts"),
        )
    }

    @Test
    fun `api xtream esconde valores da query`() {
        assertEquals(
            "http://srv.example/player_api.php?username=***&password=***&action=***",
            UrlRedactor.redact(
                "http://srv.example/player_api.php?username=joao&password=s3nha&action=get_live_streams",
            ),
        )
    }

    @Test
    fun `userinfo e fragmento sao removidos`() {
        assertEquals(
            "https://cdn.example/a.m3u8",
            UrlRedactor.redact("https://joao:s3nha@cdn.example/a.m3u8#t=10"),
        )
    }

    @Test
    fun `host sem caminho fica intacto`() {
        assertEquals("https://cdn.example", UrlRedactor.redact("https://cdn.example"))
        assertEquals("https://cdn.example/", UrlRedactor.redact("https://cdn.example/"))
    }

    @Test
    fun `entradas invalidas nao vazam conteudo`() {
        assertEquals("<vazio>", UrlRedactor.redact(null))
        assertEquals("<vazio>", UrlRedactor.redact("  "))
        assertEquals("<url inválida>", UrlRedactor.redact("joao:s3nha"))
    }

    @Test
    fun `redige urls dentro de texto livre`() {
        val msg = "Falha ao abrir http://h.example/live/joao/s3nha/1.ts: 404 (retry http://h.example/joao/s3nha/1)"
        val out = UrlRedactor.redactIn(msg)
        assertFalse(out.contains("s3nha"))
        assertFalse(out.contains("joao"))
        assertEquals(
            "Falha ao abrir http://h.example/live/***/***/1.ts: 404 (retry http://h.example/…/1)",
            out,
        )
    }
}
