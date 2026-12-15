package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeroStateTest {
    @Test fun heroStateTableAllCombinations() {
        val bools = listOf(false, true)
        for (a11y in bools) {
            for (running in bools) {
                for (paused in bools) {
                    for (remote in bools) {
                        val expected = when {
                            paused -> HeroState.PAUSED
                            !a11y -> HeroState.NOT_READY
                            !running -> HeroState.READY
                            remote -> HeroState.REMOTE
                            else -> HeroState.RUNNING
                        }
                        assertEquals(
                            "a11y=$a11y running=$running paused=$paused remote=$remote",
                            expected,
                            heroState(a11y, running, paused, remote)
                        )
                    }
                }
            }
        }
    }

    @Test fun pausedWinsOverEverythingElse() {
        assertEquals(HeroState.PAUSED, heroState(accessibilityEnabled = false, bridgeRunning = true, paused = true, remoteMode = true))
    }

    @Test fun accessibilityOffIsNotReadyEvenWhenBridgeIsRunning() {
        assertEquals(HeroState.NOT_READY, heroState(accessibilityEnabled = false, bridgeRunning = true, paused = false, remoteMode = false))
    }

    @Test fun readyMeansServiceOnAndServerStopped() {
        assertEquals(HeroState.READY, heroState(accessibilityEnabled = true, bridgeRunning = false, paused = false, remoteMode = false))
    }

    @Test fun remoteOnlyWhenRunningAndNotLocalOnly() {
        assertEquals(HeroState.REMOTE, heroState(accessibilityEnabled = true, bridgeRunning = true, paused = false, remoteMode = true))
        assertEquals(HeroState.RUNNING, heroState(accessibilityEnabled = true, bridgeRunning = true, paused = false, remoteMode = false))
    }

    @Test fun setupProgressCountsAndCompletes() {
        val none = setupProgress(accessibilityEnabled = false, bridgeRunning = false, paused = false, pairedClients = 0)
        assertEquals(0, none.completedCount)
        assertFalse(none.allDone)

        val partial = setupProgress(accessibilityEnabled = true, bridgeRunning = true, paused = false, pairedClients = 0)
        assertEquals(2, partial.completedCount)
        assertFalse(partial.allDone)

        val done = setupProgress(accessibilityEnabled = true, bridgeRunning = true, paused = false, pairedClients = 1)
        assertEquals(3, done.completedCount)
        assertTrue(done.allDone)
    }

    @Test fun pausedCountsAsBridgeStepDone() {
        val p = setupProgress(accessibilityEnabled = true, bridgeRunning = false, paused = true, pairedClients = 0)
        assertTrue(p.bridgeReady)
    }

    @Test fun checklistHidesWhenCompleteOrPaused() {
        val complete = setupProgress(true, true, false, 1)
        val incomplete = setupProgress(true, false, false, 0)
        assertFalse(shouldShowChecklist(complete, paused = false))
        assertTrue(shouldShowChecklist(incomplete, paused = false))
        assertFalse(shouldShowChecklist(incomplete, paused = true))
    }

    @Test fun onboardingOnlyBeforeDoneAndBeforeSetupCompletes() {
        assertTrue(shouldShowOnboarding(onboardingDone = false, setupComplete = false))
        assertFalse(shouldShowOnboarding(onboardingDone = true, setupComplete = false))
        assertFalse(shouldShowOnboarding(onboardingDone = false, setupComplete = true))
        assertFalse(shouldShowOnboarding(onboardingDone = true, setupComplete = true))
    }
}
