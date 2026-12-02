"""Converte os relatórios XML do lint em anotações do GitHub Actions.

Os logs do Actions exigem login de admin para download; as anotações são públicas
e aparecem na página do build. Limite do GitHub: 10 erros e 10 avisos por passo.
"""
import glob
import os
import xml.etree.ElementTree as ET

MAX_PER_LEVEL = 10


def escape(text: str) -> str:
    return text.replace("%", "%25").replace("\r", "").replace("\n", "%0A")


def escape_prop(text: str) -> str:
    return escape(text).replace(":", "%3A").replace(",", "%2C")


def main() -> None:
    workspace = os.environ.get("GITHUB_WORKSPACE", os.getcwd())
    reports = glob.glob("**/build/reports/lint-results*.xml", recursive=True)
    if not reports:
        print("::warning title=Lint::Nenhum relatório XML de lint encontrado")
        return

    issues = {"error": [], "warning": []}
    for report in reports:
        for issue in ET.parse(report).getroot().iter("issue"):
            level = "error" if issue.get("severity") in ("Error", "Fatal") else "warning"
            loc = issue.find("location")
            path = loc.get("file", "") if loc is not None else ""
            line = loc.get("line", "") if loc is not None else ""
            if path.startswith(workspace):
                path = os.path.relpath(path, workspace)
            issues[level].append((path, line, f"{issue.get('id')}: {issue.get('message')}"))

    print(f"Lint: {len(issues['error'])} erro(s), {len(issues['warning'])} aviso(s)")
    for level in ("error", "warning"):
        for path, line, message in issues[level][:MAX_PER_LEVEL]:
            props = f"title={escape_prop('Lint')}"
            if path:
                props += f",file={escape_prop(path)}"
            if line:
                props += f",line={line}"
            print(f"::{level} {props}::{escape(message)}")


if __name__ == "__main__":
    main()
