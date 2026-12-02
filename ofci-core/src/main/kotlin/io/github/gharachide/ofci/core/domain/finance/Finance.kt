package io.github.gharachide.ofci.core.domain.finance

import io.github.gharachide.ofci.core.domain.shared.InstitutionId

/**
 * Conta lida da Accounts API v2. O OFCI lê contas apenas como prova de que o consentimento
 * e o token vinculado ao certificado funcionam de ponta a ponta.
 */
data class Account(
    val institutionId: InstitutionId,
    val accountId: String,
    val brandName: String,
    val type: String,
    val compeCode: String,
    val branchCode: String?,
    val number: String,
    val checkDigit: String,
) {
    val maskedNumber: String get() = "${"*".repeat(number.length.coerceAtMost(6))}-$checkDigit"
}
