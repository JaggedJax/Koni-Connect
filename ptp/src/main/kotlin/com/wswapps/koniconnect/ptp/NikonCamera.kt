package com.wswapps.koniconnect.ptp

import kotlinx.coroutines.delay

/** Nikon vendor-extension helpers on top of a [PtpSession]. */
class NikonCamera(val session: PtpSession) {

    /** Response code of a GetTransferList refusal; once set the list is not asked for again this session. */
    @Volatile
    var transferListRefused: Int? = null
        private set

    /**
     * Handles of the pictures marked on the camera with "Select to send to smart device" (0x9408).
     * Empty when nothing is marked or the camera refuses; only a transport error throws.
     */
    suspend fun getTransferList(): List<Long> {
        if (transferListRefused != null) return emptyList()
        val res = try {
            session.transact(OpCode.NIKON_GET_TRANSFER_LIST)
        } catch (e: PtpResponseException) {
            if (e.code != ResponseCode.NIKON_NO_TRANSFER_LIST && e.code != ResponseCode.DEVICE_BUSY) transferListRefused = e.code
            return emptyList()
        }
        val data = res.data ?: return emptyList()
        if (data.size < 4) return emptyList()
        return PtpReader(data).u32Array().toList()
    }

    /** Tells the camera a listed object is about to be downloaded (0x9409). */
    suspend fun notifyAcquisitionStart(handle: Long) {
        session.transact(OpCode.NIKON_NOTIFY_FILE_ACQUISITION_START, handle)
    }

    /** Tells the camera a listed object was saved (0x940A); this clears its mark. */
    suspend fun notifyAcquisitionEnd(handle: Long) {
        session.transact(OpCode.NIKON_NOTIFY_FILE_ACQUISITION_END, handle)
    }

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

    /** Repeats an operation the camera turned away as busy (so it did not run) for up to [waitMs]; returns the last result. */
    private suspend fun retryWhileBusy(op: PtpOperation, waitMs: Long = BUSY_WAIT_MS): PtpResult {
        var waited = 0L
        while (true) {
            val res = session.transactRaw(op)
            if (res.responseCode != ResponseCode.DEVICE_BUSY || waited >= waitMs) return res
            delay(BUSY_POLL_MS)
            waited += BUSY_POLL_MS
        }
    }

    private fun PtpResult.orThrow(op: Int) {
        if (responseCode == ResponseCode.OK) return
        PtpSession.logger?.invoke("PTP op 0x%04X failed, response 0x%04X".format(op, responseCode))
        throw PtpResponseException(responseCode, op)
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
        retryWhileBusy(PtpOperation(OpCode.NIKON_START_LIVE_VIEW)).orThrow(OpCode.NIKON_START_LIVE_VIEW)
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

    /** Shoots to the memory card (InitiateCapture 0,0), waiting up to [busyWaitMs] for a busy camera, until it is ready again. */
    suspend fun captureToCard(busyWaitMs: Long = BUSY_WAIT_MS) {
        retryWhileBusy(PtpOperation(OpCode.INITIATE_CAPTURE, listOf(0, 0)), busyWaitMs).orThrow(OpCode.INITIATE_CAPTURE)
        deviceReady(retries = 200)
    }

    /** Runs AfDrive; false when the camera could not focus. */
    suspend fun autofocus(): Boolean {
        val res = retryWhileBusy(PtpOperation(OpCode.NIKON_AF_DRIVE))
        if (res.responseCode != ResponseCode.OK) return false
        return try {
            deviceReady()
            true
        } catch (e: PtpResponseException) {
            false
        }
    }

    private companion object {
        const val BUSY_WAIT_MS = 5_000L
        const val BUSY_POLL_MS = 200L
    }
}
