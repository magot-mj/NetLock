package com.netlock.app.sync

data class SseFrame(
    val event: String,
    val data: String
)

class SseEventParser {

    private var currentEvent: String = ""
    private val dataLines = mutableListOf<String>()

    fun onLine(rawLine: String): SseFrame? {
        val line = rawLine.trimEnd('\r')
        if (line.isEmpty()) {
            val frame = if (currentEvent == "sync" && dataLines.isNotEmpty()) {
                SseFrame(event = currentEvent, data = dataLines.joinToString("\n"))
            } else {
                null
            }
            currentEvent = ""
            dataLines.clear()
            return frame
        }
        if (line.startsWith(":")) {
            return null
        }
        when {
            line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
            line.startsWith("data:") -> dataLines.add(line.removePrefix("data:").trim())
        }
        return null
    }

    companion object {
        private val BACKOFF_MS = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L)

        fun backoffDelayMs(attempt: Int): Long {
            val idx = attempt.coerceIn(0, BACKOFF_MS.lastIndex)
            return BACKOFF_MS[idx]
        }
    }
}
