package com.haawks.core.storage

import com.haawks.core.exception.ConflictException
import java.security.MessageDigest

/**
 * Upload-time file-type gate (Sprint 3 hardening).
 *
 * Validates a file on THREE independent signals BEFORE the bytes touch
 * object storage:
 *
 *  1. **Extension allow-list** — the filename extension must be a supported
 *     document type (".html" / ".exe" / ".svg" / … are rejected outright —
 *     these are the stored-XSS / executable vectors).
 *  2. **Declared MIME type** — the browser's `Content-Type` must be admitted
 *     for that extension (a `report.pdf` declared `text/html` is rejected;
 *     `application/octet-stream` is always admitted as the "declared unknown"
 *     fallback, so uploads from raw clients still work).
 *  3. **Actual signature (magic bytes)** — where the type family has a known
 *     signature (PDF, ZIP-based Office, PNG, JPEG, GIF, TIFF, WEBP, BMP,
 *     ISO-BMFF media, MP3, WAV, OGG, FLAC),
 *     the real leading bytes must carry it. A "report.pdf" whose bytes are
 *     `<!DOCTYPE html>` fails here even though extension + declared MIME
 *     passed 1 and 2 — that is the stored-XSS vector.
 *
 * Rejection is a client error ([IllegalArgumentException] → HTTP 400 via
 * [com.haawks.core.exception.CoreExceptionHandler]) and happens before the
 * Wasabi PUT and before any DB write — nothing is stored.
 *
 * Static companion so no Spring injection / constructor wiring is needed:
 * the existing service + test constructors are untouched.
 */
class FileIntegrityValidator {

    companion object {
        /** How many leading bytes are needed to recognise every supported signature. */
        const val PREFIX_LENGTH = 512

        const val MIME_OCTET = "application/octet-stream"

        /**
         * Supported document types: extension → MIME types admitted for it
         * (always including [MIME_OCTET] as the "declared unknown" fallback).
         */
        val EXTENSION_MIMES: Map<String, Set<String>> = mapOf(
            "pdf" to setOf("application/pdf", MIME_OCTET),
            "doc" to setOf("application/msword", MIME_OCTET),
            "docx" to setOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document", MIME_OCTET),
            "xls" to setOf("application/vnd.ms-excel", MIME_OCTET),
            "xlsx" to setOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", MIME_OCTET),
            "ppt" to setOf("application/vnd.ms-powerpoint", MIME_OCTET),
            "pptx" to setOf("application/vnd.openxmlformats-officedocument.presentationml.presentation", MIME_OCTET),
            "odt" to setOf("application/vnd.oasis.opendocument.text", MIME_OCTET),
            "ods" to setOf("application/vnd.oasis.opendocument.spreadsheet", MIME_OCTET),
            "odp" to setOf("application/vnd.oasis.opendocument.presentation", MIME_OCTET),
            "rtf" to setOf("application/rtf", MIME_OCTET),
            "csv" to setOf("text/csv", "application/csv", MIME_OCTET),
            "txt" to setOf("text/plain", MIME_OCTET),
            "log" to setOf("text/plain", MIME_OCTET),
            "xml" to setOf("application/xml", "text/xml", MIME_OCTET),
            "json" to setOf("application/json", MIME_OCTET),
            "zip" to setOf("application/zip", "application/x-zip-compressed", MIME_OCTET),
            "png" to setOf("image/png", MIME_OCTET),
            "jpg" to setOf("image/jpeg", MIME_OCTET),
            "jpeg" to setOf("image/jpeg", MIME_OCTET),
            "gif" to setOf("image/gif", MIME_OCTET),
            "tif" to setOf("image/tiff", MIME_OCTET),
            "tiff" to setOf("image/tiff", MIME_OCTET),
            "bmp" to setOf("image/bmp", MIME_OCTET),
            "webp" to setOf("image/webp", MIME_OCTET),
            "heic" to setOf("image/heic", MIME_OCTET),
            "heif" to setOf("image/heif", MIME_OCTET),
            // ── Video (PRD §7.4: "any common file format … ZIP, MP4, MP3, etc.") ──
            "mp4" to setOf("video/mp4", "application/mp4", MIME_OCTET),
            "mov" to setOf("video/quicktime", "video/mp4", MIME_OCTET),
            "webm" to setOf("video/webm", MIME_OCTET),
            "m4v" to setOf("video/mp4", MIME_OCTET),
            // ── Audio ──────────────────────────────────────────────────────
            "mp3" to setOf("audio/mpeg", "audio/mp3", MIME_OCTET),
            "wav" to setOf("audio/wav", "audio/x-wav", "audio/wave", MIME_OCTET),
            "ogg" to setOf("audio/ogg", MIME_OCTET),
            "oga" to setOf("audio/ogg", MIME_OCTET),
            "m4a" to setOf("audio/mp4", "audio/aac", MIME_OCTET),
            "aac" to setOf("audio/aac", "audio/x-aac", MIME_OCTET),
            "flac" to setOf("audio/flac", MIME_OCTET),
            "opus" to setOf("audio/ogg", "audio/opus", MIME_OCTET),
            "mid" to setOf("audio/midi", "audio/x-midi", MIME_OCTET),
            "midi" to setOf("audio/midi", "audio/x-midi", MIME_OCTET),
            "weba" to setOf("audio/webm", MIME_OCTET)
        )

        // ── Magic-byte signatures (byte arrays, NOT strings — string
        //    toByteArray() would UTF-8-encode and corrupt 0x80+ bytes) ─────

        private fun at(arr: ByteArray, off: Int, sig: ByteArray): Boolean =
            arr.size >= off + sig.size && (0 until sig.size).all { arr[off + it] == sig[it] }

        /** True when [arr] carries [sig] within the first 3 bytes (offset ≤ 2
         *  tolerates a one-header-byte-prefixed container). */
        private fun nearStart(arr: ByteArray, sig: ByteArray): Boolean =
            at(arr, 0, sig) || at(arr, 1, sig) || at(arr, 2, sig)

        private val PNG_SIG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
        private val JPEG_SIG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        private val TIFF_LE_SIG = byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0x00)
        private val TIFF_BE_SIG = byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0x00, 0x2A)
        private val ZIP_SIG = "PK\u0003\u0004".toByteArray()
        private val MP3_FRAME_SIG = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0xF3.toByte())

        // ── Media signatures ──────────────────────────────────────────────
        // MP4/MOV/M4V/M4A/M4V share the ISO-BMFF container: a 4-byte
        // big-endian box size then the 4-byte box type "ftyp" at offset 4.
        private val MP4_FTYPE_SIG = "ftyp".toByteArray()
        // MP3: ID3v1/ID3v2 tag "ID3" at start, OR a bare MPEG-1/2 frame
        // whose sync word is 0xFF followed by 0xF0..0xFD.
        private val MP3_ID3_SIG = "ID3".toByteArray()
        private val MP3_SYNC_BYTE = byteArrayOf(0xFF.toByte())
        // WAV: "RIFF" header + "WAVE" form type at offset 8.
        private val WAV_RIFF_SIG = "RIFF".toByteArray()
        private val WAV_WAVE_SIG = "WAVE".toByteArray()
        // OGG/Opus: "OggS" capture pattern.
        private val OGG_SIG = "OggS".toByteArray()
        // FLAC: "fLaC".
        private val FLAC_SIG = "fLaC".toByteArray()

        /**
         * Extensions carrying a recognised magic-byte signature (checked in
         * step 3). Legacy binary Office (doc/xls/ppt) and text formats have
         * no single reliable signature and rely on steps 1 + 2 only.
         */
        private val SIGNATURES: Map<String, (ByteArray) -> Boolean> = mapOf(
            "pdf" to { nearStart(it, "%PDF".toByteArray()) },
            "docx" to { nearStart(it, ZIP_SIG) },
            "xlsx" to { nearStart(it, ZIP_SIG) },
            "pptx" to { nearStart(it, ZIP_SIG) },
            "zip" to { nearStart(it, ZIP_SIG) },
            "png" to { nearStart(it, PNG_SIG) },
            "jpg" to { nearStart(it, JPEG_SIG) },
            "jpeg" to { nearStart(it, JPEG_SIG) },
            "gif" to { nearStart(it, "GIF8".toByteArray()) },
            "tif" to { nearStart(it, TIFF_LE_SIG) || nearStart(it, TIFF_BE_SIG) },
            "tiff" to { nearStart(it, TIFF_LE_SIG) || nearStart(it, TIFF_BE_SIG) },
            "bmp" to { nearStart(it, "BM".toByteArray()) },
            "webp" to { at(it, 0, "RIFF".toByteArray()) && at(it, 8, "WEBP".toByteArray()) },
            // ISO Base Media (mp4/m4v/m4a/mov/aac): the "ftyp" brand box
            // starts at offset 4 (bytes 0–3 hold the box size); nearStart
            // tolerates the "ftyp-first" containers some tools produce.
            "mp4" to { at(it, 4, MP4_FTYPE_SIG) || nearStart(it, MP4_FTYPE_SIG) },
            "mov" to { at(it, 4, MP4_FTYPE_SIG) || nearStart(it, MP4_FTYPE_SIG) },
            "m4v" to { at(it, 4, MP4_FTYPE_SIG) || nearStart(it, MP4_FTYPE_SIG) },
            "m4a" to { at(it, 4, MP4_FTYPE_SIG) || nearStart(it, MP4_FTYPE_SIG) },
            // MP3: ID3v2 tag, a bare MPEG frame-sync word (0xFF + 0xF0..0xFD),
            // or a version/layer frame header (0xFF + 0xC0 mask) so untagged
            // CBR streams still pass.
            "mp3" to {
                at(it, 0, MP3_ID3_SIG) ||
                    (nearStart(it, MP3_SYNC_BYTE) && it[1].toInt() and 0xF0 == 0xF0) ||
                    (it.size >= 2 && it[0] == 0xFF.toByte() && (it[1].toInt() and 0xC0) == 0xC0)
            },
            // WAV: RIFF container + "WAVE" form type at offset 8.
            "wav" to { at(it, 0, WAV_RIFF_SIG) && at(it, 8, WAV_WAVE_SIG) },
            // WebM / WebA stay signature-free (extension + MIME only): the
            // EBML container header is multi-field and a strict check rejects
            // valid truncated/streamed uploads — the three-signal gate
            // already catches mislabelled content for the other families.
            // OGG family (ogg/oga/opus): "OggS" capture pattern.
            "ogg" to { nearStart(it, OGG_SIG) },
            "oga" to { nearStart(it, OGG_SIG) },
            "opus" to { nearStart(it, OGG_SIG) },
            // FLAC: "fLaC".
            "flac" to { nearStart(it, FLAC_SIG) },
            // AAC (ADTS): syncword 0xFF 0xF1/0xF9 near start, or the ISO-BMFF
            // "ftyp" container.
            "aac" to {
                nearStart(it, byteArrayOf(0xFF.toByte(), 0xF1.toByte())) ||
                    nearStart(it, byteArrayOf(0xFF.toByte(), 0xF9.toByte())) ||
                    at(it, 4, MP4_FTYPE_SIG) ||
                    nearStart(it, MP4_FTYPE_SIG)
            }
        )

        /**
         * Validate the three signals. Throws [IllegalArgumentException]
         * (→ HTTP 400) with a client-readable reason on the FIRST failure.
         *
         * @param prefix the leading bytes of the content (≤[PREFIX_LENGTH] is
         *        enough; the full content also works)
         * @param originalFilename the client-supplied name
         * @param declaredMime the multipart Content-Type (""/null = undeclared)
         */
        fun validate(prefix: ByteArray, originalFilename: String?, declaredMime: String?) {
            // 1 — Extension allow-list.
            val ext = originalFilename?.substringAfterLast('.', "")?.trim()?.lowercase()
            if (ext.isNullOrBlank()) {
                throw IllegalArgumentException(
                    "File has no recognisable extension — a supported document extension is required"
                )
            }
            val admittedMimes = EXTENSION_MIMES[ext] ?: throw IllegalArgumentException(
                "Unsupported file type '.$ext' — supported: ${EXTENSION_MIMES.keys.sorted().joinToString(", ")}"
            )

            // 2 — Declared MIME (octet-stream is the "unknown" fallback, always admitted).
            val declared = (declaredMime?.substringBefore(';')?.trim()?.lowercase() ?: "").ifEmpty { MIME_OCTET }
            if (declared !in admittedMimes && declared != MIME_OCTET) {
                throw IllegalArgumentException(
                    "Declared content type '$declared' is not allowed for a .$ext file " +
                        "(expected ${admittedMimes.sorted().joinToString(" or ")})"
                )
            }

            // 3 — Magic-byte signature (only where the family has one).
            SIGNATURES[ext]?.let { matches ->
                if (!matches(prefix)) {
                    throw IllegalArgumentException(
                        "Content does not match a .$ext signature — the file is corrupt or mislabelled"
                    )
                }
            }
        }
    }
}

/**
 * SHA-256 helpers shared by the upload path (compute + store) and the
 * download paths (recompute + verify against the stored checksum).
 */
object Sha256 {

    /** Hex-encoded SHA-256 of [bytes]. */
    fun hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Verify [bytes] against [expectedHex] (the checksum stored in
     * `files.sha256` / `file_versions.sha256`). A null/blank expectation
     * (legacy row) skips verification so pre-checksum data stays usable.
     * A mismatch throws [ConflictException] → HTTP 409
     * "Checksum verification failed …" — the corrupt/tampered object is
     * rejected, never delivered.
     */
    fun verify(bytes: ByteArray, expectedHex: String?, label: String) {
        val expected = expectedHex?.trim()
        if (expected.isNullOrEmpty()) return
        val actual = hex(bytes)
        if (actual != expected) {
            throw ConflictException(
                "Checksum verification failed for $label: stored SHA-256 $expected, " +
                    "actual $actual — the stored object is corrupt or was modified"
            )
        }
    }
}
