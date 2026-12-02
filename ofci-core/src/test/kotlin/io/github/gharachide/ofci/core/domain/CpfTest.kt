package io.github.gharachide.ofci.core.domain

import io.github.gharachide.ofci.core.domain.shared.Cpf
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class CpfTest {
    @ParameterizedTest
    @ValueSource(strings = ["529.982.247-25", "52998224725", "111.444.777-35"])
    fun `aceita CPFs com digitos verificadores validos`(raw: String) {
        Cpf.isValid(raw) shouldBe true
    }

    @ParameterizedTest
    @ValueSource(strings = ["529.982.247-24", "111.111.111-11", "123", "", "abc.def.ghi-jk"])
    fun `rejeita CPFs invalidos`(raw: String) {
        Cpf.isValid(raw) shouldBe false
        assertThrows<IllegalArgumentException> { Cpf.of(raw) }
    }

    @Test
    fun `nunca expoe o numero completo no toString`() {
        val cpf = Cpf.of("529.982.247-25")
        cpf.toString() shouldNotContain "52998224725"
        cpf.masked() shouldBe "***.982.247-**"
        cpf.value shouldBe "52998224725"
    }
}
