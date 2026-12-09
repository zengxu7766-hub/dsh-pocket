# 手机 UI 自动化（无障碍桥 / a11yctl）

用无障碍服务以**语义方式**操作手机屏幕：读控件树（文字、描述、坐标）、点击、滑动、输入。
与 `dexec`（Shizuku 命令层）**完全独立**——不需要 Shizuku、不依赖设备 Shell 桥是否开启。

## 前置
1. App → 设置 →「无障碍桥」开关打开；
2. 系统 设置 → 无障碍 → 找到 DSH Pocket → 打开服务。
   未开启时 `a11yctl health` 会报错，按提示去系统无障碍里开。

## 命令
```bash
a11yctl health                          # 服务在线？
a11yctl window                          # 当前窗口包名/Activity（先看在哪）
a11yctl nodes                           # 读整屏控件树：text/desc/bounds/clickable
a11yctl nodes '登录'                     # 只筛含“登录”的节点
a11yctl click --text '确认'              # 按文本点击
a11yctl click --desc '返回'              # 按内容描述点击
a11yctl click --bounds 100,200,300,400  # 按屏幕矩形区域点击
a11yctl long --text '文件'               # 长按
a11yctl focus --text '搜索'              # 聚焦
a11yctl input --text '用户名' --value 'hi' # 找到输入框写文字
a11yctl scroll --text '列表' --dir forward
a11yctl swipe 500,1500 500,400 300      # 从(500,1500)滑到(500,400)
a11yctl tap 300,600                     # 坐标点击（自绘界面兜底）
a11yctl launch --package com.example.app
a11yctl open https://example.com
a11yctl back / home                     # 全局返回 / 主页
```

## 工作流（强烈建议）
1. `a11yctl window` 确认当前 App；
2. `a11yctl nodes` 读控件树，找到目标的 text/desc/bounds；
3. 优先 `click --text/--desc` 语义点击；自绘界面（Canvas/Flutter/游戏/WebView）节点可能为空，
   这时用 `tap x,y` 或 `swipe` 坐标手势兜底；
4. 操作后再 `a11yctl nodes` 确认结果。

## 限制与隐私
- 密码框内容返回 `******`；银行/支付/密码目标会被拒绝操作（护栏）。
- 屏幕文字**不会**被记录或上传；审计只记动作名。
- 系统无障碍服务被强制关闭时，开关虽在但服务离线——`health` 会失败，需重新去系统无障碍开启。
- 自绘界面节点为空属正常，不是故障；用坐标手势。
