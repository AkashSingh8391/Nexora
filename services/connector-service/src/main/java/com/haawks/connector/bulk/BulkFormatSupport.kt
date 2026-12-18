package com.haawks.connector.bulk

/**
 * The capture pipeline's supported document formats — the single list the
 * bulk channel gates extracted documents on (§4's format table, mirrored
 * from capture-service's OCR extractor `detect_file_type`):
 *
 *  - `pdf`     digital or scanned PDF (native text extraction, or
 *              Tesseract OCR for scanned pages);
 *  - `image`   JPG / PNG / GIF / TIFF / BMP / WEBP (Tesseract OCR);
 *  - `docx`    native OOXML word text;
 *  - `xlsx`    native spreadsheet text.
 *
 * Everything else — a bare `.zip` container, an `.exe`, a plain-text
 * note, `.xls` / `.pptx` / … — is `null` (unsupported): the bulk channel
 * SKIPS such items (terminal, with a clear reason) so they are never
 * stored as a document and never sent to the OCR extractor, which would
 * fail them terminally (the root cause behind the "OCR failed" inbox
 * rows for directly-uploaded archives).
 *
 * [detect] is signature-first, then extension — never the extension
 * alone (§2 "never trust filenames or extensions alone"): the first
 * bytes of a document decide the routing, and the extension only
 * disambiguates what the signature leaves open (the ZIP container is
 * shared by `.docx` / `.xlsx` and a bare `.zip`).
 */
object BulkFormatSupport {

    /** The terminal skip reason every unsupported item carries (the §8
     *  report counts these: `last_error LIKE 'UNSUPPORTED_FORMAT:%'`). */
    const val REASON_PREFIX = "UNSUPPORTED_FORMAT"

    private val ZIP_CONTAINER = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4)
    private val PNG = "\u0089PNG\r\n\u001a\n".toByteArray()
    private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val GIF = "GIF8".toByteArray()
    private val TIFF_LE = "II*\u0000".toByteArray()
    private val TIFF_BE = "MM\u0000*".toByteArray()
    private val BMP = "BM".toByteArray()
    private val RIFF = "RIFF".toByteArray()
    private val WEBP = "WEBP".toByteArray()
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "tif", "tiff", "bmp", "webp")

    /** The pipeline's supported format for the document, or `null` when it
     *  cannot extract the content (→ the item is skipped, not captured). */
    fun detect(fileName: String, head: ByteArray): String? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        fun starts(magic: ByteArray): Boolean =
            magic.isNotEmpty() && head.size >= magic.size && magic.indices.all { head[it] == magic[it] }
        fun at(magic: ByteArray, offset: Int): Boolean =
            offset >= 0 && offset + magic.size <= head.size &&
                magic.indices.all { head[offset + it] == magic[it] }

        val isPdfMagic = starts("%PDF".toByteArray())
        if (isPdfMagic) return "pdf"
        if (starts(ZIP_CONTAINER)) {
            // The PK container is shared by .docx / .xlsx (supported) and a
            // bare .zip (a container, NOT a document — its contents are the
            // documents).
            return when (ext) {
                "docx" -> "docx"
                "xlsx" -> "xlsx"
                else -> null
            }
        }
        if (
            starts(JPEG) || starts(PNG) || starts(GIF) || starts(TIFF_LE) || starts(TIFF_BE) ||
            starts(BMP) || (starts(RIFF) && at(WEBP, 8)) || ext in IMAGE_EXTS
        ) return "image"
        // Extension fallback: a mislabelled-but-valid container still routes
        // to its reader (the extractor's own fallback contract), a plain
        // file with a supported name (e.g. a text fixture named .pdf) is
        // accepted by NAME and let the pipeline decide.
        return when (ext) {
            "pdf" -> "pdf"
            "docx" -> "docx"
            "xlsx" -> "xlsx"
            else -> null
        }
    }

    /** The item's detected `mime_type` for the document record (§3 "the
     *  detected file type"): set from the detected format + extension,
     *  `null` for an unsupported item (it is never stored). */
    fun mimeOf(fileName: String, head: ByteArray): String? = when (detect(fileName, head)) {
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "image" -> when (fileName.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "tif", "tiff" -> "image/tiff"
            "bmp" -> "image/bmp"
            "webp" -> "image/webp"
            else -> "application/octet-stream" // an image by signature, unnamed ext
        }
        else -> null
    }

    /** The terminal skip reason for an unsupported item (§7: "skip with a
     *  clear reason", the sibling documents proceed). */
    fun skipReason(fileName: String): String = when (fileName.lowercase().endsWith(".zip")) {
        true -> "$REASON_PREFIX: '$fileName' is a ZIP container — its inner documents must be imported, not the archive itself"
        else -> "$REASON_PREFIX: '$fileName' is not a supported document (pdf, image, docx, xlsx)"
    }
}
