package com.example.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.network.ClientVpnService
import com.example.network.DeviceRole
import com.example.network.EventSeverity
import com.example.network.HostEventLogEntry
import com.example.network.HostEventLogger
import com.example.network.ProxyForegroundService
import com.example.network.ProxyServer
import com.example.network.ProxyStats
import com.example.network.ShizukuDiagnosticsState
import com.example.network.VpnClientState
import com.example.network.WifiDirectManager
import com.example.network.WifiDirectState
import com.example.shizuku.ShizukuHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

class RelayLinkViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext

    private val hostEventLogger = HostEventLogger()
    private val wifiDirectManager = WifiDirectManager(appContext, viewModelScope, hostEventLogger)
    private val proxyServer = ProxyServer(wifiDirectManager, hostEventLogger)
    private val shizukuHelper = ShizukuHelper(
        context = appContext,
        scope = viewModelScope,
        eventLogger = hostEventLogger,
        onWifiDroppedPreflightFailure = { msg ->
            _preflightAlertMessage.value = msg
        }
    )

    val wifiDirectState: StateFlow<WifiDirectState> = wifiDirectManager.state
    val proxyStats: StateFlow<ProxyStats> = proxyServer.stats
    val shizukuState: StateFlow<ShizukuDiagnosticsState> = shizukuHelper.state
    val vpnState: StateFlow<VpnClientState> = ClientVpnService.vpnState
    val hostEvents: StateFlow<List<HostEventLogEntry>> = hostEventLogger.events

    private val _selectedRole = MutableStateFlow(DeviceRole.HOST_PHONE_A)
    val selectedRole: StateFlow<DeviceRole> = _selectedRole.asStateFlow()

    private val _proxyPortInput = MutableStateFlow("8080")
    val proxyPortInput: StateFlow<String> = _proxyPortInput.asStateFlow()

    private val _clientProxyHostInput = MutableStateFlow(WifiDirectManager.DEFAULT_GROUP_OWNER_IP)
    val clientProxyHostInput: StateFlow<String> = _clientProxyHostInput.asStateFlow()

    private val _hasWifiDirectPermissions = MutableStateFlow(wifiDirectManager.hasRequiredPermissions())
    val hasWifiDirectPermissions: StateFlow<Boolean> = _hasWifiDirectPermissions.asStateFlow()

    private val _preflightAlertMessage = MutableStateFlow<String?>(null)
    val preflightAlertMessage: StateFlow<String?> = _preflightAlertMessage.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    init {
        hostEventLogger.log("INIT", "RelayLink 引擎初始化完成", EventSeverity.INFO)
        wifiDirectManager.register()
        shizukuHelper.register()

        wifiDirectManager.state
            .onEach { state ->
                proxyServer.updateExitNetworkLabel()
                if (state.groupFormed && state.groupOwnerIp.isNotBlank()) {
                    _clientProxyHostInput.value = state.detectedP2pInterfaceIp ?: state.groupOwnerIp
                }
            }
            .launchIn(viewModelScope)
    }

    fun getRequiredPermissions(): Array<String> = wifiDirectManager.getRequiredPermissions()

    fun onPermissionsResult() {
        val granted = wifiDirectManager.hasRequiredPermissions()
        _hasWifiDirectPermissions.value = granted
        if (granted) {
            wifiDirectManager.refreshConnectionAndGroupInfo()
            hostEventLogger.log("PERM", "Wi-Fi Direct 运行时权限已授予", EventSeverity.SUCCESS)
            _snackbarEvents.tryEmit("Wi-Fi Direct 权限已就绪")
        }
    }

    fun selectRole(role: DeviceRole) {
        _selectedRole.value = role
    }

    fun updateProxyPort(raw: String) {
        _proxyPortInput.value = raw.filter { it.isDigit() }.take(5)
    }

    fun updateClientProxyHost(raw: String) {
        _clientProxyHostInput.value = raw.trim()
    }

    // ==================== 设备A：主机控制与路由 ====================

    fun createP2pGroup() {
        if (!wifiDirectManager.hasRequiredPermissions()) {
            _snackbarEvents.tryEmit("请先授予 Wi-Fi Direct 运行时权限")
            return
        }
        wifiDirectManager.createGroup()
        // 创建 P2P 后进行程序化前置检查 (Pre-flight Check)
        viewModelScope.launch {
            delay(2200L)
            val current = wifiDirectState.value
            if (shizukuState.value.isUserServiceBound) {
                shizukuHelper.runPreflightCheck(
                    isP2pGroupActive = current.groupFormed,
                    isCellularAvailable = current.isCellularConnected
                )
            }
        }
    }

    fun removeP2pGroup() {
        if (proxyStats.value.isRunning) {
            stopProxy()
        }
        wifiDirectManager.removeGroup()
    }

    fun startProxy() {
        val port = _proxyPortInput.value.toIntOrNull()
        if (port == null || port !in 1024..65535) {
            _snackbarEvents.tryEmit("请输入有效的代理端口号 (1024 - 65535)")
            return
        }

        val currentWifi = wifiDirectState.value
        if (shizukuState.value.isUserServiceBound) {
            shizukuHelper.runPreflightCheck(
                isP2pGroupActive = currentWifi.groupFormed,
                isCellularAvailable = currentWifi.isCellularConnected
            )
        }

        if (!currentWifi.isWifiConnected && !(currentWifi.allowMobileDataFallback && currentWifi.isCellularConnected)) {
            val msg = "未检测到活跃的 Wi-Fi 出口 (wlan0)。若硬件不支持并发导致 Wi-Fi 断开，请启用移动数据后备。"
            hostEventLogger.log("PREFLIGHT", msg, EventSeverity.ERROR)
            _preflightAlertMessage.value = msg
            return
        }

        if (!currentWifi.groupFormed) {
            _snackbarEvents.tryEmit("请先创建 Wi-Fi Direct 组，待分配 192.168.49.1 接口后再启动代理")
            return
        }

        val bindIp = currentWifi.detectedP2pInterfaceIp
            ?: currentWifi.groupOwnerIp.ifBlank { WifiDirectManager.DEFAULT_GROUP_OWNER_IP }

        viewModelScope.launch {
            val result = proxyServer.start(bindHost = bindIp, port = port)
            if (result.isSuccess) {
                ProxyForegroundService.start(appContext, "$bindIp:$port")
                _snackbarEvents.tryEmit("代理正在端口 $port 运行 ($bindIp)")
            } else {
                _snackbarEvents.tryEmit(proxyStats.value.lastError ?: "代理启动失败")
            }
        }
    }

    fun stopProxy() {
        proxyServer.stop()
        ProxyForegroundService.stop(appContext)
        _snackbarEvents.tryEmit("代理服务已停止")
    }

    fun clearHostEvents() {
        hostEventLogger.clear()
    }

    fun dismissHardwareAndPreflightAlerts() {
        wifiDirectManager.dismissHardwareError()
        _preflightAlertMessage.value = null
    }

    fun enableMobileDataFallback() {
        wifiDirectManager.enableMobileDataFallback()
        _preflightAlertMessage.value = null
        _snackbarEvents.tryEmit("已启用移动数据作为后备出口")
    }

    fun restoreStrictWifiMode() {
        wifiDirectManager.setStrictWifiMode()
        _snackbarEvents.tryEmit("已恢复严格 Wi-Fi (wlan0) 绑定模式")
    }

    fun recheckHardware() {
        wifiDirectManager.recheckHardwareAndInterfaces()
        shizukuHelper.refreshShizukuStatus()
        if (shizukuState.value.isUserServiceBound) {
            val w = wifiDirectState.value
            shizukuHelper.runPreflightCheck(
                isP2pGroupActive = w.groupFormed,
                isCellularAvailable = w.isCellularConnected
            )
        }
    }

    fun requestShizukuPermission() {
        shizukuHelper.requestPermission()
    }

    fun runShizukuPreflightCheck() {
        val w = wifiDirectState.value
        shizukuHelper.runPreflightCheck(
            isP2pGroupActive = w.groupFormed,
            isCellularAvailable = w.isCellularConnected
        )
    }

    fun applyRoutingViaShizuku() {
        val p2pIface = wifiDirectState.value.detectedP2pInterfaceName ?: "p2p0"
        val wlanIface = wifiDirectState.value.upstreamWifiInterfaceName ?: "wlan0"
        shizukuHelper.applyRoutingViaShizuku(p2pIface, wlanIface)
    }

    // ==================== 设备B：客户端 VPN 与 P2P 发现 ====================

    fun prepareVpnIntent(): Intent? = VpnService.prepare(appContext)

    fun startClientVpn() {
        val host = _clientProxyHostInput.value.ifBlank { WifiDirectManager.DEFAULT_GROUP_OWNER_IP }
        val port = _proxyPortInput.value.toIntOrNull() ?: 8080
        ClientVpnService.start(appContext, host, port)
        _snackbarEvents.tryEmit("正在启动全局 VPN -> $host:$port")
    }

    fun stopClientVpn() {
        ClientVpnService.stop(appContext)
        _snackbarEvents.tryEmit("正在断开 RelayLink VPN")
    }

    fun discoverPeers() {
        wifiDirectManager.discoverPeers()
    }

    fun stopDiscoverPeers() {
        wifiDirectManager.stopPeerDiscovery()
    }

    fun connectToPeer(address: String) {
        wifiDirectManager.connectToPeer(address)
    }

    fun copyProxySettings() {
        val host = _clientProxyHostInput.value.ifBlank { WifiDirectManager.DEFAULT_GROUP_OWNER_IP }
        val port = _proxyPortInput.value.ifBlank { "8080" }
        val text = "$host:$port"
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("RelayLink Proxy", text))
        _snackbarEvents.tryEmit("已复制代理设置: $text")
    }

    fun openSystemWifiSettings() {
        val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            appContext.startActivity(intent)
        }.onFailure {
            _snackbarEvents.tryEmit("无法直接打开 Wi-Fi 设置，请手动前往系统设置")
        }
    }

    override fun onCleared() {
        super.onCleared()
        proxyServer.stop()
        ProxyForegroundService.stop(appContext)
        wifiDirectManager.unregister()
        shizukuHelper.unregister()
    }
}
