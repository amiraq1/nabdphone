package com.amnabd.nabdphone

/**
 * Pure state machine for the opt-in Background Display («الشاشة الخلفية») lifecycle.
 * No Android framework dependencies so it can be thoroughly unit-tested on the JVM.
 */
enum class BgDisplayStatus {
    UNSUPPORTED,
    UNPAIRED,
    PAIRING,
    PAIRED,
    CONNECTED,
    WIFI_REQUIRED,
    HELPER_DOWN,
    ERROR,
}

enum class BgDisplayError {
    NONE,
    WRONG_CODE_OR_PAIRING_FAILED,
    MDNS_TIMEOUT,
    TLS_FAILED,
    HELPER_INTEGRITY_FAILED,
    HELPER_START_FAILED,
    UNKNOWN,
}

data class BgDisplaySnapshot(
    val supported: Boolean,
    val enabled: Boolean,
    val status: BgDisplayStatus,
    val error: BgDisplayError = BgDisplayError.NONE,
    val reconnectAttempt: Int = 0,
    val helperAlive: Boolean = false,
)

class BgDisplayStateMachine(
    initialEnabled: Boolean = false,
    initialPaired: Boolean = false,
    private val supported: Boolean = true,
) {
    private var enabled: Boolean = supported && initialEnabled
    private var paired: Boolean = initialPaired
    private var status: BgDisplayStatus = when {
        !supported -> BgDisplayStatus.UNSUPPORTED
        enabled && paired -> BgDisplayStatus.PAIRED
        else -> BgDisplayStatus.UNPAIRED
    }
    private var error: BgDisplayError = BgDisplayError.NONE
    private var reconnectAttempt: Int = 0
    private var helperAlive: Boolean = false

    fun snapshot(): BgDisplaySnapshot = BgDisplaySnapshot(
        supported = supported,
        enabled = enabled,
        status = status,
        error = error,
        reconnectAttempt = reconnectAttempt,
        helperAlive = helperAlive,
    )

    fun setEnabled(nowEnabled: Boolean): BgDisplaySnapshot {
        if (!supported) return snapshot()
        enabled = nowEnabled
        error = BgDisplayError.NONE
        if (!nowEnabled) {
            helperAlive = false
            reconnectAttempt = 0
            status = if (paired) BgDisplayStatus.PAIRED else BgDisplayStatus.UNPAIRED
        } else {
            status = if (paired) BgDisplayStatus.PAIRED else BgDisplayStatus.UNPAIRED
        }
        return snapshot()
    }

    fun onPairingStarted(): BgDisplaySnapshot {
        if (!supported || !enabled) return snapshot()
        status = BgDisplayStatus.PAIRING
        error = BgDisplayError.NONE
        return snapshot()
    }

    fun onPairingSucceeded(): BgDisplaySnapshot {
        if (!supported || !enabled) return snapshot()
        paired = true
        status = BgDisplayStatus.PAIRED
        reconnectAttempt = 0
        error = BgDisplayError.NONE
        return snapshot()
    }

    fun onPairingFailed(err: BgDisplayError = BgDisplayError.WRONG_CODE_OR_PAIRING_FAILED): BgDisplaySnapshot {
        if (!supported || !enabled) return snapshot()
        status = BgDisplayStatus.ERROR
        error = err
        return snapshot()
    }

    fun onWifiMissing(): BgDisplaySnapshot {
        if (!supported || !enabled) return snapshot()
        helperAlive = false
        status = BgDisplayStatus.WIFI_REQUIRED
        error = BgDisplayError.NONE
        return snapshot()
    }

    fun onConnected(helperRunning: Boolean): BgDisplaySnapshot {
        if (!supported || !enabled) return snapshot()
        paired = true
        reconnectAttempt = 0
        helperAlive = helperRunning
        status = if (helperRunning) BgDisplayStatus.CONNECTED else BgDisplayStatus.HELPER_DOWN
        error = BgDisplayError.NONE
        return snapshot()
    }

    fun onHelperDown(): BgDisplaySnapshot {
        if (!supported || !enabled) return snapshot()
        helperAlive = false
        status = BgDisplayStatus.HELPER_DOWN
        error = BgDisplayError.NONE
        return snapshot()
    }

    fun onReconnectFailed(err: BgDisplayError): BgDisplaySnapshot {
        if (!supported || !enabled) return snapshot()
        helperAlive = false
        reconnectAttempt += 1
        status = BgDisplayStatus.ERROR
        error = err
        return snapshot()
    }

    fun onUnpaired(): BgDisplaySnapshot {
        if (!supported) return snapshot()
        paired = false
        helperAlive = false
        reconnectAttempt = 0
        error = BgDisplayError.NONE
        status = BgDisplayStatus.UNPAIRED
        return snapshot()
    }

    companion object {
        const val MIN_SUPPORTED_SDK = 30
        private const val BASE_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 30_000L

        fun isSupportedSdk(sdkInt: Int): Boolean = sdkInt >= MIN_SUPPORTED_SDK

        /** Exponential backoff: 1s, 2s, 4s, 8s, 16s, capped at 30s. */
        fun nextBackoffMs(attempt: Int): Long {
            if (attempt <= 0) return BASE_BACKOFF_MS
            val shift = attempt.coerceAtMost(5)
            return (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
        }
    }
}
