package com.haawks.identity.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.identity.service.PasswordResetOtpService
import com.haawks.identity.service.RateLimitedException
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * Route-level contract tests for the forgot-password routes (PRD §5.5).
 * The service is mocked — the OTP/Redis/SMTP behaviour is covered by
 * [com.haawks.identity.service.PasswordResetOtpService] semantics; here we
 * pin the HTTP status + body shapes the frontend depends on.
 */
class PasswordResetOtpControllerTest {

    private lateinit var mockMvc: org.springframework.test.web.servlet.MockMvc
    private lateinit var service: PasswordResetOtpService
    private val mapper = ObjectMapper()

    @BeforeEach
    fun setUp() {
        service = mockk()
        val controller = PasswordResetOtpController(service)
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build()
    }

    @Test
    fun `send returns 200 with masked email and ttl`() {
        every { service.send("owner@haawks.test") } returns
            PasswordResetOtpService.OtpIssued(masked = "o***@haawks.test", expiresInSeconds = 300)

        mockMvc.perform(
            post("/api/v1/auth/password-reset/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("email" to "owner@haawks.test")))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.masked").value("o***@haawks.test"))
            .andExpect(jsonPath("$.expiresIn").value(300))
    }

    @Test
    fun `send maps RateLimited to 429 with error message`() {
        every { service.send(any()) } throws RateLimitedException("Cool down first")

        mockMvc.perform(
            post("/api/v1/auth/password-reset/resend")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("email" to "owner@haawks.test")))
        )
            .andExpect(status().isTooManyRequests)
            .andExpect(jsonPath("$.error").value("Cool down first"))
    }

    @Test
    fun `send maps not-configured to 400`() {
        every { service.send(any()) } throws
            IllegalArgumentException("Password reset is not configured for this deployment")

        mockMvc.perform(
            post("/api/v1/auth/password-reset/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(mapOf("email" to "owner@haawks.test")))
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error").value("Password reset is not configured for this deployment"))
    }

    @Test
    fun `verify returns 200 reset true`() {
        every { service.verify("owner@haawks.test", "123456", "NewPass123!") } just Runs

        mockMvc.perform(
            post("/api/v1/auth/password-reset/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    mapper.writeValueAsString(
                        mapOf("email" to "owner@haawks.test", "code" to "123456", "newPassword" to "NewPass123!")
                    )
                )
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.reset").value(true))
    }

    @Test
    fun `verify maps RateLimited to 429`() {
        every { service.verify(any(), any(), any()) } throws RateLimitedException("Too many attempts")

        mockMvc.perform(
            post("/api/v1/auth/password-reset/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    mapper.writeValueAsString(
                        mapOf("email" to "owner@haawks.test", "code" to "123456", "newPassword" to "NewPass123!")
                    )
                )
        )
            .andExpect(status().isTooManyRequests)
            .andExpect(jsonPath("$.reset").value(false))
    }

    @Test
    fun `verify maps wrong code to 401`() {
        every { service.verify(any(), any(), any()) } throws IllegalArgumentException("Invalid or expired code")

        mockMvc.perform(
            post("/api/v1/auth/password-reset/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    mapper.writeValueAsString(
                        mapOf("email" to "owner@haawks.test", "code" to "123456", "newPassword" to "NewPass123!")
                    )
                )
        )
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.reset").value(false))
    }

    @Test
    fun `verify maps suspended account to 409`() {
        every { service.verify(any(), any(), any()) } throws IllegalStateException("Account suspended")

        mockMvc.perform(
            post("/api/v1/auth/password-reset/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    mapper.writeValueAsString(
                        mapOf("email" to "owner@haawks.test", "code" to "123456", "newPassword" to "NewPass123!")
                    )
                )
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.reset").value(false))
    }
}
