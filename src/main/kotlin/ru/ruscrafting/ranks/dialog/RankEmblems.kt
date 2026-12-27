package ru.ruscrafting.ranks.dialog

import ru.ruscrafting.ranks.domain.RankId

/** Advances include BitmapProvider's trailing pixel and exclude the transparent right edge. */
internal data class RankEmblem(val index: Int, val crestAdvance: Int, val buttonAdvance: Int)

internal object RankEmblems {
    private val byId = mapOf(
        "settler" to RankEmblem(0, 28, 16),
        "peasant" to RankEmblem(1, 27, 16),
        "citizen" to RankEmblem(2, 29, 16),
        "artisan" to RankEmblem(3, 29, 16),
        "knight" to RankEmblem(4, 27, 17),
        "baron" to RankEmblem(5, 29, 16),
        "count" to RankEmblem(6, 26, 16),
        "prince" to RankEmblem(7, 29, 17),
        "caesar" to RankEmblem(8, 29, 17),
    )

    operator fun get(rank: RankId?): RankEmblem? = byId[rank?.value]
}
