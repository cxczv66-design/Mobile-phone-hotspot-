package com.example.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 模块1（升级）：设备B 本地全局 VpnService
 *
 * 解决的问题：
 * 仅配置系统 HTTP 代理无法让非代理感知应用（如 Instagram、YouTube、游戏客户端）通过手机A 上网。
 * 本服务通过标准 Android VpnService（无需 Root）在设备B 上建立虚拟 TUN 网卡拦截全局 IPv4 流量：
 * - TCP 流量：在用户态解析 SYN/ACK/PSH/FIN，通过设备A 代理 (192.168.49.1:8080) 的 HTTP CONNECT 隧道透明转发；
 * - UDP 53 (DNS) 流量：转换为 DNS-over-TCP 经由设备A 代理转发解析；
 * - Android 10+ 同时附带 setHttpProxy() 提示系统代理应用。
 */
class ClientVpnService : VpnService() {

    companion object {
        private const val TAG = "RelayLink.ClientVpn"
        private const val VPN_CHANNEL_ID = "relaylink_client_vpn_channel"
        private const val VPN_NOTIF_ID = 2002
        private const val MTU = 1500
        private const val VPN_ADDRESS = "10.0.0.2"

        const val ACTION_START = "com.example.action.START_CLIENT_VPN"
        const val ACTION_STOP = "com.example.action.STOP_CLIENT_VPN"
        const val EXTRA_PROXY_HOST = "extra_proxy_host"
        const val EXTRA_PROXY_PORT = "extra_proxy_port"

        private val _vpnState = MutableStateFlow(VpnClientState())
        val vpnState: StateFlow<VpnClientState> = _vpnState.asStateFlow()

        fun start(context: Context, proxyHost: String, proxyPort: Int) {
            val intent = Intent(context, ClientVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PROXY_HOST, proxyHost)
                putExtra(EXTRA_PROXY_PORT, proxyPort)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ClientVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var serviceScope: CoroutineScope? = null
    private var tunReadJob: Job? = null
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunOutStream: FileOutputStream? = null
    private val tunWriteLock = Any()

    private var proxyHost: String = "192.168.49.1"
    private var proxyPort: Int = 8080

    private val tcpSessions = ConcurrentHashMap<SessionKey, TcpSession>()
    private val activeTunnelsCount = AtomicInteger(0)
    private val packetsCaptured = AtomicLong(0L)
    private val dnsForwarded = AtomicLong(0L)
    private val bytesRx = AtomicLong(0L)
    private val bytesTx = AtomicLong(0L)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpnInternal()
            stopSelf()
            return START_NOT_STICKY
        }

        proxyHost = intent?.getStringExtra(EXTRA_PROXY_HOST)?.ifBlank { "192.168.49.1" } ?: "192.168.49.1"
        proxyPort = intent?.getIntExtra(EXTRA_PROXY_PORT, 8080) ?: 8080

        createNotificationChannel()
        val notification = buildVpnNotification("$proxyHost:$proxyPort")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                VPN_NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(VPN_NOTIF_ID, notification)
        }

        startVpnTunnel()
        return START_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system or user")
        stopVpnInternal()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnInternal()
        super.onDestroy()
    }

    private fun startVpnTunnel() {
        stopVpnInternal()

        try {
            val builder = Builder()
                .setSession("RelayLink VPN ($proxyHost:$proxyPort)")
                .setMtu(MTU)
                .addAddress(VPN_ADDRESS, 32)
                .addRoute("0.0.0.0", 0) // 拦截全局所有 IPv4 流量
                .addDnsServer("8.8.8.8")
                .addDnsServer("1.1.1.1")

            // 关键：将本应用自身排除在 VPN 之外，防止连接 192.168.49.1:8080 时产生流量回环
            runCatching { builder.addDisallowedApplication(packageName) }

            // Android 10+ 同步向代理感知应用通告直接 HTTP 代理
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    builder.setHttpProxy(ProxyInfo.buildDirectProxy(proxyHost, proxyPort))
                }
            }

            val pfd = builder.establish()
            if (pfd == null) {
                val msg = "无法建立 TUN 接口，请先授予 VPN 连接权限"
                _vpnState.update { it.copy(isRunning = false, lastStatus = msg, lastError = msg) }
                stopSelf()
                return
            }

            vpnInterface = pfd
            tunOutStream = FileOutputStream(pfd.fileDescriptor)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            serviceScope = scope

            _vpnState.update {
                it.copy(
                    isRunning = true,
                    proxyHost = proxyHost,
                    proxyPort = proxyPort,
                    lastStatus = "全局 VPN 已激活，所有流量转发至 $proxyHost:$proxyPort",
                    lastError = null
                )
            }

            tunReadJob = scope.launch {
                runTunPacketLoop(pfd)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to establish VpnService", e)
            val msg = "VPN 启动失败: ${e.message}"
            _vpnState.update { it.copy(isRunning = false, lastStatus = msg, lastError = msg) }
            stopSelf()
        }
    }

    private fun stopVpnInternal() {
        tunReadJob?.cancel()
        tunReadJob = null

        tcpSessions.values.forEach { it.close() }
        tcpSessions.clear()
        activeTunnelsCount.set(0)

        runCatching { tunOutStream?.close() }
        tunOutStream = null
        runCatching { vpnInterface?.close() }
        vpnInterface = null

        serviceScope?.cancel()
        serviceScope = null

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        _vpnState.update {
            it.copy(
                isRunning = false,
                activeTcpTunnels = 0,
                lastStatus = "VPN 已断开"
            )
        }
    }

    private suspend fun runTunPacketLoop(pfd: ParcelFileDescriptor) {
        val input = FileInputStream(pfd.fileDescriptor)
        val buffer = ByteArray(MTU + 128)

        while (serviceScope?.isActive == true) {
            val length = try {
                input.read(buffer)
            } catch (e: Exception) {
                if (serviceScope?.isActive == true) {
                    Log.w(TAG, "TUN read ended: ${e.message}")
                }
                break
            }
            if (length <= 0) continue

            val packet = buffer.copyOfRange(0, length)
            val count = packetsCaptured.incrementAndGet()
            if (count % 15 == 0L) syncMetrics()

            handleIpPacket(packet)
        }
    }

    private fun handleIpPacket(packet: ByteArray) {
        if (packet.size < 20) return
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return // 仅拦截 IPv4 流量

        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || packet.size < ihl) return

        val totalLen = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
        if (totalLen > packet.size || totalLen < ihl) return

        val protocol = packet[9].toInt() and 0xFF
        val srcIp = packet.copyOfRange(12, 16)
        val dstIp = packet.copyOfRange(16, 20)

        when (protocol) {
            6 -> handleTcpPacket(packet, ihl, totalLen, srcIp, dstIp)
            17 -> handleUdpPacket(packet, ihl, totalLen, srcIp, dstIp)
        }
    }

    // ==================== TCP -> HTTP CONNECT 代理隧道 ====================

    private fun handleTcpPacket(
        packet: ByteArray,
        ipHeaderLen: Int,
        totalLen: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ) {
        if (totalLen < ipHeaderLen + 20) return
        val srcPort = readU16(packet, ipHeaderLen)
        val dstPort = readU16(packet, ipHeaderLen + 2)
        val seqNum = readU32(packet, ipHeaderLen + 4)
        val ackNum = readU32(packet, ipHeaderLen + 8)
        val dataOffset = ((packet[ipHeaderLen + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOffset < 20 || totalLen < ipHeaderLen + dataOffset) return

        val flags = packet[ipHeaderLen + 13].toInt() and 0x3F
        val isSyn = (flags and 0x02) != 0
        val isAck = (flags and 0x10) != 0
        val isFin = (flags and 0x01) != 0
        val isRst = (flags and 0x04) != 0

        val payloadOffset = ipHeaderLen + dataOffset
        val payloadLen = totalLen - payloadOffset
        val key = SessionKey(ipToString(srcIp), srcPort, ipToString(dstIp), dstPort)

        if (isRst) {
            tcpSessions.remove(key)?.close()
            return
        }

        if (isSyn && !isAck) {
            // 新 TCP 连接：创建状态机并异步连接 192.168.49.1:8080
            tcpSessions.remove(key)?.close()
            val serverIsn = Random.nextInt(100_000, 999_999_999).toLong() and 0xFFFFFFFFL
            val session = TcpSession(
                key = key,
                clientIp = srcIp,
                remoteIp = dstIp,
                clientPort = srcPort,
                remotePort = dstPort,
                serverSeq = serverIsn,
                clientNextExpectedSeq = (seqNum + 1L) and 0xFFFFFFFFL
            )
            tcpSessions[key] = session

            // 立即回复 SYN-ACK 让应用推进 TCP 握手，随后通过 Proxy 建立 CONNECT 隧道
            sendTcpPacket(session, flags = 0x12, payload = ByteArray(0))
            session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL

            serviceScope?.launch {
                session.openProxyTunnel()
            }
            return
        }

        val session = tcpSessions[key] ?: return

        if (payloadLen > 0) {
            val payload = packet.copyOfRange(payloadOffset, payloadOffset + payloadLen)
            bytesTx.addAndGet(payload.size.toLong())
            session.clientNextExpectedSeq = (seqNum + payloadLen.toLong()) and 0xFFFFFFFFL
            // 确认收到客户端数据
            sendTcpPacket(session, flags = 0x10, payload = ByteArray(0))
            session.enqueueUpstream(payload)
        }

        if (isFin) {
            session.clientNextExpectedSeq = (seqNum + payloadLen.toLong() + 1L) and 0xFFFFFFFFL
            sendTcpPacket(session, flags = 0x11, payload = ByteArray(0)) // FIN+ACK
            session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
            tcpSessions.remove(key)?.close()
        }
    }

    // ==================== UDP 53 (DNS) -> Proxy CONNECT DNS-over-TCP ====================

    private fun handleUdpPacket(
        packet: ByteArray,
        ipHeaderLen: Int,
        totalLen: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ) {
        if (totalLen < ipHeaderLen + 8) return
        val srcPort = readU16(packet, ipHeaderLen)
        val dstPort = readU16(packet, ipHeaderLen + 2)
        val udpLen = readU16(packet, ipHeaderLen + 4)
        if (udpLen < 8 || ipHeaderLen + udpLen > totalLen) return

        // DNS 查询通过设备A代理的 CONNECT <dnsIp>:53 隧道以 DNS-over-TCP 完成解析
        if (dstPort == 53) {
            val dnsQuery = packet.copyOfRange(ipHeaderLen + 8, ipHeaderLen + udpLen)
            val dnsServerIp = ipToString(dstIp)
            serviceScope?.launch {
                forwardDnsOverProxy(srcIp, srcPort, dstIp, dstPort, dnsServerIp, dnsQuery)
            }
        }
    }

    private fun forwardDnsOverProxy(
        clientIp: ByteArray,
        clientPort: Int,
        dnsIp: ByteArray,
        dnsPort: Int,
        dnsHost: String,
        dnsQuery: ByteArray
    ) {
        var socket: Socket? = null
        try {
            socket = Socket()
            protect(socket)
            socket.soTimeout = 6_000
            socket.connect(InetSocketAddress(proxyHost, proxyPort), 5_000)

            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            val connectReq = "CONNECT $dnsHost:$dnsPort HTTP/1.1\r\nHost: $dnsHost:$dnsPort\r\n\r\n"
            out.write(connectReq.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            if (!readProxyConnectSuccess(input)) return

            // RFC 1035 DNS-over-TCP: 2字节大端长度前缀 + DNS 报文
            val framed = ByteBuffer.allocate(2 + dnsQuery.size)
            framed.putShort(dnsQuery.size.toShort())
            framed.put(dnsQuery)
            out.write(framed.array())
            out.flush()

            val lenBuf = ByteArray(2)
            if (!readFully(input, lenBuf, 2)) return
            val respLen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
            if (respLen <= 0 || respLen > 4096) return

            val dnsResp = ByteArray(respLen)
            if (!readFully(input, dnsResp, respLen)) return

            dnsForwarded.incrementAndGet()
            bytesRx.addAndGet(respLen.toLong())
            sendUdpPacket(
                srcIp = dnsIp,
                srcPort = dnsPort,
                dstIp = clientIp,
                dstPort = clientPort,
                payload = dnsResp
            )
            syncMetrics()
        } catch (e: Exception) {
            Log.d(TAG, "DNS proxy query error: ${e.message}")
        } finally {
            runCatching { socket?.close() }
        }
    }

    private inner class TcpSession(
        val key: SessionKey,
        val clientIp: ByteArray,
        val remoteIp: ByteArray,
        val clientPort: Int,
        val remotePort: Int,
        @Volatile var serverSeq: Long,
        @Volatile var clientNextExpectedSeq: Long
    ) {
        private val pendingUpstream = ArrayDeque<ByteArray>()
        private val queueLock = Any()

        @Volatile
        private var socket: Socket? = null

        @Volatile
        private var socketOut: OutputStream? = null

        @Volatile
        private var isClosed = false

        fun openProxyTunnel() {
            activeTunnelsCount.incrementAndGet()
            syncMetrics()

            try {
                val s = Socket()
                protect(s) // 避免回环
                s.tcpNoDelay = true
                s.soTimeout = 45_000
                s.connect(InetSocketAddress(proxyHost, proxyPort), 8_000)
                socket = s

                val out = s.getOutputStream()
                val input = s.getInputStream()
                val targetHost = ipToString(remoteIp)
                val connectLine = "CONNECT $targetHost:$remotePort HTTP/1.1\r\nHost: $targetHost:$remotePort\r\n\r\n"
                out.write(connectLine.toByteArray(Charsets.ISO_8859_1))
                out.flush()

                if (!readProxyConnectSuccess(input)) {
                    throw IllegalStateException("Proxy CONNECT rejected for $targetHost:$remotePort")
                }

                synchronized(queueLock) {
                    socketOut = out
                    while (pendingUpstream.isNotEmpty() && !isClosed) {
                        val chunk = pendingUpstream.removeFirst()
                        out.write(chunk)
                    }
                    out.flush()
                }

                // 下行读取循环：把设备A 代理发回的数据封装成 IPv4 + TCP 写入 TUN
                val buf = ByteArray(1400)
                while (!isClosed) {
                    val read = input.read(buf)
                    if (read == -1) break
                    if (read > 0) {
                        bytesRx.addAndGet(read.toLong())
                        val slice = buf.copyOfRange(0, read)
                        sendTcpPacket(this, flags = 0x18, payload = slice) // PSH + ACK
                        serverSeq = (serverSeq + read.toLong()) and 0xFFFFFFFFL
                        syncMetrics()
                    }
                }

                if (!isClosed) {
                    sendTcpPacket(this, flags = 0x11, payload = ByteArray(0)) // FIN + ACK
                    serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL
                }
            } catch (e: Exception) {
                Log.d(TAG, "TCP tunnel closed (${key.dstIp}:${key.dstPort}): ${e.message}")
                if (!isClosed) {
                    sendTcpPacket(this, flags = 0x14, payload = ByteArray(0)) // RST + ACK
                }
            } finally {
                tcpSessions.remove(key)
                close()
                activeTunnelsCount.decrementAndGet()
                syncMetrics()
            }
        }

        fun enqueueUpstream(data: ByteArray) {
            if (isClosed) return
            synchronized(queueLock) {
                val out = socketOut
                if (out == null) {
                    pendingUpstream.addLast(data)
                } else {
                    serviceScope?.launch {
                        runCatching {
                            out.write(data)
                            out.flush()
                        }.onFailure { close() }
                    }
                }
            }
        }

        fun close() {
            if (isClosed) return
            isClosed = true
            runCatching { socket?.close() }
            socket = null
            socketOut = null
        }
    }

    // ==================== 数据包构造与校验和 ====================

    private fun sendTcpPacket(session: TcpSession, flags: Int, payload: ByteArray) {
        val ipHeaderLen = 20
        val tcpHeaderLen = 20
        val totalLen = ipHeaderLen + tcpHeaderLen + payload.size
        val pkt = ByteArray(totalLen)

        writeIpHeader(pkt, totalLen, protocol = 6, srcIp = session.remoteIp, dstIp = session.clientIp)

        // TCP Header
        writeU16(pkt, ipHeaderLen, session.remotePort)
        writeU16(pkt, ipHeaderLen + 2, session.clientPort)
        writeU32(pkt, ipHeaderLen + 4, session.serverSeq)
        writeU32(pkt, ipHeaderLen + 8, session.clientNextExpectedSeq)
        pkt[ipHeaderLen + 12] = ((tcpHeaderLen / 4) shl 4).toByte()
        pkt[ipHeaderLen + 13] = flags.toByte()
        writeU16(pkt, ipHeaderLen + 14, 65535) // Window Size
        writeU16(pkt, ipHeaderLen + 16, 0)     // Checksum placeholder
        writeU16(pkt, ipHeaderLen + 18, 0)     // Urgent pointer

        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, pkt, ipHeaderLen + tcpHeaderLen, payload.size)
        }

        val tcpChecksum = computeTransportChecksum(
            srcIp = session.remoteIp,
            dstIp = session.clientIp,
            protocol = 6,
            segment = pkt,
            offset = ipHeaderLen,
            length = tcpHeaderLen + payload.size
        )
        writeU16(pkt, ipHeaderLen + 16, tcpChecksum)
        writePacketToTun(pkt)
    }

    private fun sendUdpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray
    ) {
        val ipHeaderLen = 20
        val udpLen = 8 + payload.size
        val totalLen = ipHeaderLen + udpLen
        val pkt = ByteArray(totalLen)

        writeIpHeader(pkt, totalLen, protocol = 17, srcIp = srcIp, dstIp = dstIp)
        writeU16(pkt, ipHeaderLen, srcPort)
        writeU16(pkt, ipHeaderLen + 2, dstPort)
        writeU16(pkt, ipHeaderLen + 4, udpLen)
        writeU16(pkt, ipHeaderLen + 6, 0)
        System.arraycopy(payload, 0, pkt, ipHeaderLen + 8, payload.size)

        val udpChecksum = computeTransportChecksum(
            srcIp = srcIp,
            dstIp = dstIp,
            protocol = 17,
            segment = pkt,
            offset = ipHeaderLen,
            length = udpLen
        )
        writeU16(pkt, ipHeaderLen + 6, if (udpChecksum == 0) 0xFFFF else udpChecksum)
        writePacketToTun(pkt)
    }

    private fun writePacketToTun(packet: ByteArray) {
        synchronized(tunWriteLock) {
            runCatching {
                tunOutStream?.write(packet)
            }
        }
    }

    private fun writeIpHeader(
        pkt: ByteArray,
        totalLen: Int,
        protocol: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ) {
        pkt[0] = 0x45.toByte() // IPv4, IHL=5 (20 bytes)
        pkt[1] = 0x00
        writeU16(pkt, 2, totalLen)
        writeU16(pkt, 4, Random.nextInt(1, 65535))
        writeU16(pkt, 6, 0x4000) // Don't fragment
        pkt[8] = 64.toByte()     // TTL
        pkt[9] = protocol.toByte()
        writeU16(pkt, 10, 0)     // Header checksum placeholder
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)

        val ipChecksum = computeIpChecksum(pkt, 0, 20)
        writeU16(pkt, 10, ipChecksum)
    }

    private fun computeIpChecksum(buf: ByteArray, offset: Int, len: Int): Int {
        var sum = 0L
        var i = offset
        while (i < offset + len - 1) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun computeTransportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        protocol: Int,
        segment: ByteArray,
        offset: Int,
        length: Int
    ): Int {
        var sum = 0L
        sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
        sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
        sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
        sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
        sum += protocol.toLong()
        sum += length.toLong()

        var i = offset
        var remaining = length
        while (remaining > 1) {
            sum += ((segment[i].toInt() and 0xFF) shl 8) or (segment[i + 1].toInt() and 0xFF)
            i += 2
            remaining -= 2
        }
        if (remaining > 0) {
            sum += (segment[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun readProxyConnectSuccess(input: InputStream): Boolean {
        val baos = ByteArrayOutputStream(256)
        var state = 0
        while (baos.size() < 4096) {
            val b = input.read()
            if (b == -1) return false
            baos.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }
        val statusLine = baos.toString(Charsets.ISO_8859_1).lineSequence().firstOrNull() ?: return false
        return statusLine.contains(" 200")
    }

    private fun readFully(input: InputStream, dest: ByteArray, size: Int): Boolean {
        var offset = 0
        while (offset < size) {
            val read = input.read(dest, offset, size - offset)
            if (read == -1) return false
            offset += read
        }
        return true
    }

    private fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun readU32(b: ByteArray, off: Int): Long =
        (((b[off].toLong() and 0xFFL) shl 24) or
            ((b[off + 1].toLong() and 0xFFL) shl 16) or
            ((b[off + 2].toLong() and 0xFFL) shl 8) or
            (b[off + 3].toLong() and 0xFFL))

    private fun writeU16(b: ByteArray, off: Int, value: Int) {
        b[off] = ((value ushr 8) and 0xFF).toByte()
        b[off + 1] = (value and 0xFF).toByte()
    }

    private fun writeU32(b: ByteArray, off: Int, value: Long) {
        b[off] = ((value ushr 24) and 0xFF).toByte()
        b[off + 1] = ((value ushr 16) and 0xFF).toByte()
        b[off + 2] = ((value ushr 8) and 0xFF).toByte()
        b[off + 3] = (value and 0xFF).toByte()
    }

    private fun ipToString(ip: ByteArray): String =
        "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}.${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"

    private fun syncMetrics() {
        _vpnState.update {
            it.copy(
                activeTcpTunnels = activeTunnelsCount.get().coerceAtLeast(0),
                packetsCaptured = packetsCaptured.get(),
                dnsQueriesForwarded = dnsForwarded.get(),
                bytesRx = bytesRx.get(),
                bytesTx = bytesTx.get()
            )
        }
    }

    private fun buildVpnNotification(endpoint: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ClientVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, VPN_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_relay_notif)
            .setContentTitle(getString(R.string.notif_vpn_title))
            .setContentText("全局流量正通过设备A代理 ($endpoint) 转发")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.btn_stop_vpn), stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                VPN_CHANNEL_ID,
                getString(R.string.notif_vpn_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持设备B全局 VPN 隧道在后台持续运行"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private data class SessionKey(
        val srcIp: String,
        val srcPort: Int,
        val dstIp: String,
        val dstPort: Int
    )
}
