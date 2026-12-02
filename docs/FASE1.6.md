# Fase 1.6: compatibilidade de listas M3U

Objetivo: listas que funcionam no Kodi (módulo IPTV Simple) também funcionarem aqui. As três limitações da [Fase 1.5](FASE1.5.md) foram resolvidas.

## Por que não replicar o Brazuca
O addon do Kodi não é uma lista nem uma API: é código Python que roda dentro do Kodi e busca o conteúdo por conta própria em sites de terceiros que o tutorial não identifica. Replicar isso seria escrever, no app, raspadores para essas fontes. Isso continua **fora de escopo**: o app é um player neutro, que toca só o que o usuário cadastra (link M3U, arquivo M3U ou conta Xtream) e não traz, sugere nem aponta listas.

## O que entrou
- **Cabeçalhos por canal.** Aceita os três formatos usados pelas listas do Kodi:
  - `url|User-Agent=X&Referer=Y` na própria URL;
  - `#EXTVLCOPT:http-user-agent=` e `http-referrer=`;
  - `#KODIPROP:inputstream.adaptive.stream_headers=` (e `manifest_headers`).
  
  Os cabeçalhos valem para todas as requisições do canal (manifesto, segmentos, chaves e redirecionamentos), como no Kodi. Só passam `User-Agent`, `Referer`, `Origin`, `Cookie`, `Authorization`, `Accept` e `Accept-Language`; valores com quebra de linha são descartados (evita injeção de cabeçalho). Diretivas de DRM (`license_*`) continuam ignoradas.
- **`.m3u.gz`** descompactado em streaming, sem ocupar memória. Teto de 256 MB descompactados e mensagem clara para arquivo corrompido.
- **Arquivo local** (pendrive ou armazenamento): botão "Escolher arquivo" na tela de entrada, pelo seletor de arquivos do sistema (sem pedir permissão de armazenamento). Aceita `.m3u` e `.m3u.gz`. O conteúdo vai para o banco e o arquivo não é lido de novo, então "Atualizar lista" pede para escolher o arquivo outra vez.

## Segurança
- Cabeçalhos podem carregar token ou cookie: ficam no banco privado, junto das URLs, fora do backup e da transferência entre aparelhos. Nunca vão para log: o player registra só a URL mascarada e a *quantidade* de cabeçalhos. O smoke test falha se os valores aparecerem no logcat.
- O interceptor do OkHttp só define o `User-Agent` do app se a requisição ainda não tiver um; antes ele sobrescrevia o do canal.

## Limitações
- O mesmo conjunto de cabeçalhos vale para o item inteiro: não há cabeçalhos diferentes por host ou por segmento.
- Boxes de TV nem sempre têm seletor de arquivos; nesse caso o app avisa e sugere o link.
- Ainda sem guia de programação (EPG), catálogo de filmes e logos (Fase 2).

## Como testar
1. **Sem conta, no celular:** copie `ci/lista-teste.m3u` para o aparelho, use "Escolher arquivo" e confira que importa e toca. Depois use "Atualizar lista" e confira o aviso de arquivo.
2. **Cabeçalhos:** com uma lista própria que exige `User-Agent` ou `Referer`, o canal que falhava antes deve tocar.
3. **Link errado:** cole link de página, de repositório Kodi ou de `.zip`: deve explicar, sem fechar.

## Smoke test do CI
`ci/serve.py` serve a lista de teste mais um canal "Cabecalho CI" que só libera o stream se receber o `User-Agent` e o `Referer` da lista (responde 403 sem eles) e registra o que recebeu. O teste exige:
- ao menos 4 canais com 1º frame (incluindo o de cabeçalhos);
- `hdr OK` no registro do servidor;
- nenhum valor de cabeçalho no logcat.

## Critérios de aceite (medir no box)
| Critério | Como medir | Meta |
|---|---|---|
| Lista com cabeçalhos | Canal que exige User-Agent/Referer | toca, sem token no log |
| `.m3u.gz` grande | Lista compactada com mais de 10 mil entradas | importa sem crescer a memória (PSS ≤ 110 MB) |
| Arquivo do pendrive | Escolher `.m3u` pelo seletor | importa e toca |
