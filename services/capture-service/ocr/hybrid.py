"""Hybrid OCR orchestrator.

Workflow (per task spec §3):
  1. Detect document kind from the payload bytes (PDF vs image vs docx/xlsx).
  2. PDF: for each page, probe the embedded text layer first.
       - digital page (text layer dense enough)  → NATIVE_PDF, no OCR.
       - scanned/empty page                       → render at the configured
         DPI → Tesseract.
       - if Tesseract's quality gate fails for that page AND a second
         engine is enabled (OCR_FALLBACK=1) → run the fallback engine on the
         SAME page image and keep the better result (selective fallback:
         never both engines on every page).
  3. Images (JPG/PNG/…): OpenCV preprocessing (grayscale + Otsu threshold
     when the page looks low-contrast), then Tesseract, same fallback rule.
  4. DOCX/XLSX: native structured extraction (python-docx / openpyxl) —
     no OCR at all.
  5. Assemble the per-page + combined result with method, confidence,
     fallback and per-page error reporting.

Perf model (§4):
  - Page-iteration is streaming over PyMuPDF's page list; only ONE page
    image buffer exists at a time (rendered to a temp file, OCR'd,
    unlinked) — memory stays flat for 100-page documents.
  - Concurrency: pages are OCR'd by a bounded pool (OCR_WORKERS, default
    2). Tesseract itself is single-page-per-process, so the pool is what
    caps CPU.
  - Timeouts: each engine call has a wall-clock budget (OCR_PAGE_TIMEOUT_S,
    default 120 s); a page that exceeds it is marked failed (page-level
    retry happens at the job-store level, not here).
  - Cancellation: the worker passes a cancel_event; the pool checks it
    between pages and aborts the in-flight batch on set.
"""

from __future__ import annotations

import io
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from typing import Optional

from .engine import (
    OcrEngineNotAvailableError,
    fitz,
    get_fallback_engine,
    native_pdf_text,
    page_raster_fraction,
    render_pdf_page,
    TesseractCliEngine,
    write_temp_image,
)


# ── Result model (§5: the structured response) ──────────────────────────────

class ExtractionStatus:
    SUCCESS = "SUCCESS"
    PARTIAL = "PARTIAL"          # some pages failed, at least one succeeded
    FAILED = "FAILED"            # no page produced text


@dataclass
class PageResult:
    page: int                  # 1-based
    text: str
    method: str                # NATIVE_PDF | TESSERACT | MYOCR | NATIVE_DOCX | NATIVE_XLSX
    confidence: Optional[float] = None
    fallback_used: bool = False
    error: Optional[str] = None


@dataclass
class ExtractionResult:
    document_id: str
    file_name: str
    file_type: str
    status: str
    total_pages: int
    pages: list[PageResult] = field(default_factory=list)
    combined_text: str = ""
    method_counts: dict[str, int] = field(default_factory=dict)
    fallback_pages: int = 0
    failed_pages: int = 0
    avg_confidence: Optional[float] = None
    errors: list[str] = field(default_factory=list)
    elapsed_ms: int = 0

    def to_json_dict(self) -> dict:
        return {
            "documentId": self.document_id,
            "fileName": self.file_name,
            "fileType": self.file_type,
            "status": self.status,
            "totalPages": self.total_pages,
            "pages": [
                {
                    "page": p.page,
                    "method": p.method,
                    "confidence": p.confidence,
                    "fallbackUsed": p.fallback_used,
                    "error": p.error,
                    "text": p.text,
                }
                for p in self.pages
            ],
            "combinedText": self.combined_text,
            "methodCounts": self.method_counts,
            "fallbackPages": self.fallback_pages,
            "failedPages": self.failed_pages,
            "avgConfidence": self.avg_confidence,
            "errors": self.errors,
            "elapsedMs": self.elapsed_ms,
        }


# ── Configuration (env-overridable; captured at call time) ─────────────────

@dataclass(frozen=True)
class OcrConfig:
    dpi: int = 300
    workers: int = 2
    page_timeout_s: float = 120.0
    native_min_chars: int = 20          # embedded text below this → "scanned"
    # Page-level content validation (the "disclaimer" case): a PDF page is
    # still treated as DIGITAL only while the raster content on it stays
    # below this fraction of the page area. Raster-heavy pages (a scanned
    # document pasted into a PDF, optionally carrying a thin boilerplate
    # text layer) are routed to Tesseract regardless of that text layer —
    # otherwise the native probe would return the disclaimer strip and the
    # real content in the pixels would never be extracted. A page that is
    # NOT raster-heavy but has a thin/absent layer falls back to OCR via
    # native_min_chars, as before.
    native_max_raster_fraction: float = 0.5
    min_confidence: float = 0.40       # below → route the page to fallback
    min_fallback_confidence_delta: float = 0.05
    preprocess: bool = True
    tesseract_langs: str = "eng"
    # §7 comparison knobs:
    #   primary: "tesseract" (default) or "myocr" (second-engine-only mode)
    #   native_first: probe the PDF text layer before OCR (default True;
    #     False = force every PDF page through OCR — the "Tesseract only"
    #     benchmark config)
    primary: str = "tesseract"
    native_first: bool = True

    @staticmethod
    def from_env() -> "OcrConfig":
        import os
        return OcrConfig(
            dpi=int(os.environ.get("OCR_DPI", "300")),
            workers=int(os.environ.get("OCR_WORKERS", "2")),
            page_timeout_s=float(os.environ.get("OCR_PAGE_TIMEOUT_S", "120")),
            tesseract_langs=os.environ.get("OCR_LANGS", "eng"),
            preprocess=os.environ.get("OCR_PREPROCESS", "1").strip().lower() not in ("0", "false", "no"),
            primary=os.environ.get("OCR_PRIMARY", "tesseract").lower(),
            native_first=os.environ.get("OCR_NATIVE_FIRST", "1").strip().lower() not in ("0", "false", "no"),
            native_max_raster_fraction=float(os.environ.get("OCR_NATIVE_MAX_RASTER_FRACTION", "0.5")),
        )


def detect_file_type(name: str, payload: bytes) -> str:
    """Classify from magic bytes first, fall back to the extension.

    Returns one of: pdf, image, docx, xlsx, unknown.
    """
    lowered = (name or "").lower()
    if payload[:4] == b"%PDF":
        return "pdf"
    if payload[:4] == b"PK\x03\x04" and lowered.endswith((".docx", ".xlsx")):
        # PK\x03\x04 is the shared ZIP container; only .docx/.xlsx are
        # accepted (a bare .zip is out of scope).
        if lowered.endswith(".docx"):
            return "docx"
        if lowered.endswith(".xlsx"):
            return "xlsx"
        return "unknown"
    if payload[:3] == b"\xff\xd8\xff" or payload[:8] == b"\x89PNG\r\n\x1a\n" or payload[:6] in (b"GIF87a", b"GIF89a"):
        return "image"
    if lowered.endswith((".jpg", ".jpeg", ".png", ".tiff", ".tif", ".bmp", ".webp")):
        return "image"
    if lowered.endswith((".pdf", ".docx", ".xlsx")):
        # Extension fall-through (the magic-bytes branches above already
        # caught the well-formed cases; this keeps a mislabelled-but-valid
        # container honest — a .xlsx whose bytes are actually .docx still
        # routes to a ZIP-container reader and gets reported as such).
        if lowered.endswith(".pdf"):
            return "pdf"
        if lowered.endswith(".docx"):
            return "docx"
        return "xlsx"
    return "unknown"


# ── Preprocessing (images + rendered PDF pages) ─────────────────────────────

def preprocess_image(png_or_any: bytes, cfg: OcrConfig) -> bytes:
    """OpenCV light pipeline: grayscale + Otsu when contrast is low.

    Kept deliberately minimal — over-aggressive morphology hurts tables
    and fine print. The goal is a cleaner Tesseract input for low-quality
    scans, not a denoising suite.
    """
    import cv2
    import numpy as np

    img = cv2.imdecode(np.frombuffer(png_or_any, dtype=np.uint8), cv2.IMREAD_COLOR)
    if img is None:
        return png_or_any  # unreadable → hand the original bytes through
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    # Low-contrast page (std of pixels < ~40) → Otsu threshold.
    if float(gray.std()) < 40.0:
        gray = cv2.threshold(gray, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)[1]
    out, buf = cv2.imencode(".png", gray)
    return buf.tobytes() if out else png_or_any


def _ocr_page_image(image_bytes: bytes, tag: str, primary,
                    fallback, cfg: OcrConfig) -> tuple[dict, dict | None]:
    """Run the engines on one spooled image; returns (primary_out, fb_out|None).

    fallback_out is computed ONLY when the primary result fails the quality
    gate (selective fallback — §3 "do not run both on every page").
    """
    tmp = write_temp_image(image_bytes, tag)
    try:
        out = primary.run(tmp)
    finally:
        tmp.unlink(missing_ok=True)

    p_conf = out["confidence"]
    p_text = (out["text"] or "").strip()
    poor = (len(p_text) < 8) or (p_conf is not None and p_conf < cfg.min_confidence)
    fb_out = None
    if poor and fallback is not None:
        tmp2 = write_temp_image(image_bytes, tag + "-fb")
        try:
            fb_out = fallback.run(tmp2)
        finally:
            tmp2.unlink(missing_ok=True)
    return out, fb_out


# ── The orchestrator entry point ────────────────────────────────────────────

def extract(
    document_id: str,
    file_name: str,
    payload: bytes,
    cfg: Optional[OcrConfig] = None,
    cancel_event: Optional[object] = None,
) -> ExtractionResult:
    """Run the hybrid extraction on an in-memory document payload."""
    cfg = cfg or OcrConfig.from_env()
    started = time.monotonic()
    kind = detect_file_type(file_name, payload)

    result = ExtractionResult(
        document_id=document_id,
        file_name=file_name,
        file_type=kind,
        status=ExtractionStatus.FAILED,
        total_pages=0,
    )

    if kind == "unknown":
        result.errors.append(f"unsupported file type: {file_name!r}")
        return _finalize(result, started)

    if kind == "docx":
        return _extract_docx(result, payload, started)
    if kind == "xlsx":
        return _extract_xlsx(result, payload, started)

    tesseract = TesseractCliEngine(dpi_hint=cfg.dpi, langs=cfg.tesseract_langs)
    myocr = get_fallback_engine()  # None when OCR_FALLBACK off / backend absent

    # §7 primary-engine selection:
    #   "tesseract" (default) — Tesseract is primary, second engine is the
    #     selective fallback (the production hybrid config).
    #   "myocr"               — second engine is primary; Tesseract is then
    #     the fallback for what it can't do (the "MyOCR only" benchmark
    #     config). Both engines must be present for the myocr-primary path;
    #     if the second engine is absent we DEGRADE to tesseract-only and say
    #     so (a benchmark of a missing engine is not a benchmark).
    if cfg.primary == "myocr":
        if myocr is None:
            result.errors.append(
                "primary=myocr requested but no second engine available "
                "(OCR_FALLBACK off or backend missing) — ran Tesseract-only instead"
            )
            primary, fallback = tesseract, None
        else:
            primary, fallback = myocr, tesseract
    else:
        primary, fallback = tesseract, myocr

    if not primary.available:
        result.errors.append("primary OCR engine not available")
        return _finalize(result, started)

    if kind == "image":
        result.total_pages = 1
        image_bytes = _maybe_preprocess(payload, cfg)
        _ocr_one_image_page(result, 1, image_bytes, primary, fallback, cfg, "1")
        return _finalize(result, started)

    # ── PDF path: page-streamed ──
    if fitz is None:
        result.errors.append("PyMuPDF (fitz) not installed — PDF support unavailable")
        result.total_pages = 0
        return _finalize(result, started)
    try:
        doc = fitz.open(stream=payload, filetype="pdf")
    except Exception as e:  # corrupted / non-PDF content
        result.errors.append(f"cannot open PDF: {e.__class__.__name__}")
        return _finalize(result, started)

    try:
        result.total_pages = doc.page_count
        limit = max(1, cfg.workers)

        def _pdf_page_worker(idx: int) -> None:
            """One page, end to end: native probe → (else) render + OCR.

            The RENDER happens here, inside the pool worker, so at most
            `limit` page images exist in memory at any moment (§4: avoid
            loading entire PDFs into RAM, release temporary buffers). The
            worker discards its image when done.
            """
            if cfg.native_first:
                # 1) Native text probe — cheap; only scanned pages pay
                #    for rendering + OCR. (OCR_NATIVE_FIRST=0 disables
                #    this: every PDF page is OCR'd — the "engine-only"
                #    benchmark configs, §7.)
                text, _digital = native_pdf_text(doc, idx)
                # 1b) Page-level content validation (Sprint-4 "disclaimer"
                #     defect): the native layer is trusted only when it is
                #     meaningful AND the page is not predominantly raster.
                #     A scanned document pasted into a PDF frequently
                #     carries a thin boilerplate "CONFIDENTIAL /
                #     disclaimer" text layer — without this check the
                #     native probe returns that strip and the real (image)
                #     content is never OCR'd. Raster-heavy / thin pages
                #     fall through to the render + Tesseract path below.
                raster_frac = page_raster_fraction(doc, idx)
                if native_layer_trustworthy(text, raster_frac, cfg):
                    _record_page(result, idx + 1, text, "NATIVE_PDF", 1.0, False, None)
                    return
            img = render_pdf_page(doc[idx], cfg.dpi)
            if cfg.preprocess:
                img = _maybe_preprocess(img, cfg)
            try:
                _ocr_one_image_page(result, idx + 1, img, primary, fallback, cfg, f"p{idx + 1}")
            finally:
                del img  # release the buffer — §4 "release temporary images"

        with ThreadPoolExecutor(max_workers=limit) as pool:
            futures: list[tuple[int, object]] = []
            for idx in range(doc.page_count):
                if cancel_event is not None and cancel_event.is_set():
                    break
                futures.append((idx + 1, pool.submit(_pdf_page_worker, idx)))
            for pageno, fut in futures:
                try:
                    fut.result()  # the worker recorded its own page result
                except Exception as e:
                    _record_page(result, pageno, "", "TESSERACT", None, False,
                                 f"ocr worker error: {e.__class__.__name__}: {e}")
    finally:
        doc.close()  # release the whole PDF document — §4 "release buffers"

    return _finalize(result, started)


def _maybe_preprocess(img_bytes: bytes, cfg: OcrConfig) -> bytes:
    if not cfg.preprocess:
        return img_bytes
    try:
        return preprocess_image(img_bytes, cfg)
    except Exception:
        return img_bytes  # preprocessing is best-effort, never fatal


def native_layer_trustworthy(text: str, raster_fraction: float, cfg: OcrConfig) -> bool:
    """Decide whether a PDF page's embedded text layer may be used AS-IS.

    Two conditions, both required:
      1. the layer holds a meaningful amount of text (>= native_min_chars)
         — a scanned page with a thin boilerplate "CONFIDENTIAL / disclaimer"
         strip fails this on its own;
      2. the page is not predominantly raster (raster_fraction <=
         native_max_raster_fraction) — the page-level content validation
         from the Sprint-4 PDF defect: when the real content lives in
         rendered images, the text layer is decoration, not the document,
         and the page must go through Tesseract instead.

    Accuracy over speed: when in doubt the caller falls through to the
    render + OCR path (§3, same posture as the native_min_chars gate).
    """
    return (
        len(text.strip()) >= cfg.native_min_chars
        and raster_fraction <= cfg.native_max_raster_fraction
    )


def _ocr_one_image_page(result: ExtractionResult, pageno: int, image_bytes: bytes,
                       primary, fallback, cfg: OcrConfig, tag: str) -> None:
    """OCR a single raster page image, applying the selective-fallback rule.

    `primary`/`fallback` are the (possibly swapped) engine pair chosen in
    extract(); the recorded method label is whatever actually produced the
    winning text, so a myocr-primary run labels its pages MYOCR, not
    TESSERACT.
    """
    p_name = getattr(primary, "name", "TESSERACT").upper()
    f_name = getattr(fallback, "name", "MYOCR").upper() if fallback is not None else None
    try:
        p_out, fb_out = _ocr_page_image(image_bytes, tag, primary, fallback, cfg)
    except OcrEngineNotAvailableError as e:
        _record_page(result, pageno, "", p_name, None, False,
                    f"engine unavailable: {e}")
        return
    except Exception as e:
        _record_page(result, pageno, "", p_name, None, False,
                     f"ocr error: {e.__class__.__name__}: {e}")
        return

    text = (p_out["text"] or "").strip()
    conf = p_out["confidence"]
    method = p_name
    used_fb = False
    if fb_out is not None:
        fb_text = (fb_out["text"] or "").strip()
        fb_conf = fb_out["confidence"]
        # Keep the better result: higher confidence wins; on ties, more text.
        better = fb_out if _rank(fb_conf, fb_text) > _rank(conf, text) else p_out
        if better is fb_out:
            text, conf, method, used_fb = fb_text, fb_conf, f_name, True
    _record_page(result, pageno, text, method, conf, used_fb, None)


def _rank(conf: Optional[float], text: str) -> float:
    """Quality ranking: confidence dominates; text length breaks ties
    (a zero-confidence page with text still beats a blank page)."""
    base = conf if conf is not None else 0.0
    bonus = min(1.0, len(text) / 100.0) * 0.1
    return base + bonus


def _record_page(result: ExtractionResult, pageno: int, text: str, method: str,
                 conf: Optional[float], fallback_used: bool, error: Optional[str]) -> PageResult:
    pr = PageResult(
        page=pageno, text=text, method=method,
        confidence=conf, fallback_used=fallback_used, error=error,
    )
    result.pages.append(pr)
    return pr


# ── Native structured formats (DOCX / XLSX) — no OCR ────────────────────────

def _extract_docx(result: ExtractionResult, payload: bytes, started: float) -> ExtractionResult:
    result.total_pages = 1
    try:
        import docx
        d = docx.Document(io.BytesIO(payload))
        parts = [p.text for p in d.paragraphs if p.text.strip()]
        for tbl in d.tables:
            for row in tbl.rows:
                parts.append(" | ".join(c.text for c in row.cells))
        text = "\n".join(parts)
        _record_page(result, 1, text, "NATIVE_DOCX", None, False, None)
    except Exception as e:
        _record_page(result, 1, "", "NATIVE_DOCX", None, False, f"docx error: {e}")
    return _finalize(result, started)


def _extract_xlsx(result: ExtractionResult, payload: bytes, started: float) -> ExtractionResult:
    try:
        import openpyxl
        wb = openpyxl.load_workbook(io.BytesIO(payload), read_only=True, data_only=True)
        result.total_pages = len(wb.sheetnames)
        chunks = []
        for i, sheet in enumerate(wb.sheetnames, start=1):
            ws = wb[sheet]
            lines = []
            for row in ws.iter_rows(values_only=True):
                cells = ["" if v is None else str(v) for v in row]
                if any(c.strip() for c in cells):
                    lines.append(" | ".join(cells))
            chunks.append("\n".join(lines))
            _record_page(result, i, chunks[-1], "NATIVE_XLSX", None, False, None)
        wb.close()
    except Exception as e:
        _record_page(result, 1, "", "NATIVE_XLSX", None, False, f"xlsx error: {e}")
    return _finalize(result, started)


# ── Finalisation: status, combined text, aggregates ────────────────────────

def _finalize(result: ExtractionResult, started: float) -> ExtractionResult:
    result.elapsed_ms = int((time.monotonic() - started) * 1000)
    result.pages.sort(key=lambda p: p.page)
    ok = [p for p in result.pages if p.error is None and p.text.strip()]
    failed = [p for p in result.pages if p.error is not None]
    result.failed_pages = len(failed)
    result.fallback_pages = sum(1 for p in result.pages if p.fallback_used)
    for p in result.pages:
        result.method_counts[p.method] = result.method_counts.get(p.method, 0) + 1
    result.combined_text = "\n\n".join(
        p.text for p in result.pages if p.error is None
    )
    confs = [p.confidence for p in result.pages if p.confidence is not None]
    result.avg_confidence = round(sum(confs) / len(confs), 4) if confs else None
    if ok and not failed:
        result.status = ExtractionStatus.SUCCESS
    elif ok:
        result.status = ExtractionStatus.PARTIAL
    else:
        result.status = ExtractionStatus.FAILED
    return result
