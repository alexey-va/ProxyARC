package ru.arc.rtp

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.TextColor
import ru.arc.Utils
import java.util.Locale

/** Only command names are translated. The allowlist and ARC protocol use the original selectors. */
internal object RtpWorldNames {
    const val SURVIVAL_SELECTOR = "survival"
    private const val BIOMES_ARGUMENT = "biomes"

    fun selector(raw: String): String =
        when (val argument = raw.trim().lowercase(Locale.ROOT)) {
            BIOMES_ARGUMENT -> SURVIVAL_SELECTOR
            else -> argument
        }

    fun english(selector: String): String = if (selector == SURVIVAL_SELECTOR) BIOMES_ARGUMENT else selector

    private val russian = mapOf("vanilla" to "ванила", "mining" to "добыча", SURVIVAL_SELECTOR to "биомы")

    fun choices(reason: String, allowedWorlds: List<String>): Component {
        val message = Component.text().append(Utils.mm("<white></white> <#FF9787>$reason"))
        val linkColor = TextColor.color(0x9DDCF5)
        for (world in allowedWorlds) {
            val argument = russian[world] ?: continue
            val command = "/ртп $argument"
            message.appendNewline().append(Component.text("  "))
                .append(Component.text(command, linkColor).clickEvent(ClickEvent.runCommand(command)))
        }
        return message.build()
    }
}
