package com.amnabd.nabdphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AccessibilityConfigTest {

    private val config: Element by lazy { loadConfig() }

    @Test
    fun declaresRequiredAccessibilityFlags() {
        val flags = config.androidAttribute("accessibilityFlags")
            .split('|')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
        val missing = REQUIRED_FLAGS - flags

        assertTrue("Missing accessibilityFlags: $missing, found: $flags", missing.isEmpty())
    }

    @Test
    fun allowsRetrievingWindowContent() {
        assertEquals(
            "android:canRetrieveWindowContent must be true",
            "true",
            config.androidAttribute("canRetrieveWindowContent"),
        )
    }

    private fun loadConfig(): Element {
        // The working directory is either the module or the project root.
        val file = CONFIG_PATHS.map(::File).firstOrNull(File::isFile)
            ?: error("Config not found in $CONFIG_PATHS from ${File("").absolutePath}")

        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val root = factory.newDocumentBuilder().parse(file).documentElement
        assertEquals("Unexpected root element", "accessibility-service", root.tagName)
        return root
    }

    private fun Element.androidAttribute(name: String): String =
        getAttributeNS(ANDROID_NAMESPACE, name)

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"

        val REQUIRED_FLAGS = setOf("flagReportViewIds", "flagRetrieveInteractiveWindows")

        val CONFIG_PATHS = listOf(
            "src/main/res/xml/accessibility_service_config.xml",
            "app/src/main/res/xml/accessibility_service_config.xml",
        )
    }
}
