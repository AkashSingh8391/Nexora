# syntax=docker/dockerfile:1
# =============================================================================
# Haawks Decloud — hybrid OCR sidecar (Sprint 4).
#
# A lean image that runs the Python OCR CLI against locally-provided document
# files. The capture-service (Kotlin) fetches the document from Wasabi, then
# invokes this per job:
#
#   docker build -t haawks-ocr services/capture-service/ocr
#   docker run --rm --network none -v "$doc:/in/doc.pdf" -v ocrout:/out \
#       haawks-ocr /in/doc.pdf /out/result.json --dpi 300
#
# Build context = the `ocr/` directory, so the Python PACKAGE layout
# (ocr/__init__.py, hybrid.py, engine.py, ocr_service.py) is preserved and
# the entrypoint runs it as `python -m ocr.ocr_service`.
#
# Data-residency (§6): the document enters ONLY as a mounted file and leaves
# ONLY as the mounted JSON result. `--network none` in the recommended wiring
# means no confidential bytes can reach an external OCR API. The second
# ("MyOCR") engine defaults to the LOCAL PaddleOCR backend (on-device); a
# remote-API MyOCR deployment must pass the residency review before its
# adapter is installed (PaddleOCR is the only optional engine in
# requirements.txt).
#
# Toolchain pin (Solution Architecture v2.5):
#   - Python 3.14.10, the mature 3.14 line ("Processing workers"). We pin the
#     -trixie (Debian 13) variant explicitly so the OCR toolchain apt
#     candidates below are deterministic rather than tracking whatever the
#     floating default resolves to.
#   - Tesseract 5.x is pinned via the distro package at an EXACT version
#     (TESSERACT_OCR_VERSION — Tesseract 5.5.0 on trixie). Tesseract 5.4.0 is
#     EXCLUDED because OCRmyPDF 16.x flags known regressions in that release;
#     5.5.0 is the arch's recommended 5.x. `tesseract --version` is asserted
#     at build time, so a wrong/absent toolchain fails the build, not the
#     first extraction.
#   - Ghostscript is pinned as a dependency of the forthcoming OCRmyPDF 16.x
#     searchable PDF/A artifact step (parked; tracked as T8-03 in the
#     Week-4 TODO register). It is present but unused by the current
#     extract-only pipeline.
# =============================================================================
ARG PY_VERSION=3.14.10
FROM python:${PY_VERSION}-slim-trixie

# Exact pinned toolchain versions (trixie / Debian 13 candidates).
ARG TESSERACT_OCR_VERSION=5.5.0-1+b1
ARG TESSERACT_OCR_MAJOR=5.5.0
ARG GHOSTSCRIPT_VERSION=10.05.1~dfsg-1+deb13u3

# Pinned toolchain + OpenCV/Pillow runtime libs. Everything stays inside the
# image — no host secrets or network at runtime.
RUN apt-get update && apt-get install -y --no-install-recommends \
        tesseract-ocr=${TESSERACT_OCR_VERSION} \
        tesseract-ocr-eng \
        ghostscript=${GHOSTSCRIPT_VERSION} \
        libglib2.0-0 \
        && rm -rf /var/lib/apt/lists/* \
    # ── build-time assertion: the Tesseract pin actually holds ──
    && tesseract --version | grep -q "tesseract ${TESSERACT_OCR_MAJOR}"

WORKDIR /app
# Copy the whole package so `from .hybrid import …` resolves.
COPY . /app/ocr/
RUN cp /app/ocr/requirements.txt /app/requirements.txt \
    && pip install --no-cache-dir -r /app/requirements.txt

# Non-root user (the image only reads its mounted input and writes its
# mounted output; no privileged capability needed).
RUN useradd -m ocruser && mkdir -p /out && chown ocruser /out /app
USER ocruser
ENV TESSERACT_BIN=/usr/bin/tesseract \
    PYTHONPATH=/app \
    OCR_WORKERS=2 \
    OCR_DPI=300 \
    OCR_FALLBACK=0

# -m ocr.ocr_service: run the package (relative imports), process subcommand.
ENTRYPOINT ["python", "-m", "ocr.ocr_service", "process"]
