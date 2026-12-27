package ru.ruscrafting.ranks.dialog

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton

class QuestRowLayoutTest : FunSpec({
    val plain = PlainTextComponentSerializer.plainText()
    val title = "⚑ ★ " + "Очень длинное название задания ".repeat(3).trim()
    val source = PaperDialogButton(
        id = PaperDialogActionId.of("goal_custom"), label = Component.text(title),
        tooltip = Component.text("Full description"), onClick = {},
    )

    test("a long custom title gives way to progress and rewards without changing the action or tooltip") {
        val row = RankAtlas.questRow(
            source, RankAtlas.Icon.BOOK, Component.text("18/20"), Component.text("+250"),
            Component.text("18/20 +250 +2 items +1 key"), items = 2, keys = 1,
        )
        row.id shouldBe source.id
        row.onClick shouldBe source.onClick
        row.tooltip shouldBe source.tooltip
        plain.serialize(row.label.atlasVariant(false)) shouldBe "$title · 18/20 +250 +2 items +1 key"
        val illustrated = plain.serialize(row.label.atlasVariant())
        listOf("⚑ ★", "…", "18/20", "+250", "+2", "+1").all { it in illustrated } shouldBe true
        illustrated.contains('\n') shouldBe false
    }

    test("an unmeasured reward keeps the plain text and original action") {
        val row = RankAtlas.questRow(
            source, RankAtlas.Icon.BOOK, Component.text("3/4"), Component.translatable("item.minecraft.diamond"),
            Component.text("3/4 +1 diamond"),
        )
        row.label shouldBe row.label.atlasVariant()
        plain.serialize(row.label) shouldBe "$title · 3/4 +1 diamond"
        row.onClick shouldBe source.onClick
    }
})
