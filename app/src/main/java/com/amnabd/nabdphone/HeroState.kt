package com.amnabd.nabdphone

/** The single answer to "is the app ready right now?" shown on the Home hero card. */
enum class HeroState { NOT_READY, READY, RUNNING, PAUSED, REMOTE }

/**
 * Pure derivation of the hero state. Inputs come from the same sources the existing refresh
 * functions already read (accessibility setting, LocalServer.running, Prefs.pauseOn, Prefs.netMode).
 * Priority when several hold: paused > accessibility off > bridge stopped > remote > local running.
 */
fun heroState(
    accessibilityEnabled: Boolean,
    bridgeRunning: Boolean,
    paused: Boolean,
    remoteMode: Boolean
): HeroState = when {
    paused -> HeroState.PAUSED
    !accessibilityEnabled -> HeroState.NOT_READY
    !bridgeRunning -> HeroState.READY
    remoteMode -> HeroState.REMOTE
    else -> HeroState.RUNNING
}

/** Progress of the three-step setup checklist on the Home screen. */
data class SetupProgress(
    val serviceEnabled: Boolean,
    val bridgeReady: Boolean,
    val clientPaired: Boolean
) {
    val total: Int get() = 3
    val completedCount: Int get() = listOf(serviceEnabled, bridgeReady, clientPaired).count { it }
    val allDone: Boolean get() = completedCount == total
}

/**
 * Step 2 counts as done when the bridge is running or when the person paused it on purpose
 * (paused means "stopped by me", not "not set up yet").
 */
fun setupProgress(
    accessibilityEnabled: Boolean,
    bridgeRunning: Boolean,
    paused: Boolean,
    pairedClients: Int
): SetupProgress = SetupProgress(
    serviceEnabled = accessibilityEnabled,
    bridgeReady = bridgeRunning || paused,
    clientPaired = pairedClients > 0
)

/** The checklist hides itself once all three steps are done, and while paused. */
fun shouldShowChecklist(progress: SetupProgress, paused: Boolean): Boolean =
    !progress.allDone && !paused

/** First-run onboarding is shown once and never after setup is already complete. */
fun shouldShowOnboarding(onboardingDone: Boolean, setupComplete: Boolean): Boolean =
    !onboardingDone && !setupComplete
