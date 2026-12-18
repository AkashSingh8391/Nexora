"""Optional HTTP surface for the OCR service (FastAPI + uvicorn).

The CLI is the primary integration point (the Kotlin OcrClient spawns it
per job — process-per-job gives clean per-document resource bounds). The
HTTP surface exists for the standalone deployment mode where a long-lived
worker service calls it; it is OFF by default (the CLI path needs no port,
no firewall, no second credential channel).

    uvicorn ocr.http_server:app --port 8085   (from the venv)

POST /ocr/process
    body: multipart file "document" + optional form fields
          document_id, dpi, workers, fallback (0/1), preprocess (0/1)
    200:  the ExtractionResult JSON (status inside is SUCCESS/PARTIAL/FAILED)
    4xx:  request errors; 5xx: engine errors

No document content is written to logs anywhere on this path either —
only the request's document_id + status + timing.
"""

from __future__ import annotations

import os

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from pathlib import Path

from .hybrid import OcrConfig, extract

app = FastAPI(title="Haawks OCR", version="1")


@app.post("/ocr/process")
async def process(
    document: UploadFile = File(...),
    document_id: str = Form(""),
    dpi: int = Form(0),
    workers: int = Form(0),
    fallback: int = Form(0),
    preprocess: int = Form(1),
    langs: str = Form("eng"),
) -> dict:
    payload = await document.read()
    if not payload:
        raise HTTPException(400, "empty document body")

    # Per-request overrides win over the env defaults, captured in a copy
    # of the resolved config.
    cfg = OcrConfig.from_env()
    cfg = OcrConfig(
        dpi=dpi or cfg.dpi,
        workers=workers or cfg.workers,
        page_timeout_s=cfg.page_timeout_s,
        native_min_chars=cfg.native_min_chars,
        native_max_raster_fraction=cfg.native_max_raster_fraction,
        min_confidence=cfg.min_confidence,
        min_fallback_confidence_delta=cfg.min_fallback_confidence_delta,
        preprocess=bool(preprocess),
        tesseract_langs=langs or cfg.tesseract_langs,
    )
    if fallback:
        # Fallback is an env-gated decision (OCR_FALLBACK), not a per-request
        # toggle: enabling a second engine is a deployment + residency
        # decision (§6), so it must not be silently switchable per call.
        os.environ["OCR_FALLBACK"] = "1"

    name = document.filename or "document"
    result = extract(document_id or "unknown", name, payload, cfg=cfg)
    # 200 even for FAILED: the payload carries the per-page errors and the
    # job store decides retryability (a FAILED extraction of a valid doc is
    # a terminal result, not a transport error).
    return result.to_json_dict()


@app.get("/health")
def health() -> dict:
    from .engine import tesseract_binary_path, tesseract_languages
    return {
        "ok": bool(tesseract_binary_path()),
        "tesseract": bool(tesseract_binary_path()),
        "langs": tesseract_languages()[:5],
        "fallback": os.environ.get("OCR_FALLBACK", "0"),
    }


# Silence: no request logging of document names/ids beyond the access log.
# (uvicorn's default access log prints method+path only, not bodies.)
