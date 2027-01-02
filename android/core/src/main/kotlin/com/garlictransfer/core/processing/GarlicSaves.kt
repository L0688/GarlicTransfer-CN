package com.garlictransfer.core.processing

import com.garlictransfer.core.localsaves.SaveInbox
import com.garlictransfer.core.localsaves.string
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Android client for the hosted save jobs used by the desktop client. No transfer/session keys are used. */
class GarlicSaves internal constructor(
    address: String, private val key: String, private val connect: (URL) -> HttpURLConnection,
    private val sleep: (Long) -> Unit = Thread::sleep, private val now: () -> Long = System::nanoTime,
) {
    constructor(address: String, key: String) : this(address, key, { it.openConnection() as HttpURLConnection })

    companion object {
        private const val CHUNK = 10L * 1024 * 1024
        private const val JOBS = "/api/v1/jobs"
        private val idPattern = Regex("[a-zA-Z0-9_-]{1,256}")
        private fun invalid(): Nothing = throw ProcessingException(ProcessingIssue.RESPONSE)
        private fun header(value: String) = value.length in 1..8192 && value.all { it.code in 33..126 }

        fun origin(address: String): String {
            val url = try { URI(address.trim()) } catch (_: Exception) { null }
            if (url == null || !url.scheme.equals("https", true) || url.host.isNullOrBlank() ||
                url.userInfo != null || url.rawPath !in setOf("", "/") || url.rawQuery != null ||
                url.rawFragment != null || url.port == 0 || url.port > 65535
            ) throw ProcessingException(ProcessingIssue.ADDRESS)
            return "https://${url.rawAuthority}"
        }
    }

    val endpoint = origin(address)
    @Volatile private var active: HttpURLConnection? = null
    init {
        if (!header(key)) throw ProcessingException(ProcessingIssue.AUTH)
    }

    fun disconnect() { active?.disconnect() }

    internal fun run(
        operation: SaveOperation, account: String?, file: File, result: SaveInbox,
        check: () -> Unit, progress: (ProcessingStep) -> Unit,
    ) {
        val start = now()
        val limit = TimeUnit.HOURS.toNanos(1 + file.length() / (256L * 1024 * 1024))
        fun poll() {
            check()
            if (now() - start >= limit) throw ProcessingException(ProcessingIssue.TIMEOUT)
        }
        fun waitFor(seconds: Int) = repeat(seconds * 4) { poll(); sleep(250) }
        try {
            poll()
            progress(ProcessingStep.SEND)
            val created = submit(operation, account, file, ::poll)
            val path = "$JOBS/${created.id("job_id")}"
            val token = created.string("job_token")?.takeIf { it.isNotEmpty() }
            if (token != null && !header(token)) invalid()
            var retries = 0
            while (true) {
                poll()
                // Only a status GET may be retried. Never resubmit an accepted job.
                val response = try {
                    request(path, token = token, check = ::poll, read = ::json)
                } catch (e: ProcessingException) {
                    val retryable = e.issue == ProcessingIssue.NETWORK || e.status == 429 || (e.status ?: 0) >= 500
                    if (!retryable || retries >= 3) throw e
                    waitFor(2 shl retries++)
                    continue
                }
                retries = 0
                when (response.string("status")) {
                    "done" -> break
                    "queued" -> { progress(ProcessingStep.QUEUED); waitFor(10) }
                    "running" -> { progress(ProcessingStep.RUNNING); waitFor(3) }
                    "failed" -> throw ProcessingException(ProcessingIssue.FAILED)
                    else -> invalid()
                }
            }
            progress(ProcessingStep.DOWNLOAD)
            request("$path/result", token = token, check = ::poll) { stream, length ->
                result.add("result.zip", stream)
                val size = File(result.originals, "result.zip").length()
                if (size == 0L || length >= 0 && length != size) invalid()
            }
        } catch (e: IOException) {
            check()
            throw ProcessingException(ProcessingIssue.NETWORK)
        }
    }

    private fun JsonObject.id(key: String) = string(key)?.takeIf { idPattern.matches(it) } ?: invalid()

    private fun submit(operation: SaveOperation, account: String?, file: File, check: () -> Unit): JsonObject {
        val fields = linkedMapOf("operation" to operation.name.lowercase(), "platform" to "ps5")
        when (operation) {
            SaveOperation.DECRYPT -> fields["include_sce_sys"] = "true"
            SaveOperation.ENCRYPT -> fields["account_id"] = account?.takeIf { it.matches(Regex("[0-9a-f]{16}")) }
                ?: throw ProcessingException(ProcessingIssue.WORKSPACE)
        }
        val size = file.length()
        val direct = size <= CHUNK
        val name = file.name.replace('"', '_')
        if (!direct) fields["upload_ids"] = JsonArray(listOf(JsonPrimitive(upload(file, name, check)))).toString()
        val boundary = "GarlicTransfer-${UUID.randomUUID()}"
        val prefix = buildString {
            for ((field, value) in fields) {
                append("--$boundary\r\nContent-Disposition: form-data; name=\"$field\"\r\n\r\n$value\r\n")
            }
            if (direct) {
                append("--$boundary\r\nContent-Disposition: form-data; name=\"files\"; filename=\"$name\"\r\n")
                append("Content-Type: application/octet-stream\r\n\r\n")
            }
        }.toByteArray()
        val suffix = ((if (direct) "\r\n" else "") + "--$boundary--\r\n").toByteArray()
        return request(JOBS, check = check, type = "multipart/form-data; boundary=$boundary",
            size = prefix.size + suffix.size + if (direct) size else 0L, write = { output ->
                output.write(prefix)
                if (direct) file.inputStream().use { copy(it, output, size, check) }
                output.write(suffix)
            }, read = ::json)
    }

    private fun upload(file: File, name: String, check: () -> Unit): String {
        val size = file.length()
        val start = buildJsonObject {
            put("filename", name)
            put("total_size", size)
            put("chunk_size", CHUNK)
        }.toString().toByteArray()
        val id = request("/api/upload/init", check = check, type = "application/json", size = start.size.toLong(),
            write = { it.write(start) }, read = ::json).id("upload_id")
        file.inputStream().use { input ->
            var offset = 0L
            while (offset < size) {
                val length = minOf(size - offset, CHUNK)
                request("/api/upload/$id/chunk/${offset / CHUNK}", check = check, type = "application/octet-stream",
                    size = length, write = { copy(input, it, length, check) }) { _, _ -> Unit }
                offset += length
            }
        }
        request("/api/upload/$id/complete", check = check, size = 0, write = {}, read = ::json)
        return id
    }

    private fun copy(input: InputStream, output: OutputStream, bytes: Long, check: () -> Unit) {
        var left = bytes
        val buffer = ByteArray(128 * 1024)
        while (left > 0) {
            check()
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) invalid()
            output.write(buffer, 0, n)
            left -= n
        }
    }

    private fun json(stream: InputStream, length: Long): JsonObject {
        if (length > CHUNK) invalid()
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            if (bytes.size() + n > CHUNK) invalid()
            bytes.write(buffer, 0, n)
        }
        return try { Json.parseToJsonElement(bytes.toString("UTF-8")) as? JsonObject ?: invalid() }
        catch (_: IllegalArgumentException) { invalid() }
    }

    /** No redirects, caching or untrusted response text in logs or errors. */
    private fun <T> request(
        path: String, token: String? = null, check: () -> Unit, type: String? = null, size: Long = 0,
        write: ((OutputStream) -> Unit)? = null, read: (InputStream, Long) -> T,
    ): T {
        check()
        val connection = connect(URL(endpoint + path))
        active = connection
        try {
            check()
            with(connection) {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 20_000
                readTimeout = if (path.endsWith("/result") || write != null) 120_000 else 30_000
                setRequestProperty("X-Worker-Key", key)
                setRequestProperty("Accept-Encoding", "identity")
                if (token != null) setRequestProperty("X-Job-Token", token)
                if (write != null) {
                    requestMethod = "POST"
                    doOutput = true
                    if (type != null) setRequestProperty("Content-Type", type)
                    setFixedLengthStreamingMode(size)
                    outputStream.use(write)
                }
                check()
                val code = responseCode
                if (code !in 200..299) {
                    val issue = if (code == 401 || code == 403) ProcessingIssue.AUTH else ProcessingIssue.RESPONSE
                    throw ProcessingException(issue, code)
                }
                return inputStream.use { read(it, contentLengthLong) }
            }
        } catch (e: IOException) {
            check()
            throw ProcessingException(if (e is SocketTimeoutException) ProcessingIssue.TIMEOUT else ProcessingIssue.NETWORK)
        } finally {
            active = null
            connection.disconnect()
        }
    }
}
