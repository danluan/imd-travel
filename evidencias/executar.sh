#!/usr/bin/env bash
#
# executar.sh — uma execução completa da Parte 3 contra uma das versões.
#
# Uso: ./evidencias/executar.sh BASELINE|FAULT-TOLERANT [rodada]
#
#   1. preparar.sh: sobe a versão, aquece e liga TODAS as falhas (evidencias/falhas.env);
#   2. medir.py: dispara as compras, coleta o estado dos serviços e calcula as medidas
#      (parâmetros em evidencias/parametros.env, os mesmos para as duas versões);
#   3. descer.sh: derruba tudo e apaga os volumes.
#
# Saída em evidencias/resultados/<VERSAO>/rodada-<N>/: resumo.txt e resumo.json (as medidas),
# compras.jsonl, sales.json, estoque.json, pontos.json, logs-<serviço>.jsonl, e cópias dos
# parâmetros usados. Se algo falhar no meio, o sistema fica no ar para investigação:
# ./evidencias/descer.sh derruba.
#
# Requer: git, docker compose, curl, jq (preparar.sh) e python3.

set -euo pipefail
cd "$(dirname "$0")/.."

VERSAO="${1:-}"
case "$VERSAO" in
    BASELINE|FAULT-TOLERANT) ;;
    *) echo "uso: $0 BASELINE|FAULT-TOLERANT [rodada]" >&2; exit 2 ;;
esac
command -v python3 >/dev/null 2>&1 || { echo "falta o comando: python3" >&2; exit 2; }

RODADA="${2:-1}"
SAIDA="evidencias/resultados/$VERSAO/rodada-$RODADA"
if [ -e "$SAIDA/resumo.txt" ]; then
    echo "já existe $SAIDA/resumo.txt: use outro número de rodada ou apague a pasta" >&2
    exit 2
fi
mkdir -p "$SAIDA"

set -a; . evidencias/parametros.env; set +a

echo "######## $VERSAO, rodada $RODADA"
./evidencias/preparar.sh "$VERSAO" 2>&1 | tee "$SAIDA/preparar.txt"
cp evidencias/falhas.env evidencias/parametros.env "$SAIDA/"
git -C ".evidencias-wt/$VERSAO" rev-parse HEAD > "$SAIDA/commit.txt"

python3 evidencias/medir.py executar --saida "$SAIDA" \
    --base "http://localhost:${IMDTRAVEL_HOST_PORT:-8080}" \
    --compras "$COMPRAS" --ritmo "$RITMO" --concorrencia "$CONCORRENCIA" --usuarios "$USUARIOS" \
    --timeout-cliente "$TIMEOUT_CLIENTE" --espera-creditos "$ESPERA_CREDITOS" \
    --espera-duplicata "$ESPERA_DUPLICATA" 2>&1 | tee "$SAIDA/execucao.txt"

./evidencias/descer.sh
echo "Resultado em $SAIDA/resumo.txt"
