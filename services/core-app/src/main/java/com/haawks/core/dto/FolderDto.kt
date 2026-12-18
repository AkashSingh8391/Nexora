package com.haawks.core.dto

import jakarta.validation.constraints.NotBlank

data class CreateFolderRequest(
    @field:NotBlank val name: String,
    val parentId: String? = null,
    val sortOrder: Int? = 0
)

data class UpdateFolderRequest(
    val name: String? = null,
    val parentId: String? = null,
    val sortOrder: Int? = null,
    /**
     * Explicitly true when this request MOVES the folder (reparents it) —
     * including a move BACK TO THE ROOT (`parentId = null`). A null
     * `parentId` on its own is ambiguous ("not supplied" = keep the
     * current parent), so the service only treats `parentId` as the new
     * parent when this flag is set. Default false preserves the legacy
     * rename-only shape.
     */
    val parentChanged: Boolean = false
)

data class FolderResponse(
    val id: String,
    val name: String,
    val parentId: String?,
    val path: String,
    val sortOrder: Int,
    val folderKind: String = "CUSTOM",
    val financialYearStart: Int? = null,
    val categoryKey: String? = null
)

data class DocumentCategoryResponse(val key: String, val name: String, val sortOrder: Int)
data class CreateFinancialYearRequest(val startYear: Int)
