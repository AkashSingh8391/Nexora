package com.haawks.core.storage

import com.haawks.core.config.WasabiProperties
import org.springframework.stereotype.Service
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.*
import java.io.InputStream

@Service
class WasabiStorageService(
    private val s3Client: S3Client,
    private val properties: WasabiProperties
) {

    private fun requireConfigured() {
        require(properties.configured) {
            "Object storage is not configured (WASABI_* env missing) — upload/download unavailable"
        }
    }

    /**
     * Upload file to Wasabi
     */
    fun upload(
        storageKey: String,
        inputStream: InputStream,
        contentLength: Long,
        contentType: String
    ): String {

        requireConfigured()
        validateKey(storageKey)

        require(contentLength > 0) {
            "Empty files are not allowed"
        }

        try {
            val request = PutObjectRequest.builder()
                .bucket(properties.bucket)
                .key(storageKey)
                .contentType(contentType)
                .contentLength(contentLength)
                .build()

            s3Client.putObject(
                request,
                RequestBody.fromInputStream(inputStream, contentLength)
            )

            return storageKey

        } catch (ex: Exception) {
            throw StorageException(
                "Failed to upload file to Wasabi",
                ex
            )
        }
    }

    /**
     * Download file from Wasabi
     */
    fun download(
        storageKey: String
    ): ResponseInputStream<GetObjectResponse> {

        requireConfigured()
        validateKey(storageKey)

        try {
            val request = GetObjectRequest.builder()
                .bucket(properties.bucket)
                .key(storageKey)
                .build()

            return s3Client.getObject(request)

        } catch (ex: Exception) {
            throw StorageException(
                "Failed to download file from Wasabi",
                ex
            )
        }
    }

    /**
     * Delete file from Wasabi
     */
    fun delete(storageKey: String) {

        validateKey(storageKey)

        try {
            val request = DeleteObjectRequest.builder()
                .bucket(properties.bucket)
                .key(storageKey)
                .build()

            s3Client.deleteObject(request)

        } catch (ex: Exception) {
            throw StorageException(
                "Failed to delete file from Wasabi",
                ex
            )
        }
    }

    /**
     * Check whether file exists
     */
    /**
     * Server-side copy of a stored object within the same bucket.
     */
    fun copyObject(sourceKey: String, targetKey: String): String {
        requireConfigured()
        validateKey(targetKey)
        try {
            val request = CopyObjectRequest.builder()
                .bucket(properties.bucket)
                .key(targetKey)
                .copySource(properties.bucket + "/" + sourceKey)
                .build()
            s3Client.copyObject(request)
            return targetKey
        } catch (ex: Exception) {
            throw StorageException("Failed to copy object to $targetKey", ex)
        }
    }

    fun exists(storageKey: String): Boolean {

        validateKey(storageKey)

        return try {
            val request = HeadObjectRequest.builder()
                .bucket(properties.bucket)
                .key(storageKey)
                .build()

            s3Client.headObject(request)
            true

        } catch (ex: S3Exception) {
            if (ex.statusCode() == 404) {
                false
            } else {
                throw StorageException(
                    "Failed to check file existence",
                    ex
                )
            }
        } catch (ex: Exception) {
            throw StorageException(
                "Failed to check file existence",
                ex
            )
        }
    }

    private fun validateKey(key: String) {
        require(key.isNotBlank()) {
            "Storage key cannot be empty"
        }

        require(!key.startsWith("/")) {
            "Storage key cannot start with slash"
        }

        require(key.split("/").none { it == ".." }) {
            "Invalid storage key"
        }
    }
    fun checkBucketAccess(): Boolean {
    try {
        val request = HeadBucketRequest.builder()
            .bucket(properties.bucket)
            .build()

        s3Client.headBucket(request)

        return true

    } catch (ex: Exception) {
        throw StorageException(
            "Wasabi bucket connection failed",
            ex
        )
    }
}
}