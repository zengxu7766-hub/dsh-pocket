package com.dshpocket.agent.ui

import com.dshpocket.agent.i18n.t

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dshpocket.agent.core.Mirrors
import com.dshpocket.agent.core.BaseEngine
import com.dshpocket.agent.core.Repos
import com.dshpocket.agent.core.StepState
import com.dshpocket.agent.i18n.t
import com.dshpocket.agent.ui.components.InlineBanner
import com.dshpocket.agent.ui.components.LabeledProgress
import com.dshpocket.agent.ui.components.LogConsole
import com.dshpocket.agent.ui.components.PocketCard
import com.dshpocket.agent.ui.components.SectionHeader
import com.dshpocket.agent.ui.components.StatusPill
import com.dshpocket.agent.ui.theme.LocalPocketAccents
import com.dshpocket.agent.util.DevicePermissions
import com.dshpocket.agent.util.Format
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class AuthItem(
    val title: String,
    val subtitle: String,
    val granted: Boolean,
    val action: () -> Unit,
)

/**
 * 4 步安装向导：介绍 → 授权 → 配置镜像 → 安装完成。
 * 视觉沿用 App 自有主题（浅色/深色随设置），强调色走 LocalPocketAccents。
 */
@Composable
fun SetupScreen(engine: BaseEngine, onDone: () -> Unit) {
    val install by engine.installer.state.collectAsStateWithLifecycle()
    val settings by engine.settings.settings.collectAsStateWithLifecycle()
    val a11yStatus by engine.a11yBridge.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val accents = LocalPocketAccents.current

    var step by remember { mutableStateOf(0) }

    val logs = remember { mutableStateListOf<String>() }
    LaunchedEffect(Unit) {
        logs.addAll(engine.installer.recentLogs.value.takeLast(400))
        engine.installer.logs.collect { line ->
            logs.add(line)
            if (logs.size > 600) logs.removeAt(0)
        }
    }

    var speedResults by remember { mutableStateOf<Map<String, Repos.Speed>>(emptyMap()) }
    var testing by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var authTick by remember { mutableStateOf(0) }

    // 从系统设置页返回前台时自动重查授权状态（不靠用户手动点刷新）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) authTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val space by produceState<Pair<Boolean, Long>?>(null, install.installed, install.running) {
        value = withContext(Dispatchers.IO) {
            engine.installer.hasEnoughSpace() to engine.installer.freeSpaceBytes()
        }
    }

    val doneCount = install.steps.count { it.state == StepState.DONE }
    val totalCount = install.steps.size
    val running = install.running != null

    // 进入授权步时刷新一次权限状态（从系统设置返回后会触发 recombinant）
    LaunchedEffect(step, authTick) {
        if (step == 1) {
            engine.a11yBridge.refresh()
        }
    }

    val stepTitles = listOf(
        t("介绍", "Intro"),
        t("授权", "Permissions"),
        t("配置镜像", "Mirrors"),
        t("安装完成", "Install"),
    )
    val phaseLabels = listOf(
        t("准备应用", "Preparing"),
        t("核对并申请权限", "Permissions"),
        t("选择镜像源", "Mirrors"),
        t("检查启动配置", "Finishing"),
    )

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // ---------- 顶部步骤指示 ----------
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
            Row(
                Modifier
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier.size(7.dp).clip(CircleShape).background(accents.cyan),
                )
                Text(
                    t("部署中 · ${phaseLabels[step]}", "Deploying · ${phaseLabels[step]}"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    t("第 ${step + 1} 步 / 4", "Step ${step + 1} / 4"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(4) { index ->
                    Box(
                        Modifier
                            .weight(1f)
                            .height(5.dp)
                            .clip(CircleShape)
                            .background(
                                if (index <= step) accents.cyan
                                else MaterialTheme.colorScheme.surfaceVariant
                            ),
                    )
                }
            }
        }

        // ---------- 步骤内容 ----------
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
        ) {
            when (step) {
                0 -> IntroStep(accents.cyan, space?.second)
                1 -> AuthStep(
                    contextEngine = engine,
                    a11yConnected = a11yStatus.connected,
                    a11yEnabled = settings.a11yBridge,
                    tick = authTick,
                    onRefresh = { authTick++ },
                    accents = accents,
                )
                2 -> MirrorStep(
                    settings = settings,
                    speedResults = speedResults,
                    testing = testing,
                    onSelect = { kind, id ->
                        scope.launch {
                            engine.settings.update {
                                when (kind) {
                                    "ubuntu" -> it.copy(ubuntuMirror = id)
                                    "apt" -> it.copy(aptMirror = id)
                                    "node" -> it.copy(nodeMirror = id)
                                    "npm" -> it.copy(npmMirror = id)
                                    else -> it
                                }
                            }
                        }
                    },
                    onTest = {
                        testing = true
                        scope.launch {
                            try {
                                val ubuntu = engine.repos.speedTestUbuntu(Mirrors.ubuntu)
                                val node = engine.repos.speedTestNode(Mirrors.node)
                                val npm = engine.repos.speedTestNpm(Mirrors.npm)
                                speedResults = buildMap {
                                    ubuntu.forEach { put("ubuntu:${it.mirrorId}", it) }
                                    node.forEach { put("node:${it.mirrorId}", it) }
                                    npm.forEach { put("npm:${it.mirrorId}", it) }
                                }
                            } catch (_: Exception) {
                            } finally {
                                testing = false
                            }
                        }
                    },
                )
                3 -> InstallStepPage(
                    install = install,
                    running = running,
                    doneCount = doneCount,
                    totalCount = totalCount,
                    logs = logs,
                    showLogs = showLogs,
                    onToggleLogs = { showLogs = !showLogs },
                    space = space,
                    accents = accents,
                    onInstallAll = { scope.launch { engine.installer.installAll() } },
                    onCancel = { engine.installer.cancel() },
                    onStartStep = { s -> scope.launch { engine.installer.reinstall(s) } },
                    onRefresh = { scope.launch { engine.installer.refresh() } },
                )
            }
            Spacer(Modifier.height(16.dp))
        }

        // ---------- 底部操作栏 ----------
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
            if (step == 3 && install.installed) {
                Button(
                    onClick = onDone,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Text(t("进入 DSHA 主界面", "Enter DSHA"))
                }
            } else if (step == 3 && running) {
                OutlinedButton(
                    onClick = { engine.installer.cancel() },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Text(t("取消安装", "Cancel install"))
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (step > 0) {
                        OutlinedButton(
                            onClick = { step-- },
                            modifier = Modifier.weight(1f).height(52.dp),
                        ) { Text(t("上一步", "Back")) }
                    }
                    Button(
                        onClick = {
                            if (step < 3) step++ else {
                                scope.launch { engine.installer.installAll() }
                            }
                        },
                        modifier = Modifier.weight(if (step > 0) 2f else 1f).height(52.dp),
                        enabled = step < 3 || (!running && doneCount < totalCount),
                    ) {
                        Text(
                            if (step < 3) t("下一步", "Next")
                            else if (doneCount == 0) t("开始部署", "Start installing")
                            else t("继续安装（$doneCount/$totalCount）", "Continue ($doneCount/$totalCount)")
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IntroStep(accent: androidx.compose.ui.graphics.Color, freeBytes: Long?) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            t("你的 AI 工作台，就在手机里。", "Your AI workspace, right in your pocket."),
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(
            t("写代码、处理文件、使用工具。把完整的工作环境，随身带走。", "Write code, handle files, use tools. Carry a full working environment with you."),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PocketCard(contentPadding = 20.dp) {
            FeatureLine(androidx.compose.material.icons.Icons.Filled.Check, t("对话与任务", "Chat & tasks"), t("让模型理解需求，协作完成工作。", "Let the model understand and collaborate."), accent)
            Spacer(Modifier.height(16.dp))
            FeatureLine(BaseIcons.Terminal, t("完整的终端", "Full terminal"), t("保留熟悉的 Ubuntu 命令与多会话。", "Familiar Ubuntu commands and multiple sessions."), accent)
            Spacer(Modifier.height(16.dp))
            FeatureLine(BaseIcons.Chip, t("插件与设备能力", "Plugins & device"), t("按需安装插件，连接手机能力。", "Install plugins and connect phone capabilities."), accent)
        }
        SectionHeader(t("部署前检查", "Before you start"), t("确认环境可用", "Check the environment"))
        PocketCard(contentPadding = 16.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Check, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.tertiary)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(t("可用", "Ready"), style = MaterialTheme.typography.titleSmall)
                    Text(
                        t("Android · 系统 WebView · 可用 ${Format.bytes(freeBytes ?: 0L)}", "Android · System WebView · ${Format.bytes(freeBytes ?: 0L)} free"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun FeatureLine(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String, accent: androidx.compose.ui.graphics.Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = accent)
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AuthStep(
    contextEngine: BaseEngine,
    a11yConnected: Boolean,
    a11yEnabled: Boolean,
    tick: Int,
    onRefresh: () -> Unit,
    accents: com.dshpocket.agent.ui.theme.PocketAccents,
) {
    val context = androidx.compose.ui.platform.LocalContext.current

    // tick 变化时强制重查：从系统设置返回前台会递增 tick，授权状态随之实时同步
    val notificationGranted = remember(tick) { DevicePermissions.hasNotificationPermission(context) }
    val filesGranted = remember(tick) { DevicePermissions.hasAllFilesAccess() }
    val batteryGranted = remember(tick) { DevicePermissions.isIgnoringBatteryOptimizations(context) }
    val a11yGranted = remember(tick, a11yEnabled, a11yConnected) { a11yEnabled && a11yConnected }

    val items = mutableListOf<AuthItem>()
    items += AuthItem(
        t("通知", "Notifications"),
        t("部署进度 · 任务停止按钮", "Deploy progress · stop button"),
        notificationGranted,
    ) {
        runCatching {
            context.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
    items += AuthItem(
        t("存储读写", "Storage"),
        t("读写 /sdcard", "Read/write /sdcard"),
        filesGranted,
    ) { DevicePermissions.requestAllFilesAccess(context) }
    items += AuthItem(
        t("电池优化", "Battery"),
        t("忽略电池优化 · 后台常驻", "Ignore optimizations · stay in background"),
        batteryGranted,
    ) { DevicePermissions.requestIgnoreBatteryOptimizations(context) }
    items += AuthItem(
        t("无障碍", "Accessibility"),
        t("让 AI 操作手机屏幕 · 悬浮窗", "Let AI control the screen"),
        a11yGranted,
    ) { contextEngine.a11yBridge.openOurServiceSettings() }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(t("按需授权", "Permissions"), style = MaterialTheme.typography.headlineSmall)
        Text(
            t("全部可选选，之后可在设置中修改。", "All optional; change them later in Settings."),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val grantedCount = items.count { it.granted }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(t("推荐 $grantedCount/${items.size}", "Recommended $grantedCount/${items.size}"), style = MaterialTheme.typography.labelSmall, color = accents.cyan)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onRefresh) {
                Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(t("刷新状态", "Refresh"))
            }
        }
        LinearProgressIndicator(
            progress = { grantedCount / items.size.toFloat() },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
        )

        PocketCard(contentPadding = 4.dp) {
            items.forEachIndexed { index, item ->
                AuthRow(item = item, accent = accents.cyan)
                if (index < items.lastIndex) {
                    Spacer(Modifier.height(1.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.surfaceVariant))
                }
            }
        }
        InlineBanner(
            icon = Icons.Filled.Warning,
            title = t("不授权也能继续", "You can continue without granting"),
            body = t("权限只用来增强能力，不影响基础安装；随时可到 设置 → 设备能力 中开启。", "Permissions only enhance features and do not block install; enable them later in Settings."),
            tone = accents.amber,
        )
    }
}

@Composable
private fun AuthRow(item: AuthItem, accent: androidx.compose.ui.graphics.Color) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.titleSmall)
            Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(10.dp))
        if (item.granted) {
            StatusPill(t("已允许", "Allowed"), MaterialTheme.colorScheme.tertiary)
        } else {
            FilledTonalButton(onClick = item.action) {
                Text(t("去开启", "Enable"))
            }
        }
    }
}

@Composable
private fun MirrorStep(
    settings: com.dshpocket.agent.core.AppSettings,
    speedResults: Map<String, Repos.Speed>,
    testing: Boolean,
    onSelect: (String, String) -> Unit,
    onTest: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(t("配置镜像", "Mirrors"), style = MaterialTheme.typography.headlineSmall)
        Text(t("国内直连，测速用真实文件。", "Direct mirrors; speed test uses real files."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onTest, enabled = !testing) {
                Icon(BaseIcons.Gauge, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (testing) t("测速中…", "Testing…") else t("全线测速", "Test all mirrors"))
            }
        }
        PocketCard(contentPadding = 16.dp) {
            MirrorGroup("Ubuntu rootfs", "ubuntu", Mirrors.ubuntu, settings.ubuntuMirror, speedResults, testing) { onSelect("ubuntu", it) }
            Spacer(Modifier.height(14.dp))
            MirrorGroup(t("apt 软件源", "apt"), "apt", Mirrors.apt, settings.aptMirror, speedResults, testing) { onSelect("apt", it) }
            Spacer(Modifier.height(14.dp))
            MirrorGroup("Node.js", "node", Mirrors.node, settings.nodeMirror, speedResults, testing) { onSelect("node", it) }
            Spacer(Modifier.height(14.dp))
            MirrorGroup(t("npm registry（核心下载）", "npm"), "npm", Mirrors.npm, settings.npmMirror, speedResults, testing) { onSelect("npm", it) }
        }
    }
}

@Composable
private fun InstallStepPage(
    install: com.dshpocket.agent.core.InstallSnapshot,
    running: Boolean,
    doneCount: Int,
    totalCount: Int,
    logs: List<String>,
    showLogs: Boolean,
    onToggleLogs: () -> Unit,
    space: Pair<Boolean, Long>?,
    accents: com.dshpocket.agent.ui.theme.PocketAccents,
    onInstallAll: () -> Unit,
    onCancel: () -> Unit,
    onStartStep: (com.dshpocket.agent.core.InstallStep) -> Unit,
    onRefresh: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(t("安装完成", "Install"), style = MaterialTheme.typography.headlineSmall)
        PocketCard(contentPadding = 18.dp) {
            Text(
                if (install.installed) t("全部就绪，可以开始使用了", "Everything is ready")
                else t("正在准备运行环境…", "Preparing the environment…"),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(12.dp))
            install.steps.forEachIndexed { index, snapshot ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                when (snapshot.state) {
                                    StepState.DONE -> accents.emerald
                                    StepState.RUNNING -> accents.amber
                                    StepState.FAILED -> accents.rose
                                    else -> MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (snapshot.state == StepState.DONE) {
                            Icon(Icons.Filled.Check, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onPrimary)
                        } else {
                            Text("${index + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(snapshot.step.titleText, style = MaterialTheme.typography.titleSmall)
                        Text(snapshot.detail.ifBlank { snapshot.step.subtitleText }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                    }
                    StatusPill(
                        when (snapshot.state) {
                            StepState.DONE -> t("已完成", "Done")
                            StepState.RUNNING -> t("进行中", "Running")
                            StepState.FAILED -> t("失败", "Failed")
                            StepState.SKIPPED -> t("已跳过", "Skipped")
                            StepState.PENDING -> t("待安装", "Pending")
                        },
                        when (snapshot.state) {
                            StepState.DONE -> accents.emerald
                            StepState.RUNNING -> accents.amber
                            StepState.FAILED -> accents.rose
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (index < install.steps.lastIndex) Spacer(Modifier.height(12.dp))
            }
            if (running) {
                Spacer(Modifier.height(14.dp))
                LabeledProgress(
                    label = install.running?.titleText ?: "",
                    fraction = install.steps.firstOrNull { it.step == install.running }?.progress ?: 0f,
                    detail = install.message,
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onToggleLogs) {
                Icon(BaseIcons.Terminal, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (showLogs) t("收起安装日志", "Hide log") else t("查看安装日志", "View log"))
            }
            Spacer(Modifier.weight(1f))
            if (doneCount > 0 && !running) {
                TextButton(onClick = onRefresh) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(t("重新检测", "Re-check"))
                }
            }
        }
        if (showLogs) {
            LogConsole(lines = logs, modifier = Modifier.height(240.dp))
        }

        if (!install.installed && space?.first == false) {
            InlineBanner(
                icon = Icons.Filled.Warning,
                title = t("存储空间可能不够", "Storage may be insufficient"),
                body = t("完整环境约需 2.5 GB，当前可用 ${Format.bytes(space?.second ?: 0L)}", "Full environment needs ~2.5 GB. Available: ${Format.bytes(space?.second ?: 0L)}"),
                tone = accents.rose,
            )
        }
        InlineBanner(
            icon = Icons.Filled.Warning,
            title = t("安装期间请保持 App 在前台", "Keep the app in the foreground"),
            body = t("Android 可能在后台清理下载进程；中断后重新点一次即可续传。", "Android may kill background downloads; tap again to resume."),
            tone = accents.amber,
        )
    }
}

@Composable
private fun MirrorGroup(
    title: String,
    kind: String,
    mirrors: List<Mirrors.Mirror>,
    selected: String,
    speeds: Map<String, Repos.Speed>,
    testing: Boolean,
    onSelect: (String) -> Unit,
) {
    Column {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            mirrors.forEach { mirror ->
                val speed = speeds["$kind:${mirror.id}"]
                val label = buildString {
                    append(mirror.displayName)
                    when {
                        speed == null -> {}
                        speed.bytesPerSecond != null -> append(" ${Format.speed(speed.bytesPerSecond)}")
                        else -> append(" ✗")
                    }
                }
                FilterChip(
                    selected = selected == mirror.id,
                    onClick = { onSelect(mirror.id) },
                    label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
    }
}

@Composable
private fun StepCard(
    snapshot: com.dshpocket.agent.core.StepSnapshot,
    running: Boolean,
    onStart: () -> Unit,
) {
    val accents = LocalPocketAccents.current
    val (tone, label) = when (snapshot.state) {
        StepState.DONE -> accents.emerald to t("已完成", "Done")
        StepState.RUNNING -> accents.amber to t("进行中", "Running")
        StepState.FAILED -> accents.rose to t("失败", "Failed")
        StepState.SKIPPED -> MaterialTheme.colorScheme.onSurfaceVariant to t("已跳过", "Skipped")
        StepState.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant to t("待安装", "Pending")
    }
    PocketCard(contentPadding = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                when (snapshot.state) {
                    StepState.DONE -> Icons.Filled.Check
                    StepState.FAILED -> Icons.Filled.Warning
                    StepState.RUNNING -> BaseIcons.Bolt
                    else -> BaseIcons.Download
                },
                null,
                Modifier.size(20.dp),
                tint = tone,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(snapshot.step.titleText, style = MaterialTheme.typography.titleSmall)
                Text(snapshot.detail.ifBlank { snapshot.step.subtitleText }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
            }
            Spacer(Modifier.width(8.dp))
            StatusPill(label, tone)
        }
        if (snapshot.state == StepState.RUNNING) {
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(progress = { snapshot.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape))
        }
        if (snapshot.error != null) {
            Spacer(Modifier.height(10.dp))
            Text(snapshot.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
        }
        if (snapshot.state != StepState.RUNNING && !running) {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (snapshot.state != StepState.DONE) {
                    FilledTonalButton(onClick = onStart) {
                        Text(if (snapshot.state == StepState.FAILED) t("重试", "Retry") else t("开始这一步", "Start this step"))
                    }
                } else {
                    OutlinedButton(onClick = onStart) { Text(t("重装", "Reinstall")) }
                }
            }
        }
    }
}
