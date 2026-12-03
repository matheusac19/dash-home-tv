#!/usr/bin/env python3
"""Confere a Home a partir do `uiautomator dump` (smoke test do CI).

Uso: ui_check.py <ui.xml>

As fileiras de ações, categorias e canais precisam existir, estar inteiras dentro da tela e ter
cartões. Imprime uma linha por fileira; sai com 1 se alguma falhar.
"""
import re
import sys
import xml.etree.ElementTree as ET

ROWS = (("action_row", "ações"), ("category_row", "categorias"), ("channel_row", "canais"))


def bounds(node):
    m = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", node.get("bounds", ""))
    return tuple(int(v) for v in m.groups()) if m else None


def main():
    try:
        root = ET.parse(sys.argv[1]).getroot()
    except (ET.ParseError, OSError) as e:
        print("Não consegui ler a hierarquia de telas: %s" % e)
        return 1
    nodes = list(root.iter("node"))
    if not nodes:
        print("Hierarquia de telas vazia")
        return 1
    screen = bounds(nodes[0])
    ok = True
    for row_id, label in ROWS:
        node = next((n for n in nodes if n.get("resource-id", "").endswith(":id/" + row_id)), None)
        if node is None:
            print("Fileira de %s: não encontrada" % label)
            ok = False
            continue
        b = bounds(node)
        cards = len(list(node))
        inside = b is not None and screen is not None and b[1] >= screen[1] and b[3] <= screen[3] and b[3] > b[1]
        print("Fileira de %s: posição %s, %d cartões visíveis%s" % (
            label, node.get("bounds"), cards, "" if inside else " (FORA DA TELA)"))
        if not inside or cards == 0:
            ok = False
    clipped = clipped_channel_row(nodes)
    if clipped:
        print("AVISO: " + clipped)
    print("Foco: %s" % focused_row(root))
    return 0 if ok else 1


def clipped_channel_row(nodes):
    """A fileira de canais mede ~1,94x a de categorias (132/68 dp). Bem menos que isso = cortada
    pela borda da tela (o uiautomator devolve a parte visível). Não depende da densidade."""
    def height(row_id):
        node = next((n for n in nodes if n.get("resource-id", "").endswith(":id/" + row_id)), None)
        b = bounds(node) if node is not None else None
        return b[3] - b[1] if b else 0
    channels, categories = height("channel_row"), height("category_row")
    if categories > 0 and channels < 1.8 * categories:
        return "fileira de canais cortada (altura %d, esperado ~%d): a tela é baixa para o painel" % (
            channels, round(categories * 132 / 68))
    return ""


def focused_row(root):
    """Fileira que contém a View com foco (ou o id dela, se estiver fora das fileiras)."""
    parents = {child: parent for parent in root.iter() for child in parent}
    node = next((n for n in root.iter("node") if n.get("focused") == "true"), None)
    if node is None:
        return "nenhuma View com foco"
    first_id = node.get("resource-id", "") or node.get("class", "")
    while node is not None:
        rid = node.get("resource-id", "")
        for row_id, label in ROWS:
            if rid.endswith(":id/" + row_id):
                return "fileira de " + label
        node = parents.get(node)
    return "fora das fileiras (" + first_id + ")"


if __name__ == "__main__":
    sys.exit(main())
