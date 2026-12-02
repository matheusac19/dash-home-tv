#!/usr/bin/env bash
# Smoke test no emulador do CI: instala o APK de medição, abre o app, espera e verifica
# se o processo continua vivo. Os resultados viram anotações na página do build
# (legíveis sem baixar artifacts) e arquivos em smoke-out/.
set -u

PKG=com.dashhome.tv
WAIT_S=45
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

# 1) Sem conta: o app deve ir para a tela de login sem cair.
adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity" > "$OUT/am-start-login.txt" 2>&1
sleep 15
adb logcat -d > "$OUT/logcat-login.txt" 2>&1
login_crash=$(grep -A 30 "FATAL EXCEPTION" "$OUT/logcat-login.txt" | head -45)
focus=$(adb shell dumpsys window | grep -m 1 "mCurrentFocus" | tr -d '')
if [ -n "$login_crash" ]; then
  annotate error "Smoke: login (crash)" "$login_crash"
  status=1
else
  annotate notice "Smoke: login" "Sem conta: abriu sem crash. $focus"
fi
adb shell am force-stop "$PKG"

# 2) Stream de diagnóstico (só builds debug/medicao): mede player e memória.
TEST_URL="https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity" --es stream_url "$TEST_URL" > "$OUT/am-start.txt" 2>&1
sleep "$WAIT_S"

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

player=$(grep -E "DashPlayer|DashCrash|first_frame" "$OUT/logcat.txt" | tail -12)
[ -n "$player" ] && annotate notice "Smoke: player" "$player"

exit $status
