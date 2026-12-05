package com.example.network

import android.net.Network

enum class DeviceRole {
    HOST_PHONE_A,
    CLIENT_PHONE_B
}

enum class ShizukuStatus {
    NOT_INSTALLED,
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    READY
}

enum class EventSeverity {
    INFO,
    SUCCESS,
    WARNING,
    ERROR
}

data class HostEventLogEntry(
    val id: Long,
    val timestamp: String,
    val category: String,
    val message: String,
    val severity: EventSeverity = EventSeverity.INFO
)

data class PeerDeviceUi(
    val name: String,
    val address: String,
    val statusLabel: String,
    val isConnected: Boolean
)

data class WifiDirectState(
    val isP2pEnabled: Boolean = false,
    val isDiscovering: Boolean = false,
    val groupFormed: Boolean = false,
    val isGroupOwner: Boolean = false,
    val groupOwnerIp: String = "192.168.49.1",
    val detectedP2pInterfaceName: String? = null,
    val detectedP2pInterfaceIp: String? = null,
    val networkName: String = "",
    val passphrase: String = "",
    val connectedClientCount: Int = 0,
    val connectedClients: List<PeerDeviceUi> = emptyList(),
    val discoveredPeers: List<PeerDeviceUi> = emptyList(),
    val thisDeviceName: String = "",
    val isWifiConnected: Boolean = false,
    val isCellularConnected: Boolean = false,
    val upstreamWifiIp: String? = null,
    val upstreamWifiInterfaceName: String? = null,
    val allowMobileDataFallback: Boolean = false,
    val hasHardwareConcurrencyError: Boolean = false,
    val hardwareErrorMessage: String? = null,
    val lastActionStatus: String = "等待初始化 Wi-Fi Direct"
)

data class ProxyLogEntry(
    val id: Long,
    val timestamp: String,
    val method: String,
    val target: String,
    val status: String
)

data class ProxyStats(
    val isRunning: Boolean = false,
    val bindHost: String = "192.168.49.1",
    val bindPort: Int = 8080,
    val activeConnections: Int = 0,
    val totalRequests: Long = 0L,
    val bytesRx: Long = 0L,
    val bytesTx: Long = 0L,
    val exitNetworkLabel: String = "未检测到出口网络",
    val isStrictWifiMode: Boolean = true,
    val lastError: String? = null,
    val recentLogs: List<ProxyLogEntry> = emptyList()
)

data class VpnClientState(
    val isRunning: Boolean = false,
    val proxyHost: String = "192.168.49.1",
    val proxyPort: Int = 8080,
    val activeTcpTunnels: Int = 0,
    val dnsQueriesForwarded: Long = 0L,
    val packetsCaptured: Long = 0L,
    val bytesRx: Long = 0L,
    val bytesTx: Long = 0L,
    val lastStatus: String = "VPN 未启动",
    val lastError: String? = null
)

data class ShizukuDiagnosticsState(
    val status: ShizukuStatus = ShizukuStatus.NOT_INSTALLED,
    val shizukuUid: Int = -1,
    val isUserServiceBound: Boolean = false,
    val hasWlanInterfaceUp: Boolean? = null,
    val hasP2pInterfaceUp: Boolean? = null,
    val concurrencyVerdict: String = "尚未执行 Shizuku 前置检查",
    val interfaceDump: String = "",
    val routeDump: String = "",
    val lastCommandOutput: String = "",
    val isRunningCommand: Boolean = false
)

interface UpstreamNetworkProvider {
    fun getWifiExitNetwork(): Network?
    fun getFallbackCellularNetwork(): Network?
    fun isCellularFallbackAllowed(): Boolean
    fun getExitNetworkDescription(): String
}
