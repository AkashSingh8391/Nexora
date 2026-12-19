package com.nexora.capture.extractor

import com.nexora.capture.storage.DocumentFetchException
import com.nexora.capture.storage.DocumentStorage
import org.springframework.stereotype.Service

/**
 * Where the text under extraction comes from.
 *
 * The primary source is the `text` field of the OCR event (the OCR stage has
 * already run). When that is absent, a provider may fetch text directly — the
 * default [PlainTextOcrTextProvider] returns the object bytes VERBATIM only
 * for text-family MIME types. It performs NO OCR and NO PDF text-layer
 * extraction: that would duplicate the OCR module (§11), so any other format
 * simply parks the metadata row as PENDING until a real OCR pass lands.
 */
interface OcrTextProvider {

    /** The text to extract from, or `null` when no usable text source. */
    fun retrieveText(storageKey: String, mimeType: String?): String?

    companion object {
        const val SOURCE_EVENT = "ocr_event"
        const val SOURCE_PLAIN_TEXT = "plain_text_object"
        const val SOURCE_NONE = "none"
    }
}

/**
 * Default [OcrTextProvider]: Wasabi object → bytes, verbatim, text-only.
 * Text-family MIME types (or an unknown type, which is probed once) are
 * returned as UTF-8; every other MIME type returns `null` (PENDING — the OCR
 * engine owns those formats).
 */
@Service
class PlainTextOcrTextProvider(
    private val storage: DocumentStorage
) : OcrTextProvider {

    override fun retrieveText(storageKey: String, mimeType: String?): String? {
        // Only plain-text documents are in scope here — anything else needs
        // the OCR engine (out of scope, §11) and stays PENDING.
        if (mimeType != null && !mimeType.startsWith("text/")) return null
        val bytes = try {
            storage.fetch(storageKey)
        } catch (e: DocumentFetchException) {
            throw e // retryable — the caller parks the row as PENDING
        } catch (_: Exception) {
            return null // non-retryable read error → no text available
        }
        if (bytes == null) return null
        return bytes.toString(Charsets.UTF_8)
    }
}
