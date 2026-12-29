package com.amnabd.nabdphone

/** What the persistent notification should say; chosen by a pure function so it is testable. */
enum class BridgeStatus {
    LOCAL, TAILNET, FUNNEL, TUNNEL_STARTING, AUTH_REQUIRED, TUNNEL_FAILED, PAUSED;

    companion object {
        fun of(paused: Boolean, mode: NetMode, tunnel: TunnelState): BridgeStatus = when {
            paused -> PAUSED
            !mode.external -> LOCAL
            tunnel is TunnelState.Ready -> if (tunnel.mode == NetMode.FUNNEL) FUNNEL else TAILNET
            tunnel is TunnelState.AuthRequired -> AUTH_REQUIRED
            tunnel is TunnelState.Failed -> TUNNEL_FAILED
            else -> TUNNEL_STARTING
        }

        fun formatNotificationText(
            baseText: String,
            controlEnabled: Boolean,
            freeControlOn: Boolean,
            paused: Boolean,
            freeControlLabel: String
        ): String = if (controlEnabled && freeControlOn && !paused) "$baseText · $freeControlLabel" else baseText
    }
}
