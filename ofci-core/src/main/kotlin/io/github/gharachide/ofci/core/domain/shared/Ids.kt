package io.github.gharachide.ofci.core.domain.shared

import java.util.UUID

/** Identificador de uma instituição transmissora cadastrada no Diretório (ex.: `banco-a`). */
@JvmInline
value class InstitutionId(
    val value: String,
) {
    init {
        require(value.matches(Regex("^[a-z0-9-]{2,64}$"))) { "InstitutionId inválido: $value" }
    }

    override fun toString(): String = value
}

/** Identificador interno do consentimento no OFCI (não confundir com o `consentId` da transmissora). */
@JvmInline
value class ConsentId(
    val value: UUID,
) {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): ConsentId = ConsentId(UUID.randomUUID())

        fun parse(raw: String): ConsentId = ConsentId(UUID.fromString(raw))
    }
}
