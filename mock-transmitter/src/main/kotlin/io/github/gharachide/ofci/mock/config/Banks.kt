package io.github.gharachide.ofci.mock.config

import io.github.gharachide.ofci.mock.web.OfbException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component

data class Bank(
    val id: String,
    val name: String,
    val compeCode: String,
    val cnpj: String,
) {
    /** Prefixo usado nos ids que a transmissora gera, como `urn:bancoa:...`. */
    val urnPrefix: String get() = "urn:${id.replace("-", "")}"
}

@Component
class Banks(
    properties: MockProperties,
) {
    private val banks = properties.banks.associate { it.id to Bank(it.id, it.name, it.compeCode, it.cnpj) }

    fun all(): Collection<Bank> = banks.values

    fun get(id: String): Bank = banks[id] ?: throw OfbException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Instituição $id não existe")
}
