#!/usr/bin/env python3
"""
medir.py — carga e medidas da Parte 3. O mesmo procedimento para a BASELINE e a FAULT-TOLERANT.

  medir.py executar --saida DIR [opções]   carga + coleta + resumo
  medir.py resumir  --saida DIR            refaz o resumo a partir dos arquivos já salvos em DIR

Só usa a biblioteca padrão do Python 3. A coleta usa `docker compose`: rode na raiz do
repositório, com o sistema no ar (o executar.sh faz isso).
"""
import argparse
import json
import math
import os
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

VOOS = ["IMD100", "IMD200", "IMD300"]
DIAS = ["2026-12-%02d" % d for d in range(1, 8)]
PARES = [(v, d) for v in VOOS for d in DIAS]          # 21 pares, 20 assentos cada
SERVICOS = ["imdtravel", "airlineshub", "exchange", "fidelity"]
PRAZO_MS = 5000
TAXA_MIN, TAXA_MAX = 5.0, 6.0
ASSENTOS = 20


# ------------------------------------------------------------------ utilidades

def gravar(saida, nome, dado):
    with open(os.path.join(saida, nome), "w") as f:
        json.dump(dado, f, ensure_ascii=False, indent=1)


def gravar_jsonl(saida, nome, linhas):
    with open(os.path.join(saida, nome), "w") as f:
        for o in linhas:
            f.write(json.dumps(o, ensure_ascii=False) + "\n")


def carregar(saida, nome, padrao=None):
    try:
        with open(os.path.join(saida, nome)) as f:
            return json.load(f)
    except (OSError, ValueError):
        return padrao


def ler_jsonl(saida, nome):
    try:
        with open(os.path.join(saida, nome)) as f:
            return [json.loads(l) for l in f if l.strip()]
    except (OSError, ValueError):
        return []


def como_json(texto):
    try:
        return json.loads(texto)
    except (TypeError, ValueError):
        return None


def linhas_json(texto):
    for l in texto.splitlines():
        o = como_json(l)
        if isinstance(o, dict):
            yield o


# ------------------------------------------------------------------ carga

def comprar(base, n, exec_id, usuarios, timeout, t_zero):
    voo, dia = PARES[n % len(PARES)]
    usuario = "%s-u%02d" % (exec_id, n % usuarios)
    cid = "%s-%04d" % (exec_id, n)
    corpo = json.dumps({"flight": voo, "day": dia, "user": usuario}).encode()
    req = urllib.request.Request(
        base + "/buyTicket", data=corpo, method="POST",
        headers={"Content-Type": "application/json", "X-Correlation-Id": cid})
    inicio = time.monotonic()
    http, texto, erro = 0, "", None
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            http, texto = r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        http, texto = e.code, e.read().decode("utf-8", "replace")
    except Exception as e:                      # sem resposta: timeout do cliente, conexão cortada
        erro = type(e).__name__
    ms = round((time.monotonic() - inicio) * 1000)
    return {"n": n, "cid": cid, "user": usuario, "flight": voo, "day": dia,
            "t": round(inicio - t_zero, 3), "http": http, "ms": ms, "erro": erro,
            "r": como_json(texto) if texto else None}


def carga(a, saida):
    exec_id = "carga%d" % int(time.time())
    t_zero = time.monotonic()
    feitas = [0]
    trava = threading.Lock()

    def tarefa(n):
        c = comprar(a.base, n, exec_id, a.usuarios, a.timeout_cliente, t_zero)
        with trava:
            feitas[0] += 1
            if feitas[0] % 20 == 0 or feitas[0] == a.compras:
                print("   %d/%d compras respondidas (%.0f s)"
                      % (feitas[0], a.compras, time.monotonic() - t_zero), flush=True)
        return c

    with ThreadPoolExecutor(max_workers=a.concorrencia) as pool:
        futuros = []
        for n in range(a.compras):
            if a.ritmo > 0:                     # ritmo fixo: a compra n chega em n / ritmo segundos
                espera = t_zero + n / a.ritmo - time.monotonic()
                if espera > 0:
                    time.sleep(espera)
            futuros.append(pool.submit(tarefa, n))
        compras = [f.result() for f in futuros]
    info = {"exec": exec_id, "base": a.base, "compras": a.compras, "concorrencia": a.concorrencia,
            "ritmo_por_s": a.ritmo, "usuarios": a.usuarios, "timeout_cliente_s": a.timeout_cliente,
            "duracao_s": round(time.monotonic() - t_zero, 1)}
    gravar_jsonl(saida, "compras.jsonl", compras)
    gravar(saida, "execucao.json", info)
    return info, compras


# ------------------------------------------------------------------ coleta

def sh(cmd, limite):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=limite,
                              stdin=subprocess.DEVNULL).stdout
    except subprocess.TimeoutExpired:
        return ""


def interno(servico, caminho, max_time=60):
    """GET numa dependência, por dentro da rede do compose (só o IMDTravel expõe porta)."""
    return sh(["docker", "compose", "exec", "-T", "imdtravel", "curl", "-s", "--max-time",
               str(max_time), "http://%s:8080%s" % (servico, caminho)], max_time + 20)


def logs_servico(servico):
    return sh(["docker", "compose", "logs", "--no-log-prefix", servico], 180)


def http_get(url, limite=30):
    try:
        with urllib.request.urlopen(url, timeout=limite) as r:
            return r.read().decode("utf-8", "replace")
    except Exception:
        return ""


def ler_estoque():
    """Estoque e preço de cada par pelo AirlinesHub (a fonte da verdade). O /flight também
    sofre a falha de Tempo; por isso as tentativas."""
    leituras = []
    for voo, dia in PARES:
        r = None
        for _ in range(5):
            r = como_json(interno("airlineshub", "/flight?flight=%s&day=%s" % (voo, dia)))
            if isinstance(r, dict) and "seatsAvailable" in r:
                break
            r = None
            time.sleep(2)
        leituras.append({"flight": voo, "day": dia, "leitura": r})
    return leituras


def ler_creditos(usuarios, prefixo):
    """Créditos do Fidelity desta execução. Devolve (entradas, leu_todos_os_usuarios)."""
    entradas, completo = [], True
    for u in usuarios:
        r = como_json(interno("fidelity", "/points?user=%s" % u, 10))
        if isinstance(r, dict):
            entradas += [e for e in r.get("entries", []) if str(e.get("cid", "")).startswith(prefixo)]
        else:
            completo = False                      # Fidelity fora do ar nesse instante
    return entradas, completo


def ler_creditos_completo(usuarios, prefixo):
    for _ in range(10):
        entradas, completo = ler_creditos(usuarios, prefixo)
        if completo:
            break
        time.sleep(3)
    return entradas


def vendas_confirmadas(texto_logs, prefixo):
    """cids que o AirlinesHub confirmou (201 enviado ao IMDTravel). Venda cuja resposta se
    perdeu (omissão) não entra: ninguém ficou sabendo dela, então não há bônus devido."""
    return sorted({o["cid"] for o in linhas_json(texto_logs)
                   if str(o.get("cid", "")).startswith(prefixo)
                   and str(o.get("path", "")).split("?")[0] == "/sell"
                   and o.get("event") == "resposta.enviada" and o.get("status") == 201})


def coletar(a, saida, info):
    prefixo = info["exec"] + "-"
    compras = ler_jsonl(saida, "compras.jsonl")
    usuarios = sorted({c["user"] for c in compras})
    print("== Coleta (as falhas continuam ligadas; leituras com tentativas)", flush=True)
    time.sleep(3)

    gravar(saida, "estoque.json", ler_estoque())
    print("   estoque lido", flush=True)
    vendas = como_json(http_get(a.base + "/sales"))
    gravar(saida, "sales.json", vendas if isinstance(vendas, list) else [])
    print("   /sales lido", flush=True)

    devidas = vendas_confirmadas(logs_servico("airlineshub"), prefixo)
    t0 = time.monotonic()
    while True:
        entradas, _ = ler_creditos(usuarios, prefixo)
        creditados = {e.get("cid") for e in entradas}
        atingiu = all(c in creditados for c in devidas)
        espera = round(time.monotonic() - t0)
        if atingiu or espera >= a.espera_creditos:
            break
        time.sleep(3)
    print("   bônus: %d creditados de %d devidos após %d s%s"
          % (len(creditados & set(devidas)), len(devidas), espera,
             "" if atingiu else " (limite de espera atingido)"), flush=True)
    if atingiu and a.espera_duplicata > 0:
        print("   esperando %d s para ver se algum bônus se repete" % a.espera_duplicata, flush=True)
        time.sleep(a.espera_duplicata)
    entradas = ler_creditos_completo(usuarios, prefixo)
    gravar(saida, "pontos.json", {"entradas": entradas, "devidas": devidas,
                                  "espera_s": espera, "atingiu": atingiu})
    for s in SERVICOS:
        gravar_jsonl(saida, "logs-%s.jsonl" % s, list(linhas_json(logs_servico(s))))
    print("   logs salvos", flush=True)


# ------------------------------------------------------------------ resumo

def percentil(valores, p):
    v = sorted(valores)
    return v[max(0, math.ceil(p / 100 * len(v)) - 1)] if v else None


def valor_invalido(usd, brl):
    try:
        usd, brl = float(usd), float(brl)
    except (TypeError, ValueError):
        return True
    return not (usd * TAXA_MIN - 0.006 <= brl <= usd * TAXA_MAX + 0.006)


def resposta_invalida(r):
    if not isinstance(r, dict):
        return True
    taxa = r.get("rate")
    if isinstance(taxa, bool) or not isinstance(taxa, (int, float)) or not (TAXA_MIN <= taxa <= TAXA_MAX):
        return True
    return valor_invalido(r.get("valueUSD"), r.get("valueBRL"))


def resumir(saida):
    info = carregar(saida, "execucao.json", {})
    compras = ler_jsonl(saida, "compras.jsonl")
    estoque = carregar(saida, "estoque.json", [])
    vendas_todas = carregar(saida, "sales.json", [])
    pontos = carregar(saida, "pontos.json", {})
    prefixo = info.get("exec", "carga") + "-"

    res = {"execucao": info}
    res["compras_tentadas"] = len(compras)
    cod = Counter("sem resposta" if c["http"] == 0 else c["http"] for c in compras)
    res["por_codigo"] = {str(k): v for k, v in sorted(cod.items(), key=lambda kv: str(kv[0]))}
    res["concluidas_201"] = cod.get(201, 0)
    res["respondidas_200"] = cod.get(200, 0)

    corpos = [c["r"] for c in compras if c["http"] in (200, 201) and isinstance(c["r"], dict)]
    res["degradadas"] = sum(1 for r in corpos if r.get("degraded"))
    res["degradacoes"] = dict(Counter(d for r in corpos for d in (r.get("degradations") or [])))

    respondidas = [c["ms"] for c in compras if c["http"] != 0]
    res["tempo_ms"] = {
        "medio": round(sum(respondidas) / len(respondidas)) if respondidas else None,
        "p95": percentil(respondidas, 95), "max": max(respondidas) if respondidas else None,
        "sem_resposta": cod.get("sem resposta", 0)}
    eventos = sorted([(c["t"], 1) for c in compras] + [(c["t"] + c["ms"] / 1000.0, -1) for c in compras])
    atual = maximo = 0
    for _, d in eventos:                        # no empate, o fim (-1) vem antes do início (+1)
        atual += d
        maximo = max(maximo, atual)
    res["simultaneas_max"] = maximo
    res["passaram_do_prazo"] = sum(1 for c in compras if c["http"] == 0 or c["ms"] > PRAZO_MS)

    res["respostas_com_valor_invalido"] = sum(
        1 for c in compras if c["http"] in (200, 201) and c["r"] is not None
        and "valueUSD" in (c["r"] or {}) and resposta_invalida(c["r"]))

    vendas = [v for v in vendas_todas if str(v.get("correlationId", "")).startswith(prefixo)]
    incertas = sum(1 for v in vendas if v.get("status") == "UNCERTAIN")
    res["vendas"] = {"registradas": len(vendas), "confirmadas": len(vendas) - incertas, "incertas": incertas}
    res["vendas_com_valor_invalido"] = sum(1 for v in vendas if valor_invalido(v.get("valueUSD"), v.get("valueBRL")))

    lidos = [e for e in estoque if e.get("leitura")]
    res["estoque_lido"] = "%d de %d pares" % (len(lidos), len(estoque))
    consumidos = sum(ASSENTOS - e["leitura"]["seatsAvailable"] for e in lidos) if estoque else None
    res["assentos_consumidos"] = consumidos
    res["assentos_sem_venda_registrada"] = (consumidos - len(vendas)) if consumidos is not None else None

    preco = {(e["flight"], e["day"]): e["leitura"]["priceUSD"] for e in lidos if "priceUSD" in e["leitura"]}
    devidas = pontos.get("devidas", [])
    devidos_pontos = 0
    for cid in devidas:
        par = PARES[int(cid.rsplit("-", 1)[1]) % len(PARES)]
        devidos_pontos += math.floor(preco.get(par, 0))
    entradas = pontos.get("entradas", [])
    por_cid = Counter(e.get("cid") for e in entradas)
    res["bonus"] = {
        "vendas_confirmadas": len(devidas), "pontos_devidos": devidos_pontos,
        "vendas_creditadas": sum(1 for c in devidas if por_cid.get(c)),
        "pontos_creditados": sum(e.get("bonus", 0) for e in entradas),
        "creditos_repetidos": sum(1 for v in por_cid.values() if v > 1),
        "espera_s": pontos.get("espera_s"), "esgotou_a_espera": not pontos.get("atingiu", True)}

    falhas, circuitos = Counter(), Counter()
    for s in ("airlineshub", "exchange", "fidelity"):
        for o in ler_jsonl(saida, "logs-%s.jsonl" % s):
            if o.get("event") in ("falha.disparada", "falha.aplicada") \
                    and str(o.get("cid", "")).startswith(prefixo):
                falhas["%s %s %s" % (s, o.get("tipo") or str(o.get("path", "")).split("?")[0] or "?",
                                     o["event"].split(".")[1])] += 1
    for o in ler_jsonl(saida, "logs-imdtravel.jsonl"):
        if o.get("event") == "circuito.mudou":
            circuitos["%s → %s" % (o.get("nome"), o.get("para"))] += 1
    res["falhas_nos_servicos"] = dict(falhas)
    res["mudancas_de_circuito"] = dict(circuitos)
    return res


def texto(res):
    b, t, v = res["bonus"], res["tempo_ms"], res["vendas"]
    ex = res.get("execucao", {})
    linhas = [
        "Execução %s: %s compras, %s, %s s no total"
        % (ex.get("exec"), res["compras_tentadas"],
           ("ritmo fixo de %s/s" % ex["ritmo_por_s"]) if ex.get("ritmo_por_s") else
           ("concorrência fixa de %s" % ex.get("concorrencia")), ex.get("duracao_s")),
        "",
        "Compras tentadas ................................ %s" % res["compras_tentadas"],
        "Concluídas (201) ................................ %s" % res["concluidas_201"],
        "Respondidas com 200 (venda incerta) ............. %s" % res["respondidas_200"],
        "Respostas por código ............................ %s"
        % ", ".join("%s × %s" % (n, k) for k, n in res["por_codigo"].items()),
        "Compras degradadas (declararam degradação) ...... %s  %s"
        % (res["degradadas"], res["degradacoes"] or ""),
        "Tempo de resposta (ms): médio / p95 / máximo .... %s / %s / %s"
        % (t["medio"], t["p95"], t["max"]),
        "Máximo de compras simultâneas ................... %s" % res["simultaneas_max"],
        "Compras que passaram do prazo de 5 s ............ %s  (inclui %s sem resposta)"
        % (res["passaram_do_prazo"], t["sem_resposta"]),
        "Respostas ao cliente com valor inválido ......... %s" % res["respostas_com_valor_invalido"],
        "Vendas em /sales ................................ %s (%s confirmadas, %s incertas)"
        % (v["registradas"], v["confirmadas"], v["incertas"]),
        "Vendas com valor inválido em /sales ............. %s" % res["vendas_com_valor_invalido"],
        "Assentos consumidos (AirlinesHub) ............... %s  (estoque lido em %s)"
        % (res["assentos_consumidos"], res["estoque_lido"]),
        "Assentos consumidos sem venda registrada ........ %s" % res["assentos_sem_venda_registrada"],
        "Bônus devidos × creditados (vendas) ............. %s × %s" % (b["vendas_confirmadas"], b["vendas_creditadas"]),
        "Bônus devidos × creditados (pontos) ............. %s × %s" % (b["pontos_devidos"], b["pontos_creditados"]),
        "Bônus creditados mais de uma vez ................ %s" % b["creditos_repetidos"],
        "Espera pelos créditos ........................... %s s%s"
        % (b["espera_s"], " (limite atingido)" if b["esgotou_a_espera"] else ""),
        "",
        "Falhas que de fato atingiram as compras: %s" % (res["falhas_nos_servicos"] or "nenhuma"),
        "Mudanças de circuito: %s" % (res["mudancas_de_circuito"] or "nenhuma"),
    ]
    return "\n".join(linhas) + "\n"


def escrever_resumo(saida):
    res = resumir(saida)
    gravar(saida, "resumo.json", res)
    with open(os.path.join(saida, "resumo.txt"), "w") as f:
        f.write(texto(res))
    print(texto(res))


# ------------------------------------------------------------------ main

def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawTextHelpFormatter)
    p.add_argument("comando", choices=["executar", "resumir"])
    p.add_argument("--saida", required=True)
    p.add_argument("--base", default="http://localhost:8080")
    p.add_argument("--compras", type=int, default=200)
    p.add_argument("--concorrencia", type=int, default=8,
                   help="compras simultâneas (com --ritmo, é só o teto de threads)")
    p.add_argument("--ritmo", type=float, default=0,
                   help="compras iniciadas por segundo, independentemente de as anteriores terminarem (0 = sem ritmo)")
    p.add_argument("--usuarios", type=int, default=20)
    p.add_argument("--timeout-cliente", type=int, default=60)
    p.add_argument("--espera-creditos", type=int, default=120)
    p.add_argument("--espera-duplicata", type=int, default=35)
    a = p.parse_args()
    os.makedirs(a.saida, exist_ok=True)
    if a.comando == "executar":
        print("== Carga: %d compras, %s" % (a.compras, ("ritmo de %g/s" % a.ritmo) if a.ritmo > 0 else "concorrência %d" % a.concorrencia), flush=True)
        info, _ = carga(a, a.saida)
        coletar(a, a.saida, info)
    escrever_resumo(a.saida)


if __name__ == "__main__":
    sys.exit(main())
