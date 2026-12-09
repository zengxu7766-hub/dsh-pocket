package com.dshpocket.agent.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.system.Os
import com.dshpocket.agent.i18n.t
import com.dshpocket.agent.service.PocketAccessibilityService
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 无障碍桥管家：与设备 Shell 桥（Shizuku）**完全独立**。
 *
 * 开启条件：用户在设置里打开开关 + 在系统无障碍里开启本 App 的服务。
 * 只要开关打开，就往容器写：
 *   - `/usr/local/bin/a11yctl`：容器里调桥的辅助命令
 *   - `/root/.dsh/a11y.json`：端口与 token（0600）
 *   - `<skills>/mobile-ui/SKILL.md`：告诉 agent 怎么用
 */
class A11yBridgeManager(
    private val context: Context,
    private val paths: BasePaths,
    private val settings: SettingsStore,
) {
    data class Status(
        val enabled: Boolean = false,
        val connected: Boolean = false,
        val port: Int = A11yBridgeManager.DEFAULT_PORT,
        val message: String = t("未开启", "Off"),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /** 打开系统的无障碍设置页，引导用户找到本 App 的服务。 */
    fun openSystemSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    /** 直接尝试打开本 App 的无障碍详情设置页（部分 ROM 支持）。 */
    fun openOurServiceSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure { openSystemSettings() }
    }

    fun refresh() {
        scope.launch { syncNow() }
    }

    suspend fun syncNow() = withContext(Dispatchers.IO) {
        val config = settings.snapshot()
        val connected = PocketAccessibilityService.isConnected(context)
        val shouldWork = config.a11yBridge && connected

        if (!config.a11yBridge) {
            // 关掉开关：作废旧令牌 + 删容器内配置/技能
            if (config.a11yBridgeToken.isNotEmpty()) settings.update { it.copy(a11yBridgeToken = "") }
            writeContainerFiles(enabled = false, config = config, token = "")
            _status.value = Status(
                enabled = false,
                connected = connected,
                port = config.a11yBridgePort,
                message = t("未开启", "Off"),
            )
            return@withContext
        }

        val token = ensureToken(config)
        // 把 token 同步给无障碍服务（服务读取它作为 Bearer token）
        PocketAccessibilityService.setToken(context, token)
        val problems = writeContainerFiles(enabled = connected, config = config, token = token)

        _status.value = Status(
            enabled = true,
            connected = connected,
            port = config.a11yBridgePort,
            message = when {
                !connected -> t("已开启开关，但系统无障碍服务未打开 —— 点下方按钮去开启", "Switch on, but the accessibility service is off — tap below to enable")
                else -> t("运行中 · 127.0.0.1:${config.a11yBridgePort}", "Running · 127.0.0.1:${config.a11yBridgePort}")
            } + if (problems.isEmpty()) "" else t("（容器文件写入失败：${problems.first()}）", " (container file error: ${problems.first()})"),
        )
    }

    fun rotateToken() {
        scope.launch {
            settings.update { it.copy(a11yBridgeToken = "") }
            syncNow()
        }
    }

    private suspend fun ensureToken(config: AppSettings): String {
        if (config.a11yBridgeToken.isNotBlank()) return config.a11yBridgeToken
        val token = UUID.randomUUID().toString().replace("-", "")
        settings.update { it.copy(a11yBridgeToken = token) }
        return token
    }

    private suspend fun writeContainerFiles(enabled: Boolean, config: AppSettings, token: String): List<String> {
        if (!paths.rootfsLooksInstalled()) return listOf(t("容器还没安装", "Container not installed"))
        val failures = mutableListOf<String>()
        val configDir = File(paths.rootfs, "root/.dsh")

        // 1) a11yctl 辅助脚本（容器内 curl 到桥）
        runCatching {
            val ctl = File(paths.rootfs, "usr/local/bin/a11yctl")
            ctl.parentFile?.mkdirs()
            ctl.writeText(assetText("a11y/a11yctl.sh"))
            Os.chmod(ctl.absolutePath, 0b111_101_101)
        }.onFailure { failures += "a11yctl：${it.message}" }

        // 2) a11y.json（0600）
        runCatching {
            configDir.mkdirs()
            val json = JSONObject()
                .put("enabled", enabled)
                .put("port", config.a11yBridgePort)
                .put("token", token)
            val file = File(configDir, "a11y.json")
            file.writeText(json.toString(2))
            runCatching { Os.chmod(file.absolutePath, 0b110_000_000) }
        }.onFailure { failures += "a11y.json：${it.message}" }

        // 3) skill
        val skillsRoot = CoreRegistry.default().skillsDir?.trimStart('/') ?: "root/.dsh/skills"
        val skillDir = File(paths.rootfs, "$skillsRoot/mobile-ui")
        runCatching {
            if (enabled) {
                skillDir.mkdirs()
                File(skillDir, "SKILL.md").writeText(assetText("a11y/SKILL.md"))
            } else {
                File(skillDir, "SKILL.md").delete()
            }
        }.onFailure { failures += "SKILL.md：${it.message}" }

        return failures
    }

    private fun assetText(name: String): String =
        context.assets.open(name).bufferedReader().use { it.readText() }

    companion object {
        const val DEFAULT_PORT = 3091
    }
}
