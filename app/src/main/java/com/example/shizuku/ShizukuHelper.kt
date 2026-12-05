package com.example.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import com.example.BuildConfig
import com.example.network.EventSeverity
import com.example.network.HostEventLogger
import com.example.network.ShizukuDiagnosticsState
import com.example.network.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/**
 * 模块2 & 3（升级）：Shizuku 集成、前置检查 (Pre-flight Check) 与路由管理
 *
 * 核心职责：
 * 1. 前置检查：开启热点 / Wi-Fi Direct 前后，通过 Shizuku 检查 `wlan0` 接口是否仍然活跃；
 *    如果因硬件并发限制导致 `wlan0` 断开，回调触发清晰的 AlertDialog 提示用户改用移动数据。
 * 2. 路由管理：通过 Shizuku (ADB Shell) 执行 `ip rule` 与 `ip route` 命令，
 *    尝试将来自 `p2p0` 的数据包正确路由到 `wlan0`。
 * 3. 降级模式：未安装或未授权 Shizuku 时安全降级，不影响 Wi-Fi Direct 与 ProxyServer 运行。
 */
class ShizukuHelper(
    private val context: Context,
    private val scope: CoroutineScope,
    private val eventLogger: HostEventLogger,
    private val onWifiDroppedPreflightFailure: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "RelayLink.Shizuku"
        private const val SHIZUKU_MANAGER_PKG = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 10042
    }

    private val _state = MutableStateFlow(ShizukuDiagnosticsState())
    val state: StateFlow<ShizukuDiagnosticsState> = _state.asStateFlow()

    @Volatile
    private var userService: IRelayNetworkService? = null

    private var listenersRegistered = false

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, RelayUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_net_diag")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                val aidl = IRelayNetworkService.Stub.asInterface(service)
                userService = aidl
                val uid = runCatching { aidl.uid }.getOrDefault(-1)
                Log.i(TAG, "RelayUserService connected (uid=$uid)")
                eventLogger.log("SHIZUKU", "Shizuku UserService 已绑定 (UID=$uid)", EventSeverity.SUCCESS)
                _state.update {
                    it.copy(
                        isUserServiceBound = true,
                        shizukuUid = uid
                    )
                }
                runPreflightCheck()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "RelayUserService disconnected")
            userService = null
            _state.update { it.copy(isUserServiceBound = false) }
            eventLogger.log("SHIZUKU", "Shizuku UserService 已断开", EventSeverity.WARNING)
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshShizukuStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        userService = null
        _state.update {
            it.copy(
                status = if (isShizukuAppInstalled()) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED,
                isUserServiceBound = false,
                shizukuUid = -1
            )
        }
    }

    // [SHIZUKU_PERMISSION_REQUEST] 监听 Shizuku 授权弹窗返回结果
    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                eventLogger.log(
                    "SHIZUKU",
                    if (granted) "Shizuku 权限已授予" else "Shizuku 权限被拒绝",
                    if (granted) EventSeverity.SUCCESS else EventSeverity.WARNING
                )
                refreshShizukuStatus()
                if (granted) {
                    bindUserServiceIfReady()
                }
            }
        }

    fun register() {
        if (listenersRegistered) return
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        listenersRegistered = true
        refreshShizukuStatus()
    }

    fun unregister() {
        if (!listenersRegistered) return
        runCatching {
            if (userService != null) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        }
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        listenersRegistered = false
    }

    fun refreshShizukuStatus() {
        val installed = isShizukuAppInstalled()
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

        val status = when {
            !binderAlive && !installed -> ShizukuStatus.NOT_INSTALLED
            !binderAlive -> ShizukuStatus.NOT_RUNNING
            else -> {
                val hasPerm = runCatching {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                if (hasPerm) ShizukuStatus.READY else ShizukuStatus.PERMISSION_REQUIRED
            }
        }

        val uid = if (status == ShizukuStatus.READY) {
            runCatching { Shizuku.getUid() }.getOrDefault(-1)
        } else -1

        _state.update { it.copy(status = status, shizukuUid = uid) }

        if (status == ShizukuStatus.READY && userService == null) {
            bindUserServiceIfReady()
        }
    }

    /**
     * [SHIZUKU_PERMISSION_REQUEST]
     * 请求 Shizuku 权限的入口：由用户点击“请求 Shizuku 授权”按钮触发。
     */
    fun requestPermission() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            refreshShizukuStatus()
            return
        }
        if (Shizuku.isPreV11()) {
            _state.update {
                it.copy(lastCommandOutput = "Shizuku 版本过旧 (< v11)，请升级 Shizuku。")
            }
            return
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            refreshShizukuStatus()
            bindUserServiceIfReady()
        } else {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        }
    }

    private fun bindUserServiceIfReady() {
        if (userService != null) return
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return
        if (runCatching { Shizuku.checkSelfPermission() }.getOrNull() != PackageManager.PERMISSION_GRANTED) return

        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { e ->
            Log.e(TAG, "bindUserService failed", e)
            eventLogger.log("SHIZUKU", "绑定 UserService 失败: ${e.message}", EventSeverity.ERROR)
        }
    }

    /**
     * 前置检查 (Pre-flight Check)：
     * 通过 Shizuku 检查 `wlan0` 接口是否仍然处于 UP 且拥有 IPv4 地址。
     * 若在 Wi-Fi Direct / P2P 激活时发现 `wlan0` 已经断开，立即回调触发 AlertDialog 建议改用移动数据。
     */
    fun runPreflightCheck(
        isP2pGroupActive: Boolean = false,
        isCellularAvailable: Boolean = false
    ) {
        val service = userService
        if (service == null) {
            refreshShizukuStatus()
            if (_state.value.status == ShizukuStatus.READY) {
                bindUserServiceIfReady()
            }
            return
        }

        scope.launch(Dispatchers.IO) {
            _state.update { it.copy(isRunningCommand = true) }
            val addrOutput = runCatching { service.inspectNetworkInterfaces() }
                .getOrElse { "调用失败: ${it.message}" }
            val routeOutput = runCatching { service.inspectRoutingTables() }
                .getOrElse { "读取路由表失败: ${it.message}" }

            val connectivityBinderOk = runCatching {
                val rawBinder = SystemServiceHelper.getSystemService("connectivity")
                rawBinder != null && ShizukuBinderWrapper(rawBinder).pingBinder()
            }.getOrDefault(false)

            val parsed = parseInterfacesFromIpAddr(addrOutput)
            val wlanLostDuringP2p = !parsed.hasWlanIp && (parsed.hasP2pIp || isP2pGroupActive)

            val verdict = when {
                parsed.hasWlanIp && parsed.hasP2pIp ->
                    "前置检查通过：wlan (${parsed.wlanName}) 与 p2p (${parsed.p2pName}) 并发正常"
                wlanLostDuringP2p ->
                    "前置检查失败：wlan0 已断开，硬件不支持并发！建议改用移动数据作为后备方案"
                parsed.hasWlanIp && !parsed.hasP2pIp ->
                    "wlan (${parsed.wlanName}) 在线，等待启动 P2P 组"
                else ->
                    if (isCellularAvailable) "未检测到活跃 wlan0，当前仅移动数据在线"
                    else "硬件不支持，请连接移动数据后重试"
            }

            eventLogger.log(
                "PREFLIGHT",
                verdict,
                if (wlanLostDuringP2p) EventSeverity.ERROR else EventSeverity.INFO
            )

            if (wlanLostDuringP2p) {
                onWifiDroppedPreflightFailure(
                    "前置检查发现 wlan0 在开启 Wi-Fi Direct 后已断开（硬件限制不支持并发）。建议您改用移动数据作为后备出口，或使用 USB 网络共享。"
                )
            }

            _state.update {
                it.copy(
                    isRunningCommand = false,
                    hasWlanInterfaceUp = parsed.hasWlanIp,
                    hasP2pInterfaceUp = parsed.hasP2pIp,
                    concurrencyVerdict = verdict,
                    interfaceDump = addrOutput,
                    routeDump = routeOutput,
                    lastCommandOutput = "Connectivity ShizukuBinderWrapper=${if (connectivityBinderOk) "OK" else "N/A"}\n$verdict"
                )
            }
        }
    }

    /**
     * 通过 Shizuku 执行 ip rule 与 ip route 命令，配置 p2p0 -> wlan0 策略路由
     */
    fun applyRoutingViaShizuku(p2pInterface: String?, wlanInterface: String?) {
        val service = userService
        if (service == null) {
            val msg = "Shizuku UserService 未连接，无法执行 ip rule / ip route 命令。"
            eventLogger.log("SHIZUKU", msg, EventSeverity.WARNING)
            _state.update { it.copy(lastCommandOutput = msg) }
            return
        }

        scope.launch(Dispatchers.IO) {
            _state.update { it.copy(isRunningCommand = true) }
            val result = runCatching {
                service.applyExperimentalPolicyRoute(p2pInterface, wlanInterface)
            }.getOrElse { "执行异常: ${it.message}" }

            val ok = !result.contains("Operation not permitted", ignoreCase = true)
            eventLogger.log(
                "ROUTE",
                if (ok) "Shizuku 策略路由执行完成 (${p2pInterface ?: "p2p0"} -> ${wlanInterface ?: "wlan0"})"
                else "Shizuku ip rule 权限受限 (非Root)，已由 ProxyServer.bindSocket 兜底",
                if (ok) EventSeverity.SUCCESS else EventSeverity.WARNING
            )

            _state.update {
                it.copy(
                    isRunningCommand = false,
                    lastCommandOutput = result
                )
            }
        }
    }

    private fun isShizukuAppInstalled(): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_MANAGER_PKG, 0)
            true
        }.getOrDefault(false)
    }

    private data class ParsedIpInterfaces(
        val hasWlanIp: Boolean,
        val wlanName: String?,
        val hasP2pIp: Boolean,
        val p2pName: String?
    )

    private fun parseInterfacesFromIpAddr(output: String): ParsedIpInterfaces {
        var currentIface: String? = null
        var wlanName: String? = null
        var p2pName: String? = null
        var hasWlanIp = false
        var hasP2pIp = false

        val ifaceHeaderRegex = Regex("""^\d+:\s+([^:@]+)[@:]?.*""")
        for (rawLine in output.lines()) {
            val line = rawLine.trim()
            val headerMatch = ifaceHeaderRegex.matchEntire(line)
            if (headerMatch != null) {
                currentIface = headerMatch.groupValues[1]
            } else if (line.startsWith("inet ") && currentIface != null) {
                val iface = currentIface
                when {
                    iface.startsWith("p2p", ignoreCase = true) -> {
                        hasP2pIp = true
                        p2pName = iface
                    }
                    iface.startsWith("wlan", ignoreCase = true) -> {
                        hasWlanIp = true
                        wlanName = iface
                    }
                }
            }
        }
        return ParsedIpInterfaces(hasWlanIp, wlanName, hasP2pIp, p2pName)
    }
}
