#!/usr/bin/env python3
"""Servidor do smoke test (roda no runner do CI; o emulador acessa por 10.0.2.2).

Uso: serve.py <porta> <pasta> <arquivo-de-log>

- Serve os arquivos da pasta (a lista M3U de teste).
- /logo.png é registrada no log a cada pedido: o smoke confere que o app baixou a logo e
  que o cache evitou baixar de novo.
- /hdr.m3u8 só redireciona (302) para um stream público de teste se vier o par de cabeçalhos
  que a lista pede (User-Agent e Referer); sem eles responde 403. Cada pedido é registrado
  no log, que o smoke.sh confere para provar que o app aplicou os cabeçalhos do canal.
"""
import functools
import http.server
import sys

PORT = int(sys.argv[1])
ROOT = sys.argv[2]
LOG = sys.argv[3]

EXPECTED_UA = "DashTeste"
EXPECTED_REFERER = "http://teste.local/"
TARGET = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"


class Handler(http.server.SimpleHTTPRequestHandler):
    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/logo.png":
            with open(LOG, "a", encoding="utf-8") as f:
                f.write("logo GET" + chr(10))
        if path != "/hdr.m3u8":
            super().do_GET()
            return
        ua = self.headers.get("User-Agent", "")
        referer = self.headers.get("Referer", "")
        ok = ua == EXPECTED_UA and referer == EXPECTED_REFERER
        with open(LOG, "a", encoding="utf-8") as f:
            f.write("hdr %s ua=%r referer=%r\n" % ("OK" if ok else "NEGADO", ua, referer))
        if ok:
            self.send_response(302)
            self.send_header("Location", TARGET)
        else:
            self.send_response(403)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, fmt, *args):  # sem ruído no stdout
        pass


if __name__ == "__main__":
    handler = functools.partial(Handler, directory=ROOT)
    http.server.ThreadingHTTPServer(("127.0.0.1", PORT), handler).serve_forever()
