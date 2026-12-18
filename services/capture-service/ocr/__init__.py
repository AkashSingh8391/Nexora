"""Haawks Decloud hybrid OCR service (capture-service, Sprint 4).

Public entry points:
    ocr.hybrid.extract(...)   — the orchestrator (used by the CLI + tests)
    ocr.ocr_service.main()   — CLI (python ocr/ocr_service.py process in out.json)
    ocr.http_server.app      — optional HTTP surface (uvicorn ocr.http_server:app)

Security note (§6): nothing in this package logs extracted document
content; only metadata (status, counts, timings, error classes).
"""
