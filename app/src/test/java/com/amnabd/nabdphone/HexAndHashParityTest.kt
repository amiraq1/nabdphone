package com.amnabd.nabdphone

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Locale

class HexAndHashParityTest {

    @Test
    fun sha256HexMatchesReferenceFormat() {
        val inputs = listOf(
            ByteArray(0),
            "hello world".toByteArray(Charsets.UTF_8),
            ByteArray(256) { it.toByte() }
        )
        for (bytes in inputs) {
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(expected, AppChannelServer.sha256Hex(bytes))
        }
    }

    @Test
    fun nodeRefHashMatchesReferenceFnv1aFormat() {
        val cases = listOf(
            Triple(null, null, "0,0,0,0"),
            Triple("android.widget.Button", "com.app:id/send", "12,34,560,780"),
            Triple("android.widget.EditText", null, "-10,20,300,400"),
            Triple("a.b.C", "id/arabic_زر", "100,200,300,400")
        )
        for ((cls, vid, bounds) in cases) {
            var h = -0x7ee3623b
            for (c in "${cls.orEmpty()}|${vid.orEmpty()}|$bounds") {
                h = (h xor c.code) * 16777619
            }
            val expected = String.format(Locale.ROOT, "%08x", h).take(6)
            assertEquals(expected, NodeRef.hash(cls, vid, bounds))
        }
    }

    @Test
    fun parseBoundsMatchesSplitTrimParse() {
        val cases = listOf(
            "0,0,1080,2400",
            " 12 , -34 , 560 , 780 ",
            "bad,10, ,20",
            "10,20",
            ""
        )
        for (b in cases) {
            val p = b.split(',')
            val expected = IntArray(4) { p.getOrNull(it)?.trim()?.toIntOrNull() ?: 0 }
            assertArrayEquals(b, expected, SnapshotBuilder.parseBounds(b))
        }
    }

    @Test
    fun screenTreeSerializerProducesValidBitIdenticalJson() {
        val child = ScreenNode(
            className = "android.widget.TextView",
            text = "مرحبا \"world\"\n\t\\u\u0007",
            contentDescription = "desc\r\b\u000C",
            bounds = "10,20,100,200",
            clickable = true,
            editable = false,
            focused = false,
            password = false,
            children = emptyList(),
            redacted = false,
            nodeId = "1-abcdef"
        )
        val root = ScreenNode(
            className = "android.widget.FrameLayout",
            text = "secret",
            contentDescription = "secret-desc",
            bounds = "0,0,1080,2400",
            clickable = false,
            editable = false,
            focused = true,
            password = false,
            children = listOf(child),
            redacted = true,
            nodeId = "0-123456"
        )
        val jsonStr = ScreenTreeSerializer.toJson(root)
        val parsed = org.json.JSONObject(jsonStr)
        assertEquals("android.widget.FrameLayout", parsed.getString("class"))
        assertTrue(parsed.isNull("text"))
        assertTrue(parsed.isNull("contentDescription"))
        assertTrue(parsed.getBoolean("redacted"))
        val childJson = parsed.getJSONArray("children").getJSONObject(0)
        assertEquals("مرحبا \"world\"\n\t\\u\u0007", childJson.getString("text"))
        assertEquals("desc\r\b\u000C", childJson.getString("contentDescription"))
        assertEquals("1-abcdef", childJson.getString("node_id"))
        assertEquals("null", ScreenTreeSerializer.toJson(null))
    }
}
