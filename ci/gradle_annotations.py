"""Publica erros do Gradle/Kotlin de um log como anotações do GitHub Actions.

Uso: python3 ci/gradle_annotations.py build.log [outro.log ...]

Os logs do Actions exigem login de admin; as anotações são públicas.
Extrai:
- erros do compilador Kotlin ("e: file:///caminho/Arquivo.kt:12:5 mensagem"),
- o bloco "* What went wrong:" do Gradle (até "* Try:"),
- testes que falharam (XMLs do JUnit em **/build/test-results/).
Limite do GitHub: 10 erros por passo, então manda primeiro os mais específicos.
"""
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

MAX = 10
KOTLIN_ERROR = re.compile(r"^e: (?:file://)?(?P<path>[^:]+\.kts?):(?P<line>\d+):(?P<col>\d+) (?P<msg>.*)$")


def escape(text: str) -> str:
    return text.replace("%", "%25").replace("\r", "").replace("\n", "%0A")


def escape_prop(text: str) -> str:
    return escape(text).replace(":", "%3A").replace(",", "%2C")


def main(paths: list[str]) -> None:
    workspace = os.environ.get("GITHUB_WORKSPACE", os.getcwd())
    kotlin, gradle = [], []
    for path in paths:
        if not os.path.exists(path):
            continue
        lines = open(path, encoding="utf-8", errors="replace").read().splitlines()
        block = None
        for line in lines:
            m = KOTLIN_ERROR.match(line.strip())
            if m:
                file = m["path"]
                if file.startswith(workspace):
                    file = os.path.relpath(file, workspace)
                kotlin.append((file, m["line"], m["col"], m["msg"]))
                continue
            if line.startswith("* What went wrong:"):
                block = []
                continue
            if block is not None:
                if line.startswith("* Try:") or line.startswith("* Exception is:"):
                    gradle.append("\n".join(block).strip())
                    block = None
                else:
                    block.append(line)
        if block:
            gradle.append("\n".join(block).strip())

    tests = []
    for report in glob.glob("**/build/test-results/**/*.xml", recursive=True):
        try:
            root = ET.parse(report).getroot()
        except ET.ParseError:
            continue
        for case in root.iter("testcase"):
            failure = case.find("failure")
            if failure is None:
                failure = case.find("error")
            if failure is not None:
                name = f"{case.get('classname', '').rsplit('.', 1)[-1]} > {case.get('name')}"
                tests.append((name, (failure.get("message") or failure.text or "")[:1500]))

    sent = 0
    for name, msg in tests:
        if sent >= MAX:
            break
        print(f"::error title={escape_prop('Teste: ' + name)}::{escape(msg)}")
        sent += 1
    for file, line, col, msg in kotlin:
        if sent >= MAX:
            break
        print(f"::error title=Kotlin,file={escape_prop(file)},line={line},col={col}::{escape(msg)}")
        sent += 1
    for text in dict.fromkeys(gradle):  # sem repetição, na ordem
        if sent >= MAX:
            break
        print(f"::error title=Gradle::{escape(text[:4000])}")
        sent += 1
    if sent == 0:
        print("::warning title=Gradle::Nenhum erro reconhecido no log")


if __name__ == "__main__":
    main(sys.argv[1:])
