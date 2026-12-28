package com.amnabd.nabdphone

import org.junit.Assert.assertTrue
import org.junit.Test

class HttpParserHardeningTest {

    private fun parse(raw: String): HttpRequest =
        HttpParser.readRequest(raw.byteInputStream())!!

    @Test fun overlongHeaderLineIsRefused() {
        val long = "a".repeat(20_000)

        assertTrue(parse("GET / HTTP/1.1\r\nX-Long: $long\r\n\r\n").bodyTooLarge)
    }

    @Test fun truncatedBodyIsMalformed() {
        assertTrue(parse("POST /mcp HTTP/1.1\r\nContent-Length: 10\r\n\r\nabc").malformed)
    }
}
