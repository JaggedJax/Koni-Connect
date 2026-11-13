package io.github.jaggedjax.nikonremote.ptp

open class PtpException(message: String, cause: Throwable? = null) : Exception(message, cause)

class PtpResponseException(val code: Int, opCode: Int) :
    PtpException("Operation 0x%04X failed with response 0x%04X".format(opCode, code))

/** Camera refused the PTP/IP handshake (busy, or another client is connected). */
class PtpInitException(val reason: Long) : PtpException("Camera refused connection (InitFail reason $reason)")
