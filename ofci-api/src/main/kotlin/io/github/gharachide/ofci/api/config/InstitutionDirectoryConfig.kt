package io.github.gharachide.ofci.api.config

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import io.github.gharachide.ofci.core.application.port.InstitutionDirectory
import io.github.gharachide.ofci.core.domain.finance.Institution
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.net.URI
import java.text.Normalizer
import java.util.concurrent.atomic.AtomicReference

@JsonIgnoreProperties(ignoreUnknown = true)
data class Participant(
    @JsonProperty("OrganisationName") val organisationName: String,
    @JsonProperty("RegistrationNumber") val registrationNumber: String,
    @JsonProperty("AuthorisationServers") val authorisationServers: List<AuthorisationServer> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AuthorisationServer(
    @JsonProperty("CustomerFriendlyName") val customerFriendlyName: String,
    @JsonProperty("OpenIDDiscoveryDocument") val openIdDiscoveryDocument: String,
    @JsonProperty("ApiResources") val apiResources: List<ApiResource> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApiResource(
    @JsonProperty("ApiFamilyType") val apiFamilyType: String,
    @JsonProperty("ApiDiscoveryEndpoints") val apiDiscoveryEndpoints: List<ApiDiscoveryEndpoint> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApiDiscoveryEndpoint(
    @JsonProperty("ApiEndpoint") val apiEndpoint: String,
)

/**
 * Diretório de participantes. Lê `/participants` do Diretório (como no Diretório Central do
 * Open Finance Brasil), transforma cada Authorisation Server com a API de consentimentos em uma
 * [Institution] e atualiza periodicamente. Nada de URL fixa: issuer e base das APIs vêm do
 * Diretório. Se ele estiver fora, mantém a última lista conhecida (ou a da configuração).
 */
@Component
class DirectoryInstitutionDirectory(
    private val properties: OfciProperties,
    restClientBuilder: RestClient.Builder,
    registry: MeterRegistry,
) : InstitutionDirectory {
    private val log = LoggerFactory.getLogger(javaClass)
    private val restClient = restClientBuilder.build()
    private val institutions = AtomicReference(configured())

    init {
        Gauge
            .builder("ofci.directory.institutions") {
                institutions.get().size
            }.description("Instituições conhecidas pelo Diretório")
            .register(registry)
    }

    override fun all(): List<Institution> = institutions.get()

    override fun find(id: InstitutionId): Institution? = institutions.get().find { it.id == id }

    @EventListener(ApplicationReadyEvent::class)
    fun onStartup() = refresh()

    @Scheduled(fixedDelayString = "\${ofci.directory.refresh-interval:5m}", initialDelayString = "\${ofci.directory.refresh-interval:5m}")
    fun refresh() {
        val url = properties.directory.url?.takeIf { it.isNotBlank() } ?: return
        runCatching {
            restClient
                .get()
                .uri("${url.trimEnd('/')}/participants")
                .retrieve()
                .body<List<Participant>>()
                .orEmpty()
                .flatMap(::toInstitutions)
        }.onSuccess {
            if (it.isNotEmpty()) {
                institutions.set(it)
                log.info("Diretório carregado: {} instituições ({})", it.size, it.joinToString { i -> i.id.value })
            }
        }.onFailure { log.warn("Diretório indisponível, mantendo {} instituições conhecidas: {}", institutions.get().size, it.message) }
    }

    private fun toInstitutions(participant: Participant): List<Institution> =
        participant.authorisationServers.mapNotNull { server ->
            val consents =
                server.apiResources
                    .find { it.apiFamilyType == "consents" }
                    ?.apiDiscoveryEndpoints
                    ?.firstOrNull()
                    ?.apiEndpoint ?: return@mapNotNull null
            Institution(
                id = InstitutionId(slug(server.customerFriendlyName)),
                name = server.customerFriendlyName,
                cnpj = participant.registrationNumber,
                issuer = URI(server.openIdDiscoveryDocument.removeSuffix("/.well-known/openid-configuration")),
                apiBaseUrl = URI(consents.substringBefore("/consents/")),
            )
        }

    private fun configured() =
        properties.institutions.map {
            Institution(InstitutionId(it.id), it.name, it.cnpj, URI(it.issuer.trimEnd('/')), URI(it.apiBaseUrl.trimEnd('/')))
        }

    private fun slug(name: String) =
        Normalizer
            .normalize(name.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "")
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
}
