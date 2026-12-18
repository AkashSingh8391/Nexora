package com.haawks.capture.config

import com.haawks.capture.storage.DocumentStorage
import com.haawks.capture.storage.WasabiDocumentStorage
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import java.net.URI

/**
 * Mirrors `core-app`'s WasabiConfig: a path-style S3Client pointed at Wasabi
 * (S3-compatible). The client always builds (even unconfigured — placeholder
 * endpoint, never contacted); the first real fetch surfaces a clear
 * "storage not configured / unavailable" error rather than a boot crash.
 */
@Configuration
class WasabiConfig(
    private val properties: WasabiProperties,
    private val processingProps: DocumentProcessingProperties
) {
    @Bean
    fun wasabiS3Client(): S3Client =
        S3Client.builder()
            .endpointOverride(URI.create(properties.endpoint.ifBlank { "https://s3.example.invalid" }))
            .region(Region.of(properties.region.ifBlank { "us-east-1" }))
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    // The S3Client builder rejects blank credentials, so the
                    // unconfigured host falls back to placeholder values: the
                    // client builds, and every real call is guarded by
                    // WasabiDocumentStorage's `configured` check (the first
                    // fetch fails with a clear "not configured" error).
                    AwsBasicCredentials.create(
                        properties.accessKey.ifBlank { "unconfigured" },
                        properties.secretKey.ifBlank { "unconfigured" }
                    )
                )
            )
            // Path-style so LocalStack / MinIO / Wasabi all resolve the bucket
            // via the URL path, not an unresolvable virtual-host subdomain.
            .forcePathStyle(true)
            .build()

    /** The production [DocumentStorage] (tests substitute their own fake). */
    @Bean
    fun documentStorage(s3: S3Client): DocumentStorage =
        WasabiDocumentStorage(
            s3Client = s3,
            properties = properties,
            maxDocumentBytes = processingProps.maxDocumentBytes
        )
}
