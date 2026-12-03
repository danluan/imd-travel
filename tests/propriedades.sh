#!/usr/bin/env bash
#
# propriedades.sh — confere as propriedades P1 a P7 da Parte 2 no sistema real.
#
# Uso:
#   ./tests/propriedades.sh              roda tudo (P1 a P7 e a carga combinada)
#   ./tests/propriedades.sh P5 P7        roda só as citadas
#   ./tests/propriedades.sh CARGA        só a carga, com as quatro falhas ao mesmo tempo
#
#   P1  prazo total: nenhuma compra passa de 5000 ms, nem com uma dependência pausada
#   P2  nenhum valor inválido respondido ou gravado
#   P3  no máximo um assento por compra
#   P4  resposta honesta: 201, 200 e degradações dizem o que de fato aconteceu
#   P5  o Fidelity não é essencial, e cada bônus é creditado exatamente uma vez
#   P6  compra possível com /flight lento ou /convert errado, sem usar dado vencido
#   P7  falha rápida e volta sozinha
#
# Antes: docker compose up -d --build --wait
#
# O script recria os containers várias vezes (liga e desliga falhas) e faz compras de verdade,
# que ficam em /sales. Não apaga volumes. No fim, ou se for interrompido, deixa os serviços no
# ar, sem falha. Não rode junto com o testes.sh nem com o cenario.sh.
#
# Cada verificação imprime "ok" ou "FALHOU" e o que foi medido. Sai com 0 só se todas passarem.
#
# Variáveis opcionais:
#   ESPERA_DUPLICATA=35   segundos de espera, depois do último bônus, para ver se algum repete
#                         (maior que BONUS_RETRY_MAX, a maior espera entre reenvios: 30 s)
#   COMPOSE_PROJECT_NAME, COMPOSE_FILE e IMDTRAVEL_HOST_PORT são respeitadas.
#
# Requer: docker compose, curl, jq (1.6 ou mais novo). Compatível com o bash 3.2 do macOS.

set -u
export LC_ALL=C   # ponto decimal nos números, qualquer que seja o idioma do terminal

uso() { sed -n '3,32p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }

PEDIDAS=""
for arg in "$@"; do
    case "$arg" in
        P[1-7]|CARGA) PEDIDAS="$PEDIDAS $arg" ;;
        -h|--help) uso 0 ;;
        *) echo "propriedade desconhecida: '$arg'" >&2; echo >&2; uso 2 ;;
    esac
done
[ -n "$PEDIDAS" ] || PEDIDAS="P1 P2 P3 P4 P5 P6 P7 CARGA"

cd "$(dirname "$0")/.." || exit 2
for c in docker curl jq; do
    command -v "$c" >/dev/null 2>&1 || { echo "falta o comando: $c" >&2; exit 2; }
done

IMDTRAVEL="${IMDTRAVEL:-http://localhost:${IMDTRAVEL_HOST_PORT:-8080}}"
ESPERA_DUPLICATA="${ESPERA_DUPLICATA:-35}"
VOO="IMD200"
DIA="2026-12-05"
ASSENTOS=300            # estoque usado nos testes, para o voo não esgotar no meio
DEPENDENCIAS="airlineshub exchange fidelity"
EXEC="prop$(date +%s)"  # prefixo dos usuários e dos cids: únicos por execução
INICIO="$(date +%s)"

# Nenhuma falha herdada do terminal: só as que cada teste liga.
for v in $(env | grep -o '^FAULT_[A-Z_]*'); do unset "$v"; done

dc() { docker compose "$@" < /dev/null; }

dc ps --status running --services 2>/dev/null | grep -qx imdtravel || {
    echo "O IMDTravel deste projeto não está no ar. Suba com: docker compose up -d --build --wait" >&2
    exit 2
}

TMP="$(mktemp -d)"
: > "$TMP/resultados"

# ------------------------------------------------------------------ serviços

religar() { for s in $DEPENDENCIAS; do dc unpause "$s"; done > /dev/null 2>&1; }

restaurar() {
    trap '' INT TERM
    # shellcheck disable=SC2046 # um pid por palavra
    kill $(jobs -p) 2>/dev/null
    printf '\nDevolvendo os serviços ao normal (recriados, sem falha)...\n'
    religar
    # shellcheck disable=SC2086 # lista de serviços
    if dc up -d --force-recreate --wait $DEPENDENCIAS > "$TMP/up.log" 2>&1 \
            && dc up -d --no-deps --force-recreate --wait imdtravel >> "$TMP/up.log" 2>&1; then
        echo "Pronto."
    else
        tail -5 "$TMP/up.log"; echo "Não voltaram. Rode: docker compose up -d --force-recreate --wait"
    fi
    rm -rf "$TMP"
}
trap restaurar EXIT
trap 'echo; echo "interrompido"; exit 130' INT
trap 'exit 143' TERM

# preparar [VAR=valor ...]: recria os quatro serviços com essas variáveis (falhas, parâmetros).
# O IMDTravel é recriado junto porque a JVM guarda o IP antigo das dependências por uns 30 s.
LIGADO="?"
preparar() {
    echo "   [preparando: ${*:-sem falha}]"
    religar
    # shellcheck disable=SC2086 # lista de serviços
    env CATALOG_SEATS="$ASSENTOS" "$@" docker compose up -d --force-recreate --wait $DEPENDENCIAS \
            > "$TMP/up.log" 2>&1 < /dev/null \
        && env "$@" docker compose up -d --no-deps --force-recreate --wait imdtravel \
            >> "$TMP/up.log" 2>&1 < /dev/null \
        || { echo "os serviços não subiram com: $*" >&2; tail -5 "$TMP/up.log" >&2; exit 1; }
    LIGADO="$*"
}

# GET numa dependência, por dentro da rede do compose. O tempo é folgado porque o /flight também
# sofre a falha de Tempo quando é lido para conferir o estoque.
interno() { dc exec -T imdtravel curl -s --max-time 40 "http://$1:8080$2"; }

estoque() { interno airlineshub "/flight?flight=$VOO&day=$DIA" | jq -r '.seatsAvailable'; }
pontos()  { interno fidelity "/points?user=$EXEC-$LOTE"; }
subiu_em() { docker inspect -f '{{.Id}} {{.State.StartedAt}}' "$(dc ps -q imdtravel)"; }

# ------------------------------------------------------------------ compras

# Um lote é um grupo de compras do mesmo usuário ($EXEC-$LOTE), com cid $EXEC-$LOTE-<n>.
lote() { LOTE="$1"; N=0; mkdir -p "$TMP/$LOTE"; }

comprar() {   # <n>: faz a compra n do lote e guarda status, duração e corpo
    local cid="$EXEC-$LOTE-$1" arq="$TMP/$LOTE/$1" r
    : > "$arq.corpo"
    r="$(curl -s --max-time 60 -o "$arq.corpo" -w '%{http_code} %{time_total}' \
        -H 'Content-Type: application/json' -H "X-Correlation-Id: $cid" \
        -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$EXEC-$LOTE\"}" "$IMDTRAVEL/buyTicket")"
    jq -Rsc --arg cid "$cid" --argjson n "$1" --arg r "$r" '($r | split(" ")) as $m
        | { n: $n, cid: $cid, http: ($m[0] | tonumber), ms: (($m[1] | tonumber) * 1000 | round),
            fim: now, r: ((fromjson? // {}) | if type == "object" then . else {} end) }' \
        "$arq.corpo" > "$arq.compra"
}

juntas() {    # <quantas>: compras simultâneas, sem esperar a resposta
    local i=0
    while [ "$i" -lt "$1" ]; do
        N=$((N + 1)); i=$((i + 1)); comprar "$N" &
    done
}

espacadas() { # <quantas> <intervalo>: uma a cada intervalo, sem esperar a anterior terminar
    local i=0
    while [ "$i" -lt "$1" ]; do juntas 1; i=$((i + 1)); sleep "$2"; done
}

# Compra até saírem 3 normais seguidas (201 sem degradação): é quantas chamadas de teste um
# circuito precisa para fechar. As compras normais guardam preço e taxa no IMDTravel. Deixa em
# DEMORA os segundos até a primeira das três. Desiste depois de 90 s.
ate_normal() {
    local t0 antes seguidas=0
    t0="$(date +%s)"
    while [ "$seguidas" -lt 3 ]; do
        antes=$(( $(date +%s) - t0 ))
        [ "$antes" -gt 90 ] && return 1
        N=$((N + 1)); comprar "$N"
        if jq -e '.http == 201 and .r.degraded == false' "$TMP/$LOTE/$N.compra" > /dev/null; then
            [ "$seguidas" = 0 ] && DEMORA=$(( $(date +%s) - t0 ))
            seguidas=$((seguidas + 1))
        else
            seguidas=0; DEMORA="mais de $antes"; sleep 1
        fi
    done
}

# Ponto de partida de quase todo teste: tudo sadio, com preço e taxa atuais guardados.
guardar_valores() {
    [ -z "$LIGADO" ] || preparar
    lote "sadio$(date +%s)"
    ate_normal || { echo "o sistema sem falha não conclui uma compra normal" >&2; exit 1; }
    PRECO="$(jq '.r.valueUSD' "$TMP/$LOTE/$N.compra")"
}

# ------------------------------------------------------------------ medição e verificação

# Junta num JSON tudo o que se sabe do lote: respostas, /sales, /points, estoque e os logs dos
# quatro serviços. Os logs somem quando o container é recriado: colete antes do preparar seguinte.
coletar() {
    local s
    wait
    cat "$TMP/$LOTE"/*.compra | jq -s 'sort_by(.n)' > "$TMP/$LOTE/compras.json"
    curl -s "$IMDTRAVEL/sales" \
        | jq --arg p "$EXEC-$LOTE-" '[.[] | select(.correlationId // "" | startswith($p))]' > "$TMP/vendas.json"
    pontos > "$TMP/pontos.json"
    jq -e '.entries' "$TMP/pontos.json" > /dev/null 2>&1 || echo null > "$TMP/pontos.json"
    for s in imdtravel $DEPENDENCIAS; do
        dc logs --no-log-prefix "$s" 2>/dev/null | jq -cR --arg p "$EXEC-$LOTE-" 'fromjson?
            | select((.cid // "" | startswith($p)) or .event == "circuito.mudou")
            | {svc, event, cid, path: (.path // "" | split("?")[0]), status, statusOmitido, dado,
               idadeMs, nome, para, variante}'
    done > "$TMP/logs.jsonl"
    jq -n --slurpfile c "$TMP/$LOTE/compras.json" --slurpfile v "$TMP/vendas.json" \
        --slurpfile p "$TMP/pontos.json" --slurpfile l "$TMP/logs.jsonl" \
        --argjson antes "${ESTOQUE_ANTES:-null}" --argjson depois "${ESTOQUE_DEPOIS:-null}" \
        '{compras: $c[0], vendas: $v[0], pontos: $p[0], logs: $l, antes: $antes, depois: $depois}' \
        > "$TMP/ctx.json"
    ESTOQUE_ANTES=""; ESTOQUE_DEPOIS=""
    echo "   compras: $(jq -r "$DEFS"' .compras | por_status' "$TMP/ctx.json")"
}

# Funções jq usadas nas verificações.
DEFS='
def lista: if length == 0 then "nenhuma" else (.[0:3] | join(", ")) + (if length > 3 then " e mais \(length - 3)" else "" end) end;
def por_status: group_by(.http) | map("\(length) × \(.[0].http)") | join(", ");
def faixa: if length == 0 then "nenhuma" else map(.ms) | "\(min) a \(max) ms" end;
def mediana: map(.ms) | sort | .[(length / 2 | floor)];
def degradacoes: [.[].r.degradations // [] | .[]] | group_by(.) | map("\(length) × \(.[0])") | join(", ");
# segundos entre o rateAsOf da taxa usada e o fim da compra
def idade_taxa: .fim - (.r.rateAsOf | sub("\\.[0-9]+Z$"; "Z") | fromdateiso8601) | floor;
def com($s): .compras | map(select(.http == $s));
def linhas($s): .vendas | map(select(.status == $s));
def por_cid: group_by(.cid) | map({key: .[0].cid, value: .}) | from_entries;
# chamadas ao /sell que o AirlinesHub recebeu, e as que de fato venderam (mesmo sem responder)
def sells: .logs | map(select(.svc == "airlineshub" and .path == "/sell" and .event == "requisicao.recebida"));
def vendeu: .logs | map(select(.svc == "airlineshub" and .path == "/sell"
    and ((.event == "resposta.enviada" and .status == 201) or (.event == "resposta.omitida" and .statusOmitido == 201))));
def confirmou: .logs | map(select(.svc == "airlineshub" and .path == "/sell" and .event == "resposta.enviada" and .status == 201));
def repetidos: group_by(.cid) | map(select(length > 1) | .[0].cid);
def consumidos: .antes - .depois;
'

# checa <prop> <descrição> <expressão jq>: a expressão recebe o ctx.json do lote e devolve
# [passou, "o que foi medido"].
checa() {
    local r
    r="$(jq -r "$DEFS $3 | if .[0] == true then \"ok\" else \"FALHOU\" end + \"|\" + (.[1] | tostring)" \
        "$TMP/ctx.json" 2>&1)"
    case "$r" in
        "ok|"*)     registra "$1" ok "$2" "${r#*|}" ;;
        "FALHOU|"*) registra "$1" FALHOU "$2" "${r#*|}" ;;
        *)          registra "$1" FALHOU "$2" "não foi possível medir: $r" ;;
    esac
}

registra() {  # <prop> <ok|FALHOU> <descrição> <medido>
    echo "$1 $2" >> "$TMP/resultados"
    if [ -t 1 ]; then
        if [ "$2" = ok ]; then printf '   \033[32mok\033[0m     '; else printf '   \033[31mFALHOU\033[0m '; fi
    else
        printf '   %-6s ' "$2"
    fi
    printf '%s  %s: %s\n' "$1" "$3" "$4"
}

secao() { printf '\n== %s\n' "$*"; }
passo() { printf '\n -- %s\n' "$*"; }

checa_prazo() {
    checa P1 "nenhuma compra acima de 5000 ms${1:+ $1}" '.compras
        | [all(.http != 0 and .ms <= 5000), "\(length) compras, \(faixa)"]'
}

checa_valores() {
    checa P2 "toda resposta tem taxa numérica em [5,0; 6,0] e valueBRL = valueUSD × taxa" '
        .compras | map(select(.http == 201 or .http == 200))
        | [length > 0 and all(.r | (.rate | type) == "number" and .rate >= 5 and .rate <= 6
              and ((.valueUSD * .rate - .valueBRL) | fabs) < 0.006),
           "\(length) respostas, taxa de \(map(.r.rate) | min) a \(map(.r.rate) | max)"]'
    checa P2 "toda linha de /sales tem valor dentro da faixa e igual ao respondido" '
        (.compras | por_cid) as $c | .vendas
        | [length > 0 and all(.valueBRL >= .valueUSD * 5 - 0.006 and .valueBRL <= .valueUSD * 6 + 0.006
              and .valueBRL == $c[.correlationId][0].r.valueBRL),
           "\(length) linhas, valueBRL de \(map(.valueBRL) | min) a \(map(.valueBRL) | max)"]'
}

checa_assento_por_cid() {
    checa P3 "cada compra chama o /sell no máximo uma vez e consome no máximo um assento" '
        [(sells | length) > 0 and (sells | repetidos | length) == 0 and (vendeu | repetidos | length) == 0,
         "\(sells | length) chamadas, \(vendeu | length) assentos; compras com mais de um: \((sells | repetidos) + (vendeu | repetidos) | unique | lista)"]'
}

# Toda venda gravada consumiu um assento, e nenhum assento foi consumido sem venda gravada.
checa_assentos_exatos() {
    checa P3 "assentos consumidos = vendas confirmadas + incertas" '
        [consumidos > 0 and consumidos == (.vendas | length) and consumidos == (vendeu | length),
         "\(consumidos) assentos (estoque \(.antes) → \(.depois)), \(linhas("CONFIRMED") | length) confirmadas + \(linhas("UNCERTAIN") | length) incertas"]'
}

checa_honestidade() {
    checa P4 "201 se e somente se há uma linha CONFIRMED com o cid e o AirlinesHub confirmou" '
        (com(201) | map(.cid) | sort) as $a | (linhas("CONFIRMED") | map(.correlationId) | sort) as $b
        | (confirmou | map(.cid) | sort) as $c
        | [$a == $b and $a == $c, "\($a | length) respostas 201, \($b | length) linhas, \($c | length) confirmações do AirlinesHub"]'
    checa P4 "200 se e somente se há uma linha UNCERTAIN com o cid e SALE_UNCERTAIN declarado" '
        (com(200) | map(.cid) | sort) as $a | (linhas("UNCERTAIN") | map(.correlationId) | sort) as $b
        | (.compras | map(select(.r.degradations // [] | index("SALE_UNCERTAIN")) | .cid) | sort) as $c
        | [$a == $b and $a == $c, "\($a | length) respostas 200, \($b | length) linhas, \($c | length) declarações"]'
    checa P4 "compra recusada (nem 201 nem 200) não vendeu nem deixou linha" '
        (.compras | map(select(.http != 201 and .http != 200) | .cid)) as $r
        | ((vendeu | map(.cid)) + (.vendas | map(.correlationId))) as $v
        | ($r - ($r - $v)) as $erradas
        | [($erradas | length) == 0, "\($r | length) recusadas (\(.compras | map(select(.http != 201 and .http != 200)) | por_status)), com venda: \($erradas | lista)"]'
    # O que cada compra devia ter declarado sai dos logs: sem /flight respondido, o preço é o
    # guardado; sem taxa válida do Exchange, idem; sem /bonus respondido ANTES da resposta da
    # compra (a ordem das linhas do log), o bônus está pendente.
    checa P4 "as degradações declaradas são as que os logs mostram, nem mais nem menos" '
        (.logs | map(select(.cid != null)) | por_cid) as $l
        | .compras | map(select(.http == 201 or .http == 200))
        | map(. as $c | ($l[$c.cid] // []) as $g
            | ($g | map(select(.svc == "imdtravel"))) as $i
            | (($i | map(.event == "resposta.enviada" and .path == "/buyTicket") | index(true)) // ($i | length)) as $fim
            | [ (if $i[0:$fim] | any(.event == "chamada.concluida" and .path == "/flight" and .status == 200) then empty else "FLIGHT_CACHED" end),
                (if ($i[0:$fim] | any(.event == "chamada.concluida" and .path == "/convert" and .status == 200))
                    and ($g | all(.event != "falha.corrupcao")) then empty else "RATE_CACHED" end),
                (if $c.http == 200 then "SALE_UNCERTAIN"
                 elif $i[0:$fim] | any(.event == "chamada.concluida" and .path == "/bonus" and .status == 201) then empty
                 else "BONUS_PENDING" end) ] as $devidas
            | {cid, http, r, ok: (($c.r.degradations | sort) == ($devidas | sort) and $c.r.degraded == ($devidas | length > 0))})
        | [length > 0 and all(.ok), "\(length) compras, \(map(select(.r.degraded)) | length) degradadas (\(degradacoes)), divergentes: \(map(select(.ok | not) | .cid) | lista)"]'
}

checa_bonus() {
    checa P5 "exatamente um crédito por venda confirmada, com o valor certo, e nenhum a mais${1:+ ($1)}" '
        (.pontos.entries | group_by(.cid) | map({key: .[0].cid, value: .}) | from_entries) as $p
        | com(201) as $c
        | [($c | length) > 0 and ($c | all(. as $x | ($p[.cid] // []) | length == 1 and .[0].bonus == $x.r.bonus))
              and (.pontos.entries | length) == ($c | length),
           "\($c | length) vendas confirmadas, \(.pontos.entries | length) créditos no /points, \($p | length) cids distintos"]'
}

# Espera o /points ter um crédito por compra 201 do lote (até $1 segundos).
esperar_bonus() {
    local devidos tem t0
    wait
    devidos="$(cat "$TMP/$LOTE"/*.compra | jq -s 'map(select(.http == 201)) | length')"
    t0="$(date +%s)"
    while :; do
        tem="$(pontos | jq -r '.entries | length' 2>/dev/null)"
        DEMORA=$(( $(date +%s) - t0 ))
        [ "${tem:-0}" -ge "$devidos" ] 2>/dev/null && break
        [ "$DEMORA" -ge "$1" ] && break
        sleep 1
    done
    echo "   bônus creditados: ${tem:-0} de $devidos, $DEMORA s depois de o Fidelity voltar ou da última compra; esperando mais $ESPERA_DUPLICATA s para ver se algum repete"
    sleep "$ESPERA_DUPLICATA"
}

# ------------------------------------------------------------------ P1

testar_P1() {
    secao "P1 — prazo total: nenhuma compra passa de 5000 ms"
    guardar_valores
    local s http degr
    for s in $DEPENDENCIAS; do
        case "$s" in
            airlineshub) http=200; degr='["FLIGHT_CACHED","SALE_UNCERTAIN"]' ;;
            exchange)    http=201; degr='["RATE_CACHED"]' ;;
            fidelity)    http=201; degr='["BONUS_PENDING"]' ;;
        esac
        passo "$s pausado, 5 compras simultâneas"
        lote "p1$s"
        dc pause "$s" > /dev/null 2>&1
        juntas 5; wait
        dc unpause "$s" > /dev/null 2>&1
        sleep 2
        coletar
        checa_prazo "com o $s pausado"
        checa P1 "as 5 sofreram a pausa e mesmo assim responderam $http" '.compras
            | [length == 5 and all(.http == '"$http"' and .r.degradations == '"$degr"'), "\(por_status), \(degradacoes)"]'
        lote "p1volta$s"; ate_normal
    done

    passo "pior caso: /flight lento, Exchange pausado e /sell omisso; 20 compras simultâneas, as primeiras depois da subida"
    preparar FAULT_FLIGHT_P=1 FAULT_FLIGHT_TTL_SEC=12 FAULT_SELL_P=1 FAULT_SELL_TTL_SEC=12
    dc pause exchange > /dev/null 2>&1
    lote p1pior
    juntas 20; wait
    dc unpause exchange > /dev/null 2>&1
    coletar
    checa P1 "as 20 compras sofreram as três falhas, com preço e taxa guardados" '.compras
        | [length == 20 and all(.r.degradations == ["FLIGHT_CACHED", "RATE_CACHED", "SALE_UNCERTAIN"]), degradacoes]'
    checa_prazo "no pior caso"
}

# ------------------------------------------------------------------ P2

testar_P2() {
    secao "P2 — nenhum valor inválido respondido ou gravado"
    guardar_valores
    passo "/convert sempre errado; circuito desligado na prática, para toda compra receber uma taxa errada"
    preparar FAULT_CONVERT_P=1 BREAKER_MIN_CALLS=1000 BREAKER_WINDOW=1000
    lote p2
    espacadas 30 0.2
    coletar
    checa P2 "todas as compras receberam taxa errada, das quatro variantes" '
        (.logs | map(select(.event == "falha.corrupcao"))) as $f
        | [($f | map(.cid) | unique | length) == (.compras | length) and ($f | map(.variante) | unique | length) == 4,
           ($f | group_by(.variante) | map("\(length) × \(.[0].variante)") | join(", "))]'
    checa_valores
}

# ------------------------------------------------------------------ P3

testar_P3() {
    secao "P3 — no máximo um assento por compra"
    guardar_valores
    passo "/sell sempre omisso (vende e não responde): 10 compras simultâneas e mais 5 em seguida"
    preparar FAULT_SELL_P=1 FAULT_SELL_TTL_SEC=5
    lote p3omissao
    ESTOQUE_ANTES="$(estoque)"
    juntas 10; wait; juntas 5; wait
    sleep 6   # a janela fecha e o AirlinesHub registra as omissões
    ESTOQUE_DEPOIS="$(estoque)"
    coletar
    checa_assento_por_cid
    checa_assentos_exatos
    checa P3 "compra recusada com o circuito aberto não consome assento" '
        (com(503) | map(.cid)) as $r | (sells | map(.cid)) as $s
        | [($r | length) > 0 and ($r - $s) == $r, "\($r | length) respostas 503, \(($r | length) - ($r - $s | length)) chamadas ao /sell"]'

    guardar_valores
    passo "AirlinesHub pausado no meio das compras e depois solto, com as chamadas ao /sell na fila dele"
    lote p3pausa
    ESTOQUE_ANTES="$(estoque)"
    dc pause airlineshub > /dev/null 2>&1
    juntas 4; wait
    dc unpause airlineshub > /dev/null 2>&1
    sleep 5
    ESTOQUE_DEPOIS="$(estoque)"
    coletar
    checa_assento_por_cid
    checa P3 "assentos consumidos no máximo iguais às vendas gravadas" '
        [consumidos >= 0 and consumidos <= (.vendas | length) and consumidos == (vendeu | length),
         "\(consumidos) assentos (estoque \(.antes) → \(.depois)), \(.vendas | length) vendas, todas incertas: \(.vendas | all(.status == "UNCERTAIN"))"]'
}

# ------------------------------------------------------------------ P4

testar_P4() {
    secao "P4 — resposta honesta"
    guardar_valores
    passo "as quatro falhas, uma parte do tempo, e só 12 assentos: 40 compras, 4 por segundo"
    # Circuitos desligados na prática, para as compras chegarem às dependências e variarem.
    preparar BREAKER_MIN_CALLS=1000 BREAKER_WINDOW=1000 CATALOG_SEATS=12 FAULT_FLIGHT_P=0.2 FAULT_FLIGHT_TTL_SEC=2 FAULT_SELL_P=0.2 FAULT_SELL_TTL_SEC=1 \
        FAULT_CONVERT_P=0.4 FAULT_CONVERT_TTL_SEC=1 FAULT_BONUS_P=0.3 FAULT_BONUS_TTL_SEC=3
    lote p4
    espacadas 40 0.25; wait
    sleep 3   # janelas abertas fecham e o AirlinesHub registra as omissões
    coletar
    checa P4 "o cenário produziu os três casos: 201, 200 e 409 (esgotado)" '.compras
        | [(map(.http) | unique) as $s | ([201, 200, 409] - $s) == [], por_status]'
    checa_honestidade
}

# ------------------------------------------------------------------ P5

todas_201() {
    checa P5 "todas as compras deram 201 com o bônus declarado pendente" '.compras
        | [all(.http == 201 and (.r.degradations | index("BONUS_PENDING") != null)), "\(por_status), \(degradacoes)"]'
}

testar_P5() {
    secao "P5 — o Fidelity não é essencial, e cada bônus entra exatamente uma vez"
    guardar_valores

    passo "Fidelity pausado (aceita a conexão e não responde): 5 compras simultâneas"
    # O caso ambíguo: os POST /bonus ficam na fila do Fidelity e são processados na volta.
    lote p5pausado
    dc pause fidelity > /dev/null 2>&1
    juntas 5; wait
    dc unpause fidelity > /dev/null 2>&1
    esperar_bonus 120
    coletar
    todas_201
    checa_bonus "Fidelity pausado"

    passo "Fidelity parado (conexão recusada): 5 compras, uma por segundo"
    # Parar o container zera os pontos dele. Só os bônus devidos por ESTE lote (outro usuário)
    # são conferidos, e nenhum deles foi creditado antes da parada.
    lote p5volta1; ate_normal
    dc stop fidelity > /dev/null 2>&1
    lote p5parado
    espacadas 5 1; wait
    dc start fidelity > /dev/null 2>&1
    esperar_bonus 180
    coletar
    todas_201
    checa_bonus "Fidelity parado"

    passo "Crash do modelo em todo /bonus (p=1, janela de 10 s): 5 compras, uma por segundo"
    preparar FAULT_BONUS_P=1 FAULT_BONUS_TTL_SEC=10
    lote p5crash
    espacadas 5 1
    coletar
    todas_201
    # Com p=1 todo reenvio derruba o Fidelity de novo: os bônus só entram com a falha desligada.
    # O IMDTravel também é recriado aqui: os pendentes precisam sobreviver no volume.
    preparar
    esperar_bonus 120
    coletar
    checa_bonus "Crash, com o IMDTravel recriado no meio"
}

# ------------------------------------------------------------------ P6

recusadas_sem_vender() {   # <o que venceu> <nome do dado no log>
    checa P6 "$1: as compras são recusadas sem vender" '
        (.logs | map(select(.event == "cache.vencido" and (.dado | startswith("'"$2"'"))))) as $v
        | [(.compras | all(.http >= 500 and .ms <= 5000)) and (.vendas | length) == 0 and (sells | length) == 0
              and ($v | map(.cid) | unique | length) == (.compras | length),
           "\(.compras | por_status), idade de \($v | map(.idadeMs) | min) a \($v | map(.idadeMs) | max) ms, \(sells | length) chamadas ao /sell, \(.vendas | length) vendas"]'
}

# Voo que só existe nesta execução: o IMDTravel não pode ter o preço dele guardado.
voo_novo() {   # <sufixo> <janela do /flight em s>
    VOO="FRIO$1${EXEC#prop}"
    preparar CATALOG_FLIGHTS="IMD200,$VOO" CATALOG_BASE_PRICES="420.50,300.00" \
        FAULT_FLIGHT_P=1 FAULT_FLIGHT_TTL_SEC="$2"
}

testar_P6_frio() {
    local voo_padrao="$VOO"
    passo "/flight sempre lento (janela de 3 s) num voo nunca comprado, sem preço guardado: 5 compras, uma por segundo"
    voo_novo a 3
    lote p6frio
    espacadas 5 1; wait
    PRECO="$(interno airlineshub "/flight?flight=$VOO&day=$DIA" | jq '.priceUSD')"
    coletar
    checa P6 "todas 201, dentro do prazo e com o preço real ($PRECO)" '.compras
        | [all(.http == 201 and .ms <= 5000 and .r.valueUSD == '"$PRECO"'), "\(por_status), \(faixa), \(degradacoes)"]'

    passo "/flight sempre lento (janela de 8 s) num voo nunca comprado: uma compra por segundo até dar certo"
    # Aqui a primeira compra não tem como terminar no prazo. O preço chega depois, em segundo plano.
    voo_novo b 8
    lote p6friolento
    local t0 d
    t0="$(date +%s)"
    while :; do
        N=$((N + 1)); comprar "$N"; d=$(( $(date +%s) - t0 ))
        jq -e '.http == 201' "$TMP/$LOTE/$N.compra" > /dev/null && break
        [ "$d" -gt 60 ] && break
        sleep 1
    done
    juntas 3; wait
    coletar
    checa P6 "o preço chega em segundo plano: recusadas sem vender, depois 201 com o preço guardado, em até 30 s" '
        (.vendas | map(.correlationId)) as $v | (.compras | map(.http == 201) | index(true)) as $k
        | [$k != null and '"$d"' <= 30 and (.compras[:$k] | all(.http >= 500 and .ms <= 5000 and (.cid as $c | $v | index($c)) == null))
              and (.compras[$k:] | length == 4 and all(.http == 201 and (.r.degradations | index("FLIGHT_CACHED")) != null)),
           "\(.compras[:$k] | por_status) antes da primeira 201, '"$d"' s; depois \(.compras[$k:] | por_status), \(.compras[$k:] | degradacoes)"]'
    VOO="$voo_padrao"
}

testar_P6() {
    secao "P6 — compra possível sob Tempo e Resposta, sem usar dado vencido"
    guardar_valores
    passo "/flight sempre lento (janela de 8 s): 8 compras"
    preparar FAULT_FLIGHT_P=1 FAULT_FLIGHT_TTL_SEC=8
    lote p6flight
    espacadas 8 0.5
    coletar
    checa P6 "todas 201 com o preço guardado, igual ao preço real ($PRECO)" '.compras
        | [all(.http == 201 and (.r.degradations | index("FLIGHT_CACHED") != null) and .r.valueUSD == '"$PRECO"'),
           "\(por_status), \(degradacoes), preço \(map(.r.valueUSD) | unique | map(tostring) | join(", "))"]'

    guardar_valores
    passo "/convert sempre errado: 8 compras, com a idade máxima da taxa em 60 s"
    preparar FAULT_CONVERT_P=1 CACHE_RATE_MAX_AGE=60s
    lote p6convert
    espacadas 8 0.5
    coletar
    checa P6 "todas 201 com a última taxa válida, de no máximo 60 s" '
        .compras | map(select(.r.rateAsOf != null) | idade_taxa) as $i
        | [all(.http == 201 and (.r.degradations | index("RATE_CACHED") != null) and .r.rate >= 5 and .r.rate <= 6)
              and ($i | length) == length and ($i | max) <= 60,
           "\(por_status), \(degradacoes), taxa de \($i | min) a \($i | max) s antes (rateAsOf)"]'

    passo "idade máxima reduzida para 8 s, com o Exchange pausado"
    # Taxa nova a cada segundo: com o passo normal, de 10 s, ela já poderia nascer vencida.
    preparar EXCHANGE_TICK_S=1 CACHE_RATE_MAX_AGE=8s CACHE_FLIGHT_MAX_AGE=8s
    lote p6base; ate_normal
    dc pause exchange > /dev/null 2>&1
    lote p6nova
    juntas 1; coletar
    checa P6 "taxa ainda dentro da idade é usada" '
.compras
        | [all(.http == 201 and .r.degradations == ["RATE_CACHED"] and idade_taxa <= 8),
           "\(por_status), \(degradacoes), taxa de \(map(select(.r.rateAsOf != null) | idade_taxa | tostring) | join(", ")) s antes (rateAsOf)"]'
    sleep 9
    lote p6taxavencida
    juntas 3; coletar
    recusadas_sem_vender "taxa vencida" taxa
    dc unpause exchange > /dev/null 2>&1

    passo "idade máxima reduzida para 8 s, com o AirlinesHub pausado"
    lote p6base2; ate_normal
    dc pause airlineshub > /dev/null 2>&1
    sleep 9
    lote p6precovencido
    juntas 3; wait
    dc unpause airlineshub > /dev/null 2>&1
    sleep 2
    coletar
    recusadas_sem_vender "preço vencido" "preco|"

    passo "idade máxima reduzida para 8 s, com o /convert sempre errado"
    preparar FAULT_CONVERT_P=1 CACHE_RATE_MAX_AGE=8s
    sleep 9
    lote p6erradavencida
    ESTOQUE_ANTES="$(estoque)"
    espacadas 4 0.5; wait
    ESTOQUE_DEPOIS="$(estoque)"
    coletar
    recusadas_sem_vender "taxa errada e guardada vencida" taxa
    checa P6 "o estoque não mudou" '[consumidos == 0, "\(.antes) → \(.depois)"]'

    testar_P6_frio
}

# ------------------------------------------------------------------ P7

# Espera o circuito $1 abrir (até 10 s), pelo log do IMDTravel.
esperar_abrir() {
    local i=0
    while [ "$i" -lt 20 ]; do
        dc logs --no-log-prefix --tail 200 imdtravel 2>/dev/null | jq -R 'fromjson?
            | select(.event == "circuito.mudou" and .nome == "'"$1"'") | .para' | tail -1 | grep -q OPEN && return 0
        i=$((i + 1)); sleep 0.5
    done
    return 1
}

# Com a falha já ligada: 5 compras simultâneas (o mínimo para o circuito decidir) e, com ele
# aberto, mais 10 em 3 s. O circuito fica 10 s aberto, então nenhuma das 10 é chamada de teste.
abrir_circuito() {   # <circuito>
    lote "p7$1"
    juntas 5; wait
    esperar_abrir "$1" || echo "   aviso: o circuito $1 não abriu"
    espacadas 10 0.3; wait
}

checa_circuito() {   # <circuito> <serviço> <caminho> <máximo em ms com o circuito aberto>
    checa P7 "$3: com o circuito aberto, as compras respondem em até $4 ms" '
        (.compras | map(select(.n <= 5))) as $a | (.compras | map(select(.n > 5 and .n <= 15))) as $d
        | [($d | all(.http != 0 and .ms <= '"$4"')) and ($d | mediana) < ($a | mediana),
           "antes \($a | faixa) (\($a | por_status)), depois \($d | faixa) (\($d | por_status))"]'
    checa P7 "$3: com o circuito aberto, o $2 não recebe chamadas das compras" '
        (.logs | map(select(.svc == "'"$2"'" and .path == "'"$3"'" and .event == "requisicao.recebida") | .cid)) as $r
        | (.compras | map(select(.n <= 5) | .cid)) as $a | (.compras | map(select(.n > 5 and .n <= 15) | .cid)) as $d
        | [($d - $r) == $d and ($a - $r) == [],
           "\(($a | length) - ($a - $r | length)) chamadas nas \($a | length) compras antes, \(($d | length) - ($d - $r | length)) nas \($d | length) depois"]'
}

checa_volta() {      # <descrição> <máximo em s>; compara com SUBIU, medido antes da falha
    local r=ok
    lote "p7volta$(date +%s)"
    ate_normal || r=FALHOU
    [ "$DEMORA" -le "$2" ] 2>/dev/null || r=FALHOU
    [ "$(subiu_em)" = "$SUBIU" ] || r=FALHOU
    registra P7 "$r" "$1: volta ao normal sozinho, sem reiniciar o IMDTravel" \
        "primeira de 3 compras normais seguidas $DEMORA s depois de a dependência estar no ar (limite $2 s), mesmo processo do IMDTravel: $([ "$(subiu_em)" = "$SUBIU" ] && echo sim || echo não)"
}

testar_P7() {
    secao "P7 — falha rápida e volta sozinha"
    guardar_valores
    passo "/sell sempre omisso"
    preparar FAULT_SELL_P=1 FAULT_SELL_TTL_SEC=3
    SUBIU="$(subiu_em)"
    abrir_circuito sell
    # Falha persistente: mais 25 s de compras, para contar quantas ainda chegam ao AirlinesHub.
    espacadas 50 0.5; wait
    sleep 3
    coletar
    checa_circuito sell airlineshub /sell 500
    checa P7 "/sell: na falha persistente só chegam as chamadas de teste (no máximo 3 a cada 10 s)" '
        (.compras | map(select(.n > 15) | .cid)) as $p | (sells | map(.cid)) as $s
        | (($p | length) - ($p - $s | length)) as $q
        | [$q <= 9, "\($q) chamadas em \($p | length) compras durante 25 s; mediana das compras: \(.compras | map(select(.n > 15)) | mediana) ms"]'
    env CATALOG_SEATS="$ASSENTOS" docker compose up -d --no-deps --force-recreate --wait airlineshub > /dev/null 2>&1 < /dev/null
    # O AirlinesHub novo pode ter outro IP: até 30 s de cache de DNS da JVM, mais 10 s de circuito.
    checa_volta "AirlinesHub recriado sem a falha" 60
    LIGADO=""

    passo "Exchange pausado"
    SUBIU="$(subiu_em)"
    dc pause exchange > /dev/null 2>&1
    abrir_circuito convert
    dc unpause exchange > /dev/null 2>&1
    sleep 1
    coletar
    checa_circuito convert exchange /convert 1500
    checa_volta "Exchange solto" 30

    passo "Fidelity pausado"
    dc pause fidelity > /dev/null 2>&1
    abrir_circuito bonus
    # O log do reenvio em segundo plano usa o mesmo cid da compra: conta antes de ele recomeçar.
    dc unpause fidelity > /dev/null 2>&1
    sleep 1
    coletar
    checa_circuito bonus fidelity /bonus 1500
    checa_volta "Fidelity solto" 30

    passo "/flight sempre lento (janela de 20 s)"
    preparar FAULT_FLIGHT_P=1 FAULT_FLIGHT_TTL_SEC=20
    SUBIU="$(subiu_em)"
    abrir_circuito flight
    coletar
    checa_circuito flight airlineshub /flight 1500
    env CATALOG_SEATS="$ASSENTOS" docker compose up -d --no-deps --force-recreate --wait airlineshub > /dev/null 2>&1 < /dev/null
    checa_volta "AirlinesHub recriado sem a falha" 60
    LIGADO=""
}

# ------------------------------------------------------------------ carga combinada

testar_CARGA() {
    secao "Carga combinada — as quatro falhas ao mesmo tempo, 200 compras, 4 por segundo"
    guardar_valores
    preparar FAULT_FLIGHT_P=0.08 FAULT_FLIGHT_TTL_SEC=4 FAULT_SELL_P=0.02 FAULT_SELL_TTL_SEC=2 \
        FAULT_CONVERT_P=0.3 FAULT_CONVERT_TTL_SEC=1 FAULT_BONUS_P=0.1 FAULT_BONUS_TTL_SEC=4
    lote carga
    ESTOQUE_ANTES="$ASSENTOS"   # acabou de ser recriado
    local i=0
    while [ "$i" -lt 50 ]; do juntas 4; i=$((i + 1)); sleep 1; done
    wait
    sleep 3
    ESTOQUE_DEPOIS="$(estoque)"
    esperar_bonus 240
    coletar
    echo "   requisições atingidas pelas falhas: $(jq -r '.logs | map(select(.event == "falha.aplicada")) | group_by(.svc + .path)
        | map("\(length) no \(.[0].svc)") | join(", ")' "$TMP/ctx.json"); degradações: $(jq -r "$DEFS"' .compras | degradacoes' "$TMP/ctx.json")"
    checa_prazo "na carga"
    checa_valores
    checa_assento_por_cid
    checa_assentos_exatos
    checa_honestidade
    checa P5 "nenhuma venda confirmada pelo AirlinesHub virou erro por causa do Fidelity" '
        (com(201) | map(.cid)) as $a | (confirmou | map(.cid)) as $c
        | [($c | length) > 0 and ($c - $a) == [], "\($c | length) confirmadas, \($c - $a | length) sem 201; \(com(201) | map(select(.r.degradations | index("BONUS_PENDING"))) | length) com o bônus pendente na resposta"]'
    checa_bonus "na carga"
}

# ------------------------------------------------------------------ execução e resumo

echo "Execução $EXEC, imagem do IMDTravel: $(docker inspect -f '{{.Config.Image}}' "$(dc ps -q imdtravel)")"
for p in $PEDIDAS; do "testar_$p"; done

secao "Todas as compras desta execução"
cat "$TMP"/*/*.compra | jq -s '{compras: .}' > "$TMP/ctx.json"
echo "   compras: $(jq -r "$DEFS"' .compras | por_status' "$TMP/ctx.json")"
checa_prazo "em nenhum dos testes acima"

secao "Resumo"
sort "$TMP/resultados" | awk '{ t[$1]++; if ($2 == "ok") ok[$1]++ }
    END { for (p in t) printf "   %s  %d de %d verificações ok%s\n", p, ok[p], t[p], (ok[p] == t[p] ? "" : "  <-- FALHOU") }' | sort
FALHAS="$(grep -c FALHOU "$TMP/resultados")"
echo "   total: $(grep -c ' ok$' "$TMP/resultados") ok, $FALHAS falharam, em $(( $(date +%s) - INICIO )) s"
[ "$FALHAS" = 0 ]
