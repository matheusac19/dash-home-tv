package com.dashhome.tv.core.sources.xtream

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class XtreamClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: XtreamClient
    private lateinit var account: XtreamAccount

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        client = XtreamClient(OkHttpClient())
        account = XtreamAccount.fromInput(server.url("/").toString(), "joao", "s3nha")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `autentica e envia credenciais na query`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}"""))
        val result = client.authenticate(account)
        assertTrue(result is XtreamAuthResult.Success)
        val path = server.takeRequest().path!!
        assertTrue(path.startsWith("/player_api.php?"))
        assertTrue(path.contains("username=joao"))
        assertTrue(path.contains("password=s3nha"))
    }

    @Test
    fun `http 401 vira credencial invalida`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(XtreamAuthResult.InvalidCredentials, client.authenticate(account))
    }

    @Test
    fun `json quebrado vira falha com mensagem`() = runBlocking {
        server.enqueue(MockResponse().setBody("<html>erro</html>"))
        val result = client.authenticate(account)
        assertTrue(result is XtreamAuthResult.Failure)
    }

    @Test
    fun `canais chegam em lotes`() = runBlocking {
        val items = (1..1203).joinToString(",") { """{"stream_id":$it,"name":"C$it","category_id":"1"}""" }
        server.enqueue(MockResponse().setBody("[$items]"))

        val batchSizes = mutableListOf<Int>()
        val total = client.streamLiveStreams(account, batchSize = 500) { batchSizes += it.size }

        assertEquals(1203, total)
        assertEquals(listOf(500, 500, 203), batchSizes)
        assertTrue(server.takeRequest().path!!.contains("action=get_live_streams"))
    }

    @Test
    fun `erro http na lista vira XtreamException`() {
        server.enqueue(MockResponse().setResponseCode(500))
        assertThrows(XtreamException::class.java) {
            runBlocking { client.liveCategories(account) }
        }
    }
}
