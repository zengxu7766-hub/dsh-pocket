package com.dshpocket.agent.ui

import com.dshpocket.agent.i18n.t

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dshpocket.agent.core.Mirrors
import com.dshpocket.agent.core.BaseEngine
import com.dshpocket.agent.core.Installer
import com.dshpocket.agent.ui.components.InlineBanner
import com.dshpocket.agent.ui.components.PocketCard
import com.dshpocket.agent.ui.components.SectionHeader
import com.dshpocket.agent.ui.components.SettingRow
import com.dshpocket.agent.ui.components.copyToClipboard
import com.dshpocket.agent.ui.theme.LocalPocketAccents
import com.dshpocket.agent.util.DevicePermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

private const val SHIZUKU_REQUEST_CODE = 4210

private sealed interface SettingsDialog {
    data object Port : SettingsDialog
    data object Workspace : SettingsDialog
    data object ResetEnvironment : SettingsDialog
    data object Theme : SettingsDialog
    data object Language : SettingsDialog
    data object BridgePort : SettingsDialog
    data class CoreUpdate(val info: Installer.CoreUpdate) : SettingsDialog
}

@Composable
fun SettingsScreen(engine: BaseEngine) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accents = LocalPocketAccents.current
    val settings by engine.settings.settings.collectAsStateWithLifecycle()
    val versions by engine.installer.versions.collectAsStateWithLifecycle()
    val install by engine.installer.state.collectAsStateWithLifecycle()
    val server by engine.server.status.collectAsStateWithLifecycle()
    val bridge by engine.deviceShell.status.collectAsStateWithLifecycle()
    val a11yStatus by engine.a11yBridge.status.collectAsStateWithLifecycle()
    var dialog by remember { mutableStateOf<SettingsDialog?>(null) }
    var bridgeTest by remember { mutableStateOf<String?>(null) }
    var auditTail by remember { mutableStateOf<List<String>?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }

    // Shizuku 的授权结果回调：授权完成后立刻把桥拉起来
    DisposableEffect(Unit) {
        val listener = Shizuku.OnRequestPermissionResultListener { _, _ ->
            engine.deviceShell.sync()
        }
        engine.deviceShell.shizuku.addPermissionListener(listener)
        // 进设置页时刷新无障碍桥状态（用户可能刚从系统无障碍设置返回）
        engine.a11yBridge.refresh()
        onDispose { engine.deviceShell.shizuku.removePermissionListener(listener) }
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Column {
                SectionHeader(t("服务", "Server"), t("端口、省电与权限策略", "Port, battery and permission policy"))
                Spacer(Modifier.height(8.dp))
                PocketCard(contentPadding = 6.dp) {
                    SettingRow(
                        icon = BaseIcons.Globe,
                        title = t("端口", "Port"),
                        subtitle = t("服务监听 127.0.0.1，只有本机能访问", "Listens on 127.0.0.1; only this device can reach it"),
                        value = settings.port.toString(),
                        onClick = { dialog = SettingsDialog.Port },
                    )
                    SettingRow(
                        icon = BaseIcons.Power,
                        title = t("进入 App 时自动启动", "Start when the app opens"),
                        subtitle = t("打开应用就顺手把服务拉起来", "Bring the server up when you open the app"),
                        trailing = {
                            Switch(
                                checked = settings.autoStart,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(autoStart = value) } }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Bolt,
                        title = t("开机自动启动", "Start on boot"),
                        subtitle = t("开机后按设置恢复服务（部分 ROM 限制后台启动，失败不影响手动启动）", "Restore the server after boot (some ROMs block background starts; manual start still works)"),
                        trailing = {
                            Switch(
                                checked = settings.autoStartOnBoot,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(autoStartOnBoot = value) } }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Chip,
                        title = t("低内存模式", "Low-memory mode"),
                        subtitle = t("关掉文件监视与 LSP 自动下载，4GB 以下机型更稳", "Disable file watching and LSP auto-download; more stable on devices under 4 GB"),
                        trailing = {
                            Switch(
                                checked = settings.lowMemory,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(lowMemory = value) } }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Folder,
                        title = t("禁用文件监视", "Disable file watching"),
                        subtitle = t("工作区文件很多时关闭，省电", "Turn off for large workspaces to save power"),
                        trailing = {
                            Switch(
                                checked = settings.disableWatcher,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(disableWatcher = value) } }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Shield,
                        title = t("git 快照（可回滚）", "Git snapshots (rollback)"),
                        subtitle = t("每次修改都留档；关闭可省磁盘", "Keep a snapshot of every edit; turn off to save disk"),
                        trailing = {
                            Switch(
                                checked = settings.snapshot,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(snapshot = value) } }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Shield,
                        title = t("文件修改权限", "File edit permission"),
                        subtitle = t("allow 直接改 / ask 每次询问 / deny 禁止", "allow: edit directly / ask: prompt each time / deny: block"),
                        value = permissionLabel(settings.permissionEdit),
                        onClick = {
                            scope.launch {
                                engine.settings.update { it.copy(permissionEdit = nextPermission(it.permissionEdit)) }
                            }
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Terminal,
                        title = t("执行命令权限", "Command permission"),
                        subtitle = t("容器内 bash 工具的策略", "Policy for the bash tool inside the container"),
                        value = permissionLabel(settings.permissionBash),
                        onClick = {
                            scope.launch {
                                engine.settings.update { it.copy(permissionBash = nextPermission(it.permissionBash)) }
                            }
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Sliders,
                        title = t("兼容模式", "Compatibility mode"),
                        subtitle = t("个别内核上 proot 需要关掉 seccomp 加速", "Some kernels need proot's seccomp acceleration disabled"),
                        trailing = {
                            Switch(
                                checked = settings.compatMode,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(compatMode = value) } }
                                },
                            )
                        },
                    )
                }
            }
        }

        item {
            Column {
                SectionHeader(t("工作区", "Workspace"), t("手机上的目录会直接挂进容器", "A folder on your phone is mounted into the container"))
                Spacer(Modifier.height(8.dp))
                PocketCard(contentPadding = 6.dp) {
                    SettingRow(
                        icon = BaseIcons.Folder,
                        title = t("使用手机目录", "Use a phone folder"),
                        subtitle = t("关闭则用 App 私有的 /root/workspace", "When off, use the app-private /root/workspace"),
                        trailing = {
                            Switch(
                                checked = settings.useExternalWorkspace,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(useExternalWorkspace = value) } }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Storage,
                        title = t("把整个共享存储挂进容器", "Mount all shared storage"),
                        subtitle = t("默认关闭：容器里只能看到你选的工作区，看不到相册/下载/其它 App 的导出目录", "Off by default: the container only sees your workspace, not Photos, Downloads or other apps' exports"),
                        trailing = {
                            Switch(
                                checked = settings.exposeSdcard,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(exposeSdcard = value) } }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = BaseIcons.Storage,
                        title = t("工作区路径", "Workspace path"),
                        subtitle = t("容器内固定为 /root/workspace", "Always /root/workspace inside the container"),
                        value = settings.workspace,
                        onClick = { dialog = SettingsDialog.Workspace },
                    )
                    SettingRow(
                        icon = BaseIcons.Shield,
                        title = t("所有文件访问权限", "All files access"),
                        subtitle = if (DevicePermissions.hasAllFilesAccess()) t("已授权", "Granted") else t("未授权，容器只能读写 App 自己的目录", "Not granted; the container can only use app-private folders"),
                        onClick = { DevicePermissions.requestAllFilesAccess(context) },
                        trailing = {
                            if (DevicePermissions.hasAllFilesAccess()) {
                                Icon(Icons.Filled.Check, null, Modifier.size(16.dp), tint = accents.emerald)
                            } else {
                                Icon(Icons.Filled.Warning, null, Modifier.size(16.dp), tint = accents.amber)
                            }
                        },
                    )
                }
            }
        }

        item {
            Column {
                SectionHeader(t("无障碍桥（手机 UI 自动化）", "Accessibility bridge (phone UI)"), t("让 agent 读屏幕、点击、滑动、输入 —— 独立于 Shizuku", "Let agent read screen, tap, swipe, type — independent of Shizuku"))
                Spacer(Modifier.height(8.dp))
                PocketCard(contentPadding = 6.dp) {
                    SettingRow(
                        icon = BaseIcons.Forum,
                        title = t("启用无障碍桥", "Enable accessibility bridge"),
                        subtitle = t("容器内可用 a11yctl 语义化操作手机；不依赖设备 Shell 桥", "Container can use a11yctl for semantic phone control; independent of the shell bridge"),
                        trailing = {
                            Switch(
                                checked = settings.a11yBridge,
                                onCheckedChange = { value ->
                                    scope.launch {
                                        engine.settings.update { current ->
                                            current.copy(
                                                a11yBridge = value,
                                                a11yBridgeToken = if (value) "" else current.a11yBridgeToken,
                                            )
                                        }
                                        engine.a11yBridge.syncNow()
                                    }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = if (settings.a11yBridge && a11yStatus.connected) BaseIcons.Shield else Icons.Filled.Warning,
                        title = t("服务状态", "Service status"),
                        subtitle = a11yStatus.message,
                        value = if (settings.a11yBridge && a11yStatus.connected) t("已连接", "Connected") else t("未连接", "Off"),
                        onClick = { engine.a11yBridge.refresh() },
                    )
                    if (settings.a11yBridge) {
                        if (!a11yStatus.connected) {
                            SettingRow(
                                icon = BaseIcons.External,
                                title = t("去系统无障碍里开启本服务", "Enable this service in system accessibility"),
                                subtitle = t("设置 → 无障碍 → DSH Pocket → 打开；屏幕内容不会被记录或上传", "Settings → Accessibility → DSH Pocket → turn on; screen content is never recorded or uploaded"),
                                onClick = { engine.a11yBridge.openOurServiceSettings() },
                            )
                        } else {
                            SettingRow(
                                icon = Icons.Filled.Refresh,
                                title = t("重新生成令牌", "Regenerate token"),
                                subtitle = t("旧令牌立即失效，容器里的 a11y.json 会同步刷新", "Old token stops working immediately; a11y.json in the container is refreshed"),
                                onClick = { engine.a11yBridge.rotateToken() },
                            )
                        }
                    }
                }
            }
        }

        item {
            Column {
                SectionHeader(t("设备 Shell（Shizuku）", "Device shell (Shizuku)"), t("让 agent 能在手机本体上执行命令", "Let the agent run commands on the phone itself"))
                Spacer(Modifier.height(8.dp))
                PocketCard(contentPadding = 6.dp) {
                    SettingRow(
                        icon = BaseIcons.Terminal,
                        title = t("启用设备 Shell 桥", "Enable device shell bridge"),
                        subtitle = t("容器里的 agent 可以用 dexec 操作手机（读设备信息、剪贴板、系统目录）", "The agent can use dexec on the phone (device info, clipboard, system folders)"),
                        trailing = {
                            Switch(
                                checked = settings.deviceShell,
                                onCheckedChange = { value ->
                                    scope.launch {
                                        // 每次开启都换一把新令牌，关掉即失效
                                        engine.settings.update { current ->
                                            current.copy(
                                                deviceShell = value,
                                                deviceShellToken = if (value) "" else current.deviceShellToken,
                                            )
                                        }
                                        engine.deviceShell.syncNow()
                                    }
                                },
                            )
                        },
                    )
                    SettingRow(
                        icon = if (bridge.running) BaseIcons.Shield else Icons.Filled.Warning,
                        title = t("状态", "Status"),
                        subtitle = bridge.message,
                        value = if (bridge.running) t("运行中", "Running") else t("未运行", "Not running"),
                        onClick = { engine.deviceShell.sync() },
                    )
                    when {
                        !settings.deviceShell -> Unit

                        !bridge.available -> SettingRow(
                            icon = BaseIcons.External,
                            title = t("Shizuku 没有运行", "Shizuku is not running"),
                            subtitle = t("先安装并启动 Shizuku（Android 11+ 可用无线调试直接启动），然后回来刷新", "Install and start Shizuku first (Android 11+ can start it over wireless debugging), then come back and refresh"),
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, "https://shizuku.rikka.app/download/".toUri()),
                                    )
                                }
                            },
                        )

                        !bridge.granted -> SettingRow(
                            icon = BaseIcons.Shield,
                            title = t("请求 Shizuku 授权", "Request Shizuku permission"),
                            subtitle = if (engine.deviceShell.shizuku.needsManualGrant()) {
                                t("系统可能不再弹授权框，请到 Shizuku 应用里手动允许本应用", "The system may no longer prompt; allow this app manually in Shizuku")
                            } else {
                                t("点一下弹出授权框", "Tap to show the permission prompt")
                            },
                            onClick = { engine.deviceShell.shizuku.requestPermission(SHIZUKU_REQUEST_CODE) },
                        )

                        else -> {
                            SettingRow(
                                icon = BaseIcons.Globe,
                                title = t("桥接地址", "Bridge address"),
                                subtitle = t("容器里固定用 http://127.0.0.1:${settings.deviceShellPort}/exec", "Inside the container use http://127.0.0.1:${settings.deviceShellPort}/exec"),
                                value = "127.0.0.1:${settings.deviceShellPort}",
                                onClick = { dialog = SettingsDialog.BridgePort },
                            )
                            SettingRow(
                                icon = BaseIcons.Code,
                                title = t("访问令牌", "Access token"),
                                subtitle = t("只在本机使用；开启时会重新生成", "Local only; regenerated when enabled"),
                                value = maskKey(settings.deviceShellToken),
                                onClick = {
                                    copyToClipboard(context, settings.deviceShellToken, t("令牌已复制", "Token copied"))
                                },
                            )
                            SettingRow(
                                icon = BaseIcons.Gauge,
                                title = t("跑一条测试命令", "Run a test command"),
                                subtitle = "id; getprop ro.product.model; uname -a",
                                onClick = {
                                    scope.launch { bridgeTest = t("运行中…\n", "Running…\n") + engine.deviceShell.testCommand() }
                                },
                            )
                            SettingRow(
                                icon = Icons.Filled.Refresh,
                                title = t("刷新容器里的 dexec / 技能文件", "Refresh dexec / skill files in the container"),
                                subtitle = t("改了端口或令牌之后点一下", "Tap after changing the port or token"),
                                onClick = { engine.deviceShell.sync() },
                            )
                            SettingRow(
                                icon = BaseIcons.Shield,
                                title = t("危险命令防护", "Dangerous command guard"),
                                subtitle = t("拦截 rm -rf /、pm uninstall、dd 写块设备等 ${com.dshpocket.agent.core.CommandGuard.ruleCount} 类命令", "Blocks rm -rf /, pm uninstall, dd to block devices and ${com.dshpocket.agent.core.CommandGuard.ruleCount} categories in total"),
                                trailing = {
                                    Switch(
                                        checked = settings.deviceShellGuard,
                                        onCheckedChange = { value ->
                                            scope.launch {
                                                engine.settings.update { it.copy(deviceShellGuard = value) }
                                                engine.deviceShell.syncNow()
                                            }
                                        },
                                    )
                                },
                            )
                            SettingRow(
                                icon = BaseIcons.Terminal,
                                title = t("最近执行记录", "Recent executions"),
                                subtitle = t("桥的每次调用（含被拦下的）都会记一笔", "Every bridge call (including blocked ones) is logged"),
                                onClick = {
                                    scope.launch { auditTail = engine.deviceShell.auditTail(40) }
                                },
                            )
                            SettingRow(
                                icon = Icons.Filled.Refresh,
                                title = t("更换访问令牌", "Rotate access token"),
                                subtitle = t("旧令牌立即失效，容器里的 dexec 配置会同步刷新", "The old token stops working immediately; dexec config in the container is refreshed"),
                                onClick = { engine.deviceShell.rotateToken() },
                            )
                        }
                    }
                }
            }
        }

        item {
            Column {
                SectionHeader(t("外观", "Appearance"))
                Spacer(Modifier.height(8.dp))
                PocketCard(contentPadding = 6.dp) {
                    SettingRow(
                        icon = BaseIcons.Translate,
                        title = t("界面语言", "Language"),
                        subtitle = t("切换后立即生效，无需重启应用", "Applies immediately, no restart needed"),
                        value = when (settings.language) {
                            "zh" -> t("简体中文", "Chinese (Simplified)")
                            "en" -> "English"
                            else -> t("跟随系统", "System default")
                        },
                        onClick = { dialog = SettingsDialog.Language },
                    )
                    SettingRow(
                        icon = BaseIcons.Sliders,
                        title = t("主题", "Theme"),
                        value = when (settings.themeMode) {
                            "light" -> t("浅色", "Light")
                            "dark" -> t("深色", "Dark")
                            else -> t("跟随系统", "System default")
                        },
                        onClick = { dialog = SettingsDialog.Theme },
                    )
                    SettingRow(
                        icon = BaseIcons.Globe,
                        title = t("动态取色", "Dynamic color"),
                        subtitle = t("跟随系统壁纸（Android 12+）", "Follow the system wallpaper (Android 12+)"),
                        trailing = {
                            Switch(
                                checked = settings.dynamicColor,
                                onCheckedChange = { value ->
                                    scope.launch { engine.settings.update { it.copy(dynamicColor = value) } }
                                },
                            )
                        },
                    )
                }
            }
        }

        item {
            Column {
                SectionHeader(t("维护", "Maintenance"), t("更新、备份与清理", "Updates, backup and cleanup"))
                Spacer(Modifier.height(8.dp))
                PocketCard(contentPadding = 6.dp) {
                    SettingRow(
                        icon = BaseIcons.Download,
                        title = t("更新核心", "Update core"),
                        subtitle = when {
                            install.running == com.dshpocket.agent.core.InstallStep.CORE -> t("正在下载并替换…", "Downloading and replacing…")
                            versions["core"] != null ->
                                t(
                                    "当前 v${versions["core"]} · 点一下拉取最新版（${Mirrors.find(Mirrors.npm, settings.npmMirror).displayName}）",
                                    "Current v${versions["core"]} · Tap to fetch the latest (${Mirrors.find(Mirrors.npm, settings.npmMirror).displayName})",
                                )
                            else -> t("从 ${Mirrors.find(Mirrors.npm, settings.npmMirror).displayName} 拉取最新版", "Fetch the latest from ${Mirrors.find(Mirrors.npm, settings.npmMirror).displayName}")
                        },
                        onClick = {
                            if (checkingUpdate) return@SettingRow
                            scope.launch {
                                checkingUpdate = true
                                val info = runCatching { engine.installer.checkCoreUpdate() }.getOrNull()
                                    ?: Installer.CoreUpdate(versions["core"] ?: "", "", false)
                                checkingUpdate = false
                                dialog = SettingsDialog.CoreUpdate(info)
                            }
                        },
                    )
                    SettingRow(
                        icon = Icons.Filled.Refresh,
                        title = t("重装基础工具", "Reinstall base tools"),
                        subtitle = t("git / curl / ripgrep 出问题时跑一次", "Run this if git / curl / ripgrep misbehave"),
                        onClick = { scope.launch { engine.installer.reinstall(com.dshpocket.agent.core.InstallStep.TOOLS) } },
                    )
                    SettingRow(
                        icon = BaseIcons.Terminal,
                        title = t("导出运行日志", "Export logs"),
                        subtitle = t("会自动打码密钥/口令；日志里仍可能包含你的代码片段与对话内容", "Keys and passwords are redacted; logs may still contain code snippets and chat content"),
                        onClick = {
                            scope.launch {
                                // 日志可能几十 MB，读写在 IO 线程做；同时做脱敏（密钥/令牌/口令）
                                val file = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val raw = buildString {
                                            appendLine("== install.log ==")
                                            appendLine(engine.paths.installLog.takeIf { it.isFile }?.readText().orEmpty())
                                            appendLine("== server.log ==")
                                            appendLine(engine.paths.serverLog.takeIf { it.isFile }?.readText().orEmpty())
                                        }
                                        val secrets = listOfNotNull(
                                            settings.serverPassword.takeIf { it.isNotBlank() },
                                            settings.deviceShellToken.takeIf { it.isNotBlank() },
                                        )
                                        val target = engine.paths.exportDir.resolve("universal-agent-base-logs.txt")
                                        target.writeText(com.dshpocket.agent.util.LogRedactor.redact(raw, secrets))
                                        target
                                    }.getOrNull()
                                }
                                if (file == null) {
                                    return@launch
                                }
                                runCatching {
                                    val uri = androidx.core.content.FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.files",
                                        file,
                                    )
                                    context.startActivity(
                                        Intent(Intent.ACTION_SEND)
                                            .setType("text/plain")
                                            .putExtra(Intent.EXTRA_STREAM, uri)
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                                    )
                                }
                            }
                        },
                    )
                    SettingRow(
                        icon = Icons.Filled.Delete,
                        title = t("删除容器环境", "Delete container environment"),
                        subtitle = t("清掉 rootfs 与运行库（配置保留），下次重新安装", "Remove the rootfs and runtime libraries (config is kept); reinstall next time"),
                        onClick = { dialog = SettingsDialog.ResetEnvironment },
                    )
                }
            }
        }

        item {
            InlineBanner(
                icon = Icons.Filled.Warning,
                title = t("幻影进程限制", "Phantom process limit"),
                body = t("Android 12+ 会限制应用的后台进程数量。如果服务被系统杀掉，可用 adb/Shizuku 执行：settings put global settings_enable_monitor_phantom_procs false", "Android 12+ limits background processes. If the system kills the server, run this via adb/Shizuku: settings put global settings_enable_monitor_phantom_procs false"),
                tone = accents.amber,
            )
        }

        item {
            Column {
                SectionHeader(t("关于", "About"))
                Spacer(Modifier.height(8.dp))
                PocketCard {
                    Text(
                        "DSH Pocket ${com.dshpocket.agent.BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        t("把 DeepSeek Harness 跑在手机里的 Ubuntu（proot，无需 root）。界面、容器与安装脚本都在本仓库里。", "Run DeepSeek Harness in Ubuntu on your phone (proot, no root). The UI, container and installer live in this repository."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    when (val current = dialog) {
        SettingsDialog.Port -> TextValueDialog(
            title = t("服务端口", "Server port"),
            hint = "1024 - 65535",
            initial = settings.port.toString(),
            keyboardNumber = true,
            validate = { value ->
                val port = value.toIntOrNull()
                if (port == null || port !in 1024..65535) t("端口必须在 1024–65535 之间", "Port must be between 1024 and 65535") else null
            },
            onSave = { value ->
                value.toIntOrNull()?.let { port ->
                    scope.launch {
                        engine.settings.update { it.copy(port = port.coerceIn(1024, 65535)) }
                    }
                }
                dialog = null
            },
            onDismiss = { dialog = null },
        )

        SettingsDialog.Workspace -> {
            var path by remember { mutableStateOf(settings.workspace) }
            var problem by remember { mutableStateOf<String?>(null) }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(t("工作区路径", "Workspace path")) },
                text = {
                    Column {
                        OutlinedTextField(
                            value = path,
                            onValueChange = {
                                path = it
                                problem = com.dshpocket.agent.core.WorkspacePolicy.validate(it)
                            },
                            singleLine = true,
                            isError = problem != null,
                            modifier = Modifier.fillMaxWidth(),
                            supportingText = {
                                Text(
                                    problem ?: t("容器里始终显示为 /root/workspace", "Always shown as /root/workspace in the container"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf("/sdcard/DSH", "/sdcard/Download", "/sdcard/Documents").forEach { preset ->
                                FilterChip(
                                    selected = path == preset,
                                    onClick = {
                                        path = preset
                                        problem = null
                                    },
                                    label = { Text(preset.replace("/sdcard/", ""), style = MaterialTheme.typography.labelSmall) },
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            t("只支持共享存储里的具体目录（/sdcard/…）；整个 /sdcard 或 /data 这种目录不允许当工作区。", "Only a concrete folder under shared storage (/sdcard/…) is allowed; /sdcard itself or /data cannot be the workspace."),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val checked = com.dshpocket.agent.core.WorkspacePolicy.validate(path)
                            if (checked != null) {
                                problem = checked
                            } else {
                                scope.launch { engine.settings.update { it.copy(workspace = path.trim().trimEnd('/')) } }
                                dialog = null
                            }
                        },
                    ) { Text(t("保存", "Save")) }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(t("取消", "Cancel")) } },
            )
        }

        SettingsDialog.ResetEnvironment -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(t("删除容器环境？", "Delete the container environment?")) },
            text = { Text(t("会删除 Ubuntu rootfs 与运行库（约 1GB），工作区文件不受影响。下次进入安装页可以重装。", "This removes the Ubuntu rootfs and runtime libraries (~1 GB). Workspace files are untouched. You can reinstall from Setup.")) },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    scope.launch {
                        if (server.running) engine.stopServer()
                        engine.installer.uninstallEnvironment()
                    }
                }) { Text(t("删除", "Delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(t("取消", "Cancel")) } },
        )

        SettingsDialog.BridgePort -> TextValueDialog(
            title = t("设备 Shell 桥端口", "Device shell bridge port"),
            hint = t("1024 - 65535，默认 3090", "1024–65535, default 3090"),
            initial = settings.deviceShellPort.toString(),
            keyboardNumber = true,
            validate = { value ->
                val port = value.toIntOrNull()
                if (port == null || port !in 1024..65535) t("端口必须在 1024–65535 之间", "Port must be between 1024 and 65535") else null
            },
            onSave = { value ->
                value.toIntOrNull()?.let { port ->
                    scope.launch {
                        engine.settings.update { it.copy(deviceShellPort = port.coerceIn(1024, 65535)) }
                        engine.deviceShell.syncNow()
                    }
                }
                dialog = null
            },
            onDismiss = { dialog = null },
        )

        SettingsDialog.Theme -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(t("主题", "Theme")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("system" to t("跟随系统", "System default"), "dark" to t("深色", "Dark"), "light" to t("浅色", "Light")).forEach { (value, label) ->
                        SettingRow(
                            icon = BaseIcons.Sliders,
                            title = label,
                            onClick = {
                                scope.launch { engine.settings.update { it.copy(themeMode = value) } }
                                dialog = null
                            },
                            trailing = {
                                if (settings.themeMode == value) {
                                    Icon(Icons.Filled.Check, null, Modifier.size(16.dp), tint = accents.cyan)
                                }
                            },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(t("关闭", "Close")) } },
        )

        SettingsDialog.Language -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("界面语言") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "system" to t("跟随系统", "System default"),
                        "zh" to t("简体中文", "Chinese (Simplified)"),
                        "en" to "English",
                    ).forEach { (value, label) ->
                        SettingRow(
                            icon = BaseIcons.Translate,
                            title = label,
                            onClick = {
                                dialog = null
                                // 先立刻切 I18n：用户不用等 DataStore 写完就能看到新语言
                                com.dshpocket.agent.i18n.I18n.mode = value
                                scope.launch {
                                    engine.settings.update { it.copy(language = value) }
                                    com.dshpocket.agent.service.Notifications.ensureChannels(context)
                                }
                            },
                            trailing = {
                                if (settings.language == value) {
                                    Icon(Icons.Filled.Check, null, Modifier.size(16.dp), tint = accents.cyan)
                                }
                            },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(t("关闭", "Close")) } },
        )

        is SettingsDialog.CoreUpdate -> {
            val info = (dialog as SettingsDialog.CoreUpdate).info
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(if (info.hasUpdate) t("发现新版本", "Update available") else t("已是最新版", "Up to date")) },
                text = {
                    Text(
                        if (info.hasUpdate) {
                            t("当前 v${info.current} → 最新 v${info.latest}\n是否现在更新？更新需要下载依赖，请耐心等待。", "Current v${info.current} → latest v${info.latest}\nUpdate now? This downloads dependencies and may take a while.")
                        } else {
                            t("当前 dsh 已是最新版 v${info.current}。", "dsh is already up to date (v${info.current}).")
                        }
                    )
                },
                confirmButton = {
                    if (info.hasUpdate) {
                        TextButton(onClick = {
                            dialog = null
                            scope.launch { engine.installer.updateCore() }
                        }) { Text(t("更新", "Update")) }
                    } else {
                        TextButton(onClick = { dialog = null }) { Text(t("知道了", "OK")) }
                    }
                },
                dismissButton = {
                    if (info.hasUpdate) TextButton(onClick = { dialog = null }) { Text(t("取消", "Cancel")) }
                },
            )
        }

        null -> Unit
    }

    bridgeTest?.let { result ->
        AlertDialog(
            onDismissRequest = { bridgeTest = null },
            title = { Text(t("设备 Shell 测试", "Device shell test")) },
            text = {
                Text(
                    result,
                    style = com.dshpocket.agent.ui.theme.CodeTextStyle,
                    modifier = Modifier.heightIn(max = 320.dp),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    copyToClipboard(context, result, t("结果已复制", "Result copied"))
                }) { Text(t("复制", "Copy")) }
            },
            dismissButton = { TextButton(onClick = { bridgeTest = null }) { Text(t("关闭", "Close")) } },
        )
    }

    auditTail?.let { lines ->
        AlertDialog(
            onDismissRequest = { auditTail = null },
            title = { Text(t("设备 Shell 最近执行记录", "Recent device shell executions")) },
            text = {
                if (lines.isEmpty()) {
                    Text("还没有记录", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(
                        lines.joinToString("\n"),
                        style = com.dshpocket.agent.ui.theme.CodeTextStyle,
                        modifier = Modifier.heightIn(max = 360.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { copyToClipboard(context, lines.joinToString("\n"), t("记录已复制", "Records copied")) }) {
                    Text(t("复制", "Copy"))
                }
            },
            dismissButton = { TextButton(onClick = { auditTail = null }) { Text(t("关闭", "Close")) } },
        )
    }
}

@Composable
private fun TextValueDialog(
    title: String,
    hint: String,
    initial: String,
    keyboardNumber: Boolean = false,
    validate: ((String) -> String?)? = null,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = {
                    value = it
                    problem = null
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                isError = problem != null,
                placeholder = { Text(hint, style = MaterialTheme.typography.bodySmall) },
                supportingText = problem?.let {
                    { Text(it, style = MaterialTheme.typography.labelSmall) }
                },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = if (keyboardNumber) {
                        androidx.compose.ui.text.input.KeyboardType.Number
                    } else {
                        androidx.compose.ui.text.input.KeyboardType.Text
                    },
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                val checked = validate?.invoke(value)
                if (checked != null) problem = checked else onSave(value)
            }) { Text(t("保存", "Save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("取消", "Cancel")) } },
    )
}

private fun maskKey(key: String): String =
    if (key.length <= 8) "••••" else key.take(4) + "••••" + key.takeLast(4)

private fun permissionLabel(value: String): String = when (value) {
    "ask" -> t("每次询问", "Ask each time")
    "deny" -> t("禁止", "Deny")
    else -> t("允许", "Allow")
}

private fun nextPermission(value: String): String = when (value) {
    "allow" -> "ask"
    "ask" -> "deny"
    else -> "allow"
}
