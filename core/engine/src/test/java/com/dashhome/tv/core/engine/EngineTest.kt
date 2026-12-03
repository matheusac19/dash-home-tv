package com.dashhome.tv.core.engine

import java.net.InetAddress
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineTest {

    @Test
    fun dnsFallsBackToSystemWhenNativeNotLoadedOrDisabled() {
        val fake = InetAddress.getByName("127.0.0.1")
        val fallback = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(fake)
        }
        val dns = EngineDns(fallback = fallback, enabled = true)
        assertEquals(listOf(fake), dns.lookup("example.com"))

        dns.enabled = false
        assertEquals(listOf(fake), dns.lookup("example.com"))
    }

    @Test
    fun fallbackConvertToM3u8HandlesTsAndPreservesHeaders() {
        assertEquals(
            "http://srv.example:8080/live/u/p/123.m3u8",
            NativeEngine.fallbackConvertToM3u8("http://srv.example:8080/u/p/123.ts"),
        )
        assertEquals(
            "http://srv.example:8080/live/u/p/123.m3u8|User-Agent=Test",
            NativeEngine.fallbackConvertToM3u8("http://srv.example:8080/u/p/123.ts|User-Agent=Test"),
        )
        assertEquals(
            "http://srv.example:8080/live/u/p/123.m3u8",
            NativeEngine.fallbackConvertToM3u8("http://srv.example:8080/live/u/p/123.m3u8"),
        )
    }

    @Test
    fun fallbackDecodeBasicEntitiesWorks() {
        assertEquals(
            "A&E \"Séries\" 'HD'",
            NativeEngine.fallbackDecodeBasicEntities("A&amp;E &quot;Séries&quot; &#039;HD&#039;"),
        )
    }

    @Test
    fun streamEnhancerAppendsPipeHeadersAndRedactsToString() {
        val url = StreamEnhancer.appendPipeHeaders(
            "http://10.0.2.2:8765/live.m3u8",
            linkedMapOf("User-Agent" to "DashTeste", "Referer" to "http://teste.local/"),
        )
        assertTrue(url.startsWith("http://10.0.2.2:8765/live.m3u8|"))
        assertTrue(url.contains("User-Agent=DashTeste"))
        assertTrue(url.contains("Referer=http%3A%2F%2Fteste.local%2F"))

        val candidate = StreamEnhancer.StreamCandidate(url, mapOf("Authorization" to "secret"))
        assertFalse(candidate.toString().contains("secret"))
        assertFalse(candidate.toString().contains("10.0.2.2"))
    }

    @Test
    fun fallbackCandidatesIncludeM3u8VariantForTsStream() {
        val list = StreamEnhancer.fallbackCandidates(
            "http://srv.example:8080/user/pass/999.ts",
            mapOf("User-Agent" to "Dash"),
        )
        assertTrue(list.any { it.url == "http://srv.example:8080/live/user/pass/999.m3u8" })
    }
}
