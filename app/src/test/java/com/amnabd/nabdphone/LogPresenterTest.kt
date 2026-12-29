package com.amnabd.nabdphone

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogPresenterTest {
    private fun arr(vararg rows: Triple<String, String, String>): JSONArray {
        val a = JSONArray()
        var ts = 1000L
        for ((tool, client, result) in rows) {
            a.put(LogPresenterToolEntry.entry(tool, client, result, ts))
            ts += 1000L
        }
        return a
    }

    private object LogPresenterToolEntry {
        fun entry(tool: String, client: String, result: String, ts: Long) =
            org.json.JSONObject().put("tool", tool).put("client", client).put("result", result).put("ts", ts)
    }

    @Test fun parseReturnsNewestFirst() {
        val list = LogPresenter.parse(arr(Triple("phone_status", "c1", "ok"), Triple("phone_click", "c1", "ok")))
        assertEquals(2, list.size)
        assertEquals("phone_click", list[0].tool)
        assertEquals("phone_status", list[1].tool)
    }

    @Test fun parseSkipsMalformedEntries() {
        val a = JSONArray().put("nope").put(org.json.JSONObject().put("tool", "phone_status").put("result", "ok").put("ts", 5L))
        val list = LogPresenter.parse(a)
        assertEquals(1, list.size)
        assertEquals("phone_status", list[0].tool)
    }

    @Test fun toolMappingCoversKnownAndUnknown() {
        assertEquals(LogPresenter.Tool.GET_TREE, LogPresenter.toolOf("phone_get_tree"))
        assertEquals(LogPresenter.Tool.REPLY_NOTIFICATION, LogPresenter.toolOf("phone_reply_notification"))
        assertEquals(LogPresenter.Tool.UNKNOWN, LogPresenter.toolOf("phone_something_new"))
        assertEquals(LogPresenter.Tool.UNKNOWN, LogPresenter.toolOf(""))
    }

    @Test fun resultKinds() {
        assertEquals(LogPresenter.ResultKind.OK, LogPresenter.resultKind("ok"))
        assertEquals(LogPresenter.ResultKind.OK, LogPresenter.resultKind("ok:extra"))
        assertEquals(LogPresenter.ResultKind.REFUSED, LogPresenter.resultKind("refused:paused"))
        assertEquals(LogPresenter.ResultKind.REFUSED, LogPresenter.resultKind("refused:sensitive_app(detail)"))
        assertEquals(LogPresenter.ResultKind.REFUSED, LogPresenter.resultKind("invalid_tool"))
        assertEquals(LogPresenter.ResultKind.OK, LogPresenter.resultKind("cmd:open:ACT:steps=2/2:ok"))
        assertEquals(LogPresenter.ResultKind.ERROR, LogPresenter.resultKind("cmd:open:ACT:steps=1/2:failed"))
        assertEquals(LogPresenter.ResultKind.ERROR, LogPresenter.resultKind("error:boom"))
    }

    @Test fun categoriesSplitReadControlAndErrors() {
        assertEquals(LogPresenter.Category.READ, LogPresenter.categoryOf("phone_screenshot", "ok"))
        assertEquals(LogPresenter.Category.CONTROL, LogPresenter.categoryOf("phone_click", "ok"))
        assertEquals(LogPresenter.Category.ERROR, LogPresenter.categoryOf("phone_click", "refused:paused"))
        assertEquals(LogPresenter.Category.ERROR, LogPresenter.categoryOf("phone_status", "refused:insufficient_scope"))
    }

    @Test fun filtersAreDisjointForSuccessAndErrors() {
        val entries = LogPresenter.parse(
            arr(
                Triple("phone_status", "c1", "ok"),
                Triple("phone_click", "c1", "ok"),
                Triple("phone_click", "c1", "refused:approval_denied"),
                Triple("phone_get_tree", "c1", "refused:sensitive_app")
            )
        )
        assertEquals(4, LogPresenter.filter(entries, LogPresenter.Filter.ALL).size)
        assertEquals(1, LogPresenter.filter(entries, LogPresenter.Filter.READ).size)
        assertEquals(1, LogPresenter.filter(entries, LogPresenter.Filter.CONTROL).size)
        assertEquals(2, LogPresenter.filter(entries, LogPresenter.Filter.ERRORS).size)
        // Every entry belongs to exactly one filter bucket.
        val union = LogPresenter.Filter.entries.filter { it != LogPresenter.Filter.ALL }
            .sumOf { LogPresenter.filter(entries, it).size }
        assertEquals(entries.size, union)
    }

    @Test fun relativeTimeBuckets() {
        val now = 1_000_000_000L
        assertEquals(LogPresenter.TimeUnit.NOW, LogPresenter.relativeTime(now, now - 10_000).unit)
        assertEquals(LogPresenter.RelativeTime(LogPresenter.TimeUnit.MINUTE, 2), LogPresenter.relativeTime(now, now - 125_000))
        assertEquals(LogPresenter.RelativeTime(LogPresenter.TimeUnit.HOUR, 3), LogPresenter.relativeTime(now, now - 3 * 3600_000L - 5_000))
        assertEquals(LogPresenter.RelativeTime(LogPresenter.TimeUnit.DAY, 2), LogPresenter.relativeTime(now, now - 2 * 86400_000L))
        // A clock that moved backwards is treated as "now", never negative.
        assertEquals(LogPresenter.TimeUnit.NOW, LogPresenter.relativeTime(now, now + 500_000).unit)
    }

    @Test fun refusalReasonStripsPrefixAndDetail() {
        assertEquals("paused", LogPresenter.refusalReason("refused:paused"))
        assertEquals("overlay_present", LogPresenter.refusalReason("refused:overlay_present(com.foo)"))
        assertEquals("invalid_tool", LogPresenter.refusalReason("invalid_tool"))
        assertTrue(LogPresenter.refusalReason("refused:").isEmpty())
        assertFalse(LogPresenter.refusalReason("refused:ok").startsWith("refused"))
    }

    @Test fun onboardingKeyIsUiOnlyAndNotAPolicyKey() {
        assertEquals("onboarding_done", Prefs.KEY_ONBOARDING_DONE)
        assertFalse(Prefs.isPolicyKey(Prefs.KEY_ONBOARDING_DONE))
    }

    @Test fun httpReqEntryDisplaysMethodAndRawPath() {
        val entries = LogPresenter.parse(arr(Triple("http_req", "POST", "/api/muse/oauth/token")))
        assertEquals(1, entries.size)
        val entry = entries[0]
        assertEquals(LogPresenter.Tool.HTTP_REQ, entry.toolKind)
        assertEquals(LogPresenter.Category.READ, entry.category)
        val line = LogPresenter.formatHttpRequestLine(entry)
        assertTrue(line != null && line.contains("POST") && line.contains("/api/muse/oauth/token"))
    }
}
