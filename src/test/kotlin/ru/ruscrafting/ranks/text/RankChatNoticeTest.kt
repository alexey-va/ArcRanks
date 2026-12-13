package ru.ruscrafting.ranks.text

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import ru.arc.config.ConfigManager
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.xserver.XMessage
import ru.ruscrafting.ranks.presentation.promotionAnnouncement
import java.nio.file.Files

class RankChatNoticeTest : FunSpec({
    val plain = PlainTextComponentSerializer.plainText()
    val player = mockk<Player>()
    afterTest { ConfigManager.clear() }

    test("public promotion keeps one crown, three clickable rows and the localized rank through ARC") {
        val root = Files.createTempDirectory("rank-announce")
        try {
            for ((language, name) in listOf("ru" to "Цезарь", "en" to "Caesar")) {
                val locale = RankLocale(root, { language }, { false })
                val rank = locale.render("ranks.caesar.name")
                plain.serialize(rank) shouldBe name
                val notice = promotionAnnouncement(locale.render("celebration.broadcast", values = mapOf(
                    "player" to locale.text("foll"), "rank" to rank,
                )))
                notice.type shouldBe XMessage.Type.CHAT
                notice.serializationType shouldBe XMessage.SerializationType.MINI_MESSAGE
                notice.announceData?.targetServers shouldBe setOf("spawn", "survival")
                val received = MiniMessage.miniMessage().deserialize(requireNotNull(notice.serializedMessage))
                val rows = plain.serialize(received).split('\n')
                rows.size shouldBe 5
                rows.first() shouldBe ""
                rows.last() shouldBe ""
                rows[1].endsWith("foll!") shouldBe true
                rows[2].endsWith("— $name") shouldBe true
                rows[3].startsWith("\uE538") shouldBe true
                rows[3].endsWith("/rank") shouldBe true
                val actions = received.nodes().mapNotNull { it.clickEvent() }.toList()
                actions shouldBe List(3) { ClickEvent.runCommand("/rank") }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    test("ordinary rank notifications use three aligned rows and one white chevron in both locales") {
        val root = Files.createTempDirectory("rank-chat")
        try {
            for (language in listOf("ru", "en")) {
                val locale = RankLocale(root, { language }, { false })
                for (path in listOf("commands.promotion.success", "commands.why.ready",
                    "commands.contracts.accepted", "commands.weekly-kit.claimed", "commands.perks.selected",
                    "commands.storage-unavailable", "reminders.rank.ready")) {
                    val output = locale.chat(path, player, mapOf(
                        "rank" to locale.text("Ремесленник"), "next-rank" to locale.text("Ремесленник"),
                        "path" to locale.text("Промышленность"), "target" to locale.text(250),
                        "price" to locale.text(150000), "perk" to locale.text("Быстрые руки"), "action" to locale.text("/rank"),
                    ))
                    val rows = plain.serialize(output).trim('\n').split('\n')
                    rows.size shouldBe 3
                    rows.all { !it.startsWith(" ") } shouldBe true
                    rows[2].startsWith(rowPrefix(2)) shouldBe true
                    plain.serialize(output).count { it == '\uE52A' } shouldBe 1
                    output.nodes().filterIsInstance<TextComponent>().single { it.content() == "\uE52A" }
                        .color() shouldBe TextColor.color(0xFFFFFF)
                }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    test("rank reminder retains its clickable action while console and action bar remain plain") {
        val root = Files.createTempDirectory("rank-chat-action")
        try {
            val locale = RankLocale(root, { "ru" }, { false })
            val click = ClickEvent.runCommand("/rank")
            val message = locale.chat("reminders.rank.ready", player, mapOf(
                "next-rank" to locale.text("Ремесленник"), "action" to Component.text("/rank").clickEvent(click),
            ))
            message.nodes().any { it.clickEvent() == click } shouldBe true
            plain.serialize(locale.chat("commands.loading", null)).contains('\uE52A') shouldBe false
            plain.serialize(locale.render("daily.tracking.counter", player, mapOf(
                "quest-name" to locale.text("Пшеница"), "progress" to locale.text(1), "target" to locale.text(4),
            ))).contains('\uE52A') shouldBe false
            plain.serialize(locale.chat("commands.help", player)).contains("/rankup") shouldBe true
        } finally { root.toFile().deleteRecursively() }
    }

    test("a long quest reward never loses its completed outcome or reward values") {
        val body = Component.text("Очень длинное название задания ".repeat(5))
            .append(Component.newline()).append(Component.text("+250 монет и +3 жетона"))
        val output = RankChatNotice.render(Component.text("Задание выполнено!"), body, keepHeading = true)
        val text = plain.serialize(output)
        text.contains("Задание выполнено!") shouldBe true
        text.contains("+250 монет и +3 жетона") shouldBe true
        text.count { it == '\uE52A' } shouldBe 1
    }

    test("daily tracking text starts at the same column as its wrapped continuation") {
        val root = Files.createTempDirectory("rank-chat-tracking")
        try {
            val locale = RankLocale(root, { "ru" }, { false })
            val output = locale.chat("daily.tracking.started", player,
                mapOf("quest-name" to locale.text("Сначала пшеница, затем хлеб")))
            val rows = plain.serialize(output).trim('\n').split('\n')

            rows[1].startsWith(rowPrefix(1) + "Цель закреплена:") shouldBe true
            rows[2].startsWith(rowPrefix(2) + "хлеб") shouldBe true
        } finally { root.toFile().deleteRecursively() }
    }

    test("nested leading whitespace is removed without changing inline spacing or events") {
        val click = ClickEvent.runCommand("/rank")
        val tooltip = Component.text("подсказка с несколькими словами").append(Component.newline()).append(Component.text("вторая строка"))
        val hover = HoverEvent.showText(tooltip)
        val body = Component.text(" ")
            .append(Component.text("  ", TextColor.color(0x8C8C8C)))
            .append(Component.text("Цель", TextColor.color(0x22D3EE)).clickEvent(click).hoverEvent(hover))
            .append(Component.text("  закреплена успешно"))
        val output = RankChatNotice.render(Component.text("Ранги"), body)
        val rows = plain.serialize(output).trim('\n').split('\n')

        rows[1].startsWith(rowPrefix(1) + "Цель  закреплена") shouldBe true
        rows[2].startsWith(rowPrefix(2) + "успешно") shouldBe true
        output.nodes().filterIsInstance<TextComponent>().any {
            it.content() == "Цель" && it.clickEvent() == click && it.hoverEvent() == hover
        } shouldBe true
    }

    test("leading whitespace in a localized heading is removed before the brand row is composed") {
        val heading = Component.text(" ").append(Component.text(" Ранги RusCrafting"))
        val output = RankChatNotice.render(heading, Component.text("Сообщение"))
        val rows = plain.serialize(output).trim('\n').split('\n')

        rows[0].startsWith(rowPrefix(0) + "Ранги RusCrafting") shouldBe true
    }

    test("explicit newlines stay separate and each line loses only its leading indentation") {
        val body = Component.text("  First  inline")
            .append(Component.newline())
            .append(Component.text("   Second phrase"))
        val output = RankChatNotice.render(Component.text("Heading"), body)
        val rows = plain.serialize(output).trim('\n').split('\n')

        rows.size shouldBe 3
        rows.all { it.isNotBlank() } shouldBe true
        rows[1].startsWith(rowPrefix(1) + "First  inline") shouldBe true
        rows[2].startsWith(rowPrefix(2) + "Second phrase") shouldBe true
    }

    test("automatic wrapping inserts aligned rows without leading spaces") {
        val body = Component.text("  ")
            .append(Component.text("word ".repeat(18), TextColor.color(0x22D3EE)))
        val output = RankChatNotice.render(Component.text("Heading"), body)
        val rows = plain.serialize(output).trim('\n').split('\n')

        rows.size shouldBe 3
        rows.all { it.isNotBlank() } shouldBe true
        rows[1].startsWith(rowPrefix(1) + "word") shouldBe true
        rows[2].startsWith(rowPrefix(2) + "word") shouldBe true
        rows[1].contains("word word") shouldBe true
    }

    test("a short one-line notice becomes three nonempty aligned rows") {
        val output = RankChatNotice.render(Component.text("Heading"), Component.text("Success confirmed"))
        val rows = plain.serialize(output).trim('\n').split('\n')

        rows.size shouldBe 3
        rows.all { it.isNotBlank() } shouldBe true
        rows[1].startsWith(rowPrefix(1) + "Success") shouldBe true
        rows[2].startsWith(rowPrefix(2) + "confirmed") shouldBe true
        plain.serialize(output).count { it == '\uE52A' } shouldBe 1
    }

    test("one-word notices do not gain an empty row and keep the glyph with visible text") {
        val output = RankChatNotice.render(Component.text("Heading"), Component.text("Available"))
        val rows = plain.serialize(output).trim('\n').split('\n')

        rows.size shouldBe 2
        rows.all { it.isNotBlank() } shouldBe true
        rows[1].startsWith(rowPrefix(1, glyphRow = 1) + "Available") shouldBe true
        plain.serialize(output).count { it == '\uE52A' } shouldBe 1
    }

    test("the split uses the word boundary closest to the body midpoint") {
        val output = RankChatNotice.render(Component.text("Heading"), Component.text("first middle sample end"))
        val rows = plain.serialize(output).trim('\n').split('\n')

        rows[1].startsWith(rowPrefix(1) + "first middle") shouldBe true
        rows[2].startsWith(rowPrefix(2) + "sample end") shouldBe true
    }
})

private fun rowPrefix(row: Int, glyphRow: Int = 2): String = PlainTextComponentSerializer.plainText().serialize(
    DialogTextLayout.spacing.padding(0),
) + if (row == glyphRow) {
    "\uE52A" + PlainTextComponentSerializer.plainText().serialize(DialogTextLayout.spacing.padding(4))
} else {
    PlainTextComponentSerializer.plainText().serialize(DialogTextLayout.spacing.padding(31))
}

private fun Component.nodes(): Sequence<Component> = sequence {
    yield(this@nodes)
    children().forEach { yieldAll(it.nodes()) }
}
