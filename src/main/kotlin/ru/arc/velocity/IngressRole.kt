package ru.arc.velocity

import ru.arc.ai.AssistantModule
import ru.arc.channelsync.ChannelSyncModule
import ru.arc.config.ProxyConfigs
import ru.arc.core.PluginModule
import ru.arc.discord.DiscordModule
import ru.arc.portal.PortalBridgeModule
import ru.arc.staff.StaffBridgeModule
import ru.arc.telegram.TelegramModule
import ru.ruscrafting.votes.velocity.ProxyVotesModule
import java.nio.file.Path

/** One process owns the external consumers. Changing role requires a full restart. */
internal object IngressRole {
    @Volatile
    var role = "standalone"
        private set
    val secondary get() = role == "secondary"
    val parallel get() = role != "standalone"

    fun load(root: Path) {
        val configured = ProxyConfigs.module(root, "ingress.yml").stringOrNull("role")?.trim()
        check(configured == "standalone" || configured == "primary" || configured == "secondary") {
            "Expected standalone, primary or secondary in modules/ingress.yml"
        }
        role = configured
    }

    fun includes(module: PluginModule, secondary: Boolean = this.secondary): Boolean =
        !secondary || when (module) {
            DiscordModule, TelegramModule, ChannelSyncModule, StaffBridgeModule,
            AssistantModule, ProxyVotesModule, PortalBridgeModule -> false
            else -> true
        }
}
