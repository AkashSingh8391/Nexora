package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.springframework.stereotype.Service
import java.util.concurrent.ConcurrentHashMap

@Service("rbac")
class RBACService {

    private val objectMapper = jacksonObjectMapper()
    private val cache = ConcurrentHashMap<String, Boolean>()

    fun check(permissionsJson: String, required: String): Boolean {
        val cacheKey = "$permissionsJson::$required"
        return cache.computeIfAbsent(cacheKey) {
            try {
                val perms: List<String> = objectMapper.readValue(
                    permissionsJson,
                    objectMapper.typeFactory.constructCollectionType(List::class.java, String::class.java)
                )
                if (perms.contains("*")) {
                    // The wildcard covers every FIRM-scoped capability, but it must
                    // never mint cross-tenant platform power: `platform:*` requires
                    // an explicit grant (the seeded SYSTEM_ADMIN role). This is what
                    // keeps FIRM_ADMIN's "*" from opening the platform console API.
                    return@computeIfAbsent if (required.startsWith("platform:")) {
                        perms.contains(required)
                    } else {
                        true
                    }
                }
                perms.contains(required)
            } catch (e: Exception) {
                false
            }
        }
    }

    object Permissions {
        const val FIRM_READ = "firm:read"
        const val FIRM_WRITE = "firm:write"
        const val USER_MANAGE = "user:manage"
        const val CLIENT_FILE_READ = "client_file:read"
        const val CLIENT_FILE_WRITE = "client_file:write"
        const val CLIENT_FILE_PREVIEW = "client_file:preview"
        const val CLIENT_FILE_DOWNLOAD = "client_file:download"
        const val CLIENT_FILE_EXPORT = "client_file:export"
        const val SHARE_LINK_CREATE = "share_link:create"
        const val SHARE_LINK_MANAGE = "share_link:manage"
        const val WORK_GROUP_READ = "work_group:read"
        const val WORK_GROUP_WRITE = "work_group:write"
        const val TASK_READ = "task:read"
        const val TASK_WRITE = "task:write"
        const val MFA_MANAGE = "mfa:manage"
        const val AUDIT_READ = "audit:read"
        const val EVIDENCE_EXPORT = "evidence:export"
        const val PAYMENT_LOCK_MANAGE = "payment_lock:manage"
    }
}
