# Fase 1.5 — Lista M3U por link

## O que entrou
- **Um campo só na tela de entrada.** O usuário cola o link e o app descobre o formato:
  - Link com `username` e `password` na query (`get.php?...`): tenta a API Xtream do mesmo servidor. Se não houver API ali, baixa o link como lista M3U.
  - Servidor + usuário + senha preenchidos: fluxo Xtream da Fase 1.
  - Qualquer outro link: baixa como lista M3U.
- **Mensagens claras para o que não é lista:**
  - repositório do Kodi (`addons.xml`);
  - arquivo `.zip` (addon);
  - página HTML, com a dica do botão "Raw" do GitHub;
  - JSON;
  - `.gz`;
  - lista vazia.
- **Leitor M3U em streaming** (`core:sources/m3u`):
  - Lê linha a linha e grava em lotes de 500 na tabela temporária. A lista nunca fica inteira em memória.
  - Atributos lidos: `tvg-id`, `tvg-name`, `tvg-logo`, `tvg-chno`, `group-title`, `#EXTGRP`, além de `url-tvg`/`x-tvg-url` no cabeçalho (guardado para a fase do guia).
  - Aguenta BOM, CRLF, `#EXTM3U` ausente, vírgula dentro de atributo, `#EXTVLCOPT`/`#KODIPROP` no meio e `#EXTINF` sem URL.
- **Versões do mesmo canal viram um canal só** (`ChannelNames`):
  - "ESPN FHD", "ESPN HD", "ESPN SD" e "ESPN H265" no mesmo grupo viram "ESPN", com 4 fontes.
  - Ordem de tentativa: FHD → HD → SD → H.265 → 4K. HEVC fica por último porque boxes baratos de 1 GB muitas vezes não têm decodificação HEVC por hardware.
  - Se uma fonte falhar antes do 1º quadro, o player passa para a próxima (mesma lógica da Fase 1).
  - O id do canal é estável (hash de grupo + nome normalizado), então "último canal" continua valendo depois de atualizar a lista.
  - A junção é feita no SQLite (`INSERT OR IGNORE` + tabela de fontes), sem mapa em memória.
- **Filmes e séries da lista** (arquivos de vídeo, caminhos `/movie/` e `/series/`) são contados e ignorados por enquanto. O catálogo vem numa fase posterior.
- **"Atualizar lista"** manda `If-None-Match`/`If-Modified-Since`. Se o servidor responder 304, nada é reprocessado.
- **"Sair da conta"** virou **"Trocar de lista"**: apaga a fonte atual, seja conta Xtream ou lista M3U.

## Decisão de segurança que mudou
Na Fase 1, nenhuma URL de stream era gravada: as do Xtream são montadas na hora de tocar. Numa lista M3U isso é impossível, porque as URLs só existem na lista. Ficou assim:
- **O link da lista** costuma levar usuário e senha. Fica cifrado no Keystore (`CredentialStore`), como a conta Xtream. O link do guia também.
- **As URLs de cada canal** ficam no banco privado do app (`channel_source`), sem cifra por linha. Cifrar dezenas de milhares de linhas via Keystore deixaria a importação lenta demais num box fraco.
- **Backup:** `allowBackup=false` + `dataExtractionRules`, que tiram banco e preferências do backup em nuvem **e da transferência entre aparelhos**. No Android 12+, `allowBackup=false` sozinho não cobre a transferência.
- **Logs:** nenhuma URL vai para log sem passar pelo `UrlRedactor`. As mensagens de erro do download não usam `e.message` do OkHttp, que pode conter a URL.

## Limitações conhecidas
- **Cabeçalhos estilo Kodi** (`url|User-Agent=...&Referer=...`) são removidos da URL, não aplicados. Canais que exigem esses cabeçalhos podem falhar. Para aplicá-los é preciso um `ResolvingDataSource` por canal (tarefa futura).
- `#EXTVLCOPT` (user-agent/referrer do VLC) também é ignorado pelo mesmo motivo.
- Listas `.m3u.gz` e importação de arquivo local (pendrive) ainda não são suportadas.
- Protocolos fora de http/https (rtmp, rtsp, udp) são ignorados.
- O app **não roda addons nem repositórios do Kodi**: eles são código Python que depende do próprio Kodi.

## Conteúdo
O app continua sendo um player neutro: não vem com listas, não sugere listas e toca só o que o usuário cadastrar. A lista de teste do repositório (`ci/lista-teste.m3u`) tem apenas streams públicos de teste, publicados por empresas de vídeo para testar players (Mux, Apple, Akamai, Unified Streaming), mais dois endereços `.invalid` de propósito para exercitar o fallback.

## Como testar sem conta
1. Instale o APK `dashhome-medicao-N` da execução mais recente em *Actions*.
2. Na tela de entrada, cole o link da lista de teste e deixe usuário e senha em branco:
   `https://raw.githubusercontent.com/matheusac19/dash-home-tv/main/ci/lista-teste.m3u`
3. Esperado:
   - categorias "Testes" e "Testes, com vírgula";
   - "Fallback" toca depois de uma tentativa falha;
   - "Canal Quebrado" mostra "Canal indisponível";
   - o filme é ignorado, com aviso na mensagem de status.

## Smoke test do CI
O runner serve `ci/lista-teste.m3u` por HTTP local (o emulador acessa em `10.0.2.2`). A build de medição importa a lista pelo extra `m3u_url`, que só existe nas builds de diagnóstico, e troca de canal 4 vezes com CH+. O teste falha se:
- a importação não acontecer;
- menos de 3 canais mostrarem vídeo;
- o app cair.

Ele também avisa se o fallback não aconteceu.

## Critérios de aceite (medir no box)
| Critério | Como medir | Meta |
|---|---|---|
| Importação grande | Lista real com mais de 10 mil entradas: tempo e PSS de pico | sem crash; pico dentro do orçamento (≤ 110 MB) |
| Junção de versões | Canal com FHD/HD/SD na lista | aparece uma vez; troca de fonte funciona |
| Atualizar sem mudança | "Atualizar lista" duas vezes seguidas | 2ª vez: "A lista não mudou" (se o servidor mandar ETag/Last-Modified) |
| Link errado | Colar link de página, de repositório Kodi ou de `.zip` | mensagem explicando, sem crash |
