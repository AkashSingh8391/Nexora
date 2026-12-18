package com.haawks.capture.support

import org.junit.jupiter.api.fail

/**
 * Poll [block] until it returns a non-null value, then return it. Bounded so
 * a stuck consumer/worker fails the test instead of hanging it.
 */
fun <T> awaitCondition(
    timeoutMs: Long = 30_000,
    intervalMs: Long = 100,
    block: () -> T?
): T {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        val value = block()
        if (value != null) return value
        val now = System.currentTimeMillis()
        if (now >= deadline) fail("Condition not satisfied within ${timeoutMs}ms")
        Thread.sleep(minOf(intervalMs, deadline - now))
    }
}
