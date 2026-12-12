package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextDecoration
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogBody
import ru.ruscrafting.ranks.domain.RankId

/** The heading and button emblems are paired by rank ID. */
internal object RankEmblems {
    private val headingFont = Key.key("arc:rank_emblems")
    private val buttonFont = Key.key("arc:rank_buttons")

    private fun glyph(font: Key, codePoint: Int): Component =
        Component.text(String(Character.toChars(codePoint)), NamedTextColor.WHITE)
            .font(font)
            .shadowColor(ShadowColor.none())
            .decoration(TextDecoration.ITALIC, false)
            .decoration(TextDecoration.BOLD, false)

    private data class Emblem(val heading: Component, val button: Component)

    private fun emblem(index: Int, rightInset: Int): Emblem = Emblem(
        // BitmapProvider trims the right transparent edge of each 64px heading.
        glyph(headingFont, 0x10B000 + index).append(DialogTextLayout.spacing.padding(rightInset)),
        glyph(buttonFont, 0x10B010 + index),
    )

    private val symbols = mapOf(
        "settler" to emblem(0, 4),
        "peasant" to emblem(1, 7),
        "citizen" to emblem(2, 3),
        "artisan" to emblem(3, 3),
        "knight" to emblem(4, 7),
        "baron" to emblem(5, 3),
        "count" to emblem(6, 10),
        "prince" to emblem(7, 3),
        "caesar" to emblem(8, 3),
    )

    fun buttonLabel(id: RankId, caption: Component): Component {
        val icon = symbols[id.value]?.button ?: return caption
        return Component.text().append(icon).append(Component.space()).append(caption).build()
    }

    fun heading(id: RankId, caption: Component, content: PaperDialogBody): PaperDialogBody {
        val title = DialogDecoration.library().headingBody(
            caption, 244, DialogDecoration.HeadingStyle.DIAMOND,
        ).text
        // Separate message widgets add 18 px (4 + 10 + 4). Split those two native lines
        // around the caption, keeping the panel at the same height as before.
        val block = Component.text()
        symbols[id.value]?.let { block.append(it.heading).append(Component.text("\n".repeat(8))) }
        block.append(title).append(Component.text("\n\n")).append(content.text)
        return PaperDialogBody(block.build(), maxOf(244, content.width))
    }
}
