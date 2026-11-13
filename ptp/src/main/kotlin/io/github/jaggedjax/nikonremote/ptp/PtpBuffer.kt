package io.github.jaggedjax.nikonremote.ptp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Little-endian writer for PTP datasets. */
class PtpWriter(initialSize: Int = 64) {
    private val out = ByteArrayOutputStream(initialSize)

    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { u8(v); u8(v ushr 8) }
    fun u32(v: Long) = apply { u16((v and 0xFFFF).toInt()); u16(((v ushr 16) and 0xFFFF).toInt()) }
    fun u32(v: Int) = u32(v.toLong() and 0xFFFFFFFFL)
    fun u64(v: Long) = apply { u32(v and 0xFFFFFFFFL); u32(v ushr 32) }
    fun bytes(b: ByteArray) = apply { out.write(b) }

    /** PTP string: u8 char count (incl. NUL), UTF-16LE chars, NUL. Empty string is a single 0 byte. */
    fun ptpString(s: String) = apply {
        if (s.isEmpty()) { u8(0); return@apply }
        require(s.length < 255) { "PTP string too long" }
        u8(s.length + 1)
        s.forEach { u16(it.code) }
        u16(0)
    }

    /** NUL-terminated UTF-16LE string (as used in PTP/IP init packets). */
    fun utf16z(s: String) = apply {
        s.forEach { u16(it.code) }
        u16(0)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
    val size: Int get() = out.size()
}

/** Little-endian reader for PTP datasets. */
class PtpReader(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
    private val buf: ByteBuffer = ByteBuffer.wrap(bytes, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN)

    val remaining: Int get() = buf.remaining()
    val position: Int get() = buf.position()

    fun u8(): Int = buf.get().toInt() and 0xFF
    fun u16(): Int = buf.short.toInt() and 0xFFFF
    fun u32(): Long = buf.int.toLong() and 0xFFFFFFFFL
    fun i32(): Int = buf.int
    fun u64(): Long = buf.long
    fun bytes(n: Int): ByteArray = ByteArray(n).also { buf.get(it) }
    fun rest(): ByteArray = bytes(remaining)
    fun skip(n: Int) { buf.position(buf.position() + n) }

    fun ptpString(): String {
        val count = u8()
        if (count == 0) return ""
        val sb = StringBuilder(count)
        repeat(count) { i ->
            val c = u16()
            if (i < count - 1 && c != 0) sb.append(c.toChar())
        }
        return sb.toString()
    }

    fun utf16z(): String {
        val sb = StringBuilder()
        while (remaining >= 2) {
            val c = u16()
            if (c == 0) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    fun u16Array(): IntArray = IntArray(u32().toInt()) { u16() }
    fun u32Array(): LongArray = LongArray(u32().toInt()) { u32() }
}
