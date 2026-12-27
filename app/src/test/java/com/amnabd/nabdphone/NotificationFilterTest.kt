package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class NotificationFilterTest {
    private fun n(pkg: String?, text: String?, title: String? = "t", key: String = pkg + "|1", reply: Boolean = true, at: Long = 1) =
        NotificationModel(key, pkg, title, text, reply, at)

    @Test fun ordinaryNotificationsPass() {
        val v = NotificationFilter.filter(listOf(n("com.chat.app", "See you at 5", "Sara")), emptyList()).single()
        assertEquals("See you at 5", v.text); assertEquals("Sara", v.title); assertFalse(v.redacted); assertTrue(v.canReply)
    }

    @Test fun thisAppAndSensitiveAppsAreExcluded() {
        val items = listOf(
            n(ReadPolicy.SELF_PACKAGE, "pairing code 123456"), n("${ReadPolicy.SELF_PACKAGE}.x", "x"),
            n("com.x8bit.bitwarden", "vault"), n("com.paypal.android.p2pmobile", "You got money"),
            n("com.custom.sensitive", "private"), n(null, "no package"), n("com.chat.app", "ok")
        )
        val out = NotificationFilter.filter(items, listOf("com.custom.sensitive"))
        assertEquals(listOf("com.chat.app"), out.map { it.packageName })
    }

    @Test fun otpMessagesAreRedactedInEnglishAndArabic() {
        val secrets = listOf(
            "Your verification code is 482913", "OTP: 118822", "Use 9921 as your PIN", "Your CVV is 731",
            "رمز التحقق الخاص بك هو 482913", "كود التحقق: 7788", "الرقم السري المؤقت 5566", "رمزك هو 123456",
            "Security code 884422", "Your code: ٤٨٢٩١٣"
        )
        for (s in secrets) {
            val v = NotificationFilter.filter(listOf(n("com.bank.sms", s)), emptyList()).single()
            assertTrue(s, v.redacted)
            assertEquals(s, NotificationFilter.REDACTED_MARKER, v.text)
            assertFalse(s, v.text.contains(Regex("\\p{Nd}{3}")))
        }
    }

    @Test fun anOtpInTheTitleIsRedactedToo() {
        val v = NotificationFilter.filter(listOf(n("com.sms", "hello", title = "Verification code 123456")), emptyList()).single()
        assertTrue(v.redacted); assertEquals(NotificationFilter.REDACTED_MARKER, v.title)
    }

    @Test fun ordinaryNumbersAreKept() {
        for (s in listOf("Order 12345 shipped", "Meeting at 10:30", "Spinner and shipping", "وصلت طلبيتك رقم 5521")) {
            assertFalse(s, NotificationFilter.filter(listOf(n("com.shop", s)), emptyList()).single().redacted)
        }
    }

    @Test fun outputIsBoundedSortedAndStripped() {
        val many = (1..80).map { n("com.a.b", "m$it", key = "k$it", at = it.toLong()) }
        val out = NotificationFilter.filter(many, emptyList())
        assertEquals(NotificationFilter.MAX_ITEMS, out.size); assertEquals("k80", out.first().key)
        val long = NotificationFilter.filter(listOf(n("com.a.b", "x".repeat(5000) + "\n\u0000")), emptyList()).single()
        assertTrue(long.text.length <= NotificationFilter.MAX_FIELD); assertFalse(long.text.any { it.isISOControl() })
    }

    @Test fun repliesAreRefusedForSensitiveAppsAndBadText() {
        assertNull(NotificationFilter.replyRefusal("com.chat.app", true, "ok", emptyList()))
        assertEquals("sensitive_app", NotificationFilter.replyRefusal("com.x8bit.bitwarden", true, "ok", emptyList()))
        assertEquals("self_app", NotificationFilter.replyRefusal(ReadPolicy.SELF_PACKAGE, true, "ok", emptyList()))
        assertEquals("sensitive_app", NotificationFilter.replyRefusal("com.custom.s", true, "ok", listOf("com.custom.s")))
        assertEquals("no_reply_action", NotificationFilter.replyRefusal("com.chat.app", false, "ok", emptyList()))
        assertEquals("invalid_value", NotificationFilter.replyRefusal("com.chat.app", true, "", emptyList()))
        assertEquals("invalid_value", NotificationFilter.replyRefusal("com.chat.app", true, null, emptyList()))
        assertEquals("invalid_value", NotificationFilter.replyRefusal("com.chat.app", true, "x".repeat(501), emptyList()))
        assertEquals("invalid_value", NotificationFilter.replyRefusal("com.chat.app", true, "a\u0000b", emptyList()))
    }

    @Test fun replyToolsAlwaysNeedApprovalAndClickDoesNotAskAtEveryLevel() {
        // floor-only levels: SAFE_AUTO and BALANCED do not ask for an ordinary click...
        assertFalse(ControlTools.needsApproval("phone_click", ApprovalStrictness.SAFE_AUTO, false))
        assertFalse(ControlTools.needsApproval("phone_click", ApprovalStrictness.BALANCED, false))
        // ...but STRICT asks for it.
        assertTrue(ControlTools.needsApproval("phone_click", ApprovalStrictness.STRICT, false))
        // ...and risk asks at every level.
        for (level in ApprovalStrictness.entries) {
            assertTrue("risk click at $level", ControlTools.needsApproval("phone_click", level, true))
        }
        // Floor tools ask at every level.
        for (level in ApprovalStrictness.entries) {
            assertTrue(ControlTools.needsApproval("phone_reply_notification", level, false))
            assertTrue(ControlTools.needsApproval("phone_open_url", level, false))
        }
        // Unknown tool names fail closed at every level.
        assertTrue(ControlTools.needsApproval("phone_nope", ApprovalStrictness.SAFE_AUTO, false))
    }

    @Test fun replyAllowlistIsEmptyByDefaultAndSeparateFromRead() {
        // Reading notifications works without a reply allowlist.
        val readOut = NotificationFilter.filter(listOf(n("com.chat.app", "Hello")), emptyList())
        assertEquals(1, readOut.size)

        // Empty reply allowlist blocks replying to any app.
        assertEquals(
            "reply_not_allowlisted",
            NotificationFilter.replyRefusal("com.chat.app", true, "ok", emptyList(), replyAllowlist = emptySet())
        )
        // Another app in reply allowlist still blocks com.chat.app.
        assertEquals(
            "reply_not_allowlisted",
            NotificationFilter.replyRefusal("com.chat.app", true, "ok", emptyList(), replyAllowlist = setOf("com.other.chat"))
        )
        // Explicit allowlisted app passes.
        assertNull(
            NotificationFilter.replyRefusal("com.chat.app", true, "ok", emptyList(), replyAllowlist = setOf("com.chat.app"))
        )
    }

    @Test
    fun notificationReadAndReplyAreRefusedWhenScreenLocked() {
        assertEquals(
            "screen_locked",
            AndroidBridgeBackend.notificationReadRefusal(paused = false, screenLocked = true, bridgeAvailable = true)
        )
        assertNull(
            AndroidBridgeBackend.notificationReadRefusal(paused = false, screenLocked = false, bridgeAvailable = true)
        )

        var replySent = false
        val replyRes = AndroidBridgeBackend.executeNotificationReply(
            isPaused = { false },
            isScreenLocked = { true },
            controlEnabled = { false },
            stopEpochTracker = null,
            validate = { null },
            sendReply = { replySent = true; null }
        )
        assertTrue(replyRes.isError)
        assertFalse(replySent)
        assertEquals("screen_locked", org.json.JSONObject(replyRes.text).getString("reason"))
    }
}