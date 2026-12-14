package com.amnabd.nabdphone

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AccessibilityConfigTest {
    @Test fun accessibilityServiceConfigEnablesViewIdsAndInteractiveWindows() {
        val candidates = listOf(
            File("src/main/res/xml/accessibility_service_config.xml"),
            File("app/src/main/res/xml/accessibility_service_config.xml")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("accessibility_service_config.xml not found in ${File(".").absolutePath}")
        val xml = file.readText()
        assertTrue("missing flagReportViewIds", xml.contains("flagReportViewIds"))
        assertTrue("missing flagRetrieveInteractiveWindows", xml.contains("flagRetrieveInteractiveWindows"))
    }
}
