"""Print a real §5 structured-output example for the deliverable report.

Run:  python tools/show_example.py [fixture-path]
"""
import json
import os
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(HERE.parent))

from ocr.hybrid import OcrConfig, extract


def main() -> None:
    fixture = Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "fixtures" / "mixed10.pdf"
    res = extract("demo-doc-1", fixture.name, fixture.read_bytes(), cfg=OcrConfig.from_env())
    out = res.to_json_dict()

    pages = out.get("pages") or []
    if len(pages) > 2:
        out["pages"] = pages[:1] + [f"… ({len(pages)-2} more pages elided) …"] + pages[-1:]
    ct = out.get("combinedText") or ""
    out["combinedText"] = ct[:300] + ("…" if len(ct) > 300 else "")

    print(json.dumps(out, indent=2))


if __name__ == "__main__":
    main()
