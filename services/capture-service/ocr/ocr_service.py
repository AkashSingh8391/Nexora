"""OCR service surface: CLI (used by the Kotlin OcrClient) + optional HTTP.

CLI contract (one JSON document on stdout; logs go to stderr ONLY —
the extracted text itself is payload, never a log line):

    python ocr_service.py process <input-file> <output.json> [--dpi 300]
                                 [--workers 2] [--fallback]
                                 [--langs eng] [--cancel <poll-file>]

Exit codes: 0 = wrote output.json (status inside is SUCCESS/PARTIAL),
            1 = FAILED (output.json still written, with errors),
            2 = usage error / cannot read input.

Cancellation: when a --cancel path is given, the file's mtime is polled
between pages; if it changed after the process started, OCR stops after
the current page and the result is written with status PARTIAL/FAILED +
an explicit "cancelled" error entry.
"""

from __future__ import annotations

import json
import os
import sys
import time
from pathlib import Path

# Allow running both as a script (python ocr/ocr_service.py) and as a
# package (python -m ocr.ocr_service) inside the venv layout.
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from ocr.hybrid import ExtractionStatus, OcrConfig, extract  # noqa: E402


class _CancelEvent:
    """File-mtime-based cancellation flag (§4 'support cancellation')."""

    def __init__(self, path: str, start_mtime: float):
        self.path = path
        self.start_mtime = start_mtime

    def is_set(self) -> bool:
        try:
            return os.path.getmtime(self.path) > self.start_mtime
        except OSError:
            return False


def _run_cli(argv: list[str]) -> int:
    args = [a for a in argv[1:]]
    if not args:
        print("usage: ocr_service.py process <input> <output.json> [options]", file=sys.stderr)
        return 2

    cmd = args[0]
    if cmd != "process":
        print(f"unknown command: {cmd}", file=sys.stderr)
        return 2

    if len(args) < 3:
        print("usage: process <input> <output.json> [options]", file=sys.stderr)
        return 2

    input_path = Path(args[1])
    output_path = Path(args[2])
    opts = args[3:]

    def opt(name: str, default: str) -> str:
        for i, o in enumerate(opts):
            if o == name and i + 1 < len(opts):
                return opts[i + 1]
        return default

    # Environment knobs (set by the OcrClient before spawning this process
    # when it wants per-call overrides): OCR_DPI, OCR_WORKERS,
    # OCR_FALLBACK, OCR_PAGE_TIMEOUT_S, OCR_LANGS, OCR_PREPROCESS.
    if opt("--dpi", ""):
        os.environ["OCR_DPI"] = opt("--dpi", "300")
    if opt("--workers", ""):
        os.environ["OCR_WORKERS"] = opt("--workers", "2")
    if opt("--langs", ""):
        os.environ["OCR_LANGS"] = opt("--langs", "eng")
    if "--fallback" in opts:
        os.environ["OCR_FALLBACK"] = "1"
    if opt("--preprocess", "") == "0":
        os.environ["OCR_PREPROCESS"] = "0"

    cancel_file = opt("--cancel", "")
    cancel_event = None
    if cancel_file:
        cancel_event = _CancelEvent(cancel_file, time.time())

    try:
        payload = input_path.read_bytes()
    except OSError as e:
        print(f"cannot read input {input_path}: {e}", file=sys.stderr)
        return 2

    import dataclasses
    cfg = OcrConfig.from_env()
    overrides = {}
    if os.environ.get("OCR_PREPROCESS") == "0":
        overrides["preprocess"] = False
    if overrides:
        cfg = dataclasses.replace(cfg, **overrides)

    file_name = input_path.name
    document_id = opt("--document-id", input_path.stem)

    result = extract(document_id, file_name, payload, cfg=cfg, cancel_event=cancel_event)
    if cancel_event is not None and cancel_event.is_set():
        result.errors.append("cancelled: cancellation flag observed mid-run")

    # stdout stays clean (the Kotlin side parses JSON from the FILE, not
    # stdout — but keep it clean anyway; only a size/status summary prints).
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(result.to_json_dict(), ensure_ascii=True), encoding="utf-8")
    print(f"OCR {result.status}: {result.total_pages} pages, "
          f"{result.failed_pages} failed, {result.fallback_pages} fallback, "
          f"{result.elapsed_ms} ms -> {output_path}", file=sys.stderr)

    return 0 if result.status in (ExtractionStatus.SUCCESS, ExtractionStatus.PARTIAL) else 1


def main() -> int:
    return _run_cli(sys.argv)


if __name__ == "__main__":
    sys.exit(main())
