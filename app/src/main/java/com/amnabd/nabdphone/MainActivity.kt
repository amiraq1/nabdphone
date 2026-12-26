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
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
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
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.slider.Slider

import java.util.Locale

import kotlin.math.roundToInt

/** Strings + semantic color for each of the five hero states. */
private data class HeroUi(
    val title: Int,
    val subtitle: Int,
    val action: Int,
    val color: Int
)

class MainActivity : AppCompatActivity() {
    // ---- Layout bindings ----
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var homeScroll: View
    private lateinit var connectScroll: View
    private lateinit var protectionScroll: View
    private lateinit var logScroll: View

    // Home
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var heroCard: MaterialCardView
    private lateinit var heroDot: View
    private lateinit var heroTitle: TextView
    private lateinit var heroSubtitle: TextView
    private lateinit var heroAction: MaterialButton
    private lateinit var setupChecklistCard: MaterialCardView
    private lateinit var setupProgressText: TextView
    private lateinit var setupProgressBar: LinearProgressIndicator
    private lateinit var stepServiceCheck: TextView
    private lateinit var stepServiceLabel: TextView
    private lateinit var stepServiceAction: MaterialButton
    private lateinit var stepBridgeCheck: TextView
    private lateinit var stepBridgeLabel: TextView
    private lateinit var stepBridgeAction: MaterialButton
    private lateinit var stepPairCheck: TextView
    private lateinit var stepPairLabel: TextView
    private lateinit var stepPairAction: MaterialButton
    private lateinit var toggleBridge: MaterialButton
    private lateinit var togglePause: MaterialButton
    private lateinit var bridgeState: TextView
    private lateinit var clientsCount: TextView
    private lateinit var clientsCard: MaterialCardView

    // Connect
    private lateinit var pairingCodeView: TextView
    private lateinit var pairingStatusView: TextView
    private lateinit var copyPairingCode: MaterialButton
    private lateinit var rotateCode: MaterialButton
    private lateinit var copySetupPrompt: MaterialButton
    private lateinit var mcpUrlView: TextView
    private lateinit var copyMcpUrl: MaterialButton
    private lateinit var shareMcpUrl: MaterialButton

    // Protection
    private lateinit var guardSwitch: MaterialSwitch
    private lateinit var pauseSwitch: MaterialSwitch
    private lateinit var controlEnabledSwitch: MaterialSwitch
    private lateinit var controlEnabledDetail: TextView
    private lateinit var controlIndicatorSwitch: MaterialSwitch
    private lateinit var startOnBootSwitch: MaterialSwitch
    private lateinit var packagesChips: ChipGroup
    private lateinit var packagesEmpty: TextView
    private lateinit var packageInput: EditText
    private lateinit var addPackage: MaterialButton
    private lateinit var clientsContainer: android.widget.LinearLayout
    private lateinit var clientsEmpty: TextView
    private lateinit var revokeAllButton: MaterialButton
    private lateinit var revokeAllProgress: View
    private lateinit var remoteHeader: View
    private lateinit var remoteSummary: TextView
    private lateinit var remoteChevron: ImageView
    private lateinit var remoteContent: View
    private lateinit var netModeGroup: RadioGroup
    private lateinit var funnelWarning: TextView
    private lateinit var tsHostname: EditText
    private lateinit var tsAuthKey: EditText
    private lateinit var tunnelStatus: TextView
    private lateinit var tunnelUrl: TextView
    private lateinit var copyTunnelUrl: MaterialButton
    private lateinit var openAuthUrl: MaterialButton

    // Log
    private lateinit var logFilterGroup: ChipGroup
    private lateinit var logContainer: android.widget.LinearLayout
    private lateinit var logEmpty: View
    private lateinit var logEmptyTitle: TextView
    private lateinit var logEmptyDetail: TextView
    private lateinit var logEmptyAction: MaterialButton

    // Onboarding
    private lateinit var onboardingRoot: View
    private lateinit var onboardingMascot: OnboardingMascotView
    private lateinit var onboardingBubble: TextView
    private lateinit var onboardingWelcomeTitle: TextView
    private lateinit var onboardingWelcomeSub: TextView
    private lateinit var onboardingPage1: View
    private lateinit var onboardingPage2: View
    private lateinit var onboardingPage3: View
    private lateinit var onboardingProgress: TextView
    private lateinit var onboardingPrimary: MaterialButton
    private lateinit var onboardingBack: MaterialButton
    private lateinit var onboardingSkip: MaterialButton
    private var onboardingMotion: OnboardingMotionController? = null

    // Status pill
    private lateinit var statusPill: MaterialCardView
    private lateinit var statusPillDot: View
    private lateinit var statusPillText: TextView

    // Smart tools bottom sheet (smart checkup + one-task allow)
    private var smartSheet: BottomSheetDialog? = null
    private var sheetCheckupSummary: TextView? = null
    private var sheetCheckupContainer: android.widget.LinearLayout? = null
    private var sheetCheckupGuidance: TextView? = null
    private var sheetAllowSelected: TextView? = null
    private var sheetDurationGroup: RadioGroup? = null
    private var sheetScopeGroup: RadioGroup? = null
    private var sheetAllowBanner: MaterialCardView? = null
    private var sheetAllowBannerText: TextView? = null
    private var selectedAllowPackage: String? = null
    private var lastAllowActivePackage: String? = null

    // ---- Runtime state (display only; refresh functions stay the source of truth) ----
    private var cachedCode: String? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshBridgeUi()
            refreshControlTimerUi()
            showPendingApproval()
            updateOneTaskBanner()
            handler.postDelayed(this, 1000)
        }
    }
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
    private var lastHeroState: HeroState? = null
    private var lastSetupProgress: SetupProgress? = null
    private var lastChecklistPaused: Boolean? = null
    private var clientCountCache: Int = 0
    private var currentLogFilter = LogPresenter.Filter.ALL
    private var currentTab: Int = R.id.navHome
    private var syncingSwitches = false
    private var suppressNetMode = false
    private var appliedNetMode: NetMode = NetMode.LOCAL_ONLY
    private var onboardingVisible = false
    private var onboardingPage = 0

    private val onboardingBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!onboardingVisible) return
            if (onboardingPage > 0) {
                onboardingPage--
                renderOnboarding()
            } else {
                finishOnboarding()
            }
        }
    }

    private fun registerAnimator(anim: SpringAnimator) {
        activeAnimators.removeAll { !it.isRunning }
        activeAnimators.add(anim)
    }

    private fun registerPersistentAnimator(anim: SpringAnimator) {
        persistentAnimators.add(anim)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootCoordinator)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        bindViews()
        currentTab = savedInstanceState?.getInt(STATE_TAB, R.id.navHome) ?: R.id.navHome
        onboardingVisible = savedInstanceState?.getBoolean(STATE_ONBOARDING_VISIBLE, false) ?: false
        onboardingPage = savedInstanceState?.getInt(STATE_ONBOARDING_PAGE, 0) ?: 0
        onBackPressedDispatcher.addCallback(this, onboardingBackCallback)

        setupScreens()
        setupHome()
        setupConnect()
        setupProtection()
        setupRemoteAccess()
        setupLog()
        setupOnboarding()
    }

    private fun bindViews() {
        bottomNav = findViewById(R.id.bottomNav)
        homeScroll = findViewById(R.id.homeScroll)
        connectScroll = findViewById(R.id.connectScroll)
        protectionScroll = findViewById(R.id.protectionScroll)
        logScroll = findViewById(R.id.logScroll)

        statusText = findViewById(R.id.statusText)
        statusDetail = findViewById(R.id.statusDetail)
        heroCard = findViewById(R.id.heroCard)
        heroDot = findViewById(R.id.heroDot)
        heroTitle = findViewById(R.id.heroTitle)
        heroSubtitle = findViewById(R.id.heroSubtitle)
        heroAction = findViewById(R.id.heroAction)
        setupChecklistCard = findViewById(R.id.setupChecklistCard)
        setupProgressText = findViewById(R.id.setupProgressText)
        setupProgressBar = findViewById(R.id.setupProgressBar)
        stepServiceCheck = findViewById(R.id.stepServiceCheck)
        stepServiceLabel = findViewById(R.id.stepServiceLabel)
        stepServiceAction = findViewById(R.id.stepServiceAction)
        stepBridgeCheck = findViewById(R.id.stepBridgeCheck)
        stepBridgeLabel = findViewById(R.id.stepBridgeLabel)
        stepBridgeAction = findViewById(R.id.stepBridgeAction)
        stepPairCheck = findViewById(R.id.stepPairCheck)
        stepPairLabel = findViewById(R.id.stepPairLabel)
        stepPairAction = findViewById(R.id.stepPairAction)
        toggleBridge = findViewById(R.id.toggleBridge)
        togglePause = findViewById(R.id.togglePause)
        bridgeState = findViewById(R.id.bridgeState)
        clientsCount = findViewById(R.id.clientsCount)
        clientsCard = findViewById(R.id.clientsCard)

        pairingCodeView = findViewById(R.id.pairingCode)
        pairingStatusView = findViewById(R.id.pairingStatus)
        copyPairingCode = findViewById(R.id.copyPairingCode)
        rotateCode = findViewById(R.id.rotateCode)
        copySetupPrompt = findViewById(R.id.copySetupPrompt)
        mcpUrlView = findViewById(R.id.mcpUrl)
        copyMcpUrl = findViewById(R.id.copyMcpUrl)
        shareMcpUrl = findViewById(R.id.shareMcpUrl)

        guardSwitch = findViewById(R.id.guardSwitch)
        pauseSwitch = findViewById(R.id.pauseSwitch)
        controlEnabledSwitch = findViewById(R.id.controlEnabledSwitch)
        controlEnabledDetail = findViewById(R.id.controlEnabledDetail)
        controlIndicatorSwitch = findViewById(R.id.controlIndicatorSwitch)
        startOnBootSwitch = findViewById(R.id.startOnBootSwitch)
        packagesChips = findViewById(R.id.packagesChips)
        packagesEmpty = findViewById(R.id.packagesEmpty)
        packageInput = findViewById(R.id.packageInput)
        addPackage = findViewById(R.id.addPackage)
        clientsContainer = findViewById(R.id.clientsContainer)
        clientsEmpty = findViewById(R.id.clientsEmpty)
        revokeAllButton = findViewById(R.id.revokeAllButton)
        revokeAllProgress = findViewById(R.id.revokeAllProgress)
        remoteHeader = findViewById(R.id.remoteHeader)
        remoteSummary = findViewById(R.id.remoteSummary)
        remoteChevron = findViewById(R.id.remoteChevron)
        remoteContent = findViewById(R.id.remoteContent)
        netModeGroup = findViewById(R.id.netModeGroup)
        funnelWarning = findViewById(R.id.funnelWarning)
        tsHostname = findViewById(R.id.tsHostname)
        tsAuthKey = findViewById(R.id.tsAuthKey)
        tunnelStatus = findViewById(R.id.tunnelStatus)
        tunnelUrl = findViewById(R.id.tunnelUrl)
        copyTunnelUrl = findViewById(R.id.copyTunnelUrl)
        openAuthUrl = findViewById(R.id.openAuthUrl)

        logFilterGroup = findViewById(R.id.logFilterGroup)
        logContainer = findViewById(R.id.logContainer)
        logEmpty = findViewById(R.id.logEmpty)
        logEmptyTitle = findViewById(R.id.logEmptyTitle)
        logEmptyDetail = findViewById(R.id.logEmptyDetail)
        logEmptyAction = findViewById(R.id.logEmptyAction)

        onboardingRoot = findViewById(R.id.onboardingRoot)
        onboardingMascot = findViewById(R.id.onboardingMascot)
        onboardingBubble = findViewById(R.id.onboardingBubble)
        onboardingWelcomeTitle = findViewById(R.id.onboardingWelcomeTitle)
        onboardingWelcomeSub = findViewById(R.id.onboardingWelcomeSub)
        onboardingPage1 = findViewById(R.id.onboardingPage1)
        onboardingPage2 = findViewById(R.id.onboardingPage2)
        onboardingPage3 = findViewById(R.id.onboardingPage3)
        onboardingProgress = findViewById(R.id.onboardingProgress)
        onboardingPrimary = findViewById(R.id.onboardingPrimary)
        onboardingBack = findViewById(R.id.onboardingBack)
        onboardingSkip = findViewById(R.id.onboardingSkip)

        statusPill = findViewById(R.id.statusPill)
        statusPillDot = findViewById(R.id.statusPillDot)
        statusPillText = findViewById(R.id.statusPillText)
    }

    // ---- Screens / bottom navigation ----

    private fun setupScreens() {
        bottomNav.setOnItemSelectedListener { item ->
            currentTab = item.itemId
            showTab(item.itemId)
            true
        }
        bottomNav.selectedItemId = currentTab
    }

    private fun selectTab(itemId: Int) {
        if (bottomNav.selectedItemId != itemId) bottomNav.selectedItemId = itemId else showTab(itemId)
    }

    private fun showTab(itemId: Int) {
        homeScroll.visibility = if (itemId == R.id.navHome) View.VISIBLE else View.GONE
        connectScroll.visibility = if (itemId == R.id.navConnect) View.VISIBLE else View.GONE
        protectionScroll.visibility = if (itemId == R.id.navProtection) View.VISIBLE else View.GONE
        logScroll.visibility = if (itemId == R.id.navLog) View.VISIBLE else View.GONE
        if (itemId == R.id.navLog) refreshOpsLog()
    }

    // ---- Home ----

    private fun setupHome() {
        statusPillDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
        }
        heroDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
        }
        heroAction.setOnClickListener { onHeroAction() }
        stepServiceAction.setOnClickListener { openAccessibilitySettings() }
        stepBridgeAction.setOnClickListener { startBridge() }
        stepPairAction.setOnClickListener { selectTab(R.id.navConnect) }
        clientsCard.setOnClickListener { selectTab(R.id.navProtection) }

        Motion.attachPressFeedback(toggleBridge, { Motion.reducedMotion(this) }, ::registerPersistentAnimator)
        Motion.attachPressFeedback(togglePause, { Motion.reducedMotion(this) }, ::registerPersistentAnimator)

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
                OneTaskAllow.get(this).onPause()
                ApprovalGate.queue.cancelAll()
                val pauseIntent = Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_PAUSE)
                ContextCompat.startForegroundService(this, pauseIntent)
            }
            refreshBridgeUi()
        }
    }

    private fun currentHeroState(): HeroState = heroState(
        accessibilityEnabled = isAccessibilityEnabled(),
        bridgeRunning = LocalServer.running,
        paused = Prefs.pauseOn(this),
        remoteMode = Prefs.netMode(this).external
    )

    private fun onHeroAction() {
        when (currentHeroState()) {
            HeroState.NOT_READY -> openAccessibilitySettings()
            HeroState.READY -> startBridge()
            HeroState.RUNNING -> selectTab(R.id.navConnect)
            HeroState.PAUSED -> resumeFromPause()
            HeroState.REMOTE -> {
                selectTab(R.id.navProtection)
                expandRemote(true)
            }
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: android.content.ActivityNotFoundException) {
            showMessage(getString(R.string.settings_unavailable))
        }
    }

    private fun startBridge() {
        if (!LocalServer.running) {
            ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
        }
        refreshBridgeUi()
    }

    private fun resumeFromPause() {
        val prefs = Prefs.prefs(this)
        if (prefs.getBoolean(Prefs.KEY_PAUSE, false)) {
            prefs.edit().putBoolean(Prefs.KEY_PAUSE, false).apply()
            ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
        }
        refreshBridgeUi()
    }

    /** Recomputes the hero state and the setup checklist from the same sources the refresh functions read. */
    private fun refreshHomeUi() {
        val a11y = isAccessibilityEnabled()
        val running = LocalServer.running
        val paused = Prefs.pauseOn(this)
        val remote = Prefs.netMode(this).external
        val state = heroState(a11y, running, paused, remote)
        if (state != lastHeroState) {
            lastHeroState = state
            applyHeroState(state)
        }
        val progress = setupProgress(a11y, running, paused, clientCountCache)
        if (progress != lastSetupProgress || paused != lastChecklistPaused) {
            lastSetupProgress = progress
            lastChecklistPaused = paused
            renderChecklist(progress, paused)
        }
    }

    private fun applyHeroState(state: HeroState) {
        val ui = when (state) {
            HeroState.NOT_READY -> HeroUi(R.string.hero_not_ready_title, R.string.hero_not_ready_sub, R.string.hero_not_ready_action, R.color.accent)
            HeroState.READY -> HeroUi(R.string.hero_ready_title, R.string.hero_ready_sub, R.string.hero_ready_action, R.color.ink)
            HeroState.RUNNING -> HeroUi(R.string.hero_running_title, R.string.hero_running_sub, R.string.hero_running_action, R.color.status_connected)
            HeroState.PAUSED -> HeroUi(R.string.hero_paused_title, R.string.hero_paused_sub, R.string.hero_paused_action, R.color.accent)
            HeroState.REMOTE -> HeroUi(R.string.hero_remote_title, R.string.hero_remote_sub, R.string.hero_remote_action, R.color.status_connected)
        }
        val color = ContextCompat.getColor(this, ui.color)
        heroTitle.setText(ui.title)
        heroSubtitle.setText(ui.subtitle)
        heroAction.setText(ui.action)
        heroCard.strokeColor = color
        (heroDot.background as? GradientDrawable)?.setColor(color)
    }

    private fun renderChecklist(progress: SetupProgress, paused: Boolean) {
        val visible = shouldShowChecklist(progress, paused)
        setupChecklistCard.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        setupProgressText.text = getString(R.string.setup_progress, progress.completedCount, progress.total)
        setupProgressBar.setProgressCompat(progress.completedCount, !Motion.reducedMotion(this))
        renderStep(stepServiceCheck, stepServiceLabel, stepServiceAction, 1, progress.serviceEnabled, R.string.setup_step_service)
        renderStep(stepBridgeCheck, stepBridgeLabel, stepBridgeAction, 2, progress.bridgeReady, R.string.setup_step_bridge)
        renderStep(stepPairCheck, stepPairLabel, stepPairAction, 3, progress.clientPaired, R.string.setup_step_pair)
    }

    private fun renderStep(
        check: TextView,
        label: TextView,
        action: MaterialButton,
        number: Int,
        done: Boolean,
        labelRes: Int
    ) {
        val accent = ContextCompat.getColor(this, R.color.accent)
        val stroke = ContextCompat.getColor(this, R.color.stroke)
        val card = ContextCompat.getColor(this, R.color.card)
        val ink = ContextCompat.getColor(this, R.color.ink)
        check.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (done) {
                setColor(accent)
            } else {
                setColor(card)
                setStroke(dp(2), stroke)
            }
        }
        check.text = if (done) getString(R.string.step_done_mark) else number.toString()
        check.setTextColor(if (done) card else ink)
        val labelText = getString(labelRes)
        label.text = labelText
        label.contentDescription = getString(
            if (done) R.string.setup_step_done_a11y else R.string.setup_step_pending_a11y,
            labelText
        )
        action.visibility = if (done) View.GONE else View.VISIBLE
    }

    // ---- Connect ----

    private fun setupConnect() {
        mcpUrlView.text = LocalServer.MCP_URL
        rotateCode.setOnClickListener {
            // Opening the window is the only way to make registration and the consent page reachable.
            // The code comes from the shared PairingCodes source: this screen and the verifier read one value.
            val code = AndroidBridgeBackend(this).openPairingWindow(System.currentTimeMillis())
            if (code == null) {
                showMessage(getString(R.string.pairing_unavailable), getString(R.string.pairing_open_button)) {
                    rotateCode.performClick()
                }
            } else {
                cachedCode = code
                showMessage(getString(R.string.pairing_new_code_created))
            }
            refreshPairingUi()
        }
        findViewById<MaterialButton>(R.id.closePairingWindow).setOnClickListener {
            AndroidBridgeBackend(this).closePairingWindow()
            refreshPairingUi()
            refreshHomeUi()
        }
        copyPairingCode.setOnClickListener {
            // Copy what the verifier will accept, not whatever text the view happens to hold.
            val code = AndroidPairingCodes.get(this).current()
            if (code != null && currentPairingSession().state(System.currentTimeMillis()) == PairingSession.State.VALID) {
                copyWithConfirm(copyPairingCode, getString(R.string.pairing_code_label), code, sensitive = true)
            } else {
                showMessage(getString(R.string.no_pairing_code), getString(R.string.pairing_open_button)) {
                    rotateCode.performClick()
                }
            }
        }
        copyMcpUrl.setOnClickListener {
            copyWithConfirm(copyMcpUrl, getString(R.string.copy_mcp_url), LocalServer.MCP_URL)
        }
        shareMcpUrl.setOnClickListener {
            try {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, LocalServer.MCP_URL)
                }
                startActivity(Intent.createChooser(send, null))
            } catch (_: android.content.ActivityNotFoundException) {
                showMessage(getString(R.string.settings_unavailable))
            }
        }
        copySetupPrompt.setOnClickListener {
            copyWithConfirm(copySetupPrompt, getString(R.string.copy_setup_prompt), getString(R.string.setup_prompt))
        }
    }

    // ---- Protection ----

    private fun syncSwitch(sw: android.widget.CompoundButton, checked: Boolean) {
        syncingSwitches = true
        sw.isChecked = checked
        syncingSwitches = false
    }

    private fun setupProtection() {
        guardSwitch.isChecked = Prefs.guardOn(this)
        guardSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            Prefs.prefs(this).edit().putBoolean(Prefs.KEY_GUARD, checked).apply()
        }
        pauseSwitch.isChecked = Prefs.pauseOn(this)
        pauseSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            Prefs.prefs(this).edit().putBoolean(Prefs.KEY_PAUSE, checked).apply()
            if (checked) {
                OneTaskAllow.get(this).onPause()
                TimedControlGate.clearAndDisableIfActive(this)
                ApprovalGate.queue.cancelAll()
                refreshOpsLog()
            }
            updateOneTaskBanner()
            refreshControlTimerUi()
            refreshBridgeUi()
        }
        findViewById<MaterialButton>(R.id.openAccessibility).setOnClickListener { openAccessibilitySettings() }
        findViewById<MaterialButton>(R.id.openSmartTools).setOnClickListener { showSmartToolsSheet() }

        controlEnabledSwitch.isChecked = Prefs.controlEnabled(this)
        refreshControlTimerUi()
        controlEnabledSwitch.setOnCheckedChangeListener { sw, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            if (!checked) {
                TimedControlGate.clear()
                Prefs.prefs(this).edit().putBoolean(Prefs.KEY_CONTROL_ENABLED, false).apply()
                ApprovalGate.queue.cancelAll()
                refreshControlTimerUi()
            } else {
                val options = arrayOf(
                    getString(R.string.control_duration_15m),
                    getString(R.string.control_duration_1h),
                    getString(R.string.control_duration_manual)
                )
                val durations = longArrayOf(
                    TimedControl.DURATION_15_MIN_MS,
                    TimedControl.DURATION_1_HOUR_MS,
                    -1L
                )
                var selectedIdx = 0
                val container = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding(dp(20), dp(12), dp(20), dp(4))
                }
                val msgView = TextView(this).apply {
                    text = getString(R.string.control_confirm_message)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
                    textSize = 14f
                }
                val radioGroup = RadioGroup(this).apply {
                    orientation = RadioGroup.VERTICAL
                    setPadding(0, dp(12), 0, 0)
                }
                options.forEachIndexed { idx, label ->
                    val rb = android.widget.RadioButton(this).apply {
                        id = View.generateViewId()
                        text = label
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
                        isChecked = idx == 0
                        setOnCheckedChangeListener { _, isChecked -> if (isChecked) selectedIdx = idx }
                    }
                    radioGroup.addView(rb)
                }
                container.addView(msgView)
                container.addView(radioGroup)
                AlertDialog.Builder(this)
                    .setTitle(R.string.control_confirm_title)
                    .setView(container)
                    .setPositiveButton(R.string.control_confirm_ok) { _, _ ->
                        val chosen = durations[selectedIdx]
                        if (chosen > 0L) {
                            TimedControlGate.start(this, chosen)
                        } else {
                            TimedControlGate.clear()
                        }
                        Prefs.prefs(this).edit().putBoolean(Prefs.KEY_CONTROL_ENABLED, true).apply()
                        refreshControlTimerUi()
                    }
                    .setNegativeButton(R.string.cancel_button) { _, _ -> syncSwitch(sw, false) }
                    .setOnCancelListener { syncSwitch(sw, false) }
                    .show()
            }
        }
        val pulseOrbSwitch = findViewById<MaterialSwitch>(R.id.pulseOrbSwitch)
        pulseOrbSwitch.isChecked = Prefs.prefs(this).getBoolean(Prefs.KEY_PULSE_ORB, true)
        pulseOrbSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            Prefs.prefs(this).edit().putBoolean(Prefs.KEY_PULSE_ORB, checked).apply()
        }
        val strictnessSlider = findViewById<Slider>(R.id.strictnessSlider)
        strictnessSlider.setCustomThumbDrawable(R.drawable.slider_thumb_pill)
        val levelNameView = findViewById<android.widget.TextView>(R.id.strictnessLevelName)
        val levelDescriptionView = findViewById<android.widget.TextView>(R.id.strictnessLevelDescription)
        fun renderStrictness(level: ApprovalStrictness) {
            val reduced = Motion.reducedMotion(this)
            Motion.crossfadeText(
                levelNameView,
                getString(level.stringNameRes),
                reduced, ::registerAnimator
            )
            Motion.crossfadeText(
                levelDescriptionView,
                getString(level.stringDescRes),
                reduced, ::registerAnimator
            )
            // Format args must be *strings*: passing resource IDs printed numbers before.
            val name = getString(level.stringNameRes)
            val desc = getString(level.stringDescRes)
            levelNameView.contentDescription =
                getString(R.string.strictness_slider_label, name, desc)
            ViewCompat.setStateDescription(levelDescriptionView, getString(R.string.strictness_slider_state, name, desc))
            // The accessible description lives on the slider itself, not only on the two TextViews.
            strictnessSlider.setLabelFormatter { value ->
                // Fixed logical mapping: 0=STRICT, 1=BALANCED, 2=SAFE_AUTO.
                getString(levelForSliderValue(value.roundToInt()).stringNameRes)
            }
            strictnessSlider.contentDescription =
                getString(R.string.strictness_slider_label, name, desc)
            ViewCompat.setStateDescription(strictnessSlider, getString(R.string.strictness_slider_state, name, desc))
        }
        strictnessSlider.addOnChangeListener { slider, _, fromUser ->
            if (syncingSwitches) return@addOnChangeListener
            val level = levelForSliderValue(slider.value.roundToInt())
            if (fromUser) {
                // Haptic tick only for genuine user interaction, and only when it crossed a level.
                val previous = Prefs.approvalStrictness(this)
                if (level.rank != previous.rank) {
                    slider.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            Prefs.setApprovalStrictness(this, level)
            renderStrictness(level)
        }
        // Initial binding: set value with the listener suppressed so it never haptics or persists.
        syncingSwitches = true
        strictnessSlider.value = sliderValueForLevel(Prefs.approvalStrictness(this)).toFloat()
        syncingSwitches = false
        renderStrictness(Prefs.approvalStrictness(this))
        controlIndicatorSwitch.isChecked = Prefs.controlIndicatorOn(this)
        controlIndicatorSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            Prefs.prefs(this).edit().putBoolean(Prefs.KEY_CONTROL_INDICATOR, checked).apply()
        }
        startOnBootSwitch.isChecked = Prefs.startOnBoot(this)
        startOnBootSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            Prefs.prefs(this).edit().putBoolean(Prefs.KEY_START_ON_BOOT, checked).apply()
        }
        findViewById<MaterialButton>(R.id.openNotificationAccess).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (_: android.content.ActivityNotFoundException) {
                showMessage(getString(R.string.settings_unavailable))
            }
        }

        renderPackages()
        addPackage.setOnClickListener { addPackageFromInput() }
        packageInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                addPackageFromInput()
                true
            } else {
                false
            }
        }

        holdToConfirm = HoldToConfirmHelper(
            button = revokeAllButton,
            progressBar = revokeAllProgress,
            reducedMotion = { Motion.reducedMotion(this) },
            registerAnimator = ::registerAnimator,
            onConfirm = { performRevokeAll() },
            onAccessibleConfirm = { showRevokeConfirmDialog() }
        )

        remoteHeader.setOnClickListener { expandRemote(remoteContent.visibility != View.VISIBLE) }
        expandRemote(Prefs.netMode(this).external)
    }

    private fun renderPackages() {
        val list = Prefs.extraSensitive(this)
        packagesChips.removeAllViews()
        packagesEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        val muted = ContextCompat.getColor(this, R.color.muted)
        val card = ContextCompat.getColor(this, R.color.card)
        val stroke = ContextCompat.getColor(this, R.color.stroke)
        for (pkg in list) {
            val chip = Chip(this).apply {
                text = pkg
                isCheckable = false
                isCloseIconVisible = true
                closeIcon = ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_close)
                closeIconTint = ColorStateList.valueOf(muted)
                chipBackgroundColor = ColorStateList.valueOf(card)
                chipStrokeColor = ColorStateList.valueOf(stroke)
                chipStrokeWidth = dp(1).toFloat()
                chipMinHeight = dp(48).toFloat()
                textDirection = View.TEXT_DIRECTION_LTR
                contentDescription = getString(R.string.package_chip_a11y, pkg)
                setOnCloseIconClickListener { removePackage(pkg) }
            }
            packagesChips.addView(chip)
        }
    }

    private fun saveExtraSensitive(list: List<String>) {
        Prefs.prefs(this).edit().putString(Prefs.KEY_EXTRA_SENSITIVE, list.joinToString(",")).apply()
    }

    private fun addPackageFromInput() {
        val parsed = PackageList.parse(packageInput.text.toString())
        if (parsed.isEmpty()) {
            packageInput.error = getString(R.string.packages_invalid)
            return
        }
        if (PackageList.invalid(parsed).isNotEmpty()) {
            packageInput.error = getString(R.string.packages_invalid)
            showMessage(getString(R.string.packages_invalid))
            return
        }
        val merged = (Prefs.extraSensitive(this) + parsed).distinct()
        saveExtraSensitive(merged)
        packageInput.setText("")
        packageInput.error = null
        renderPackages()
        showMessage(getString(R.string.package_added_ux))
    }

    private fun removePackage(pkg: String) {
        val before = Prefs.extraSensitive(this)
        saveExtraSensitive(before.filter { it != pkg })
        renderPackages()
        showMessage(getString(R.string.package_removed_ux), getString(R.string.undo_action)) {
            saveExtraSensitive(before)
            renderPackages()
        }
    }

    // ---- Remote access (advanced, collapsed by default) ----

    private fun setupRemoteAccess() {
        appliedNetMode = Prefs.netMode(this)
        suppressNetMode = true
        netModeGroup.check(radioFor(appliedNetMode))
        suppressNetMode = false
        funnelWarning.visibility = if (appliedNetMode == NetMode.FUNNEL) View.VISIBLE else View.GONE
        netModeGroup.setOnCheckedChangeListener { _, id ->
            if (suppressNetMode) return@setOnCheckedChangeListener
            val mode = when (id) {
                R.id.modeTailnet -> NetMode.TAILNET
                R.id.modeFunnel -> NetMode.FUNNEL
                else -> NetMode.LOCAL_ONLY
            }
            if (mode == appliedNetMode) return@setOnCheckedChangeListener
            if (mode == NetMode.FUNNEL) {
                AlertDialog.Builder(this)
                    .setTitle(R.string.funnel_confirm_title)
                    .setMessage(R.string.funnel_warning)
                    .setPositiveButton(R.string.funnel_confirm_ok) { _, _ -> applyNetMode(mode) }
                    .setNegativeButton(R.string.cancel_button) { _, _ -> revertNetModeRadio() }
                    .setOnCancelListener { revertNetModeRadio() }
                    .show()
            } else {
                applyNetMode(mode)
            }
        }
        tsHostname.setText(Prefs.tsHostname(this))
        findViewById<MaterialButton>(R.id.saveTsHostname).setOnClickListener {
            val name = tsHostname.text.toString().trim().lowercase()
            if (NetMode.isValidHostname(name)) {
                Prefs.prefs(this).edit().putString(Prefs.KEY_TS_HOSTNAME, name).apply()
                tsHostname.setText(name)
                tsHostname.error = null
            } else {
                tsHostname.error = getString(R.string.ts_hostname_invalid)
            }
        }
        findViewById<MaterialButton>(R.id.saveTsAuthKey).setOnClickListener {
            TunnelSecretStore.save(this, tsAuthKey.text.toString())
            tsAuthKey.setText("")
            showMessage(getString(R.string.ts_authkey_saved))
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
            TunnelSupervisor.readyHost()?.let { host ->
                copyWithConfirm(copyTunnelUrl, getString(R.string.copy_mcp_url), "https://$host/mcp")
            }
        }
        openAuthUrl.setOnClickListener {
            val state = TunnelSupervisor.state
            if (state is TunnelState.AuthRequired) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(state.url)))
                } catch (_: android.content.ActivityNotFoundException) {
                    showMessage(getString(R.string.settings_unavailable))
                }
            }
        }
    }

    private fun radioFor(mode: NetMode): Int = when (mode) {
        NetMode.LOCAL_ONLY -> R.id.modeLocal
        NetMode.TAILNET -> R.id.modeTailnet
        NetMode.FUNNEL -> R.id.modeFunnel
    }

    private fun revertNetModeRadio() {
        suppressNetMode = true
        netModeGroup.check(radioFor(appliedNetMode))
        suppressNetMode = false
    }

    private fun applyNetMode(mode: NetMode) {
        appliedNetMode = mode
        Prefs.prefs(this).edit().putString(Prefs.KEY_NET_MODE, mode.key).apply()
        funnelWarning.visibility = if (mode == NetMode.FUNNEL) View.VISIBLE else View.GONE
        // The tunnel runs inside the bridge service; turning remote access on starts it.
        if (mode.external && !LocalServer.running) {
            ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
        }
        refreshTunnelUi()
        refreshHomeUi()
    }

    private fun expandRemote(expanded: Boolean) {
        remoteContent.visibility = if (expanded) View.VISIBLE else View.GONE
        remoteChevron.rotation = if (expanded) 180f else 0f
        updateRemoteHeaderA11y()
    }

    private fun updateRemoteHeaderA11y() {
        val expanded = remoteContent.visibility == View.VISIBLE
        remoteHeader.contentDescription = getString(
            R.string.remote_header_a11y,
            getString(R.string.remote_title),
            remoteSummary.text.toString(),
            getString(if (expanded) R.string.remote_expanded else R.string.remote_collapsed)
        )
    }

    // ---- Log ----

    private fun filterFromChip(chipId: Int): LogPresenter.Filter = when (chipId) {
        R.id.logFilterRead -> LogPresenter.Filter.READ
        R.id.logFilterControl -> LogPresenter.Filter.CONTROL
        R.id.logFilterErrors -> LogPresenter.Filter.ERRORS
        else -> LogPresenter.Filter.ALL
    }

    private fun setupLog() {
        logFilterGroup.check(R.id.logFilterAll)
        currentLogFilter = LogPresenter.Filter.ALL
        logFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            currentLogFilter = filterFromChip(checkedIds.firstOrNull() ?: R.id.logFilterAll)
            refreshOpsLog()
        }
        logEmptyAction.setOnClickListener { logFilterGroup.check(R.id.logFilterAll) }
    }

    private fun refreshOpsLog() {
        val entries = LogPresenter.filter(LogPresenter.parse(OperationLog.get(this)), currentLogFilter)
        logContainer.removeAllViews()
        val empty = entries.isEmpty()
        logEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        logContainer.visibility = if (empty) View.GONE else View.VISIBLE
        if (empty) {
            val filtered = currentLogFilter != LogPresenter.Filter.ALL
            logEmptyTitle.setText(if (filtered) R.string.log_empty_filtered_title else R.string.log_empty_title)
            logEmptyDetail.setText(if (filtered) R.string.log_empty_filtered_detail else R.string.log_empty_detail)
            logEmptyAction.visibility = if (filtered) View.VISIBLE else View.GONE
            return
        }
        val now = System.currentTimeMillis()
        val inflater = LayoutInflater.from(this)
        val ink = ContextCompat.getColor(this, R.color.ink)
        val accent = ContextCompat.getColor(this, R.color.accent)
        val danger = ContextCompat.getColor(this, R.color.danger)
        for (entry in entries.take(MAX_LOG_ROWS)) {
            val row = inflater.inflate(R.layout.item_log_entry, logContainer, false)
            val dot = row.findViewById<View>(R.id.logDot)
            val dotColor = when (entry.category) {
                LogPresenter.Category.READ -> ink
                LogPresenter.Category.CONTROL -> accent
                LogPresenter.Category.ERROR -> danger
            }
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
            val title = toolLabel(entry.toolKind)
            val resultText = resultLabel(entry.result)
            val rel = formatRelative(LogPresenter.relativeTime(now, entry.ts))
            val meta = if (entry.client.isBlank()) rel
            else getString(R.string.log_meta_with_client, rel, "\u200E${entry.client}\u200E")
            row.findViewById<TextView>(R.id.logTitle).text = title
            row.findViewById<TextView>(R.id.logResult).text = resultText
            row.findViewById<TextView>(R.id.logMeta).text = meta
            row.contentDescription = getString(R.string.log_row_a11y, title, resultText, meta)
            logContainer.addView(row)
        }
    }

    private fun toolLabel(tool: LogPresenter.Tool): String = when (tool) {
        LogPresenter.Tool.STATUS -> getString(R.string.log_tool_status)
        LogPresenter.Tool.GET_TREE -> getString(R.string.log_tool_get_tree)
        LogPresenter.Tool.SCREENSHOT -> getString(R.string.log_tool_screenshot)
        LogPresenter.Tool.LIST_APPS -> getString(R.string.log_tool_list_apps)
        LogPresenter.Tool.LIST_COMMANDS -> getString(R.string.log_tool_list_commands)
        LogPresenter.Tool.GET_NOTIFICATIONS -> getString(R.string.log_tool_get_notifications)
        LogPresenter.Tool.CLICK -> getString(R.string.log_tool_click)
        LogPresenter.Tool.TYPE -> getString(R.string.log_tool_type)
        LogPresenter.Tool.SCROLL -> getString(R.string.log_tool_scroll)
        LogPresenter.Tool.GLOBAL_ACTION -> getString(R.string.log_tool_global_action)
        LogPresenter.Tool.OPEN_APP -> getString(R.string.log_tool_open_app)
        LogPresenter.Tool.OPEN_URL -> getString(R.string.log_tool_open_url)
        LogPresenter.Tool.WAIT -> getString(R.string.log_tool_wait)
        LogPresenter.Tool.RUN_COMMAND -> getString(R.string.log_tool_run_command)
        LogPresenter.Tool.PREVIEW_COMMAND -> getString(R.string.log_tool_preview_command)
        LogPresenter.Tool.REPLY_NOTIFICATION -> getString(R.string.log_tool_reply_notification)
        LogPresenter.Tool.OAUTH_REGISTER -> getString(R.string.log_tool_oauth_register)
        LogPresenter.Tool.OAUTH_AUTHORIZE -> getString(R.string.log_tool_oauth_authorize)
        LogPresenter.Tool.OAUTH_TOKEN -> getString(R.string.log_tool_oauth_token)
        LogPresenter.Tool.UNKNOWN -> getString(R.string.log_tool_unknown)
    }

    private fun resultLabel(result: String): String = when (LogPresenter.resultKind(result)) {
        LogPresenter.ResultKind.OK -> getString(R.string.log_result_ok)
        LogPresenter.ResultKind.REFUSED -> {
            val reasonRes = when (LogPresenter.refusalReason(result)) {
                "paused" -> R.string.log_reason_paused
                "control_disabled" -> R.string.log_reason_control_disabled
                "accessibility_unavailable" -> R.string.log_reason_accessibility
                "approval_denied" -> R.string.log_reason_approval_denied
                "approval_timeout" -> R.string.log_reason_approval_timeout
                "approval_flood" -> R.string.log_reason_approval_flood
                "sensitive_app", "app_protected", "protected_app" -> R.string.log_reason_sensitive
                "system_ui_active" -> R.string.log_reason_system_ui
                "unknown_foreground" -> R.string.log_reason_unknown_foreground
                "insufficient_scope" -> R.string.log_reason_scope
                "invalid_tool", "unknown_tool" -> R.string.log_reason_invalid_tool
                "invalid_arguments" -> R.string.log_reason_invalid_arguments
                "overlay_present" -> R.string.log_reason_overlay
                else -> null
            }
            if (reasonRes != null) {
                getString(R.string.log_result_refused_reason, getString(reasonRes))
            } else {
                getString(R.string.log_result_refused)
            }
        }
        // OAuth failures carry their error code ("error:invalid_client") so a broken pairing
        // is diagnosable from the log; the code is a fixed machine word, never a secret.
        LogPresenter.ResultKind.ERROR ->
            if (result.startsWith("error:")) {
                val code = "\u200E" + result.removePrefix("error:") + "\u200E"
                getString(R.string.log_result_error_code, code)
            } else getString(R.string.log_result_error)
        LogPresenter.ResultKind.OTHER -> getString(R.string.log_result_other)
    }

    private fun formatRelative(rt: LogPresenter.RelativeTime): String = when (rt.unit) {
        LogPresenter.TimeUnit.NOW -> getString(R.string.log_time_now)
        LogPresenter.TimeUnit.MINUTE -> when (rt.amount) {
            1 -> getString(R.string.log_time_minute_one)
            2 -> getString(R.string.log_time_minute_two)
            in 3..10 -> getString(R.string.log_time_minutes_few, rt.amount)
            else -> getString(R.string.log_time_minutes_many, rt.amount)
        }
        LogPresenter.TimeUnit.HOUR -> when (rt.amount) {
            1 -> getString(R.string.log_time_hour_one)
            2 -> getString(R.string.log_time_hour_two)
            in 3..10 -> getString(R.string.log_time_hours_few, rt.amount)
            else -> getString(R.string.log_time_hours_many, rt.amount)
        }
        LogPresenter.TimeUnit.DAY -> when (rt.amount) {
            1 -> getString(R.string.log_time_day_one)
            2 -> getString(R.string.log_time_day_two)
            in 3..10 -> getString(R.string.log_time_days_few, rt.amount)
            else -> getString(R.string.log_time_days_many, rt.amount)
        }
    }

    // ---- Onboarding ----

    private fun setupOnboarding() {
        onboardingBack.setOnClickListener {
            if (onboardingPage > 0) {
                onboardingPage--
                renderOnboarding()
            }
        }
        onboardingSkip.setOnClickListener { finishOnboarding() }
        onboardingPrimary.setOnClickListener {
            if (onboardingPage < 2) {
                onboardingPage++
                renderOnboarding()
            } else {
                finishOnboarding()
            }
        }
        if (!onboardingVisible) {
            val done = Prefs.onboardingDone(this)
            val setupComplete = setupProgress(
                isAccessibilityEnabled(),
                LocalServer.running,
                Prefs.pauseOn(this),
                AndroidBridgeBackend(this).listClients().size
            ).allDone
            if (shouldShowOnboarding(done, setupComplete)) {
                onboardingVisible = true
                onboardingPage = 0
            } else if (!done && setupComplete) {
                Prefs.prefs(this).edit().putBoolean(Prefs.KEY_ONBOARDING_DONE, true).apply()
            }
        }
        if (onboardingVisible) {
            onboardingRoot.visibility = View.VISIBLE
            renderOnboarding()
            startOnboardingMotion(settledOnly = onboardingPage > 0)
            onboardingBackCallback.isEnabled = true
        } else {
            onboardingRoot.visibility = View.GONE
            onboardingBackCallback.isEnabled = false
            onboardingMotion?.stop()
        }
    }

    private fun renderOnboarding() {
        onboardingPage1.visibility = if (onboardingPage == 0) View.VISIBLE else View.GONE
        onboardingPage2.visibility = if (onboardingPage == 1) View.VISIBLE else View.GONE
        onboardingPage3.visibility = if (onboardingPage == 2) View.VISIBLE else View.GONE
        onboardingProgress.text = getString(R.string.onboarding_progress, onboardingPage + 1, 3)
        onboardingPrimary.setText(if (onboardingPage < 2) R.string.onboarding_next else R.string.onboarding_start)
        onboardingBack.visibility = if (onboardingPage > 0) View.VISIBLE else View.GONE
        onboardingSkip.visibility = if (onboardingPage < 2) View.VISIBLE else View.GONE
    }

    /** Creates the controller on first use and starts the timeline; [settledOnly] skips the intro. */
    private fun startOnboardingMotion(settledOnly: Boolean) {
        if (onboardingMotion == null) {
            val texts = listOf(
                getString(R.string.onboarding_bubble_1),
                getString(R.string.onboarding_bubble_2),
                getString(R.string.onboarding_bubble_3)
            )
            onboardingMotion = OnboardingMotionController(
                mascot = onboardingMascot,
                bubble = onboardingBubble,
                bubbleTexts = texts,
                title = onboardingWelcomeTitle,
                subtitle = onboardingWelcomeSub,
                primary = onboardingPrimary,
                reducedMotion = Motion.reducedMotion(this)
            )
        }
        onboardingMotion?.start(settledOnly)
    }

    private fun finishOnboarding() {
        onboardingMotion?.stop()
        Prefs.prefs(this).edit().putBoolean(Prefs.KEY_ONBOARDING_DONE, true).apply()
        onboardingVisible = false
        onboardingRoot.visibility = View.GONE
        onboardingBackCallback.isEnabled = false
        selectTab(R.id.navHome)
    }

    // ---- Smart tools bottom sheet (device checkup + one-task allow) ----

    private fun showSmartToolsSheet() {
        if (smartSheet?.isShowing == true) {
            refreshCheckupUi()
            updateOneTaskBanner()
            return
        }
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_smart_tools, null)
        dialog.setContentView(view)
        smartSheet = dialog
        sheetCheckupSummary = view.findViewById(R.id.deviceCheckupSummary)
        sheetCheckupContainer = view.findViewById(R.id.deviceCheckupContainer)
        sheetCheckupGuidance = view.findViewById(R.id.deviceCheckupGuidance)
        sheetAllowSelected = view.findViewById(R.id.oneTaskAllowSelectedPackage)
        sheetDurationGroup = view.findViewById(R.id.oneTaskDurationGroup)
        sheetScopeGroup = view.findViewById(R.id.oneTaskScopeGroup)
        sheetAllowBanner = view.findViewById(R.id.oneTaskAllowBanner)
        sheetAllowBannerText = view.findViewById(R.id.oneTaskAllowBannerText)

        view.findViewById<MaterialButton>(R.id.refreshCheckup).setOnClickListener { refreshCheckupUi() }
        view.findViewById<MaterialButton>(R.id.selectProtectedApp).setOnClickListener { openProtectedAppPicker() }
        view.findViewById<MaterialButton>(R.id.grantOneTaskAllow).setOnClickListener { grantSelectedOneTaskAllow() }
        view.findViewById<MaterialButton>(R.id.cancelOneTaskAllow).setOnClickListener {
            OneTaskAllow.get(this).revoke("manual")
            updateOneTaskBanner()
            refreshOpsLog()
        }
        dialog.setOnDismissListener {
            smartSheet = null
            sheetCheckupSummary = null
            sheetCheckupContainer = null
            sheetCheckupGuidance = null
            sheetAllowSelected = null
            sheetDurationGroup = null
            sheetScopeGroup = null
            sheetAllowBanner = null
            sheetAllowBannerText = null
        }
        updateAllowSelectedLabel()
        refreshCheckupUi()
        updateOneTaskBanner()
        dialog.show()
    }

    private fun updateAllowSelectedLabel() {
        val pkg = selectedAllowPackage
        sheetAllowSelected?.text = if (pkg == null) getString(R.string.one_task_no_app_selected)
        else getString(R.string.one_task_selected_app, pkg)
    }

    private fun openProtectedAppPicker() {
        val packages = (SensitiveApps.defaultPackages + Prefs.extraSensitive(this)).distinct()
            .filter { !OneTaskAllowManager.isHardBlocked(it) }.sorted()
        if (packages.isEmpty()) {
            Toast.makeText(this, R.string.one_task_no_protected_apps, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.one_task_pick_app)
            .setItems(packages.toTypedArray()) { _, which ->
                selectedAllowPackage = packages[which]
                updateAllowSelectedLabel()
            }
            .show()
    }

    private fun grantSelectedOneTaskAllow() {
        val pkg = selectedAllowPackage
        if (pkg == null) {
            Toast.makeText(this, R.string.one_task_pick_first, Toast.LENGTH_SHORT).show()
            return
        }
        val minutes = when (sheetDurationGroup?.checkedRadioButtonId) {
            R.id.allowDuration2 -> 2
            R.id.allowDuration5 -> 5
            else -> 3
        }
        val scope = if (sheetScopeGroup?.checkedRadioButtonId == R.id.allowScopeControl) {
            OneTaskAllowScope.READ_AND_CONTROL
        } else OneTaskAllowScope.READ_ONLY
        when (val result = OneTaskAllow.get(this).grant(pkg, minutes, scope)) {
            is AllowGrantResult.Granted -> {
                Toast.makeText(this, getString(R.string.one_task_granted_toast, pkg), Toast.LENGTH_SHORT).show()
                updateOneTaskBanner()
                refreshOpsLog()
            }
            is AllowGrantResult.Refused ->
                Toast.makeText(this, getString(R.string.one_task_grant_refused, result.reason), Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshCheckupUi() {
        val summary = sheetCheckupSummary ?: return
        val container = sheetCheckupContainer ?: return
        val report = DeviceHealthChecker.check(DeviceHealthReader.snapshot(this))
        summary.text = getString(R.string.device_checkup_summary, report.readyCount, report.totalCount)
        container.removeAllViews()
        for (item in report.items) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val titleRow = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            val title = TextView(this).apply {
                text = item.title
                textSize = 15f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val (statusRes, statusColor) = when (item.status) {
                CheckStatus.OK -> R.string.check_status_ok to R.color.status_connected
                CheckStatus.ACTION_REQUIRED -> R.string.check_status_action to R.color.danger
                CheckStatus.OPTIONAL_OFF -> R.string.check_status_optional to R.color.muted
            }
            val badge = TextView(this).apply {
                text = getString(statusRes)
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, statusColor))
            }
            titleRow.addView(title)
            titleRow.addView(badge)
            row.addView(titleRow)
            row.addView(TextView(this).apply {
                text = item.detail
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                setPadding(0, dp(2), 0, 0)
            })
            if (item.status != CheckStatus.OK) {
                val labelRes = if (item.id == CheckId.BRIDGE) R.string.check_action_start_bridge else R.string.check_action_open_settings
                row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = getString(labelRes)
                    minHeight = dp(48)
                    setOnClickListener { onCheckupAction(item.id) }
                })
            }
            container.addView(row)
        }
        val guidance = StringBuilder(getString(R.string.device_checkup_guidance_title))
        for (line in report.oemGuidance) guidance.append("\n• ").append(line)
        sheetCheckupGuidance?.text = guidance.toString()
    }

    private fun onCheckupAction(id: CheckId) {
        if (id == CheckId.BRIDGE) {
            if (!LocalServer.running) {
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
            }
            handler.postDelayed({ if (!isFinishing) { refreshCheckupUi(); refreshBridgeUi() } }, 800)
            return
        }
        val intent = SafeSettingsLauncher.intentFor(this, id)
        val opened = intent != null && SafeSettingsLauncher.open(this, intent)
        if (!opened) Toast.makeText(this, R.string.checkup_settings_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun updateOneTaskBanner() {
        val manager = OneTaskAllow.get(this)
        val active = manager.current()
        if (active?.packageName != lastAllowActivePackage) {
            lastAllowActivePackage = active?.packageName
            if (active == null) refreshOpsLog()
        }
        val banner = sheetAllowBanner ?: return
        val bannerText = sheetAllowBannerText ?: return
        if (active == null) {
            banner.visibility = View.GONE
            return
        }
        val secs = ((manager.remainingMs() + 999L) / 1000L).coerceAtLeast(0L)
        val countdown = String.format(Locale.ROOT, "%d:%02d", secs / 60, secs % 60)
        val scopeText = getString(
            if (active.scope == OneTaskAllowScope.READ_AND_CONTROL) R.string.one_task_banner_scope_control
            else R.string.one_task_banner_scope_read
        )
        bannerText.text = getString(
            R.string.one_task_banner_active, active.packageName, scopeText, countdown
        )
        banner.visibility = View.VISIBLE
    }

    // ---- Lifecycle ----

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, bottomNav.selectedItemId)
        outState.putBoolean(STATE_ONBOARDING_VISIBLE, onboardingVisible)
        outState.putInt(STATE_ONBOARDING_PAGE, onboardingPage)
    }

    override fun onResume() {
        super.onResume()
        val enabled = isAccessibilityEnabled()
        statusText.setText(if (enabled) R.string.status_on else R.string.status_off)
        statusDetail.setText(if (enabled) R.string.status_on_detail else R.string.status_off_detail)
        loadPairingCode()
        refreshBridgeUi()
        refreshControlTimerUi()
        refreshClients()
        currentLogFilter = filterFromChip(logFilterGroup.checkedChipId)
        refreshOpsLog()
        updateOneTaskBanner()
        showTab(bottomNav.selectedItemId)
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 1000)
        if (onboardingVisible) startOnboardingMotion(settledOnly = true)
    }

    private fun refreshControlTimerUi() {
        TimedControlGate.checkAndExpire(this)
        val enabled = Prefs.controlEnabled(this)
        if (controlEnabledSwitch.isChecked != enabled) {
            syncSwitch(controlEnabledSwitch, enabled)
        }
        val rem = TimedControlGate.timer.remainingMs()
        if (enabled && rem != null) {
            val totalSec = ((rem + 999L) / 1000L).coerceAtLeast(0L)
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            val formatted = String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
            controlEnabledDetail.text = getString(R.string.control_enabled_timed_detail, formatted)
        } else {
            controlEnabledDetail.setText(R.string.control_enabled_detail)
        }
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
        onboardingMotion?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        activeAnimators.clear()
        persistentAnimators.clear()
        super.onDestroy()
    }

    // ---- Revoke / approval (logic unchanged) ----

    private fun performRevokeAll() {
        AndroidBridgeBackend(this).revokeAll()
        cachedCode = null
        refreshBridgeUi()
        refreshClients()
        refreshOpsLog()
        updateOneTaskBanner()
        showMessage(getString(R.string.revoked_all_toast))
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

    // ---- Refresh functions: the single source of truth for what the UI shows ----

    private fun refreshBridgeUi() {
        val running = LocalServer.running
        bridgeState.text = if (running) getString(R.string.bridge_running_ux)
        else LocalServer.lastError ?: getString(R.string.bridge_stopped_ux)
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
        if (pauseSwitch.isChecked != Prefs.pauseOn(this)) syncSwitch(pauseSwitch, Prefs.pauseOn(this))
        refreshHomeUi()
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

    private fun refreshTunnelUi() {
        val mode = Prefs.netMode(this)
        remoteSummary.setText(when (mode) {
            NetMode.LOCAL_ONLY -> R.string.remote_summary_local
            NetMode.TAILNET -> R.string.remote_summary_tailnet
            NetMode.FUNNEL -> R.string.remote_summary_funnel
        })
        updateRemoteHeaderA11y()
        val state = TunnelSupervisor.state
        copyTunnelUrl.visibility = View.GONE
        openAuthUrl.visibility = View.GONE
        tunnelUrl.text = ""
        if (!mode.external) {
            tunnelStatus.setText(R.string.tunnel_state_off)
            return
        }
        when (state) {
            is TunnelState.Ready -> {
                tunnelStatus.setText(R.string.tunnel_state_ready)
                tunnelUrl.text = getString(R.string.tunnel_mcp_url, state.fqdn)
                copyTunnelUrl.visibility = View.VISIBLE
            }
            is TunnelState.AuthRequired -> {
                tunnelStatus.setText(R.string.tunnel_state_auth)
                openAuthUrl.visibility = View.VISIBLE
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
        val model = PairingDisplay.of(session, windowOpen, now)
        when (model.state) {
            PairingSession.State.VALID -> {
                renderPairingCode(cachedCode, valid = true)
                setPairingStatus(getString(R.string.pairing_status_valid, model.countdown.orEmpty()))
            }
            PairingSession.State.EXPIRED -> {
                renderPairingCode(null, valid = false)
                setPairingStatus(getString(R.string.pairing_status_expired))
            }
            PairingSession.State.NONE -> {
                renderPairingCode(null, valid = false)
                setPairingStatus(getString(R.string.pairing_status_none))
            }
        }
    }

    private fun setPairingStatus(text: String) {
        if (pairingStatusView.text?.toString() != text) pairingStatusView.text = text
    }

    /** One code block (not six cells), read by TalkBack as a single number. */
    private fun renderPairingCode(code: String?, valid: Boolean) {
        val reduced = Motion.reducedMotion(this)
        if (valid && code != null && code.length == 6) {
            pairingCodeView.contentDescription = getString(R.string.pairing_code_a11y, code)
            val first = lastRenderedValid == null
            val changed = lastRenderedValid != true || lastRenderedCode != code
            lastRenderedValid = true
            lastRenderedCode = code
            if (!changed) return
            if (first || reduced) {
                pairingCodeView.text = code
                pairingCodeView.alpha = 1f
            } else {
                Motion.crossfadeText(pairingCodeView, code, false, ::registerAnimator)
                val pop = SpringValue(0.94, MotionPresets.pop).apply { setTarget(1.0) }
                val popAnim = SpringAnimator(
                    pop,
                    onUpdate = {
                        val sv = pop.value.toFloat().coerceIn(0.9f, 1.1f)
                        pairingCodeView.scaleX = sv; pairingCodeView.scaleY = sv
                    },
                    onEnd = { pairingCodeView.scaleX = 1f; pairingCodeView.scaleY = 1f },
                    onCancel = { pairingCodeView.scaleX = 1f; pairingCodeView.scaleY = 1f }
                )
                registerAnimator(popAnim)
                popAnim.start()
            }
        } else {
            pairingCodeView.contentDescription = getString(R.string.pairing_code_hidden_a11y)
            val hidden = getString(R.string.pairing_code_hidden)
            val first = lastRenderedValid == null
            val changed = lastRenderedValid != false
            lastRenderedValid = false
            lastRenderedCode = null
            if (!changed) return
            if (first || reduced) {
                pairingCodeView.text = hidden
                pairingCodeView.alpha = 1f
            } else {
                Motion.crossfadeText(pairingCodeView, hidden, false, ::registerAnimator)
            }
        }
    }

    private fun refreshClients() {
        clientsContainer.removeAllViews()
        val clients = AndroidBridgeBackend(this).listClients()
        clientCountCache = clients.size
        clientsCount.text = getString(R.string.home_clients_count, clients.size)
        clientsEmpty.visibility = if (clients.isEmpty()) View.VISIBLE else View.GONE
        val ids = clients.map { it.clientId }
        val animateRows = ids != lastClientIds && !Motion.reducedMotion(this)
        lastClientIds = ids
        val df = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        val dyStart = 12f * resources.displayMetrics.density
        val inflater = LayoutInflater.from(this)
        for ((index, c) in clients.withIndex()) {
            val row = inflater.inflate(R.layout.item_client, clientsContainer, false)
            // Name first (self-declared at registration), UUID secondary. The state line is what
            // tells a completed pairing from an abandoned registration that never got tokens.
            val displayName = c.name.ifBlank { getString(R.string.client_name_fallback) }
            row.findViewById<TextView>(R.id.clientNameText).text = displayName
            row.findViewById<TextView>(R.id.clientIdText).text = c.clientId
            val created = getString(R.string.client_created_line, "\u200E" + df.format(java.util.Date(c.createdAtMs)) + "\u200E")
            val state = getString(
                if (c.activated) R.string.client_state_activated else R.string.client_state_pending
            )
            row.findViewById<TextView>(R.id.clientCreated).text = getString(R.string.client_meta_line, created, state)
            row.contentDescription = getString(R.string.client_row_a11y, displayName, state, created)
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
        refreshHomeUi()
    }

    // ---- Copy + messages ----

    private fun showMessage(message: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        val bar = Snackbar.make(findViewById(R.id.rootCoordinator), message, Snackbar.LENGTH_LONG)
        bar.setAnchorView(bottomNav)
        if (actionLabel != null && action != null) bar.setAction(actionLabel) { action() }
        bar.show()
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

    companion object {
        private const val MAX_LOG_ROWS = 60
        private const val STATE_TAB = "ux_tab"
        private const val STATE_ONBOARDING_VISIBLE = "ux_onboarding_visible"
        private const val STATE_ONBOARDING_PAGE = "ux_onboarding_page"
    }
}
