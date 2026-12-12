package com.flop.airdrop.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log terstruktur — padanan logLine() main.js: [HH:mm:ss] [TAG] pesan
 * dengan severity warna. Ring buffer untuk UI + file log opsional.
 */
object LogHub {

    enum class Tag { OK, FAIL, SIGN, NET, BUSY, RETRY, COOLDOWN, INFO, SUMMARY, PENDING, WARN, TX }

    data class LogEntry(
        val time: Long,
        val tag: Tag,
        val message: String,
    ) {
        val timeText: String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(time))
        val line: String get() = "[$timeText] [${tag.name}] $message"
    }

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val buffer = ArrayDeque<LogEntry>()
    private const val MAX = 2000

    fun log(tag: Tag, message: String) {
        val e = LogEntry(System.currentTimeMillis(), tag, message)
        synchronized(buffer) {
            buffer.addLast(e)
            while (buffer.size > MAX) buffer.removeFirst()
            _logs.value = buffer.toList()
        }
    }

    fun ok(msg: String) = log(Tag.OK, msg)
    fun fail(msg: String) = log(Tag.FAIL, msg)
    fun info(msg: String) = log(Tag.INFO, msg)
    fun warn(msg: String) = log(Tag.WARN, msg)
    fun busy(msg: String) = log(Tag.BUSY, msg)
    fun net(msg: String) = log(Tag.NET, msg)
    fun summary(msg: String) = log(Tag.SUMMARY, msg)

    fun clear() {
        synchronized(buffer) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }
}
