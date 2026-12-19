package com.nexora.capture.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * OCR worker tunables, bound from `nexora.ocr.*` (application.yml) with
 * env-overridable defaults.
 *
 * The Python side resolves the same knobs as OCR_* env vars; the Kotlin
 * side passes its own values to the CLI invocation, so the two stay in
 * sync from ONE configuration source.
 */
@ConfigurationProperties(prefix = "nexora.ocr")
data class OcrProperties(
    /** Master switch. Default OFF so the existing capture-service pipeline
     *  (and its tests) run unchanged; production enables OCR with
     *  OCR_ENABLED=true. When off, the worker never touches the Python
     *  toolchain and marks the job PROCESSED on retrieval+verification
     *  (the V28/§8 unchanged contract). */
    val enabled: Boolean = false,
    /** Path to the user-space venv python that has PyMuPDF/OpenCV/…
     *  installed. Empty → the worker looks for `python3` on PATH (the
     *  Docker image sets this explicitly). */
    val python: String = "",
    /** Where the `ocr/` package (ocr_service.py, hybrid.py, engine.py)
     *  lives on this host. */
    val ocrPackageDir: String = "ocr",
    /** Tesseract binary. Empty → the Python side resolves it (PATH or
     *  TESSERACT_BIN). The dev host ships a user-space tesseract under
     *  `.tools/tesseract/tesseract` (no root); the Docker image ships
     *  `/usr/bin/tesseract`. */
    val tesseractBinary: String = "",
    /** Render resolution for scanned pages. 300 DPI is Tesseract's
     *  sweet spot; 200 is ~40% cheaper for dense text, 400 helps fine
     *  print / tables at ~2x the CPU. */
    val dpi: Int = 300,
    /** Concurrent page-OCR workers (bounds in-flight Tesseract
     *  subprocesses + page-image buffers; memory stays flat regardless
     *  of document length — §4). */
    val workers: Int = 2,
    /** Per-page OCR wall-clock budget, seconds. */
    val pageTimeoutSeconds: Long = 120,
    /** Second-engine fallback ("MyOCR" slot; PaddleOCR local by
     *  default). OFF by default (§6 data-residency: a remote MyOCR API
     *  must be residency-verified before its adapter is registered). */
    val fallbackEnabled: Boolean = false,
    /** Light OpenCV preprocessing (grayscale + Otsu on low-contrast
     *  pages). ON by default. */
    val preprocess: Boolean = true,
    /** Traineddata languages for Tesseract. */
    val langs: String = "eng",
    /** Wall-clock budget for the WHOLE document OCR, seconds. A 100-page
     *  run that exceeds it is cancelled after the current page (the
     *  result is written as PARTIAL with the pages done so far — §4
     *  "support timeout, cancellation and page-level retry"). */
    val documentTimeoutSeconds: Long = 1800,
)
