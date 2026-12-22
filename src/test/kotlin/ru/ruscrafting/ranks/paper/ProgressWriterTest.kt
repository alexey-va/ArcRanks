package ru.ruscrafting.ranks.paper

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.ruscrafting.ranks.domain.ProgressMetric.ACTIVE_MINUTES
import ru.ruscrafting.ranks.progress.ProgressBuffer
import ru.ruscrafting.ranks.progress.ProgressMutation
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class ProgressWriterTest : StringSpec({
    "shutdown waits for the last active minute behind an earlier write without replaying either" {
        val scheduler = TestTaskScheduler()
        val callbacks = LifecycleTaskScope(scheduler)
        val player = UUID.randomUUID()
        val writes = mutableListOf<CompletableFuture<Unit>>()
        val minutes = mutableListOf<Long>()
        var updates = 0
        val buffer = ProgressBuffer(1, progressWriter(callbacks, { _, batch ->
            minutes += (batch.single() as ProgressMutation.Add).delta
            CompletableFuture<Unit>().also { writes += it }
        }) { _, _ -> updates++ })

        buffer.recordCounter(player, ACTIVE_MINUTES, 2, mapOf("active" to 2L)) shouldBe true
        val periodic = buffer.flushAll()
        buffer.recordCounter(player, ACTIVE_MINUTES, 1, mapOf("active" to 1L)) shouldBe true
        callbacks.close()
        val shutdown = buffer.flushAll()
        shutdown.isDone shouldBe false
        writes.first().complete(Unit)
        periodic.isDone shouldBe true
        minutes shouldBe listOf(2L, 1L)
        shutdown.isDone shouldBe false

        writes.last().complete(Unit)
        shutdown.isDone shouldBe true
        shutdown.join()
        buffer.pendingCount() shouldBe 0
        buffer.flushAll().isDone shouldBe true
        minutes shouldBe listOf(2L, 1L)
        scheduler.executeImmediate()
        updates shouldBe 0
    }

    "a real storage failure remains visible when the first flush starts after stop" {
        val callbacks = LifecycleTaskScope(TestTaskScheduler())
        val failure = IllegalStateException("write failed")
        val buffer = ProgressBuffer(1, progressWriter(callbacks, { _, _ ->
            CompletableFuture.failedFuture(failure)
        }) { _, _ -> error("no gameplay after stop") })

        buffer.recordCounter(UUID.randomUUID(), ACTIVE_MINUTES, 1) shouldBe true
        callbacks.close()
        shouldThrow<CompletionException> { buffer.flushAll().join() }.cause shouldBe failure
        buffer.pendingCount() shouldBe 1
    }

    "only a successful live write schedules a player update" {
        val scheduler = TestTaskScheduler()
        val callbacks = LifecycleTaskScope(scheduler)
        val player = UUID.randomUUID()
        val updates = mutableListOf<UUID>()
        val writer = progressWriter(callbacks, { _, _ -> CompletableFuture.completedFuture(Unit) }) { id, _ ->
            updates += id
        }
        val buffer = ProgressBuffer(1, writer)
        buffer.recordCounter(player, ACTIVE_MINUTES, 1)
        buffer.flushAll().join()
        updates.size shouldBe 0
        scheduler.executeImmediate()
        updates shouldBe listOf(player)

        buffer.recordCounter(player, ACTIVE_MINUTES, 1)
        buffer.flushAll().join()
        callbacks.close()
        scheduler.executeImmediate()
        updates shouldBe listOf(player)
    }
})
