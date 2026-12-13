package com.amnabd.nabdphone

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Locale

/** Pairing code: one source of truth, ASCII generation, script-independent verification. */
class PairingCodesTest {
    /** Reversible fake for the Keystore box; open() fails for anything it did not seal. */
    private class FakeBox : SecretBox {
        var failSeal = false
        override fun seal(plain: String): String {
            if (failSeal) throw IllegalStateException("keystore unavailable")
            return "sealed:" + plain.reversed()
        }
        override fun open(sealed: String): String? =
            if (sealed.startsWith("sealed:")) sealed.removePrefix("sealed:").reversed() else null
    }

    private class MemStore(var value: String? = null) : ValueStore {
        var writes = 0
        override fun read(): String? = value
        override fun write(value: String): Boolean { this.value = value; writes++; return true }
        override fun clear(): Boolean { value = null; return true }
    }

    private val savedLocale: Locale = Locale.getDefault()

    @Before fun before() = Unit
    @After fun restoreLocale() = Locale.setDefault(savedLocale)

    private fun codes(store: ValueStore = MemStore(), vararg numbers: Int, box: SecretBox = FakeBox()): PairingCodes {
        val queue = ArrayDeque(numbers.toList())
        return PairingCodes(box, store) { queue.removeFirstOrNull() ?: 0 }
    }

    // ---- regression: rotate -> new passes, old fails ----

    @Test fun rotatedCodePassesAndTheOldOneFails() {
        val c = codes(MemStore(), 111111, 222222)
        val first = c.rotate()!!
        assertEquals("111111", first)
        assertEquals(PairingCodes.Match.MATCH, c.matches(first))

        val second = c.rotate()!!
        assertEquals("222222", second)
        assertEquals(PairingCodes.Match.MATCH, c.matches(second))
        assertEquals(PairingCodes.Match.MISMATCH, c.matches(first))
        assertEquals(second, c.current())
    }

    @Test fun uiAndVerifierShareOneSourceWithNoStaleCopy() {
        val store = MemStore()
        val box = FakeBox()
        val ui = PairingCodes(box, store) { 123456 }       // what the activity holds
        val service = PairingCodes(box, store) { 0 }        // what the bridge service's backend holds
        val shown = ui.rotate()!!
        assertEquals(PairingCodes.Match.MATCH, service.matches(shown))
        // Rotate from the UI side again: the service must see it immediately, with no refresh step.
        val newer = PairingCodes(box, store) { 654321 }
        val rotated = newer.rotate()!!
        assertEquals(PairingCodes.Match.MATCH, service.matches(rotated))
        assertEquals(PairingCodes.Match.MISMATCH, service.matches(shown))
        assertEquals(rotated, ui.current())
        assertEquals(store.writes, 2)
    }

    @Test fun rotationIsASingleStoreWrite() {
        val store = MemStore()
        codes(store, 5).rotate()
        assertEquals(1, store.writes)
    }

    @Test fun failedRotationKeepsTheOldCodeAndReportsIt() {
        val box = FakeBox()
        val store = MemStore()
        val c = PairingCodes(box, store) { 111111 }
        c.rotate()
        box.failSeal = true
        assertNull(c.rotate())
        assertEquals("111111", c.current())
    }

    // ---- ASCII generation ----

    @Test fun generatedCodesAreAsciiEvenUnderArabicAndPersianLocales() {
        for (tag in listOf("ar-IQ", "ar-SA", "ar", "fa-IR", "ur-PK")) {
            Locale.setDefault(Locale.forLanguageTag(tag))
            for (n in listOf(0, 7, 227647, 999999)) {
                val code = PairingCodes.format(n)
                assertEquals("$tag $n", 6, code.length)
                assertTrue("$tag $n -> ${code.map { it.code }}", code.all { it in '0'..'9' })
            }
            assertTrue(PairingStore.generateCode().all { it in '0'..'9' })
        }
    }

    @Test fun leadingZerosArePreserved() {
        assertEquals("000042", PairingCodes.format(42))
        assertEquals("000000", PairingCodes.format(0))
    }

    // ---- normalization ----

    @Test fun arabicIndicDigitsMatchAsciiCode() {
        val c = codes(MemStore(), 227647)
        c.rotate()
        assertEquals(PairingCodes.Match.MATCH, c.matches("٢٢٧٦٤٧")) // the exact value from the bug report
        assertEquals(PairingCodes.Match.MATCH, c.matches("227647"))
    }

    @Test fun easternArabicAndFullWidthDigitsMatch() {
        val c = codes(MemStore(), 227647)
        c.rotate()
        assertEquals(PairingCodes.Match.MATCH, c.matches("۲۲۷۶۴۷"))
        assertEquals(PairingCodes.Match.MATCH, c.matches("２２７６４７"))
        assertEquals(PairingCodes.Match.MATCH, c.matches("٢٢٧۶۴٧")) // mixed scripts
    }

    @Test fun whitespaceAndDirectionMarksFromPastingAreIgnored() {
        val c = codes(MemStore(), 227647)
        c.rotate()
        for (s in listOf(
            " 227647 ", "227647\n", "\t227647", "227 647", "\u200F227647", "227647\u200F", "\u202A227647\u202C",
            "\u2066227647\u2069", "\u061C227647", "\u00A0227647\u00A0", "\uFEFF227647", "٢٢٧ ٦٤٧\u200E"
        )) {
            assertEquals("'${s.map { it.code }}'", PairingCodes.Match.MATCH, c.matches(s))
        }
    }

    @Test fun legacyCodeStoredWithArabicDigitsStillWorksInBothScripts() {
        // Codes created before the fix on an Arabic phone were stored as Arabic-Indic text.
        val store = MemStore("sealed:" + "٢٢٧٦٤٧".reversed())
        val c = PairingCodes(FakeBox(), store)
        assertEquals("227647", c.current()) // shown as ASCII from now on
        assertEquals(PairingCodes.Match.MATCH, c.matches("٢٢٧٦٤٧"))
        assertEquals(PairingCodes.Match.MATCH, c.matches("227647"))
    }

    @Test fun wrongCodesStillFail() {
        val c = codes(MemStore(), 227647)
        c.rotate()
        for (s in listOf("", "000000", "227648", "22764", "2276470", "٢٢٧٦٤٨", "22764a", "227-647", "x".repeat(100), "227647".repeat(20))) {
            assertEquals(s.take(12), PairingCodes.Match.MISMATCH, c.matches(s))
        }
    }

    @Test fun normalizeLeavesNonDigitsAloneAndCapsLength() {
        assertEquals("12ab", PairingDigits.normalize("١٢ab"))
        val long = "1".repeat(500)
        assertEquals(long, PairingDigits.normalize(long)) // not processed, stays unequal to any 6-digit code
    }

    // ---- unavailable ----

    @Test fun noCodeOrUnreadableCodeIsUnavailableNotMismatch() {
        val empty = codes()
        assertNull(empty.current())
        assertEquals(PairingCodes.Match.UNAVAILABLE, empty.matches("123456"))

        val garbage = PairingCodes(FakeBox(), MemStore("not-sealed-by-this-box"))
        assertNull(garbage.current())
        assertEquals(PairingCodes.Match.UNAVAILABLE, garbage.matches("123456"))

        val wrongShape = PairingCodes(FakeBox(), MemStore("sealed:abc"))
        assertNull(wrongShape.current())
    }

    @Test fun invalidateRemovesTheCode() {
        val c = codes(MemStore(), 123456)
        c.rotate()
        c.invalidate()
        assertNull(c.current())
        assertEquals(PairingCodes.Match.UNAVAILABLE, c.matches("123456"))
    }
}
