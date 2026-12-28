package com.amnabd.nabdphone

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InteractiveSnapshotStoreTest {
    private val app = "com.example.app"

    private fun node(
        ref: Int,
        className: String = "android.widget.Button",
        text: String? = null,
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        password: Boolean = false,
        sensitive: Boolean = false,
        visible: Boolean = true,
        enabled: Boolean = true,
        left: Int = 0, top: Int = 0, right: Int = 100, bottom: Int = 50
    ): UiNode {
        val hash = NodeRef.hash(className, null, "$left,$top,$right,$bottom")
        return UiNode(
            ref = ref, parent = 0, hash = hash, className = className, resourceId = null,
            text = text, description = null, clickable = clickable, editable = editable,
            password = password, sensitive = sensitive, scrollable = scrollable,
            enabled = enabled, visible = visible, left = left, top = top, right = right, bottom = bottom
        )
    }

    private fun screen(
        nodes: List<UiNode>,
        pkg: String = app,
        revision: Long = 1L
    ) = ScreenSnapshot(pkg, nodes, 1080, 2400, rtl = false, revision = revision, windowId = 10)

    private fun env(
        driver: ControlDriver,
        store: InteractiveSnapshotStore,
        policy: () -> String? = { null },
        allowedPackages: Set<String>? = setOf(app)
    ) = ControlEnv(
        driver = driver,
        policy = policy,
        extraSensitive = emptyList(),
        approve = { _, _, _ -> null },
        strictness = { ApprovalStrictness.SAFE_AUTO },
        allowedPackages = allowedPackages,
        snapshotStore = store
    )

    @Test
    fun interactiveTreeIncludesActionableNodesAndRedactsSecrets() {
        val store = InteractiveSnapshotStore({ 1_000L })
        val s = screen(
            listOf(
                node(0, "android.widget.FrameLayout", text = "Header"), // non-interactive -> excluded
                node(1, "android.widget.Button", text = "Submit", clickable = true),
                node(2, "android.widget.EditText", text = "secret123", editable = true, password = true).copy(description = "hidden-desc"),
                node(3, "android.widget.EditText", text = "482913", editable = true, sensitive = true),
                node(4, "android.widget.ScrollView", scrollable = true)
            )
        )
        val snap = store.capture(s)
        val json = InteractiveSnapshotStore.toInteractiveJson(snap)
        assertEquals("interactive", json.getString("mode"))
        assertEquals(snap.snapshotId, json.getString("snapshot_id"))
        val els = json.getJSONArray("elements")
        assertEquals(4, els.length())
        assertEquals("r0", els.getJSONObject(0).getString("ref_id"))
        assertEquals("Submit", els.getJSONObject(0).getString("text"))
        assertEquals(InteractiveSnapshotStore.REDACTED, els.getJSONObject(1).getString("text"))
        assertTrue(els.getJSONObject(1).getBoolean("password"))
        assertEquals(InteractiveSnapshotStore.REDACTED, els.getJSONObject(2).getString("text"))
        assertFalse(json.toString().contains("secret123"))
        assertFalse(json.toString().contains("482913"))
        assertFalse(json.toString().contains("hidden-desc"))
    }

    @Test
    fun clickTypeScrollWithValidRefSucceedsAndInvalidatesOnStaleConditions() {
        var now = 1_000L
        val store = InteractiveSnapshotStore({ now }, ttlMs = 5_000L)
        val s1 = screen(
            listOf(
                node(0, "android.widget.Button", text = "Go", clickable = true),
                node(1, "android.widget.EditText", text = "", editable = true),
                node(2, "android.widget.ScrollView", scrollable = true)
            )
        )
        val snap1 = store.capture(s1)
        val d = FakeDriver(s1, revision = 1L, windowId = 10)
        val e = env(d, store)

        val clickRes = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snap1.snapshotId).put("ref_id", "r0"),
            e
        )
        assertFalse(clickRes.isError)

        // Immediately reusing the same ref_id after an action must be rejected as stale_ref.
        val reuseStale = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snap1.snapshotId).put("ref_id", "r0"),
            e
        )
        assertTrue(reuseStale.isError)
        assertEquals("stale_ref", JSONObject(reuseStale.text).getString("code"))

        // Re-capture for type & scroll tests.
        val snapType = store.capture(s1)
        val typeRes = ControlTools.run(
            "phone_type",
            JSONObject().put("snapshot_id", snapType.snapshotId).put("ref_id", "r1").put("value", "hello"),
            e
        )
        assertFalse(typeRes.isError)

        val snapScroll = store.capture(s1)
        val scrollRes = ControlTools.run(
            "phone_scroll",
            JSONObject().put("snapshot_id", snapScroll.snapshotId).put("ref_id", "r2").put("direction", "down"),
            e
        )
        assertFalse(scrollRes.isError)

        // Re-capture for stale-condition tests below.
        val snapActive = store.capture(s1)

        // 1. Window revision changed -> stale_ref with retryable=true
        d.revision = 2L
        d.screen = screen(s1.nodes, revision = 2L)
        val revStale = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snapActive.snapshotId).put("ref_id", "r0"),
            e
        )
        assertTrue(revStale.isError)
        val revJson = JSONObject(revStale.text)
        assertEquals("stale_ref", revJson.getString("code"))
        assertEquals("stale_ref", revJson.getString("reason"))
        assertTrue(revJson.getBoolean("retryable"))

        // 2. Element bounds/hash changed -> stale_ref
        d.revision = 1L
        d.screen = screen(
            listOf(
                node(0, "android.widget.Button", text = "Go", clickable = true, left = 10, right = 110),
                s1.nodes[1], s1.nodes[2]
            ),
            revision = 1L
        )
        val hashStale = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snapActive.snapshotId).put("ref_id", "r0"),
            e
        )
        assertTrue(hashStale.isError)
        assertEquals("stale_ref", JSONObject(hashStale.text).getString("code"))

        // 2b. Recycled list row: same bounds & hash, different text/description -> stale_ref
        d.screen = screen(
            listOf(
                node(0, "android.widget.Button", text = "Delete Account", clickable = true),
                s1.nodes[1], s1.nodes[2]
            ),
            revision = 1L
        )
        val recycledStale = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snapActive.snapshotId).put("ref_id", "r0"),
            e
        )
        assertTrue(recycledStale.isError)
        assertEquals("stale_ref", JSONObject(recycledStale.text).getString("code"))

        // 3. Newer snapshot issued -> older snapshot_id is stale_ref
        d.screen = s1
        val snap2 = store.capture(s1)
        val olderStale = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snapActive.snapshotId).put("ref_id", "r0"),
            e
        )
        assertTrue(olderStale.isError)
        assertEquals("stale_ref", JSONObject(olderStale.text).getString("code"))

        // 4. TTL expiry -> stale_ref
        now += 5_001L
        val expStale = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snap2.snapshotId).put("ref_id", "r0"),
            e
        )
        assertTrue(expStale.isError)
        assertEquals("stale_ref", JSONObject(expStale.text).getString("code"))

        // 5. revokeAll (store.clear()) -> stale_ref
        now = 1_000L
        val snap3 = store.capture(s1)
        store.clear()
        val clearStale = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snap3.snapshotId).put("ref_id", "r0"),
            e
        )
        assertTrue(clearStale.isError)
        assertEquals("stale_ref", JSONObject(clearStale.text).getString("code"))
    }

    @Test
    fun refActionEnforcesPasswordRefusalAllowlistAndRejectsMixedSelectors() {
        val store = InteractiveSnapshotStore({ 1_000L })
        val s = screen(
            listOf(
                node(0, "android.widget.EditText", editable = true, password = true),
                node(1, "android.widget.Button", text = "Ok", clickable = true)
            )
        )
        val snap = store.capture(s)
        val d = FakeDriver(s, revision = 1L, windowId = 10)

        // Password field still refused when targeted by ref_id
        val pwRes = ControlTools.run(
            "phone_type",
            JSONObject().put("snapshot_id", snap.snapshotId).put("ref_id", "r0").put("value", "abc"),
            env(d, store)
        )
        assertTrue(pwRes.isError)
        assertEquals("password_field_refused", JSONObject(pwRes.text).getString("code"))

        // Policy / allowlist refusal at execution time still blocks ref_id
        val policyRes = ControlTools.run(
            "phone_click",
            JSONObject().put("snapshot_id", snap.snapshotId).put("ref_id", "r1"),
            env(d, store, policy = { "app_not_allowlisted" })
        )
        assertTrue(policyRes.isError)
        assertEquals("app_not_allowlisted", JSONObject(policyRes.text).getString("code"))

        // Mixing snapshot_id/ref_id with other selectors or coordinates, or omitting snapshot_id/ref_id -> invalid_arguments
        for (bad in listOf(
            JSONObject().put("snapshot_id", snap.snapshotId).put("ref_id", "r1").put("text", "Ok"),
            JSONObject().put("snapshot_id", snap.snapshotId).put("ref_id", "r1").put("x", 0.5).put("y", 0.5).put("layout_direction", "ltr"),
            JSONObject().put("ref_id", "r1"),
            JSONObject().put("snapshot_id", snap.snapshotId)
        )) {
            val res = ControlTools.run("phone_click", bad, env(d, store))
            assertTrue(res.isError)
            assertEquals("invalid_arguments", JSONObject(res.text).getString("code"))
        }
    }
}
