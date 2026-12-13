package com.amnabd.nabdphone

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Owner decision: the app does not set the window "secure" flag, so the pairing code can be
 * captured in screenshots and screen recordings. This test fails if the flag comes back in main
 * sources, so the change cannot happen silently. To bring it back on purpose, change this test
 * and the README / VERIFICATION notes in the same commit.
 *
 * (The flag never protected against the accessibility tree or AccessibilityService.takeScreenshot
 * anyway; see the audit finding about the app's own package.)
 */
class NoSecureWindowFlagTest {
    // Built from pieces so that this file does not contain the token it searches for.
    private val token = "FLAG_" + "SECURE"
    private val alternative = "setSecure" + "(" // e.g. Window.setFlags / SurfaceView style helpers

    private fun mainRoot(): File {
        // Gradle runs unit tests with the module directory (app/) as working directory.
        val candidates = listOf(File("src/main"), File("app/src/main"))
        return candidates.firstOrNull { it.isDirectory }
            ?: throw AssertionError("cannot locate src/main from ${File(".").absoluteFile}")
    }

    @Test fun mainSourcesNeverReferenceTheSecureWindowFlag() {
        val offenders = mainRoot().walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java", "xml") }
            .filter { f ->
                val text = f.readText()
                text.contains(token) || text.contains(alternative)
            }
            .map { it.path }
            .toList()
        assertTrue(
            "The secure window flag was removed at the owner's explicit order. Found in: $offenders. " +
                "If this is intentional, update this test, README.md and VERIFICATION.md.",
            offenders.isEmpty()
        )
    }

    @Test fun theGuardActuallyScansSources() {
        val kotlinFiles = mainRoot().walkTopDown().count { it.isFile && it.extension == "kt" }
        assertTrue("scanner found only $kotlinFiles Kotlin files", kotlinFiles >= 10)
    }
}
