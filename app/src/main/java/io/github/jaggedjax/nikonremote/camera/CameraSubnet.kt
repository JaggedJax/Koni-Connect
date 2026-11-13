package io.github.jaggedjax.nikonremote.camera

/** The D5300 access point serves 192.168.1.0/24 with itself at 192.168.1.1. */
object CameraSubnet {
    const val SSID_PREFIX = "Nikon_WU2_"

    fun isCameraSubnet(address: ByteArray): Boolean =
        address.size == 4 &&
            address[0] == 192.toByte() && address[1] == 168.toByte() && address[2] == 1.toByte()

    fun isCameraGateway(address: ByteArray): Boolean = isCameraSubnet(address) && address[3] == 1.toByte()
}
