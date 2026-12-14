#!/usr/bin/env python3
"""
exemplos.py — o caminho de uma compra de cada tipo pelos logs dos quatro serviços, via
X-Correlation-Id. É a evidência de "mecanismo em ação" do relatório.

  exemplos.py evidencias/resultados/FAULT-TOLERANT/rodada-2 > exemplos.txt
  exemplos.py evidencias/resultados/FAULT-TOLERANT/rodada-2 carga1797191146-0113   (só esse cid)

Para cada caso escolhe uma compra da rodada que o ilustra e imprime as linhas de log com o
mesmo cid, em ordem de tempo, num formato compacto (hora, serviço, evento e campos).
"""
import json
import os
import sys

from medir import SERVICOS, ler_jsonl, resposta_invalida

OCULTOS = ("ts", "svc", "cid", "event", "level", "logger")


def degradacoes(c):
    return (c["r"].get("degradations") or []) if isinstance(c["r"], dict) else []


def vendeu(trilha):
    """O AirlinesHub vendeu o assento: respondeu 201 ao /sell ou vendeu e omitiu a resposta."""
    return any(o.get("svc") == "airlineshub" and str(o.get("path", "")).split("?")[0] == "/sell"
               and (o.get("status") == 201 or o.get("statusOmitido") == 201
                    or o.get("event") == "resposta.omitida") for o in trilha)


# (título, filtro(compra, trilha), modo): modo "primeira", "mais_lenta" ou "mais_rapida"
CASOS = [
    ("P1: a compra mais lenta da rodada", lambda c, t: c["http"] != 0, "mais_lenta"),
    ("P3 e P4: venda incerta (Omissão no /sell): 200 com SALE_UNCERTAIN, /sell chamado uma vez",
     lambda c, t: c["http"] == 200 and "SALE_UNCERTAIN" in degradacoes(c), "primeira"),
    ("P2 e P6: taxa errada rejeitada, taxa guardada usada (Resposta no /convert)",
     lambda c, t: "RATE_CACHED" in degradacoes(c), "primeira"),
    ("P6 e P7: preço guardado usado (Tempo no /flight)",
     lambda c, t: "FLIGHT_CACHED" in degradacoes(c), "primeira"),
    ("P5: bônus pendente, creditado depois (Crash no /bonus)",
     lambda c, t: "BONUS_PENDING" in degradacoes(c), "primeira"),
    ("P7: recusa rápida com circuito aberto (a mais rápida)",
     lambda c, t: c["http"] == 503, "mais_rapida"),
    ("Sem validação: venda aceita com valor inválido (taxa errada)",
     lambda c, t: c["http"] in (200, 201) and isinstance(c["r"], dict) and "valueUSD" in c["r"]
     and resposta_invalida(c["r"]), "primeira"),
    ("Sem tolerância: respondeu 500, mas o assento foi vendido",
     lambda c, t: c["http"] == 500 and vendeu(t), "primeira"),
    ("Sem tolerância: respondeu 500 antes de vender (taxa não numérica)",
     lambda c, t: c["http"] == 500 and not vendeu(t), "primeira"),
]


def linha(o):
    extras = []
    for k, v in o.items():
        if k in OCULTOS or v is None:
            continue
        s = str(v)
        if k in ("msg", "erro") and len(s) > 120:
            s = s[:117] + "..."
        extras.append("%s=%s" % (k, s))
    return "%s  %-11s %-22s %s" % (str(o.get("ts", ""))[11:23], o.get("svc", ""), o.get("event", ""),
                                   "  ".join(extras))


def main():
    if len(sys.argv) not in (2, 3):
        sys.exit(__doc__)
    saida = sys.argv[1]
    compras = ler_jsonl(saida, "compras.jsonl")
    por_cid = {}
    for s in SERVICOS:
        for o in ler_jsonl(saida, "logs-%s.jsonl" % s):
            if isinstance(o, dict) and o.get("cid"):
                por_cid.setdefault(str(o["cid"]), []).append(o)
    for trilha in por_cid.values():
        trilha.sort(key=lambda o: str(o.get("ts", "")))

    print("# %s: %d compras, %d com log\n" % (os.path.normpath(saida), len(compras), len(por_cid)))
    if len(sys.argv) == 3:                      # só o caminho de um cid
        c = next((c for c in compras if c["cid"] == sys.argv[2]), None)
        if c is None:
            sys.exit("cid não encontrado em compras.jsonl")
        print("   cid %s  http %s  %s ms  degradações %s" % (c["cid"], c["http"], c["ms"], degradacoes(c) or "-"))
        for o in por_cid.get(c["cid"], []):
            print("   " + linha(o))
        return
    for titulo, filtro, modo in CASOS:
        candidatas = [c for c in compras if filtro(c, por_cid.get(c["cid"], []))]
        if not candidatas:
            continue
        if modo == "mais_lenta":
            achada = max(candidatas, key=lambda c: c["ms"])
        elif modo == "mais_rapida":
            achada = min(candidatas, key=lambda c: c["ms"])
        else:
            achada = candidatas[0]
        print("== %s" % titulo)
        print("   cid %s  http %s  %s ms  degradações %s"
              % (achada["cid"], achada["http"], achada["ms"], degradacoes(achada) or "-"))
        for o in por_cid.get(achada["cid"], []):
            print("   " + linha(o))
        print()


if __name__ == "__main__":
    main()
