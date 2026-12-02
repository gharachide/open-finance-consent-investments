package io.github.gharachide.ofci.core.domain.payment

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields
import java.util.UUID

/** Valor em reais, sempre positivo e com duas casas, no formato da especificação (`"1500.00"`). */
@JvmInline
value class Money private constructor(
    val value: BigDecimal,
) : Comparable<Money> {
    override fun compareTo(other: Money): Int = value.compareTo(other.value)

    /** Formato do Open Finance Brasil: ponto decimal e exatamente duas casas. */
    override fun toString(): String = value.toPlainString()

    companion object {
        fun of(raw: String): Money = of(BigDecimal(raw))

        fun of(raw: BigDecimal): Money {
            require(raw.signum() > 0) { "O valor deve ser positivo" }
            require(raw.stripTrailingZeros().scale() <= 2) { "O valor aceita no máximo duas casas decimais" }
            return Money(raw.setScale(2, RoundingMode.UNNECESSARY))
        }
    }
}

/** Identificador interno de um consentimento recorrente (Pix Automático). */
@JvmInline
value class RecurringConsentId(
    val value: UUID,
) {
    override fun toString(): String = value.toString()

    companion object {
        fun new() = RecurringConsentId(UUID.randomUUID())

        fun parse(raw: String) = RecurringConsentId(UUID.fromString(raw))
    }
}

/** Identificador interno de uma cobrança (um pagamento do Pix Automático). */
@JvmInline
value class PaymentId(
    val value: UUID,
) {
    override fun toString(): String = value.toString()

    companion object {
        fun new() = PaymentId(UUID.randomUUID())

        fun parse(raw: String) = PaymentId(UUID.fromString(raw))
    }
}

/**
 * Periodicidade do Pix Automático. Cada período aceita **uma** cobrança (as retentativas
 * de uma cobrança rejeitada não contam como cobrança nova).
 */
enum class Interval(
    private val prefix: String,
) {
    SEMANAL("W"),
    MENSAL("M"),
    TRIMESTRAL("Q"),
    SEMESTRAL("S"),
    ANUAL("Y"),
    ;

    /** Referência do período de uma data, como `M12-2026` (mensal) ou `W49-2026` (semanal). */
    fun reference(date: LocalDate): String =
        when (this) {
            SEMANAL -> "$prefix${date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)}-${date.get(IsoFields.WEEK_BASED_YEAR)}"
            MENSAL -> "$prefix${date.monthValue}-${date.year}"
            TRIMESTRAL -> "$prefix${date.get(IsoFields.QUARTER_OF_YEAR)}-${date.year}"
            SEMESTRAL -> "$prefix${if (date.monthValue <= 6) 1 else 2}-${date.year}"
            ANUAL -> "$prefix${date.year}"
        }
}

/** Quem recebe: a escola, no exemplo do projeto. */
data class Creditor(
    val name: String,
    val cnpj: String,
    val account: CreditorAccount,
) {
    init {
        require(cnpj.matches(Regex("^\\d{14}$"))) { "CNPJ do recebedor deve ter 14 dígitos" }
        require(name.isNotBlank()) { "Nome do recebedor é obrigatório" }
    }
}

/** Conta do recebedor. Em produção, viria do DICT (chave Pix) ou do QR Code. */
data class CreditorAccount(
    val ispb: String,
    val issuer: String,
    val number: String,
    val accountType: String,
) {
    init {
        require(ispb.matches(Regex("^\\d{8}$"))) { "ISPB deve ter 8 dígitos" }
    }
}

/**
 * `endToEndId` do Pix, gerado pela iniciadora: `E` + ISPB (8) + `yyyyMMddHHmm` + 11 caracteres.
 * É a chave de conciliação do pagamento no SPI.
 */
object EndToEndId {
    private val alphabet = ('a'..'z') + ('A'..'Z') + ('0'..'9')
    private val random = java.security.SecureRandom()
    private val format =
        java.time.format.DateTimeFormatter
            .ofPattern("yyyyMMddHHmm")
    val PATTERN = Regex("^E\\d{8}\\d{12}[a-zA-Z0-9]{11}$")

    fun generate(
        initiatorIspb: String,
        at: java.time.Instant,
    ): String {
        val stamp = format.format(at.atZone(java.time.ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES))
        val suffix = (1..11).map { alphabet[random.nextInt(alphabet.size)] }.joinToString("")
        return "E$initiatorIspb$stamp$suffix"
    }
}
