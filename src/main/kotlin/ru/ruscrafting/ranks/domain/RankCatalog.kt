package ru.ruscrafting.ranks.domain

const val MAX_RANK_PRICE_COINS = 1_000_000_000L

@JvmInline
value class RankId(val value: String) {
    init {
        require(value.matches(Regex("[a-z0-9_-]{1,40}"))) { "Unsafe rank id: $value" }
    }

    override fun toString(): String = value
}

data class RankDefinition(
    val id: RankId,
    val luckPermsGroup: String,
    val order: Int,
    val displayNameKey: String,
    val activeMinutesRequired: Long,
    val priceCoins: Long,
    val earlyMinutes: Long,
    val earlyGoals: Map<ProgressMetric, Long>,
    val benefitKeys: List<String>,
    val benefitSections: List<RankBenefitSection> = emptyList(),
) {
    init {
        require(luckPermsGroup.matches(Regex("[a-z0-9_-]{1,64}"))) { "Unsafe LuckPerms group: $luckPermsGroup" }
        require(order > 0) { "Rank order must be positive" }
        require(displayNameKey.isNotBlank()) { "Rank display name key must not be blank" }
        if (order == 1) {
            require(activeMinutesRequired == 0L && earlyMinutes == 0L) {
                "Rank $id must have zero active-minutes and early-minutes"
            }
            require(priceCoins == 0L) { "Rank $id must have zero price-coins" }
            require(earlyGoals.isEmpty()) { "Rank $id must have empty early-goals" }
        } else {
            require(priceCoins in 1..MAX_RANK_PRICE_COINS) { "Rank $id price-coins must be in 1..$MAX_RANK_PRICE_COINS" }
            require(earlyMinutes > 0 && earlyMinutes < activeMinutesRequired) {
                "Rank $id early-minutes must be positive and below active-minutes"
            }
            require(earlyGoals.size in 1..3) { "Rank $id must have one to three early-goals" }
            require(earlyGoals.keys.all { it in ProgressMetric.EARLY_PROMOTION_ACTIVITY_METRICS }) {
                "Rank $id early-goals must use promotion activity counters"
            }
            require(earlyGoals.values.all { it > 0 }) { "Rank $id early-goals must be positive" }
        }
        require(benefitKeys.isNotEmpty() && benefitKeys.none(String::isBlank)) { "Every rank needs player-facing benefits" }
        require(benefitSections.map(RankBenefitSection::startIndex) == benefitSections.map(RankBenefitSection::startIndex).sorted()) {
            "Rank benefit sections must be ordered"
        }
        require(benefitSections.map(RankBenefitSection::startIndex).distinct().size == benefitSections.size) {
            "Rank benefit section starts must be unique"
        }
        require(benefitSections.all { it.startIndex in benefitKeys.indices }) {
            "Rank benefit section starts must point at an existing benefit"
        }
        require(benefitSections.none { it.titleKey.isBlank() }) { "Rank benefit section title keys must not be blank" }
    }
}

data class RankBenefitSection(
    val startIndex: Int,
    val titleKey: String,
)

class RankCatalog(definitions: List<RankDefinition>) {
    val ranks: List<RankDefinition> = definitions.sortedBy(RankDefinition::order)
    private val byId = ranks.associateBy(RankDefinition::id)
    private val byGroup = ranks.associateBy(RankDefinition::luckPermsGroup)

    init {
        require(ranks.isNotEmpty()) { "Rank catalog must not be empty" }
        require(ranks.size <= 9) { "Rank catalog may contain at most nine ranks until GUI layout is expanded" }
        require(byId.size == ranks.size) { "Rank ids must be unique" }
        require(ranks.map(RankDefinition::luckPermsGroup).distinct().size == ranks.size) {
            "LuckPerms progression groups must be unique"
        }
        require(ranks.map(RankDefinition::order) == (1..ranks.size).toList()) { "Rank order must be contiguous from one" }
        ranks.zipWithNext().forEach { (previous, next) ->
            require(next.earlyMinutes > previous.activeMinutesRequired) {
                "Rank ${next.id} early-minutes must exceed rank ${previous.id} active-minutes"
            }
        }
    }

    fun require(id: RankId): RankDefinition = requireNotNull(byId[id]) { "Unknown rank id: $id" }

    fun byGroup(group: String): RankDefinition? = byGroup[group]

    fun next(id: RankId): RankDefinition? = ranks.getOrNull(require(id).order)
}
