package com.dshpocket.agent.core

/**
 * 可插拔核心的"安装/启动配方"。
 *
 * 基座只认识这张表：要接一个新核心，只需在 [CoreRegistry] 里注册一份 recipe，
 * 不改基座的运行室、下载器、容器层代码。
 *
 * 安装方式统一走**全局包管理器**（当前实现为 npm 全局安装），
 * 不再保留「下载 tarball 再解出单文件二进制」那条路径：那种方式要自己处理
 * 平台包、解包白名单、软链和摘要校验，和包管理器做的事重复，且每接一个核心都要重写一遍。
 */
data class CoreRecipe(
    val id: String,
    val label: String,

    /** 安装形态（见 [InstallType]）。 */
    val installType: InstallType,
    /** npm 包名（[InstallType.NPM_GLOBAL] 必填）。 */
    val npmPackage: String? = null,
    /** 包管理器落地后，用于「装好了没」探测与启动的入口文件（容器内绝对路径）。 */
    val binaryPath: String,
    /** 包管理器在 PATH 里创建的启动命令名（null = 不检查）。 */
    val binLinkName: String? = null,

    /** 容器内启动命令（{port} 占位）。 */
    val launchCommand: String,
    /**
     * 健康检查策略（见 [HealthMode]）。
     *
     * 不是所有核心都有 `/global/health` 这种返回 JSON 的端点：dsh 的根路径在未带
     * launch-token 时直接 401，只能靠「端口起来且进程还活着」判定。
     */
    val healthMode: HealthMode = HealthMode.PORT_OPEN,
    /** JSON 健康检查路径（[HealthMode.JSON_FIELD] 时必填）。 */
    val healthPath: String? = null,
    /** 健康检查响应里代表「就绪」的字段名（[HealthMode.JSON_FIELD] 时必填）。 */
    val healthField: String? = "healthy",
    /** 认证方式（见 [AuthMode]）。 */
    val authMode: AuthMode = AuthMode.NONE,
    /** HTTP Basic 用户名（[AuthMode.BASIC] 时用）。 */
    val basicUser: String? = null,
    /**
     * 从启动日志里提取可访问 URL 的正则（[AuthMode.LAUNCH_TOKEN] 时用）。
     *
     * dsh 启动后会打印 `dsh web: http://127.0.0.1:PORT/?token=XXXX`，
     * 这个 token 每次启动都重新生成，只能从日志里抓。
     * 第 1 个捕获组必须是完整 URL。
     */
    val launchUrlPattern: String? = null,
    /** 进程 pid 文件名（用于精确清理）。 */
    val pidFile: String = "agent.pid",
    /** 进程 cmdline 特征（用于清理时核对，防止误杀）。 */
    val processPattern: String,
    /** 核心专属配置文件在容器内的路径（null = 不写）。 */
    val configPath: String? = null,
    /** 核心需要的额外环境变量（由 ConfigProvider 生成）。 */
    val requiredEnv: List<String> = emptyList(),
    /** 设备桥技能文件的落地目录（null = 不写）。 */
    val skillsDir: String? = null,
    /** 是否强依赖 Node.js（npm 安装形态的核心必须为 true，安装页会把 Node 变成必装）。 */
    val requiresNode: Boolean = false,
    /**
     * 核心要求的最低 Node 版本（null = 不限制）。
     *
     * 来自包自己的 `engines.node`：dsh 要求 >= 24.9.0，装个更老的 LTS 会让
     * `dsh --version` 直接报错。安装前按这个下限校验，别等启动才发现。
     */
    val minNodeVersion: String? = null,
) {
    /** 是否走 npm 全局安装。 */
    val isNpmInstall: Boolean get() = installType == InstallType.NPM_GLOBAL
}

/**
 * 健康检查策略。
 */
enum class HealthMode {
    /** 读 [CoreRecipe.healthPath] 的 JSON，[CoreRecipe.healthField] 为 true 才算就绪。 */
    JSON_FIELD,

    /** 端口能连上（且进程还活着）就算就绪；没有健康端点的核心用这个。 */
    PORT_OPEN,

    /** 不做健康检查（纯 CLI 核心，永远由进程存活判定）。 */
    NONE,
}

/**
 * 本机服务的认证方式。
 */
enum class AuthMode {
    /** 不加认证。 */
    NONE,

    /** HTTP Basic（用户名来自 [CoreRecipe.basicUser]，口令来自设置）。 */
    BASIC,

    /**
     * launch-token：服务启动时打印一次性 URL，用它换 cookie。
     *
     * 口令没法预先写进配置，只能从启动日志里抓（见 [CoreRecipe.launchUrlPattern]）。
     */
    LAUNCH_TOKEN,
}

/**
 * 核心的安装形态。
 *
 * 当前只有 [NPM_GLOBAL] 有实现：统一交给包管理器，平台包、依赖树、bin 软链
 * 都由它负责，基座不再自己下载和解包。
 */
enum class InstallType {
    /** npm 全局包（npm install -g ...）。 */
    NPM_GLOBAL,
    /** Python + uv 源码安装（尚未实现）。 */
    PYTHON_UV,
    /** 自定义 shell 脚本（尚未实现）。 */
    SCRIPT,
}

/**
 * 已注册的核心配方清单。新增核心只改这里，不改基座代码。
 */
object CoreRegistry {
    /** 默认核心：dsh（DeepSeek Harness，npm 全局包 + launch-token）。 */
    const val DEFAULT_ID = "dsh"

    private val recipes = linkedMapOf<String, CoreRecipe>()

    /**
     * dsh：DeepSeek Harness。
     *
     * 三个要点：
     *   1. 只有 npm 包（`@deepseek-ai/dsh`），没有单文件二进制 → 必须装 Node；
     *   2. 没有 `/global/health`，未认证一律 401 → 健康检查只能看端口；
     *   3. 认证是启动时生成的 launch-token（打印在日志里），不是预设口令。
     */
    val DSH = CoreRecipe(
        id = "dsh",
        label = "DeepSeek Harness",
        installType = InstallType.NPM_GLOBAL,
        npmPackage = "@deepseek-ai/dsh",
        // npm 全局 prefix 是 /usr/local（Node 就装在这里），包内入口即真实产物
        binaryPath = "/usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js",
        binLinkName = "dsh",
        launchCommand = "dsh web --host 127.0.0.1 --port {port} --no-open",
        healthMode = HealthMode.PORT_OPEN,
        healthPath = null,
        authMode = AuthMode.LAUNCH_TOKEN,
        launchUrlPattern = """(http://127\.0\.0\.1:\d+/\?token=[A-Za-z0-9_-]+)""",
        pidFile = "dsh.pid",
        // 停止时按 cmdline 特征遍历 /proc 杀进程（proot 下 pidfile 不可靠）。
        // 取 dsh-mobile 验证过的完整特征，含 ` web` 以免误伤 dsh 的其他子命令。
        processPattern = "@deepseek-ai/dsh/lib/bin.js web",
        configPath = null,
        skillsDir = "/root/.dsh/skills",
        requiresNode = true,
        // 取自 @deepseek-ai/dsh 的 engines.node
        minNodeVersion = "24.9.0",
    )

    init {
        register(DSH)
        // 后续新增核心在这里 register：
        // register(HERMES)
        // register(OPENCLAW)
    }

    fun register(recipe: CoreRecipe) { recipes[recipe.id] = recipe }

    fun get(id: String): CoreRecipe? = recipes[id]
    fun default(): CoreRecipe = recipes[DEFAULT_ID]!!
    fun all(): List<CoreRecipe> = recipes.values.toList()
    fun has(id: String): Boolean = recipes.containsKey(id)
}
