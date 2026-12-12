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

/** arc:rank_emblems is independent of the small TAB/chat badges and of the configured rank order. */
internal object RankEmblems {
    private val font = Key.key("arc:rank_emblems")

    // BitmapProvider trims the right transparent edge. Restore the measured centre of each 64px image.
    private fun symbol(codePoint: Int, rightInset: Int): Component =
        Component.text(String(Character.toChars(codePoint)), NamedTextColor.WHITE)
            .font(font)
            .shadowColor(ShadowColor.none())
            .decoration(TextDecoration.ITALIC, false)
            .decoration(TextDecoration.BOLD, false)
            .append(DialogTextLayout.spacing.padding(rightInset))

    private val symbols = mapOf(
        "settler" to symbol(0x10B000, 4),
        "peasant" to symbol(0x10B001, 7),
        "citizen" to symbol(0x10B002, 3),
        "artisan" to symbol(0x10B003, 3),
        "knight" to symbol(0x10B004, 7),
        "baron" to symbol(0x10B005, 3),
        "count" to symbol(0x10B006, 10),
        "prince" to symbol(0x10B007, 3),
        "caesar" to symbol(0x10B008, 3),
    )

    fun heading(id: RankId, caption: Component, content: PaperDialogBody): PaperDialogBody {
        val title = DialogDecoration.library().headingBody(
            caption, 244, DialogDecoration.HeadingStyle.DIAMOND,
        ).text
        // Separate message widgets add 18 px (4 + 10 + 4). Split those two native lines
        // around the caption, keeping the panel at the same height as before.
        val block = Component.text()
        symbols[id.value]?.let { block.append(it).append(Component.text("\n".repeat(8))) }
        block.append(title).append(Component.text("\n\n")).append(content.text)
        return PaperDialogBody(block.build(), maxOf(244, content.width))
    }
}
