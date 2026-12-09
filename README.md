# dsh-pocket

dsh 核心的口袋基座 App：复用通用 Linux 沙箱基座（Android/PRoot+Ubuntu），默认核心换成 dsh，提供工作台网页 / 文件管理 / 终端

> **简体中文** | [English](README.en.md)

把 [DeepSeek Harness](https://www.npmjs.com/package/@deepseek-ai/dsh)（`dsh`）装进一台「口袋里的 Ubuntu」——
原生 Android 应用，内置 proot 运行时，无需 root、无需 Termux、无需电脑，手机上点几下就能用。

基座来自 [universal-agent-base](https://github.com/Zen-1212/universal-agent-base)（容器层、安装流水线、
下载器、设备桥原样复用），核心换成 dsh。基座本身不认识具体核心：它只读一张
[`CoreRecipe`](app/src/main/java/com/dshpocket/agent/core/CoreRecipe.kt) 配方表，
所以「换核心」是加一份配方，不是改一遍代码。

---

## 它是什么

- **一个启动器**：内置 `proot`（Termux 官方 aarch64 构建）+ 一键安装的 Ubuntu 24.04 rootfs。
- **一个工作台入口**：用独立原生 WebView 页（`WebActivity`）打开 dsh 的 Web UI，模型与密钥都在网页里配置。
- **一个终端**：在容器里跑任意命令，看安装日志与运行日志。
- **完全离线可控**：所有下载都走**你选的镜像**，密钥只写入 App 私有目录，不上传任何地方。

---

## 核心配方：dsh 的三处关键约束

dsh 有三点和通用基座的默认假设不同，都收敛进了配方表：

| 约束 | dsh 的实际表现 | 配方里的表达 |
| --- | --- | --- |
| 安装形态 | **只有 npm 全局包**（600+ 依赖），没有单文件二进制 | `InstallType.NPM_GLOBAL` + `requiresNode = true` |
| 健康检查 | 没有公开健康端点，未认证一律 401 | `HealthMode.PORT_OPEN`（端口能连上即就绪） |
| 认证 | 启动时生成 **launch-token**，打印在日志里 | `AuthMode.LAUNCH_TOKEN` + `launchUrlPattern` |

因为 dsh 离不开 Node，`requiresNode = true` 会让安装页把「Node.js」从可选变成**必装**，
即使用户在设置里关掉了它。

### launch-token 是怎么接进来的

`dsh web` 启动后会打印一行：

```
dsh web: http://127.0.0.1:4096/?token=xxxxxxxx
```

这个 token 每次启动都重新生成，没法预先写进配置。所以：

1. `ServerController.pump()` 边把容器输出搬进日志，边用配方里的正则抓这行；
2. 抓到的 URL 存进 `ServerStatus.launchUrl`；
3. 工作台网页（`WebActivity`）与「用浏览器打开」都改用 `status.webUrl`（有 token 用 token，没有退回普通地址）。

### 为什么健康检查只能看端口

dsh 的根路径在没带 token 时直接返回 401，也没有 `/global/health` 这类公开端点。
用 JSON 字段判定会永远「不健康」，所以改成 TCP 能连上就算就绪——
**401 本身就是「服务在监听」的证据**。

---

## 功能一览

| 模块 | 说明 |
| --- | --- |
| 一键安装 | 6 步流水线：运行时就绪 → Ubuntu rootfs → 基础工具（apt）→ Node.js → 智能体核心 → 容器配置；每步可单独重试、可续传 |
| 多源测速 | Ubuntu / Node / npm 三类镜像，用**真实文件**做 Range 测速（延迟 + 带宽）；apt 走系统源 |
| 服务管理 | 前台服务常驻，通知栏显示状态与「停止」动作；健康检查按核心配方走 |
| 工作台 | 独立的原生 WebView 页（`WebActivity`）打开 dsh Web UI，模型、密钥与对话都在网页里配置 |
| 文件管理 | 浏览工作区目录、查看文件内容（容器 `/root/workspace` 与手机目录对应） |
| 终端 | 类 shell 的命令执行（cwd 保持），快捷命令；安装日志 / 运行日志各一份 |
| 设置 | 常用 provider 的 API Key、默认模型、端口、权限策略、低内存模式、工作区、主题、维护工具 |
| 界面 | **中文 / English 应用内切换**；**白天 / 黑夜 / 跟随系统**三档主题，顶栏一键切换 |
| 工作区 | 手机上的真实目录（默认 `/sdcard/DSH`）挂进容器 `/root/workspace`；共享存储默认**不**整体挂载 |
| 一键体检 | 只读检查（架构/运行时/rootfs/git/核心/域名解析/空间/端口/密钥/权限…），结果可一键复制 |
| 设备 Shell 桥 | 可选：通过 **Shizuku** 让容器里的 agent 用 `dexec` 在手机本体执行命令（含危险命令防护与审计日志） |
| 安全默认 | 密钥只写应用私有目录、`share: disabled`、`autoupdate: false`、权限策略默认 `ask`、零遥测 |

---

## 安装

### 方式一：直接装 APK

1. 到 [Releases](../../releases) 下载 `app-release.apk`（或自己构建，见下）。
2. 手机需要 **ARM64**，Android **11（API 30）及以上**。
3. 安装后打开 → 「开始安装」→ 选镜像 → 等几分钟。

> dsh 的依赖树很大（**约 1.3 GB**，600+ 个包），
> 装之前建议在容器所在分区留够 **3 GB** 可用空间。

### 方式二：自己构建

```bash
git clone https://github.com/zengxu7766-hub/dsh-pocket.git && cd dsh-pocket

# 1) 拉取内置的 proot 运行时（Termux 官方包，约 400KB）
node tools/fetch-boot-runtime.mjs

# 2) 单元测试 + 构建
./gradlew :app:testDebugUnitTest    # 纯逻辑用例（解析 / 配置 / 版本 / 上游文件 / tar 安全 / 差分 / proot 参数 / 危险命令防护 / 多语言 / 核心配方）
./gradlew :app:assembleDebug        # 产物：app/build/outputs/apk/debug/app-debug.apk（带 .debug 后缀，可直接装）

# Release 包必须有正式签名（见下），否则构建会直接失败
./gradlew :app:assembleRelease

# 可选：R8 精简包（会重写代码，务必真机回归）
./gradlew :app:assembleRelease "-Ppocket.minify=true"
```

### 签名（公开仓库标准）

**Release 构建不接受 debug 签名**，缺少正式 keystore 会直接失败。原因很实际：

- debug keystore 的口令与别名是公开常识（`android` / `androiddebugkey`），任何人都能用它签一个同包名的 APK；
- debug keystore 随构建机而变，别人 clone 下来构建的产物无法覆盖安装你发布的版本。

本地打正式包：

```bash
export POCKET_KEYSTORE_PATH=/绝对路径/pocket.jks
export POCKET_KEYSTORE_PASSWORD=***
export POCKET_KEY_ALIAS=pocket          # 可选，默认 pocket
export POCKET_KEY_PASSWORD=***          # 可选，默认同 storePassword
./gradlew :app:assembleRelease
```

自己生成一个 keystore（**只做一次，之后永久保存，丢了就无法覆盖安装**）：

```bash
keytool -genkeypair -v -keystore pocket.jks -alias pocket \
  -keyalg RSA -keysize 4096 -validity 10000
```

CI 里通过仓库 Secrets 注入（`Settings → Secrets and variables → Actions`）：

| Secret | 必填 | 说明 |
| --- | --- | --- |
| `POCKET_KEYSTORE_BASE64` | 是 | `base64 -w0 pocket.jks` 的输出 |
| `POCKET_KEYSTORE_PASSWORD` | 是 | keystore 口令 |
| `POCKET_KEY_ALIAS` | 否 | 别名，默认 `pocket` |
| `POCKET_KEY_PASSWORD` | 否 | key 口令，默认同 keystore 口令 |

keystore 文件本身**永远不要提交进仓库**（`.gitignore` 已挡住 `*.jks` / `*.keystore` / `key.properties`）。
CI 会在构建后校验 APK 的签名证书，出现 `CN=Android Debug` 直接判失败。

环境要求：JDK 21+、Android SDK（platform 37 + build-tools 36.0.0）、Node 20+（只用来跑取件脚本）。

构建完成后可以跑一次打包自检（校验内置 ELF 没被改写、ABI 只有 arm64、容器脚本齐全）：

```bash
node tools/verify-apk.mjs app/build/outputs/apk/release/app-release.apk
```

> 国内网络提示：Gradle 官方分发地址可能连不上，把 `gradle/wrapper/gradle-wrapper.properties`
> 里的 `distributionUrl` 换成 `https://mirrors.cloud.tencent.com/gradle/gradle-9.5.0-bin.zip`
> 即可（记得同步 `distributionSha256Sum`，或直接删掉这一行）。

---

## 首次使用

1. **安装环境**（安装页）
   - 建议先点「全线测速」挑最快的镜像；
   - 点「一键安装」，保持 App 在前台；
   - 下载 rootfs（约 30 MB）与 dsh 依赖（约 1.3 GB）都支持断点续传，中断了再点一次即可。
2. **启动服务**：回到首页点「启动服务」，状态变绿后通知栏会显示「DeepSeek Harness 运行中」。
3. **打开工作台**：首页点「打开工作台」，在 dsh 的 Web UI 里配模型、API Key 并开始对话——
   模型与密钥由 dsh 网页版自己管理，App 里没有这一项设置。
4. **工作区**：默认把 `/sdcard/DSH` 挂进容器。第一次用建议在首页点「去授权」给「所有文件访问权限」，
   或者到「设置 → 工作区」改成别的目录。

---

## 技术方案

```
┌─────────────────────────── Android App（Kotlin + Compose） ───────────────────────────┐
│  首页 / 文件 / 终端 / 设置            工作台网页 ←→ 127.0.0.1:4096                    │
│  ServerService（前台服务，通知栏状态 + 停止动作，Partial WakeLock）                    │
│  Installer（分步流水线）  Repos（测速/发现版本）  Downloader（续传/多源）  TarExtract    │
│  CoreRegistry（核心配方表，定义在 CoreRecipe.kt）← 换核心只改这里                       │
└───────────────┬───────────────────────────────────────────────────────────────────────┘
                │ ProcessBuilder（LD_LIBRARY_PATH / PROOT_LOADER / PROOT_TMP_DIR）
        ┌───────▼────────┐        nativeLibraryDir（唯一可执行目录）
        │  proot + loader │◄────── libproot.so / libprootloader.so（APK 内置）
        └───────┬────────┘
                │ fake root(-0) + bind(/dev /proc /sys /system /apex /vendor /sdcard + 工作区 ↔ /root/workspace)
     ┌──────────▼──────────┐
     │ files/linux/ubuntu  │  Ubuntu 24.04 arm64（rootfs 由镜像下载解压）
     │  /usr/local/bin/dsh  ← npm 全局包 @deepseek-ai/dsh
     └──────────┬──────────┘
                │ dsh web --host 127.0.0.1 --port 4096 --no-open
     ┌──────────▼──────────┐
     │ HTTP + Web UI       │  独立原生 WebView 页（WebActivity）打开，launch-token 认证
     └─────────────────────┘
```

几个关键点（也是踩过的坑）：

- **Android 10+ 的 W^X**：应用私有目录不能执行代码。所以 proot 与 loader 必须以 `lib*.so` 的形式放在
  `jniLibs`，由系统解压到 `nativeLibraryDir` 再执行；guest 程序则交给 proot 的 `PROOT_LOADER`
  做 userland exec，不经过内核的 execve 检查。
- **SONAME 对不上**：`libtalloc.so.2` 没法直接进 APK（AGP 只收 `*.so`）。运行前把
  `libtalloc.so` → `files/linux/lib/libtalloc.so.2`、`libandroidshmem.so` → `libandroid-shmem.so`
  复制一份给动态链接器。
- **DNS**：Android 没有 `/etc/resolv.conf`，每次安装/启动前从 `ConnectivityManager` 读 DNS 写进 rootfs。
- **apt 在 proot 里**：`APT::Sandbox::User=root`，否则 apt 会尝试切换到 `_apt` 用户而失败。
- **不给系统添乱**：`--kill-on-exit` 保证 proot 一死带走整棵进程树；停止服务时按容器内记录的
  pid 精确清理（**不用** `pkill -f dsh`——App 自己的进程名里就带 dsh，会误杀 App 自身）。
- **proot 参数只用长选项**：不同构建支持的选项名不一样（Ubuntu 24.04 的 proot 5.1.0 就不认 `-L`），
  所以统一用 `--sysvipc` / `--bind` 这类长选项。
- **设备 Shell 桥**：Android 10+ 的普通应用既没有 shell 身份也不能执行系统命令，所以走 Shizuku 的
  「用户服务」：Shizuku 会把我们 APK 里的 `DeviceShellUserService` 加载到它的 shell/root 进程里，
  App 只通过 Binder 调用；容器里则由 `dexec` 打到 `127.0.0.1:3090` 的本地 HTTP 桥。
- **文件安全**：tar 解压前校验条目名与**父目录真实路径**（防「软链逃逸」），硬链接源同样清洗；
  删除与体积统计一律不跟随符号链接（rootfs 里有 `var/run -> /run` 这类绝对链接）。

---

## 已验证 / 只能在真机验证的部分

CI（`.github/workflows/android.yml`）在 `ubuntu-latest` 上执行：

- 校验内置运行时（`tools/fetch-boot-runtime.mjs --check`）；
- **单元测试**全绿（解析 / 配置 / 版本比较 / 上游文件 / tar 安全边界 / 危险命令防护 / 工作区策略 /
  Markdown 解析 / proot 参数 / 多语言 / 核心配方约束）；
- 构建 Release APK，并用 `tools/verify-apk.mjs` 自检（内置 ELF 逐字节一致、只含 arm64-v8a、
  容器脚本齐全、Shizuku 类在 dex 里）；
- 产物发布到 `ci-latest` 这个固定 tag 的 Release。

必须拿到真机才能验证的部分：

- 容器在 **Android 上**能否起来（Android 的 W^X、phantom-killer、各家 ROM 的省电策略）；
- Shizuku 用户服务（`dexec`）的绑定与执行；
- apt 在手机侧网络下装包、**dsh 依赖树（1.3 GB）在手机存储上的解包与首次启动**；
- R8 精简包的功能回归（所以默认发布的还是未混淆版本）。

> 说明：基座仓库的 README 曾描述一个在 CI 里用 proot 真跑容器链路的 `smoke` 任务，
> 但当前 workflow 里只有 `build`。本仓库以实际 workflow 为准，不宣称未经执行的验证。

### 手机端验收清单

装了 APK 之后，按这个顺序过一遍最省事（有问题就把「设置 → 导出日志」发我）：

1. **安装环境**：安装页 →「全线测速」→「一键安装」→ 6 步都过（重点看 Node 与「智能体核心」两步）；
2. **服务**：首页 →「启动服务」→ 状态变绿，通知栏出现「DeepSeek Harness 运行中」；
3. **工作台**：首页 →「打开工作台」→ 应直接进入 dsh 的 Web UI（不需要手动贴 token），模型与 Key 在这里配；
4. **文件**：底部「文件」页能浏览 `/sdcard/DSH` 工作区里的文件；
5. **终端**：终端页 `dsh --version`、`node -v`、`git --version`、`cd /root/workspace && ls`；
6. **设备桥（可选）**：设置里开启设备 Shell（需装 Shizuku 并授权）→ 容器里 `dexec 'getprop ro.product.model'`；
7. **无障碍桥（可选）**：设置 →「无障碍桥」里开启，让 agent 能读屏与点击（独立于 Shizuku）；
8. **语言 / 主题**：设置 → 外观 → 切 English、切浅色/深色，确认整个界面与通知立即变化；
9. **长跑**：在 dsh 工作台里让 agent 跑一个 10 分钟以上的任务，看通知栏状态与「停止」是否正常。

---

## 常见问题

**服务启动超时 / 一启动就退出？**
看「终端 → 运行日志」。最常见的原因是内存不足，或 dsh 依赖没装完（核心安装步骤失败过）。
API Key 是在 dsh 工作台网页里配的，不影响服务启动。可以在设置里打开省电/低内存相关开关。

**网页打开是 401 / 空白？**
dsh 用 launch-token 认证。App 会自动从启动日志里抓带 token 的地址；
如果显示 401，通常是日志还没打印出那一行——等几秒点「刷新」，或重启一次服务。

**Android 12+ 上服务偶尔被杀？**
那是系统的「幻影进程杀手」（限制每个应用的后台进程数）。把 App 加入电池白名单（首页会提示），
或者用 adb / Shizuku 执行：

```bash
adb shell settings put global settings_enable_monitor_phantom_procs false
```

**容器能看到我的相册和微信导出的文件吗？**
默认不能。容器只会挂上你选的工作区目录（`/root/workspace` ↔ 手机上的某个目录）；
只有打开「设置 → 工作区 → 把整个共享存储挂进容器」，才会挂载 `/sdcard`。

**能装到 x86 模拟器上吗？**
不能。内置 proot 与 rootfs 都是 aarch64，`ndk.abiFilters` 也只保留 `arm64-v8a`。

**能换成别的核心吗？**
可以。在 `CoreRegistry` 里注册一份 `CoreRecipe` 即可，容器层、下载器、安装流水线都不用改。

---

## 目录结构

```
app/src/main/java/com/dshpocket/agent/
├── core/            容器与安装：PocketPaths Proot GuestShell Installer Repos Downloader
│                    TarExtract FileOps（不跟随软链的删除/统计） ServerController NetworkBridge
│                    CoreRecipe（核心配方表，含 CoreRegistry） AgentConfig SettingsStore Versions
│                    UpstreamParsers（纯解析，有单测） Doctor（一键体检）
│                    ShizukuBridge + DeviceShellManager（设备 Shell 桥）
│                    A11yBridgeManager（无障碍桥，独立于 Shizuku）
├── service/         前台服务与通知 + DeviceShellServer（本地 HTTP 桥）+ DeviceShellUserService（Shizuku 侧 Stub）
│                    A11yBridgeServer + PocketAccessibilityService（手机 UI 自动化桥）
├── ui/              Compose 界面：Home / Setup / FileManager / Terminal / Settings / Doctor + 自绘图标
├── WebActivity.kt   独立原生 WebView 工作台页（打开 dsh Web UI）
├── MainActivity.kt / PocketApp.kt  入口与应用类
└── util/

app/src/main/aidl/            Shizuku 用户服务的 Binder 接口（含 destroy 保留事务）
app/src/main/assets/scripts/  容器内执行的 shell 脚本（apt、工具、收尾）
app/src/main/assets/device-shell/  dexec 命令与 device-shell 技能模板
app/src/test/                 JVM 单元测试（解析 / 配置 / 版本 / 上游文件 / Markdown / 格式化 / 核心配方）
tools/fetch-boot-runtime.mjs  拉取 Termux 官方 proot 运行时并校验，落到 jniLibs
tools/verify-apk.mjs          打包自检：内置 ELF 是否被改、ABI、容器脚本、manifest、Shizuku 类
tools/mirror-check.mjs        镜像源体检：用真实请求逐个验证
```

## 第三方组件与许可

- [DeepSeek Harness](https://www.npmjs.com/package/@deepseek-ai/dsh)（MIT）：运行时从 npm 安装，非随包分发。
- Termux `proot` / `libtalloc` / `libandroid-shmem`（GPL-2.0 / LGPL-3.0 / MIT 等，随包分发，
  由 `tools/fetch-boot-runtime.mjs` 从 Termux 官方仓库拉取并记录 sha256）。
- Ubuntu base rootfs：首次运行时下载，遵循 Ubuntu 各自许可。
- AndroidX、OkHttp、commons-compress、xz：见各自许可证。

本项目自身：MIT。
