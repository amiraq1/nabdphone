package com.amnabd.nabdphone

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** NP-L7: hidden nodes are skipped and OTP/PIN/CVV fields are redacted, on plain JVM objects. */
class SensitiveTextRedactorTest {
    private class Src(
        override val className: String? = "android.widget.TextView",
        override val viewId: String? = null,
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val hint: String? = null,
        override val labelText: String? = null,
        override val visibleToUser: Boolean = true,
        override val password: Boolean = false,
        val kids: List<Src> = emptyList()
    ) : NodeSource {
        override val bounds = "0,0,1,1"
        override val clickable = false
        override val editable = false
        override val focused = false
        override val childCount get() = kids.size
        override fun child(index: Int): NodeSource? = kids[index]
    }

    private fun json(root: Src): String = ScreenTreeSerializer.toJson(ScreenTreeBuilder.build(root))

    @Test fun otpPinCvvByViewIdAreRedacted() {
        val ids = listOf("com.bank:id/otp_input", "com.bank:id/pinEntry", "com.bank:id/etCvv", "id/passcode", "id/verification_code",
            "id/CVC", "id/mpin", "id/security_code")
        for (id in ids) {
            val out = json(Src(kids = listOf(Src(viewId = id, text = "SECRET-123456", contentDescription = "SECRET-DESC"))))
            assertFalse(id, out.contains("SECRET-123456"))
            assertFalse(id, out.contains("SECRET-DESC"))
            assertTrue(id, out.contains("\"redacted\":true"))
        }
    }

    @Test fun arabicLabelsAndDescriptionsAreRedacted() {
        val hints = listOf("رمز التحقق", "الرقم السري", "كلمة المرور", "أدخل كلمة المرور الحالية", "الرَّقم السِّري", "كود التحقق")
        for (h in hints) {
            val byDesc = json(Src(kids = listOf(Src(contentDescription = h, text = "SECRET-987654"))))
            assertFalse(h, byDesc.contains("SECRET-987654"))
            val byHint = json(Src(kids = listOf(Src(hint = h, text = "SECRET-987654"))))
            assertFalse(h, byHint.contains("SECRET-987654"))
            val byLabel = json(Src(kids = listOf(Src(labelText = h, text = "SECRET-987654"))))
            assertFalse(h, byLabel.contains("SECRET-987654"))
        }
    }

    @Test fun theValueNextToAnOtpLabelIsRedactedButTheLabelIsKept() {
        val out = json(Src(kids = listOf(Src(text = "رمز التحقق"), Src(text = "482913"), Src(text = "Welcome"))))
        assertFalse(out.contains("482913"))
        assertTrue(out.contains("رمز التحقق"))
        val english = json(Src(kids = listOf(Src(text = "Enter your PIN"), Src(text = "7731"))))
        assertFalse(english.contains("7731"))
        assertTrue(english.contains("Enter your PIN"))
    }

    @Test fun descendantsOfASensitiveContainerAreRedacted() {
        val boxes = (1..6).map { Src(viewId = "digit_$it", text = "SECRET$it") }
        val out = json(Src(kids = listOf(Src(viewId = "id/otp_container", kids = boxes))))
        for (i in 1..6) assertFalse(out.contains("SECRET$i"))
    }

    @Test fun ordinaryNodesAreKept() {
        val out = json(Src(kids = listOf(
            Src(viewId = "id/spinner", text = "Spinner text"),
            Src(viewId = "id/shipping_address", text = "12 Main St"),
            Src(viewId = "id/mapping", contentDescription = "Mapping desc"),
            Src(text = "مرحبا بك"),
            Src(text = "Hello")
        )))
        for (s in listOf("Spinner text", "12 Main St", "Mapping desc", "مرحبا بك", "Hello")) assertTrue(s, out.contains(s))
        assertFalse(out.contains("\"redacted\""))
    }

    @Test fun passwordRedactionIsUnchanged() {
        val out = json(Src(kids = listOf(Src(text = "hunter2", contentDescription = "pw desc", password = true))))
        assertFalse(out.contains("hunter2"))
        assertFalse(out.contains("pw desc"))
        assertTrue(out.contains("\"password\":true"))
    }

    @Test fun outputIsValidJsonAndNeverContainsTheValue() {
        val out = json(Src(kids = listOf(Src(viewId = "otp", text = "a\"b\\c\n123456"))))
        JSONObject(out)
        assertFalse(out.contains("123456"))
    }

    @Test fun invisibleLeavesAreDroppedButContainersWithVisibleChildrenStay() {
        val tree = Src(kids = listOf(
            Src(text = "hidden leaf", visibleToUser = false),
            Src(text = "visible leaf"),
            Src(text = "hidden container text", visibleToUser = false, kids = listOf(Src(text = "visible inside hidden"))),
            Src(text = "hidden container", visibleToUser = false, kids = listOf(Src(text = "hidden inside hidden", visibleToUser = false)))
        ))
        val out = json(tree)
        assertFalse(out.contains("hidden leaf"))
        assertFalse(out.contains("hidden inside hidden"))
        assertFalse("text of a hidden container is not user visible", out.contains("hidden container text"))
        assertFalse(out.contains("\"hidden container\""))
        assertTrue(out.contains("visible leaf"))
        assertTrue(out.contains("visible inside hidden"))
    }

    @Test fun anInvisibleRootWithNoVisibleDescendantsYieldsNoTree() {
        assertNull(ScreenTreeBuilder.build(Src(visibleToUser = false)))
    }

    @Test fun nodeLimitsStillRefuse() {
        var deep = Src()
        repeat(ScreenTreeBuilder.MAX_DEPTH + 5) { deep = Src(kids = listOf(deep)) }
        assertThrows(IllegalStateException::class.java) { ScreenTreeBuilder.build(deep) }
    }

    @Test fun hostileOversizedHintIsHandled() {
        assertFalse(SensitiveTextRedactor.isSensitiveHint("x".repeat(5_000_000)))
        assertFalse(SensitiveTextRedactor.isSensitiveHint(null))
        assertFalse(SensitiveTextRedactor.isSensitiveHint(""))
    }
}