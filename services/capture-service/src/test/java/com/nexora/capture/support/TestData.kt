package com.nexora.capture.support

/**
 * Shared test identifiers. The UUID-ish values match [TenantGucState]'s
 * sanitiser (hex + dashes, ≤37 chars) so they also bind cleanly to the GUC
 * layer on a real PostgreSQL.
 */
object TestData {
    const val TOPIC = "nexora.documents.captured"
    const val OCR_TOPIC = "nexora.documents.ocr-completed"
    const val METADATA_TOPIC = "nexora.documents.metadata-extracted"

    const val TENANT = "11111111-1111-1111-1111-111111111111"
    const val OTHER_TENANT = "33333333-3333-3333-3333-333333333333"

    const val FIRM = "22222222-2222-2222-2222-222222222222"
    const val OTHER_FIRM = "44444444-4444-4444-4444-444444444444"

    const val DOC = "55555555-5555-5555-5555-555555555555"
    const val OTHER_DOC = "77777777-7777-7777-7777-777777777777"
    /** Dedicated document ids for the wire tests — one per test case, so a
     *  stale event a slow listener thread still has buffered from an EARLIER
     *  test fails closed (its document was wiped by the next setUp) instead
     *  of writing rows this test asserts on. */
    /** General Inbox document (`files.client_file_id IS NULL`, Mode A tray). */
    const val DOC_INBOX = "85858585-8585-8585-8585-858585858585"
    const val DOC3 = "56565656-5656-5656-5656-565656565656"
    const val DOC4 = "79797979-7979-7979-7979-797979797979"
    const val DOC5 = "84848484-8484-8484-8484-848484848484"

    const val CLIENT_FILE = "66666666-6666-6666-6666-666666666666"

    const val CLIENT_A = "81111111-1111-1111-1111-111111111111"
    const val CLIENT_B = "82222222-2222-2222-2222-222222222222"
    const val CLIENT_C = "83333333-3333-3333-3333-333333333333"

    // ── team members + roles for the review-queue capability gates (§7) ──
    const val USER_ADMIN = "91111111-1111-1111-1111-111111111111"
    const val USER_STAFF = "92222222-2222-2222-2222-222222222222"
    const val USER_READONLY = "93333333-3333-3333-3333-333333333333"
    const val USER_INACTIVE = "93444444-4444-4444-4444-444444444444"
    const val USER_XFIRM = "93555555-5555-5555-5555-555555555555"

    const val ROLE_ADMIN = "94111111-1111-1111-1111-111111111111"
    const val ROLE_STAFF = "94222222-2222-2222-2222-222222222222"
    const val ROLE_READONLY = "94333333-3333-3333-3333-333333333333"

    /** A second-tenant / other-firm variant — same catalog, distinct ids, so
     *  seed helpers never collide on the PKs of the primary team. */
    const val ROLE_ADMIN_XFIRM = "94444444-4444-4444-4444-444444444444"
    const val USER_XTENANT = "93666666-6666-6666-6666-666666666666"

    /** A staff member WITH a write grant on the dedicated client file (the
     *  filing grant-check tests — they file into the client's tree). */
    const val USER_FILER = "92555555-5555-5555-5555-555555555555"

    /** The Smart Drive storage-key layout: tenant/firm/docid-safeName. */
    const val STORAGE_KEY =
        "11111111-1111-1111-1111-111111111111/22222222-2222-2222-2222-222222222222/55555555-5555-5555-5555-555555555555-report.pdf"

    /** A 64-char hex string that matches nothing (sha-mismatch cases). */
    const val FAKE_SHA = "0000000000000000000000000000000000000000000000000000000000000000"
}
