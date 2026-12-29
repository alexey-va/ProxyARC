package ru.arc.discord

import net.dv8tion.jda.api.EmbedBuilder
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.buttons.Button
import net.dv8tion.jda.api.components.label.Label
import net.dv8tion.jda.api.components.textinput.TextInput
import net.dv8tion.jda.api.components.textinput.TextInputStyle
import net.dv8tion.jda.api.entities.EmbedType
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.modals.Modal
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder
import net.dv8tion.jda.api.utils.messages.MessageCreateData
import java.util.UUID

/** An id, a role and a similar-looking username are never interchangeable. */
internal data class DiscordReviewPolicy(
    val guildId: String,
    val channelId: String,
    val ownerId: String,
    val destinations: Set<String>,
) {
    init {
        require(destinations.isNotEmpty() && channelId !in destinations)
        require((destinations + guildId + channelId + ownerId).all(DiscordVerificationConfig::validSnowflake))
    }

    fun permits(guild: String?, channel: String?, guildOwner: String?, user: String): Boolean =
        guild == guildId && channel == channelId && guildOwner == ownerId && user == ownerId
}

/** The bot's private message is the durable ticket. Components carry the destination and a fresh edit token. */
internal data class ReviewVersion(
    val destination: String,
    val revision: Int,
    val token: String = UUID.randomUUID().toString().take(12),
) {
    fun id(action: String) = "$PREFIX$action:$destination:$revision:$token"

    fun controls(guildId: String, name: String): List<ActionRow> =
        listOf(
            ActionRow.of(Button.link("https://discord.com/channels/$guildId/$destination", "В #$name · версия $revision".take(80))),
            ActionRow.of(
                Button.success(id("ok"), "ОК, отправить"),
                Button.secondary(id("edit"), "Изменить"),
                Button.danger(id("cancel"), "Отменить"),
            ),
        )

    companion object {
        const val PREFIX = "rc-review:"
        private val pattern = Regex("""rc-review:(ok|edit|cancel|save):([0-9]{17,20}):([1-9][0-9]{0,9}):([0-9a-f]{8}-[0-9a-f]{3})""")

        fun parse(id: String): ReviewVersion? {
            val (_, destination, revision, token) = pattern.matchEntire(id)?.destructured ?: return null
            return ReviewVersion(destination, revision.toIntOrNull() ?: return null, token)
        }

        fun pending(message: Message): ReviewVersion? {
            val ids = message.componentTree.findAll(Button::class.java).filterNot { it.isDisabled }.mapNotNull { it.customId }
            val version = ids.firstOrNull()?.let(::parse) ?: return null
            return version.takeIf { ids == listOf(it.id("ok"), it.id("edit"), it.id("cancel")) }
        }
    }
}

/** Only the body and rich embeds are public. Link unfurls, components and control text stay out of the copy. */
internal data class ReviewBody(val text: String, val embeds: List<MessageEmbed>) {
    init {
        require(text.isNotBlank() || embeds.isNotEmpty())
        require(text.length <= 2000 && embeds.size <= 10 && embeds.sumOf { it.length } <= 6000)
    }

    fun build(controls: List<ActionRow> = emptyList()): MessageCreateData =
        MessageCreateBuilder().setContent(text).setEmbeds(embeds).setComponents(controls)
            .setAllowedMentions(emptySet()).mentionRepliedUser(false).build()

    fun form(version: ReviewVersion): Modal {
        val modal = Modal.create(version.id("save"), "Правка · версия " + version.revision)
        fun input(id: String, name: String, value: String?, max: Int, short: Boolean = false) {
            val field = TextInput.create(id, if (short) TextInputStyle.SHORT else TextInputStyle.PARAGRAPH)
                .setRequired(false).setMaxLength(max)
            if (!value.isNullOrEmpty()) field.setValue(value)
            modal.addComponents(Label.of(name, field.build()))
        }
        input("body", "Текст перед карточкой", text, 2000)
        val first = embeds.firstOrNull()
        input("title", "Заголовок", first?.title, 256, short = true)
        if ((first?.description?.length ?: 0) <= 4000) {
            input("description", "Текст карточки", first?.description, 4000)
        }
        first?.fields?.take(2)?.forEachIndexed { index, field ->
            input("field$index", field.name.orEmpty().take(45).ifBlank { "Раздел " + (index + 1) }, field.value, 1024)
        }
        return modal.build()
    }

    /** Fields outside the modal (including images, colour and any later embeds) survive the edit intact. */
    fun applyForm(values: Map<String, String>): ReviewBody {
        val first = embeds.firstOrNull()
        val title = values.getValue("title").trim().ifBlank { null }
        val description = (values["description"] ?: first?.description.orEmpty()).trim().ifBlank { null }
        val builder = first?.let { EmbedBuilder(it) } ?: EmbedBuilder()
        builder.setTitle(title, if (title == null) null else first?.url).setDescription(description)
        builder.clearFields()
        first?.fields?.forEachIndexed { index, field ->
            val value = values["field$index"] ?: field.value
            if (!value.isNullOrBlank()) builder.addField(field.name.orEmpty(), value, field.isInline)
        }
        val updated = if (builder.isEmpty) emptyList() else listOf(builder.build())
        return ReviewBody(values.getValue("body"), updated + embeds.drop(1))
    }

    companion object {
        fun from(message: Message) =
            ReviewBody(message.contentRaw, message.embeds.filter { it.type == EmbedType.RICH })
    }
}
