# OCR / Text-Extraction Integration Contract

**Status: PROPOSED — no OCR provider exists in the repo yet.**

The Haawks Decloud pipeline (Sprint 4) is:

```
upload (core-app) → capture registration (core-app, document_captures / V31)
   → [OCR / text extraction — NOT YET BUILT, owned by a future module]
   → metadata extraction (this service, deterministic rules)
   → document classification, client matching, review queue (later modules)
```

This service does **not** implement OCR or PDF text extraction (§11 of the task
spec). It consumes OCR *output* and is deliberately decoupled from the OCR
engine, so the provider can be swapped without touching this module.

## 1. What this service expects to receive

**Kafka topic:** `haawks.documents.ocr-completed` (string JSON payload,
consumer group `capture-service`).

An `OCR_COMPLETED` event carries the extracted text of one captured
document. The OCR stage (or any text source: plain-text upload, Textract,
a self-hosted OCR worker — whatever lands first) publishes exactly this
shape:

```json
{
  "eventId":      "…stable UUID, one per OCR occurrence…",
  "eventType":    "OCR_COMPLETED",
  "tenantId":     "…acting tenant (carried, NOT trusted — re-verified)…",
  "firmId":       "…acting firm (carried, NOT trusted — re-verified)…",
  "documentId":   "…tenant_common.files.id of the document…",
  "version":      1,
  "clientFileId": "…tenant_common.client_files.id (context)…",
  "sha256":       "…optional capture-time hash of the object…",
  "text":         "…full extracted text (all pages, '\n'-joined)…",
  "ocr": {                          // optional provenance block
    "provider":  "…engine name…",
    "model":     "…model/version…",
    "pages":     3,
    "confidence": 0.97
  },
  "occurredAt":   "…RFC-3339 instant…"
}
```

Rules:
- `text` may be **absent** for non-text formats whose OCR has not run yet.
  The service then parks the extraction as `PENDING` (idempotent,
  re-drainable) instead of failing the document.
- `tenantId` / `firmId` in the payload are **informational**. The service
  re-reads the `tenant_common.files` row scoped to that tenant+firm
  (application-level check + RLS on PostgreSQL); a mismatch or a missing
  row fails closed (`FAILED: OWNERSHIP_MISMATCH` /
  `DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM`) and nothing for that document
  is processed.
- `eventId` is the idempotency key for the OCR occurrence: a replayed event
  refreshes the same metadata row (latest-wins, `updated_at` bumped)
  instead of creating a duplicate record.
- Provenance (`ocr` block) is stored with the result so downstream
  confidence evaluation can see which engine produced the text.

## 2. Text source when the event has no `text`

The `OcrTextProvider` port lets a provider fetch text directly. The
default (`PlainTextOcrTextProvider`) retrieves the object from Wasabi and
returns its bytes verbatim **only for `text/*` MIME types** — it performs
no OCR, no PDF text-layer extraction (that is out of scope and would
duplicate the OCR module). Any other MIME type → no text → `PENDING`.

## 3. What this service publishes (next stages)

**Kafka topic:** `haawks.documents.metadata-extracted` (string JSON):

```json
{
  "eventId": "…same stable id as the OCR occurrence…",
  "eventType": "DOCUMENT_METADATA_EXTRACTED",
  "tenantId": "…", "firmId": "…",
  "documentId": "…", "version": 1,
  "clientFileId": "…",
  "clientName":   "…extracted, if found…",
  "companyName":  "…",
  "companyRegistrationNumber": "…leading zeros preserved…",
  "documentDate": "2026-04-01",
  "status": "EXTRACTED",
  "occurredAt": "…"
}
```

The event carries **pointers, not payloads** — classification / client
matching / review queue read the full structured metadata from
`tenant_common.document_metadata` (or via a later read API), which keeps
the event small and the single source of truth in the DB. Publishing is
toggleable (`haawks.capture.metadata-publish-enabled`) and a publish
failure never fails the extraction (it is logged; the row is already
persisted).

## 4. Structured metadata response

Persisted in `tenant_common.document_metadata.metadata` (JSONB) as:

```json
{
  "clientName": "ABC Limited",
  "companyName": "ABC Limited",
  "tradingName": null,
  "companyRegistrationNumber": "12345678",
  "vatNumber": null,
  "taxReference": null,
  "clientReferenceNumber": null,
  "documentTitle": "VAT Return",
  "documentType": null,
  "documentDate": "2026-11-15",
  "documentCategory": null,
  "issuingOrganisation": null,
  "documentLanguage": null,
  "totalAmount": "123.45",
  "netAmount": null,
  "taxAmount": null,
  "currency": "GBP",
  "financialYear": "2025-2026",
  "taxYear": "2025-2026",
  "accountingPeriod": null,
  "issueDate": "2026-11-15",
  "dueDate": null,
  "taxPeriod": null,
  "periodStartDate": "2025-04-01",
  "periodEndDate": "2026-03-31",
  "deadline": null,
  "registeredAddress": null,
  "businessAddress": null,
  "emails": [],
  "phones": [],
  "postcodes": ["SW1A 1AA"],
  "flags": [],
  "raw": {}
}
```

- Amounts are stored as **strings** to preserve the exact extracted value
  (no float rounding; `null` when not found).
- `documentType` is left `null` by this module: deciding *what* the document
  is is the classification stage's job (§11). The extractor only captures
  candidate `documentTitle` text it can actually point to.
- `flags` records ambiguities: `MULTIPLE_COMPANY_NAMES`, `MULTIPLE_DATES`,
  `AMBIGUOUS_AMOUNT`, `TEXT_TRUNCATED`, … — downstream stages decide what
  to do with them; the extractor never silently picks among candidates.
- `raw` keeps the original detected spans when normalization was applied
  (e.g. `"£1,234.50"` → normalised `"1234.50"`, raw preserved).

## 5. Status machine

`tenant_common.document_metadata.status` (per processing attempt,
latest-wins on re-OCR of the same document+version):

| Status  | Meaning                                                        |
|---------|----------------------------------------------------------------|
| PENDING | Accepted, but no usable text yet (OCR pending / non-text MIME) |
| EXTRACTED | Deterministic extraction completed (fields may be partially null) |
| FAILED  | Terminal for this attempt: ownership mismatch, unreadable text, oversized text, unexpected internal error (reason in `errors`) |

Metadata extraction **never** fails the capture pipeline: a failed
extraction leaves the document captured and its lifecycle untouched
(V28 statuses on `files` are out of scope and never touched).
