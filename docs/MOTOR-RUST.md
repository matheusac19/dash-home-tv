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
| `pluto.rs` | `criar_sessao_pluto`, `formatar_device_id` | Resolução de sessão JWT na API pública do Pluto TV (`boot.pluto.tv/v4/start`) para links Pluto presentes em listas M3U do usuário; lista de canais públicos e grade oficial (`/v2/guide/timelines`) para o guia. |
| `epg.rs` | `EPGManager`, `getID_EPG` | Matching de 85+ canais BR sem regex (O(n)), armazenamento leve em memória com consultas "Agora/Próximo" e intervalo, truncamento sem cortar palavras, parser XMLTV em streaming por bytes (guia numa linha, Latin-1, `.gz` pelos bytes), filtro pelos canais da lista, teto de 80 mil programas e troca atômica do guia (veja [FASE3.md](FASE3.md)). |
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

## 4. Segurança

O que o motor faz para não virar porta de entrada para outros apps nem para listas maliciosas:

| Área | Proteção |
|---|---|
| Proxy HLS | Token aleatório de 128 bits por sessão na URL (`?t=…&url=…`), conferido em tempo constante antes de qualquer acesso à rede. Sem ele, a resposta é 403: outros apps do aparelho não usam o proxy para baixar endereços arbitrários. O token fica na query, e o `UrlRedactor` mascara a query nos logs. |
| Proxy HLS | Linha do pedido e cada cabeçalho com teto de 8 KB, no máximo 64 cabeçalhos, e só cabeçalhos bem formados repassados. |
| Proxy HLS | A vaga de conexão é devolvida mesmo se a conexão terminar em panic. Travas são recuperadas depois de um panic em vez de desligar o proxy. |
| Cliente HTTP | Cabeçalho com nome inválido ou valor com CR/LF/NUL é descartado, e URL com caractere de controle é recusada: uma lista não consegue injetar cabeçalhos. Espaço no caminho vira `%20`. |
| Cliente HTTP | `Host` só com servidor[:porta]: o `usuário:senha@` de uma URL nunca vai no cabeçalho. |
| Cliente HTTP | Num redirecionamento para outro servidor, `Authorization`, `Cookie` e `Proxy-Authorization` não vão junto. Redirecionamento de https para http continua permitido, porque há listas que dependem disso. |
| Cliente HTTP | Linha de status, cabeçalhos e tamanho de chunk com teto de 8 KB e no máximo 100 cabeçalhos. Cada leitura de corpo já tinha limite próprio (6 MB na lista da Pluto). |
| DNS | ID da consulta aleatório (`getrandom`). Socket UDP conectado ao servidor, então o sistema descarta pacotes de outra origem. A resposta precisa ter QR=1 e ecoar a mesma pergunta: nome, tipo A e classe IN. |
| DNS | Falha recente fica 30 s num cache curto: sem acesso à porta 53, o app não espera os servidores a cada pedido antes de cair no DNS do sistema. |
| DNS | DNS criptografado (DoH, RFC 8484) opcional e **desligado por padrão**, em Cloudflare e Google pelo IP, com o certificado conferido pelo IP. O Quad9 fica de fora porque o DoH dele exige HTTP/2. |
| Ponte JNI | Cada função roda dentro de `catch_unwind`, e o perfil de release usa `panic = "unwind"`: um panic vira falha da chamada (o Kotlin já trata como "sem resultado"), em vez de fechar o app. |

Testes de segurança (`cargo test`):
- proxy: pedido sem token, com token errado e com linha sem fim;
- cliente HTTP: cabeçalho com quebra de linha, URL com caractere de controle, credenciais num redirecionamento para outro servidor e linha de status sem fim;
- DNS: ID errado, pergunta trocada, pacote que não é resposta, tipo errado, pacote truncado e cache de falhas.

O DoH de verdade é testado à parte, com rede: `cargo test --all-features -- --ignored doh`.
