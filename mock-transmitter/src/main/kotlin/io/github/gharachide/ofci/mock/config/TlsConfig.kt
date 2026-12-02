package io.github.gharachide.ofci.mock.config

import io.github.gharachide.ofci.mock.web.OfbException
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.catalina.connector.Connector
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.HandlerExceptionResolver
import java.security.cert.X509Certificate

/**
 * Dois canais, como numa transmissora real:
 * - porta principal (8443): HTTPS com mTLS obrigatório (`client-auth: need`), para PAR, token e APIs;
 * - porta extra (8081): HTTP para o que o navegador e o público acessam (autorização, descoberta, JWKS, Diretório).
 */
@Configuration
class TlsConfig {
    @Bean
    fun frontChannelConnector(properties: MockProperties) =
        WebServerFactoryCustomizer<TomcatServletWebServerFactory> { factory ->
            if (properties.frontChannelPort > 0) {
                factory.addAdditionalTomcatConnectors(
                    Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL).apply {
                        port =
                            properties.frontChannelPort
                    },
                )
            }
        }
}

/** Certificado de cliente apresentado no handshake mTLS (atributo padrão do Servlet). */
fun HttpServletRequest.clientCertificate(): X509Certificate? =
    (getAttribute("jakarta.servlet.request.X509Certificate") as? Array<*>)?.firstOrNull() as? X509Certificate

/** Impede que endpoints do back-channel sejam chamados pela porta sem mTLS. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
class ChannelGuard(
    private val properties: MockProperties,
    @Qualifier("handlerExceptionResolver") private val resolver: HandlerExceptionResolver,
) : OncePerRequestFilter() {
    private val backChannel = Regex("^/[^/]+/(auth/par|auth/token|open-banking/.*)$")

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val onFrontChannel = properties.frontChannelPort > 0 && request.localPort == properties.frontChannelPort
        if (onFrontChannel && backChannel.matches(request.requestURI)) {
            resolver.resolveException(
                request,
                response,
                null,
                OfbException(HttpStatus.FORBIDDEN, "mtls_required", "Este endpoint só aceita conexões mTLS (use o mtls_endpoint_aliases)"),
            )
            return
        }
        chain.doFilter(request, response)
    }
}
