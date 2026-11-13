package io.github.jaggedjax.nikonremote.camera

sealed interface ConnectionState {
    data object Idle : ConnectionState
    data object JoiningWifi : ConnectionState
    data object Connecting : ConnectionState
    data class Connected(val model: String, val serial: String) : ConnectionState
    data class Disconnected(val reason: String?) : ConnectionState
}

enum class JoinMode {
    /** App requests the camera network itself (Android 10+). */
    InApp,

    /** User already joined the camera network in system settings. */
    Manual,
}
