package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogDecoration.Glyph
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogButton

/** The journal has a single column, so the entire Lands-style divider is one native action. */
internal object QuestJournalLayout {
    private const val INNER = RankAtlas.QUEST_WIDTH - 4
    private val buttonIcons = Key.key("arc:dialog_button_icons")

    // Measured advances of the 16px button glyphs, including their trailing pixel.
    enum class Section(val icon: Int, val advance: Int) {
        DAILY(0xE521, 15), WEEKLY(0xE510, 16), CLAN(0x10A012, 17)
    }

    fun heading(button: PaperDialogButton, section: Section, expanded: Boolean): PaperDialogButton {
        val base = if (expanded) 0xF9000 else 0xF9018
        val line = Component.text("─", TextColor.color(if (expanded) 0x81C5A3 else 0x75B5D9))
        val arrow = if (expanded) Component.text("▼", TextColor.color(0xB6F5C8))
            else Component.text("▶", TextColor.color(0xA6E5FE))
        val label = Component.empty().decoration(TextDecoration.ITALIC, false)
            .append(button.label).append(Component.text("  ")).append(arrow)
        val row = button.copy(width = RankAtlas.QUEST_WIDTH, label = label)
        val length = DialogTextLayout.naturalWidth(button.label) ?: return row
        if (length !in 1..INNER - 64) return row
        val start = (INNER - length) / 2
        // The native rule has eight pixels of ink and a ninth pixel of advance.
        fun DialogDecoration.Row.rule(from: Int, end: Int) {
            if (end - from < 8) return
            for (x in from until end step 8) at(minOf(x, end - 8), line, 9)
        }
        val art = RankAtlas.frame(row.width) {
            at(-1, Glyph(base, 16))
            tile(14, INNER - 14, Glyph(base + 1, 17))
            at(INNER - 14, Glyph(base + 3, 15))
            at(10, RankAtlas.glyph(section.icon, buttonIcons), section.advance)
            rule(32, start - 9)
            at(start, button.label, length)
            rule(start + length + 9, INNER - 32)
            at(INNER - 19, arrow, if (expanded) 6 else 7)
        }
        // Paper limits a component to 64 direct children. Keep the final arrow and spacing on long rules.
        val bounded = if (art.children().size <= 64) art else
            art.children(art.children().chunked(32).map { Component.empty().children(it) })
        return row.copy(label = RankAtlas.picture(label, bounded))
    }

    fun story(button: PaperDialogButton, icon: RankAtlas.Icon, progress: Component, status: Component): PaperDialogButton =
        RankAtlas.questRow(button, icon, progress, status, progress.append(Component.space()).append(status))
}
