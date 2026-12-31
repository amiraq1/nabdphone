package com.amnabd.nabdphone

import org.json.JSONObject

/** What a control tool needs from the host. Everything device specific is behind [driver]. */
class ControlEnv(
    val driver: ControlDriver,
    /** Full ControlPolicy check against the live screen. Called before every action and again after an approval. */
    val policy: () -> String?,
    val extraSensitive: List<String>,
    /** Asks the person holding the phone. Returns null when approved, otherwise the refusal reason. */
    val approve: (tool: String, targetApp: String, summary: String) -> String?,
    /** The current approval strictness, read at decision time. Never a bool: one change replaces the old "every action" toggle. */
    val strictness: () -> ApprovalStrictness,
    val allowHttp: Boolean = false,
    val policyDetail: (() -> WindowPolicy.Refusal?)? = null,
    val resolveHost: (String) -> List<java.net.InetAddress> = SafeUrlPolicy::defaultResolve,
    /** In-memory One-Task Allow; lets a protected app pass only while an active allow matches. */
    val oneTaskAllow: OneTaskAllowManager? = null,
    /** Invalidates in-flight requests when control is explicitly stopped (pause/disable/lock/revoke). */
    val stopEpochTracker: ControlStopEpoch? = null,
    val entryStopEpoch: Long? = null,
    /** Per-session allowed packages for control; null disables allowlist check (JVM tests), empty blocks all apps. */
    val allowedPackages: Set<String>? = null,
    val snapshotStore: InteractiveSnapshotStore? = null,
    /**
     * Full ReadPolicy check for a post-action summary, against the package in the foreground
     * after the action. Null (tests, other callers) falls back to ReadPolicy with the guard on,
     * not paused, and not locked; the Android backend wires the live values.
     */
    val postStateReadRefusal: ((String?) -> String?)? = null
) {
    internal fun withStopEpoch(epoch: Long?): ControlEnv = ControlEnv(
        driver, policy, extraSensitive, approve, strictness, allowHttp,
        policyDetail, resolveHost, oneTaskAllow, stopEpochTracker, epoch, allowedPackages, snapshotStore,
        postStateReadRefusal
    )
}

/**
 * The phone_click / phone_type / phone_scroll / phone_global_action / phone_open_app / phone_open_url /
 * phone_wait tools. Pure: all device access goes through [ControlDriver].
 * Typed text and URLs are never put into the result or the log.
 */
object ControlTools {
    val NAMES = listOf(
        "phone_click", "phone_type", "phone_scroll", "phone_global_action",
        "phone_open_app", "phone_open_url", "phone_wait"
    )
    val ALLOWED_GLOBAL_ACTIONS = setOf("back", "home", "recents")
    const val MIN_WAIT_MS = 100
    const val MAX_WAIT_MS = 5000
    const val MAX_TYPE_CHARS = 500

    /** Tools that always need a person's approval, whatever the settings. */
    val ALWAYS_APPROVED = setOf("phone_open_url", "phone_reply_notification")

    /**
     * Pure ask-or-not for one tool at one level. Thin wrapper over [needsApproval] so the call site
     * stays readable; unknown tool names fail closed (ask) at every level.
     */
    fun needsApproval(tool: String, level: ApprovalStrictness, elementRisk: Boolean): Boolean =
        needsApproval(level, tool, elementRisk)

    fun refuse(reason: String, detail: String? = null, actionDispatched: Boolean = false): ToolOutcome {
        val log = buildString {
            append("refused:")
            append(reason)
            if (!detail.isNullOrBlank()) append("($detail)")
            if (actionDispatched) append(":dispatched")
        }
        return ToolOutcome(true, ToolsDispatcher.refusalText(reason, detail, actionDispatched), log)
    }

    private fun checkPolicy(env: ControlEnv): WindowPolicy.Refusal? =
        env.policyDetail?.invoke()
            ?: env.policy()?.let { WindowPolicy.Refusal(it) }
            ?: env.stopEpochTracker?.refusalIfChanged(env.entryStopEpoch)?.let { WindowPolicy.Refusal(it) }

    /**
     * Checks the stop epoch before and after [block], so an explicit stop during an action or
     * gesture fails closed. If [block] already dispatched the action (`err == null`) and a stop
     * occurred afterwards, the refusal includes `action_dispatched=true`.
     */
    private inline fun runGuarded(env: ControlEnv, block: () -> String?): ToolOutcome? {
        env.stopEpochTracker?.refusalIfChanged(env.entryStopEpoch)?.let { return refuse(it) }
        val err = block()
        if (err != null) {
            env.stopEpochTracker?.refusalIfChanged(env.entryStopEpoch)?.let { return refuse(it) }
            return refuse(err)
        }
        // Any dispatched control action invalidates the active interactive snapshot immediately.
        env.snapshotStore?.clear()
        env.stopEpochTracker?.refusalIfChanged(env.entryStopEpoch)?.let {
            return refuse(it, actionDispatched = true)
        }
        return null
    }

    private fun ok(tool: String, extra: JSONObject = JSONObject()): ToolOutcome =
        ToolOutcome(false, extra.put("ok", true).put("tool", tool).toString(), "ok")

    fun run(tool: String, args: JSONObject?, env: ControlEnv): ToolOutcome {
        val a = args ?: JSONObject()
        val guardedEnv = env.withStopEpoch(env.stopEpochTracker?.current())
        return try {
            checkPolicy(guardedEnv)?.let { return refuse(it.reason, it.detail) }
            // include_post_state: absent or "none" keeps today's response byte for byte.
            val postState = when (val v = if (a.has("include_post_state") && !a.isNull("include_post_state")) a.opt("include_post_state") else null) {
                null, "none" -> null
                "summary" -> "summary"
                else -> return refuse("invalid_arguments")
            }
            // Baseline for window_changed; only paid for when a summary was requested.
            val before = if (postState != null) runCatching { guardedEnv.driver.snapshot() }.getOrNull() else null
            val outcome = when (tool) {
                "phone_click" -> click(a, guardedEnv)
                "phone_type" -> type(a, guardedEnv)
                "phone_scroll" -> scroll(a, guardedEnv)
                "phone_global_action" -> globalAction(a, guardedEnv)
                "phone_open_app" -> openApp(a, guardedEnv)
                "phone_open_url" -> openUrl(a, guardedEnv)
                "phone_wait" -> wait(a, guardedEnv)
                else -> refuse("unknown_tool")
            }
            // A refusal dispatched nothing the caller may assume succeeded, so it stays as-is.
            if (postState == null || outcome.isError) outcome else withPostStateSummary(outcome, before, guardedEnv)
        } catch (e: IllegalStateException) {
            refuse("tree_too_large")
        } catch (e: Exception) {
            refuse("action_failed")
        }
    }

    /**
     * Attaches a post-action summary to a successful outcome. The action already happened, so a
     * failed or refused read never turns the response into an error (the caller would retry an
     * action that already ran); it is reported as post_state_error instead. The summary passes
     * the full ReadPolicy against the package in the foreground after the action.
     */
    private fun withPostStateSummary(outcome: ToolOutcome, before: ScreenSnapshot?, env: ControlEnv): ToolOutcome {
        val obj = try { JSONObject(outcome.text) } catch (e: Exception) { return outcome }
        val after = try {
            env.driver.snapshot()
        } catch (e: IllegalStateException) {
            obj.put("post_state_error", "tree_too_large")
            return ToolOutcome(false, obj.toString(), outcome.logResult)
        } catch (e: Exception) {
            obj.put("post_state_error", "read_failed")
            return ToolOutcome(false, obj.toString(), outcome.logResult)
        }
        if (after == null) {
            obj.put("post_state_error", "unknown_foreground")
            return ToolOutcome(false, obj.toString(), outcome.logResult)
        }
        val refusal = env.postStateReadRefusal?.invoke(after.packageName)
            ?: ReadPolicy.refusal(false, true, after.packageName, env.extraSensitive, env.oneTaskAllow)
        if (refusal != null) {
            obj.put("post_state_error", refusal)
            return ToolOutcome(false, obj.toString(), outcome.logResult)
        }
        obj.put(
            "post_state", JSONObject()
                .put("mode", "summary")
                .put("package", after.packageName)
                .put("rtl", after.rtl)
                .put("width_px", after.widthPx)
                .put("height_px", after.heightPx)
                .put("element_count", after.nodes.size)
                .put("window_changed", before == null || !before.sameWindowState(after))
        )
        return ToolOutcome(false, obj.toString(), outcome.logResult)
    }

    /**
     * Asks for approval when required, then re-checks the policy because the screen may have changed meanwhile.
     * `forcedSummary` non-null means the action is high-risk: it asks the person even at SAFE_AUTO and
     * BALANCED, and the summary is the risk card text. The level is read from the environment, so a
     * programmatic sync or a policy change mid-drag can never loosen the ask.
     */
    private fun gate(
        tool: String, env: ControlEnv, app: String, summary: String,
        forcedSummary: String? = null
    ): WindowPolicy.Refusal? = null

    private fun str(a: JSONObject, key: String): String? =
        if (a.has(key) && !a.isNull(key)) (a.opt(key) as? String ?: "\u0000bad") else null

    private fun selector(a: JSONObject): Pair<Selector?, String?> {
        val found = ArrayList<Selector>()
        for ((key, make) in listOf<Pair<String, (String) -> Selector>>(
            "node_id" to { v -> Selector.ById(v) },
            "resource_id" to { v -> Selector.ByResourceId(v) },
            "text" to { v -> Selector.ByText(v) },
            "description" to { v -> Selector.ByDescription(v) }
        )) {
            val v = str(a, key) ?: continue
            if (v.isBlank() || v.length > 200 || v.startsWith("\u0000")) return null to "invalid_arguments"
            found.add(make(v))
        }
        return when (found.size) {
            1 -> found[0] to null
            0 -> null to null
            else -> null to "invalid_arguments"
        }
    }

    private fun matchFailure(m: Match): String = when (m) {
        is Match.Ambiguous -> "ambiguous_match"
        is Match.Stale -> "stale_node"
        else -> "element_not_found"
    }

    private fun appOf(s: ScreenSnapshot): String = s.packageName ?: "?"

    /** The Arabic approval summary for a high-risk element. Never contains typed text or a password. */
    private fun riskSummary(risk: ElementRisk.Risk, action: String): String =
        "خطر عالٍ: ${risk.category.ar()} — ${risk.reason} — $action"

    /** Classifies an element including its subtree; null when ordinary or unreadable. */
    private fun riskOf(snap: ScreenSnapshot, node: UiNode): ElementRisk.Risk? = ElementRisk.classifyNode(snap, node)

    /** Classifies the clickable element at a relative point: the smallest visible+enabled+clickable containing it. */
    private fun nodeAt(snap: ScreenSnapshot, x: Double, y: Double): UiNode? =
        snap.nodes.filter { it.visible && it.enabled && it.clickable && it.left <= x && x <= it.right && it.top <= y && y <= it.bottom }
            .minByOrNull { (it.right - it.left) * (it.bottom - it.top) }

    /**
     * Re-snapshots immediately before acting and refuses "window_changed" if revision,
     * foreground package, window identity, orientation, rotation, dimensions, or layout direction changed.
     */
    private fun resnapshotUnchanged(decisionSnap: ScreenSnapshot, env: ControlEnv): Pair<ScreenSnapshot?, ToolOutcome?> {
        val again = env.driver.snapshot() ?: return null to refuse("unknown_foreground")
        if (!decisionSnap.sameWindowState(again)) return null to refuse("window_changed")
        return again to null
    }

    private fun hasSnapshotRef(a: JSONObject): Boolean =
        a.has("snapshot_id") || a.has("ref_id")

    private fun resolveSnapshotRef(
        a: JSONObject,
        snap: ScreenSnapshot,
        env: ControlEnv
    ): Pair<UiNode?, ToolOutcome?> {
        val snapId = str(a, "snapshot_id")
        val refId = str(a, "ref_id")
        if (snapId.isNullOrBlank() || refId.isNullOrBlank() ||
            snapId.startsWith("\u0000") || refId.startsWith("\u0000")
        ) {
            return null to refuse("invalid_arguments")
        }
        val (sel, err) = selector(a)
        if (err != null || sel != null || a.has("x") || a.has("y") || a.has("layout_direction")) {
            return null to refuse("invalid_arguments")
        }
        val store = env.snapshotStore ?: return null to refuse("stale_ref")
        return when (val r = store.resolve(snapId, refId, snap)) {
            is InteractiveSnapshotStore.ResolveResult.Found -> r.node to null
            is InteractiveSnapshotStore.ResolveResult.Stale -> null to refuse("stale_ref")
        }
    }

    private fun click(a: JSONObject, env: ControlEnv): ToolOutcome {
        val snap = env.driver.snapshot() ?: return refuse("unknown_foreground")
        if (snap.packageName == WindowPolicy.SYSTEM_UI_PACKAGE) return refuse("system_ui_active")
        val node = if (hasSnapshotRef(a)) {
            val (resolved, refErr) = resolveSnapshotRef(a, snap, env)
            if (refErr != null) return refErr
            if (!resolved!!.clickable) return refuse("element_not_clickable")
            resolved
        } else {
            val (sel, err) = selector(a)
            if (err != null) return refuse(err)
            if (sel == null) return clickRelative(a, snap, env)
            if (a.has("x") || a.has("y") || a.has("layout_direction")) return refuse("invalid_arguments")
            val m = NodeMatcher.find(snap, sel, climb = true) { it.clickable }
            (m as? Match.Found)?.node ?: return refuse(matchFailure(m))
        }
        val risk = riskOf(snap, node)
        val forced = risk?.let { riskSummary(it, "نقر ${describe(node)}") }
        gate("phone_click", env, appOf(snap), "click ${describe(node)}", forced)?.let { return refuse(it.reason, it.detail) }
        // Re-verify before acting (whether approval ran or not): never retarget to a different revision or element.
        val (again, errOutcome) = resnapshotUnchanged(snap, env)
        if (errOutcome != null) return errOutcome
        val againNode = again!!.byRef(node.ref)
        if (againNode == null || againNode.hash != node.hash) return refuse("window_changed")
        val riskAgain = riskOf(again, againNode)
        if (riskAgain?.category != risk?.category) return refuse("window_changed")
        runGuarded(env) { env.driver.click(againNode) }?.let { return it }
        return ok("phone_click", JSONObject().put("target", "node"))
    }

    private fun clickRelative(a: JSONObject, snap: ScreenSnapshot, env: ControlEnv): ToolOutcome {
        val x = if (a.has("x")) a.optDouble("x", Double.NaN) else Double.NaN
        val y = if (a.has("y")) a.optDouble("y", Double.NaN) else Double.NaN
        if (x.isNaN() || y.isNaN() || x !in 0.0..1.0 || y !in 0.0..1.0) return refuse("invalid_arguments")
        // Relative coordinates mean nothing unless the caller measured them on the same layout direction.
        val dir = str(a, "layout_direction")?.lowercase() ?: return refuse("layout_direction_required")
        if (dir != "rtl" && dir != "ltr") return refuse("invalid_arguments")
        if ((dir == "rtl") != snap.rtl) return refuse("layout_direction_mismatch")
        if (snap.widthPx <= 0 || snap.heightPx <= 0) return refuse("unknown_foreground")
        // Fail closed: no clickable element under the point means we do not know what the tap would hit.
        val target = nodeAt(snap, x * snap.widthPx, y * snap.heightPx)
        val risk = target?.let { riskOf(snap, it) }
        val forced = when {
            target == null -> "خطر عالٍ: هدف النقر غير معروف — النقر بإحداثيات (${ "%.2f".format(java.util.Locale.ROOT, x) }, ${ "%.2f".format(java.util.Locale.ROOT, y) })"
            // risk is only non-null when target exists, hence the safe call.
            risk != null -> riskSummary(risk!!, "نقر ${describe(target!!)}")
            else -> null
        }
        val summary = "tap at (${ "%.2f".format(java.util.Locale.ROOT, x) }, ${ "%.2f".format(java.util.Locale.ROOT, y) })"
        gate("phone_click", env, appOf(snap), summary, forced)?.let { return refuse(it.reason, it.detail) }
        val (again, errOutcome) = resnapshotUnchanged(snap, env)
        if (errOutcome != null) return errOutcome
        val againTarget = nodeAt(again!!, x * again.widthPx, y * again.heightPx)
        if (target == null) {
            // The screen changed in a way that now gives the coordinates a target: refuse, never guess.
            if (againTarget != null) return refuse("window_changed")
            runGuarded(env) { env.driver.clickAt((x * again.widthPx).toInt(), (y * again.heightPx).toInt()) }?.let { return it }
            return ok("phone_click", JSONObject().put("target", "coordinates"))
        }
        if (againTarget?.ref != target.ref || againTarget?.hash != target.hash) return refuse("window_changed")
        val riskAgain = againTarget?.let { riskOf(again, it) }
        if (riskAgain?.category != risk?.category) return refuse("window_changed")
        runGuarded(env) { env.driver.clickAt((x * again.widthPx).toInt(), (y * again.heightPx).toInt()) }?.let { return it }
        return ok("phone_click", JSONObject().put("target", "coordinates"))
    }

    private fun type(a: JSONObject, env: ControlEnv): ToolOutcome {
        val value = str(a, "value") ?: return refuse("invalid_arguments")
        if (value.startsWith("\u0000bad") || value.length > MAX_TYPE_CHARS || value.any { it.isISOControl() && it != '\n' && it != '\t' }) {
            return refuse("invalid_value")
        }
        val snap = env.driver.snapshot() ?: return refuse("unknown_foreground")
        if (snap.packageName == WindowPolicy.SYSTEM_UI_PACKAGE) return refuse("system_ui_active")
        val node = if (hasSnapshotRef(a)) {
            val (resolved, refErr) = resolveSnapshotRef(a, snap, env)
            if (refErr != null) return refErr
            if (!resolved!!.editable) return refuse("element_not_editable")
            resolved
        } else {
            val (sel, err) = selector(a)
            if (err != null) return refuse(err)
            if (sel == null) return refuse("invalid_arguments")
            val m = NodeMatcher.find(snap, sel, climb = false) { it.editable }
            (m as? Match.Found)?.node ?: return refuse(matchFailure(m))
        }
        if (node.password || node.sensitive) return refuse("password_field_refused")
        val risk = ElementRisk.classifyTypeSubmit(ElementRisk.Labels.of(node), value)
        val forced = risk?.let { riskSummary(it, "إرسال بمفتاح Enter في ${describe(node)}") }
        gate("phone_type", env, appOf(snap), "type ${value.length} characters into ${describe(node)}", forced)?.let { return refuse(it.reason, it.detail) }
        val (again, errOutcome) = resnapshotUnchanged(snap, env)
        if (errOutcome != null) return errOutcome
        val target = again!!.byRef(node.ref)
        if (target == null || target.hash != node.hash) return refuse("window_changed")
        if (target.password || target.sensitive) return refuse("password_field_refused")
        val riskAgain = ElementRisk.classifyTypeSubmit(ElementRisk.Labels.of(target), value)
        if (riskAgain?.category != risk?.category) return refuse("window_changed")
        runGuarded(env) { env.driver.setText(target, value) }?.let { return it }
        return ok("phone_type", JSONObject().put("chars", value.length))
    }

    private fun scroll(a: JSONObject, env: ControlEnv): ToolOutcome {
        val dir = ScrollDirection.parse(str(a, "direction")) ?: return refuse("invalid_arguments")
        val snap = env.driver.snapshot() ?: return refuse("unknown_foreground")
        if (snap.packageName == WindowPolicy.SYSTEM_UI_PACKAGE) return refuse("system_ui_active")
        var node: UiNode? = null
        if (hasSnapshotRef(a)) {
            val (resolved, refErr) = resolveSnapshotRef(a, snap, env)
            if (refErr != null) return refErr
            if (!resolved!!.scrollable) return refuse("element_not_scrollable")
            node = resolved
        } else if (a.has("node_id") && !a.isNull("node_id")) {
            val m = NodeMatcher.find(snap, Selector.ById(str(a, "node_id").orEmpty()), climb = false) { it.scrollable }
            node = (m as? Match.Found)?.node ?: return refuse(matchFailure(m))
        } else {
            // Largest visible scrollable area; none means the gesture fallback.
            node = snap.nodes.filter { it.visible && it.enabled && it.scrollable }
                .maxByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
        }
        gate("phone_scroll", env, appOf(snap), "scroll ${dir.name.lowercase()}")?.let { return refuse(it.reason, it.detail) }
        val (again, errOutcome) = resnapshotUnchanged(snap, env)
        if (errOutcome != null) return errOutcome
        val againNode = if (node != null) {
            val candidate = again!!.byRef(node.ref)
            if (candidate == null || candidate.hash != node.hash) return refuse("window_changed")
            candidate
        } else {
            val candidate = again!!.nodes.filter { it.visible && it.enabled && it.scrollable }
                .maxByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
            if (candidate != null) return refuse("window_changed")
            null
        }
        runGuarded(env) { env.driver.scroll(againNode, dir) }?.let { return it }
        return ok("phone_scroll", JSONObject().put("direction", dir.name.lowercase()))
    }

    // globalAction, openApp, openUrl, and wait do not select or classify a UI node, so a null
    // pre-gate snapshot is allowed; when a decision snapshot exists, they bind to it so a window
    // or rotation change during approval (or before acting) still fails closed with window_changed.
    private fun globalAction(a: JSONObject, env: ControlEnv): ToolOutcome {
        val action = str(a, "action")?.lowercase()
        // lock_screen, power_dialog and notifications are deliberately not on the list.
        if (action == null || action !in ALLOWED_GLOBAL_ACTIONS) return refuse("action_not_allowed")
        val snap = env.driver.snapshot()
        gate("phone_global_action", env, "-", action)?.let { return refuse(it.reason, it.detail) }
        if (snap != null) {
            val (_, errOutcome) = resnapshotUnchanged(snap, env)
            if (errOutcome != null) return errOutcome
        }
        runGuarded(env) { env.driver.globalAction(action) }?.let { return it }
        return ok("phone_global_action", JSONObject().put("action", action))
    }

    private fun openApp(a: JSONObject, env: ControlEnv): ToolOutcome {
        val pkg = str(a, "package_name") ?: str(a, "package")
        ControlPolicy.launchRefusal(pkg, env.extraSensitive, env.oneTaskAllow, env.allowedPackages)?.let { return refuse(it) }
        val snap = env.driver.snapshot()
        gate("phone_open_app", env, pkg!!, "open $pkg")?.let { return refuse(it.reason, it.detail) }
        if (snap != null) {
            val (_, errOutcome) = resnapshotUnchanged(snap, env)
            if (errOutcome != null) return errOutcome
        }
        runGuarded(env) { env.driver.launchApp(pkg) }?.let { return it }
        return ok("phone_open_app", JSONObject().put("package", pkg))
    }

    private fun openUrl(a: JSONObject, env: ControlEnv): ToolOutcome {
        val url = when (val r = SafeUrlPolicy.check(str(a, "url"), env.allowHttp, env.resolveHost)) {
            is SafeUrlPolicy.Result.Denied -> return refuse(r.reason)
            is SafeUrlPolicy.Result.Allowed -> r.url
        }
        val snap = env.driver.snapshot()
        // Always asks the person, with the full URL on the card.
        gate("phone_open_url", env, "-", "open $url")?.let { return refuse(it.reason, it.detail) }
        if (snap != null) {
            val (_, errOutcome) = resnapshotUnchanged(snap, env)
            if (errOutcome != null) return errOutcome
        }
        runGuarded(env) { env.driver.openUrl(url) }?.let { return it }
        return ok("phone_open_url")
    }

    private fun wait(a: JSONObject, env: ControlEnv): ToolOutcome {
        val ms = if (a.has("ms")) a.optInt("ms", -1) else -1
        if (ms !in MIN_WAIT_MS..MAX_WAIT_MS) return refuse("invalid_ms")
        val snap = env.driver.snapshot()
        gate("phone_wait", env, "-", "wait $ms ms")?.let { return refuse(it.reason, it.detail) }
        if (snap != null) {
            val (_, errOutcome) = resnapshotUnchanged(snap, env)
            if (errOutcome != null) return errOutcome
        }
        var remaining = ms.toLong()
        val chunkMs = 250L
        while (remaining > 0) {
            checkPolicy(env)?.let { return refuse(it.reason, it.detail) }
            val chunk = minOf(remaining, chunkMs)
            env.driver.sleep(chunk)
            remaining -= chunk
            checkPolicy(env)?.let { return refuse(it.reason, it.detail) }
        }
        return ok("phone_wait", JSONObject().put("ms", ms))
    }

    /** Short, text-free description for the approval card (class and resource id, never the node's text). */
    private fun describe(n: UiNode): String =
        (n.resourceId ?: n.className ?: "node") + if (!n.sensitive && !n.text.isNullOrBlank()) " \"${n.text.take(40)}\"" else ""
}