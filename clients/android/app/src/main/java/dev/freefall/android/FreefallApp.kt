package dev.freefall.android

import android.app.Application
import dev.freefall.android.agent.AgentService
import dev.freefall.android.agent.Controller
import dev.freefall.android.brain.Brain
import dev.freefall.android.data.Secrets
import dev.freefall.android.data.Settings

class FreefallApp : Application() {
    lateinit var settings: Settings
        private set
    lateinit var secrets: Secrets
        private set
    lateinit var brain: Brain
        private set
    lateinit var controller: Controller
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = Settings(this)
        secrets = Secrets(this)
        brain = Brain(this, settings, secrets)
        controller = Controller(this)
    }

    fun agentConnected(service: AgentService) = controller.attachAgent(service)
    fun agentDisconnected() = controller.detachAgent()

    companion object {
        private lateinit var instance: FreefallApp
        fun get(): FreefallApp = instance
    }
}
