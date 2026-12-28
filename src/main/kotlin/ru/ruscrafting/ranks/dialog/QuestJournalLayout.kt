package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import ru.arc.paper.menu.DialogDecoration.Glyph
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogButton

/** Section controls share the grid with quests. Each cell has its own action and hover target. */
internal object QuestJournalLayout {
    private const val INNER = RankAtlas.HALF - 4
    private val buttonIcons = Key.key("arc:dialog_button_icons")

    enum class Section(val icon: Int, val advance: Int) {
        DAILY(0xE521, 15), WEEKLY(0xE510, 16), CLAN(0x10A012, 17)
    }

    fun heading(button: PaperDialogButton, section: Section, expanded: Boolean): PaperDialogButton {
        val base = if (expanded) 0xF9000 else 0xF9018
        val arrow = if (expanded) Component.text("▼", TextColor.color(0xB6F5C8))
            else Component.text("▶", TextColor.color(0xA6E5FE))
        val label = Component.empty().decoration(TextDecoration.ITALIC, false)
            .append(button.label).append(Component.text("  ")).append(arrow)
        val row = button.copy(width = RankAtlas.HALF, label = label)
        val length = DialogTextLayout.naturalWidth(button.label) ?: return row
        if (length !in 1..INNER - 26) return row
        val withIcon = length <= INNER - 46
        val art = RankAtlas.frame(row.width) {
            at(-1, Glyph(base, 16))
            tile(14, INNER - 14, Glyph(base + 1, 17))
            at(INNER - 14, Glyph(base + 3, 15))
            if (withIcon) at(5, RankAtlas.glyph(section.icon, buttonIcons), section.advance)
            val left = if (withIcon) 26 else 6
            at(left + (INNER - 20 - left - length) / 2, button.label, length)
            at(INNER - 13, arrow, if (expanded) 6 else 7)
        }
        return row.copy(label = RankAtlas.picture(label, art))
    }
}
