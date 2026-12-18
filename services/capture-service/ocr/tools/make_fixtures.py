"""Generate the §7 benchmark fixture set — real documents with KNOWN
expected text, so extraction quality is measured against ground truth,
not eyeballed.

Run:  python tools/make_fixtures.py <out-dir>

Produces (all with expected text recorded in fixtures/expected.json):
  digital.pdf      — text layer, no OCR needed (NATIVE_PDF path)
  scanned10.pdf    — 10 rendered text pages, NO text layer (Tesseract path)
  scanned50.pdf    — 50 pages, low-DPI render (low-quality scan)
  mixed10.pdf      — 5 digital + 5 scanned pages (hybrid routing proof)
  invoice.pdf      — table-ish layout, amounts that must survive extraction
  blank.pdf        — 3 empty pages (empty-page detection path)
  corrupt.pdf      — PDF header + garbage (corrupt-file path)
  photo.jpg / photo.png — a rendered text page as a raster image
  report.docx      — native docx (python-docx path)
  sheet.xlsx       — native xlsx (openpyxl path, multiple sheets)

Large-N (100-page) fixtures are generated on demand by tools/bench.py to
avoid committing ~200MB of fixtures.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import fitz
from PIL import Image, ImageDraw, ImageFont

OUT: Path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(".")
OUT.mkdir(parents=True, exist_ok=True)
expected: dict[str, str] = {}


def _font(size: int) -> ImageFont.FreeTypeFont:
    # Any readable TTF on the host; fall back to PIL's built-in bitmap
    # font only when no TTF exists at all. The candidate list covers the
    # Linux paths the Docker image ships AND Windows dev hosts (Arial) —
    # a PIL bitmap-font "scan" is unreadable by Tesseract, which would
    # silently poison the §7 quality numbers on Windows.
    import os
    for cand in ("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
                 "/usr/share/fonts/dejavu/DejaVuSans.ttf",
                 "/usr/share/fonts/TTF/DejaVuSans.ttf",
                 r"C:\Windows\Fonts\arial.ttf",
                 r"C:\Windows\Fonts\calibri.ttf",
                 r"C:\Windows\Fonts\consolas.ttf",
                 os.path.expanduser("~/.fonts/DejaVuSans.ttf")):
        if os.path.exists(cand):
            try:
                return ImageFont.truetype(cand, size)
            except OSError:
                continue
    return ImageFont.load_default()


PAGE_TEXT = [
    "INVOICE NUMBER 1042 DATE 2026 03 15\n"
    "BILL TO Acme Legal LLC 1200 Harbor Street\n"
    "PORTLAND OR 97204\n\n"
    "LINE ITEM AMOUNT\n"
    "Counsel hours 120 12000.00\n"
    "Filing fees 1 342.50\n"
    "TOTAL DUE 12342.50\n"
    "END OF INVOICE 1042",
]

BLANK_TEXT = ""
CONTRACT_TEXT = [
    f"SECTION {i} AGREEMENT {i}\n"
    f"This is page {i} of the sample contract. The parties agree to the "
    f"terms written on this page. Reference number REF-{i:04d} must appear "
    f"in the extracted text."
    for i in range(1, 11)
]


def make_digital_pdf(path: Path) -> None:
    doc = fitz.open()
    for i, text in enumerate(CONTRACT_TEXT):
        page = doc.new_page(width=595, height=842)
        page.insert_text((72, 90), text, fontsize=11)
        expected[f"digital.pdf p{i+1}"] = text
    doc.save(str(path))
    doc.close()


def _wrap_line(line: str, font, draw, max_w: int) -> list[str]:
    """Word-wrap `line` to fit `max_w` pixels. The token F1 scorer is
    whitespace-robust, so the extra wrap newlines don't change the
    expected-vs-actual comparison — but an unwrapped line that runs past
    the right page edge gets CLIPPED by PIL and no OCR engine can read
    what isn't in the image (that is what kept scanned10 at 0.75)."""
    words = line.split(" ")
    out: list[str] = []
    cur = ""
    for w in words:
        trial = f"{cur} {w}".strip()
        if cur and draw.textlength(trial, font=font) > max_w:
            out.append(cur)
            cur = w
        else:
            cur = trial
    if cur:
        out.append(cur)
    return out


def _render_pages_to_scanned_pdf(path: Path, pages: list[str], dpi: int = 100) -> None:
    """Render each page as an image (NO text layer) inside a PDF — a
    faithful 'scanned document': OCR is the only way to get the text."""
    doc = fitz.open()
    w, h = 595, 842  # pt, US Letter
    for text in pages:
        img = Image.new("RGB", (w * dpi // 72, h * dpi // 72), "white")
        draw = ImageDraw.Draw(img)
        y = 80 * dpi // 72
        font = _font(16 * dpi // 72)
        margin = 54 * dpi // 72
        max_w = img.width - margin - 40  # leave a right margin, no clipping
        for line in text.split("\n"):
            for wl in _wrap_line(line, font, draw, max_w):
                draw.text((margin, y), wl, fill="black", font=font)
                y += 20 * dpi // 72
        # PIL raw bytes → Pixmap (colorspace, w, h, samples, alpha=False).
        buf = fitz.Pixmap(fitz.csRGB, img.width, img.height, img.tobytes(), False)
        page = doc.new_page(width=w, height=h)
        page.insert_image(page.rect, pixmap=buf)
        expected[path.name + f" p{pages.index(text)+1}"] = text
    doc.save(str(path))
    doc.close()


def make_scanned10(path: Path) -> None:
    _render_pages_to_scanned_pdf(path, CONTRACT_TEXT, dpi=300)


def make_scanned50(path: Path) -> None:
    pages = [f"PAGE {i} SCANNED BATCH\n"
             + f"Record entry number {i} of 50 in the sample scan batch. "
               "Verification code SCAN50-" + f"{i:03d}." for i in range(1, 51)]
    _render_pages_to_scanned_pdf(path, pages, dpi=100)  # low quality on purpose


def make_mixed10(path: Path) -> None:
    doc = fitz.open()
    w, h = 595, 842
    for i in range(10):
        page = doc.new_page(width=w, height=h)
        if i % 2 == 0:
            text = f"EVEN PAGE {i+1}\nDigital layer text MIXED-{i:02d} for verification."
            page.insert_text((72, 90), text, fontsize=11)
        else:
            img = Image.new("RGB", (w, h), "white")
            draw = ImageDraw.Draw(img)
            text = f"ODD PAGE {i+1}\nRaster text MIXED-{i:02d} requires OCR."
            draw.text((72, 90), text, fill="black", font=_font(12))
            buf = fitz.Pixmap(fitz.csRGB, img.width, img.height, img.tobytes(), False)
            page.insert_image(page.rect, pixmap=buf)
        expected[f"mixed10.pdf p{i+1}"] = text
    doc.save(str(path))
    doc.close()


def make_invoice(path: Path) -> None:
    _render_pages_to_scanned_pdf(path, PAGE_TEXT, dpi=300)


DISCLAIMER_BODY = (
    "INVOICE 5521\n"
    "DATE 2026-04-02\n"
    "BILL TO Jane Q. Customer\n"
    "44 Oak Lane, Portland OR 97205\n"
    "ACCOUNT 99-4410-7788\n"
    "REF INV-5521\n"
    "Counsel hours  120  12000.00\n"
    "Filing fees  1  342.50\n"
    "TOTAL DUE 12342.50"
)


def make_disclaimer(path: Path) -> None:
    """The Sprint-4 'disclaimer' regression fixture: a scanned document
    (its real content in a rendered invoice image) that ALSO carries a thin
    boilerplate text layer on top ('CONFIDENTIAL - for internal use only …').

    The native text probe sees that layer and, without the page-level
    content validation (raster-coverage gate), records the page as NATIVE_PDF
    and returns ONLY the disclaimer — the invoice fields are never OCR'd.
    With the gate, the page is raster-dominated and routes to Tesseract,
    recovering DISCLAIMER_BODY.
    """
    doc = fitz.open()
    page = doc.new_page(width=595, height=842)
    # The real content: a raster invoice covering most of the page — like a
    # genuine scan, where the embedded image fills the page area (the
    # raster fraction must clear native_max_raster_fraction for the gate to
    # fire). Dimensions are chosen to match the placement rect exactly so
    # the image does not aspect-letterbox into a smaller footprint.
    img = Image.new("RGB", (1110, 1480), "white")
    draw = ImageDraw.Draw(img)
    y = 120
    for line in DISCLAIMER_BODY.split("\n"):
        draw.text((120, y), line, fill="black", font=_font(48))
        y += 110
    pix = fitz.Pixmap(fitz.csRGB, img.width, img.height, img.tobytes(), False)
    page.insert_image(fitz.Rect(20, 20, 575, 760), pixmap=pix)
    # The thin 'disclaimer' text layer — what the native probe used to return.
    page.insert_text(
        (60, 790),
        "CONFIDENTIAL - for internal use only. This document is subject to the "
        "firm's disclaimer and may not be relied upon without the accompanying terms.",
        fontsize=8, color=(0.5, 0.5, 0.5),
    )
    doc.save(str(path))
    doc.close()
    expected[f"{path.name} p1"] = DISCLAIMER_BODY


def make_invoice_image(path: Path) -> None:
    """A JPG invoice — the image (JPG/PNG) OCR leg. Exercises Tesseract end
    to end and asserts the important fields (invoice no, date, name, account,
    amounts) survive extraction into combinedText."""
    img = Image.new("RGB", (1700, 2100), "white")
    draw = ImageDraw.Draw(img)
    y = 120
    for line in DISCLAIMER_BODY.split("\n"):
        draw.text((140, y), line, fill="black", font=_font(64))
        y += 150
    img = img.convert("L").convert("RGB")
    img.save(str(path), "JPEG", quality=92)
    expected[path.name] = DISCLAIMER_BODY


def make_blank(path: Path) -> None:
    doc = fitz.open()
    for _ in range(3):
        page = doc.new_page(width=595, height=842)
        page.insert_text((72, 90), "", fontsize=11)  # an empty text layer
    doc.save(str(path))
    doc.close()
    expected["blank.pdf p1"] = ""
    expected["blank.pdf p2"] = ""
    expected["blank.pdf p3"] = ""


def make_corrupt(path: Path) -> None:
    path.write_bytes(b"%PDF-1.7\n" + b"\x00\x01\x02garbage" * 40 + b"\n%%EOF")
    expected["corrupt.pdf"] = "<corrupt: no extractable pages expected>"


def make_image(path: Path, fmt: str, dpi: int = 150) -> None:
    text = "IMAGE OCR SAMPLE\nThe quick brown fox jumps over the lazy dog.\nCode IMGSAMPLE-77."
    img = Image.new("RGB", (int(8.5 * dpi), int(11 * dpi)), "white")
    draw = ImageDraw.Draw(img)
    y = int(1.5 * dpi)
    for line in text.split("\n"):
        draw.text((int(1 * dpi), y), line, fill="black", font=_font(int(24 * dpi / 150)))
        y += int(0.45 * dpi)
    if fmt == "png":
        img.save(str(path), "PNG")
    else:
        img.save(str(path), "JPEG", quality=90)
    expected[path.name] = text


def make_rotated(path: Path) -> None:
    """A 90°-rotated text page. Tesseract (via the CLI's page pipeline)
    must read it or report failure honestly — the §3 'rotated image' case."""
    text = "ROTATED OCR SAMPLE\nThe quick brown fox jumps over the lazy dog.\nCode ROTSAMPLE-90."
    img = Image.new("RGB", (int(8.5 * 150), int(11 * 150)), "white")
    draw = ImageDraw.Draw(img)
    y = int(1.5 * 150)
    for line in text.split("\n"):
        draw.text((int(1 * 150), y), line, fill="black", font=_font(24))
        y += int(0.45 * 150)
    img = img.rotate(90, expand=True, fillcolor="white")
    img.save(str(path), "JPEG", quality=90)
    expected[path.name] = text


META_LABELS = [
    "COMPANY NAME: ACME LEGAL LIMITED",
    "CLIENT NAME: HODGES & FERRIS LLP",
    "OUR REF: REF-P3-2026",
    "DATE: 2026-03-15",
    "VAT NUMBER: GB123456789",
    "CURRENCY: GBP",
    "TOTAL AMOUNT: 12342.50",
    "FINANCIAL YEAR: 2025-26",
    "TAX PERIOD: Q1",
    "ADDRESS: 1200 HARBOR STREET",
    "PORTLAND OR 97204",
    "SW1A 1AA",
]


def make_meta_scanned(path: Path) -> None:
    """One rendered (no-text-layer) page carrying every §4 metadata
    label — the RealOcrPipelineTest fixture: the deterministic extractor
    runs on REAL Tesseract output of this page. Rendered at 100 DPI to
    stay small (~3 MB) for the JVM test while remaining OCR-clean."""
    doc = fitz.open()
    w, h, dpi = 595, 842, 100
    img = Image.new("RGB", (w * dpi // 72, h * dpi // 72), "white")
    draw = ImageDraw.Draw(img)
    y = 80 * dpi // 72
    for line in META_LABELS:
        draw.text((54 * dpi // 72, y), line, fill="black", font=_font(16 * dpi // 72))
        y += 24 * dpi // 72
    buf = fitz.Pixmap(fitz.csRGB, img.width, img.height, img.tobytes(), False)
    page = doc.new_page(width=w, height=h)
    page.insert_image(page.rect, pixmap=buf)
    expected[path.name] = "\n".join(META_LABELS)
    doc.save(str(path))
    doc.close()


def make_docx(path: Path) -> None:
    import docx
    d = docx.Document()
    lines = ["MEMORANDUM", "TO: Review File", "FROM: Case Team", "DATE: 2026-03-01",
             "SUBJECT: Sample document for native docx extraction",
             "The memo code DOCX-42 must be present in the extracted text."]
    for line in lines:
        d.add_paragraph(line)
    t = d.add_table(rows=2, cols=2)
    t.cell(0, 0).text = "Item"
    t.cell(0, 1).text = "Code"
    t.cell(1, 0).text = "Memo"
    t.cell(1, 1).text = "DOCX-42"
    d.save(str(path))
    expected[path.name] = "\n".join(lines + ["Item | Code", "Memo | DOCX-42"])


def make_xlsx(path: Path) -> None:
    import openpyxl
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = "Ledger"
    rows = [
        ["Ref", "Description", "Amount"],
        ["XLSX-01", "Opening balance", "10000.00"],
        ["XLSX-02", "Fee", "-150.25"],
        ["XLSX-03", "Closing balance", "9849.75"],
    ]
    for row in rows:
        ws.append(row)
    ws2 = wb.create_sheet("Notes")
    ws2.append(["Note: sheet XLSX-03 closing balance 9849.75"])
    wb.save(str(path))
    expected[path.name] = "\n".join(
        ["Ref | Description | Amount",
         "XLSX-01 | Opening balance | 10000.0",
         "XLSX-02 | Fee | -150.25",
         "XLSX-03 | Closing balance | 9849.75",
         "Note: sheet XLSX-03 closing balance 9849.75"])


def main() -> None:
    make_digital_pdf(OUT / "digital.pdf")
    make_scanned10(OUT / "scanned10.pdf")
    make_scanned50(OUT / "scanned50.pdf")
    make_mixed10(OUT / "mixed10.pdf")
    make_invoice(OUT / "invoice.pdf")
    make_disclaimer(OUT / "disclaimer.pdf")
    make_invoice_image(OUT / "invoice.jpg")
    make_blank(OUT / "blank.pdf")
    make_corrupt(OUT / "corrupt.pdf")
    make_image(OUT / "photo.png", "png")
    make_image(OUT / "photo.jpg", "jpg")
    make_rotated(OUT / "rotated90.jpg")
    make_meta_scanned(OUT / "meta_scanned.pdf")
    make_docx(OUT / "report.docx")
    make_xlsx(OUT / "sheet.xlsx")
    (OUT / "expected.json").write_text(json.dumps(expected, indent=2, ensure_ascii=False))
    print(f"fixtures + expected text written to {OUT}")


if __name__ == "__main__":
    main()
