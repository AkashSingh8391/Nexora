package com.nexora.core.config

import com.nexora.core.dto.UpdateFolderRequest
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule as Jackson3KotlinModule

/**
 * Regression: the Spring Boot 4 MVC web layer binds `@RequestBody` with a
 * Jackson 3 (`tools.jackson`) mapper. All-default Kotlin request DTOs
 * (UpdateFolderRequest — folder rename/move PATCH bodies) must deserialize
 * through that mapper WITH the Jackson 3 Kotlin module registered, else the
 * no-arg-ctor + no-setter fallback throws and the endpoint 400s "Malformed
 * request body" (live repro: POST /folders worked, PUT /folders/{id} did
 * not).
 */
class Jackson3KotlinBodyBindingTest {

    @Test
    fun `an all-default rename body deserializes on the Jackson 3 web mapper`() {
        val mapper = JsonMapper.builder().addModule(Jackson3KotlinModule.Builder().build()).build()
        val body = mapper.readValue("""{"name":"Account"}""".toByteArray(), UpdateFolderRequest::class.java)
        require(body.name == "Account")
        require(body.parentChanged == false)
    }

    @Test
    fun `a move-to-root body deserializes on the Jackson 3 web mapper`() {
        val mapper = JsonMapper.builder().addModule(Jackson3KotlinModule.Builder().build()).build()
        val body = mapper.readValue(
            """{"parentChanged":true,"parentId":null}""".toByteArray(),
            UpdateFolderRequest::class.java
        )
        require(body.parentChanged)
        require(body.parentId == null)
    }

    @Test
    fun `without the module the rename body fails — the exact live 400`() {
        // Documents the pre-fix behaviour: no Kotlin module → the mapper can
        // only use the no-arg constructor and the `val` fields stay null, so
        // Jackson 3 rejects the unknown-property binding.
        val mapper = JsonMapper.builder().build()
        val failed = try {
            mapper.readValue("""{"name":"Account"}""".toByteArray(), UpdateFolderRequest::class.java)
            false
        } catch (_: Exception) {
            true
        }
        require(failed) { "expected the module-less mapper to fail — the bug is gone, update this test" }
    }
}
