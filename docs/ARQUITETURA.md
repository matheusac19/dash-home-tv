# Dash Home para Android TV — Arquitetura (Etapa 2: refinamento)

> Esta etapa substitui as "Decisões em aberto" da Etapa 1 por escolhas concretas. Ainda não há código.

## 1. Decisões fechadas

| Tema | Decisão | Consequência principal |
|---|---|---|
| Hardware mínimo | **1 GB de RAM** | UI em **Views** (não Compose), orçamento de memória rígido, imagens `RGB_565` |
| `minSdk` | **24** (Android 7.0) | Variação de HEVC nos boxes antigos, então é obrigatório ter fallback de decoder |
| Fontes na v1 | **Xtream Codes + M3U + XMLTV**, todas fornecidas pelo usuário | O parsing em streaming vale também para JSON, e a busca é local (FTS) |
| DRM | **Não** | Sem módulos Widevine nem `DrmSessionManager` |
| Tipo de app | **App comum** (não substitui o launcher) | Abre pelo launcher da TV e retoma o último canal |

**Conteúdo:** o app é um player neutro. Nenhuma lista, servidor ou login vem embutido ou sugerido.

---

## 2. Stack final

| Camada | Escolha | Por quê |
|---|---|---|
| Linguagem | Kotlin + Coroutines/Flow | Sem JNI/Rust (ver Etapa 1) |
| UI | **Android Views + RecyclerView + `HorizontalGridView`/`VerticalGridView`** (widgets do `androidx.leanback`) | Com 1 GB, evitar o runtime do Compose. Os grids do Leanback já trazem foco D-Pad e alinhamento de item focado. **Não** usar `BrowseSupportFragment`: o layout rígido dele briga com o overlay "dash" |
| Player | Media3 ExoPlayer (`exoplayer`, `exoplayer-hls`; extrator TS já incluso) | Decodificação por MediaCodec (hardware) |
| Banco | Room (SQLite) + tabela **FTS4** | Índice local para canais, filmes e séries |
| Rede | OkHttp (cache em disco, gzip, ETag/If-Modified-Since) | |
| JSON | **Moshi `JsonReader` em modo streaming** (token a token, sem reflection; adapters gerados só para objetos pequenos) | As respostas Xtream podem ter dezenas de milhares de itens |
| M3U | Okio `BufferedSource.readUtf8Line()` | Leitura linha a linha |
| XMLTV | `XmlPullParser` (nativo do Android) + `GZIPInputStream` | Nunca DOM |
| Imagens | Coil, com tamanho exato do card e cache de memória pequeno | |
| Preferências | DataStore (Preferences) | |
| Segredos | **Android Keystore (AES-GCM) + DataStore**, com wrapper próprio | O `androidx.security:security-crypto` (EncryptedSharedPreferences) foi **deprecado** e não será usado |
| Background | WorkManager | Sincronização de catálogo e refresh de EPG |
| DI | Manual (um `AppContainer`) | Zero custo de startup |

**A validar na Fase 0:** confirmar nas release notes atuais que Media3, Room, WorkManager, Coil, OkHttp e Moshi suportam `minSdk 24`. Na última verificação conhecida todas exigiam ≤ 23.

---

## 3. Módulos

```
:app              Activity única, navegação entre telas (Fragments simples), AppContainer, manifest TV
:core:player      PlayerManager (instância ÚNICA), perfis de LoadControl, fallback de decoder
:core:data        Room: entidades, DAOs, FTS, repositórios, política de expurgo
:core:sources     XtreamClient (streaming JSON), M3uParser, XmltvParser, NameHeuristics
:core:security    CredentialStore (Keystore AES-GCM), UrlRedactor
:core:ui          Cards, presenters de foco, carrossel, ImageLoader configurado
:feature:home     Dash Home (vídeo ao fundo + faixa inferior expansível)
:feature:vod      Catálogo, detalhes, temporadas/episódios, player VOD
:feature:search   Busca FTS
:feature:settings Cadastro de fontes, sincronização, limpar cache
```

---

## 4. Player em 1 GB

- **Uma instância de ExoPlayer no app**, dona da única `SurfaceView`. Live e VOD usam a mesma instância: ao abrir um VOD, o live faz `stop()` (libera o decoder); ao voltar, retoma o último canal.
- **`SurfaceView`** pelo menor custo de composição com a UI sobreposta (sem DRM, esse é o único motivo).
- **`DefaultRenderersFactory.setEnableDecoderFallback(true)`**: se o decoder primário falhar (HEVC em box Android 7), tenta o próximo.
- **Seleção de trilhas:** `setMaxVideoSize` igual à resolução do display e `setViewportSizeToPhysicalDisplaySize`.
- **Perfis de buffer** (`DefaultLoadControl`), com valores iniciais ajustados pelo spike da Fase 0:
  - Live: buffer curto para zapping rápido, `setTargetBufferBytes` limitado e `prioritizeTimeOverSizeThresholds = false`.
  - O perfil menor vale para "memória apertada" = `isLowRamDevice` **ou** RAM total ≤ 1,5 GB. A flag `low_ram` é do Android Go e muitos boxes de 1 GB não a ligam.
  - VOD: buffer um pouco maior, ainda com teto de bytes.
- **Zapping:** `setMediaItem` + `prepare` na mesma instância. Sem pré-carregar o canal vizinho e sem preview/trailer em cards.
- **Fallback de fonte:** um canal pode ter várias URLs (variantes FHD/HD/SD). Em `onPlayerError`, tenta a próxima.

## 5. Memória

- Antes de definir os orçamentos, registrar no device-alvo: `ActivityManager.getMemoryClass()`, `isLowRamDevice()` e o PSS do spike.
- **Orçamento (hipótese a confirmar na Fase 0):** PSS total com live tocando e Home aberta abaixo de um teto definido a partir do spike. Qualquer feature que estoure o teto é revista.
- Imagens: `RGB_565` quando a memória estiver apertada (mesmo critério do buffer); cache de memória do Coil em fração pequena do heap; pôsteres pedidos já no tamanho do card.
- `onTrimMemory`: em `TRIM_MEMORY_UI_HIDDEN`, limpa o cache de imagens; em segundo plano (`onStop`), faz `stop()` no player.
- Nada de listas inteiras em memória: a UI lê do Room com paginação (Paging 3 ou `LIMIT/OFFSET` por fileira).

---

## 6. Fontes

### 6.1 Xtream Codes (caminho principal)
Endpoints usados (`player_api.php`): `get_live_categories`, `get_live_streams`, `get_vod_categories`, `get_vod_streams`, `get_series_categories`, `get_series`, `get_series_info` (sob demanda), `get_vod_info` (sob demanda) e `get_short_epg`.

Fluxo de sincronização:
1. **Login e categorias primeiro** (respostas pequenas): a Home aparece rápido e o live já toca.
2. **Catálogo completo em background (WorkManager):** `get_live_streams`, depois `get_vod_streams`, depois `get_series`. Cada resposta é lida com `JsonReader` token a token e gravada em lotes (~500 itens por transação) no Room e no FTS. **Nunca** decodificar o array inteiro numa `List`.
3. O Xtream não tem endpoint de busca, então a busca depende do índice local completo. Enquanto a sincronização não termina, a busca mostra "indexando…".
4. A sincronização é incremental: troca atômica por fonte (tabela de staging, depois swap) para não deixar a UI com o catálogo pela metade.

### 6.2 M3U (alternativa)
> Implementado na Fase 1.5 para canais ao vivo (`M3uParser`, `ChannelNames`). As URLs de lista M3U ficam no banco privado; ver a decisão em [FASE1.5.md](FASE1.5.md).

- Parser linha a linha; atributos do `pvr.iptvsimple` quando existirem (`tvg-id`, `tvg-name`, `tvg-logo`, `group-title`, `tvg-chno`).
- **`NameHeuristics`** para listas sem tags: extrai qualidade (FHD/HD/SD/4K/H.265) do nome, normaliza o nome base e agrupa variantes como fontes do mesmo canal. Classifica VOD/série por padrão (`S01E01`, `T1E1` etc.) e infere grupo quando faltar `group-title`.

### 6.3 EPG
- **Padrão: sob demanda.** `get_short_epg` para o canal atual e os canais visíveis na faixa, com cache no Room e TTL.
- **Opcional:** importar o XMLTV completo (`xmltv.php` ou URL do usuário) em background, filtrando já no parse pela janela (−2h a +24h) e pelos canais existentes. Casamento em cascata: `tvg-id`, depois `tvg-name`, depois nome normalizado.
- Expurgo diário do que já passou.

### 6.4 Segurança das credenciais
- As credenciais Xtream aparecem **dentro das URLs de stream** (`/live/usuario/senha/id.ts`). Por isso:
  - `CredentialStore` cifra usuário e senha com chave AES-GCM do Android Keystore.
  - As URLs são montadas **em memória na hora de tocar** e nunca persistidas em texto puro.
  - `UrlRedactor` em todo log e relatório de erro: nenhuma URL completa sai do app.
  - O log interno do Media3 não passa pelo `UrlRedactor`. Na Fase 1, antes de usar credenciais reais, reduzir o nível de log do Media3 no release ou plugar um logger que redija as URLs (confirmar a API na versão em uso).

---

## 7. Telas e fluxo (D-Pad)

```
[App aberto pelo launcher] -> retoma o último canal em tela cheia
   |
   v  Home (overlay sobre o vídeo)
   ├─ Faixa inferior compacta: recentes/favoritos + atalhos (VOD, Busca, Config)
   │     ↓ D-Pad baixo -> expande: grupos de canais + "agora/próximo"
   │     OK -> troca o canal ao fundo; overlay some após alguns segundos
   │     Voltar -> esconde o overlay; Voltar de novo -> sai do app
   ├─ VOD -> fileiras por categoria + "Continuar assistindo" + "Últimos vistos"
   │     └─ Detalhes -> (série) temporadas/episódios -> player tela cheia (mesma instância)
   │            fim/voltar -> grava posição -> volta e o live retoma
   ├─ Busca -> teclado da TV / voz -> FTS (canais + filmes + séries), resultados incrementais
   └─ Config -> fontes, sincronizar agora, EPG completo on/off, limpar cache
```

- Foco: restaurado ao voltar de cada tela (id do item focado salvo no estado da tela).
- "Continuar assistindo": posição gravada a cada ~10 s e no pause; item some ao passar de ~95%.
- **Manifest:** categoria `LEANBACK_LAUNCHER`, banner 320×180, `android.software.leanback` obrigatório, `android.hardware.touchscreen` não obrigatório.
- Integração com "Watch Next" ou canais da tela inicial (TvProvider) fica para depois da v1.

---

## 8. Roadmap com critérios de aceite

| Fase | Entrega | Critério de aceite (medido no device ou emulador TV de 1 GB) |
|---|---|---|
| **0. Esqueleto + spike** | Projeto Gradle multi-módulo, manifest TV, tela com 1 carrossel sobre vídeo live tocando | PSS medido com `dumpsys meminfo` e **orçamento de memória definido**; `getMemoryClass`/`isLowRamDevice` registrados; minSdk 24 das libs confirmado |
| **1. Player + live Xtream** | Login Xtream, categorias, live tocando, zapping, fallback de fonte e decoder | Tempo até o 1º frame e tempo de zapping medidos; 50 ciclos de troca sem erro de `MediaCodec` |
| **2. Dash Home** | Overlay, faixa inferior expansível, foco D-Pad, recentes/favoritos | Navegação sem jank visível (Macrobenchmark `FrameTimingMetric`); PSS dentro do orçamento |
| **3. VOD + Continuar assistindo** | Sync em streaming de filmes/séries, fileiras, detalhes, player VOD, histórico | Import de catálogo grande sem crescimento de heap fora do orçamento; live→VOD→live 50× sem falha |
| **4. Busca** | FTS em canais, filmes e séries | Resultado em < ~100 ms por tecla no device-alvo |
| **5. EPG** | `get_short_epg` sob demanda + XMLTV opcional | Import de XMLTV grande dentro do orçamento; "agora/próximo" correto |
| **6. M3U** | Parser + heurísticas de nome. **Adiantada como Fase 1.5** ([FASE1.5.md](FASE1.5.md)): canais ao vivo por link. Fica para cá a parte de VOD/séries da lista | Lista de > 50 mil entradas e > 10 MB importada com memória estável |

Em todas as fases: Baseline Profile atualizado, R8 ligado no release e verificação de que nenhum log contém URL ou credencial.
