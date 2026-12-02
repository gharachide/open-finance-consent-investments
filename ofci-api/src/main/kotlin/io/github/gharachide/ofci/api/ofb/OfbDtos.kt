package io.github.gharachide.ofci.api.ofb

/** DTOs das APIs do Open Finance Brasil. Campos desconhecidos são ignorados (compatibilidade evolutiva). */
data class OfbResponse<T>(
    val data: T,
    val links: OfbLinks? = null,
)

data class OfbLinks(
    val self: String? = null,
    val next: String? = null,
)

data class LoggedUserDto(
    val document: Document,
) {
    data class Document(
        val identification: String,
        val rel: String = "CPF",
    )
}

data class ConsentRequestBody(
    val data: Data,
) {
    data class Data(
        val loggedUser: LoggedUserDto,
        val permissions: List<String>,
        val expirationDateTime: String,
    )
}

data class ExtendConsentBody(
    val data: Data,
) {
    data class Data(
        val expirationDateTime: String,
        val loggedUser: LoggedUserDto,
    )
}

data class ConsentDto(
    val consentId: String,
    val status: String,
    val permissions: List<String>,
    val expirationDateTime: String? = null,
    val rejection: RejectionDto? = null,
) {
    data class RejectionDto(
        val rejectedBy: String,
        val reason: Reason,
    )

    data class Reason(
        val code: String,
    )
}

data class AccountDto(
    val accountId: String,
    val brandName: String,
    val type: String,
    val compeCode: String,
    val branchCode: String? = null,
    val number: String,
    val checkDigit: String,
)
