# Parte 2, Fase 0 — a BASELINE sob falha

Ponto de partida da Parte 2: o IMDTravel **sem tolerância a falhas** (tag `BASELINE`, commit
`0697be9`) com as dependências `gibeonufrn/imdtravel-*:parte2` e a injeção de falhas ligada.
Execução única de cada cenário, em 2026-12-02, com o `cenario.sh` (5 compras, uma por segundo).

## Resultados

| Arquivo | Comando | Status | Duração das compras | Assentos / vendas / bônus | Estrago |
|---|---|---|---|---|---|
| `normal.txt` | `./cenario.sh normal` | 5 × 201 | 0,38 a 0,84 s | 5 / 5 / 5 | Nenhum: é a referência |
| `tempo.txt` | `./cenario.sh tempo` (janela de 3 s) | 5 × 201 | 0,73 a 3,97 s | 5 / 5 / 5 | Correto, mas lento |
| `tempo-8s.txt` | `./cenario.sh tempo 1 8` | 5 × 201 | 5,01 a 8,68 s | 5 / 5 / 5 | As 5 compras passam do prazo de 5 s |
| `omissao.txt` | `./cenario.sh omissao` (janela de 5 s) | 5 × 500 | 1,11 a 5,11 s | **5 / 0 / 0** | 5 assentos vendidos sem venda registrada nem bônus |
| `resposta.txt` | `./cenario.sh resposta` | 4 × 201, 1 × 500 | 0,12 a 0,89 s | 4 / 4 / 4 | **4 vendas com valor inválido**, de R$ −2.587,70 a R$ 258.769.620.000,00 |
| `crash.txt` | `./cenario.sh crash` (janela de 10 s) | 5 × 500 | 0,45 a 0,87 s | **5 / 0 / 0** | 5 assentos vendidos sem venda registrada nem bônus |

## O que isso diz sobre as propriedades

| Prop. | Na BASELINE | Evidência |
|---|---|---|
| P1 Prazo total | Violada | `tempo-8s` (até 8,68 s) e `omissao` (5,11 s): a compra dura o que a falha durar |
| P2 Nenhum valor inválido | Violada | `resposta`: taxas −5,5116, 0, 5,5116E+5 e 5,5116E+8 aceitas com 201 e gravadas |
| P3 No máximo um assento | Não violada | Todos os cenários: nunca mais de 1 assento por compra, porque não há retry. A tolerância não pode quebrar isso |
| P4 Resposta honesta | Violada | `omissao`: responde 500 para uma venda que aconteceu, em vez de declarar a incerteza |
| P5 Fidelity não essencial | Violada | `crash`: todas as compras falham, e nenhum bônus é creditado depois que o Fidelity volta |
| P6 Compra possível | Violada | `resposta`: nenhuma compra válida foi possível. `tempo-8s`: só conclui fora do prazo |
| P7 Falha rápida | Violada | `tempo-8s` e `omissao`: cada compra espera a janela e continua chamando a dependência com falha |

**Detalhe do Crash.** A requisição que dispara a falha é *aceita* e a conexão é cortada sem
resposta (`resposta.omitida` em `crash.txt`); só as seguintes são recusadas. Nos dois casos o
bônus não é creditado ([FALHAS.md](../../../FALHAS.md)), mas para o IMDTravel são erros
diferentes, e o reenvio do P5 precisa tratar ambos.

## Como reproduzir

A tag é anterior ao `cenario.sh` e ao compose com `FAULT_*`. Por isso a imagem é construída
com o código da tag, e o compose e o script são os do `main`. Na raiz do repositório:

```bash
TMP="$(mktemp -d)"
git archive BASELINE imdtravel | tar -x -C "$TMP"
docker build -t imdtravel-imdtravel:baseline-tag "$TMP/imdtravel"
cat > "$TMP/override.yml" <<'YML'
services:
  imdtravel:
    image: imdtravel-imdtravel:baseline-tag
    build: !reset null
    pull_policy: never
YML

# Projeto separado: não mexe na stack nem no volume de vendas do projeto principal
export COMPOSE_PROJECT_NAME=p2baseline
export COMPOSE_FILE="$PWD/docker-compose.yml:$TMP/override.yml"
docker compose up -d --wait
./cenario.sh normal          # e os demais comandos da tabela, um de cada vez
docker compose down -v
unset COMPOSE_PROJECT_NAME COMPOSE_FILE
```

A única alteração nas saídas salvas foi a remoção dos códigos de cor do terminal. No
`resposta`, o erro da taxa é sorteado a cada requisição, então os valores mudam entre execuções.
