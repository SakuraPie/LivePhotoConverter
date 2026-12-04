package com.sakura.livephoto.ui

import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LogLevel {
    DEBUG,
    INFO,
    SUCCESS,
    WARN,
    ERROR
}

data class ConversionLogLine(
    val sequence: Long,
    val time: String,
    val level: LogLevel,
    val message: String
) {
    fun formatted(): String = "${time} ${level.name.padEnd(7)} $message"
}

class ConversionLogStore(private val capacity: Int = 1000) {
    private val lock = Any()
    private val buffer = ArrayDeque<ConversionLogLine>(capacity)
    private val formatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private var sequence = 0L
    private val _lines = MutableStateFlow<List<ConversionLogLine>>(emptyList())
    val lines: StateFlow<List<ConversionLogLine>> = _lines.asStateFlow()

    fun add(level: LogLevel, message: String) {
        synchronized(lock) {
            while (buffer.size >= capacity) buffer.removeFirst()
            buffer.addLast(
                ConversionLogLine(
                    sequence = ++sequence,
                    time = LocalTime.now().format(formatter),
                    level = level,
                    message = message
                )
            )
            _lines.value = buffer.toList()
        }
    }

    fun debug(message: String) = add(LogLevel.DEBUG, message)
    fun info(message: String) = add(LogLevel.INFO, message)
    fun success(message: String) = add(LogLevel.SUCCESS, message)
    fun warn(message: String) = add(LogLevel.WARN, message)
    fun error(message: String) = add(LogLevel.ERROR, message)

    fun snapshotText(): String = synchronized(lock) {
        buffer.joinToString("\n", transform = ConversionLogLine::formatted)
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _lines.value = emptyList()
        }
    }
}
