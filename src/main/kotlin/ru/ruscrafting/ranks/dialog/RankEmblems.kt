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

    fun heading(id: RankId, caption: Component, width: Int = 244): PaperDialogBody {
        val title = DialogDecoration.library().headingBody(
            caption, minOf(width, 244), DialogDecoration.HeadingStyle.DIAMOND,
        ).text
        val icon = symbols[id.value] ?: return PaperDialogBody(title, width)
        // A custom bitmap does not expand Minecraft's 9px line. Anchor the caption on the eighth
        // line in the same widget so the icon keeps its space even when the dialog is scrolled.
        return PaperDialogBody(
            Component.empty().append(icon).append(Component.text("\n".repeat(7))).append(title),
            width,
        )
    }
}
