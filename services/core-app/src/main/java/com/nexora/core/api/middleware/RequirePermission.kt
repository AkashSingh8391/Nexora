package com.nexora.core.api.middleware

import org.springframework.core.annotation.AliasFor
import kotlin.annotation.AnnotationRetention.RUNTIME
import kotlin.annotation.AnnotationTarget.FUNCTION

@Target(FUNCTION)
@Retention(RUNTIME)
annotation class RequirePermission(
    @get:AliasFor("permission")
    val value: String = "",

    val permission: String = ""
)
