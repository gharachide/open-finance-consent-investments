package io.github.gharachide.ofci.mock.web

import com.fasterxml.jackson.annotation.JsonInclude
import org.springframework.http.HttpStatus
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Envelope padrão das respostas do Open Finance Brasil: `data`, `links` e `meta`. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class Envelope<T>(
    val data: T,
    val links: Links,
    val meta: Meta,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Links(
    val self: String,
    val first: String? = null,
    val prev: String? = null,
    val next: String? = null,
    val last: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Meta(
    val requestDateTime: String = now(),
    val totalRecords: Int? = null,
    val totalPages: Int? = null,
)

data class Amount(
    val amount: String,
    val currency: String = "BRL",
)

data class ErrorEnvelope(
    val errors: List<OfbError>,
    val meta: Meta,
)

data class OfbError(
    val code: String,
    val title: String,
    val detail: String,
)

class OfbException(
    val status: HttpStatus,
    val code: String,
    detail: String,
) : RuntimeException(detail)

fun now(): String = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()

fun <T> single(
    data: T,
    self: String,
) = Envelope(data, Links(self), Meta(totalRecords = 1, totalPages = 1))

/** Paginação no estilo OFB (`page`, `page-size`), com links absolutos. */
fun <T> paged(
    items: List<T>,
    self: String,
    page: Int,
    pageSize: Int,
    extraQuery: String = "",
): Envelope<List<T>> {
    if (page < 1 || pageSize !in 1..1000) throw OfbException(HttpStatus.UNPROCESSABLE_ENTITY, "PARAMETRO_INVALIDO", "Paginação inválida")
    val totalPages = maxOf(1, (items.size + pageSize - 1) / pageSize)
    val slice = items.drop((page - 1) * pageSize).take(pageSize)

    fun link(p: Int) = "$self?page=$p&page-size=$pageSize$extraQuery"
    return Envelope(
        data = slice,
        links =
            Links(
                self = link(page),
                first = link(1),
                prev = if (page > 1) link(page - 1) else null,
                next = if (page < totalPages) link(page + 1) else null,
                last = link(totalPages),
            ),
        meta = Meta(totalRecords = items.size, totalPages = totalPages),
    )
}
