package com.netlock.app.sync

import com.netlock.app.model.HealthResponse
import com.netlock.app.model.SyncPushPayload
import com.netlock.app.model.SyncedPolicyBundle
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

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

    fun testConnection(serverUrl: String, authToken: String): Result<HealthResponse> = runCatching {
        val base = normalizeBaseUrl(serverUrl)
        require(base.isNotBlank()) { "Server URL is empty." }

        val conn = openConnection("$base/health", "GET", authToken)
        try {
            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code == 401 || code == 403) {
                error("Authentication failed (HTTP $code). Check your Bearer token.")
            }
            if (code !in 200..299) {
                error("Server returned HTTP $code: $body")
            }
            json.decodeFromString(HealthResponse.serializer(), body)
        } finally {
            conn.disconnect()
        }
    }

    fun sync(
        serverUrl: String,
        authToken: String,
        payload: SyncPushPayload
    ): Result<SyncedPolicyBundle> = runCatching {
        val base = normalizeBaseUrl(serverUrl)
        require(base.isNotBlank()) { "Server URL is empty." }

        val conn = openConnection("$base/v1/sync", "POST", authToken)
        conn.doOutput = true
        try {
            val payloadJson = json.encodeToString(SyncPushPayload.serializer(), payload)
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payloadJson)
                writer.flush()
            }

            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code == 401 || code == 403) {
                error("Authentication failed (HTTP $code). Check your Bearer token.")
            }
            if (code !in 200..299) {
                error("Server returned HTTP $code: $body")
            }
            json.decodeFromString(SyncedPolicyBundle.serializer(), body)
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(urlString: String, method: String, authToken: String): HttpURLConnection {
        val url = URL(urlString)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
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
