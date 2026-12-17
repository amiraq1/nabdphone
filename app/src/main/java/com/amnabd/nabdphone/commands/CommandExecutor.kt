package com.amnabd.nabdphone.commands

import com.amnabd.nabdphone.ApprovalStrictness
import com.amnabd.nabdphone.ControlDriver
import com.amnabd.nabdphone.ControlPolicy
import com.amnabd.nabdphone.ElementRisk
import com.amnabd.nabdphone.Match
import com.amnabd.nabdphone.NodeMatcher
import com.amnabd.nabdphone.ScreenSnapshot
import com.amnabd.nabdphone.Selector
import com.amnabd.nabdphone.TouchStopGuard
import com.amnabd.nabdphone.UiNode
import com.amnabd.nabdphone.needsCommandApproval

data class CommandResult(
    val ok: Boolean,
    /** "completed" or the reason it stopped: a policy reason, ambiguous_match, expected_screen_not_reached, ... */
    val status: String,
    val stepsCompleted: Int,
    val totalSteps: Int,
    /** Index of the step that stopped the run, null when it completed. */
    val stoppedAtStep: Int?,
    val commandId: String,
    val type: String
) {
    /** Text-free summary for OperationLog: no parameters, no screen text. */
    fun logResult(): String = "cmd:$commandId:$type:steps=$stepsCompleted/$totalSteps:$status"
}

/**
 * Runs one registered command step by step. Pure: the device is behind [ControlDriver].
 * Rules: the policy runs before every step; an ambiguous element stops the run; the coordinate fallback
 * needs a matching layout direction and a verified screen; after a step with expected_screen the run stops
 * unless that screen is reached in time. It never continues blindly.
 */
class CommandExecutor(
    private val driver: ControlDriver,
    /** Full ControlPolicy check, called before every step. */
    private val policy: () -> String?,
    private val extraSensitive: List<String>,
    /** Human approval; returns null when approved. Called once, before the first step, for operations that need it. */
    private val approve: (summary: String) -> String?,
    /** The current approval strictness; defaults to STRICT so a caller that forgets cannot weaken decisions. */
    val strictness: () -> ApprovalStrictness = { ApprovalStrictness.STRICT },
    private val clock: () -> Long,
    private val pollIntervalMs: Long = 250,
    private val maxTotalMs: Long = 60_000,
    private val touchGuard: TouchStopGuard? = null
) {
    private fun checkPolicyAndTouch(): String? = policy() ?: touchGuard?.checkRefusal()

    private inline fun runGuarded(block: () -> String?): String? {
        touchGuard?.checkRefusal()?.let { return it }
        val err = block()
        touchGuard?.checkRefusal()?.let { return it }
        return err
    }
    fun run(map: CommandMap, operationId: String, params: Map<String, String>): CommandResult {
        val op = map.operation(operationId)
            ?: return CommandResult(false, "unknown_command", 0, 0, null, operationId, "?")
        fun stop(status: String, done: Int, at: Int?) =
            CommandResult(false, status, done, op.steps.size, at, op.id, op.type.name)

        if (map.versionMismatch(driver.installedVersionCode(map.packageName))) return stop("map_version_mismatch", 0, null)
        if (params.keys.any { it !in op.params } || op.params.any { it !in params }) return stop("invalid_params", 0, null)
        if (params.values.any { it.length > 200 || it.any { c -> c.isISOControl() } }) return stop("invalid_params", 0, null)

        checkPolicyAndTouch()?.let { return stop(it, 0, 0) }
        // One pre-run approval for NAV too at BALANCED/STRICT (see needsCommandApproval): the old
        // behaviour gave NAV commands no pre-run ask, which was the bypass this closes. ACT and
        // requiresApproval always ask. Risk steps still ask individually below.
        if (needsCommandApproval(strictness(), op.type.name, op.requiresApproval, op.hasLaunchOrTypeStep())) {
            approve("${op.descriptionAr} (${op.id})")?.let { return stop(it, 0, 0) }
        }
        touchGuard?.checkRefusal()?.let { return stop(it, 0, 0) }

        val started = clock()
        var done = 0
        for ((i, step) in op.steps.withIndex()) {
            if (clock() - started > maxTotalMs) return stop("command_timeout", done, i)
            checkPolicyAndTouch()?.let { return stop(it, done, i) }
            runStep(map, step, params, op.id)?.let { return stop(it, done, i) }
            touchGuard?.checkRefusal()?.let { return stop(it, done, i) }
            step.expectedScreen?.let { expected ->
                waitForScreen(map, expected, step.timeoutMs)?.let { return stop(it, done, i) }
            }
            done++
        }
        return CommandResult(true, "completed", done, op.steps.size, null, op.id, op.type.name)
    }

    private fun waitForScreen(map: CommandMap, expected: String, timeoutMs: Int): String? {
        val deadline = clock() + timeoutMs
        while (true) {
            touchGuard?.checkRefusal()?.let { return it }
            val snap = driver.snapshot()
            if (snap != null && snap.packageName == map.packageName && identify(map, snap) == expected) return null
            if (clock() >= deadline) return "expected_screen_not_reached"
            driver.sleep(pollIntervalMs)
            touchGuard?.checkRefusal()?.let { return it }
        }
    }

    /** The one screen whose anchors are all present, or null when none or several match. */
    fun identify(map: CommandMap, snap: ScreenSnapshot): String? {
        val hits = map.screens.values.filter { screen -> screen.anchors.all { anchorPresent(it, snap) } }
        return hits.singleOrNull()?.id
    }

    private fun anchorPresent(a: Anchor, snap: ScreenSnapshot): Boolean = snap.nodes.any { n ->
        n.visible && ((a.resourceId != null && n.resourceId == a.resourceId) ||
            a.texts.any { t -> NodeMatcher.norm(t) == NodeMatcher.norm(n.text) || NodeMatcher.norm(t) == NodeMatcher.norm(n.description) })
    }

    /** Returns null on success, otherwise the reason the run must stop. */
    private fun runStep(map: CommandMap, step: Step, params: Map<String, String>, opId: String): String? {
        when (step.kind) {
            StepKind.LAUNCH -> {
                val pkg = step.packageName ?: map.packageName
                ControlPolicy.launchRefusal(pkg, extraSensitive)?.let { return it }
                return runGuarded { driver.launchApp(pkg) }
            }
            StepKind.WAIT -> {
                var remaining = step.ms!!.toLong()
                if (touchGuard == null) {
                    driver.sleep(remaining)
                    return null
                }
                while (remaining > 0) {
                    touchGuard.checkRefusal()?.let { return it }
                    val chunk = minOf(remaining, pollIntervalMs)
                    driver.sleep(chunk)
                    remaining -= chunk
                    touchGuard.checkRefusal()?.let { return it }
                }
                return null
            }
            else -> {}
        }
        val snap = driver.snapshot() ?: return "unknown_foreground"
        if (snap.packageName != map.packageName) return "unexpected_app"
        val currentId = identify(map, snap) ?: return "unknown_screen"
        if (step.screen != null && step.screen != currentId) return "unexpected_screen"
        val screen = map.screens.getValue(currentId)

        return when (step.kind) {
            StepKind.TAP -> {
                val el = screen.elements[step.element] ?: return "element_not_in_screen"
                when (val r = resolve(el, snap) { it.clickable }) {
                    is Resolved.Node -> tapStep(opId, r.node, snap, map)
                    is Resolved.Fail -> {
                        if (r.reason != "element_not_found") return r.reason
                        relativeTap(map, el, snap, opId)
                    }
                }
            }
            StepKind.TYPE -> {
                val el = screen.elements[step.element] ?: return "element_not_in_screen"
                val node = when (val r = resolve(el, snap) { it.editable }) {
                    is Resolved.Node -> r.node
                    is Resolved.Fail -> return r.reason
                }
                if (node.password || node.sensitive) return "password_field_refused"
                val value = step.literal ?: params[step.param] ?: return "invalid_params"
                typeStep(opId, node, snap, map, el, value)
            }
            StepKind.SCROLL -> {
                val node = if (step.element != null) {
                    val el = screen.elements[step.element] ?: return "element_not_in_screen"
                    when (val r = resolve(el, snap) { it.scrollable }) {
                        is Resolved.Node -> r.node
                        is Resolved.Fail -> return r.reason
                    }
                } else {
                    // No element named: the largest visible scrollable area, or null for the swipe fallback.
                    snap.nodes.filter { it.visible && it.enabled && it.scrollable }
                        .maxByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
                }
                val (now, err) = verifySameWindow(snap, map)
                if (err != null) return err
                val fresh = if (node != null) {
                    val candidate = now!!.byRef(node.ref)
                    if (candidate == null || candidate.hash != node.hash) return "window_changed"
                    candidate
                } else {
                    val candidate = now!!.nodes.filter { it.visible && it.enabled && it.scrollable }
                        .maxByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
                    if (candidate != null) return "window_changed"
                    null
                }
                runGuarded { driver.scroll(fresh, step.direction!!) }
            }
            else -> "invalid_step"
        }
    }

    /**
     * Re-snapshots immediately before executing a step and verifies the window revision,
     * orientation/rotation, dimensions, layout direction, foreground package, and screen identity
     * match [snap] (fail-closed).
     */
    private fun verifySameWindow(snap: ScreenSnapshot, map: CommandMap, checkRtlForMap: Boolean = false): Pair<ScreenSnapshot?, String?> {
        val now = driver.snapshot() ?: return null to "unknown_foreground"
        if (now.packageName != map.packageName) return null to "unexpected_app"
        if (checkRtlForMap && now.rtl != map.layoutRtl) return null to "layout_direction_mismatch"
        if (!snap.sameWindowState(now)) return null to "window_changed"
        if (identify(map, now) != identify(map, snap)) return null to "window_changed"
        return now to null
    }

    private fun relativeTap(map: CommandMap, el: MapElement, snap: ScreenSnapshot, opId: String): String? {
        val rc = el.relativeCenter ?: return "element_not_found"
        if (map.layoutRtl != snap.rtl) return "layout_direction_mismatch"
        if (snap.widthPx <= 0 || snap.heightPx <= 0) return "unknown_foreground"
        val x = rc.first * snap.widthPx
        val y = rc.second * snap.heightPx
        val under = snap.nodes.filter { it.visible && it.enabled && it.clickable && it.left <= x && x <= it.right && it.top <= y && y <= it.bottom }
            .minByOrNull { (it.right - it.left) * (it.bottom - it.top) }
        val risk = ElementRisk.classifyCommandElement(el) ?: under?.let { ElementRisk.classifyNode(snap, it) }
        if (risk != null || under == null) {
            val summary = if (risk != null) summaryFor(risk, "خطوة نقر في أمر $opId")
                else "خطر عالٍ: هدف النقر غير معروف — خطوة نقر في أمر $opId"
            approve(summary)?.let { return it }
            checkPolicyAndTouch()?.let { return it }
        }
        val (now, err) = verifySameWindow(snap, map, checkRtlForMap = true)
        if (err != null) return err
        val xNow = rc.first * now!!.widthPx
        val yNow = rc.second * now.heightPx
        val underNow = now.nodes.filter { it.visible && it.enabled && it.clickable && it.left <= xNow && xNow <= it.right && it.top <= yNow && yNow <= it.bottom }
            .minByOrNull { (it.right - it.left) * (it.bottom - it.top) }
        if ((underNow == null) != (under == null)) return "window_changed"
        if (under != null && underNow != null) {
            if (underNow.ref != under.ref || underNow.hash != under.hash) return "window_changed"
            val before = ElementRisk.classifyNode(snap, under)?.category
            val after = ElementRisk.classifyNode(now, underNow)?.category
            if (before != after) return "window_changed"
        }
        return runGuarded { driver.clickAt(xNow.toInt(), yNow.toInt()) }
    }

    /** Forced approval text for a high-risk step; never contains typed values or passwords. */
    private fun summaryFor(risk: ElementRisk.Risk, action: String): String =
        "خطر عالٍ: ${risk.category.ar()} — ${risk.reason} — $action"

    /**
     * TAP step: a high-risk target asks the person (even for a NAV command, even though the operation
     * already had its one pre-run approval), then re-snapshots and verifies the same revision/window,
     * ref/hash, and risk immediately before acting. Returns the reason to stop, or null to proceed.
     */
    private fun tapStep(opId: String, node: UiNode, snap: ScreenSnapshot, map: CommandMap): String? {
        val risk = ElementRisk.classifyNode(snap, node)
        if (risk != null) {
            approve(summaryFor(risk, "خطوة نقر في أمر $opId"))?.let { return it }
            checkPolicyAndTouch()?.let { return it }
        }
        val (now, err) = verifySameWindow(snap, map)
        if (err != null) return err
        val fresh = now!!.byRef(node.ref)
        if (fresh == null || fresh.hash != node.hash) return "window_changed"
        val after = ElementRisk.classifyNode(now, fresh)
        if (after?.category != risk?.category) return "window_changed"
        return runGuarded { driver.click(fresh) }
    }

    /**
     * TYPE step: typing a multi-line value into a chat-like field asks the person (never showing the
     * value). The labels come from the node AND from the map element (id/aliases/resourceId), so a
     * chat alias in the map still requires approval when the field node itself has no text.
     */
    private fun typeStep(opId: String, node: UiNode, snap: ScreenSnapshot, map: CommandMap, el: MapElement, value: String): String? {
        val risk = submitRisk(node, el, value)
        if (risk != null) {
            approve(summaryFor(risk, "كتابة وإرسال في أمر $opId"))?.let { return it }
            checkPolicyAndTouch()?.let { return it }
        }
        val (now, err) = verifySameWindow(snap, map)
        if (err != null) return err
        val fresh = now!!.byRef(node.ref)
        if (fresh == null || fresh.hash != node.hash) return "window_changed"
        if (fresh.password || fresh.sensitive) return "password_field_refused"
        val after = submitRisk(fresh, el, value)
        if (after?.category != risk?.category) return "window_changed"
        return runGuarded { driver.setText(fresh, value) }
    }

    /** The risk for typing [value] in [el]: a chat-like field on the node OR on the map element. */
    private fun submitRisk(node: UiNode, el: MapElement, value: String): ElementRisk.Risk? {
        if (!value.contains('\n')) return null
        val chat = ElementRisk.isChatLikeField(ElementRisk.Labels.of(node)) ||
            ElementRisk.isChatLikeField(ElementRisk.Labels(text = (listOf(el.id) + el.aliases).joinToString(" "), resourceId = el.resourceId))
        return if (chat) ElementRisk.Risk(ElementRisk.Category.SEND, "إرسال رسالة متعددة الأسطر") else null
    }


    private sealed interface Resolved {
        data class Node(val node: UiNode) : Resolved
        data class Fail(val reason: String) : Resolved
    }

    /** resource_id first, then semantic_type + aliases. More than one distinct target is always ambiguous_match. */
    private fun resolve(el: MapElement, snap: ScreenSnapshot, accept: (UiNode) -> Boolean): Resolved {
        val ok: (UiNode) -> Boolean = { n -> accept(n) && semanticOk(el.semanticType, n) }
        if (el.resourceId != null) {
            when (val m = NodeMatcher.find(snap, Selector.ByResourceId(el.resourceId), climb = true, accept = ok)) {
                is Match.Found -> return Resolved.Node(m.node)
                is Match.Ambiguous -> return Resolved.Fail("ambiguous_match")
                else -> {}
            }
        }
        val targets = LinkedHashMap<Int, UiNode>()
        for (alias in el.aliases) {
            for (sel in listOf(Selector.ByText(alias), Selector.ByDescription(alias))) {
                when (val m = NodeMatcher.find(snap, sel, climb = true, accept = ok)) {
                    is Match.Found -> targets[m.node.ref] = m.node
                    is Match.Ambiguous -> return Resolved.Fail("ambiguous_match")
                    else -> {}
                }
            }
        }
        return when (targets.size) {
            0 -> Resolved.Fail("element_not_found")
            1 -> Resolved.Node(targets.values.first())
            else -> Resolved.Fail("ambiguous_match")
        }
    }

    private fun semanticOk(type: String, n: UiNode): Boolean {
        val cls = n.className.orEmpty()
        return when (type) {
            "switch" -> cls.contains("Switch") || cls.contains("Toggle") || cls.contains("CompoundButton")
            "checkbox" -> cls.contains("CheckBox") || cls.contains("CompoundButton")
            "text_field" -> n.editable || cls.contains("EditText")
            else -> true
        }
    }
}