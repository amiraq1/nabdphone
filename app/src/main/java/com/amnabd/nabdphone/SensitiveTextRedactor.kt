package com.amnabd.nabdphone

import java.util.Locale

/**
 * Heuristic redaction of one-time codes, PINs and similar fields, in addition to (never instead of)
 * the strict `isPassword` redaction. A node is treated as sensitive when its view id, content
 * description, hint, label or the text of the sibling right before it points at a secret.
 * The node's own text is not checked: it is the value being protected, and checking it would
 * also hide ordinary labels such as "Enter your PIN".
 * Heuristics can miss fields, so this reduces exposure and does not guarantee it.
 */
object SensitiveTextRedactor {
    /** Whole-token matches (so "spinner", "shipping" or "mapping" do not match "pin"). */
    private val LATIN_TOKENS = setOf(
        "otp", "totp", "pin", "mpin", "pincode", "cvv", "cvc", "cvv2", "passcode", "passwd", "password",
        "verification", "2fa", "mfa", "securitycode"
    )

    /** Arabic phrases, matched as substrings after normalization. */
    private val ARABIC_PHRASES = listOf(
        "رمز التحقق", "كود التحقق", "رمز التأكيد", "كود التأكيد", "رمز الأمان", "الرقم السري",
        "الرمز السري", "كلمة المرور", "كلمة السر", "رمز المرور", "الرقم السرى", "رمز التفعيل"
    ).map { normalizeArabic(it) }

    fun isSensitiveContext(vararg hints: String?): Boolean = hints.any { isSensitiveHint(it) }

    fun isSensitiveHint(hint: String?): Boolean {
        if (hint.isNullOrBlank()) return false
        // Hints are short labels or ids; cap the work done on a hostile oversized string.
        val s = if (hint.length > 512) hint.substring(0, 512) else hint
        val tokens = tokenize(s)
        if (tokens.any { it in LATIN_TOKENS }) return true
        // "security code" / "verification code" written as two words.
        for (i in 0 until tokens.size - 1) {
            if (tokens[i] == "security" && tokens[i + 1] == "code") return true
        }
        val arabic = normalizeArabic(s)
        return ARABIC_PHRASES.any { arabic.contains(it) }
    }

    private val DIGIT_RUN = Regex("\\p{Nd}{4,8}")

    /**
     * For free text such as a notification body: true when it mentions a secret-type word (OTP, PIN, verification
     * code, رمز التحقق ...) or pairs the word "code"/"رمز"/"كود" with a 4 to 8 digit number. The whole text is then withheld.
     */
    fun looksLikeSecretMessage(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val s = if (text.length > 2000) text.substring(0, 2000) else text
        if (isSensitiveHint(s)) return true
        if (!DIGIT_RUN.containsMatchIn(s)) return false
        if (tokenize(s).any { it == "code" || it == "codes" }) return true
        val arabic = normalizeArabic(s)
        return arabic.contains("رمز") || arabic.contains("كود")
    }

    /** Splits ids and phrases into lowercase tokens: `com.bank:id/pin_input`, `etCvv`, `OTP code`. */
    private fun tokenize(s: String): List<String> {
        val spaced = StringBuilder(s.length + 8)
        for (i in s.indices) {
            val c = s[i]
            if (i > 0 && c.isUpperCase() && s[i - 1].isLowerCase()) spaced.append(' ')
            spaced.append(if (c.isLetterOrDigit()) c else ' ')
        }
        return spaced.toString().lowercase(Locale.ROOT).split(' ').filter { it.isNotEmpty() }
    }

    private fun normalizeArabic(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            when {
                c in '\u064B'..'\u0652' || c == '\u0640' -> {} // diacritics, tatweel
                c == 'أ' || c == 'إ' || c == 'آ' -> sb.append('ا')
                c == 'ى' -> sb.append('ي')
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }
}