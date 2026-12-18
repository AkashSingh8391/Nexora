package com.haawks.capture.support

import com.haawks.capture.storage.DocumentFetchException
import com.haawks.capture.storage.DocumentStorage
import com.haawks.capture.storage.DocumentTooLargeException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test [DocumentStorage]: stands in for Wasabi on the `test` profile.
 *
 * Per-key behavior is scripted so a test can drive the pipeline:
 *  - [setResult] success bytes, or `null` = object missing
 *  - [setFail] a permanent RETRYABLE [DocumentFetchException] (outage)
 *  - [setTransientFailures] the next N fetches throw, then fall through to
 *    the scripted result (retry → success scenario)
 *  - [setTooLarge] a terminal size-overflow
 *
 * [fetchCalls] counts retrievals and [fetchLog] records the exact keys the
 * worker asked for (proof of the right storage key). Registered `@Primary`
 * on the `test` profile only — production/dev use
 * [com.haawks.capture.config.WasabiConfig]'s `documentStorage` bean.
 */
class FakeDocumentStorage : DocumentStorage {

    private val result: MutableMap<String, ByteArray?> = LinkedHashMap()
    private val failures: MutableMap<String, Throwable> = LinkedHashMap()
    private val transient: MutableMap<String, Int> = LinkedHashMap()
    val fetchCalls = AtomicInteger(0)
    val fetchLog = ConcurrentLinkedQueue<String>()

    /** Success (or `null` = object missing) behavior for [key]. */
    fun setResult(key: String, bytes: ByteArray?) {
        result[key] = bytes
        failures.remove(key)
        transient.remove(key)
    }

    /** Permanently fail [key] with a RETRYABLE storage error. */
    fun setFail(key: String, message: String = "simulated Wasabi outage") {
        failures[key] = DocumentFetchException(message)
        transient.remove(key)
    }

    /** The next [count] fetches of [key] throw, then the [setResult] value applies. */
    fun setTransientFailures(key: String, count: Int) {
        transient[key] = count
    }

    fun setTooLarge(key: String) {
        failures[key] = DocumentTooLargeException(key, 1L, 0L)
    }

    /** Clear all scripted behavior (each test's teardown). */
    fun reset() {
        result.clear(); failures.clear(); transient.clear()
        fetchCalls.set(0); fetchLog.clear()
    }

    override fun fetch(storageKey: String): ByteArray? {
        fetchCalls.incrementAndGet()
        fetchLog.add(storageKey)
        failures[storageKey]?.let { throw it }
        transient[storageKey]?.let { n ->
            if (n > 0) {
                transient[storageKey] = n - 1
                throw DocumentFetchException("simulated transient storage failure")
            }
        }
        return result[storageKey]
    }

    override fun exists(storageKey: String): Boolean =
        result.containsKey(storageKey) && result[storageKey] != null

    override fun sha256(storageKey: String): String? {
        val bytes = result[storageKey] ?: return null
        return sha256Hex(bytes)
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}

/** Test-profile wiring: swap Wasabi for the fake, keep everything else real. */
@org.springframework.context.annotation.Configuration
@org.springframework.context.annotation.Profile("test")
class FakeStorageTestConfig {
    @org.springframework.context.annotation.Bean
    @org.springframework.context.annotation.Primary
    fun fakeDocumentStorage(): FakeDocumentStorage = FakeDocumentStorage()
}
