#!/usr/bin/env python3
"""Gera listas M3U de teste. Só dados inventados: nada de listas ou fontes de terceiros.

Uso:
  gerar_listas.py grande <canais> <saida> [--vod N] [--gz]
  gerar_listas.py gz <entrada> <saida>
  gerar_listas.py logos <pasta> [--quantas N]

grande: lista sintética para medir importação (tempo e memória) com milhares de canais.
  - "Canal 00001", "Canal 00002"...: 100 por grupo ("Grupo 001"...).
  - De 4 em 4 canais há 3 versões (FHD, HD, SD) que o app junta num canal só.
  - Todos os endereços ao vivo apontam para 3 streams públicos de teste (Mux e Apple), então
    qualquer canal da lista toca. Alguns levam cabeçalhos no estilo Kodi (url|User-Agent=...).
  - As logos apontam para os PNGs de teste deste repositório (ci/logos, em rodízio); um canal a
    cada 10 fica sem logo e um a cada 13 aponta para .invalid (logo que não carrega).
  - O guia usa o domínio .invalid (não existe, de propósito).
  - --vod N entradas de filmes/séries misturadas à lista; o app as conta e ignora.
  - Saída determinística: o mesmo comando sempre gera o mesmo conteúdo (o CI confere).

gz: compacta um arquivo (sem data no cabeçalho, para a saída ser estável).

logos: gera os PNGs de teste (cores e barras, sem texto nem marca de ninguém).
"""
import argparse
import gzip
import io
import os
import struct
import sys
import zlib

CABECALHO = '#EXTM3U x-tvg-url="http://guia-de-teste.invalid/guia.xml"'

# Streams públicos que Mux e Apple publicam para testar players.
PUBLICAS = (
    "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
    "https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_16x9/bipbop_16x9_variant.m3u8",
    "https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_4x3/bipbop_4x3_variant.m3u8",
)

POR_GRUPO = 100

# PNGs gerados por "logos" e publicados no repositório (o app baixa pelo link raw do GitHub).
LOGOS = 20
LOGO_URL = "https://raw.githubusercontent.com/matheusac19/dash-home-tv/main/ci/logos/logo-%02d.png"


def logo_de(i):
    if i % 10 == 0:
        return None
    if i % 13 == 0:
        return "http://logos.invalid/canal/%05d.png" % i
    return LOGO_URL % (i % LOGOS)


def entrada_vod(j):
    if j % 2:
        grupo = "Filmes"
        nome = "Filme %05d" % j
        url = "http://vod-teste.invalid/filme/%05d.mp4" % j
    else:
        grupo = "Séries"
        nome = "Série %05d T01E01" % j
        url = "http://vod-teste.invalid/series/%05d/1.m3u8" % j
    yield '#EXTINF:-1 tvg-logo="http://logos.invalid/vod/%05d.jpg" group-title="%s",%s' % (j, grupo, nome)
    yield url


def linhas_grande(canais, vod):
    yield CABECALHO
    vod_emitidos = 0
    for i in range(1, canais + 1):
        grupo = "Grupo %03d" % ((i - 1) // POR_GRUPO + 1)
        nome = "Canal %05d" % i
        atributos = 'tvg-id="canal.%d" tvg-chno="%d"' % (i, i)
        logo = logo_de(i)
        if logo:
            atributos += ' tvg-logo="%s"' % logo
        atributos += ' group-title="%s"' % grupo
        if i % 97 == 0:
            # Vírgula dentro de atributo: o nome do canal começa na primeira vírgula de fora das aspas.
            atributos += ' tvg-name="%s, edição especial"' % nome
        if i % 4 == 0:
            for rotulo, url in zip(("FHD", "HD", "SD"), PUBLICAS):
                yield "#EXTINF:-1 %s,%s %s" % (atributos, nome, rotulo)
                yield url
        else:
            url = PUBLICAS[i % 3]
            if i % 50 == 11:
                # Mesmo caso da "Cabecalho Kodi" da lista de teste (Mux aceita qualquer User-Agent).
                url = PUBLICAS[0] + "|User-Agent=Teste&Referer=http://exemplo.invalid/"
            yield "#EXTINF:-1 %s,%s" % (atributos, nome)
            yield url
        # Espalha os filmes/séries pela lista, como nas listas reais.
        while vod_emitidos < i * vod // canais:
            vod_emitidos += 1
            yield from entrada_vod(vod_emitidos)


def escrever_texto(destino, linhas, gz):
    if gz:
        # mtime=0 e nome vazio: o .gz não muda a cada geração.
        with open(destino, "wb") as bruto:
            with gzip.GzipFile(filename="", mode="wb", fileobj=bruto, mtime=0, compresslevel=9) as comprimido:
                with io.TextIOWrapper(comprimido, encoding="utf-8", newline="\n") as texto:
                    for linha in linhas:
                        texto.write(linha + "\n")
    else:
        with open(destino, "w", encoding="utf-8", newline="\n") as texto:
            for linha in linhas:
                texto.write(linha + "\n")


def comprimir(entrada, saida):
    with open(entrada, "rb") as origem, open(saida, "wb") as bruto:
        with gzip.GzipFile(filename="", mode="wb", fileobj=bruto, mtime=0, compresslevel=9) as comprimido:
            comprimido.write(origem.read())


def png(largura, altura, pixel):
    """PNG RGB simples; pixel(x, y) -> (r, g, b)."""
    linhas = bytearray()
    for y in range(altura):
        linhas.append(0)  # sem filtro
        for x in range(largura):
            linhas.extend(pixel(x, y))

    def bloco(tipo, dados):
        return struct.pack(">I", len(dados)) + tipo + dados + struct.pack(">I", zlib.crc32(tipo + dados) & 0xFFFFFFFF)

    cabecalho = struct.pack(">IIBBBBB", largura, altura, 8, 2, 0, 0, 0)
    assinatura = bytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])
    return (assinatura + bloco(b"IHDR", cabecalho) + bloco(b"IDAT", zlib.compress(bytes(linhas), 9))
            + bloco(b"IEND", b""))


def gerar_logos(pasta, quantas):
    """Logos 640x360 (maiores que o cartão, para o app reduzir): fundo colorido e N barras brancas."""
    os.makedirs(pasta, exist_ok=True)
    for n in range(quantas):
        cor = ((n * 67) % 200 + 30, (n * 131) % 200 + 30, (n * 197) % 200 + 30)
        barras = n % 5 + 1
        largura_barra = 640 // (barras * 2 + 1)

        def pixel(x, y, cor=cor, barras=barras, lb=largura_barra):
            dentro = 120 <= y < 240 and (x // lb) % 2 == 1 and x // lb < barras * 2
            return (255, 255, 255) if dentro else cor

        with open(os.path.join(pasta, "logo-%02d.png" % n), "wb") as f:
            f.write(png(640, 360, pixel))


def main():
    parser = argparse.ArgumentParser(description="Gera listas M3U de teste.")
    sub = parser.add_subparsers(dest="comando", required=True)

    grande = sub.add_parser("grande", help="lista sintética grande")
    grande.add_argument("canais", type=int)
    grande.add_argument("saida")
    grande.add_argument("--vod", type=int, default=None, help="filmes/séries (padrão: metade dos canais)")
    grande.add_argument("--gz", action="store_true", help="grava compactado")

    gz = sub.add_parser("gz", help="compacta um arquivo")
    gz.add_argument("entrada")
    gz.add_argument("saida")

    logos = sub.add_parser("logos", help="PNGs de teste")
    logos.add_argument("pasta")
    logos.add_argument("--quantas", type=int, default=LOGOS)

    args = parser.parse_args()
    if args.comando == "gz":
        comprimir(args.entrada, args.saida)
        return 0
    if args.comando == "logos":
        gerar_logos(args.pasta, args.quantas)
        return 0

    if args.canais < 1:
        parser.error("canais precisa ser >= 1")
    vod = args.canais // 2 if args.vod is None else args.vod
    escrever_texto(args.saida, linhas_grande(args.canais, vod), args.gz)
    print("canais=%d vod=%d" % (args.canais, vod), file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
