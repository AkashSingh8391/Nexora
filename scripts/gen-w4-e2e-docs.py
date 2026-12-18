#!/usr/bin/env python
"""Generate small, deterministic text-PDFs for the Week-4 live E2E.

Each doc is crafted against the REAL classifier signals (DocumentType.kt),
the deterministic extractor labels (MetadataExtraction.kt) and the 5
confidence gates (ConfidenceEvaluator.kt). No threshold is touched; the
texts simply carry the signals the pipeline legitimately scores.

Run:  /home/akash/.tools/ocr-venv/bin/python scripts/gen-w4-e2e-docs.py <outdir>
"""
import sys, os

try:
    import fitz  # PyMuPDF
except Exception:
    import pymupdf as fitz

OUT = sys.argv[1] if len(sys.argv) > 1 else "out"
os.makedirs(OUT, exist_ok=True)


def make_pdf(name, lines):
    doc = fitz.open()
    page = doc.new_page()
    y = 64
    for line in lines:
        page.insert_text((56, y), line, fontsize=11, fontname="helv")
        y += 16
    path = os.path.join(OUT, name)
    doc.save(path, garbage=4, deflate=True)
    doc.close()
    print(f"  wrote {path} ({os.path.getsize(path)} bytes)")


# ── 1. HIGH-CONFIDENCE · auto-processed candidate ──────────────────────
# BANK_STATEMENT: all 6/6 signals present → classification confidence 1.0
# (≥ 0.90 floor). Metadata carries 5 of the 7 key fields so completeness
# = 5/7 ≈ 0.714 (≥ 0.50 floor). OCR text is clean → quality high.
make_pdf(
    "w4-hi-confidence-statement.pdf",
    [
        "BANK STATEMENT",
        "",
        "Client Name: Viyam W4 E2E Ltd",
        "Company Registration Number: 12934567",
        "Client Reference Number: W4-REF-0001",
        "Date: 2025-04-30",
        "Financial Year: 2024 - 2025",
        "Account Number: 1002003004",
        "Opening Balance: 1,204.55",
        "Closing Balance: 3,481.20",
        "Postcode: TN1 1AA",
        "Email: viyam-w4@verify-w4.test",
        "",
        "Transaction list for the period ending 30 April 2025.",
        "All balances as at the closing balance date.",
    ],
)

# ── 2. LOW-CONFIDENCE / REVIEW-REQUIRED · weak type, one ambiguous field ──
# Only 2 of 6 BANK_STATEMENT signals → confidence 0.33 (< 0.90 floor) so the
# classification gate forces REVIEW_REQUIRED. Metadata is thin (2/7) and a
# duplicate date is planted so the extractor records a MULTIPLE_DATES conflict
# flag → CONFLICTING_EXTRACTED_DATA. This is the "correct → approve → file"
# path (§21.B / §21.C).
make_pdf(
    "w4-low-confidence-statement.pdf",
    [
        "Account statement",
        "",
        "Client Name: Viyam W4 E2E Ltd",
        "Client Reference Number: W4-REF-0002",
        "Date: 2025-03-31",
        "Date: 2025-04-30",
        "",
        "Statement of account for the quarter.",
    ],
)

# ── 3. AMBIGUOUS-CLIENT · clean type, name that matches NO seeded client ──
# INVOICE: 3/3 signals → classification confidence 1.0. Metadata complete
# (6/7). But the client name is one the firm has NOT seeded, so the matcher
# has no exact/corroborated hit → UNMATCHED (the "ambiguous / no-match" path,
# §21 "ambiguous-client / unmatched document enters review"; staff reassigns).
make_pdf(
    "w4-ambiguous-invoice.pdf",
    [
        "INVOICE",
        "",
        "Client Name: Unknown Traders PLC",
        "Company Registration Number: 99887766",
        "Client Reference Number: W4-REF-0003",
        "Date: 2025-05-15",
        "Due Date: 2025-06-14",
        "Payment Terms: 30 days",
        "Total Amount: 1,250.00 GBP",
        "Amount Due: 1,250.00",
        "Postcode: EC1 1AA",
        "Email: unknown.traders@example.com",
        "",
        "Your invoice is payable in full within the payment terms.",
    ],
)

# ── 4. OCR-FAILED · an empty/blank document (no text evidence) ───────────
# A blank page → OCR has no usable text → the document's extraction is
# FAILED / UNCLASSIFIED, exercising the "OCR FAILED → retry → terminal"
# path (§21.6). We do NOT game confidence: there is genuinely no text.
make_pdf("w4-blank-fails-ocr.pdf", [])

# ── 5. CORRECTED-THEN-FILE · a doc we will reassign + re-categorise ─────
# Same shape as #1 but a different client + reference so the bulk/corrected
# filings (§21.20 / H4 / H5) land in a distinct folder. All 6/6 signals.
make_pdf(
    "w4-corrected-vat-return.pdf",
    [
        "VAT RETURN",
        "",
        "Client Name: Viyam W4 E2E Ltd",
        "Company Registration Number: 12934567",
        "Client Reference Number: W4-REF-0005",
        "Date: 2025-01-08",
        "Financial Year: 2024 - 2025",
        "Online VAT: submitted",
        "VAT Liability: 42.10",
        "VAT Due: 42.10",
        "Postcode: TN1 1AA",
        "Email: viyam-w4@verify-w4.test",
    ],
)

print("done: 5 deterministic test documents in", OUT)
