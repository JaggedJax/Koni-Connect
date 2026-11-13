package io.github.jaggedjax.nikonremote.ptp

import kotlinx.coroutines.runBlocking

/**
 * Desktop smoke test (Phase 3.7). With the laptop on the camera's Wi-Fi:
 *   ./gradlew :ptp:smokeTest [-Pcamera=192.168.1.1]
 */
fun main(args: Array<String>) = runBlocking {
    val host = args.firstOrNull() ?: PtpIp.DEFAULT_CAMERA_HOST
    val client = PtpIpClient.connect(PtpIpClient.newGuid(), "NikonRemote-smoke", host)
    try {
        val info = client.deviceInfo
        println("${info.manufacturer} ${info.model} (serial ${info.serialNumber}, firmware ${info.deviceVersion})")
        val storages = client.session.getStorageIds()
        println("Storages: ${storages.joinToString { "0x%08X".format(it) }}")
        val handles = client.session.getObjectHandles()
        println("${handles.size} objects; first 10:")
        handles.take(10).forEach { h ->
            val oi = client.session.getObjectInfo(h)
            println("  0x%08X  %s  (%d bytes)".format(h, oi.filename, oi.compressedSize))
        }
    } finally {
        client.disconnect()
    }
}
