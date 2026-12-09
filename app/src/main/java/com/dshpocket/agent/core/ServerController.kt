package com.dshpocket.agent.core

import com.dshpocket.agent.i18n.t

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

enum class ServerPhase { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

data class ServerStatus(
    val phase: ServerPhase = ServerPhase.STOPPED,
    val port: Int = 4096,
    val version: String = "",
    val startedAt: Long = 0L,
    val error: String? = null,
    val hint: String = "",
    /**
     * 带认证的访问地址（只有 [AuthMode.LAUNCH_TOKEN] 的核心才有）。
     *
     * dsh 每次启动都会打印一个带 `?token=` 的 URL，用它换 cookie 才能进 Web UI。
     * 为空时调用方应该退回 [port] 拼出来的普通地址。
     */
    val launchUrl: String = "",
) {
    val running: Boolean get() = phase == ServerPhase.RUNNING

    /** WebView / 浏览器该打开的地址：优先用带 token 的。 */
    val webUrl: String get() = launchUrl.ifBlank { "http://127.0.0.1:$port/" }
}

/**
 * 智能体核心服务（容器内）的生命周期管理。
 *
 * 启动命令与健康检查方式都来自 [CoreRecipe]：同一个端口既提供 HTTP API（原生对话页在用），
 * 也提供 Web UI（网页标签页在用）。
 */
class ServerController(
    context: Context,
    private val paths: BasePaths,
    private val proot: Proot,
    private val shell: GuestShell,
    private val downloads: Downloader,
    private val net: NetworkBridge,
) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(ServerStatus())
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    private val _logs = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 512)
    val logs: SharedFlow<String> = _logs.asSharedFlow()

    private val recent = ArrayDeque<String>()
    private val _recentLogs = MutableStateFlow<List<String>>(emptyList())
    val recentLogs: StateFlow<List<String>> = _recentLogs.asStateFlow()

    private val healthClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    /** 最近一次启动用的口令（健康检查与状态轮询复用）。 */
    @Volatile
    private var _lastPassword: String = ""

    /** 生命周期纪元：start/stop 都会 +1，让过期的启动协程不再写状态、不再清理新进程。 */
    @Volatile
    private var generation = 0L

    /** 串行化 start/stop 的检查-置位（并发 START 不会拉起两个 proot）。 */
    private val lifecycle = Mutex()

    @Volatile
    private var process: Process? = null
    @Volatile
    private var readerJob: Job? = null
    @Volatile
    private var startJob: Job? = null

    fun baseUrl(port: Int = _status.value.port): String = "http://127.0.0.1:$port"

    fun isAlive(): Boolean = process?.isAlive == true

    // ------------------------------------------------------------------ 启动

    suspend fun start(settings: AppSettings): Boolean {
        val recipe = CoreRegistry.default()
        // 只有 Basic 认证的核心才需要预设口令；launch-token 核心的 token 由服务自己在启动时生成。
        if (recipe.authMode == AuthMode.BASIC && settings.serverPassword.isBlank()) {
            _status.value = _status.value.copy(
                phase = ServerPhase.ERROR,
                error = t("服务口令还没生成", "Server password has not been generated"),
                hint = t("重开一次 App（或点一次启动）会自动生成", "Reopen the app (or tap Start) to generate it automatically"),
            )
            return false
        }
        _lastPassword = settings.serverPassword
        if (!paths.rootfsLooksInstalled() ||
            !File(paths.rootfs, recipe.binaryPath.trimStart('/')).isFile
        ) {
            _status.value = _status.value.copy(
                phase = ServerPhase.ERROR,
                error = t("容器环境还没装好", "The container environment is not ready"),
                hint = t("先到「安装」页完成一键安装", "Finish setup on the Install tab first"),
            )
            return false
        }

        val job = lifecycle.withLock {
            if (isAlive()) return true
            if (startJob?.isActive == true) return false
            generation += 1
            val myGeneration = generation
            scope.launch { runStart(myGeneration, settings) }.also { startJob = it }
        }
        job.join()
        return _status.value.phase == ServerPhase.RUNNING
    }

    /**
     * 启动前补齐核心的运行时前提。
     *
     * dsh 首次打开网页时要建「默认工作区」，Linux 下靠 `xdg-user-dir DOCUMENTS` 找文档目录；
     * proot 容器里这个命令可能不存在，一旦取不到，前端会黑屏、只剩一句「无法创建默认工作区」。
     * 而 dsh 对插件激活失败只打一行 warning、服务照常起来，所以这类问题**必须在这里提前修好**，
     * 不能等用户对着黑屏猜。
     *
     * 两步都幂等，已就绪时几乎零开销：
     *   1) 补齐 ~/Documents 与 XDG 配置（系统级，别的程序也受益）；
     *   2) 给 workspace-controller 写 documentsDirectory（核心级，绕开 xdg 依赖）。
     */
    private suspend fun ensureCorePrerequisites(settings: AppSettings, recipe: CoreRecipe) {
        if (recipe.id != "dsh") return
        val command = buildString {
            append("mkdir -p /root/Documents /root/.config; ")
            // XDG 配置缺失时才写，避免覆盖用户在终端里的改动
            append("if [ ! -f /root/.config/user-dirs.dirs ]; then ")
            // 注意 $HOME 要写成 \$HOME：Kotlin 字符串里 `$` 是插值前缀，直接写会被当成变量引用
            append("printf '%s\\n' '# dsh-pocket' 'XDG_DOCUMENTS_DIR=\"\$HOME/Documents\"' > /root/.config/user-dirs.dirs; ")
            append("fi; ")
            // 装了 xdg-user-dirs 就顺手跑一次，让它把目录补全
            append("command -v xdg-user-dirs-update >/dev/null 2>&1 && xdg-user-dirs-update >/dev/null 2>&1 || true; ")
            // profile patch：按 id 覆盖 workspace-controller，显式指定 documentsDirectory
            append("mkdir -p /root/.dsh/profiles/web; ")
            append("if [ -f /root/.dsh/profiles/web/cordis.patch.yml ]; then ")
            append("grep -q workspace-controller /root/.dsh/profiles/web/cordis.patch.yml || ")
            append("printf '%s\\n' '- id: workspace-controller' '  name: \"@deepseek-ai/dsh-api-workspace-controller\"' '  config:' '    documentsDirectory: \"/root\"' ")
            append(">> /root/.dsh/profiles/web/cordis.patch.yml; ")
            append("else ")
            append("printf '%s\\n' '- id: workspace-controller' '  name: \"@deepseek-ai/dsh-api-workspace-controller\"' '  config:' '    documentsDirectory: \"/root\"' ")
            append("> /root/.dsh/profiles/web/cordis.patch.yml; ")
            append("fi; ")
            // 欢迎 banner：每次启动都覆盖成紧凑版，避免旧的长框线在窄屏换行；
            // 用纯半角内容，整块不超过终端一行宽度。
            append("printf '%s\\n' '' '  ┌──────────────────────────────────┐' '  │ DSH Pocket - Ubuntu container    │' '  │ ~/workspace  dexec  git/node/npm │' '  └──────────────────────────────────┘' '' > /root/.pocket-banner; ")
            append("true")
        }
        runCatching {
            shell.run(command, settings, timeoutMs = 20_000)
        }.onFailure {
            // 修不上不阻断启动：核心可能已经能正常工作，用户仍可通过「选择工作区」手动指定
            appendLog(t("提示：核心前置配置补齐失败（${it.message}），如网页空白请手动选择工作区", "Note: could not prepare core prerequisites (${it.message}); pick a workspace manually if the web UI is blank"))
        }
    }

    /**
     * 启动主流程。
     *
     * [myGeneration] 是这一轮启动的纪元：stop()/restart() 会推进它，
     * 过期的启动协程绝不能再写状态、也不能清理「新一轮」的进程。
     */
    private suspend fun runStart(myGeneration: Long, settings: AppSettings) {
        try {
            _status.value = ServerStatus(ServerPhase.STARTING, port = settings.port, hint = t("准备容器…", "Preparing container…"))
            appendLog(t("▶ 启动 ${CoreRegistry.default().label} 服务（端口 ${settings.port}）", "▶ Starting the ${CoreRegistry.default().label} server (port ${settings.port})"))

            proot.stageBootRuntime()
            net.writeResolvConf()

            // 清掉上次残留的进程：在 App 侧按宿主真实 PID 杀（proot 内 kill 有 PID 重映射问题）
            withContext(Dispatchers.IO) { cleanupStaleProcesses() }

            // 关键：等端口真正释放再拉起新进程。
            // 停止服务后旧 dsh（webserver 插件）可能要几秒才退出、释放 127.0.0.1:port；
            // 若不等就直接 exec dsh web，新进程会撞上 EADDRINUSE 并以「required plugins
            // did not activate」失败。同时 portOpen 探测到的也会是旧进程，造成假就绪。
            var waitedPort = 0
            while (portOpen(settings.port) && waitedPort < 100) {
                delay(200)
                waitedPort++
            }
            if (portOpen(settings.port)) {
                // 端口仍被占用：再彻底清理一次后再等一轮，仍占用则明确报错，不带着脏端口启动。
                withContext(Dispatchers.IO) { cleanupStaleProcesses() }
                var waitedAgain = 0
                while (portOpen(settings.port) && waitedAgain < 50) {
                    delay(200)
                    waitedAgain++
                }
            }
            if (portOpen(settings.port)) {
                _status.value = ServerStatus(
                    phase = ServerPhase.ERROR,
                    port = settings.port,
                    error = t("端口 ${settings.port} 仍被占用", "Port ${settings.port} is still in use"),
                    hint = t("旧服务还没退出，请稍等几秒再启动", "The previous server is still shutting down; wait a few seconds and retry"),
                )
                return
            }

            _status.value = _status.value.copy(hint = t("拉起源码运行时…", "Starting the runtime…"))
            val recipe = CoreRegistry.default()
            // 先把核心的运行时前提补齐（dsh 的默认工作区依赖它），否则网页端会黑屏
            ensureCorePrerequisites(settings, recipe)
            val env = AgentConfig.environment(settings, recipe)
            val launch = recipe.launchCommand.replace("{port}", settings.port.toString())
            // 记录 guest 侧的 pid：停止/清理时按 pid 精确杀；pattern 来自配方，避免宽泛 pkill 误杀 App。
            // 启动目录固定为容器 home（/root），不切到工作区：核心自己去读配置里的工作区，
            // 服务进程的 cwd 不该由 App 替它决定。
            val command =
                "cd /root 2>/dev/null || true; " +
                    "printf '%s' \$\$ > /tmp/${recipe.pidFile}; " +
                    "exec $launch"
            val started = withContext(Dispatchers.IO) {
                // 进程引用在阻塞块内部就登记：如果恰好在这个窗口被 stop() 取消，
                // stop() 在 join 之后仍能从 process 拿到它并杀掉，不会留下孤儿进程。
                proot.start(
                    command = command,
                    config = settings,
                    extraEnv = env,
                    cwd = BasePaths.Guest.ROOT,
                ).also { process = it }
            }
            readerJob = scope.launch { pump(myGeneration, started) }

            _status.value = _status.value.copy(hint = t("等待服务就绪…", "Waiting for the server…"))
            val healthy = awaitHealthy(settings.port, settings.serverPassword, recipe, timeoutMs = 240_000)
            // pump() 在读到启动日志时会把带 token 的 URL 写进状态；这里读回来给最终状态用。
            val launchUrl = _status.value.launchUrl

            // 等待期间被 stop()/restart() 取代：什么都不做（进程与状态由那一侧负责）
            if (generation != myGeneration) return

            if (!healthy) {
                // 起不来就别让它占着端口：先杀掉再报错
                withContext(Dispatchers.IO) {
                    runCatching { started.destroy() }
                    delay(1_200)
                    runCatching { started.destroyForcibly() }
                }
                // 按宿主真实 PID 收窄清理（只匹配 dsh web 特征，不误伤 App 自己）。
                withContext(Dispatchers.IO) { cleanupStaleProcesses() }
                if (process === started) process = null
                if (generation == myGeneration) {
                    _status.value = _status.value.copy(
                        phase = ServerPhase.ERROR,
                        error = t("服务启动超时（已清理进程）", "Server start timed out (process cleaned up)"),
                        hint = t("看一下运行日志：常见原因是内存不足或端口被占用", "Check the runtime log: common causes are low memory or a busy port"),
                    )
                }
                return
            }

            val health = health(settings.port, settings.serverPassword, recipe) ?: JSONObject()
            if (generation == myGeneration) {
                // 版本从磁盘上的 npm 包读，不依赖 health 的 version 字段
                // （dsh 核心 healthMode=PORT_OPEN，没有 JSON 端点）。
                val coreVersion = CoreVersion.fromDisk(paths.rootfs)
                _status.value = ServerStatus(
                    phase = ServerPhase.RUNNING,
                    port = settings.port,
                    version = coreVersion,
                    startedAt = System.currentTimeMillis(),
                    hint = "",
                    launchUrl = launchUrl,
                )
                appendLog(t("✔ 服务已就绪：${baseUrl(settings.port)}（v${_status.value.version}）", "✔ Server ready: ${baseUrl(settings.port)} (v${_status.value.version})"))
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (generation == myGeneration) {
                appendLog(t("✘ 启动失败：${error.message}", "✘ Failed to start: ${error.message}"))
                _status.value = _status.value.copy(
                    phase = ServerPhase.ERROR,
                    error = error.message ?: t("启动失败", "Failed to start"),
                )
            }
        }
    }

    // ------------------------------------------------------------------ 停止

    suspend fun stop(settings: AppSettings) {
        _status.value = _status.value.copy(phase = ServerPhase.STOPPING, hint = t("正在停止…", "Stopping…"))
        appendLog(t("■ 正在停止服务…", "■ Stopping the server…"))

        // 1) 让进行中的启动作废并退出：否则它会在健康检查失败分支里
        //    把状态从「已停止」改回 ERROR，还会去清理进程。
        val pending = lifecycle.withLock {
            generation += 1
            startJob
        }
        pending?.cancel()
        pending?.join()
        startJob = null

        // 2) 收尾：读进程引用并杀（新启动不会被这次清理影响——纪元已经推进）
        readerJob?.cancel()
        readerJob = null
        val current = process
        process = null
        if (current != null) {
            withContext(Dispatchers.IO) {
                current.destroy()
                var waited = 0
                while (current.isAlive && waited < 60) {
                    delay(100)
                    waited++
                }
                if (current.isAlive) current.destroyForcibly()
            }
        }
        // 在 App 侧（宿主命名空间）按真实 PID 清理残留的 dsh web 进程。
        // proot 内扫 /proc 再 kill 会因 PID 重映射把信号打到错误进程（实测打到 pid 1），
        // 导致端口不释放、停止后无法再启动。这里直接读宿主 /proc + Os.kill，无映射。
        val killed = withContext(Dispatchers.IO) { cleanupStaleProcesses() }
        appendLog("    [cleanup] killed host pids = $killed")
        appendLog("    [cleanup] port ${settings.port} open after = ${portOpen(settings.port)}")
        _status.value = ServerStatus(phase = ServerPhase.STOPPED, port = settings.port)
        appendLog(t("■ 服务已停止", "■ Server stopped"))
    }

    suspend fun restart(settings: AppSettings) {
        stop(settings)
        start(settings)
    }

    private suspend fun awaitHealthy(
        port: Int,
        password: String,
        recipe: CoreRecipe,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var attempts = 0
        while (System.currentTimeMillis() < deadline) {
            attempts++
            if (!isAlive()) return false
            if (attempts % 8 == 0) {
                val seconds = ((System.currentTimeMillis() - (deadline - timeoutMs)) / 1000)
                appendLog(t("… 仍在等待服务就绪（${seconds}s）", "… still waiting for the server (${seconds}s)"))
            }
            if (probe(port, password, recipe)) return true
            delay(700)
        }
        return false
    }

    /**
     * 按配方的策略判断服务是否就绪。
     *
     * [HealthMode.PORT_OPEN] 只要求端口接受连接：像 dsh 这种未认证一律 401 的核心，
     * 能连上就说明服务在监听（401 本身也是「服务活着」的证据）。
     */
    private fun probe(port: Int, password: String, recipe: CoreRecipe): Boolean = when (recipe.healthMode) {
        HealthMode.NONE -> isAlive()
        HealthMode.PORT_OPEN -> portOpen(port)
        HealthMode.JSON_FIELD -> health(port, password, recipe)?.optBoolean(recipe.healthField ?: "healthy", false) == true
    }

    /** 端口能不能建立 TCP 连接（不管返回什么状态码）。 */
    private fun portOpen(port: Int): Boolean = try {
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 1_500)
            true
        }
    } catch (_: Exception) {
        false
    }

    /** JSON 健康检查（只有 [HealthMode.JSON_FIELD] 的核心会走到这里）。 */
    private fun health(
        port: Int = _status.value.port,
        password: String = _lastPassword,
        recipe: CoreRecipe = CoreRegistry.default(),
    ): JSONObject? = try {
        val path = recipe.healthPath ?: return null
        val builder = Request.Builder().url("http://127.0.0.1:$port$path")
        if (recipe.authMode == AuthMode.BASIC && password.isNotBlank()) {
            val user = recipe.basicUser ?: "agent"
            val token = android.util.Base64.encodeToString(
                "$user:$password".toByteArray(),
                android.util.Base64.NO_WRAP,
            )
            builder.header("Authorization", "Basic $token")
        }
        val request = builder.build()
        healthClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else JSONObject(response.body.string())
        }
    } catch (_: Exception) {
        null
    }

    /** 从启动日志里抓 launch-token URL（[AuthMode.LAUNCH_TOKEN] 的核心才有）。 */
    private fun captureLaunchUrl(line: String, recipe: CoreRecipe): String? {
        if (recipe.authMode != AuthMode.LAUNCH_TOKEN) return null
        val pattern = recipe.launchUrlPattern?.let { runCatching { Regex(it) }.getOrNull() } ?: return null
        return pattern.find(line)?.groupValues?.getOrNull(1)
    }

    /** 把容器输出搬到日志里。 */
    private suspend fun pump(myGeneration: Long, target: Process) = withContext(Dispatchers.IO) {
        val recipe = CoreRegistry.default()
        try {
            val reader = BufferedReader(InputStreamReader(target.inputStream), 64 * 1024)
            while (isActive) {
                val line = reader.readLine() ?: break
                appendLog(line)
                // launch-token 核心：启动 URL 只出现在日志里，抓到就立刻记进状态，
                // 这样 WebView 和「用浏览器打开」拿到的是能直接进 UI 的地址。
                captureLaunchUrl(line, recipe)?.let { url ->
                    if (generation == myGeneration && _status.value.launchUrl != url) {
                        _status.value = _status.value.copy(launchUrl = url)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            val exit = runCatching { target.exitValue() }.getOrDefault(-1)
            // 只对「自己这一轮」负责：restart 时旧进程退出，不能把新一轮的 STARTING 改写成 ERROR
            val isCurrent = generation == myGeneration && process === target
            if (isCurrent &&
                (_status.value.phase == ServerPhase.RUNNING || _status.value.phase == ServerPhase.STARTING)
            ) {
                appendLog(t("⚠ 服务进程结束（exit=$exit）", "⚠ Server process exited (exit=$exit)"))
                _status.value = _status.value.copy(
                    phase = ServerPhase.ERROR,
                    error = t("服务进程退出（exit=$exit）", "Server process exited (exit=$exit)"),
                    hint = t("看运行日志定位原因，然后点「启动」重试", "Check the runtime log, then tap Start to retry"),
                )
            }
        }
    }

    private fun appendLog(line: String) {
        val stamped = "[${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}] $line"
        _logs.tryEmit(stamped)
        synchronized(recent) {
            recent.addLast(stamped)
            while (recent.size > 400) recent.removeFirst()
            _recentLogs.value = recent.toList()
        }
        runCatching {
            rotateLogIfNeeded()
            paths.serverLog.appendText(stamped + "\n")
        }
    }

    /** 超过 1 MB 就把 server.log 转成 server.log.1，避免长期运行无限增长。 */
    private fun rotateLogIfNeeded() {
        val log = paths.serverLog
        if (!log.isFile || log.length() < MAX_LOG_BYTES) return
        val backup = File(log.parentFile, log.name + ".1")
        backup.delete()
        if (!log.renameTo(backup)) {
            // 某些文件系统上 renameTo 会失败：退化成复制 + 截断，别让日志无限增长
            runCatching {
                log.copyTo(backup, overwrite = true)
                java.io.RandomAccessFile(log, "rw").use { it.setLength(0) }
            }
        }
    }

    fun clearRecentLogs() {
        synchronized(recent) {
            recent.clear()
            _recentLogs.value = emptyList()
        }
    }

    private companion object {
        const val MAX_LOG_BYTES = 1L shl 20 // 1 MiB

        /**
         * 在 App 侧（宿主 Linux 命名空间）清理残留的 dsh web 进程。
         *
         * 为什么不在 proot 内扫 /proc 再 kill：proot 会做 PID 重映射，
         * /proc 里读到的是宿主 PID，而 proot 内的 kill 会把信号映射到别的进程
         * （实测打到了 proot 自己的 pid 1，目标 node 没死、端口一直占用）。
         * App 主进程本身就在宿主命名空间，直接读宿主 /proc 拿到真实 PID，
         * 再用 Os.kill 发信号，不做任何映射，精确可靠。
         *
         * @return 实际杀掉的 PID 列表（诊断用）
         */
        fun cleanupStaleProcesses(): List<Int> {
            // 真机日志证实：dsh web 的 node 进程 cmdline 用的是软链路径：
            //   node /usr/local/bin/dsh web --host 127.0.0.1 --port 3083 --no-open
            // 而 CoreRecipe.processPattern 是真实路径 @deepseek-ai/dsh/lib/bin.js web，
            // 二者永远匹配不上（这就是 killed host pids=[] 端口不释放的根因）。
            // 两个特征都匹配：软链路径（实测）+ 真实路径（兜底不同安装方式）。
            // 都带 "web" 参数边界，精确且不误伤 App 自己（其 cmdline 是 com.dshpocket.agent）。
            val patterns = listOf("/usr/local/bin/dsh web", CoreRegistry.default().processPattern)
            val pids = mutableListOf<Int>()
            val procDir = java.io.File("/proc")
            val dirs = procDir.listFiles { f -> f.name.all { it.isDigit() } } ?: emptyArray()
            dirs.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                runCatching {
                    val cmdline = java.io.File(dir, "cmdline").readBytes()
                    // /proc/PID/cmdline 里参数之间是 \0，而 pattern 里是空格
                    // （如 `.../bin.js web`）。必须先把 \0 换成空格，否则永远匹配不到。
                    val normalized = ByteArray(cmdline.size) { idx ->
                        if (cmdline[idx] == 0.toByte()) ' '.code.toByte() else cmdline[idx]
                    }
                    if (patterns.any { p -> containsBytes(normalized, p.toByteArray(Charsets.UTF_8)) }) {
                        pids.add(pid)
                    }
                }
            }
            // 先 TERM，等一会儿，还在就 KILL。
            pids.forEach { pid -> runCatching { Os.kill(pid, OsConstants.SIGTERM) } }
            if (pids.isNotEmpty()) Thread.sleep(2000)
            val killed = mutableListOf<Int>()
            pids.forEach { pid ->
                val alive = runCatching {
                    java.io.File("/proc/$pid").exists()
                }.getOrDefault(false)
                if (alive) {
                    runCatching { Os.kill(pid, OsConstants.SIGKILL) }
                }
                killed.add(pid)
            }
            return killed
        }

        /** cmdline 字节数组中是否连续包含 pattern。 */
        private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
            if (needle.isEmpty() || haystack.size < needle.size) return false
            outer@ for (i in 0..haystack.size - needle.size) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return true
            }
            return false
        }

    }
}
