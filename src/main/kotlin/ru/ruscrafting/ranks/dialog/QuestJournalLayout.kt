package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor.BLACK
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogDecoration.Glyph
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton

/** Like LandsHomeLayout, span one row of the native grid with two targets for the same action. */
internal object QuestJournalLayout {
    private const val INNER = RankAtlas.HALF - 4
    private const val STRIDE = RankAtlas.HALF + 2
    private val buttonIcons = Key.key("arc:dialog_button_icons")

    enum class Section(val icon: Int, val advance: Int) {
        DAILY(0xE521, 15), WEEKLY(0xE510, 16), CLAN(0x10A012, 17)
    }

    fun heading(
        button: PaperDialogButton, section: Section, expanded: Boolean, toggle: Component,
    ): List<PaperDialogButton> {
        val arrow = Component.text(if (expanded) "⌵" else "▶", TextColor.color(if (expanded) 0xB6F5C8 else 0xA6E5FE))
            .decoration(TextDecoration.BOLD, expanded)
        val left = button.copy(width = RankAtlas.HALF)
        val right = left.copy(
            id = PaperDialogActionId.of("${button.id.value}_right"),
            label = toggle.append(Component.space()).append(arrow),
        )
        val length = DialogTextLayout.naturalWidth(button.label)
        if (length == null || length !in 1..202) return listOf(left, right)
        val base = if (expanded) 0xF9000 else 0xF9018
        val fill = Glyph(base + 1, 17)
        val line = Component.text("─", TextColor.color(if (expanded) 0x81C5A3 else 0x75B5D9))
        val start = (INNER + STRIDE - length) / 2
        val leftArt = RankAtlas.frame(RankAtlas.HALF) {
            at(-1, Glyph(base, 16))
            tile(14, INNER + 3, fill)
            at(8, RankAtlas.glyph(section.icon, buttonIcons), section.advance)
            rule(31, start - 10, line)
        }
        // Paint the title just once, after both backgrounds meet over the two-pixel gutter.
        val rightArt = RankAtlas.frame(RankAtlas.HALF) {
            tile(-3, INNER - 14, fill)
            at(INNER - 14, Glyph(base + 3, 15))
            val x = start - STRIDE
            at(x, button.label, length)
            rule(x + length + 10, INNER - 31, line)
            val advance = if (expanded) 9 else 7
            at(INNER - 15 - advance / 2, arrow, advance)
        }
        return listOf(left.painted(leftArt), right.painted(rightArt))
    }

    private fun DialogDecoration.Row.rule(from: Int, end: Int, line: Component) {
        // The native box-drawing character advances nine pixels for eight pixels of ink.
        if (end - from < 8) return
        for (x in from until end step 8) at(minOf(x, end - 8), line, 9)
    }

    // The same /privat village at 14 px high. A pair of 143 px cells fits the 320 px viewport.
    private val village = RankAtlas.picture(Component.empty(), RankAtlas.frame(RankAtlas.HALF) {
        // Cover the native widget and hover outline behind the 141 × 14 landscape.
        val bottom = RankAtlas.glyph(0xF2003, Key.key("arc:pylon")).color(BLACK)
        val top = RankAtlas.glyph(0xF5015, Key.key("arc:skills")).color(BLACK)
        at(-2, bottom, 87)
        at(RankAtlas.HALF - 2 - 86, bottom, 87)
        at(-2, top, 142)
        at(0, top, 142)
        at(-1, Glyph(0xF9091, 142))
    }.shadowColor(ShadowColor.none()))

    fun filler(section: Section) = filler(section.name.lowercase())

    fun filler(id: String): PaperDialogButton = PaperDialogButton.decoration(
        PaperDialogActionId.of("fill_$id"), village, RankAtlas.HALF,
    )

    /** The introductory quest has one full row with its status on the right. */
    fun single(
        button: PaperDialogButton, icon: RankAtlas.Icon, rightId: String, value: Component,
    ): List<PaperDialogButton> {
        val left = button.copy(width = RankAtlas.HALF)
        val right = left.copy(id = PaperDialogActionId.of(rightId), label = value)
        val length = DialogTextLayout.naturalWidth(left.label)
        val amount = DialogTextLayout.naturalWidth(value)
        if (length == null || amount == null || length > INNER - 6 || amount > INNER - 6) return listOf(left, right)
        val leftArt = RankAtlas.frame(RankAtlas.HALF) {
            at(-2, RankAtlas.glyph(0xF6056), 145)
            val withIcon = length <= INNER - 25
            if (withIcon) at(3, RankAtlas.glyph(0xF6040 + icon.ordinal), icon.advance)
            at(if (withIcon) 25 else 6, left.label, length)
        }
        val rightArt = RankAtlas.frame(RankAtlas.HALF) {
            at(-3, RankAtlas.glyph(0xF6057), 145)
            at(INNER - 6 - amount, value, amount)
        }
        return listOf(left.painted(leftArt), right.painted(rightArt))
    }

    private fun PaperDialogButton.painted(art: Component): PaperDialogButton {
        // Preserve the final cursor position when long rules exceed the wire limit per component.
        val safe = if (art.children().size <= 64) art else
            art.children(art.children().chunked(32).map { Component.empty().children(it) })
        return copy(label = RankAtlas.picture(label, safe))
    }
}
