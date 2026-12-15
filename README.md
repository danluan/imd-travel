# IMDTravel — Tolerância a Falhas

> **Status:** Parte 2 entregue na tag `FAULT-TOLERANT`. A Parte 1 continua na tag `BASELINE`.

Projeto da disciplina de Tolerância a Falhas (DIMAp/UFRN, 2026.2). Implementamos o **IMDTravel**,
que orquestra a compra de passagens chamando AirlinesHub, Exchange e Fidelity (imagens do professor).
Na `BASELINE`, uma dependência com falha derruba ou trava a compra. Na `FAULT-TOLERANT`, o
IMDTravel continua útil enquanto elas falham.

O enunciado original está em [README-ORIENTAÇÕES.md](README-ORIENTAÇÕES.md) e em `docs/`
([Parte 1](docs/parte1-especificacao.md), [Parte 2](docs/parte2-especificacao.md)).
As falhas injetadas estão em [FALHAS.md](FALHAS.md).

## Equipe

* DANIEL LUAN LOURENCO DE LIMA
* VINICIUS DANTAS RODRIGUES

## Entregas

* Link do relatório: [https://docs.google.com/document/d/184DhiQnHOJIgqBcFBzmhRHE7cKfx6oOI-LOGT0wGuGk/edit?usp=sharing](https://drive.google.com/file/d/17ixz4ehSj0RvcUxipuqeNZdqTVElOdmW/view?usp=sharing)
* Link do vídeo de apresentação: https://youtu.be/YqJMDQKIJ2Y

## Linguagem e framework

- **Java 21, Spring Boot 3.4 e Maven.** O código fica em `imdtravel/`, organizado em camadas MVC.
- **Persistência:** SQLite em `/data/sales.db`, num volume Docker nomeado.
- **Circuit breaker:** Resilience4j 2.2. As outras estratégias são código nosso.
- **Observabilidade:** log JSON (`ts, svc, cid, event, ms`), `X-Correlation-Id` propagado e `/health` com verificação real.

## Como subir

```bash
docker compose up -d --build --wait    # sobe os 4 serviços (só a porta 8080 fica exposta)
docker compose down -v                 # derruba tudo e apaga as vendas e os valores guardados
```

Use sempre `--build` ao trocar de versão. Sem ele, o Docker pode reaproveitar uma imagem antiga.

## Como testar

**Testes automatizados** (não precisam de JDK nem da stack no ar):

```bash
docker run --rm -u $(id -u):$(id -g) -e HOME=/tmp -v "$PWD/imdtravel":/w -w /w \
  eclipse-temurin:21-jdk sh ./mvnw -B test
```

Para rodar uma só classe, acrescente `-Dtest=CircuitBreakerTest` ao final.

**Testes com a stack no ar** (precisam de `curl` e `jq`; rode um de cada vez):

| Comando | O que faz |
|---|---|
| `./tests/propriedades.sh` | Demonstra P1 a P7. Sai com código diferente de 0 se algo falhar |
| `./tests/propriedades.sh P5 P7` | Demonstra só as propriedades citadas |
| `./testes.sh` | Verificações do professor, sem falhas ligadas |
| `./cenario.sh normal` | Cinco compras sem falha |
| `./cenario.sh <falha>` | Cinco compras com `tempo`, `omissao`, `resposta` ou `crash` ([TESTES-FALHAS.md](TESTES-FALHAS.md)) |

- Rode `./cenario.sh normal` antes dos outros cenários: ele guarda o preço que a compra usa
  quando o `/flight` falha. Sem isso, a compra só tolera um `/flight` lento por até 3,3 s.
- `./testes.sh --com-falhas` só vale para a `BASELINE`: ele espera `500` com o Fidelity parado, e
  agora a compra conclui com `201`.
- Para comparar com a `BASELINE`, siga
  [Como reproduzir](tests/evidencias/parte2-baseline/README.md#como-reproduzir).

## Como a compra funciona agora

As quatro chamadas continuam síncronas e na mesma ordem. Cada uma tem timeout e circuito próprios.

1. **`GET /flight`**: se falhar, usa o último preço guardado desse voo e dia. Sem preço guardado, espera
   mais pela resposta e, se ela não vier a tempo, busca o preço em segundo plano para as próximas compras.
2. **`GET /convert`**: se falhar ou vier taxa inválida, usa a última taxa válida.
3. **`POST /sell`**: chamado uma única vez. Sem confirmação legível, a venda é gravada como incerta e a compra termina aqui.
4. **Gravação local**: a venda e o bônus devido são gravados juntos.
5. **`POST /bonus`**: uma tentativa. Se falhar, o bônus é reenviado depois, em segundo plano.

Respostas do `POST /buyTicket`:

| Status | `error` | Significado | Houve venda? |
|---|---|---|---|
| `201` | — | Venda confirmada pelo AirlinesHub, com ou sem degradação | Sim |
| `200` | — | O `/sell` foi enviado e não confirmou: sem resposta, erro 5xx ou resposta ilegível (`SALE_UNCERTAIN`) | Não se sabe |
| `400` | `invalid-request` | JSON inválido ou campo vazio | Não |
| `404` | `not-found` | Voo ou dia não existe | Não |
| `409` | `sold-out` | Voo esgotado | Não |
| `500` | `internal-error` | `/flight` ou `/convert` falhou sem valor guardado, `/sell` recusou a conexão, ou erro interno | Não (*) |
| `503` | `dependency-unavailable` | Circuito aberto no `/sell`, ou no `/flight` ou `/convert` sem valor guardado | Não |
| `504` | `deadline-exceeded` | O prazo acabou antes de chamar o `/sell` | Não |

(*) Exceção, fora do modelo de falhas: se o nosso banco falhar logo depois do `/sell`, a
venda existe no AirlinesHub e o cliente recebe `500`.

## `degraded` e `degradations`

`degraded` é `true` quando a lista `degradations` tem algum valor:

| Valor | Quando aparece | O que o cliente deve entender |
|---|---|---|
| `FLIGHT_CACHED` | `/flight` falhou ou está com o circuito aberto | Comprou com o preço guardado, de no máximo 1 h |
| `RATE_CACHED` | `/convert` falhou, mandou taxa inválida ou está com o circuito aberto | Comprou com a taxa guardada, de no máximo 5 min; `rateAsOf` diz de quando ela é |
| `BONUS_PENDING` | O crédito no Fidelity não foi confirmado na hora | A compra vale; os pontos entram depois |
| `SALE_UNCERTAIN` | `/sell` não confirmou | Não se sabe se o assento foi vendido: `transactionId` é `null`, `bonus` é 0 e o status é `200` |

Os valores podem se acumular. Só `BONUS_PENDING` e `SALE_UNCERTAIN` nunca aparecem juntos.
Exemplo de `201` com as três primeiras:

```json
{
  "transactionId": "3f0c9a52-7d1e-4b8a-9c55-0e6f2a1b7d43",
  "flight": "IMD100", "day": "2026-12-01", "user": "ana",
  "valueUSD": 350.5, "valueBRL": 1920.18,
  "rate": 5.4784, "rateAsOf": "2026-12-02T13:00:00Z",
  "bonus": 350,
  "degraded": true,
  "degradations": ["FLIGHT_CACHED", "RATE_CACHED", "BONUS_PENDING"]
}
```

No `GET /sales`, cada venda tem o campo `status`: `CONFIRMED` (o AirlinesHub confirmou) ou
`UNCERTAIN` (o `/sell` não confirmou).

## Parâmetros

Todos são variáveis de ambiente, com o valor padrão no [docker-compose.yml](docker-compose.yml).
Exemplo de mudança: `BREAKER_OPEN_DURATION=5s docker compose up -d --wait`.

**P1: prazo.** No pior caso, 1 s + 1 s + 2,5 s + 0,3 s = 4,8 s, abaixo dos 5 s. Se o `/flight` usar a
espera maior (sem preço guardado), as chamadas seguintes ficam só com o que resta do prazo.

| Variável | Valor | Por quê |
|---|---|---|
| `DEADLINE_TOTAL` | `5s` | É o prazo exigido pela P1 |
| `DEADLINE_RESERVE` | `300ms` | Tempo separado para gravar e responder |
| `TIMEOUT_CONNECT` | `500ms` | Os containers estão na mesma rede. Se a conexão não abre, nada foi enviado |
| `TIMEOUT_FLIGHT` | `1s` | Sem falha, responde em dezenas de ms |
| `TIMEOUT_CONVERT` | `1s` | Idem |
| `TIMEOUT_SELL` | `2500ms` | O `/sell` leva de 300 a 900 ms. A folga é grande porque desistir cedo cria venda incerta |

**P2: taxa válida**

| Variável | Valor | Por quê |
|---|---|---|
| `RATE_MIN`, `RATE_MAX` | `5.0`, `6.0` | É a faixa do contrato do Exchange |

**P5: bônus**

| Variável | Valor | Por quê |
|---|---|---|
| `TIMEOUT_BONUS` | `2s` | Sem falha, responde em dezenas de ms. Na compra, vale o que resta do prazo, se for menor |
| `BONUS_RETRY_INITIAL` | `1s` | Uma queda curta se resolve logo |
| `BONUS_RETRY_MULTIPLIER` | `2.0` | A espera dobra (1, 2, 4, 8, 16 s) para não sobrecarregar o Fidelity |
| `BONUS_RETRY_MAX` | `30s` | Limita a espera depois de uma queda longa |
| `BONUS_POLL_INTERVAL` | `1s` | Igual à menor espera. Ler a fila é só uma consulta local |
| `BONUS_VERIFY_DELAY` | `2s` | Um Fidelity que acabou de voltar pode responder ao `/points` antes de processar o `/bonus` que estava na fila |

**P6: valores guardados**

| Variável | Valor | Por quê |
|---|---|---|
| `CACHE_RATE_MAX_AGE` | `5m` | Conta do `asOf` da taxa. Cobre um Exchange com falha por alguns minutos. A taxa anda até 0,3% a cada 10 s: em 5 min, a diferença típica fica perto de 1% e a máxima, de 9% |
| `CACHE_RATE_REFRESH_INTERVAL` | `10s` | É o passo do Exchange. Mantém a taxa nova mesmo sem vendas |
| `TIMEOUT_FLIGHT_COLD` | `3300ms` | Espera pelo `/flight` quando não há preço guardado. Deixa 1,4 s do prazo para o `/convert` e o `/sell` (até 0,9 s) |
| `TIMEOUT_FLIGHT_BACKGROUND` | `30s` | Busca do preço em segundo plano. Nenhum cliente espera por ela |
| `CACHE_FLIGHT_MAX_AGE` | `1h` | O preço de um voo e dia não muda, e quem decide se há assento é o `/sell`. O limite só protege de uma troca de catálogo |

**P7: circuitos** (um para cada chamada: `flight`, `convert`, `sell` e `bonus`)

| Variável | Valor | Por quê |
|---|---|---|
| `BREAKER_WINDOW` | `10` | Olha só as últimas 10 chamadas, para reagir rápido |
| `BREAKER_MIN_CALLS` | `5` | Uma falha isolada não abre o circuito |
| `BREAKER_FAILURE_RATE` | `50` | Em %. Com a janela e o mínimo acima, 5 falhas seguidas sempre abrem |
| `BREAKER_OPEN_DURATION` | `10s` | Dá folga à dependência e percebe a volta em pouco tempo |
| `BREAKER_HALF_OPEN_CALLS` | `3` | Número de chamadas de teste. Fecha se pelo menos 2 derem certo |

**Infraestrutura** (fixos no compose, menos `IMDTRAVEL_HOST_PORT`)

| Variável | Valor | Por quê |
|---|---|---|
| `PORT` | `8080` | Porta dentro do container |
| `IMDTRAVEL_HOST_PORT` | `8080` | Porta exposta no hospedeiro |
| `SALES_DIR` | `/data` | Pasta do SQLite, no volume `sales-data` |
| `AIRLINESHUB_URL`, `EXCHANGE_URL`, `FIDELITY_URL` | `http://airlineshub:8080`, `http://exchange:8080`, `http://fidelity:8080` | Endereço de cada serviço na rede do compose |

**Escolhas fixas** em [application.properties](imdtravel/src/main/resources/application.properties):

| Escolha | Por quê |
|---|---|
| Uma conexão com o SQLite | O SQLite aceita um escritor por vez. Com mais conexões, gravações simultâneas dão erro |
| `journal_mode=WAL` e `synchronous=NORMAL` | A gravação não espera o disco, e a fila de compras simultâneas não estoura os 5 s. **Custo:** uma queda da máquina inteira pode perder as últimas gravações. A queda só do IMDTravel não perde nada |
| 2 threads no agendador | Uma para o reenvio do bônus, outra para a renovação da taxa. Um Fidelity lento não atrasa a taxa |

## Rastreabilidade

Os números são os dos padrões no livro do Hanmer. Cada propriedade também tem a sua seção no
`tests/propriedades.sh` (por exemplo, `./tests/propriedades.sh P1`).

| Falha tolerada | Estratégia adotada (padrão do catálogo) | Onde está no código | Teste que demonstra |
|---|---|---|---|
| **P1** Prazo total | Prazo de 5 s por compra; cada chamada espera no máximo o que resta dele (*Realistic Threshold*, 19) | [`Deadline.timeoutFor`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/Deadline.java), [`PurchaseService.call`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/PurchaseService.java), [`TimeoutRequestFactory`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/client/TimeoutRequestFactory.java) | [`PurchaseDeadlineTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/PurchaseDeadlineTest.java), [`DegradedPurchaseTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/DegradedPurchaseTest.java) (`vendaIncertaDeclaraTambemOsValoresGuardadosEContinua200DentroDoPrazo`); `propriedades.sh P1` |
| **P2** Nenhum valor inválido | Taxa conferida antes de calcular, guardar ou vender (*Complete Parameter Checking*, 14) | [`RateValidator.validate`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/RateValidator.java) | [`ExchangeRateRejectionTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/client/ExchangeRateRejectionTest.java), [`RateValidatorTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/RateValidatorTest.java); `propriedades.sh P2` |
| **P3** No máximo um assento por compra | `/sell` nunca é repetido (*Limit Retries*, 35, com limite zero) | [`PurchaseService.buy`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/PurchaseService.java), [`AirlinesHubClient.sell`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/client/AirlinesHubClient.java) | [`PurchaseDeadlineTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/PurchaseDeadlineTest.java) (`sellQueNuncaRespondeDevolveVendaIncertaDentroDoPrazoSemRepetir`); `propriedades.sh P3` |
| **P4** Resposta honesta | Venda incerta e dado degradado vão marcados na resposta e no `/sales` (*Marked Data*, 56) | [`ConnectionFailures.requestNeverSent`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/client/ConnectionFailures.java), [`PurchaseService.uncertainSale`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/PurchaseService.java), [`PurchaseController.buyTicket`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/controller/PurchaseController.java) | [`AirlinesHubClientTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/client/AirlinesHubClientTest.java), [`PurchaseControllerTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/controller/PurchaseControllerTest.java) (`vendaIncertaDevolve200`); `propriedades.sh P4` |
| **P5** O Fidelity não é essencial | A falha do bônus não sai do `BonusService` (*Error Containment Barrier*, 13); o bônus fica gravado e é reenviado depois (*Deferrable Work*, 43) | [`BonusService.tryCredit`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/BonusService.java) e `processPending`, [`SaleService.recordWithBonus`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/SaleService.java) | [`BonusRecoveryTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/BonusRecoveryTest.java); `propriedades.sh P5` |
| **P6** Compra possível sob Tempo e Resposta | Troca o dado que faltou ou veio errado pelo último válido, com idade máxima (*Data Reset*, 41) | [`CacheService`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/CacheService.java), [`PurchaseService.currentOrCachedPrice`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/PurchaseService.java) e `currentOrCachedRate` | [`DegradedPurchaseTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/DegradedPurchaseTest.java), [`RateRefreshTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/RateRefreshTest.java), [`CacheRestartTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/CacheRestartTest.java); `propriedades.sh P6` |
| **P7** Falha rápida e volta sozinha | Isola a dependência que falha e a testa de tempos em tempos (*Quarantine*, 28, com o circuit breaker do Resilience4j) | [`FaultToleranceConfig.circuitBreakerRegistry`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/config/FaultToleranceConfig.java), [`PurchaseService.call`](imdtravel/src/main/java/br/ufrn/imd/imdtravel/service/PurchaseService.java) | [`CircuitBreakerTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/CircuitBreakerTest.java) (abre), [`CircuitRecoveryTest`](imdtravel/src/test/java/br/ufrn/imd/imdtravel/service/CircuitRecoveryTest.java) (volta); `propriedades.sh P7` |

## BASELINE × FAULT-TOLERANT

Cinco compras por cenário, uma por segundo, com o `cenario.sh`. "A/V/B" é assentos consumidos /
vendas registradas / bônus creditados.

| Cenário | `BASELINE` | `FAULT-TOLERANT` |
|---|---|---|
| `normal` | 5 × 201, 0,38 a 0,84 s, A/V/B 5/5/5 | 5 × 201, 0,54 a 0,86 s, A/V/B 5/5/5 |
| `tempo` (janela de 3 s) | 5 × 201, 0,73 a 3,97 s, A/V/B 5/5/5 | 5 × 201, 0,41 a 1,99 s, A/V/B 5/5/5 |
| `tempo` (janela de 8 s) | 5 × 201, **5,01 a 8,68 s** (fora do prazo), A/V/B 5/5/5 | 5 × 201, 1,35 a 1,74 s, A/V/B 5/5/5 |
| `omissao` (janela de 5 s) | 5 × 500, 1,11 a 5,11 s, A/V/B **5/0/0** | 5 × 200 (`SALE_UNCERTAIN`), 1,05 a 2,56 s, A/V/B 5/5/0: venda incerta não gera bônus |
| `resposta` | 4 × 201 e 1 × 500, 0,12 a 0,89 s, A/V/B 4/4/4, **4 vendas com valor inválido** | 5 × 201, 0,75 a 0,91 s, A/V/B 5/5/5, nenhum valor inválido |
| `crash` (janela de 10 s) | 5 × 500, 0,45 a 0,87 s, A/V/B **5/0/0** | 5 × 201, 0,47 a 0,85 s, A/V/B 5/5/5 (os bônus entram segundos depois de o Fidelity voltar) |

Evidências: [BASELINE](tests/evidencias/parte2-baseline/README.md) e
[FAULT-TOLERANT](tests/evidencias/parte2-fault-tolerant/README.md).

## Decisões e limites

- **O `/sell` nunca é repetido.** O AirlinesHub não tem chave de idempotência: repetir poderia
  vender dois assentos.
- **Venda incerta não gera bônus.** Bônus só é devido em venda confirmada. O contrato também não
  permite consultar a venda depois, então ela continua `UNCERTAIN`.
- **Bônus que pode ter chegado é conferido antes do reenvio.** São duas consultas ao `/points`,
  separadas por 2 s. Se o crédito aparecer, nada é reenviado. Só haveria crédito em dobro se o envio
  antigo fosse processado depois das duas, o que o modelo de falhas não faz.
- **Sem preço guardado e com o `/flight` mais de 3,3 s atrasado, não há venda.** A compra é recusada até
  a busca em segundo plano trazer o preço.
- **Taxa errada por mais de 5 min recusa as compras.** Preferimos não vender a usar uma taxa velha.
- **Se o próprio IMDTravel morrer entre o `/sell` e a gravação, a venda se perde aqui.** Está fora do
  modelo de falhas, e o AirlinesHub não tem como ser consultado depois.
- **O prazo conta a partir do início do atendimento.** Com centenas de compras simultâneas (acima das
  200 threads do Tomcat), a espera na fila de entrada se soma a ele.
- **O circuito não abre na primeira falha.** Até cerca de 5 compras esperam o timeout. Depois, até
  3 a cada 10 s servem de teste e podem esperar também. Com o `/sell` omisso, essas compras ficam
  incertas, e as outras recebem `503`. Na carga combinada do
  `propriedades.sh`, foram 80 recusas em 200 compras, nenhuma com assento vendido.

## Catálogo de voos

Os valores vêm do `docker-compose.yml`:

| Item | Valor |
|---|---|
| Voos | IMD100, IMD200, IMD300 |
| Preço base (USD) | 350,50 · 420,50 · 510,50 |
| Acréscimo por dia | 12,25 USD |
| Datas | 2026-12-01 a 2026-12-07 (7 dias) |
| Assentos por voo e dia | 20 |
| Câmbio inicial | 5,50 (varia até ±0,3% a cada 10 s, entre 5,00 e 6,00) |

## Parte 1: resultados da `BASELINE`

Esta seção descreve só a tag `BASELINE`, sem tolerância a falhas. Os 44 testes e os cenários
O1 a O8 são dela, não da versão atual.

| Teste | Resultado |
|---|---|
| Unitários (JUnit) | 44/44 |
| `./testes.sh` | 40/40 |
| `./testes.sh --com-falhas` | 43/43 |
| Roteiro de observação O1–O8 (`./tests/observar.sh`) | Resumo abaixo |

| Cenário | O que observamos |
|---|---|
| O1: 50 compras sequenciais | Assentos, vendas e bônus batem: 50 de cada |
| O2: 60 compras concorrentes no mesmo par | 20 × `201` e 40 × `409`; o estoque não fica negativo |
| O3: Fidelity parado | `500`, mas o assento já foi consumido e a venda não é registrada |
| O4: Fidelity congelado | A compra fica pendurada sem resposta; só conclui quando o Fidelity volta |
| O5 e O6: Exchange ou AirlinesHub parados | `500` imediato e nenhum assento perdido |
| O7: IMDTravel morto durante a carga | 20 assentos consumidos sem venda registrada |
| O8: AirlinesHub reiniciado | O estoque volta a 20, mas o `/sales` mantém as vendas |

Os detalhes estão em [tests/README.md](tests/README.md) e as evidências em `tests/evidencias/O1` a `O8`.
