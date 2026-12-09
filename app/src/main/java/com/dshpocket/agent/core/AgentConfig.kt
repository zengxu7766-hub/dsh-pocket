package com.dshpocket.agent.core

/**
 * 把 App 内的设置翻译成容器里核心能用的东西：启动服务时的环境变量
 * （认证、省电模式开关）。模型与密钥由 DSH 网页版自己管理，App 不再注入。
 */
object AgentConfig {
    /** 启动服务时注入的环境变量。 */
    fun environment(
        settings: AppSettings,
        recipe: CoreRecipe = CoreRegistry.default(),
    ): Map<String, String> {
        val env = linkedMapOf<String, String>()

        when (recipe.authMode) {
            // 本机 127.0.0.1 对同机所有 App 开放：必须带口令，否则任何 App 都能驱动 agent
            AuthMode.BASIC -> if (settings.serverPassword.isNotBlank()) {
                env["OPENCODE_SERVER_PASSWORD"] = settings.serverPassword
                env["OPENCODE_SERVER_USERNAME"] = recipe.basicUser ?: "opencode"
            }
            // launch-token 核心：口令由服务自己生成，这里不需要（也没法）注入。
            AuthMode.LAUNCH_TOKEN, AuthMode.NONE -> Unit
        }

        // 各核心自己的开关（认不认识这些变量由核心决定，多传不会有害）。
        env["BROWSER"] = "/bin/true"
        if (recipe.id == "opencode") {
            env["OPENCODE_DISABLE_AUTOUPDATE"] = "1"
            env["OPENCODE_DISABLE_TERMINAL_TITLE"] = "1"
            if (settings.lowMemory) {
                env["OPENCODE_DISABLE_LSP_DOWNLOAD"] = "1"
                env["OPENCODE_DISABLE_PRUNE"] = "1"
            }
            if (settings.disableWatcher || settings.lowMemory) {
                env["OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER"] = "1"
            }
        }
        // dsh 的 home 固定到容器内路径，避免它按 XDG 默认值散落到别处；
        // 同时把代理类变量透传给它，手机网络下经常需要。
        if (recipe.id == "dsh") {
            env["DSH_HOME"] = "/root/.dsh"
            env["NO_COLOR"] = "1"
        }
        return env
    }
}
