package io.github.jaggedjax.nikonremote.ptp

import kotlinx.coroutines.delay

/** Nikon vendor-extension helpers on top of a [PtpSession]. */
class NikonCamera(val session: PtpSession) {

    /** Polls DeviceReady (0x90C8) until the camera stops reporting busy. */
    suspend fun deviceReady(retries: Int = 50, delayMs: Long = 100) {
        repeat(retries) {
            val res = session.transactRaw(PtpOperation(OpCode.NIKON_DEVICE_READY))
            when (res.responseCode) {
                ResponseCode.OK -> return
                ResponseCode.DEVICE_BUSY -> delay(delayMs)
                else -> throw PtpResponseException(res.responseCode, OpCode.NIKON_DEVICE_READY)
            }
        }
        throw PtpException("Camera still busy after $retries polls")
    }

    /** Polls CheckEvent (0x90C7): u16 count, then count × (u16 code, u32 param). */
    suspend fun checkEvents(): List<PtpEvent> {
        val data = session.transact(OpCode.NIKON_CHECK_EVENT).data ?: return emptyList()
        if (data.size < 2) return emptyList()
        val r = PtpReader(data)
        return List(r.u16()) { PtpEvent(r.u16(), listOf(r.u32())) }
    }

    /** Larger preview JPEG than GetThumb (0x90C4) (verify on D5300). */
    suspend fun getLargeThumb(handle: Long): ByteArray =
        session.transact(OpCode.NIKON_GET_LARGE_THUMB, handle).data
            ?: throw PtpException("GetLargeThumb returned no data")

    /** Starts live view and waits until the camera is ready to serve frames. */
    suspend fun startLiveView() {
        session.transact(OpCode.NIKON_START_LIVE_VIEW)
        deviceReady()
    }

    suspend fun endLiveView() { session.transact(OpCode.NIKON_END_LIVE_VIEW) }

    /** One live-view frame as JPEG bytes (Nikon's header stripped), or null while the camera has none ready. */
    suspend fun getLiveViewFrame(): ByteArray? {
        val res = session.transactRaw(PtpOperation(OpCode.NIKON_GET_LIVE_VIEW_IMG))
        if (res.responseCode == ResponseCode.DEVICE_BUSY) return null
        if (res.responseCode != ResponseCode.OK) throw PtpResponseException(res.responseCode, OpCode.NIKON_GET_LIVE_VIEW_IMG)
        return res.data?.let(LiveViewFrame::jpeg)
    }

    /** Moves the AF area to ([x], [y]) in live-view image pixels (verify coordinate space on device). */
    suspend fun changeAfArea(x: Int, y: Int) {
        session.transact(OpCode.NIKON_CHANGE_AF_AREA, x.toLong(), y.toLong())
    }

    /** Captures to camera SDRAM (0x90C0); the image arrives via an SDRAM object-added event. */
    suspend fun captureToSdram() {
        session.transact(OpCode.NIKON_INITIATE_CAPTURE_REC_IN_SDRAM, 0xFFFFFFFFL)
    }

    /** Shoots to the memory card (InitiateCapture 0,0) and waits until the camera is ready again. */
    suspend fun captureToCard() {
        session.transact(OpCode.INITIATE_CAPTURE, 0, 0)
        deviceReady(retries = 200)
    }

    /** Runs AfDrive; false when the camera could not focus. */
    suspend fun autofocus(): Boolean {
        val res = session.transactRaw(PtpOperation(OpCode.NIKON_AF_DRIVE))
        if (res.responseCode != ResponseCode.OK) return false
        return try {
            deviceReady()
            true
        } catch (e: PtpResponseException) {
            false
        }
    }
}
