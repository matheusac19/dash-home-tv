package com.dashhome.tv.core.sources.m3u

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class M3uClientTest {

    private lateinit var server: MockWebServer
    private val client = M3uClient(OkHttpClient())

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val link get() = server.url("/lista.m3u?username=joao&password=s3nha").toString()

    @Test
    fun `entrega so os canais ao vivo, em lotes`() = runBlocking {
        val sb = StringBuilder("#EXTM3U x-tvg-url=\"http://epg/g.xml\"\n")
        repeat(1203) { sb.append("#EXTINF:-1,C$it\nhttp://s/live/$it.ts\n") }
        sb.append("#EXTINF:-1,Filme\nhttp://s/movie/u/p/1.mp4\n")
        sb.append("#EXTINF:-1,Rtmp\nrtmp://s/x\n")
        server.enqueue(MockResponse().setBody(sb.toString()).setHeader("ETag", "\"v1\""))

        val sizes = mutableListOf<Int>()
        val result = client.stream(link, batchSize = 500) { sizes += it.size }

        assertEquals(listOf(500, 500, 203), sizes)
        result as M3uClient.Result.Done
        assertEquals(1203, result.live)
        assertEquals(1, result.vod)
        assertEquals(1, result.unsupported)
        assertEquals("http://epg/g.xml", result.epgUrl)
        assertEquals("\"v1\"", result.validators.etag)
    }

    @Test
    fun `envia validadores e entende 304`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(304))
        val result = client.stream(link, M3uClient.Validators("\"v1\"", "Tue, 01 Dec 2026 10:00:00 GMT")) {}
        assertEquals(M3uClient.Result.NotModified, result)
        val request = server.takeRequest()
        assertEquals("\"v1\"", request.getHeader("If-None-Match"))
        assertEquals("Tue, 01 Dec 2026 10:00:00 GMT", request.getHeader("If-Modified-Since"))
    }

    @Test
    fun `explica quando o link e de repositorio Kodi`() {
        server.enqueue(MockResponse().setBody("<?xml version=\"1.0\"?>\n<addons>\n<addon id=\"x\"/></addons>"))
        val e = assertThrows(M3uException::class.java) { runBlocking { client.stream(link) {} } }
        assertTrue(e.message!!.contains("repositório do Kodi"))
    }

    @Test
    fun `explica quando o link e zip ou pagina`() {
        server.enqueue(MockResponse().setBody(Buffer().writeUtf8("PK\u0003\u0004resto")))
        val zip = assertThrows(M3uException::class.java) { runBlocking { client.stream(link) {} } }
        assertTrue(zip.message!!.contains(".zip"))

        server.enqueue(MockResponse().setBody("<!DOCTYPE html><html>github</html>"))
        val page = assertThrows(M3uException::class.java) { runBlocking { client.stream(link) {} } }
        assertTrue(page.message!!.contains("Raw"))
    }

    @Test
    fun `erro HTTP nao expoe a URL`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val e = assertThrows(M3uException::class.java) { runBlocking { client.stream(link) {} } }
        assertTrue(e.message!!.contains("404"))
        assertFalse(e.message!!.contains("s3nha"))
    }

    @Test
    fun `falha de rede vira mensagem sem URL`() {
        val closed = MockWebServer().apply { start() }
        val url = closed.url("/x.m3u?password=s3nha").toString()
        closed.shutdown()
        val e = assertThrows(M3uException::class.java) { runBlocking { client.stream(url) {} } }
        assertFalse(e.message!!.contains("s3nha"))
    }
}
