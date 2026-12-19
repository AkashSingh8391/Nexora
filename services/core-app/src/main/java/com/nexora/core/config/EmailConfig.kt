package com.nexora.core.config

import com.nexora.core.email.EmailProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Registers [EmailProperties] (`nexora.*`) and enables task scheduling for
 * the outbox dispatcher (`@Scheduled` polls + claim/finish).
 *
 * Lives under `com.nexora.core` so CoreApplication's component scan picks
 * both up — mirroring IdentityConfig's pattern in identity-service.
 */
@EnableScheduling
@EnableConfigurationProperties(EmailProperties::class)
@org.springframework.context.annotation.Configuration
class EmailConfig
