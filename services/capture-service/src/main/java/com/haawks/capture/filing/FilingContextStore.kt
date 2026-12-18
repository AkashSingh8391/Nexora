package com.haawks.capture.filing

import com.haawks.capture.store.UuidBinds
import com.haawks.shared.tenant.TenantContext
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**PDF

Vikram_Electricity_Bill_VK00045_OCR_Sample.pdf

application/pdf · General inbox

Extracted text (OCR)
OCR success1 page · avg 100% confidence
NATIVE_PDF ×1

FICTIONAL SAMPLE ONLY
GREENVALE ENERGY SERVICES
INVENTED UTILITY PROVIDER • OCR TEST DOCUMENT
SAMPLE ELECTRICITY BILL — NOT A REAL UTILITY NOTICE
Customer Name
Vikram
Client ID
VK00045
Bill Number
GES-DEMO-2026-734
Issue Date
10-Dec-2026
Billing Period
01 Nov – 30 Nov 2026
Due Date
24-Dec-2026
Connection Type
Demo Domestic
Meter ID
MTR-DEMO-55821
Service Address
House 00, Meadow View Demo Colony, Sample Nagar, India
Meter Readings
Previous Reading
Current Reading
Units Consumed
Rate / Unit
5,820 kWh
5,990 kWh
170 kWh
I 6.00
Charges Summary
Description
Amount (I)
Energy charges – 170 units
1,020.00
Fixed service fee
120.00
Sample adjustment
40.00
Total amount payable
1,180.00
Disclaimer: Greenvale Energy Services, client details, meter readings, service address, bill number, and charges are fictional and
provided only for OCR/software testing. Not proof of address or a payment notice.

Per-page breakdown (1 pages)

Extracted metadata

clientName
    Vikram
clientReferenceNumber
    VK00045
documentTitle
    FICTIONAL SAMPLE ONLY
emails
    []
phones
    []
postcodes
    []
flags
    []
raw
    {}

Extracted 11 Dec 2026 · {"provider":"hybrid-ocr","model":"native-pdf+tesseract","pages":1,"confidence":1,"source":"ocr_event","mimeType":"application/pdf","textSha256":"1542eca3c23a5a8daf9c954a32a65ea0b6abbfb22147ffc6fe2da60c416e6770"}

Metadata correction

Correct the extracted values below. Each change is a new version — the original is preserved and the correction (field, value, you, timestamp, reason) is sealed into the audit trail. Leave a field blank to keep the extracted value; do not fill in data you do not know.
Client / business nameVikram
Correct
Company registration no.— not extracted —
Correct
Client referenceVK00045
Correct
Document titleFICTIONAL SAMPLE ONLY
Correct
Document date— not extracted —
Correct
Reference number— not extracted —
Correct
Financial year— not extracted —
Correct

Required for the client-file year folder. Use the client’s actual tax or financial year; it is not inferred from the invoice date.
Tax period— not extracted —
Correct
Amount— not extracted —
Correct
Currency— not extracted —
Correct
Address— not extracted —
Correct
Postcode[]
Correct

Classification
Document type
    — unclassified —
Category
    —
Status

 * Read / find-or-create access to the EXISTING core-app Client-File + folder
 * tables — the filing stage REUSES core-app's folder management rather than
 * building a second system (§14 "Do not duplicate the Client File/folder
 * functionality").
 *
 * The integration is DB-level (both services share one Postgres; V9 grants
 * the app role DML on all `tenant_common` tables), so no core-app code or
 * migration changes: this store issues plain, tenant+firm-scoped SQL against
 * `client_files`, `folders`, `files`, `client_file_grants` and
 * `work_group_members`, mirroring the semantics core-app's own services
 * ([FolderService], [ClientFileService], [ClientFileGrantService]) use.
 *
 * Isolation: every read/write is scoped by the acting [TenantContext] AND the
 * `tenant_id`/`firm_id` columns; RLS is the independent second layer on
 * PostgreSQL (fail-closed).
 */
class FilingContextStore(
    private val jdbc: NamedParameterJdbcTemplate
) {

    // ── dedicated client file (mirrors ClientFileService.findOrCreateDedicatedFile) ─

    /**
     * The client's dedicated (`matter_ref = 'DEFAULT'`) client file id —
     * find-or-create, race-safe via the partial unique index
     * `idx_client_files_dedicated` (a concurrent creator re-selects instead
     * of failing). Returns `null` when the client has no file AND creation
     * was not possible (client absent/foreign — fail-closed).
     */
    fun dedicatedClientFileId(clientId: String, tenantId: String, firmId: String): String? {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for client-file read" }
        val params = MapSqlParameterSource()
            .addValue("cid", UuidBinds.bind(clientId))
            .addValue("tid", UuidBinds.bind(tenantId))
            .addValue("fid", UuidBinds.bind(firmId))
        val existing: String? = try {
            jdbc.query(
                "SELECT id FROM tenant_common.client_files " +
                    "WHERE client_id = :cid AND tenant_id = :tid AND firm_id = :fid " +
                    "AND matter_ref = 'DEFAULT' AND deleted_at IS NULL",
                params,
                { rs, _ -> rs.getString("id") }
            ).singleOrNull()
        } catch (_: Exception) {
            null
        }
        if (existing != null) return existing

        // No dedicated file yet: self-heal (legacy client). Needs the client
        // name for the "Default File - <name>" convention; absent/foreign
        // client → null (the caller surfaces it as an undeterminable
        // destination, not a guess, §12).
        //
        // Resilience: try the V21 `clients` table first (the canonical table
        // after core-app V21 migrated client_parties → clients). If that
        // table does not yet exist on a shared DB (e.g. the remote Postgres
        // has not had V21 applied), fall back to the legacy
        // `tenant_common.client_parties` table which has been present since
        // V1 and carries the same `name` column. Without this fallback a
        // missing `clients` table silently kills filing: the exception is
        // caught below, null propagates through FilingService, and the
        // approval decision stands without the document ever moving.
        var clientName: String? = null
        try {
            clientName = jdbc.query(
                "SELECT name FROM tenant_common.clients " +
                    "WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL",
                params,
                { rs, _ -> rs.getString("name") }
            ).singleOrNull()
        } catch (_: org.springframework.dao.InvalidDataAccessResourceUsageException) {
            // `clients` table does not exist yet (V21 not applied on this DB).
            // Fall back to the legacy `client_parties` table which has the
            // same schema shape for the fields we need.
            try {
                clientName = jdbc.query(
                    "SELECT name FROM tenant_common.client_parties " +
                        "WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL",
                    params,
                    { rs, _ -> rs.getString("name") }
                ).singleOrNull()
            } catch (_: Exception) {
                null
            }
        } catch (_: Exception) {
            null
        }
        if (clientName == null) return null
        val newId = UUID.randomUUID().toString()
        try {
            jdbc.update(
                "INSERT INTO tenant_common.client_files " +
                    "(id, tenant_id, firm_id, client_id, matter_ref, name, status, created_at, updated_at) " +
                    "VALUES (:id, :tid, :fid, :cid, 'DEFAULT', :name, 'ACTIVE', :now, :now)",
                MapSqlParameterSource()
                    .addValue("id", UuidBinds.bind(newId))
                    .addValue("tid", UuidBinds.bind(tenantId))
                    .addValue("fid", UuidBinds.bind(firmId))
                    .addValue("cid", UuidBinds.bind(clientId))
                    .addValue("name", "Default File - $clientName")
                    .addValue("now", java.sql.Timestamp.from(java.time.Instant.now()))
            )
            return newId
        } catch (_: DuplicateKeyException) {
            // A concurrent creator won: re-select the single dedicated file.
            return jdbc.queryForMap(
                "SELECT id FROM tenant_common.client_files " +
                    "WHERE client_id = :cid AND tenant_id = :tid AND firm_id = :fid " +
                    "AND matter_ref = 'DEFAULT' AND deleted_at IS NULL",
                MapSqlParameterSource()
                    .addValue("cid", UuidBinds.bind(clientId))
                    .addValue("tid", UuidBinds.bind(tenantId))
                    .addValue("fid", UuidBinds.bind(firmId))
            )["id"].toString()
        }
    }

    // ── folder tree (mirrors FolderService.create find-or-create) ─────────

    /**
     * Find-or-create a folder under [parentId] (null = the client-file root)
     * at [clientFileId], named [name]. A manual folder with the same name is
     * REUSED, never duplicated (§5 "no duplicate folders"; "preserve manual
     * folders"). Returns the folder id + its normalized path. Race-safe via
     * the live `UNIQUE (tenant_id, client_file_id, path)` index.
     */
    fun findOrCreateFolder(
        clientFileId: String, tenantId: String, firmId: String,
        parentId: String?, name: String
    ): Pair<String, String> {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for folder op" }
        val path = if (parentId == null) name else "${parentPath(parentId, tenantId)}/$name"

        val existing = findFolderByPath(clientFileId, path, tenantId)
        if (existing != null) return existing to path

        val id = UUID.randomUUID().toString()
        val sort = 0
        try {
            jdbc.update(
                "INSERT INTO tenant_common.folders " +
                    "(id, tenant_id, firm_id, client_file_id, name, parent_id, path, sort_order, created_at, updated_at) " +
                    "VALUES (:id, :tid, :fid, :cfid, :name, :parentId, :path, :sort, :now, :now)",
                MapSqlParameterSource()
                    .addValue("id", UuidBinds.bind(id))
                    .addValue("tid", UuidBinds.bind(tenantId))
                    .addValue("fid", UuidBinds.bind(firmId))
                    .addValue("cfid", UuidBinds.bind(clientFileId))
                    .addValue("name", name)
                    .addValue("parentId", UuidBinds.bind(parentId))
                    .addValue("path", path)
                    .addValue("sort", sort).addValue("now", java.sql.Timestamp.from(java.time.Instant.now()))
            )
            return id to path
        } catch (_: DuplicateKeyException) {
            // A concurrent creator won: re-select (a second same-named sibling
            // can never exist — the live unique index guarantees one).
            val winner = findFolderByPath(clientFileId, path, tenantId)
            check(winner != null) { "folder $path neither insertable nor findable — inconsistent state" }
            return winner to path
        }
    }

    private fun findFolderByPath(clientFileId: String, path: String, tenantId: String): String? {
        val row = try {
            jdbc.queryForMap(
                "SELECT id FROM tenant_common.folders " +
                    "WHERE client_file_id = :cfid AND tenant_id = :tid AND path = :path AND deleted_at IS NULL",
                MapSqlParameterSource()
                    .addValue("cfid", UuidBinds.bind(clientFileId))
                    .addValue("tid", UuidBinds.bind(tenantId))
                    .addValue("path", path)
            )
        } catch (_: Exception) {
            return null
        }
        return row["id"].toString()
    }

    private fun parentPath(parentId: String, tenantId: String): String {
        val p = try {
            jdbc.queryForMap(
                "SELECT path FROM tenant_common.folders WHERE id = :id AND tenant_id = :tid AND deleted_at IS NULL",
                MapSqlParameterSource()
                    .addValue("id", UuidBinds.bind(parentId))
                    .addValue("tid", UuidBinds.bind(tenantId))
            )["path"].toString()
        } catch (_: Exception) {
            throw IllegalArgumentException("parent folder $parentId not found in the acting tenant")
        }
        return p
    }

    // ── move the document (mirrors DocumentOpsService.move) ────────────────

    /**
     * Point the document row's `folder_id` at [destinationFolderId] — the
     * EXACT semantics core-app's move uses. The Wasabi object is NEVER
     * copied or moved (§6 "keep the original→final relationship; don't move
     * the original storage object"). Returns the affected-row count; 0 means
     * the document row was not found/owned (the caller records a failure,
     * not a success, §8 "no false success").
     */
    fun moveDocumentToFolder(
        documentId: String, tenantId: String, firmId: String,
        destinationClientFileId: String, destinationFolderId: String
    ): Int {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for document move" }
        return jdbc.update(
            "UPDATE tenant_common.files SET client_file_id = :targetClientFile, folder_id = :targetFolder " +
                "WHERE id = :did AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL",
            MapSqlParameterSource()
                .addValue("targetClientFile", UuidBinds.bind(destinationClientFileId))
                .addValue("targetFolder", UuidBinds.bind(destinationFolderId))
                .addValue("did", UuidBinds.bind(documentId))
                .addValue("tid", UuidBinds.bind(tenantId))
                .addValue("fid", UuidBinds.bind(firmId))
        )
    }

    /** Assign a document to a client's dedicated file root while its year or
     *  category is still unknown. The explicit staff assignment determines
     *  the client destination; folder_id remains NULL until template filing
     *  can place it in the year/category subfolder. */
    fun moveDocumentToClientRoot(
        documentId: String, tenantId: String, firmId: String,
        destinationClientFileId: String
    ): Int {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for document move" }
        return jdbc.update(
            "UPDATE tenant_common.files SET client_file_id = :targetClientFile, folder_id = NULL " +
                "WHERE id = :did AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL",
            MapSqlParameterSource()
                .addValue("targetClientFile", UuidBinds.bind(destinationClientFileId))
                .addValue("did", UuidBinds.bind(documentId))
                .addValue("tid", UuidBinds.bind(tenantId))
                .addValue("fid", UuidBinds.bind(firmId))
        )
    }

    /** The document's original filename + storage ref (provenance, §6). */
    fun documentProvenance(documentId: String, tenantId: String, firmId: String): Pair<String?, String?> {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for document provenance read" }
        return try {
            val row = jdbc.queryForMap(
                "SELECT original_name, storage_key FROM tenant_common.files " +
                    "WHERE id = :did AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL",
                MapSqlParameterSource()
                    .addValue("did", UuidBinds.bind(documentId))
                    .addValue("tid", UuidBinds.bind(tenantId))
                    .addValue("fid", UuidBinds.bind(firmId))
            )
            (row["original_name"] as? String) to (row["storage_key"] as? String)
        } catch (_: Exception) {
            null to null
        }
    }

    // ── write-grant check (mirrors ClientFileGrantService.hasAccess) ───────

    /**
     * True when [userId] holds a live WRITE grant on [clientFileId] — either
     * a direct grant (`client_file_grants`, not revoked, unexpired,
     * permission read-or-write) or a work-group membership grant
     * (`work_group_members` scoped to this client file) with the permission.
     * A caller whose role carries "*" is handled by the CALLER
     * (bypasses grants, as in core-app) — this only answers the object-level
     * tier.
     */
    fun hasWriteGrant(userId: String, clientFileId: String, tenantId: String, firmId: String): Boolean {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for grant read" }
        val params = MapSqlParameterSource()
            .addValue("uid", UuidBinds.bind(userId))
            .addValue("cfid", UuidBinds.bind(clientFileId))
            .addValue("tid", UuidBinds.bind(tenantId))
            .addValue("fid", UuidBinds.bind(firmId))

        // Core semantics (ClientFileGrantService.hasAccess(userId, file, "write")):
        // a grant satisfies the required "write" ONLY when its permission is
        // "write" (a "read" grant is not sufficient for a write operation) —
        // so a FILING (which writes the folder placement) needs a write grant.
        // The expiry check uses a FRESH timestamp: a grant that has since
        // expired must not satisfy a live write request (a bean-construction
        // time would be stale after any uptime).
        val now = java.sql.Timestamp.from(java.time.Instant.now())
        val direct = jdbc.query(
            "SELECT permission FROM tenant_common.client_file_grants " +
                "WHERE user_id = :uid AND client_file_id = :cfid AND tenant_id = :tid AND firm_id = :fid " +
                "AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > :now)",
            params.addValue("now", now),
            { rs, _ -> rs.getString("permission") }
        )
        if (direct.any { it == "write" }) return true

        val group = jdbc.query(
            "SELECT permission FROM tenant_common.work_group_members " +
                "WHERE user_id = :uid AND client_file_id = :cfid AND tenant_id = :tid AND firm_id = :fid",
            params,
            { rs, _ -> rs.getString("permission") }
        )
        return group.any { it == "write" }
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "FilingContextStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }
}
