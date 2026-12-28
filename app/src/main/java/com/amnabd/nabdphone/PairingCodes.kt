package com.amnabd.nabdphone

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/** Encrypts and decrypts the stored code. Android: Keystore AES-GCM. Tests: a plain fake. */
interface SecretBox {
    fun seal(plain: String): String
    fun open(sealed: String): String?
}

/** The single place the (sealed) active code lives. One value, replaced atomically. */
interface ValueStore {
    fun read(): String?
    fun write(value: String): Boolean
    fun clear(): Boolean
}

/**
 * Digits arrive in several scripts: the generator used to follow the phone's locale (Arabic-Indic
 * on Arabic phones), keyboards and browsers may convert, and pasted text can carry invisible
 * direction marks. Everything is reduced to plain ASCII digits before any comparison.
 */
object PairingDigits {
    private const val MAX_INPUT = 64

    fun normalize(input: String): String {
        if (input.length > MAX_INPUT) return input // far too long to be a code; stays unequal
        val out = StringBuilder(input.length)
        for (c in input) {
            when {
                c in '0'..'9' -> out.append(c)
                c in '\u0660'..'\u0669' -> out.append('0' + (c - '\u0660')) // Arabic-Indic
                c in '\u06F0'..'\u06F9' -> out.append('0' + (c - '\u06F0')) // Eastern Arabic / Persian
                c in '\uFF10'..'\uFF19' -> out.append('0' + (c - '\uFF10')) // full-width
                isIgnorable(c) -> Unit
                else -> out.append(c)
            }
        }
        return out.toString()
    }

    private fun isIgnorable(c: Char): Boolean =
        Character.isWhitespace(c) || Character.isSpaceChar(c) ||
            c in '\u200B'..'\u200F' || // zero-width space/joiners, LRM, RLM
            c in '\u202A'..'\u202E' || // embeddings and overrides
            c in '\u2066'..'\u2069' || // isolates
            c == '\u061C' || c == '\uFEFF' || c == '\u00AD'
}

/**
 * The one source of truth for the pairing code. The UI (display, copy, rotate) and the HTTP
 * verifier both go through one instance of this class; it keeps no copy of the code, it reads the
 * store on every call, so a rotation is visible to the next display and the next verification.
 */
class PairingCodes(
    private val box: SecretBox,
    private val store: ValueStore,
    private val nextNumber: () -> Int = { SecureRandom().nextInt(LIMIT) }
) {
    enum class Match { MATCH, MISMATCH, UNAVAILABLE }

    /** New random code, sealed and stored in one write. Returns null if it could not be stored. */
    @Synchronized
    fun rotate(): String? {
        val code = format(nextNumber())
        val sealed = try {
            box.seal(code)
        } catch (e: Exception) {
            return null
        }
        return if (store.write(sealed)) code else null
    }

    /** The active code as plain ASCII digits (legacy non-ASCII codes are shown normalized), or null. */
    @Synchronized
    fun current(): String? {
        val sealed = store.read() ?: return null
        val plain = try {
            box.open(sealed)
        } catch (e: Exception) {
            null
        } ?: return null
        val code = PairingDigits.normalize(plain)
        return code.takeIf { it.length == CODE_LENGTH && it.all { c -> c in '0'..'9' } }
    }

    /** Returns false when the stored code could not be removed; session state still gates its use. */
    @Synchronized
    fun invalidate(): Boolean = store.clear()

    /** Constant-time comparison of normalized forms; UNAVAILABLE when there is no readable code. */
    fun matches(candidate: String): Match {
        val expected = current() ?: return Match.UNAVAILABLE
        val given = PairingDigits.normalize(candidate)
        val same = given.length == expected.length && MessageDigest.isEqual(
            given.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
        return if (same) Match.MATCH else Match.MISMATCH
    }

    companion object {
        const val CODE_LENGTH = 6
        private const val LIMIT = 1_000_000

        /** Locale.ROOT: "%06d" under an Arabic locale produces Arabic-Indic digits. */
        fun format(number: Int): String = String.format(Locale.ROOT, "%06d", number)
    }
}
