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
    val bodyTooLarge: Boolean = false
) {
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

    fun toBytes(): ByteArray {
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        for ((name, value) in headers) {
            if (name.equals("Content-Length", ignoreCase = true)) continue
            if (name.equals("Connection", ignoreCase = true)) continue
            head.append(name).append(": ").append(value).append("\r\n")
        }
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n\r\n")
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

    /**
     * Reads one HTTP request from [input]. Returns null only on clean EOF before any
     * request line. Oversized bodies are not read (the socket layer closes the
     * connection) and are flagged via HttpRequest.bodyTooLarge.
     */
    fun readRequest(input: InputStream, onExpectContinue: () -> Unit = {}): HttpRequest? {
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
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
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
            val (bytes, tooLarge) = readChunked(input)
            return HttpRequest(method, target, headers, bytes, bodyTooLarge = tooLarge)
        }

        val length = headers["content-length"]?.trim()?.toIntOrNull() ?: 0
        if (length < 0) return HttpRequest(method, target, headers, ByteArray(0))
        if (length > HttpCore.MAX_BODY_BYTES) {
            return HttpRequest(method, target, headers, ByteArray(0), bodyTooLarge = true)
        }
        val body = readFully(input, length)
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
                if (out.size() > 16384) break
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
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

    private fun readChunked(input: InputStream): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size == 0) {
                // consume trailers until empty line
                while (true) {
                    val trailer = readLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (size < 0) break
            val data = readFully(input, size)
            if (out.size() + data.size > HttpCore.MAX_BODY_BYTES) {
                return Pair(ByteArray(0), true)
            }
            out.write(data)
            val trailing = readLine(input) ?: break
            if (trailing.isNotEmpty()) break
            if (data.size < size) break
        }
        return Pair(out.toByteArray(), false)
    }
}
