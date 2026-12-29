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

fun snapshot(
    pkg: String?,
    vararg nodes: UiNode,
    rtl: Boolean = false,
    w: Int = 1000,
    h: Int = 2000,
    revision: Long = 0L,
    windowId: Int? = null,
    orientation: Int = 0,
    rotation: Int = 0
) = ScreenSnapshot(pkg, nodes.toList(), w, h, rtl, revision, windowId, orientation, rotation)

open class FakeDriver(
    var screen: ScreenSnapshot?,
    var versionCode: Long? = 35,
    var revision: Long = 0L,
    var windowId: Int? = null,
    var orientation: Int = 0,
    var rotation: Int = 0
) : ControlDriver {
    var now = 0L
    val actions = mutableListOf<String>()
    /** Called after every successful action so a test can switch to the next screen. */
    var onAction: (String) -> Unit = {}
    /** Called on each snapshot() before returning, so tests can simulate mid-step window/revision changes. */
    var onSnapshot: (Int) -> Unit = {}
    var snapshotCalls = 0
    var gestureCancelledCount = 0

    fun bumpRevision(delta: Long = 1L): Long {
        revision += delta
        return revision
    }

    open override fun snapshot(): ScreenSnapshot? {
        snapshotCalls++
        onSnapshot(snapshotCalls)
        val s = screen ?: return null
        return s.copy(
            revision = if (revision != 0L) revision else s.revision,
            windowId = windowId ?: s.windowId,
            orientation = if (orientation != 0) orientation else s.orientation,
            rotation = if (rotation != 0) rotation else s.rotation
        )
    }
    private fun act(s: String): String? { actions.add(s); onAction(s); return null }
    open override fun windowSnapshot(): ScreenSnapshot? = super.windowSnapshot()
    open override fun click(node: UiNode) = act("click:${node.ref}")
    override fun clickAt(xPx: Int, yPx: Int) = act("clickAt:$xPx,$yPx")
    override fun setText(node: UiNode, text: String) = act("type:${node.ref}:$text")
    override fun scroll(node: UiNode?, direction: ScrollDirection) = act("scroll:${node?.ref}:${direction.name.lowercase()}")
    override fun globalAction(action: String) = act("global:$action")
    override fun launchApp(packageName: String) = act("launch:$packageName")
    override fun openUrl(url: String) = act("url:$url")
    override fun installedVersionCode(packageName: String) = versionCode
    open override fun sleep(ms: Long) { now += ms }
    open override fun wakeSeq(): Long = super.wakeSeq()
    open override fun awaitWake(
        afterSeq: Long,
        timeoutMs: Long,
        stopEpochTracker: ControlStopEpoch?,
        entryEpoch: Long?
    ): Boolean = super.awaitWake(afterSeq, timeoutMs, stopEpochTracker, entryEpoch)
    override fun cancelGesture() { gestureCancelledCount++ }
}

fun controlEnv(
    driver: ControlDriver,
    policy: () -> String? = { null },
    approve: (String, String, String) -> String? = { _, _, _ -> null },
    strictness: ApprovalStrictness = ApprovalStrictness.SAFE_AUTO,
    resolveHost: (String) -> List<java.net.InetAddress> = { listOf(java.net.InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) },
    stopEpochTracker: ControlStopEpoch? = null
) = ControlEnv(driver, policy, emptyList(), approve, { strictness }, resolveHost = resolveHost, stopEpochTracker = stopEpochTracker)