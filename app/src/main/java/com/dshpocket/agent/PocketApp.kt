package com.dshpocket.agent

import android.app.Application
import com.dshpocket.agent.core.BaseEngine
import com.dshpocket.agent.i18n.I18n
import com.dshpocket.agent.service.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class BaseApp : Application() {

    lateinit var engine: BaseEngine
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 让 Service / 通知等非 Compose 代码在设置读出来之前也有合理的语言
        I18n.mode = I18n.systemLanguage()
        engine = BaseEngine(this)
        Notifications.ensureChannels(this)
        scope.launch { engine.initialize() }
    }

    companion object {
        lateinit var instance: BaseApp
            private set
    }
}
