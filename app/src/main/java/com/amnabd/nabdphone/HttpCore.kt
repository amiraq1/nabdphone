package com.amnabd.nabdphone

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Minimal HTTP/1.1 request parsing and response serialization over plain streams.
 * Pure JVM (java.* + org.json only) so the socket layer in LocalServer stays thin
 * and the parser/router are unit-testable. Connections are closed per request
 * ("Connection: close"); bodies are capped. No external networking happens here.
 */

class HttpRequest(
    val method: String,
    val target: String,
    val headers: Map<String, String>,
    val body: ByteArray,
    val bodyTooLarge: Boolean = false,
    /** Framing could not be parsed (bad chunk size, bad Content-Length). Router answers 400. */
    val malformed: Boolean = false
) {
    /**
     * Set by the router only when credential validation actually succeeded.
     * Default false: presenting a token, or reaching a public route, is not
     * authentication. Gates diagnostic headers (Server-Timing) on public Funnel.
     */
    var authenticated: Boolean = false
    val path: String get() = target.substringBefore('?')
    val query: Map<String, String> get() = HttpCore.parseParameters(target.substringAfter('?', ""))

    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun bodyText(): String = String(body, Charsets.UTF_8)
}

class HttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    constructor(
        status: Int,
        bodyText: String,
        contentType: String,
        headers: Map<String, String> = emptyMap()
    ) : this(
        status,
        LinkedHashMap<String, String>().apply {
            putAll(headers)
            put("Content-Type", contentType)
        },
        bodyText.toByteArray(Charsets.UTF_8)
    )

    fun toBytes(keepAlive: Boolean = false): ByteArray {
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        for ((name, value) in headers) {
            if (name.equals("Content-Length", ignoreCase = true)) continue
            if (name.equals("Connection", ignoreCase = true)) continue
            head.append(name).append(": ").append(value).append("\r\n")
        }
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append(if (keepAlive) "Connection: keep-alive\r\n\r\n" else "Connection: close\r\n\r\n")
        return head.toString().toByteArray(Charsets.UTF_8) + body
    }

    companion object {
        fun json(status: Int, json: JSONObject, headers: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(status, json.toString(), "application/json", headers)

        fun text(status: Int, text: String, headers: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(status, text, "text/plain; charset=utf-8", headers)

        fun html(status: Int, html: String, headers: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(status, html, "text/html; charset=utf-8", headers)

        fun empty(status: Int, headers: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(status, headers, ByteArray(0))

        fun reason(status: Int): String = when (status) {
            200 -> "OK"
            201 -> "Created"
            202 -> "Accepted"
            302 -> "Found"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Payload Too Large"
            415 -> "Unsupported Media Type"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            else -> ""
        }
    }
}

object HttpCore {
    const val MAX_BODY_BYTES = 1024 * 1024
    const val MAX_HEADER_BYTES = 64 * 1024

    fun decodeParameter(raw: String): String = try {
        URLDecoder.decode(raw, "UTF-8")
    } catch (e: Exception) {
        raw
    }

    fun encodeParameter(value: String): String = try {
        URLEncoder.encode(value, "UTF-8")
    } catch (e: Exception) {
        value
    }

    /** Parses a query string or application/x-www-form-urlencoded body. Last key wins. */
    fun parseParameters(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val idx = part.indexOf('=')
            if (idx < 0) {
                out[decodeParameter(part)] = ""
            } else {
                out[decodeParameter(part.substring(0, idx))] = decodeParameter(part.substring(idx + 1))
            }
        }
        return out
    }

    fun parseForm(body: String): Map<String, String> = parseParameters(body)
}

object HttpParser {
    /** Longest accepted chunk-size line ("<8 hex digits>;ext"), including any chunk extension. */
    private const val MAX_CHUNK_LINE = 64
    private const val MAX_CHUNKS = 4096
    private const val MAX_TRAILER_LINES = 32
    private const val MAX_TRAILER_LINE = 8192

    /**
     * Reads one HTTP request from [input]. Returns null only on clean EOF before any
     * request line. Oversized bodies are not read (the socket layer closes the
     * connection) and are flagged via HttpRequest.bodyTooLarge; unparseable
     * framing is flagged via HttpRequest.malformed.
     */
    fun readRequest(input: InputStream, onExpectContinue: () -> Unit = {}): HttpRequest? = try {
        parseRequest(input, onExpectContinue)
    } catch (e: LineTooLong) {
        HttpRequest("", "", emptyMap(), ByteArray(0), bodyTooLarge = true)
    }

    /** An overlong line must refuse the request: splitting it would turn its tail into a new header. */
    private class LineTooLong : java.io.IOException("line too long")

    private fun parseRequest(input: InputStream, onExpectContinue: () -> Unit): HttpRequest? {
        var requestLine = readLine(input) ?: return null
        if (requestLine.isBlank()) {
            requestLine = readLine(input) ?: return null
        }
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            return HttpRequest(parts.firstOrNull().orEmpty().uppercase(), "", emptyMap(), ByteArray(0))
        }
        val method = parts[0].uppercase()
        val target = parts[1]

        val headers = LinkedHashMap<String, String>()
        var headerBytes = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > HttpCore.MAX_HEADER_BYTES) return HttpRequest(method, target, headers, ByteArray(0), bodyTooLarge = true)
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim().lowercase()
                if (name in headers) {
                    return HttpRequest(method, target, headers, ByteArray(0), malformed = true)
                }
                headers[name] = line.substring(idx + 1).trim()
            }
        }

        if (headers["expect"]?.lowercase()?.contains("100-continue") == true) {
            try {
                onExpectContinue()
            } catch (e: Exception) {
                // Interim response is best-effort; a client that cannot receive it may still send the body.
            }
        }

        val chunked = headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true
        if (chunked) {
            val result = readChunked(input)
            return when (result.status) {
                ChunkStatus.OK -> HttpRequest(method, target, headers, result.body)
                ChunkStatus.TOO_LARGE -> HttpRequest(method, target, headers, ByteArray(0), bodyTooLarge = true)
                ChunkStatus.MALFORMED -> HttpRequest(method, target, headers, ByteArray(0), malformed = true)
            }
        }

        val rawLength = headers["content-length"]?.trim()
        val length = if (rawLength == null) 0L else rawLength.toLongOrNull()
            ?: return HttpRequest(method, target, headers, ByteArray(0), malformed = true)
        if (length < 0) return HttpRequest(method, target, headers, ByteArray(0), malformed = true)
        if (length > HttpCore.MAX_BODY_BYTES) {
            return HttpRequest(method, target, headers, ByteArray(0), bodyTooLarge = true)
        }
        val body = readFully(input, length.toInt())
        if (body.size.toLong() != length) {
            return HttpRequest(method, target, headers, ByteArray(0), malformed = true)
        }
        return HttpRequest(method, target, headers, body)
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (sawAny) String(out.toByteArray(), Charsets.UTF_8) else null
            sawAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                out.write(b)
                if (out.size() > 16384) throw LineTooLong()
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /** Like [readLine] but returns null on EOF or when the line exceeds [max] bytes (never buffers more). */
    private fun readBoundedLine(input: InputStream, max: Int): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) return String(out.toByteArray(), Charsets.UTF_8)
            if (b != '\r'.code) {
                if (out.size() >= max) return null
                out.write(b)
            }
        }
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        if (count <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(minOf(count, 8192))
        val buf = ByteArray(8192)
        var remaining = count
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read == -1) break
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private enum class ChunkStatus { OK, TOO_LARGE, MALFORMED }

    private class ChunkResult(val body: ByteArray, val status: ChunkStatus)

    private val hexSize = Regex("[0-9a-fA-F]{1,8}")

    /**
     * Chunked decoding with the size limit enforced BEFORE any chunk data is read or
     * allocated: a chunk header that would push the body over MAX_BODY_BYTES stops
     * the parse immediately. Malformed framing (non-hex or negative size, overlong
     * size line, short chunk, missing CRLF) is rejected, not silently truncated.
     */
    private fun readChunked(input: InputStream): ChunkResult {
        val out = ByteArrayOutputStream()
        var chunks = 0
        while (true) {
            val sizeLine = readBoundedLine(input, MAX_CHUNK_LINE) ?: return ChunkResult(ByteArray(0), ChunkStatus.MALFORMED)
            val sizeText = sizeLine.substringBefore(';').trim()
            if (!hexSize.matches(sizeText)) return ChunkResult(ByteArray(0), ChunkStatus.MALFORMED)
            val size = sizeText.toLong(16)
            if (size == 0L) {
                var trailers = 0
                while (true) {
                    val trailer = readBoundedLine(input, MAX_TRAILER_LINE) ?: return ChunkResult(ByteArray(0), ChunkStatus.MALFORMED)
                    if (trailer.isEmpty()) break
                    if (++trailers > MAX_TRAILER_LINES) return ChunkResult(ByteArray(0), ChunkStatus.MALFORMED)
                }
                return ChunkResult(out.toByteArray(), ChunkStatus.OK)
            }
            if (++chunks > MAX_CHUNKS) return ChunkResult(ByteArray(0), ChunkStatus.TOO_LARGE)
            if (size > HttpCore.MAX_BODY_BYTES - out.size()) return ChunkResult(ByteArray(0), ChunkStatus.TOO_LARGE)
            val data = readFully(input, size.toInt())
            if (data.size.toLong() != size) return ChunkResult(ByteArray(0), ChunkStatus.MALFORMED)
            out.write(data)
            val trailing = readBoundedLine(input, 2) ?: return ChunkResult(ByteArray(0), ChunkStatus.MALFORMED)
            if (trailing.isNotEmpty()) return ChunkResult(ByteArray(0), ChunkStatus.MALFORMED)
        }
    }
}
