package com.dashhome.tv.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogoLoaderTest {

    @Test
    fun `logo grande e lido reduzido, sem ficar menor que o destino`() {
        // 2000x1000 para caber em 160x90: 8 deixa 250x125 (ainda >= destino); 16 deixaria 125x62.
        assertEquals(8, LogoLoader.sampleSizeFor(2000, 1000, 160, 90))
    }

    @Test
    fun `logo pequeno e lido inteiro`() {
        assertEquals(1, LogoLoader.sampleSizeFor(100, 50, 160, 90))
        assertEquals(1, LogoLoader.sampleSizeFor(300, 100, 160, 90)) // altura já perto do destino
    }

    @Test
    fun `tamanho final cabe no destino e mantem a proporcao`() {
        assertEquals(160 to 80, LogoLoader.fitInside(250, 125, 160, 90))
        assertEquals(90 to 90, LogoLoader.fitInside(512, 512, 160, 90))
    }

    @Test
    fun `nunca amplia`() {
        assertEquals(64 to 32, LogoLoader.fitInside(64, 32, 160, 90))
    }

    @Test
    fun `lista de falhas tem teto e esquece a mais antiga`() {
        val set = LogoLoader.BoundedSet(3)
        listOf("a", "b", "c", "d").forEach(set::add)
        assertEquals(3, set.size())
        assertFalse(set.contains("a"))
        assertTrue(set.contains("d"))
    }
}
