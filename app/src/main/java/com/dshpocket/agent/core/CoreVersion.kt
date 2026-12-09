package com.dshpocket.agent.core

import org.json.JSONObject
import java.io.File

/**
 * 读取容器里 DSH 核心的版本。
 *
 * 数据源优先级：npm 包的 package.json（最可靠，纯读文件、不启子进程）
 * > 安装器持久化的版本。
 *
 * 不用 `dsh --version`：那要 spawn node，proot 下偶发拿不到 stdout；
 * 也不用服务的 health 字段：dsh 核心 healthMode=PORT_OPEN，没有 JSON 端点。
 */
object CoreVersion {
    fun fromDisk(rootfs: File): String {
        val packageJson = File(
            rootfs,
            "usr/local/lib/node_modules/@deepseek-ai/dsh/package.json",
        )
        if (!packageJson.isFile) return ""
        return runCatching {
            JSONObject(packageJson.readText()).optString("version", "").trim()
        }.getOrDefault("")
    }
}
