#!/bin/bash
# 安装容器里需要的基础工具（git 是核心做快照/回滚的依赖）。
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive

# 上一次被中断（取消/断电/超时）时的自救：dpkg 会留下“未配置”状态，
# 不修就会一直卡在 "E: dpkg was interrupted"。
mkdir -p /var/lib/dpkg/updates /var/lib/dpkg/info /var/cache/apt/archives/partial

# https 的 apt 源必须有 CA 证书，否则会以 "No system certificates available" 全量失败，
# 而那时 apt-get update 仍然返回 0（只有 W: 警告），后面 install 才报 "Unable to locate package"。
# 这里把它变成一句能看懂的话，并告诉用户该重跑哪一步。
if grep -q '^deb https://' /etc/apt/sources.list 2>/dev/null && [ ! -s /etc/ssl/certs/ca-certificates.crt ]; then
    echo "缺少 CA 证书（/etc/ssl/certs/ca-certificates.crt 为空）：https 的 apt 源无法校验。" >&2
    echo "请在 App 里重跑「安装 Ubuntu 环境」这一步（它会从系统证书库注入 CA），再重试本步骤。" >&2
    exit 1
fi

if [ -f /var/lib/dpkg/updates/0000 ] || dpkg --audit 2>/dev/null | grep -q .; then
    echo "检测到 dpkg 处于中断状态，先修复…"
    dpkg --configure -a || true
fi
apt-get -o APT::Sandbox::User=root -o DPkg::Lock::Timeout=60 -y -f install || true

# 索引缺失就先自己刷新一次：上一步的 apt-get update 可能没写成（容器被清理过、
# 或用户只重跑了「安装基础工具」这一步），否则后面会报 "Unable to locate package"。
if ! ls /var/lib/apt/lists/*_Packages* >/dev/null 2>&1; then
    echo "apt 索引缺失，先刷新一次"
    apt-get update
fi

# --force-confdef/--force-confold：升级 conffile 时不弹交互（容器里没有 tty，弹了就挂死）
DPKG_OPTS=(-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold)

apt-get -y --no-install-recommends "${DPKG_OPTS[@]}" install \
    ca-certificates \
    libatomic1 \
    curl \
    git \
    xz-utils \
    unzip \
    tar \
    procps \
    less \
    file \
    ripgrep \
    tzdata \
    xdg-user-dirs

update-ca-certificates >/dev/null 2>&1 || true

# 预置 XDG 用户目录。核心（dsh）首次启动要靠 `xdg-user-dir DOCUMENTS` 找「文档」目录
# 来建默认工作区；这条命令在容器里拿不到结果时，网页端会直接黑屏并提示
# 「无法创建默认工作区」。所以这里把配置文件和目录都先建好，别等运行时才发现。
export XDG_CONFIG_HOME=/root/.config
mkdir -p /root/.config /root/Documents
cat > /root/.config/user-dirs.dirs <<'XDGEOF'
# 容器内固定的 XDG 用户目录（由 dsh-pocket 写入）
XDG_DOCUMENTS_DIR="$HOME/Documents"
XDG_DOWNLOAD_DIR="$HOME/Downloads"
XDG_DESKTOP_DIR="$HOME/Desktop"
XDG_MUSIC_DIR="$HOME/Music"
XDG_PICTURES_DIR="$HOME/Pictures"
XDG_VIDEOS_DIR="$HOME/Videos"
XDG_TEMPLATES_DIR="$HOME/Templates"
XDG_PUBLICSHARE_DIR="$HOME/Public"
XDGEOF
mkdir -p /root/Downloads /root/Desktop /root/Music /root/Pictures /root/Videos /root/Templates /root/Public
# xdg-user-dirs-update 会按上面的配置补全并修正实际目录；装不上也不致命（文件已就位）
xdg-user-dirs-update >/dev/null 2>&1 || true

# 让 git 能正常工作
git config --system --add safe.directory '*' >/dev/null 2>&1 || true

echo "POCKET_TOOLS_READY"
git --version
curl --version | head -n 1
rg --version | head -n 1
# 关键能力自检：核心建默认工作区依赖它，缺了网页端会黑屏
if xdg-user-dir DOCUMENTS >/dev/null 2>&1; then
    echo "xdg-user-dir DOCUMENTS => $(xdg-user-dir DOCUMENTS)"
else
    echo "警告：xdg-user-dir 不可用，核心首次启动可能无法创建默认工作区" >&2
fi
