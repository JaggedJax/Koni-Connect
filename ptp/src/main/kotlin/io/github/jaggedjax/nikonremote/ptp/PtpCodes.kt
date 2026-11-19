package io.github.jaggedjax.nikonremote.ptp

/** Standard PTP (ISO 15740) operation codes plus the Nikon vendor extensions we use. */
object OpCode {
    const val GET_DEVICE_INFO = 0x1001
    const val OPEN_SESSION = 0x1002
    const val CLOSE_SESSION = 0x1003
    const val GET_STORAGE_IDS = 0x1004
    const val GET_STORAGE_INFO = 0x1005
    const val GET_NUM_OBJECTS = 0x1006
    const val GET_OBJECT_HANDLES = 0x1007
    const val GET_OBJECT_INFO = 0x1008
    const val GET_OBJECT = 0x1009
    const val GET_THUMB = 0x100A
    const val DELETE_OBJECT = 0x100B
    const val INITIATE_CAPTURE = 0x100E
    const val GET_DEVICE_PROP_DESC = 0x1014
    const val GET_DEVICE_PROP_VALUE = 0x1015
    const val SET_DEVICE_PROP_VALUE = 0x1016
    const val GET_PARTIAL_OBJECT = 0x101B
    const val GET_OBJECT_PROP_LIST = 0x9805 // MTP

    // Nikon
    const val NIKON_INITIATE_CAPTURE_REC_IN_SDRAM = 0x90C0
    const val NIKON_AF_DRIVE = 0x90C1
    const val NIKON_CHANGE_CAMERA_MODE = 0x90C2
    const val NIKON_GET_LARGE_THUMB = 0x90C4
    const val NIKON_CHECK_EVENT = 0x90C7
    const val NIKON_DEVICE_READY = 0x90C8
    const val NIKON_GET_VENDOR_PROP_CODES = 0x90CA
    const val NIKON_START_LIVE_VIEW = 0x9201
    const val NIKON_END_LIVE_VIEW = 0x9202
    const val NIKON_GET_LIVE_VIEW_IMG = 0x9203
    const val NIKON_CHANGE_AF_AREA = 0x9205
    const val NIKON_GET_TRANSFER_LIST = 0x9408
    const val NIKON_NOTIFY_FILE_ACQUISITION_START = 0x9409
    const val NIKON_NOTIFY_FILE_ACQUISITION_END = 0x940A
    const val NIKON_GET_PARTIAL_OBJECT_EX = 0x9431
}

object ResponseCode {
    const val OK = 0x2001
    const val GENERAL_ERROR = 0x2002
    const val SESSION_NOT_OPEN = 0x2003
    const val INVALID_TRANSACTION_ID = 0x2004
    const val OPERATION_NOT_SUPPORTED = 0x2005
    const val PARAMETER_NOT_SUPPORTED = 0x2006
    const val INCOMPLETE_TRANSFER = 0x2007
    const val INVALID_STORAGE_ID = 0x2008
    const val INVALID_OBJECT_HANDLE = 0x2009
    const val DEVICE_PROP_NOT_SUPPORTED = 0x200A
    const val STORE_FULL = 0x200C
    const val ACCESS_DENIED = 0x200F
    const val NO_THUMBNAIL_PRESENT = 0x2010
    const val DEVICE_BUSY = 0x2019
    const val SESSION_ALREADY_OPEN = 0x201E

    // Nikon
    const val NIKON_NO_TRANSFER_LIST = 0xA205
}

object EventCode {
    const val OBJECT_ADDED = 0x4002
    const val OBJECT_REMOVED = 0x4003
    const val STORE_ADDED = 0x4004
    const val STORE_REMOVED = 0x4005
    const val DEVICE_PROP_CHANGED = 0x4006
    const val STORE_FULL = 0x400A
    const val CAPTURE_COMPLETE = 0x400D

    // Nikon
    const val NIKON_OBJECT_ADDED_IN_SDRAM = 0xC101
    const val NIKON_CAPTURE_COMPLETE_REC_IN_SDRAM = 0xC102
}

object ObjectFormat {
    const val UNDEFINED = 0x3000 // Nikon reports NEF as this
    const val ASSOCIATION = 0x3001 // folder
    const val MOV = 0x300D
    const val EXIF_JPEG = 0x3801
}

object DevicePropCode {
    const val BATTERY_LEVEL = 0x5001
    const val WHITE_BALANCE = 0x5005
    const val F_NUMBER = 0x5007
    const val FOCUS_MODE = 0x500A
    const val EXPOSURE_TIME = 0x500D
    const val EXPOSURE_PROGRAM_MODE = 0x500E
    const val EXPOSURE_INDEX = 0x500F // ISO
    const val EXPOSURE_BIAS_COMPENSATION = 0x5010
}

/** Properties shown on the remote-shooting screen, in display order. */
val REMOTE_PROPS = listOf(
    DevicePropCode.EXPOSURE_PROGRAM_MODE,
    DevicePropCode.F_NUMBER,
    DevicePropCode.EXPOSURE_TIME,
    DevicePropCode.EXPOSURE_INDEX,
    DevicePropCode.EXPOSURE_BIAS_COMPENSATION,
    DevicePropCode.WHITE_BALANCE,
    DevicePropCode.FOCUS_MODE,
)
