"""Unit tests for the hybrid OCR orchestrator (pytest).

The engine-level tests use MOCKED engines, so they run without tesseract
or PyMuPDF installed — pure-python. One opt-in smoke test exercises the
real tesseract binary + a real fixture when the user-space build is
present on the host.

Run:  python -m pytest test_ocr.py -q
"""

import sys
import time
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from ocr.engine import parse_tsv
from ocr.hybrid import (
    ExtractionStatus,
    OcrConfig,
    _finalize,
    _ocr_page_image,
    _rank,
    _record_page,
    detect_file_type,
    extract,
)
from ocr.engine import page_raster_fraction

TESS_WRAPPER = Path("/home/akash/HaawksCloud/haawks-decloud/.tools/tesseract/tesseract")


# ── File-type detection (magic bytes first, extension fallback) ────────────

def test_detects_pdf_from_magic_bytes():
    assert detect_file_type("anything.txt", b"%PDF-1.7 x") == "pdf"


def test_detects_docx_and_xlsx_zip_containers():
    docx = b"PK\x03\x04" + b"\x00" * 4
    assert detect_file_type("memo.docx", docx) == "docx"
    assert detect_file_type("ledger.xlsx", docx) == "xlsx"


def test_a_bare_zip_is_out_of_scope():
    assert detect_file_type("archive.zip", b"PK\x03\x04" + b"\x00" * 4) == "unknown"


def test_detects_common_raster_formats():
    assert detect_file_type("a.jpg", b"\xff\xd8\xff\xe0" + b"\x00" * 4) == "image"
    assert detect_file_type("a.png", b"\x89PNG\r\n\x1a\n" + b"\x00" * 4) == "image"
    assert detect_file_type("a.gif", b"GIF89a" + b"\x00" * 4) == "image"
    # Extension fallback when the bytes are unrecognised.
    assert detect_file_type("a.jpg", b"\x00" * 8) == "image"


def test_unknown_extension_is_unknown():
    assert detect_file_type("mystery.bin", b"\x01\x02\x03\x04") == "unknown"


# ── TSV confidence parsing (the real tesseract output contract) ────────────

def test_parse_tsv_text_and_confidence():
    tsv = (
        "level\tpage_num\tblock\tpar\tline\tword\tl\tt\tw\th\tconf\ttext\n"
        "1\t1\t0\t0\t0\t0\t0\t0\t0\t0\t-1\t\n"
        "4\t1\t1\t0\t0\t0\t0\t0\t0\t0\t-1\t\n"
        "5\t1\t1\t0\t0\t1\t0\t0\t0\t0\t97.5\tHELLO\n"
        "5\t1\t1\t0\t0\t2\t0\t0\t0\t0\t42.5\tWORLD\n"
        "4\t1\t1\t0\t1\t0\t0\t0\t0\t0\t-1\t\n"
        "5\t1\t1\t0\t1\t1\t0\t0\t0\t0\t90.0\tSECOND"
    )
    text, conf = parse_tsv(tsv)
    assert text == "HELLO WORLD\nSECOND"
    assert conf == pytest.approx(sum((97.5, 42.5, 90.0)) / 3 / 100, abs=0.001)


def test_parse_tsv_blank_page_has_no_confidence():
    tsv = "level\tconf\ttext\n1\t-1\t"
    text, conf = parse_tsv(tsv)
    assert text == ""
    assert conf is None


# ── Selective fallback (mocked engine pair; no external deps) ──────────────


class _Primary:
    name = "TESSERACT"
    available = True

    def __init__(self, text="HELLO", conf=0.95):
        self._text, self._conf = text, conf
        self.calls = 0

    def run(self, image_path):
        self.calls += 1
        return {"text": self._text, "confidence": self._conf}


class _Fallback:
    name = "MYOCR"
    available = True

    def __init__(self, text="BETTER TEXT 123456", conf=0.99):
        self._text, self._conf = text, conf
        self.calls = 0

    def run(self, image_path):
        self.calls += 1
        return {"text": self._text, "confidence": self._conf}


def _cfg(min_confidence: float = 0.4) -> OcrConfig:
    # workers=1, preprocess off: a single deterministic engine-pair pass.
    return OcrConfig(dpi=72, workers=1, preprocess=False, min_confidence=min_confidence)


def test_a_healthy_primary_result_never_runs_the_fallback():
    """§3 'do not run both engines on every page': a high-confidence primary
    with a non-trivial result (≥ the empty-page threshold) must leave the
    fallback engine untouched."""
    primary, fb = _Primary(text="HELLO WORLD", conf=0.95), _Fallback()
    out, fb_out = _ocr_page_image(b"fakepng", "t", primary, fb, _cfg())
    assert fb_out is None, "a healthy primary result never invokes the fallback"
    assert fb.calls == 0
    assert out["text"].strip() == "HELLO WORLD"


def test_a_poor_primary_result_triggers_the_fallback():
    primary, fb = _Primary(text="no", conf=0.1), _Fallback()  # short + low conf
    out, fb_out = _ocr_page_image(b"fakepng", "t", primary, fb, _cfg())
    assert fb_out is not None, "a poor primary result must trigger the fallback"
    assert fb.calls == 1
    assert fb_out["text"].strip() == "BETTER TEXT 123456"


def test_no_fallback_engine_means_tesseract_only():
    primary = _Primary(conf=0.1)  # default text "HELLO"; low conf, no fallback
    out, fb_out = _ocr_page_image(b"fakepng", "t", primary, None, _cfg())
    assert fb_out is None
    assert out["text"].strip() == "HELLO"


# ── Result finalisation: status, combined text, aggregates ─────────────────


def test_partial_when_some_pages_fail():
    from ocr.hybrid import ExtractionResult

    res = ExtractionResult(
        document_id="d", file_name="x.pdf", file_type="pdf",
        status=ExtractionStatus.FAILED, total_pages=2,
    )
    _record_page(res, 1, "text one", "NATIVE_PDF", 1.0, False, None)
    _record_page(res, 2, "", "TESSERACT", None, False, "ocr error: boom")
    finalized = _finalize(res, time.monotonic())
    assert finalized.status == ExtractionStatus.PARTIAL
    assert finalized.failed_pages == 1
    assert finalized.combined_text == "text one"  # the failed page contributes nothing
    assert finalized.method_counts.get("TESSERACT") == 1


def test_success_when_all_pages_produce_text():
    from ocr.hybrid import ExtractionResult

    res = ExtractionResult(
        document_id="d", file_name="y.pdf", file_type="pdf",
        status=ExtractionStatus.FAILED, total_pages=2,
    )
    _record_page(res, 1, "alpha", "NATIVE_PDF", 1.0, False, None)
    _record_page(res, 2, "beta", "TESSERACT", 0.8, False, None)
    finalized = _finalize(res, time.monotonic())
    assert finalized.status == ExtractionStatus.SUCCESS
    assert finalized.failed_pages == 0
    assert "alpha" in finalized.combined_text and "beta" in finalized.combined_text


def test_rank_prefers_confidence_then_text_length():
    assert _rank(0.9, "short") > _rank(0.5, "a much longer text with many words")
    assert _rank(0.5, "abcdefgh") > _rank(0.5, "ab")  # tie → more text wins
    assert _rank(None, "x") == 0.1 * min(1.0, len("x") / 100.0) + 0.0  # no confidence floor


# ── End-to-end with an unsupported type: clean FAILED, no crash ────────────

def test_unsupported_type_fails_cleanly():
    res = extract("d", "junk.xyz", b"\x01\x02\x03\x04", cfg=_cfg())
    assert res.status == ExtractionStatus.FAILED
    assert res.total_pages == 0
    assert any("unsupported file type" in e for e in res.errors)


# ── PDF page-level content gate (the "disclaimer" regression) ─────────────
# A page whose real content lives in a rendered image + a thin boilerplate
# text layer ("CONFIDENTIAL / disclaimer …") must NOT be trusted via the
# native probe: the raster fraction decides, the page goes through Tesseract.
# These use the pure helper `native_layer_trustworthy` so no PDF fixture or
# tesseract is needed (the gate is asserted, not the OCR run).


def test_disclaimer_length_layer_on_raster_heavy_page_is_rejected():
    """Sprint-4 defect: a disclaimer-length native layer (>= native_min_chars)
    over a raster-dominated page must be REJECTED so the page is OCR'd —
    not trusted, which would return only the disclaimer strip."""
    from ocr.hybrid import native_layer_trustworthy
    cfg = _cfg()
    disclaimer = "CONFIDENTIAL - FOR INTERNAL USE ONLY. Disclaimer strip."
    assert len(disclaimer) >= cfg.native_min_chars  # the layer alone looks fine
    # 90% of the page area is raster content → reject the native layer.
    assert native_layer_trustworthy(disclaimer, 0.9, cfg) is False


def test_purely_digital_page_with_healthy_layer_is_trusted():
    """A page with a meaningful native layer and NO raster content stays on the
    NATIVE_PDF path (the gate must not force OCR on genuinely digital PDFs —
    that would regress the §4 native-first perf contract)."""
    from ocr.hybrid import native_layer_trustworthy
    cfg = _cfg()
    native_text = "SECTION 1 AGREEMENT. This page is digital."
    assert native_layer_trustworthy(native_text, 0.0, cfg) is True


def test_thin_layer_on_digital_page_still_ocrs():
    """A digital (no-raster) page whose native layer is BELOW native_min_chars
    still routes to OCR (the pre-existing native_min_chars rule — the new
    raster gate must not have removed it)."""
    from ocr.hybrid import native_layer_trustworthy
    cfg = _cfg()
    short_text = "hi"  # < native_min_chars (20)
    assert native_layer_trustworthy(short_text, 0.0, cfg) is False


def test_light_raster_page_with_rich_layer_stays_native():
    """A page that is < native_max_raster_fraction raster but has a rich
    native layer is still trusted (e.g. a digital page with a small logo)."""
    from ocr.hybrid import native_layer_trustworthy
    cfg = _cfg()
    rich = "A very substantial block of real document text that is long."
    # cfg.native_max_raster_fraction default is 0.5 → a 20% raster page is fine.
    assert native_layer_trustworthy(rich, 0.2, cfg) is True
    # But the same rich layer over an 80% raster page is rejected.
    assert native_layer_trustworthy(rich, 0.8, cfg) is False


def test_page_raster_fraction_reports_coverage():
    """The engine helper returns the raster-covered fraction of a page area,
    capped at 1.0, and 0.0 when there are no images — using the real
    `page_raster_fraction` over a minimal fake doc."""
    import ocr.hybrid as H

    class _FakePage:
        def __init__(self, fracs, rect_w=100.0, rect_h=100.0):
            self._fracs = fracs
            self.rect = _Rect(rect_w, rect_h)

        def get_image_info(self):
            out = []
            for f in self._fracs:
                if f > 0:
                    side = f ** 0.5 * 100.0
                    out.append({"bbox": (0.0, 0.0, side, side)})
            return out

    class _Rect:
        def __init__(self, w, h):
            self.width, self.height = w, h

    class _FakeDoc:
        def __init__(self, fracs):
            self._p = _FakePage(fracs)
        def __getitem__(self, i):
            return self._p

    doc = _FakeDoc([0.25])
    assert page_raster_fraction(doc, 0) == pytest.approx(0.25)
    empty = _FakeDoc([0.0])
    assert page_raster_fraction(empty, 0) == 0.0


# ── Opt-in real-tesseract smoke test (skipped when the build is absent) ─────

@pytest.mark.skipif(not TESS_WRAPPER.exists(), reason="user-space tesseract build not present")
def test_real_tesseract_smoke():
    """End-to-end against the real binary: the §5 contract — text + a
    confidence in [0,1] come back for a known fixture."""
    import os

    from ocr.engine import TesseractCliEngine

    os.environ["TESSERACT_BIN"] = str(TESS_WRAPPER)
    eng = TesseractCliEngine()
    assert eng.available, "the user-space tesseract wrapper must be resolvable"
    png = Path(__file__).resolve().parent / "fixtures" / "photo.png"
    if not png.exists():
        pytest.skip("fixture photo.png not generated (run tools/make_fixtures.py)")
    out = eng.run(png)
    assert "quick brown fox" in out["text"].lower()
    assert out["confidence"] is None or 0.0 <= out["confidence"] <= 1.0


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-q"]))
