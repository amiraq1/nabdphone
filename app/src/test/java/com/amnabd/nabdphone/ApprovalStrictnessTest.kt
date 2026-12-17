package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalStrictnessTest {
    private val controlTools = listOf(
        "phone_click", "phone_type", "phone_scroll", "phone_global_action",
        "phone_open_app", "phone_open_url", "phone_wait", "phone_reply_notification"
    )

    // ---- level x tool x elementRisk ----

    @Test fun safeAutoAsksOnlyTheFloorAndRiskSteps() {
        for (tool in controlTools) {
            for (risk in listOf(false, true)) {
                val ask = needsApproval(ApprovalStrictness.SAFE_AUTO, tool, risk)
                assertEquals("floor/risk $tool risk=$risk", risk || tool in setOf("phone_open_url", "phone_reply_notification"), ask)
            }
        }
        // Harmless actions are not asked at SAFE_AUTO.
        assertFalse(needsApproval(ApprovalStrictness.SAFE_AUTO, "phone_click", false))
        assertFalse(needsApproval(ApprovalStrictness.SAFE_AUTO, "phone_scroll", false))
        assertFalse(needsApproval(ApprovalStrictness.SAFE_AUTO, "phone_global_action", false))
        assertFalse(needsApproval(ApprovalStrictness.SAFE_AUTO, "phone_wait", false))
        assertFalse(needsApproval(ApprovalStrictness.SAFE_AUTO, "phone_open_app", false))
        assertFalse(needsApproval(ApprovalStrictness.SAFE_AUTO, "phone_type", false))
    }

    @Test fun balancedAddsOpenAppAndTypeAboveTheFloor() {
        assertTrue(needsApproval(ApprovalStrictness.BALANCED, "phone_open_app", false))
        // Explicit expectations:
        for (tool in listOf("phone_open_app", "phone_type")) {
            assertTrue("BALANCED asks $tool", needsApproval(ApprovalStrictness.BALANCED, tool, false))
        }
        for (tool in listOf("phone_click", "phone_scroll", "phone_global_action", "phone_wait")) {
            assertFalse("BALANCED does not ask $tool", needsApproval(ApprovalStrictness.BALANCED, tool, false))
        }
        for (tool in listOf("phone_open_url", "phone_reply_notification")) {
            assertTrue("floor still asks $tool", needsApproval(ApprovalStrictness.BALANCED, tool, false))
        }
        // Element risk still asks at BALANCED.
        assertTrue(needsApproval(ApprovalStrictness.BALANCED, "phone_click", true))
        assertTrue(needsApproval(ApprovalStrictness.BALANCED, "phone_scroll", true))
    }

    @Test fun strictAsksEverything() {
        for (tool in controlTools) {
            assertTrue("STRICT asks $tool", needsApproval(ApprovalStrictness.STRICT, tool, false))
            assertTrue("STRICT asks $tool (risk)", needsApproval(ApprovalStrictness.STRICT, tool, true))
        }
    }

    @Test fun unknownToolsFailClosedAtEveryLevel() {
        val unknown = listOf("phone_open_appr", "phone_run_command", "", "phone_click ", "click")
        for (level in ApprovalStrictness.entries) {
            for (tool in unknown) {
                assertTrue("$level/$tool must ask", needsApproval(level, tool, false))
                assertTrue("$level/$tool risk must ask", needsApproval(level, tool, true))
            }
        }
    }

    @Test fun theDecisionIsTotalAndDeterministic() {
        for (level in ApprovalStrictness.entries) {
            for (tool in listOf(*controlTools.toTypedArray(), "phone_open_url2", "phone_reply_notificationX")) {
                for (risk in listOf(false, true)) {
                    val a = needsApproval(level, tool, risk)
                    assertEquals("$level/$tool/$risk twice", a, needsApproval(level, tool, risk))
                }
            }
        }
    }

    // ---- commands ----

    @Test fun commandPreRunDecision() {
        // ACT / requiresApproval always ask.
        for (level in ApprovalStrictness.entries) {
            assertTrue("ACT at $level", needsCommandApproval(level, "ACT", false, false))
            assertTrue("requiresApproval at $level", needsCommandApproval(level, "NAV", true, false))
        }
        // SAFE_AUTO NAV: never pre-run asks (the old behaviour for simple NAV).
        for (has in listOf(false, true)) {
            assertFalse("SAFE_AUTO NAV launch/type=$has", needsCommandApproval(ApprovalStrictness.SAFE_AUTO, "NAV", false, has))
        }
        // BALANCED: pre-run ask only for NAV with LAUNCH or TYPE.
        assertFalse(needsCommandApproval(ApprovalStrictness.BALANCED, "NAV", false, false))
        assertTrue(needsCommandApproval(ApprovalStrictness.BALANCED, "NAV", false, true))
        // STRICT: every command pre-run asks.
        for (has in listOf(false, true)) {
            assertTrue("STRICT NAV launch/type=$has", needsCommandApproval(ApprovalStrictness.STRICT, "NAV", false, has))
        }
        // Unknown command type fails closed.
        assertTrue(needsCommandApproval(ApprovalStrictness.SAFE_AUTO, "MAYBE", false, false))
    }

    // ---- persistence derivation ----

    @Test fun derivationStoredPresentAndValid() {
        assertEquals(ApprovalStrictness.STRICT, Prefs.deriveApprovalStrictness("strict", true, false, false))
        assertEquals(ApprovalStrictness.BALANCED, Prefs.deriveApprovalStrictness("balanced", true, true, true))
        assertEquals(ApprovalStrictness.SAFE_AUTO, Prefs.deriveApprovalStrictness("safe_auto", true, true, true))
    }

    @Test fun derivationStoredCorruptFailsClosedToStrict() {
        assertEquals(ApprovalStrictness.STRICT, Prefs.deriveApprovalStrictness("balanced_typo", true, false, false))
        assertEquals(ApprovalStrictness.STRICT, Prefs.deriveApprovalStrictness("", true, false, false))
        assertEquals(ApprovalStrictness.STRICT, Prefs.deriveApprovalStrictness(null, true, false, false)) // present but not a string
        // Corrupt stored wins over a legacy that would have meant SAFE_AUTO.
        assertEquals(ApprovalStrictness.STRICT, Prefs.deriveApprovalStrictness("nope", true, true, false))
    }

    @Test fun derivationLegacyMigrates() {
        assertEquals(ApprovalStrictness.STRICT, Prefs.deriveApprovalStrictness(null, false, true, true))
        assertEquals(ApprovalStrictness.SAFE_AUTO, Prefs.deriveApprovalStrictness(null, false, true, false))
    }

    @Test fun derivationBothAbsentIsSafeAuto() {
        // Fresh install: today's approveEachControl default is false, so SAFE_AUTO, not BALANCED.
        assertEquals(ApprovalStrictness.SAFE_AUTO, Prefs.deriveApprovalStrictness(null, false, false, false))
    }

    @Test fun storageValuesRoundTrip() {
        for (level in ApprovalStrictness.entries) {
            assertEquals(level, ApprovalStrictness.fromStorage(level.storageValue))
        }
        assertEquals(ApprovalStrictness.STRICT, ApprovalStrictness.fromStorage("STRICT")) // casing is not accepted: fail closed
        assertEquals(ApprovalStrictness.STRICT, ApprovalStrictness.fromStorage(""))
    }

    @Test fun rankingIsStrictMonotonic() {
        assertEquals(0, ApprovalStrictness.SAFE_AUTO.rank)
        assertEquals(1, ApprovalStrictness.BALANCED.rank)
        assertEquals(2, ApprovalStrictness.STRICT.rank)
        assertTrue(ApprovalStrictness.SAFE_AUTO.rank < ApprovalStrictness.BALANCED.rank)
        assertTrue(ApprovalStrictness.BALANCED.rank < ApprovalStrictness.STRICT.rank)
    }

    // ---- slider direction: logical 0 is STRICT (the right end in RTL) ----

    @Test fun sliderValueZeroIsStrictOneIsBalancedTwoIsSafeAuto() {
        assertEquals(ApprovalStrictness.STRICT, levelForSliderValue(0))
        assertEquals(ApprovalStrictness.BALANCED, levelForSliderValue(1))
        assertEquals(ApprovalStrictness.SAFE_AUTO, levelForSliderValue(2))
    }

    @Test fun sliderValueForLevelIsInversesTheMapping() {
        for (level in ApprovalStrictness.entries) {
            val value = sliderValueForLevel(level)
            assertEquals(level, levelForSliderValue(value))
            assertEquals(level.rank, ApprovalStrictness.entries.indexOf(level)) // rank stays in increasing strictness
        }
        assertEquals(0, sliderValueForLevel(ApprovalStrictness.STRICT))
        assertEquals(1, sliderValueForLevel(ApprovalStrictness.BALANCED))
        assertEquals(2, sliderValueForLevel(ApprovalStrictness.SAFE_AUTO))
    }

    @Test fun sliderMappingIsIndependentOfTheRankOrder() {
        // RANK_ORDER is increasing strictness, not the slider's logical order.
        assertEquals(listOf(ApprovalStrictness.SAFE_AUTO, ApprovalStrictness.BALANCED, ApprovalStrictness.STRICT), ApprovalStrictness.RANK_ORDER)
        assertEquals(listOf(ApprovalStrictness.STRICT, ApprovalStrictness.BALANCED, ApprovalStrictness.SAFE_AUTO), ApprovalStrictness.RANK_ORDER.reversed())
    }

    @Test fun sliderValueOutsideTheRangeFailsClosed() {
        assertEquals(ApprovalStrictness.STRICT, levelForSliderValue(-1))
        assertEquals(ApprovalStrictness.STRICT, levelForSliderValue(3))
        assertEquals(ApprovalStrictness.STRICT, levelForSliderValue(Int.MAX_VALUE))
    }
}