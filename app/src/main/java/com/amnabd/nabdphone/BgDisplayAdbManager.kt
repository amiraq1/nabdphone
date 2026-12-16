package com.amnabd.nabdphone

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.Calendar
import java.util.Date
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.security.auth.x500.X500Principal

/**
 * Manages on-device Wireless debugging pairing (mDNS + SPAKE2 + AndroidKeyStore TLS)
 * and the fixed-surface BgDisplayHelper lifecycle.
 *
 * Security invariants:
 * - Pairing code and Keystore private key material are never logged or persisted in plaintext.
 * - Helper dex is SHA-256 verified on-device (chmod 600) before exec.
 * - Per-start random helper token is passed via stdin only, never argv.
 */
internal class BgDisplayAdbManager private constructor() : AbsAdbConnectionManager() {

    interface PairingDiscoveryListener {
        fun onPairingServiceFound(host: String, port: Int)
        fun onDiscoveryError(message: String)
    }

    private val privateKey: PrivateKey
    private val certificate: Certificate

    @Volatile
    private var sessionToken: String? = null

    init {
        api = Build.VERSION.SDK_INT
        setTimeout(10, TimeUnit.SECONDS)
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(KEY_ALIAS)) {
            generateKeyPairInKeystore()
        }
        privateKey = ks.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: throw IllegalStateException("AndroidKeyStore private key missing")
        certificate = ks.getCertificate(KEY_ALIAS)
            ?: throw IllegalStateException("AndroidKeyStore certificate missing")
    }

    override fun getPrivateKey(): PrivateKey = privateKey

    override fun getCertificate(): Certificate = certificate

    override fun getDeviceName(): String = "NabdPhone"

    fun keystoreAuditSummary(): String = try {
        val encodedNull = privateKey.encoded == null
        val kf = KeyFactory.getInstance(privateKey.algorithm, ANDROID_KEYSTORE)
        val info = kf.getKeySpec(privateKey, KeyInfo::class.java)
        val secLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) info.securityLevel else -1
        @Suppress("DEPRECATION")
        val insideHw = info.isInsideSecureHardware
        "alias=$KEY_ALIAS algo=${privateKey.algorithm} encodedNull=$encodedNull hw=$insideHw level=$secLevel"
    } catch (t: Throwable) {
        "audit_err=${t.javaClass.simpleName}"
    }

    fun hasActiveWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    @Suppress("DEPRECATION")
    fun startPairingDiscovery(
        context: Context,
        listener: PairingDiscoveryListener,
    ): NsdManager.DiscoveryListener {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val dl = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_adb-tls-pairing")) return
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        listener.onDiscoveryError("resolveFailed=$errorCode")
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress ?: return
                        if (info.port > 0) listener.onPairingServiceFound(host, info.port)
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                listener.onDiscoveryError("startDiscoveryFailed=$errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        nsd.discoverServices(PAIRING_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl)
        return dl
    }

    fun stopDiscovery(context: Context, listener: NsdManager.DiscoveryListener?) {
        if (listener == null) return
        try {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
            nsd.stopServiceDiscovery(listener)
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    fun connectTlsViaNsd(context: Context, timeoutMs: Long): Boolean {
        if (!hasActiveWifi(context)) return false
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val latch = CountDownLatch(1)
        val foundHost = AtomicReference<String?>(null)
        val foundPort = AtomicReference(0)
        val dl = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_adb-tls-connect")) return
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress ?: return
                        if (info.port > 0) {
                            foundHost.compareAndSet(null, host)
                            foundPort.compareAndSet(0, info.port)
                            latch.countDown()
                        }
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                latch.countDown()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        nsd.discoverServices(CONNECT_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl)
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            try {
                nsd.stopServiceDiscovery(dl)
            } catch (_: Throwable) {
            }
        }
        val host = foundHost.get() ?: return false
        val port = foundPort.get()
        if (port <= 0) return false
        return connect(host, port)
    }

    @Synchronized
    private fun runAdbShell(command: String): String {
        if (!isConnected) throw IOException("ADB not connected")
        openStream("shell:$command").use { stream ->
            val input = stream.openInputStream()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n == -1) break
                    out.write(buf, 0, n)
                }
            } catch (e: IOException) {
                if (e.message?.contains("Stream closed") != true) throw e
            }
            return out.toString("UTF-8").trim()
        }
    }

    @Synchronized
    fun pushAndVerifyHelperDex(context: Context) {
        val dexBytes = context.assets.open(HELPER_ASSET_NAME).use { it.readBytes() }
        val expectedSha = BgDisplayIntegrity.sha256Hex(dexBytes)
        val b64 = Base64.encodeToString(dexBytes, Base64.NO_WRAP)
        runAdbShell("rm -f $TMP_B64_PATH $HELPER_DEX_PATH")
        val chunk = 2048
        var i = 0
        while (i < b64.length) {
            val end = minOf(b64.length, i + chunk)
            runAdbShell("printf '%s' '${b64.substring(i, end)}' >> $TMP_B64_PATH")
            i = end
        }
        runAdbShell("base64 -d $TMP_B64_PATH > $HELPER_DEX_PATH && chmod 600 $HELPER_DEX_PATH && rm -f $TMP_B64_PATH")
        val shaOut = runAdbShell("sha256sum $HELPER_DEX_PATH")
        if (!BgDisplayIntegrity.verifyDeviceSha256(expectedSha, shaOut)) {
            runAdbShell("rm -f $HELPER_DEX_PATH")
            throw SecurityException("Helper dex SHA-256 verification failed")
        }
    }

    @Synchronized
    fun startHelper(context: Context): String {
        pushAndVerifyHelperDex(context)
        val tok = UUID.randomUUID().toString().replace("-", "")
        sessionToken = tok
        runAdbShell("for p in \$(pgrep -f $HELPER_CLASS); do kill -9 \$p 2>/dev/null; done; true")
        val cmd = "(setsid app_process64 -Djava.class.path=$HELPER_DEX_PATH " +
            "/system/bin $HELPER_CLASS $HELPER_PORT --stdin " +
            ">$HELPER_LOG_PATH 2>&1) <<'TOK_EOF' &\n$tok\nTOK_EOF\nsleep 0.8"
        runAdbShell(cmd)
        val ver = sendHelperCommand("VERSION")
        if (!ver.startsWith("OK version=1")) {
            throw IOException("Helper version handshake failed: $ver")
        }
        Log.i(TAG, "BgDisplayHelper started and handshake OK: $ver")
        return ver
    }

    fun sendHelperCommand(command: String): String {
        require(BgDisplayIntegrity.isAllowedHelperCommand(command)) {
            "Disallowed helper command in Phase 1"
        }
        val tok = sessionToken ?: throw IOException("No active helper session token")
        Socket().use { sock ->
            sock.connect(InetSocketAddress("127.0.0.1", HELPER_PORT), 3000)
            sock.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            val writer = PrintWriter(
                OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8),
                true,
            )
            writer.println("AUTH $tok")
            val authResp = reader.readLine()
            if (authResp == null || !authResp.startsWith("OK")) {
                throw IOException("Helper auth failed: $authResp")
            }
            writer.println(command)
            return reader.readLine() ?: throw IOException("Helper closed connection")
        }
    }

    fun pingHelper(): Boolean = try {
        sessionToken != null && sendHelperCommand("PING") == "OK pong"
    } catch (_: Throwable) {
        false
    }

    @Synchronized
    fun stopHelperAndCleanup(disconnectAdb: Boolean) {
        try {
            if (sessionToken != null) {
                sendHelperCommand("RELEASE")
            }
        } catch (_: Throwable) {
        }
        sessionToken = null
        try {
            if (isConnected) {
                runAdbShell("for p in \$(pgrep -f $HELPER_CLASS); do kill -9 \$p 2>/dev/null; done; rm -f $HELPER_DEX_PATH $HELPER_LOG_PATH $TMP_B64_PATH")
            }
        } catch (_: Throwable) {
        }
        if (disconnectAdb) {
            try {
                disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "NabdBgDisplay"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "nabdphone_bg_adb_tls_v1"
        private const val PAIRING_SERVICE_TYPE = "_adb-tls-pairing._tcp."
        private const val CONNECT_SERVICE_TYPE = "_adb-tls-connect._tcp."
        private const val HELPER_ASSET_NAME = "nabd_bg_display_helper.dex"
        private const val HELPER_DEX_PATH = "/data/local/tmp/nabd_bg_display_helper.dex"
        private const val TMP_B64_PATH = "/data/local/tmp/nabd_bg_display_helper.b64"
        private const val HELPER_LOG_PATH = "/data/local/tmp/nabd_bg_display_helper.log"
        private const val HELPER_CLASS = "com.amnabd.nabdphone.bgdisplay.helper.BgDisplayHelper"
        const val HELPER_PORT = 45679

        @Volatile
        private var instance: BgDisplayAdbManager? = null

        fun getInstance(): BgDisplayAdbManager {
            return instance ?: synchronized(this) {
                instance ?: BgDisplayAdbManager().also { instance = it }
            }
        }

        /**
         * Explicitly deletes the AndroidKeyStore identity alias on unpair so a fresh
         * keypair is generated if the user pairs again later.
         */
        fun deleteKeystoreIdentity() {
            synchronized(this) {
                instance = null
                try {
                    val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                    if (ks.containsAlias(KEY_ALIAS)) {
                        ks.deleteEntry(KEY_ALIAS)
                    }
                } catch (_: Throwable) {
                }
            }
        }

        private fun generateKeyPairInKeystore() {
            val notBefore = Calendar.getInstance()
            val notAfter = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(2048)
                .setDigests(
                    KeyProperties.DIGEST_NONE,
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA512,
                )
                .setSignaturePaddings(
                    KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                    KeyProperties.SIGNATURE_PADDING_RSA_PSS,
                )
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setCertificateSubject(X500Principal("CN=NabdPhone"))
                .setCertificateSerialNumber(BigInteger.ONE)
                .setCertificateNotBefore(notBefore.time)
                .setCertificateNotAfter(Date(notAfter.timeInMillis))
                .build()
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }
    }
}
