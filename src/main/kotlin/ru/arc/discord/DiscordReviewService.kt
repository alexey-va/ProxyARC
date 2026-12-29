package ru.arc.discord

import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.buttons.Button
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder
import org.slf4j.LoggerFactory
import ru.arc.ops.DiscordMessageMutation
import ru.arc.ops.DiscordMessageMutationRequest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * One active gateway owns the inbox. Fetch the ticket under a per-message reservation, including after
 * reconnect. Consume all buttons in Discord *before* public I/O. A lost send response must never
 * turn into an automatic resend, even if the proxy restarts or the final receipt cannot be edited.
 */
internal class DiscordReviewService(
    private val policy: DiscordReviewPolicy,
    private val jda: () -> JDA?,
    private val mayWrite: (String) -> Boolean,
) : ListenerAdapter() {
    private val busy = ConcurrentHashMap.newKeySet<String>()

    fun owns(channelId: String): Boolean = channelId == policy.channelId

    private fun inbox(): TextChannel {
        val channel = requireNotNull(jda()?.getTextChannelById(policy.channelId)) { "review inbox unavailable" }
        require(channel.guild.id == policy.guildId && channel.guild.ownerId == policy.ownerId)
        require(channel.canTalk() && mayWrite(channel.id))
        val rules = channel.permissionOverrides
        require(rules.any { it.id == policy.guildId && Permission.VIEW_CHANNEL in it.denied })
        require(rules.none { Permission.VIEW_CHANNEL in it.allowed && it.id != policy.ownerId && it.id != channel.jda.selfUser.id })
        return channel
    }

    private fun target(id: String): GuildMessageChannel {
        require(id in policy.destinations && mayWrite(id)) { "review destination not allowed" }
        val channel = requireNotNull(jda()?.getGuildChannelById(id) as? GuildMessageChannel)
        require(channel.guild.id == policy.guildId && channel.guild.ownerId == policy.ownerId && channel.canTalk())
        return channel
    }

    fun stage(request: DiscordMessageMutationRequest, body: ReviewBody): CompletableFuture<Map<String, Any?>> {
        require(owns(request.channelId))
        val channel = inbox()
        val destination = target(requireNotNull(request.destinationChannelId))
        val messageId = request.messageId
        if (request.operation == DiscordMessageMutation.REVIEW) {
            require(messageId == null && request.expectedRevision == null)
            val version = ReviewVersion(destination.id, 1)
            return channel.sendMessage(body.build(version.controls(policy.guildId, destination.name)))
                .setAllowedMentions(emptySet()).submit().thenApply { staged(it, version) }
        }
        require(request.operation == DiscordMessageMutation.REVISE && messageId != null)
        return withTicket(messageId) { message, old ->
            require(old.revision == request.expectedRevision) { "stale draft" }
            replace(message, body, destination, old).thenApply { staged(it, ReviewVersion.pending(it) ?: error("missing controls")) }
        }
    }

    private fun staged(message: Message, version: ReviewVersion): Map<String, Any?> {
        require(ReviewVersion.pending(message) == version)
        return mapOf(
            "id" to message.id, "channelId" to message.channelId, "destinationChannelId" to version.destination,
            "jumpUrl" to message.jumpUrl, "revision" to version.revision, "state" to "pending",
        )
    }

    private fun replace(message: Message, body: ReviewBody, destination: GuildMessageChannel, old: ReviewVersion): CompletableFuture<Message> {
        val next = ReviewVersion(destination.id, Math.incrementExact(old.revision))
        val data = MessageEditBuilder.fromCreateData(body.build(next.controls(policy.guildId, destination.name)))
            .setReplace(true).setAllowedMentions(emptySet()).build()
        return message.editMessage(data).setAllowedMentions(emptySet()).submit()
    }

    private fun <T> withTicket(id: String, action: (Message, ReviewVersion) -> CompletableFuture<T>): CompletableFuture<T> {
        if (!busy.add(id)) return CompletableFuture.failedFuture(IllegalStateException("ticket busy"))
        return try {
            inbox().retrieveMessageById(id).submit().thenCompose { message ->
                require(message.id == id && isTicket(message)) { "not a review message" }
                val current = requireNotNull(ReviewVersion.pending(message)) { "review closed" }
                action(message, current)
            }.whenComplete { _, _ -> busy.remove(id) }
        } catch (failure: Exception) {
            busy.remove(id)
            CompletableFuture.failedFuture(failure)
        }
    }

    private fun isTicket(message: Message): Boolean =
        message.channelId == policy.channelId && message.guildId == policy.guildId &&
            message.author.id == jda()?.selfUser?.id && !message.isWebhookMessage

    private fun allowed(event: IReplyCallback, message: Message?): Boolean {
        if (!policy.permits(event.guild?.id, event.channelId, event.guild?.ownerId, event.user.id) ||
            event.user.isBot || message == null || !isTicket(message)
        ) {
            event.reply("Подтвердить или изменить эту публикацию может только владелец сервера.").setEphemeral(true).queue()
            return false
        }
        return true
    }

    override fun onButtonInteraction(event: ButtonInteractionEvent) {
        val id = event.componentId
        if (!id.startsWith(ReviewVersion.PREFIX) || !allowed(event, event.message)) return
        val version = ReviewVersion.parse(id)
        if (version == null || version != ReviewVersion.pending(event.message)) {
            event.reply(STALE).setEphemeral(true).queue()
            return
        }
        when (id) {
            version.id("edit") -> event.replyModal(ReviewBody.from(event.message).form(version)).queue()
            version.id("ok"), version.id("cancel") ->
                act(event, event.messageId, version) { source ->
                    if (id == version.id("cancel")) {
                        source.editMessageComponents(status("Отменено · версия " + version.revision)).submit()
                            .thenApply { "Отправка отменена." }
                    } else {
                        publish(source, version)
                    }
                }
            else -> event.reply(STALE).setEphemeral(true).queue()
        }
    }

    override fun onModalInteraction(event: ModalInteractionEvent) {
        val id = event.modalId
        if (!id.startsWith(ReviewVersion.PREFIX) || !allowed(event, event.message)) return
        val version = ReviewVersion.parse(id)
        if (version == null || version.id("save") != id) {
            event.reply(STALE).setEphemeral(true).queue()
            return
        }
        val values = event.values.associate { it.customId to it.asString }
        act(event, requireNotNull(event.message).id, version) { source ->
            val body = ReviewBody.from(source).applyForm(values)
            replace(source, body, target(version.destination), version)
                .thenApply { "Правки сохранены. Проверьте новую версию перед отправкой." }
        }
    }

    private fun act(event: IReplyCallback, id: String, version: ReviewVersion, run: (Message) -> CompletableFuture<String>) {
        event.deferReply(true).submit().thenCompose { hook ->
            withTicket(id) { message, actual ->
                if (actual != version) CompletableFuture.completedFuture(STALE) else run(message)
            }.handle { result, failure ->
                if (failure == null) result else {
                    log.warn("Discord review not completed ticket={} type={}", id, (failure.cause ?: failure).javaClass.simpleName)
                    "Не удалось выполнить действие. Проверьте актуальную карточку и её статус."
                }
            }.thenCompose { hook.editOriginal(it).submit() }
        }.exceptionally {
            log.warn("Discord review interaction expired ticket={} type={}", id, it.javaClass.simpleName)
            null
        }
    }

    private fun status(text: String) = ActionRow.of(Button.secondary("rc-review-status", text).asDisabled())

    private fun publish(source: Message, version: ReviewVersion): CompletableFuture<String> {
        val destination = target(version.destination)
        val data = ReviewBody.from(source).build()
        return source.editMessageComponents(status("Отправка в #" + destination.name.take(54) + "…")).submit().thenCompose { claimed ->
            check(ReviewVersion.pending(claimed) == null)
            val sending = runCatching {
                destination.sendMessage(data).setAllowedMentions(emptySet()).setNonce(source.id).submit()
            }.getOrElse { CompletableFuture.failedFuture(it) }
            sending.handle { sent, failure ->
                if (failure != null) {
                    log.warn("Discord review delivery unconfirmed ticket={} target={} type={}", source.id, destination.id, failure.javaClass.simpleName)
                    receipt(source, status("Доставка не подтверждена · проверьте канал"))
                    "Не удалось подтвердить доставку. Проверьте <#" + destination.id + ">. Повторной отправки не будет."
                } else {
                    log.info("Discord review published ticket={} revision={} channel={} message={}", source.id, version.revision, destination.id, sent.id)
                    receipt(source, ActionRow.of(Button.link(sent.jumpUrl, "Опубликовано в #" + destination.name.take(53))))
                    "Опубликовано " + sent.jumpUrl
                }
            }
        }
    }

    private fun receipt(source: Message, row: ActionRow) {
        runCatching { source.editMessageComponents(row).submit() }.getOrElse { CompletableFuture.failedFuture(it) }
            .exceptionally {
                log.warn("Discord review receipt failed ticket={} type={}", source.id, it.javaClass.simpleName)
                null
            }
    }

    companion object {
        private const val STALE = "Карточка изменилась. Проверьте её и нажмите кнопку на актуальной версии."
        private val log = LoggerFactory.getLogger(DiscordReviewService::class.java)
    }
}
