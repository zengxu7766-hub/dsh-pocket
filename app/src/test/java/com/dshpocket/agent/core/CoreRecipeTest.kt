package com.dshpocket.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 核心配方的约束。
 *
 * 这些断言的意义：配方是「新增核心只改一张表」的唯一入口，
 * 一旦某份配方缺了必填项（比如 npm 安装却没写包名、launch-token 却没写正则），
 * 问题会在真机启动阶段才暴露。这里在 JVM 上就把它钉住。
 */
class CoreRecipeTest {

    @Test
    fun `默认核心是 dsh`() {
        assertEquals("dsh", CoreRegistry.DEFAULT_ID)
        assertEquals("dsh", CoreRegistry.default().id)
        assertTrue(CoreRegistry.has("dsh"))
    }

    @Test
    fun `每份配方都有 id 标签与启动命令`() {
        CoreRegistry.all().forEach { recipe ->
            assertTrue("${recipe.id}: id 不能为空", recipe.id.isNotBlank())
            assertTrue("${recipe.id}: label 不能为空", recipe.label.isNotBlank())
            assertTrue("${recipe.id}: binaryPath 必须是绝对路径", recipe.binaryPath.startsWith("/"))
            assertTrue("${recipe.id}: 启动命令要带 {port} 占位", recipe.launchCommand.contains("{port}"))
            assertTrue("${recipe.id}: 清理用的进程特征不能为空", recipe.processPattern.isNotBlank())
        }
    }

    @Test
    fun `npm 安装形态的配方必须配齐包名与 Node 依赖`() {
        CoreRegistry.all()
            .filter { it.installType == InstallType.NPM_GLOBAL }
            .forEach { recipe ->
                assertNotNull("${recipe.id}: npm 安装必须写包名", recipe.npmPackage)
                assertTrue("${recipe.id}: npm 安装必须建 bin 软链", recipe.binLinkName != null)
                assertTrue("${recipe.id}: npm 安装的核心必须依赖 Node", recipe.requiresNode)
            }
    }

    @Test
    fun `JSON 健康检查的配方必须有路径与字段`() {
        CoreRegistry.all()
            .filter { it.healthMode == HealthMode.JSON_FIELD }
            .forEach { recipe ->
                assertNotNull("${recipe.id}: JSON 健康检查需要路径", recipe.healthPath)
                assertTrue("${recipe.id}: JSON 健康检查需要字段名", !recipe.healthField.isNullOrBlank())
            }
    }

    @Test
    fun `Basic 认证的配方必须有用户名`() {
        CoreRegistry.all()
            .filter { it.authMode == AuthMode.BASIC }
            .forEach { recipe ->
                assertNotNull("${recipe.id}: Basic 认证需要用户名", recipe.basicUser)
            }
    }

    @Test
    fun `launch-token 的配方必须有能解析出 URL 的正则`() {
        CoreRegistry.all()
            .filter { it.authMode == AuthMode.LAUNCH_TOKEN }
            .forEach { recipe ->
                val pattern = recipe.launchUrlPattern
                assertNotNull("${recipe.id}: launch-token 需要 URL 正则", pattern)
                // 正则必须真的能从 dsh 的启动日志里抓出带 token 的地址
                val line = "dsh web: http://127.0.0.1:4096/?token=abcDEF_-123"
                val match = Regex(pattern!!).find(line)
                assertNotNull("${recipe.id}: 正则没匹配上启动日志", match)
                assertEquals("http://127.0.0.1:4096/?token=abcDEF_-123", match!!.groupValues[1])
            }
    }

    @Test
    fun `dsh 配方的关键约定`() {
        val dsh = CoreRegistry.DSH
        assertEquals(InstallType.NPM_GLOBAL, dsh.installType)
        assertEquals("@deepseek-ai/dsh", dsh.npmPackage)
        assertEquals("dsh", dsh.binLinkName)
        // dsh 没有 /global/health：未认证一律 401，只能靠端口判定
        assertEquals(HealthMode.PORT_OPEN, dsh.healthMode)
        assertNull(dsh.healthPath)
        assertEquals(AuthMode.LAUNCH_TOKEN, dsh.authMode)
        assertNull(dsh.basicUser)
        // 进程特征要能匹配真实命令行（node .../dsh/lib/bin.js web ...）
        assertTrue("node /usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js web".contains(dsh.processPattern))
    }

    @Test
    fun `要求 Node 的配方必须声明最低版本`() {
        CoreRegistry.all()
            .filter { it.requiresNode }
            .forEach { recipe ->
                // 不写下限就会装个太老的 LTS，核心启动时才失败
                assertNotNull("${recipe.id}: 依赖 Node 的配方必须声明 minNodeVersion", recipe.minNodeVersion)
            }
    }

    @Test
    fun `dsh 的 Node 下限与包自身的 engines 一致`() {
        // @deepseek-ai/dsh 的 engines.node 是 >=24.9.0
        assertEquals("24.9.0", CoreRegistry.DSH.minNodeVersion)
    }

    @Test
    fun `dsh 的启动命令不打开浏览器`() {
        // 容器里没有浏览器；不加 --no-open 会让 dsh 尝试调用 xdg-open 并卡住
        assertTrue(CoreRegistry.DSH.launchCommand.contains("--no-open"))
        assertTrue(CoreRegistry.DSH.launchCommand.contains("127.0.0.1"))
    }

    @Test
    fun `注册表按 id 取用且不认识的核心返回 null`() {
        assertEquals(CoreRegistry.DSH, CoreRegistry.get("dsh"))
        assertNull(CoreRegistry.get("not-a-core"))
        assertFalse(CoreRegistry.has("not-a-core"))
    }
}
