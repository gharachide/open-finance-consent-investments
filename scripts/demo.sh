#!/usr/bin/env bash
# Percorre a história da escola (Pix Automático), a carteira de investimentos consolidada e a máquina de
# estados do consentimento de dados, de ponta a ponta, e gera dados para o dashboard.
# Uso: ./scripts/demo.sh [CPF]
# Requer curl e jq, com o ambiente de pé: docker compose up --build
set -euo pipefail

API=${API:-http://localhost:8080}
BANK_FRONT=${BANK_FRONT:-http://localhost:8081}
BANK_MTLS=${BANK_MTLS:-https://localhost:8443}
CPF=${1:-52998224725}
H=(-H "X-User-Cpf: $CPF")

step() { printf '\n\033[1;32m==> %s\033[0m\n' "$*"; }

# Cria o consentimento no OFCI e "clica" na tela do banco. Imprime o id do consentimento.
connect() {
  local bank=$1 decision=$2 created url callback
  created=$(curl -fsS -X POST "$API/api/v1/consents" "${H[@]}" -H 'Content-Type: application/json' \
    -d "{\"institutionId\":\"$bank\",\"dataGroups\":[\"CONTAS\"]}")
  url=$(jq -r .authorizationUrl <<<"$created")
  callback=$(curl -fsS -o /dev/null -w '%{redirect_url}' -X POST "${url%%\?*}/decision" \
    -H 'Content-Type: application/x-www-form-urlencoded' --data "${url#*\?}&decision=$decision")
  curl -fsS -o /dev/null "$callback"
  jq -r .consent.id <<<"$created"
}

history() { curl -fsS "$API/api/v1/consents/$1/history" "${H[@]}" | jq -r '.[] | "   \(.sequence). \(.event)  \(.from // "-") → \(.to)  \(.rejection.reason // "")"'; }

step "Instituições descobertas no Diretório"
curl -fsS "$API/api/v1/institutions" | jq -r '.[] | "   \(.id)  \(.name)  CNPJ \(.cnpj)"'


# ---------------------------------------------------------------------------------------------
# Parte 1 · Pix Automático: as mensalidades da Escola Exemplo, pagas pela conta do responsável.
# O relógio do banco simulado é adiantado para "chegar" o dia da cobrança e volta ao normal no fim.
# ---------------------------------------------------------------------------------------------
SCHOOL=33444555000166
PAYER=${PAYER:-11144477735}
P=(-H "X-User-Cpf: $PAYER")
RUN=$(date +%s)
day() { date -u -d "+$1 days" +%F 2>/dev/null || date -u -v+"$1"d +%F; }
clock_shift=0
advance() { curl -fsS -X POST "$BANK_FRONT/admin/clock/advance?days=$1" >/dev/null; clock_shift=$((clock_shift + $1)); }
trap '[ "$clock_shift" -ne 0 ] && curl -fsS -X POST "$BANK_FRONT/admin/clock/advance?days=$((-clock_shift))" >/dev/null' EXIT
balance() { curl -fsS "$BANK_FRONT/admin/banco-a/balances/$PAYER" | jq -r '"   saldo do responsável no banco: R$ \(.balance)"'; }
set_balance() { curl -fsS -X PUT "$BANK_FRONT/admin/banco-a/balances/$PAYER?amount=$1" >/dev/null; }
# Chamada do sistema da escola ao OFCI. Uso: bill <caminho> <json> <idempotency-key> [opções do curl]
bill() { curl -sS -X POST "$API/api/v1/billing/$1" -H "X-Creditor-Cnpj: $SCHOOL" -H "Idempotency-Key: $3" \
  -H 'Content-Type: application/json' -d "$2" "${@:4}"; }
charge() { curl -fsS "$API/api/v1/billing/charges/$1" -H "X-Creditor-Cnpj: $SCHOOL"; }
show() { jq -r '"   \(.kind) \(.reference) R$ \(.amount) para \(.date) → \(.status) \(.rejectionReason // "")  [\([.history[].to] | join(" → "))]"'; }
problem() { jq -r '"   HTTP \(.status) \(.code)\(if .violation then " · " + .violation else "" end) · \(.detail)"'; }
wait_status() { # espera a cobrança $1 chegar a $2: o OFCI fica sabendo pelo webhook do banco
  local s
  for _ in $(seq 1 40); do s=$(charge "$1"); [ "$(jq -r .status <<<"$s")" = "$2" ] && break; sleep 0.5; done
  show <<<"$s"
}
consent_of() { curl -fsS "$API/api/v1/recurring-consents/$1" "${P[@]}"; }
# Checkout: a escola cria a recorrência e o responsável autoriza uma única vez, no app do banco dele.
checkout() {
  local student=$1 first=${2:-} created url callback
  created=$(curl -fsS -X POST "$API/api/v1/recurring-consents" "${P[@]}" -H 'Content-Type: application/json' -d "{
    \"institutionId\":\"banco-a\",
    \"creditor\":{\"name\":\"Escola Exemplo\",\"cnpj\":\"$SCHOOL\",\"account\":{\"ispb\":\"99999004\",\"issuer\":\"0001\",\"number\":\"123456\"}},
    \"contractId\":\"MATRICULA-2027-$student-$RUN\",\"description\":\"Mensalidade $student · 2027\",\"interval\":\"MENSAL\",
    \"maximumAmount\":2000.00,\"endDate\":\"$(day 365)\",\"retryAccepted\":true $first}")
  url=$(jq -r .authorizationUrl <<<"$created")
  callback=$(curl -fsS -o /dev/null -w '%{redirect_url}' -X POST "${url%%\?*}/decision" \
    -H 'Content-Type: application/x-www-form-urlencoded' --data "${url#*\?}&decision=approve")
  curl -fsS -o /dev/null "$callback"
  jq -r .consent.id <<<"$created"
}

set_balance 5000.00
step "1. Matrícula da Ana: o responsável autoriza o Pix Automático (mensal, teto R\$ 2.000) e paga R\$ 800 na hora"
ana=$(checkout ANA ',"firstPayment":800.00')
consent_of "$ana" | jq -r '"   recorrência \(.consent.status) · \(.consent.creditor) · teto R$ \(.consent.maximumAmount)"'
wait_status "$(consent_of "$ana" | jq -r '.payments[0].id')" ACSC
balance

step "2. A escola agenda a mensalidade (D+2), mas a resposta do banco se perde (504 depois de criar o pagamento)"
curl -fsS -X POST "$BANK_FRONT/admin/banco-a/faults/lose-next-payment-response" >/dev/null
monthly=$(bill "recurring-consents/$ana/charges" "{\"amount\":1450.00,\"date\":\"$(day 2)\"}" "ana-$RUN")
show <<<"$monthly"
external=$(consent_of "$ana" | jq -r .consent.transmitterConsentId)
curl -fsS "$BANK_FRONT/admin/banco-a/recurring-consents/payments?consentId=$external" |
  jq -r --arg e "$(jq -r .endToEndId <<<"$monthly")" '"   no banco: \([.[] | select(.endToEndId == $e)] | length) pagamento com o endToEndId \($e). O OFCI reenviou com a mesma x-idempotency-key."'

step "3. Idempotency-Key do lado da escola"
echo -n "   O sistema da escola repete o mesmo pedido com a mesma chave: "
bill "recurring-consents/$ana/charges" "{\"amount\":1450.00,\"date\":\"$(day 2)\"}" "ana-$RUN" -o /dev/null -w 'HTTP %{http_code}, a mesma cobrança\n'
echo "   Mesma chave, valor diferente:"
bill "recurring-consents/$ana/charges" "{\"amount\":1500.00,\"date\":\"$(day 2)\"}" "ana-$RUN" | problem

step "4. O OFCI barra cobranças fora do que o responsável autorizou, antes de chegarem ao banco"
bill "recurring-consents/$ana/charges" "{\"amount\":2500.00,\"date\":\"$(day 3)\"}" "teto-$RUN" | problem
bill "recurring-consents/$ana/charges" "{\"amount\":1450.00,\"date\":\"$(day 1)\"}" "janela-$RUN" | problem
bill "recurring-consents/$ana/charges" "{\"amount\":1450.00,\"date\":\"$(day 2)\"}" "periodo-$RUN" | problem

step "5. Chega o dia (relógio do banco +2): o banco liquida e avisa o OFCI por webhook"
advance 2
wait_status "$(jq -r .id <<<"$monthly")" ACSC
balance

step "6. Pedro, irmão da Ana: no dia da cobrança falta saldo, a escola retenta e o Pix liquida"
pedro=$(checkout PEDRO)
set_balance 100.00
first_try=$(bill "recurring-consents/$pedro/charges" "{\"amount\":1450.00,\"date\":\"$(day 4)\"}" "pedro-$RUN")
advance 2
first_id=$(jq -r .id <<<"$first_try")
wait_status "$first_id" RJCT
set_balance 3000.00
retry=$(bill "charges/$first_id/retry" "{\"date\":\"$(day 4)\"}" "pedro-retry-$RUN")
wait_status "$(jq -r .id <<<"$retry")" ACSC

step "7. Lia, a caçula: o responsável revoga no app do banco e o agendamento é cancelado"
lia=$(checkout LIA)
scheduled=$(bill "recurring-consents/$lia/charges" "{\"amount\":1450.00,\"date\":\"$(day 8)\"}" "lia-$RUN")
show <<<"$scheduled"
curl -fsS -X POST "$BANK_FRONT/admin/banco-a/recurring-consents/revoke?consentId=$(consent_of "$lia" | jq -r .consent.transmitterConsentId)" >/dev/null
wait_status "$(jq -r .id <<<"$scheduled")" CANC
consent_of "$lia" | jq -r '"   recorrência \(.consent.status) · revogada por \(.consent.revocation.revokedBy) na \(.consent.revocation.revokedFrom)", "   eventos: \([.history[].event] | join(" → "))"'
echo "   Nova cobrança depois da revogação:"
bill "recurring-consents/$lia/charges" "{\"amount\":1450.00,\"date\":\"$(day 9)\"}" "lia-2-$RUN" | problem

# O relógio do banco volta ao normal antes da próxima parte.
curl -fsS -X POST "$BANK_FRONT/admin/clock/advance?days=$((-clock_shift))" >/dev/null; clock_shift=0

# ---------------------------------------------------------------------------------------------
# Parte 2 · Investimentos: a carteira consolidada que nenhum banco sozinho enxerga.
# ---------------------------------------------------------------------------------------------
INVESTOR=${INVESTOR:-39053344705}
I=(-H "X-User-Cpf: $INVESTOR")
share_view() { jq -r --arg k "$1" '.[$k][] | "   \((.share * 1000 | round) / 10)%\t\(.label)\tR$ \(.amount)"'; }
invest_connect() {
  local bank=$1 created url callback
  created=$(curl -fsS -X POST "$API/api/v1/consents" "${I[@]}" -H 'Content-Type: application/json' \
    -d "{\"institutionId\":\"$bank\",\"dataGroups\":[\"INVESTIMENTOS\"]}")
  url=$(jq -r .authorizationUrl <<<"$created")
  callback=$(curl -fsS -o /dev/null -w '%{redirect_url}' -X POST "${url%%\?*}/decision" \
    -H 'Content-Type: application/x-www-form-urlencoded' --data "${url#*\?}&decision=approve")
  curl -fsS -o /dev/null "$callback"
}

step "8. O investidor autoriza o compartilhamento de investimentos no Banco A e no Banco B"
invest_connect banco-a
invest_connect banco-b
echo "   permissões: BANK_FIXED_INCOMES, CREDIT_FIXED_INCOMES, TREASURE_TITLES, FUNDS e VARIABLE_INCOMES (+ RESOURCES)"

step "9. Carteira consolidada: 5 APIs × 2 bancos, lidas em paralelo via mTLS"
portfolio=$(curl -fsS "$API/api/v1/investments/portfolio?profile=MODERADO" "${I[@]}")
jq -r '"   \(.positions | length) posições · investido R$ \(.totals.invested) · hoje R$ \(.totals.gross) bruto / R$ \(.totals.net) líquido · rentabilidade bruta \((.totals.grossReturn * 1000 | round) / 10)%"' <<<"$portfolio"
echo "   por classe:"
share_view byProduct <<<"$portfolio"
echo "   por instituição:"
share_view byInstitution <<<"$portfolio"

step "10. O que só a consolidação mostra"
jq -r '.alerts[] | "   [\(.severity)] \(.message)"' <<<"$portfolio"

step "11. Simulação de rebalanceamento para o perfil moderado (não é recomendação)"
jq -r '.rebalancing.moves[] | "   \(.label): \((.currentShare * 1000 | round) / 10)% → \((.targetShare * 1000 | round) / 10)%  (\(if .amount > 0 then "aportar" else "reduzir" end) R$ \(.amount | if . < 0 then -. else . end))"' <<<"$portfolio"
jq -r '.rebalancing.fgcAdjustments[] | "   antes de tudo: tirar R$ \(.amount) de \(.issuer) para voltar ao limite do FGC"' <<<"$portfolio"

step "12. Banco B fora do ar: a carteira sai parcial e diz o que ficou de fora"
curl -fsS -X POST "$BANK_FRONT/admin/banco-b/faults/investments-unavailable?enabled=true" >/dev/null
curl -fsS "$API/api/v1/investments/portfolio" "${I[@]}" | jq -r '"   complete: \(.complete) · " + ([.sources[] | "\(.institutionId) \(.status)"] | join(" · ")), "   alertas de FGC: \([.alerts[] | select(.kind == "FGC_LIMIT_EXCEEDED")] | length) (o risco some quando falta um banco)"'
curl -fsS -X POST "$BANK_FRONT/admin/banco-b/faults/investments-unavailable?enabled=false" >/dev/null

# ---------------------------------------------------------------------------------------------
# Parte 3 · Consentimento de dados (Consents API v3) sobre a base de segurança (mTLS, FAPI)
# ---------------------------------------------------------------------------------------------
step "13. Usuário autoriza no Banco A (PAR + PKCE + private_key_jwt, tudo via mTLS)"
bankA=$(connect banco-a approve)
history "${bankA}"

step "14. Prova de uso: contas lidas com o token vinculado ao certificado do OFCI"
curl -fsS "$API/api/v1/consents/${bankA}/accounts" "${H[@]}" | jq -r '.[] | "   \(.brandName)  \(.type)  \(.maskedNumber)"'

step "15. Renovação: POST /consents/{id}/extends"
current=$(curl -fsS "$API/api/v1/consents/${bankA}" "${H[@]}" | jq -r .expiresAt)
new=$(date -u -d "${current} + 60 days" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -v+60d +%Y-%m-%dT%H:%M:%SZ)
curl -fsS -X POST "$API/api/v1/consents/${bankA}/extends" "${H[@]}" -H 'Content-Type: application/json' \
  -d "{\"expirationDateTime\":\"$new\"}" | jq -r '"   expira em \(.expiresAt) · renovações: \(.extensions)"'

step "16. Usuário recusa no Banco B"
bankB=$(connect banco-b reject)
history "${bankB}"

step "17. Usuário revoga direto no app do Banco B (fora do OFCI)"
bankB2=$(connect banco-b approve)
external=$(curl -fsS "$API/api/v1/consents/${bankB2}" "${H[@]}" | jq -r .transmitterConsentId)
curl -fsS -X POST "$BANK_FRONT/admin/banco-b/consents/revoke?consentId=$external" | jq -c '.'
echo "   O OFCI descobre na próxima leitura (401 → GET /consents) ou no job de sincronização:"
curl -sS -o /dev/null -w '   GET /accounts → HTTP %{http_code}\n' "$API/api/v1/consents/${bankB2}/accounts" "${H[@]}"
history "${bankB2}"

step "18. Usuário revoga pelo OFCI"
curl -fsS -X DELETE "$API/api/v1/consents/${bankA}" "${H[@]}" | jq -r '"   \(.status) · \(.rejection.reason)"'

step "19. Ataques que o mTLS bloqueia"
certs=$(mktemp -d)
docker compose cp -q mock-transmitter:/certs/. "$certs" >/dev/null 2>&1 || docker compose cp mock-transmitter:/certs/. "$certs" >/dev/null
echo -n "   Sem certificado de cliente: "
curl -sS -o /dev/null --cacert "$certs/ca.crt" "$BANK_MTLS/banco-a/open-banking/accounts/v2/accounts" 2>&1 | head -c 90 || true
echo
echo -n "   Certificado ICP válido, mas de outra empresa (CNPJ ≠ client_id): HTTP "
curl -sS -o /dev/null -w '%{http_code}\n' --cacert "$certs/ca.crt" --cert "$certs/intruder-client.crt" --key "$certs/intruder-client.key" \
  -X POST "$BANK_MTLS/banco-a/auth/token" -d 'grant_type=client_credentials&client_id=ofci&scope=consents' \
  -d 'client_assertion_type=urn:ietf:params:oauth:client-assertion-type:jwt-bearer&client_assertion=forjado'
echo -n "   Back-channel pela porta sem mTLS: HTTP "
curl -sS -o /dev/null -w '%{http_code}\n' "$BANK_FRONT/banco-a/open-banking/accounts/v2/accounts"
rm -rf "$certs"
echo "   (o teste ponta a ponta também prova o caso do token roubado: mesmo JWT, outro certificado → 401)"

step "Pronto. Dashboard: http://localhost:3000 · Traces no Tempo, logs no Loki"
echo "   Para gerar volume no funil: while true; do ./scripts/demo.sh >/dev/null; sleep 2; done"
