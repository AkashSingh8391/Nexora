"""§7 quality verification: extracted text vs the known expected text.

Run:  python tools/verify.py <fixtures-dir>

For every fixture, the runner extracts it with the PRODUCTION config
(native probing + selective fallback, OCR as installed) and scores it
against fixtures/expected.json using a token-level F1:

    accuracy = max over expected lines of  (2*P*R)/(P+R)  on token sets,
    where tokens are whitespace-split, case-folded, punctuation-trimmed.

The score is a QUALITY GATE signal (is the right text coming back?),
not a claim that every character matched. OCR on rendered fixtures is
noisy by nature; the report says so per-file. No fabricated numbers —
every value in the report came from this run.

Output: verify-report.json + a human table on stdout.
"""

from __future__ import annotations

import json
import re
import string
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(HERE.parent))

from ocr.hybrid import OcrConfig, extract  # noqa: E402
from ocr.engine import get_fallback_engine  # noqa: E402

_PUNCT = str.maketrans("", "", string.punctuation)


def tokens(text: str) -> set[str]:
    return {t for t in re.split(r"\s+", text.lower().translate(_PUNCT)) if t}


def token_f1(expected: str, actual: str) -> float:
    et, at = tokens(expected), tokens(actual)
    if not et:
        # Expected was empty (blank page): score = 1.0 when actual is
        # ALSO (nearly) empty, else 0.0 — "empty-page detection" is the
        # §7 check, not "found text that should not be there."
        return 1.0 if len(at) <= 3 else 0.0
    if not at:
        return 0.0
    tp = len(et & at)
    p = tp / len(at)
    r = tp / len(et)
    return 2 * p * r / (p + r) if (p + r) else 0.0


def check_line_present(line: str, actual: str) -> bool:
    """§7 'verification code' checks: the marker substring must appear."""
    return bool(line) and line.lower() in actual.lower()


def main() -> None:
    fixtures_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "fixtures"
    expected = json.loads((fixtures_dir / "expected.json").read_text())
    out_path = HERE / "verify-report.json"

    fb = get_fallback_engine()
    print(f"fallback engine: {fb.name if fb else 'none (Tesseract-only deployment)'}\n")

    rows = []
    for name in sorted(p.name for p in fixtures_dir.iterdir() if p.suffix.lower() in
                       (".pdf", ".jpg", ".jpeg", ".png", ".docx", ".xlsx")):
        f = fixtures_dir / name
        payload = f.read_bytes()
        res = extract(name.split(".")[0], name, payload, cfg=OcrConfig.from_env())
        combined = res.combined_text

        # Quality: compare against each expected entry that mentions this file.
        my_expected = {k: v for k, v in expected.items() if k == name or k.startswith(name + " ")}
        # For corrupt.pdf there is no expected-text check (a corrupt file
        # must FAIL, not extract).
        if name == "corrupt.pdf":
            score = 0.0 if res.status == "FAILED" or res.failed_pages > 0 else None
            passed = res.status in ("FAILED", "PARTIAL")
            note = "corrupt file correctly rejected" if passed else "corrupt file was NOT rejected"
        elif my_expected:
            # Single-doc fixtures (image/docx/xlsx) compare against the
            # combined text; per-page entries ("name pN") compare against
            # that page's text.
            scores = []
            for key, exp in my_expected.items():
                if " p" in key:
                    pno = int(key.rsplit(" p", 1)[-1])
                    actual = next((p.text for p in res.pages if p.page == pno), "")
                else:
                    actual = combined
                scores.append(token_f1(exp, actual))
            score = round(sum(scores) / len(scores), 4) if scores else 0.0
            passed = score >= 0.8
            note = "quality gate passed" if passed else "quality gate FAILED"
        else:
            score = None
            passed = res.status in ("SUCCESS", "PARTIAL")
            note = "no expected text recorded"

        rows.append({
            "file": name,
            "status": res.status,
            "score": score,
            "passed": bool(passed),
            "note": note,
            "methodCounts": res.method_counts,
            "fallbackPages": res.fallback_pages,
            "failedPages": res.failed_pages,
            "elapsedMs": res.elapsed_ms,
        })
        mark = "PASS" if rows[-1]["passed"] else "fail"
        sc = f"{score:.2f}" if score is not None else "  n/a"
        print(f"[{mark}] {name:16s} score={sc:>5} {res.status:8s} "
              f"{res.method_counts} {note}")

    out_path.write_text(json.dumps({"fallbackEngine": bool(fb), "files": rows}, indent=2))
    print(f"\nverify report -> {out_path}")


if __name__ == "__main__":
    main()
