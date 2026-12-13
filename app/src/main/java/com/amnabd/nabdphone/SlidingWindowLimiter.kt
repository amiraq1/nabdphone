package com.amnabd.nabdphone

/** At most [max] events per [windowMs]; time is passed in. Thread-safe. */
class SlidingWindowLimiter(private val max: Int, private val windowMs: Long) {
    private val stamps = ArrayDeque<Long>()

    /** Records one event and returns true if it is allowed. */
    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean {
        while (stamps.isNotEmpty() && nowMs - stamps.first() >= windowMs) stamps.removeFirst()
        if (nowMs < (stamps.lastOrNull() ?: Long.MIN_VALUE)) stamps.clear() // clock moved back: start over
        if (stamps.size >= max) return false
        stamps.addLast(nowMs)
        return true
    }

    /** Milliseconds until the next event would be allowed (0 if allowed now). */
    @Synchronized
    fun retryAfterMs(nowMs: Long): Long =
        if (stamps.size < max) 0L else (stamps.first() + windowMs - nowMs).coerceAtLeast(0L)
}
