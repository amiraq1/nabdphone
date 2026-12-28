package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class HttpParserTest {

    private fun parse(raw: String): HttpRequest? =
        HttpParser.readRequest(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)))

    @Test fun parsesRequestLineHeadersAndBody() {
        val req = parse(
            "POST /mcp?x=1 HTTP/1.1\r\nHost: 127.0.0.1:8765\r\nAuthorization: Bearer abc\r\n" +
                "Content-Length: 5\r\n\r\nhello"
        )
        assertNotNull(req)
        req!!
        assertEquals("POST", req.method)
        assertEquals("/mcp", req.path)
        assertEquals("1", req.query["x"])
        assertEquals("Bearer abc", req.header("authorization"))
        assertEquals("hello", req.bodyText())
        assertFalse(req.bodyTooLarge)
    }

    @Test fun parsesChunkedBody() {
        val req = parse(
            "POST /oauth/token HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
        )
        assertNotNull(req)
        assertEquals("hello world", req!!.bodyText())
        assertFalse(req.bodyTooLarge)
    }

    @Test fun oversizedBodyFlaggedNotRead() {
        val req = parse("POST /mcp HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n{}")
        assertNotNull(req)
        assertTrue(req!!.bodyTooLarge)
    }

    @Test fun emptyStreamReturnsNull() {
        assertNull(HttpParser.readRequest(ByteArrayInputStream(ByteArray(0))))
    }

    @Test fun responseSerializesContentLength() {
        val resp = HttpResponse.text(200, "hello")
        val wire = String(resp.toBytes(), Charsets.UTF_8)
        assertTrue(wire.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(wire.contains("Content-Length: 5\r\n"))
        assertTrue(wire.endsWith("\r\n\r\nhello"))
    }

    @Test fun formParsingDecodes() {
        val form = HttpCore.parseForm("a=hello+world&b=%D8%AA%D9%85&flag")
        assertEquals("hello world", form["a"])
        assertEquals("تم", form["b"])
        assertEquals("", form["flag"])
    }

    @Test fun rejectsDuplicateHeadersCaseInsensitively() {
        val cases = listOf(
            "Host: 127.0.0.1:8765\r\nContent-Type: application/json\r\nAuthorization: Bearer a\r\nauthorization: Bearer b",
            "Host: 127.0.0.1:8765\r\nContent-Type: application/json\r\nContent-Length: 5\r\ncontent-length: 10",
            "Host: 127.0.0.1:8765\r\nContent-Type: application/json\r\nCONTENT-TYPE: text/plain",
            "Content-Type: application/json\r\nHost: 127.0.0.1:8765\r\nhost: evil.example",
            "Host: 127.0.0.1:8765\r\nContent-Type: application/json\r\nMCP-Protocol-Version: 2025-06-18\r\nmcp-protocol-version: 2024-11-05",
            "Host: 127.0.0.1:8765\r\nContent-Type: application/json\r\nMcp-Session-Id: s1\r\nmcp-session-id: s2",
            "Host: 127.0.0.1:8765\r\nContent-Type: application/json\r\nX-Benign-Header: one\r\nx-benign-header: two"
        )
        for (headers in cases) {
            val req = parse("POST /mcp HTTP/1.1\r\n$headers\r\n\r\n")
            assertNotNull(headers, req)
            assertTrue("expected malformed for: $headers", req!!.malformed)
            val resp = HttpRouter(FakeOAuthBackend()).handle(req)
            assertEquals(400, resp.status)
        }
    }

    private class FakeOAuthBackend : BridgeBackend, OAuthPort by OAuthStore() {
        override fun checkPairingCode(code: String, clientId: String, nowMs: Long) = PairingCheck.Invalid
        override fun isPairingWindowOpen(nowMs: Long) = false
        override fun isPaused() = false
        override fun callTool(name: String, arguments: org.json.JSONObject?) = ToolOutcome(true, "{}", "x")
        override fun logOperation(tool: String, clientId: String, result: String) {}
    }
}
