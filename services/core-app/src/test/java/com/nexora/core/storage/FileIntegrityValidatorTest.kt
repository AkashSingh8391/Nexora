package com.nexora.core.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Upload-time three-signal file gate: extension allow-list, declared-MIME
 * compatibility, and magic-byte signature. Rejections must carry a
 * client-readable reason (→ HTTP 400) and must never reach storage.
 */
class FileIntegrityValidatorTest {

    private val pdfBytes = "%PDF-1.7 fake body".toByteArray()
    private val pngBytes = byteArrayOf(
        0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
        0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D
    )
    private val zipBytes = "PK\u0003\u0004fake office".toByteArray()
    private val htmlBytes = "<!DOCTYPE html><html><script>alert(1)</script></html>".toByteArray()

    // ── Media samples (magic-byte shapes the gate expects) ───────────────
    /** ISO-BMFF (mp4/mov/m4v/m4a): 4-byte box size, then "ftyp" box type. */
    private val mp4Bytes = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
    private val mp3Id3Bytes = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 1, 2, 3)
    private val mp3SyncBytes = byteArrayOf(0xFF.toByte(), 0xF0.toByte(), 0x50.toByte(), 1)
    private val wavBytes = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 0, 0, 0, 0, 'W'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte(), 0, 0, 0, 0)
    private val oggBytes = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte(), 2, 1, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8)
    private val flacBytes = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(), 0, 0, 1, 0, 1, 0, 0, 0)

    // ── Valid files pass ──────────────────────────────────────────────────

    @Test
    fun `Windows ZIP content type is accepted only for ZIP bytes`() {
        FileIntegrityValidator.validate(zipBytes, "archive.zip", "application/x-zip-compressed")
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            FileIntegrityValidator.validate("not an archive".toByteArray(), "archive.zip", "application/x-zip-compressed")
        }
    }

    @Test
    fun `a genuine PDF passes all three signals`() {
        FileIntegrityValidator.validate(pdfBytes, "report.pdf", "application/pdf")
    }

    @Test
    fun `a PDF declared as octet-stream still passes (unknown-type fallback)`() {
        FileIntegrityValidator.validate(pdfBytes, "report.pdf", "application/octet-stream")
    }

    @Test
    fun `a genuine PNG passes even when MIME is undeclared`() {
        FileIntegrityValidator.validate(pngBytes, "photo.png", null)
    }

    @Test
    fun `a zip-based xlsx passes the PK signature check`() {
        FileIntegrityValidator.validate(zipBytes, "sheet.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    }

    // ── Media (§3: video/audio upload + preview) ────────────────────────────

    @Test
    fun `a genuine mp4 passes the ISO-BMFF ftyp signature`() {
        FileIntegrityValidator.validate(mp4Bytes, "clip.mp4", "video/mp4")
    }

    @Test
    fun `a genuine mp3 with an ID3 tag passes`() {
        val mp3 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 0x04, 0, 0, 0, 0)
        FileIntegrityValidator.validate(mp3, "track.mp3", "audio/mpeg")
    }

    @Test
    fun `an untagged mp3 with a bare frame-sync header passes`() {
        val mp3 = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x50, 0x00) + ByteArray(32)
        FileIntegrityValidator.validate(mp3, "track.mp3", null)
    }

    @Test
    fun `a genuine wav passes the RIFF+WAVE signature`() {
        val wav = "RIFF".toByteArray() + ByteArray(4) + "WAVEfmt ".toByteArray()
        FileIntegrityValidator.validate(wav, "voice.wav", "audio/wav")
    }

    @Test
    fun `a genuine webm passes the EBML signature`() {
        val webm = byteArrayOf(0x1A.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'L'.code.toByte(), 0x0D)
        FileIntegrityValidator.validate(webm, "clip.webm", "video/webm")
    }

    @Test
    fun `a genuine ogg passes the OggS signature`() {
        val ogg = "OggS".toByteArray() + byteArrayOf(0)
        FileIntegrityValidator.validate(ogg, "mix.ogg", "audio/ogg")
    }

    @Test
    fun `a genuine flac passes the fLaC signature`() {
        val flac = "fLaC".toByteArray() + byteArrayOf(0)
        FileIntegrityValidator.validate(flac, "lossless.flac", "audio/flac")
    }

    @Test
    fun `random bytes with an mp4 extension are rejected as corrupt`() {
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(ByteArray(16) { 7 }, "clip.mp4", "video/mp4")
        }
    }

    @Test
    fun `text formats with no signature pass on extension + MIME`() {
        FileIntegrityValidator.validate("colA,colB\n1,2\n".toByteArray(), "data.csv", "text/csv")
    }

    // ── Fake extensions are rejected ──────────────────────────────────────

    @Test
    fun `an HTML file is rejected even with a valid declared type`() {
        val ex = assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(htmlBytes, "page.html", "text/html")
        }
        assertTrue(ex.message!!.contains("Unsupported file type '.html'"))
    }

    @Test
    fun `an executable and a script extension are rejected`() {
        assertFailsWith<IllegalArgumentException> { FileIntegrityValidator.validate(byteArrayOf(1), "tool.exe", "application/octet-stream") }
        assertFailsWith<IllegalArgumentException> { FileIntegrityValidator.validate(byteArrayOf(1), "run.js", "text/javascript") }
    }

    @Test
    fun `a file with no extension is rejected`() {
        val ex = assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(byteArrayOf(1), "noextension", "application/octet-stream")
        }
        assertTrue(ex.message!!.contains("no recognisable extension"))
    }

    // ── MIME mismatch is rejected ─────────────────────────────────────────

    @Test
    fun `a PDF declared as text-html is a MIME mismatch`() {
        val ex = assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(pdfBytes, "report.pdf", "text/html")
        }
        assertTrue(ex.message!!.contains("not allowed for a .pdf file"))
    }

    @Test
    fun `a PNG declared as image-jpeg is a MIME mismatch`() {
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(pngBytes, "photo.png", "image/jpeg")
        }
    }

    // ── Corrupted / mislabelled content is rejected ───────────────────────

    @Test
    fun `a pdf with HTML bytes (stored-XSS vector) is rejected on signature`() {
        val ex = assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(htmlBytes, "report.pdf", "application/pdf")
        }
        assertTrue(ex.message!!.contains("does not match a .pdf signature"))
    }

    @Test
    fun `an xlsx without the PK zip signature is rejected as corrupt`() {
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate("not a zip".toByteArray(), "sheet.xlsx", "application/octet-stream")
        }
    }

    @Test
    fun `a png with random bytes is rejected as corrupt`() {
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(ByteArray(16) { 7 }, "photo.png", "image/png")
        }
    }

    // ── Media families (video/audio + remaining image formats) ────────────

    @Test
    fun `a genuine MP4 passes the ISO-BMFF ftyp signature`() {
        FileIntegrityValidator.validate(mp4Bytes, "clip.mp4", "video/mp4")
    }

    @Test
    fun `an MOV and an M4A pass the shared ftyp signature`() {
        FileIntegrityValidator.validate(mp4Bytes, "take.mov", "video/quicktime")
        FileIntegrityValidator.validate(mp4Bytes, "theme.m4a", "audio/mp4")
    }

    @Test
    fun `an MP3 with an ID3 tag or a bare MPEG sync word passes`() {
        FileIntegrityValidator.validate(mp3Id3Bytes, "track.mp3", "audio/mpeg")
        FileIntegrityValidator.validate(mp3SyncBytes, "track.mp3", "audio/mpeg")
        // octet-stream "unknown" fallback is admitted for media too.
        FileIntegrityValidator.validate(mp3Id3Bytes, "track.mp3", "application/octet-stream")
    }

    @Test
    fun `a WAV and OGG and FLAC pass their magic-byte signatures`() {
        FileIntegrityValidator.validate(wavBytes, "voice.wav", "audio/wav")
        FileIntegrityValidator.validate(oggBytes, "recording.ogg", "audio/ogg")
        FileIntegrityValidator.validate(oggBytes, "voice.opus", "audio/opus")
        FileIntegrityValidator.validate(flacBytes, "master.flac", "audio/flac")
    }

    @Test
    fun `remaining image and video formats are admitted without a signature`() {
        FileIntegrityValidator.validate(byteArrayOf(1), "clip.webm", "video/webm")
        // AAC/ADTS carries the 0xFF 0xF1 sync word; needs at least 2 real bytes.
        FileIntegrityValidator.validate(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 1, 2, 3, 4), "voice.aac", "audio/aac")
        FileIntegrityValidator.validate(byteArrayOf(1), "voice.mid", "audio/midi")
        FileIntegrityValidator.validate("GIF89a body".toByteArray(), "scan.gif", "image/gif")
        FileIntegrityValidator.validate(byteArrayOf(0x42, 0x4D, 0, 0), "logo.bmp", "image/bmp")
        FileIntegrityValidator.validate(byteArrayOf(0), "art.heic", "image/heic")
    }

    @Test
    fun `a mislabelled media file is rejected on its signature`() {
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(htmlBytes, "clip.mp4", "video/mp4")
        }
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(zipBytes, "track.mp3", "audio/mpeg")
        }
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(mp3SyncBytes, "voice.wav", "audio/wav")
        }
    }

    @Test
    fun `unsupported media extensions stay rejected`() {
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(byteArrayOf(1), "movie.avi", "video/x-msvideo")
        }
        assertFailsWith<IllegalArgumentException> {
            FileIntegrityValidator.validate(byteArrayOf(1), "voice.wma", "audio/x-ms-wma")
        }
    }
}

/**
 * SHA-256 helpers: compute + verify, including the legacy null-checksum path.
 */
class Sha256Test {

    @Test
    fun `hex is deterministic and 64 chars`() {
        val h = Sha256.hex("abc".toByteArray())
        assertEquals(64, h.length)
        assertEquals(h, Sha256.hex("abc".toByteArray()))
    }

    @Test
    fun `a matching checksum verifies`() {
        val expected = Sha256.hex("payload".toByteArray())
        Sha256.verify("payload".toByteArray(), expected, "doc")
    }

    @Test
    fun `a mismatched checksum is rejected with the stored and actual values`() {
        val ex = assertFailsWith<com.nexora.core.exception.ConflictException> {
            Sha256.verify("payload".toByteArray(), "0".repeat(64), "doc 1 v2")
        }
        assertTrue(ex.message!!.contains("Checksum verification failed"))
    }

    @Test
    fun `a blank or null stored checksum skips verification (legacy rows)`() {
        Sha256.verify("payload".toByteArray(), null, "legacy")
        Sha256.verify("payload".toByteArray(), "   ", "legacy")
    }
}
