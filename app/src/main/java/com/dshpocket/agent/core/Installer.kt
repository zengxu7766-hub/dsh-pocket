package com.dshpocket.agent.core

import android.content.Context
import android.system.Os
import com.dshpocket.agent.i18n.I18n
import com.dshpocket.agent.i18n.t
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 安装流水线的步骤。 */
enum class InstallStep(
    val id: String,
    val title: String,
    val subtitle: String,
    val optional: Boolean = false,
) {
    BOOT("boot", "运行时就绪", "内置 proot 与动态库"),
    ROOTFS("rootfs", "Ubuntu 根文件系统", "下载并解压 arm64 基础系统（约 30 MB）"),
    TOOLS("tools", "基础工具", "git / curl / ripgrep 等（走镜像源 apt）"),
    NODE("node", "Node.js", "LTS 版本，插件与 npm 项目会用到", optional = true),
    CORE("core", "智能体核心", "安装核心本体（二进制或 npm 全局包）"),
    CONFIG("config", "容器配置", "写入 shell 环境、npm 源与核心配置");

    /** 英文文案（枚举在类加载时创建，不能直接调用 t()，否则会锁死当时的语言）。 */
    val titleEn: String
        get() = when (this) {
            BOOT -> "Runtime ready"
            ROOTFS -> "Ubuntu rootfs"
            TOOLS -> "Base tools"
            NODE -> "Node.js"
            CORE -> "Agent core"
            CONFIG -> "Container config"
        }

    val subtitleEn: String
        get() = when (this) {
            BOOT -> "Bundled proot and shared libraries"
            ROOTFS -> "Download and extract the arm64 base system (~30 MB)"
            TOOLS -> "git / curl / ripgrep and more (via apt mirror)"
            NODE -> "LTS build for plugins and npm projects"
            CORE -> "Install the core itself (binary or npm global package)"
            CONFIG -> "Write shell environment, npm registry and core config"
        }

    /** 当前语言下的标题/副标题。 */
    val titleText: String get() = I18n.t(title, titleEn)
    val subtitleText: String get() = I18n.t(subtitle, subtitleEn)
}

enum class StepState { PENDING, RUNNING, DONE, FAILED, SKIPPED }

data class StepSnapshot(
    val step: InstallStep,
    val state: StepState = StepState.PENDING,
    val detail: String = "",
    val progress: Float = -1f,
    val error: String? = null,
)

data class InstallSnapshot(
    val steps: List<StepSnapshot> = InstallStep.entries.map { StepSnapshot(it) },
    val running: InstallStep? = null,
    val message: String = "",
    val installed: Boolean = false,
) {
    fun step(step: InstallStep): StepSnapshot = steps.first { it.step == step }
}

/**
 * 分步安装：每一步都可单独重跑（断网、换镜像、换版本都不需要从头来）。
 * 所有状态落盘到 `files/linux/state.json`，重启 App 后能续上。
 *
 * 几条必须守住的规则：
 *   - 取消只是「请求」：正在跑的协程真正结束后，job 才会清空，不会出现两套流水线同时改 rootfs；
 *   - 失败信息（FAILED + error）不会被 refresh() 抹掉，用户随时能看到哪一步为什么失败；
 *   - 大动作尽量原子：rootfs 先解压到 `ubuntu.new` 再整体替换，下载包留到自检通过才删。
 */
class Installer(
    private val context: Context,
    private val paths: BasePaths,
    private val proot: Proot,
    private val shell: GuestShell,
    private val downloads: Downloader,
    private val repos: Repos,
    private val net: NetworkBridge,
    private val settings: SettingsStore,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(InstallSnapshot())
    val state: StateFlow<InstallSnapshot> = _state.asStateFlow()

    private val _logs = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 1024)
    val logs: SharedFlow<String> = _logs.asSharedFlow()

    /** 日志环形缓冲：给「终端 → 安装日志」做历史回填，并且支持真正的「清屏」。 */
    private val recent = ArrayDeque<String>()
    private val _recentLogs = MutableStateFlow<List<String>>(emptyList())
    val recentLogs: StateFlow<List<String>> = _recentLogs.asStateFlow()

    private val _versions = MutableStateFlow<Map<String, String>>(emptyMap())
    val versions: StateFlow<Map<String, String>> = _versions.asStateFlow()

    private var job: Job? = null

    /** 用户点了取消：下载与解压都会尽快退出（协程取消 + 显式检查双保险）。 */
    @Volatile
    private var cancelRequested = false

    val isBusy: Boolean get() = job?.isActive == true

    fun clearLogs() {
        synchronized(recent) {
            recent.clear()
            _recentLogs.value = emptyList()
        }
    }

    // ------------------------------------------------------------------ 对外 API

    suspend fun refresh() = withContext(Dispatchers.IO) {
        val records = readState()
        val disk = detectOnDisk()
        val steps = InstallState.merge(
            records = records,
            disk = disk,
            running = _state.value.running,
            current = { step -> _state.value.step(step) },
        )
        _state.update {
            it.copy(
                steps = steps,
                installed = InstallState.isInstalled(steps, settings.snapshot().installNode),
            )
        }
        _versions.value = loadVersions()
    }

    /** 一键安装：按依赖顺序跑所有还没完成的步骤。 */
    suspend fun installAll() {
        val pending = _state.value.steps
            .filter { it.state != StepState.DONE }
            .map { it.step }
        installSteps(InstallStep.entries.filter { it in pending })
    }

    /** 单独重跑某一步。 */
    suspend fun reinstall(step: InstallStep) = installSteps(listOf(step))

    suspend fun installSteps(steps: List<InstallStep>) {
        // 有任务在跑就拒绝新任务（取消也走这个判断：cancel() 不会立刻清 job）
        if (job?.isActive == true) return
        cancelRequested = false
        val current = settings.snapshot()
        val recipe = CoreRegistry.default()
        val started = scope.launch {
            try {
                for (step in steps) {
                    if (cancelRequested) throw CancellationException(t("已取消", "Cancelled"))
                    // Node 通常是可选的；但 npm 安装形态的核心（dsh）离不开它，此时强制安装。
                    if (step == InstallStep.NODE && !current.installNode && !recipe.requiresNode) {
                        updateStep(step, StepState.SKIPPED, detail = t("已跳过", "Skipped"))
                        continue
                    }
                    // 任何一步都先把内置运行时铺好（幂等），避免用户只重跑某一步时缺依赖
                    runCatching { proot.stageBootRuntime() }
                    markRunning(step)
                    val detail = withContext(Dispatchers.IO) { runStep(step, current) }
                    updateStep(step, StepState.DONE, detail = detail, progress = 1f)
                    log(t("✔ ${step.title}：完成（$detail）", "✔ ${step.titleEn}: done ($detail)"))
                }
                _state.update { it.copy(running = null, message = t("安装完成", "Installation complete")) }
            } catch (cancelled: CancellationException) {
                // 被取消的步骤不能留在 RUNNING：它已经不会继续跑了，界面得允许重试
                _state.value.running?.let { step ->
                    updateStep(step, StepState.PENDING, detail = t("已取消", "Cancelled"))
                }
                _state.update { it.copy(running = null, message = t("已取消", "Cancelled")) }
                throw cancelled
            } catch (error: Exception) {
                val running = _state.value.running
                if (running != null) {
                    updateStep(running, StepState.FAILED, error = error.message ?: error.toString())
                    log(t("✘ ${running.title}：失败 — ${error.message}", "✘ ${running.titleEn}: failed — ${error.message}"))
                }
                _state.update { it.copy(running = null, message = error.message ?: t("安装失败", "Installation failed")) }
            } finally {
                // 取消时这里也在取消的协程里：必须用 NonCancellable，否则状态刷不回去
                withContext(NonCancellable) {
                    persistState()
                    refresh()
                }
            }
        }
        job = started
        started.join()
        if (job === started) job = null
    }

    fun cancel() {
        cancelRequested = true
        _state.update { it.copy(message = t("正在取消…", "Cancelling…")) }
    }

    /** 把核心更新到最新版（只跑 CORE 步骤）。 */
    suspend fun updateCore() = reinstall(InstallStep.CORE)

    data class CoreUpdate(
        val current: String,
        val latest: String,
        val hasUpdate: Boolean,
    )

    /**
     * 查询核心是否有新版：当前版本取磁盘探测（versions["core"]），
     * 最新版本取 npm registry 的 dist-tag latest。拿不到最新版时按「无更新」处理，
     * 不阻塞用户（仍可从设置里手动强制更新）。
     */
    suspend fun checkCoreUpdate(): CoreUpdate = withContext(Dispatchers.IO) {
        val config = settings.snapshot()
        val recipe = CoreRegistry.default()
        val pkg = recipe.npmPackage
        val current = versions.value["core"]?.trim().orEmpty()
        if (pkg.isNullOrBlank()) {
            return@withContext CoreUpdate(current, "", false)
        }
        val registry = Mirrors.find(Mirrors.npm, config.npmMirror)
        val latest = runCatching { repos.npmPackageVersion(registry.base, pkg) }.getOrNull().orEmpty()
        if (latest.isBlank() || current.isBlank()) {
            return@withContext CoreUpdate(current, latest, false)
        }
        CoreUpdate(current, latest, Versions.isNewer(latest, current))
    }

    /** 容器目录所在分区的可用空间（-1 表示读不到）。 */
    fun freeSpaceBytes(): Long = try {
        android.os.StatFs(paths.home.absolutePath).availableBytes
    } catch (_: Exception) {
        -1L
    }

    /** 完整环境大约占 1.2~1.8 GB，留 2 GB 比较稳妥。 */
    fun hasEnoughSpace(): Boolean {
        val free = freeSpaceBytes()
        return free < 0 || free >= MIN_FREE_BYTES
    }

    /** 删除容器环境。调用方负责先停服务。 */
    suspend fun uninstallEnvironment() = withContext(Dispatchers.IO) {
        if (isBusy) {
            cancel()
            log(t("等待当前任务停止后再清理…", "Waiting for the current task to stop before cleaning up…"))
            runCatching { job?.join() }
            if (job?.isActive == true) {
                throw IllegalStateException(t("安装任务还在运行，请稍后再试", "An install task is still running; try again later"))
            }
        }
        log(t("开始清理容器环境…", "Cleaning the container environment…"))
        FileOps.deleteTree(paths.rootfs)
        // 半途留下的中间目录也要清，否则「已删除」之后还能剩几百 MB
        FileOps.deleteTree(File(paths.home, "ubuntu.new"))
        FileOps.deleteTree(File(paths.home, "ubuntu.old"))
        FileOps.deleteTree(paths.tmpDir)
        FileOps.deleteTree(paths.libDir)
        FileOps.deleteTree(paths.downloadDir)
        FileOps.deleteTree(paths.shmDir)
        paths.stateFile.delete()
        _state.value = InstallSnapshot()
        _versions.value = emptyMap()
        log(t("容器环境已删除（工作区文件不受影响）", "Container environment deleted (workspace files are untouched)"))
    }

    /** 读取可展示的版本信息。 */
    suspend fun loadVersions(): Map<String, String> = withContext(Dispatchers.IO) {
        val result = LinkedHashMap<String, String>()
        val state = readStateJson()
        state.optJSONObject("versions")?.let { versions ->
            for (key in versions.keys()) result[key] = versions.optString(key)
        }
        if (result["ubuntu"].isNullOrBlank()) {
            val osRelease = File(paths.rootfs, "etc/os-release")
            if (osRelease.isFile) {
                osRelease.readLines().firstOrNull { it.startsWith("PRETTY_NAME=") }
                    ?.substringAfter('=')?.trim('"')?.let { result["ubuntu"] = it }
            }
        }
        // 核心版本以磁盘上 npm 包的 package.json 为准：持久化值可能是安装早期
        // 子进程还没就绪时存下的空串。每次 refresh 都重新读一次，自愈。
        val diskVersion = CoreVersion.fromDisk(paths.rootfs)
        if (diskVersion.isNotBlank()) result["core"] = diskVersion
        result
    }

    // ------------------------------------------------------------------ 步骤实现

    private suspend fun runStep(step: InstallStep, config: AppSettings): String = when (step) {
        InstallStep.BOOT -> stepBoot()
        InstallStep.ROOTFS -> stepRootfs(config)
        InstallStep.TOOLS -> stepTools(config)
        InstallStep.NODE -> stepNode(config)
        InstallStep.CORE -> stepCore(config)
        InstallStep.CONFIG -> stepConfig(config)
    }

    private suspend fun stepBoot(): String {
        log(t("准备 proot 运行时…", "Preparing the proot runtime…"))
        proot.stageBootRuntime()
        log(t("proot: ${paths.prootBin.length()} 字节，loader: ${paths.prootLoader.length()} 字节", "proot: ${paths.prootBin.length()} bytes, loader: ${paths.prootLoader.length()} bytes"))
        return t("proot 已就绪", "proot is ready")
    }

    private suspend fun stepRootfs(config: AppSettings): String {
        // 用与「一键安装」相同的阈值：单独重跑这一步也得留够后续步骤所需的峰值空间
        val free = freeSpaceBytes()
        if (free > 0 && free < MIN_FREE_BYTES) {
            throw IllegalStateException(
                t("存储空间不足：至少需要 ${MIN_FREE_BYTES / 1024 / 1024} MB 空闲（当前 ${free / 1024 / 1024} MB）", "Not enough storage: need at least ${MIN_FREE_BYTES / 1024 / 1024} MB free (currently ${free / 1024 / 1024} MB)"),
            )
        }
        val mirror = Mirrors.find(Mirrors.ubuntu, config.ubuntuMirror)
        setProgress(0.01f, t("查找镜像文件…", "Looking for mirror files…"))
        val artifact = try {
            repos.ubuntuBase(mirror)
        } catch (error: Exception) {
            log(t("镜像 ${mirror.displayName} 不可用（${error.message}），自动换一个…", "Mirror ${mirror.displayName} is unavailable (${error.message}); trying another…"))
            val fallback = Mirrors.ubuntu.firstOrNull { it.id != mirror.id } ?: throw error
            repos.ubuntuBase(fallback).also { log(t("改用 ${fallback.displayName}", "Trying ${fallback.displayName}")) }
        }
        val sizeText = if (artifact.size > 0) "${artifact.size / 1024 / 1024} MB" else t("大小未知", "Size unknown")
        log(t("rootfs：${artifact.fileName}（$sizeText）来自 ${mirror.displayName}", "rootfs: ${artifact.fileName} ($sizeText) from ${mirror.displayName}"))

        // 备选地址直接用同一个文件名拼，不再逐个镜像去拉目录列表（那会让下载晚十几秒）
        val urls = buildList {
            add(artifact.url)
            Mirrors.ubuntu.filter { it.id != mirror.id }.forEach { add("${it.base}/${artifact.fileName}") }
        }.distinct()

        val target = File(paths.downloadDir, artifact.fileName)
        val expected = Downloader.ExpectedHash.sha256(artifact.sha256)
        if (expected == null) log(t("提示：该镜像没有提供 SHA256SUMS，本次跳过摘要校验", "Note: this mirror has no SHA256SUMS; skipping checksum verification"))
        val file = downloads.fetchFrom(urls, target, expected, isCanceled = { cancelRequested }) { progress ->
            val detail = if (progress.known) {
                t("下载中 ${progress.bytes / 1024 / 1024}MB / ${progress.total / 1024 / 1024}MB", "Downloading ${progress.bytes / 1024 / 1024}MB / ${progress.total / 1024 / 1024}MB")
            } else {
                t("下载中 ${progress.bytes / 1024 / 1024}MB", "Downloading ${progress.bytes / 1024 / 1024}MB")
            }
            setProgress((progress.fraction * 0.7f).coerceIn(0f, 0.7f), detail)
        }
        if (expected != null) log(t("rootfs 摘要校验通过", "rootfs checksum verified"))

        // 先解压到 ubuntu.new：自检通过后再整体替换，失败则回滚，避免把能用的环境毁掉
        setProgress(0.72f, t("解压中…", "Extracting…"))
        val staging = File(paths.home, "ubuntu.new")
        FileOps.deleteTree(staging)
        staging.mkdirs()
        val stats = TarExtract.extract(
            archive = file,
            dest = staging,
            isActive = { !cancelRequested },
            onProgress = { s ->
                val fraction = if (artifact.size > 0) (s.bytes.toFloat() / (artifact.size * 4f)) else 0f
                setProgress(0.72f + fraction.coerceIn(0f, 0.2f), t("解压 ${s.files} 个文件…", "Extracting ${s.files} files…"))
            },
        )
        log(t("解压完成：${stats.files} 个文件，${stats.bytes / 1024 / 1024} MB", "Extracted ${stats.files} files, ${stats.bytes / 1024 / 1024} MB") +
            if (stats.skippedLinks > 0 || stats.escaped > 0) {
                t("（跳过链接 ${stats.skippedLinks} 个，越界条目 ${stats.escaped} 个）", " (skipped ${stats.skippedLinks} links, ${stats.escaped} out-of-tree entries)")
            } else {
                ""
            })

        val backup = FileOps.beginSwap(staging, paths.rootfs)
        try {
            writeGuestFile("/etc/profile.d/90-pocket.sh", assetText("scripts/profile.sh"), 0b110_100_100)
            net.writeResolvConf()
            installSystemCaBundle()

            setProgress(0.95f, t("自检…", "Verifying…"))
            val check = shell.run(
                "uname -m && . /etc/os-release && echo \$PRETTY_NAME && id -u",
                config,
                timeoutMs = 90_000,
                isCanceled = { cancelRequested },
            )
            if (!check.success) {
                throw IllegalStateException(t("rootfs 自检失败：${check.text.takeLast(400)}", "rootfs verification failed: ${check.text.takeLast(400)}"))
            }
            val arch = check.lines.firstOrNull()?.trim().orEmpty()
            if (arch != "aarch64") throw IllegalStateException(t("rootfs 架构异常：$arch", "Unexpected rootfs architecture: $arch"))
        } catch (error: Exception) {
            // 自检/写配置失败：把旧环境换回来（如果本来就没有旧环境，就清掉这份坏的）
            runCatching { FileOps.rollbackSwap(backup, paths.rootfs) }
                .onFailure { log(t("回滚失败，请到设置里删除环境后重装：${it.message}", "Rollback failed. Delete the environment in Settings and reinstall: ${it.message}")) }
            throw error
        }
        FileOps.finishSwap(backup)

        // 自检通过才删下载包（删早了失败就得重下 30 MB）
        file.delete()
        saveVersion("ubuntu", artifact.version)
        return "Ubuntu ${artifact.version}"
    }

    private suspend fun stepTools(config: AppSettings): String {
        val apt = Mirrors.find(Mirrors.apt, config.aptMirror)
        net.writeResolvConf()
        installSystemCaBundle()
        // apt 源是 HTTPS：没有 CA 就没有证书校验，明确失败，绝不悄悄退回明文源
        val ca = File(paths.rootfs, CaBundle.GUEST_PATH)
        if (CaBundle.needsInjection(ca.isFile, if (ca.isFile) ca.length() else 0)) {
            throw IllegalStateException(
                t("容器里没有可用的 CA 证书，无法安全地安装软件包：", "No usable CA certificates in the container; packages cannot be installed securely:") +
                    t("请确认设备系统证书可读（注入失败会打日志），或换一个支持 HTTPS 的镜像源后重试。", "Make sure the system certificates are readable (injection failures are logged), or switch to an HTTPS mirror and retry."),
            )
        }
        if (apt.base.startsWith("http://")) {
            throw IllegalStateException(t("当前 apt 源是明文 http（${apt.displayName}），请在安装页换成 https 源后重试。", "The apt mirror is plain HTTP (${apt.displayName}); switch to an HTTPS mirror in Setup and retry."))
        }
        val distro = detectUbuntuCodename() ?: "noble"
        log(t("apt 源：${apt.displayName}（${apt.base}，发行版 $distro）", "apt mirror: ${apt.displayName} (${apt.base}, distro $distro)"))
        val script = assetText("scripts/setup-apt.sh")
            .replace("@APT_MIRROR@", apt.base)
            .replace("@DISTRO@", distro)
        writeGuestFile("/root/.pocket/setup-apt.sh", script, 0b111_101_101)
        writeGuestFile("/root/.pocket/install-tools.sh", assetText("scripts/install-tools.sh"), 0b111_101_101)

        setProgress(0.1f, t("刷新软件源…", "Refreshing package lists…"))
        val update = shell.run(
            "/root/.pocket/setup-apt.sh",
            config,
            timeoutMs = 600_000,
            isCanceled = { cancelRequested },
        ) { line -> log("apt: $line") }
        if (!update.success) {
            val text = update.text
            val hint = if (text.contains("No system certificates", ignoreCase = true) || text.contains("Certificate verification failed", ignoreCase = true)) {
                t("（容器里的 CA 证书不可用：重跑第 2 步「安装 Ubuntu 环境」会重新注入系统证书）", " (CA certificates in the container are unusable: rerun step 2, Install Ubuntu, to inject them again)")
            } else {
                ""
            }
            throw IllegalStateException(t("apt update 失败$hint：${text.takeLast(400)}", "apt update failed$hint: ${text.takeLast(400)}"))
        }

        setProgress(0.5f, t("安装基础工具…", "Installing base tools…"))
        val install = shell.run(
            "/root/.pocket/install-tools.sh",
            config,
            timeoutMs = 900_000,
            isCanceled = { cancelRequested },
        ) { line -> log("apt: $line") }
        if (!install.success) {
            val text = install.text
            val hint = when {
                text.contains("dpkg was interrupted", ignoreCase = true) ->
                    t("（dpkg 中断过，重跑本步骤会自动修复）", " (a previous dpkg run was interrupted; rerunning this step fixes it)")
                text.contains("CA 证书") || text.contains("CA certificates", ignoreCase = true) || text.contains("No system certificates", ignoreCase = true) ->
                    t("（容器里缺少 CA 证书：先重跑第 2 步「安装 Ubuntu 环境」注入系统证书，再回来重试）", " (CA certificates are missing: rerun step 2, Install Ubuntu, then retry)")
                else -> ""
            }
            throw IllegalStateException(t("工具安装失败$hint：${text.takeLast(400)}", "Tool installation failed$hint: ${text.takeLast(400)}"))
        }
        saveVersion("tools", "ready")
        return t("git / curl / ripgrep 已就绪", "git / curl / ripgrep are ready")
    }

    private suspend fun stepNode(config: AppSettings): String {
        val mirror = Mirrors.find(Mirrors.node, config.nodeMirror)
        setProgress(0.02f, t("解析 Node 版本…", "Resolving Node version…"))
        val artifact = try {
            repos.nodeLts(mirror)
        } catch (error: Exception) {
            log(t("镜像 ${mirror.displayName} 不可用（${error.message}），自动换一个…", "Mirror ${mirror.displayName} is unavailable (${error.message}); trying another…"))
            val fallback = Mirrors.node.firstOrNull { it.id != mirror.id } ?: throw error
            repos.nodeLts(fallback).also { log(t("改用 ${fallback.displayName}", "Trying ${fallback.displayName}")) }
        }
        log(t("Node：${artifact.version}（${artifact.fileName}）来自 ${mirror.displayName}", "Node: ${artifact.version} (${artifact.fileName}) from ${mirror.displayName}"))
        // 核心可能要求更高的 Node：镜像给的是「最新 LTS」，正常情况够用，
        // 但镜像滞后时必须明确报出来，而不是装完才发现核心跑不起来。
        CoreRegistry.default().minNodeVersion?.let { min ->
            if (Versions.compare(artifact.version, min) < 0) {
                throw IllegalStateException(
                    t("${CoreRegistry.default().label} 需要 Node.js ≥ $min，但镜像 ${mirror.displayName} 提供的最新 LTS 是 ${artifact.version}。请换一个 Node 镜像（例如 npmmirror 或华为云）后重试。",
                        "${CoreRegistry.default().label} requires Node.js ≥ $min, but the newest LTS on ${mirror.displayName} is ${artifact.version}. Switch to another Node mirror (npmmirror or Huawei Cloud) and retry."),
                )
            }
        }

        val urls = buildList {
            add(artifact.url)
            Mirrors.node.filter { it.id != mirror.id }.forEach {
                add("${it.base}/${artifact.version}/${artifact.fileName}")
            }
        }.distinct()

        val target = File(paths.downloadDir, artifact.fileName)
        val expected = Downloader.ExpectedHash.sha256(artifact.sha256)
        if (expected == null) log(t("提示：该镜像没有 SHASUMS256.txt，本次跳过摘要校验", "Note: this mirror has no SHASUMS256.txt; skipping checksum verification"))
        val file = downloads.fetchFrom(urls, target, expected, isCanceled = { cancelRequested }) { progress ->
            setProgress(
                (progress.fraction * 0.8f).coerceIn(0f, 0.8f),
                t("下载 Node ${progress.bytes / 1024 / 1024}MB / ${(progress.total / 1024 / 1024).coerceAtLeast(0)}MB", "Downloading Node ${progress.bytes / 1024 / 1024}MB / ${(progress.total / 1024 / 1024).coerceAtLeast(0)}MB"),
            )
        }
        if (expected != null) log(t("Node 摘要校验通过", "Node checksum verified"))

        setProgress(0.82f, t("解压 Node…", "Extracting Node…"))
        // 换镜像/LTS 版本时把旧 Node 清干净，否则 include/lib 里头和库会混版本
        listOf(
            "usr/local/lib/node_modules",
            "usr/local/include/node",
            "usr/local/share/doc/node",
            "usr/local/share/man/man1/node.1",
        ).forEach { relative -> FileOps.deleteTree(File(paths.rootfs, relative)) }
        listOf("node", "npm", "npx").forEach { name -> File(paths.rootfs, "usr/local/bin/$name").delete() }
        val dest = File(paths.rootfs, "usr/local")
        TarExtract.extract(
            archive = file,
            dest = dest,
            strip = 1,
            isActive = { !cancelRequested },
            onProgress = { s ->
                setProgress(0.82f + (s.files % 100) / 500f, t("解压 ${s.files} 个文件…", "Extracting ${s.files} files…"))
            },
        )
        runCatching { Os.chmod(File(dest, "bin/node").absolutePath, 0b111_101_101) }
        val npmBin = File(dest, "lib/node_modules/npm/bin/npm-cli.js")
        if (npmBin.isFile) {
            File(dest, "bin/npm").delete()
            File(dest, "bin/npx").delete()
            runCatching {
                Os.symlink("../lib/node_modules/npm/bin/npm-cli.js", File(dest, "bin/npm").absolutePath)
                Os.symlink("../lib/node_modules/npm/bin/npx-cli.js", File(dest, "bin/npx").absolutePath)
            }
        }
        file.delete()

        setProgress(0.95f, t("自检…", "Verifying…"))
        val check = shell.run("node -v", config, timeoutMs = 120_000, isCanceled = { cancelRequested })
        if (!check.success) throw IllegalStateException(t("Node 自检失败：${check.text.takeLast(300)}", "Node verification failed: ${check.text.takeLast(300)}"))

        // npm 是 Node 包自带的，多数核心并不依赖它。个别 Node 大版本在 proot 下的
        // 模块解析会失败（CI 里 Node 24 的 npm 报 Cannot find module …/walk-up-path/…），
        // 这不该让整个安装中断：只记一条日志，用户真要用 npm 时可以在终端里看到原因。
        val npm = shell.run("npm -v", config, timeoutMs = 120_000, isCanceled = { cancelRequested })
        if (!npm.success) {
            log(t("注意：npm 自检失败（不影响核心本体）：${npm.text.lineSequence().firstOrNull()?.trim().orEmpty()}", "Note: npm self-check failed (the core itself is unaffected): ${npm.text.lineSequence().firstOrNull()?.trim().orEmpty()}"))
        }

        // pnpm：dsh plugin add/remove 内部就是转发给 pnpm（spawn pnpm），
        // 没有它装插件会报 ENOENT。这个 Node 发行包不带 corepack，所以直接用 npm 全局装。
        // 幂等：已装则跳过；失败只记日志，不阻断 Node 步骤（pnpm 只影响插件管理）。
        setProgress(0.98f, t("安装 pnpm（插件管理需要）…", "Installing pnpm (needed for plugin management)…"))
        val pnpmCheck = shell.run("pnpm -v", config, timeoutMs = 60_000, isCanceled = { cancelRequested })
        if (!pnpmCheck.success) {
            val registry = Mirrors.find(Mirrors.npm, config.npmMirror)
            val pnpmInstall = shell.run(
                "npm install -g pnpm --registry ${registry.base} --no-audit --no-fund",
                config,
                timeoutMs = 5 * 60_000,
                isCanceled = { cancelRequested },
            )
            if (!pnpmInstall.success) {
                log(t("注意：pnpm 安装失败（插件管理将不可用）：${pnpmInstall.text.takeLast(300)}", "Note: pnpm install failed (plugin management unavailable): ${pnpmInstall.text.takeLast(300)}"))
            } else {
                log(t("pnpm 已安装", "pnpm installed"))
            }
        } else {
            log(t("pnpm 已存在：${pnpmCheck.text.trim()}", "pnpm already present: ${pnpmCheck.text.trim()}"))
        }

        saveVersion("node", artifact.version)
        return "Node ${check.lines.firstOrNull()?.trim() ?: artifact.version}"
    }

    /** 安装核心本体：按配方的安装形态分派。 */
    private suspend fun stepCore(config: AppSettings): String {
        val recipe = CoreRegistry.default()
        return when (recipe.installType) {
            InstallType.NPM_GLOBAL -> stepNpmGlobal(config, recipe)
            InstallType.PYTHON_UV, InstallType.SCRIPT ->
                throw IllegalStateException(t("核心 ${recipe.label} 的安装方式（${recipe.installType}）还没实现", "The install type ${recipe.installType} for ${recipe.label} is not implemented yet"))
        }
    }

    /**
     * npm 全局包形态（dsh）。
     *
     * 注意几件事：
     *   - 依赖树很大（600+ 包、1 GB+），必须走镜像并给出进度，否则用户以为卡死；
     *   - `--ignore-scripts` 不能随便加：部分包靠 postinstall 落地原生模块；
     *   - 装完必须跑一次 `--version` 自检，否则「装完了但跑不起来」会拖到启动阶段才暴露。
     */
    private suspend fun stepNpmGlobal(config: AppSettings, recipe: CoreRecipe): String {
        val pkg = recipe.npmPackage
            ?: throw IllegalStateException(t("核心 ${recipe.label} 没配 npm 包名", "Core ${recipe.label} has no npm package configured"))
        val registry = Mirrors.find(Mirrors.npm, config.npmMirror)

        // 先确认 Node 在容器里可用：npm 全局包的核心离不开它
        val nodeCheck = shell.run("node -v", config, timeoutMs = 60_000, isCanceled = { cancelRequested })
        if (!nodeCheck.success) {
            throw IllegalStateException(
                t("这个核心依赖 Node.js，但容器里没有可用的 node。请先完成「Node.js」这一步（它是本核心的必需项）。",
                    "This core depends on Node.js, but no usable node was found in the container. Finish the Node.js step first (it is required for this core)."),
            )
        }
        val nodeVersion = nodeCheck.text.trim().lines().firstOrNull { it.contains('v') }?.trim().orEmpty()
        // 版本下限来自包自己的 engines.node：装个更老的 LTS 会让核心启动即失败
        recipe.minNodeVersion?.let { min ->
            if (nodeVersion.isNotBlank() && Versions.compare(nodeVersion, min) < 0) {
                throw IllegalStateException(
                    t("${recipe.label} 需要 Node.js ≥ $min，容器里是 $nodeVersion。请重跑「Node.js」这一步拉取更新的版本。",
                        "${recipe.label} requires Node.js ≥ $min, but the container has $nodeVersion. Rerun the Node.js step to fetch a newer build."),
                )
            }
        }
        log(t("Node $nodeVersion，开始安装 $pkg（registry: ${registry.base}）", "Node $nodeVersion; installing $pkg (registry: ${registry.base})"))

        setProgress(0.05f, t("解析 $pkg 最新版…", "Resolving the latest $pkg…"))
        val version = runCatching { repos.npmPackageVersion(registry.base, pkg) }.getOrNull()
        if (version != null) {
            log(t("$pkg 最新版：$version", "Latest $pkg: $version"))
        } else {
            log(t("拿不到版本号，交给 npm 自己解析 latest", "Could not resolve the version; letting npm resolve latest"))
        }

        setProgress(0.1f, t("下载并安装 $pkg（依赖较多，请耐心等待）…", "Downloading and installing $pkg (many dependencies; this takes a while)…"))
        // 先清掉旧版本：换版本时残留的 bin 软链会让 `dsh --version` 指向不存在的路径
        shell.run("npm rm -g $pkg >/dev/null 2>&1 || true", config, timeoutMs = 180_000, isCanceled = { cancelRequested })

        val spec = if (version != null) "$pkg@$version" else pkg
        val install = shell.run(
            "npm install -g $spec --registry ${registry.base} --no-audit --no-fund",
            config,
            timeoutMs = 20 * 60_000,
            isCanceled = { cancelRequested },
        ) { line ->
            // npm 的输出很吵，只把有信息量的行转进安装日志
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("npm http")) log("npm: $trimmed")
        }
        if (!install.success) {
            throw IllegalStateException(
                t("$pkg 安装失败：${install.text.takeLast(600)}", "Installing $pkg failed: ${install.text.takeLast(600)}"),
            )
        }

        // npm 自己会在 prefix/bin 里建好启动命令（prefix 就是 /usr/local），
        // 这里只做核对：软链缺失说明 npm 的 prefix 被改过，明确报出来而不是留个空壳。
        recipe.binLinkName?.let { name ->
            val link = File(paths.rootfs, "usr/local/bin/$name")
            if (!link.exists()) {
                throw IllegalStateException(
                    t("npm 没有在 /usr/local/bin 里创建 $name（npm prefix 可能被改过）。请在终端里执行 `npm config get prefix` 确认它是 /usr/local。",
                        "npm did not create $name in /usr/local/bin (its prefix may have been changed). Run `npm config get prefix` in the terminal and make sure it is /usr/local."),
                )
            }
            log(t("启动命令：/usr/local/bin/$name", "Launcher: /usr/local/bin/$name"))
        }

        setProgress(0.92f, t("自检（首次运行会慢一些）…", "Verifying (the first run is slower)…"))
        val binary = recipe.binLinkName ?: pkg.substringAfter('/')
        val check = shell.run("$binary --version", config, timeoutMs = 240_000, isCanceled = { cancelRequested }) { line ->
            log("$binary: $line")
        }
        if (!check.success) {
            throw IllegalStateException(
                t("$binary 无法运行：${check.text.takeLast(500)}", "$binary cannot run: ${check.text.takeLast(500)}"),
            )
        }
        val detected = check.lines.firstOrNull { it.trim().isNotEmpty() }?.trim() ?: (version ?: "installed")
        saveVersion("core", detected)
        return "${recipe.label} $detected"
    }

    private suspend fun stepConfig(config: AppSettings): String {
        writeGuestFile("/root/.pocket/setup-env.sh", assetText("scripts/setup-env.sh"), 0b111_101_101)
        val env = buildMap {
            put("POCKET_NPM_REGISTRY", Mirrors.find(Mirrors.npm, config.npmMirror).base)
        }
        val result = shell.run(
            "/root/.pocket/setup-env.sh",
            config,
            extraEnv = env,
            timeoutMs = 120_000,
            isCanceled = { cancelRequested },
        )
        if (!result.success) throw IllegalStateException(t("容器配置失败：${result.text.takeLast(300)}", "Container configuration failed: ${result.text.takeLast(300)}"))

        val recipe = CoreRegistry.default()
        // 配置目录：dsh 把会话/凭证/插件都放在 DSH_HOME 下，安装阶段只保证目录就绪；
        // 模型与密钥由 DSH 网页版自己管理，App 不写也不注入。
        recipe.configPath?.let { configPath ->
            File(paths.rootfs, configPath.trimStart('/')).parentFile?.mkdirs()
            log(t("${recipe.label} 的配置路径：$configPath", "Configuration path for ${recipe.label}: $configPath"))
        }
        val home = recipe.skillsDir?.substringBeforeLast('/') ?: BasePaths.Guest.DSH_HOME
        File(paths.rootfs, home.trimStart('/')).mkdirs()
        log(t("${recipe.label} 的配置目录：$home", "Configuration directory for ${recipe.label}: $home"))

        // 设备桥技能文件：按配方给不同核心写到各自的 skills 目录
        recipe.skillsDir?.let { skillsDir ->
            val skill = runCatching { assetText("device-shell/SKILL.md") }.getOrNull()
            if (skill != null) {
                writeGuestFile("$skillsDir/device-shell/SKILL.md", skill, 0b110_000_000)
                log(t("已写入设备桥技能（$skillsDir）", "Wrote the device-bridge skill ($skillsDir)"))
            }
        }

        saveVersion("config", "ready")
        return t("配置已写入", "Configuration written")
    }

    // ------------------------------------------------------------------ 工具方法

    private suspend fun detectUbuntuCodename(): String? = withContext(Dispatchers.IO) {
        val osRelease = File(paths.rootfs, "etc/os-release")
        if (!osRelease.isFile) return@withContext null
        val value = osRelease.readLines().firstOrNull { it.startsWith("VERSION_CODENAME=") }
            ?.substringAfter('=')?.trim('"')
        // 这个值会被拼进 apt 源脚本：必须是纯小写字母，否则可能被投毒的 rootfs 注入命令
        value?.takeIf { it.matches(Regex("^[a-z]{3,20}$")) }
    }

    private fun writeGuestFile(guestPath: String, content: String, mode: Int) {
        val file = File(paths.rootfs, guestPath.trimStart('/'))
        file.parentFile?.mkdirs()
        // 路径上任何一级是软链都可能把内容写到 rootfs 外（先删链接再写）
        FileOps.ensureNoSymlinkPath(paths.rootfs, file)
        file.parentFile?.mkdirs()
        file.writeText(content)
        runCatching { Os.chmod(file.absolutePath, mode) }
    }

    private fun assetText(name: String): String =
        context.assets.open(name).bufferedReader().use { it.readText() }

    private fun log(line: String) {
        val stamped = "[${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}] $line"
        _logs.tryEmit(stamped)
        synchronized(recent) {
            recent.addLast(stamped)
            while (recent.size > MAX_LOG_LINES) recent.removeFirst()
            _recentLogs.value = recent.toList()
        }
        runCatching {
            rotateInstallLogIfNeeded()
            paths.installLog.appendText(stamped + "\n")
        }
    }

    /** install.log 超过 2 MB 就轮转一次，避免长期使用无限增长。 */
    private fun rotateInstallLogIfNeeded() {
        val log = paths.installLog
        if (!log.isFile || log.length() < MAX_LOG_BYTES) return
        val backup = File(log.parentFile, log.name + ".1")
        backup.delete()
        if (log.renameTo(backup)) return
        // 有些文件系统上 rename 会失败：退化成复制 + 截断（与 server.log 的轮转逻辑一致）
        runCatching {
            backup.delete()
            log.copyTo(backup, overwrite = true)
            RandomAccessFile(log, "rw").use { it.setLength(0) }
        }
    }

    private fun markRunning(step: InstallStep) {
        _state.update { snapshot ->
            snapshot.copy(
                running = step,
                message = step.titleText,
                steps = snapshot.steps.map {
                    if (it.step == step) it.copy(state = StepState.RUNNING, progress = 0f, error = null) else it
                },
            )
        }
        log(t("▶ ${step.title}：${step.subtitle}", "▶ ${step.titleEn}: ${step.subtitleEn}"))
    }

    private fun updateStep(
        step: InstallStep,
        state: StepState,
        detail: String = "",
        progress: Float = -1f,
        error: String? = null,
    ) {
        _state.update { snapshot ->
            snapshot.copy(
                steps = snapshot.steps.map {
                    if (it.step == step) it.copy(state = state, detail = detail, progress = progress, error = error) else it
                },
            )
        }
    }

    private fun setProgress(value: Float, message: String) {
        _state.update { snapshot ->
            val running = snapshot.running ?: return@update snapshot.copy(message = message)
            snapshot.copy(
                message = message,
                steps = snapshot.steps.map {
                    if (it.step == running) it.copy(progress = value) else it
                },
            )
        }
    }

    private fun isInstalled(steps: List<StepSnapshot>, config: AppSettings): Boolean =
        InstallState.isInstalled(steps, config.installNode || CoreRegistry.default().requiresNode)

    /** 从磁盘探测真实安装情况（升级/手动改动后也能自愈）。注意 guest 路径要带 root/ 前缀。 */
    private fun detectOnDisk(): Map<InstallStep, Boolean> = linkedMapOf(
        InstallStep.BOOT to paths.bootRuntimeStaged(),
        InstallStep.ROOTFS to paths.rootfsLooksInstalled(),
        InstallStep.TOOLS to File(paths.rootfs, "usr/bin/git").isFile,
        InstallStep.NODE to File(paths.rootfs, "usr/local/bin/node").isFile,
        InstallStep.CORE to File(paths.rootfs, CoreRegistry.default().binaryPath.trimStart('/')).isFile,
        InstallStep.CONFIG to configWritten(),
    )

    /** 配置步骤的产物：有配置文件的看文件，没有的看容器环境脚本。 */
    private fun configWritten(): Boolean {
        val recipe = CoreRegistry.default()
        val configPath = recipe.configPath
        return if (configPath != null) {
            File(paths.rootfs, configPath.trimStart('/')).isFile
        } else {
            File(paths.rootfs, BasePaths.Guest.PROFILE.trimStart('/')).isFile
        }
    }

    // ------------------------------------------------------------------ 持久化

    private fun readStateJson(): JSONObject = try {
        if (paths.stateFile.isFile) JSONObject(paths.stateFile.readText()) else JSONObject()
    } catch (_: Exception) {
        JSONObject()
    }

    private fun readState(): Map<String, StepSnapshot> {
        val json = readStateJson()
        val steps = json.optJSONObject("steps") ?: return emptyMap()
        val result = LinkedHashMap<String, StepSnapshot>()
        for (step in InstallStep.entries) {
            val item = steps.optJSONObject(step.id) ?: continue
            val state = runCatching { StepState.valueOf(item.optString("state", "PENDING")) }
                .getOrDefault(StepState.PENDING)
            result[step.id] = StepSnapshot(
                step = step,
                state = state,
                detail = item.optString("detail"),
                progress = if (state == StepState.DONE) 1f else -1f,
                error = item.optString("error").takeIf { it.isNotBlank() },
            )
        }
        return result
    }

    private fun persistState() {
        val json = JSONObject()
        val steps = JSONObject()
        for (item in _state.value.steps) {
            steps.put(
                item.step.id,
                JSONObject().apply {
                    put("state", item.state.name)
                    put("detail", item.detail)
                    item.error?.let { put("error", it) }
                },
            )
        }
        json.put("steps", steps)
        json.put("versions", JSONObject(_versions.value as Map<*, *>))
        json.put("updatedAt", System.currentTimeMillis())
        runCatching { paths.stateFile.writeText(json.toString(2)) }
    }

    private fun saveVersion(key: String, value: String) {
        _versions.value = _versions.value + (key to value)
        persistState()
    }

    /**
     * 把 Android 系统里的 CA 证书拼成一份 PEM 包写进 rootfs。
     *
     * Ubuntu base 镜像里没有 ca-certificates，apt 走 https 源会直接失败；
     * 这里直接借系统的证书库（/system/etc/security/cacerts 每张证书一个 PEM 文件），
     * 装好 ca-certificates 之后由 update-ca-certificates 覆盖成正式版本。
     */
    private fun installSystemCaBundle() {
        val sources = listOf(
            File("/system/etc/security/cacerts"),
            File("/apex/com.android.conscrypt/cacerts"),
        ).filter { it.isDirectory }
        if (sources.isEmpty()) return

        val target = File(paths.rootfs, CaBundle.GUEST_PATH)
        if (!CaBundle.needsInjection(target.isFile, if (target.isFile) target.length() else 0)) return
        target.parentFile?.mkdirs()

        var count = 0
        var failure: String? = null
        try {
            java.io.FileOutputStream(target).use { output ->
                val seen = HashSet<String>()
                for (directory in sources) {
                    val files = directory.listFiles()?.sortedBy { it.name } ?: continue
                    for (file in files) {
                        if (!file.isFile || !seen.add(file.name)) continue
                        // 按字节拼接：证书是 PEM 文本，但不该假设编码/换行
                        file.inputStream().use { input -> input.copyTo(output) }
                        output.write('\n'.code)
                        count++
                    }
                }
            }
        } catch (error: Exception) {
            failure = error.message
            // 半截的 bundle 比没有更危险：大小可能已过阈值，后续会以为「证书已注入」
            target.delete()
        }
        when {
            failure != null -> log(t("注入系统 CA 失败（$failure）：https 的 apt 源会不可用，可重跑本步骤", "System CA injection failed ($failure): HTTPS apt mirrors will not work; rerun this step"))
            count == 0 -> {
                target.delete()
                log(t("系统 CA 目录里没有可用的证书：https 的 apt 源会不可用，可重跑本步骤", "No usable certificates in the system CA folder: HTTPS apt mirrors will not work; rerun this step"))
            }
            else -> log(t("已注入系统 CA 证书 $count 张（${target.length() / 1024} KB）", "Injected $count system CA certificates (${target.length() / 1024} KB)"))
        }
    }

    private companion object {
        const val MAX_LOG_LINES = 600
        const val MAX_LOG_BYTES = 2L shl 20 // 2 MiB

        /** 安装/重装任一环境步骤所需的最小空闲空间（下载包 + 新 rootfs + 旧 rootfs + 工具链的峰值）。 */
        const val MIN_FREE_BYTES = 2L * 1024 * 1024 * 1024
    }
}
