package io.github.gharachide.ofci.core.domain.shared

/**
 * CPF (Cadastro de Pessoas Físicas), o identificador do titular usado em `loggedUser.document`
 * nas APIs de consentimento do Open Finance Brasil.
 *
 * Valida os dígitos verificadores e nunca expõe o número completo em [toString],
 * para que o dado pessoal não vaze em logs (LGPD).
 */
@JvmInline
value class Cpf private constructor(
    val value: String,
) {
    /** Versão mascarada, segura para logs: `***.456.789-**`. */
    fun masked(): String = "***.${value.substring(3, 6)}.${value.substring(6, 9)}-**"

    override fun toString(): String = masked()

    companion object {
        fun of(raw: String): Cpf {
            val digits = raw.filter(Char::isDigit)
            require(isValid(digits)) { "CPF inválido" }
            return Cpf(digits)
        }

        fun isValid(raw: String): Boolean {
            val digits = raw.filter(Char::isDigit)
            if (digits.length != 11 || digits.all { it == digits[0] }) return false
            val numbers = digits.map { it.digitToInt() }
            return checkDigit(numbers, 9) == numbers[9] && checkDigit(numbers, 10) == numbers[10]
        }

        private fun checkDigit(
            numbers: List<Int>,
            length: Int,
        ): Int {
            val sum = (0 until length).sumOf { numbers[it] * (length + 1 - it) }
            val rest = (sum * 10) % 11
            return if (rest == 10) 0 else rest
        }
    }
}
