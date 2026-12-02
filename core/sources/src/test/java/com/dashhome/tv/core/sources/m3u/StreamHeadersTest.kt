package com.dashhome.tv.core.sources.m3u

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamHeadersTest {

    @Test
    fun `le pares com percent-decode`() {
        val h = StreamHeaders.parse("User-Agent=Mozilla%2F5.0%20(X11)&Referer=http%3A%2F%2Fsite.exemplo%2F")
        assertEquals("Mozilla/5.0 (X11)", h["User-Agent"])
        assertEquals("http://site.exemplo/", h["Referer"])
    }

    @Test
    fun `valor com igual e com mais fica intacto`() {
        val h = StreamHeaders.parse("Cookie=sessao=abc+def==")
        assertEquals("sessao=abc+def==", h["Cookie"])
    }

    @Test
    fun `nomes sao normalizados e os desconhecidos descartados`() {
        val h = StreamHeaders.parse("user-agent=A&Referrer=B&Host=evil&X-Custom=1&Content-Length=9")
        assertEquals(mapOf("User-Agent" to "A", "Referer" to "B"), h)
    }

    @Test
    fun `pares malformados e valores invalidos sao ignorados`() {
        assertTrue(StreamHeaders.parse("semigual&=vazio&User-Agent=").isEmpty())
        // %0D%0A = quebra de linha: injeção de cabeçalho.
        assertTrue(StreamHeaders.parse("User-Agent=a%0D%0AX-Evil:1").isEmpty())
    }

    @Test
    fun `ida e volta pelo formato guardado`() {
        val original = mapOf("User-Agent" to "Teste & Cia/1.0", "Cookie" to "a=b; c=d", "Referer" to "http://r/?x=1&y=2")
        val stored = StreamHeaders.encode(original)!!
        assertEquals(original, StreamHeaders.decodeStored(stored))
    }

    @Test
    fun `sem cabecalhos vira null`() {
        assertNull(StreamHeaders.encode(emptyMap()))
        assertTrue(StreamHeaders.decodeStored(null).isEmpty())
    }

    @Test
    fun `cabecalho unico de diretiva`() {
        assertEquals(mapOf("User-Agent" to "VLC"), StreamHeaders.single("user-agent", " VLC "))
        assertTrue(StreamHeaders.single("host", "x").isEmpty())
    }
}
