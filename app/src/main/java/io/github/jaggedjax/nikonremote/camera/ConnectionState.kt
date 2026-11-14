package io.github.jaggedjax.nikonremote.camera

sealed interface ConnectionState {
    data object Idle : ConnectionState
    data object JoiningWifi : ConnectionState

    /** Manual flow: waiting for the user to join the camera network in system settings. */
    data class WaitingForWifi(val rejectedOther: Boolean = false) : ConnectionState
    data object Connecting : ConnectionState

    /** The previous session still holds the camera; the handshake is being retried. */
    data object FinishingPrevious : ConnectionState
    data class Connected(val model: String, val serial: String) : ConnectionState

    /** Link lost; the manager is retrying (first the session, then the Wi-Fi network). */
    data class Reconnecting(val model: String, val serial: String, val attempt: Int) : ConnectionState
    data class Disconnected(val cause: Throwable?) : ConnectionState
}

enum class JoinMode {
    /** App requests the camera network itself (Android 10+). */
    InApp,

    /** User already joined the camera network in system settings. */
    Manual,
}
