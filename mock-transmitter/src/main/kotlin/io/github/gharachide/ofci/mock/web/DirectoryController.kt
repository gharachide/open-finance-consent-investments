package io.github.gharachide.ofci.mock.web

import io.github.gharachide.ofci.mock.config.Banks
import io.github.gharachide.ofci.mock.config.MockProperties
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Diretório de participantes simulado, no formato do endpoint público `/participants` do
 * Diretório Central do Open Finance Brasil (subconjunto dos campos). É daqui que o OFCI
 * descobre os bancos, o documento OIDC de cada um e a base das APIs.
 */
@RestController
class DirectoryController(
    private val banks: Banks,
    private val properties: MockProperties,
) {
    @GetMapping("/directory/participants")
    fun participants(): List<Map<String, Any>> =
        banks.all().map { bank ->
            val issuer = "${properties.publicBaseUrl}/${bank.id}"
            val base = "${properties.mtlsBaseUrl}/${bank.id}"
            mapOf(
                "OrganisationId" to uuid("org:${bank.id}"),
                "Status" to "Active",
                "OrganisationName" to "${bank.name} S.A.",
                "RegistrationNumber" to bank.cnpj,
                "AuthorisationServers" to
                    listOf(
                        mapOf(
                            "AuthorisationServerId" to uuid("as:${bank.id}"),
                            "CustomerFriendlyName" to bank.name,
                            "OpenIDDiscoveryDocument" to "$issuer/.well-known/openid-configuration",
                            "ApiResources" to
                                listOf(
                                    api("consents", "3.2.0", "$base/open-banking/consents/v3/consents"),
                                    api("accounts", "2.4.2", "$base/open-banking/accounts/v2/accounts"),
                                    api("bank-fixed-incomes", "1.0.4", "$base/open-banking/bank-fixed-incomes/v1/investments"),
                                    api("credit-fixed-incomes", "1.0.4", "$base/open-banking/credit-fixed-incomes/v1/investments"),
                                    api("treasure-titles", "1.0.3", "$base/open-banking/treasure-titles/v1/investments"),
                                    api("funds", "1.0.3", "$base/open-banking/funds/v1/investments"),
                                    api("variable-incomes", "1.2.2", "$base/open-banking/variable-incomes/v1/investments"),
                                    api(
                                        "payments-recurring-consents",
                                        "2.0.0",
                                        "$base/open-banking/automatic-payments/v2/recurring-consents",
                                    ),
                                    api(
                                        "payments-pix-recurring-payments",
                                        "2.0.0",
                                        "$base/open-banking/automatic-payments/v2/pix/recurring-payments",
                                    ),
                                ),
                        ),
                    ),
            )
        }

    private fun api(
        family: String,
        version: String,
        endpoint: String,
    ) = mapOf(
        "ApiFamilyType" to family,
        "ApiVersion" to version,
        "ApiDiscoveryEndpoints" to listOf(mapOf("ApiEndpoint" to endpoint)),
    )

    private fun uuid(seed: String) = UUID.nameUUIDFromBytes(seed.toByteArray()).toString()
}
