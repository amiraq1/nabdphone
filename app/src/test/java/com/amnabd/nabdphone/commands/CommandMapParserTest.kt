package com.amnabd.nabdphone.commands

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CommandMapParserTest {
    companion object {
        fun mapJson(
            version: String = "1", codes: String = "[35]", dir: String = "ltr", ops: String = NAV_OP, extraScreens: String = ""
        ) = """{
          "schema_version": $version, "map_version": "1.0", "package": "com.example.app", "target_version_codes": $codes,
          "layout_direction": "$dir",
          "screens": [
            {"id":"home","anchors":[{"texts":["Home","الرئيسية"]}],
             "elements":[{"id":"go","semantic_type":"button","aliases":["Go","اذهب"],"relative_center":[0.5,0.5]},
                         {"id":"field","semantic_type":"text_field","resource_id":"com.example.app:id/field"}]},
            {"id":"next","anchors":[{"resource_id":"com.example.app:id/next_title"}],"elements":[]}$extraScreens
          ],
          "operations": [$ops]
        }"""
        const val NAV_OP = """{"id":"go_next","description_ar":"اذهب للشاشة التالية","type":"NAV",
            "steps":[{"action":"tap","screen":"home","element":"go","expected_screen":"next"}]}"""
    }

    private fun parse(text: String, installed: Long? = null, check: Boolean = false) = CommandMapParser.parse(text, installed, check)
    private fun fail(r: ParseResult) = (r as ParseResult.Failure).code

    @Test fun parsesAValidMap() {
        val m = (parse(mapJson()) as ParseResult.Ok).map
        assertEquals("com.example.app", m.packageName)
        assertEquals(listOf(35L), m.targetVersionCodes)
        assertEquals(2, m.screens.size)
        assertEquals(listOf("go", "field"), m.screens.getValue("home").elements.keys.toList())
        assertEquals(0.5 to 0.5, m.screens.getValue("home").elements.getValue("go").relativeCenter)
        assertEquals(OpType.NAV, m.operation("go_next")!!.type)
    }

    @Test fun anIncompatibleInstalledVersionIsRejected() {
        assertEquals("map_version_mismatch", fail(parse(mapJson(), installed = 99, check = true)))
        assertEquals("map_version_mismatch", fail(parse(mapJson(), installed = null, check = true)))
        assertTrue(parse(mapJson(), installed = 35, check = true) is ParseResult.Ok)
        val m = (parse(mapJson()) as ParseResult.Ok).map
        assertTrue(m.versionMismatch(34)); assertTrue(m.versionMismatch(null)); assertFalse(m.versionMismatch(35))
    }

    @Test fun anUnsupportedSchemaOrMissingTargetsIsRejected() {
        assertEquals("unsupported_schema_version", fail(parse(mapJson(version = "2"))))
        assertEquals("unsupported_schema_version", fail(parse(mapJson(version = "\"1\""))))
        assertEquals("invalid_map", fail(parse(mapJson(codes = "[]"))))
        assertEquals("invalid_map", fail(parse(mapJson(codes = "[\"35\"]"))))
        assertEquals("invalid_map", fail(parse(mapJson(dir = "up"))))
        assertEquals("invalid_json", fail(parse("not json")))
    }

    @Test fun actOperationsAlwaysRequireApproval() {
        val act = """{"id":"send","description_ar":"إرسال","type":"ACT","steps":[{"action":"tap","element":"go"}]}"""
        val m = (parse(mapJson(ops = act)) as ParseResult.Ok).map
        assertTrue(m.operation("send")!!.requiresApproval)
        val explicitTrue = act.replace(""""type":"ACT",""", """"type":"ACT","requires_approval":true,""")
        assertTrue((parse(mapJson(ops = explicitTrue)) as ParseResult.Ok).map.operation("send")!!.requiresApproval)
    }

    @Test fun anActOperationCannotTurnApprovalOff() {
        val act = """{"id":"send","description_ar":"إرسال","type":"ACT","requires_approval":false,"steps":[{"action":"tap","element":"go"}]}"""
        assertEquals("act_requires_approval", fail(parse(mapJson(ops = act))))
    }

    @Test fun navOperationsMayNotTypeAndMayNotBeMisdeclared() {
        val typing = """{"id":"t","description_ar":"x","type":"NAV","steps":[{"action":"type","element":"field","text":"a"}]}"""
        assertEquals("invalid_map", fail(parse(mapJson(ops = typing))))
        assertEquals("invalid_map", fail(parse(mapJson(ops = NAV_OP.replace("NAV", "MAYBE")))))
    }

    @Test fun referencesAreChecked() {
        assertEquals("invalid_map", fail(parse(mapJson(ops = NAV_OP.replace("\"next\"", "\"nowhere\"")))))
        assertEquals("invalid_map", fail(parse(mapJson(ops = NAV_OP.replace("\"go\"", "\"ghost\"")))))
        assertEquals("invalid_map", fail(parse(mapJson(ops = NAV_OP + "," + NAV_OP))))
    }

    @Test fun launchMayOnlyOpenTheMapsOwnPackage() {
        val other = """{"id":"l","description_ar":"x","type":"NAV","steps":[{"action":"launch","package":"com.other.app"}]}"""
        assertEquals("invalid_map", fail(parse(mapJson(ops = other))))
        val own = """{"id":"l","description_ar":"x","type":"NAV","steps":[{"action":"launch"}]}"""
        assertTrue(parse(mapJson(ops = own)) is ParseResult.Ok)
    }

    @Test fun mapsForThisAppOrSensitiveAppsAreRejected() {
        assertEquals("invalid_map", fail(parse(mapJson().replace("com.example.app", "com.amnabd.nabdphone"))))
        assertEquals("invalid_map", fail(parse(mapJson().replace("\"package\": \"com.example.app\"", "\"package\": \"com.x8bit.bitwarden\""))))
    }

    @Test fun screensNeedAnchors() {
        assertEquals("invalid_map", fail(parse(mapJson(extraScreens = ",{\"id\":\"bare\",\"anchors\":[],\"elements\":[]}"))))
    }

    @Test fun waitAndTimeoutBoundsAreEnforced() {
        fun op(step: String) = """{"id":"w","description_ar":"x","type":"NAV","steps":[$step]}"""
        assertTrue(parse(mapJson(ops = op("""{"action":"wait","ms":100}"""))) is ParseResult.Ok)
        assertEquals("invalid_map", fail(parse(mapJson(ops = op("""{"action":"wait","ms":99}""")))))
        assertEquals("invalid_map", fail(parse(mapJson(ops = op("""{"action":"wait","ms":5001}""")))))
        assertEquals("invalid_map", fail(parse(mapJson(ops = op("""{"action":"launch","timeout_ms":60000}""")))))
    }

    @Test fun theBundledSettingsMapParses() {
        val text = File("src/main/assets/maps/android_settings.json").readText()
        val m = (parse(text) as ParseResult.Ok).map
        assertEquals("com.android.settings", m.packageName)
        assertTrue(m.operations.all { it.type == OpType.NAV })
        assertTrue(m.operations.any { it.id == "open_network_settings" })
        assertTrue(m.screens.values.all { it.anchors.isNotEmpty() })
    }
}