package com.dashhome.tv.core.sources.m3u

import com.dashhome.tv.core.sources.m3u.ChannelNames.QUALITY_4K
import com.dashhome.tv.core.sources.m3u.ChannelNames.QUALITY_FHD
import com.dashhome.tv.core.sources.m3u.ChannelNames.QUALITY_HD
import com.dashhome.tv.core.sources.m3u.ChannelNames.QUALITY_HEVC
import com.dashhome.tv.core.sources.m3u.ChannelNames.QUALITY_SD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelNamesTest {

    @Test
    fun `separa a qualidade do nome`() {
        assertEquals(ChannelNames.Parsed("ESPN", "ESPN", QUALITY_FHD), ChannelNames.parse("ESPN FHD"))
        assertEquals(QUALITY_HD, ChannelNames.parse("ESPN HD").quality)
        assertEquals(QUALITY_SD, ChannelNames.parse("ESPN SD").quality)
        assertEquals(QUALITY_HD, ChannelNames.parse("ESPN").quality)
        assertEquals(QUALITY_HEVC, ChannelNames.parse("ESPN FHD H265").quality)
        assertEquals(QUALITY_HEVC, ChannelNames.parse("ESPN [HEVC]").quality)
        assertEquals(QUALITY_4K, ChannelNames.parse("ESPN 4K").quality)
        assertEquals(QUALITY_FHD, ChannelNames.parse("ESPN Full HD").quality)
    }

    @Test
    fun `variantes do mesmo canal tem a mesma chave`() {
        val names = listOf("Globo SP FHD", "Globo SP HD", "GLOBO SP (SD)", "Globo SP HD²", "Globo SP - H.265", "Globo SP ALT")
        val keys = names.map { ChannelNames.parse(it).key }.toSet()
        assertEquals(setOf("GLOBO SP"), keys)
        assertEquals("Globo SP", ChannelNames.parse("Globo SP HD²").displayName)
    }

    @Test
    fun `nao mexe em nomes sem marca`() {
        assertEquals("SporTV 2", ChannelNames.parse("SporTV 2").displayName)
        assertEquals("TNTHD", ChannelNames.parse("TNTHD").displayName)
        assertEquals("HD", ChannelNames.parse("HD").displayName)
    }

    @Test
    fun `chave ignora acentos e pontuacao`() {
        assertEquals("CANCAO NOVA", ChannelNames.keyOf("Canção  Nova!"))
    }

    @Test
    fun `id estavel e positivo`() {
        val a = ChannelNames.stableId("Esportes", "ESPN")
        assertEquals(a, ChannelNames.stableId("Esportes", "ESPN"))
        assertNotEquals(a, ChannelNames.stableId("Outro grupo", "ESPN"))
        assertTrue(a > 0)
    }
}
