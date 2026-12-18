package com.haawks.core.storage

import com.haawks.core.config.WasabiConfig
import com.haawks.core.config.WasabiProperties
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
/**
 * Live-infra integration test: hits a real Wasabi bucket without starting the
 * full app context (and its unrelated PostgreSQL dependency). Skipped by
 * default and runs only when explicitly opted in with real credentials:
 *
 *   WASABI_ACCESS_KEY=... WASABI_SECRET_KEY=... WASABI_BUCKET=... \
 *   WASABI_REGION=... WASABI_ENDPOINT=... \
 *     ./gradlew :services:core-app:test --tests \
 *     "com.haawks.core.storage.WasabiStorageIntegrationTest" \
 *     -Dwasabi.it.enabled=true
 */
@EnabledIfEnvironmentVariable(
    named = "WASABI_IT_ENABLED",
    matches = "true"
)
class WasabiStorageIntegrationTest {

    @Test
    fun `should connect to Wasabi bucket`() {
        val properties = WasabiProperties(
            accessKey = requiredSetting("WASABI_ACCESS_KEY"),
            secretKey = requiredSetting("WASABI_SECRET_KEY"),
            bucket = requiredSetting("WASABI_BUCKET"),
            region = requiredSetting("WASABI_REGION"),
            endpoint = requiredSetting("WASABI_ENDPOINT")
        )

        WasabiConfig(properties).wasabiS3Client().use { client ->
            val connected = WasabiStorageService(client, properties).checkBucketAccess()
            assertTrue(connected, "Wasabi bucket connection failed")
        }
    }

    private fun requiredSetting(name: String): String =
        System.getenv(name) ?: error("$name must be set to run this integration test")


@Test
fun `should upload download and delete file`() {

    val properties = WasabiProperties(
        accessKey = requiredSetting("WASABI_ACCESS_KEY"),
        secretKey = requiredSetting("WASABI_SECRET_KEY"),
        bucket = requiredSetting("WASABI_BUCKET"),
        region = requiredSetting("WASABI_REGION"),
        endpoint = requiredSetting("WASABI_ENDPOINT")
    )

    val service = WasabiStorageService(
        WasabiConfig(properties).wasabiS3Client(),
        properties
    )

    val storageKey = "integration-tests/${java.util.UUID.randomUUID()}.pdf"

    val pdfContent = "%PDF-1.4\nHaawks Decloud Storage Test\n%%EOF"
        .toByteArray()

    try {

        // 1. Upload
        service.upload(
            storageKey = storageKey,
            inputStream = pdfContent.inputStream(),
            contentLength = pdfContent.size.toLong(),
            contentType = "application/pdf"
        )

        println("PDF Upload Successful")

        // 2. Verify existence
        assertTrue(service.exists(storageKey))

        println("File Exists Check Successful")

        // 3. Download
        val downloadedContent = service.download(storageKey).use {
            it.readAllBytes()
        }

        assertTrue(pdfContent.contentEquals(downloadedContent))

        println("PDF Download Successful")

    } finally {

        // 4. Delete
        service.delete(storageKey)

        println("PDF Delete Successful")
    }
}     
}
