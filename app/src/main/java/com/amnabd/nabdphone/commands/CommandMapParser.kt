package com.amnabd.nabdphone.commands

import com.amnabd.nabdphone.ControlPolicy
import com.amnabd.nabdphone.ScrollDirection
import org.json.JSONArray
import org.json.JSONObject

sealed interface ParseResult {
    data class Ok(val map: CommandMap) : ParseResult
    data class Failure(val code: String, val detail: String) : ParseResult
}

/** Strict parser for command maps (JSON only). Anything it does not understand is a failure. */
object CommandMapParser {
    const val MAX_BYTES = 256 * 1024
    private const val MAX_SCREENS = 50
    private const val MAX_OPS = 100
    private const val MAX_STEPS = 50
    private const val MAX_ALIASES = 20
    private val idPattern = Regex("[a-z0-9_]{1,48}")
    private val SEMANTIC = setOf("button", "list_item", "tab", "switch", "checkbox", "text_field", "link", "other")

    private class Bad(val code: String, val detail: String) : Exception()

    private fun bad(detail: String, code: String = "invalid_map"): Nothing = throw Bad(code, detail)

    /** [installedVersionCode], when given, is checked against target_version_codes (map_version_mismatch). */
    fun parse(text: String, installedVersionCode: Long? = null, checkVersion: Boolean = false): ParseResult {
        if (text.length > MAX_BYTES) return ParseResult.Failure("invalid_map", "too large")
        return try {
            val map = parseOrThrow(JSONObject(text))
            if (checkVersion && map.versionMismatch(installedVersionCode)) {
                ParseResult.Failure("map_version_mismatch", "installed version ${installedVersionCode ?: "unknown"} is not supported by map ${map.mapVersion}")
            } else ParseResult.Ok(map)
        } catch (e: Bad) {
            ParseResult.Failure(e.code, e.detail)
        } catch (e: org.json.JSONException) {
            ParseResult.Failure("invalid_json", "not a valid command map")
        }
    }

    private fun parseOrThrow(o: JSONObject): CommandMap {
        val schema = (o.opt("schema_version") as? Int) ?: -1
        if (schema != CommandMap.SUPPORTED_SCHEMA) bad("schema_version must be ${CommandMap.SUPPORTED_SCHEMA}", "unsupported_schema_version")
        val mapVersion = o.optString("map_version", "").trim()
        if (mapVersion.isEmpty() || mapVersion.length > 32) bad("map_version")
        val pkg = o.optString("package", "")
        if (ControlPolicy.launchRefusal(pkg, emptyList(), allow = null, allowedPackages = null) != null) bad("package")
        val codesArr = o.optJSONArray("target_version_codes") ?: bad("target_version_codes is required")
        if (codesArr.length() == 0 || codesArr.length() > 100) bad("target_version_codes")
        val codes = (0 until codesArr.length()).map { i ->
            val v = codesArr.opt(i)
            if (v !is Number || v.toLong() < 0) bad("target_version_codes")
            v.toLong()
        }
        val dir = o.optString("layout_direction", "")
        if (dir != "rtl" && dir != "ltr") bad("layout_direction must be rtl or ltr")

        val screensObj = o.optJSONArray("screens") ?: bad("screens")
        if (screensObj.length() == 0 || screensObj.length() > MAX_SCREENS) bad("screens")
        val screens = LinkedHashMap<String, MapScreen>()
        for (i in 0 until screensObj.length()) {
            val s = parseScreen(screensObj.optJSONObject(i) ?: bad("screen $i"))
            if (screens.put(s.id, s) != null) bad("duplicate screen ${s.id}")
        }

        val opsArr = o.optJSONArray("operations") ?: bad("operations")
        if (opsArr.length() > MAX_OPS) bad("operations")
        val ops = ArrayList<Operation>()
        for (i in 0 until opsArr.length()) {
            val op = parseOperation(opsArr.optJSONObject(i) ?: bad("operation $i"), screens, pkg)
            if (ops.any { it.id == op.id }) bad("duplicate operation ${op.id}")
            ops.add(op)
        }
        return CommandMap(schema, mapVersion, pkg, codes, dir == "rtl", screens, ops)
    }

    private fun strList(a: JSONArray?, what: String, max: Int): List<String> {
        if (a == null) return emptyList()
        if (a.length() > max) bad(what)
        return (0 until a.length()).map { i -> (a.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 } ?: bad(what) }
    }

    private fun parseScreen(o: JSONObject): MapScreen {
        val id = o.optString("id", "")
        if (!idPattern.matches(id)) bad("screen id")
        val anchorsArr = o.optJSONArray("anchors") ?: bad("screen $id needs anchors")
        if (anchorsArr.length() == 0 || anchorsArr.length() > 10) bad("screen $id needs 1..10 anchors")
        val anchors = (0 until anchorsArr.length()).map { i ->
            val a = anchorsArr.optJSONObject(i) ?: bad("anchor")
            val rid = a.optString("resource_id", "").ifEmpty { null }
            val texts = strList(a.optJSONArray("texts"), "anchor texts", MAX_ALIASES)
            if (rid == null && texts.isEmpty()) bad("anchor needs resource_id or texts")
            Anchor(rid, texts)
        }
        val elements = LinkedHashMap<String, MapElement>()
        val els = o.optJSONArray("elements")
        if (els != null) {
            if (els.length() > 100) bad("elements")
            for (i in 0 until els.length()) {
                val e = els.optJSONObject(i) ?: bad("element")
                val eid = e.optString("id", "")
                if (!idPattern.matches(eid)) bad("element id")
                val st = e.optString("semantic_type", "other")
                if (st !in SEMANTIC) bad("semantic_type $st")
                val rid = e.optString("resource_id", "").ifEmpty { null }
                val aliases = strList(e.optJSONArray("aliases"), "aliases", MAX_ALIASES)
                var rc: Pair<Double, Double>? = null
                e.optJSONArray("relative_center")?.let { c ->
                    val x = (c.opt(0) as? Number)?.toDouble()
                    val y = (c.opt(1) as? Number)?.toDouble()
                    if (c.length() != 2 || x == null || y == null || x !in 0.0..1.0 || y !in 0.0..1.0) bad("relative_center")
                    rc = x to y
                }
                if (rid == null && aliases.isEmpty() && rc == null) bad("element $eid has no way to find it")
                if (elements.put(eid, MapElement(eid, rid, st, aliases, rc)) != null) bad("duplicate element $eid")
            }
        }
        return MapScreen(id, anchors, elements)
    }

    private fun parseOperation(o: JSONObject, screens: Map<String, MapScreen>, mapPackage: String): Operation {
        val id = o.optString("id", "")
        if (!idPattern.matches(id)) bad("operation id")
        val desc = o.optString("description_ar", "").trim()
        if (desc.isEmpty() || desc.length > 200) bad("description_ar of $id")
        val type = when (o.optString("type", "")) { "NAV" -> OpType.NAV; "ACT" -> OpType.ACT; else -> bad("type of $id") }
        // ACT always needs a person's approval. A map can neither omit nor turn that off.
        if (o.has("requires_approval")) {
            val v = o.opt("requires_approval") as? Boolean ?: bad("requires_approval of $id")
            if (type == OpType.ACT && !v) bad("operation $id is ACT and cannot disable approval", "act_requires_approval")
        }
        val requires = type == OpType.ACT || (o.optBoolean("requires_approval", false))
        val params = strList(o.optJSONArray("params"), "params of $id", 10)
        if (params.any { !idPattern.matches(it) }) bad("param name of $id")
        val stepsArr = o.optJSONArray("steps") ?: bad("steps of $id")
        if (stepsArr.length() == 0 || stepsArr.length() > MAX_STEPS) bad("steps of $id")
        val steps = (0 until stepsArr.length()).map { i -> parseStep(stepsArr.optJSONObject(i) ?: bad("step $i of $id"), id, type, screens, params, mapPackage) }
        return Operation(id, desc, type, requires, params, steps)
    }

    private fun parseStep(
        s: JSONObject, opId: String, opType: OpType, screens: Map<String, MapScreen>, params: List<String>, mapPackage: String
    ): Step {
        val kind = when (s.optString("action", "")) {
            "launch" -> StepKind.LAUNCH; "tap" -> StepKind.TAP; "type" -> StepKind.TYPE
            "scroll" -> StepKind.SCROLL; "wait" -> StepKind.WAIT
            else -> bad("step action in $opId")
        }
        if (kind == StepKind.TYPE && opType == OpType.NAV) bad("NAV operation $opId cannot type")
        val screen = s.optString("screen", "").ifEmpty { null }
        if (screen != null && screen !in screens) bad("unknown screen $screen in $opId")
        val expected = s.optString("expected_screen", "").ifEmpty { null }
        if (expected != null && expected !in screens) bad("unknown expected_screen $expected in $opId")
        val element = s.optString("element", "").ifEmpty { null }
        if (kind == StepKind.TAP || kind == StepKind.TYPE) {
            if (element == null) bad("step needs an element in $opId")
            val pool = if (screen != null) listOf(screens.getValue(screen)) else screens.values.toList()
            if (pool.none { element in it.elements }) bad("unknown element $element in $opId")
        }
        var pkg: String? = null
        if (kind == StepKind.LAUNCH) {
            pkg = s.optString("package", mapPackage)
            if (pkg != mapPackage) bad("launch may only open the map's own package in $opId")
        }
        var param: String? = null
        var literal: String? = null
        if (kind == StepKind.TYPE) {
            param = s.optString("param", "").ifEmpty { null }
            literal = if (s.has("text")) (s.opt("text") as? String ?: bad("text in $opId")) else null
            if ((param == null) == (literal == null)) bad("type step needs exactly one of param or text in $opId")
            if (param != null && param !in params) bad("undeclared param $param in $opId")
            if (literal != null && literal.length > 200) bad("text in $opId")
        }
        var dir: ScrollDirection? = null
        if (kind == StepKind.SCROLL) dir = ScrollDirection.parse(s.optString("direction", "")) ?: bad("scroll direction in $opId")
        var ms: Int? = null
        if (kind == StepKind.WAIT) {
            ms = s.optInt("ms", -1)
            if (ms !in 100..5000) bad("wait ms in $opId")
        }
        val timeout = s.optInt("timeout_ms", 3000)
        if (timeout !in 500..10_000) bad("timeout_ms in $opId")
        return Step(kind, screen, element, pkg, param, literal, dir, ms, expected, timeout)
    }
}
