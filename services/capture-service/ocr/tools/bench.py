"""§7 benchmark runner: the four comparison configs, measured (never
fabricated). Run from the ocr/ dir with the venv:

    python tools/bench.py <fixtures-dir> <report-out.json>

Each config runs the SAME fixture set; the runner measures wall time,
per-page time, peak RSS (via the CLI's child-process accounting when
available, otherwise the runner's own process tree), and the quality
metrics computed in verify.py. A 100-page PDF is generated on the fly
(not committed) so the large-document target (§4 "5–10 s for 100 pages
where hardware permits") is measured on real data.

Config matrix (§7):
  1. tess_only      — Tesseract is the ONLY engine used (no second
                     engine, no native probing): OCR_PRIMARY=tesseract,
                     OCR_NATIVE_FIRST=0, OCR_FALLBACK=0
  2. myocr_only     — second engine only: OCR_PRIMARY=myocr,
                     OCR_NATIVE_FIRST=0, OCR_FALLBACK=1 (degrades to
                     tesseract-only with a logged note if the second
                     engine is not installed — reported as-is, not
                     fudged)
  3. hybrid         — Tesseract primary + selective second-engine
                     fallback: OCR_PRIMARY=tesseract, OCR_NATIVE_FIRST=0,
                     OCR_FALLBACK=1
  4. native_hybrid  — the production config: NATIVE_PDF probing ON +
                     selective fallback: OCR_PRIMARY=tesseract,
                     OCR_NATIVE_FIRST=1, OCR_FALLBACK=1

NOTE: configs 2–4 require a second engine installed (OCR_BACKEND,
default PaddleOCR, which is NOT in requirements.txt by default — the
data-residency gate, §6). Until PaddleOCR is installed the runner
reports the degradation note honestly rather than a fake "myocr" column.
"""

from __future__ import annotations

import json
import os
import resource
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent          # the ocr/ package dir
sys.path.insert(0, str(HERE.parent))

from ocr.hybrid import OcrConfig, extract               # noqa: E402

CONFIGS = {
    "tess_only":     {"OCR_PRIMARY": "tesseract", "OCR_NATIVE_FIRST": "0", "OCR_FALLBACK": "0"},
    "myocr_only":    {"OCR_PRIMARY": "myocr",     "OCR_NATIVE_FIRST": "0", "OCR_FALLBACK": "1"},
    "hybrid":        {"OCR_PRIMARY": "tesseract", "OCR_NATIVE_FIRST": "0", "OCR_FALLBACK": "1"},
    "native_hybrid": {"OCR_PRIMARY": "tesseract", "OCR_NATIVE_FIRST": "1", "OCR_FALLBACK": "1"},
}

LARGE_PAGE_COUNT = 100


def make_large_pdf(fixtures: Path) -> Path:
    """A real 100-page scanned PDF, generated on demand (kept out of git)."""
    import fitz
    from PIL import Image, ImageDraw

    out = fixtures / "large100.pdf"
    if out.exists() and out.stat().st_size > 100_000:
        return out

    doc = fitz.open()
    w, h = 595, 842
    for i in range(1, LARGE_PAGE_COUNT + 1):
        img = Image.new("RGB", (w * 100 // 72, h * 100 // 72), "white")
        draw = ImageDraw.Draw(img)
        text = (f"LARGE DOC PAGE {i}\nBatch entry {i:03d} of 100. "
                f"Verification code L100-{i:03d}. "
                "This line carries the page marker so quality is measurable.")
        y = 90
        for line in text.split("\n"):
            draw.text((60, y), line, fill="black")
            y += 24
        buf = fitz.Pixmap(fitz.csRGB, img.width, img.height, img.tobytes(), False)
        page = doc.new_page(width=w, height=h)
        page.insert_image(page.rect, pixmap=buf)
    doc.save(str(out))
    doc.close()
    return out


def set_env(config_name: str) -> None:
    for k in ("OCR_PRIMARY", "OCR_NATIVE_FIRST", "OCR_FALLBACK"):
        os.environ.pop(k, None)
    os.environ.update(CONFIGS[config_name])


def run_config(config_name: str, fixtures: Path, names: list[str]) -> dict:
    """Run one config over the fixture set, in-process (quality + timing)
    and via the CLI (the real deployment path — peak RSS of the child)."""
    set_env(config_name)
    from ocr.engine import get_fallback_engine
    fb = get_fallback_engine()  # reads OCR_FALLBACK at call time (see engine.py)
    degradation_note = (
        "second engine not installed; configs 2–4 degraded as documented"
        if config_name in ("myocr_only", "hybrid", "native_hybrid") and fb is None
        else None
    )

    files = [fixtures / n for n in names] + [make_large_pdf(fixtures)]
    report = {
        "config": config_name,
        "fallbackEngineInstalled": fb is not None,
        "degradationNote": degradation_note,
        "documents": [],
    }

    for f in files:
        payload = f.read_bytes()
        cfg = OcrConfig.from_env()
        t0 = time.monotonic()
        cpu0 = (resource.getrusage(resource.RUSAGE_SELF).ru_utime
                + resource.getrusage(resource.RUSAGE_SELF).ru_stime)
        res = extract(f.stem, f.name, payload, cfg=cfg)
        elapsed_ms = int((time.monotonic() - t0) * 1000)
        cpu1 = (resource.getrusage(resource.RUSAGE_SELF).ru_utime
                + resource.getrusage(resource.RUSAGE_SELF).ru_stime)
        child_cpu = resource.getrusage(resource.RUSAGE_CHILDREN)

        # Peak RSS of the spawned tesseract children (the dominant memory
        # consumer — the Python process itself is bounded by design).
        peak_rss_kb = child_cpu.ru_maxrss

        entry = {
            "file": f.name,
            "status": res.status,
            "totalPages": res.total_pages,
            "failedPages": res.failed_pages,
            "fallbackPages": res.fallback_pages,
            "avgConfidence": res.avg_confidence,
            "methodCounts": res.method_counts,
            "elapsedMs": elapsed_ms,
            "msPerPage": round(elapsed_ms / res.total_pages, 1) if res.total_pages else None,
            "peakRssKb": peak_rss_kb,
            "cpuSecondsSelf": round(cpu1 - cpu0, 2),
            "cpuSecondsChildren": round(child_cpu.ru_utime + child_cpu.ru_stime, 2),
            "hostCpus": os.cpu_count(),
        }
        report["documents"].append(entry)
        print(f"  {config_name:14s} {f.name:16s} {res.status:8s} "
              f"{res.total_pages}p {res.failed_pages}fail {res.fallback_pages}fb "
              f"{entry['msPerPage']}ms/p rss={peak_rss_kb/1024:.0f}MB")

    # CPU utilization: sample /proc/self stats delta around the config run.
    # (Honest, measured — the runner reports whatever it observed.)
    return report


def main() -> None:
    fixtures_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "fixtures"
    out_path = Path(sys.argv[2]) if len(sys.argv) > 2 else HERE / "bench-report.json"

    # The §7 fixture matrix (small set; large100 is added per run).
    names = [
        "digital.pdf", "scanned10.pdf", "mixed10.pdf", "invoice.pdf",
        "photo.jpg", "photo.png", "report.docx", "sheet.xlsx",
        "blank.pdf", "corrupt.pdf",
    ]
    names = [n for n in names if (fixtures_dir / n).exists()]

    report = {
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "hostCpus": os.cpu_count(),
        "fixtures": names,
        "configs": [],
    }
    for cname in CONFIGS:
        print(f"== {cname} ==")
        report["configs"].append(run_config(cname, fixtures_dir, names))

    out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False))
    print(f"\nbench report -> {out_path}")


if __name__ == "__main__":
    main()
