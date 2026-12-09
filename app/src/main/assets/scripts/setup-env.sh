#!/bin/bash
# 收尾：目录、权限、欢迎信息、npm registry。
set -eu

mkdir -p /root/workspace
mkdir -p /root/.dsh
mkdir -p /root/.cache
mkdir -p /tmp /var/tmp /run/lock
mkdir -p /dev/shm
mkdir -p /var/cache/apt/archives/partial /var/lib/apt/lists/partial
chmod 1777 /tmp /var/tmp /dev/shm
chmod 1777 /run/lock 2>/dev/null || true

# npm registry（写文件，不用跑 npm）
if [ -n "${POCKET_NPM_REGISTRY:-}" ]; then
    printf 'registry=%s\n' "$POCKET_NPM_REGISTRY" > /root/.npmrc
fi

# ---------------------------------------------------------------------------
# dsh 的 profile patch：显式指定「文档」目录
#
# dsh 首次启动时，若没有配置 workspaceController.documentsDirectory，会在 Linux 上
# 调用 `xdg-user-dir DOCUMENTS` 找系统文档目录，再建 ~/Documents/deepseek-harness/。
# 容器里这个命令不一定可用（proot 精简 rootfs、没有 XDG 环境），一旦拿不到结果，
# 网页端就会直接黑屏并提示「无法创建默认工作区」。
#
# 所以这里两层保障：
#   1) 安装脚本装 xdg-user-dirs 并预置 user-dirs.dirs（系统级，别的程序也受益）；
#   2) 这里再写一层 patch 显式指定目录（核心级，即使 1) 失败也不影响网页端）。
# ---------------------------------------------------------------------------
mkdir -p /root/.dsh/profiles/web
PATCH=/root/.dsh/profiles/web/cordis.patch.yml
if [ ! -f "$PATCH" ]; then
    cat > "$PATCH" <<'PATCHEOF'
# dsh-pocket 写入：dsh profile 的 patch 层（在 bundle 层之后应用）
- id: workspace-controller
  name: "@deepseek-ai/dsh-api-workspace-controller"
  config:
    # 容器内固定用它建默认工作区（~/Documents/deepseek-harness/default-workspace），
    # 避免依赖 xdg-user-dir 是否存在于 proot 环境。
    documentsDirectory: "/root"
PATCHEOF
else
    # 已有 patch（用户自己加过内容）：只在缺少 workspace-controller 时追加，不覆盖用户配置
    if ! grep -q "workspace-controller" "$PATCH"; then
        cat >> "$PATCH" <<'PATCHEOF'
- id: workspace-controller
  name: "@deepseek-ai/dsh-api-workspace-controller"
  config:
    documentsDirectory: "/root"
PATCHEOF
    fi
fi

cat > /root/.pocket-banner <<'EOF'

  ┌──────────────────────────────────┐
  │ DSH Pocket - Ubuntu container    │
  │ ~/workspace  dexec  git/node/npm │
  └──────────────────────────────────┘

EOF

cat > /root/README.md <<'EOF'
# 欢迎使用 DSH Pocket

这里是容器内的 Ubuntu（aarch64），你手机上的项目通过共享目录出现在 `/root/workspace`。

常用命令：

```bash
dsh --version          # 查看版本
dsh web --port 4096    # 手动起一个网页版服务（会打印带 token 的地址）
dexec 'getprop ro.product.model'   # 在手机本机上执行命令（需在 App 里开启设备 Shell）
```

- 想改模型/密钥：回到 App 的「设置 → 模型与密钥」，保存后重启服务即可。
- 工作区在手机上的真实路径，见 App「设置 → 工作区」。
- `dexec` 走的是手机上的 Shizuku，只能操作 Android 那一侧（容器外的路径不存在），
  两边传文件请用共享工作区。
EOF

echo "POCKET_ENV_READY"
