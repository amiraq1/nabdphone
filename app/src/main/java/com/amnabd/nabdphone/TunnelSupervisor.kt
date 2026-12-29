package com.amnabd.nabdphone

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs `libnabdfunnel.so` (the Go/tsnet OAuth + MCP server, shipped as a native library so
 * Android lets us execute it) and mirrors its state. The daemon terminates TLS on the tailnet
 * (or Funnel), serves discovery/OAuth/MCP directly, and talks to the app over an authenticated,
 * HMAC-sealed loopback channel ([AppChannelServer]).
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
    private var channelServer: AppChannelServer? = null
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

    /** Sends an immediate revoke_all command to the running daemon over stdin. */
    @Synchronized
    fun revokeAll() {
        val p = process ?: return
        try {
            p.outputStream.write("{\"cmd\":\"revoke_all\"}\n".toByteArray(Charsets.UTF_8))
            p.outputStream.flush()
        } catch (e: Exception) {
            Log.w(TAG, "revokeAll stdin write failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Resets only the tsnet node state directory (`filesDir/tsnet-state`).
     * Preserves OAuth clients and tokens (`daemon-oauth.json` and `PersistentOAuthStore`).
     */
    @Synchronized
    fun resetState(ctx: Context) {
        stop()
        val stateDir = File(ctx.applicationContext.filesDir, "tsnet-state")
        if (stateDir.exists()) {
            stateDir.deleteRecursively()
        }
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
        channelServer?.stop()
        channelServer = null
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

        val secret = ProxySecret.generate()
        val backend = AndroidBridgeBackend(ctx)
        val chServer = AppChannelServer(
            channelSecret = secret,
            backend = backend,
            approveSession = { code, clientId, now -> backend.approvePairingSession(code, clientId, now) },
            completeSession = { clientId, sessionId -> backend.completePairingSession(clientId, sessionId) },
            controlEnabled = { Prefs.controlEnabled(ctx) },
            allowControlInFunnel = { Prefs.allowControlInFunnel(ctx) },
            freeControl = { Prefs.freeControlOn(ctx) },
            revokedEpoch = { Prefs.daemonRevokedEpoch(ctx) }
        )
        val channelPort = try {
            chServer.start()
        } catch (e: Exception) {
            ProxySecret.clearIfMatches(secret)
            machine.reset(TunnelState.Failed("internal", false, "failed to bind local channel"))
            return
        }

        val pb = ProcessBuilder(binary.absolutePath)
        pb.environment().apply {
            clear() // nothing inherited: the helper gets only what it needs
            put("NABD_TS_MODE", mode.key)
            put("NABD_TS_HOSTNAME", hostname)
            put("NABD_TS_STATE_DIR", stateDir.absolutePath)
            put("NABD_APP_CHANNEL", "127.0.0.1:$channelPort")
            put("NABD_CHANNEL_SECRET", secret)
            put("NABD_OAUTH_STATE_FILE", DaemonOAuthState.stateFile(ctx).absolutePath)
            put("HOME", ctx.filesDir.absolutePath)
            put("TMPDIR", ctx.cacheDir.absolutePath)
            put("NABD_DNS_SERVERS", DnsServers.forEnvironment(ctx))
            if (snapshot.isNotEmpty()) put("NABD_ANDROID_NETWORK", snapshot)
            keyState.key?.let { put("NABD_TS_AUTHKEY", it) }
        }
        val p = try {
            pb.start()
        } catch (e: Exception) {
            chServer.stop()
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
                chServer.stop()
                ProxySecret.clearIfMatches(secret)
                return
            }
            process = p
            channelServer = chServer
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
            chServer.stop()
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
            if (channelServer === chServer) channelServer = null
        }
    }
}
