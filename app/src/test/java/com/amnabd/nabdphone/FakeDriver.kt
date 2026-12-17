package com.amnabd.nabdphone

/** Test helpers: build snapshots by hand and record what a driver was asked to do. */
fun uiNode(
    ref: Int, parent: Int = if (ref == 0) -1 else 0, text: String? = null, desc: String? = null, rid: String? = null,
    cls: String = "android.view.View", clickable: Boolean = false, editable: Boolean = false, password: Boolean = false,
    sensitive: Boolean = password, scrollable: Boolean = false, visible: Boolean = true, enabled: Boolean = true,
    bounds: List<Int> = listOf(0, ref * 100, 1000, ref * 100 + 90)
) = UiNode(
    ref, parent, NodeRef.hash(cls, rid, bounds.joinToString(",")), cls, rid, text, desc, clickable, editable, password,
    sensitive, scrollable, enabled, visible, bounds[0], bounds[1], bounds[2], bounds[3]
)

fun snapshot(pkg: String?, vararg nodes: UiNode, rtl: Boolean = false, w: Int = 1000, h: Int = 2000) =
    ScreenSnapshot(pkg, nodes.toList(), w, h, rtl)

class FakeDriver(var screen: ScreenSnapshot?, var versionCode: Long? = 35) : ControlDriver {
    var now = 0L
    val actions = mutableListOf<String>()
    /** Called after every successful action so a test can switch to the next screen. */
    var onAction: (String) -> Unit = {}
    var snapshotCalls = 0
    var gestureCancelledCount = 0

    override fun snapshot(): ScreenSnapshot? { snapshotCalls++; return screen }
    private fun act(s: String): String? { actions.add(s); onAction(s); return null }
    override fun click(node: UiNode) = act("click:${node.ref}")
    override fun clickAt(xPx: Int, yPx: Int) = act("clickAt:$xPx,$yPx")
    override fun setText(node: UiNode, text: String) = act("type:${node.ref}:$text")
    override fun scroll(node: UiNode?, direction: ScrollDirection) = act("scroll:${node?.ref}:${direction.name.lowercase()}")
    override fun globalAction(action: String) = act("global:$action")
    override fun launchApp(packageName: String) = act("launch:$packageName")
    override fun openUrl(url: String) = act("url:$url")
    override fun installedVersionCode(packageName: String) = versionCode
    override fun sleep(ms: Long) { now += ms }
    override fun cancelGesture() { gestureCancelledCount++ }
}

fun controlEnv(
    driver: ControlDriver,
    policy: () -> String? = { null },
    approve: (String, String, String) -> String? = { _, _, _ -> null },
    strictness: ApprovalStrictness = ApprovalStrictness.SAFE_AUTO,
    resolveHost: (String) -> List<java.net.InetAddress> = { listOf(java.net.InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) },
    touchGuard: TouchStopGuard? = null
) = ControlEnv(driver, policy, emptyList(), approve, { strictness }, resolveHost = resolveHost, touchGuard = touchGuard)