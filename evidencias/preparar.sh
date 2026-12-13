#!/usr/bin/env bash
#
# preparar.sh — coloca o sistema no ponto de partida de uma execução da Parte 3.
#
# Uso: ./evidencias/preparar.sh BASELINE|FAULT-TOLERANT
#
#   1. checkout da tag num worktree (o código das tags não é tocado);
#   2. derruba tudo e apaga os volumes;
#   3. sobe o sistema SEM falhas e faz o aquecimento (uma compra por voo e dia);
#   4. recria as dependências com TODAS as falhas de evidencias/falhas.env
#      e reinicia o IMDTravel.
#
# O procedimento é o mesmo nas duas versões; só muda o código do IMDTravel.
# Requer: git, docker compose, curl, jq.

set -euo pipefail
cd "$(dirname "$0")/.."

VERSAO="${1:-}"
case "$VERSAO" in
    BASELINE|FAULT-TOLERANT) ;;
    *) echo "uso: $0 BASELINE|FAULT-TOLERANT" >&2; exit 2 ;;
esac
for dep in git docker curl jq; do
    command -v "$dep" >/dev/null 2>&1 || { echo "falta o comando: $dep" >&2; exit 2; }
done

PORTA="${IMDTRAVEL_HOST_PORT:-8080}"
WT=".evidencias-wt/$VERSAO"

# Código da tag, sem conversão de fim de linha (o mvnw precisa de LF dentro do container).
if [ ! -d "$WT" ]; then
    git -c core.autocrlf=false worktree add --detach "$WT" "$VERSAO"
fi

export IMDTRAVEL_CONTEXT="./$WT/imdtravel"
export IMDTRAVEL_IMAGE="imdtravel-imdtravel:$(echo "$VERSAO" | tr 'A-Z' 'a-z')"

# Nenhuma falha herdada do terminal.
for v in $(env | grep -o '^FAULT_[A-Z_]*' || true); do unset "$v"; done

echo "== 1. Ponto de partida limpo, sem falhas ($VERSAO)"
docker compose down -v --remove-orphans >/dev/null 2>&1
docker compose up -d --build --wait

echo "== 2. Aquecimento: uma compra por voo e dia (usuário 'aquec')"
erros=0
for voo in IMD100 IMD200 IMD300; do
    for dia in 01 02 03 04 05 06 07; do
        codigo="$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 \
            -H 'Content-Type: application/json' \
            -d "{\"flight\":\"$voo\",\"day\":\"2026-12-$dia\",\"user\":\"aquec\"}" \
            "http://localhost:$PORTA/buyTicket")"
        [ "$codigo" = "201" ] || { erros=$(( erros + 1 )); echo "   $voo 2026-12-$dia: $codigo"; }
    done
done
[ "$erros" -eq 0 ] && echo "   21 compras, todas 201" || echo "   ATENÇÃO: $erros compra(s) sem 201 no aquecimento"

echo "== 3. Ligando todas as falhas (evidencias/falhas.env)"
set -a; . evidencias/falhas.env; set +a
docker compose up -d --force-recreate --wait airlineshub exchange fidelity
# Recriar muda os IPs; reiniciar o IMDTravel zera o cache de DNS da JVM.
docker compose restart imdtravel >/dev/null
docker compose up -d --no-deps --wait imdtravel >/dev/null

echo
echo "== Pronto"
echo "   versão: $VERSAO  commit: $(git -C "$WT" rev-parse --short HEAD)"
echo "   imagem: $(docker compose ps imdtravel --format '{{.Image}}')"
env | grep '^FAULT_' | sort | sed 's/^/   /'