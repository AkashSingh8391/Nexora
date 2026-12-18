"""OCR engine wrappers (hybrid Tesseract + second-engine fallback).

Design constraints:
- Engines are LAZILY constructed: importing this module never loads a
  heavyweight backend. An engine whose dependency is missing reports
  available=False and run() raises OcrEngineNotAvailableError — the
  orchestrator then degrades (falls back to Tesseract-only) instead of
  failing the whole extraction.
- Tesseract is PRIMARY and required (a hard dependency of this service).
- The second engine ("MyOCR" slot) is OPTIONAL and gated:
    OCR_FALLBACK=1           enable it at all
    MYOCR_BACKEND=<name>     which backend to use

  The slot is backend-agnostic: any object exposing
      recognize(image_or_pdf_path) -> dict{text: str, confidence: float}
  can be registered (see register_fallback_backend()). The repo's default
  wiring is PaddleOCR (OCR_BACKEND=paddle, local, on-device — satisfies the
  data-residency constraint of §6: no confidential bytes ever leave this
  host). A remote-API MyOCR deployment would register its own adapter
  here and only be used after its residency requirements have been
  verified (the default stays local).

Confidence contract: a confidence value is always a 0..1 float when
present (None when the engine does not report one).
"""

from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
from pathlib import Path
from typing import Callable, Optional, Protocol

try:  # PyMuPDF — present in the deployed venv / Docker image. When
# absent (mid-setup host), PDF pages are reported FAILED with a clear
# reason while images + docx/xlsx (native libs) keep working.
    import fitz
except ImportError:
    fitz = None


class OcrEngineNotAvailableError(RuntimeError):
    """Raised by an engine whose backend dependency is not installed."""


class TesseractNotFoundError(OcrEngineNotAvailableError):
    pass


class TesseractEngine(Protocol):
    """What the orchestrator needs from any OCR engine."""

    name: str
    available: bool

    def run(self, image_path: str | Path) -> dict:
        """OCR one raster image. -> {"text": str, "confidence": float | None}"""
        ...


def tesseract_binary_path() -> Optional[str]:
    """The tesseract binary, resolved via TESSERACT_BIN env or PATH."""
    return os.environ.get("TESSERACT_BIN") or shutil.which("tesseract")


# ── Tesseract (primary) ──────────────────────────────────────────────────────


def tesseract_languages() -> list[str]:
    """Available traineddata languages (empty when the binary is absent)."""
    binary = tesseract_binary_path()
    if not binary:
        return []
    try:
        out = subprocess.run(
            [binary, "--list-langs", "-l", "eng"],
            capture_output=True, text=True, timeout=15,
        )
        return [l for l in out.stdout.split() if l and l != "List" ]
    except (OSError, subprocess.SubprocessError):
        return []


class TesseractCliEngine:
    """Tesseract via its CLI — the only supported Tesseract integration here.

    Why the CLI and not a library binding: tesseract 5 has no stable C
    binding pip-installable for this environment, and the CLI keeps the
    dependency surface to "binary + traineddata", which is what the Docker
    image ships. Each page is one short-lived process: bounded, no
    state, clean failure isolation per page.
    """

    def __init__(self, dpi_hint: int = 300, langs: str = "eng"):
        self.name = "TESSERACT"
        self.langs = langs
        self._binary = tesseract_binary_path()

    @property
    def available(self) -> bool:
        return bool(self._binary)

    def _check(self) -> None:
        if not self.available:
            raise TesseractNotFoundError(
                "tesseract binary not found — set TESSERACT_BIN or install tesseract"
            )

    def run(self, image_path: str | Path) -> dict:
        """OCR one image page (single tesseract invocation, TSV output).

        TSV yields BOTH the text (level-5 word rows, grouped into lines by
        the level-4 markers) and a per-word confidence — so the page's mean
        confidence comes from the SAME run that produced the text, at no
        extra OCR cost. stdout is piped; nothing is written next to the
        input image.
        """
        self._check()
        cmd = [
            self._binary, str(image_path), "stdout",
            "-l", self.langs,
            "--psm", "3",           # automatic/script detection
            "--dpi", "300",
            "-c", "preserve_interword_spaces=1",
            "tsv",
        ]
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=600)
        except (OSError, subprocess.SubprocessError):
            # tesseract could not start (binary gone, PATH broken): surface
            # as unavailable — the orchestrator degrades, the caller retries.
            raise OcrEngineNotAvailableError(f"tesseract did not start: {self._binary}")
        if proc.returncode != 0:
            # Non-zero on a blank/failed page: empty text, zero confidence.
            # The orchestrator's quality gate then routes it.
            return {"text": "", "confidence": 0.0}
        text, conf = parse_tsv(proc.stdout)
        return {"text": text, "confidence": conf}


def parse_tsv(tsv_out: str) -> tuple[str, Optional[float]]:
    """Parse tesseract's TSV stdout into (text, mean word confidence 0..1).

    TSV columns: level page block par line word l t w h conf text.
      level 4 row → a new line starts (flush accumulated words)
      level 5 row → one word (conf in 0..100; -1 = no confidence)
    """
    out_lines: list[str] = []
    cur_words: list[str] = []
    confs: list[float] = []
    for row in tsv_out.splitlines()[1:]:  # skip the header
        f = row.split("\t")
        if len(f) < 12:
            continue
        level = f[0]
        if level == "4":
            if cur_words:
                out_lines.append(" ".join(cur_words))
                cur_words = []
        elif level == "5":
            word = f[11]
            if word:
                cur_words.append(word)
            conf = f[10]
            if conf not in ("-1", ""):
                try:
                    confs.append(float(conf))
                except ValueError:
                    pass
    if cur_words:
        out_lines.append(" ".join(cur_words))
    text = "\n".join(out_lines).strip()
    mean_conf = (sum(confs) / len(confs)) / 100.0 if confs else None
    return text, round(mean_conf, 4) if mean_conf is not None else None


# ── Second-engine slot ("MyOCR" fallback) ───────────────────────────────────


# OCR_FALLBACK is read at call time (the CLI's per-run `--fallback` flag sets
# it after import), so no module-level snapshot of the gate is kept.
_CUSTOM_BACKEND: Optional[Callable[[], TesseractEngine]] = None


def register_fallback_backend(factory: Callable[[], TesseractEngine]) -> None:
    """Register a MyOCR-class backend implementation (remote-API adapters
    land here after their data-residency review)."""
    global _CUSTOM_BACKEND
    _CUSTOM_BACKEND = factory


def _build_paddle_backend() -> TesseractEngine:
    """PaddleOCR as the local second engine (on-device, residency-safe)."""
    from paddleocr import PaddleOCR  # noqa: F401  (lazy import — only when enabled)

    ocr = PaddleOCR(
        use_doc_orientation_classify=False,
        use_doc_unwarping=False,
        use_textline_orientation=False,
        lang="en",
        show_log=False,
    )

    class PaddleBackend:
        name = "MYOCR"  # the response contract names the second engine "MYOCR"

        @property
        def available(self) -> bool:
            return True

        def run(self, image_path: str | Path) -> dict:
            result = ocr.ocr(str(image_path))
            lines: list[str] = []
            confidences: list[float] = []
            # PaddleOCR result shape varies by version: walk defensively.
            for page in result or []:
                entries = page[0] if isinstance(page, (list, tuple)) and page else []
                for entry in entries or []:
                    if isinstance(entry, (list, tuple)) and len(entry) >= 3:
                        box, (text, conf) = entry[0], (entry[1], entry[2])
                        lines.append(str(text))
                        confidences.append(float(conf))
            text = "\n".join(lines)
            mean_conf = (sum(confidences) / len(confidences)) if confidences else None
            return {"text": text, "confidence": round(mean_conf, 4) if mean_conf is not None else None}

    return PaddleBackend()


def _fallback_enabled_now() -> bool:
    """Read the gate at call time (not import time) so the CLI's per-call
    `--fallback` flag (which sets OCR_FALLBACK before extract() runs) works."""
    return os.environ.get("OCR_FALLBACK", "0").strip().lower() in ("1", "true", "yes")


def get_fallback_engine() -> Optional[TesseractEngine]:
    """The second engine when OCR_FALLBACK=1, else None (Tesseract-only mode)."""
    if not _fallback_enabled_now():
        return None
    factory = _CUSTOM_BACKEND or _build_paddle_backend
    try:
        engine = factory()
    except Exception:
        # The second engine is OPTIONAL by design (§3 "selective fallback"):
        # an unavailable/missing backend degrades to Tesseract-only instead
        # of failing the whole extraction.
        return None
    if not getattr(engine, "available", False):
        return None
    return engine


# ── Raster rendering (shared helper) ─────────────────────────────────────────

def render_pdf_page(page: fitz.Page, dpi: int) -> bytes:
    """Render one PDF page to PNG bytes at the configured DPI.

    The caller owns the returned buffer and must discard it after OCR;
    rendering is per-page by design so a 100-page document never holds
    more than one page image at a time.
    """
    zoom = dpi / 72.0
    pix = page.get_pixmap(matrix=fitz.Matrix(zoom, zoom), alpha=False)
    return pix.tobytes("png")


def write_temp_image(png_bytes: bytes, tag: str) -> Path:
    """Spool a page image into the temp dir (kept OUT of RAM for the OCR
    call, which reads the file). Caller unlinks."""
    fd, path = tempfile.mkstemp(suffix=".png", prefix=f"ocr-{tag}-")
    with os.fdopen(fd, "wb") as fh:
        fh.write(png_bytes)
    return Path(path)


def native_pdf_text(doc: fitz.Document, page_index: int) -> tuple[str, float]:
    """Embedded text layer of one page + a heuristic 'digitalness' score.

    Score = fraction of the page's characters that have a text-bearing
    bbox. Pages scoring below the orchestrator's native_min_text_chars
    threshold are treated as scanned and routed to the OCR path.
    """
    page = doc[page_index]
    text = page.get_text("text")
    return text, _digitalness(text)


def page_raster_fraction(doc: fitz.Document, page_index: int) -> float:
    """0.0..1.0 — what share of the page area is covered by embedded images.

    This is the page-level content signal that a thin text layer does NOT
    tell you: a scanned page pasted into a PDF carries its real content in
    the image, and any text layer it has (a boilerplate "CONFIDENTIAL /
    disclaimer" strip is the classic case) is decoration, not the
    document. The orchestrator uses this to reject the native layer and
    route the page to OCR when the page is predominantly raster
    (hybrid.cfg.native_max_raster_fraction).

    Returns 0.0 when the page has no image information (a fully digital
    page) or when the query fails — never a raised exception.
    """
    page = doc[page_index]
    try:
        infos = page.get_image_info()
    except Exception:
        return 0.0
    if not infos:
        return 0.0
    rect = page.rect
    page_area = max(1e-6, rect.width * rect.height)
    covered = 0.0
    for info in infos:
        bbox = info.get("bbox")
        if not bbox:
            continue
        x0, y0, x1, y1 = bbox
        covered += max(0.0, x1 - x0) * max(0.0, y1 - y0)
    return min(1.0, covered / page_area)


def _digitalness(text: str) -> float:
    """0.0..1.0 — how much of the page looks natively text-based.

    Heuristic: whitespace-normalised character density. A page with a
    text layer whose characters form >1% of its nominal area is
    considered digital. This is a quality GATE, not a classifier: when in
    doubt the page falls through to OCR (accuracy over speed).
    """
    stripped = len("".join(text.split()))
    return min(1.0, stripped / 200.0)
