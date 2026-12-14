#!/usr/bin/env python3
"""
comparar.py — tabela BASELINE × FAULT-TOLERANT (seção 3.3 da especificação da Parte 3).

  comparar.py [--raiz evidencias/resultados] [--rodadas 1,2,3] [--saida arquivo.md]

Lê os resumo.json de cada versão (pastas rodada-<N>). Com mais de uma rodada, cada célula
mostra a mediana e, entre parênteses, o menor e o maior valor.
"""
import argparse
import json
import os
import re
import statistics

VERSOES = ["BASELINE", "FAULT-TOLERANT"]


def codigo(r, c):
    return r["por_codigo"].get(c, 0)


def janelas(r, tipo):
    return sum(n for k, n in r["falhas_nos_servicos"].items() if k.split()[1] == tipo and k.endswith("disparada"))


def atingidas(r, tipo):
    return sum(n for k, n in r["falhas_nos_servicos"].items() if k.split()[1] == tipo and k.endswith("aplicada"))


LINHAS = [
    ("Compras tentadas", lambda r: r["compras_tentadas"]),
    ("Concluídas (201)", lambda r: r["concluidas_201"]),
    ("Respondidas com 200 (venda incerta)", lambda r: r["respondidas_200"]),
    ("Respostas 409", lambda r: codigo(r, "409")),
    ("Respostas 500", lambda r: codigo(r, "500")),
    ("Respostas 502", lambda r: codigo(r, "502")),
    ("Respostas 503", lambda r: codigo(r, "503")),
    ("Respostas 504", lambda r: codigo(r, "504")),
    ("Sem resposta", lambda r: codigo(r, "sem resposta")),
    ("Tempo médio (ms)", lambda r: r["tempo_ms"]["medio"]),
    ("Tempo p95 (ms)", lambda r: r["tempo_ms"]["p95"]),
    ("Tempo máximo (ms)", lambda r: r["tempo_ms"]["max"]),
    ("Máximo de compras simultâneas", lambda r: r["simultaneas_max"]),
    ("Compras que passaram do prazo de 5 s", lambda r: r["passaram_do_prazo"]),
    ("Respostas ao cliente com valor inválido", lambda r: r["respostas_com_valor_invalido"]),
    ("Vendas com valor inválido em /sales", lambda r: r["vendas_com_valor_invalido"]),
    ("Assentos consumidos sem venda registrada", lambda r: r["assentos_sem_venda_registrada"]),
    ("Bônus devidos (vendas confirmadas)", lambda r: r["bonus"]["vendas_confirmadas"]),
    ("Bônus creditados (vendas)", lambda r: r["bonus"]["vendas_creditadas"]),
    ("Bônus creditados mais de uma vez", lambda r: r["bonus"]["creditos_repetidos"]),
    ("Compras que declararam degradação", lambda r: r["degradadas"]),
]
EXPOSICAO = [
    ("Tempo (/flight): janelas abertas / requisições atingidas", "tempo"),
    ("Omissão (/sell)", "omissao"),
    ("Resposta (/convert)", "resposta"),
    ("Crash (/bonus)", "crash"),
]


def resumos(raiz, versao, rodadas):
    out = []
    base = os.path.join(raiz, versao)
    if not os.path.isdir(base):
        return out
    for d in sorted(os.listdir(base)):
        m = re.fullmatch(r"rodada-(\d+)", d)
        if m and (not rodadas or m.group(1) in rodadas):
            try:
                with open(os.path.join(base, d, "resumo.json")) as f:
                    out.append(json.load(f))
            except (OSError, ValueError):
                pass
    return out


def celula(valores):
    v = [x for x in valores if x is not None]
    if not v:
        return "—"
    med = statistics.median(v)
    med = int(med) if float(med).is_integer() else round(med, 1)
    if len(v) == 1 or min(v) == max(v):
        return str(med)
    return "%s (%s–%s)" % (med, min(v), max(v))


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--raiz", default="evidencias/resultados")
    p.add_argument("--rodadas", default="")
    p.add_argument("--saida", default="")
    a = p.parse_args()
    rodadas = [r for r in a.rodadas.split(",") if r]
    dados = {v: resumos(a.raiz, v, rodadas) for v in VERSOES}
    n = {v: len(dados[v]) for v in VERSOES}

    linhas = ["Rodadas usadas: BASELINE %d, FAULT-TOLERANT %d. Células: mediana (menor–maior)." % (n[VERSOES[0]], n[VERSOES[1]]), "",
              "| Medida | BASELINE | FAULT-TOLERANT |", "|---|---|---|"]
    for nome, f in LINHAS:
        linhas.append("| %s | %s | %s |" % ((nome,) + tuple(celula([f(r) for r in dados[v]]) for v in VERSOES)))
    linhas += ["", "Exposição às falhas (igual nos parâmetros, sorteada em cada execução):", "",
               "| Falha | BASELINE | FAULT-TOLERANT |", "|---|---|---|"]
    for nome, tipo in EXPOSICAO:
        linhas.append("| %s | %s |" % (nome, " | ".join(
            "%s / %s" % (celula([janelas(r, tipo) for r in dados[v]]), celula([atingidas(r, tipo) for r in dados[v]]))
            for v in VERSOES)))
    texto = "\n".join(linhas) + "\n"
    print(texto)
    if a.saida:
        with open(a.saida, "w") as f:
            f.write(texto)


if __name__ == "__main__":
    main()
