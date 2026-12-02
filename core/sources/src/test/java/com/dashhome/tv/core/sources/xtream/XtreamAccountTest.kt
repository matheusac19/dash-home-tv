package com.dashhome.tv.core.sources.xtream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class XtreamAccountTest {

    @Test
    fun `servidor sem esquema ganha http e perde caminho`() {
        val acc = XtreamAccount.fromInput("srv.example:8080/qualquer/coisa", "joao", "s3nha")
        assertEquals("http://srv.example:8080", acc.serverUrl)
    }

    @Test
    fun `porta padrao e omitida`() {
        assertEquals("https://srv.example", XtreamAccount.fromInput("https://srv.example:443/", "u", "p").serverUrl)
        assertEquals("http://srv.example", XtreamAccount.fromInput("http://srv.example:80", "u", "p").serverUrl)
    }

    @Test
    fun `extrai usuario e senha de link m3u colado`() {
        val acc = XtreamAccount.fromInput(
            "http://srv.example:8080/get.php?username=joao&password=s3nha&type=m3u_plus&output=ts",
            "",
            "",
        )
        assertEquals("http://srv.example:8080", acc.serverUrl)
        assertEquals("joao", acc.username)
        assertEquals("s3nha", acc.password)
    }

    @Test
    fun `campos digitados tem prioridade sobre o link`() {
        val acc = XtreamAccount.fromInput("http://srv.example/get.php?username=a&password=b", "c", "d")
        assertEquals("c", acc.username)
        assertEquals("d", acc.password)
    }

    @Test
    fun `campos obrigatorios`() {
        assertThrows(IllegalArgumentException::class.java) { XtreamAccount.fromInput("", "u", "p") }
        assertThrows(IllegalArgumentException::class.java) { XtreamAccount.fromInput("srv.example", "", "p") }
        assertThrows(IllegalArgumentException::class.java) { XtreamAccount.fromInput("srv.example", "u", "") }
    }

    @Test
    fun `urls de api e de canal`() {
        val acc = XtreamAccount.fromInput("http://srv.example:8080", "jo ão", "s3 nha")
        assertEquals(
            "http://srv.example:8080/player_api.php?username=jo%20%C3%A3o&password=s3%20nha&action=get_live_streams",
            acc.apiUrl("get_live_streams").toString(),
        )
        assertEquals(
            "http://srv.example:8080/live/jo%20%C3%A3o/s3%20nha/101.ts",
            acc.liveStreamUrl(101, "ts"),
        )
        // "/" na senha não pode virar separador de caminho.
        val slash = XtreamAccount.fromInput("http://srv.example", "u", "a/b")
        assertEquals("http://srv.example/live/u/a%2Fb/7.m3u8", slash.liveStreamUrl(7, "m3u8"))
    }

    @Test
    fun `toString nao vaza credenciais`() {
        val text = XtreamAccount.fromInput("http://srv.example", "joao", "s3nha").toString()
        assertFalse(text.contains("joao"))
        assertFalse(text.contains("s3nha"))
    }

    @Test
    fun `restore rejeita dados incompletos`() {
        assertNull(XtreamAccount.restore("nao e url", "u", "p"))
        assertNull(XtreamAccount.restore("http://srv.example", "", "p"))
    }
}
