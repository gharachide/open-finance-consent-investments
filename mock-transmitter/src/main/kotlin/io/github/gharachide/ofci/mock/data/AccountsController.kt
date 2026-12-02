package io.github.gharachide.ofci.mock.data

import io.github.gharachide.ofci.mock.auth.Tokens
import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.config.MockProperties
import io.github.gharachide.ofci.mock.config.clientCertificate
import io.github.gharachide.ofci.mock.web.Envelope
import io.github.gharachide.ofci.mock.web.paged
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import kotlin.random.Random

data class AccountData(
    val brandName: String,
    val companyCnpj: String,
    val type: String,
    val compeCode: String,
    val branchCode: String,
    val number: String,
    val checkDigit: String,
    val accountId: String,
)

/**
 * Accounts API v2 (só a listagem). Serve para provar, ponta a ponta, que o token emitido para o
 * consentimento abre os dados, e só quando apresentado com o certificado certo.
 */
@RestController
@RequestMapping("/{bankId}/open-banking/accounts/v2/accounts")
class AccountsController(
    private val banks: Banks,
    private val tokens: Tokens,
    private val properties: MockProperties,
) {
    @GetMapping
    fun list(
        @PathVariable bankId: String,
        @RequestHeader("Authorization") authorization: String,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam("page-size", defaultValue = "25") pageSize: Int,
        request: HttpServletRequest,
    ): Envelope<List<AccountData>> {
        val bank = banks.get(bankId)
        val consent = tokens.requireConsent(bankId, authorization, request.clientCertificate(), "ACCOUNTS_READ")
        // Dados determinísticos por banco e CPF: o mesmo usuário sempre vê as mesmas contas.
        val random = Random("${bank.id}:${consent.cpf}".hashCode())
        val accounts =
            listOf("CONTA_DEPOSITO_A_VISTA", "CONTA_POUPANCA").take(random.nextInt(1, 3)).mapIndexed { i, type ->
                AccountData(
                    brandName = bank.name,
                    companyCnpj = bank.cnpj,
                    type = type,
                    compeCode = bank.compeCode,
                    branchCode = "%04d".format(random.nextInt(1, 9999)),
                    number = "%08d".format(random.nextInt(10_000_000, 99_999_999)),
                    checkDigit = random.nextInt(0, 10).toString(),
                    accountId = UUID.nameUUIDFromBytes("${bank.id}:${consent.cpf}:$i".toByteArray()).toString(),
                )
            }
        return paged(accounts, "${properties.mtlsBaseUrl}/$bankId/open-banking/accounts/v2/accounts", page, pageSize)
    }
}
