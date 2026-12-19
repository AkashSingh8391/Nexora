package com.nexora.core.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.JacksonModule
import tools.jackson.module.kotlin.KotlinModule as Jackson3KotlinModule

@Configuration
class JacksonConfig {

    /** Jackson 2 mapper for the app's own JSON I/O (outbox event payloads,
     *  cached reads, etc.). Unchanged — the web layer no longer uses it. */
    @Bean
    fun objectMapper(): ObjectMapper = ObjectMapper().registerModules(
        JavaTimeModule(),
        KotlinModule.Builder().build(),
        SimpleModule().addSerializer(java.util.UUID::class.java, UUIDSerializer())
    )

    /**
     * Spring Boot 4's MVC web layer binds `@RequestBody` with a Jackson 3
     * (tools.jackson) mapper, whose auto-config collects every
     * [tools.jackson.databind.JacksonModule] bean — the Jackson 2
     * `jackson-module-kotlin` on the classpath does NOT register here.
     *
     * Without this, Kotlin request DTOs whose constructor params all carry
     * defaults (UpdateFolderRequest rename/move, MoveDocumentRequest,
     * UpdateClientRequest, …) fail to deserialize: Kotlin emits a no-arg
     * constructor, Jackson falls back to no-arg + setter binding, and `val`
     * properties have no setters → 400 "Malformed request body" on exactly
     * those PATCH/PUT bodies. Required-arg DTOs (CreateFolderRequest) keep
     * working via creator detection — which is why folder CREATE was fine
     * while folder RENAME was not.
     */
    @Bean
    fun jackson3KotlinModule(): JacksonModule = Jackson3KotlinModule.Builder().build()
}
