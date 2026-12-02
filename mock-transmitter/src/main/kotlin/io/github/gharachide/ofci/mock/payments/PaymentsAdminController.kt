package io.github.gharachide.ofci.mock.payments

import io.github.gharachide.ofci.mock.config.Banks
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal

/**
 * Controles do banco simulado para a demonstração e os testes. No mundo real, cada um destes é
 * algo que acontece fora da iniciadora: o pagador revoga no app, o saldo muda, o dia passa,
 * a rede perde uma resposta.
 */
@RestController
class PaymentsAdminController(
    private val banks: Banks,
    private val engine: PaymentEngine,
    private val tokens: io.github.gharachide.ofci.mock.auth.Tokens,
    private val investments: io.github.gharachide.ofci.mock.investments.InvestmentCatalog,
) {
    /** Liga ou desliga as APIs de investimentos do banco (503), para ver a consolidação parcial. */
    @PostMapping("/admin/{bankId}/faults/investments-unavailable")
    fun investmentsUnavailable(
        @PathVariable bankId: String,
        @RequestParam(defaultValue = "true") enabled: Boolean,
    ): Map<String, Any> {
        banks.get(bankId)
        if (enabled) investments.unavailable += bankId else investments.unavailable -= bankId
        return mapOf("bankId" to bankId, "investmentsUnavailable" to enabled)
    }

    /** O banco "reinicia" e esquece os tokens de aplicação. A iniciadora precisa pedir outro sozinha. */
    @PostMapping("/admin/{bankId}/faults/forget-application-tokens")
    fun forgetTokens(
        @PathVariable bankId: String,
    ): Map<String, Any> {
        banks.get(bankId)
        return mapOf("bankId" to bankId, "forgottenTokens" to tokens.forgetApplicationTokens(bankId))
    }

    /** O responsável revoga o Pix Automático direto no app do banco. */
    @PostMapping("/admin/{bankId}/recurring-consents/revoke")
    fun revokeInBankApp(
        @PathVariable bankId: String,
        @RequestParam consentId: String,
    ): Map<String, Any?> {
        banks.get(bankId)
        val consent =
            engine.consent(consentId)?.takeIf { it.bankId == bankId && it.status == RecurringStatus.AUTHORISED }
                ?: throw unprocessable("STATUS_INVALIDO", "Só consentimentos autorizados podem ser revogados")
        val revoked = engine.revoke(consent.consentId, "USUARIO", "DETENTORA", "REVOGADO_USUARIO")
        return mapOf("recurringConsentId" to revoked.consentId, "status" to revoked.status)
    }

    @PutMapping("/admin/{bankId}/balances/{cpf}")
    fun setBalance(
        @PathVariable bankId: String,
        @PathVariable cpf: String,
        @RequestParam amount: BigDecimal,
    ): Map<String, Any> {
        banks.get(bankId)
        engine.setBalance(bankId, cpf, amount)
        return mapOf("cpf" to cpf, "balance" to amount.toPlainString())
    }

    @GetMapping("/admin/{bankId}/balances/{cpf}")
    fun balance(
        @PathVariable bankId: String,
        @PathVariable cpf: String,
    ) = mapOf("cpf" to cpf, "balance" to engine.balance(bankId, cpf).toPlainString())

    /** Adianta o relógio do banco: pagamentos agendados para os próximos dias são executados. */
    @PostMapping("/admin/clock/advance")
    fun advance(
        @RequestParam days: Long,
    ) = mapOf("today" to engine.advanceDays(days).toString())

    /** O próximo pagamento é criado, mas a resposta "se perde" (504). Testa a idempotência da iniciadora. */
    @PostMapping("/admin/{bankId}/faults/lose-next-payment-response")
    fun loseNext(
        @PathVariable bankId: String,
        @RequestParam(defaultValue = "1") count: Int,
    ): Map<String, Any> {
        banks.get(bankId)
        engine.loseNextResponses(bankId, count)
        return mapOf("bankId" to bankId, "lostResponses" to count)
    }

    /** Todos os pagamentos de uma recorrência no banco, para conferir que nada foi duplicado. */
    @GetMapping("/admin/{bankId}/recurring-consents/payments")
    fun payments(
        @PathVariable bankId: String,
        @RequestParam consentId: String,
    ) = engine.payments.values
        .filter { it.bankId == bankId && it.consentId == consentId }
        .sortedBy { it.creationDateTime }
        .map { it.toData() }
}
