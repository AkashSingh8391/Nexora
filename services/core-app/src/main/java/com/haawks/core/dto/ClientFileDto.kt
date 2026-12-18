package com.haawks.core.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull

data class CreateClientFileRequest(
    @field:NotBlank val clientId: String,
    @field:NotBlank val matterRef: String,
    @field:NotBlank val name: String,
    val description: String? = null,
    val classification: String? = null,
    /** Optional — clients may omit the key entirely; the service treats null as empty. */
    val tags: List<String>? = null
)

data class ClientFileResponse(
    val id: String,
    val clientId: String,
    /** Nullable: `client_files.matter_ref` is a plain (nullable) VARCHAR in the
     *  schema — the API create-path requires it, but a legacy/seeded row may not
     *  have one, and the list must not 500 on that column. */
    val matterRef: String?,
    val name: String,
    val description: String?,
    val classification: String?,
    val tags: List<String>,
    val createdAt: java.time.Instant,
    /** Root + nested folders under this client file. Populated by the
     *  detail endpoints (GET /client-files/{id}, GET /clients/{id}/file);
     *  list/create responses leave it empty to stay cheap. */
    val folders: List<ClientFileFolderResponse> = emptyList()
)

data class ClientFileFolderResponse(
    val id: String,
    val name: String,
    val parentId: String?,
    val path: String,
    val sortOrder: Int
)

/**
 * Response for a document upload. Mirrors `tenant_common.files`.
 *
 * [clientFileId] is present for client-file uploads (Mode B) and `null`
 * for a general-inbox upload (Mode A, PRD §6.7): the document is firm
 * storage with no pre-assigned client file.
 */
data class DocumentUploadResponse(
    val documentId: String,
    val clientFileId: String?,
    val originalName: String,
    val filename: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val sha256: String,
    val storageBackend: String,
    val version: Int,
    val uploadedAt: java.time.Instant,
    /**
     * Sprint-4 capture-workflow status for this document (PENDING / CAPTURED
     * / FAILED). PENDING means the capture step couldn't confirm it yet and
     * will be reconciled by the pipeline; CAPTURED means the document record
     * and stored object were verified. Never null for a real upload — the
     * default only covers callers that don't run the capture step.
     */
    val captureStatus: String = "PENDING"
)
