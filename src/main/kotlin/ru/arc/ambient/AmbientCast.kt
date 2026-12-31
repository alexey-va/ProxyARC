package ru.arc.ambient

import com.velocitypowered.api.util.GameProfile
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor.WHITE
import ru.arc.chat.ExternalChatRenderer
import ru.arc.config.Config
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.random.Random

/** The profile is display-only, with an ID outside the offline-player namespace. */
internal class AmbientBot(val name: String, rank: String, val lines: List<String>) {
    val id: UUID = UUID.nameUUIDFromBytes("ProxyARC:ambient:${name.lowercase()}".toByteArray())
    val profile = GameProfile(id, name, emptyList())
    // Older catalogs use the former ArcRanks title for artisan.
    val rank = if (rank == "Ремесленник") "Мастер" else rank
    private val badge = Component.text(rankGlyphs[this.rank] ?: this.rank, WHITE)
    // TAB's clanless suffix is one space for the empty tag and three for right padding.
    val tabName: Component = badge.append(Component.text(" $name    ", WHITE))
    // Vanilla sorts descending. Unteamed entries at zero would precede TAB's player teams.
    val tabOrder: Int = rankGlyphs.keys.indexOf(this.rank) - rankGlyphs.size

    fun message(line: String): Component = chat.renderGlobal(name, badge, line)

    private companion object {
        val chat = ExternalChatRenderer()

        // ArcRanks lang/ru.yml titles and ItemsAdder arc/configs/rank_prefixes.yml.
        val rankGlyphs = mapOf(
            "Поселенец" to "\uE5A1", "Крестьянин" to "\uE5A2", "Горожанин" to "\uE5A3",
            "Мастер" to "\uE5A4", "Рыцарь" to "\uE5A5", "Барон" to "\uE5A6",
            "Граф" to "\uE5A7", "Князь" to "\uE5A8", "Цезарь" to "\uE5A9",
        )
    }
}

internal data class AmbientLine(val speaker: AmbientBot, val text: String)

/** Every delivery gets a fresh identity, even when the script is repeated. */
internal class AmbientSpeech(
    val lines: List<AmbientLine>,
    val index: Int = 0,
    val previous: AmbientSpeech? = null,
) {
    val line = lines[index]
}

internal data class AmbientSettings(
    val servers: Set<String>,
    val visible: IntRange,
    val rotationMinutes: IntRange,
    val chatMinutes: IntRange,
    val quietSeconds: Int,
    val characters: List<AmbientBot>,
    val dialoguePercent: Int = 0,
    val dialogues: List<List<AmbientLine>> = emptyList(),
    val visibleByHour: List<IntRange> = emptyList(),
    val chatEnabled: Boolean = false,
) {
    companion object {
        private val nickname = Regex("[A-Za-z0-9_]{3,16}")
        private val dialogueId = Regex("[A-Za-z0-9_-]{1,48}")

        private val hourKey = Regex("[01][0-9]|2[0-3]")

        private fun validText(text: String) = text.length in 1..100 && text.none(Char::isISOControl)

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
                require(lines.size in 2..128 && lines.all(::validText)) {
                    "Check $key.lines (2–128 distinct single-line messages)"
                }
                AmbientBot(name, rank, lines)
            }
            val min = config.intOrNull("min-visible") ?: 0
            val max = config.intOrNull("max-visible") ?: 0
            require(min in 1..max && max <= minOf(12, characters.size)) { "Check min-visible and max-visible" }
            fun range(key: String, allowed: IntRange): IntRange {
                val pair = config.stringList(key).map { it.toIntOrNull() ?: 0 }
                require(pair.size == 2 && pair[0] in allowed && pair[1] in pair[0]..allowed.last) { "Check $key" }
                return pair[0]..pair[1]
            }
            val schedule = "visible-by-hour-msk"
            val hourly = if (!config.exists(schedule)) emptyList() else {
                val starts = config.keys(schedule).associate { hour ->
                    require(hourKey.matches(hour)) { "Check $schedule hour: $hour" }
                    hour.toInt() to range("$schedule.$hour", min..max)
                }
                var current = requireNotNull(starts[0]) { "Missing $schedule.00" }
                List(24) { hour ->
                    current = starts[hour] ?: current
                    current
                }
            }
            val quiet = config.intOrNull("quiet-seconds") ?: 0
            require(quiet in 10..3600) { "Check quiet-seconds" }
            val percent = if (config.exists("dialogue-percent")) config.intOrNull("dialogue-percent") ?: -1 else 0
            require(percent in 0..100) { "Check dialogue-percent" }
            val ids = config.keys("dialogues")
            require(ids.size <= 128 && (percent == 0 || ids.isNotEmpty())) { "Check dialogues" }
            val byName = characters.associateBy { it.name }
            val dialogues = ids.map { id ->
                require(dialogueId.matches(id)) { "Invalid dialogue id" }
                val key = "dialogues.$id"
                val lines = config.stringList(key)
                require(lines.size in 2..3) { "Expected 2–3 lines in $key" }
                val script = lines.map { line ->
                    val speaker = requireNotNull(byName[line.substringBefore(": ")]) { "Unknown speaker in $key" }
                    val text = line.substringAfter(": ", "").trim()
                    require(validText(text)) { "Check text in $key" }
                    AmbientLine(speaker, text)
                }
                require(script.zipWithNext().all { (a, b) -> a.speaker !== b.speaker }) { "Alternate speakers in $key" }
                script
            }
            return AmbientSettings(
                servers, min..max, range("rotation-minutes", 1..1440), range("chat-minutes", 1..1440), quiet, characters,
                percent, dialogues, hourly,
                chatEnabled = config.booleanOrNull("chat-enabled") == true,
            )
        }
    }
}

/** Driven by elapsed seconds, once per proxy. A late refresh never replays missed messages. */
internal class AmbientCast(
    private val settings: AmbientSettings,
    private val random: Random = Random.Default,
    private val wallTime: () -> Instant = Instant::now,
) {
    private val moscow = ZoneId.of("Europe/Moscow")
    var targetVisible = settings.visible
        private set
    private val active = mutableListOf<AmbientBot>()
    val visible: List<AmbientBot> get() = active
    private var nextRotation = 0L
    private var lastChange: AmbientBot? = null
    private val stayUntil = mutableMapOf<AmbientBot, Long>()
    private var nextChat: Long? = null
    private var lastSpeaker: AmbientBot? = null
    private val remaining = mutableMapOf<AmbientBot, ArrayDeque<String>>()
    private val lastLine = mutableMapOf<AmbientBot, String>()
    private val lastPlayed = mutableMapOf<List<AmbientLine>, Long>()
    private var reply: AmbientSpeech? = null
    private var replyAt = 0L
    private var spokenAt = 0L

    fun idle() {
        active.clear()
        stayUntil.clear()
        lastChange = null
        nextChat = null
        reply = null
    }

    // Sample the duration in seconds so joins and messages don't align to whole minutes.
    private fun delaySeconds(minutes: IntRange): Long =
        random.nextLong(minutes.first * 60L, minutes.last * 60L + 1)

    // Avoid undoing the last arrival or departure when another choice exists.
    private fun List<AmbientBot>.pickChange(): AmbientBot? =
        if (size > 1) filterNot { it === lastChange }.random(random) else firstOrNull()

    private fun rotate(now: Long, available: List<AmbientBot>) {
        val leaving = active.filter { now >= (stayUntil[it] ?: Long.MIN_VALUE) }.pickChange()
        val arrival = available.pickChange()
        val canJoin = arrival != null && active.size < targetVisible.last
        when {
            leaving != null && active.size > targetVisible.first && (!canJoin || random.nextBoolean()) -> {
                active.remove(leaving)
                lastChange = leaving
            }
            canJoin -> {
                active.add(arrival)
                lastChange = arrival
            }
            // Only a fixed-size roster can require a simultaneous swap.
            targetVisible.first == targetVisible.last && leaving != null && arrival != null -> {
                active.remove(leaving)
                active.add(arrival)
                lastChange = leaving
            }
        }
    }

    fun advance(now: Long, occupied: Set<String>, lastChat: Long? = null, hasAudience: Boolean = true): AmbientSpeech? {
        active.removeAll { it.name.lowercase() in occupied }
        val starting = active.isEmpty()
        // Only a collision below the global floor needs immediate backfill. A new time
        // band takes effect one arrival or departure at a time on the existing timer.
        if (starting || active.size < settings.visible.first || now >= nextRotation) {
            targetVisible = if (settings.visibleByHour.isEmpty()) {
                settings.visible
            } else {
                settings.visibleByHour[wallTime().atZone(moscow).hour]
            }
            val available = settings.characters.filter {
                it !in active && it.name.lowercase() !in occupied
            }
            if (starting) {
                active.addAll(available.shuffled(random).take(targetVisible.random(random)))
                nextChat = null
                reply = null
            } else if (active.size < settings.visible.first) {
                active.addAll(available.shuffled(random).take(settings.visible.first - active.size))
            } else {
                rotate(now, available)
            }
            nextRotation = now + delaySeconds(settings.rotationMinutes)
        }
        // Rotation and presence stay active even when the cast is silent.
        if (!settings.chatEnabled || !hasAudience || active.isEmpty()) {
            nextChat = null
            reply = null
            return null
        }
        val due = nextChat
        if (due == null) {
            nextChat = now + delaySeconds(settings.chatMinutes)
            return null
        }
        val pending = reply
        if (pending != null) {
            when {
                lastChat != null && lastChat >= spokenAt -> reply = null
                pending.lines.any { it.speaker !in active } || now > replyAt + 5 -> reply = null
                now >= replyAt -> return speak(pending, now)
                else -> return null
            }
        }
        if (now < due) return null
        nextChat = now + delaySeconds(settings.chatMinutes)
        if (lastChat != null && now - lastChat < settings.quietSeconds) return null
        if (settings.dialoguePercent > 0 && random.nextInt(100) < settings.dialoguePercent) {
            val script = settings.dialogues
                .filter { it.first().speaker !== lastSpeaker && it.all { line -> line.speaker in active } }
                .shuffled(random)
                .minByOrNull { lastPlayed[it] ?: Long.MIN_VALUE }
            if (script != null) {
                lastPlayed[script] = now
                return speak(AmbientSpeech(script), now)
            }
        }
        val speaker = active.filterNot { it === lastSpeaker }.randomOrNull(random) ?: active.first()
        val deck = remaining.getOrPut(speaker) { ArrayDeque() }
        if (deck.isEmpty()) {
            deck.addAll(speaker.lines.shuffled(random))
            if (deck.first() == lastLine[speaker]) deck.addLast(deck.removeFirst())
        }
        val line = deck.removeFirst()
        lastLine[speaker] = line
        return speak(AmbientSpeech(listOf(AmbientLine(speaker, line))), now)
    }

    private fun speak(speech: AmbientSpeech, now: Long): AmbientSpeech {
        lastSpeaker = speech.line.speaker
        spokenAt = now
        // Keep the entire conversation in TAB for one full chat interval after the last line.
        // A real name collision still removes the profile immediately in advance().
        val until = now + settings.chatMinutes.last * 60L
        for (line in speech.lines) stayUntil[line.speaker] = until
        reply = if (speech.index < speech.lines.lastIndex) {
            replyAt = now + 5L * random.nextInt(2, 5)
            AmbientSpeech(speech.lines, speech.index + 1, speech)
        } else null
        return speech
    }
}
