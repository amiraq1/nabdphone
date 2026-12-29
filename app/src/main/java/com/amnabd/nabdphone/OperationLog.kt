package com.amnabd.nabdphone

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure (JVM-testable) log format. Every field is cut and stripped of control characters before it
 * is stored, and the serialized log never exceeds [MAX_BYTES] (oldest entries are dropped first).
 * Callers can pass attacker-controlled strings (tool names from tools/call), so nothing is trusted.
 */
object OperationLogFormat {
    const val MAX_TOOL = 64
    const val MAX_CLIENT = 64
    const val MAX_RESULT = 128
    const val MAX_ENTRIES = 200
    const val MAX_BYTES = 32 * 1024

    /** Removes control characters (including line/paragraph separators) and cuts to [max] chars on a code point boundary. */
    fun clean(raw: String?, max: Int): String {
        if (raw.isNullOrEmpty()) return ""
        val sb = StringBuilder(minOf(raw.length, max))
        var i = 0
        while (i < raw.length && sb.length < max) {
            val cp = raw.codePointAt(i)
            val n = Character.charCount(cp)
            i += n
            val type = Character.getType(cp)
            if (Character.isISOControl(cp) || type == Character.CONTROL.toInt() || type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt() || type == Character.FORMAT.toInt()
            ) continue
            if (sb.length + n > max) break
            sb.appendCodePoint(cp)
        }
        return sb.toString()
    }

    fun entry(tool: String?, clientId: String?, result: String?, ts: Long): JSONObject =
        JSONObject()
            .put("tool", clean(tool, MAX_TOOL))
            .put("client", clean(clientId, MAX_CLIENT))
            .put("result", clean(result, MAX_RESULT))
            .put("ts", ts)

    fun parse(serialized: String?): JSONArray =
        try { JSONArray(serialized ?: "[]") } catch (e: Exception) { JSONArray() }

    /** One line per entry: "time tool client result", each line ending in a newline. */
    fun render(entries: JSONArray, formatTime: (Long) -> String): String {
        val sb = StringBuilder()
        for (i in 0 until entries.length()) {
            val o = entries.getJSONObject(i)
            sb.append(formatTime(o.optLong("ts", 0)))
                .append(' ').append(o.optString("tool", ""))
                .append(' ').append(o.optString("client", ""))
                .append(' ').append(o.optString("result", ""))
                .append('\n')
        }
        return sb.toString()
    }

    /** Appends one cleaned entry to [existing], then applies the entry cap and the byte budget. */
    fun append(existing: JSONArray, tool: String?, clientId: String?, result: String?, ts: Long): JSONArray {
        existing.put(entry(tool, clientId, result, ts))
        while (existing.length() > MAX_ENTRIES) existing.remove(0)
        // Entries are bounded (~300 bytes), so removing from the front until the budget fits is cheap.
        while (existing.length() > 0 && existing.toString().toByteArray(Charsets.UTF_8).size > MAX_BYTES) existing.remove(0)
        return existing
    }
}

/**
 * Pure-JVM bounded in-memory ring buffer for [OperationLog].
 * Avoids re-parsing and re-serializing up to 200 JSON entries on every append.
 */
class OperationLogRing(initialJson: String? = null) {
    private data class Item(val jsonObj: JSONObject, val utf8Bytes: Int)

    private val items = ArrayDeque<Item>()
    private var approxArrayBytes = 2 // "[]"

    init {
        if (!initialJson.isNullOrBlank()) {
            val arr = OperationLogFormat.parse(initialJson)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val bytes = obj.toString().toByteArray(Charsets.UTF_8).size
                items.addLast(Item(obj, bytes))
                approxArrayBytes += bytes + if (items.size > 1) 1 else 0
            }
            trimToBudget()
        }
    }

    @Synchronized
    fun append(tool: String?, clientId: String?, result: String?, ts: Long) {
        val obj = OperationLogFormat.entry(tool, clientId, result, ts)
        val bytes = obj.toString().toByteArray(Charsets.UTF_8).size
        items.addLast(Item(obj, bytes))
        approxArrayBytes += bytes + if (items.size > 1) 1 else 0
        trimToBudget()
    }

    private fun trimToBudget() {
        while (items.size > OperationLogFormat.MAX_ENTRIES ||
            (items.isNotEmpty() && approxArrayBytes > OperationLogFormat.MAX_BYTES)
        ) {
            val removed = items.removeFirst()
            approxArrayBytes -= removed.utf8Bytes + if (items.isNotEmpty()) 1 else 0
        }
    }

    @Synchronized
    fun snapshotJson(): JSONArray {
        val arr = JSONArray()
        for (item in items) arr.put(item.jsonObj)
        return arr
    }

    @Synchronized
    fun serialize(): String = snapshotJson().toString()
}

/**
 * Append-only operation log; NEVER stores screen content. Kept in its own preferences file so
 * log writes never touch (or fire change listeners on) the policy preferences in [Prefs].
 *
 * Uses an in-memory [OperationLogRing] with serialized async persistence so hot-path tool calls
 * never block on SharedPreferences/JSON re-parsing. Call [flushSync] on service stop.
 */
object OperationLog {
    const val FILE = "nabdphone_oplog"
    private const val KEY = "op_log"
    private const val FLUSH_DEBOUNCE_MS = 250L

    private val lock = Any()
    @Volatile
    private var ring: OperationLogRing? = null
    private var legacyDropped = false
    private val dirty = AtomicBoolean(false)
    private var pendingFlush: ScheduledFuture<*>? = null
    private val flusher = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "nabd-oplog").apply { isDaemon = true }
    }

    private fun store(ctx: Context) = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun ensureRingLocked(ctx: Context): OperationLogRing {
        ring?.let { return it }
        if (!legacyDropped) {
            dropLegacy(ctx)
            legacyDropped = true
        }
        val created = OperationLogRing(store(ctx).getString(KEY, "[]"))
        ring = created
        return created
    }

    fun append(ctx: Context, tool: String, clientId: String, result: String) {
        val appCtx = ctx.applicationContext
        val ts = System.currentTimeMillis()
        synchronized(lock) {
            ensureRingLocked(appCtx).append(tool, clientId, result, ts)
            dirty.set(true)
            if (pendingFlush == null || pendingFlush?.isDone == true) {
                pendingFlush = flusher.schedule({ persistIfDirty(appCtx) }, FLUSH_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun get(ctx: Context): JSONArray {
        val appCtx = ctx.applicationContext
        synchronized(lock) {
            return ensureRingLocked(appCtx).snapshotJson()
        }
    }

    fun flushSync(ctx: Context) {
        val appCtx = ctx.applicationContext
        synchronized(lock) {
            pendingFlush?.cancel(false)
            pendingFlush = null
        }
        persistIfDirty(appCtx)
    }

    private fun persistIfDirty(appCtx: Context) {
        if (!dirty.compareAndSet(true, false)) return
        val serialized = synchronized(lock) {
            ring?.serialize()
        } ?: return
        store(appCtx).edit().putString(KEY, serialized).commit()
    }

    /** The log used to live in the main preferences; remove that copy once (it could be large). */
    private fun dropLegacy(ctx: Context) {
        val main = Prefs.prefs(ctx)
        if (main.contains(KEY)) main.edit().remove(KEY).apply()
    }
}
