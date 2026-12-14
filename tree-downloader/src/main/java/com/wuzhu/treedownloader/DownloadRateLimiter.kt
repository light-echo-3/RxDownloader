package com.wuzhu.treedownloader

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One shared clock for all file-body readers in a download tree. */
internal class DownloadRateLimiter(private val bytesPerSecond: Long) {
    val bufferSize = (bytesPerSecond / 10).coerceIn(1L, DEFAULT_BUFFER_SIZE.toLong()).toInt()
    private val mutex = Mutex()
    private var chargedThrough = System.nanoTime()

    suspend fun acquire(bytes: Int) {
        if (bytes == 0) return
        mutex.withLock {
            val now = System.nanoTime()
            // Retain at most 10 ms of credit for scheduler jitter after a delay or an idle period.
            val credit = (now - chargedThrough).coerceAtMost(10_000_000L)
            val cost = (bytes * 1_000_000_000L - 1) / bytesPerSecond + 1
            val waitNanos = cost - credit
            if (waitNanos > 0) delay((waitNanos + 999_999L) / 1_000_000L)
            // A cancelled reader releases the mutex without charging subsequent readers.
            chargedThrough = now + waitNanos
        }
    }
}
