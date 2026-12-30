package ru.arc.ambient

import com.velocitypowered.api.util.GameProfile
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor.GRAY
import net.kyori.adventure.text.format.TextColor
import ru.arc.config.Config
import java.util.UUID
import kotlin.random.Random

/** Display-only identity. Never use an offline-player UUID or a player's name for tab completion. */
internal class AmbientBot(val name: String, val rank: String, val lines: List<String>) {
    val id: UUID = UUID.nameUUIDFromBytes("ProxyARC:ambient:${name.lowercase()}".toByteArray())
    val profile = GameProfile(id, "Bot_${id.toString().take(8)}", emptyList())
    private val marker = Component.text("[бот] ", GRAY)
    private val nickname = Component.text(name, TextColor.color(0x72B8E6))
    val tabName: Component = marker.append(Component.text("$rank ", TextColor.color(0xE6C687))).append(nickname)

    fun message(line: String): Component = marker.append(nickname.hoverEvent(tabName))
        .append(Component.text(" › ", GRAY))
        .append(Component.text(line, TextColor.color(0xCFE7FF)))
}

internal data class AmbientSettings(
    val servers: Set<String>,
    val visible: IntRange,
    val rotationMinutes: IntRange,
    val chatMinutes: IntRange,
    val quietSeconds: Int,
    val characters: List<AmbientBot>,
) {
    companion object {
        private val nickname = Regex("[A-Za-z0-9_]{3,16}")

        fun read(config: Config): AmbientSettings? {
            if (config.booleanOrNull("enabled") != true) return null
            val servers = config.stringList("servers").map { it.trim().lowercase() }.toSet()
            require(servers.isNotEmpty() && servers.none(String::isBlank)) { "Check servers" }
            val names = config.keys("characters")
            require(names.size in 1..64 && names.map { it.lowercase() }.distinct().size == names.size) {
                "Expected 1–64 distinct character names"
            }
            val characters = names.map { name ->
                require(nickname.matches(name)) { "Invalid character nickname" }
                val key = "characters.$name"
                val rank = config.stringOrNull("$key.rank").orEmpty().trim()
                val lines = config.stringList("$key.lines").map(String::trim).distinct()
                require(rank.length in 1..24 && rank.none(Char::isISOControl)) { "Check $key.rank" }
                require(lines.size in 2..128 && lines.all { line ->
                    line.length in 1..100 && line.none(Char::isISOControl)
                }) { "Check $key.lines (2–128 distinct single-line messages)" }
                AmbientBot(name, rank, lines)
            }
            val min = config.intOrNull("min-visible") ?: 0
            val max = config.intOrNull("max-visible") ?: 0
            require(min in 1..max && max <= minOf(12, characters.size)) { "Check min-visible and max-visible" }
            fun minutes(key: String): IntRange {
                val pair = config.stringList(key).map { it.toIntOrNull() ?: 0 }
                require(pair.size == 2 && pair[0] in 1..pair[1] && pair[1] <= 1440) { "Check $key (minutes)" }
                return pair[0]..pair[1]
            }
            val quiet = config.intOrNull("quiet-seconds") ?: 0
            require(quiet in 10..3600) { "Check quiet-seconds" }
            return AmbientSettings(servers, min..max, minutes("rotation-minutes"), minutes("chat-minutes"), quiet, characters)
        }
    }
}

/** Driven by elapsed seconds, once per proxy. A late refresh never replays missed messages. */
internal class AmbientCast(private val settings: AmbientSettings, private val random: Random = Random.Default) {
    private val active = mutableListOf<AmbientBot>()
    val visible: List<AmbientBot> get() = active
    private var nextRotation = 0L
    private var nextChat = 0L
    private var lastSpeaker: AmbientBot? = null
    private val remaining = mutableMapOf<AmbientBot, ArrayDeque<String>>()
    private val lastLine = mutableMapOf<AmbientBot, String>()

    fun idle() = active.clear()

    // Sample the duration in seconds so joins and messages don't align to whole minutes.
    private fun delaySeconds(minutes: IntRange): Long =
        random.nextLong(minutes.first * 60L, minutes.last * 60L + 1)

    fun advance(now: Long, occupied: Set<String>, quiet: Boolean): Pair<AmbientBot, String>? {
        active.removeAll { it.name.lowercase() in occupied || it.profile.name.lowercase() in occupied }
        val starting = active.isEmpty()
        if (starting || active.size < settings.visible.first || now >= nextRotation) {
            val available = settings.characters.filter {
                it !in active && it.name.lowercase() !in occupied && it.profile.name.lowercase() !in occupied
            }
            if (starting) {
                active.addAll(available.shuffled(random).take(settings.visible.random(random)))
                nextChat = now + delaySeconds(settings.chatMinutes)
            } else if (active.size < settings.visible.first) {
                active.addAll(available.shuffled(random).take(settings.visible.first - active.size))
            } else {
                val canLeave = active.size > settings.visible.first
                val canJoin = active.size < settings.visible.last && available.isNotEmpty()
                when {
                    canLeave && (!canJoin || random.nextBoolean()) -> active.removeAt(0)
                    canJoin -> active.add(available.random(random))
                    available.isNotEmpty() -> {
                        active.removeAt(0)
                        active.add(available.random(random))
                    }
                }
            }
            nextRotation = now + delaySeconds(settings.rotationMinutes)
        }
        if (active.isEmpty() || now < nextChat) return null
        nextChat = now + delaySeconds(settings.chatMinutes)
        if (!quiet) return null
        val speaker = active.filterNot { it === lastSpeaker }.randomOrNull(random) ?: active.first()
        lastSpeaker = speaker
        val deck = remaining.getOrPut(speaker) { ArrayDeque() }
        if (deck.isEmpty()) {
            deck.addAll(speaker.lines.shuffled(random))
            if (deck.first() == lastLine[speaker]) deck.addLast(deck.removeFirst())
        }
        val line = deck.removeFirst()
        lastLine[speaker] = line
        return speaker to line
    }
}
