package com.amnabd.nabdphone

/**
 * How often the person holding the phone must approve a control action.
 *
 * Three levels, pure and total: [needsApproval] never throws and never returns false for an unknown
 * tool (it fails closed, i.e. asks). There is no "ask for nothing" level: the mandatory floor below
 * exists at every level.
 *
 * Decision table (elementRisk == true means the action carries a high-risk element or an unknown
 * coordinate target, i.e. it was forced by the element-risk tier):
 *
 * | tool                       | SAFE_AUTO | BALANCED | STRICT |
 * |----------------------------|-----------|---------|--------|
 * | phone_open_url             | ask       | ask     | ask    |
 * | phone_reply_notification   | ask       | ask     | ask    |
 * | phone_open_app             | no        | ask     | ask    |
 * | phone_type                 | no        | ask     | ask    |
 * | phone_click                | no*       | no*     | ask    |
 * | phone_scroll               | no*       | no*     | ask    |
 * | phone_global_action        | no*       | no*     | ask    |
 * | phone_wait                 | no        | no      | ask    |
 * | unknown tool               | ask       | ask     | ask    |
 *
 * * SAFE_AUTO and BALANCED only ask when [elementRisk] is true. That is the element-risk tier from
 * PR #30 (click/type on a high-risk element, or a tap whose target could not be identified) and it
 * is part of the floor, not of the level.
 *
 * Commands never take their decision here: [needsCommandApproval] decides the one pre-run approval,
 * and element-risk steps ask separately as today.
 */
enum class ApprovalStrictness(val storageValue: String) {
    SAFE_AUTO("safe_auto"),
    BALANCED("balanced"),
    STRICT("strict");

    companion object {
        /** Reads a stored value. Unknown or corrupt text is STRICT, never looser. */
        fun fromStorage(value: String?): ApprovalStrictness =
            entries.firstOrNull { it.storageValue == value } ?: STRICT

        /**
         * Increasing strictness (SAFE_AUTO < BALANCED < STRICT). This is NOT the slider order: the
         * slider puts STRICT at logical 0 so that STRICT is at the right-hand logical end in RTL
         * (see [sliderValueForLevel] / [levelForSliderValue]).
         */
        val RANK_ORDER: List<ApprovalStrictness> = listOf(SAFE_AUTO, BALANCED, STRICT)
    }
}

/** Slider value 0..2 -> level. Logical order, not increasing strictness. */
fun levelForSliderValue(value: Int): ApprovalStrictness = when (value) {
    0 -> ApprovalStrictness.STRICT
    1 -> ApprovalStrictness.BALANCED
    2 -> ApprovalStrictness.SAFE_AUTO
    else -> ApprovalStrictness.STRICT // fail closed: a value outside the slider cannot loosen
}

/** Level -> slider value: STRICT=0, BALANCED=1, SAFE_AUTO=2 (inverse of [levelForSliderValue]). */
fun sliderValueForLevel(level: ApprovalStrictness): Int = when (level) {
    ApprovalStrictness.STRICT -> 0
    ApprovalStrictness.BALANCED -> 1
    ApprovalStrictness.SAFE_AUTO -> 2
}

/** Increasing strictness; used for the level comparison. Not the slider order (see [sliderValueForLevel]). */
val ApprovalStrictness.rank: Int get() = when (this) {
    ApprovalStrictness.SAFE_AUTO -> 0
    ApprovalStrictness.BALANCED -> 1
    ApprovalStrictness.STRICT -> 2
}

/** Human-readable Arabic resources for each level, used by the protection slider UI. */
val ApprovalStrictness.stringNameRes: Int
    get() = when (this) {
        ApprovalStrictness.SAFE_AUTO -> R.string.strictness_level_safe_auto
        ApprovalStrictness.BALANCED -> R.string.strictness_level_balanced
        ApprovalStrictness.STRICT -> R.string.strictness_level_strict
    }

val ApprovalStrictness.stringDescRes: Int
    get() = when (this) {
        ApprovalStrictness.SAFE_AUTO -> R.string.strictness_desc_safe_auto
        ApprovalStrictness.BALANCED -> R.string.strictness_desc_balanced
        ApprovalStrictness.STRICT -> R.string.strictness_desc_strict
    }

/**
 * Pure decision for one control tool. Total: an unrecognised tool name asks at every level.
 *
 * This is the single source of truth used by [ControlTools.gate]. It is deliberately pure (no
 * context, no time) so it can be unit-tested on the JVM.
 */
fun needsApproval(level: ApprovalStrictness, tool: String, elementRisk: Boolean): Boolean {
    if (elementRisk) return true // the element-risk floor
    return when (tool) {
        // Always in the floor: a link leaves the phone, and replying to a notification is a send.
        "phone_open_url", "phone_reply_notification" -> true
        // BALANCED and stricter: opening an app and typing are destructive enough to pre-ask.
        "phone_open_app", "phone_type" -> level.rank >= ApprovalStrictness.BALANCED.rank
        // STRICT: every control tool, including the harmless ones.
        "phone_click", "phone_scroll", "phone_global_action", "phone_wait" -> level == ApprovalStrictness.STRICT
        else -> true // unknown or misspelled tool: fail closed
    }
}

/**
 * Pure decision for the single pre-run approval of a recorded command.
 *
 * NAV commands were the old bypass: they used to run with no pre-run approval at all. BALANCED asks
 * once before a NAV that contains a LAUNCH or a TYPE step (the element-risk steps still ask
 * individually afterwards, as today). ACT and requiresApproval always ask. In STRICT every command
 * asks pre-run; its element-risk steps then ask again as today.
 */
fun needsCommandApproval(
    level: ApprovalStrictness,
    type: String,
    requiresApproval: Boolean,
    hasLaunchOrTypeStep: Boolean
): Boolean {
    if (requiresApproval || type == "ACT") return true
    if (type != "NAV") return true // unknown command type: fail closed, ask
    if (level.rank >= ApprovalStrictness.BALANCED.rank && hasLaunchOrTypeStep) return true
    return level == ApprovalStrictness.STRICT
}