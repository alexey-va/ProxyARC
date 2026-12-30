package ru.arc.core.modules

import ru.arc.ambient.AmbientBotsModule
import ru.arc.config.ConfigManager
import ru.arc.config.ProxyConfigs
import ru.arc.ai.AssistantModule
import ru.arc.core.ModuleRegistry
import ru.arc.core.PluginModule
import ru.arc.redis.RedisModuleConfig
import ru.arc.ops.ProxyOpsHttpModule
import ru.ruscrafting.votes.velocity.ProxyVotesModule
import ru.arc.channelsync.ChannelSyncModule
import ru.arc.telegram.TelegramModule
import ru.arc.portal.PortalBridgeModule
import ru.arc.velocity.IngressRole
import ru.arc.velocity.Velocity

/**
 * Safe hot-reload for configuration-backed modules that own replaceable runtime state.
 * Discord/JDA and Redis keep their process-bound connections until the next Velocity restart.
 */
object ProxyArcReload {
    private val modules: List<PluginModule> =
        listOf(
            LoggingModule,
            NetworkModule,
            MetricsModule,
            ru.arc.metrics.ProxyPlayerTelemetryModule,
            JoinMessageCatalogModule,
            TelegramModule,
            ChannelSyncModule,
            ru.arc.staff.StaffBridgeModule,
            AssistantModule,
            ProxyVotesModule,
            ProxyOpsHttpModule,
            PortalBridgeModule,
            AmbientBotsModule,
        )

    private fun activeModules(secondary: Boolean) = modules.filter { IngressRole.includes(it, secondary) }

    internal fun moduleNames(secondary: Boolean = IngressRole.secondary): List<String> =
        activeModules(secondary).map(PluginModule::name)

    fun reloadSupported(): ProxyArcReloadResult {
        ConfigManager.reloadAll()
        Velocity.config = ProxyConfigs.main()
        Velocity.eventsChatIsolation?.reload()
        Velocity.dataFolder?.let { dataFolder ->
            Velocity.serverName = RedisModuleConfig.load(dataFolder).serverName
        }

        val reloaded = mutableListOf<String>()
        val failed = mutableListOf<String>()
        activeModules(IngressRole.secondary).forEach { module ->
            if (ModuleRegistry.reload(module)) {
                reloaded += module.name
            } else {
                failed += module.name
            }
        }
        return ProxyArcReloadResult(reloaded = reloaded, failed = failed)
    }
}

data class ProxyArcReloadResult(
    val reloaded: List<String>,
    val failed: List<String>,
)
