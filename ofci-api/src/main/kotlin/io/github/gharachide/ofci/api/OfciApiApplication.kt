package io.github.gharachide.ofci.api

import io.github.gharachide.ofci.api.config.OfciProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(OfciProperties::class)
class OfciApiApplication

fun main(args: Array<String>) {
    runApplication<OfciApiApplication>(*args)
}
