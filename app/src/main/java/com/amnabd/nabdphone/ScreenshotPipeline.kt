package com.amnabd.nabdphone

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Runs [action] at most once, swallowing failures; used for HardwareBuffer cleanup. */
class OnceAction(private val action: () -> Unit) {
    private val done = AtomicBoolean(false)
    fun run() {
        if (done.compareAndSet(false, true)) {
            try {
                action()
            } catch (_: Throwable) {
                // Cleanup is best effort and must never mask the capture result.
            }
        }
    }
}

/**
 * Screenshot processing pipeline: heavy work (bitmap copy/scale/JPEG/Base64) runs on a
 * single background thread with a bounded queue, while policy/window re-checks and result
 * delivery run through [postToMain]. Every request delivers exactly one result, on success,
 * failure, queue-full, timeout, and service stop alike. Orb suppression is reference-counted
 * across requests ([Request.acquireOrb]): the orb is resumed only when the last active
 * capture finishes, so one request ending or timing out can never reveal the orb into
 * another request's frame while that request is still waiting for or processing its image.
 * A capture whose frame has not arrived within [Request]'s frame deadline (armed when the
 * orb is hidden, and set below the orb controller's safety timeout) is refused with the
 * timeout result and releases its hold, so the orb's safety timeout can never reveal it
 * into a frame that is still being waited for; a late frame is cleaned up, never returned.
 *
 * A request is created before capture starts so timeout/stop also cover waiting for the
 * takeScreenshot callback. [Request.submitProcessing] is called once a frame exists; its
 * [cleanupFrame] releases the frame (HardwareBuffer) and must be idempotent, because it is
 * invoked from whichever path wins: processing finally, queue rejection, or abandonment
 * before processing started. If abandonment happens while processing runs, the result is
 * discarded and cleanup happens in the processing finally when it returns.
 */
class ScreenshotPipeline(
    private val executor: ThreadPoolExecutor,
    private val postToMain: (() -> Unit) -> Unit,
    private val scheduleTimeout: (delayMs: Long, action: () -> Unit) -> () -> Unit
) {
    private val stopped = AtomicBoolean(false)
    private val pending: MutableSet<Request> = ConcurrentHashMap.newKeySet()

    // Guards orbHolders and serializes suppress/resume so a release-to-zero resume can
    // never interleave with another request acquiring (and hiding) the orb.
    private val orbLock = Any()
    private var orbHolders = 0

    fun newRequest(
        timeoutMs: Long,
        frameTimeoutMs: Long,
        onResult: (String) -> Unit,
        resumeOrb: () -> Unit,
        timeoutResult: String,
        stoppedResult: String
    ): Request {
        val request = Request(timeoutMs, frameTimeoutMs, onResult, resumeOrb, timeoutResult, stoppedResult)
        if (stopped.get()) {
            request.abandon(stoppedResult)
            return request
        }
        pending.add(request)
        request.armTimeout()
        if (stopped.get()) request.abandon(stoppedResult)
        return request
    }

    /** Service is stopping: refuse every pending capture, cancel queued work, stop the thread. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        pending.toList().forEach { it.abandon(it.stoppedResult) }
        executor.shutdownNow()
    }

    inner class Request internal constructor(
        private val timeoutMs: Long,
        private val frameTimeoutMs: Long,
        private val onResult: (String) -> Unit,
        private val resumeOrb: () -> Unit,
        private val timeoutResult: String,
        internal val stoppedResult: String
    ) {
        private val lock = Any()
        private val delivered = AtomicBoolean(false)
        private val abandoned = AtomicBoolean(false)
        private val orbAcquired = AtomicBoolean(false)
        private val orbReleased = AtomicBoolean(false)
        private val cleanupDone = AtomicBoolean(false)
        @Volatile private var started = false
        @Volatile private var future: Future<*>? = null
        @Volatile private var cleanupFrame: (() -> Unit)? = null
        @Volatile private var cancelTimeout: (() -> Unit)? = null
        @Volatile private var cancelFrameTimeout: (() -> Unit)? = null
        private val frameArrived = AtomicBoolean(false)

        fun isAbandoned(): Boolean = abandoned.get()

        /**
         * Takes a hold on the hidden orb and hides it via [suppress], atomically with
         * respect to other requests releasing their holds. Call before starting capture.
         * The hold is released when this request delivers its result; the orb is resumed
         * only when the last hold is released. [suppress] runs on every acquire, even when
         * other holds are already active, so a capture starting after the orb controller's
         * safety timeout revealed the orb during a long processing hides it again; it also
         * refreshes that safety timeout while captures are active.
         */
        fun acquireOrb(suppress: () -> Unit) {
            synchronized(orbLock) {
                // A request that already delivered will never release a hold taken now.
                if (delivered.get() || abandoned.get()) return
                if (!orbAcquired.compareAndSet(false, true)) return
                orbHolders++
                try {
                    suppress()
                } catch (_: Throwable) {
                    // Hiding is best effort; WindowPolicy already allows our own overlay.
                }
                // Armed after suppressing so the deadline is measured from the hide and
                // stays ahead of the orb controller's safety-timeout reveal.
                cancelFrameTimeout = scheduleTimeout(frameTimeoutMs) {
                    if (!frameArrived.get()) abandon(timeoutResult)
                }
            }
        }

        internal fun armTimeout() {
            cancelTimeout = scheduleTimeout(timeoutMs) { abandon(timeoutResult) }
        }

        /** Delivers a refusal that needs no processing (policy, capture failure, ...). */
        fun fail(result: String) {
            deliverOnce(result)
        }

        /**
         * Runs [process] on the background thread. It returns the Base64 payload or null on
         * failure and must release its own bitmaps; [cleanupFrame] releases the frame itself.
         * [finalCheck] runs via [postToMain] after processing and returns a refusal to deliver
         * instead of the image, or null to deliver [successResult]. If the bounded queue is
         * full, [busyResult] is delivered immediately and the frame is cleaned up.
         */
        fun submitProcessing(
            process: () -> String?,
            cleanupFrame: () -> Unit,
            finalCheck: () -> String?,
            successResult: (String) -> String,
            failureResult: String,
            busyResult: String
        ) {
            this.cleanupFrame = cleanupFrame
            frameArrived.set(true)
            try {
                cancelFrameTimeout?.invoke()
            } catch (_: Throwable) {
                // A late frame timeout checks frameArrived and does nothing.
            }
            synchronized(lock) {
                if (abandoned.get() || delivered.get()) {
                    cleanupFrameOnce()
                    return
                }
            }
            val submitted = try {
                executor.submit {
                    synchronized(lock) {
                        if (abandoned.get()) {
                            cleanupFrameOnce()
                            return@submit
                        }
                        started = true
                    }
                    val encoded = try {
                        process()
                    } catch (_: Throwable) {
                        null
                    } finally {
                        cleanupFrameOnce()
                    }
                    postToMain {
                        if (abandoned.get()) return@postToMain
                        if (encoded == null) {
                            deliverOnce(failureResult)
                        } else {
                            val refusal = try {
                                finalCheck()
                            } catch (_: Throwable) {
                                failureResult
                            }
                            deliverOnce(refusal ?: successResult(encoded))
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                cleanupFrameOnce()
                deliverOnce(busyResult)
                return
            }
            future = submitted
            if (abandoned.get()) submitted.cancel(true)
        }

        /**
         * Timeout/stop: deliver [result] once and release this request's orb hold (the orb
         * itself resumes only if no other capture is active). Queued processing is
         * cancelled and its frame cleaned up here; running processing is interrupted, its
         * result discarded, and its frame cleaned up by its own finally.
         */
        internal fun abandon(result: String) {
            val cleanupHere: Boolean
            synchronized(lock) {
                if (!abandoned.compareAndSet(false, true)) return
                cleanupHere = !started
            }
            future?.cancel(true)
            if (cleanupHere) cleanupFrameOnce()
            deliverOnce(result)
        }

        private fun cleanupFrameOnce() {
            // Abandonment can happen before a frame exists; that must not consume the
            // once-guard, or a frame arriving afterwards would never be cleaned up.
            val cleanup = cleanupFrame ?: return
            if (cleanupDone.compareAndSet(false, true)) {
                try {
                    cleanup()
                } catch (_: Throwable) {
                    // Frame cleanup is best effort (see OnceAction).
                }
            }
        }

        private fun releaseOrbHold() {
            synchronized(orbLock) {
                if (!orbAcquired.get() || !orbReleased.compareAndSet(false, true)) return
                orbHolders--
                if (orbHolders == 0) {
                    try {
                        resumeOrb()
                    } catch (_: Throwable) {
                        // The orb controller also has its own safety timeout.
                    }
                }
            }
        }

        private fun deliverOnce(result: String): Boolean {
            if (!delivered.compareAndSet(false, true)) return false
            try {
                cancelTimeout?.invoke()
                cancelFrameTimeout?.invoke()
            } catch (_: Throwable) {
                // A late timeout is harmless: abandon() cannot deliver twice.
            }
            pending.remove(this)
            releaseOrbHold()
            onResult(result)
            return true
        }
    }

    companion object {
        /** One screenshot processing at a time, at most [queueCapacity] more waiting. */
        fun singleThreadExecutor(queueCapacity: Int = 1): ThreadPoolExecutor =
            ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(queueCapacity),
                { runnable -> Thread(runnable, "nabd-screenshot").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy()
            )
    }
}
