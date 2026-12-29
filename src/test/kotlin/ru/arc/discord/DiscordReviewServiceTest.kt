package ru.arc.discord

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.dv8tion.jda.api.EmbedBuilder
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.tree.MessageComponentTree
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.PermissionOverride
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent
import net.dv8tion.jda.api.interactions.InteractionHook
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction
import net.dv8tion.jda.api.requests.restaction.MessageEditAction
import net.dv8tion.jda.api.utils.messages.MessageCreateData
import net.dv8tion.jda.api.utils.messages.MessageEditData
import ru.arc.ops.DiscordMessageMutation
import ru.arc.ops.DiscordMessageMutationRequest
import java.util.EnumSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class DiscordReviewServiceTest : FreeSpec({
    "create and replace write only the private ticket, replacement requires the expected version" {
        val f = ReviewFixture()
        val draft = f.create()
        draft["revision"] shouldBe 1
        draft["destinationChannelId"] shouldBe NEWS
        f.public.size shouldBe 0
        val old = f.pending()
        f.revise(1)["revision"] shouldBe 2
        f.pending().revision shouldBe 2
        (f.pending().token == old.token) shouldBe false
        shouldThrow<CompletionException> { f.revise(1) }
        f.public.size shouldBe 0
        f.click("ok", displayed = old)
        f.public.size shouldBe 0
        f.click("ok")
        f.public.single().content shouldBe "После редактирования"
        f.public.single().embeds.single().title shouldBe "Ледяная площадь"
        f.public.single().components.size shouldBe 0
        f.receipts.size shouldBe 2
    }

    "a role, forwarded message, webhook, wrong channel or changed ownership cannot approve" {
        val f = ReviewFixture()
        f.create()
        f.click("ok", actor = WRONG)
        f.click("ok", channelId = NEWS)
        f.click("ok", author = WRONG)
        f.click("ok", webhook = true)
        f.click("ok", guildId = WRONG)
        f.click("ok", guildOwner = WRONG)
        f.public.size shouldBe 0
        f.receipts.size shouldBe 0
        verify(exactly = 0) { f.inbox.retrieveMessageById(any<String>()) }
    }

    "approval consumes the ticket before publication and a second click cannot replay after restart" {
        val f = ReviewFixture()
        f.create()
        val version = f.pending()
        f.holdClaim = true
        f.click("ok")
        f.public.size shouldBe 0
        f.click("ok", displayed = version)
        f.public.size shouldBe 0
        f.claim.complete(f.ticket)
        f.public.size shouldBe 1
        f.restart()
        f.click("ok", displayed = version)
        f.public.size shouldBe 1
        f.public.single().content shouldBe "Зима"
        f.receipts.size shouldBe 2
        shouldThrow<CompletionException> { f.revise(1) }
    }

    "cancel is final, even after reloading the bot" {
        val f = ReviewFixture()
        f.create()
        val version = f.pending()
        f.click("cancel")
        f.restart()
        f.click("ok", displayed = version)
        f.public.size shouldBe 0
        f.receipts.size shouldBe 1
    }

    "an uncertain send never leaves active approval buttons" {
        val f = ReviewFixture()
        f.create()
        val version = f.pending()
        f.sendFailure = true
        f.click("ok")
        ReviewVersion.pending(f.ticket) shouldBe null
        f.restart()
        f.click("ok", displayed = version)
        f.public.size shouldBe 1
        f.receipts.size shouldBe 2
    }

    "a failed claim, revoked route or public inbox cannot leak a draft" {
        val f = ReviewFixture()
        f.create()
        f.writesAllowed = false
        f.click("ok")
        f.public.size shouldBe 0
        f.writesAllowed = true
        f.holdClaim = true
        f.click("ok")
        f.claim.completeExceptionally(IllegalStateException("unknown response"))
        f.public.size shouldBe 0
        every { f.inbox.permissionOverrides } returns emptyList()
        shouldThrow<IllegalArgumentException> { f.create() }
        val fresh = ReviewFixture()
        shouldThrow<IllegalArgumentException> { fresh.create(WRONG) }
        shouldThrow<IllegalArgumentException> { fresh.create(NEWS, WRONG) }
    }
})

private const val GUILD = "205000000000000000"
private const val INBOX = "205000000000000001"
private const val OWNER = "205000000000000002"
private const val NEWS = "205000000000000003"
private const val TICKET = "205000000000000004"
private const val BOT = "205000000000000005"
private const val WRONG = "205000000000000006"

private class ReviewFixture {
    val inbox = mockk<TextChannel>()
    private val guild = mockk<Guild>()
    private val news = mockk<NewsChannel>()
    private val jda = mockk<JDA>()
    val ticket = message()
    val receipts = mutableListOf<ActionRow>()
    val public = mutableListOf<MessageCreateData>()
    val claim = CompletableFuture<Message>()
    var holdClaim = false
    var sendFailure = false
    var writesAllowed = true
    private val embed = EmbedBuilder().setTitle("Ледяная площадь").setDescription("Шесть ёлок").build()
    private lateinit var service: DiscordReviewService

    fun restart() {
        service = DiscordReviewService(DiscordReviewPolicy(GUILD, INBOX, OWNER, setOf(NEWS)), { jda }, { writesAllowed })
    }

    private fun message(author: String = BOT, webhook: Boolean = false): Message {
        val m = mockk<Message>()
        every { m.author.id } returns author
        every { m.isWebhookMessage } returns webhook
        every { m.id } returns TICKET
        every { m.channelId } returns INBOX
        every { m.guildId } returns GUILD
        every { m.jumpUrl } returns "https://discord.com/channels/$GUILD/$INBOX/$TICKET"
        return m
    }

    init {
        restart()
        every { guild.id } returns GUILD
        every { guild.ownerId } returns OWNER
        every { jda.selfUser.id } returns BOT
        every { jda.getTextChannelById(INBOX) } returns inbox
        every { jda.getGuildChannelById(NEWS) } returns news
        every { inbox.id } returns INBOX
        every { inbox.guild } returns guild
        every { inbox.jda } returns jda
        every { inbox.canTalk() } returns true
        val hidden = mockk<PermissionOverride>()
        every { hidden.id } returns GUILD
        every { hidden.denied } returns EnumSet.of(Permission.VIEW_CHANNEL)
        every { hidden.allowed } returns EnumSet.noneOf(Permission::class.java)
        every { inbox.permissionOverrides } returns listOf(hidden)
        every { news.id } returns NEWS
        every { news.name } returns "новости"
        every { news.guild } returns guild
        every { news.canTalk() } returns true
        every { inbox.retrieveMessageById(TICKET).submit() } answers { CompletableFuture.completedFuture(ticket) }
        val posted = mockk<Message>()
        every { posted.id } returns "205000000000010022"
        every { posted.jumpUrl } returns "https://discord.com/channels/$GUILD/$NEWS/205000000000010022"
        val send = mockk<MessageCreateAction>()
        every { send.setAllowedMentions(emptySet()) } returns send
        every { send.setNonce(TICKET) } returns send
        every { send.submit() } answers {
            if (sendFailure) CompletableFuture.failedFuture(IllegalStateException("lost response")) else CompletableFuture.completedFuture(posted)
        }
        every { news.sendMessage(any<MessageCreateData>()) } answers { public.add(firstArg()); send }
        val create = mockk<MessageCreateAction>()
        every { create.setAllowedMentions(emptySet()) } returns create
        every { create.submit() } returns CompletableFuture.completedFuture(ticket)
        every { inbox.sendMessage(any<MessageCreateData>()) } answers {
            val data = firstArg<MessageCreateData>()
            val tree = MessageComponentTree.of(data.components)
            every { ticket.componentTree } returns tree
            every { ticket.contentRaw } returns data.content
            every { ticket.embeds } returns data.embeds
            create
        }
        val edit = mockk<MessageEditAction>()
        every { edit.setAllowedMentions(emptySet()) } returns edit
        every { edit.submit() } returns CompletableFuture.completedFuture(ticket)
        every { ticket.editMessage(any<MessageEditData>()) } answers {
            val data = firstArg<MessageEditData>()
            val tree = MessageComponentTree.of(data.components)
            every { ticket.componentTree } returns tree
            every { ticket.contentRaw } returns data.content.orEmpty()
            every { ticket.embeds } returns data.embeds
            edit
        }
        val receipt = mockk<MessageEditAction>()
        every { receipt.submit() } answers {
            if (holdClaim && receipts.size == 1) claim else CompletableFuture.completedFuture(ticket)
        }
        every { ticket.editMessageComponents(any<ActionRow>()) } answers {
            val row = firstArg<Array<*>>().single() as ActionRow
            receipts.add(row)
            val tree = MessageComponentTree.of(row)
            every { ticket.componentTree } returns tree
            receipt
        }
    }

    fun create(destination: String = NEWS, source: String = INBOX) =
        service.stage(
            DiscordMessageMutationRequest(DiscordMessageMutation.REVIEW, source, destinationChannelId = destination),
            ReviewBody("Зима", listOf(embed)),
        ).join()

    fun revise(revision: Int) =
        service.stage(
            DiscordMessageMutationRequest(
                DiscordMessageMutation.REVISE, INBOX, TICKET, destinationChannelId = NEWS, expectedRevision = revision,
            ),
            ReviewBody("После редактирования", listOf(embed)),
        ).join()

    fun pending() = requireNotNull(ReviewVersion.pending(ticket))

    fun click(
        action: String,
        actor: String = OWNER,
        channelId: String = INBOX,
        author: String = BOT,
        webhook: Boolean = false,
        guildId: String = GUILD,
        guildOwner: String = OWNER,
        displayed: ReviewVersion = pending(),
    ) {
        val event = mockk<ButtonInteractionEvent>(relaxed = true)
        val snapshot = message(author, webhook)
        val tree = MessageComponentTree.of(displayed.controls(GUILD, "новости"))
        every { snapshot.componentTree } returns tree
        every { event.componentId } returns displayed.id(action)
        every { event.message } returns snapshot
        every { event.messageId } returns TICKET
        every { event.guild?.id } returns guildId
        every { event.guild?.ownerId } returns guildOwner
        every { event.user.id } returns actor
        every { event.user.isBot } returns false
        every { event.channelId } returns channelId
        val hook = mockk<InteractionHook>(relaxed = true)
        every { event.deferReply(true).submit() } returns CompletableFuture.completedFuture(hook)
        every { hook.editOriginal(any<String>()).submit() } returns CompletableFuture.completedFuture(snapshot)
        service.onButtonInteraction(event)
    }
}
