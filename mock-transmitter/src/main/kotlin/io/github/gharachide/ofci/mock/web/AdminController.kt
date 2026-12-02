package io.github.gharachide.ofci.mock.web

import io.github.gharachide.ofci.mock.auth.Tokens
import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.consent.ConsentStore
import io.github.gharachide.ofci.mock.consent.Status
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Simula ações que o usuário faz direto no app do banco, fora do OFCI. A principal: revogar o
 * consentimento por lá. O OFCI precisa descobrir isso sozinho (job de sincronização).
 */
@RestController
@RequestMapping("/admin/{bankId}")
class AdminController(
    private val banks: Banks,
    private val store: ConsentStore,
    private val tokens: Tokens,
) {
    @PostMapping("/consents/revoke")
    fun revokeInBankApp(
        @PathVariable bankId: String,
        @org.springframework.web.bind.annotation.RequestParam consentId: String,
    ): Map<String, Any?> {
        banks.get(bankId)
        val consent =
            store.update(consentId) {
                if (it.bankId != bankId || it.status != Status.AUTHORISED) {
                    throw OfbException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "CONSENTIMENTO_NAO_AUTORIZADO",
                        "Só consentimentos autorizados podem ser revogados",
                    )
                }
                it.reject("USER", "CUSTOMER_MANUALLY_REVOKED")
            }
        tokens.revokeForConsent(consentId)
        return mapOf("consentId" to consent.consentId, "status" to consent.status, "reason" to consent.rejection?.reason)
    }
}
