package com.wswapps.koniconnect.ptp

object DataType {
    const val INT8 = 0x0001
    const val UINT8 = 0x0002
    const val INT16 = 0x0003
    const val UINT16 = 0x0004
    const val INT32 = 0x0005
    const val UINT32 = 0x0006
    const val INT64 = 0x0007
    const val UINT64 = 0x0008
    const val INT128 = 0x0009
    const val UINT128 = 0x000A
    /** Array types are the scalar type with this bit set. */
    const val ARRAY = 0x4000
    const val STRING = 0xFFFF
}

/**
 * Reads a value of [dataType]: integers as [Long], 128-bit integers as their 16 raw bytes, strings as [String],
 * arrays as a [List] of their elements.
 */
fun PtpReader.readValue(dataType: Int): Any = when (dataType) {
    DataType.INT8 -> u8().toByte().toLong()
    DataType.UINT8 -> u8().toLong()
    DataType.INT16 -> u16().toShort().toLong()
    DataType.UINT16 -> u16().toLong()
    DataType.INT32 -> i32().toLong()
    DataType.UINT32 -> u32()
    DataType.INT64, DataType.UINT64 -> u64()
    DataType.INT128, DataType.UINT128 -> bytes(16)
    DataType.STRING -> ptpString()
    else -> if (dataType and DataType.ARRAY != 0 && dataType != DataType.STRING && (dataType xor DataType.ARRAY) in DataType.INT8..DataType.UINT128) {
        val n = u32()
        if (n > remaining) throw PtpException("Array of $n elements in $remaining bytes")
        List(n.toInt()) { readValue(dataType xor DataType.ARRAY) }
    } else {
        throw PtpException("Unsupported data type 0x%04X".format(dataType))
    }
}

/** Encodes a scalar value for SetDevicePropValue. */
fun PtpWriter.writeValue(dataType: Int, value: Any) = apply {
    if (dataType == DataType.STRING) { ptpString(value as String); return@apply }
    val n = (value as Number).toLong()
    when (dataType) {
        DataType.INT8, DataType.UINT8 -> u8(n.toInt())
        DataType.INT16, DataType.UINT16 -> u16(n.toInt())
        DataType.INT32, DataType.UINT32 -> u32(n)
        DataType.INT64, DataType.UINT64 -> u64(n)
        else -> throw PtpException("Unsupported data type 0x%04X".format(dataType))
    }
}

data class DeviceInfo(
    val standardVersion: Int,
    val vendorExtensionId: Long,
    val vendorExtensionVersion: Int,
    val vendorExtensionDesc: String,
    val functionalMode: Int,
    val operationsSupported: Set<Int>,
    val eventsSupported: Set<Int>,
    val propertiesSupported: Set<Int>,
    val captureFormats: Set<Int>,
    val imageFormats: Set<Int>,
    val manufacturer: String,
    val model: String,
    val deviceVersion: String,
    val serialNumber: String,
) {
    fun supports(opCode: Int) = opCode in operationsSupported

    companion object {
        fun parse(r: PtpReader) = DeviceInfo(
            standardVersion = r.u16(),
            vendorExtensionId = r.u32(),
            vendorExtensionVersion = r.u16(),
            vendorExtensionDesc = r.ptpString(),
            functionalMode = r.u16(),
            operationsSupported = r.u16Array().toSet(),
            eventsSupported = r.u16Array().toSet(),
            propertiesSupported = r.u16Array().toSet(),
            captureFormats = r.u16Array().toSet(),
            imageFormats = r.u16Array().toSet(),
            manufacturer = r.ptpString(),
            model = r.ptpString(),
            deviceVersion = r.ptpString(),
            serialNumber = r.ptpString(),
        )
    }
}

data class StorageInfo(
    val storageType: Int,
    val filesystemType: Int,
    val accessCapability: Int,
    val maxCapacity: Long,
    val freeSpace: Long,
    val freeImages: Long,
    val description: String,
    val volumeLabel: String,
) {
    companion object {
        fun parse(r: PtpReader) = StorageInfo(
            storageType = r.u16(),
            filesystemType = r.u16(),
            accessCapability = r.u16(),
            maxCapacity = r.u64(),
            freeSpace = r.u64(),
            freeImages = r.u32(),
            description = r.ptpString(),
            volumeLabel = r.ptpString(),
        )
    }
}

data class ObjectInfo(
    val storageId: Long,
    val format: Int,
    val protectionStatus: Int,
    val compressedSize: Long,
    val thumbFormat: Int,
    val thumbCompressedSize: Long,
    val thumbWidth: Long,
    val thumbHeight: Long,
    val imageWidth: Long,
    val imageHeight: Long,
    val imageBitDepth: Long,
    val parentObject: Long,
    val associationType: Int,
    val associationDesc: Long,
    val sequenceNumber: Long,
    val filename: String,
    val captureDate: String,
    val modificationDate: String,
    val keywords: String,
) {
    val isFolder: Boolean get() = format == ObjectFormat.ASSOCIATION

    companion object {
        fun parse(r: PtpReader) = ObjectInfo(
            storageId = r.u32(),
            format = r.u16(),
            protectionStatus = r.u16(),
            compressedSize = r.u32(),
            thumbFormat = r.u16(),
            thumbCompressedSize = r.u32(),
            thumbWidth = r.u32(),
            thumbHeight = r.u32(),
            imageWidth = r.u32(),
            imageHeight = r.u32(),
            imageBitDepth = r.u32(),
            parentObject = r.u32(),
            associationType = r.u16(),
            associationDesc = r.u32(),
            sequenceNumber = r.u32(),
            filename = r.ptpString(),
            captureDate = r.ptpString(),
            modificationDate = r.ptpString(),
            keywords = r.ptpString(),
        )
    }
}

sealed class PropForm {
    data class Range(val min: Any, val max: Any, val step: Any) : PropForm()
    data class Enumeration(val values: List<Any>) : PropForm()
}

data class DevicePropDesc(
    val code: Int,
    val dataType: Int,
    val writable: Boolean,
    val factoryDefault: Any,
    val currentValue: Any,
    val form: PropForm?,
) {
    companion object {
        fun parse(r: PtpReader): DevicePropDesc {
            val code = r.u16()
            val type = r.u16()
            val writable = r.u8() == 1
            val default = r.readValue(type)
            val current = r.readValue(type)
            val form = when (r.u8()) {
                1 -> PropForm.Range(r.readValue(type), r.readValue(type), r.readValue(type))
                2 -> PropForm.Enumeration(List(r.u16()) { r.readValue(type) })
                else -> null
            }
            return DevicePropDesc(code, type, writable, default, current, form)
        }
    }
}
