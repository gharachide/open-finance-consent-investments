# Catálogo de erros da API do OFCI

Todas as respostas de erro seguem a [RFC 9457 (Problem Details)](https://www.rfc-editor.org/rfc/rfc9457) e trazem um `code` estável.
O campo `type` aponta para a seção correspondente deste arquivo.

```json
{
  "type": "https://github.com/gharachide/open-finance-consent-investments/blob/master/docs/errors.md#consent-not-active",
  "title": "Forbidden",
  "status": 403,
  "detail": "O consentimento foi encerrado na transmissora (CUSTOMER_MANUALLY_REVOKED)",
  "code": "CONSENT_NOT_ACTIVE"
}
```

## not-found

**404 · `NOT_FOUND`**. O consentimento ou a instituição não existe. O mesmo erro é devolvido quando o consentimento existe mas pertence a outro usuário, para não revelar que o id é válido.

## invalid-consent-state

**409 · `INVALID_CONSENT_STATE`**. A transição pedida não é válida no estado atual. Exemplos: revogar um consentimento já `REJECTED`, renovar um que ainda está `AWAITING_AUTHORISATION`, cobrar uma recorrência `REVOKED`.

## consent-not-active

**403 · `CONSENT_NOT_ACTIVE`**. O consentimento não está `AUTHORISED` (ou já venceu), ou não concede a permissão necessária. Também aparece quando a transmissora recusa o token e a sincronização confirma que o consentimento foi encerrado lá (revogação no app do banco).

## invalid-authorization

**400 · `INVALID_AUTHORIZATION`**. O retorno do banco (`/callback`) não confere: `state` desconhecido, já usado ou expirado (10 minutos), `iss` diferente do emissor esperado (RFC 9207), `id_token` com `nonce` errado ou token sem o vínculo `cnf.x5t#S256` com o certificado do OFCI.

## invalid-request

**422 · `INVALID_REQUEST`**. Os dados violam uma regra de negócio: expiração além de 12 meses, nova data de renovação anterior à atual, grupo de permissões vazio.

## transmitter-error

**502 ou 503 · `TRANSMITTER_ERROR`**. A transmissora respondeu com erro (502, com `transmitterErrorCode` quando o banco informa um código) ou não respondeu (503: 5xx, timeout, falha de rede ou de handshake TLS). Veja [TransmitterHighErrorRate](runbook.md#transmitterhigherrorrate).

## bad-request

**400 · `BAD_REQUEST`**. Header obrigatório ausente (por exemplo `X-User-Cpf`, `X-Creditor-Cnpj` ou `Idempotency-Key`) ou valor mal formado (CPF inválido, id que não é UUID).

## validation-error

**400 · `VALIDATION_ERROR`**. O corpo da requisição não passou na validação. O `detail` lista os campos.

## charge-rejected

**422 · `CHARGE_REJECTED`**. O OFCI barrou a cobrança antes de enviá-la ao banco, porque ela está fora do que o responsável autorizou. O campo `violation` diz qual regra:

| `violation` | Quando |
|---|---|
| `ABOVE_MAXIMUM_AMOUNT` | Valor acima do teto por cobrança |
| `OUTSIDE_VALIDITY` | Data fora da vigência da recorrência |
| `SCHEDULE_WINDOW` | Data fora da janela de agendamento, de D+2 a D+10 |
| `PERIOD_ALREADY_CHARGED` | Já existe cobrança para o período (por exemplo `M12-2026`). A matrícula e as retentativas não contam, e cancelar libera o período |
| `RETRY_NOT_ALLOWED` | Retentativa fora das regras: motivo diferente de `SALDO_INSUFICIENTE`, pagador não aceitou retentativas, mais de 3 tentativas ou mais de 7 dias depois da data original |

```json
{
  "type": "https://github.com/gharachide/open-finance-consent-investments/blob/master/docs/errors.md#charge-rejected",
  "status": 422,
  "detail": "Valor 2500.00 acima do teto autorizado (2000.00)",
  "code": "CHARGE_REJECTED",
  "violation": "ABOVE_MAXIMUM_AMOUNT"
}
```

Veja [PixChargesBlocked](runbook.md#pixchargesblocked).

## idempotency-conflict

**422 · `IDEMPOTENCY_CONFLICT`**. A `Idempotency-Key` já foi usada nesta recorrência com um pedido diferente (outro valor ou outra data). Repetir o **mesmo** pedido com a mesma chave não é erro: devolve `200` com a cobrança já criada, sem enviar nada de novo ao banco.

## Cobrança recusada pelo banco

Não é um erro da API: se o banco recusa criar o pagamento (HTTP 422 do lado dele), a cobrança é devolvida com `status: "RJCT"`, sem `transmitterPaymentId`, e com o código do banco em `rejectionReason` (por exemplo `PAGAMENTO_DIVERGENTE_CONSENTIMENTO`). Ela não ocupa o período, então a escola pode corrigir e cobrar de novo.
