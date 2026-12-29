package com.amnabd.nabdphone

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs `libnabdfunnel.so` (the Go/tsnet helper, shipped as a native library so Android lets us
 * execute it) and mirrors its state. The helper is a reverse proxy: it terminates TLS on the
 * tailnet (or Funnel) and forwards to 127.0.0.1:8765 with the per-run [ProxySecret].
 *
 * - Stopping closes the helper's stdin (its shutdown signal), then destroys the process.
 * - Transient failures restart with exponential backoff ([RestartPolicy]); fatal ones do not.
 * - A missing binary is a clear, non-fatal-to-the-app state: the bridge keeps working locally.
 */
object TunnelSupervisor {
    private const val LIB_NAME = "libnabdfunnel.so"
    private const val TAG = "NabdTunnel"

    fun interface Listener {
        fun onTunnelState(state: TunnelState)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var state: TunnelState = TunnelState.Stopped
        private set

    private var generation = 0
    private var process: Process? = null
    private var runner: Thread? = null
    private var activeKey: String? = null

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    /** The verified `*.ts.net` name, only while the tunnel reports ready. */
    fun readyHost(): String? = (state as? TunnelState.Ready)?.fqdn

    private fun publish(next: TunnelState) {
        state = next
        Log.i(TAG, describe(next))
        for (l in listeners) {
            try {
                l.onTunnelState(next)
            } catch (e: Exception) {
                Log.w(TAG, "listener error: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun describe(s: TunnelState): String = when (s) {
        TunnelState.Stopped -> "stopped"
        TunnelState.Starting -> "starting"
        is TunnelState.AuthRequired -> "auth_required"
        is TunnelState.Ready -> "ready fqdn=${s.fqdn} mode=${s.mode.key}"
        is TunnelState.Failed -> "failed code=${s.code} fatal=${s.fatal} detail=${s.detail}"
    }

    /** Starts (or restarts, if mode or hostname changed) the helper. No-op for LOCAL_ONLY. */
    @Synchronized
    fun start(ctx: Context, mode: NetMode, hostname: String) {
        if (!mode.external || !NetMode.isValidHostname(hostname)) {
            stop()
            return
        }
        val key = "${mode.key}/$hostname"
        if (activeKey == key && runner?.isAlive == true) return
        stop()
        val appCtx = ctx.applicationContext
        val gen = ++generation
        activeKey = key
        publish(TunnelState.Starting)
        runner = thread(name = "nabd-tunnel", isDaemon = true) { runLoop(gen, appCtx, mode, hostname) }
    }

    @Synchronized
    fun stop() {
        generation++
        activeKey = null
        val p = process
        process = null
        if (p != null) {
            try {
                p.outputStream.close()
            } catch (e: Exception) {
                Log.w(TAG, "close stdin on stop failed: ${e.javaClass.simpleName}")
            }
            if (!waitFor(p, 2_000)) p.destroyForcibly()
        }
        runner?.interrupt()
        runner = null
        ProxySecret.clear()
        if (state != TunnelState.Stopped) publish(TunnelState.Stopped)
    }

    private fun waitFor(p: Process, ms: Long): Boolean = try {
        p.waitFor(ms, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        false
    }

    private fun current(gen: Int) = synchronized(this) { generation == gen }

    private fun runLoop(gen: Int, ctx: Context, mode: NetMode, hostname: String) {
        var attempt = 0
        while (current(gen)) {
            val startedAt = System.currentTimeMillis()
            val machine = TunnelStateMachine(mode)
            runOnce(gen, ctx, mode, hostname, machine)
            if (!current(gen)) return
            val last = machine.onProcessExit()
            publish(last)
            if (last is TunnelState.Failed && last.fatal) return
            if (System.currentTimeMillis() - startedAt >= RestartPolicy.HEALTHY_AFTER_MS) attempt = 0
            try {
                Thread.sleep(RestartPolicy.delayMs(attempt++))
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun runOnce(gen: Int, ctx: Context, mode: NetMode, hostname: String, machine: TunnelStateMachine) {
        val binary = File(ctx.applicationInfo.nativeLibraryDir, LIB_NAME)
        if (!binary.isFile || !binary.canExecute()) {
            machine.reset(TunnelState.Failed("binary_missing", true))
            return
        }
        val stateDir = File(ctx.filesDir, "tsnet-state")
        if ((!stateDir.exists() && !stateDir.mkdirs()) || !stateDir.isDirectory || !stateDir.canWrite()) {
            machine.reset(TunnelState.Failed("state_dir_unwritable", true, "files/tsnet-state is not writable"))
            return
        }
        val keyState = TunnelSecretStore.inspect(ctx)
        if (keyState.unreadable) {
            machine.reset(TunnelState.Failed("authkey_unreadable", true, "stored Tailscale auth key could not be decrypted"))
            return
        }
        val snapshot = AndroidNetwork.forEnvironment(ctx)
        Log.i(TAG, "launch mode=${mode.key} hostname=$hostname authKey=${if (keyState.key != null) "set" else "interactive"} net=${if (snapshot.isNotEmpty()) "snapshot" else "none"}")
        // Captured so this run only ever clears its own secret: a newer run may already have
        // generated (and handed out) a replacement by the time this one exits.
        val secret = ProxySecret.generate()
        val pb = ProcessBuilder(binary.absolutePath)
        pb.environment().apply {
            clear() // nothing inherited: the helper gets only what it needs
            put("NABD_TS_MODE", mode.key)
            put("NABD_TS_HOSTNAME", hostname)
            put("NABD_TS_STATE_DIR", stateDir.absolutePath)
            put("NABD_UPSTREAM", "127.0.0.1:${LocalServer.PORT}")
            put("NABD_PROXY_SECRET", secret)
            put("HOME", ctx.filesDir.absolutePath)
            put("TMPDIR", ctx.cacheDir.absolutePath)
            put("NABD_DNS_SERVERS", DnsServers.forEnvironment(ctx))
            if (snapshot.isNotEmpty()) put("NABD_ANDROID_NETWORK", snapshot)
            keyState.key?.let { put("NABD_TS_AUTHKEY", it) }
        }
        val p = try {
            pb.start()
        } catch (e: Exception) {
            ProxySecret.clearIfMatches(secret)
            machine.reset(TunnelState.Failed("binary_missing", true))
            return
        }
        // stderr is read and thrown away: it must never reach logs, and an undrained pipe would block the helper.
        thread(name = "nabd-tunnel-err", isDaemon = true) {
            try {
                p.errorStream.use { s -> val buf = ByteArray(1024); while (s.read(buf) >= 0) { /* discard */ } }
            } catch (e: Exception) {
                Log.w(TAG, "stderr drain ended: ${e.javaClass.simpleName}")
            }
        }
        synchronized(this) {
            if (generation != gen) {
                p.destroyForcibly()
                ProxySecret.clearIfMatches(secret)
                return
            }
            process = p
        }
        try {
            p.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!current(gen)) break
                    machine.onLine(line)?.let { publish(it) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "stdout read error: ${e.javaClass.simpleName}")
            if (machine.state !is TunnelState.Failed) {
                machine.reset(TunnelState.Failed("internal", false))
            }
        } finally {
            ProxySecret.clearIfMatches(secret)
            if (current(gen) && state is TunnelState.Ready) {
                publish(machine.onProcessExit())
            }
        }
        try {
            p.outputStream.close()
        } catch (e: Exception) {
            Log.w(TAG, "close stdin failed: ${e.javaClass.simpleName}")
        }
        if (!waitFor(p, 2_000)) p.destroyForcibly()
        synchronized(this) {
            if (process === p) process = null
        }
    }
}
