package com.amnabd.nabdphone

import android.content.Context
import android.net.nsd.NsdManager
import android.os.Build
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Coordinates the opt-in Background Display («الشاشة الخلفية») feature.
 * When Prefs.bgDisplayEnabled(ctx) is false or SDK < 30, this controller performs zero background work.
 */
object BgDisplayController {
    private const val TAG = "NabdBgDisplay"

    sealed interface StatusQueryResult {
        data object Disabled : StatusQueryResult
        data object Unsupported : StatusQueryResult
        data class Active(val version: String, val status: String, val keystore: String) : StatusQueryResult
        data class Failed(val error: BgDisplayError) : StatusQueryResult
    }

    private val lock = Any()
    private var machine: BgDisplayStateMachine? = null
    private var executor: ScheduledExecutorService? = null
    private var watchdogRunning = false
    private var pairingListener: NsdManager.DiscoveryListener? = null
    private val listeners = linkedSetOf<(BgDisplaySnapshot) -> Unit>()

    fun snapshot(context: Context): BgDisplaySnapshot {
        synchronized(lock) {
            return getOrInitMachine(context).snapshot()
        }
    }

    fun addListener(context: Context, listener: (BgDisplaySnapshot) -> Unit) {
        val snap: BgDisplaySnapshot
        synchronized(lock) {
            listeners.add(listener)
            snap = getOrInitMachine(context).snapshot()
        }
        listener(snap)
    }

    fun removeListener(listener: (BgDisplaySnapshot) -> Unit) {
        synchronized(lock) {
            listeners.remove(listener)
        }
    }

    private fun getOrInitMachine(context: Context): BgDisplayStateMachine {
        return machine ?: BgDisplayStateMachine(
            initialEnabled = Prefs.bgDisplayEnabled(context),
            initialPaired = Prefs.bgDisplayPaired(context),
            supported = BgDisplayStateMachine.isSupportedSdk(Build.VERSION.SDK_INT),
        ).also { machine = it }
    }

    private fun notifyListeners(snap: BgDisplaySnapshot) {
        val copy = synchronized(lock) { listeners.toList() }
        for (l in copy) l(snap)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val appCtx = context.applicationContext
        if (!BgDisplayStateMachine.isSupportedSdk(Build.VERSION.SDK_INT)) {
            val snap = synchronized(lock) { getOrInitMachine(appCtx).snapshot() }
            notifyListeners(snap)
            return
        }
        Prefs.prefs(appCtx).edit().putBoolean(Prefs.KEY_BG_DISPLAY_ENABLED, enabled).apply()
        val snap = synchronized(lock) {
            getOrInitMachine(appCtx).setEnabled(enabled)
        }
        notifyListeners(snap)
        if (!enabled) {
            stopAll(appCtx, deleteKeystore = false)
        }
    }

    fun startPairingDiscovery(
        context: Context,
        onFound: (host: String, port: Int) -> Unit,
        onError: (BgDisplayError) -> Unit,
    ) {
        val appCtx = context.applicationContext
        if (!BgDisplayStateMachine.isSupportedSdk(Build.VERSION.SDK_INT) ||
            !Prefs.bgDisplayEnabled(appCtx)
        ) {
            return
        }
        stopPairingDiscovery(appCtx)
        ensureExecutor().execute {
            try {
                val mgr = BgDisplayAdbManager.getInstance()
                if (!mgr.hasActiveWifi(appCtx)) {
                    val snap = synchronized(lock) { getOrInitMachine(appCtx).onWifiMissing() }
                    notifyListeners(snap)
                    return@execute
                }
                pairingListener = mgr.startPairingDiscovery(
                    appCtx,
                    object : BgDisplayAdbManager.PairingDiscoveryListener {
                        override fun onPairingServiceFound(host: String, port: Int) {
                            onFound(host, port)
                        }

                        override fun onDiscoveryError(message: String) {
                            onError(BgDisplayError.MDNS_TIMEOUT)
                        }
                    },
                )
            } catch (_: Throwable) {
                onError(BgDisplayError.MDNS_TIMEOUT)
            }
        }
    }

    fun stopPairingDiscovery(context: Context) {
        val appCtx = context.applicationContext
        val dl = synchronized(lock) {
            val prev = pairingListener
            pairingListener = null
            prev
        }
        if (dl != null) {
            try {
                BgDisplayAdbManager.getInstance().stopDiscovery(appCtx, dl)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Pairs with Wireless debugging using [pairingCode] (never logged or persisted),
     * connects over TLS, starts the verified helper, and starts the watchdog.
     */
    fun pairAndConnect(context: Context, host: String, port: Int, pairingCode: String) {
        val appCtx = context.applicationContext
        if (!BgDisplayStateMachine.isSupportedSdk(Build.VERSION.SDK_INT) ||
            !Prefs.bgDisplayEnabled(appCtx)
        ) {
            return
        }
        stopPairingDiscovery(appCtx)
        ensureExecutor().execute {
            val mgr = BgDisplayAdbManager.getInstance()
            if (!mgr.hasActiveWifi(appCtx)) {
                notifyListeners(synchronized(lock) { getOrInitMachine(appCtx).onWifiMissing() })
                return@execute
            }
            notifyListeners(synchronized(lock) { getOrInitMachine(appCtx).onPairingStarted() })
            try {
                val paired = mgr.pair(host, port, pairingCode)
                if (!paired) {
                    notifyListeners(synchronized(lock) {
                        getOrInitMachine(appCtx).onPairingFailed(BgDisplayError.WRONG_CODE_OR_PAIRING_FAILED)
                    })
                    return@execute
                }
                if (!Prefs.bgDisplayEnabled(appCtx)) return@execute
                Prefs.prefs(appCtx).edit().putBoolean(Prefs.KEY_BG_DISPLAY_PAIRED, true).apply()
                notifyListeners(synchronized(lock) { getOrInitMachine(appCtx).onPairingSucceeded() })
                connectAndStartHelperLocked(appCtx)
            } catch (t: Throwable) {
                Log.w(TAG, "Pairing failed: ${t.javaClass.simpleName}")
                val err = when (t) {
                    is SSLException -> BgDisplayError.TLS_FAILED
                    else -> BgDisplayError.WRONG_CODE_OR_PAIRING_FAILED
                }
                notifyListeners(synchronized(lock) {
                    getOrInitMachine(appCtx).onPairingFailed(err)
                })
            }
        }
    }

    fun reconnectAndStartHelper(context: Context) {
        val appCtx = context.applicationContext
        if (!BgDisplayStateMachine.isSupportedSdk(Build.VERSION.SDK_INT) ||
            !Prefs.bgDisplayEnabled(appCtx)
        ) {
            return
        }
        ensureExecutor().execute {
            connectAndStartHelperLocked(appCtx)
        }
    }

    fun queryHelperStatus(context: Context, onResult: (StatusQueryResult) -> Unit) {
        val appCtx = context.applicationContext
        if (!BgDisplayStateMachine.isSupportedSdk(Build.VERSION.SDK_INT)) {
            onResult(StatusQueryResult.Unsupported)
            return
        }
        if (!Prefs.bgDisplayEnabled(appCtx)) {
            onResult(StatusQueryResult.Disabled)
            return
        }
        ensureExecutor().execute {
            try {
                val mgr = BgDisplayAdbManager.getInstance()
                val ver = mgr.sendHelperCommand("VERSION")
                val status = mgr.sendHelperCommand("STATUS")
                val audit = mgr.keystoreAuditSummary()
                onResult(StatusQueryResult.Active(ver, status, audit))
            } catch (_: Throwable) {
                onResult(StatusQueryResult.Failed(BgDisplayError.HELPER_START_FAILED))
            }
        }
    }

    fun markUnpaired(context: Context) {
        val appCtx = context.applicationContext
        Prefs.prefs(appCtx).edit().putBoolean(Prefs.KEY_BG_DISPLAY_PAIRED, false).apply()
        stopAll(appCtx, deleteKeystore = true)
        val snap = synchronized(lock) { getOrInitMachine(appCtx).onUnpaired() }
        notifyListeners(snap)
    }

    private fun connectAndStartHelperLocked(appCtx: Context) {
        if (!Prefs.bgDisplayEnabled(appCtx)) return
        val mgr = BgDisplayAdbManager.getInstance()
        if (!mgr.hasActiveWifi(appCtx)) {
            notifyListeners(synchronized(lock) { getOrInitMachine(appCtx).onWifiMissing() })
            return
        }
        try {
            val connected = mgr.isConnected || mgr.connectTlsViaNsd(appCtx, 8000)
            if (!Prefs.bgDisplayEnabled(appCtx)) {
                mgr.stopHelperAndCleanup(disconnectAdb = true)
                return
            }
            if (!connected) {
                notifyListeners(synchronized(lock) {
                    getOrInitMachine(appCtx).onReconnectFailed(BgDisplayError.MDNS_TIMEOUT)
                })
                return
            }
            Prefs.prefs(appCtx).edit().putBoolean(Prefs.KEY_BG_DISPLAY_PAIRED, true).apply()
            mgr.startHelper(appCtx)
            if (!Prefs.bgDisplayEnabled(appCtx)) {
                mgr.stopHelperAndCleanup(disconnectAdb = true)
                return
            }
            notifyListeners(synchronized(lock) { getOrInitMachine(appCtx).onConnected(true) })
            startWatchdogIfNeeded(appCtx)
        } catch (t: Throwable) {
            Log.w(TAG, "Connect/helper start failed: ${t.javaClass.simpleName}")
            val err = when (t) {
                is SecurityException -> BgDisplayError.HELPER_INTEGRITY_FAILED
                is SSLException -> BgDisplayError.TLS_FAILED
                else -> BgDisplayError.HELPER_START_FAILED
            }
            notifyListeners(synchronized(lock) {
                getOrInitMachine(appCtx).onReconnectFailed(err)
            })
        }
    }

    private fun startWatchdogIfNeeded(appCtx: Context) {
        val exec = ensureExecutor()
        synchronized(lock) {
            if (watchdogRunning) return
            watchdogRunning = true
        }
        exec.scheduleWithFixedDelay({
            if (!Prefs.bgDisplayEnabled(appCtx)) return@scheduleWithFixedDelay
            val mgr = BgDisplayAdbManager.getInstance()
            if (mgr.pingHelper()) return@scheduleWithFixedDelay
            val attempt = synchronized(lock) {
                getOrInitMachine(appCtx).onHelperDown().also { notifyListeners(it) }
                    .reconnectAttempt
            }
            val delay = BgDisplayStateMachine.nextBackoffMs(attempt)
            try {
                Thread.sleep(delay.coerceAtMost(5000L))
            } catch (_: InterruptedException) {
                return@scheduleWithFixedDelay
            }
            if (Prefs.bgDisplayEnabled(appCtx)) {
                connectAndStartHelperLocked(appCtx)
            }
        }, 3, 3, TimeUnit.SECONDS)
    }

    private fun stopAll(appCtx: Context, deleteKeystore: Boolean) {
        stopPairingDiscovery(appCtx)
        val oldExec = synchronized(lock) {
            watchdogRunning = false
            val e = executor
            executor = null
            e
        }
        Executors.newSingleThreadExecutor().execute {
            try {
                BgDisplayAdbManager.getInstance().stopHelperAndCleanup(disconnectAdb = true)
            } catch (_: Throwable) {
            }
            if (deleteKeystore) {
                BgDisplayAdbManager.deleteKeystoreIdentity()
            }
            oldExec?.shutdownNow()
        }
    }

    private fun ensureExecutor(): ScheduledExecutorService = synchronized(lock) {
        executor?.takeIf { !it.isShutdown } ?: Executors.newSingleThreadScheduledExecutor().also {
            executor = it
        }
    }
}
