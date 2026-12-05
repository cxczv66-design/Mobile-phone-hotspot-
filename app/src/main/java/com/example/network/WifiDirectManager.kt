package com.example.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 模块1：Wi-Fi Direct 链路管理器 (手机A 作为 Group Owner，手机B 作为 Client)
 * 同时负责硬件 Wi-Fi/P2P 并发检测与严格出口网络 (wlan0) 提供。
 */
class WifiDirectManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val eventLogger: HostEventLogger
) : UpstreamNetworkProvider {

    companion object {
        private const val TAG = "RelayLink.WifiDirect"
        const val DEFAULT_GROUP_OWNER_IP = "192.168.49.1"
    }

    private val wifiP2pManager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    private var channel: WifiP2pManager.Channel? = null

    private val connectivityManager: ConnectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _state = MutableStateFlow(WifiDirectState())
    val state: StateFlow<WifiDirectState> = _state.asStateFlow()

    @Volatile
    private var upstreamWifiNetwork: Network? = null

    @Volatile
    private var upstreamCellularNetwork: Network? = null

    @Volatile
    private var wasWifiConnectedWhenStartingP2p = false

    private var concurrencyCheckJob: Job? = null
    private var isRegistered = false

    private val intentFilter = IntentFilter().apply {
        addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val stateCode = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    )
                    val enabled = stateCode == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    _state.update {
                        it.copy(
                            isP2pEnabled = enabled,
                            lastActionStatus = if (enabled) "Wi-Fi Direct 已启用" else "Wi-Fi Direct 未开启（请打开系统 Wi-Fi）"
                        )
                    }
                    eventLogger.log(
                        "P2P",
                        if (enabled) "P2P 已激活 (硬件支持就绪)" else "P2P 状态关闭",
                        if (enabled) EventSeverity.SUCCESS else EventSeverity.WARNING
                    )
                }

                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> refreshConnectionAndGroupInfo()

                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val device: WifiP2pDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE, WifiP2pDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                    }
                    device?.let { dev ->
                        _state.update { it.copy(thisDeviceName = dev.deviceName ?: "本机") }
                    }
                }
            }
        }
    }

    private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            upstreamWifiNetwork = network
            updateUpstreamSummary()
            eventLogger.log("WIFI", "检测到上游 Wi-Fi 网络可用", EventSeverity.SUCCESS)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            upstreamWifiNetwork = network
            val ipv4 = linkProperties.linkAddresses
                .map { it.address }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
            _state.update {
                it.copy(
                    isWifiConnected = true,
                    upstreamWifiIp = ipv4,
                    upstreamWifiInterfaceName = linkProperties.interfaceName
                )
            }
        }

        override fun onLost(network: Network) {
            if (upstreamWifiNetwork == network) {
                upstreamWifiNetwork = null
            }
            updateUpstreamSummary()
            eventLogger.log("WIFI", "上游 Wi-Fi (wlan0) 连接已断开", EventSeverity.WARNING)

            // [HARDWARE_CONCURRENCY_CHECK]
            if (wasWifiConnectedWhenStartingP2p && (_state.value.groupFormed || _state.value.isP2pEnabled)) {
                Log.w(TAG, "Upstream Wi-Fi lost after P2P activation - hardware likely lacks STA+P2P concurrency")
                triggerConcurrencyFailureAlert()
            }
        }
    }

    private val cellularNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            upstreamCellularNetwork = network
            updateUpstreamSummary()
        }

        override fun onLost(network: Network) {
            if (upstreamCellularNetwork == network) {
                upstreamCellularNetwork = null
            }
            updateUpstreamSummary()
        }
    }

    fun hasRequiredPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun getRequiredPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return list.toTypedArray()
    }

    fun register() {
        if (isRegistered) return
        if (wifiP2pManager == null) {
            _state.update {
                it.copy(
                    isP2pEnabled = false,
                    hasHardwareConcurrencyError = true,
                    hardwareErrorMessage = "当前设备系统不支持 Wi-Fi Direct (WifiP2pManager 不可用)。"
                )
            }
            eventLogger.log("P2P", "设备不支持 WifiP2pManager", EventSeverity.ERROR)
            return
        }

        channel = wifiP2pManager.initialize(context, Looper.getMainLooper(), null)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(p2pReceiver, intentFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(p2pReceiver, intentFilter)
        }

        val wifiReq = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cellReq = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()

        runCatching {
            connectivityManager.registerNetworkCallback(wifiReq, wifiNetworkCallback)
            connectivityManager.registerNetworkCallback(cellReq, cellularNetworkCallback)
        }.onFailure { e ->
            Log.e(TAG, "Failed to register network callbacks", e)
        }

        isRegistered = true
        snapshotInitialUpstreamNetworks()
        refreshP2pInterfaceAddress()
        if (hasRequiredPermissions()) {
            refreshConnectionAndGroupInfo()
        }
    }

    fun unregister() {
        if (!isRegistered) return
        concurrencyCheckJob?.cancel()
        runCatching { context.unregisterReceiver(p2pReceiver) }
        runCatching { connectivityManager.unregisterNetworkCallback(wifiNetworkCallback) }
        runCatching { connectivityManager.unregisterNetworkCallback(cellularNetworkCallback) }
        isRegistered = false
    }

    private fun snapshotInitialUpstreamNetworks() {
        @Suppress("DEPRECATION")
        val allNetworks = connectivityManager.allNetworks
        var wifiNet: Network? = null
        var cellNet: Network? = null
        var wifiIp: String? = null
        var wifiIface: String? = null

        for (net in allNetworks) {
            val caps = connectivityManager.getNetworkCapabilities(net) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                wifiNet = net
                val lp = connectivityManager.getLinkProperties(net)
                wifiIface = lp?.interfaceName
                wifiIp = lp?.linkAddresses
                    ?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                cellNet = net
            }
        }
        upstreamWifiNetwork = wifiNet
        upstreamCellularNetwork = cellNet
        _state.update {
            it.copy(
                isWifiConnected = wifiNet != null,
                isCellularConnected = cellNet != null,
                upstreamWifiIp = wifiIp,
                upstreamWifiInterfaceName = wifiIface
            )
        }
    }

    private fun updateUpstreamSummary() {
        val hasWifi = upstreamWifiNetwork != null
        val hasCell = upstreamCellularNetwork != null
        val lp = upstreamWifiNetwork?.let { connectivityManager.getLinkProperties(it) }
        val wifiIp = lp?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
        _state.update {
            it.copy(
                isWifiConnected = hasWifi,
                isCellularConnected = hasCell,
                upstreamWifiIp = wifiIp,
                upstreamWifiInterfaceName = lp?.interfaceName ?: it.upstreamWifiInterfaceName
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun createGroup() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return

        if (!hasRequiredPermissions()) {
            _state.update { it.copy(lastActionStatus = "缺少 Wi-Fi Direct 运行时权限，请先授权") }
            return
        }

        wasWifiConnectedWhenStartingP2p = _state.value.isWifiConnected
        _state.update {
            it.copy(
                hasHardwareConcurrencyError = false,
                hardwareErrorMessage = null,
                lastActionStatus = "正在创建 Wi-Fi Direct 组 (Group Owner)..."
            )
        }
        eventLogger.log("P2P", "正在创建 Wi-Fi Direct 组 (GO)...", EventSeverity.INFO)

        try {
            mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _state.update { it.copy(lastActionStatus = "P2P 组创建成功，等待分配 192.168.49.1...") }
                    eventLogger.log("P2P", "P2P 已激活：Group Owner 建组指令成功", EventSeverity.SUCCESS)
                    refreshConnectionAndGroupInfo()
                    scheduleHardwareConcurrencyCheck()
                }

                override fun onFailure(reason: Int) {
                    val reasonMsg = mapP2pFailureReason(reason)
                    eventLogger.log("P2P", "建组失败: $reasonMsg", EventSeverity.ERROR)
                    val isConcurrencySuspected = wasWifiConnectedWhenStartingP2p &&
                        (reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR)
                    _state.update {
                        it.copy(
                            lastActionStatus = "创建 P2P 组失败: $reasonMsg",
                            hasHardwareConcurrencyError = isConcurrencySuspected || reason == WifiP2pManager.P2P_UNSUPPORTED,
                            hardwareErrorMessage = if (reason == WifiP2pManager.P2P_UNSUPPORTED) {
                                "您的设备硬件不支持 Wi-Fi Direct，此方案不可用。"
                            } else if (isConcurrencySuspected) {
                                "您的手机不支持Wi-Fi并发，wlan0 无法与 P2P 共存。建议改用移动数据作为后备方案。"
                            } else null
                        )
                    }
                }
            })
        } catch (se: SecurityException) {
            eventLogger.log("P2P", "权限不足: ${se.message}", EventSeverity.ERROR)
            _state.update { it.copy(lastActionStatus = "权限不足: ${se.message}") }
        }
    }

    private fun scheduleHardwareConcurrencyCheck() {
        concurrencyCheckJob?.cancel()
        concurrencyCheckJob = scope.launch(Dispatchers.Main) {
            delay(2000L)
            refreshP2pInterfaceAddress()
            snapshotInitialUpstreamNetworks()
            if (wasWifiConnectedWhenStartingP2p && upstreamWifiNetwork == null) {
                triggerConcurrencyFailureAlert()
            }
        }
    }

    private fun triggerConcurrencyFailureAlert() {
        eventLogger.log(
            "HARDWARE",
            "前置并发检查失败：P2P 启动后 wlan0 断开，建议改用移动数据后备",
            EventSeverity.ERROR
        )
        _state.update {
            it.copy(
                hasHardwareConcurrencyError = true,
                hardwareErrorMessage = "您的手机不支持Wi-Fi并发，wlan0 已在启动 Wi-Fi Direct 后断开。建议改用移动数据作为后备出口，或尝试 USB 共享。",
                lastActionStatus = "检测到 Wi-Fi 与 P2P 冲突：wlan0 已断开"
            )
        }
    }

    fun enableMobileDataFallback() {
        _state.update {
            it.copy(
                allowMobileDataFallback = true,
                hasHardwareConcurrencyError = false
            )
        }
        eventLogger.log("ROUTE", "已切换为移动数据后备出口模式", EventSeverity.WARNING)
    }

    fun setStrictWifiMode() {
        _state.update { it.copy(allowMobileDataFallback = false) }
        eventLogger.log("ROUTE", "已启用严格 Wi-Fi (wlan0) 出口绑定模式", EventSeverity.INFO)
    }

    fun dismissHardwareError() {
        _state.update { it.copy(hasHardwareConcurrencyError = false) }
    }

    fun recheckHardwareAndInterfaces() {
        snapshotInitialUpstreamNetworks()
        refreshP2pInterfaceAddress()
        if (hasRequiredPermissions()) {
            refreshConnectionAndGroupInfo()
        }
    }

    fun removeGroup() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return
        wasWifiConnectedWhenStartingP2p = false
        concurrencyCheckJob?.cancel()

        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                eventLogger.log("P2P", "已解散 Wi-Fi Direct 组", EventSeverity.INFO)
                _state.update {
                    it.copy(
                        groupFormed = false,
                        isGroupOwner = false,
                        networkName = "",
                        passphrase = "",
                        connectedClientCount = 0,
                        connectedClients = emptyList(),
                        detectedP2pInterfaceName = null,
                        detectedP2pInterfaceIp = null,
                        lastActionStatus = "已解散 Wi-Fi Direct 组"
                    )
                }
            }

            override fun onFailure(reason: Int) {
                eventLogger.log("P2P", "解散 P2P 组失败: ${mapP2pFailureReason(reason)}", EventSeverity.ERROR)
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!hasRequiredPermissions()) {
            _state.update { it.copy(lastActionStatus = "请先授予 Wi-Fi Direct 权限") }
            return
        }
        try {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _state.update { it.copy(isDiscovering = true, lastActionStatus = "正在扫描附近的 Wi-Fi Direct 主机...") }
                }

                override fun onFailure(reason: Int) {
                    _state.update { it.copy(isDiscovering = false, lastActionStatus = "扫描失败: ${mapP2pFailureReason(reason)}") }
                }
            })
        } catch (se: SecurityException) {
            _state.update { it.copy(lastActionStatus = "缺少扫描权限: ${se.message}") }
        }
    }

    fun stopPeerDiscovery() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return
        mgr.stopPeerDiscovery(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.update { it.copy(isDiscovering = false, lastActionStatus = "已停止扫描") }
            }

            override fun onFailure(reason: Int) {
                _state.update { it.copy(isDiscovering = false) }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connectToPeer(deviceAddress: String) {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!hasRequiredPermissions()) return

        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = 0
        }

        try {
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _state.update { it.copy(lastActionStatus = "已向主机发起连接请求，等待确认...") }
                }

                override fun onFailure(reason: Int) {
                    _state.update { it.copy(lastActionStatus = "连接主机失败: ${mapP2pFailureReason(reason)}") }
                }
            })
        } catch (se: SecurityException) {
            _state.update { it.copy(lastActionStatus = "连接权限异常: ${se.message}") }
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestPeers() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!hasRequiredPermissions()) return

        try {
            mgr.requestPeers(ch) { peers: WifiP2pDeviceList? ->
                val uiList = peers?.deviceList?.map { dev ->
                    PeerDeviceUi(
                        name = dev.deviceName?.ifBlank { dev.deviceAddress } ?: "未知设备",
                        address = dev.deviceAddress ?: "",
                        statusLabel = mapDeviceStatus(dev.status),
                        isConnected = dev.status == WifiP2pDevice.CONNECTED
                    )
                }.orEmpty()
                _state.update { it.copy(discoveredPeers = uiList) }
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "requestPeers skipped due to permission", se)
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshConnectionAndGroupInfo() {
        val mgr = wifiP2pManager ?: return
        val ch = channel ?: return

        mgr.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
            if (info != null) {
                val goIp = info.groupOwnerAddress?.hostAddress ?: DEFAULT_GROUP_OWNER_IP
                if (info.groupFormed) {
                    eventLogger.log(
                        "P2P",
                        "P2P 已激活 (${if (info.isGroupOwner) "Group Owner" else "Client"} @ $goIp)",
                        EventSeverity.SUCCESS
                    )
                }
                _state.update {
                    it.copy(
                        groupFormed = info.groupFormed,
                        isGroupOwner = info.isGroupOwner,
                        groupOwnerIp = goIp,
                        lastActionStatus = if (info.groupFormed) {
                            if (info.isGroupOwner) "Wi-Fi Direct 组已就绪 (Group Owner: $goIp)"
                            else "已连接到 Group Owner ($goIp)"
                        } else it.lastActionStatus
                    )
                }
                refreshP2pInterfaceAddress()
            }
        }

        if (hasRequiredPermissions()) {
            try {
                mgr.requestGroupInfo(ch) { group: WifiP2pGroup? ->
                    if (group != null) {
                        val clients = group.clientList.map { dev ->
                            PeerDeviceUi(
                                name = dev.deviceName?.ifBlank { dev.deviceAddress } ?: "已连接设备",
                                address = dev.deviceAddress ?: "",
                                statusLabel = "已接入",
                                isConnected = true
                            )
                        }
                        _state.update {
                            it.copy(
                                groupFormed = true,
                                isGroupOwner = group.isGroupOwner,
                                networkName = group.networkName ?: "",
                                passphrase = group.passphrase ?: "",
                                connectedClientCount = clients.size,
                                connectedClients = clients
                            )
                        }
                    }
                }
            } catch (se: SecurityException) {
                Log.w(TAG, "requestGroupInfo skipped due to permission", se)
            }
        }
    }

    fun refreshP2pInterfaceAddress() {
        scope.launch(Dispatchers.IO) {
            var p2pName: String? = null
            var p2pIp: String? = null
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    val name = iface.name ?: continue
                    if (!iface.isUp || iface.isLoopback) continue
                    if (name.startsWith("p2p", ignoreCase = true)) {
                        val addrs = iface.inetAddresses
                        while (addrs.hasMoreElements()) {
                            val addr = addrs.nextElement()
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                p2pName = name
                                p2pIp = addr.hostAddress
                                break
                            }
                        }
                    }
                    if (p2pIp != null) break
                }
            }
            _state.update {
                it.copy(
                    detectedP2pInterfaceName = p2pName,
                    detectedP2pInterfaceIp = p2pIp,
                    groupOwnerIp = p2pIp ?: it.groupOwnerIp
                )
            }
        }
    }

    override fun getWifiExitNetwork(): Network? = upstreamWifiNetwork

    override fun getFallbackCellularNetwork(): Network? = upstreamCellularNetwork

    override fun isCellularFallbackAllowed(): Boolean = _state.value.allowMobileDataFallback

    override fun getExitNetworkDescription(): String {
        return when {
            upstreamWifiNetwork != null ->
                "严格绑定 Wi-Fi (${_state.value.upstreamWifiInterfaceName ?: "wlan0"} · ${_state.value.upstreamWifiIp ?: "已连接"})"
            _state.value.allowMobileDataFallback && upstreamCellularNetwork != null ->
                "移动数据后备出口 (Cellular)"
            else ->
                "未检测到可用 Wi-Fi 出口 (wlan0 断开)"
        }
    }

    private fun mapP2pFailureReason(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "设备不支持 Wi-Fi Direct (P2P_UNSUPPORTED)"
        WifiP2pManager.BUSY -> "Wi-Fi 框架正忙或硬件并发冲突 (BUSY)"
        WifiP2pManager.ERROR -> "内部错误 (ERROR)"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "无服务请求"
        else -> "未知错误码 ($reason)"
    }

    private fun mapDeviceStatus(status: Int): String = when (status) {
        WifiP2pDevice.CONNECTED -> "已连接"
        WifiP2pDevice.INVITED -> "邀请中"
        WifiP2pDevice.FAILED -> "失败"
        WifiP2pDevice.AVAILABLE -> "可连接"
        WifiP2pDevice.UNAVAILABLE -> "不可用"
        else -> "未知"
    }
}
