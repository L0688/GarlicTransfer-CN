package com.garlictransfer.android.settings

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * GarlicSaves installation authorization, as the desktop app does it
 * (electron/device_auth.cjs): ask for a code, the user approves it on the
 * GarlicSaves site, then poll until the worker key arrives. No password is
 * typed in the app, and no key needs to be copied by hand.
 */
object DeviceAuth {
    data class Pending(val deviceCode: String, val userCode: String, val verificationUri: String, val intervalMs: Long, val expiresAtMs: Long)
    data class Credentials(val workerKey: String, val installationId: String, val authorizedUser: String)

    private fun origin(serverUrl: String): String {
        val value = serverUrl.trim().trimEnd('/')
        require(value.startsWith("https://", ignoreCase = true)) { "请先填写 GarlicSaves 服务器地址（https://…）。" }
        return value
    }

    private fun post(url: String, body: JSONObject, timeoutMs: Int = 20000): Pair<Int, JSONObject> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse { throw IllegalStateException("GarlicSaves 返回了无效响应（$code）") }
            return code to json
        } finally {
            connection.disconnect()
        }
    }

    fun start(serverUrl: String, name: String = "GarlicTransfer Android", now: Long = System.currentTimeMillis()): Pending {
        val (code, created) = post("${origin(serverUrl)}/api/v1/device/code", JSONObject().put("name", name.take(64)))
        if (code !in 200..299) throw IllegalStateException(created.optString("error").ifBlank { "无法开始授权" })
        val deviceCode = created.optString("device_code")
        val userCode = created.optString("user_code")
        val uri = created.optString("verification_uri")
        if (deviceCode.isBlank() || userCode.isBlank() || uri.isBlank()) throw IllegalStateException("GarlicSaves 返回的授权请求不完整")
        if (!uri.startsWith("https://", ignoreCase = true)) {
            throw IllegalStateException("GarlicSaves 返回的授权链接不安全")
        }
        val interval = maxOf(3000L, created.optLong("interval", 3) * 1000)
        val expires = created.optLong("expires_in", 600).coerceIn(60, 1800) * 1000
        return Pending(deviceCode, userCode, uri, interval, now + expires)
    }

    /** One poll: null while the user has not approved yet. */
    fun poll(serverUrl: String, pending: Pending): Credentials? {
        val (code, result) = post("${origin(serverUrl)}/api/v1/device/token", JSONObject().put("device_code", pending.deviceCode))
        if ((code == 202 && result.optString("status") == "authorization_pending") || code == 429) return null
        if (code !in 200..299) throw IllegalStateException(result.optString("error").ifBlank { "授权失败" })
        val key = result.optString("worker_key")
        val installation = result.optString("installation_id")
        if (result.optString("status") != "authorized" || key.isBlank() || installation.isBlank()) {
            throw IllegalStateException("GarlicSaves 返回的安装凭据不完整")
        }
        return Credentials(key, installation, result.optString("username"))
    }
}
