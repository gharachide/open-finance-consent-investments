package io.github.gharachide.ofci.mock.payments

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import io.github.gharachide.ofci.mock.auth.ClientRegistry
import io.github.gharachide.ofci.mock.auth.IssuedToken
import io.github.gharachide.ofci.mock.auth.Tokens
import io.github.gharachide.ofci.mock.auth.invalidClient
import io.github.gharachide.ofci.mock.config.Bank
import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.config.MockProperties
import io.github.gharachide.ofci.mock.config.clientCertificate
import io.github.gharachide.ofci.mock.web.Links
import io.github.gharachide.ofci.mock.web.Meta
import io.github.gharachide.ofci.mock.web.OfbException
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

// ---------- payloads (subconjunto da especificação de Pagamentos Automáticos v2) ----------

data class Document(
    val identification: String,
    val rel: String,
)

data class AmountDto(
    val amount: String,
    val currency: String = "BRL",
)

data class FirstPaymentDto(
    val type: String = "PIX",
    val date: LocalDate,
    val currency: String = "BRL",
    val amount: String,
    val creditorAccount: CreditorAccount,
)

data class AutomaticDto(
    val contractId: String,
    val interval: String,
    val maximumVariableAmount: String,
    val isRetryAccepted: Boolean = false,
    val referenceStartDate: LocalDate? = null,
    val firstPayment: FirstPaymentDto? = null,
)

data class RecurringConfigurationDto(
    val automatic: AutomaticDto,
)

data class CreateRecurringConsentData(
    val loggedUser: LoggedUserDto,
    val creditors: List<Creditor>,
    val startDateTime: Instant,
    val expirationDateTime: Instant,
    val additionalInformation: String? = null,
    val recurringConfiguration: RecurringConfigurationDto,
)

data class LoggedUserDto(
    val document: Document,
)

data class RevocationRequest(
    val status: String,
    val revocation: RevocationDto? = null,
)

data class Reason(
    val code: String,
    val detail: String? = null,
)

data class RevocationDto(
    val revokedBy: String,
    val revokedFrom: String,
    val revokedAt: String? = null,
    val reason: Reason,
)

data class CreatePaymentData(
    val endToEndId: String,
    val date: LocalDate,
    val payment: AmountDto,
    val creditorAccount: CreditorAccount,
    val remittanceInformation: String? = null,
    val cnpjInitiator: String,
    val localInstrument: String = "MANU",
    val recurringConsentId: String,
    val document: Document,
    val paymentReference: String,
    val originalRecurringPaymentId: String? = null,
)

data class CancelPaymentData(
    val status: String,
    val cancellation: CancellationRequest? = null,
)

data class CancellationRequest(
    val cancelledBy: CancelledBy,
)

data class CancelledBy(
    val document: Document,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class RecurringConsentData(
    val recurringConsentId: String,
    val status: RecurringStatus,
    val creationDateTime: String,
    val statusUpdateDateTime: String,
    val startDateTime: String,
    val expirationDateTime: String,
    val creditors: List<Creditor>,
    val recurringConfiguration: Map<String, Any?>,
    val rejection: Map<String, Any?>? = null,
    val revocation: RevocationDto? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class PaymentData(
    val recurringPaymentId: String,
    val recurringConsentId: String,
    val endToEndId: String,
    val creationDateTime: String,
    val statusUpdateDateTime: String,
    val date: String,
    val status: PixStatus,
    val payment: AmountDto,
    val paymentReference: String,
    val creditorAccount: CreditorAccount,
    val originalRecurringPaymentId: String? = null,
    val rejectionReason: Reason? = null,
    val cancellation: Map<String, Any?>? = null,
)

data class SignedEnvelope(
    val data: Any,
    val links: Links,
    val meta: Meta = Meta(),
)

/**
 * API de Pagamentos Automáticos (Pix Automático) da detentora, com as camadas de segurança do
 * FAPI-BR: mTLS + token vinculado ao certificado + payload assinado (JWS) + idempotência.
 */
@RestController
@RequestMapping("/{bankId}/open-banking/automatic-payments/v2")
class AutomaticPaymentsController(
    private val banks: Banks,
    private val tokens: Tokens,
    private val registry: ClientRegistry,
    private val messages: PaymentMessages,
    private val engine: PaymentEngine,
    private val properties: MockProperties,
    private val mapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private fun base(bankId: String) = "${properties.mtlsBaseUrl}/$bankId/open-banking/automatic-payments/v2"

    @PostMapping("/recurring-consents", consumes = ["application/jwt"])
    fun createConsent(
        @PathVariable bankId: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestHeader("x-idempotency-key", required = false) idempotencyKey: String?,
        @RequestBody body: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val bank = banks.get(bankId)
        val token = tokens.requireClientToken(bankId, authorization, SCOPE, request.clientCertificate())
        val url = "${base(bankId)}/recurring-consents"
        val raw = messages.verify(bankId, client(token), body, url)
        val existing = idempotent(bankId, token, idempotencyKey, raw)
        val consent =
            existing?.let { engine.consent(it) } ?: run {
                val data = parse<CreateRecurringConsentData>(raw)
                val consent = newConsent(bank, token, data)
                engine.consents[consent.consentId] = consent
                remember(bankId, token, idempotencyKey!!, raw, consent.consentId)
                log.info("Consentimento recorrente {} criado (teto {} {})", consent.consentId, consent.maximumAmount, consent.interval)
                consent
            }
        return messages.signed(
            bankId,
            token.clientId,
            HttpStatus.CREATED,
            SignedEnvelope(consent.toData(), Links("$url/${consent.consentId}")),
        )
    }

    @GetMapping("/recurring-consents/{consentId}")
    fun getConsent(
        @PathVariable bankId: String,
        @PathVariable consentId: String,
        @RequestHeader("Authorization") authorization: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val token = tokens.requireClientToken(bankId, authorization, SCOPE, request.clientCertificate())
        val consent = ownedConsent(bankId, token, consentId)
        return messages.signed(
            bankId,
            token.clientId,
            HttpStatus.OK,
            SignedEnvelope(consent.toData(), Links("${base(bankId)}/recurring-consents/$consentId")),
        )
    }

    /** Revogação pela iniciadora (`status = REVOKED`). As cobranças agendadas são canceladas. */
    @PatchMapping("/recurring-consents/{consentId}", consumes = ["application/jwt"])
    fun revokeConsent(
        @PathVariable bankId: String,
        @PathVariable consentId: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestBody body: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val token = tokens.requireClientToken(bankId, authorization, SCOPE, request.clientCertificate())
        val url = "${base(bankId)}/recurring-consents/$consentId"
        val data = parse<RevocationRequest>(messages.verify(bankId, client(token), body, url))
        val consent = ownedConsent(bankId, token, consentId)
        if (data.status != "REVOKED" ||
            data.revocation == null
        ) {
            throw unprocessable("PARAMETRO_INVALIDO", "Só é possível alterar o status para REVOKED")
        }
        if (consent.status !=
            RecurringStatus.AUTHORISED
        ) {
            throw unprocessable("STATUS_INVALIDO", "Só consentimentos autorizados podem ser revogados")
        }
        val revoked = engine.revoke(consentId, data.revocation.revokedBy, data.revocation.revokedFrom, data.revocation.reason.code)
        return messages.signed(bankId, token.clientId, HttpStatus.OK, SignedEnvelope(revoked.toData(), Links(url)))
    }

    @PostMapping("/pix/recurring-payments", consumes = ["application/jwt"])
    fun createPayment(
        @PathVariable bankId: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestHeader("x-idempotency-key", required = false) idempotencyKey: String?,
        @RequestBody body: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val bank = banks.get(bankId)
        val token = tokens.requireToken(bankId, authorization, request.clientCertificate())
        if (token.consentId == null &&
            SCOPE !in token.scope.split(" ")
        ) {
            throw OfbException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Escopo $SCOPE ausente")
        }
        val url = "${base(bankId)}/pix/recurring-payments"
        val raw = messages.verify(bankId, client(token), body, url)
        val existing = idempotent(bankId, token, idempotencyKey, raw)
        val payment =
            existing?.let { engine.payments.getValue(it) } ?: run {
                val data = parse<CreatePaymentData>(raw)
                val payment = newPayment(bank, token, data)
                remember(bankId, token, idempotencyKey!!, raw, payment.paymentId)
                engine.register(payment)
                log.info("Pagamento {} recebido: {} em {} ({})", payment.paymentId, payment.amount, payment.date, payment.status)
                payment
            }
        // Falha simulada: o pagamento foi criado, mas a resposta "se perde" no caminho.
        if (existing == null && engine.shouldLoseResponse(bankId)) {
            log.warn("Simulando resposta perdida para o pagamento {}", payment.paymentId)
            throw OfbException(HttpStatus.GATEWAY_TIMEOUT, "GATEWAY_TIMEOUT", "Tempo esgotado (simulado)")
        }
        return messages.signed(
            bankId,
            token.clientId,
            HttpStatus.CREATED,
            SignedEnvelope(payment.toData(), Links("$url/${payment.paymentId}")),
        )
    }

    @GetMapping("/pix/recurring-payments/{paymentId}")
    fun getPayment(
        @PathVariable bankId: String,
        @PathVariable paymentId: String,
        @RequestHeader("Authorization") authorization: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val token = tokens.requireClientToken(bankId, authorization, SCOPE, request.clientCertificate())
        val payment = ownedPayment(bankId, token, paymentId)
        return messages.signed(
            bankId,
            token.clientId,
            HttpStatus.OK,
            SignedEnvelope(payment.toData(), Links("${base(bankId)}/pix/recurring-payments/$paymentId")),
        )
    }

    /** Cancelamento de um pagamento agendado ou pendente (`status = CANC`). */
    @PatchMapping("/pix/recurring-payments/{paymentId}", consumes = ["application/jwt"])
    fun cancelPayment(
        @PathVariable bankId: String,
        @PathVariable paymentId: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestBody body: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val token = tokens.requireClientToken(bankId, authorization, SCOPE, request.clientCertificate())
        val url = "${base(bankId)}/pix/recurring-payments/$paymentId"
        val data = parse<CancelPaymentData>(messages.verify(bankId, client(token), body, url))
        val payment = ownedPayment(bankId, token, paymentId)
        if (data.status != "CANC") throw unprocessable("PARAMETRO_INVALIDO", "Só é possível alterar o status para CANC")
        if (payment.status !in setOf(PixStatus.SCHD, PixStatus.PDNG)) {
            throw unprocessable("PAGAMENTO_NAO_PERMITE_CANCELAMENTO", "Pagamento em ${payment.status} não pode ser cancelado")
        }
        val cancelled = engine.cancel(paymentId, "CANCELADO_AGENDAMENTO", "INICIADORA")
        return messages.signed(bankId, token.clientId, HttpStatus.OK, SignedEnvelope(cancelled.toData(), Links(url)))
    }

    // ---------- regras ----------

    private fun newConsent(
        bank: Bank,
        token: IssuedToken,
        data: CreateRecurringConsentData,
    ): MockRecurringConsent {
        val automatic = data.recurringConfiguration.automatic
        if (data.loggedUser.document.rel != "CPF") throw unprocessable("PARAMETRO_INVALIDO", "Apenas pagador pessoa física (CPF)")
        val creditor = data.creditors.singleOrNull() ?: throw unprocessable("PARAMETRO_INVALIDO", "Informe exatamente um recebedor")
        if (automatic.interval !in INTERVALS) throw unprocessable("PARAMETRO_INVALIDO", "interval inválido")
        val maximum = amount(automatic.maximumVariableAmount)
        val first = automatic.firstPayment?.let { amount(it.amount) }
        if (first != null && first > maximum) throw unprocessable("PARAMETRO_INVALIDO", "Primeiro pagamento acima do teto")
        if (!data.expirationDateTime.isAfter(data.startDateTime)) throw unprocessable("DATA_INVALIDA", "Vigência inválida")
        return MockRecurringConsent(
            consentId = engine.newConsentId(bank.urnPrefix),
            bankId = bank.id,
            clientId = token.clientId,
            cpf = data.loggedUser.document.identification,
            creditor = creditor,
            contractId = automatic.contractId,
            description = data.additionalInformation ?: automatic.contractId,
            interval = automatic.interval,
            maximumAmount = maximum,
            retryAccepted = automatic.isRetryAccepted,
            firstPaymentAmount = first,
            startDate = data.startDateTime.atOffset(java.time.ZoneOffset.UTC).toLocalDate(),
            endDate = data.expirationDateTime.atOffset(java.time.ZoneOffset.UTC).toLocalDate(),
            status = RecurringStatus.AWAITING_AUTHORISATION,
            creationDateTime = engine.now(),
            statusUpdateDateTime = engine.now(),
        )
    }

    /**
     * Valida a cobrança contra o consentimento. Quem paga é protegido aqui também (defesa em
     * profundidade): mesmo que a iniciadora erre, o banco não aceita cobrança fora dos termos.
     */
    private fun newPayment(
        bank: Bank,
        token: IssuedToken,
        data: CreatePaymentData,
    ): MockPayment {
        val consent =
            engine.consent(data.recurringConsentId)?.takeIf { it.bankId == bank.id && it.clientId == token.clientId }
                ?: throw unprocessable("CONSENTIMENTO_INVALIDO", "Consentimento recorrente não encontrado")
        if (token.consentId != null &&
            token.consentId != consent.consentId
        ) {
            throw OfbException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Token de outro consentimento")
        }
        if (consent.status !=
            RecurringStatus.AUTHORISED
        ) {
            throw unprocessable("CONSENTIMENTO_INVALIDO", "Consentimento em ${consent.status}")
        }
        if (!END_TO_END_ID.matches(data.endToEndId)) throw unprocessable("PARAMETRO_INVALIDO", "endToEndId fora do padrão")
        if (engine.payments.values.any { it.endToEndId == data.endToEndId }) {
            throw unprocessable(
                "PARAMETRO_INVALIDO",
                "endToEndId já utilizado",
            )
        }
        if (data.document.identification != consent.creditor.cpfCnpj) {
            throw unprocessable("PAGAMENTO_DIVERGENTE_CONSENTIMENTO", "Recebedor diferente do autorizado")
        }
        val amount = amount(data.payment.amount)
        if (amount >
            consent.maximumAmount
        ) {
            throw unprocessable("LIMITE_VALOR_TRANSACAO_CONSENTIMENTO_EXCEDIDO", "Valor acima do teto do consentimento")
        }
        val today = engine.today()
        if (data.date.isBefore(consent.startDate) ||
            data.date.isAfter(consent.endDate)
        ) {
            throw unprocessable("DATA_PAGAMENTO_INVALIDA", "Fora da vigência")
        }

        val ofConsent = engine.payments.values.filter { it.consentId == consent.consentId }
        val original = data.originalRecurringPaymentId?.let { id -> ofConsent.firstOrNull { it.paymentId == id } }
        var firstPayment = false
        val immediate: Boolean =
            when {
                data.originalRecurringPaymentId != null -> {
                    original ?: throw unprocessable("PARAMETRO_INVALIDO", "originalRecurringPaymentId desconhecido")
                    if (!consent.retryAccepted) throw unprocessable("FALHA_TENTATIVAS", "Pagador não aceitou retentativas")
                    val chain = ofConsent.filter { it.paymentId == original.paymentId || it.originalPaymentId == original.paymentId }
                    if (chain.size >= 3) throw unprocessable("FALHA_TENTATIVAS", "Limite de tentativas atingido")
                    if (chain
                            .maxBy {
                                it.creationDateTime
                            }.let { it.status != PixStatus.RJCT || it.rejectionReason != "SALDO_INSUFICIENTE" }
                    ) {
                        throw unprocessable("FALHA_TENTATIVAS", "Só pagamentos rejeitados por saldo insuficiente podem ser retentados")
                    }
                    if (data.date.isBefore(today) || data.date.isAfter(original.date.plusDays(7))) {
                        throw unprocessable("DATA_PAGAMENTO_INVALIDA", "Retentativa até 7 dias após a data original")
                    }
                    if (amount !=
                        original.amount
                    ) {
                        throw unprocessable("PAGAMENTO_DIVERGENTE_CONSENTIMENTO", "A retentativa deve ter o valor original")
                    }
                    data.date == today
                }
                ofConsent.isEmpty() && consent.firstPaymentAmount != null && data.date == today -> {
                    if (amount !=
                        consent.firstPaymentAmount
                    ) {
                        throw unprocessable("PAGAMENTO_DIVERGENTE_CONSENTIMENTO", "Valor do primeiro pagamento divergente")
                    }
                    firstPayment = true
                    true
                }
                else -> {
                    if (data.date.isBefore(today.plusDays(2)) || data.date.isAfter(today.plusDays(10))) {
                        throw unprocessable("DATA_PAGAMENTO_INVALIDA", "Pagamentos recorrentes devem ser agendados de D+2 a D+10")
                    }
                    val sameReference =
                        ofConsent.any {
                            it.originalPaymentId == null &&
                                !it.firstPayment &&
                                it.paymentReference() == data.paymentReference &&
                                it.status != PixStatus.CANC
                        }
                    if (sameReference) {
                        throw unprocessable(
                            "PAGAMENTO_DIVERGENTE_CONSENTIMENTO",
                            "Já existe pagamento para o período ${data.paymentReference}",
                        )
                    }
                    false
                }
            }
        return MockPayment(
            paymentId = engine.newPaymentId(bank.urnPrefix),
            consentId = consent.consentId,
            bankId = bank.id,
            clientId = token.clientId,
            endToEndId = data.endToEndId,
            amount = amount,
            date = data.date,
            reference = data.paymentReference,
            creditorAccount = data.creditorAccount,
            remittanceInformation = data.remittanceInformation,
            originalPaymentId = original?.paymentId,
            status = if (immediate) PixStatus.RCVD else PixStatus.SCHD,
            firstPayment = firstPayment,
            creationDateTime = engine.now(),
            statusUpdateDateTime = engine.now(),
        )
    }

    private fun MockPayment.paymentReference() = reference

    /** Mesma chave + mesmo conteúdo = devolve o recurso já criado. Mesma chave + outro conteúdo = 422. */
    private fun idempotent(
        bankId: String,
        token: IssuedToken,
        key: String?,
        data: Map<String, Any?>,
    ): String? {
        if (key.isNullOrBlank()) throw OfbException(HttpStatus.BAD_REQUEST, "PARAMETRO_NAO_INFORMADO", "x-idempotency-key é obrigatório")
        val previous = engine.idempotency["$bankId:${token.clientId}:$key"] ?: return null
        if (previous.fingerprint != messages.fingerprint(data)) {
            throw unprocessable("ERRO_IDEMPOTENCIA", "x-idempotency-key reutilizada com conteúdo diferente")
        }
        return previous.resourceId
    }

    private fun remember(
        bankId: String,
        token: IssuedToken,
        key: String,
        data: Map<String, Any?>,
        resourceId: String,
    ) {
        engine.idempotency["$bankId:${token.clientId}:$key"] = IdempotentResult(messages.fingerprint(data), resourceId, Instant.now())
    }

    private fun client(token: IssuedToken) = registry.find(token.clientId) ?: throw invalidClient("Cliente desconhecido")

    private fun ownedConsent(
        bankId: String,
        token: IssuedToken,
        consentId: String,
    ) = engine.consent(consentId)?.takeIf { it.bankId == bankId && it.clientId == token.clientId }
        ?: throw OfbException(HttpStatus.NOT_FOUND, "NAO_ENCONTRADO", "Consentimento recorrente não encontrado")

    private fun ownedPayment(
        bankId: String,
        token: IssuedToken,
        paymentId: String,
    ) = engine.payments[paymentId]?.takeIf { it.bankId == bankId && it.clientId == token.clientId }
        ?: throw OfbException(HttpStatus.NOT_FOUND, "NAO_ENCONTRADO", "Pagamento não encontrado")

    private inline fun <reified T> parse(raw: Map<String, Any?>): T =
        runCatching {
            mapper.convertValue(raw, T::class.java)
        }.getOrElse { throw unprocessable("PARAMETRO_INVALIDO", "Payload inválido: ${it.message?.take(200)}") }

    private fun amount(raw: String): BigDecimal {
        if (!raw.matches(Regex("^\\d{1,16}\\.\\d{2}$"))) throw unprocessable("PARAMETRO_INVALIDO", "Valor deve ter duas casas decimais")
        return BigDecimal(raw)
    }

    companion object {
        const val SCOPE = "recurring-payments"
        val INTERVALS = setOf("SEMANAL", "MENSAL", "TRIMESTRAL", "SEMESTRAL", "ANUAL")
        val END_TO_END_ID = Regex("^E\\d{8}\\d{12}[a-zA-Z0-9]{11}$")
    }
}

fun unprocessable(
    code: String,
    detail: String,
) = OfbException(HttpStatus.UNPROCESSABLE_ENTITY, code, detail)

fun MockRecurringConsent.toData() =
    RecurringConsentData(
        recurringConsentId = consentId,
        status = status,
        creationDateTime = creationDateTime.toString(),
        statusUpdateDateTime = statusUpdateDateTime.toString(),
        startDateTime = startDate.atStartOfDay().toInstant(java.time.ZoneOffset.UTC).toString(),
        expirationDateTime = endDate.atStartOfDay().toInstant(java.time.ZoneOffset.UTC).toString(),
        creditors = listOf(creditor),
        recurringConfiguration =
            mapOf(
                "automatic" to
                    mapOf(
                        "contractId" to contractId,
                        "interval" to interval,
                        "maximumVariableAmount" to maximumAmount.toPlainString(),
                        "isRetryAccepted" to retryAccepted,
                    ),
            ),
        rejection =
            rejectionReason?.let {
                mapOf(
                    "rejectedBy" to "USUARIO",
                    "rejectedFrom" to "DETENTORA",
                    "reason" to mapOf("code" to it),
                )
            },
        revocation = revokedBy?.let { RevocationDto(it, revokedFrom!!, statusUpdateDateTime.toString(), Reason(revocationReason!!)) },
    )

fun MockPayment.toData() =
    PaymentData(
        recurringPaymentId = paymentId,
        recurringConsentId = consentId,
        endToEndId = endToEndId,
        creationDateTime = creationDateTime.toString(),
        statusUpdateDateTime = statusUpdateDateTime.toString(),
        date = date.toString(),
        status = status,
        payment = AmountDto(amount.toPlainString()),
        paymentReference = reference,
        creditorAccount = creditorAccount,
        originalRecurringPaymentId = originalPaymentId,
        rejectionReason = rejectionReason?.let { Reason(it) },
        cancellation =
            cancellationReason?.let {
                mapOf(
                    "reason" to it,
                    "cancelledFrom" to cancelledFrom,
                    "cancelledAt" to statusUpdateDateTime.toString(),
                )
            },
    )
