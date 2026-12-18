"""§7 targeted measurement: the 100-page document (large100.pdf),
production-equivalent config (native-first + Tesseract primary; the
Paddle 'MyOCR' slot is not installed), at 300 DPI (default) and 100 DPI.

Captures: wall time, per-page time, peak RSS of the tesseract children,
and a quality spot-check (are the L100-NNN verification codes in the
output?). Writes ocr/bench-100-report.json (gitignored; regenerate with
this script, never hand-edit the report).

Run (venv with PyMuPDF + Pillow + Tesseract on PATH or TESSERACT_BIN set —
the engine resolves the binary via TESSERACT_BIN or PATH, NOT OCR_TESSERACT):
    TESSERACT_BIN=$HOME/.tools/tesseract/run-tesseract \\
        ~/.tools/ocr-venv/bin/python ocr/tools/bench100.py
NOTE: wall times are load-sensitive; record host load alongside the JSON
when comparing across runs.
"""
import json, os, sys, time
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
HERE = TOOLS_DIR.parent  # services/capture-service, so ocr.* imports resolve


def main() -> None:
    import resource  # used only inside main: keep module import side-effect-free

    sys.path.insert(0, str(HERE))
    sys.path.insert(0, str(TOOLS_DIR))
    os.environ["OCR_FALLBACK"] = "0"      # Paddle not installed (residency gate)
    os.environ["OCR_NATIVE_FIRST"] = "1"  # production native-hybrid probing
    os.environ["OCR_WORKERS"] = "2"

    from ocr.hybrid import OcrConfig, extract
    from bench import make_large_pdf

    fix = make_large_pdf(HERE / "fixtures")  # no-op if the 100-page fixture exists
    payload = fix.read_bytes()
    report = {"hostCpus": os.cpu_count(), "file": fix.name, "fileBytes": len(payload), "runs": []}

    for dpi in (300, 100):
        os.environ["OCR_DPI"] = str(dpi)
        cfg = OcrConfig.from_env()
        r0 = resource.getrusage(resource.RUSAGE_CHILDREN)
        t0 = time.monotonic()
        res = extract("large100", fix.name, payload, cfg=cfg)
        elapsed_ms = int((time.monotonic() - t0) * 1000)
        r1 = resource.getrusage(resource.RUSAGE_CHILDREN)
        # quality spot-check: per-page marker L100-NNN present?
        markers = [f"L100-{i:03d}" for i in (1, 25, 50, 75, 100)]
        found = sum(1 for m in markers if m in res.combined_text)
        report["runs"].append({
            "dpi": dpi, "status": res.status, "totalPages": res.total_pages,
            "failedPages": res.failed_pages,
            "methodCounts": res.method_counts,
            "avgConfidence": res.avg_confidence,
            "elapsedMs": elapsed_ms,
            "seconds": round(elapsed_ms / 1000, 1),
            "msPerPage": round(elapsed_ms / res.total_pages, 1) if res.total_pages else None,
            "peakRssKb": r1.ru_maxrss,
            "peakRssMb": round(r1.ru_maxrss / 1024),
            "markerCheck": f"{found}/5 of {markers}",
            "cpuSecondsChildren": round(r1.ru_utime + r1.ru_stime - (r0.ru_utime + r0.ru_stime), 1),
        })
        print(f"dpi={dpi}: {res.status} {res.total_pages}p failed={res.failed_pages} "
              f"{elapsed_ms/1000:.1f}s ({report['runs'][-1]['msPerPage']}ms/page) "
              f"peakRSS={report['runs'][-1]['peakRssMb']}MB conf={res.avg_confidence} markers={found}/5",
              flush=True)

    out = HERE.joinpath("bench-100-report.json")
    out.write_text(json.dumps(report, indent=2))
    print("->", out)


if __name__ == "__main__":
    main()
