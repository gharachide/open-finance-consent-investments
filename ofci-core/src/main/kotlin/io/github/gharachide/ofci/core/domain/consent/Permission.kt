package io.github.gharachide.ofci.core.domain.consent

/**
 * Permissões da API de Consentimentos (v3) do Open Finance Brasil usadas pelo OFCI.
 * Os nomes seguem exatamente o enum `permissions` da especificação.
 */
enum class Permission {
    ACCOUNTS_READ,
    ACCOUNTS_BALANCES_READ,
    ACCOUNTS_TRANSACTIONS_READ,
    ACCOUNTS_OVERDRAFT_LIMITS_READ,
    CREDIT_CARDS_ACCOUNTS_READ,
    CREDIT_CARDS_ACCOUNTS_LIMITS_READ,
    CREDIT_CARDS_ACCOUNTS_TRANSACTIONS_READ,
    CREDIT_CARDS_ACCOUNTS_BILLS_READ,
    CREDIT_CARDS_ACCOUNTS_BILLS_TRANSACTIONS_READ,
    CUSTOMERS_PERSONAL_IDENTIFICATIONS_READ,
    BANK_FIXED_INCOMES_READ,
    CREDIT_FIXED_INCOMES_READ,
    FUNDS_READ,
    VARIABLE_INCOMES_READ,
    TREASURE_TITLES_READ,
    RESOURCES_READ,
}

/**
 * Agrupamentos de dados que o usuário escolhe na tela de consentimento.
 *
 * A especificação proíbe pedir permissões "soltas": cada agrupamento precisa ser solicitado
 * inteiro e sempre acompanhado de `RESOURCES_READ`. Por isso o usuário escolhe grupos e o
 * domínio expande para a lista de permissões.
 */
enum class DataGroup(
    val label: String,
    val permissions: Set<Permission>,
) {
    CADASTRO(
        "Dados cadastrais",
        setOf(Permission.CUSTOMERS_PERSONAL_IDENTIFICATIONS_READ),
    ),
    CONTAS(
        "Saldos, limites e extratos de contas",
        setOf(
            Permission.ACCOUNTS_READ,
            Permission.ACCOUNTS_BALANCES_READ,
            Permission.ACCOUNTS_TRANSACTIONS_READ,
            Permission.ACCOUNTS_OVERDRAFT_LIMITS_READ,
        ),
    ),
    CARTAO_DE_CREDITO(
        "Limites, faturas e transações de cartão de crédito",
        setOf(
            Permission.CREDIT_CARDS_ACCOUNTS_READ,
            Permission.CREDIT_CARDS_ACCOUNTS_LIMITS_READ,
            Permission.CREDIT_CARDS_ACCOUNTS_TRANSACTIONS_READ,
            Permission.CREDIT_CARDS_ACCOUNTS_BILLS_READ,
            Permission.CREDIT_CARDS_ACCOUNTS_BILLS_TRANSACTIONS_READ,
        ),
    ),
    INVESTIMENTOS(
        "Renda fixa bancária e de crédito, Tesouro Direto, fundos e renda variável",
        setOf(
            Permission.BANK_FIXED_INCOMES_READ,
            Permission.CREDIT_FIXED_INCOMES_READ,
            Permission.FUNDS_READ,
            Permission.VARIABLE_INCOMES_READ,
            Permission.TREASURE_TITLES_READ,
        ),
    ),
    ;

    companion object {
        /** Expande os grupos escolhidos para o conjunto de permissões enviado à transmissora. */
        fun permissionsFor(groups: Collection<DataGroup>): Set<Permission> {
            require(groups.isNotEmpty()) { "Selecione ao menos um agrupamento de dados" }
            return groups.flatMapTo(sortedSetOf()) { it.permissions } + Permission.RESOURCES_READ
        }
    }
}
