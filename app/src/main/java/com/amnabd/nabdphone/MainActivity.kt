package com.amnabd.nabdphone

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var packagesInput: EditText
    private lateinit var bridgeState: TextView
    private lateinit var mcpUrlView: TextView
    private lateinit var clientsCount: TextView
    private lateinit var pairingCodeView: TextView
    private lateinit var pairingStatusView: TextView
    private var cachedCode: String? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshBridgeUi()
            handler.postDelayed(this, 1000)
        }
    }
    private lateinit var clientsContainer: android.widget.LinearLayout
    private lateinit var opsLog: TextView
    private lateinit var toggleBridge: MaterialButton
    private lateinit var togglePause: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Owner decision: no secure-window flag, so the pairing code can be captured in screenshots.
        // Rotate the code after sharing one (NoSecureWindowFlagTest guards against re-adding it silently).
        // The bridge's foreground notification is the visible "running" indicator on 13+.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootScroll)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        statusText = findViewById(R.id.statusText)
        statusDetail = findViewById(R.id.statusDetail)
        packagesInput = findViewById(R.id.packagesInput)
        packagesInput.setText(Prefs.extraSensitive(this).joinToString("\n"))
        findViewById<MaterialSwitch>(R.id.guardSwitch).apply {
            isChecked = Prefs.guardOn(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.prefs(this@MainActivity).edit().putBoolean(Prefs.KEY_GUARD, checked).apply()
            }
        }
        findViewById<MaterialSwitch>(R.id.pauseSwitch).apply {
            isChecked = Prefs.pauseOn(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.prefs(this@MainActivity).edit().putBoolean(Prefs.KEY_PAUSE, checked).apply()
            }
        }
        findViewById<MaterialButton>(R.id.openAccessibility).setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            catch (_: android.content.ActivityNotFoundException) { Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_LONG).show() }
        }
        bridgeState = findViewById(R.id.bridgeState)
        mcpUrlView = findViewById(R.id.mcpUrl)
        mcpUrlView.text = LocalServer.MCP_URL
        clientsCount = findViewById(R.id.clientsCount)
        pairingCodeView = findViewById(R.id.pairingCode)
        pairingStatusView = findViewById(R.id.pairingStatus)
        clientsContainer = findViewById(R.id.clientsContainer)
        opsLog = findViewById(R.id.opsLog)
        toggleBridge = findViewById(R.id.toggleBridge)
        togglePause = findViewById(R.id.togglePause)

        findViewById<MaterialSwitch>(R.id.startOnBootSwitch).apply {
            isChecked = Prefs.startOnBoot(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.prefs(this@MainActivity).edit().putBoolean(Prefs.KEY_START_ON_BOOT, checked).apply()
            }
        }
        findViewById<MaterialSwitch>(R.id.controlIndicatorSwitch).apply {
            isChecked = Prefs.controlIndicatorOn(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.prefs(this@MainActivity).edit().putBoolean(Prefs.KEY_CONTROL_INDICATOR, checked).apply()
            }
        }

        toggleBridge.setOnClickListener {
            if (LocalServer.running) {
                stopService(Intent(this, BridgeService::class.java))
            } else {
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
            }
            refreshBridgeUi()
        }
        togglePause.setOnClickListener {
            val prefs = Prefs.prefs(this)
            if (prefs.getBoolean(Prefs.KEY_PAUSE, false)) {
                // Resume: clear read pause and restart the bridge service.
                prefs.edit().putBoolean(Prefs.KEY_PAUSE, false).apply()
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
            } else {
                // Pause: pause reads and stop the bridge (foreground service Pause action).
                val pauseIntent = Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_PAUSE)
                ContextCompat.startForegroundService(this, pauseIntent)
            }
            refreshBridgeUi()
        }
        findViewById<MaterialButton>(R.id.rotateCode).setOnClickListener {
            val code = PairingStore.generateCode()
            AndroidBridgeBackend(this).issuePairingCode(code, System.currentTimeMillis())
            cachedCode = code
            refreshPairingUi()
        }
        findViewById<MaterialButton>(R.id.copyPairingCode).setOnClickListener {
            val code = cachedCode
            if (code != null && currentPairingSession().state(System.currentTimeMillis()) == PairingSession.State.VALID) {
                copyToClipboard(getString(R.string.pairing_code_label), code, sensitive = true)
            } else {
                Toast.makeText(this, R.string.no_pairing_code, Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.copyMcpUrl).setOnClickListener {
            copyToClipboard(getString(R.string.copy_mcp_url), LocalServer.MCP_URL)
        }
        findViewById<MaterialButton>(R.id.shareMcpUrl).setOnClickListener {
            try {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, LocalServer.MCP_URL)
                }
                startActivity(Intent.createChooser(send, null))
            } catch (_: android.content.ActivityNotFoundException) {
                Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.copySetupPrompt).setOnClickListener {
            copyToClipboard(getString(R.string.copy_setup_prompt), getString(R.string.setup_prompt))
        }
        findViewById<MaterialButton>(R.id.savePackages).setOnClickListener {
            val list = PackageList.parse(packagesInput.text.toString())
            if (PackageList.invalid(list).isNotEmpty()) {
                packagesInput.error = getString(R.string.packages_invalid)
            } else {
                Prefs.prefs(this).edit().putString(Prefs.KEY_EXTRA_SENSITIVE, list.joinToString(",")).apply()
                packagesInput.setText(list.joinToString("\n"))
                Toast.makeText(this, R.string.packages_saved, Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.revokeAllButton).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.revoke_all_title)
                .setMessage(R.string.revoke_all_message)
                .setPositiveButton(R.string.revoke_all_button) { _, _ ->
                    AndroidBridgeBackend(this).revokeAll()
                    cachedCode = null
                    refreshBridgeUi()
                    refreshClients()
                    Toast.makeText(this, R.string.revoked_all_toast, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(R.string.cancel_button) { _, _ -> }
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        val enabled = isAccessibilityEnabled()
        statusText.setText(if (enabled) R.string.status_on else R.string.status_off)
        statusDetail.setText(if (enabled) R.string.status_on_detail else R.string.status_off_detail)
        loadPairingCode()
        refreshBridgeUi()
        refreshClients()
        refreshOpsLog()
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 1000)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun refreshBridgeUi() {
        val running = LocalServer.running
        bridgeState.text = if (running) "${getString(R.string.bridge_running)} (127.0.0.1:${LocalServer.PORT})"
        else LocalServer.lastError ?: getString(R.string.bridge_stopped)
        toggleBridge.text = getString(if (running) R.string.stop_bridge else R.string.start_bridge)
        togglePause.text = getString(if (Prefs.pauseOn(this)) R.string.resume_action else R.string.pause_action)
        mcpUrlView.text = LocalServer.MCP_URL
        refreshPairingUi()
    }

    private fun loadPairingCode() {
        val wrapped = Prefs.prefs(this).getString(Prefs.KEY_PAIRING_WRAPPED, null)
        cachedCode = wrapped?.let { PairingStore.unwrap(this, it) }
    }

    private fun currentPairingSession(): PairingSession {
        val prefs = Prefs.prefs(this)
        // The server deletes the stored code on first successful use or on Revoke All.
        if (prefs.getString(Prefs.KEY_PAIRING_WRAPPED, null) == null) cachedCode = null
        return PairingSession(cachedCode, prefs.getLong(Prefs.KEY_PAIRING_ISSUED_AT, 0L))
    }

    /** Shows the code only while it is valid, with the time left; otherwise an expired/used status. */
    private fun refreshPairingUi() {
        val session = currentPairingSession()
        val now = System.currentTimeMillis()
        when (session.state(now)) {
            PairingSession.State.VALID -> {
                pairingCodeView.text = cachedCode
                val secs = (session.remainingMs(now) / 1000).coerceAtLeast(0)
                val left = String.format(Locale.ROOT, "%d:%02d", secs / 60, secs % 60)
                pairingStatusView.text = getString(R.string.pairing_status_valid, left)
            }
            PairingSession.State.EXPIRED -> {
                pairingCodeView.text = getString(R.string.pairing_code_hidden)
                pairingStatusView.text = getString(R.string.pairing_status_expired)
            }
            PairingSession.State.NONE -> {
                pairingCodeView.text = getString(R.string.pairing_code_hidden)
                pairingStatusView.text = getString(R.string.pairing_status_none)
            }
        }
    }

    private fun refreshClients() {
        clientsContainer.removeAllViews()
        val clients = AndroidBridgeBackend(this).listClients()
        clientsCount.text = "${getString(R.string.clients_count_label)} ${clients.size}"
        val df = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        for (c in clients) {
            val row = TextView(this)
            row.text = "${c.clientId}\n${getString(R.string.created_label)} ${df.format(java.util.Date(c.createdAtMs))}"
            row.textSize = 14f
            row.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.ink))
            clientsContainer.addView(row)
        }
        if (clients.isEmpty()) {
            val empty = TextView(this)
            empty.text = getString(R.string.no_clients)
            empty.textSize = 14f
            empty.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.muted))
            clientsContainer.addView(empty)
        }
    }

    private fun refreshOpsLog() {
        val arr = OperationLog.get(this)
        if (arr.length() == 0) {
            opsLog.text = getString(R.string.no_operations)
            return
        }
        val sb = StringBuilder()
        val df = java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            sb.append(df.format(java.util.Date(o.optLong("ts", 0))))
            sb.append(" ")
            sb.append(o.optString("tool", ""))
            sb.append(" ")
            sb.append(o.optString("client", ""))
            sb.append(" ")
            sb.append(o.optString("result", ""))
            sb.append("\n")
        }
        opsLog.text = sb.toString()
    }

    private fun copyToClipboard(label: String, text: String, sensitive: Boolean = false) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            // Keeps the code out of clipboard previews and suggestion surfaces.
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        Toast.makeText(this, R.string.copied_toast, Toast.LENGTH_SHORT).show()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val target = ComponentName(this, PhoneAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return enabled.split(':').mapNotNull { ComponentName.unflattenFromString(it) }.any { it == target }
    }
}
