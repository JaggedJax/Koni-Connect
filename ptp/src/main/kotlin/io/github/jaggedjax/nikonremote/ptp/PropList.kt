package io.github.jaggedjax.nikonremote.ptp

/** One object's properties from a GetObjectPropList reply (MTP object property codes). */
class ObjectProps(val handle: Long) {
    var storageId: Long? = null
    var format: Int = 0
    var size: Long? = null
    var filename: String? = null
    var captureDate: String? = null
    var width: Long? = null
    var height: Long? = null
}

object PropList {
    const val ALL = 0xFFFFFFFFL
    const val DEPTH_ALL = 0xFFFFFFFFL

    private const val STORAGE_ID = 0xDC01
    private const val FORMAT = 0xDC02
    private const val SIZE = 0xDC04
    private const val FILE_NAME = 0xDC07
    private const val DATE_CREATED = 0xDC08
    private const val WIDTH = 0xDC87
    private const val HEIGHT = 0xDC88

    /** Parses `u32 count` followed by (handle, propCode, dataType, value) elements; unknown properties are skipped. */
    fun parse(data: ByteArray): List<ObjectProps> {
        val r = PtpReader(data)
        val count = r.u32()
        val byHandle = LinkedHashMap<Long, ObjectProps>()
        for (i in 0 until count) {
            val handle = r.u32()
            val code = r.u16()
            val value = r.readValue(r.u16())
            val p = byHandle.getOrPut(handle) { ObjectProps(handle) }
            val n = (value as? Number)?.toLong()
            when (code) {
                STORAGE_ID -> p.storageId = n
                FORMAT -> p.format = n?.toInt() ?: 0
                SIZE -> p.size = n
                FILE_NAME -> p.filename = value as? String
                DATE_CREATED -> p.captureDate = value as? String
                WIDTH -> p.width = n
                HEIGHT -> p.height = n
            }
        }
        return byHandle.values.toList()
    }
}
