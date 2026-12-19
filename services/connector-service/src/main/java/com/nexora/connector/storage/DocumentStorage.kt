package com.nexora.connector.storage

import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.io.InputStream

/**
 * Object-STORE port for the bulk-import / backfill channel — the WRITE half
 * of the capture handoff (the pipeline's [com.nexora.capture.storage.
 * DocumentStorage] is the READ half). The source bytes are uploaded to the
 * SAME Wasabi bucket the pipeline fetches from, under a tenant-scoped key
 * (the exact `$tenantId/$firmId/$clientFileId/$documentId-<name>` shape
 * core-app's upload builds), so a captured item lands where
 * [com.nexora.capture.store.ProcessingJobStore.findDocument] will later
 * look for it.
 *
 * Depends on an interface (not the S3Client directly) so unit tests
 * substitute an in-memory fake and integration tests point at LocalStack /
 * MinIO.
 */
interface DocumentStorage {
    /** Upload [stream] ([contentLength] bytes) to [storageKey]. */
    fun upload(storageKey: String, stream: InputStream, contentLength: Long, contentType: String)

    /** Delete [storageKey] (the compensation path: an object stored but
     *  whose document handoff failed must not outlive its registration).
     *  A no-op when the key was never stored (404 / not configured). */
    fun delete(storageKey: String)
}

class StorageException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Wasabi (S3-compatible) [DocumentStorage] — the upload adapter. The
 * `configured` gate mirrors the fetch side: an unconfigured host reports a
 * clear retryable "storage not configured" error rather than crashing the
 * context, so the importing item is re-queued and nothing is lost.
 */
class WasabiUploadStorage(
    private val s3Client: S3Client,
    private val properties: com.nexora.connector.config.WasabiProperties
) : DocumentStorage {

    override fun upload(storageKey: String, stream: InputStream, contentLength: Long, contentType: String) {
        require(properties.configured) {
            "Object storage is not configured (WASABI_* env missing) — bulk import unavailable"
        }
        validateKey(storageKey)
        require(contentLength > 0) { "Empty files are not allowed" }
        try {
            val request = PutObjectRequest.builder()
                .bucket(properties.bucket)
                .key(storageKey)
                .contentType(contentType)
                .contentLength(contentLength)
                .build()
            s3Client.putObject(request, RequestBody.fromInputStream(stream, contentLength))
        } catch (e: Exception) {
            throw StorageException("Failed to upload $storageKey to Wasabi", e)
        }
    }

    override fun delete(storageKey: String) {
        if (!properties.configured) return // nothing was ever stored
        require(storageKey.isNotBlank()) { "Storage key cannot be empty" }
        try {
            val request = DeleteObjectRequest.builder()
                .bucket(properties.bucket)
                .key(storageKey)
                .build()
            s3Client.deleteObject(request)
        } catch (e: Exception) {
            // Compensation is best-effort (the item is re-queued regardless);
            // a stuck orphan object is logged, not fatal.
            org.slf4j.LoggerFactory.getLogger(WasabiUploadStorage::class.java)
                .warn("compensation: failed to delete orphan $storageKey", e)
        }
    }

    private fun validateKey(key: String) {
        require(key.isNotBlank()) { "Storage key cannot be empty" }
        require(!key.startsWith("/")) { "Storage key cannot start with slash" }
        require(key.split("/").none { it == ".." }) { "Invalid storage key" }
    }
}
