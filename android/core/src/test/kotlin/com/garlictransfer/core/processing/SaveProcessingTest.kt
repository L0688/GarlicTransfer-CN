package com.garlictransfer.core.processing

import com.garlictransfer.core.localsaves.GTA
import com.garlictransfer.core.localsaves.IncomingSave
import com.garlictransfer.core.localsaves.OWNER
import com.garlictransfer.core.localsaves.SaveException
import com.garlictransfer.core.localsaves.SaveFormat
import com.garlictransfer.core.localsaves.SaveImports
import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.SaveKey
import com.garlictransfer.core.localsaves.SaveReplacements
import com.garlictransfer.core.localsaves.editable
import com.garlictransfer.core.localsaves.fixture
import com.garlictransfer.core.localsaves.image
import com.garlictransfer.core.localsaves.replaceImport
import com.garlictransfer.core.localsaves.slots
import com.garlictransfer.core.localsaves.stageDownloaded
import com.garlictransfer.core.util.leReader
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SaveProcessingTest {
    @TempDir lateinit var root: File
    private val library by lazy { SaveImports(File(root, "imports")) }
    private val name = slots[3]
    private val accepted = Reply("""{"job_id":"j-1","job_token":"ticket"}""")
    private val done = Reply("""{"status":"done"}""")

    private class Reply(val body: ByteArray, val code: Int = 200) {
        constructor(text: String, code: Int = 200) : this(text.toByteArray(), code)
    }

    private class Request(val path: String, val method: String, val key: String?, val token: String?, val body: ByteArray) {
        val text get() = body.toString(Charsets.ISO_8859_1)
    }

    /** Even with a regression in URL handling these tests can contact only this loopback server. */
    private class FakeService(vararg replies: Reply) : AutoCloseable {
        val requests = CopyOnWriteArrayList<Request>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { request ->
                request.use {
                    val headers = it.requestHeaders
                    requests += Request(it.requestURI.path, it.requestMethod, headers.getFirst("X-Worker-Key"),
                        headers.getFirst("X-Job-Token"), it.requestBody.readBytes())
                    val answer = replies.getOrNull(requests.lastIndex) ?: Reply("{}", 400)
                    if (answer.code == 302) it.responseHeaders.set("Location", "/redirect")
                    it.sendResponseHeaders(answer.code, answer.body.size.toLong())
                    it.responseBody.write(answer.body)
                }
            }
            start()
        }
        var time = 0L
        val client = GarlicSaves("https://service.invalid/", "authorized-test",
            { url -> URL("http://127.0.0.1:${server.address.port}${url.path}").openConnection() as HttpURLConnection },
            sleep = {}, now = { time })
        override fun close() { server.stop(0) }
    }

    private fun sfo(title: String): ByteArray {
        val bytes = ByteArray(120)
        val buffer = leReader(bytes)
        buffer.putInt(0x46535000).putInt(0x101).putInt(52).putInt(80).putInt(2)
        buffer.putShort(0).putShort(0x204).putInt(10).putInt(12).putInt(0)
        buffer.putShort(9).putShort(4).putInt(8).putInt(8).putInt(12)
        "TITLE_ID\u0000ACCOUNT_ID\u0000".toByteArray().copyInto(bytes, 52)
        title.toByteArray().copyInto(bytes, 80)
        buffer.putLong(92, 0x0011223344556677L)
        return bytes
    }

    private fun workspace(folder: String = "tree", title: String = GTA, slot: String = name) = linkedMapOf(
        "$folder/sce_sys/param.sfo" to sfo(title),
        "$folder/sce_sys/keystone" to byteArrayOf(1),
        "$folder/chives.json" to """{"platform":"PS5","title_id":"$title","encrypted_name":"$slot"}""".toByteArray(),
        "$folder/story/data" to "game content".toByteArray(),
    )

    private fun archive(files: Map<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((path, payload) in files) {
                out.putNextEntry(ZipEntry(path))
                out.write(payload)
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun decrypt(file: IncomingSave) = SaveJob.plan(SaveOperation.DECRYPT, listOf(file), setOf(file.token)).single()
    private fun task() = decrypt(IncomingSave.raw(File(root, name).apply { writeBytes(image(1)) }).copy(title = GTA))

    @Test fun `download decrypt edit encrypt then preview the original slot without changing it`() {
        val assets = fixture(File(root, "original"))
        val key = SaveKey(15, name)
        val steps = mutableListOf<ProcessingStep>()
        val readable = SaveInbox(root).use { box ->
            val downloaded = stageDownloaded(assets, setOf(key), box, {}).single()
            FakeService(accepted, Reply("""{"status":"queued"}"""), Reply("""{"status":"running"}"""),
                done, Reply(archive(workspace()))).use { service ->
                val result = decrypt(downloaded).execute(service.client, library, root, "decrypted", {}, steps::add)
                val calls = service.requests
                assertEquals(listOf("POST", "GET", "GET", "GET", "GET"), calls.map { it.method })
                assertTrue(calls.all { it.key == "authorized-test" })
                assertNull(calls[0].token)
                assertTrue(calls.drop(1).all { it.token == "ticket" })
                assertEquals("/api/v1/jobs", calls.first().path)
                assertEquals("/api/v1/jobs/j-1/result", calls.last().path)
                assertTrue(calls[0].text.contains("name=\"files\"; filename=\"$name\""))
                assertTrue(calls[0].text.contains("include_sce_sys"))
                assertTrue(calls[0].text.contains("decrypt"))
                assertFalse(calls[0].text.contains("account_id"))
                assertEquals(ProcessingStep.values().toList(), steps)
                result
            }
        }
        assertEquals(setOf(SaveFormat.READABLE), readable.formats)
        val edited = SaveInbox(root).use { box ->
            val files = library.open(readable, box)
            assertTrue(files.all { it.owner == OWNER && it.entryId == 15L && it.imageName == name })
            val data = files.single { it.editable }
            val replacement = IncomingSave.raw(File(root, "new").apply { writeText("new story") })
            val changed = replaceImport(files, data.token, replacement, false)
            library.saveFiles(changed, "new version", root)
        }
        val encrypted = SaveInbox(root).use { box ->
            val files = library.open(edited, box)
            val job = SaveJob.plan(SaveOperation.ENCRYPT, files, setOf(files.single { it.editable }.token)).single()
            assertEquals(4, job.files.size)
            FakeService(accepted, done, Reply(archive(mapOf("result/$GTA/$name" to image(97))))).use { service ->
                val result = job.execute(service.client, library, root, "encrypted", {}, {})
                val body = service.requests.first().text
                assertTrue(body.contains("encrypt"))
                assertTrue(body.contains("account_id\"\r\n\r\n7766554433221100"))
                val zip = body.substring(body.indexOf("PK\u0003\u0004")).toByteArray(Charsets.ISO_8859_1)
                val sent = ZipInputStream(zip.inputStream()).use { stream ->
                    generateSequence { stream.nextEntry }.associate { it.name to stream.readBytes() }
                }
                assertEquals(workspace().keys.map { it.substringAfter('/') }.toSet(), sent.keys)
                assertEquals("new story", sent.getValue("story/data").decodeToString())
                result
            }
        }
        SaveInbox(root).use { box ->
            val image = library.open(encrypted, box).single()
            assertTrue(image.canUpload)
            assertEquals(name, image.filename)
            assertEquals(key, SaveReplacements.single(assets, key, image).changes.single().key)
        }
        assertArrayEquals(image(3), File(assets, "15/$name").readBytes())
        assertEquals(3, library.list().size)
    }

    @Test fun `workspace jobs expand only chosen directories and reject system edits or partial inputs`() {
        SaveInbox(root).use { box ->
            box.add("a.zip", archive(workspace("one") + workspace("two", slot = slots[4])).inputStream())
            box.add("b.zip", archive(workspace("one")).inputStream())
            val files = box.inspect()
            val one = files.filter { it.archive == "b.zip" }
            val selected = one.single { it.editable }
            val only = SaveJob.plan(SaveOperation.ENCRYPT, files, setOf(selected.token)).single()
            assertEquals(one.toSet(), only.files.toSet())
            assertEquals(3, SaveJob.plan(SaveOperation.ENCRYPT, files, files.map { it.token }.toSet()).size)
            assertThrows(ProcessingException::class.java) {
                SaveJob.plan(SaveOperation.ENCRYPT, files - one.single { it.filename == "keystone" }, setOf(selected.token))
            }
            for (protected in one.filterNot { it.editable }) {
                assertThrows(SaveException::class.java) { replaceImport(files, protected.token, selected, true) }
            }
            assertThrows(ProcessingException::class.java) { decrypt(selected) }
        }
    }

    @Test fun `readable player data remains protected by its original image name`() {
        SaveInbox(root).use { box ->
            box.add("folder.zip", archive(workspace(slot = slots[16])).inputStream())
            val inputs = box.inspect()
            val member = inputs.single { it.editable }
            val data = IncomingSave.raw(File(root, "new").apply { writeText("story") })
            assertTrue(member.protectedFor(GTA))
            assertThrows(SaveException::class.java) { replaceImport(inputs, member.token, data, false) }
            assertEquals(data.sha256, replaceImport(inputs, member.token, data, true).single { it.editable }.sha256)
        }
    }

    @Test fun `large images use two bounded chunks and one job with no duplicate file`() {
        val bytes = image(4, 10 * 1024 * 1024 + 7)
        val input = IncomingSave.raw(File(root, name).apply { writeBytes(bytes) })
        val ok = Reply("{}")
        FakeService(Reply("""{"upload_id":"u1"}"""), ok, ok, ok, accepted, done, Reply(archive(workspace()))).use { server ->
            decrypt(input).execute(server.client, library, root, "decrypted", {}, {})
            val requests = server.requests
            assertEquals(listOf("/api/upload/init", "/api/upload/u1/chunk/0", "/api/upload/u1/chunk/1",
                "/api/upload/u1/complete", "/api/v1/jobs"), requests.take(5).map { it.path })
            assertEquals(10 * 1024 * 1024, requests[1].body.size)
            assertEquals(7, requests[2].body.size)
            assertArrayEquals(bytes, requests[1].body + requests[2].body)
            assertTrue(requests[4].text.contains("[\"u1\"]"))
            assertFalse(requests[4].text.contains("name=\"files\""))
        }
    }

    @Test fun `credentials never go to redirect targets and refusals do not publish or leak tokens`() {
        for (url in listOf("http://example.invalid", "https://x@service.invalid", "https://service.invalid?q=1",
            "https://service.invalid/path", "https://service.invalid#foo")) {
            assertThrows(ProcessingException::class.java) { GarlicSaves(url, "credential") }
        }
        assertThrows(ProcessingException::class.java) { GarlicSaves("https://service.invalid", " ") }
        for (code in listOf(401, 403, 302, 429)) {
            FakeService(Reply("authorized-test", code)).use { server ->
                val error = assertThrows(ProcessingException::class.java) {
                    task().execute(server.client, library, root, "rejected", {}, {})
                }
                assertEquals(code, error.status)
                assertFalse(error.message!!.contains("authorized-test"))
                assertEquals(1, server.requests.size)
            }
        }
        FakeService(Reply("""{"job_id":"../other"}""")).use { server ->
            assertThrows(ProcessingException::class.java) { task().execute(server.client, library, root, "bad", {}, {}) }
            assertEquals(1, server.requests.size)
        }
        assertTrue(library.list().isEmpty())
    }

    @Test fun `changed input cancellation timeout and a failed job leave no result or partial files`() {
        FakeService(accepted).use { server ->
            val changed = task()
            changed.files.single().source.writeBytes(image(90))
            assertThrows(Exception::class.java) { changed.execute(server.client, library, root, "changed", {}, {}) }
            assertTrue(server.requests.isEmpty())
        }
        FakeService(accepted, Reply("""{"status":"queued"}""")).use { server ->
            var cancel = false
            assertThrows(CancellationException::class.java) {
                task().execute(server.client, library, root, "stop", { if (cancel) throw CancellationException() }) {
                    cancel = it == ProcessingStep.QUEUED
                }
            }
            assertEquals(2, server.requests.size)
        }
        FakeService(accepted, Reply("""{"status":"running"}""")).use { server ->
            val error = assertThrows(ProcessingException::class.java) {
                task().execute(server.client, library, root, "timeout", {}) {
                    if (it == ProcessingStep.RUNNING) server.time = 4_000_000_000_000L
                }
            }
            assertEquals(ProcessingIssue.TIMEOUT, error.issue)
        }
        FakeService(accepted, Reply("{}", 502), Reply("""{"status":"failed"}""")).use { server ->
            val error = assertThrows(ProcessingException::class.java) {
                task().execute(server.client, library, root, "failed", {}, {})
            }
            assertEquals(ProcessingIssue.FAILED, error.issue)
            assertEquals(1, server.requests.count { it.method == "POST" })
        }
        assertTrue(library.list().isEmpty())
        assertFalse(root.listFiles().orEmpty().any { it.isDirectory })
    }

    @Test fun `wrong title name structure or unsafe result ZIP never enters the library`() {
        val invalid = listOf(
            workspace(title = "PPSA00000"), workspace(slot = slots[4]), workspace() - "tree/sce_sys/param.sfo",
            workspace() + ("../outside" to image(1)), workspace() + ("extra" to image(1)), mapOf(name to image(2)),
        )
        for (payload in invalid) {
            FakeService(accepted, done, Reply(archive(payload))).use { server ->
                assertThrows(Exception::class.java) { task().execute(server.client, library, root, "bad", {}, {}) }
            }
        }
        assertFalse(File(root, "outside").exists())
        assertTrue(library.list().isEmpty())
    }
}
