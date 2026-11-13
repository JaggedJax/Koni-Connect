package io.github.jaggedjax.nikonremote.ptp

import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Minimal in-process PTP/IP camera on loopback. */
private class FakeCamera(val refuse: Boolean = false, val busy: Boolean = false, val probe: Boolean = false) : AutoCloseable {
    @Volatile var readyPolls = 0
    @Volatile var probeResponses = 0
    val server = ServerSocket(0)
    val port get() = server.localPort
    val bigObject = ByteArray(200_000) { (it % 251).toByte() }
    var receivedProp: ByteArray? = null
    @Volatile var eventOut: java.io.OutputStream? = null

    private val deviceInfo = PtpWriter().u16(100).u32(0xAL).u16(100).ptpString("Nikon").u16(0).also { w ->
        fun u16s(vararg v: Int) { w.u32(v.size); v.forEach { w.u16(it) } }
        u16s(OpCode.GET_DEVICE_INFO, OpCode.OPEN_SESSION, OpCode.GET_OBJECT, OpCode.SET_DEVICE_PROP_VALUE)
        u16s(); u16s(); u16s(); u16s()
        w.ptpString("Nikon Corporation").ptpString("D5300").ptpString("1").ptpString("1")
    }.toByteArray()

    init {
        thread(isDaemon = true) {
            val a = server.accept()
            serveCommand(a)
        }
    }

    private fun serveCommand(a: Socket) {
        val input = a.getInputStream(); val out = a.getOutputStream()
        PtpIpPacket.read(input)
        if (refuse) { PtpIpPacket.write(out, PtpIpPacket.InitFail(2)); return }
        PtpIpPacket.write(out, PtpIpPacket.InitCommandAck(7, ByteArray(16), "Cam"))
        val b = server.accept()
        PtpIpPacket.read(b.getInputStream())
        PtpIpPacket.write(b.getOutputStream(), PtpIpPacket.InitEventAck)
        eventOut = b.getOutputStream()
        try {
            while (true) {
                var pkt = PtpIpPacket.read(input)
                while (pkt == PtpIpPacket.ProbeResponse) { probeResponses++; pkt = PtpIpPacket.read(input) }
                val req = pkt as PtpIpPacket.OperationRequest
                val tid = req.transactionId
                if (probe) PtpIpPacket.write(out, PtpIpPacket.ProbeRequest)
                fun respond(data: ByteArray? = null) {
                    if (data != null) {
                        PtpIpPacket.write(out, PtpIpPacket.StartData(tid, data.size.toLong()))
                        data.asList().chunked(50_000).forEachIndexed { i, c ->
                            PtpIpPacket.write(out, PtpIpPacket.Data(tid, c.toByteArray(), i == (data.size - 1) / 50_000))
                        }
                    }
                    PtpIpPacket.write(out, PtpIpPacket.OperationResponse(ResponseCode.OK, tid, emptyList()))
                }
                when (req.opCode) {
                    OpCode.NIKON_DEVICE_READY -> {
                        readyPolls++
                        PtpIpPacket.write(out, PtpIpPacket.OperationResponse(if (busy) ResponseCode.DEVICE_BUSY else ResponseCode.OK, tid, emptyList()))
                    }
                    OpCode.GET_DEVICE_INFO -> respond(deviceInfo)
                    OpCode.GET_OBJECT -> respond(bigObject)
                    OpCode.SET_DEVICE_PROP_VALUE -> {
                        PtpIpPacket.read(input)
                        receivedProp = (PtpIpPacket.read(input) as PtpIpPacket.Data).payload
                        respond()
                    }
                    else -> respond()
                }
            }
        } catch (_: Exception) {}
    }

    override fun close() = server.close()
}

class PtpIpTransportTest {
    private val guid = ByteArray(16) { it.toByte() }

    @Test fun handshakeAndDownload() = runBlocking {
        FakeCamera().use { cam ->
            val client = PtpIpClient.connect(guid, "Test", "127.0.0.1", cam.port, keepAliveMs = 60_000)
            assertEquals("D5300", client.deviceInfo.model)

            val sunk = java.io.ByteArrayOutputStream()
            var lastTotal = 0L
            client.session.getObject(1) { chunk, offset, total -> assertEquals(sunk.size().toLong(), offset); lastTotal = total; sunk.write(chunk) }
            assertContentEquals(cam.bigObject, sunk.toByteArray())
            assertEquals(cam.bigObject.size.toLong(), lastTotal)
            assertContentEquals(cam.bigObject, client.session.getObject(1))

            client.session.setPropValue(DevicePropCode.EXPOSURE_INDEX, DataType.UINT16, 400L)
            assertEquals(listOf<Byte>(0x90.toByte(), 0x01), cam.receivedProp!!.toList())
            client.disconnect()
            assertEquals(ConnectionState.Disconnected, client.state.value)
        }
    }

    @Test fun receivesEvents() = runBlocking {
        FakeCamera().use { cam ->
            val client = PtpIpClient.connect(guid, "Test", "127.0.0.1", cam.port, keepAliveMs = 60_000)
            val pending = this.async(kotlinx.coroutines.Dispatchers.IO) { withTimeout(5_000) { client.events.first() } }
            kotlinx.coroutines.delay(200)
            PtpIpPacket.write(cam.eventOut!!, PtpIpPacket.Event(EventCode.OBJECT_ADDED, 0, listOf(42)))
            assertEquals(PtpEvent(EventCode.OBJECT_ADDED, listOf(42L)), pending.await())
            client.disconnect()
        }
    }

    @Test fun keepAliveSurvivesBusyCamera() = runBlocking {
        FakeCamera(busy = true).use { cam ->
            val client = PtpIpClient.connect(guid, "Test", "127.0.0.1", cam.port, keepAliveMs = 50)
            withTimeout(5_000) { while (cam.readyPolls < 4) kotlinx.coroutines.delay(20) }
            assertEquals(ConnectionState.Connected, client.state.value)
            client.disconnect()
        }
    }

    @Test fun answersProbeOnCommandSocket() = runBlocking {
        FakeCamera(probe = true).use { cam ->
            val client = PtpIpClient.connect(guid, "Test", "127.0.0.1", cam.port, keepAliveMs = 60_000)
            client.session.getObject(1)
            withTimeout(5_000) { while (cam.probeResponses < 2) kotlinx.coroutines.delay(20) }
            client.disconnect()
        }
    }

    @Test fun initFailThrows() = runBlocking {
        FakeCamera(refuse = true).use { cam ->
            val e = assertFailsWith<PtpInitException> { PtpIpClient.connect(guid, "Test", "127.0.0.1", cam.port) }
            assertEquals(2L, e.reason)
        }
    }

    @Test fun dropMovesToDisconnected() = runBlocking {
        val cam = FakeCamera()
        val client = PtpIpClient.connect(guid, "Test", "127.0.0.1", cam.port, keepAliveMs = 60_000)
        cam.eventOut!!.close() // camera side closes the event socket
        withTimeout(5_000) { client.state.first { it != ConnectionState.Connected } }
        cam.close()
    }
}
