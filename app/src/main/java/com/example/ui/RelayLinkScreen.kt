package com.example.ui

import android.app.Activity
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.WifiFind
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.network.DeviceRole
import com.example.network.ProxyStats
import com.example.network.ShizukuDiagnosticsState
import com.example.network.ShizukuStatus
import com.example.network.WifiDirectManager
import com.example.network.WifiDirectState
import com.example.ui.components.ClientVpnControlCard
import com.example.ui.components.CompatibilityWarningCard
import com.example.ui.components.HostEventLogCard
import com.example.ui.components.PermissionRequestBanner
import com.example.ui.components.ProxyEndpointCopyCard
import com.example.ui.components.RelayTopologyHeroCard
import com.example.ui.components.RoleSwitcherBar
import com.example.ui.components.StatusPill
import com.example.ui.components.TerminalOutputBox
import com.example.ui.theme.JetBrainsMonoFamily

@Composable
fun RelayLinkScreen(
    viewModel: RelayLinkViewModel
) {
    val wifiState by viewModel.wifiDirectState.collectAsStateWithLifecycle()
    val proxyStats by viewModel.proxyStats.collectAsStateWithLifecycle()
    val shizukuState by viewModel.shizukuState.collectAsStateWithLifecycle()
    val vpnState by viewModel.vpnState.collectAsStateWithLifecycle()
    val hostEvents by viewModel.hostEvents.collectAsStateWithLifecycle()
    val selectedRole by viewModel.selectedRole.collectAsStateWithLifecycle()
    val portInput by viewModel.proxyPortInput.collectAsStateWithLifecycle()
    val clientProxyHost by viewModel.clientProxyHostInput.collectAsStateWithLifecycle()
    val hasPermissions by viewModel.hasWifiDirectPermissions.collectAsStateWithLifecycle()
    val preflightAlert by viewModel.preflightAlertMessage.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.onPermissionsResult()
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.startClientVpn()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    // 硬件并发 / Shizuku 前置检查失败弹窗：建议改用移动数据作为后备方案
    val activeAlertMsg = preflightAlert ?: if (wifiState.hasHardwareConcurrencyError) {
        wifiState.hardwareErrorMessage ?: stringResource(R.string.err_concurrency_msg)
    } else null

    if (activeAlertMsg != null) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissHardwareAndPreflightAlerts() },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = {
                Text(text = stringResource(R.string.err_concurrency_title))
            },
            text = {
                Text(text = activeAlertMsg)
            },
            confirmButton = {
                if (wifiState.isCellularConnected) {
                    Button(
                        onClick = { viewModel.enableMobileDataFallback() },
                        modifier = Modifier.testTag("use_mobile_fallback_button")
                    ) {
                        Text(stringResource(R.string.btn_use_mobile_fallback))
                    }
                } else {
                    Button(
                        onClick = { viewModel.dismissHardwareAndPreflightAlerts() },
                        modifier = Modifier.testTag("concurrency_dialog_ok")
                    ) {
                        Text(stringResource(R.string.btn_dismiss))
                    }
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { viewModel.recheckHardware() },
                        modifier = Modifier.testTag("concurrency_dialog_retry")
                    ) {
                        Text(stringResource(R.string.btn_retry_check))
                    }
                    if (wifiState.isCellularConnected) {
                        TextButton(
                            onClick = { viewModel.dismissHardwareAndPreflightAlerts() },
                            modifier = Modifier.testTag("concurrency_dialog_ok")
                        ) {
                            Text(stringResource(R.string.btn_dismiss))
                        }
                    }
                }
            }
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    RelayTopBar(
                        wifiState = wifiState,
                        proxyStats = proxyStats,
                        vpnRunning = vpnState.isRunning,
                        onRefresh = { viewModel.recheckHardware() }
                    )
                }

                item {
                    RoleSwitcherBar(
                        selectedRole = selectedRole,
                        onSelectRole = { viewModel.selectRole(it) }
                    )
                }

                if (!hasPermissions) {
                    item {
                        PermissionRequestBanner(
                            isApi33Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                            onGrantClick = {
                                permissionLauncher.launch(viewModel.getRequiredPermissions())
                            }
                        )
                    }
                }

                item {
                    RelayTopologyHeroCard(
                        wifiState = wifiState,
                        proxyStats = proxyStats,
                        vpnState = vpnState,
                        selectedRole = selectedRole
                    )
                }

                if (selectedRole == DeviceRole.HOST_PHONE_A) {
                    item {
                        HostControlCard(
                            wifiState = wifiState,
                            proxyStats = proxyStats,
                            portInput = portInput,
                            onPortChange = { viewModel.updateProxyPort(it) },
                            onCreateGroup = { viewModel.createP2pGroup() },
                            onRemoveGroup = { viewModel.removeP2pGroup() },
                            onStartProxy = { viewModel.startProxy() },
                            onStopProxy = { viewModel.stopProxy() },
                            onRestoreStrictWifi = { viewModel.restoreStrictWifiMode() }
                        )
                    }

                    item {
                        HostEventLogCard(
                            events = hostEvents,
                            onClearLogs = { viewModel.clearHostEvents() }
                        )
                    }

                    item {
                        ShizukuDiagnosticsCard(
                            shizukuState = shizukuState,
                            onRequestPermission = { viewModel.requestShizukuPermission() },
                            onRunPreflight = { viewModel.runShizukuPreflightCheck() },
                            onApplyRouting = { viewModel.applyRoutingViaShizuku() }
                        )
                    }

                    item {
                        ProxyEndpointCopyCard(
                            ip = wifiState.detectedP2pInterfaceIp
                                ?: wifiState.groupOwnerIp.ifBlank { WifiDirectManager.DEFAULT_GROUP_OWNER_IP },
                            port = portInput.ifBlank { "8080" },
                            onCopyClick = { viewModel.copyProxySettings() }
                        )
                    }
                } else {
                    item {
                        ClientVpnControlCard(
                            vpnState = vpnState,
                            proxyHost = clientProxyHost,
                            proxyPort = portInput.ifBlank { "8080" },
                            onToggleVpn = {
                                if (vpnState.isRunning) {
                                    viewModel.stopClientVpn()
                                } else {
                                    val prepareIntent = viewModel.prepareVpnIntent()
                                    if (prepareIntent != null) {
                                        vpnPermissionLauncher.launch(prepareIntent)
                                    } else {
                                        viewModel.startClientVpn()
                                    }
                                }
                            }
                        )
                    }

                    item {
                        ClientDiscoveryCard(
                            wifiState = wifiState,
                            proxyHostInput = clientProxyHost,
                            onProxyHostChange = { viewModel.updateClientProxyHost(it) },
                            onStartDiscover = { viewModel.discoverPeers() },
                            onStopDiscover = { viewModel.stopDiscoverPeers() },
                            onConnectPeer = { viewModel.connectToPeer(it) }
                        )
                    }

                    item {
                        ProxyEndpointCopyCard(
                            ip = clientProxyHost.ifBlank { WifiDirectManager.DEFAULT_GROUP_OWNER_IP },
                            port = portInput.ifBlank { "8080" },
                            onCopyClick = { viewModel.copyProxySettings() },
                            onOpenWifiSettingsClick = { viewModel.openSystemWifiSettings() }
                        )
                    }
                }

                item {
                    CompatibilityWarningCard()
                }

                item {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun RelayTopBar(
    wifiState: WifiDirectState,
    proxyStats: ProxyStats,
    vpnRunning: Boolean,
    onRefresh: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.relaylink_icon_1796482091595),
                contentDescription = stringResource(R.string.app_name),
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(11.dp))
            )
            Column {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = stringResource(R.string.app_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val pillText = when {
                proxyStats.isRunning -> "PROXY"
                vpnRunning -> "VPN"
                wifiState.groupFormed -> "P2P"
                else -> "IDLE"
            }
            StatusPill(
                label = pillText,
                isPositive = proxyStats.isRunning || vpnRunning || wifiState.groupFormed
            )
            OutlinedButton(
                onClick = onRefresh,
                contentPadding = PaddingValues(horizontal = 10.dp),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("refresh_status_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.btn_retry_check),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun HostControlCard(
    wifiState: WifiDirectState,
    proxyStats: ProxyStats,
    portInput: String,
    onPortChange: (String) -> Unit,
    onCreateGroup: () -> Unit,
    onRemoveGroup: () -> Unit,
    onStartProxy: () -> Unit,
    onStopProxy: () -> Unit,
    onRestoreStrictWifi: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.WifiTethering,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.section_link_control),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                StatusPill(
                    label = if (wifiState.groupFormed) stringResource(R.string.status_p2p_active) else stringResource(R.string.status_p2p_idle),
                    isPositive = wifiState.groupFormed
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onCreateGroup,
                    enabled = !wifiState.groupFormed,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("create_p2p_group_button")
                ) {
                    Text(text = stringResource(R.string.btn_create_group))
                }
                OutlinedButton(
                    onClick = onRemoveGroup,
                    enabled = wifiState.groupFormed,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("remove_p2p_group_button")
                ) {
                    Text(text = stringResource(R.string.btn_remove_group))
                }
            }

            if (wifiState.groupFormed) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.5f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    InfoRow(
                        label = stringResource(R.string.label_group_owner_ip),
                        value = wifiState.detectedP2pInterfaceIp ?: wifiState.groupOwnerIp
                    )
                    InfoRow(
                        label = "P2P 接口",
                        value = wifiState.detectedP2pInterfaceName ?: "p2p0 / 协商中"
                    )
                    if (wifiState.networkName.isNotBlank()) {
                        InfoRow(
                            label = stringResource(R.string.label_p2p_ssid),
                            value = wifiState.networkName
                        )
                    }
                    if (wifiState.passphrase.isNotBlank()) {
                        InfoRow(
                            label = stringResource(R.string.label_p2p_pass),
                            value = wifiState.passphrase
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (wifiState.allowMobileDataFallback) "出口策略: 移动数据后备" else "出口策略: 强制绑定 wlan0 (Wi-Fi)",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (wifiState.allowMobileDataFallback) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary
                )
                if (wifiState.allowMobileDataFallback) {
                    TextButton(onClick = onRestoreStrictWifi) {
                        Text("切回严格 Wi-Fi")
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = portInput,
                    onValueChange = onPortChange,
                    enabled = !proxyStats.isRunning,
                    label = { Text(stringResource(R.string.label_proxy_port)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = JetBrainsMonoFamily),
                    modifier = Modifier
                        .width(120.dp)
                        .testTag("proxy_port_input")
                )

                Button(
                    onClick = if (proxyStats.isRunning) onStopProxy else onStartProxy,
                    colors = if (proxyStats.isRunning) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    } else {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.secondary,
                            contentColor = MaterialTheme.colorScheme.onSecondary
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .testTag("toggle_proxy_button")
                ) {
                    Icon(
                        imageVector = if (proxyStats.isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(
                            if (proxyStats.isRunning) R.string.btn_stop_proxy else R.string.btn_start_proxy
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (!proxyStats.lastError.isNullOrBlank()) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer
                ) {
                    Text(
                        text = proxyStats.lastError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ShizukuDiagnosticsCard(
    shizukuState: ShizukuDiagnosticsState,
    onRequestPermission: () -> Unit,
    onRunPreflight: () -> Unit,
    onApplyRouting: () -> Unit
) {
    var showRawDump by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.BugReport,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.section_shizuku),
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                val (pillLabel, isPos, isWarn) = when (shizukuState.status) {
                    ShizukuStatus.READY -> Triple("UID ${shizukuState.shizukuUid}", true, false)
                    ShizukuStatus.PERMISSION_REQUIRED -> Triple("待授权", false, true)
                    ShizukuStatus.NOT_RUNNING -> Triple("降级模式", false, true)
                    ShizukuStatus.NOT_INSTALLED -> Triple("降级模式", false, true)
                }
                StatusPill(label = pillLabel, isPositive = isPos, isWarning = isWarn)
            }

            if (shizukuState.status != ShizukuStatus.READY) {
                Text(
                    text = when (shizukuState.status) {
                        ShizukuStatus.NOT_INSTALLED -> stringResource(R.string.shizuku_not_installed)
                        ShizukuStatus.NOT_RUNNING -> stringResource(R.string.shizuku_not_running)
                        ShizukuStatus.PERMISSION_REQUIRED -> stringResource(R.string.shizuku_perm_needed)
                        ShizukuStatus.READY -> ""
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.tertiary
                )
                Text(
                    text = stringResource(R.string.shizuku_degraded_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (shizukuState.status == ShizukuStatus.PERMISSION_REQUIRED) {
                Button(
                    onClick = onRequestPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("request_shizuku_button")
                ) {
                    Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.btn_request_shizuku))
                }
            }

            if (shizukuState.status == ShizukuStatus.READY) {
                Text(
                    text = shizukuState.concurrencyVerdict,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (shizukuState.concurrencyVerdict.contains("失败") || shizukuState.concurrencyVerdict.contains("硬件不支持")) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.secondary
                    }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onRunPreflight,
                        enabled = !shizukuState.isRunningCommand,
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("run_shizuku_diag_button")
                    ) {
                        Text(
                            text = stringResource(R.string.btn_run_diag),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = onApplyRouting,
                        enabled = !shizukuState.isRunningCommand,
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("apply_experimental_route_button")
                    ) {
                        Icon(Icons.Rounded.Build, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.btn_apply_route),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (shizukuState.lastCommandOutput.isNotBlank()) {
                    TerminalOutputBox(
                        title = "SHIZUKU ROUTING & PREFLIGHT",
                        content = shizukuState.lastCommandOutput
                    )
                }

                if (shizukuState.interfaceDump.isNotBlank()) {
                    TextButton(onClick = { showRawDump = !showRawDump }) {
                        Text(if (showRawDump) "隐藏 ip addr / ip route 详情" else "查看 ip addr / ip route 详情")
                    }
                    AnimatedVisibility(visible = showRawDump) {
                        TerminalOutputBox(
                            title = "ip -4 addr & ip rule/route",
                            content = "${shizukuState.interfaceDump}\n\n${shizukuState.routeDump}"
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClientDiscoveryCard(
    wifiState: WifiDirectState,
    proxyHostInput: String,
    onProxyHostChange: (String) -> Unit,
    onStartDiscover: () -> Unit,
    onStopDiscover: () -> Unit,
    onConnectPeer: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.WifiFind,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "加入手机A Wi-Fi Direct 组",
                    style = MaterialTheme.typography.titleMedium
                )
            }

            OutlinedTextField(
                value = proxyHostInput,
                onValueChange = onProxyHostChange,
                label = { Text("设备A 代理 IP (通常为 192.168.49.1)") },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = JetBrainsMonoFamily),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("client_proxy_host_input")
            )

            Button(
                onClick = if (wifiState.isDiscovering) onStopDiscover else onStartDiscover,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("discover_peers_button")
            ) {
                Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(
                        if (wifiState.isDiscovering) R.string.btn_stop_discover else R.string.btn_discover_peers
                    )
                )
            }

            if (wifiState.discoveredPeers.isEmpty()) {
                Text(
                    text = "提示：若未搜索到主机，也可在系统「WLAN 设置」连接手机A 显示的 DIRECT-xx 热点后，直接开启上方「RelayLink VPN」。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    wifiState.discoveredPeers.forEach { peer ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(MaterialTheme.colorScheme.background.copy(alpha = 0.55f))
                                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), MaterialTheme.shapes.small)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = peer.name,
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${peer.address} · ${peer.statusLabel}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Button(
                                onClick = { onConnectPeer(peer.address) },
                                enabled = !peer.isConnected,
                                modifier = Modifier.minimumInteractiveComponentSize()
                            ) {
                                Text(if (peer.isConnected) "已连接" else stringResource(R.string.btn_connect_peer))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFamily),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
