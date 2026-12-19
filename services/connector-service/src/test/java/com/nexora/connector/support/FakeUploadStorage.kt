package com.nexora.connector.support

import com.nexora.connector.storage.DocumentStorage
import com.nexora.connector.storage.StorageException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test [DocumentStorage] (the UPLOAD half — the stand-in for Wasabi on the
 * `test` profile). Records every uploaded key + its bytes, and can be
 * scripted to fail a key's next N uploads (the transient-blip path the
 * worker's retryable-failure + compensation branches ride on).
 *
 * Registered `@Primary` on the `test` profile only (see
 * [FakeUploadStorageConfig]); production/dev use
 * [com.nexora.connector.config.WasabiConfig]'s `wasabiUploadStorage` bean.
 */
class FakeUploadStorage : DocumentStorage {

    private val uploaded = ConcurrentHashMap<String, ByteArray>()
    private val deleted = ConcurrentLinkedQueue<String>()
    /** The remaining scripted failures per key (the next N uploads throw). */
    private val pendingFailures = ConcurrentHashMap<String, Int>()
    /** Key-independent: the next N uploads of ANY key throw (the worker's
     *  storage keys carry fresh document UUIDs a test can't pre-script). */
    @Volatile private var failNextUploads = 0

    fun uploaded(): Map<String, ByteArray> = uploaded.toMap()
    fun bytesFor(key: String): ByteArray? = uploaded[key]
    fun wasDeleted(key: String): Boolean = deleted.remove(key)

    /** The next [count] uploads of ANY key throw, then succeed. */
    fun failNextUploads(count: Int) { failNextUploads = count }

    /** The next [count] uploads of [key] throw, then succeed. */
    fun setUploadFailures(key: String, count: Int) {
        pendingFailures[key] = count
    }

    /** Clear all recorded uploads (a test's teardown). */
    fun reset() {
        uploaded.clear(); pendingFailures.clear(); failNextUploads = 0
        while (deleted.poll() != null) {}
    }

    override fun upload(storageKey: String, stream: InputStream, contentLength: Long, contentType: String) {
        if (failNextUploads > 0) {
            failNextUploads--
            throw StorageException("simulated transient Wasabi upload failure for $storageKey")
        }
        pendingFailures[storageKey]?.let { if (it > 0) pendingFailures[storageKey] = it - 1 }
        if ((pendingFailures[storageKey] ?: 0) > 0) throw StorageException("simulated transient Wasabi upload failure for $storageKey")

        val bytes = stream.readBytes()
        require(bytes.size == contentLength.toInt()) { "contentLength mismatch for $storageKey" }
        uploaded[storageKey] = bytes
    }

    override fun delete(storageKey: String) {
        uploaded.remove(storageKey)
        deleted.add(storageKey)
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/** Test-profile wiring: swap Wasabi for the fake upload storage. */
@org.springframework.context.annotation.Configuration
@org.springframework.context.annotation.Profile("test")
class FakeUploadStorageConfig {
    @org.springframework.context.annotation.Bean
    @org.springframework.context.annotation.Primary
    fun fakeUploadStorage(): FakeUploadStorage = FakeUploadStorage()
}
