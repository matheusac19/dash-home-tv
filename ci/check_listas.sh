#!/usr/bin/env bash
# Confere se as listas .gz do repositório estão em dia com os geradores. Compara o conteúdo
# descompactado, porque os bytes de um .gz podem variar entre versões do zlib.
#
# Para atualizar depois de mudar ci/gerar_listas.py ou ci/lista-teste.m3u:
#   python3 ci/gerar_listas.py grande 20000 ci/lista-grande.m3u.gz --vod 10000 --gz
#   python3 ci/gerar_listas.py gz ci/lista-teste.m3u ci/lista-teste.m3u.gz
set -u

tmp=$(mktemp -d)
status=0

python3 ci/gerar_listas.py grande 20000 "$tmp/grande.m3u" --vod 10000 2> /dev/null
if ! gzip -dc ci/lista-grande.m3u.gz | cmp -s - "$tmp/grande.m3u"; then
  echo "::error title=Listas de teste::ci/lista-grande.m3u.gz está desatualizada. Rode: python3 ci/gerar_listas.py grande 20000 ci/lista-grande.m3u.gz --vod 10000 --gz"
  status=1
fi

if ! gzip -dc ci/lista-teste.m3u.gz | cmp -s - ci/lista-teste.m3u; then
  echo "::error title=Listas de teste::ci/lista-teste.m3u.gz está desatualizada. Rode: python3 ci/gerar_listas.py gz ci/lista-teste.m3u ci/lista-teste.m3u.gz"
  status=1
fi

rm -rf "$tmp"
exit $status
