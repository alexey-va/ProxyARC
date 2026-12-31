package ru.arc.ambient

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor.WHITE
import ru.arc.config.Config
import ru.arc.util.TextUtils
import java.nio.file.Files
import java.time.Instant
import kotlin.random.Random

class AmbientCastTest : FreeSpec({
    "the bundled cast is off, and enabling it loads ten personas and sixty literal lines" {
        withCatalog { config ->
            AmbientSettings.read(config) shouldBe null
            config.setBoolean("enabled", true)
            val settings = checkNotNull(AmbientSettings.read(config))
            settings.servers shouldBe setOf("spawn", "survival")
            settings.chatEnabled shouldBe false
            settings.visible shouldBe (2..4)
            settings.visibleByHour.isEmpty() shouldBe true
            settings.characters.map { it.id }.distinct().size shouldBe 10
            settings.characters.flatMap { it.lines }.distinct().size shouldBe 60
            settings.dialoguePercent shouldBe 25
            settings.dialogues.size shouldBe 30
            settings.dialogues.flatten().size shouldBe 78
            val texts = settings.characters.flatMap { it.lines } + settings.dialogues.flatten().map { it.text }
            texts.all { it == it.lowercase() && it.none { c -> c in ".,…" } } shouldBe true
            for (bot in settings.characters) {
                TextUtils.plain(bot.tabName).matches(Regex("[\uE5A1-\uE5A9] ${bot.name} {4}")) shouldBe true
                bot.profile.name shouldBe bot.name
                val chat = TextUtils.plain(bot.message("<red>привет"))
                chat.matches(Regex("\uE514 [\uE5A1-\uE5A9] ${bot.name} <red>привет")) shouldBe true
            }
        }
    }

    "without explicit chat opt-in the roster rotates for two days without a single message" {
        withCatalog { config ->
            config.setBoolean("enabled", true)
            config.removeKey("chat-enabled")
            val settings = checkNotNull(AmbientSettings.read(config))
            settings.chatEnabled shouldBe false
            val cast = AmbientCast(settings, Random(45))
            val seen = mutableSetOf<AmbientBot>()
            for (now in 0L..172800L step 5) {
                cast.advance(now, emptySet()) shouldBe null
                (cast.visible.size in settings.visible) shouldBe true
                seen.addAll(cast.visible)
            }
            seen shouldBe settings.characters.toSet()
        }
    }

    "match the ArcRanks titles and render custom labels literally" {
        val titles = listOf("Поселенец", "Крестьянин", "Горожанин", "Мастер", "Рыцарь", "Барон", "Граф", "Князь", "Цезарь")
        titles.forEachIndexed { index, rank ->
            val bot = AmbientBot("Frost", rank, emptyList())
            bot.tabName shouldBe Component.text(('\uE5A1' + index).toString(), WHITE)
                .append(Component.text(" Frost    ", WHITE))
            bot.tabOrder shouldBe index - titles.size
            TextUtils.plain(bot.message("тпа")) shouldBe "\uE514 ${'\uE5A1' + index} Frost тпа"
        }
        val artisan = AmbientBot("Frost", "Ремесленник", emptyList())
        TextUtils.plain(artisan.tabName) shouldBe "\uE5A4 Frost    "
        artisan.tabOrder shouldBe -6
        TextUtils.plain(artisan.message("тпа")) shouldBe "\uE514 \uE5A4 Frost тпа"
        val custom = AmbientBot("Frost", "<gold>ранг", emptyList())
        TextUtils.plain(custom.tabName) shouldBe "<gold>ранг Frost    "
        custom.tabOrder shouldBe -10
        TextUtils.plain(custom.message("а | б")) shouldBe "\uE514 <gold>ранг Frost а | б"
    }

    "reject collisions, out of range settings and empty or multiline speech before starting" {
        for ((key, value) in listOf(
            "characters.SUXAR9K.rank" to "Рыцарь", "max-visible" to 11,
            "chat-minutes" to listOf(0, 9), "rotation-minutes" to listOf(7, 6),
            "visible-by-hour-msk" to mapOf("18" to listOf(2, 4)),
            "visible-by-hour-msk" to mapOf("00" to listOf(2, 4), "24" to listOf(2, 3)),
            "visible-by-hour-msk" to mapOf("00" to listOf(2, 4), "8" to listOf(2, 3)),
            "visible-by-hour-msk" to mapOf("00" to listOf(1, 3)),
            "visible-by-hour-msk" to mapOf("00" to listOf(3, 5)),
            "visible-by-hour-msk" to mapOf("00" to listOf(4, 2)),
            "visible-by-hour-msk" to mapOf("00" to listOf(2)),
            "quiet-seconds" to -1, "servers" to emptyList<String>(),
            "characters.rikkoV.lines" to listOf("один", "два\nтри"),
            "characters.rikkoV.lines" to listOf("ага", "ага"),
            "dialogue-percent" to 101, "dialogue-percent" to "none",
            "dialogues.bad" to listOf("rikkoV: ага"),
            "dialogues.bad" to listOf("rikkoV: ага", "unknown: ладно"),
            "dialogues.bad" to listOf("rikkoV: ага", "rikkoV: ладно"),
            "dialogues.bad" to listOf("rikkoV: ага", "qNorth7: два\nтри"),
            "dialogues.bad" to listOf("rikkoV: ага", "qNorth7: "),
        )) {
            withCatalog { config ->
                config.setBoolean("enabled", true)
                config.setStructured(key, value)
                shouldThrow<IllegalArgumentException> { AmbientSettings.read(config) }
            }
        }
    }

    "Moscow time selects the correct band at startup, including midnight and unordered keys" {
        withCatalog { config ->
            config.setBoolean("enabled", true)
            config.setInt("min-visible", 3)
            config.setInt("max-visible", 9)
            config.setStructured("visible-by-hour-msk", mapOf(
                "18" to listOf(7, 9), "08" to listOf(4, 6), "00" to listOf(3, 5),
                "23" to listOf(5, 7), "12" to listOf(5, 7),
            ))
            val settings = checkNotNull(AmbientSettings.read(config))
            val midnight = Instant.parse("2026-12-30T21:00:00Z")
            for ((hour, expected) in listOf(
                -1 to 5..7, 0 to 3..5, 7 to 3..5, 8 to 4..6, 11 to 4..6,
                12 to 5..7, 17 to 5..7, 18 to 7..9, 22 to 7..9, 23 to 5..7, 24 to 3..5,
            )) {
                val cast = AmbientCast(settings, Random(45)) { midnight.plusSeconds(hour * 3600L) }
                cast.advance(0, emptySet(), hasAudience = false)
                cast.targetVisible shouldBe expected
                (cast.visible.size in expected) shouldBe true
            }
        }
    }

    "a wall clock jump never bulk-adds, bulk-removes or catches up missed rotations" {
        withCatalog { config ->
            config.setBoolean("enabled", true)
            val settings = checkNotNull(AmbientSettings.read(config)).copy(
                visible = 3..9, rotationMinutes = 1..1,
                visibleByHour = List(24) { if (it == 18) 7..9 else 3..5 },
            )
            var wall = Instant.parse("2026-12-31T14:59:59Z")
            val cast = AmbientCast(settings, Random(67)) { wall }
            fun advance(t: Long): Int {
                cast.advance(t, emptySet(), hasAudience = false) shouldBe null
                return cast.visible.size
            }
            val start = advance(0)
            wall = wall.plusSeconds(1)
            advance(59) shouldBe start
            var count = start
            var tick = 60L
            while (count < 7) {
                advance(tick) shouldBe count + 1
                count++
                tick += 60
            }
            wall = Instant.parse("2027-01-01T00:00:00Z")
            advance(7200) shouldBe 6
            advance(7200) shouldBe 6
            advance(7260) shouldBe 5
        }
    }

    "a scheduled decline at midnight leaves a conversation intact until the speakers can leave" {
        val settings = conversationSettings().copy(
            visible = 1..2, visibleByHour = List(24) { if (it == 23) 2..2 else 1..1 },
        )
        var elapsed = 0L
        val start = Instant.parse("2026-12-31T20:58:00Z")
        val cast = AmbientCast(settings, Random(8)) { start.plusSeconds(elapsed) }
        cast.advance(0, emptySet())
        val heard = (105L..150L step 5).mapNotNull {
            elapsed = it
            cast.advance(elapsed, emptySet())?.line?.text
        }
        heard shouldBe listOf("начало", "ответ", "конец")
        cast.targetVisible shouldBe (1..1)
        cast.visible.size shouldBe 2
        elapsed = 240
        cast.advance(elapsed, emptySet(), hasAudience = false)
        cast.visible.size shouldBe 1
    }

    "variable attendance changes one profile at a time without instantly reversing the previous change" {
        withCatalog { config ->
            config.setBoolean("enabled", true)
            val settings = checkNotNull(AmbientSettings.read(config)).copy(visible = 3..9, rotationMinutes = 1..11)
            val cast = AmbientCast(settings, Random(84))
            val sizes = mutableSetOf<Int>()
            val gaps = mutableSetOf<Long>()
            val arrivals = mutableSetOf<AmbientBot>()
            var before = emptyList<AmbientBot>()
            var lastChange: AmbientBot? = null
            var lastAt = 0L
            var nonFifo = false
            for (now in 0L..172800L step 5) {
                cast.advance(now, emptySet(), hasAudience = false) shouldBe null
                val current = cast.visible
                if (before == current) continue
                sizes += current.size
                if (before.isNotEmpty()) {
                    val joined = current - before.toSet()
                    val left = before - current.toSet()
                    val changed = (joined + left).single()
                    changed shouldNotBe lastChange
                    if (left.isNotEmpty() && changed !== before.first()) nonFifo = true
                    arrivals.addAll(joined)
                    gaps += now - lastAt
                    lastChange = changed
                }
                lastAt = now
                before = current.toList()
            }
            sizes shouldBe (3..9).toSet()
            arrivals shouldBe settings.characters.toSet()
            nonFifo shouldBe true
            gaps.all { it in 60L..660L } shouldBe true
            (gaps.min() < 120 && gaps.max() > 600) shouldBe true
        }
    }

    "a rotation during a conversation keeps both speakers through the last reply and a full chat interval" {
        val spare = AmbientBot("Extra", "Поселенец", listOf("тут", "ага"))
        val pair = conversationSettings()
        val settings = pair.copy(characters = pair.characters + spare, rotationMinutes = 2..2)
        val cast = AmbientCast(settings, Random(8))
        cast.advance(0, setOf("extra"))
        val heard = (105L..150L step 5).mapNotNull { cast.advance(it, emptySet())?.line?.text }
        heard shouldBe listOf("начало", "ответ", "конец")
        cast.visible.toSet() shouldBe pair.characters.toSet()
        cast.advance(160, emptySet(), hasAudience = false)
        cast.advance(240, emptySet(), hasAudience = false)
        (spare in cast.visible) shouldBe true
    }

    "recent speakers wait to leave but a real player can always take the name immediately" {
        val bot = testCharacter()
        val spare = AmbientBot("Spare", "Поселенец", listOf("один", "два"))
        val settings = testSettings(bot).copy(characters = listOf(bot, spare))
        val cast = AmbientCast(settings, Random(15))
        cast.advance(0, setOf("spare"))
        checkNotNull(cast.advance(100, emptySet())).line.speaker shouldBe bot
        cast.advance(120, emptySet()) shouldBe null
        cast.visible shouldBe listOf(bot)
        cast.advance(125, setOf(bot.name.lowercase())) shouldBe null
        cast.visible shouldBe listOf(spare)
    }

    "an accelerated day stays within limits, rotates profiles and gives the microphone to visible bots only" {
        withCatalog { config ->
            config.setBoolean("enabled", true)
            config.setBoolean("chat-enabled", true)
            config.setInt("dialogue-percent", 0)
            val cast = AmbientCast(checkNotNull(AmbientSettings.read(config)), Random(23))
            var previous: AmbientBot? = null
            val seen = mutableSetOf<AmbientBot>()
            val secondsOfMinute = mutableSetOf<Long>()
            var lastSpeech = 0L
            var lastRotation = 0L
            var old = emptyList<AmbientBot>()
            for (t in 0L..86400L step 5) {
                val speech = cast.advance(t, emptySet())
                val visible = cast.visible.toList()
                (visible.distinct().size in 2..4) shouldBe true
                if (old.isNotEmpty() && old != visible) {
                    (t - lastRotation in 360L..780L) shouldBe true
                    kotlin.math.abs(visible.size - old.size) shouldBe 1
                    lastRotation = t
                }
                old = visible
                if (speech != null) {
                    val (speaker, line) = speech.line
                    (t - lastSpeech in 60L..420L) shouldBe true
                    (speaker in visible && line in speaker.lines) shouldBe true
                    speaker shouldNotBe previous
                    previous = speaker
                    seen.add(speaker)
                    secondsOfMinute.add(t % 60)
                    lastSpeech = t
                }
            }
            seen.size shouldBe 10
            (secondsOfMinute.size > 1) shouldBe true
        }
    }

    "six rotating names average one line per three minutes and only visible participants can answer" {
        withCatalog { config ->
            config.setBoolean("enabled", true)
            config.setBoolean("chat-enabled", true)
            config.setInt("min-visible", 6)
            config.setInt("max-visible", 6)
            val settings = checkNotNull(AmbientSettings.read(config))
            val cast = AmbientCast(settings, Random(45))
            val seen = mutableSetOf<AmbientBot>()
            var lastStart = 0L
            var lastLine = 0L
            var previous: AmbientSpeech? = null
            val sizes = mutableSetOf<Int>()
            val gaps = mutableListOf<Long>()
            for (t in 0L..86400L step 5) {
                val speech = cast.advance(t, emptySet())
                cast.visible.distinct().size shouldBe 6
                seen.addAll(cast.visible)
                if (speech == null) continue
                gaps.add(t - lastLine)
                speech.lines.all { it.speaker in cast.visible } shouldBe true
                if (speech.previous == null) {
                    (t - lastStart in 60L..420L) shouldBe true
                    lastStart = t
                    sizes.add(speech.lines.size)
                } else {
                    speech.previous shouldBe previous
                    speech.index shouldBe (checkNotNull(previous).index + 1)
                    (t - lastLine in 10L..20L) shouldBe true
                }
                previous = speech
                lastLine = t
            }
            seen.size shouldBe 10
            sizes shouldBe setOf(1, 2, 3)
            (gaps.average() in 155.0..205.0) shouldBe true
            (gaps.min() <= 20 && gaps.max() >= 360) shouldBe true
        }
    }

    "a departure, player activity, a stalled timer or an empty audience cancels the rest of a dialogue" {
        val settings = conversationSettings()
        val actor = settings.characters.last().name.lowercase()
        for (scenario in listOf("leave", "chat", "stall", "idle")) {
            val cast = AmbientCast(settings, Random(4))
            cast.advance(0, emptySet()) shouldBe null
            checkNotNull(cast.advance(60, emptySet())).line.text shouldBe "начало"
            when (scenario) {
                "leave" -> cast.advance(65, setOf(actor)) shouldBe null
                "chat" -> cast.advance(75, emptySet(), lastChat = 61) shouldBe null
                "stall" -> cast.advance(90, emptySet()) shouldBe null
                "idle" -> cast.idle()
            }
            for (t in 90L..115L step 5) cast.advance(t, emptySet()) shouldBe null
        }
        val cast = AmbientCast(settings, Random(4))
        cast.advance(0, setOf(actor))
        checkNotNull(cast.advance(60, setOf(actor))).lines.size shouldBe 1
    }

    "one speaker exhausts their lines before recycling, pauses after idle and never catches up in a burst" {
        val bot = testCharacter()
        val cast = AmbientCast(testSettings(bot), Random(42))
        cast.advance(0, emptySet()) shouldBe null
        cast.advance(59, emptySet()) shouldBe null
        cast.advance(60, emptySet(), lastChat = 59) shouldBe null
        cast.advance(61, emptySet()) shouldBe null
        val lines = (2..7).map { checkNotNull(cast.advance(it * 60L, emptySet())).line.text }
        lines.take(3).toSet() shouldBe bot.lines.toSet()
        lines.drop(3).toSet() shouldBe bot.lines.toSet()
        lines.zipWithNext().any { it.first == it.second } shouldBe false
        cast.advance(6000, emptySet()) shouldNotBe null
        cast.advance(6000, emptySet()) shouldBe null
        cast.idle()
        cast.advance(8000, emptySet()) shouldBe null
        cast.advance(8060, setOf(bot.name.lowercase())) shouldBe null
        cast.visible.isEmpty() shouldBe true
    }
})

internal fun withCatalog(block: (Config) -> Unit) {
    val root = Files.createTempDirectory("ambient-catalog")
    try {
        block(Config(root, "modules/ambient-bots.yml"))
    } finally {
        root.toFile().deleteRecursively()
    }
}

internal fun testCharacter() = AmbientBot("TestKedr", "Крестьянин", listOf("раз", "два", "три"))
internal fun testSettings(bot: AmbientBot) =
    AmbientSettings(setOf("spawn", "survival"), 1..1, 2..2, 1..1, 20, listOf(bot), chatEnabled = true)

internal fun conversationSettings(): AmbientSettings {
    val a = testCharacter()
    val b = AmbientBot("TestOak", "Рыцарь", listOf("четыре", "пять"))
    return testSettings(a).copy(
        visible = 2..2, quietSeconds = 10, characters = listOf(a, b), dialoguePercent = 100,
        dialogues = listOf(listOf(AmbientLine(a, "начало"), AmbientLine(b, "ответ"), AmbientLine(a, "конец"))),
    )
}
