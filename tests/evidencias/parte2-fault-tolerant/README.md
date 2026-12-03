# Parte 2 — a FAULT-TOLERANT sob falha

As mesmas falhas da [BASELINE](../parte2-baseline/README.md), agora com o IMDTravel tolerante.
Dependências `gibeonufrn/imdtravel-*:parte2`, 5 compras por cenário, uma por segundo. Execuções de
2026-12-02 (os horários dos logs estão em UTC).

## Antes e depois

A/V/B = assentos consumidos / vendas registradas / bônus creditados.

| Arquivo | Comando | BASELINE | FAULT-TOLERANT |
|---|---|---|---|
| `normal.txt` | `./cenario.sh normal` | 5 × 201, 0,38 a 0,84 s, 5/5/5 | 5 × 201, 0,54 a 0,86 s, 5/5/5 |
| `tempo.txt` | `./cenario.sh tempo` (3 s) | 5 × 201, 0,73 a 3,97 s, 5/5/5 | 5 × 201, 0,41 a 1,99 s, 5/5/5 |
| `tempo-8s.txt` | `./cenario.sh tempo 1 8` | 5 × 201, **5,01 a 8,68 s**, 5/5/5 | 5 × 201, 1,35 a 1,74 s, 5/5/5 |
| `omissao.txt` | `./cenario.sh omissao` (5 s) | 5 × 500, 1,11 a 5,11 s, **5/0/0** | 5 × 200 `SALE_UNCERTAIN`, 1,05 a 2,56 s, 5/5/0 |
| `resposta.txt` | `./cenario.sh resposta` | 4 × 201 e 1 × 500, **4 vendas com valor inválido** | 5 × 201 com a taxa válida guardada, 0,75 a 0,91 s, 5/5/5 |
| `crash.txt` | `./cenario.sh crash` (10 s) | 5 × 500, 0,45 a 0,87 s, **5/0/0** | 5 × 201, 0,47 a 0,85 s, 5/5/5 |
| `tempo-frio.txt` | `./cenario.sh tempo` num volume novo, sem nenhuma compra antes | — | 5 × 201, 0,94 a 3,65 s, 5/5/5 |

**`omissao`: por que 0 bônus.** O `/sell` não confirmou nenhuma venda. Elas ficam registradas como
`UNCERTAIN`, e bônus só é devido em venda confirmada.

**`crash`: duas contagens.** O `cenario.sh` conta os bônus assim que o Fidelity volta e mostra 0, com o aviso
"sem bônus creditado". O reenvio acontece segundos depois. A segunda contagem, acrescentada no fim
do arquivo, mostra os 5 créditos, um por compra.

## Testes

| Arquivo | Comando | Resultado |
|---|---|---|
| `propriedades.txt` | `./tests/propriedades.sh` | 61 verificações ok, 0 falharam (P1 a P7); 586 compras, a mais lenta em 4,58 s |
| `testes-sh.txt` | `./testes.sh` | 40 passaram, 0 falharam |
| `testes-unitarios.txt` | `./mvnw test` (em container; só o resumo) | 164 testes, 0 falhas |

Depois da execução de `propriedades.txt`, só mudou o texto de uma mensagem da P7 no script.

## O que isso diz sobre as propriedades

| Prop. | Evidência em `propriedades.txt` |
|---|---|
| P1 Prazo total | No pior caso (três falhas juntas, 20 compras simultâneas), 4,57 a 4,58 s |
| P2 Nenhum valor inválido | 30 compras com taxa errada: 30 × 201 com a taxa válida guardada |
| P3 No máximo um assento | Carga combinada de 200 compras: 120 assentos = 108 vendas confirmadas + 12 incertas |
| P4 Resposta honesta | Status e degradações conferidos por `cid` com o `/sales` e os logs, sem divergência |
| P5 Fidelity não essencial | Pausado, parado e em Crash: 5 × 201 em cada caso e exatamente 5 créditos |
| P6 Compra possível | Dependência lenta ou errada: 8 × 201 em cada. Valor vencido não é usado |
| P7 Falha rápida | `/sell` omisso: de 2,57 s para cerca de 10 ms com o circuito aberto, e volta sem reiniciar |

**Custo observado.** Na carga combinada, 80 das 200 compras receberam `503` por causa do circuito aberto
no `/sell`. Nenhuma delas vendeu assento.
