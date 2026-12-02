package io.github.gharachide.ofci.core.domain

import io.github.gharachide.ofci.core.domain.auth.AuthorizationSession
import io.github.gharachide.ofci.core.domain.auth.Pkce
import io.github.gharachide.ofci.core.domain.shared.ConsentId
import io.github.gharachide.ofci.core.domain.shared.InstitutionId
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.time.Instant

class PkceTest {
    @Test
    fun `calcula o code_challenge S256 do exemplo da RFC 7636`() {
        val pkce = Pkce("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        pkce.codeChallenge shouldBe "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        pkce.method shouldBe "S256"
    }

    @Test
    fun `gera segredos diferentes a cada sessao`() {
        val now = Instant.now()
        val a = AuthorizationSession.start(ConsentId.new(), InstitutionId("banco-a"), now)
        val b = AuthorizationSession.start(ConsentId.new(), InstitutionId("banco-a"), now)
        a.state shouldNotBe b.state
        a.pkce.codeVerifier shouldNotBe b.pkce.codeVerifier
        a.pkce.codeVerifier.length shouldBe 64
        a.isExpired(now.plusSeconds(601)) shouldBe true
    }
}
