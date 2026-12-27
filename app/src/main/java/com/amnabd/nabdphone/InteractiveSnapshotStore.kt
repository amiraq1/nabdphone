package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory store for the single active `interactive` tree snapshot.
 *
 * Any newer snapshot, window/foreground change, element mutation, TTL expiry, or `revokeAll`
 * invalidates previous `(snapshot_id, ref_id)` pairs with `stale_ref`.
 */
class InteractiveSnapshotStore(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS
) {
    data class InteractiveSnapshot(
        val snapshotId: String,
        val screen: ScreenSnapshot,
        val createdAtMs: Long,
        val refs: Map<String, UiNode>,
        val orderedElements: List<Pair<String, UiNode>>
    )

    sealed class ResolveResult {
        data class Found(val node: UiNode) : ResolveResult()
        data object Stale : ResolveResult()
    }

    private val lock = Any()
    private val seq = AtomicLong(0)
    private var active: InteractiveSnapshot? = null

    fun capture(screen: ScreenSnapshot): InteractiveSnapshot {
        val id = "snap-${seq.incrementAndGet()}-${screen.revision}"
        val refs = LinkedHashMap<String, UiNode>()
        val ordered = ArrayList<Pair<String, UiNode>>()
        var idx = 0
        for (n in screen.nodes) {
            if (!n.visible || !n.enabled) continue
            if (!n.clickable && !n.editable && !n.scrollable) continue
            val refId = "r${idx++}"
            refs[refId] = n
            ordered.add(refId to n)
        }
        val snap = InteractiveSnapshot(id, screen, clock(), refs, ordered)
        synchronized(lock) {
            active = snap
        }
        return snap
    }

    fun resolve(snapshotId: String?, refId: String?, currentScreen: ScreenSnapshot): ResolveResult {
        if (snapshotId.isNullOrBlank() || refId.isNullOrBlank()) return ResolveResult.Stale
        val snap = synchronized(lock) { active } ?: return ResolveResult.Stale
        if (snap.snapshotId != snapshotId) return ResolveResult.Stale
        if (clock() - snap.createdAtMs > ttlMs) return ResolveResult.Stale
        if (!snap.screen.sameWindowState(currentScreen)) return ResolveResult.Stale
        val captured = snap.refs[refId] ?: return ResolveResult.Stale
        val live = currentScreen.byRef(captured.ref) ?: return ResolveResult.Stale
        if (live.hash != captured.hash || live.password != captured.password || live.sensitive != captured.sensitive) {
            return ResolveResult.Stale
        }
        return ResolveResult.Found(live)
    }

    fun clear() {
        synchronized(lock) {
            active = null
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 30_000L
        const val REDACTED = "[محجوب]"

        val global = InteractiveSnapshotStore()

        fun toInteractiveJson(snap: InteractiveSnapshot): JSONObject {
            val elements = JSONArray()
            for ((refId, n) in snap.orderedElements) {
                val obj = JSONObject()
                    .put("ref_id", refId)
                    .put("node_id", n.id)
                n.className?.let { obj.put("class", it) }
                n.resourceId?.let { obj.put("resource_id", it) }
                if (n.password || n.sensitive) {
                    obj.put("text", REDACTED)
                } else {
                    n.text?.let { obj.put("text", it) }
                    n.description?.let { obj.put("description", it) }
                }
                if (n.clickable) obj.put("clickable", true)
                if (n.editable) obj.put("editable", true)
                if (n.scrollable) obj.put("scrollable", true)
                if (n.password) obj.put("password", true)
                obj.put("bounds", JSONArray().put(n.left).put(n.top).put(n.right).put(n.bottom))
                elements.put(obj)
            }
            return JSONObject()
                .put("mode", "interactive")
                .put("snapshot_id", snap.snapshotId)
                .put("package", snap.screen.packageName ?: JSONObject.NULL)
                .put("rtl", snap.screen.rtl)
                .put("width_px", snap.screen.widthPx)
                .put("height_px", snap.screen.heightPx)
                .put("elements", elements)
        }
    }
}
