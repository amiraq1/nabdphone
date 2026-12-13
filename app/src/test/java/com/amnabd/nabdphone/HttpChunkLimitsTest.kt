package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/** F-01: chunked bodies are bounded before any chunk data is read or allocated. */
class HttpChunkLimitsTest {

    private fun parse(raw: String): HttpRequest =
        HttpParser.readRequest(ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1)))!!

    private fun chunked(body: String) = "POST /mcp HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n$body"

    /** Serves [prefix] then endless 'a' bytes, counting how much the parser consumed. */
    private class Endless(prefix: String) : InputStream() {
        private val head = prefix.toByteArray(Charsets.ISO_8859_1)
        var consumed = 0L
            private set
        override fun read(): Int {
            val i = consumed++.toInt()
            return if (i < head.size) head[i].toInt() and 0xff else 'a'.code
        }
    }

    @Test fun hugeAdvertisedChunkIsRejectedWithoutReadingItsData() {
        val stream = Endless("POST /mcp HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\n")
        val req = HttpParser.readRequest(stream)!!
        assertTrue(req.bodyTooLarge)
        assertEquals(0, req.body.size)
        // Only the request head and the size line were consumed, none of the 2 GB of chunk data.
        assertTrue("consumed ${stream.consumed}", stream.consumed < 200)
    }

    @Test fun chunkJustOverTheLimitIsRejectedImmediately() {
        val size = Integer.toHexString(HttpCore.MAX_BODY_BYTES + 1)
        assertTrue(parse(chunked("$size\r\n")).bodyTooLarge)
    }

    @Test fun cumulativeChunksOverTheLimitAreRejected() {
        val half = Integer.toHexString(600 * 1024)
        val data = "a".repeat(600 * 1024)
        val req = parse(chunked("$half\r\n$data\r\n$half\r\n$data\r\n0\r\n\r\n"))
        assertTrue(req.bodyTooLarge)
        assertEquals(0, req.body.size)
    }

    @Test fun bodyExactlyAtTheLimitIsAccepted() {
        val size = Integer.toHexString(HttpCore.MAX_BODY_BYTES)
        val req = parse(chunked("$size\r\n${"a".repeat(HttpCore.MAX_BODY_BYTES)}\r\n0\r\n\r\n"))
        assertFalse(req.bodyTooLarge)
        assertFalse(req.malformed)
        assertEquals(HttpCore.MAX_BODY_BYTES, req.body.size)
    }

    @Test fun negativeAndNonHexSizesAreMalformed() {
        for (size in listOf("-5", "zz", "", "0x10", "+5", "1 2")) {
            val req = parse(chunked("$size\r\nabcde\r\n0\r\n\r\n"))
            assertTrue("size '$size'", req.malformed)
            assertFalse(req.bodyTooLarge)
        }
    }

    @Test fun overlongSizeLineIsMalformed() {
        val req = parse(chunked("1" + "0".repeat(100) + "\r\n"))
        assertTrue(req.malformed)
        val ext = parse(chunked("5;" + "x".repeat(200) + "\r\nhello\r\n0\r\n\r\n"))
        assertTrue(ext.malformed)
    }

    @Test fun nineHexDigitsCannotOverflowIntoANegativeSize() {
        assertTrue(parse(chunked("ffffffff\r\n")).bodyTooLarge)
        assertTrue(parse(chunked("100000000\r\n")).malformed)
    }

    @Test fun truncatedOrBadlyTerminatedChunksAreMalformed() {
        assertTrue(parse(chunked("10\r\nshort\r\n")).malformed) // chunk shorter than announced
        assertTrue(parse(chunked("5\r\nhelloXX0\r\n\r\n")).malformed) // no CRLF after data
        assertTrue(parse(chunked("5\r\nhello\r\n")).malformed) // never terminated
    }

    @Test fun tooManyTinyChunksAreRejected() {
        val sb = StringBuilder()
        repeat(5000) { sb.append("1\r\na\r\n") }
        sb.append("0\r\n\r\n")
        assertTrue(parse(chunked(sb.toString())).bodyTooLarge)
    }

    @Test fun wellFormedChunkedStillParsesWithExtensionsAndTrailers() {
        val req = parse(chunked("5;ext=1\r\nhello\r\n6\r\n world\r\n0\r\nX-Trailer: 1\r\n\r\n"))
        assertEquals("hello world", req.bodyText())
        assertFalse(req.bodyTooLarge)
        assertFalse(req.malformed)
    }

    @Test fun badContentLengthIsMalformedOrTooLarge() {
        assertTrue(parse("POST /mcp HTTP/1.1\r\nContent-Length: abc\r\n\r\n").malformed)
        assertTrue(parse("POST /mcp HTTP/1.1\r\nContent-Length: -5\r\n\r\n").malformed)
        assertTrue(parse("POST /mcp HTTP/1.1\r\nContent-Length: 99999999999\r\n\r\n").bodyTooLarge)
    }
}
