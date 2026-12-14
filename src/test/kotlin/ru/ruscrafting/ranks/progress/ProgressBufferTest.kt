package ru.ruscrafting.ranks.progress

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import ru.ruscrafting.ranks.domain.ProgressMetric
import java.util.UUID
import java.util.concurrent.CompletableFuture

class ProgressBufferTest : StringSpec({
    "completed writers are released without extending old barriers to a new session" {
        val player = UUID.randomUUID()
        val write = CompletableFuture<Unit>()
        var writes = 0
        val buffer = ProgressBuffer(8) { _, _ ->
            if (++writes == 1) write else CompletableFuture.completedFuture(Unit)
        }
        val cursors = ProgressBuffer::class.java.getDeclaredField("cursors").apply { isAccessible = true }
        fun tracked() = (cursors.get(buffer) as Map<*, *>).size
        buffer.recordCounter(player, ProgressMetric.BLOCKS_PLACED, 1)
        val older = buffer.flush(player)
        val other = buffer.flushAll().thenRun {
            buffer.recordCounter(player, ProgressMetric.BLOCKS_PLACED, 2)
        }
        tracked() shouldBe 1
        write.complete(Unit)
        older.join()
        other.join()
        writes shouldBe 1
        buffer.pendingCount() shouldBe 1
        buffer.flushAll().join()
        tracked() shouldBe 0
        repeat(1_000) {
            val id = UUID(1, it.toLong())
            buffer.recordCounter(id, ProgressMetric.TRAVEL_BLOCKS, 5)
            buffer.flush(id).join()
        }
        tracked() shouldBe 0
    }

    "material-specific objectives survive a large pending batch" {
        val player = UUID.randomUUID()
        val writes = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, batch ->
            writes += batch
            CompletableFuture.completedFuture(Unit)
        }
        (1..256).forEach { index ->
            buffer.recordCounter(player, ProgressMetric.PRODUCTION_ACTIONS, 1, mapOf("craft:item_$index" to 1L)) shouldBe true
        }
        buffer.flush(player).join()
        val mutation = writes.single().single() as ProgressMutation.Add
        mutation.delta shouldBe 256
        mutation.questDeltas.size shouldBe 256
        mutation.questDeltas.values.sum() shouldBe 256
    }

    "quest actions retain event order across metric aggregation" {
        val player = UUID.randomUUID()
        val writes = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, batch ->
            writes += batch
            CompletableFuture.completedFuture(Unit)
        }

        buffer.recordCounter(player, ProgressMetric.PRODUCTION_ACTIONS, 1, mapOf("craft:iron" to 1L)) shouldBe true
        buffer.recordCounter(player, ProgressMetric.CROPS_HARVESTED, 1, mapOf("harvest:wheat" to 1L)) shouldBe true
        buffer.recordCounter(player, ProgressMetric.PRODUCTION_ACTIONS, 1, mapOf("craft:iron" to 1L)) shouldBe true
        buffer.flush(player).join()

        val actions = writes.single().filterIsInstance<ProgressMutation.Add>()
            .flatMap { it.questActions }
            .sortedBy(QuestAction::sequence)
        actions.map(QuestAction::objective) shouldBe listOf("craft:iron", "harvest:wheat", "craft:iron")
        actions.map(QuestAction::sequence) shouldBe listOf(1L, 2L, 3L)
    }

    "counter writes add and maximum writes keep the highest value" {
        val player = UUID.randomUUID()
        val writes = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, batch ->
            writes += batch
            CompletableFuture.completedFuture(Unit)
        }

        buffer.recordCounter(player, ProgressMetric.CROPS_HARVESTED, 2) shouldBe true
        buffer.recordCounter(player, ProgressMetric.CROPS_HARVESTED, 3) shouldBe true
        buffer.recordMaximum(player, ProgressMetric.WEALTH_PEAK, 100) shouldBe true
        buffer.recordMaximum(player, ProgressMetric.WEALTH_PEAK, 80) shouldBe true
        buffer.flush(player).join()

        writes.single().shouldContainExactlyInAnyOrder(
            ProgressMutation.Add(ProgressMetric.CROPS_HARVESTED, 5),
            ProgressMutation.Maximum(ProgressMetric.WEALTH_PEAK, 100),
        )
        buffer.pendingCount() shouldBe 0
    }

    "capacity rejects only a new player metric entry" {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val buffer = ProgressBuffer(maximumEntries = 1) { _, _ -> CompletableFuture.completedFuture(Unit) }

        buffer.recordCounter(first, ProgressMetric.BLOCKS_PLACED, 1) shouldBe true
        buffer.recordCounter(first, ProgressMetric.BLOCKS_PLACED, 1) shouldBe true
        buffer.recordCounter(second, ProgressMetric.BLOCKS_PLACED, 1) shouldBe false
        buffer.pendingCount() shouldBe 1
        buffer.rejectedCount() shouldBe 1L
    }

    "owned capacity is retained through failed in-flight merge and released after durable retry" {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val write = CompletableFuture<Unit>()
        var attempts = 0
        val buffer = ProgressBuffer(maximumEntries = 1) { _, _ ->
            if (++attempts == 1) write else CompletableFuture.completedFuture(Unit)
        }
        buffer.recordCounter(first, ProgressMetric.BLOCKS_PLACED, 1, mapOf("place" to 1L)) shouldBe true
        val barrier = buffer.flush(first)
        buffer.recordCounter(first, ProgressMetric.BLOCKS_PLACED, 1, mapOf("place" to 1L)) shouldBe true
        buffer.recordCounter(second, ProgressMetric.BLOCKS_PLACED, 1) shouldBe false
        write.completeExceptionally(IllegalStateException("delayed disk failure"))
        runCatching { barrier.join() }
        buffer.pendingCount() shouldBe 1
        buffer.recordCounter(second, ProgressMetric.BLOCKS_PLACED, 1) shouldBe false
        buffer.flush(first).join()
        buffer.pendingCount() shouldBe 0
        buffer.recordCounter(second, ProgressMetric.BLOCKS_PLACED, 1) shouldBe true
    }

    "lowered dynamic capacity preserves owned entries and accepts their updates" {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val third = UUID.randomUUID()
        var capacity = 2
        val delivered = mutableMapOf<UUID, List<ProgressMutation>>()
        val buffer = ProgressBuffer({ capacity }) { playerId, mutations ->
            delivered[playerId] = mutations
            CompletableFuture.completedFuture(Unit)
        }

        buffer.recordCounter(first, ProgressMetric.BLOCKS_PLACED, 1) shouldBe true
        buffer.recordCounter(second, ProgressMetric.BLOCKS_PLACED, 2) shouldBe true

        capacity = 1
        buffer.recordCounter(first, ProgressMetric.BLOCKS_PLACED, 3) shouldBe true
        buffer.recordCounter(second, ProgressMetric.BLOCKS_PLACED, 4) shouldBe true
        buffer.recordCounter(third, ProgressMetric.BLOCKS_PLACED, 1) shouldBe false
        buffer.pendingCount() shouldBe 2
        buffer.flushAll().join()

        delivered[first] shouldBe listOf(ProgressMutation.Add(ProgressMetric.BLOCKS_PLACED, 4))
        delivered[second] shouldBe listOf(ProgressMutation.Add(ProgressMetric.BLOCKS_PLACED, 6))
        buffer.pendingCount() shouldBe 0
    }

    "failed flush restores the exact mutations" {
        val player = UUID.randomUUID()
        var fail = true
        val delivered = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, batch ->
            if (fail) CompletableFuture.failedFuture(IllegalStateException("storage down"))
            else CompletableFuture.completedFuture(Unit).also { delivered += batch }
        }

        buffer.recordCounter(player, ProgressMetric.PRODUCTION_ACTIONS, 4)
        runCatching { buffer.flush(player).join() }
        buffer.pendingCount() shouldBe 1

        fail = false
        buffer.flush(player).join()
        delivered.single() shouldBe listOf(ProgressMutation.Add(ProgressMetric.PRODUCTION_ACTIONS, 4))
        buffer.pendingCount() shouldBe 0
    }

    "failed flush retries merged quest deltas without losing per-objective amounts" {
        val player = UUID.randomUUID()
        var fail = true
        val delivered = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, batch ->
            if (fail) CompletableFuture.failedFuture(IllegalStateException("storage down"))
            else CompletableFuture.completedFuture(Unit).also { delivered += batch }
        }

        buffer.recordCounter(
            player,
            ProgressMetric.CROPS_HARVESTED,
            4,
            mapOf("path.farming" to 2L, "path.farming.special" to 1L),
        ) shouldBe true
        buffer.recordCounter(
            player,
            ProgressMetric.CROPS_HARVESTED,
            3,
            mapOf("path.farming" to 5L, "path.industry" to 2L),
        ) shouldBe true

        runCatching { buffer.flush(player).join() }
        buffer.pendingCount() shouldBe 1

        fail = false
        buffer.flush(player).join()
        val retried = delivered.single().single() as ProgressMutation.Add
        retried.metric shouldBe ProgressMetric.CROPS_HARVESTED
        retried.delta shouldBe 7L
        retried.questDeltas shouldBe mapOf(
            "path.farming" to 7L,
            "path.farming.special" to 1L,
            "path.industry" to 2L,
        )
        retried.questActions.map(QuestAction::objective) shouldBe listOf(
            "path.farming",
            "path.farming.special",
            "path.farming",
            "path.industry",
        )
        retried.questActions.map(QuestAction::sequence) shouldBe listOf(1L, 2L, 3L, 4L)
        buffer.pendingCount() shouldBe 0
    }

    "quest action overflow rejects before mutation and counts in-flight ownership" {
        val player = UUID.randomUUID()
        val completion = CompletableFuture<Unit>()
        val writes = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 1) { _, batch ->
            writes += batch
            completion
        }
        val initial = (0 until 4096).associate { index -> "quest_$index" to 1L }

        buffer.recordCounter(player, ProgressMetric.PRODUCTION_ACTIONS, 4096, initial) shouldBe true
        val firstFlush = buffer.flush(player)
        buffer.recordCounter(player, ProgressMetric.PRODUCTION_ACTIONS, 1, mapOf("overflow" to 1L)) shouldBe false
        buffer.rejectedCount() shouldBe 1L
        buffer.pendingCount() shouldBe 0

        completion.complete(Unit)
        firstFlush.join()
        val persisted = writes.single().single() as ProgressMutation.Add
        persisted.delta shouldBe 4096L
        persisted.questDeltas shouldBe initial
        persisted.questActions.size shouldBe 4096
        persisted.questActions.none { it.objective == "overflow" } shouldBe true
    }

    "writes arriving during a flush remain pending for the next flush" {
        val player = UUID.randomUUID()
        val firstCompletion = CompletableFuture<Unit>()
        val batches = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, batch ->
            batches += batch
            if (batches.size == 1) firstCompletion else CompletableFuture.completedFuture(Unit)
        }

        buffer.recordCounter(player, ProgressMetric.TRAVEL_BLOCKS, 10)
        val firstFlush = buffer.flush(player)
        buffer.recordCounter(player, ProgressMetric.TRAVEL_BLOCKS, 3)
        firstCompletion.complete(Unit)
        firstFlush.join()
        buffer.flush(player).join()

        batches shouldBe listOf(
            listOf(ProgressMutation.Add(ProgressMetric.TRAVEL_BLOCKS, 10)),
            listOf(ProgressMutation.Add(ProgressMetric.TRAVEL_BLOCKS, 3)),
        )
    }

    "flush is a barrier for writes accepted while an earlier batch is in flight" {
        val player = UUID.randomUUID()
        val firstCompletion = CompletableFuture<Unit>()
        val batches = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, batch ->
            batches += batch
            if (batches.size == 1) firstCompletion else CompletableFuture.completedFuture(Unit)
        }

        buffer.recordCounter(player, ProgressMetric.TRAVEL_BLOCKS, 10)
        buffer.flush(player)
        buffer.recordCounter(player, ProgressMetric.TRAVEL_BLOCKS, 3)
        val barrier = buffer.flush(player)

        barrier.isDone shouldBe false
        firstCompletion.complete(Unit)
        barrier.join()

        batches shouldBe listOf(
            listOf(ProgressMutation.Add(ProgressMetric.TRAVEL_BLOCKS, 10)),
            listOf(ProgressMutation.Add(ProgressMetric.TRAVEL_BLOCKS, 3)),
        )
        buffer.pendingCount() shouldBe 0
    }

    "flush barrier is bounded and does not wait for writes accepted after the call" {
        val player = UUID.randomUUID()
        val firstCompletion = CompletableFuture<Unit>()
        val secondCompletion = CompletableFuture<Unit>()
        val batches = mutableListOf<List<ProgressMutation>>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, batch ->
            batches += batch
            when (batches.size) {
                1 -> firstCompletion
                2 -> secondCompletion
                else -> CompletableFuture.completedFuture(Unit)
            }
        }

        buffer.recordCounter(player, ProgressMetric.TRAVEL_BLOCKS, 10)
        buffer.flush(player)
        buffer.recordCounter(player, ProgressMetric.TRAVEL_BLOCKS, 3)
        val barrier = buffer.flush(player)
        firstCompletion.complete(Unit)
        batches.size shouldBe 2

        buffer.recordCounter(player, ProgressMetric.TRAVEL_BLOCKS, 4)
        secondCompletion.complete(Unit)
        barrier.join()

        barrier.isDone shouldBe true
        buffer.pendingCount() shouldBe 1
        buffer.flush(player).join()
        batches.last() shouldBe listOf(ProgressMutation.Add(ProgressMetric.TRAVEL_BLOCKS, 4))
    }

    "flushAll waits for an in-flight batch even when no mutation is pending" {
        val player = UUID.randomUUID()
        val completion = CompletableFuture<Unit>()
        val buffer = ProgressBuffer(maximumEntries = 8) { _, _ -> completion }

        buffer.recordCounter(player, ProgressMetric.BLOCKS_PLACED, 2)
        buffer.flush(player)
        val barrier = buffer.flushAll()

        barrier.isDone shouldBe false
        completion.complete(Unit)
        barrier.join()
        barrier.isDone shouldBe true
        buffer.pendingCount() shouldBe 0
    }
})
