package com.dashhome.tv.core.sources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceLinksTest {

    @Test
    fun `adiciona http quando falta o esquema`() {
        assertEquals("http://servidor:8080/lista.m3u", SourceLinks.parse(" servidor:8080/lista.m3u ").toString())
    }

    @Test
    fun `reconhece link get php do Xtream`() {
        assertTrue(SourceLinks.isXtreamLink(SourceLinks.parse("http://s/get.php?username=u&password=p&type=m3u_plus")))
        assertFalse(SourceLinks.isXtreamLink(SourceLinks.parse("https://raw.githubusercontent.com/x/y/main/lista.m3u")))
        assertFalse(SourceLinks.isXtreamLink(SourceLinks.parse("http://s/get.php?username=u")))
    }

    @Test
    fun `link vazio ou invalido`() {
        assertThrows(IllegalArgumentException::class.java) { SourceLinks.parse("  ") }
        assertThrows(IllegalArgumentException::class.java) { SourceLinks.parse("ftp://s/lista.m3u") }
    }
}
