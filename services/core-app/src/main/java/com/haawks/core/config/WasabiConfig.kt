package com.haawks.core.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import java.net.URI

@Configuration
class WasabiConfig(
    private val properties: WasabiProperties
) {

    @Bean
    fun wasabiS3Client(): S3Client {

        val credentials = AwsBasicCredentials.create(
            properties.accessKey,
            properties.secretKey
        )

        return S3Client.builder()
            .endpointOverride(URI.create(properties.endpoint))
            .region(Region.of(properties.region))
            .credentialsProvider(
                StaticCredentialsProvider.create(credentials)
            )
            // §15.3 "any S3-compatible service": LocalStack / MinIO resolve
            // buckets by PATH (http://localhost:4566/bucket/key), not by
            // virtual-hosted subdomain (bucket.localhost — unresolvable, the
            // UnknownHostException that broke every local upload). Path-style
            // works equally against real Wasabi (it supports both forms), so
            // this single config is safe for the cloud task def too.
            .forcePathStyle(true)
            .build()
    }
}