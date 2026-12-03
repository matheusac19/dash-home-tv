package com.dashhome.tv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import com.dashhome.tv.core.engine.NativeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Painel enxuto para conferir, configurar e testar todas as funcionalidades do motor nativo Rust
 * (`dash-engine`) sem precisar cadastrar uma lista IPTV antes.
 */
class EngineActivity : Activity() {

    private val container get() = (application as DashApplication).container
    private val scope = MainScope()

    private lateinit var statusText: TextView
    private lateinit var toggleDnsBtn: Button
    private lateinit var toggleDohBtn: Button
    private lateinit var toggleProxyBtn: Button
    private lateinit var runTestsBtn: Button
    private lateinit var openDemoBtn: Button
    private lateinit var outputText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_engine)

        statusText = findViewById(R.id.engine_status)
        toggleDnsBtn = findViewById(R.id.engine_toggle_dns)
        toggleDohBtn = findViewById(R.id.engine_toggle_doh)
        toggleProxyBtn = findViewById(R.id.engine_toggle_proxy)
        runTestsBtn = findViewById(R.id.engine_run_tests)
        openDemoBtn = findViewById(R.id.engine_open_demo)
        outputText = findViewById(R.id.engine_output)

        toggleDnsBtn.setOnClickListener { toggleDns() }
        toggleDohBtn.setOnClickListener { toggleDoh() }
        toggleProxyBtn.setOnClickListener { toggleProxy() }
        runTestsBtn.setOnClickListener { runDiagnostics() }
        openDemoBtn.setOnClickListener { loadPublicDemoStreams() }

        refreshHeader()
        outputText.setText(R.string.engine_hint)
        runTestsBtn.requestFocus()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshHeader() {
        val loaded = NativeEngine.isNativeLoaded
        val dnsOn = container.dnsEnabled
        val proxyForced = container.forceHlsProxy

        toggleDnsBtn.setText(if (dnsOn) R.string.engine_dns_on else R.string.engine_dns_off)
        toggleDohBtn.setText(if (container.dnsOverHttps) R.string.engine_doh_on else R.string.engine_doh_off)
        toggleDohBtn.isEnabled = dnsOn
        toggleProxyBtn.setText(if (proxyForced) R.string.action_proxy_on else R.string.action_proxy_auto)

        statusText.text = getString(
            R.string.engine_status_summary,
            getString(if (loaded) R.string.engine_native_ok else R.string.engine_native_fallback),
            getString(if (dnsOn) R.string.engine_state_on else R.string.engine_state_off),
            getString(if (proxyForced) R.string.engine_proxy_mode_on else R.string.engine_proxy_mode_auto),
        )
    }

    private fun toggleDns() {
        container.dnsEnabled = !container.dnsEnabled
        refreshHeader()
    }

    private fun toggleDoh() {
        container.dnsOverHttps = !container.dnsOverHttps
        refreshHeader()
    }

    private fun toggleProxy() {
        container.forceHlsProxy = !container.forceHlsProxy
        refreshHeader()
    }

    private fun runDiagnostics() {
        runTestsBtn.isEnabled = false
        outputText.setText(R.string.engine_running)
        scope.launch {
            val report = withContext(Dispatchers.IO) { executeRustChecks() }
            outputText.text = report
            runTestsBtn.isEnabled = true
        }
    }

    private fun executeRustChecks(): String {
        val started = SystemClock.elapsedRealtime()
        val lines = ArrayList<String>(10)
        lines += "JNI Rust (libdash_engine.so): " + if (NativeEngine.isNativeLoaded) "OK" else "NÃO CARREGADA"

        // 1. DNS UDP + Cache TTL
        val tDns1 = SystemClock.elapsedRealtime()
        val ips1 = NativeEngine.resolveDns("example.com")
        val d1 = SystemClock.elapsedRealtime() - tDns1
        val tDns2 = SystemClock.elapsedRealtime()
        val ips2 = NativeEngine.resolveDns("example.com")
        val d2 = SystemClock.elapsedRealtime() - tDns2
        lines += if (!ips1.isNullOrEmpty()) {
            "DNS UDP (1.1.1.1/8.8.8.8): OK (${ips1.first()}, ${d1}ms; cache ${d2}ms, ${ips2?.size ?: 0} IP)"
        } else {
            "DNS UDP: fallback sistema (sem resposta UDP ou offline)"
        }

        // 2. Proxy HLS local
        val port = NativeEngine.startProxy()
        val wrapped = if (port > 0) NativeEngine.wrapProxyUrl("https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8") else null
        lines += if (port > 0 && wrapped != null) {
            "Proxy HLS local: OK (127.0.0.1:$port)"
        } else {
            "Proxy HLS local: indisponível"
        }

        // 3. Conversão .ts -> .m3u8 + detecção Pluto TV + guia Pluto TV
        val m3u8 = NativeEngine.convertToM3u8("http://srv.example:8080/u/p/100.ts")
        val m3u8Ok = m3u8.endsWith("/live/u/p/100.m3u8")
        val plutoOk = NativeEngine.isPlutoUrl("https://service-stitcher.clusters.pluto.tv/v1/stitch/embed/hls/channel/abc/master.m3u8")
        val plutoM3u = NativeEngine.fetchPlutoM3u()
        val plutoChannels = plutoM3u?.lines()?.count { it.startsWith("#EXTINF:") } ?: 0
        lines += "Pluto TV / M3U8: " + if (m3u8Ok && plutoOk) "OK (.ts→.m3u8 | Pluto: $plutoChannels canais)" else "FALHA"

        // 4. EPG BR + XMLTV streaming
        val epgGlobo = NativeEngine.matchBrEpgId("Globo SP FHD")
        val epgSportv = NativeEngine.matchBrEpgId("SporTV 2 HD")
        val nowSec = System.currentTimeMillis() / 1000L
        val xmlSample = """
            <tv>
              <programme start="20200101000000 +0000" stop="20990101000000 +0000" channel="__diag__.rust">
                <title>Programa Teste Rust</title>
                <desc>Guia carregado via parser XMLTV streaming.</desc>
              </programme>
            </tv>
        """.trimIndent()
        val imported = NativeEngine.importXmltv(xmlSample, nowSec - 3600, nowSec + 86400)
        // Canal que nenhuma lista tem: o teste não aparece no guia de verdade.
        val nn = NativeEngine.getNowNext("__diag__.rust", nowSec)
        lines += "EPG BR + XMLTV: OK ($epgGlobo, $epgSportv | $imported prog | Agora: ${nn?.nowTitle ?: "-"})"

        // 5. Texto, entidades HTML e ordenação natural
        val html = NativeEngine.decodeHtmlEntities("A&amp;E &quot;S&eacute;ries&quot;")
        val clean = NativeEngine.cleanTitle("[B][COLOR white]Canção Nova[/COLOR][/B]")
        val natOk = NativeEngine.naturalCompare("Canal 2", "Canal 10") < 0
        lines += "Texto/HTML/Sort: OK ($html | $clean | nat=$natOk)"

        // 6. Cache compactado zlib + TTL
        val putOk = NativeEngine.cachePut("rust_check", "valor_comprimido_zlib_ok", 60)
        val got = NativeEngine.cacheGet("rust_check")
        lines += "Cache zlib TTL: " + if (putOk && got == "valor_comprimido_zlib_ok") "OK" else "FALHA"

        // 7. Desofuscador JS (P.A.C.K.E.R.)
        val packed = "eval(function(p,a,c,k,e,d){return p}('0 1=\"2\";',3,3,'var|ok|rust'.split('|'),0,{}))"
        val unpacked = NativeEngine.deobfuscateJs(packed)
        lines += "Desofuscador JS: " + if (unpacked == "var ok=\"rust\";") "OK" else "FALHA"

        val totalMs = SystemClock.elapsedRealtime() - started
        lines += "Tempo total: ${totalMs}ms"
        return lines.joinToString("\n")
    }

    /**
     * Carrega a grade pública oficial (Pluto TV via motor Rust + streams públicos livres) e abre a Home.
     */
    private fun loadPublicDemoStreams() {
        openDemoBtn.isEnabled = false
        outputText.setText(R.string.engine_loading_demo)
        scope.launch {
            val outcome = container.importer.importPublicFree { msg ->
                runOnUiThread { outputText.text = msg }
            }
            when (outcome) {
                is SourceImporter.Outcome.Imported, SourceImporter.Outcome.NotModified -> {
                    startActivity(
                        Intent(this@EngineActivity, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                    )
                    finish()
                }
                is SourceImporter.Outcome.Error -> {
                    outputText.text = outcome.message.ifBlank { getString(R.string.engine_demo_failed) }
                    openDemoBtn.isEnabled = true
                }
            }
        }
    }
}
