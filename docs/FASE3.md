# Fase 3 — Canais públicos na abertura, segurança do motor, guia (EPG) e visual

Direção (2026-12-03): o app abre direto nos canais públicos (Pluto TV), e as configurações de
execução ficam dentro dele. O raspador de sites fica para um fork privado: aqui, só segurança.

## 1. Abertura e Configurações
- Sem conta, a Home carrega os canais públicos na hora (`loadPublicFreeOnStartup`).
- **Configurações** (fileira de ações): lista M3U/Xtream, arquivo, canais públicos, motor Rust,
  **link do guia** e **Apagar lista e conta**.
- "Apagar lista e conta" pede confirmação e remove conta, lista, favoritos, recentes, link do
  guia e o guia em memória. A Home reabre com os canais públicos.

## 2. Segurança do motor Rust
Veja a seção 4 de [MOTOR-RUST.md](MOTOR-RUST.md): token no proxy, leitura limitada, cabeçalhos
validados, credenciais fora de redirecionamento para outro host, `catch_unwind` na JNI e DNS
com validação (DoH opcional, desligado por padrão).

## 3. Guia de programação (EPG)
De onde vem o guia (`EpgRefresher`), nesta ordem:
1. link de guia das Configurações (vale para qualquer fonte);
2. canais públicos: grade oficial da Pluto (`/v2/guide/timelines`, lotes de 40 canais);
3. lista M3U: o XMLTV que a lista indica (`url-tvg` / `x-tvg-url`);
4. conta Xtream: `xmltv.php` do servidor.

Como funciona:
- Download e leitura no Rust, em streaming. O XMLTV não atravessa a JNI como `String`.
- `.gz` é reconhecido pelos bytes (`1f 8b`), não pelo nome. Há um teto de 512 MB descompactados.
- Leitura por bytes num buffer rolante, não por linhas. Assim funcionam guias numa linha só,
  acentos em Latin-1 e blocos sem fechamento (são descartados sem engolir o próximo programa).
- Só os canais da lista (`tvg-id` / `epg_channel_id`), numa janela de 1 h para trás e 12 h
  para frente. O teto é de 80 mil programas (título até 120 e descrição até 200 caracteres).
- O guia novo é montado à parte e trocado de uma vez (`replace_all`): a Home nunca vê o guia
  pela metade, e o antigo é solto fora do lock.
- A atualização roda ao abrir, depois de importar uma lista e a cada 3 h. Se falhar, tenta de
  novo em 10 min.
- No log, só contagens: `epg_stats origem=… canais=… programas=… ms=…`.

Na tela: o cartão mostra o programa no ar e a barra de progresso. O texto é redesenhado a
cada minuto sem recarregar a logo. O banner mostra Agora / A seguir (veja o item 4).

Testes: `cargo test` cobre guia numa linha, tags partidas entre leituras, Latin-1, bloco sem
fechamento, teto e filtro de canais, gzip, troca atômica, horários inválidos e o JSON da Pluto.
Na rede real: `cargo test pluto_guide_live -- --ignored`. O smoke do CI anota "Smoke: guia
Pluto", e falha ali vira só aviso (depende da rede).

## 4. Visual (proposta aprovada em 2026-12-03)
Medidas: a proposta era em 1280×720 px; a TV 1080p tem 960×540 dp, então tudo × 0,75.
- **Paleta** (`core/ui/res/values/colors.xml`): fundo `#0B0E13`, superfícies `#141920` /
  `#1E2631`, texto `#F2F4F7` / `#C3CBD6` / `#9AA4B2` e acento `#7CB2FF`. Fonte do sistema.
- **Home**: pílula "AO VIVO · canal" e relógio (`TextClock`) no topo, só com o painel aberto.
  O gradiente vai de transparente a quase opaco. Ações e categorias viraram chips (ícone nas
  ações); a categoria aberta fica no acento.
- **Cartão de canal**: caixa da logo (ou as iniciais do canal, se a logo falta), nome,
  número/★ à direita, programa no ar e barra de progresso. O foco é borda branca + escala de
  1,06, sem sombra (sombra custa GPU no Mi TV Stick).
- **Banner** (painel fechado, 4 s): logo, número no acento, nome, ★, categoria, Agora com
  horário, progresso e "faltam N min", A seguir e os canais ↑/↓ (favoritos, se veio de lá).
- **Configurações**: menu de seções (Fonte de canais, Guia de programação, Motor Rust, Sobre).
  Focar o item já mostra a seção. A fonte ativa aparece com canais e data, e há
  "Atualizar agora". "Apagar lista e conta" tem destaque de perigo.
- **Testes visuais**: com os canais da Pluto (logos e guia reais). Não há lista de teste à parte.
