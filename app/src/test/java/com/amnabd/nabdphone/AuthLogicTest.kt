package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class TokenExpiryTest {
    @Test fun accessTtlIsTenMinutes() { assertEquals(10 * 60 * 1000L, TokenExpiry.ACCESS_TTL_MS) }
    @Test fun notExpiredBeforeTtl() { assertFalse(TokenExpiry.isExpired(0L, TokenExpiry.ACCESS_TTL_MS - 1)) }
    @Test fun expiredAtTtl() { assertTrue(TokenExpiry.isExpired(0L, TokenExpiry.ACCESS_TTL_MS)) }
}

class JsonRpcTest {
    @Test fun parseOk() {
        val r = JsonRpc.parse("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        assertNotNull(r); assertEquals("tools/list", r!!.method); assertEquals(1, r.id)
    }
    @Test fun parseBadJsonReturnsNull() { assertNull(JsonRpc.parse("{not json")) }
    @Test fun missingMethodReturnsNull() { assertNull(JsonRpc.parse("""{"jsonrpc":"2.0","id":1}""")) }
    @Test fun wrongVersionReturnsNull() { assertNull(JsonRpc.parse("""{"jsonrpc":"1.0","method":"x"}""")) }
    @Test fun errorShape() {
        val e = JsonRpc.error(1, JsonRpc.INVALID_REQUEST, "bad")
        assertEquals(-32600, e.getJSONObject("error").getInt("code"))
    }
    @Test fun errorWithNullIdSerializesIdNull() {
        val e = JsonRpc.error(null, JsonRpc.PARSE_ERROR, "bad")
        assertTrue(e.isNull("id"))
        assertEquals(-32700, e.getJSONObject("error").getInt("code"))
    }
}
