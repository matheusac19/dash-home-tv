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

Na tela (provisório, até o visual novo ser aprovado):
- cartão de canal: `Canal 12 · ★ · <programa no ar>`. O texto é redesenhado a cada minuto
  sem recarregar a logo;
- banner da troca de canal: "Agora: … · até HH:MM" e "A seguir (HH:MM): …".

Testes: `cargo test` cobre guia numa linha, tags partidas entre leituras, Latin-1, bloco sem
fechamento, teto e filtro de canais, gzip, troca atômica, horários inválidos e o JSON da Pluto.
Na rede real: `cargo test pluto_guide_live -- --ignored`. O smoke do CI anota "Smoke: guia
Pluto", e falha ali vira só aviso (depende da rede).

## 4. Visual
A proposta (Home, banner e Configurações) aguarda aprovação antes do código.
