package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class ElementRiskTest {

    private fun cat(vararg signals: String?): ElementRisk.Category? =
        ElementRisk.classify(*signals)?.category

    // ---- Arabic variants ----
    @Test fun arabicDiacriticsHamzaTamarbuta() {
        assertEquals(ElementRisk.Category.SEND, cat("أِرْسَل"))
        assertEquals(ElementRisk.Category.SEND, cat("أرسل"))
        assertEquals(ElementRisk.Category.SEND, cat("ارسل"))
        assertEquals(ElementRisk.Category.SEND, cat("أرسِل"))
        assertEquals(ElementRisk.Category.DELETE, cat("أَحْذِف"))
        assertEquals(ElementRisk.Category.DELETE, cat("احذف"))
        assertEquals(ElementRisk.Category.PAY, cat("ادْفَع"))
        assertEquals(ElementRisk.Category.PAY, cat("ادفع"))
        assertEquals(ElementRisk.Category.BUY, cat("اشْتَرِي"))
        assertEquals(ElementRisk.Category.BUY, cat("اشتري"))
        assertEquals(ElementRisk.Category.CONFIRM, cat("أكِّد"))
        assertEquals(ElementRisk.Category.CONFIRM, cat("اكد"))
        assertEquals(ElementRisk.Category.PUBLISH, cat("انْشُر"))
        assertEquals(ElementRisk.Category.TRANSFER, cat("حُوِّل"))
    }

    // ---- English ----
    @Test fun englishVerbs() {
        assertEquals(ElementRisk.Category.SEND, cat("Send"))
        assertEquals(ElementRisk.Category.SEND, cat("SEND"))
        assertEquals(ElementRisk.Category.SEND, cat("Send now"))
        assertEquals(ElementRisk.Category.DELETE, cat("Delete"))
        assertEquals(ElementRisk.Category.PAY, cat("Pay"))
        assertEquals(ElementRisk.Category.BUY, cat("Buy"))
        assertEquals(ElementRisk.Category.BUY, cat("Checkout"))
        assertEquals(ElementRisk.Category.CONFIRM, cat("Confirm"))
        assertEquals(ElementRisk.Category.PUBLISH, cat("Publish"))
        assertEquals(ElementRisk.Category.TRANSFER, cat("Transfer"))
    }

    // ---- resource-id tokenization ----
    @Test fun resourceIdTokenization() {
        assertEquals(ElementRisk.Category.SEND, cat("btn_send"))
        assertEquals(ElementRisk.Category.SEND, cat("sendButton"))
        assertEquals(ElementRisk.Category.DELETE_ACCOUNT, cat("delete_account_btn"))
        assertEquals(ElementRisk.Category.DELETE, cat("delete_item"))
        assertEquals(ElementRisk.Category.PAY, cat("pay_now_button"))
        assertEquals(ElementRisk.Category.BUY, cat("purchase_order"))
    }

    @Test fun deleteAccountPhraseBeatsDelete() {
        assertEquals(ElementRisk.Category.DELETE_ACCOUNT, cat("Delete account"))
        assertEquals(ElementRisk.Category.DELETE_ACCOUNT, cat("حذف الحساب"))
        assertEquals(ElementRisk.Category.DELETE_ACCOUNT, cat("delete my account"))
        // A single "Delete" is still just DELETE.
        assertEquals(ElementRisk.Category.DELETE, cat("Delete"))
    }

    // ---- false positives ----
    @Test fun falsePositivesAreOrdinary() {
        assertNull(cat("sender"))
        assertNull(cat("Sendmail"))
        assertNull(cat("sent")) // status, not a button
        assertNull(cat("تم الإرسال")) // status: "message sent"
        assertNull(cat("تم الحذف"))
        assertNull(cat("تم الدفع"))
        assertNull(cat("سجل الدفع")) // payment history
        assertNull(cat("payment history"))
        assertNull(cat("deleted"))
        assertNull(cat("Payment history for October"))
    }

    @Test fun blankOrNoTextIsOrdinary() {
        assertNull(cat())
        assertNull(cat(""))
        assertNull(cat("   "))
        assertNull(cat(null, null, null))
        assertNull(ElementRisk.classifyLabels(ElementRisk.Labels()))
    }

    // ---- chat vs search ----
    private fun chat(id: String? = "com.example.app:id/chat_input") = ElementRisk.Labels(text = "Message", resourceId = id)
    private fun search(id: String? = "com.example.app:id/search_input") = ElementRisk.Labels(text = "Search", resourceId = id)

    @Test fun chatVsSearchFieldWithNewline() {
        assertNotNull(ElementRisk.classifyTypeSubmit(chat(), "hello\nworld"))
        assertNull(ElementRisk.classifyTypeSubmit(search(), "hello\nworld"))
        assertNull(ElementRisk.classifyTypeSubmit(chat(), "hello"))
        assertNull(ElementRisk.classifyTypeSubmit(search(), "hello"))
    }

    @Test fun chatLikeIsDetectedByIdAndLabel() {
        assertTrue(ElementRisk.isChatLikeField(ElementRisk.Labels(resourceId = "com.example.app:id/message_input")))
        assertTrue(ElementRisk.isChatLikeField(ElementRisk.Labels(resourceId = "com.example.app:id/chat_input")))
        assertTrue(ElementRisk.isChatLikeField(ElementRisk.Labels(text = "Reply")))
        assertFalse(ElementRisk.isChatLikeField(ElementRisk.Labels(resourceId = "com.example.app:id/search_input")))
        assertFalse(ElementRisk.isChatLikeField(ElementRisk.Labels(text = "Search")))
        assertFalse(ElementRisk.isChatLikeField(ElementRisk.Labels()))
    }

    @Test fun commandElementClassification() {
        val el = com.amnabd.nabdphone.commands.MapElement("send_btn", null, "button", listOf("Send"), null)
        assertEquals(ElementRisk.Category.SEND, ElementRisk.classifyCommandElement(el)?.category)
        val del = com.amnabd.nabdphone.commands.MapElement("delete_account", "com.example.app:id/delete_account", "button", emptyList(), null)
        assertEquals(ElementRisk.Category.DELETE_ACCOUNT, ElementRisk.classifyCommandElement(del)?.category)
    }

    @Test fun nodeClassifiesDescendantsAndAncestors() {
        val snap = snapshot(
            "com.example.app",
            uiNode(0),
            uiNode(1, clickable = true, rid = "com.example.app:id/row"),
            uiNode(2, parent = 1, text = "Delete account", clickable = false),
            uiNode(3, parent = 1, text = "Status: ok", clickable = false)
        )
        val row = snap.byRef(1)!!
        assertEquals(ElementRisk.Category.DELETE_ACCOUNT, ElementRisk.classifyNode(snap, row)?.category)
        // A plain row with no risky text is ordinary even if siblings are risky.
        val plain = snapshot(
            "com.example.app",
            uiNode(0),
            uiNode(1, clickable = true, rid = "com.example.app:id/row"),
            uiNode(2, parent = 1, text = "Status: ok")
        )
        assertNull(ElementRisk.classifyNode(plain, plain.byRef(1)!!))
    }

    @Test fun sensitiveNodesAreNotRead() {
        val snap = snapshot(
            "com.example.app",
            uiNode(0),
            uiNode(1, clickable = true, rid = "com.example.app:id/row"),
            uiNode(2, parent = 1, text = null, sensitive = true, clickable = false)
        )
        assertNull(ElementRisk.classifyNode(snap, snap.byRef(1)!!))
    }

    @Test fun riskTokenAnywhereInLabel() {
        assertEquals(ElementRisk.Category.DELETE, cat("Delete this photo"))
        assertEquals(ElementRisk.Category.DELETE, cat("حذف الصورة"))
        assertEquals(ElementRisk.Category.SEND, ElementRisk.classify("تم الإرسال", null, "btn_send")?.category)
    }
    @Test fun arabicChatVsSearch() {
        assertNotNull(ElementRisk.classifyTypeSubmit(ElementRisk.Labels(text = "رسالة"), "a\nb"))
        assertNull(ElementRisk.classifyTypeSubmit(ElementRisk.Labels(text = "بحث"), "a\nb"))
    }
}