package io.github.gharachide.ofci.api.ofb

import io.github.gharachide.ofci.api.config.OfciProperties
import io.github.gharachide.ofci.api.security.ClientJwtFactory
import io.github.gharachide.ofci.core.application.port.AccountsGateway
import io.github.gharachide.ofci.core.application.port.ConsentCreation
import io.github.gharachide.ofci.core.application.port.ConsentGateway
import io.github.gharachide.ofci.core.application.port.CustomerContext
import io.github.gharachide.ofci.core.application.port.RemoteConsent
import io.github.gharachide.ofci.core.application.usecase.ConsentRejectedAtTransmitterException
import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.auth.TokenSet
import io.github.gharachide.ofci.core.domain.consent.Consent
import io.github.gharachide.ofci.core.domain.consent.ConsentStatus
import io.github.gharachide.ofci.core.domain.consent.Permission
import io.github.gharachide.ofci.core.domain.consent.RejectedBy
import io.github.gharachide.ofci.core.domain.consent.Rejection
import io.github.gharachide.ofci.core.domain.consent.RejectionReason
import io.github.gharachide.ofci.core.domain.finance.Account
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.investment.InvestmentProduct
import io.github.gharachide.ofci.core.domain.shared.InvalidAuthorizationException
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Component
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.util.UriComponentsBuilder
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Jornada de consentimento contra a transmissora, no perfil FAPI-BR:
 * 1. `POST /consents` com token de client_credentials (mTLS + private_key_jwt);
 * 2. PAR com request object assinado (PKCE S256 + nonce + state), via alias mTLS;
 * 3. troca do `code` por tokens, validando `id_token` e o binding do access token ao certificado;
 * 4. renovação (`/extends`), consulta e revogação.
 */
@Component
class OfbConsentGateway(
    private val client: OfbClient,
    private val tokens: CertificateBoundTokens,
    private val jwtFactory: ClientJwtFactory,
    private val properties: OfciProperties,
    private val clock: Clock,
) : ConsentGateway {
    private fun consentsUrl(institution: Institution) = "${institution.apiBaseUrl}/consents/v3/consents"

    override suspend fun createConsent(
        institution: Institution,
        request: ConsentCreation,
    ): RemoteConsent {
        val body =
            ConsentRequestBody(
                ConsentRequestBody.Data(
                    loggedUser = LoggedUserDto(LoggedUserDto.Document(request.owner.value)),
                    permissions = request.permissions.map { it.name },
                    expirationDateTime = request.expiresAt.truncatedTo(ChronoUnit.SECONDS).toString(),
                ),
            )
        return client
            .withClientToken(institution) { token ->
                client.exchange<OfbResponse<ConsentDto>>(
                    institution,
                    "consents:create",
                    HttpMethod.POST,
                    consentsUrl(institution),
                    token,
                    body,
                )
            }!!
            .data
            .toRemote()
    }

    override suspend fun fetchConsent(
        institution: Institution,
        externalId: String,
    ): RemoteConsent =
        client
            .withClientToken(institution) { token ->
                client.exchange<OfbResponse<ConsentDto>>(
                    institution,
                    "consents:get",
                    HttpMethod.GET,
                    "${consentsUrl(institution)}/$externalId",
                    token,
                )
            }!!
            .data
            .toRemote()

    override suspend fun revokeConsent(
        institution: Institution,
        externalId: String,
    ) {
        client.withClientToken(institution) { token ->
            client.exchange<Unit>(institution, "consents:delete", HttpMethod.DELETE, "${consentsUrl(institution)}/$externalId", token)
        }
    }

    override suspend fun authorizationUrl(
        institution: Institution,
        consent: Consent,
        session: AuthorizationSession,
    ): URI {
        // Um escopo por API de dados, como na especificação: o token só abre o que foi consentido.
        val investments = InvestmentProduct.readableWith(consent.permissions).map { it.scope }
        val scopes = listOf("openid", "consent:${consent.externalId}", "accounts", "resources") + investments
        return pushAuthorization(institution, scopes.joinToString(" "), session)
    }

    /** PAR com request object assinado (PKCE + nonce + state), via alias mTLS. Comum às jornadas de dados e de pagamento. */
    suspend fun pushAuthorization(
        institution: Institution,
        scope: String,
        session: AuthorizationSession,
    ): URI {
        val discovery = client.discovery(institution)
        val requestObject =
            jwtFactory.requestObject(
                audience = discovery.issuer,
                claims =
                    mapOf(
                        "response_type" to "code",
                        "redirect_uri" to properties.redirectUri,
                        "scope" to scope,
                        "state" to session.state,
                        "nonce" to session.nonce,
                        "code_challenge" to session.pkce.codeChallenge,
                        "code_challenge_method" to session.pkce.method,
                    ),
            )
        val form =
            LinkedMultiValueMap<String, String>().apply {
                add("client_id", properties.clientId)
                add("request", requestObject)
                add("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
                add("client_assertion", jwtFactory.clientAssertion(discovery.issuer))
            }
        val par = client.postForm(institution, "par", discovery.mtlsParEndpoint, form)
        return UriComponentsBuilder
            .fromUriString(discovery.authorizationEndpoint)
            .queryParam("client_id", properties.clientId)
            .queryParam("request_uri", par.getValue("request_uri"))
            .encode()
            .build()
            .toUri()
    }

    override suspend fun exchangeCode(
        institution: Institution,
        code: String,
        session: AuthorizationSession,
    ): TokenSet {
        val response =
            client.requestToken(
                institution,
                "authorization_code",
                mapOf("code" to code, "redirect_uri" to properties.redirectUri, "code_verifier" to session.pkce.codeVerifier),
            )
        val idToken = response.idToken ?: throw InvalidAuthorizationException("A transmissora não devolveu id_token")
        tokens.validateIdToken(institution, idToken, session.nonce)
        tokens.requireBoundToUs(institution, response.accessToken)
        return TokenSet(
            accessToken = response.accessToken,
            refreshToken = response.refreshToken,
            expiresAt = clock.instant().plusSeconds(response.expiresIn),
            scope = response.scope.orEmpty(),
        )
    }

    override suspend fun extendConsent(
        institution: Institution,
        consent: Consent,
        newExpiration: Instant,
        customer: CustomerContext,
    ): RemoteConsent {
        val body =
            ExtendConsentBody(
                ExtendConsentBody.Data(
                    expirationDateTime = newExpiration.truncatedTo(ChronoUnit.SECONDS).toString(),
                    loggedUser = LoggedUserDto(LoggedUserDto.Document(consent.owner.value)),
                ),
            )
        return client
            .exchange<OfbResponse<ConsentDto>>(
                institution,
                "consents:extend",
                HttpMethod.POST,
                "${consentsUrl(institution)}/${consent.externalId}/extends",
                tokens.forConsent(institution, consent),
                body,
                mapOf("x-fapi-customer-ip-address" to customer.ipAddress, "x-customer-user-agent" to customer.userAgent),
            )!!
            .data
            .toRemote()
    }
}

/** Accounts API v2: prova de que o token vinculado ao certificado abre os dados do consentimento. */
@Component
class OfbAccountsGateway(
    private val client: OfbClient,
    private val tokens: CertificateBoundTokens,
) : AccountsGateway {
    override suspend fun accounts(
        institution: Institution,
        consent: Consent,
    ): List<Account> {
        val response =
            try {
                client.exchange<OfbResponse<List<AccountDto>>>(
                    institution,
                    "accounts:list",
                    HttpMethod.GET,
                    "${institution.apiBaseUrl}/accounts/v2/accounts",
                    tokens.forConsent(institution, consent),
                )!!
            } catch (e: TransmitterException) {
                // 401 numa API de dados: token invalidado ou consentimento encerrado no banco. O caso de uso confirma via GET /consents.
                if (e.status == 401) throw ConsentRejectedAtTransmitterException(e.message ?: "", e)
                throw e
            }
        return response.data.map {
            Account(institution.id, it.accountId, it.brandName, it.type, it.compeCode, it.branchCode, it.number, it.checkDigit)
        }
    }
}

internal fun ConsentDto.toRemote() =
    RemoteConsent(
        externalId = consentId,
        status = ConsentStatus.valueOf(status),
        permissions = permissions.mapNotNull { p -> Permission.entries.find { it.name == p } }.toSet(),
        expiresAt = expirationDateTime?.let(Instant::parse),
        rejection =
            rejection?.let { r ->
                val reason = RejectionReason.entries.find { it.name == r.reason.code } ?: RejectionReason.CONSENT_TECHNICAL_ISSUE
                val by = RejectedBy.entries.find { it.name == r.rejectedBy } ?: RejectedBy.ASPSP
                Rejection(reason, by)
            },
    )
