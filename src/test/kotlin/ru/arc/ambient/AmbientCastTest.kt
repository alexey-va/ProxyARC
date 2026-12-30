package ru.arc.ambient

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import ru.arc.config.Config
import ru.arc.util.TextUtils
import java.nio.file.Files
import kotlin.random.Random

class AmbientCastTest : FreeSpec({
    "the bundled cast is off, and enabling it loads ten labelled personas and sixty literal lines" {
        withCatalog { config ->
            AmbientSettings.read(config) shouldBe null
            config.setBoolean("enabled", true)
            val settings = checkNotNull(AmbientSettings.read(config))
            settings.servers shouldBe setOf("spawn", "survival")
            settings.visible shouldBe (2..4)
            settings.characters.map { it.id }.distinct().size shouldBe 10
            settings.characters.flatMap { it.lines }.distinct().size shouldBe 60
            for (bot in settings.characters) {
                TextUtils.plain(bot.tabName) shouldBe "[бот] ${bot.rank} ${bot.name}"
                bot.profile.name.startsWith("Bot_") shouldBe true
                bot.profile.name shouldNotBe bot.name
                val chat = bot.message("<red>привет")
                TextUtils.plain(chat) shouldBe "[бот] ${bot.name} › <red>привет"
                chat.children().first().hoverEvent()?.value() shouldBe bot.tabName
            }
        }
    }

    "reject collisions, out of range settings and empty or multiline speech before starting" {
        for ((key, value) in listOf(
            "characters.SUXAR9K.rank" to "Рыцарь", "max-visible" to 11,
            "chat-minutes" to listOf(0, 9), "rotation-minutes" to listOf(7, 6),
            "quiet-seconds" to -1, "servers" to emptyList<String>(),
            "characters.rikkoV.lines" to listOf("один", "два\nтри"),
            "characters.rikkoV.lines" to listOf("ага", "ага"),
        )) {
            withCatalog { config ->
                config.setBoolean("enabled", true)
                config.setStructured(key, value)
                shouldThrow<IllegalArgumentException> { AmbientSettings.read(config) }
            }
        }
    }

    "an accelerated day stays within limits, rotates profiles and gives the microphone to visible bots only" {
        withCatalog { config ->
            config.setBoolean("enabled", true)
            val cast = AmbientCast(checkNotNull(AmbientSettings.read(config)), Random(23))
            var previous: AmbientBot? = null
            val seen = mutableSetOf<AmbientBot>()
            val secondsOfMinute = mutableSetOf<Long>()
            var lastSpeech = 0L
            var lastRotation = 0L
            var old = emptyList<AmbientBot>()
            for (t in 0L..86400L step 5) {
                val speech = cast.advance(t, emptySet(), true)
                val visible = cast.visible.toList()
                (visible.distinct().size in 2..4) shouldBe true
                if (old.isNotEmpty() && old != visible) {
                    (t - lastRotation in 360L..780L) shouldBe true
                    kotlin.math.abs(visible.size - old.size) shouldBe 1
                    lastRotation = t
                }
                old = visible
                if (speech != null) {
                    val (speaker, line) = speech
                    (t - lastSpeech in 540L..1020L) shouldBe true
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

    "one speaker exhausts their lines before recycling, pauses after idle and never catches up in a burst" {
        val bot = testCharacter()
        val cast = AmbientCast(testSettings(bot), Random(42))
        cast.advance(0, emptySet(), true) shouldBe null
        cast.advance(59, emptySet(), true) shouldBe null
        cast.advance(60, emptySet(), false) shouldBe null
        cast.advance(61, emptySet(), true) shouldBe null
        val lines = (2..7).map { checkNotNull(cast.advance(it * 60L, emptySet(), true)).second }
        lines.take(3).toSet() shouldBe bot.lines.toSet()
        lines.drop(3).toSet() shouldBe bot.lines.toSet()
        lines.zipWithNext().any { it.first == it.second } shouldBe false
        cast.advance(6000, emptySet(), true) shouldNotBe null
        cast.advance(6000, emptySet(), true) shouldBe null
        cast.idle()
        cast.advance(8000, emptySet(), true) shouldBe null
        cast.advance(8060, setOf(bot.name.lowercase()), true) shouldBe null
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
    AmbientSettings(setOf("spawn", "survival"), 1..1, 2..2, 1..1, 20, listOf(bot))
