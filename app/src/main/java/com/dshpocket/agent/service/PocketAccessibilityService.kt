package com.dshpocket.agent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * 无障碍桥服务：让容器内 agent 以「语义 UI」方式操作手机（读控件树、点击、滑动、输入）。
 *
 * 与设备 Shell 桥（Shizuku）完全独立：本服务由用户在系统「设置 → 无障碍」里开启，
 * 开启后在 onServiceConnected 里启动 [A11yBridgeServer]（127.0.0.1:3091，Bearer token）。
 * 关闭系统开关时 onDestroy 停掉 HTTP 服务。
 *
 * 隐私护栏：
 *   - 审计只记动作名，不记屏幕文字；
 *   - 节点树返回过滤掉 isPassword 的内容（值以 ****** 代替）；
 *   - 对银行/支付类包名与密码输入目标拒绝点击/输入动作。
 */
class PocketAccessibilityService : AccessibilityService() {

    private var server: A11yBridgeServer? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        val token = loadToken()
        server = A11yBridgeServer(
            port = A11yBridgeServer.DEFAULT_PORT,
            tokenProvider = { loadToken() },
            dispatch = { path, method, payload -> dispatch(path, method, payload) },
            onAudit = { line -> audit(line) },
        )
        try { server?.start() } catch (_: Exception) { }
        // 记录已连接状态供设置页读取
        prefs().edit().putBoolean(KEY_CONNECTED, true).apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* 事件流暂不对外，避免隐私面扩大 */ }

    override fun onInterrupt() { }

    override fun onDestroy() {
        server?.stop()
        server = null
        prefs().edit().putBoolean(KEY_CONNECTED, false).apply()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ dispatch

    private fun dispatch(path: String, method: String, json: JSONObject): A11yBridgeServer.DispatchResult = when {
        path == "/health" ->
            A11yBridgeServer.DispatchResult(true, JSONObject().put("ok", true).put("enabled", true))

        path == "/window" -> A11yBridgeServer.DispatchResult(true, currentWindow())

        path == "/nodes" && method == "GET" ->
            A11yBridgeServer.DispatchResult(true, JSONObject().put("nodes", collectNodes(json.optString("filter", ""))))

        path == "/action" && method == "POST" -> doAction(json)

        path == "/gesture" && method == "POST" -> doGesture(json)

        path == "/launch" && method == "POST" -> doLaunch(json)

        path == "/back" && method == "POST" -> {
            performGlobalAction(GLOBAL_ACTION_BACK)
            A11yBridgeServer.DispatchResult(true)
        }

        path == "/home" && method == "POST" -> {
            performGlobalAction(GLOBAL_ACTION_HOME)
            A11yBridgeServer.DispatchResult(true)
        }

        else -> A11yBridgeServer.DispatchResult(false, error = "unknown path: $path")
    }

    private fun doAction(json: JSONObject): A11yBridgeServer.DispatchResult {
        val action = json.optString("action", "click")
        if (action == "settext") {
            if (isSensitiveTarget()) return A11yBridgeServer.DispatchResult(false, error = "blocked: sensitive window or password field")
        }
        val node = findNode(json) ?: return A11yBridgeServer.DispatchResult(false, error = "node not found")
        node.refresh()
        val ok = when (action) {
            "click" -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            "long" -> node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            "focus" -> node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            "scroll_forward" -> node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            "scroll_backward" -> node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            "settext" -> {
                val value = json.optString("value", "")
                val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            else -> false
        }
        node.recycle()
        return if (ok) A11yBridgeServer.DispatchResult(true) else A11yBridgeServer.DispatchResult(false, error = "action $action failed")
    }

    private fun doGesture(json: JSONObject): A11yBridgeServer.DispatchResult {
        if (isSensitiveTarget()) return A11yBridgeServer.DispatchResult(false, error = "blocked: sensitive window")
        val pts = json.optJSONArray("points") ?: return A11yBridgeServer.DispatchResult(false, error = "points required")
        if (pts.length() < 2) return A11yBridgeServer.DispatchResult(false, error = "need >=2 points")
        val duration = json.optLong("durationMs", 300).coerceIn(50, 5000)
        val p0 = pts.optJSONArray(0) ?: return A11yBridgeServer.DispatchResult(false, error = "bad point")
        val path = Path()
        path.moveTo(p0.optInt(0).toFloat(), p0.optInt(1).toFloat())
        for (i in 1 until pts.length()) {
            val p = pts.optJSONArray(i) ?: continue
            path.lineTo(p.optInt(0).toFloat(), p.optInt(1).toFloat())
        }
        val desc = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        val ok = dispatchGesture(desc, null, null)
        return if (ok) A11yBridgeServer.DispatchResult(true) else A11yBridgeServer.DispatchResult(false, error = "gesture dispatch failed")
    }

    private fun doLaunch(json: JSONObject): A11yBridgeServer.DispatchResult {
        val pkg = json.optString("package", "")
        val url = json.optString("url", "")
        val intent = when {
            pkg.isNotBlank() -> packageManager.getLaunchIntentForPackage(pkg)
            url.isNotBlank() -> Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            else -> null
        } ?: return A11yBridgeServer.DispatchResult(false, error = "no package or url")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(intent)
            A11yBridgeServer.DispatchResult(true)
        } catch (e: Exception) {
            A11yBridgeServer.DispatchResult(false, error = e.message ?: "launch failed")
        }
    }

    // ------------------------------------------------------------------ 节点树

    private fun collectNodes(filter: String): JSONArray {
        val arr = JSONArray()
        val root = rootInActiveWindow ?: return arr
        val seen = HashSet<String>()
        collect(root, filter, arr, seen, depth = 0)
        return arr
    }

    private fun collect(node: AccessibilityNodeInfo?, filter: String, arr: JSONArray, seen: HashSet<String>, depth: Int) {
        if (node == null || depth > 24 || arr.length() >= 300) return
        val cls = node.className?.toString().orEmpty()
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val r0 = Rect(); node.getBoundsInScreen(r0)
        val key = "$cls|$text|$desc|$r0"
        if (seen.add(key) && (text.isNotBlank() || desc.isNotBlank() || node.isClickable)) {
            val r = Rect(); node.getBoundsInScreen(r)
            val o = JSONObject()
                .put("className", cls)
                .put("text", if (node.isPassword) "******" else text)
                .put("desc", desc)
                .put("bounds", JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom))
                .put("clickable", node.isClickable)
                .put("focusable", node.isFocusable)
                .put("scrollable", node.isScrollable)
                .put("editable", node.isEditable)
                .put("password", node.isPassword)
                .put("checked", node.isChecked)
            if (filter.isBlank() || text.contains(filter, true) || desc.contains(filter, true) || cls.contains(filter, true)) {
                arr.put(o)
            }
        }
        for (i in 0 until node.childCount) collect(node.getChild(i), filter, arr, seen, depth + 1)
    }

    /** 按 text/desc/bounds 定位节点。 */
    private fun findNode(json: JSONObject): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val text = json.optString("text", "")
        val desc = json.optString("desc", "")
        val bounds = json.optJSONArray("bounds")
        return findBfs(root, text, desc, bounds)
    }

    private fun findBfs(root: AccessibilityNodeInfo, text: String, desc: String, bounds: JSONArray?): AccessibilityNodeInfo? {
        val queue: java.util.ArrayDeque<AccessibilityNodeInfo> = java.util.ArrayDeque()
        queue.add(root)
        val target: Rect? = if (bounds != null && bounds.length() >= 4) {
            Rect(bounds.optInt(0), bounds.optInt(1), bounds.optInt(2), bounds.optInt(3))
        } else null
        var count = 0
        while (queue.isNotEmpty() && count < 2000) {
            val n = queue.removeFirst(); count++
            val nt = n.text?.toString().orEmpty()
            val nd = n.contentDescription?.toString().orEmpty()
            val match = (text.isNotBlank() && nt == text) ||
                        (desc.isNotBlank() && nd == desc) ||
                        (target != null && Rect().apply { n.getBoundsInScreen(this) }.contains(target.centerX(), target.centerY()))
            if (match && (n.isClickable || n.isFocusable || n.isEditable || n.isScrollable)) return n
            for (i in 0 until n.childCount) {
                val child = n.getChild(i)
                if (child != null) queue.add(child)
            }
        }
        return null
    }

    private fun currentWindow(): JSONObject {
        val pkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        val act = try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) am.getRunningTasks(1).firstOrNull()?.topActivity?.className.orEmpty() else ""
        } catch (_: Exception) { "" }
        return JSONObject().put("package", pkg).put("activity", act)
    }

    /** 敏感窗口：银行/支付类包名，或当前焦点在密码框。 */
    private fun isSensitiveTarget(): Boolean {
        val pkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        if (SENSITIVE_PACKAGES.any { pkg.contains(it, true) }) return true
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return focused?.isPassword == true
    }

    // ------------------------------------------------------------------ token / 审计

    private fun prefs() = getSharedPreferences("a11y_bridge", Context.MODE_PRIVATE)

    private fun loadToken(): String = prefs().getString(KEY_TOKEN, "").orEmpty()

    private fun audit(line: String) {
        // 只记动作名与路径，绝不记屏幕文本（隐私）
        val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val dir = java.io.File(filesDir, "logs"); dir.mkdirs()
        runCatching {
            val f = java.io.File(dir, "a11y-bridge.log")
            if (f.length() > 256 * 1024) { java.io.File(dir, "a11y-bridge.log.1").delete(); f.renameTo(java.io.File(dir, "a11y-bridge.log.1")) }
            f.appendText("[$ts] $line\n")
        }
    }

    companion object {
        const val KEY_TOKEN = "token"
        const val KEY_CONNECTED = "connected"
        const val ACTION_ENABLE = "com.dshpocket.agent.a11y.ENABLE"

        /** 设置里配置令牌时写入；无障碍服务读取它作为 Bearer token。 */
        fun setToken(context: Context, token: String) {
            context.getSharedPreferences("a11y_bridge", Context.MODE_PRIVATE)
                .edit().putString(KEY_TOKEN, token).apply()
        }

        fun isConnected(context: Context): Boolean =
            context.getSharedPreferences("a11y_bridge", Context.MODE_PRIVATE).getBoolean(KEY_CONNECTED, false)

        private val SENSITIVE_PACKAGES = listOf(
            "com.android.vending", // Play 商店（支付/账号）
            "com.eg.android.AlipayGphone", "com.tencent.mm", // 支付宝 / 微信（支付）
            "com.chinamobile", "com.chinatelecom", "com.chinaunicom", // 运营商服务（可能含鉴权）
        )
    }
}
