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
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.amnabd.nabdphone.motion.HoldToConfirmHelper
import com.amnabd.nabdphone.motion.Motion
import com.amnabd.nabdphone.motion.MotionPresets
import com.amnabd.nabdphone.motion.SpringAnimator
import com.amnabd.nabdphone.motion.SpringValue
import com.amnabd.nabdphone.motion.StatusPillState
import com.amnabd.nabdphone.motion.statusPillState
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var packagesInput: EditText
    private lateinit var bridgeState: TextView
    private lateinit var mcpUrlView: TextView
    private lateinit var clientsCount: TextView
    private lateinit var statusPill: MaterialCardView
    private lateinit var statusPillDot: View
    private lateinit var statusPillText: TextView
    private lateinit var pairingCodeRow: LinearLayout
    private lateinit var pairingDigits: List<TextView>
    private lateinit var pairingStatusView: TextView
    private lateinit var funnelWarning: TextView
    private lateinit var tunnelStatus: TextView
    private lateinit var tunnelUrl: TextView
    private lateinit var copyTunnelUrl: MaterialButton
    private lateinit var openAuthUrl: MaterialButton
    private var cachedCode: String? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshBridgeUi()
            showPendingApproval()
            handler.postDelayed(this, 1000)
        }
    }
    private lateinit var clientsContainer: android.widget.LinearLayout
    private lateinit var opsLog: TextView
    private lateinit var toggleBridge: MaterialButton
    private lateinit var togglePause: MaterialButton
    private var holdToConfirm: HoldToConfirmHelper? = null
    private val activeAnimators = mutableListOf<SpringAnimator>()
    private val persistentAnimators = mutableListOf<SpringAnimator>()
    private val copyRevertRunnables = mutableMapOf<Int, Runnable>()
    private val staggeredRunnables = mutableListOf<Runnable>()
    private val originalCopyLabels = mutableMapOf<Int, CharSequence>()
    private var lastPillState: StatusPillState? = null
    private var lastRenderedCode: String? = null
    private var lastRenderedValid: Boolean? = null
    private var lastClientIds: List<String>? = null

    private fun registerAnimator(anim: SpringAnimator) {
        activeAnimators.removeAll { !it.isRunning }
        activeAnimators.add(anim)
    }

    private fun registerPersistentAnimator(anim: SpringAnimator) {
        persistentAnimators.add(anim)
    }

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
        statusPill = findViewById(R.id.statusPill)
        statusPillDot = findViewById(R.id.statusPillDot)
        statusPillText = findViewById(R.id.statusPillText)
        statusPillDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
        }
        pairingCodeRow = findViewById(R.id.pairingCodeRow)
        pairingDigits = listOf(
            findViewById(R.id.pairingDigit0),
            findViewById(R.id.pairingDigit1),
            findViewById(R.id.pairingDigit2),
            findViewById(R.id.pairingDigit3),
            findViewById(R.id.pairingDigit4),
            findViewById(R.id.pairingDigit5)
        )
        pairingStatusView = findViewById(R.id.pairingStatus)
        clientsContainer = findViewById(R.id.clientsContainer)
        opsLog = findViewById(R.id.opsLog)
        toggleBridge = findViewById(R.id.toggleBridge)
        togglePause = findViewById(R.id.togglePause)
        Motion.attachPressFeedback(toggleBridge, { Motion.reducedMotion(this) }, ::registerPersistentAnimator)
        Motion.attachPressFeedback(togglePause, { Motion.reducedMotion(this) }, ::registerPersistentAnimator)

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

        findViewById<MaterialSwitch>(R.id.controlEnabledSwitch).apply {
            isChecked = Prefs.controlEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.prefs(this@MainActivity).edit().putBoolean(Prefs.KEY_CONTROL_ENABLED, checked).apply()
                if (!checked) ApprovalGate.queue.cancelAll()
            }
        }
        findViewById<MaterialSwitch>(R.id.approveEachSwitch).apply {
            isChecked = Prefs.approveEachControl(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.prefs(this@MainActivity).edit().putBoolean(Prefs.KEY_APPROVE_EACH, checked).apply()
            }
        }
        findViewById<MaterialButton>(R.id.openNotificationAccess).setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            catch (_: android.content.ActivityNotFoundException) { Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_LONG).show() }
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
                ApprovalGate.queue.cancelAll()
                val pauseIntent = Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_PAUSE)
                ContextCompat.startForegroundService(this, pauseIntent)
            }
            refreshBridgeUi()
        }
        findViewById<MaterialButton>(R.id.rotateCode).setOnClickListener {
            // Opening the window is the only way to make registration and the consent page reachable.
            // The code comes from the shared PairingCodes source: this screen and the verifier read one value.
            val code = AndroidBridgeBackend(this).openPairingWindow(System.currentTimeMillis())
            if (code == null) {
                Toast.makeText(this, R.string.pairing_unavailable, Toast.LENGTH_LONG).show()
            } else {
                cachedCode = code
            }
            refreshPairingUi()
        }
        findViewById<MaterialButton>(R.id.closePairingWindow).setOnClickListener {
            AndroidBridgeBackend(this).closePairingWindow()
            refreshPairingUi()
        }
        setupRemoteAccess()
        val copyCodeBtn = findViewById<MaterialButton>(R.id.copyPairingCode)
        copyCodeBtn.setOnClickListener {
            // Copy what the verifier will accept, not whatever text the view happens to hold.
            val code = AndroidPairingCodes.get(this).current()
            if (code != null && currentPairingSession().state(System.currentTimeMillis()) == PairingSession.State.VALID) {
                copyWithConfirm(copyCodeBtn, getString(R.string.pairing_code_label), code, sensitive = true)
            } else {
                Toast.makeText(this, R.string.no_pairing_code, Toast.LENGTH_SHORT).show()
            }
        }
        val copyUrlBtn = findViewById<MaterialButton>(R.id.copyMcpUrl)
        copyUrlBtn.setOnClickListener {
            copyWithConfirm(copyUrlBtn, getString(R.string.copy_mcp_url), LocalServer.MCP_URL)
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
        val copyPromptBtn = findViewById<MaterialButton>(R.id.copySetupPrompt)
        copyPromptBtn.setOnClickListener {
            copyWithConfirm(copyPromptBtn, getString(R.string.copy_setup_prompt), getString(R.string.setup_prompt))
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
        val revokeBtn = findViewById<MaterialButton>(R.id.revokeAllButton)
        val revokeProgress = findViewById<View>(R.id.revokeAllProgress)
        holdToConfirm = HoldToConfirmHelper(
            button = revokeBtn,
            progressBar = revokeProgress,
            reducedMotion = { Motion.reducedMotion(this) },
            registerAnimator = ::registerAnimator,
            onConfirm = { performRevokeAll() },
            onAccessibleConfirm = { showRevokeConfirmDialog() }
        )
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
        for (r in staggeredRunnables) handler.removeCallbacks(r)
        staggeredRunnables.clear()
        holdToConfirm?.cancel()
        for (a in activeAnimators.toList()) a.cancel()
        activeAnimators.clear()
        for (a in persistentAnimators) a.cancel()
        for ((id, r) in copyRevertRunnables) {
            handler.removeCallbacks(r)
            findViewById<MaterialButton>(id)?.let { btn ->
                originalCopyLabels[id]?.let { orig -> btn.text = orig }
                btn.alpha = 1f
            }
        }
        copyRevertRunnables.clear()
        super.onPause()
    }

    override fun onDestroy() {
        activeAnimators.clear()
        persistentAnimators.clear()
        super.onDestroy()
    }

    private fun performRevokeAll() {
        AndroidBridgeBackend(this).revokeAll()
        cachedCode = null
        refreshBridgeUi()
        refreshClients()
        Toast.makeText(this, R.string.revoked_all_toast, Toast.LENGTH_SHORT).show()
    }

    private fun showRevokeConfirmDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.revoke_all_title)
            .setMessage(R.string.revoke_all_message)
            .setPositiveButton(R.string.revoke_all_button) { _, _ -> performRevokeAll() }
            .setNegativeButton(R.string.cancel_button) { _, _ -> }
            .show()
    }

    private var approvalDialog: AlertDialog? = null
    private var approvalDialogId: String? = null

    /** Shows the oldest pending approval request as a dialog (the notification buttons do the same). */
    private fun showPendingApproval() {
        val req = ApprovalGate.queue.pending().firstOrNull()
        if (req == null) {
            approvalDialog?.dismiss(); approvalDialog = null; approvalDialogId = null
            refreshStatusPill()
            return
        }
        if (approvalDialogId == req.requestId) return
        approvalDialog?.dismiss()
        approvalDialogId = req.requestId
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.approval_dialog_title)
            .setMessage(getString(R.string.approval_text, req.clientName, req.summary))
            .setCancelable(false)
            .setPositiveButton(R.string.approval_approve) { _, _ -> ApprovalGate.queue.decide(req.requestId, true) }
            .setNegativeButton(R.string.approval_deny) { _, _ -> ApprovalGate.queue.decide(req.requestId, false) }
            .show()
        approvalDialog = dialog
        if (!Motion.reducedMotion(this)) {
            dialog.window?.decorView?.let { decor ->
                val s = SpringValue(0.96, MotionPresets.soft).apply { setTarget(1.0) }
                val a = SpringValue(0.0, MotionPresets.soft).apply { setTarget(1.0) }
                decor.scaleX = 0.96f; decor.scaleY = 0.96f; decor.alpha = 0f
                val anim = SpringAnimator(listOf(s, a), onUpdate = {
                    val sv = s.value.toFloat().coerceIn(0.9f, 1.05f)
                    decor.scaleX = sv; decor.scaleY = sv
                    decor.alpha = a.value.toFloat().coerceIn(0f, 1f)
                })
                registerAnimator(anim)
                anim.start()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let {
                Motion.attachPressFeedback(it, { Motion.reducedMotion(this) }, ::registerAnimator)
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.let {
                Motion.attachPressFeedback(it, { Motion.reducedMotion(this) }, ::registerAnimator)
            }
        }
        refreshStatusPill()
    }

    private fun refreshBridgeUi() {
        val running = LocalServer.running
        bridgeState.text = if (running) "${getString(R.string.bridge_running)} (127.0.0.1:${LocalServer.PORT})"
        else LocalServer.lastError ?: getString(R.string.bridge_stopped)
        val reduced = Motion.reducedMotion(this)
        Motion.crossfadeText(
            toggleBridge,
            getString(if (running) R.string.stop_bridge else R.string.start_bridge),
            reduced, ::registerAnimator
        )
        Motion.crossfadeText(
            togglePause,
            getString(if (Prefs.pauseOn(this)) R.string.resume_action else R.string.pause_action),
            reduced, ::registerAnimator
        )
        mcpUrlView.text = LocalServer.MCP_URL
        refreshStatusPill()
        refreshPairingUi()
        refreshTunnelUi()
    }

    private fun refreshStatusPill() {
        val state = statusPillState(
            accessibilityEnabled = isAccessibilityEnabled(),
            bridgeRunning = LocalServer.running,
            paused = Prefs.pauseOn(this),
            approvalPending = ApprovalGate.queue.pending().isNotEmpty()
        )
        if (state == lastPillState) return
        val wasInit = lastPillState != null
        lastPillState = state
        val (textRes, dotColorRes) = when (state) {
            StatusPillState.APPROVAL_PENDING -> R.string.pill_approval_pending to R.color.accent
            StatusPillState.PAUSED -> R.string.pill_paused to R.color.accent
            StatusPillState.ACCESSIBILITY_OFF -> R.string.pill_accessibility_off to R.color.accent
            StatusPillState.BRIDGE_RUNNING -> R.string.pill_bridge_running to R.color.status_connected
            StatusPillState.BRIDGE_STOPPED -> R.string.pill_bridge_stopped to R.color.muted
        }
        (statusPillDot.background as? GradientDrawable)?.setColor(ContextCompat.getColor(this, dotColorRes))
        val newText = getString(textRes)
        val reduced = Motion.reducedMotion(this)
        if (reduced || !wasInit || statusPill.width <= 0) {
            statusPillText.text = newText
            statusPillText.alpha = 1f
            return
        }
        val oldWidth = statusPill.width
        statusPillText.text = newText
        statusPill.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val targetWidth = statusPill.measuredWidth
        if (targetWidth > 0 && targetWidth != oldWidth) {
            val wSpring = SpringValue(oldWidth.toDouble(), MotionPresets.soft).apply { setTarget(targetWidth.toDouble()) }
            val lp = statusPill.layoutParams
            val widthAnim = SpringAnimator(
                wSpring,
                onUpdate = {
                    lp.width = wSpring.value.toInt().coerceAtLeast(1)
                    statusPill.layoutParams = lp
                },
                onEnd = {
                    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                    statusPill.layoutParams = lp
                },
                onCancel = {
                    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                    statusPill.layoutParams = lp
                }
            )
            registerAnimator(widthAnim)
            widthAnim.start()
        }
        val alpha = SpringValue(0.0, MotionPresets.fade).apply { setTarget(1.0) }
        statusPillText.alpha = 0f
        val fadeAnim = SpringAnimator(alpha, onUpdate = {
            statusPillText.alpha = alpha.value.toFloat().coerceIn(0f, 1f)
        })
        registerAnimator(fadeAnim)
        fadeAnim.start()
        if (state == StatusPillState.APPROVAL_PENDING) {
            val pop = SpringValue(0.95, MotionPresets.pop).apply { setTarget(1.0) }
            val popAnim = SpringAnimator(pop, onUpdate = {
                val sv = pop.value.toFloat().coerceIn(0.9f, 1.1f)
                statusPill.scaleX = sv; statusPill.scaleY = sv
            })
            registerAnimator(popAnim)
            popAnim.start()
        }
    }

    private fun setupRemoteAccess() {
        funnelWarning = findViewById(R.id.funnelWarning)
        tunnelStatus = findViewById(R.id.tunnelStatus)
        tunnelUrl = findViewById(R.id.tunnelUrl)
        copyTunnelUrl = findViewById(R.id.copyTunnelUrl)
        openAuthUrl = findViewById(R.id.openAuthUrl)
        val group = findViewById<android.widget.RadioGroup>(R.id.netModeGroup)
        val current = Prefs.netMode(this)
        group.check(
            when (current) {
                NetMode.LOCAL_ONLY -> R.id.modeLocal
                NetMode.TAILNET -> R.id.modeTailnet
                NetMode.FUNNEL -> R.id.modeFunnel
            }
        )
        funnelWarning.visibility = if (current == NetMode.FUNNEL) android.view.View.VISIBLE else android.view.View.GONE
        group.setOnCheckedChangeListener { _, id ->
            val mode = when (id) {
                R.id.modeTailnet -> NetMode.TAILNET
                R.id.modeFunnel -> NetMode.FUNNEL
                else -> NetMode.LOCAL_ONLY
            }
            Prefs.prefs(this).edit().putString(Prefs.KEY_NET_MODE, mode.key).apply()
            funnelWarning.visibility = if (mode == NetMode.FUNNEL) android.view.View.VISIBLE else android.view.View.GONE
            // The tunnel runs inside the bridge service; turning remote access on starts it.
            if (mode.external && !LocalServer.running) {
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
            }
            refreshTunnelUi()
        }
        val hostField = findViewById<EditText>(R.id.tsHostname)
        hostField.setText(Prefs.tsHostname(this))
        findViewById<MaterialButton>(R.id.saveTsHostname).setOnClickListener {
            val name = hostField.text.toString().trim().lowercase()
            if (NetMode.isValidHostname(name)) {
                Prefs.prefs(this).edit().putString(Prefs.KEY_TS_HOSTNAME, name).apply()
                hostField.setText(name)
                hostField.error = null
            } else {
                hostField.error = getString(R.string.ts_hostname_invalid)
            }
        }
        val keyField = findViewById<EditText>(R.id.tsAuthKey)
        findViewById<MaterialButton>(R.id.saveTsAuthKey).setOnClickListener {
            TunnelSecretStore.save(this, keyField.text.toString())
            keyField.setText("")
            Toast.makeText(this, R.string.ts_authkey_saved, Toast.LENGTH_SHORT).show()
            // A running helper already has its environment; restart it so a new/removed key takes effect.
            if (LocalServer.running && Prefs.netMode(this).external) {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_RESTART_TUNNEL)
                )
            }
        }
        copyTunnelUrl.setOnClickListener {
            // The address contains no secret, so it is copied without the sensitive flag.
            TunnelSupervisor.readyHost()?.let { host -> copyWithConfirm(copyTunnelUrl, getString(R.string.copy_mcp_url), "https://$host/mcp") }
        }
        openAuthUrl.setOnClickListener {
            val state = TunnelSupervisor.state
            if (state is TunnelState.AuthRequired) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(state.url)))
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun refreshTunnelUi() {
        val mode = Prefs.netMode(this)
        val state = TunnelSupervisor.state
        copyTunnelUrl.visibility = android.view.View.GONE
        openAuthUrl.visibility = android.view.View.GONE
        tunnelUrl.text = ""
        if (!mode.external) {
            tunnelStatus.setText(R.string.tunnel_state_off)
            return
        }
        when (state) {
            is TunnelState.Ready -> {
                tunnelStatus.setText(R.string.tunnel_state_ready)
                tunnelUrl.text = getString(R.string.tunnel_mcp_url, state.fqdn)
                copyTunnelUrl.visibility = android.view.View.VISIBLE
            }
            is TunnelState.AuthRequired -> {
                tunnelStatus.setText(R.string.tunnel_state_auth)
                openAuthUrl.visibility = android.view.View.VISIBLE
            }
            is TunnelState.Failed -> {
                val reason = when (state.code) {
                    "binary_missing" -> R.string.tunnel_error_binary_missing
                    "auth_failed" -> R.string.tunnel_error_auth_failed
                    "bad_config", "mode_mismatch" -> R.string.tunnel_error_bad_config
                    "state_dir_unwritable" -> R.string.tunnel_error_state_dir
                    "authkey_unreadable" -> R.string.tunnel_error_authkey_unreadable
                    "network_setup" -> R.string.tunnel_error_network_setup
                    "funnel_disabled" -> R.string.tunnel_error_funnel_disabled
                    "https_disabled" -> R.string.tunnel_error_https_disabled
                    else -> R.string.tunnel_error_other
                }
                val summary = getString(R.string.tunnel_state_failed, getString(reason))
                tunnelStatus.text = if (state.detail.isBlank()) summary
                else getString(R.string.tunnel_state_failed_detail, summary, state.detail)
            }
            else -> tunnelStatus.setText(R.string.tunnel_state_starting)
        }
    }

    private fun loadPairingCode() {
        cachedCode = AndroidPairingCodes.get(this).current()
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
        val windowOpen = PairingWindowController(PrefsWindowStore(this)).isOpen(now, Prefs.pauseOn(this))
        when (if (windowOpen) session.state(now) else if (session.state(now) == PairingSession.State.NONE) PairingSession.State.NONE else PairingSession.State.EXPIRED) {
            PairingSession.State.VALID -> {
                renderPairingDigits(cachedCode, valid = true)
                val secs = (session.remainingMs(now) / 1000).coerceAtLeast(0)
                val left = String.format(Locale.ROOT, "%d:%02d", secs / 60, secs % 60)
                pairingStatusView.text = getString(R.string.pairing_status_valid, left)
            }
            PairingSession.State.EXPIRED -> {
                renderPairingDigits(null, valid = false)
                pairingStatusView.text = getString(R.string.pairing_status_expired)
            }
            PairingSession.State.NONE -> {
                renderPairingDigits(null, valid = false)
                pairingStatusView.text = getString(R.string.pairing_status_none)
            }
        }
    }

    private fun renderPairingDigits(code: String?, valid: Boolean) {
        val reduced = Motion.reducedMotion(this)
        if (valid && code != null && code.length == 6) {
            pairingCodeRow.contentDescription = getString(R.string.pairing_code_a11y, code)
            val changed = lastRenderedValid != true || lastRenderedCode != code
            lastRenderedValid = true
            lastRenderedCode = code
            val dyStart = 18f * resources.displayMetrics.density
            for (i in 0 until 6) {
                val cell = pairingDigits[i]
                val digit = code[i].toString()
                cell.text = digit
                if (changed && !reduced) {
                    cell.translationY = dyStart
                    cell.alpha = 0f
                    val startDelay = i * 35L
                    val ty = SpringValue(dyStart.toDouble(), MotionPresets.settle).apply { setTarget(0.0) }
                    val alpha = SpringValue(0.0, MotionPresets.settle).apply { setTarget(1.0) }
                    val anim = SpringAnimator(listOf(ty, alpha), onUpdate = {
                        cell.translationY = ty.value.toFloat()
                        cell.alpha = alpha.value.toFloat().coerceIn(0f, 1f)
                    })
                    registerAnimator(anim)
                    val r = Runnable { if (!isFinishing && !isDestroyed) anim.start() }
                    staggeredRunnables.add(r)
                    handler.postDelayed(r, startDelay)
                } else {
                    cell.translationY = 0f
                    cell.alpha = 1f
                }
            }
        } else {
            pairingCodeRow.contentDescription = getString(R.string.pairing_code_hidden_a11y)
            val changed = lastRenderedValid != false
            lastRenderedValid = false
            lastRenderedCode = null
            for (cell in pairingDigits) {
                if (changed && !reduced) {
                    Motion.crossfadeText(cell, "•", reduced = false, ::registerAnimator)
                } else {
                    cell.text = "•"
                    cell.alpha = 1f
                }
                cell.translationY = 0f
            }
        }
    }

    private fun refreshClients() {
        clientsContainer.removeAllViews()
        val clients = AndroidBridgeBackend(this).listClients()
        clientsCount.text = getString(R.string.clients_count_line, getString(R.string.clients_count_label), clients.size)
        val ids = clients.map { it.clientId }
        val animateRows = ids != lastClientIds && !Motion.reducedMotion(this)
        lastClientIds = ids
        val df = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        val dyStart = 12f * resources.displayMetrics.density
        for ((index, c) in clients.withIndex()) {
            val row = TextView(this)
            row.text = getString(R.string.client_row, c.clientId, getString(R.string.created_label), df.format(java.util.Date(c.createdAtMs)))
            row.textSize = 14f
            row.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.ink))
            clientsContainer.addView(row)
            if (animateRows && index < 8) {
                row.alpha = 0f
                row.translationY = dyStart
                val a = SpringValue(0.0, MotionPresets.soft).apply { setTarget(1.0) }
                val ty = SpringValue(dyStart.toDouble(), MotionPresets.soft).apply { setTarget(0.0) }
                val anim = SpringAnimator(listOf(a, ty), onUpdate = {
                    row.alpha = a.value.toFloat().coerceIn(0f, 1f)
                    row.translationY = ty.value.toFloat()
                })
                registerAnimator(anim)
                val r = Runnable { if (!isFinishing && !isDestroyed) anim.start() }
                staggeredRunnables.add(r)
                handler.postDelayed(r, index * 45L)
            }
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

    private fun copyWithConfirm(button: MaterialButton, label: String, text: String, sensitive: Boolean = false) {
        try {
            copyToClipboard(label, text, sensitive)
        } catch (_: Exception) {
            return
        }
        val id = button.id
        copyRevertRunnables.remove(id)?.let { handler.removeCallbacks(it) }
        if (!originalCopyLabels.containsKey(id)) {
            originalCopyLabels[id] = button.text
        }
        val reduced = Motion.reducedMotion(this)
        Motion.crossfadeText(button, getString(R.string.copied_inline), reduced, ::registerAnimator)
        if (!reduced) {
            val pop = SpringValue(0.96, MotionPresets.pop).apply { setTarget(1.0) }
            val popAnim = SpringAnimator(pop, onUpdate = {
                val sv = pop.value.toFloat().coerceIn(0.9f, 1.1f)
                button.scaleX = sv; button.scaleY = sv
            })
            registerAnimator(popAnim)
            popAnim.start()
        }
        val revert = Runnable {
            copyRevertRunnables.remove(id)
            val orig = originalCopyLabels[id] ?: return@Runnable
            Motion.crossfadeText(button, orig, Motion.reducedMotion(this), ::registerAnimator)
        }
        copyRevertRunnables[id] = revert
        handler.postDelayed(revert, 1600L)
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
    }

    private fun isAccessibilityEnabled(): Boolean {
        val target = ComponentName(this, PhoneAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return enabled.split(':').mapNotNull { ComponentName.unflattenFromString(it) }.any { it == target }
    }
}
