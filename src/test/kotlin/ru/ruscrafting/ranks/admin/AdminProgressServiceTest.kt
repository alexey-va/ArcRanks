package ru.ruscrafting.ranks.admin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.ruscrafting.ranks.api.RankProgressApi
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.ProgressSnapshot
import ru.ruscrafting.ranks.domain.RankCatalog
import ru.ruscrafting.ranks.domain.RankDefinition
import ru.ruscrafting.ranks.domain.RankEvaluator
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.storage.ExternalProgressResult
import java.util.UUID
import java.util.concurrent.CompletableFuture

class AdminProgressServiceTest : StringSpec({
    val playerId = UUID.fromString("00000000-0000-0000-0000-000000000001")
    val settler = RankDefinition(
        RankId("settler"), "default", 1, "ranks.settler.name", 0, 0, 0, emptyMap(),
        listOf("ranks.settler.benefit"),
    )
    val peasant = RankDefinition(
        RankId("peasant"), "rank_peasant", 2, "ranks.peasant.name", 120, 10, 80,
        mapOf(ProgressMetric.FISH_COUNT to 10L), listOf("ranks.peasant.benefit"),
    )
    val evaluator = RankEvaluator(RankCatalog(listOf(settler, peasant)))

    fun evaluation(activeMinutes: Long, fish: Long = 0) = evaluator.evaluate(
        settler.id,
        ProgressSnapshot(mapOf(ProgressMetric.ACTIVE_MINUTES to activeMinutes, ProgressMetric.FISH_COUNT to fish)),
    )

    "without a completed early goal the admin step grants only the missing full active minutes" {
        val api = RecordingProgressApi()
        val service = AdminProgressService(api) { "admin-menu:event-1" }

        service.advance(playerId, evaluation(activeMinutes = 83, fish = 9)).join() shouldBe
            AdminProgressAdvanceResult.Applied(ProgressMetric.ACTIVE_MINUTES, 37)
        api.calls shouldBe listOf(ProgressCall("admin-gui", "admin-menu:event-1", playerId, ProgressMetric.ACTIVE_MINUTES, 37))
    }

    "with a completed early goal the admin step grants only the missing early active minutes" {
        val api = RecordingProgressApi()
        val service = AdminProgressService(api) { "admin-menu:event-2" }

        service.advance(playerId, evaluation(activeMinutes = 61, fish = 10)).join() shouldBe
            AdminProgressAdvanceResult.Applied(ProgressMetric.ACTIVE_MINUTES, 19)
        api.calls shouldBe listOf(ProgressCall("admin-gui", "admin-menu:event-2", playerId, ProgressMetric.ACTIVE_MINUTES, 19))
    }

    "a ready or top rank is reported without writing progress" {
        val api = RecordingProgressApi()
        val service = AdminProgressService(api) { "unused" }
        val top = evaluator.evaluate(peasant.id, ProgressSnapshot.EMPTY)

        service.advance(playerId, evaluation(120)).join() shouldBe AdminProgressAdvanceResult.Ready
        service.advance(playerId, evaluation(80, 10)).join() shouldBe AdminProgressAdvanceResult.Ready
        service.advance(playerId, top).join() shouldBe AdminProgressAdvanceResult.TopRank
        api.calls shouldBe emptyList()
    }
})

private data class ProgressCall(
    val source: String,
    val eventId: String,
    val playerId: UUID,
    val metric: ProgressMetric,
    val delta: Long,
)

private class RecordingProgressApi : RankProgressApi {
    val calls = mutableListOf<ProgressCall>()

    override fun record(
        source: String,
        eventId: String,
        playerId: UUID,
        metric: ProgressMetric,
        delta: Long,
    ): CompletableFuture<ExternalProgressResult> {
        calls += ProgressCall(source, eventId, playerId, metric, delta)
        return CompletableFuture.completedFuture(ExternalProgressResult.APPLIED)
    }
}
