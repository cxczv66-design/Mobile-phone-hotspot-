package com.example.network

import android.net.Network
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 模块2 & 模块3（升级）：设备A HTTP / HTTPS (CONNECT) 代理服务器核心
 *
 * 关键强制机制：
 * 1. 入站监听：ServerSocket 显式绑定到 Wi-Fi Direct 接口地址 (如 192.168.49.1:8080)，绝不绑定到 127.0.0.1。
 * 2. 出站 Socket 强制绑定：在打开每个传出 Socket 时，强制调用 Wi-Fi Network 的 network.bindSocket(socket)
 *    及 network.getAllByName(host)，确保流量严格经由设备A 已连接的 Wi-Fi (wlan0) 发出，
 *    不会错误地经过 P2P 接口或移动数据（除非用户在并发报错弹窗中显式切换到移动数据后备）。
 * 3. 全链路事件日志：实时向 HostEventLogger 输出“代理正在端口 8080 运行”、“收到新连接”、“绑定失败”等事件。
 */
class ProxyServer(
    private val upstreamProvider: UpstreamNetworkProvider,
    private val eventLogger: HostEventLogger? = null
) {
    companion object {
        private const val TAG = "RelayLink.ProxyServer"
        private const val BUFFER_SIZE = 16 * 1024
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val SO_TIMEOUT_MS = 45_000
        private const val MAX_LOG_ENTRIES = 40
    }

    private val _stats = MutableStateFlow(ProxyStats())
    val stats: StateFlow<ProxyStats> = _stats.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var acceptJob: Job? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    private val activeCount = AtomicInteger(0)
    private val totalRequests = AtomicLong(0L)
    private val totalRxBytes = AtomicLong(0L)
    private val totalTxBytes = AtomicLong(0L)
    private val logSeq = AtomicLong(0L)

    fun start(bindHost: String, port: Int): Result<Unit> {
        if (acceptJob?.isActive == true) {
            return Result.success(Unit)
        }

        if (bindHost == "127.0.0.1" || bindHost.equals("localhost", ignoreCase = true) || bindHost == "0.0.0.0") {
            val msg = "绑定失败：代理必须绑定到 Wi-Fi Direct 接口地址 (如 192.168.49.1)，不能绑定到 $bindHost"
            eventLogger?.log("PROXY", msg, EventSeverity.ERROR)
            _stats.update { it.copy(isRunning = false, lastError = msg) }
            return Result.failure(IllegalArgumentException(msg))
        }

        val exitNet = resolveForcedExitNetwork()
        val exitLabel = upstreamProvider.getExitNetworkDescription()
        if (exitNet == null) {
            val msg = "绑定失败：未检测到可用的 Wi-Fi 出口网络 (wlan0)。请连接 Wi-Fi 或在并发告警中选择移动数据后备。"
            eventLogger?.log("PROXY", msg, EventSeverity.ERROR)
            _stats.update { it.copy(isRunning = false, exitNetworkLabel = exitLabel, lastError = msg) }
            return Result.failure(IllegalStateException(msg))
        }

        return try {
            val bindAddress = InetAddress.getByName(bindHost)
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddress, port), 64)
            }
            serverSocket = ss

            _stats.update {
                it.copy(
                    isRunning = true,
                    bindHost = bindHost,
                    bindPort = port,
                    exitNetworkLabel = exitLabel,
                    isStrictWifiMode = !upstreamProvider.isCellularFallbackAllowed(),
                    lastError = null
                )
            }
            eventLogger?.log(
                "PROXY",
                "代理正在端口 $port 运行 (监听 $bindHost · 出口: $exitLabel)",
                EventSeverity.SUCCESS
            )
            appendLog("SYS", "$bindHost:$port", "LISTENING ($exitLabel)")

            acceptJob = scope.launch {
                while (isActive && !ss.isClosed) {
                    try {
                        val clientSocket = ss.accept()
                        val remoteClient = clientSocket.inetAddress?.hostAddress ?: "unknown"
                        eventLogger?.log("CONN", "收到新连接: $remoteClient", EventSeverity.INFO)
                        launch {
                            handleClientConnection(clientSocket)
                        }
                    } catch (e: Exception) {
                        if (ss.isClosed || !isActive) break
                        Log.w(TAG, "Accept error: ${e.message}")
                    }
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind proxy on $bindHost:$port", e)
            val friendlyMsg = "绑定失败：$bindHost:$port (${e.message})"
            eventLogger?.log("PROXY", friendlyMsg, EventSeverity.ERROR)
            _stats.update {
                it.copy(
                    isRunning = false,
                    bindHost = bindHost,
                    bindPort = port,
                    exitNetworkLabel = exitLabel,
                    lastError = friendlyMsg
                )
            }
            Result.failure(e)
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeCount.set(0)
        _stats.update {
            it.copy(
                isRunning = false,
                activeConnections = 0
            )
        }
        eventLogger?.log("PROXY", "代理服务已停止 (${_stats.value.bindHost}:${_stats.value.bindPort})", EventSeverity.INFO)
        appendLog("SYS", "${_stats.value.bindHost}:${_stats.value.bindPort}", "STOPPED")
    }

    fun updateExitNetworkLabel() {
        _stats.update {
            it.copy(
                exitNetworkLabel = upstreamProvider.getExitNetworkDescription(),
                isStrictWifiMode = !upstreamProvider.isCellularFallbackAllowed()
            )
        }
    }

    /**
     * 强制出口网络解析：
     * 默认仅返回设备A 当前连接的 Wi-Fi Network（确保不会走 P2P 或移动数据）。
     * 仅当用户在并发故障时明确授权移动数据后备，才允许回落到 Cellular Network。
     */
    private fun resolveForcedExitNetwork(): Network? {
        val wifiNet = upstreamProvider.getWifiExitNetwork()
        if (wifiNet != null) return wifiNet
        return if (upstreamProvider.isCellularFallbackAllowed()) {
            upstreamProvider.getFallbackCellularNetwork()
        } else {
            null
        }
    }

    private suspend fun handleClientConnection(clientSocket: Socket) {
        activeCount.incrementAndGet()
        syncCounters()

        clientSocket.use { client ->
            try {
                client.soTimeout = SO_TIMEOUT_MS
                client.tcpNoDelay = true
                val clientIn = BufferedInputStream(client.getInputStream())
                val clientOut = client.getOutputStream()

                val headerBytes = readHeadersBlock(clientIn) ?: return
                val headerText = headerBytes.toString(Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
                if (lines.isEmpty()) return

                val requestLine = lines[0]
                val parts = requestLine.split(" ")
                if (parts.size < 3) {
                    sendSimpleError(clientOut, 400, "Bad Request")
                    return
                }

                val method = parts[0].uppercase(Locale.US)
                val target = parts[1]
                val version = parts[2]
                totalRequests.incrementAndGet()

                val exitNet = resolveForcedExitNetwork()
                _stats.update { it.copy(exitNetworkLabel = upstreamProvider.getExitNetworkDescription()) }

                if (exitNet == null) {
                    appendLog(method, target, "503 NO WIFI EXIT")
                    eventLogger?.log("BIND", "绑定失败：无可用 Wi-Fi 出口网络 ($target)", EventSeverity.ERROR)
                    sendSimpleError(clientOut, 503, "No Wi-Fi Exit Network")
                    return
                }

                if (method == "CONNECT") {
                    handleHttpsConnect(target, clientIn, clientOut, exitNet)
                } else {
                    handleHttpForward(method, target, version, lines.drop(1), clientIn, clientOut, exitNet)
                }
            } catch (e: Exception) {
                Log.d(TAG, "Client connection ended: ${e.message}")
            } finally {
                activeCount.decrementAndGet()
                syncCounters()
            }
        }
    }

    private suspend fun handleHttpsConnect(
        target: String,
        clientIn: InputStream,
        clientOut: OutputStream,
        exitNet: Network
    ) {
        val (host, port) = parseHostPort(target, defaultPort = 443)
        if (host.isBlank()) {
            sendSimpleError(clientOut, 400, "Invalid CONNECT Host")
            return
        }

        val remoteSocket = try {
            openBoundSocket(exitNet, host, port)
        } catch (e: Exception) {
            appendLog("CONNECT", "$host:$port", "502 BIND/CONN ERR")
            eventLogger?.log("BIND", "绑定失败 ($host:$port): ${e.message}", EventSeverity.ERROR)
            sendSimpleError(clientOut, 502, "Bad Gateway")
            return
        }

        remoteSocket.use { remote ->
            remote.soTimeout = SO_TIMEOUT_MS
            remote.tcpNoDelay = true

            val established = "HTTP/1.1 200 Connection Established\r\nProxy-Agent: RelayLink/1.0\r\n\r\n"
            clientOut.write(established.toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()

            appendLog("CONNECT", "$host:$port", "200 WIFI-BOUND")

            coroutineScope {
                val up = async(Dispatchers.IO) {
                    pipeStream(clientIn, remote.getOutputStream(), isUpload = true)
                }
                val down = async(Dispatchers.IO) {
                    pipeStream(remote.getInputStream(), clientOut, isUpload = false)
                }
                awaitAll(up, down)
            }
        }
    }

    private suspend fun handleHttpForward(
        method: String,
        target: String,
        version: String,
        rawHeaders: List<String>,
        clientIn: InputStream,
        clientOut: OutputStream,
        exitNet: Network
    ) {
        val uri = runCatching { URI(target) }.getOrNull()
        val hostHeader = rawHeaders.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()

        val rawHost = uri?.host ?: hostHeader ?: ""
        val (host, parsedPort) = if (uri?.host != null) {
            val p = if (uri.port != -1) uri.port else 80
            uri.host to p
        } else {
            parseHostPort(rawHost, defaultPort = 80)
        }

        if (host.isBlank()) {
            sendSimpleError(clientOut, 400, "Missing Host")
            return
        }

        val pathAndQuery = buildString {
            val path = uri?.rawPath?.ifEmpty { "/" } ?: if (target.startsWith("/")) target else "/"
            append(path)
            if (!uri?.rawQuery.isNullOrEmpty()) {
                append("?").append(uri?.rawQuery)
            }
        }

        val remoteSocket = try {
            openBoundSocket(exitNet, host, parsedPort)
        } catch (e: Exception) {
            appendLog(method, host, "502 BIND/CONN ERR")
            eventLogger?.log("BIND", "绑定失败 ($host:$parsedPort): ${e.message}", EventSeverity.ERROR)
            sendSimpleError(clientOut, 502, "Bad Gateway")
            return
        }

        remoteSocket.use { remote ->
            remote.soTimeout = SO_TIMEOUT_MS
            val remoteOut = remote.getOutputStream()
            val remoteIn = remote.getInputStream()

            val rebuiltRequest = StringBuilder()
            rebuiltRequest.append("$method $pathAndQuery $version\r\n")

            var contentLength = 0L
            for (header in rawHeaders) {
                val lower = header.lowercase(Locale.US)
                if (lower.startsWith("proxy-connection:") || lower.startsWith("connection:")) {
                    continue
                }
                if (lower.startsWith("content-length:")) {
                    contentLength = header.substringAfter(":").trim().toLongOrNull() ?: 0L
                }
                rebuiltRequest.append(header).append("\r\n")
            }
            rebuiltRequest.append("Connection: close\r\n\r\n")

            val headerOutBytes = rebuiltRequest.toString().toByteArray(Charsets.ISO_8859_1)
            remoteOut.write(headerOutBytes)
            totalTxBytes.addAndGet(headerOutBytes.size.toLong())

            if (contentLength > 0) {
                pipeFixedBytes(clientIn, remoteOut, contentLength)
            }
            remoteOut.flush()

            appendLog(method, "$host:$parsedPort", "WIFI-BOUND")
            pipeStream(remoteIn, clientOut, isUpload = false)
        }
    }

    /**
     * 强制 Socket 绑定 (Socket Binding)：
     * 1. 通过 Wi-Fi Network.getAllByName() 解析 DNS，避免使用 P2P 链路无效 DNS；
     * 2. 在 connect() 之前调用 exitNet.bindSocket(socket)，强制内核将该传出 Socket
     *    绑定到设备A 连接的 Wi-Fi 网络接口，杜绝经过 P2P 或移动数据发出。
     */
    private fun openBoundSocket(exitNet: Network, host: String, port: Int): Socket {
        val addresses = exitNet.getAllByName(host)
        val targetAddr = addresses.firstOrNull()
            ?: throw IllegalStateException("Wi-Fi 网络无法解析域名: $host")
        val socket = Socket()
        try {
            exitNet.bindSocket(socket)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw IllegalStateException("Network.bindSocket 失败: ${e.message}", e)
        }
        socket.connect(InetSocketAddress(targetAddr, port), CONNECT_TIMEOUT_MS)
        return socket
    }

    private fun readHeadersBlock(input: BufferedInputStream): ByteArray? {
        val buffer = ByteArrayOutputStream(1024)
        var state = 0
        while (buffer.size() < 64 * 1024) {
            val b = input.read()
            if (b == -1) {
                return if (buffer.size() == 0) null else buffer.toByteArray()
            }
            buffer.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) {
                return buffer.toByteArray()
            }
        }
        return buffer.toByteArray()
    }

    private fun pipeStream(input: InputStream, output: OutputStream, isUpload: Boolean) {
        val buf = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                output.write(buf, 0, read)
                output.flush()
                if (isUpload) {
                    totalTxBytes.addAndGet(read.toLong())
                } else {
                    totalRxBytes.addAndGet(read.toLong())
                }
                syncCounters()
            }
        } catch (_: Exception) {
        }
    }

    private fun pipeFixedBytes(input: InputStream, output: OutputStream, length: Long) {
        val buf = ByteArray(BUFFER_SIZE)
        var remaining = length
        while (remaining > 0) {
            val toRead = minOf(remaining, buf.size.toLong()).toInt()
            val read = input.read(buf, 0, toRead)
            if (read == -1) break
            output.write(buf, 0, read)
            remaining -= read
            totalTxBytes.addAndGet(read.toLong())
        }
    }

    private fun parseHostPort(hostPort: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = hostPort.trim()
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx > 0) {
                val h = trimmed.substring(1, closeIdx)
                val p = trimmed.substring(closeIdx + 1).removePrefix(":").toIntOrNull() ?: defaultPort
                return h to p
            }
        }
        val colonIdx = trimmed.lastIndexOf(':')
        return if (colonIdx > 0) {
            val h = trimmed.substring(0, colonIdx)
            val p = trimmed.substring(colonIdx + 1).toIntOrNull() ?: defaultPort
            h to p
        } else {
            trimmed to defaultPort
        }
    }

    private fun sendSimpleError(out: OutputStream, code: Int, reason: String) {
        runCatching {
            val body = "RelayLink Proxy Error: $code $reason\n"
            val resp = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            out.write(resp.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    private fun syncCounters() {
        _stats.update {
            it.copy(
                activeConnections = activeCount.get().coerceAtLeast(0),
                totalRequests = totalRequests.get(),
                bytesRx = totalRxBytes.get(),
                bytesTx = totalTxBytes.get()
            )
        }
    }

    private fun appendLog(method: String, target: String, status: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = ProxyLogEntry(
            id = logSeq.incrementAndGet(),
            timestamp = time,
            method = method,
            target = target.take(46),
            status = status
        )
        _stats.update { current ->
            current.copy(
                recentLogs = (listOf(entry) + current.recentLogs).take(MAX_LOG_ENTRIES)
            )
        }
    }
}
