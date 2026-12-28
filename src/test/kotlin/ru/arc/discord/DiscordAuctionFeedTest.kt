package ru.arc.discord

import com.google.gson.Gson
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.dv8tion.jda.api.EmbedBuilder
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import ru.arc.auction.AuctionItemDto
import ru.arc.auction.AuctionMessager
import ru.arc.config.ProxyConfigs
import ru.arc.velocity.Velocity
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class DiscordAuctionFeedTest : FreeSpec({
    val previousDataFolder = Velocity.dataFolder
    beforeSpec { Velocity.dataFolder = Files.createTempDirectory("auction-feed-runtime") }
    afterSpec { Velocity.dataFolder = previousDataFolder }

    "empty snapshot has an explicit explanation" {
        val fixture = AuctionFeedFixture()
        val embed = fixture.feed.buildAuctionEmbed(emptyList())
        embed.title shouldBe "Предметы на аукционе 0"
        embed.description shouldBe "Сейчас на аукционе нет активных лотов."
        embed.fields shouldBe emptyList()
        embed.footer shouldBe null
    }

    "small auctions keep their fields and row spacing while 20 to 25 lots fit without dividers" {
        val fixture = AuctionFeedFixture()
        for (size in listOf(1, 3, 4, 18, 19, 20, 25)) {
            val lots = List(size) { lot(it) }
            val embed = fixture.feed.buildAuctionEmbed(lots)
            embed.title shouldBe "Предметы на аукционе $size"
            embed.footer shouldBe null
            embed.fields.filter { it.isInline }.map { it.name?.trimEnd() } shouldBe lots.map { "2 x ${it.display}" }
            embed.fields.count { !it.isInline } shouldBe if (size <= 19) (size - 1) / 3 else 0
            embed.isSendable shouldBe true
        }
    }

    "large auctions fairly sample sellers in a stable order and retain the full count" {
        val fixture = AuctionFeedFixture()
        for (size in listOf(26, 48, 200, 237, 1_000, 1_003)) {
            val lots = List(size - 3) { lot(it) } +
                listOf(lot(4000, "Solo"), lot(5000, "Second"), lot(5001, "Second"))
            val original = lots.map { it.copy() }
            val embed = fixture.feed.buildAuctionEmbed(lots)
            embed.title shouldBe "Предметы на аукционе $size"
            embed.fields.size shouldBe MessageEmbed.MAX_FIELD_AMOUNT
            embed.fields.take(5).map { it.name?.trimEnd() } shouldBe
                listOf("2 x Lot 0", "2 x Lot 4000", "2 x Lot 5000", "2 x Lot 1", "2 x Lot 5001")
            embed.fields.map { it.name } shouldBe fixture.feed.buildAuctionEmbed(lots.reversed()).fields.map { it.name }
            embed.footer?.text shouldBe "Показано 25 из $size. Все лоты — в /ah."
            embed.isSendable shouldBe true
            lots shouldBe original
        }
    }

    "removing the previewed lots brings the rest of the snapshot back into view" {
        val fixture = AuctionFeedFixture()
        val bot = mockk<DiscordBot>()
        val cards = mutableListOf<MessageEmbed>()
        every { bot.updateAuctionItems(any()) } answers { cards += fixture.feed.buildAuctionEmbed(firstArg()) }
        val messager = AuctionMessager("partial", "all") { bot }
        val lots = List(48) { lot(it).copy(exist = true) }
        val gson = Gson()
        messager.consume("all", gson.toJson(lots), "spawn")
        val visible = cards.single().fields.map { it.name?.trimEnd() }.toSet()
        val (shown, hidden) = lots.partition { "2 x ${it.display}" in visible }
        shown.size shouldBe 25
        messager.map.size shouldBe 48
        messager.consume("partial", gson.toJson(shown.map { it.copy(exist = false) }), "spawn")
        messager.map.size shouldBe 23
        cards.last().fields.map { it.name?.trimEnd() }.toSet() shouldBe hidden.map { "2 x ${it.display}" }.toSet()
        cards.last().footer shouldBe null
    }

    "long Unicode fields respect both individual and combined limits without hiding another seller" {
        val fixture = AuctionFeedFixture()
        fixture.config.setString("auction.description", "%seller% %category%")
        val lots = List(12) {
            lot(it).copy(display = "🪵".repeat(300), category = "⚒️🪵".repeat(600))
        } + lot(400, "Solo")
        val embed = fixture.feed.buildAuctionEmbed(lots)
        val shown = embed.fields.size
        (shown in 2 until lots.size) shouldBe true
        embed.fields[1].value shouldBe "Solo"
        embed.fields.forEach { field ->
            val name = requireNotNull(field.name)
            val value = requireNotNull(field.value)
            (name.length <= MessageEmbed.TITLE_MAX_LENGTH) shouldBe true
            (value.length <= MessageEmbed.VALUE_MAX_LENGTH) shouldBe true
            String(name.toByteArray()) shouldBe name
            String(value.toByteArray()) shouldBe value
        }
        embed.footer?.text shouldBe "Показано $shown из 13. Все лоты — в /ah."
        (embed.length <= MessageEmbed.EMBED_MAX_LENGTH_BOT) shouldBe true
        embed.isSendable shouldBe true
    }

    "old and new titles identify the same auction card after the total changes" {
        val longLabel = "А".repeat(252)
        val titles = listOf(
            Triple("Лоты", "Лоты", "Лоты"),
            Triple("Лоты", "Лоты (48)", "Лоты"),
            Triple("$longLabel %amount%", "$longLabel 1", "Предметы на аукционе"),
        )
        for ((configured, title, label) in titles) {
            val fixture = AuctionFeedFixture()
            fixture.config.setString("auction.title", configured)
            val original = fixture.message("100", title = title)
            fixture.history(listOf(original))
            every { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()).submit() } returns
                CompletableFuture.completedFuture(original)
            fixture.feed.updateAuctionItems(List(200) { lot(it) })
            fixture.feed.updateAuctionItems(listOf(lot(101)))
            verify(exactly = 1) { fixture.channel.history.retrievePast(100).submit() }
            verify(exactly = 0) { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()) }
            verify(exactly = 1) {
                fixture.channel.editMessageEmbedsById("100", match<MessageEmbed> { it.title == "$label (200)" })
            }
            verify(exactly = 1) {
                fixture.channel.editMessageEmbedsById("100", match<MessageEmbed> { it.title == "$label (1)" })
            }
        }
    }

    "oversized configured text never drops the count or exceeds the empty card budget" {
        val fixture = AuctionFeedFixture()
        fixture.config.setString("auction.title", "🪵".repeat(200) + " %amount%")
        fixture.config.setString("auction.empty", "🪵".repeat(3_000))
        val empty = fixture.feed.buildAuctionEmbed(emptyList())
        empty.title!!.contains("0") shouldBe true
        (empty.description!!.length <= MessageEmbed.DESCRIPTION_MAX_LENGTH) shouldBe true
        empty.isSendable shouldBe true
        val full = fixture.feed.buildAuctionEmbed(List(200) { lot(it) })
        full.title!!.contains("200") shouldBe true
        full.isSendable shouldBe true
    }

    "timeout editing the existing card does not send a duplicate and next snapshot reconciles" {
        val fixture = AuctionFeedFixture()
        val original = fixture.message("100")
        fixture.history(listOf(fixture.message("200"), original, fixture.message("300", "human")))
        val edit = CompletableFuture<Message>()
        every { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()).submit() } returns edit

        fixture.feed.updateAuctionItems(emptyList())
        fixture.feed.updateAuctionItems(emptyList())
        verify(exactly = 1) { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()) }
        edit.completeExceptionally(SocketTimeoutException("Connect timed out"))
        verify(exactly = 0) { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()) }

        every { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()).submit() } returns
            CompletableFuture.completedFuture(original)
        fixture.feed.updateAuctionItems(emptyList())
        verify(exactly = 2) { fixture.channel.history.retrievePast(100).submit() }
        verify(exactly = 2) { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()) }
    }

    "concurrent initial snapshots create one card and retain the newest contents" {
        val fixture = AuctionFeedFixture()
        fixture.history(emptyList())
        val send = CompletableFuture<Message>()
        val original = fixture.message("100")
        every { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()).submit() } returns send
        every { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()).submit() } returns
            CompletableFuture.completedFuture(original)
        fixture.feed.updateAuctionItems(emptyList())
        fixture.feed.updateAuctionItems(listOf(AuctionItemDto(display = "Stone", amount = 1)))
        fixture.feed.updateAuctionItems(listOf(AuctionItemDto(display = "Diamond", amount = 2)))
        fixture.feed.buildAuctionEmbed(listOf(AuctionItemDto(display = "Diamond", amount = 2))).fields.size shouldBe 1
        send.complete(original)

        verify(exactly = 1) { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()) }
        verify(exactly = 1) {
            fixture.channel.editMessageEmbedsById("100", match<MessageEmbed> {
                it.fields.first().name!!.contains("Diamond")
            })
        }
    }

    "failed history lookup never assumes the channel is empty" {
        val fixture = AuctionFeedFixture()
        every { fixture.channel.history.retrievePast(100).submit() } returns
            CompletableFuture.failedFuture(SocketTimeoutException("timeout"))
        fixture.feed.updateAuctionItems(emptyList())
        verify(exactly = 0) { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()) }
    }

    "uncertain send is recovered from history without sending twice" {
        val fixture = AuctionFeedFixture()
        fixture.history(emptyList())
        every { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()).submit() } returns
            CompletableFuture.failedFuture(SocketTimeoutException("response lost"))
        fixture.feed.updateAuctionItems(emptyList())
        val original = fixture.message("100")
        fixture.history(listOf(original))
        every { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()).submit() } returns
            CompletableFuture.completedFuture(original)
        fixture.feed.updateAuctionItems(emptyList())
        verify(exactly = 1) { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()) }
        verify(exactly = 1) { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()) }
    }

    "transient auction failure retries one snapshot after bounded delay and recovers by editing history" {
        val fixture = AuctionFeedFixture()
        fixture.history(emptyList())
        val retryActions = mutableListOf<Runnable>()
        val retryDelays = mutableListOf<Long>()
        every {
            fixture.executor.schedule(any<Runnable>(), any<Long>(), TimeUnit.MILLISECONDS)
        } answers {
            retryActions += firstArg<Runnable>()
            retryDelays += secondArg<Long>()
            mockk<ScheduledFuture<*>>(relaxed = true)
        }
        every { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()).submit() } returns
            CompletableFuture.failedFuture(SocketTimeoutException("response lost"))

        fixture.feed.updateAuctionItems(emptyList())

        retryActions.size shouldBe 1
        retryDelays shouldBe listOf(2_000L)
        discordRetryDelayMs(99) shouldBe 60_000L

        fixture.feed.updateAuctionItems(listOf(AuctionItemDto(display = "Diamond", amount = 2)))
        retryActions.size shouldBe 1
        verify(exactly = 1) { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()) }

        val original = fixture.message("100")
        fixture.history(listOf(original))
        every { fixture.channel.editMessageEmbedsById("100", any<MessageEmbed>()).submit() } returns
            CompletableFuture.completedFuture(original)
        retryActions.single().run()

        verify(exactly = 1) { fixture.channel.sendMessageEmbeds(any<MessageEmbed>()) }
        verify(exactly = 1) {
            fixture.channel.editMessageEmbedsById("100", match<MessageEmbed> {
                it.fields.first().name!!.contains("Diamond")
            })
        }
    }
})

private fun lot(id: Int, seller: String = "Trader") =
    AuctionItemDto(uuid = id.toString(), display = "Lot $id", seller = seller, amount = 2, price = "125")

private class AuctionFeedFixture {
    val channel = mockk<TextChannel>(relaxed = true)
    private val jda = mockk<JDA>(relaxed = true)
    val executor = mockk<ScheduledExecutorService>()
    val config = ProxyConfigs.module(Files.createTempDirectory("auction-feed"), "discord.yml")
    val feed: DiscordFeedService

    init {
        every { channel.id } returns "auction"
        every { jda.selfUser.id } returns "bot"
        every { executor.execute(any()) } answers { firstArg<Runnable>().run() }
        val session = DiscordSession()
        session.activate(jda, DiscordChannels(null, null, channel, channel, channel, null))
        config.setString("auction.title", "Предметы на аукционе %amount%")
        feed = DiscordFeedService(session, config, config, executor)
    }

    fun message(id: String, author: String = "bot", title: String = "Предметы на аукционе 0"): Message = mockk<Message>().also {
        every { it.id } returns id
        every { it.idLong } returns id.toLong()
        every { it.author.id } returns author
        every { it.embeds } returns listOf(EmbedBuilder().setTitle(title).build())
    }

    fun history(messages: List<Message>) {
        every { channel.history.retrievePast(100).submit() } returns CompletableFuture.completedFuture(messages)
    }
}
