package com.garlictransfer.core.localsaves

import com.garlictransfer.core.DtException
import com.garlictransfer.core.gfp5.Gfp5
import com.garlictransfer.core.metadata.EntryManifest
import com.garlictransfer.core.metadata.PayloadFile
import com.garlictransfer.core.metadata.parseJsonObjectFile
import com.garlictransfer.core.metadata.sha256Hex
import com.garlictransfer.core.metadata.toEntryJsonObject
import com.garlictransfer.core.metadata.toJson
import com.garlictransfer.core.util.hexToBytes
import com.garlictransfer.core.util.leReader
import com.garlictransfer.core.util.toHex
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

internal const val GTA = "PPSA01547"
internal const val OWNER = "138c0dbf"
internal const val SECONDS = 1798743200L
internal val slots = (0..14).map { "sdimg_SAVEDATASARC" + it.toString().padStart(4, '0') } +
    listOf("sdimg_sce_sdmemory", "sdimg_SAVEDATAPlayer", "sdimg_SAVEDATASettingsProfileSettings")

internal fun image(seed: Int, bytes: Int = 4096) = ByteArray(bytes).apply {
    this[24] = seed.toByte()
    "pfsSKKey".toByteArray().copyInto(this, 0x800)
}

internal fun fixture(dir: File, id: Long = 15, names: List<String> = slots, title: String = GTA, user: String = OWNER): File {
    val folder = File(dir, "$id").apply { mkdirs() }
    val files = names.mapIndexed { n, name ->
        val data = image(n)
        val path = "/user/home/$user/savedata_prospero/$title/$name"
        val header = Gfp5.build(id, data.size.toLong(), path)
        leReader(header).putLong(0xD0, SECONDS + n)
        File(folder, name).writeBytes(data)
        PayloadFile(path, name, data.size.toLong(), sha256Hex(data), header.toHex())
    }
    val manifest = EntryManifest(id, files.toMutableList(), Gfp5.finalHeader(id).toHex())
    File(folder, "manifest.json").writeText(manifest.toJson().replace("\"path\":", "\"custom\": true, \"path\":"))
    val root = File(dir, "manifest.json")
    val old = if (root.exists()) parseJsonObjectFile(root) else emptyMap()
    val entry = JsonObject(manifest.toEntryJsonObject() + ("future" to JsonPrimitive(true)))
    root.writeText(JsonObject(old + ("$id" to entry)).toString())
    return dir
}

class SaveLibraryTest {
    @TempDir lateinit var root: File
    private val assets by lazy { fixture(File(root, "test-console")) }
    private val game = Game(OWNER, GTA)
    private val keys = slots.map { SaveKey(15, it) }.toSet()
    private val key = SaveKey(15, slots[3])
    private fun input(index: Int, value: Int = 90) =
        IncomingSave.raw(File(root, slots[index]).apply { writeBytes(image(value)) })
    private fun hashes() = LocalSaves.inventory(assets).first().files.associate { it.file to it.sha256 }

    @Test fun `GTA slot classification is restricted to confirmed titles and raw numbers`() {
        val entry = LocalSaves.inventory(assets).single()
        assertEquals(15, entry.files.count { it.slot == SlotKind.MANUAL })
        assertEquals(1, entry.files.count { it.slot == SlotKind.AUTO })
        assertEquals(2, entry.files.count { it.isProtected })
        assertTrue(entry.files.all { it.format == SaveFormat.ENCRYPTED })
        assertEquals(SaveTime(SECONDS + 3, TimeSource.TRANSFER), entry.files[3].time)
        assertNull(SaveInfo.slot("PPSA11111", slots[0]))
        assertNull(SaveInfo.slot(GTA, "sdimg_SAVEDATASARC0015"))
        val item = LocalSaves.checked(assets, 15).files[3]
        assertEquals(TimeSource.TRANSFER, item.displayTime()?.source)
        val fresh = item.copy(downloadedSha256 = item.sha256)
        assertEquals(TimeSource.CONSOLE, fresh.displayTime()?.source)
        assertNull(fresh.copy(replacementTime = 0).displayTime())
        val raw = Gfp5.build(15, 42, "file")
        for (bad in listOf(-1L, 0L, 1577836799L, 4102444800L, Long.MAX_VALUE)) {
            leReader(raw).putLong(0xD0, bad)
            assertNull(Gfp5.parse(raw).modifiedSeconds)
        }
        leReader(raw).putLong(0xD0, SECONDS)
        raw[274] = 1
        assertNull(Gfp5.parse(raw).modifiedSeconds)
        val fake = File(root, slots[0]).apply { writeText("not an image") }
        assertEquals(SaveFormat.UNKNOWN, SaveInfo.format(fake))
        fake.writeBytes(image(3).apply { this[0] = 1 })
        assertEquals(SaveFormat.UNKNOWN, SaveInfo.format(fake))
    }

    @Test fun `one changed slot preserves 17 hashes and custom JSON without inheriting the old time`() {
        val old = hashes()
        val plan = SaveReplacements.preview(assets, setOf(key), listOf(input(3))).single()
        assertEquals(17, plan.retained(false))
        val backup = SaveReplacements.commit(assets, plan)
        assertEquals(old - key.file, hashes() - key.file)
        assertEquals(sha256Hex(image(90)), hashes().getValue(key.file))
        assertNull(LocalSaves.inventory(assets).single().files[3].time)
        val header = LocalSaves.checked(assets, 15).files[3].header.hexToBytes()
        assertEquals(SECONDS + 3, Gfp5.parse(header).modifiedSeconds)
        assertTrue(File(assets, "15/manifest.json").readText().contains("\"custom\""))
        assertTrue(File(assets, "manifest.json").readText().contains("\"future\""))
        val undo = SaveReplacements.previewBackup(assets, backup)
        SaveReplacements.commit(assets, undo)
        assertEquals(old, hashes())
        assertEquals(SaveTime(SECONDS + 3, TimeSource.BACKUP), LocalSaves.inventory(assets).single().files[3].time)
    }

    @Test fun `whole game matches by identity and keeps target only player and settings files`() {
        val old = hashes()
        val inputs = listOf(input(17), input(5), input(16), input(2))
        val plan = SaveReplacements.preview(assets, keys, inputs, merge = true).single()
        assertTrue(plan.includesProtected)
        assertEquals(2, plan.selected(false).size)
        SaveReplacements.commit(assets, plan)
        assertEquals(old - slots[5] - slots[2], hashes() - slots[5] - slots[2])
        val protected = SaveReplacements.preview(assets, keys, inputs, merge = true).single()
        assertThrows(DtException::class.java) { SaveReplacements.commit(assets, protected) }
        SaveReplacements.commit(assets, protected, includeProtected = true)
        assertEquals(sha256Hex(image(90)), hashes().getValue(slots[17]))
    }

    @Test fun `duplicate ambiguous missing and mismatched input stops before changes`() {
        val original = hashes()
        val incoming = input(3)
        for (bad in listOf(incoming.copy(title = "PPSA99999"), incoming.copy(owner = "12345678"),
            incoming.copy(entryId = 2), incoming.copy(consolePath = "/other"), incoming.copy(originProfile = "other"),
            incoming.copy(relativePath = "$GTA/another/${incoming.filename}"))) {
            assertThrows(DtException::class.java) { SaveReplacements.preview(assets, setOf(key), listOf(bad)) }
        }
        assertThrows(DtException::class.java) { SaveReplacements.preview(assets, setOf(key), listOf(incoming, incoming)) }
        assertThrows(DtException::class.java) { SaveReplacements.preview(assets, keys, listOf(incoming)) }
        fixture(assets, 17, listOf(slots[3]))
        assertThrows(DtException::class.java) { SaveReplacements.preview(assets, setOf(key), listOf(incoming)) }
        assertEquals(original, hashes())
    }

    @Test fun `out of space cancellation and stale input never replace the original`() {
        val original = hashes()
        val incoming = input(3)
        val plan = SaveReplacements.preview(assets, setOf(key), listOf(incoming)).single()
        assertThrows(DtException::class.java) { SaveReplacements.commitChecked(assets, plan, false, 0, {}) {} }
        assertThrows(CancellationException::class.java) {
            SaveReplacements.commit(assets, plan) { throw CancellationException() }
        }
        incoming.source.writeBytes(image(94))
        assertThrows(DtException::class.java) { SaveReplacements.commit(assets, plan) }
        assertEquals(original, hashes())
        assertTrue(SaveReplacements.backups(assets, game).isEmpty())
    }

    @Test fun `exception during manifest switching rolls back and process death recovers on next open`() {
        val original = hashes()
        val rootBytes = File(assets, "manifest.json").readBytes()
        val localBytes = File(assets, "15/manifest.json").readBytes()
        val plan = SaveReplacements.preview(assets, keys, listOf(input(4), input(3)), merge = true).single()
        assertThrows(IOException::class.java) {
            SaveReplacements.commitChecked(assets, plan, false, Long.MAX_VALUE, {}) { if (it == 2) throw IOException("write") }
        }
        assertEquals(original, hashes())
        // A process death does not run the exception handler.
        class Death : Error()
        assertThrows(Death::class.java) {
            SaveReplacements.commitChecked(assets, plan, false, Long.MAX_VALUE, {}) { if (it == 3) throw Death() }
        }
        assertTrue(File(assets, ".save-transaction/switch.json").exists())
        assertEquals(original, hashes())
        assertArrayEquals(rootBytes, File(assets, "manifest.json").readBytes())
        assertArrayEquals(localBytes, File(assets, "15/manifest.json").readBytes())
        assertFalse(File(assets, ".save-transaction").exists())
    }

    @Test fun `pinning keeps additional recovery copies while rolling backups stay bounded`() {
        repeat(5) {
            val plan = SaveReplacements.preview(assets, setOf(key), listOf(input(3, it + 50))).single()
            val result = SaveReplacements.commit(assets, plan)
            if (it == 0) SaveReplacements.pin(assets, result, true)
        }
        val copies = SaveReplacements.backups(assets, game)
        assertEquals(4, copies.size)
        assertEquals(1, copies.count { it.pinned })
    }

    @Test fun `a stale detail manifest blocks writes even when the root is intact`() {
        val local = File(assets, "15/manifest.json")
        local.writeText(local.readText().replace(slots[4], "wrong"))
        assertFalse(LocalSaves.inventory(assets).single().complete)
        assertThrows(DtException::class.java) { SaveReplacements.preview(assets, setOf(key), listOf(input(3))) }
        assertArrayEquals(image(3), File(assets, "15/${key.file}").readBytes())
    }

    @Test fun `one commit can replace two entries while leaving a different owner untouched`() {
        fixture(assets, 19, listOf("second-slot"))
        fixture(assets, 20, listOf("different-owner"), user = "11223344")
        val second = IncomingSave.raw(File(root, "second-slot").apply { writeBytes(image(45)) })
        val plan = SaveReplacements.preview(assets, setOf(key, SaveKey(19, "second-slot")), listOf(input(3), second)).single()
        assertEquals(2, plan.originals.size)
        val backup = SaveReplacements.commit(assets, plan)
        assertArrayEquals(image(45), File(assets, "19/second-slot").readBytes())
        assertArrayEquals(image(0), File(assets, "20/different-owner").readBytes())
        val revert = SaveReplacements.previewBackup(assets, backup)
        SaveReplacements.commit(assets, revert)
        assertArrayEquals(image(0), File(assets, "19/second-slot").readBytes())
        assertArrayEquals(image(3), File(assets, "15/${key.file}").readBytes())
    }

    @Test fun `missing image and same size corruption are isolated from other games`() {
        fixture(assets, 92, listOf("other"), "PPSA10000")
        File(assets, "15/${slots[0]}").writeBytes(image(92))
        assertFalse(LocalSaves.inventory(assets).first().complete)
        File(assets, "15/${slots[0]}").delete()
        val inventory = LocalSaves.inventory(assets)
        assertFalse(inventory.first().complete)
        assertTrue(inventory.last().complete)
        assertThrows(DtException::class.java) { SaveReplacements.preview(assets, setOf(key), listOf(input(3))) }
    }
}
