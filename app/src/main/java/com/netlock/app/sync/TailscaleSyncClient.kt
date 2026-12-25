package com.netlock.app.sync

import com.netlock.app.model.DeviceHeartbeatRequest
import com.netlock.app.model.DeviceHeartbeatResponse
import com.netlock.app.model.DevicePolicyResponse
import com.netlock.app.model.HealthResponse
import com.netlock.app.model.ServerErrorResponse
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object TailscaleSyncClient {

    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    fun testConnection(serverUrl: String, authToken: String = ""): Result<HealthResponse> = runCatching {
        val base = normalizeBaseUrl(serverUrl)
        require(base.isNotBlank()) { "Server URL is empty." }

        val conn = openConnection("$base/health", "GET", authToken)
        try {
            val code = conn.responseCode
            val body = readBody(conn, code)
            throwIfError(code, body)
            json.decodeFromString(HealthResponse.serializer(), body)
        } finally {
            conn.disconnect()
        }
    }

    fun fetchDevicePolicy(
        serverUrl: String,
        deviceId: String,
        deviceName: String,
        appVersion: String
    ): Result<DevicePolicyResponse> = runCatching {
        val base = normalizeBaseUrl(serverUrl)
        require(base.isNotBlank()) { "Server URL is empty." }
        require(deviceId.isNotBlank()) { "Device Id is empty." }

        val query = buildString {
            append("deviceId=").append(encode(deviceId))
            if (deviceName.isNotBlank()) {
                append("&deviceName=").append(encode(deviceName))
            }
            if (appVersion.isNotBlank()) {
                append("&appVersion=").append(encode(appVersion))
            }
        }

        val conn = openConnection("$base/v2/device/policy?$query", "GET", "")
        try {
            val code = conn.responseCode
            val body = readBody(conn, code)
            throwIfError(code, body)
            json.decodeFromString(DevicePolicyResponse.serializer(), body)
        } finally {
            conn.disconnect()
        }
    }

    fun sendHeartbeat(
        serverUrl: String,
        request: DeviceHeartbeatRequest
    ): Result<DeviceHeartbeatResponse> = runCatching {
        val base = normalizeBaseUrl(serverUrl)
        require(base.isNotBlank()) { "Server URL is empty." }

        val conn = openConnection("$base/v2/device/heartbeat", "POST", "")
        conn.doOutput = true
        try {
            val payloadJson = json.encodeToString(DeviceHeartbeatRequest.serializer(), request)
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payloadJson)
                writer.flush()
            }

            val code = conn.responseCode
            val body = readBody(conn, code)
            throwIfError(code, body)
            json.decodeFromString(DeviceHeartbeatResponse.serializer(), body)
        } finally {
            conn.disconnect()
        }
    }

    private fun throwIfError(code: Int, body: String) {
        if (code in 200..299) return
        val serverMsg = runCatching {
            json.decodeFromString(ServerErrorResponse.serializer(), body).error
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.ifBlank { "HTTP $code" }

        if (code == 401 || code == 403) {
            error("Access denied (HTTP $code): $serverMsg")
        }
        error("Server returned HTTP $code: $serverMsg")
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun openConnection(urlString: String, method: String, authToken: String): HttpURLConnection {
        val url = URL(urlString)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.setRequestProperty("Accept", "application/json")
        if (method == "POST") {
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        if (authToken.isNotBlank()) {
            conn.setRequestProperty("Authorization", "Bearer ${authToken.trim()}")
        }
        return conn
    }

    private fun readBody(conn: HttpURLConnection, responseCode: Int): String {
        val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        if (stream == null) return ""
        return BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
    }
}
