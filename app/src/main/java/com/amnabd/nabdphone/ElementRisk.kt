package com.amnabd.nabdphone

import java.util.Locale

/**
 * Static classification of an on-screen element as a possible high-risk confirmation target
 * (send, delete, pay, buy, confirm, publish, transfer, delete account).
 *
 * Pure: no Android imports, no clocks, no I/O, so it is JVM-testable and cannot drift with a device.
 *
 * Design rules:
 * - Whole-token and whole-phrase matching only. A verb inside another word ("sender", "sent" as an
 *   adjective is handled as a status, but "sendmail" is not a send button) is not a risk on its own,
 *   so ordinary UI text stays out of the approval queue.
 * - Explicit status phrases are checked BEFORE token matching: "تم الارسال" (message sent) and
 *   "message sent" are statuses, not buttons, so they stay ordinary.
 * - An element with no text, description or resource id is ordinary. The caller decides what an
 *   unknown target means (the control tools fail closed and force approval instead).
 * - Phrases win over single tokens, so "delete account" is DELETE_ACCOUNT and never DELETE.
 * - Arabic is normalised (diacritics, tatweel, hamza/ta-marbuta forms) before matching, so
 *   "أرسل", "ارسل" and "أِرسل" are the same word.
 *
 * The verb list is deliberately small and documented here. Adding a verb means adding a token in
 * [tokens] with the matching reason; do not add fuzzy/stem matching, that reintroduces false positives.
 */
object ElementRisk {

    /** The reason is what the approval summary and the log use. */
    enum class Category(val labelAr: String) {
        SEND("إرسال"),
        DELETE("حذف"),
        PAY("دفع"),
        BUY("شراء"),
        CONFIRM("تأكيد نهائي"),
        PUBLISH("نشر"),
        TRANSFER("تحويل"),
        DELETE_ACCOUNT("حذف حساب");

        fun ar(): String = labelAr
    }

    /** A risk: the category plus the Arabic phrase that justified it (for the approval card). */
    data class Risk(val category: Category, val reason: String) {
        fun summaryAr(toolAction: String): String = "خطر عالٍ: ${category.ar()} — $reason — $toolAction"
    }

    data class Labels(
        val text: String? = null,
        val description: String? = null,
        val resourceId: String? = null
    ) {
        companion object {
            fun of(n: UiNode): Labels = Labels(n.text, n.description, n.resourceId)
        }
    }

    // ---------------------------------------------------------------- token lexicon

    // VERB FORMS PER RISK. The key is a whole normalised token: imperative or noun form
    // ("send", "sends"), never a past/status form, because a status is a state and not a button.
    // Arabic keys are the imperative ("ارسل") or the noun ("ارسال"); no hamza is written since
    // [normaliseWord] folds hamza/ta-marbuta to bare alef/tah before matching.
    private val tokens: Map<String, Category> = mapOf(
        // SEND: imperative/noun only.
        "send" to Category.SEND,
        "sends" to Category.SEND,
        "ارسال" to Category.SEND,
        "ارسل" to Category.SEND,
        // DELETE.
        "delete" to Category.DELETE,
        "deletes" to Category.DELETE,
        "حذف" to Category.DELETE,
        "احذف" to Category.DELETE,
        // PAY.
        "pay" to Category.PAY,
        "pays" to Category.PAY,
        "دفع" to Category.PAY,
        "ادفع" to Category.PAY,
        // BUY.
        "buy" to Category.BUY,
        "buys" to Category.BUY,
        "purchase" to Category.BUY,
        "checkout" to Category.BUY,
        "شراء" to Category.BUY,
        "اشتري" to Category.BUY,
        // CONFIRM.
        "confirm" to Category.CONFIRM,
        "confirms" to Category.CONFIRM,
        "تاكيد" to Category.CONFIRM,
        "اكد" to Category.CONFIRM,
        // PUBLISH.
        "publish" to Category.PUBLISH,
        "publishes" to Category.PUBLISH,
        "post" to Category.PUBLISH,
        "نشر" to Category.PUBLISH,
        "انشر" to Category.PUBLISH,
        // TRANSFER.
        "transfer" to Category.TRANSFER,
        "transfers" to Category.TRANSFER,
        "تحويل" to Category.TRANSFER,
        "حول" to Category.TRANSFER
    )

    /** Whole-phrase rules (checked before tokens); each maps to the category that wins. */
    private val phrases: List<Pair<List<String>, Category>> = listOf(
        listOf("delete", "account") to Category.DELETE_ACCOUNT,
        listOf("delete", "my", "account") to Category.DELETE_ACCOUNT,
        listOf("حذف", "الحساب") to Category.DELETE_ACCOUNT,
        listOf("حساب", "حذف") to Category.DELETE_ACCOUNT,
        listOf("place", "order") to Category.BUY,
        listOf("place", "your", "order") to Category.BUY,
        listOf("place", "an", "order") to Category.BUY,
        listOf("تاكيد", "الطلب") to Category.BUY,
        listOf("make", "payment") to Category.PAY,
        listOf("make", "a", "payment") to Category.PAY,
        listOf("pay", "now") to Category.PAY,
        listOf("دفع", "الآن") to Category.PAY,
        listOf("confirm", "account") to Category.CONFIRM,
        listOf("verify", "account") to Category.CONFIRM,
        listOf("تاكيد", "الحساب") to Category.CONFIRM
    )

    /**
     * Status phrases: a state, not a button. Checked before tokens and before phrases.
     * "تم الارسال", "message sent", "payment history" and friends stay ordinary.
     */
    private val statusPhrases = listOf(
        "تم الارسال", "تم ارسال", "تم الاعلان", "تم الحذف", "تم حذف", "تم الدفع", "تم شراء",
        "message sent", "message sent successfully", "payment history", "سجل الدفع", "سجل الطلبات",
        "deleted", "sent", "طلبك تم"
    )

    // ---------------------------------------------------------------- public entry points

    /**
     * Classifies free text/labels. Each signal is classified on its own: a status phrase in one
     * signal (a description such as "تم الإرسال") never masks a risk in another (a button like
     * "btn_send" here), and phrases can never form across signal boundaries.
     */
    fun classify(vararg signals: String?): Risk? = signals
        .mapNotNull { classifyText(it ?: "") }
        .firstOrNull()

    /** Classifies an element with its label and resource id. */
    fun classifyLabels(labels: Labels): Risk? = classify(labels.text, labels.description, labels.resourceId)

    /**
     * Classifies the node itself and its descendants only. Ancestors (a screen title, a toolbar) are
     * deliberately not read, so a title like "Delete account" does not make every row high-risk.
     */
    fun classifyNode(snapshot: ScreenSnapshot, node: UiNode): Risk? {
        val direct = classifyLabels(Labels.of(node))
        if (direct != null) return direct
        for (n in snapshot.nodes) {
            if (!n.visible || !n.enabled) continue
            if (n.sensitive || n.password) continue
            if (!isDescendant(snapshot, n.ref, node.ref)) continue
            val r = classifyLabels(Labels.of(n))
            if (r != null) return r
        }
        return null
    }

    /** True when [ref] is a descendant of, or the same node as, [node]. */
    private fun isDescendant(snapshot: ScreenSnapshot, ref: Int, node: Int): Boolean {
        var cur = ref
        var guard = 0
        while (cur >= 0 && guard++ < 512) {
            if (cur == node) return true
            cur = snapshot.nodes.getOrNull(cur)?.parent ?: return false
        }
        return false
    }

    /** Classifies the labels of a command-map element (id, aliases, resource id). */
    fun classifyCommandElement(el: com.amnabd.nabdphone.commands.MapElement): Risk? =
        classify(el.id, *el.aliases.toTypedArray(), el.resourceId)

    /** Classifies a text field value against its labels: only Enter-to-send in a chat-like field is high risk. */
    fun classifyTypeSubmit(labels: Labels, value: String): Risk? {
        if (!value.contains('\n')) return null
        if (!isChatLikeField(labels)) return null
        return Risk(Category.SEND, "إرسال رسالة متعددة الأسطر")
    }

    /**
     * True when the element is a chat/message/comment/reply/compose box, by label or by resource id.
     * True when the element is a chat/message/comment/reply/compose box, by label or by resource id.
     * Tokens from all three are pooled together; "search"/"بحث" alone is not chat-like.
     */
    fun isChatLikeField(labels: Labels): Boolean {
        val chatTokens = setOf(
            "message", "messages", "chat", "comment", "reply", "compose", "conversation", "msg",
            "رساله", "محادثه", "تعليق", "رد", "اكتب"
        )
        val tokens = listOf(labels.text, labels.description, labels.resourceId)
            .flatMap { normalize(it.orEmpty()).split(' ') }
            .filter { it.isNotEmpty() }
            .toSet()
        return tokens.any { it in chatTokens }
    }

    // ---------------------------------------------------------------- normalisation

    /**
     * Splits on camelCase/humps on the ORIGINAL case first ("sendButton" -> "send Button"),
     * normalises the joined string (lowercase, diacritics/tatweel/hamza/ta-marbuta folds, so
     * "أِرْسَل" -> "ارسال") and only then splits on punctuation. Lowercasing first would hide
     * the hump, and punctuation splitting before diacritic stripping would fragment Arabic
     * words with diacritics into single letters.
     */
    fun normalize(s: String): String {
        val split = s.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            .replace(Regex("([A-Za-z])([0-9])"), "$1 $2")
            .replace(Regex("([0-9])([A-Za-z])"), "$1 $2")
        return normaliseWord(split).split(punctuationSeparators)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
    }

    /** Lowercases and strips the Arabic diacritics/tatweel/hamza/ta-marbuta variants, no splitting. */
    fun normaliseWord(s: String): String {
        val out = StringBuilder(s.length)
        for (c in s) {
            when (c) {
                '\u064B', '\u064C', '\u064D', '\u064E', '\u064F', '\u0650', '\u0651', '\u0652', '\u0653',
                '\u0654', '\u0655', '\u0670', '\u0640' -> continue // harakat, tatweel
                'أ', 'إ', 'آ' -> out.append('ا')
                'ة' -> out.append('ه')
                'ى' -> out.append('ي')
                'ؤ' -> out.append('و')
                'ئ' -> out.append('ي')
                else -> out.append(c)
            }
        }
        return out.toString().lowercase(Locale.ROOT)
    }

    private val punctuationSeparators = Regex("[^0-9\\p{L}\\p{N}]+")

    /** Whole normalised phrase present as consecutive words in [s]. Both sides are normalised so
     * split pieces ("send Button") match their lexicon forms.
     */
    private fun phrasePresent(s: String, phrase: String): Boolean {
        val words = s.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val p = phrase.split(Regex("\\s+")).map { normaliseWord(it) }.filter { it.isNotEmpty() }
        if (p.isEmpty()) return false
        for (i in 0..words.lastIndex - p.size + 1) {
            if (words.subList(i, i + p.size) == p) return true
        }
        return false
    }

    // ---------------------------------------------------------------- core

    internal fun classifyText(raw: String): Risk? {
        val s = normalize(raw)
        if (s.isEmpty()) return null
        // 1) Status phrases first: a state, not a button.
        for (p in statusPhrases) if (phrasePresent(s, p)) return null
        // 2) Whole phrases, longest first, before any single token.
        for ((words, cat) in phrases.sortedByDescending { it.first.size }) {
            if (phrasePresent(s, words.joinToString(" "))) return Risk(cat, words.joinToString(" "))
        }
        // 3) Whole tokens anywhere in the label. No lead/trailing restriction.
        val words = s.split(Regex("\\s+")).filter { it.isNotEmpty() }
        for (w in words) {
            val cat = tokens[w] ?: continue
            return Risk(cat, w)
        }
        return null
    }
}