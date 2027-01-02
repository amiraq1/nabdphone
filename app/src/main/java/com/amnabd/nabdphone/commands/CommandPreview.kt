package com.amnabd.nabdphone.commands

import com.amnabd.nabdphone.ControlPolicy
import com.amnabd.nabdphone.ElementRisk
import com.amnabd.nabdphone.Match
import com.amnabd.nabdphone.NodeMatcher
import com.amnabd.nabdphone.OneTaskAllowManager
import com.amnabd.nabdphone.ReadPolicy
import com.amnabd.nabdphone.ScreenSnapshot
import com.amnabd.nabdphone.Selector
import com.amnabd.nabdphone.UiNode
import org.json.JSONArray
import org.json.JSONObject

/**
 * The only things a dry-run preview can reach. There is deliberately no [com.amnabd.nabdphone.ControlDriver]
 * on this interface and this file contains no action call, so a preview cannot act: not merely does
 * not act on this path, it has no way to. `installedVersionCode` is a read.
 *
 * The Android implementation lives in the service; JVM tests supply a fake, so the preview is testable
 * without an accessibility service.
 */
interface PreviewDriver {
    /** Current screen, or null when it cannot be read. */
    fun snapshot(): ScreenSnapshot?
    /** Installed version code, or null when the package is not installed. */
    fun installedVersionCode(packageName: String): Long?
}

/** One step of the preview: what the command intends, the decision, and where. No values, no text. */
data class StepPreview(
    val index: Int,
    val kind: String,
    val screen: String?,
    val element: String?,
    val state: String,
    val riskCategory: String? = null,
    val riskReasonAr: String? = null,
    val bounds: List<Int>? = null,
    val nodeId: String? = null,
    val fallback: String? = null
)

/**
 * The outcome of a dry run. `ok` means "every step was evaluated", not "the command will succeed",
 * and it is never an approval. No parameter value and no screen text is stored here.
 */
data class PreviewResult(
    val ok: Boolean,
    val status: String,
    val commandId: String,
    val type: String,
    val requiresApproval: Boolean,
    val compatible: Boolean,
    val currentPackage: String?,
    val currentScreen: String?,
    val steps: List<StepPreview>
) {
    /** Text-free log line for OperationLog: no parameters, no screen text, no node ids. */
    fun logResult(): String = "preview:cmd:$commandId:steps=${steps.size}:$status"

    fun toJson(): JSONObject {
        val o = JSONObject()
            .put("ok", ok)
            .put("status", status)
            .put("command", commandId)
            .put("type", type)
            .put("requires_approval", requiresApproval)
            .put("compatible", compatible)
            .put("current_package", currentPackage)
            .put("current_screen", currentScreen)
            .put("dry_run", true)
            .put("executed", false)
        val steps = JSONArray()
        for (s in this.steps) {
            val j = JSONObject()
                .put("index", s.index)
                .put("kind", s.kind)
                .put("screen", s.screen)
                .put("element", s.element)
                .put("state", s.state)
            if (s.riskCategory != null) j.put("risk_category", s.riskCategory)
            if (s.riskReasonAr != null) j.put("risk_reason_ar", s.riskReasonAr)
            if (s.bounds != null) j.put("bounds", JSONArray(s.bounds))
            if (s.nodeId != null) j.put("node_id", s.nodeId)
            if (s.fallback != null) j.put("fallback", s.fallback)
            steps.put(j)
        }
        o.put("steps", steps)
        return o
    }
}

/**
 * Evaluates a registered command as a dry run. Pure JVM: the device is behind [PreviewDriver].
 *
 * Structural safety: the class never receives a [com.amnabd.nabdphone.ControlDriver] and contains no
 * action call, so it cannot mutate the phone even if its inputs are wrong.
 *
 * It mirrors [CommandExecutor] (and must stay in sync with it) for: map version, param shape, screen
 * identification, element resolution and semantic type. `CommandExecutor.kt` is not edited here.
 */
class CommandPreview(
    private val driver: PreviewDriver,
    private val extraSensitive: List<String>,
    private val guardOn: Boolean,
    private val paused: Boolean,
    private val oneTaskAllow: OneTaskAllowManager?,
    private val allowedPackages: Set<String>?
) {
    fun preview(map: CommandMap, operationId: String, params: Map<String, String>): PreviewResult {
        val op = map.operation(operationId) ?: return PreviewResult(
            false, "unknown_command", operationId, "?", false, false, null, null, emptyList()
        )
        // The preview is per-operation, so it does not need the steps again for reporting an index.
        val compatible = !map.versionMismatch(driver.installedVersionCode(map.packageName))

        // Params: the same rule as CommandExecutor (exactly op.params, values <= 200 chars, no ISO controls).
        // Values never leave this function: only their newline shape is used for the send risk below.
        val paramsInvalid = params.keys.any { it !in op.params } || op.params.any { it !in params } ||
            params.values.any { it.length > 200 || it.any { c -> c.isISOControl() } }

        fun fail(status: String, compatible: Boolean, steps: List<StepPreview>) = PreviewResult(
            false, status, op.id, op.type.name, op.requiresApproval, compatible, null, null, steps
        )

        if (!compatible) {
            // Not evaluated, but listed, so the caller sees the command and its steps.
            return fail("map_version_mismatch", false, op.steps.mapIndexed { i, s -> step(i, s, "not_evaluated") })
        }
        if (paramsInvalid) return fail("invalid_params", true, emptyList())

        val snap = driver.snapshot()
        if (snap == null) {
            // No screen: nothing is read, so no screen data leaks. LAUNCH still gets its policy verdict.
            val steps = op.steps.mapIndexed { i, s ->
                when {
                    s.kind == StepKind.LAUNCH -> step(i, s, launchState(s, map))
                    (s.kind == StepKind.TAP || s.kind == StepKind.TYPE) ->
                        labelRiskOf(map, s, params)?.let { step(i, s, "needs_risk_approval", it) } ?: step(i, s, "pending_screen")
                    else -> step(i, s, "pending_screen")
                }
            }
            return fail("unknown_foreground", true, steps)
        }

        val guardReason = ReadPolicy.refusal(paused, guardOn, snap.packageName, extraSensitive, oneTaskAllow)
        if (guardReason != null) {
            // Only the reason is reported: the screen's package, screen and elements stay behind the guard.
            return fail(guardReason, true, op.steps.mapIndexed { i, s -> step(i, s, "blocked_guard") })
        }

        val currentScreen = if (snap.packageName == map.packageName) identify(map, snap) else null
        // The preview is per-operation, so it does not need the steps again for reporting an index.
        val steps = op.steps.mapIndexed { i, s -> evaluateStep(map, snap, currentScreen, op, s, params, i) }
        return PreviewResult(
            true, "preview", op.id, op.type.name, op.requiresApproval || op.type == OpType.ACT || steps.any { it.state == "needs_risk_approval" },
            true, snap.packageName, currentScreen, steps
        )
    }

    // ---------------------------------------------------------------- per step

    private fun launchState(step: Step, map: CommandMap): String =
        if (ControlPolicy.launchRefusal(step.packageName ?: map.packageName, extraSensitive, oneTaskAllow, allowedPackages) == null) "ready"
        else "blocked_guard"

    private fun step(i: Int, s: Step, state: String, risk: ElementRisk.Risk? = null, bounds: List<Int>? = null, nodeId: String? = null, fallback: String? = null) =
        StepPreview(i, s.kind.name, s.screen, s.element, state, risk?.category?.name, risk?.category?.labelAr, bounds, nodeId, fallback)

    private fun evaluateStep(
        map: CommandMap,
        snap: ScreenSnapshot,
        currentScreen: String?,
        op: Operation,
        step: Step,
        params: Map<String, String>,
        index: Int
    ): StepPreview {
        val i = index
        val onScreen = currentScreen != null && (step.screen == null || step.screen == currentScreen)
        // LAUNCH from another app is the normal first step, so it is not gated on the screen.
        if (!onScreen && step.kind != StepKind.LAUNCH && step.kind != StepKind.WAIT) {
            // A step aimed at another screen: not evaluated, but a map-level label risk still forces approval.
            labelRiskOf(map, step, params)?.let { return step(i, step, "needs_risk_approval", it) }
            return step(i, step, "pending_screen")
        }
        if (!onScreen && step.kind == StepKind.WAIT) return step(i, step, "ready")
        return when (step.kind) {
            StepKind.LAUNCH -> if (launchState(step, map) == "blocked_guard") step(i, step, "blocked_guard") else step(i, step, "ready")
            StepKind.WAIT -> step(i, step, "ready")
            StepKind.SCROLL -> {
                if (step.element == null) return step(i, step, "ready") // whole-screen swipe: no element to resolve
                val screen = currentScreen ?: return step(i, step, "pending_screen")
                val el = map.screens.getValue(screen).elements[step.element]
                    ?: return step(i, step, "target_missing")
                when (val r = resolve(el, snap, { it.scrollable })) {
                    is Resolved.Node -> step(i, step, "ready", bounds = boundsOf(r.node), nodeId = r.node.id)
                    is Resolved.Fail -> if (r.reason == "element_not_found") step(i, step, "target_missing") else step(i, step, r.reason)
                }
            }
            StepKind.TAP -> {
                val screen = currentScreen ?: return step(i, step, "pending_screen")
                tapStep(map, snap, screen, step, i)
            }
            StepKind.TYPE -> {
                val screen = currentScreen ?: return step(i, step, "pending_screen")
                typeStep(map, snap, screen, step, params, i)
            }
            else -> step(i, step, "invalid_step")
        }
    }

    private fun tapStep(map: CommandMap, snap: ScreenSnapshot, currentScreen: String, step: Step, i: Int): StepPreview {
        val el = map.screens.getValue(currentScreen).elements[step.element]
            ?: return step(i, step, "target_missing")
        return when (val r = resolve(el, snap, { it.clickable })) {
            is Resolved.Node -> {
                val risk = ElementRisk.classifyNode(snap, r.node)
                val bounds = boundsOf(r.node)
                if (risk != null) step(i, step, "needs_risk_approval", risk, bounds, r.node.id)
                else step(i, step, "ready", bounds = bounds, nodeId = r.node.id)
            }
            is Resolved.Fail -> if (r.reason != "element_not_found") step(i, step, r.reason)
            else relativeTap(map, el, snap, i, step)
        }
    }

    /**
     * Mirrors CommandExecutor.relativeTap: the coordinate fallback is valid only with a matching layout
     * direction and is reported, never performed. A high-risk map label, or no clickable node under the
     * point, still forces approval (the fallback field stays so the caller sees the intended target).
     */
    private fun relativeTap(map: CommandMap, el: MapElement, snap: ScreenSnapshot, i: Int, step: Step): StepPreview {
        val rc = el.relativeCenter ?: return step(i, step, "target_missing")
        if (map.layoutRtl != snap.rtl) return step(i, step, "layout_direction_mismatch")
        // The map label alone is not enough: what actually sits under the point is what gets tapped, so
        // the real node's own risk decides. If nothing visible/enabled/clickable is under the point
        // the coordinates are not usable, so it must not be performed without approval either.
        val labelRisk = ElementRisk.classifyCommandElement(el)
        val under = clickableUnder(rc, snap)
        val underRisk = under?.let { ElementRisk.classifyNode(snap, it) }
        val risk = underRisk ?: labelRisk
        if (risk != null || under == null)
            return step(i, step, "needs_risk_approval", risk, fallback = "relative_coordinates")
        return step(i, step, "ready", fallback = "relative_coordinates")
    }

    /**
     * Returns the smallest-area visible, enabled, clickable node containing the point (rc.x * width,
     * rc.y * height), or null when there is none. Ties are resolved by stable order; the caller only
     * needs containment and risk, not which of several siblings was returned.
     */
    private fun clickableUnder(rc: Pair<Double, Double>, snap: ScreenSnapshot): UiNode? {
        if (snap.widthPx <= 0 || snap.heightPx <= 0) return null
        val x = (rc.first * snap.widthPx).toInt()
        val y = (rc.second * snap.heightPx).toInt()
        return snap.nodes
            .filter { it.visible && it.enabled && it.clickable &&
                it.left <= x && x < it.right && it.top <= y && y < it.bottom }
            .minByOrNull { (it.right - it.left) * (it.bottom - it.top) }
    }

    private fun typeStep(map: CommandMap, snap: ScreenSnapshot, currentScreen: String, step: Step, params: Map<String, String>, i: Int): StepPreview {
        val el = map.screens.getValue(currentScreen).elements[step.element]
            ?: return step(i, step, "target_missing")
        // The value comes from the map's own parameter or literal; it is used for its newline shape only.
        val value = step.literal ?: params[step.param] ?: return step(i, step, "invalid_params")
        return when (val r = resolve(el, snap, { it.editable })) {
            is Resolved.Node -> {
                val bounds = boundsOf(r.node)
                val labels = ElementRisk.Labels.of(r.node)
                if (r.node.password || r.node.sensitive) return step(i, step, "password_field_refused", bounds = bounds, nodeId = r.node.id)
                // The map element's own labels are classified too: a chat-like field is not only node text.
                val mapLabels = ElementRisk.Labels(text=(listOf(el.id) + el.aliases).joinToString(" "), resourceId=el.resourceId)
                val risk = ElementRisk.classifyTypeSubmit(labels, value) ?: ElementRisk.classifyTypeSubmit(mapLabels, value)
                if (risk != null) step(i, step, "needs_risk_approval", risk, bounds, r.node.id)
                else step(i, step, "ready", bounds = bounds, nodeId = r.node.id)
            }
            is Resolved.Fail -> if (r.reason != "element_not_found") step(i, step, r.reason) else step(i, step, "target_missing")
        }
    }

    /**
     * A map-level label risk for a TAP or TYPE step, usable without a screen (unknown foreground) and for
     * a step that is not on the current screen. It reads the map's own labels only.
     */
    private fun labelRiskOf(map: CommandMap, step: Step, params: Map<String, String>): ElementRisk.Risk? {
        if (step.kind != StepKind.TAP && step.kind != StepKind.TYPE) return null
        val screen = step.screen?.let { map.screens[it] } ?: return null
        val el = screen.elements[step.element] ?: return null
        val value = step.literal ?: params[step.param]
        return when (step.kind) {
            StepKind.TAP -> ElementRisk.classifyCommandElement(el)
            StepKind.TYPE -> {
                if (value == null || !value.contains('\n')) return null
                val labels = ElementRisk.Labels(text=(listOf(el.id) + el.aliases).joinToString(" "), resourceId=el.resourceId)
                ElementRisk.classifyTypeSubmit(labels, value)
            }
            else -> null
        }
    }

    // ---------------------------------------------------------------- mirrors of CommandExecutor

    /** The one screen whose anchors are all present, or null when none or several match. Mirrors CommandExecutor.identify. */
    fun identify(map: CommandMap, snap: ScreenSnapshot): String? {
        val hits = map.screens.values.filter { screen -> screen.anchors.all { anchorPresent(it, snap) } }
        return hits.singleOrNull()?.id
    }

    private fun anchorPresent(a: Anchor, snap: ScreenSnapshot): Boolean = snap.nodes.any { n ->
        n.visible && ((a.resourceId != null && n.resourceId == a.resourceId) ||
            a.texts.any { t -> NodeMatcher.norm(t) == NodeMatcher.norm(n.text) || NodeMatcher.norm(t) == NodeMatcher.norm(n.description) })
    }

    /** resource_id first, then semantic_type + aliases, climb=true. Mirrors CommandExecutor.resolve. */
    private sealed interface Resolved {
        data class Node(val node: UiNode) : Resolved
        data class Fail(val reason: String) : Resolved
    }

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

    /** Mirrors CommandExecutor.semanticOk. */
    private fun semanticOk(type: String, n: UiNode): Boolean {
        val cls = n.className.orEmpty()
        return when (type) {
            "switch" -> cls.contains("Switch") || cls.contains("Toggle") || cls.contains("CompoundButton")
            "checkbox" -> cls.contains("CheckBox") || cls.contains("CompoundButton")
            "text_field" -> n.editable || cls.contains("EditText")
            else -> true
        }
    }

    private fun boundsOf(n: UiNode): List<Int> = listOf(n.left, n.top, n.right, n.bottom)
}
