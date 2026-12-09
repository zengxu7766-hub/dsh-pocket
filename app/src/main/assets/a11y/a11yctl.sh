#!/bin/bash
# a11yctl —— 通过无障碍桥操作手机（语义层 UI 自动化）。
# 需要：App 设置里打开「无障碍桥」开关 + 系统无障碍里开启本 App 的服务。
# 与 dexec（Shizuku 命令层）完全独立，无需 Shizuku。
#
# 用法：
#   a11yctl health                        # 服务是否在线
#   a11yctl window                        # 当前窗口包名/Activity
#   a11yctl nodes [filter]                # 读屏幕控件树（含文本/描述/边界）
#   a11yctl click --text '确认'            # 按文本点击
#   a11yctl click --desc '返回'            # 按描述点击
#   a11yctl click --bounds 100,200,300,400 # 按屏幕坐标区域点击
#   a11yctl long --text '文件'             # 长按
#   a11yctl focus --text '搜索'            # 聚焦
#   a11yctl input --text '用户名' --value 'hello'  # 找到输入框并写文字
#   a11yctl scroll --text '列表' --dir forward     # 滚动
#   a11yctl swipe 500,1500 500,400 [durationMs]   # 滑动
#   a11yctl tap 300,600                    # 按坐标点击（手势）
#   a11yctl launch --package com.example.app      # 启动 App
#   a11yctl open https://example.com             # 打开网址
#   a11yctl back | home                          # 全局返回 / 主页
set -uo pipefail

CONFIG=/root/.dsh/a11y.json
if [ ! -f "$CONFIG" ]; then
  echo "a11yctl: 没有找到 $CONFIG（在 App 设置里开启无障碍桥）" >&2
  exit 2
fi
enabled=$(sed -n 's/.*"enabled"[[:space:]]*:[[:space:]]*\(true\|false\).*/\1/p' "$CONFIG" | head -n1)
port=$(sed -n 's/.*"port"[[:space:]]*:[[:space:]]*\([0-9]\{2,5\}\).*/\1/p' "$CONFIG" | head -n1)
token=$(sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$CONFIG" | head -n1)
if [ "$enabled" != "true" ]; then
  echo "a11yctl: 无障碍服务未开启（App → 设置 → 无障碍桥，再到系统无障碍里开启本 App 服务）" >&2
  exit 2
fi
if [ -z "${port:-}" ] || [ -z "${token:-}" ]; then
  echo "a11yctl: $CONFIG 内容不完整（port/token）" >&2
  exit 2
fi

HDRFILE="$(mktemp /tmp/a11y-hdr.XXXXXX 2>/dev/null)" || exit 2
chmod 600 "$HDRFILE" 2>/dev/null
trap 'rm -f "$HDRFILE"' EXIT
printf 'Authorization: Bearer %s\n' "$token" > "$HDRFILE"

cmd="${1:-}"
shift 2>/dev/null || true
[ -z "$cmd" ] && { echo "用法: a11yctl <health|window|nodes|click|long|focus|input|scroll|swipe|tap|launch|open|back|home>" >&2; exit 64; }

base="http://127.0.0.1:${port}"
post() { # $1=path  $2=json body
  curl -sS --max-time 30 --fail-with-body -H @"$HDRFILE" -H 'Content-Type: application/json' --data-binary "$2" "$base$1"
}

case "$cmd" in
  health) curl -sS --max-time 10 -H @"$HDRFILE" "$base/health" ;;
  window) curl -sS --max-time 10 -H @"$HDRFILE" "$base/window" ;;
  nodes)
    filter="${1:-}"
    url="$base/nodes"
    [ -n "$filter" ] && url="$url?filter=$(printf '%s' "$filter" | sed 's/ /%20/g')"
    curl -sS --max-time 20 -H @"$HDRFILE" "$url"
    ;;
  click|long|focus|input|scroll)
    action="$cmd"; text=""; desc=""; value=""; dir="forward"; bounds=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --text) text="$2"; shift 2 ;;
        --desc) desc="$2"; shift 2 ;;
        --value) value="$2"; shift 2 ;;
        --dir) dir="$2"; shift 2 ;;
        --bounds) bounds="$2"; shift 2 ;;
        *) shift ;;
      esac
    done
    [ "$cmd" = "input" ] && action="settext"
    [ "$cmd" = "scroll" ] && { [ "$dir" = "backward" ] && action="scroll_backward" || action="scroll_forward"; }
    body="{\"action\":\"$action\""
    [ -n "$text" ] && body="$body,\"text\":\"$text\""
    [ -n "$desc" ] && body="$body,\"desc\":\"$desc\""
    [ -n "$value" ] && body="$body,\"value\":\"$value\""
    if [ -n "$bounds" ]; then
      a=${bounds%%,*}; rest=${bounds#*,}; b=${rest%%,*}; rest=${rest#*,}; c=${rest%%,*}; d=${rest##*,}
      body="$body,\"bounds\":[$a,$b,$c,$d]"
    fi
    body="$body}"
    post /action "$body"
    ;;
  swipe)
    p1="${1:-}"; p2="${2:-}"; dur="${3:-300}"
    [ -z "$p1" ] || [ -z "$p2" ] && { echo "用法: a11yctl swipe x1,y1 x2,y2 [durationMs]" >&2; exit 64; }
    x1=${p1%%,*}; y1=${p1##*,}; x2=${p2%%,*}; y2=${p2##*,}
    post /gesture "{\"type\":\"swipe\",\"points\":[[$x1,$y1],[$x2,$y2]],\"durationMs\":$dur}"
    ;;
  tap)
    p="${1:-}"; [ -z "$p" ] && { echo "用法: a11yctl tap x,y" >&2; exit 64; }
    x=${p%%,*}; y=${p##*,}
    post /gesture "{\"type\":\"click\",\"points\":[[$x,$y],[$(($x+1)),$(($y+1))]],\"durationMs\":80}"
    ;;
  launch)
    pkg="${1:-}"; [ -z "$pkg" ] && { echo "用法: a11yctl launch --package <pkg>" >&2; exit 64; }
    post /launch "{\"package\":\"$pkg\"}"
    ;;
  open)
    url="${1:-}"; [ -z "$url" ] && { echo "用法: a11yctl open <url>" >&2; exit 64; }
    post /launch "{\"url\":\"$url\"}"
    ;;
  back) post /back '{}' ;;
  home) post /home '{}' ;;
  *) echo "未知命令: $cmd" >&2; exit 64 ;;
esac
