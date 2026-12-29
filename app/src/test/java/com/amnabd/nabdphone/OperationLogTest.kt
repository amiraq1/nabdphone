package com.amnabd.nabdphone

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/** NP-M6: bounded, sanitized operation log. */
class OperationLogTest {
    @Test fun renderPrintsOneLinePerEntryAndToleratesMissingFields() {
        val arr = org.json.JSONArray()
            .put(OperationLogFormat.entry("phone_status", "client-1", "ok", 5L))
            .put(org.json.JSONObject())
        assertEquals("t5 phone_status client-1 ok\nt0   \n", OperationLogFormat.render(arr) { "t$it" })
        assertEquals("", OperationLogFormat.render(org.json.JSONArray()) { "x" })
    }

    private fun bytes(a: JSONArray) = a.toString().toByteArray(Charsets.UTF_8).size

    @Test fun aOneMegabyteToolNameIsStoredWithAtMost64Characters() {
        val log = OperationLogFormat.append(JSONArray(), "x".repeat(1_048_576), "client", "ok", 1L)
        assertEquals(64, log.getJSONObject(0).getString("tool").length)
        assertTrue(bytes(log) < 1_000)
    }

    @Test fun resultAndClientAreCutToo() {
        val log = OperationLogFormat.append(JSONArray(), "t", "c".repeat(5000), "r".repeat(1_000_000), 1L)
        assertEquals(64, log.getJSONObject(0).getString("client").length)
        assertEquals(128, log.getJSONObject(0).getString("result").length)
    }

    @Test fun controlCharactersAreRemoved() {
        val log = OperationLogFormat.append(JSONArray(), "to\nol\u0000\r\t\u2028x", "c\u0007", "re\u001Bsult", 1L)
        val e = log.getJSONObject(0)
        assertEquals("toolx", e.getString("tool"))
        assertEquals("c", e.getString("client"))
        assertEquals("result", e.getString("result"))
    }

    @Test fun cuttingNeverSplitsASurrogatePair() {
        val emoji = "\uD83D\uDE00"
        val s = OperationLogFormat.clean("a".repeat(63) + emoji, 64)
        assertEquals("a".repeat(63), s)
        assertFalse(Character.isHighSurrogate(s.last()))
    }

    @Test fun theLogNeverExceedsTheByteBudgetAndKeepsTheNewestEntries() {
        var log = JSONArray()
        // Multi-byte text makes every entry large, so the byte budget (not the entry cap) is what binds.
        val arabic = "ع".repeat(64)
        for (i in 1..2000) {
            log = OperationLogFormat.append(log, arabic, "c", "ok-$i", i.toLong())
            assertTrue(bytes(log) <= OperationLogFormat.MAX_BYTES)
        }
        assertTrue(log.length() <= OperationLogFormat.MAX_ENTRIES)
        assertEquals(2000L, log.getJSONObject(log.length() - 1).getLong("ts"))
        assertTrue("oldest entries rotated out", log.getJSONObject(0).getLong("ts") > 1L)
    }

    @Test fun entryCapStillApplies() {
        var log = JSONArray()
        for (i in 1..(OperationLogFormat.MAX_ENTRIES + 50)) log = OperationLogFormat.append(log, "t", "c", "ok", i.toLong())
        assertEquals(OperationLogFormat.MAX_ENTRIES, log.length())
    }

    @Test fun anOversizedStoredLogIsTrimmedOnTheNextAppend() {
        var big = JSONArray()
        repeat(150) { big.put(org.json.JSONObject().put("tool", "ع".repeat(64)).put("client", "c".repeat(64)).put("result", "r".repeat(128)).put("ts", it.toLong())) }
        assertTrue(bytes(big) > OperationLogFormat.MAX_BYTES)
        big = OperationLogFormat.append(big, "t", "c", "ok", 999L)
        assertTrue(bytes(big) <= OperationLogFormat.MAX_BYTES)
        assertEquals(999L, big.getJSONObject(big.length() - 1).getLong("ts"))
    }

    @Test fun corruptStoredDataParsesToAnEmptyLog() {
        assertEquals(0, OperationLogFormat.parse("{not json").length())
        assertEquals(0, OperationLogFormat.parse(null).length())
    }

    @Test fun theLogLivesInItsOwnPreferencesFile() {
        assertNotEquals(Prefs.NAME, OperationLog.FILE)
    }

    @Test fun ringBufferEnforcesEntryCapAndByteBudgetWithoutReparsing() {
        val ring = OperationLogRing()
        val arabic = "ع".repeat(64)
        for (i in 1..400) {
            ring.append(arabic, "c", "ok-$i", i.toLong())
        }
        val arr = ring.snapshotJson()
        assertTrue(arr.length() <= OperationLogFormat.MAX_ENTRIES)
        assertTrue(bytes(arr) <= OperationLogFormat.MAX_BYTES)
        assertEquals(400L, arr.getJSONObject(arr.length() - 1).getLong("ts"))

        val reloaded = OperationLogRing(ring.serialize())
        assertEquals(arr.length(), reloaded.snapshotJson().length())
    }
}