package ru.arc.discord

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.dv8tion.jda.api.EmbedBuilder
import net.dv8tion.jda.api.components.buttons.Button
import net.dv8tion.jda.api.components.tree.MessageComponentTree
import net.dv8tion.jda.api.entities.Message

class DiscordReviewCardTest : FreeSpec({
    val server = "105000000000000001"
    val inbox = "105000000000000002"
    val owner = "105000000000000003"
    val target = "105000000000000004"
    val policy = DiscordReviewPolicy(server, inbox, owner, setOf(target))
    val v = ReviewVersion(target, 1)
    val embed = EmbedBuilder().setTitle("Что нового").setDescription("Портал")
        .setColor(0x34998C).setFooter("RusCrafting").addField("Старт", "13 ключей", false)
        .addField("Подарки", "Ёлки", true).addField("Полезное", "Якоря", false).build()

    "the configured id and current guild owner must be the same person in the same guild and inbox" {
        policy.permits(server, inbox, owner, owner) shouldBe true
        policy.permits(server, inbox, owner, target) shouldBe false
        policy.permits(server, inbox, target, owner) shouldBe false
        policy.permits(null, inbox, owner, owner) shouldBe false
        policy.permits(server, target, owner, owner) shouldBe false
        policy.permits(target, inbox, owner, owner) shouldBe false
        shouldThrow<IllegalArgumentException> { policy.copy(ownerId = "grocer") }
        shouldThrow<IllegalArgumentException> { policy.copy(destinations = setOf(inbox)) }
    }

    "a ticket and revision survive reconstruction from actual JDA components" {
        val message = mockk<Message>()
        val rows = v.controls(server, "📢・новости")
        every { message.componentTree } returns MessageComponentTree.of(rows)
        ReviewVersion.pending(message) shouldBe v
        val buttons = message.componentTree.findAll(Button::class.java)
        buttons.map { it.label } shouldBe listOf("В #📢・новости · версия 1", "ОК, отправить", "Изменить", "Отменить")
        buttons.first().url shouldBe "https://discord.com/channels/$server/$target"
        for (action in listOf("ok", "cancel", "edit", "save")) ReviewVersion.parse(v.id(action)) shouldBe v
        ReviewVersion.parse(v.id("other")) shouldBe null
        ReviewVersion.parse(v.id("ok") + "x") shouldBe null
        ReviewVersion.parse(v.id("ok").replace(":1:", ":2147483648:")) shouldBe null
        every { message.componentTree } returns MessageComponentTree.of(rows).asDisabled()
        ReviewVersion.pending(message) shouldBe null
    }

    "the reply can never copy private actions or the destination label into the public message" {
        val post = ReviewBody("@everyone Старт", listOf(embed))
        val preview = post.build(v.controls(server, "новости"))
        val public = post.build()
        public.content shouldBe preview.content
        public.embeds shouldBe preview.embeds
        public.components.size shouldBe 0
        preview.components.size shouldBe 2
        public.toData().getObject("allowed_mentions").getArray("parse").length() shouldBe 0
        preview.toData().getObject("allowed_mentions").getArray("parse").length() shouldBe 0
    }

    "owner modal retains an untouched rich embed, extra fields, inline state, footer and colour" {
        val second = EmbedBuilder().setTitle("Вторая карточка").build()
        val post = ReviewBody("", listOf(embed, second))
        post.form(v).components.size shouldBe 5
        val changed = post.applyForm(
            mapOf("title" to "Новый заголовок", "body" to "Вступление", "description" to "Данжи", "field1" to "Шесть ёлок"),
        )
        changed.text shouldBe "Вступление"
        changed.embeds.last() shouldBe second
        val edited = changed.embeds.first()
        edited.title shouldBe "Новый заголовок"
        edited.description shouldBe "Данжи"
        edited.colorRaw shouldBe embed.colorRaw
        edited.footer?.text shouldBe "RusCrafting"
        edited.fields.map { it.value } shouldBe listOf("13 ключей", "Шесть ёлок", "Якоря")
        edited.fields[1].isInline shouldBe true
        ReviewBody("Привет", emptyList()).applyForm(mapOf("title" to "", "body" to "Текст")).embeds shouldBe emptyList()
        val long = ReviewBody("", listOf(EmbedBuilder().setDescription("a".repeat(4096)).build()))
        long.form(v).components.size shouldBe 2
        long.applyForm(mapOf("title" to "", "body" to "")).embeds.first().description?.length shouldBe 4096
    }

    "empty or oversized drafts never make a public request" {
        shouldThrow<IllegalArgumentException> { ReviewBody(" ", emptyList()) }
        shouldThrow<IllegalArgumentException> { ReviewBody("я".repeat(2001), emptyList()) }
        shouldThrow<IllegalArgumentException> { ReviewBody("", List(11) { embed }) }
        shouldThrow<IllegalArgumentException> { ReviewBody("", List(2) { EmbedBuilder().setDescription("a".repeat(3001)).build() }) }
    }
})
