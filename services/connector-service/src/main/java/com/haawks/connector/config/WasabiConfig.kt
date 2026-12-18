package com.haawks.connector.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import java.net.URI

/**
 * Mirrors `core-app`/`capture-service`'s WasabiConfig: a path-style S3Client
 * pointed at Wasabi (S3-compatible), the same env contract. The client
 * always builds (even unconfigured — placeholder endpoint, never
 * contacted); the first real upload surfaces a clear "storage not
 * configured" error instead of a boot crash.
 */
@Configuration
class WasabiConfig(private val properties: WasabiProperties) {

    @Bean
    fun wasabiS3Client(): S3Client =
        S3Client.builder()
            .endpointOverride(URI.create(properties.endpoint.ifBlank { "https://s3.example.invalid" }))
            .region(Region.of(properties.region.ifBlank { "us-east-1" }))
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    // The S3Client builder rejects blank credentials; an
                    // unconfigured host falls back to placeholder values —
                    // the client builds, and every real call is guarded by
                    // WasabiUploadStorage's `configured` check.
                    AwsBasicCredentials.create(
                        properties.accessKey.ifBlank { "unconfigured" },
                        properties.secretKey.ifBlank { "unconfigured" }
                    )
                )
            )
            // Path-style so LocalStack / MinIO / Wasabi all resolve the
            // bucket via the URL path, not an unresolvable virtual-host
            // subdomain.
            .forcePathStyle(true)
            .build()

    @Bean
    fun wasabiUploadStorage(s3: S3Client): com.haawks.connector.storage.WasabiUploadStorage =
        com.haawks.connector.storage.WasabiUploadStorage(s3, properties)
}
