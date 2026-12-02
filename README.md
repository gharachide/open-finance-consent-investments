# Open Finance Consent & Investments

[![CI](https://github.com/gharachide/open-finance-consent-investments/actions/workflows/ci.yml/badge.svg)](https://github.com/gharachide/open-finance-consent-investments/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.2-7F52FF?logo=kotlin&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F?logo=springboot&logoColor=white)
![License](https://img.shields.io/badge/licen%C3%A7a-MIT-blue)

Implementação de referência open source de uma **carteira de investimentos consolidada** sobre o Open Finance Brasil.

O investidor autoriza o compartilhamento uma vez em cada banco, e o app junta as cinco APIs de investimentos de todas
as instituições numa visão só, com o risco que nenhum banco sozinho enxerga. Cada banco só vê a própria fatia. O app vê
o todo e por isso consegue avisar, por exemplo, que o mesmo emissor comprado em dois bancos passou do limite de
R$ 250 mil do FGC. No código, esse app (a instituição receptora e iniciadora) se chama **OFCI**.

> **Status: protótipo.** Os bancos, as carteiras e os dados de mercado são simulados, e o projeto não é um produto
> em produção via Open Finance. Para receber dados de verdade, a empresa precisa ser uma instituição
> participante autorizada pelo Banco Central e cadastrada no Diretório do Open Finance, ou operar em parceria com uma.
> Nada aqui usa credenciais reais nem fala com instituições de verdade.

Por baixo da carteira está o que todo app de Open Finance precisa acertar: o **ciclo de vida do consentimento**
(Consents API v3, com máquina de estados e trilha de auditoria) e a base de segurança FAPI-BR com **mTLS de verdade**,
tokens vinculados ao certificado (RFC 8705), PAR, PKCE, `private_key_jwt` e mensagens assinadas (JWS). Na mesma base
há um módulo de pagamentos com **Pix Automático**, do consentimento recorrente à liquidação.

Os bancos são simulados por uma transmissora fictícia que segue as mesmas regras e deixa injetar as falhas que um
sandbox não deixa: banco fora do ar, revogação no app, resposta perdida, saldo insuficiente, restart do banco.

## A carteira consolidada

O investidor autoriza o compartilhamento de investimentos no Banco A e no Banco B. O OFCI lê as cinco APIs
de investimentos dos dois bancos em paralelo, via mTLS, e consolida. Saída real do [`scripts/demo.sh`](scripts/demo.sh):

```text
==> 9. Carteira consolidada: 5 APIs × 2 bancos, lidas em paralelo via mTLS
   12 posições · investido R$ 597069.98 · hoje R$ 690562.87 bruto / R$ 675366.84 líquido · rentabilidade bruta 15.7%
   por classe:
   60.6%	Renda fixa bancária	R$ 418569.10
   15.4%	Tesouro Direto	R$ 106004.67
   11.2%	Crédito privado	R$ 77589.14
   8.1%	Fundos de investimento	R$ 55779.96
   4.7%	Renda variável	R$ 32620.00
   por instituição:
   57.4%	banco-a	R$ 396097.51
   42.6%	banco-b	R$ 294465.36

==> 10. O que só a consolidação mostra
   [HIGH] R$ 302.303,50 em Banco C S.A. somando banco-a e banco-b: R$ 52.303,50 acima do limite de R$ 250.000,00 do FGC por CPF e por instituição
   [MEDIUM] Banco C S.A. concentra 45,9% da carteira (limite sugerido: 20,0%)
   [INFO] LCI Banco A 92% CDI vence em 2026-12-20
   [INFO] BANCC4 (Banco C PN) está 13,3% abaixo do custo de compra

==> 11. Simulação de rebalanceamento para o perfil moderado (não é recomendação)
   Renda fixa bancária: 60.6% → 30%  (reduzir R$ 211381.29)
   Tesouro Direto: 15.4% → 25%  (aportar R$ 66639.32)
   Fundos de investimento: 8.1% → 15%  (aportar R$ 47786.95)
   Renda variável: 4.7% → 15%  (aportar R$ 70989.86)
   antes de tudo: tirar R$ 52303.50 de Banco C S.A. para voltar ao limite do FGC

==> 12. Banco B fora do ar: a carteira sai parcial e diz o que ficou de fora
   complete: false · banco-b UNAVAILABLE · banco-a OK
   alertas de FGC: 0 (o risco some quando falta um banco)
```

### O que a funcionalidade faz

| | |
|---|---|
| **Permissões e escopos** | Agrupamento `INVESTIMENTOS` com `BANK_FIXED_INCOMES_READ`, `CREDIT_FIXED_INCOMES_READ`, `TREASURE_TITLES_READ`, `FUNDS_READ` e `VARIABLE_INCOMES_READ`. O PAR pede um escopo por API (`bank-fixed-incomes`, `funds`...), e o banco recusa o token sem a permissão **e** o escopo daquela API |
| **As cinco APIs** | `/{api}/v1/investments` (lista paginada), `/{id}` (detalhe e remuneração) e `/{id}/balances` (saldo bruto, líquido, IR e IOF). Detalhe e saldo de cada investimento são buscados em paralelo, com limite de chamadas simultâneas |
| **Consolidação resiliente** | Uma instituição fora do ar não derruba a carteira: o resultado vem `complete: false`, com a situação de cada fonte. Um 401 dispara o `GET /consents` e, se o usuário revogou no banco, a instituição sai da carteira e o consentimento vira `REJECTED` |
| **Alocação** | Por classe, instituição, emissor, indexador (CDI, Selic, IPCA, prefixado) e liquidez (diária, até 1 ano, 1 a 3 anos, mais de 3 anos) |
| **Rentabilidade** | Bruta e líquida por posição e da carteira, anualizada desde a compra, com IR e IOF que o banco informa (LCI, LCA, CRI e CRA isentos) |
| **Risco** | **FGC por emissor somando todas as instituições** (CDB, RDB, LCI, LCA e LC; debênture, CRA, fundos, ações e Tesouro não contam), concentração por emissor privado acima de 20% (Tesouro fica fora, por ser risco soberano), vencimentos nos próximos 30 dias e posições no prejuízo |
| **Rebalanceamento** | Simulação para os perfis conservador, moderado e arrojado: só sugere o que está mais de 5 pontos fora do alvo, e o ajuste do FGC vem antes de tudo |

As regras ficam no domínio, em Kotlin puro
([`PortfolioAnalysis.kt`](ofci-core/src/main/kotlin/io/github/gharachide/ofci/core/domain/investment/PortfolioAnalysis.kt)).

## A base: consentimento e segurança

**Consentimento de dados (Consents API v3)** · máquina de estados com 6 motivos de rejeição, janela de 60 minutos
para autorizar, validade de até 12 meses, `/extends` e revogação no banco percebida pelo job de sincronização ou na
próxima leitura (401 → `GET /consents`).

**Base de segurança (FAPI-BR)** · AC raiz de desenvolvimento imitando a ICP-Brasil, certificado com **CNPJ no
`otherName` 2.16.76.1.3.3**, mTLS com `client-auth: need`, tokens com `cnf.x5t#S256` (RFC 8705), PAR (RFC 9126),
PKCE S256, `private_key_jwt`, `iss` no retorno (RFC 9207) e `x-fapi-interaction-id` em toda chamada.

## Módulo de pagamentos: Pix Automático

A mesma base de consentimento e mTLS serve para iniciar pagamentos. O módulo implementa o ciclo de vida completo do
Pix Automático: o pagador autoriza uma única vez no app do banco, com teto, prazo e regras que ele mesmo aprovou e pode
revogar a qualquer momento, e o recebedor cobra a cada período. O risco operacional mora aqui: cobrança duplicada,
resposta que se perde, saldo que falta no dia, revogação descoberta depois. O exemplo da demo é uma cobrança escolar.

### Exemplo: as mensalidades da Escola Exemplo

O responsável pela Ana, pelo Pedro e pela Lia paga a escola por Pix Automático. A saída abaixo é do
[`scripts/demo.sh`](scripts/demo.sh) rodando contra a stack completa (OFCI, banco simulado e PostgreSQL):

```text
==> 1. Matrícula da Ana: o responsável autoriza o Pix Automático (mensal, teto R$ 2.000) e paga R$ 800 na hora
   recorrência AUTHORISED · Escola Exemplo · teto R$ 2000.00
   FIRST_PAYMENT M12-2026 R$ 800.00 para 2026-12-01 → ACSC   [RCVD → ACCP → ACSC]

==> 2. A escola agenda a mensalidade (D+2), mas a resposta do banco se perde (504 depois de criar o pagamento)
   SCHEDULED M12-2026 R$ 1450.00 para 2026-12-03 → SCHD   [SCHD]
   no banco: 1 pagamento com o endToEndId E12345678202612012200j929QFFtHnn. O OFCI reenviou com a mesma x-idempotency-key.

==> 3. Idempotency-Key do lado da escola
   O sistema da escola repete o mesmo pedido com a mesma chave: HTTP 200, a mesma cobrança
   HTTP 422 IDEMPOTENCY_CONFLICT · Idempotency-Key já usada com outro pedido

==> 4. O OFCI barra cobranças fora do que o responsável autorizou, antes de chegarem ao banco
   HTTP 422 CHARGE_REJECTED · ABOVE_MAXIMUM_AMOUNT · Valor 2500.00 acima do teto autorizado (2000.00)
   HTTP 422 CHARGE_REJECTED · SCHEDULE_WINDOW · Cobranças devem ser agendadas de D+2 a D+10 (pedido: 2026-12-02)
   HTTP 422 CHARGE_REJECTED · PERIOD_ALREADY_CHARGED · Já existe cobrança para o período M12-2026

==> 5. Chega o dia (relógio do banco +2): o banco liquida e avisa o OFCI por webhook
   SCHEDULED M12-2026 R$ 1450.00 para 2026-12-03 → ACSC   [SCHD → ACCP → ACSC]

==> 6. Pedro, irmão da Ana: no dia da cobrança falta saldo, a escola retenta e o Pix liquida
   SCHEDULED M12-2026 R$ 1450.00 para 2026-12-05 → RJCT SALDO_INSUFICIENTE  [SCHD → ACCP → RJCT]
   RETRY M12-2026 R$ 1450.00 para 2026-12-05 → ACSC   [RCVD → ACCP → ACSC]

==> 7. Lia, a caçula: o responsável revoga no app do banco e o agendamento é cancelado
   SCHEDULED M12-2026 R$ 1450.00 para 2026-12-09 → CANC CANCELADO_REVOGACAO_CONSENTIMENTO  [SCHD → CANC]
   recorrência REVOKED · revogada por USUARIO na DETENTORA
   HTTP 409 INVALID_CONSENT_STATE · Consentimento recorrente ... não está autorizado (REVOKED)
```

### O que está implementado

| | |
|---|---|
| **Consentimento recorrente** | `AWAITING_AUTHORISATION → AUTHORISED → REVOKED`, ou `REJECTED` com motivo. A revogação registra quem revogou e onde (`revokedBy`, `revokedFrom`). Histórico imutável de cada transição |
| **Termos autorizados** | Recebedor (CNPJ e conta), periodicidade, **teto por cobrança**, vigência, aceite de retentativa e o **primeiro pagamento** (a matrícula), cobrado na própria autorização |
| **Ciclo de vida do pagamento** | Status ISO 20022 (`RCVD`, `PDNG`, `SCHD`, `ACCP`, `ACPD`, `ACSC`, `RJCT`, `CANC`), com ordem: um webhook atrasado nunca faz o status andar para trás |
| **Regras da cobrança** | Teto, vigência, agendamento de D+2 a D+10 e uma cobrança por período. O OFCI barra antes de enviar e o banco confere de novo |
| **Retentativa** | Só para `SALDO_INSUFICIENTE`, só se o pagador aceitou, até 3 tentativas em 7 dias, herdando valor e período da original |
| **Idempotência em duas camadas** | A escola manda `Idempotency-Key` para o OFCI; o OFCI manda `x-idempotency-key` para o banco, com o mesmo `endToEndId` em todo reenvio |
| **Mensagens assinadas** | Corpo e resposta em JWS PS256 (`application/jwt`), com `aud`, `iss`, `iat` e `jti`. Erros também saem assinados |
| **Webhook + polling** | O webhook só avisa que algo mudou; o OFCI responde `202` e busca o estado com uma chamada autenticada. O polling cobre o webhook perdido |
| **Cancelamento** | A escola cancela um agendamento; revogar a recorrência cancela tudo que estava `SCHD` ou `PDNG` |


### Pix Automático por dentro

#### Os dois estados que importam

```mermaid
stateDiagram-v2
    direction LR
    state "Consentimento recorrente" as rc {
        [*] --> AWAITING_AUTHORISATION: REQUESTED
        AWAITING_AUTHORISATION --> AUTHORISED: AUTHORISED (+ matrícula)
        AWAITING_AUTHORISATION --> REJECTED: REJEITADO_USUARIO<br/>TEMPO_EXPIRADO_AUTORIZACAO
        AUTHORISED --> REVOKED: REVOKED_AT_INITIATOR (no OFCI)<br/>REVOKED_AT_TRANSMITTER (no app do banco)
    }
```

```mermaid
stateDiagram-v2
    direction LR
    [*] --> RCVD: primeiro pagamento,<br/>retentativa no dia
    [*] --> SCHD: agendado (D+2 a D+10)
    RCVD --> ACCP
    SCHD --> ACCP: chegou o dia
    SCHD --> CANC: escola cancela<br/>ou recorrência revogada
    ACCP --> ACSC: liquidado
    ACCP --> RJCT: SALDO_INSUFICIENTE, ...
    RJCT --> [*]: retentativa = novo pagamento<br/>ligado ao original
    ACSC --> [*]
    CANC --> [*]
```

Cada status tem uma **ordem** (`RCVD` 1, `PDNG`/`SCHD` 2, `ACCP` 3, `ACPD` 4, finais 5). O OFCI só aceita
avançar: se o webhook do `ACSC` chega antes do `ACCP`, o pagamento vai direto para `ACSC` e o `ACCP` atrasado é
ignorado. As regras ficam no domínio, em Kotlin puro
([`RecurringConsent.kt`](ofci-core/src/main/kotlin/io/github/gharachide/ofci/core/domain/payment/RecurringConsent.kt),
[`RecurringPayment.kt`](ofci-core/src/main/kotlin/io/github/gharachide/ofci/core/domain/payment/RecurringPayment.kt)).

#### Da matrícula à mensalidade liquidada

```mermaid
sequenceDiagram
    autonumber
    actor R as Responsável
    participant E as Escola
    participant O as OFCI (iniciadora)
    participant B as Banco do responsável

    E->>O: POST /recurring-consents (teto, mensal, matrícula R$ 800)
    O->>B: mTLS · POST /recurring-consents (JWS, token client_credentials)
    O->>B: mTLS · POST /par (scope recurring-payments consent:...)
    O-->>R: URL da tela do banco
    R->>B: autoriza uma vez (front-channel)
    B-->>O: redirect com code
    O->>B: mTLS · POST /token (code + PKCE + private_key_jwt)
    O->>B: POST /pix/recurring-payments (matrícula, token do usuário, x-idempotency-key)
    B-->>O: RCVD (JWS assinado pelo banco, conferido pelo JWKS)
    Note over E,O: todo mês
    E->>O: POST /billing/.../charges (Idempotency-Key)
    Note over O: teto, vigência, D+2..D+10, período livre?
    O->>B: POST /pix/recurring-payments (JWS, mesma chave em todo reenvio)
    B-->>O: SCHD
    Note over B: chega o dia: ACCP → ACSC
    B->>O: webhook (só "mudou", sem dados)
    O-->>B: 202
    O->>B: mTLS · GET /pix/recurring-payments/{id}
    B-->>O: ACSC
```

#### Por que cada detalhe existe

- **A resposta perdida.** O banco cria o pagamento e a resposta não chega (timeout, 5xx). Reenviar sem cuidado cobra
  duas vezes. O OFCI reenvia com a **mesma** `x-idempotency-key` e o **mesmo** `endToEndId`, com backoff. Se todas as
  tentativas falharem, a cobrança fica pendente de envio e o job de polling termina o serviço. O banco simulado tem
  uma falha injetável que cria o pagamento e devolve 504, e o teste confere que só existe um pagamento do lado de lá.
- **Recusa definitiva não é falha transitória.** Um 422 do banco na criação vira `RJCT` final com o código do banco
  como motivo, sem reenvio e sem ocupar o período, para a escola poder corrigir e cobrar de novo.
- **O webhook é só um aviso.** Ele chega sem dados e o OFCI nunca confia no corpo: responde 202 na hora e busca o
  status com uma chamada autenticada. Um webhook forjado não muda nada (há teste para isso).
- **Dois tokens.** A matrícula sai com o token do usuário, obtido na autorização. As cobranças mensais saem com o
  token de aplicação (`client_credentials`, escopo `recurring-payments`), porque o responsável não está presente.
  Se o banco não reconhecer mais o token de aplicação (restart, revogação), o OFCI pede outro e tenta uma vez.
- **Defesa em profundidade.** O OFCI barra a cobrança fora dos termos antes de ela sair, com a métrica
  `ofci_payment_blocked_total{violation}`. O banco confere as mesmas regras de novo, como um banco real faria.

## Endpoints

| Quem chama | Método | Caminho | O que faz |
|---|---|---|---|
| Investidor | `GET` | `/api/v1/investments/portfolio?profile=MODERADO` | Carteira consolidada: totais, alocações, alertas, rebalanceamento, posições e fontes |
| Responsável | `POST` | `/api/v1/recurring-consents` | Cria a recorrência e devolve a URL de autorização no banco |
| Responsável | `GET` | `/api/v1/recurring-consents/{id}` | Status, termos, histórico e pagamentos |
| Responsável | `DELETE` | `/api/v1/recurring-consents/{id}` | Revoga pelo OFCI (cancela os agendamentos) |
| Escola | `POST` | `/api/v1/billing/recurring-consents/{id}/charges` | Agenda a cobrança do período (`Idempotency-Key` obrigatório) |
| Escola | `POST` | `/api/v1/billing/charges/{id}/retry` | Retentativa de uma cobrança rejeitada por saldo |
| Escola | `POST` | `/api/v1/billing/charges/{id}/cancel` | Cancela um agendamento |
| Escola | `GET` | `/api/v1/billing/charges/{id}` | Status e histórico ISO 20022 da cobrança |
| Banco | `POST` | `/open-banking/webhook/v1/automatic-payments/v2/...` | Notificação de mudança (responde 202) |
| Usuário | `POST` | `/api/v1/consents` | Consentimento de dados (Consents v3), inclusive o agrupamento `INVESTIMENTOS` |
| Usuário | `GET` | `/api/v1/consents/{id}/history` | Trilha de auditoria do consentimento de dados |
| Usuário | `POST` | `/api/v1/consents/{id}/extends` | Renovação |
| Usuário | `GET` | `/api/v1/consents/{id}/accounts` | Prova de uso: contas lidas com o token vinculado |
| Banco | `GET` | `/api/v1/consents/callback` | `redirect_uri` das duas jornadas |

O investidor e o pagador são identificados pelo header `X-User-Cpf` (CPF) e a escola por `X-Creditor-Cnpj` (CNPJ), para manter
o foco em Open Finance. Documentação interativa em `http://localhost:8080/swagger-ui.html`. Erros seguem a RFC 9457
e estão catalogados em [`docs/errors.md`](docs/errors.md).

## Rodando

Requer Docker. Tudo sobe com um comando, inclusive a geração dos certificados:

```bash
docker compose up --build
./scripts/demo.sh        # Pix Automático, a carteira consolidada, o consentimento de dados e ataques ao mTLS
```

| Serviço | URL |
|---|---|
| API (Swagger) | http://localhost:8080/swagger-ui.html |
| Grafana | http://localhost:3000 (dashboard *OFCI · carteira consolidada, consentimento e Pix Automático*) |
| Prometheus (alertas) | http://localhost:9090/alerts |
| Tela de autorização e Diretório | http://localhost:8081 |
| Banco simulado, back-channel mTLS | https://localhost:8443 |

Só os testes, sem Docker (o PostgreSQL de teste é embutido):

```bash
./gradlew build
```

## Observabilidade

O dashboard é gerado como código ([`generate_dashboard.py`](observability/grafana/generate_dashboard.py)) e
provisionado no Grafana. As seções:

- **Investimentos**: consolidações completas e parciais, situação de cada instituição, alertas por tipo (inclusive
  FGC), posições por carteira e latência p95 de cada uma das cinco APIs.
- **Pix Automático**: recorrências ativas, taxa de liquidação, cobranças recuperadas por retentativa, barradas antes de
  sair e reenvios idempotentes; funil da recorrência; cobranças por status ISO 20022; rejeições e cancelamentos por
  motivo; tempo do envio até o estado final (p95); e como o OFCI soube da mudança (webhook ou polling).
- **Consentimento de dados**: funil, conversão, tempo até autorizar e encerramentos por motivo e por quem encerrou.
- **Segurança**: recusas por motivo (`token_cnf_mismatch`, `missing_client_certificate`, `pkce_mismatch`, `invalid_client`).
- **Transmissoras**: latência por API com **exemplars** que abrem o trace no Tempo; logs no Loki com `traceId` e
  `x-fapi-interaction-id`.

Os [alertas](observability/prometheus/alerts.yml) incluem **carteiras consolidadas incompletas**, taxa de liquidação
baixa, pico de saldo insuficiente, reenvios ao banco, polling falhando, **webhooks que pararam de chegar** (o polling
acha mudanças que nenhum webhook avisou) e cobranças barradas, além dos alertas de consentimento e segurança. Cada um
tem uma seção no [runbook](docs/runbook.md).

## Por dentro do mTLS e dos tokens vinculados ao certificado

1. `ofci-pki` gera uma **AC raiz** ("AC Raiz OFCI Dev") e emite o certificado de cliente do OFCI com o CNPJ no SAN
   `otherName` OID `2.16.76.1.3.3`, como nos certificados ICP-Brasil. Também emite o certificado de um "intruso" (outro
   CNPJ) para os testes de ataque.
2. O banco só aceita conexões na porta 8443 com certificado emitido por essa AC. No `/token` e no `/par`, confere
   que **o CNPJ do certificado é o do `client_id`**.
3. Ao emitir o token, grava `cnf: { "x5t#S256": ... }` com o thumbprint do certificado. Em cada chamada, compara com o
   certificado **da conexão**: se for outro, `401` e `mock_fapi_rejections_total{reason="token_cnf_mismatch"}`.
4. O OFCI confere, depois de cada troca e de cada refresh, que o `cnf` do token é o do **próprio** certificado.

O teste ponta a ponta prova isso com TLS real: o mesmo access token, apresentado com o certificado do intruso,
recebe `401`. Sem certificado nenhum, o handshake TLS nem completa.

## Arquitetura

```
ofci-core         Domínio e casos de uso em Kotlin puro (sem Spring). Portas para tudo que é externo.
ofci-pki          AC raiz de desenvolvimento e utilitários de certificado (BouncyCastle).
ofci-api          Spring Boot: adaptadores HTTP, cliente mTLS e JWS, webhooks, JDBC, métricas.
mock-transmitter  Banco fictício: Authorization Server FAPI-BR, Consents v3, Accounts v2, as cinco APIs de
                  investimentos e Pagamentos Automáticos, com relógio virtual e falhas injetáveis.
```

Arquitetura hexagonal: as regras de consentimento e de cobrança não sabem que existe HTTP, banco de dados ou TLS.
Detalhes que costumam passar despercebidos:

- O `state` da jornada é consumido de forma atômica (`delete ... returning`). Um callback repetido não reaproveita a
  sessão, e o primeiro pagamento tem chave de idempotência derivada do consentimento: não cobra duas vezes.
- O mesmo `redirect_uri` atende as duas jornadas; a sessão de autorização guarda o propósito (dados ou pagamento).
- Se o webhook do banco chega antes de o usuário voltar do redirect, o callback encontra a recorrência já
  `AUTHORISED` e segue sem erro.
- Tokens ficam cifrados em repouso (AES-256-GCM) e nunca aparecem em log.
- `recurring_payments` tem `unique (consent_id, idempotency_key)` e `unique (end_to_end_id)`: a idempotência também
  é garantida pelo banco de dados.

## Testes

138 testes, todos rodando no `./gradlew build` e no CI.

| Módulo | O que prova |
|---|---|
| `ofci-core` | FGC somado entre bancos, o que o FGC não cobre, concentração sem o Tesouro, alocações, liquidez, rebalanceamento, consolidação parcial e revogação no banco; transições das duas máquinas de estados, regras de cobrança e retentativa, ordem dos status, idempotência, resposta perdida, banco fora do ar, recusa definitiva, webhook antes do redirect |
| `ofci-pki` | Cadeia da AC, CNPJ no `otherName`, thumbprint |
| `mock-transmitter` | Jornada FAPI completa, token roubado, certificado de outro CNPJ, PKCE inválido, revogação no app |
| `ofci-api` | Ponta a ponta com **TLS real** e PostgreSQL: a história da escola inteira (matrícula, mensalidade, saldo insuficiente e retentativa, resposta perdida, idempotência, regras, revogação no app e pelo OFCI, recusa do pagador, cancelamento, JWS forjado, webhook forjado, banco que esquece o token), a carteira consolidada (completa, parcial com banco fora do ar, revogação no app, consentimento sem investimentos) e o consentimento de dados |

### O que rodar a demo de verdade encontrou

Com os testes verdes, rodar o `demo.sh` contra a stack completa ainda achou quatro problemas. Cada um virou teste:

1. O banco simulado contava a matrícula como cobrança do mês, e a primeira mensalidade era recusada.
2. Uma recusa definitiva do banco (422) deixava a cobrança presa como "pendente de envio" e ocupando o período.
3. Depois de um restart do banco, o token de aplicação em cache passava a dar 401 e nada se recuperava sozinho.
4. O webhook de autorização podia chegar antes do redirect do usuário, e o callback falhava com 409.

## Decisões e trade-offs

- **Pix Automático em vez de pagamento avulso.** Um Pix único termina em segundos. A recorrência obriga a tratar o que
  acontece meses depois: saldo que falta, agendamento cancelado, revogação no app, webhook perdido.
- **Consolidação parcial em vez de erro.** Se um banco cai, mostrar o que veio é melhor que não mostrar nada, mas
  a resposta diz o que ficou de fora. Isso importa: com um banco a menos, o alerta de FGC some, e a demo mostra isso.
- **Webhook e polling juntos.** O webhook dá latência baixa; o polling dá garantia. O alerta `PixWebhooksMissing`
  existe para perceber quando o banco parou de avisar, porque o polling esconde o problema.
- **Validar antes de enviar, mesmo que o banco valide de novo.** Uma cobrança barrada no OFCI não vira tráfego,
  rejeição nem atrito com o pagador, e a métrica mostra exatamente qual regra a escola está violando.
- **Profundidade em vez de abrangência.** Agregar contas e cartões de vários bancos é a parte visível de um app de
  Open Finance. O projeto troca amplitude por rigor no ciclo de vida, que é onde as coisas quebram em produção.
- **Banco simulado com as mesmas regras.** Um sandbox real exigiria certificados ICP-Brasil e cadastro no Diretório,
  e não deixa simular resposta perdida, saldo zerado ou o dia da cobrança chegando. A AC de desenvolvimento **não** é a
  ICP-Brasil: só imita o formato.

## Simplificações em relação à especificação

Os nomes de campos, status, códigos e janelas foram modelados a partir da especificação pública da API de Pagamentos
Automáticos, das APIs de investimentos e da Consents API v3 do Open Finance Brasil e das regras do Pix Automático. **O projeto não passou pela
certificação de conformidade**: confira a versão vigente da especificação antes de usá-lo como referência. O que foi
simplificado de propósito:

- Só a modalidade de Pix Automático com valor máximo por cobrança; sem valor fixo, sem valor mínimo variável e sem
  outras modalidades de pagamento (Pix avulso, agendado, sem redirecionamento).
- O webhook do banco simulado chega por HTTP simples; no ecossistema real ele também usa mTLS.
- Investimentos: os saldos usam um formato unificado nas cinco APIs (`grossAmount`, `netAmount`, `incomeTax`,
  `financialTransactionTax`...); na especificação, os nomes variam um pouco por API. O detalhe inclui o nome do emissor
  (`issuerName`) para legibilidade. O banco simulado devolve a mesma carteira de exemplo para qualquer CPF, com
  emissores, fundos e tickers fictícios e taxas de mercado fixas (CDI, Selic e IPCA são premissas da simulação).
- O FGC é calculado por CNPJ do emissor, sem agrupar conglomerados e sem o teto global por CPF. A análise é
  informativa e **não é recomendação de investimento**.
- Sem DCR/DCM no Diretório e sem CIBA. A liquidação é simulada: não há SPI nem DICT.

## Sobre

Criado por **Hara** ([@gharachide](https://github.com/gharachide)). Todo o código foi escrito do zero, com bancos e
dados simulados.

## Licença

[MIT](LICENSE). Os bancos, emissores, fundos e tickers que aparecem aqui são fictícios.
