# Runbook

Um passo a passo para cada alerta de [`observability/prometheus/alerts.yml`](../observability/prometheus/alerts.yml).
Comece sempre pelo dashboard **OFCI · carteira consolidada, consentimento e Pix Automático** no Grafana (http://localhost:3000).

## ConsentConversionLow

Menos de 50% dos consentimentos iniciados foram autorizados nos últimos 30 minutos.

1. No painel *Encerramentos por motivo*, veja o que cresceu: `CUSTOMER_MANUALLY_REJECTED` (o usuário recusou) ou `CONSENT_EXPIRED` (abandonou a tela do banco).
2. Se for uma instituição só, abra *Chamadas por resultado* e filtre por ela: erros em `fapi.par` ou `consents:create` impedem o usuário de chegar à tela do banco.
3. Se a conversão caiu em todos os bancos depois de um deploy, revise as permissões pedidas: pedir dados demais é a causa mais comum de recusa.

## ConsentAuthorisationExpiring

Consentimentos passaram 60 minutos em `AWAITING_AUTHORISATION` e viraram `REJECTED / CONSENT_EXPIRED` (rejectedBy `ASPSP`).

1. Veja *Tempo até autorizar (p95)*. Se ele está subindo, a jornada no banco está lenta ou confusa.
2. Procure no Loki por `consent.create` seguido de nenhum `authorization.validate-state` para o mesmo `consentId`: indica redirect quebrado (o usuário autoriza, mas não volta).

## RevocationsAtTransmitterSpike

Usuários estão revogando no app do banco, e o OFCI descobre depois (evento `REVOKED_AT_TRANSMITTER`).

1. Não é falha técnica: é sinal de produto. Cruze com a data de alguma mudança no OFCI.
2. Confirme que o job de sincronização está saudável ([ConsentSyncFailing](#consentsyncfailing)); sem ele, a revogação só é percebida na próxima leitura.

## ConsentSyncFailing

O job que consulta `GET /consents/{id}` nas transmissoras está falhando. Sem ele, o OFCI pode exibir um consentimento como ativo depois de revogado no banco.

1. Logs: `{app="ofci-api"} |~ "(?i)ciclo de vida|sincroniz"`.
2. Se o erro for de token (`invalid_client`), verifique a validade do certificado de cliente e a chave registrada no JWKS.
3. Se for de rede ou TLS, veja [TransmitterHighErrorRate](#transmitterhigherrorrate).

## PixSettlementRateLow

Menos de 80% das cobranças Pix Automático que chegaram a um estado final na última hora liquidaram (`ACSC`).

1. No painel *Rejeições e cancelamentos por motivo*, veja qual motivo cresceu. `SALDO_INSUFICIENTE` é do pagador e tem retentativa; qualquer outro motivo costuma ser problema nosso ou do banco.
2. Se a queda é numa instituição só, filtre *Cobranças por status (ISO 20022)* por ela e confira [TransmitterHighErrorRate](#transmitterhigherrorrate).
3. Rejeições por `CANCELADO_REVOGACAO_CONSENTIMENTO` não são falha: o responsável revogou a recorrência no app do banco.

## PixInsufficientFundsSpike

Muitas cobranças rejeitadas por saldo insuficiente.

1. É esperado perto do dia do vencimento. O que importa é a recuperação: veja o indicador *Recuperadas por retentativa*.
2. Confirme que a escola está pedindo retentativa (`POST /api/v1/billing/charges/{id}/retry`) dentro da janela de 7 dias e com no máximo 3 tentativas. Fora disso o OFCI barra a cobrança com `RETRY_NOT_ALLOWED`.
3. Lembre que só há retentativa se o responsável aceitou isso na autorização (`retryAccepted`).

## PixSubmissionRetrying

O OFCI recebeu timeout ou 5xx ao enviar cobranças e está reenviando.

1. O reenvio é seguro: ele usa a mesma `x-idempotency-key` e o mesmo `endToEndId`, então o banco devolve o pagamento já criado em vez de cobrar duas vezes.
2. Cobranças que esgotaram as tentativas ficam sem `externalId` e são reenviadas pelo job de polling. Procure no Loki: `{app="ofci-api"} |= "PENDING_SUBMISSION"`.
3. Se persistir, trate como indisponibilidade do banco ([TransmitterHighErrorRate](#transmitterhigherrorrate)).

## PixPaymentSyncFailing

O job que consulta `GET /pix/recurring-payments/{id}` e reenvia cobranças pendentes está falhando.

1. Sem ele, um webhook perdido deixa a cobrança com status antigo, e uma cobrança não enviada nunca sai.
2. Logs: `{app="ofci-api"} |~ "(?i)pagamento|polling"`.
3. Erro `invalid_client` ou `insufficient_scope`: confira o token `client_credentials` com escopo `recurring-payments`.

## PixWebhooksMissing

O polling encontra mudanças de status, mas nenhum webhook foi processado.

1. O banco não está alcançando `/open-banking/webhook/v1/automatic-payments/v2/...`. Confira a URL de webhook registrada (no mock, `OFCI_WEBHOOK_BASE_URL`).
2. No mock, o contador `mock_webhooks_total{outcome="failed"}` confirma do lado do banco.
3. Nada se perde enquanto o polling funciona; só a latência sobe (veja *Tempo do envio até o fim (p95)*).

## PixChargesBlocked

O OFCI barrou cobranças antes de enviá-las ao banco, porque estavam fora dos termos que o responsável autorizou.

1. O rótulo `violation` diz qual regra: `ABOVE_MAXIMUM_AMOUNT` (acima do teto), `OUTSIDE_VALIDITY`, `SCHEDULE_WINDOW` (fora de D+2 a D+10), `PERIOD_ALREADY_CHARGED` ou `RETRY_NOT_ALLOWED`.
2. É quase sempre um bug no sistema de cobrança da escola, como reajuste da mensalidade acima do teto ou agendamento duplicado. Avise o cliente.

## InvestmentConsolidationDegraded

Mais de 10% das carteiras consolidadas nos últimos 30 minutos saíram sem alguma instituição.

1. No painel *Situação por instituição*, veja quem está falhando e como. `UNAVAILABLE` é a API do banco fora do ar ou lenta; `CONSENT_ENDED` é o usuário revogando no app do banco (sinal de produto, não falha técnica).
2. Para `UNAVAILABLE`, abra *APIs de investimentos · latência p95* e veja se o problema é numa API só (por exemplo `funds:balances`) ou em todas. Confira [TransmitterHighErrorRate](#transmitterhigherrorrate).
3. A resposta da API traz `complete: false` e a lista `sources`. Garanta que o app mostra ao usuário que a carteira está incompleta: sem todos os bancos, o alerta de FGC pode não aparecer.
4. No banco simulado, a falha se reproduz com `POST /admin/{banco}/faults/investments-unavailable?enabled=true`.

## CertificateBoundTokenMisuse

**Crítico.** A transmissora recebeu um access ou refresh token do OFCI por uma conexão mTLS com **outro certificado** (`token_cnf_mismatch`). O token vazou, mas não foi aceito: o vínculo da RFC 8705 cumpriu o papel dele.

1. Abra o log da recusa no Loki (`{app="mock-transmitter"} |= "Token vinculado"`); ele traz o `x-fapi-interaction-id` e o banco.
2. Revogue os consentimentos afetados (`DELETE /api/v1/consents/{id}`), o que apaga os tokens.
3. Investigue por onde o token saiu: logs, proxy, ferramenta de APM. O OFCI guarda tokens cifrados com AES-256-GCM e nunca os registra em log.

## FapiRejectionsHigh

Muitas requisições recusadas pela transmissora por um mesmo motivo.

| reason | O que significa |
|---|---|
| `missing_client_certificate` | Chamada ao back-channel sem certificado de cliente |
| `invalid_client` | `client_assertion` (private_key_jwt) inválida ou certificado de outro CNPJ |
| `invalid_request` | Request object do PAR mal assinado ou com claims erradas |
| `pkce_mismatch` | `code_verifier` não bate com o `code_challenge` |
| `token_cnf_mismatch` | Ver [CertificateBoundTokenMisuse](#certificateboundtokenmisuse) |

Se começou depois de uma rotação de chaves ou de certificado, confira o JWKS publicado em `/.well-known/jwks.json` e o certificado montado em `PKI_DIR`.

## TransmitterHighErrorRate

Mais de 10% das chamadas a uma transmissora falharam com 5xx, erro de rede ou de handshake TLS.

1. *Chamadas por resultado*: `network_error` costuma ser TLS. Verifique validade e cadeia dos certificados (`openssl x509 -in certs/ofci-client.crt -noout -dates`).
2. Abra um trace de exemplo pelo exemplar do painel de latência para ver qual etapa falhou.
3. Se o banco está fora do ar, nada a fazer além de comunicar: as leituras devolvem `503 TRANSMITTER_ERROR` e o consentimento continua válido.

## TransmitterHighLatencyP95

O p95 das chamadas bem-sucedidas a uma transmissora passou de 2s. Use os exemplars do painel para abrir traces lentos e comparar com os timeouts configurados (`ofci.transmitter.read-timeout`).

## DirectoryEmpty

Nenhuma instituição foi carregada do Diretório de participantes. Ninguém consegue iniciar um consentimento. Verifique `OFCI_DIRECTORY_URL` e os logs de `DirectoryInstitutionDirectory`.

## OfciApiDown

O Prometheus não consegue coletar `ofci-api`. `docker compose ps` e `docker compose logs ofci-api`. As causas mais comuns são banco de dados indisponível ou `PKI_DIR` sem os certificados (o serviço `pki` precisa terminar antes).

## OfciApi5xx

Mais de 5% das respostas com 5xx. No painel *Erros 5xx* veja o endpoint; `503` com `code=TRANSMITTER_ERROR` é problema do banco, não do OFCI.
