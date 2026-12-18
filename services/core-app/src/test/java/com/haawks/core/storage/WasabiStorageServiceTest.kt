package com.haawks.core.storage

import com.haawks.core.config.WasabiProperties
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CopyObjectRequest
import software.amazon.awssdk.services.s3.model.CopyObjectResponse
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectResponse
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse
import software.amazon.awssdk.services.s3.model.S3Exception
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Mock-S3Client tests for [WasabiStorageService] (Week 4 §4 storage audit).
 *
 * Live-bucket behaviour is covered by [WasabiStorageIntegrationTest]
 * (opt-in, real credentials). These unit tests pin down the parts the
 * capture + pipeline phases depend on WITHOUT a network:
 *  - the bucket/key actually issued to S3 (so a captured storage_key points
 *    at the object the upload PUT);
 *  - `exists` 404 → false vs connection-failure → [StorageException]
 *    (the capture FAILED branch keys off exactly this distinction);
 *  - key validation (no traversal / no leading slash / no empty key);
 *  - unconfigured → loud failure, no silent no-op;
 *  - §5: credentials never appear in the error surface.
 */
class WasabiStorageServiceTest {

    private val client: S3Client = mockk(relaxed = true)

    /** Fully configured (non-default) properties so `configured` is true. */
    private val configured = WasabiProperties(
        accessKey = "AKIA_TEST_ACCESS",
        secretKey = "SECRET_DO_NOT_LOG",
        bucket = "haawks-docs",
        region = "eu-west-2",
        endpoint = "https://s3.eu-west-2.wasabisys.com"
    )

    private fun service(props: WasabiProperties = configured) = WasabiStorageService(client, props)

    private fun stringStream(s: String): java.io.InputStream = s.toByteArray().inputStream()

    // ── Upload: the S3 request must carry the exact bucket + tenant-scoped key ─

    @Test
    fun `upload PUTs to the configured bucket with the exact tenant-scoped key`() {
        val key = "tenant-a/firm-b/cfile-1/doc-1-report.pdf"
        val bytes = "%PDF-1.7 body".toByteArray()

        val req = slot<PutObjectRequest>()
        every { client.putObject(any<PutObjectRequest>(), any<RequestBody>()) } answers {
            PutObjectResponse.builder().eTag("etag").build()
        }

        val returned = service().upload(key, bytes.inputStream(), bytes.size.toLong(), "application/pdf")
        verify { client.putObject(capture(req), any<RequestBody>()) }

        assertEquals(key, returned, "upload returns the key so the caller stores it")
        assertEquals(configured.bucket, req.captured.bucket())
        assertEquals(key, req.captured.key(), "the PUT target IS the stored storage_key")
        assertEquals("application/pdf", req.captured.contentType())
        assertEquals(bytes.size.toLong(), req.captured.contentLength())
    }

    @Test
    fun `an S3 PUT failure is wrapped as a StorageException and credentials never leak`() {
        every { client.putObject(any<PutObjectRequest>(), any<RequestBody>()) } throws
            S3Exception.builder().message("connection refused").statusCode(503).build()

        val ex = assertThrows<StorageException> {
            service().upload("t/f/cf/d.pdf", stringStream("x"), 1, "application/pdf")
        }
        assertTrue(ex.message!!.contains("Failed to upload file to Wasabi"))
        // §5 — the credentials never leak into the error surface.
        assertFalse(ex.message!!.contains(configured.accessKey))
        assertFalse(ex.message!!.contains(configured.secretKey))
    }

    @Test
    fun `an empty upload is rejected before any S3 call`() {
        val ex = assertThrows<IllegalArgumentException> {
            service().upload("t/f/cf/d.pdf", stringStream(""), 0, "application/pdf")
        }
        assertTrue(ex.message!!.contains("Empty files"))
        verify(exactly = 0) { client.putObject(any<PutObjectRequest>(), any<RequestBody>()) }
    }

    // ── Download / copy: issued against the right bucket + key ──────────────

    @Test
    fun `download GETs the exact object`() {
        val stream: ResponseInputStream<GetObjectResponse> = mockk(relaxed = true)
        every { client.getObject(any<GetObjectRequest>()) } returns stream

        val got = service().download("tenant-a/firm-b/cf/doc.pdf")

        verify {
            client.getObject(
                match<GetObjectRequest> { it.bucket() == configured.bucket && it.key() == "tenant-a/firm-b/cf/doc.pdf" }
            )
        }
        assertEquals(stream, got)
    }

    @Test
    fun `copy object uses the source bucket in the copy source header`() {
        val req = slot<CopyObjectRequest>()
        every { client.copyObject(any<CopyObjectRequest>()) } answers {
            CopyObjectResponse.builder().build()
        }

        val target = service().copyObject("a/b/src.pdf", "a/b/dest.pdf")

        assertEquals("a/b/dest.pdf", target)
        verify { client.copyObject(capture(req)) }
        assertEquals("${configured.bucket}/a/b/src.pdf", req.captured.copySource())
        assertEquals("a/b/dest.pdf", req.captured.key())
    }

    // ── exists: the capture verification branch keys off this ───────────────

    @Test
    fun `exists returns true when the object HEAD succeeds`() {
        every { client.headObject(any<HeadObjectRequest>()) } returns HeadObjectResponse.builder().build()
        assertTrue(service().exists("t/f/cf/d.pdf"))
    }

    @Test
    fun `a 404 HEAD means missing (false), not an error`() {
        every { client.headObject(any<HeadObjectRequest>()) } throws
            S3Exception.builder().message("Not Found").statusCode(404).build()
        assertFalse(service().exists("t/f/cf/missing.pdf"))
    }

    @Test
    fun `a non-404 HEAD failure (connection or auth) surfaces as StorageException`() {
        every { client.headObject(any<HeadObjectRequest>()) } throws
            S3Exception.builder().message("bucket not found").statusCode(403).build()
        val ex = assertThrows<StorageException> { service().exists("t/f/cf/d.pdf") }
        assertTrue(ex.message!!.contains("Failed to check file existence"))
        // §5 — credential values must not appear in the error surface.
        assertFalse(ex.toString().contains(configured.secretKey))
    }

    // ── Key validation: traversal + malformed keys rejected locally ────────

    @Test
    fun `storage keys with traversal or a leading slash are rejected locally`() {
        assertThrows<IllegalArgumentException> { service().exists("/t/f/d.pdf") }
        assertThrows<IllegalArgumentException> { service().exists("t/../f/d.pdf") }
        assertThrows<IllegalArgumentException> { service().exists("") }
        verify(exactly = 0) { client.headObject(any<HeadObjectRequest>()) }
    }

    // ── Unconfigured: fail loudly, do not silently no-op ────────────────────

    @Test
    fun `an unconfigured service rejects upload, download and copy with a clear error`() {
        val unconfigured = WasabiStorageService(client, WasabiProperties())
        val up = assertThrows<IllegalArgumentException> { unconfigured.upload("k", stringStream("x"), 1, "text/plain") }
        assertTrue(up.message!!.contains("not configured"))
        val dl = assertThrows<IllegalArgumentException> { unconfigured.download("k") }
        assertTrue(dl.message!!.contains("not configured"))
        val cp = assertThrows<IllegalArgumentException> { unconfigured.copyObject("a", "b") }
        assertTrue(cp.message!!.contains("not configured"))
        verify(exactly = 0) { client.putObject(any<PutObjectRequest>(), any<RequestBody>()) }
        verify(exactly = 0) { client.getObject(any<GetObjectRequest>()) }
        // No silent no-op: the caller (upload compensation, capture step)
        // gets a loud, actionable error instead of a phantom success.
    }
}
