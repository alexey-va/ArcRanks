package ru.ruscrafting.ranks.dialog

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.ruscrafting.ranks.dialog.QuestJournalLayout.Section

class QuestJournalLayoutTest : FunSpec({
    val plain = PlainTextComponentSerializer.plainText()
    val source = PaperDialogButton(
        id = PaperDialogActionId.of("section_daily"), label = Component.text("На день 1/4"),
        tooltip = Component.text("Свернуть раздел"), onClick = {},
    )

    test("each divider keeps one native action and a visible fold state with and without the pack") {
        val captions = mapOf(
            Section.DAILY to "На день 13/21 · 23 ч.",
            Section.WEEKLY to "Weekly 2/3 · 6d 23h",
            Section.CLAN to "Клановые 0/3",
        )
        for ((section, title) in captions) for (expanded in listOf(true, false)) {
            val button = source.copy(label = Component.text(title))
            val row = QuestJournalLayout.heading(button, section, expanded)
            row.width shouldBe 290
            row.copy(width = button.width, label = button.label) shouldBe button
            val arrow = if (expanded) "▼" else "▶"
            plain.serialize(row.label.atlasVariant(false)) shouldBe "$title  $arrow"
            val art = row.label.atlasVariant()
            val nodes = art.iterable(ComponentIteratorType.DEPTH_FIRST)
            nodes.all { it.children().size <= 64 } shouldBe true
            val icon = nodes.single { it.font() == Key.key("arc:dialog_button_icons") }
            plain.serialize(icon) shouldBe Character.toString(section.icon)
            val visible = plain.serialize(art)
            visible.contains(title) shouldBe true
            visible.contains(arrow) shouldBe true
            visible.substringBefore(title).contains("─") shouldBe true
            visible.substringAfter(title).contains("─") shouldBe true
        }
    }

    test("a custom caption wider than the divider keeps a readable native toggle") {
        val title = "Игровые задания ".repeat(5).trim()
        val button = source.copy(label = Component.text(title))
        val row = QuestJournalLayout.heading(button, Section.DAILY, false)
        row.label shouldBe row.label.atlasVariant()
        plain.serialize(row.label) shouldBe "$title  ▶"
        row.onClick shouldBe button.onClick
    }

    test("a story keeps the tracked marker, step counter and status in one quest row") {
        val button = source.copy(id = PaperDialogActionId.of("story_first_home"), label = Component.text("⚑ Первый дом"))
        val row = QuestJournalLayout.story(button, RankAtlas.Icon.HOUSE, Component.text("1/4"), Component.text("В процессе"))
        row.width shouldBe 290
        row.copy(width = button.width, label = button.label) shouldBe button
        plain.serialize(row.label.atlasVariant(false)) shouldBe "⚑ Первый дом · 1/4 В процессе"
        val art = plain.serialize(row.label.atlasVariant())
        listOf("⚑ Первый дом", "1/4", "В процессе", Character.toString(0xF6056), Character.toString(0xF6057))
            .all { it in art } shouldBe true
    }
})
