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

adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity" > "$OUT/am-start.txt" 2>&1
sleep "$WAIT_S"

adb logcat -d > "$OUT/logcat.txt" 2>&1
adb shell dumpsys meminfo "$PKG" > "$OUT/meminfo.txt" 2>&1 || true
adb exec-out screencap -p > "$OUT/tela.png" 2>/dev/null || true
PID=$(adb shell pidof "$PKG" | tr -d '\r')

status=0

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

player=$(grep -E "DashPlayer|DashCrash" "$OUT/logcat.txt" | tail -12)
[ -n "$player" ] && annotate notice "Smoke: player" "$player"

exit $status
