package com.garlictransfer.core.localsaves

import com.garlictransfer.core.gfp5.Gfp5
import com.garlictransfer.core.metadata.PayloadFile
import com.garlictransfer.core.util.hexToBytes
import com.garlictransfer.core.util.leReader
import com.garlictransfer.core.util.toHex
import java.io.File
import java.io.RandomAccessFile

enum class SaveFormat { ENCRYPTED, READABLE, UNKNOWN, INCOMPLETE }
enum class SlotKind { MANUAL, AUTO, PLAYER, SETTINGS }
enum class TimeSource { CONSOLE, TRANSFER, BACKUP, GAME }

data class SaveTime(val seconds: Long, val source: TimeSource)

internal fun PayloadFile.displayTime(): SaveTime? {
    replacementTime?.let {
        return if (it in 1577836800L..4102444799L) SaveTime(it, TimeSource.BACKUP) else null
    }
    val raw = runCatching { Gfp5.parse(header.hexToBytes()) }.getOrNull() ?: return null
    val source = if (downloadedSha256 == sha256 && sha256.length == 64) TimeSource.CONSOLE else TimeSource.TRANSFER
    return raw.modifiedSeconds?.takeIf { raw.path == path && raw.size == size }?.let { SaveTime(it, source) }
}

data class SaveInfo(
    val subtitle: String?, val seconds: Long?, val titleId: String?,
    /** Kept in SFO byte order for a same-account job. Never guess it from a local console user ID. */
    internal val accountInFile: String? = null,
) {
    companion object {
        private val manual = Regex("sdimg_SAVEDATASARC00(?:0[0-9]|1[0-4])")

        fun slot(title: String, name: String): SlotKind? {
            if (title != "PPSA01547") return null
            return when (name) {
                "sdimg_sce_sdmemory" -> SlotKind.AUTO
                "sdimg_SAVEDATAPlayer" -> SlotKind.PLAYER
                "sdimg_SAVEDATASettingsProfileSettings" -> SlotKind.SETTINGS
                else -> if (manual.matches(name)) SlotKind.MANUAL else null
            }
        }

        // Same PS5 signature as the desktop platform detector. A filename alone is not evidence.
        fun format(file: File): SaveFormat {
            if (!file.isFile || file.length() == 0L) return SaveFormat.INCOMPLETE
            if (file.length() >= 0x808) {
                RandomAccessFile(file, "r").use { input ->
                    if (input.read() != 1) {
                        input.seek(0x800)
                        val tag = ByteArray(8)
                        input.readFully(tag)
                        if (tag.contentEquals("pfsSKKey".toByteArray())) return SaveFormat.ENCRYPTED
                    }
                }
            }
            if (file.name.equals("param.sfo", true)) {
                return if (readSfo(file) != null) SaveFormat.READABLE else SaveFormat.INCOMPLETE
            }
            return SaveFormat.UNKNOWN
        }

        /** Read metadata from an already accessible PSF directory. */
        fun readSfo(file: File): SaveInfo? {
            if (!file.isFile || file.length() !in 20L..1048576L) return null
            val bytes = file.readBytes()
            if (bytes.size < 20) return null
            val data = leReader(bytes)
            if (data.int != 0x46535000) return null
            val keys = data.getInt(8)
            val values = data.getInt(12)
            val count = data.getInt(16)
            if (keys !in 20..bytes.size || values !in keys..bytes.size || count !in 1..((keys - 20) / 16)) return null
            fun text(start: Int, end: Int): String {
                var stop = start
                while (stop < end && bytes[stop] != 0.toByte()) stop++
                return String(bytes, start, stop - start, Charsets.UTF_8).trim().take(256)
            }
            var subtitle: String? = null
            var seconds: Long? = null
            var title: String? = null
            var account: String? = null
            val fields = mutableSetOf<String>()
            repeat(count) { i ->
                val index = 20 + 16 * i
                val key = keys + (data.getShort(index).toInt() and 0xffff)
                val length = data.getInt(index + 4)
                val start = values + data.getInt(index + 12)
                if (key !in keys until values || start !in values..bytes.size || length !in 0..(bytes.size - start)) return null
                val name = text(key, minOf(key + 64, values))
                if (!fields.add(name)) return null
                when (name) {
                    "ACCOUNT_ID" -> if (length == 8) account = bytes.copyOfRange(start, start + 8).toHex()
                    "SUBTITLE" -> subtitle = text(start, start + length).ifBlank { null }
                    "TITLE_ID" -> title = text(start, start + length).ifBlank { null }
                    "PARAMS" -> if (length >= 0x70) seconds = data.getLong(start + 0x68).takeIf { it in 1577836800L..4102444799L }
                }
            }
            return SaveInfo(subtitle, seconds, title, account).takeIf { subtitle != null || seconds != null || title != null }
        }
    }
}
