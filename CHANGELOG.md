# 变更记录

dsh-pocket 从 [universal-agent-base](https://github.com/Zen-1212/universal-agent-base) 派生：
容器层、安装流水线、下载器、设备桥原样复用，默认核心换成 dsh。

## 0.1.0

首个版本：把基座代码搬进来，并接上 dsh 核心。

### 新增
- **DSH 核心配方**（`CoreRegistry.DSH`）：npm 全局包安装、launch-token 认证、端口级健康检查
- **`CoreRecipe` 扩展**，让配方能描述核心的真实差异：
  - `InstallType.NPM_GLOBAL` + `npmPackage`：npm 全局包形态（dsh 只有 npm 包，没有单文件二进制）
  - `HealthMode`：`JSON_FIELD` / `PORT_OPEN` / `NONE` 三种健康检查策略
  - `AuthMode`：`NONE` / `BASIC` / `LAUNCH_TOKEN` 三种认证方式
  - `launchUrlPattern`：从启动日志抓带 token 的访问地址
  - `requiresNode`：npm 形态的核心强制安装 Node
  - `skillsDir`：设备桥技能文件按核心写到各自目录
- **npm 全局安装步骤**（`stepNpmGlobal`）：走镜像、装完跑 `--version` 自检、失败带可读原因
- **launch-token 接入**：`ServerController.pump()` 从日志抓 URL → `ServerStatus.launchUrl` →
  `WebScreen` 与「用浏览器打开」都用 `status.webUrl`
- **`CoreRecipeTest`**：11 个用例钉住配方约束（npm 形态必须有包名与 Node 依赖、
  launch-token 必须有能解析出 URL 的正则、JSON 健康检查必须有路径与字段…）

### 变更
- 安装步骤统一为 `CORE`（id 为 `core`），安装页文案为「智能体核心」
- `updateCore()`；`CLEANUP_COMMAND`（val）→ `cleanupCommand()`（fun），
  避免在类加载时就把默认核心定死
- `AgentConfig.environment()` 接受 `recipe` 参数，环境变量按配方注入
- 包名 `com.universalbase.agent` → `com.dshpocket.agent`；应用名「通用智能体基座」→「DSH Pocket」
- 默认工作区改为 `/sdcard/DSH`
- npm 镜像测速改用**当前核心自己的包**
- 空间提示从 1.5 GB / 2 GB 调整为 2.5 GB / 3 GB（dsh 依赖树约 1.3 GB）

### 安全
- **Release 不再接受 debug 签名**：缺少正式 keystore 时构建直接失败，而不是悄悄用 debug 签名。
  debug keystore 的口令与别名是公开常识，任何人都能签一个同包名 APK；它也随构建机而变，
  导致别人的构建产物无法覆盖安装
- **CI 补齐 keystore 解码**：从 `POCKET_KEYSTORE_BASE64` 解码到 `$RUNNER_TEMP`（`umask 077`），
  不再假设 keystore 已在磁盘上；缺 secrets 时明确报错并指出本地调试该用 `assembleDebug`
- **CI 校验签名证书**：APK 出现 `CN=Android Debug` 直接判失败，别名对不上则告警
- README 补上签名章节：本地导出环境变量、生成 keystore、四个 secrets 的含义与红线

### 修复
- `InstallStateTest` 里 records 的 key 与枚举 id `"core"` 不一致
  （`merge` 按 `step.id` 查表，取不到记录）——已改正
- 文档与实现不一致：上游 README 宣称 CI 有 `smoke` 任务且是发布闸门，
  实际 workflow 只有 `build`。本仓库以实际 workflow 为准，README 不再宣称未经执行的验证

### 已知限制
- dsh 依赖树很大（约 1.3 GB、600+ 包），首次安装在手机上的耗时与空间占用较高
- `PYTHON_UV` / `SCRIPT` 两种安装形态仍只有枚举、没有实现
- 手机端真机验证清单见 README（容器启动、Shizuku 桥、apt 装包、首次启动 dsh）
