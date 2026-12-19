package com.nexora.identity.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.identity.service.AuthResponse
import com.nexora.identity.service.AuthService
import com.nexora.identity.service.OtpService
import com.nexora.identity.service.RateLimitedException
import com.nexora.identity.service.TokenPair
import com.nexora.identity.service.UserInfo
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.util.*

class AuthControllerTest {

    private lateinit var mockMvc: MockMvc
    private lateinit var authService: AuthService
    private lateinit var otpService: OtpService
    private lateinit var controller: AuthController
    private val mapper = ObjectMapper()
    private val tenantId = UUID.randomUUID()

    @BeforeEach
    fun setUp() {
        authService = mockk()
        otpService = mockk()
        controller = AuthController(authService, otpService, com.nexora.identity.config.IdentityProperties())
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build()
    }

    @Test
    fun `register returns 201 with firm and admin data`() {
        val firmId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val roleId = UUID.randomUUID()

        every { authService.register(any()) } returns
            AuthResponse(firmId, userId, roleId, "Created")

        val body = mapper.writeValueAsString(
            mapOf(
                "tenantId" to tenantId.toString(),
                "firmName" to "TestCo",
                "adminEmail" to "admin@test.com",
                "adminPassword" to "Pass123!"
            )
        )

        mockMvc.perform(
            post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
        )
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.firmId").value(firmId.toString()))
            .andExpect(jsonPath("$.userId").value(userId.toString()))
            .andExpect(jsonPath("$.roleId").value(roleId.toString()))
            .andExpect(jsonPath("$.message").value("Created"))
    }

    @Test
    fun `send-otp returns masked phone and ttl`() {
        every { otpService.generate("+447700900123") } returns "123456"
        val body = mapper.writeValueAsString(mapOf("phone" to "+447700900123"))

        mockMvc.perform(
            post("/api/v1/auth/send-otp")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.expiresIn").value(300))
            .andExpect(jsonPath("$.masked").value("****0123"))
    }

    @Test
    fun `send-otp returns 429 when rate limited`() {
        every { otpService.generate("+447700900999") } throws RateLimitedException("Too many requests")
        val body = mapper.writeValueAsString(mapOf("phone" to "+447700900999"))

        mockMvc.perform(
            post("/api/v1/auth/send-otp")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
        )
            .andExpect(status().isTooManyRequests)
    }

    @Test
    fun `login delegates to authService`() {
        val pair = TokenPair(
            "acc", "ref", 86400,
            UserInfo(
                UUID.randomUUID(), "u@t.com", null, null,
                UUID.randomUUID(), "ADMIN", "[\"*\"]",
                "ACTIVE",
                UUID.randomUUID(), tenantId
            )
        )
        every { authService.login(any()) } returns pair

        val body = mapper.writeValueAsString(
            mapOf("email" to "user@test.com", "password" to "pass")
        )

        mockMvc.perform(
            post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.accessToken").value("acc"))
            .andExpect(jsonPath("$.refreshToken").value("ref"))
            .andExpect(jsonPath("$.user.roleName").value("ADMIN"))
    }

    @Test
    fun `refresh delegates to authService`() {
        val pair = TokenPair(
            "new-acc", "new-ref", 86400,
            UserInfo(
                UUID.randomUUID(), "u@t.com", null, null,
                UUID.randomUUID(), "ADMIN", "[\"*\"]",
                "ACTIVE",
                UUID.randomUUID(), tenantId
            )
        )
        every { authService.refresh(any()) } returns pair

        val body = mapper.writeValueAsString(mapOf("refreshToken" to "my-token"))

        mockMvc.perform(
            post("/api/v1/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.accessToken").value("new-acc"))
    }
}
