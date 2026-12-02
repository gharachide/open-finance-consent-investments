#!/usr/bin/env python3
"""Gera o dashboard do Grafana como código: python3 observability/grafana/generate_dashboard.py

O JSON resultante (dashboards/ofci-open-finance.json) é versionado e provisionado automaticamente.
Editar o JSON à mão funciona, mas a fonte da verdade é este arquivo.
"""
import json
import pathlib

P = {"type": "prometheus", "uid": "prometheus"}
L = {"type": "loki", "uid": "loki"}
T = {"type": "tempo", "uid": "tempo"}
panels, pid, y = [], [0], [0]


def nid():
    pid[0] += 1
    return pid[0]


def row(title):
    panels.append({"type": "row", "title": title, "id": nid(), "collapsed": False,
                   "gridPos": {"h": 1, "w": 24, "x": 0, "y": y[0]}, "panels": []})
    y[0] += 1


def tgt(expr, legend="", ref="A", exemplar=False, instant=False):
    t = {"datasource": P, "expr": expr, "legendFormat": legend, "refId": ref, "range": not instant, "instant": instant}
    if exemplar:
        t["exemplar"] = True
    return t


def panel(kind, title, targets, x, w, h, desc="", unit=None, extra=None, ds=P):
    p = {"type": kind, "title": title, "id": nid(), "datasource": ds, "description": desc,
         "gridPos": {"h": h, "w": w, "x": x, "y": y[0]}, "targets": targets,
         "fieldConfig": {"defaults": {}, "overrides": []}, "options": {}}
    if unit:
        p["fieldConfig"]["defaults"]["unit"] = unit
    for k, v in (extra or {}).items():
        if k == "defaults":
            p["fieldConfig"]["defaults"].update(v)
        elif k == "options":
            p["options"].update(v)
        else:
            p[k] = v
    panels.append(p)
    return p


def stat(title, expr, x, w, unit=None, desc="", thresholds=None, decimals=None):
    d = {"color": {"mode": "thresholds"},
         "thresholds": {"mode": "absolute", "steps": thresholds or [{"color": "green", "value": None}]}}
    if decimals is not None:
        d["decimals"] = decimals
    panel("stat", title, [tgt(expr, instant=True)], x, w, 4, desc, unit,
          {"defaults": d, "options": {"colorMode": "background", "graphMode": "area", "textMode": "value",
                                      "reduceOptions": {"calcs": ["lastNotNull"]}}})


def ts(title, targets, x, w, h=8, unit=None, desc="", stack=False, extra_defaults=None):
    d = {"custom": {"lineWidth": 2, "fillOpacity": 15 if stack else 8, "showPoints": "never",
                    "stacking": {"mode": "normal" if stack else "none"}}}
    if extra_defaults:
        d.update(extra_defaults)
    panel("timeseries", title, targets, x, w, h, desc, unit,
          {"defaults": d, "options": {"legend": {"displayMode": "table", "placement": "right", "calcs": ["lastNotNull", "max"]},
                                      "tooltip": {"mode": "multi", "sort": "desc"}}})


def nl(h):
    y[0] += h


TR = "ofci_consent_transitions_total"
INC = "increase({m}{{{sel}}}[$__range])"
RED = [{"color": "green", "value": None}, {"color": "red", "value": 1}]

# ---------------------------------------------------------------- Pix Automático
PT = "ofci_payment_transitions_total"
RT = "ofci_recurring_consent_transitions_total"
row("Pix Automático · mensalidade escolar")
stat("Recorrências ativas", 'sum(ofci_recurring_consents{status="AUTHORISED"}) or vector(0)', 0, 4,
     desc="Consentimentos recorrentes autorizados: responsáveis que autorizaram a escola a cobrar.")
stat("Taxa de liquidação",
     f'sum(increase({PT}{{to="ACSC"}}[$__range])) / clamp_min(sum(increase({PT}{{to=~"ACSC|RJCT"}}[$__range])), 1)',
     4, 5, "percentunit", "Cobranças liquidadas ÷ (liquidadas + rejeitadas). Cai quando muitos pagadores estão sem saldo no dia.",
     [{"color": "red", "value": None}, {"color": "orange", "value": 0.8}, {"color": "green", "value": 0.95}], 1)
stat("Recuperadas por retentativa", f'sum(increase({PT}{{kind="RETRY", to="ACSC"}}[$__range])) or vector(0)', 9, 5,
     desc="Mensalidades que falharam por saldo e foram pagas numa nova tentativa: receita que a escola teria perdido.")
stat("Barradas antes de sair", 'sum(increase(ofci_payment_blocked_total[$__range])) or vector(0)', 14, 5,
     desc="Cobranças recusadas pelo próprio OFCI por violar os termos (teto, janela, período, retentativa): nunca chegaram ao banco.",
     thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 1}])
stat("Reenvios idempotentes", 'sum(increase(ofci_payment_submission_retries_total[$__range])) or vector(0)', 19, 5,
     desc="Reenvios com a mesma x-idempotency-key depois de timeout ou 5xx. Nenhum vira cobrança duplicada.")
nl(4)
panel("bargauge", "Funil da recorrência", [
    tgt(f'sum(increase({RT}{{event="REQUESTED"}}[$__range]))', "1 · Checkout iniciado", instant=True),
    tgt(f'sum(increase({RT}{{event="AUTHORISED"}}[$__range]))', "2 · Autorizado no banco", "B", instant=True),
    tgt(f'sum(increase({PT}{{kind="FIRST_PAYMENT", to="ACSC"}}[$__range]))', "3 · Matrícula liquidada", "C", instant=True),
    tgt(f'sum(increase({RT}{{to="REVOKED"}}[$__range]))', "Revogados", "D", instant=True),
], 0, 8, 8, "Do checkout da escola à matrícula paga. Revogações mostram quantos responsáveis encerraram a recorrência.",
    extra={"options": {"orientation": "horizontal", "displayMode": "gradient", "showUnfilled": True,
                       "reduceOptions": {"calcs": ["lastNotNull"]}}})
ts("Cobranças por status (ISO 20022)", [tgt(f'sum by (to) (increase({PT}[$__rate_interval]))', "{{to}}")], 8, 16, stack=True,
   desc="RCVD recebido · SCHD agendado · ACCP aceito · ACSC liquidado · RJCT rejeitado · CANC cancelado.")
nl(8)
panel("piechart", "Rejeições e cancelamentos por motivo",
      [tgt(f'sum by (reason) (increase({PT}{{to=~"RJCT|CANC"}}[$__range]))', "{{reason}}", instant=True)], 0, 8, 8,
      "SALDO_INSUFICIENTE pede retentativa; CANCELADO_REVOGACAO_CONSENTIMENTO vem de revogação; CANCELADO_AGENDAMENTO, da escola.",
      extra={"options": {"pieType": "donut", "legend": {"displayMode": "table", "placement": "right", "values": ["value"]},
                         "reduceOptions": {"calcs": ["lastNotNull"]}}})
ts("Tempo do envio até o fim (p95)", [
    tgt('histogram_quantile(0.95, sum by (le, kind) (rate(ofci_payment_time_to_final_seconds_bucket{status="ACSC"}[$__rate_interval])))', "{{kind}}"),
], 8, 8, unit="s", desc="Matrícula e retentativas liquidam em segundos; mensalidades agendadas, no dia marcado.")
ts("Como o OFCI soube da mudança", [
    tgt('sum by (outcome) (increase(ofci_webhooks_received_total[$__rate_interval]))', "webhook {{outcome}}"),
    tgt('sum(increase(ofci_payment_sync_changes_total[$__rate_interval]))', "polling (webhook perdido)", "B"),
], 16, 8, stack=True, desc="Webhook é o caminho normal; mudanças achadas pelo polling indicam webhooks perdidos.")
nl(8)
ts("No banco: pagamentos por status", [tgt('sum by (status) (increase(mock_pix_payments_total[$__rate_interval]))', "{{status}}")], 0, 12,
   stack=True, desc="Visão da detentora simulada, para comparar com o que o OFCI registrou.")
ts("No banco: webhooks enviados", [tgt('sum by (outcome) (increase(mock_webhooks_total[$__rate_interval]))', "{{outcome}}")], 12, 12, stack=True)
nl(8)

# ---------------------------------------------------------------- Investimentos
IC = "ofci_investments_consolidations_total"
row("Investimentos · carteira consolidada")
stat("Consolidações completas",
     f'sum(increase({IC}{{outcome="complete"}}[$__range])) / clamp_min(sum(increase({IC}{{outcome=~"complete|partial|failed"}}[$__range])), 1)',
     0, 6, "percentunit", "Carteiras montadas com todas as instituições respondendo. Parcial = alguma instituição ficou de fora.",
     [{"color": "red", "value": None}, {"color": "orange", "value": 0.9}, {"color": "green", "value": 0.99}], 1)
stat("Alertas de FGC", 'sum(increase(ofci_investments_alerts_total{kind="FGC_LIMIT_EXCEEDED"}[$__range])) or vector(0)', 6, 6,
     desc="Carteiras em que o mesmo emissor, somado entre bancos, passou de R$ 250 mil. Só aparece com a consolidação.",
     thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 1}])
stat("Posições por carteira (média)",
     'sum(increase(ofci_investments_positions_sum[$__range])) / clamp_min(sum(increase(ofci_investments_positions_count[$__range])), 1)',
     12, 6, decimals=1, desc="Quantas posições cada consolidação junta, somando todas as instituições.")
stat("Consolidação p95",
     'histogram_quantile(0.95, sum by (le) (rate(ofci_aggregation_step_seconds_bucket{step="investments.fetch"}[$__range])))',
     18, 6, "s", "Tempo para ler uma instituição inteira (lista, detalhe e saldo de cada investimento, em paralelo).")
nl(4)
ts("Consolidações por resultado", [tgt(f'sum by (outcome) (increase({IC}[$__rate_interval]))', "{{outcome}}")], 0, 8, stack=True,
   desc="complete · partial (alguma instituição indisponível ou com consentimento encerrado) · empty (sem consentimento de investimentos).")
ts("Situação por instituição", [tgt('sum by (institution, status) (increase(ofci_investments_sources_total[$__rate_interval]))',
                                    "{{institution}} · {{status}}")], 8, 8, stack=True,
   desc="UNAVAILABLE = API fora do ar; CONSENT_ENDED = o usuário revogou no banco e o OFCI descobriu pelo 401.")
ts("Alertas por tipo", [tgt('sum by (kind) (increase(ofci_investments_alerts_total[$__rate_interval]))', "{{kind}}")], 16, 8, stack=True,
   desc="FGC acima do limite, concentração por emissor, vencimentos próximos e posições no prejuízo.")
nl(8)
ts("APIs de investimentos · latência p95", [
    tgt('histogram_quantile(0.95, sum by (le, api) (rate(ofci_transmitter_calls_seconds_bucket{api=~".*-incomes:.*|funds:.*|treasure-titles:.*"}[$__rate_interval])))',
        "{{api}}", exemplar=True),
], 0, 24, unit="s", desc="Lista, detalhe e saldo de cada uma das cinco APIs, por chamada. Os exemplars abrem o trace no Tempo.")
nl(8)

# ---------------------------------------------------------------- funil
row("Consentimento de dados · Consents API v3")
stat("Consentimentos ativos", 'sum(ofci_consents{status="AUTHORISED"}) or vector(0)', 0, 4,
     desc="Consentimentos AUTHORISED no banco de dados do OFCI.")
stat("Conversão no período",
     f'sum(increase({TR}{{event="AUTHORISED"}}[$__range])) / clamp_min(sum(increase({TR}{{event="REQUESTED"}}[$__range])), 1)',
     4, 5, "percentunit",
     "Autorizados ÷ iniciados. Cai quando a tela do banco tem problema ou quando o pedido de permissões assusta o usuário.",
     [{"color": "red", "value": None}, {"color": "orange", "value": 0.5}, {"color": "green", "value": 0.7}], 1)
stat("Tempo até autorizar (p50)",
     'histogram_quantile(0.5, sum by (le) (rate(ofci_consent_time_to_authorise_seconds_bucket[$__range])))', 9, 5, "s",
     "Do POST /consents até o usuário voltar do banco com o code. Mede o atrito da jornada de redirecionamento.")
stat("Revogados no app do banco",
     f'sum(increase({TR}{{event="REVOKED_AT_TRANSMITTER"}}[$__range])) or vector(0)', 14, 5,
     desc="Revogações que o usuário fez fora do OFCI e que o job de sincronização (ou uma leitura com 401) detectou.")
stat("Ataques bloqueados (mTLS/FAPI)", 'sum(increase(mock_fapi_rejections_total[$__range])) or vector(0)', 19, 5,
     desc="Requisições recusadas pela transmissora: token usado com outro certificado, sem certificado, PKCE inválido, client assertion inválida.",
     thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 1}])
nl(4)
panel("bargauge", "Funil no período", [
    tgt(f'sum(increase({TR}{{event="REQUESTED"}}[$__range]))', "1 · Iniciados", instant=True),
    tgt(f'sum(increase({TR}{{event="AUTHORISED"}}[$__range]))', "2 · Autorizados no banco", "B", instant=True),
    tgt(f'sum(increase({TR}{{event="EXTENDED"}}[$__range]))', "3 · Renovados (/extends)", "C", instant=True),
], 0, 8, 8, "Iniciado → autorizado → renovado. A diferença entre as barras é onde a jornada perde gente.",
    extra={"options": {"orientation": "horizontal", "displayMode": "gradient", "showUnfilled": True,
                       "reduceOptions": {"calcs": ["lastNotNull"]}}})
ts("Transições da máquina de estados", [tgt(f'sum by (event) (increase({TR}[$__rate_interval]))', "{{event}}")], 8, 16,
   desc="Cada evento do histórico: REQUESTED, AUTHORISED, REJECTED_BY_USER, AUTHORISATION_EXPIRED, REVOKED_BY_USER, "
        "REVOKED_AT_TRANSMITTER, EXPIRED, EXTENDED, REJECTED_BY_TRANSMITTER.", stack=True)
nl(8)
panel("piechart", "Encerramentos por motivo (rejection.reason)",
      [tgt(f'sum by (reason) (increase({TR}{{to="REJECTED"}}[$__range]))', "{{reason}}", instant=True)], 0, 8, 8,
      "Na v3 não existe status REVOKED nem EXPIRED: tudo termina em REJECTED, e o motivo diz o que aconteceu.",
      extra={"options": {"pieType": "donut", "legend": {"displayMode": "table", "placement": "right", "values": ["value"]},
                         "reduceOptions": {"calcs": ["lastNotNull"]}}})
panel("piechart", "Quem encerrou (rejectedBy)",
      [tgt(f'sum by (rejected_by) (increase({TR}{{to="REJECTED"}}[$__range]))', "{{rejected_by}}", instant=True)], 8, 6, 8,
      "USER (recusou ou revogou), ASPSP (o banco: expiração, problema técnico) ou TPP (o OFCI).",
      extra={"options": {"pieType": "donut", "legend": {"displayMode": "list", "placement": "bottom"},
                         "reduceOptions": {"calcs": ["lastNotNull"]}}})
ts("Tempo até autorizar (p50 / p95)", [
    tgt('histogram_quantile(0.5, sum by (le) (rate(ofci_consent_time_to_authorise_seconds_bucket[$__rate_interval])))', "p50"),
    tgt('histogram_quantile(0.95, sum by (le) (rate(ofci_consent_time_to_authorise_seconds_bucket[$__rate_interval])))', "p95", "B"),
], 14, 10, unit="s", desc="A janela de autorização é de 60 minutos; depois disso o consentimento vira REJECTED/CONSENT_EXPIRED.")
nl(8)
panel("bargauge", "Consentimentos por instituição e status",
      [tgt('sum by (institution, status) (ofci_consents)', "{{institution}} · {{status}}", instant=True)], 0, 24, 6,
      extra={"options": {"orientation": "horizontal", "displayMode": "gradient", "showUnfilled": True,
                         "reduceOptions": {"calcs": ["lastNotNull"]}}})
nl(6)

# ---------------------------------------------------------------- segurança
row("Segurança · mTLS, RFC 8705 e FAPI-BR")
ts("Requisições recusadas pela transmissora, por motivo",
   [tgt('sum by (reason) (increase(mock_fapi_rejections_total[$__rate_interval]))', "{{reason}}")], 0, 16, stack=True,
   desc="token_cnf_mismatch = token usado com outro certificado (token roubado). missing_client_certificate = sem mTLS. "
        "pkce_mismatch = code_verifier errado. invalid_client / invalid_request = client assertion ou request object inválidos.")
panel("bargauge", "Recusas por banco", [tgt('sum by (bank) (increase(mock_fapi_rejections_total[$__range]))', "{{bank}}", instant=True)],
      16, 8, 8, extra={"options": {"orientation": "horizontal", "displayMode": "basic", "reduceOptions": {"calcs": ["lastNotNull"]}}})
nl(8)

# ---------------------------------------------------------------- transmissoras
row("Instituições · chamadas do OFCI")
ts("Latência p95 por API", [tgt('histogram_quantile(0.95, sum by (le, api) (rate(ofci_transmitter_calls_seconds_bucket{outcome="success"}[$__rate_interval])))',
                                "{{api}}", exemplar=True)], 0, 12, unit="s",
   desc="PAR, token, consents, accounts, recurring-consents e pix-payments. Os pontos (exemplars) abrem o trace no Tempo.")
ts("Chamadas por resultado", [tgt('sum by (institution, outcome) (rate(ofci_transmitter_calls_seconds_count[$__rate_interval]))', "{{institution}} · {{outcome}}")],
   12, 12, unit="reqps", stack=True, desc="success, client_error (4xx), server_error (5xx) ou network_error (inclui falha de handshake TLS).")
nl(8)
ts("Etapas da jornada (p95)", [tgt('histogram_quantile(0.95, sum by (le, step) (rate(ofci_consent_step_seconds_bucket[$__rate_interval])))', "{{step}}")],
   0, 12, unit="s", desc="consent.create → fapi.par → (usuário no banco) → authorization.validate-state → fapi.token-exchange → consent.check.")
ts("Falhas do job de sincronização", [tgt('sum(increase(ofci_consent_sync_failures_total[$__rate_interval]))', "falhas")], 12, 12,
   desc="O job consulta GET /consents/{id} para expirar consentimentos e detectar revogações feitas no app do banco.")
nl(8)

# ---------------------------------------------------------------- API
row("API OFCI · RED")
ts("Requisições por endpoint", [tgt('sum by (method, uri) (rate(http_server_requests_seconds_count{application="ofci-api", uri!~"/actuator.*"}[$__rate_interval]))',
                                    "{{method}} {{uri}}")], 0, 8, unit="reqps")
ts("Erros 5xx", [tgt('sum by (uri) (rate(http_server_requests_seconds_count{application="ofci-api", status=~"5.."}[$__rate_interval]))', "{{uri}}")], 8, 8, unit="reqps")
ts("Latência p95 / p99", [
    tgt('histogram_quantile(0.95, sum by (le, uri) (rate(http_server_requests_seconds_bucket{application="ofci-api", uri!~"/actuator.*"}[$__rate_interval])))', "p95 {{uri}}", exemplar=True),
    tgt('histogram_quantile(0.99, sum by (le) (rate(http_server_requests_seconds_bucket{application="ofci-api", uri!~"/actuator.*"}[$__rate_interval])))', "p99 geral", "B"),
], 16, 8, unit="s")
nl(8)

row("JVM e recursos")
ts("Heap", [tgt('sum by (application) (jvm_memory_used_bytes{area="heap"})', "{{application}} usado"),
            tgt('sum by (application) (jvm_memory_max_bytes{area="heap"})', "{{application}} máx", "B")], 0, 8, unit="bytes")
ts("Pausas de GC", [tgt('sum by (application) (rate(jvm_gc_pause_seconds_sum[$__rate_interval]))', "{{application}}")], 8, 8, unit="s")
ts("Conexões do pool (Hikari)", [tgt('hikaricp_connections_active{application="ofci-api"}', "ativas"),
                                 tgt('hikaricp_connections_pending{application="ofci-api"}', "aguardando", "B")], 16, 8)
nl(8)

row("Logs e traces")
panel("logs", "Logs (Loki) · trilha de auditoria e recusas de segurança",
      [{"datasource": L, "expr": '{app=~"ofci-api|mock-transmitter", level=~"$level"}', "refId": "A"}], 0, 24, 10, ds=L,
      extra={"options": {"showTime": True, "wrapLogMessage": True, "sortOrder": "Descending", "enableLogDetails": True}})
nl(10)
panel("table", "Traces das jornadas de consentimento (Tempo)",
      [{"datasource": T, "queryType": "traceql", "query": '{resource.service.name="ofci-api" && name=~".*(consents|billing).*"}',
        "limit": 20, "tableType": "traces", "refId": "A"}], 0, 24, 9, ds=T)
nl(9)

dash = {
    "uid": "ofci-consent", "title": "OFCI · carteira consolidada, consentimento e Pix Automático", "tags": ["ofci", "open-finance", "fapi", "pix-automatico", "investimentos"],
    "timezone": "browser", "schemaVersion": 39, "version": 1, "refresh": "10s",
    "time": {"from": "now-30m", "to": "now"}, "editable": True, "graphTooltip": 1,
    "description": "Pix Automático (recorrência, cobranças, retentativas), consentimento de dados, ataques bloqueados, chamadas às instituições, RED, JVM, logs e traces.",
    "templating": {"list": [{"name": "level", "label": "Nível de log", "type": "custom", "query": "INFO,WARN,ERROR",
                             "current": {"text": "All", "value": "$__all"}, "includeAll": True, "allValue": ".*",
                             "multi": True, "options": []}]},
    "annotations": {"list": [{"builtIn": 1, "datasource": {"type": "grafana", "uid": "-- Grafana --"}, "enable": True,
                              "hide": True, "iconColor": "rgba(0, 211, 255, 1)", "name": "Annotations & Alerts", "type": "dashboard"}]},
    "links": [{"title": "Swagger", "url": "http://localhost:8080/swagger-ui.html", "type": "link", "targetBlank": True},
              {"title": "Alertas", "url": "http://localhost:9090/alerts", "type": "link", "targetBlank": True}],
    "panels": panels,
}
out = pathlib.Path(__file__).parent / "dashboards" / "ofci-open-finance.json"
out.write_text(json.dumps(dash, indent=2, ensure_ascii=False) + "\n")
print(f"{out}: {len(panels)} painéis")
