package com.example.shizuku

import android.os.Process
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * 运行在 Shizuku 特权进程 (UID 2000 shell 或 UID 0 root) 中的 UserService。
 * 在 Shizuku v13+ 中，使用 bindUserService + AIDL 替代旧版 Shizuku.newProcess。
 */
class RelayUserService : IRelayNetworkService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int {
        return Process.myUid()
    }

    override fun runShellCommand(command: String?): String {
        if (command.isNullOrBlank()) return "Empty command"
        return execShell(command)
    }

    override fun inspectNetworkInterfaces(): String {
        return execShell("ip -4 addr show")
    }

    override fun inspectRoutingTables(): String {
        return execShell("ip rule show && echo '--- ROUTES ---' && ip route show table all")
    }

    /**
     * 通过 Shizuku 执行 ip rule 与 ip route 命令，尝试将来自 Wi-Fi Direct 接口 (p2p0)
     * 的数据包路由到正常 Wi-Fi 接口 (wlan0) 所在的路由表。
     *
     * 说明：
     * - Shizuku 默认运行在 ADB Shell (UID 2000)；若系统策略允许（或设备具备 Root UID 0），
     *   可执行 `ip rule` / `ip route` 写入；若返回 `Operation not permitted`，
     *   将返回完整诊断输出并由 ProxyServer 的 Network.bindSocket() 应用层强制绑定兜底。
     */
    override fun applyExperimentalPolicyRoute(p2pInterface: String?, wlanInterface: String?): String {
        val p2p = p2pInterface?.ifBlank { "p2p0" } ?: "p2p0"
        val wlan = wlanInterface?.ifBlank { "wlan0" } ?: "wlan0"
        val uid = Process.myUid()

        val sb = StringBuilder()
        sb.appendLine("[Shizuku 路由管理] UID=$uid (${if (uid == 0) "ROOT" else "ADB_SHELL"})")
        sb.appendLine("目标转发: $p2p -> $wlan")

        // 1. 查询 wlan0 当前路由表号与默认网关
        val wlanRoutes = execShell("ip route show dev $wlan")
        sb.appendLine("--- $wlan 路由 ---")
        sb.appendLine(wlanRoutes)

        // 2. 查询来自 p2p 接口或 192.168.49.0/24 的现有策略规则
        val existingRules = execShell("ip rule show")
        sb.appendLine("--- 当前 ip rule ---")
        sb.appendLine(existingRules)

        // 3. 尝试添加策略路由: iif p2p0 / from 192.168.49.0/24 优先查找 wlan0 路由表
        val wlanTable = extractTableNameOrDefault(existingRules, wlan)
        val cmd1 = "ip rule add iif $p2p lookup $wlanTable pref 8900 2>&1"
        val cmd2 = "ip rule add from 192.168.49.0/24 lookup $wlanTable pref 8901 2>&1"
        val res1 = execShell(cmd1)
        val res2 = execShell(cmd2)

        sb.appendLine("--- 执行策略路由 ($wlanTable) ---")
        sb.appendLine("$cmd1 => $res1")
        sb.appendLine("$cmd2 => $res2")

        // 4. 确保直连网段路由指向 p2p 接口
        val routeP2pCmd = "ip route replace 192.168.49.0/24 dev $p2p scope link 2>&1"
        val resRoute = execShell(routeP2pCmd)
        sb.appendLine("$routeP2pCmd => $resRoute")

        if (res1.contains("Operation not permitted", ignoreCase = true) ||
            res2.contains("Operation not permitted", ignoreCase = true)
        ) {
            sb.appendLine("=> 提示: ADB Shell (UID 2000) 无修改内核策略路由的 CAP_NET_ADMIN 权限，RelayLink 代理核心将依赖 Network.bindSocket($wlan) 在应用层完成严格出口绑定。")
        }

        return sb.toString().trim()
    }

    private fun extractTableNameOrDefault(ipRuleOutput: String, wlanIface: String): String {
        for (line in ipRuleOutput.lines()) {
            if (line.contains(wlanIface, ignoreCase = true) && line.contains("lookup ")) {
                val afterLookup = line.substringAfter("lookup ").trim()
                val table = afterLookup.substringBefore(" ").trim()
                if (table.isNotBlank()) return table
            }
        }
        return wlanIface
    }

    private fun execShell(command: String): String {
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    output.appendLine(line)
                }
            }
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                output.appendLine("[TIMEOUT after 5s]")
            } else {
                output.appendLine("[exitCode=${process.exitValue()}]")
            }
            output.toString().trim()
        } catch (e: Exception) {
            "Shell execution error: ${e.message}"
        }
    }
}
