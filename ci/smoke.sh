#!/usr/bin/env bash
# Smoke test no emulador do CI: instala o APK de medição, abre o app, espera e verifica
# se o processo continua vivo. Os resultados viram anotações na página do build
# (legíveis sem baixar artifacts) e arquivos em smoke-out/.
set -u

PKG=com.dashhome.tv
ZAP_WAIT_S=12
ZAPS=5
WAIT_S=$((30 + ZAPS * ZAP_WAIT_S))
OUT=smoke-out
mkdir -p "$OUT"

# Anotação do GitHub Actions; quebra de linha precisa virar %0A.
annotate() {
  local level=$1 title=$2 msg=$3
  msg=${msg//'%'/'%25'}
  msg=${msg//$'\r'/}
  msg=${msg//$'\n'/'%0A'}
  echo "::${level} title=${title}::${msg}"
}

APK=$(ls app/build/outputs/apk/medicao/*.apk 2>/dev/null | head -1)
if [ -z "$APK" ]; then
  annotate error "Smoke" "APK de medição não encontrado"
  exit 1
fi

if ! adb install -r "$APK" > "$OUT/install.txt" 2>&1; then
  annotate error "Smoke: instalação" "$(cat "$OUT/install.txt")"
  exit 1
fi

status=0

# 1) Sem conta: o app abre a Home e carrega os canais públicos (Pluto TV + streams de reserva).
#    Depende da rede da Pluto: se ela falhar, os streams de reserva ainda entram (só avisa).
adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity" > "$OUT/am-start-publico.txt" 2>&1
public_stats=""
for _ in $(seq 60); do
  public_stats=$(adb logcat -d | grep -o "import_stats rotulo=publico.*" | tail -1)
  [ -n "$public_stats" ] && break
  sleep 1
done
# Guia da Pluto (EPG): baixado logo depois da importação. Depende da rede: só avisa.
epg_stats=""
if [ -n "$public_stats" ]; then
  for _ in $(seq 40); do
    epg_stats=$(adb logcat -d | grep -o "epg_stats origem=pluto.*" | tail -1)
    [ -n "$epg_stats" ] && break
    sleep 1
  done
fi
sleep 5
adb logcat -d > "$OUT/logcat-publico.txt" 2>&1
public_crash=$(grep -A 30 "FATAL EXCEPTION" "$OUT/logcat-publico.txt" | head -45)
focus=$(adb shell dumpsys window | grep -m 1 "mCurrentFocus" | tr -d '\r')
if [ -n "$public_crash" ]; then
  annotate error "Smoke: abertura sem conta (crash)" "$public_crash"
  status=1
elif [ -z "$public_stats" ]; then
  annotate warning "Smoke: abertura sem conta" "Os canais públicos não terminaram de carregar em 60 s. $focus"
else
  annotate notice "Smoke: abertura sem conta" "Canais públicos carregados: $public_stats
$focus"
fi
if [ -n "$public_stats" ]; then
  epg_programs=$(printf '%s' "$epg_stats" | sed -n 's/.*programas=\(-\{0,1\}[0-9]*\).*/\1/p')
  if [ -n "$epg_programs" ] && [ "$epg_programs" -gt 0 ]; then
    annotate notice "Smoke: guia Pluto" "$epg_stats"
  else
    annotate warning "Smoke: guia Pluto" "O guia da Pluto não chegou em 40 s (rede?). ${epg_stats:-sem epg_stats no log}"
  fi
fi
adb shell am force-stop "$PKG"

# 2) Lista M3U de teste (só builds debug/medicao): importa, toca e troca de canal.
#    A lista é servida pelo próprio runner; o emulador enxerga o host em 10.0.2.2.
#    A lista é a de teste do repositório + um canal que só abre com os cabeçalhos pedidos
#    (User-Agent e Referer no estilo Kodi): serve.py responde 403 sem eles e registra o que recebeu.
mkdir -p "$OUT/serve"
# Logo servida pelo runner (serve.py registra cada pedido), no 1º canal da lista: é o cartão que
# aparece na tela pequena do emulador.
python3 ci/gerar_listas.py logos "$OUT/serve/logos" --quantas 1
cp "$OUT/serve/logos/logo-00.png" "$OUT/serve/logo.png"
{
  sed '2s|^#EXTINF:-1 |#EXTINF:-1 tvg-logo="http://10.0.2.2:8765/logo.png" |' ci/lista-teste.m3u
  printf '#EXTINF:-1 tvg-chno="6" group-title="Testes",Cabecalho CI
'
  printf 'http://10.0.2.2:8765/hdr.m3u8|User-Agent=DashTeste&Referer=http%%3A%%2F%%2Fteste.local%%2F
'
} > "$OUT/serve/lista.m3u"
: > "$OUT/serve.log"
python3 ci/serve.py 8765 "$OUT/serve" "$OUT/serve.log" > "$OUT/http.txt" 2>&1 &
HTTP_PID=$!
trap 'kill $HTTP_PID 2>/dev/null' EXIT
sleep 2
LIST_URL="http://10.0.2.2:8765/lista.m3u"

adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity" --es m3u_url "$LIST_URL" > "$OUT/am-start.txt" 2>&1
sleep 30

# Troca de canal: Big Buck Bunny -> Fallback (1ª fonte quebrada) -> Apple -> Canal Quebrado
#                 -> Cabeçalho Kodi (cabeçalhos sem efeito no servidor público) -> Cabeçalho CI
for i in $(seq "$ZAPS"); do
  adb shell input keyevent KEYCODE_CHANNEL_UP
  sleep "$ZAP_WAIT_S"
done

adb logcat -d > "$OUT/logcat.txt" 2>&1
adb shell dumpsys meminfo "$PKG" > "$OUT/meminfo.txt" 2>&1 || true
adb exec-out screencap -p > "$OUT/tela.png" 2>/dev/null || true
PID=$(adb shell pidof "$PKG" | tr -d '\r')

crash=$(grep -A 30 "FATAL EXCEPTION" "$OUT/logcat.txt" | head -45)
if [ -n "$crash" ]; then
  annotate error "Smoke: crash" "$crash"
  status=1
fi

if [ -n "$PID" ]; then
  annotate notice "Smoke: processo" "App vivo após ${WAIT_S}s (pid $PID)"
else
  annotate error "Smoke: processo" "App NÃO está rodando após ${WAIT_S}s"
  status=1
fi

summary=$(grep -A 12 "App Summary" "$OUT/meminfo.txt")
[ -n "$summary" ] && annotate notice "Smoke: meminfo (emulador, 1 GB)" "$summary"

probe=$(grep "DashSpike" "$OUT/logcat.txt" | tail -1)
[ -n "$probe" ] && annotate notice "Smoke: sonda" "$probe"

import_line=$(grep "m3u_import" "$OUT/logcat.txt" | tail -1)
if [ -n "$import_line" ]; then
  annotate notice "Smoke: importação M3U" "$import_line"
else
  annotate error "Smoke: importação M3U" "A lista de teste não foi importada. $(grep -E "DashImport|DashMain" "$OUT/logcat.txt" | tail -5)"
  status=1
fi

frames=$(grep -c "first_frame_ms" "$OUT/logcat.txt")
if [ "$frames" -ge 4 ]; then
  annotate notice "Smoke: 1º frame" "$frames canais mostraram vídeo:
$(grep -o "first_frame_ms=.*" "$OUT/logcat.txt")"
else
  annotate error "Smoke: 1º frame" "Só $frames canais mostraram vídeo (esperado >= 4)"
  status=1
fi

if grep -q "fonte alternativa" "$OUT/logcat.txt"; then
  annotate notice "Smoke: fallback" "A 1ª fonte quebrada foi trocada pela próxima versão do canal"
else
  annotate warning "Smoke: fallback" "Não houve troca de fonte no canal Fallback"
fi

# Cabeçalhos por canal: o servidor só libera o canal se receber o User-Agent e o Referer da lista.
if grep -q "^hdr OK" "$OUT/serve.log"; then
  annotate notice "Smoke: cabeçalhos" "O canal recebeu os cabeçalhos da lista: $(grep -m1 "^hdr OK" "$OUT/serve.log")"
else
  annotate error "Smoke: cabeçalhos" "O servidor não recebeu os cabeçalhos do canal. Registro: $(cat "$OUT/serve.log")"
  status=1
fi
if grep -q "^hdr NEGADO" "$OUT/serve.log"; then
  annotate warning "Smoke: cabeçalhos" "Houve pedido sem os cabeçalhos: $(grep -m1 "^hdr NEGADO" "$OUT/serve.log")"
fi

# Logo do canal "Cabecalho CI": baixada uma vez; depois vem do cache (memória ou disco).
logo_gets=$(grep -c "^logo GET" "$OUT/serve.log")
if [ "$logo_gets" -lt 1 ]; then
  annotate warning "Smoke: logo" "O app não baixou a logo do canal de teste"
elif [ "$logo_gets" -gt 1 ]; then
  annotate warning "Smoke: logo" "A logo foi baixada $logo_gets vezes (o cache deveria evitar)"
fi

# Nenhuma credencial ou cabeçalho pode aparecer no log do app.
if grep -qE "DashTeste|teste\.local" "$OUT/logcat.txt"; then
  annotate error "Smoke: vazamento" "Cabeçalho do canal apareceu no logcat"
  status=1
fi

player=$(grep -E "DashPlayer|DashCrash" "$OUT/logcat.txt" | tail -15)
[ -n "$player" ] && annotate notice "Smoke: player" "$player"

# 3) Lista grande: 20 mil canais + 10 mil filmes/séries inventados (ci/gerar_listas.py),
#    servida compactada (.gz), como o usuário faria com uma lista real. Mede o tempo da
#    importação e a memória no emulador (que é bem mais rápido que um box: limites folgados)
#    e confere que o app continua vivo e abre um canal depois.
BIG_CANAIS=20000
BIG_VOD=10000
BIG_AVISO_S=40
BIG_LIMITE_S=120
# Pico com o app recém-aberto: ~155 MB (com o app já aberto, ~90). Aparelho alvo tem 2 GB;
# o aviso serve para pegar regressão, não é a meta do aparelho.
BIG_PSS_MAX_KB=$((200 * 1024))

python3 ci/gerar_listas.py grande "$BIG_CANAIS" "$OUT/serve/grande.m3u.gz" --vod "$BIG_VOD" --gz > "$OUT/gerar.txt" 2>&1
big_bytes=$(stat -c %s "$OUT/serve/grande.m3u.gz")

adb shell am force-stop "$PKG"
adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity" --es m3u_url "http://10.0.2.2:8765/grande.m3u.gz" > "$OUT/am-start-grande.txt" 2>&1
stats_line=""
for _ in $(seq 150); do
  stats_line=$(adb logcat -d | grep "import_stats" | tail -1)
  [ -n "$stats_line" ] && break
  sleep 1
done
sleep 10 # a Home carrega as categorias e abre o primeiro canal
adb shell input keyevent KEYCODE_CHANNEL_UP
sleep 12

adb logcat -d > "$OUT/logcat-grande.txt" 2>&1
adb shell dumpsys meminfo "$PKG" > "$OUT/meminfo-grande.txt" 2>&1 || true
adb exec-out screencap -p > "$OUT/tela-grande.png" 2>/dev/null || true
PID=$(adb shell pidof "$PKG" | tr -d '\r')

# Home: as três fileiras precisam estar dentro da tela e com cartões (lido da hierarquia de
# telas, sem depender de foto): erro se falhar. Depois, segurar OK num canal marca favorito (o
# app registra "favorito canal=... agora=true"): erro se falhar.
ui_dump() { # $1 = arquivo local; tenta 2 vezes (o dump falha às vezes com vídeo tocando)
  for _ in 1 2; do
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 &&
      adb pull /sdcard/ui.xml "$1" > /dev/null 2>&1 && return 0
    sleep 2
  done
  return 1
}
if ui_dump "$OUT/ui-home.xml"; then
  ui_check=$(python3 ci/ui_check.py "$OUT/ui-home.xml" 2>&1)
  if [ $? -ne 0 ]; then
    annotate error "Smoke: Home" "$ui_check"
    status=1
  elif echo "$ui_check" | grep -q "^AVISO:"; then
    # Emulador do CI tem tela baixa (~320 dp): o Stick (540 dp) não corta. Só avisa.
    annotate warning "Smoke: Home" "$ui_check"
  fi
else
  ui_check="uiautomator dump falhou (ferramenta, não o app)"
  annotate warning "Smoke: Home" "$ui_check"
fi
ui_status=0
mark() { adb shell log -t DashSmoke "marco: $1" > /dev/null 2>&1 || true; }
mark "antes da tecla baixo"
# O emulador está em modo toque: o 1º ↓ só tira o app desse modo (o Android consome a tecla e o
# app devolve o foco às categorias). O 2º desce para os canais; se não houvesse modo toque, ele
# pararia nos canais do mesmo jeito (já é a última fileira).
adb shell input keyevent KEYCODE_DPAD_DOWN
sleep 1
adb shell input keyevent KEYCODE_DPAD_DOWN
sleep 1
focus_after_down="?"
mark "antes do dump"
if ui_dump "$OUT/ui-favorito.xml"; then
  focus_after_down=$(python3 ci/ui_check.py "$OUT/ui-favorito.xml" 2>&1 | grep "^Foco:" | sed 's/^Foco: //')
fi
mark "antes do OK segurado"
adb shell input keyevent --longpress KEYCODE_DPAD_CENTER
sleep 3
adb exec-out screencap -p > "$OUT/tela-favorito.png" 2>/dev/null || true
adb logcat -d > "$OUT/logcat-favorito.txt" 2>&1
favorite_line=$(grep -o "favorito canal=.*" "$OUT/logcat-favorito.txt" | tail -1)
# Ordem dos eventos (só nas builds de medição): marcos do smoke, teclas ↑/↓/OK, trocas de foco.
confirm_keys=$(grep "marco: \|tecla_\|foco de=\|fileira tecla=" "$OUT/logcat-favorito.txt" |
  sed -E 's/^[0-9-]+ ([0-9:.]+) .*(marco: |tecla_|foco de=|fileira tecla=)/\1 \2/' | tail -16)
if echo "$favorite_line" | grep -q "agora=true"; then
  favorite_check="Segurar OK num canal marcou favorito ($favorite_line)."
else
  favorite_check="Segurar OK não marcou favorito (sem a linha 'favorito canal=... agora=true' no log).
Foco depois de ↓: $focus_after_down
Ordem dos eventos (hora, evento):
${confirm_keys:-(nenhuma)}"
  ui_status=1
fi
if [ "$ui_status" -ne 0 ]; then
  annotate error "Smoke: favorito" "$favorite_check"
  status=1
fi

# Experimento do pico: a mesma importação com o app já aberto e uma só de leitura (sem gravar
# no banco). Separa o custo da abertura do app, do leitor e do banco.
wait_stats() { # $1 = rótulo, $2 = quantas linhas esperar
  for _ in $(seq 150); do
    [ "$(adb logcat -d | grep -c "import_stats rotulo=$1")" -ge "$2" ] && return 0
    sleep 1
  done
  return 1
}
adb shell am start -n "$PKG/.MainActivity" --es m3u_url "http://10.0.2.2:8765/grande.m3u.gz" > /dev/null 2>&1
wait_stats link 2 || annotate warning "Smoke: lista grande" "A 2ª importação (app já aberto) não terminou"
sleep 5
adb shell am start -n "$PKG/.MainActivity" --es m3u_parse_url "http://10.0.2.2:8765/grande.m3u.gz" > /dev/null 2>&1
wait_stats so_leitura 1 || annotate warning "Smoke: lista grande" "A leitura sem banco não terminou"
sleep 3
adb logcat -d > "$OUT/logcat-experimento.txt" 2>&1
experiment=$(grep -o "import_stats rotulo=.*\|import_timeline rotulo=.*" "$OUT/logcat-experimento.txt" | tail -n +3)

stat_of() { echo "$stats_line" | sed -n "s/.*$1=\([0-9]*\).*/\1/p"; }

if [ -z "$stats_line" ]; then
  annotate error "Smoke: lista grande" "A lista não terminou de importar em 150 s. $(grep -E "DashImport|DashMain" "$OUT/logcat-grande.txt" | tail -5)"
  status=1
else
  big_canais=$(stat_of canais)
  big_vod=$(stat_of vod_ignorados)
  big_ms=$(stat_of duracao_ms)
  big_peak_kb=$(stat_of pico_pss_kb)
  big_s=$((${big_ms:-0} / 1000))
  big_report="Arquivo .gz de $((big_bytes / 1024)) KB. $stats_line"
  if [ "$big_canais" != "$BIG_CANAIS" ]; then
    annotate error "Smoke: lista grande" "Esperava $BIG_CANAIS canais e importou ${big_canais:-nenhum}"
    status=1
  fi
  if [ "$big_vod" != "$BIG_VOD" ]; then
    annotate error "Smoke: lista grande" "Esperava $BIG_VOD filmes/séries ignorados e contou ${big_vod:-nenhum}"
    status=1
  fi
  if [ "$big_s" -gt "$BIG_LIMITE_S" ]; then
    annotate error "Smoke: lista grande" "Importação levou ${big_s} s (limite ${BIG_LIMITE_S} s)"
    status=1
  elif [ "$big_s" -gt "$BIG_AVISO_S" ]; then
    annotate warning "Smoke: lista grande" "Importação levou ${big_s} s (aviso a partir de ${BIG_AVISO_S} s)"
  fi
  if [ -n "$big_peak_kb" ] && [ "$big_peak_kb" -gt "$BIG_PSS_MAX_KB" ]; then
    annotate warning "Smoke: lista grande" "Pico de PSS na importação: $((big_peak_kb / 1024)) MB (aviso acima de $((BIG_PSS_MAX_KB / 1024)) MB)"
  fi
fi

big_crash=$(grep -A 30 "FATAL EXCEPTION" "$OUT/logcat-grande.txt" | head -45)
if [ -n "$big_crash" ]; then
  annotate error "Smoke: lista grande (crash)" "$big_crash"
  status=1
fi
if [ -z "$PID" ]; then
  annotate error "Smoke: lista grande (processo)" "App NÃO está rodando depois de importar a lista grande"
  status=1
fi
if [ "$(grep -c "first_frame_ms" "$OUT/logcat-grande.txt")" -lt 1 ]; then
  annotate warning "Smoke: lista grande (vídeo)" "Nenhum canal mostrou vídeo depois da importação grande"
fi

# O GitHub só mostra 10 anotações "notice" por etapa: tudo da lista grande vai num aviso só.
big_summary=$(grep -E "Java Heap|Native Heap|TOTAL:" "$OUT/meminfo-grande.txt" | head -5)
big_probe=$(grep "DashSpike" "$OUT/logcat-grande.txt" | tail -1)
# Linha do tempo da importação (MB de PSS/Java/nativo e a etapa): mostra onde está o pico.
big_timeline=$(grep -o "import_timeline.*" "$OUT/logcat-grande.txt" | tail -1 | sed 's/ | /\n/g')
if [ -n "${big_report:-}" ]; then
  annotate notice "Smoke: lista grande" "$big_report
Linha do tempo (PSS/Java/nativo em MB):
$big_timeline
Memória depois da importação:
$big_summary
$big_probe
Home:
$ui_check
$favorite_check
Experimento (2ª importação com o app aberto; leitura sem banco):
$experiment"
fi

exit $status
