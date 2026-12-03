# Motor Nativo em Rust (`dash-engine`)

Conversão otimizada das funcionalidades técnicas do repositório `skyrisk/brazucaplay` para uma biblioteca nativa em Rust (`native/dash-engine`), integrada ao DashHomeTV via módulo isolado `:core:engine` (JNI) sem alterar nenhum fluxo existente.

> **Player neutro:** apenas os recursos técnicos (rede, proxy HLS, EPG, normalização, cache e desofuscadores) foram convertidos. Nenhum link, lista, conta ou scraper de terceiros foi incluído.

## 1. Módulos Rust (`native/dash-engine/src/`)

| Módulo | Origem no BrazucaPlay | Melhorias na versão Rust |
|---|---|---|
| `dns.rs` | `DNSOverride` (`codec.py`) | UDP RFC 1035 direto (`1.1.1.1`, `8.8.8.8`, `9.9.9.9`), suporte a ponteiros `0xC0` e CNAME, TTL `[60s, 7200s]`, teto de 512 entradas, bypass imediato para IPs e hosts locais (`localhost`, `.local`). |
| `hls_proxy.rs` | `ProxyHandler` / `Server` (`codec.py`) | Escuta em `127.0.0.1:0` (porta livre do SO), teto de 16 conexões concorrentes, ring-buffer limitado (~1 MB máx.) para TV Box de 1 GB, rewrite de `.m3u8` + `#EXT-X-KEY` / `#EXT-X-MAP`, retry com rotação de `User-Agent`, sem log de URL/headers. |
| `http_client.rs` | `requests` + `urllib3` | Cliente HTTP/1.1 + HTTPS (`rustls` + `webpki-roots`, sem OpenSSL nem `tokio`) integrado ao `DnsResolver` customizado, streaming, chunked e redirects. |
| `stream_utils.rs` | `convert_to_m3u8`, `rewrite_m3u8_urls`, `get_headers` | Parsing de cabeçalhos `url|K=V`, resolução RFC 3986, conversão `.ts` → `/live/...m3u8` preservando headers. |
| `pluto.rs` | `criar_sessao_pluto`, `formatar_device_id` | Resolução de sessão JWT na API pública do Pluto TV (`boot.pluto.tv/v4/start`) para links Pluto presentes em listas M3U do usuário. |
| `epg.rs` | `EPGManager`, `getID_EPG` | Matching de 85+ canais BR sem regex (O(n)), armazenamento leve em memória com consultas "Agora/Próximo" e intervalo, truncamento sem cortar palavras, parser XMLTV em streaming com janela temporal. |
| `text.rs` | `remover_acentos`, `search_clean`, `limpar_titulo`, `editar_txt`, `natural_sort` | Remoção de acentos PT-BR/Latin, limpeza de tags Kodi, decodificação de entidades HTML nomeadas e numéricas (`&#NNN;` / `&#xHHH;`) e ordenação natural. |
| `cache.rs` | `CacheDatabase` | Cache compactado com `zlib` (pure Rust via `flate2`/`miniz_oxide`, sem SQLite C), TTL, teto de 2 MB e limpeza de expirados. |
| `js_deobf.rs` | `jsunpack.py`, `jsunhunt.py`, `StringCharCode` | Desofuscadores P.A.C.K.E.R. (bases 2–95), H.U.N.T.E.R. e `String.fromCharCode` sem regex. |
| `jni_bridge.rs` | — | Ponte JNI segura (`--features jni`) para `com.dashhome.tv.core.engine.NativeEngine`, sem panics atravessando FFI e sem logs sensíveis. |

## 2. Integração não intrusiva no app

- **DNS (`EngineDns`)**: plugado no `OkHttpClient` do `AppContainer`, ativo por padrão, com fallback silencioso para `Dns.SYSTEM`.
- **Reprodução (`PlayerManager` + `StreamEnhancer`)**:
  - Por padrão (`Proxy HLS: Auto`), o app toca as fontes **direto como antes** (zero impacto no 1º frame e nos testes).
  - Se todas as fontes diretas de um canal falharem, o player aciona automaticamente os fallbacks do motor Rust (variante `.m3u8` e/ou Proxy HLS local resiliente).
  - Na fileira de ações da Home, o cartão **Proxy HLS: Auto / Ligado** permite forçar o proxy sempre ativo quando necessário.
  - Canais Pluto TV presentes na lista M3U têm a sessão JWT resolvida em background (`Dispatchers.IO`).
- **Importação M3U (`LiveRepository`)**:
  - Decodifica entidades HTML no nome do canal (fast-path quando não há `&`).
  - Quando `tvg-id` vem vazio, infere automaticamente o ID de EPG brasileiro (`matchBrEpgId`).
- **Memória (`onTrimMemory` / `release`)**: `NativeEngine.trimMemory()` limpa caches de DNS, zlib e ring-buffer do proxy; `NativeEngine.stopProxy()` encerra a thread do proxy ao fechar o app.
- **Testes JVM / Robolectric**: se `libdash_engine.so` não estiver carregada (testes unitários na JVM), `NativeEngine` opera em fallback seguro sem quebrar nenhum teste existente.

## 3. Build e Testes

- **Localmente (Rust):**
  ```bash
  cargo test --manifest-path native/dash-engine/Cargo.toml --all-features
  ```
- **Android JNI (CI `.github/workflows/build.yml`):**
  Compilado automaticamente com o toolchain LLVM do Android NDK (API 24, `opt-level = "z"`, LTO, `strip`) via `ci/build_rust_android.sh` para `arm64-v8a`, `armeabi-v7a` e `x86_64`.
