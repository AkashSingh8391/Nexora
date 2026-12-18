package com.haawks.capture.ocr

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.config.OcrProperties
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * Invokes the Python hybrid-OCR CLI (ocr/ocr_service.py) for one job.
 *
 * Integration model (§4/§6):
 *  - The document bytes (already fetched + sha-verified by the pipeline)
 *    are spooled to a temp file; the CLI writes a structured JSON result.
 *  - Process-per-call: each extraction is one `python` process running a
 *    bounded-page pool inside it. Nothing OCR-specific lives in the JVM
 *    heap, and a hung OCR can be killed without taking the worker down.
 *  - Cancellation (§4): a cancel-poll file is watched by the CLI; this
 *    class's [ProcessBuilder] timeout + destroy gives the JVM-side bound,
 *    the mtime flag gives the page-granular bound.
 *  - Logging (§6 "do not expose extracted document contents in logs"):
 *    only the result metadata (status, page counts, timings, method
 *    counts, error classes) is logged — never page text, never the
 *    document name beyond the id it is already logged with upstream.
 */
open class OcrClient(
    protected val props: OcrProperties,
    private val objectMapper: ObjectMapper = ObjectMapper()
) {
    private val log = LoggerFactory.getLogger(OcrClient::class.java)

    data class Outcome(
        val status: String,            // SUCCESS | PARTIAL | FAILED
        val resultJson: JsonNode,      // full structured result (§5 shape)
        val output: OcrOutput
    )

    /** The §5 structured response, deserialised for storage. */
    /** The OCR package directory (absolute: the Kotlin side is the
     *  authority on where ocr/ lives on this host). */
    private val packageDir: File = File(props.ocrPackageDir).absoluteFile

    /** The OCR CLI script (ocr_service.py) inside the package dir. */
    private val scriptPath: String = File(packageDir, "ocr_service.py").absolutePath

    data class OcrOutput(
        val documentId: String,
        val fileName: String,
        val fileType: String?,
        val status: String,
        val totalPages: Int?,
        val pagesJson: String?,
        val combinedText: String?,
        val methodCountsJson: String?,
        val fallbackPages: Int,
        val failedPages: Int,
        val avgConfidence: Double?,
        val errors: String?,
        val elapsedMs: Long
    )

    /**
     * Run the hybrid extraction on [bytes]. Returns null when the OCR
     * toolchain itself is unavailable (python/venv missing) — the caller
     * re-queues the job (retryable infra failure) instead of terminal.
     */
    open fun extract(documentId: String, fileName: String, bytes: ByteArray): Outcome? {
        if (fileName.endsWith(".json", ignoreCase = true)) {
            return extractJson(documentId, fileName, bytes)
        }
        val docker = System.getenv("HAAWKS_LOCAL_OCR_DOCKER") == "true"
        val python = if (docker) null else resolvePython() ?: return null

        val tmpDir = Files.createTempDirectory("haawks-ocr-").toFile()
        val cancelFile = File(tmpDir, "cancel-${UUID.randomUUID()}")
        cancelFile.createNewFile()
        val inputFile = File(tmpDir, "in-${UUID.randomUUID()}-${fileNameSafe(fileName)}")
        val outputFile = File(tmpDir, "out.json")
        try {
            Files.write(inputFile.toPath(), bytes)

            // Local Windows development: mount only this job, never the project or service credentials.
            val cmd = if (docker) mutableListOf(
                "docker", "run", "--rm", "--pull=never", "--network=none",
                "--mount", "type=bind,source=${tmpDir.absolutePath},target=/job",
                "--env", "OCR_PAGE_TIMEOUT_S", "haawks-ocr:pinned-x",
                "/job/${inputFile.name}", "/job/out.json"
            ) else mutableListOf(requireNotNull(python), scriptPath, "process",
                inputFile.absolutePath, outputFile.absolutePath)
            cmd.addAll(listOf("--dpi", props.dpi.toString(), "--workers", props.workers.toString(),
                "--langs", props.langs, "--document-id", documentId,
                "--cancel", if (docker) "/job/${cancelFile.name}" else cancelFile.absolutePath))
            if (props.fallbackEnabled) cmd.add("--fallback")
            if (!props.preprocess) cmd.add("--preprocess")
            if (!props.preprocess) cmd.add("0")

            val pb = ProcessBuilder(cmd)
                .directory(if (docker) tmpDir else packageDir)
                .redirectErrorStream(false)
            pb.environment().apply {
                // Inherit the service's environment (venv layout, PATH)
                // — §6 is satisfied structurally: the document bytes
                // travel ONLY through the temp file, never an env var;
                // we just add the OCR knobs.
                if (props.tesseractBinary.isNotBlank()) put("TESSERACT_BIN", props.tesseractBinary)
                put("OCR_PAGE_TIMEOUT_S", props.pageTimeoutSeconds.toString())
                put("OCR_FALLBACK", if (props.fallbackEnabled) "1" else "0")
            }
            val proc = pb.start()
            val finished = proc.waitFor(props.documentTimeoutSeconds * 2, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                log.error("OCR timeout for document {}: exceeded {}s budget — job will be re-queued",
                    documentId, props.documentTimeoutSeconds)
                return null
            }
            if (!outputFile.exists()) {
                // The CLI wrote no result (engine absent, unreadable input).
                log.warn("OCR produced no result for document {} (exit={}) — re-queueable", documentId, proc.exitValue())
                return null
            }

            val node = objectMapper.readTree(Files.readString(outputFile.toPath()))
            val output = OcrOutput(
                documentId = documentId,
                fileName = fileName,
                fileType = node.path("fileType").takeIf { !it.isMissingNode() }?.asText(),
                status = node.path("status").asText("FAILED"),
                totalPages = node.path("totalPages").takeIf { !it.isMissingNode() }?.asInt(),
                pagesJson = node.path("pages").takeIf { !it.isMissingNode() }?.toString(),
                combinedText = node.path("combinedText").takeIf { !it.isMissingNode() }?.asText(),
                methodCountsJson = node.path("methodCounts").takeIf { !it.isMissingNode() }?.toString(),
                fallbackPages = node.path("fallbackPages").asInt(0),
                failedPages = node.path("failedPages").asInt(0),
                avgConfidence = node.path("avgConfidence").takeIf { !it.isMissingNode() }?.asDouble(),
                errors = node.path("errors").takeIf { !it.isMissingNode() && it.size() > 0 }?.toString(),
                elapsedMs = node.path("elapsedMs").asLong(0)
            )
            log.info(
                "OCR {} for document {} (type={}, pages={}/{} failed, fallback={}, {} ms)",
                output.status.uppercase(), documentId, output.fileType,
                (output.totalPages ?: 0) - output.failedPages, output.totalPages,
                output.fallbackPages, output.elapsedMs
            )
            return Outcome(output.status, node, output)
        } finally {
            // §4/§6 "clean up temporary files": input, cancel-flag and
            // result are deleted (best-effort) on every exit path.
            tmpDir.deleteRecursively()
        }
    }

    // Structured documents already contain text. Never send them through image OCR.
    private fun extractJson(id: String, name: String, bytes: ByteArray): Outcome {
        val text = if (bytes.size <= 8 * 1024 * 1024) try {
            val tree = objectMapper.reader()
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(bytes.inputStream())
            tree?.takeIf { it.isContainerNode && it.size() > 0 }?.toString()
        } catch (_: java.io.IOException) { null } else null
        val status = if (text == null) "FAILED" else "SUCCESS"
        val node = objectMapper.createObjectNode().put("fileType", "json").put("status", status)
            .put("totalPages", 1).put("combinedText", text).put("failedPages", if (text == null) 1 else 0)
        val pages = node.putArray("pages")
        val methods = node.putObject("methodCounts")
        if (text != null) {
            pages.addObject().put("pageNumber", 1).put("method", "json").put("text", text)
            methods.put("json", 1)
        } else node.putArray("errors").add("Invalid, empty or oversized JSON document")
        return Outcome(status, node, OcrOutput(id, name, "json", status, 1, pages.toString(),
            text, methods.toString(), 0, if (text == null) 1 else 0, null, node.get("errors")?.toString(), 0))
    }

    private fun fileNameSafe(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60)

    /**
     * The python interpreter. When [OcrProperties.python] is set it MUST exist
     * (an explicit, wrong path is a config error → null → retryable); when it
     * is empty we fall back to a bare `python3` and let PATH decide (the
     * cleared child environment carries a minimal PATH, so an absent
     * interpreter then surfaces as "no output file" → also retryable).
     */
    private fun resolvePython(): String? {
        if (props.python.isBlank()) return "python3"
        if (!File(props.python).exists()) {
            log.warn("OCR python not found at {} — OCR toolchain unavailable", props.python)
            return null
        }
        return props.python
    }
}
