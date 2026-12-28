package ru.ruscrafting.ranks.dialog

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.format.NamedTextColor.BLACK
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.paper.menu.DialogDecoration.Glyph
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.ruscrafting.ranks.dialog.QuestJournalLayout.Section

class QuestJournalLayoutTest : FunSpec({
    val plain = PlainTextComponentSerializer.plainText()
    val source = PaperDialogButton(
        id = PaperDialogActionId.of("section_daily"), label = Component.text("На день 1/4"),
        tooltip = Component.text("Свернуть раздел"), onClick = {},
    )

    test("joined headers paint one title across the gutter and both halves toggle the section") {
        val captions = mapOf(
            Section.DAILY to "На день 13/21",
            Section.WEEKLY to "Weekly 2/3",
            Section.CLAN to "Клановые 0/3",
        )
        for ((section, title) in captions) for (expanded in listOf(true, false)) {
            val id = "section_${section.name.lowercase()}"
            val button = source.copy(id = PaperDialogActionId.of(id), label = Component.text(title))
            val toggle = if (expanded) "Свернуть раздел" else "Развернуть раздел"
            val rows = QuestJournalLayout.heading(button, section, expanded, Component.text(toggle))
            rows.map { it.id.value } shouldBe listOf(id, "${id}_right")
            rows.all { it.width == 143 && it.tooltip == button.tooltip && it.onClick === button.onClick } shouldBe true
            val arrow = if (expanded) "⌵" else "▶"
            rows.map { plain.serialize(it.label.atlasVariant(false)) } shouldBe listOf(title, "$toggle $arrow")
            val art = rows.map { it.label.atlasVariant() }
            val nodes = art.flatMap { it.iterable(ComponentIteratorType.DEPTH_FIRST) }
            nodes.all { it.children().size <= 64 } shouldBe true
            val icon = nodes.single { it.font() == Key.key("arc:dialog_button_icons") }
            plain.serialize(icon) shouldBe Character.toString(section.icon)
            val (left, right) = art.map { plain.serialize(it) }
            val base = if (expanded) 0xF9000 else 0xF9018
            left.contains(title) shouldBe false
            right.contains(title) shouldBe true
            right.contains(arrow) shouldBe true
            left.contains(Character.toString(base)) shouldBe true
            left.contains(Character.toString(base + 3)) shouldBe false
            right.contains(Character.toString(base)) shouldBe false
            right.contains(Character.toString(base + 3)) shouldBe true
            listOf(left, right).all { it.contains("─") } shouldBe true
        }
    }

    test("a 320 px viewport fits the quest and the small /privat village with a masked hover border") {
        val filler = QuestJournalLayout.filler(Section.DAILY)
        filler shouldBe PaperDialogButton.decoration(filler.id, filler.label, 143)
        (RankAtlas.HALF + 2 + filler.width + 20 <= 320) shouldBe true
        filler.label.atlasVariant(false) shouldBe Component.empty()
        val bottom = RankAtlas.glyph(0xF2003, Key.key("arc:pylon")).color(BLACK)
        val top = RankAtlas.glyph(0xF5015, Key.key("arc:skills")).color(BLACK)
        filler.label.atlasVariant() shouldBe RankAtlas.frame(143) {
            at(-2, bottom, 87)
            at(55, bottom, 87)
            at(-2, top, 142)
            at(0, top, 142)
            at(-1, Glyph(0xF9091, 142))
        }.shadowColor(ShadowColor.none())
    }

    test("a custom caption wider than the divider keeps a readable native toggle") {
        val title = "Игровые задания ".repeat(5).trim()
        val button = source.copy(label = Component.text(title))
        val rows = QuestJournalLayout.heading(button, Section.DAILY, false, Component.text("Expand"))
        rows.map { plain.serialize(it.label) } shouldBe listOf(title, "Expand ▶")
        rows.all { it.onClick === button.onClick } shouldBe true
    }

    test("the introduction joins the current progress and status without repeating the title") {
        val name = "⚑ Первый дом 1/4"
        val button = source.copy(id = PaperDialogActionId.of("story_first_home"), label = Component.text(name))
        val row = QuestJournalLayout.single(button, RankAtlas.Icon.HOUSE, "home_status", Component.text("В процессе"))
        row.map { it.id.value } shouldBe listOf("story_first_home", "home_status")
        row.all { it.width == 143 && it.tooltip == button.tooltip && it.onClick === button.onClick } shouldBe true
        row.map { plain.serialize(it.label.atlasVariant(false)) } shouldBe listOf(name, "В процессе")
        val (left, right) = row.map { plain.serialize(it.label.atlasVariant()) }
        left.contains(Character.toString(0xF6056)) shouldBe true
        left.contains(name) shouldBe true
        right.contains(Character.toString(0xF6057)) shouldBe true
        right.contains("В процессе") shouldBe true
        right.contains(name) shouldBe false
    }
})
