package com.amnabd.nabdphone

/**
 * The single entry point for pausing. Every pause path (notification action, main
 * switch, control indicator, orb, any future tile/shortcut) must call [pause];
 * nothing else may write the paused flag. The flag is set FIRST so MCP tool calls
 * stop immediately, then the pairing session and pending authorization codes are
 * cancelled under the pairing lock, so an in-flight exchange cannot mint a token
 * that survives the pause. [resume] only clears the flag; it never resurrects a
 * pairing session (a new window must be opened explicitly).
 */
class PauseController(
    private val writePausedFlag: (Boolean) -> Unit,
    private val cancelPairingSession: () -> Unit,
) {
    fun pause() {
        writePausedFlag(true)
        cancelPairingSession()
    }

    fun resume() {
        writePausedFlag(false)
    }
}
