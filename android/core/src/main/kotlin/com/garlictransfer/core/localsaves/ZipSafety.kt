package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.util.leReader
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

// java.util.zip on Android does not expose Unix file types. Read only the central
// attributes before opening the ZIP, so a link is rejected even on older Android.
internal fun checkZipDirectory(file: File, remaining: Int) {
    RandomAccessFile(file, "r").use { zip ->
        fun invalid(): Nothing = throw DtException("Invalid or unsupported ZIP directory")
        fun read(pos: Long, count: Int): ByteBuffer {
            if (pos < 0 || pos > zip.length() - count) invalid()
            zip.seek(pos)
            return leReader(ByteArray(count).also { zip.readFully(it) })
        }
        fun ByteBuffer.u16(i: Int) = getShort(i).toInt() and 0xffff
        fun ByteBuffer.u32(i: Int) = getInt(i).toLong() and 0xffffffffL

        val length = minOf(zip.length(), 65535L + 22L).toInt()
        val tail = read(zip.length() - length, length)
        val end = (length - 22 downTo 0).firstOrNull {
            tail.getInt(it) == 0x06054b50 && it + 22 + tail.u16(it + 20) == length
        } ?: invalid()
        if (tail.getInt(end + 4) != 0) invalid()
        var count = tail.u16(end + 10).toLong()
        var size = tail.u32(end + 12)
        var start = tail.u32(end + 16)
        var limit = zip.length() - length + end
        if (count == 65535L || size == 0xffffffffL || start == 0xffffffffL) {
            val locator = read(limit - 20, 20)
            if (locator.getInt(0) != 0x07064b50 || locator.getInt(16) != 1) invalid()
            limit = locator.getLong(8)
            val extended = read(limit, 56)
            if (extended.getInt(0) != 0x06064b50 || extended.getLong(16) != 0L) invalid()
            count = extended.getLong(32)
            size = extended.getLong(40)
            start = extended.getLong(48)
        }
        if (count !in 1L..remaining.toLong() || start < 0 || size !in 46L..16777216L || start != limit - size) invalid()
        var offset = start
        repeat(count.toInt()) {
            val header = read(offset, 46)
            if (header.getInt(0) != 0x02014b50) invalid()
            val mode = header.u16(40) and 0xf000
            if (mode !in setOf(0, 0x4000, 0x8000) || header.u16(38) and 0x400 != 0) {
                throw DtException("ZIP links and special files are not supported")
            }
            if (header.u16(8) and 1 != 0 || header.u16(10) !in setOf(0, 8)) {
                throw DtException("Only ordinary ZIP archives without a password are supported")
            }
            offset += 46 + header.u16(28) + header.u16(30) + header.u16(32)
        }
        if (offset != limit) invalid()
    }
}
