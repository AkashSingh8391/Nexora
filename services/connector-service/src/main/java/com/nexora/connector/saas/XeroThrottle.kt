package com.nexora.connector.saas

import com.nexora.connector.config.ConnectorProperties
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.TimeUnit

/**
 * Xero's rate-limit posture (PRD §6.2: "the system shall respect Xero rate
 * limits with queued, throttled work; … queuing work rather than failing").
 *
 * Xero's public caps are per-tenant: a sliding 60-requests-per-minute AND
 * 50-requests-per-second. This throttle sits in FRONT of every Xero HTTP
 * call: when the window is full it WAITS (bounded sleep) rather than
 * failing the call — a backfill sweep of a busy Xero org is throttled,
 * never broken. The wait is bounded ([MAX_WAIT_MS]): beyond it the call
 * proceeds anyway and lets Xero's own 429 surface (the provider adapter
 * maps 429 → a RETRYABLE item, the drain lane re-drives it — the
 * §6.6 "nothing fails silently" half).
 *
 * One instance per service (a Spring bean); the per-firm fairness is
 * coarse (a firm's backfill is one burst at a time, and the per-second
 * cap keeps two concurrent firms from starving each other). A
 * deployment that wants a coarser schedule overrides the caps in
 * [ConnectorProperties.SaasProps].
 */
class XeroThrottle(
    private val perMinute: Int = 60,
    private val perSecond: Int = 50,
    private val maxWaitMs: Long = 5_000L
) {
    private val lock = ReentrantLock()
    private val minuteWindow = ArrayDeque<Long>()
    private val secondWindow = ArrayDeque<Long>()

    /** [maxWaitMs]: the bounded wait before a throttled call proceeds. */
    fun maxWaitMillis(): Long = maxWaitMs

    /** Wait until a slot is free in BOTH windows (or the wait cap is
     *  reached), then consume a slot. Callers run this right before a
     *  Xero HTTP call; the slot is consumed even if the call then fails
     *  (a failed call still counted against the budget is the correct
     *  accounting — the cap is about calls SENT, not calls succeeded). */
    fun acquire() {
        val deadline = System.currentTimeMillis() + maxWaitMs
        lock.lock()
        try {
            while (true) {
                val now = System.currentTimeMillis()
                purge(now)
                val minuteFull = minuteWindow.size >= perMinute
                val secondFull = secondWindow.size >= perSecond
                if (!minuteFull && !secondFull) break
                // Both windows full: sleep the shortest useful gap —
                // until the oldest second-window entry ages out (1s) or
                // the oldest minute-window entry ages out (60s), capped
                // by the remaining wait budget.
                val gap = minOf(
                    1_000L,
                    maxOf(1L, (minuteWindow.first() + 60_000L) - now),
                )
                val sleepMs = minOf(gap, deadline - System.currentTimeMillis())
                if (sleepMs <= 0) break // wait budget exhausted: proceed anyway
                lock.unlock()
                TimeUnit.MILLISECONDS.sleep(sleepMs)
                lock.lock()
            }
            val now = System.currentTimeMillis()
            minuteWindow.addLast(now)
            secondWindow.addLast(now)
        } finally {
            lock.unlock()
        }
    }

    private fun purge(now: Long) {
        while (minuteWindow.isNotEmpty() && now - minuteWindow.first() >= 60_000L) minuteWindow.removeFirst()
        while (secondWindow.isNotEmpty() && now - secondWindow.first() >= 1_000L) secondWindow.removeFirst()
    }

    companion object {
        /** The shared bean from the deployment caps (the single source of
         *  truth is [ConnectorProperties.SaasProps]). */
        fun fromProps(props: ConnectorProperties): XeroThrottle =
            XeroThrottle(
                perMinute = props.saas.xeroMaxRequestsPerMinute,
                perSecond = props.saas.xeroMaxRequestsPerSecond
            )
    }
}
