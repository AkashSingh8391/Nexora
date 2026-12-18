package com.haawks.core.config

import com.haawks.core.api.middleware.AuthInterceptor
import com.haawks.core.api.middleware.RBACInterceptor
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Configuration
class CoreWebMvcConfig(
    private val rbacInterceptor: RBACInterceptor,
    private val authInterceptor: AuthInterceptor,
    @Value("\${app.auth.header-prefix:X-}") private val headerPrefix: String
) : WebMvcConfigurer {

    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(authInterceptor)
            .addPathPatterns("/api/**")
        registry.addInterceptor(rbacInterceptor)
            .addPathPatterns("/api/**")
    }
}
