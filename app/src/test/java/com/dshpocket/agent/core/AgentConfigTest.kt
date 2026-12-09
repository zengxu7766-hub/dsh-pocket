package com.dshpocket.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 设置到容器环境变量的翻译。
 *
 * 模型与密钥由 DSH 网页版自己管理，App 不再注入 provider 密钥。
 * 这里只锁剩下的环境变量路径——认证口令、省电开关、BROWSER 兜底。
 */
class AgentConfigTest {

    private val settings = AppSettings(
        port = 4321,
        permissionEdit = "ask",
        permissionBash = "allow",
        snapshot = false,
        serverPassword = "pw-123",
    )

    @Test
    fun `dsh 用 launch-token 认证所以不注入 Basic 口令`() {
        val env = AgentConfig.environment(settings, CoreRegistry.DSH)
        assertFalse(env.containsKey("OPENCODE_SERVER_PASSWORD"))
        assertEquals("/root/.dsh", env["DSH_HOME"])
    }

    @Test
    fun `Basic 认证的核心会注入口令与用户名`() {
        val basic = CoreRecipe(
            id = "basic-core",
            label = "Basic Core",
            installType = InstallType.NPM_GLOBAL,
            npmPackage = "some-core",
            binaryPath = "/usr/local/bin/some-core",
            launchCommand = "some-core --port {port}",
            authMode = AuthMode.BASIC,
            basicUser = "agent",
            processPattern = "some-core",
        )
        val env = AgentConfig.environment(settings, basic)
        assertEquals("pw-123", env["OPENCODE_SERVER_PASSWORD"])
        assertEquals("agent", env["OPENCODE_SERVER_USERNAME"])
    }

    @Test
    fun `opencode 专属的省电变量只对 opencode 配方注入`() {
        val opencodeLike = CoreRecipe(
            id = "opencode",
            label = "OpenCode",
            installType = InstallType.NPM_GLOBAL,
            npmPackage = "opencode-ai",
            binaryPath = "/usr/local/bin/opencode",
            launchCommand = "opencode web --hostname 127.0.0.1 --port {port}",
            processPattern = "opencode web",
        )
        val env = AgentConfig.environment(settings.copy(lowMemory = true), opencodeLike)
        assertEquals("1", env["OPENCODE_DISABLE_AUTOUPDATE"])
        assertEquals("1", env["OPENCODE_DISABLE_LSP_DOWNLOAD"])
        assertEquals("1", env["OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER"])

        val dshEnv = AgentConfig.environment(settings.copy(lowMemory = true), CoreRegistry.DSH)
        assertFalse(dshEnv.containsKey("OPENCODE_DISABLE_AUTOUPDATE"))
        assertFalse(dshEnv.containsKey("OPENCODE_DISABLE_LSP_DOWNLOAD"))
    }

    @Test
    fun `普通模式下不注入省电相关变量`() {
        val opencodeLike = CoreRecipe(
            id = "opencode",
            label = "OpenCode",
            installType = InstallType.NPM_GLOBAL,
            npmPackage = "opencode-ai",
            binaryPath = "/usr/local/bin/opencode",
            launchCommand = "opencode web --hostname 127.0.0.1 --port {port}",
            processPattern = "opencode web",
        )
        val env = AgentConfig.environment(
            settings.copy(lowMemory = false, disableWatcher = false),
            opencodeLike,
        )
        assertFalse(env.containsKey("OPENCODE_DISABLE_LSP_DOWNLOAD"))
        assertFalse(env.containsKey("OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER"))
    }

    @Test
    fun `所有配方都会拿到 BROWSER 兜底`() {
        assertEquals("/bin/true", AgentConfig.environment(settings, CoreRegistry.DSH)["BROWSER"])
    }
}
