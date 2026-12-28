package ru.ruscrafting.ranks.dialog

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton

class QuestCompactCardTest : FunSpec({
    val plain = PlainTextComponentSerializer.plainText()
    val source = PaperDialogButton(
        id = PaperDialogActionId.of("goal_harvest"), label = Component.text("Собрать пшеницу"),
        tooltip = Component.text("Собрать пшеницу и испечь хлеб\n+400💰 · Жетоны +1"), onClick = {},
    )

    fun checkCard(button: PaperDialogButton, row: PaperDialogButton, expected: String) {
        row.width shouldBe 143
        row.copy(width = button.width, label = button.label) shouldBe button
        val fallback = row.label.atlasVariant(false)
        plain.serialize(fallback) shouldBe expected
        (requireNotNull(DialogTextLayout.naturalWidth(fallback)) <= 127) shouldBe true
        val art = plain.serialize(row.label.atlasVariant())
        expected.split(' ').all { it in art } shouldBe true
        art.contains('\n') shouldBe false
        // The last six pixels of the 139px caption are always blank, regardless of counter length.
        val inset = Character.toString(0xF9F02) + Character.toString(0xF9F01)
        art.endsWith(expected.substringAfterLast(' ') + inset) shouldBe true
    }

    test("short RU and EN names keep one icon, with short and long counters aligned on the right") {
        for ((title, progress) in listOf("Fish" to "3/9", "В пути" to "666/2000", "Дальние тропы" to "0/3")) {
            val button = source.copy(label = Component.text(title))
            val row = QuestCompactCard.render(button, RankAtlas.Icon.COMPASS, Component.text(progress))
            checkCard(button, row, "$title $progress")
            val art = plain.serialize(row.label.atlasVariant())
            art.contains(Character.toString(0xF6040 + RankAtlas.Icon.COMPASS.ordinal)) shouldBe true
        }
    }

    test("a tracked rare quest keeps both markers, with its full reward in the tooltip") {
        val marked = source.copy(label = Component.text("⚑ ★ Пшеница"))
        val tracked = QuestCompactCard.render(
            marked, RankAtlas.Icon.WHEAT, Component.text("0/32"), RankAtlas.State.SELECTED,
        )
        checkCard(marked, tracked, "⚑ ★ Пшеница 0/32")
        val art = plain.serialize(tracked.label.atlasVariant())
        art.contains("+400") shouldBe false
        plain.serialize(tracked.tooltip).contains("+400💰 · Жетоны +1") shouldBe true
        art.contains(Character.toString(0xF6004)) shouldBe true
        art.contains(Character.toString(0xF6040 + RankAtlas.Icon.WHEAT.ordinal)) shouldBe true
    }

    test("the longest exact fit keeps the last letter and the complete counter without an icon") {
        val button = source.copy(label = Component.text("Поставить кирпичи"))
        val row = QuestCompactCard.render(button, RankAtlas.Icon.HOUSE, Component.text("0/16"))
        checkCard(button, row, "Поставить кирпичи 0/16")
        DialogTextLayout.naturalWidth(row.label.atlasVariant(false)) shouldBe 127
        plain.serialize(row.label.atlasVariant()).contains(Character.toString(0xF6007)) shouldBe true
    }

    test("a custom name retains coloured flags, a distinguishing suffix and the full progress") {
        val name = Component.text("⚑ ", TextColor.color(0x99F1C9))
            .append(Component.text("★ An exceptionally long adventure in the East", TextColor.color(0xC084FC)))
        val button = source.copy(label = name)
        val row = QuestCompactCard.render(button, RankAtlas.Icon.MAP, Component.text("666/2000"))
        val fallback = row.label.atlasVariant(false)
        val label = plain.serialize(fallback)
        label.startsWith("⚑ ★") shouldBe true
        label.contains("…") shouldBe true
        label.endsWith("East 666/2000") shouldBe true
        checkCard(button, row, label)
        val colors = fallback.iterable(ComponentIteratorType.DEPTH_FIRST).mapNotNull { it.color()?.value() }
        colors.containsAll(listOf(0x99F1C9, 0xC084FC)) shouldBe true
    }

    test("an unsupported component retains its native translation and full counter") {
        val label = Component.translatable("item.minecraft.wheat")
        val button = source.copy(label = label)
        val row = QuestCompactCard.render(button, RankAtlas.Icon.WHEAT, Component.text("1/6"))
        row.label shouldBe row.label.atlasVariant()
        row.label.children().first() shouldBe label
        plain.serialize(row.label).endsWith(" 1/6") shouldBe true
        row.onClick shouldBe button.onClick
    }

    test("both story variants show the same marked name and progress without a separate status") {
        val button = source.copy(id = PaperDialogActionId.of("story_first_home"), label = Component.text("⚑ Первый дом"))
        val row = QuestCompactCard.render(button, RankAtlas.Icon.HOUSE, Component.text("2/4"), RankAtlas.State.SELECTED)
        checkCard(button, row, "⚑ Первый дом 2/4")
        plain.serialize(row.label.atlasVariant()).contains("В процессе") shouldBe false
    }
})
