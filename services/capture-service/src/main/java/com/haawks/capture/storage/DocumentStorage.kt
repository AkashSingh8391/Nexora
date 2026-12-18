package com.haawks.capture.storage

import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import java.security.MessageDigest

/**
 * Object-retrieval port for the processing pipeline.
 *
 * The pipeline depends on [DocumentStorage] (an interface) rather than the
 * Wasabi client directly, so unit tests can substitute an in-memory fake and
 * integration tests can point at LocalStack/MinIO. The production
 * [WasabiDocumentStorage] implementation is the Wasabi/S3 adapter.
 */
interface DocumentStorage {

    /**
     * Fetch the object's full bytes. Returns `null` when the object does not
     * exist (404) — that is the "missing document" case the caller turns
     * into a terminal failure. A size overflow throws [DocumentTooLargeException].
     */
    fun fetch(storageKey: String): ByteArray?

    /** True when the object exists and is readable. */
    fun exists(storageKey: String): Boolean

    /**
     * Compute the SHA-256 hex of the object (used to cross-check the
     * capture-time hash when the event carries one).
     */
    fun sha256(storageKey: String): String?
}

class DocumentTooLargeException(
    storageKey: String,
    size: Long,
    limit: Long
) : RuntimeException("Document $storageKey is $size bytes, exceeds limit $limit")

/**
 * Wasabi (S3-compatible) [DocumentStorage].
 *
 * `S3Client` comes from [com.haawks.capture.config.WasabiConfig]; when the
 * WASABI_* env is absent the client is still present (placeholder endpoint)
 * and every call fails with a clear error — the pipeline records that as a
 * retryable failure, which is the desired behaviour when storage is
 * unreachable.
 *
 * Registered via [com.haawks.capture.config.WasabiConfig]'s `@Bean`
 * (not component-scanned) so the document-size cap comes from
 * `DocumentProcessingProperties.maxDocumentBytes`.
 */
class WasabiDocumentStorage(
    private val s3Client: S3Client,
    private val properties: com.haawks.capture.config.WasabiProperties,
    private val maxDocumentBytes: Long = 250L * 1024 * 1024
) : DocumentStorage {

    private fun head(key: String): Long {
        val req = HeadObjectRequest.builder()
            .bucket(properties.bucket)
            .key(key)
            .build()
        return s3Client.headObject(req).contentLength()
    }

    override fun fetch(storageKey: String): ByteArray? {
        if (!properties.configured) throw DocumentFetchException("Object storage not configured (WASABI_* env missing)")
        val size = try {
            head(storageKey)
        } catch (e: NoSuchKeyException) {
            return null
        }
        if (size > maxDocumentBytes) throw DocumentTooLargeException(storageKey, size, maxDocumentBytes)
        val req = GetObjectRequest.builder().bucket(properties.bucket).key(storageKey).build()
        return s3Client.getObject(req).use { resp: ResponseInputStream<*> ->
            resp.readAllBytes()
        }
    }

    override fun exists(storageKey: String): Boolean {
        if (!properties.configured) throw DocumentFetchException("Object storage not configured (WASABI_* env missing)")
        return try {
            head(storageKey) >= 0
        } catch (e: NoSuchKeyException) {
            false
        }
    }

    override fun sha256(storageKey: String): String? {
        val bytes = fetch(storageKey) ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Object-retrieval error that is RETRYABLE (transient / config) — distinct
 * from a terminal "document not found" (which the caller models as a null
 * fetch, not an exception).
 */
class DocumentFetchException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
