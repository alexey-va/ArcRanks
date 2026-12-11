package ru.ruscrafting.ranks.domain

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class RankEvaluatorTest : StringSpec({
    val settler = RankDefinition(
        RankId("settler"), "default", 1, "ranks.settler.name", 0, 0, 0, emptyMap(),
        listOf("ranks.settler.benefit"),
    )
    val peasant = RankDefinition(
        RankId("peasant"), "rank_peasant", 2, "ranks.peasant.name", 120, 10, 100,
        mapOf(ProgressMetric.FISH_COUNT to 100L, ProgressMetric.HARVEST_COUNT to 400L),
        listOf("ranks.peasant.benefit"),
    )
    val evaluator = RankEvaluator(RankCatalog(listOf(settler, peasant)))

    fun evaluate(vararg counters: Pair<ProgressMetric, Long>): RankEvaluation =
        evaluator.evaluate(settler.id, ProgressSnapshot(counters.toMap()))

    "full active time makes a rank ready without any goals" {
        val result = evaluate(ProgressMetric.ACTIVE_MINUTES to 120L)

        result.eligibility shouldBe RankEligibility.READY
        result.earlyGoals.none(EarlyGoalProgress::completed) shouldBe true
        result.activeMinutesRequired shouldBe 120L
        result.recommendation shouldBe null
    }

    "the early time gate is required even if every early goal is complete" {
        val result = evaluate(
            ProgressMetric.ACTIVE_MINUTES to 99L,
            ProgressMetric.FISH_COUNT to 100L,
            ProgressMetric.HARVEST_COUNT to 400L,
        )

        result.eligibility shouldBe RankEligibility.CORE_INCOMPLETE
        result.recommendation shouldBe NextStep.ActiveMinutes(1)
        result.activeMinutesRequired shouldBe 120L
    }

    "the early time boundary and any one goal make a rank ready" {
        val result = evaluate(
            ProgressMetric.ACTIVE_MINUTES to 100L,
            ProgressMetric.FISH_COUNT to 100L,
        )

        result.eligibility shouldBe RankEligibility.READY
        result.earlyGoals.filter(EarlyGoalProgress::completed) shouldBe
            listOf(EarlyGoalProgress(ProgressMetric.FISH_COUNT, 100, 100))
        result.activeMinutesRequired shouldBe 120L
        result.recommendation shouldBe null
    }

    "legacy path progress cannot substitute for a concrete early goal" {
        val result = evaluate(
            ProgressMetric.ACTIVE_MINUTES to 119L,
            ProgressMetric.CROPS_HARVESTED to 10_000L,
            ProgressMetric.TRADE_ACTIONS to 10_000L,
            ProgressMetric.FISH_COUNT to 95L,
            ProgressMetric.HARVEST_COUNT to 390L,
        )

        result.eligibility shouldBe RankEligibility.CORE_INCOMPLETE
        result.recommendation shouldBe NextStep.EarlyGoal(ProgressMetric.HARVEST_COUNT, 10)
    }

    "top rank has no next step or early goals" {
        val result = evaluator.evaluate(peasant.id, ProgressSnapshot.EMPTY)

        result.eligibility shouldBe RankEligibility.TOP_RANK
        result.nextRank shouldBe null
        result.earlyGoals shouldBe emptyList()
        result.recommendation shouldBe null
    }
})
