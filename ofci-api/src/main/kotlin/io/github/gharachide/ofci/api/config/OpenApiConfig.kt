package io.github.gharachide.ofci.api.config

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.info.License
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class OpenApiConfig {
    @Bean
    fun openApi(): OpenAPI =
        OpenAPI().info(
            Info()
                .title("OFCI API")
                .version("0.1.0")
                .description(
                    "Agregador financeiro sobre o Open Finance Brasil. Para testar, envie um CPF válido no header " +
                        "X-User-Cpf (ex.: 52998224725), conecte um banco em POST /api/v1/consents e abra a authorizationUrl.",
                ).license(License().name("MIT").url("https://opensource.org/licenses/MIT")),
        )
}
