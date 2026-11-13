package io.github.jaggedjax.nikonremote.ptp

/** USB still-image-class (PTP) container framing. All fields little-endian. */
object PtpUsb {
    const val HEADER_SIZE = 12
    const val NIKON_VENDOR_ID = 0x04B0
    const val CLASS_STILL_IMAGE = 6

    object Type {
        const val COMMAND = 1
        const val DATA = 2
        const val RESPONSE = 3
        const val EVENT = 4
    }

    class Container(val type: Int, val code: Int, val transactionId: Long, val payload: ByteArray)

    fun encode(type: Int, code: Int, tid: Long, payload: ByteArray = ByteArray(0)): ByteArray =
        PtpWriter(HEADER_SIZE + payload.size)
            .u32(HEADER_SIZE + payload.size).u16(type).u16(code).u32(tid).bytes(payload).toByteArray()

    fun encodeCommand(op: PtpOperation, tid: Long): ByteArray {
        val w = PtpWriter()
        op.params.forEach { w.u32(it) }
        return encode(Type.COMMAND, op.code, tid, w.toByteArray())
    }

    fun params(payload: ByteArray): List<Long> {
        val r = PtpReader(payload)
        return List(payload.size / 4) { r.u32() }
    }
}
