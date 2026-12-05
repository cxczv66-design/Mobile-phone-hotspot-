package com.example.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 主机端 (设备A) 全局事件日志管理器：记录 P2P 激活、代理监听、新连接、Socket 绑定失败、Shizuku 路由等关键事件。
 */
class HostEventLogger {
    companion object {
        private const val MAX_EVENTS = 120
    }

    private val seq = AtomicLong(0L)
    private val _events = MutableStateFlow<List<HostEventLogEntry>>(emptyList())
    val events: StateFlow<List<HostEventLogEntry>> = _events.asStateFlow()

    fun log(category: String, message: String, severity: EventSeverity = EventSeverity.INFO) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = HostEventLogEntry(
            id = seq.incrementAndGet(),
            timestamp = ts,
            category = category,
            message = message,
            severity = severity
        )
        _events.update { current ->
            (current + entry).takeLast(MAX_EVENTS)
        }
    }

    fun clear() {
        _events.value = emptyList()
    }
}
