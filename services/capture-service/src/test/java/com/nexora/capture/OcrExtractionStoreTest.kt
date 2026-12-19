package com.nexora.capture

import com.nexora.capture.store.ExtractionResultStore
import com.nexora.capture.support.TestData
import com.nexora.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V2 extraction_results store: idempotent exactly-once writes, tenant
 * scoping (fail-closed cross-tenant reads), document lookups. Runs the
 * `test` profile (H2 + schema-h2.sql; the RLS layer is absent, so the
 * store's tenant-scoped WHERE clauses are what get exercised — same as
 * the V1 [ProcessingJobStore] tests).
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class OcrExtractionStoreTest {

    @Autowired private lateinit var store: ExtractionResultStore
    @Autowired private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.extraction_results")
    }

    @AfterEach
    fun tearDown() = TenantContext.clear()

    private fun record(docId: String = TestData.DOC) = ExtractionResultStore.OcrExtractionRecord(
        documentId = docId,
        status = "SUCCESS",
        fileType = "pdf",
        totalPages = 3,
        failedPages = 0,
        fallbackPages = 1,
        avgConfidence = 0.87,
        pagesJson = """[{"page":1,"method":"NATIVE_PDF","text":"..."}]""",
        combinedText = "page one\ntwo\nthree",
        methodCountsJson = """{"NATIVE_PDF":2,"TESSERACT":1}""",
        elapsedMs = 4200L,
        lastError = null
    )

    @Test
    fun `store writes a result readable back by event`() {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        // P0-2: store() returns the persisted row id (the extractionResultId
        // the OCR_COMPLETED publisher carries on the event).
        val savedId = store.store("ev-ocr-1", record())
        assertNotNull(savedId, "the first store succeeds and returns the row id")

        val row = store.byEvent("ev-ocr-1")
        assertEquals("SUCCESS", row!!.status)
        assertEquals(savedId, row.id, "the returned id is the row's own primary key")
        assertEquals(3, row.totalPages)
        assertEquals(1, row.fallbackPages)
        assertEquals(0.87, row.avgConfidence!!, 0.0001)
        assertEquals("page one\ntwo\nthree", row.combinedText)
        assertEquals(TestData.DOC, row.documentId)
        assertTrue(store.existsForEvent("ev-ocr-1"), "existsForEvent reports the stored row")
    }

    @Test
    fun `a second store for the same event is an idempotent no-op`() {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        assertNotNull(store.store("ev-dup", record()), "first store succeeds (returns the row id)")
        // The UNIQUE index makes the second a duplicate no-op: `null` is the
        // signal the P0-2 publisher uses to skip re-announcing the event.
        assertNull(store.store("ev-dup", record()), "the duplicate store returns null")
        assertEquals(1, rowCount("ev-dup"))
    }

    @Test
    fun `cross-tenant read is fail-closed`() {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        store.store("ev-x", record())

        // The same row must be invisible under another tenant's context.
        TenantContext.set(TestData.OTHER_TENANT, TestData.FIRM)
        assertNull(store.byEvent("ev-x"), "another tenant's session cannot read this result")
    }

    @Test
    fun `an unbound tenant context refuses store access`() {
        TenantContext.clear()
        assertThrows(IllegalArgumentException::class.java) { store.existsForEvent("anything") }
    }

    @Test
    fun `latestForDocument returns the most recent result for a document`() {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        store.store("ev-a", record(docId = TestData.DOC))
        store.store("ev-b", record(docId = TestData.OTHER_DOC))

        assertEquals("ev-a", store.latestForDocument(TestData.DOC)!!.eventId, "only ev-a targeted the document")
        assertEquals("ev-b", store.latestForDocument(TestData.OTHER_DOC)!!.eventId, "the other document has its own row")
    }

    private fun rowCount(eventId: String): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.extraction_results WHERE event_id = ?",
            eventId
        )["n"] as Number).toInt()
}
