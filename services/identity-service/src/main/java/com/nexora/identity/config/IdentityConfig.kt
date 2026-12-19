package com.nexora.identity.config

import com.nexora.identity.filter.JwtAuthFilter
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.config.Customizer
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain

@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(IdentityProperties::class, OtpProperties::class)
class IdentityConfig {

    @Bean
    fun securityFilterChain(http: HttpSecurity, jwtAuthFilter: JwtAuthFilter): SecurityFilterChain {
        http
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests { auth ->
                auth.requestMatchers(
                    "/api/v1/auth/send-otp",
                    "/api/v1/auth/verify",
                    "/api/v1/auth/register",
                    "/api/v1/auth/login",
                    // Email-code sign-in (Figma "Login" flow): neither step has a
                    // Bearer token yet, so both must be public like /login.
                    "/api/v1/auth/login-code",
                    "/api/v1/auth/verify-code",
                    // Token rotation: the access token is already expired when
                    // this is called (that is the whole point), so it is
                    // public — access is gated by the refresh token itself
                    // (hashed lookup under the RLS session-hint exception).
                    "/api/v1/auth/refresh",
                    // MFA second factor: the client only holds the short-lived
                    // challenge token (5 min) + 6-digit code — no access token
                    // yet, so this step is public like login-code. The
                    // challenge JWT + OTP code are the actual gate.
                    "/api/v1/auth/mfa/verify",
                    // Email-verification OTP module: the user being verified
                    // holds no session yet, so all three routes are public
                    // (the code itself + Redis attempt/cooldown keys gate it).
                    "/api/v1/auth/otp/send",
                    "/api/v1/auth/otp/resend",
                    "/api/v1/auth/otp/verify",
                    // Forgot-password (PRD §5.5): public like the OTP routes —
                    // the user has no session; the reset code + email is the gate.
                    "/api/v1/auth/password-reset/send",
                    "/api/v1/auth/password-reset/resend",
                    "/api/v1/auth/password-reset/verify",
                    // Onboarding verification (public for invitation-accepted
                    // users who haven't set up a password yet).
                    "/api/v1/auth/onboarding/send-verification",
                    "/api/v1/auth/onboarding/verify-email",
                    "/v3/api-docs/**",
                    "/swagger-ui/**",
                    "/swagger-ui.html",
                    "/actuator/health",
                    "/actuator/info"
                ).permitAll()
                auth.anyRequest().authenticated()
            }
            .addFilterBefore(jwtAuthFilter, org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter::class.java)

        return http.build()
    }
}
