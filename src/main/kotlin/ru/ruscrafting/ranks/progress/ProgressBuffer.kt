package ru.ruscrafting.ranks.progress

import ru.ruscrafting.ranks.domain.ProgressMetric
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong

// A pending batch can span every vanilla material/species during a storage outage.
private const val MAX_QUEST_OBJECTIVES = 4096
// The queued action list is capped globally at MAX_QUEST_OBJECTIVES, including batches
// handed to the writer but not settled yet. Keeping this fixed also bounds one metric's
// merged list when maximumEntries is configured above the action safety limit.

data class QuestAction(
    val sequence: Long,
    val objective: String,
    val amount: Long,
) {
    init {
        require(sequence > 0L) { "Quest action sequence must be positive" }
        require(objective.matches(QUEST_OBJECTIVE_PATTERN)) { "Invalid quest objective: $objective" }
        require(amount > 0L) { "Quest action amount must be positive" }
    }

    private companion object {
        val QUEST_OBJECTIVE_PATTERN = Regex("[a-z0-9_.:-]{1,96}")
    }
}

sealed interface ProgressMutation {
    val metric: ProgressMetric

    data class Add(
        override val metric: ProgressMetric,
        val delta: Long,
        val questDeltas: Map<String, Long> = emptyMap(),
        val questActions: List<QuestAction> = emptyList(),
    ) : ProgressMutation {
        init {
            require(questDeltas.size <= MAX_QUEST_OBJECTIVES && questDeltas.all { (key, value) -> key.matches(QUEST_OBJECTIVE_PATTERN) && value > 0 })
            require(questActions.size <= MAX_QUEST_OBJECTIVES)
            require(delta > 0) { "Progress counter delta must be positive" }
        }

        private companion object {
            val QUEST_OBJECTIVE_PATTERN = Regex("[a-z0-9_.:-]{1,96}")
        }
    }

    data class Maximum(override val metric: ProgressMetric, val value: Long) : ProgressMutation {
        init {
            require(value >= 0) { "Progress maximum must not be negative" }
        }
    }
}

class ProgressBuffer(
    private val maximumEntriesProvider: () -> Int,
    private val writer: (UUID, List<ProgressMutation>) -> CompletableFuture<Unit>,
) {
    constructor(
        maximumEntries: Int,
        writer: (UUID, List<ProgressMutation>) -> CompletableFuture<Unit>,
    ) : this(fixedCapacity(maximumEntries), writer)

    private val lock = Any()
    private val pending = mutableMapOf<UUID, MutableMap<ProgressMetric, SequencedMutation>>()
    private val inFlight = mutableMapOf<UUID, InFlightBatch>()
    private val ownedKeys = mutableSetOf<Pair<UUID, ProgressMetric>>()
    private var pendingEntries = 0
    private var queuedActionCount = 0L
    // A waiting flush keeps its own cursor even if a new write starts after the last commit.
    private class Cursor(var accepted: Long = 0, var persisted: Long = 0)
    private class FlushTarget(val playerId: UUID, val cursor: Cursor, val sequence: Long = cursor.accepted)
    private val cursors = mutableMapOf<UUID, Cursor>()
    private val rejectedMutations = AtomicLong()
    private var sequence = 0L

    fun recordCounter(playerId: UUID, metric: ProgressMetric, delta: Long, questDeltas: Map<String, Long> = emptyMap()): Boolean {
        require(delta > 0) { "Progress counter delta must be positive" }
        return record(playerId, ProgressMutation.Add(metric, delta, questDeltas))
    }

    fun recordMaximum(playerId: UUID, metric: ProgressMetric, value: Long): Boolean {
        require(value >= 0) { "Progress maximum must not be negative" }
        return record(playerId, ProgressMutation.Maximum(metric, value))
    }

    /**
     * Persists every mutation accepted before this call, including mutations queued while an
     * earlier batch is already in flight. Mutations accepted afterwards do not extend the barrier.
     */
    fun flush(playerId: UUID): CompletableFuture<Unit> {
        val target = synchronized(lock) { cursors[playerId]?.let { FlushTarget(playerId, it) } }
            ?: return CompletableFuture.completedFuture(Unit)
        return flushThrough(target)
    }

    fun flushAll(): CompletableFuture<Unit> {
        val targets = synchronized(lock) {
            if (cursors.isEmpty()) return CompletableFuture.completedFuture(Unit)
            cursors.map { (playerId, cursor) -> FlushTarget(playerId, cursor) }
        }
        return CompletableFuture.allOf(
            *targets.map(::flushThrough).toTypedArray(),
        ).thenApply { Unit }
    }

    fun pendingCount(): Int = synchronized(lock) { pendingEntries }

    private fun record(playerId: UUID, mutation: ProgressMutation): Boolean = synchronized(lock) {
        val keyAlreadyOwned = (playerId to mutation.metric) in ownedKeys
        val maximumEntries = maximumEntriesProvider().also {
            require(it > 0) { "Progress buffer capacity must be positive" }
        }
        if (!keyAlreadyOwned && ownedKeys.size >= maximumEntries) {
            rejectedMutations.incrementAndGet()
            return@synchronized false
        }
        val add = mutation as? ProgressMutation.Add
        val generatedActionCount = add?.takeIf { it.questActions.isEmpty() }?.questDeltas?.size ?: 0
        val incomingActionCount = add?.questActions?.size?.takeIf { it > 0 } ?: generatedActionCount
        val maximumQuestActions = MAX_QUEST_OBJECTIVES.toLong()
        if (queuedActionCount > maximumQuestActions - incomingActionCount.toLong()) {
            rejectedMutations.incrementAndGet()
            return@synchronized false
        }
        val acceptedMutation: ProgressMutation
        val acceptedSequence: Long
        if (add != null && generatedActionCount > 0) {
            val actions = add.questDeltas.entries.map { (objective, amount) ->
                QuestAction(nextSequence(), objective, amount)
            }
            acceptedMutation = add.copy(questActions = actions)
            acceptedSequence = actions.last().sequence
        } else {
            acceptedMutation = mutation
            acceptedSequence = nextSequence()
        }
        cursors.getOrPut(playerId) { Cursor() }.accepted = acceptedSequence
        merge(playerId, SequencedMutation(acceptedMutation, acceptedSequence))
        true
    }

    fun rejectedCount(): Long = rejectedMutations.get()

    private fun flushThrough(target: FlushTarget): CompletableFuture<Unit> {
        val playerId = target.playerId
        val batchCompletion = synchronized(lock) {
            if (target.cursor.persisted >= target.sequence) {
                return CompletableFuture.completedFuture(Unit)
            }
            inFlight[playerId]?.let { return@synchronized it.completion }

            val batch = pending.remove(playerId)?.values?.sortedBy { it.mutation.metric.ordinal }.orEmpty()
            if (batch.isEmpty()) {
                return CompletableFuture.failedFuture(
                    IllegalStateException("Progress buffer lost accepted sequence ${target.sequence} for $playerId"),
                )
            }
            pendingEntries -= batch.size
            val writerFuture = runCatching { writer(playerId, batch.map(SequencedMutation::mutation)) }
                .getOrElse(CompletableFuture<Unit>::failedFuture)
            val settled = CompletableFuture<Unit>()
            val flight = InFlightBatch(
                batch.maxOf(SequencedMutation::sequence),
                batch.sumOf { it.mutation.questActionCount() },
                settled,
            )
            inFlight[playerId] = flight
            writerFuture.whenComplete { _, failure ->
                synchronized(lock) {
                    if (inFlight[playerId] === flight) inFlight.remove(playerId)
                    queuedActionCount -= flight.questActionCount
                    if (failure == null) {
                        batch.forEach {
                            if (pending[playerId]?.containsKey(it.mutation.metric) != true) {
                                ownedKeys -= playerId to it.mutation.metric
                            }
                        }
                        val cursor = target.cursor
                        cursor.persisted = maxOf(cursor.persisted, flight.maximumSequence)
                        if (cursor.persisted == cursor.accepted) cursors.remove(playerId, cursor)
                    } else {
                        batch.forEach { merge(playerId, it) }
                    }
                }
                if (failure == null) settled.complete(Unit) else settled.completeExceptionally(failure)
            }
            settled
        }
        return batchCompletion.thenCompose { flushThrough(target) }
    }

    private fun merge(playerId: UUID, incoming: SequencedMutation) {
        val player = pending.getOrPut(playerId) { mutableMapOf() }
        val mutation = incoming.mutation
        val current = player[mutation.metric]
        val merged = when {
            current == null -> incoming
            current.mutation is ProgressMutation.Add && mutation is ProgressMutation.Add ->
                SequencedMutation(
                    ProgressMutation.Add(mutation.metric, Math.addExact(current.mutation.delta, mutation.delta),
                        (current.mutation.questDeltas.keys + mutation.questDeltas.keys).associateWith { key ->
                            Math.addExact(current.mutation.questDeltas[key] ?: 0, mutation.questDeltas[key] ?: 0)
                        },
                        mergeQuestActions(current.mutation.questActions, mutation.questActions)),
                    maxOf(current.sequence, incoming.sequence),
                )
            current.mutation is ProgressMutation.Maximum && mutation is ProgressMutation.Maximum ->
                SequencedMutation(
                    ProgressMutation.Maximum(mutation.metric, maxOf(current.mutation.value, mutation.value)),
                    maxOf(current.sequence, incoming.sequence),
                )
            else -> throw IllegalArgumentException("Metric ${mutation.metric} cannot mix counter and maximum aggregation")
        }
        if (current == null) pendingEntries++
        ownedKeys += playerId to mutation.metric
        queuedActionCount += merged.mutation.questActionCount() - (current?.mutation?.questActionCount() ?: 0)
        player[mutation.metric] = merged
    }

    private data class SequencedMutation(val mutation: ProgressMutation, val sequence: Long)

    private data class InFlightBatch(
        val maximumSequence: Long,
        val questActionCount: Int,
        val completion: CompletableFuture<Unit>,
    )

    private fun nextSequence(): Long {
        sequence = Math.addExact(sequence, 1L)
        return sequence
    }

    private fun ProgressMutation.questActionCount(): Int =
        (this as? ProgressMutation.Add)?.questActions?.size ?: 0

    private fun mergeQuestActions(current: List<QuestAction>, incoming: List<QuestAction>): List<QuestAction> {
        if (current.isEmpty()) return incoming
        if (incoming.isEmpty()) return current
        val merged = ArrayList<QuestAction>(current.size + incoming.size)
        var left = 0
        var right = 0
        while (left < current.size || right < incoming.size) {
            val action = if (right >= incoming.size || left < current.size && current[left].sequence <= incoming[right].sequence) {
                current[left++]
            } else incoming[right++]
            val previous = merged.lastOrNull()
            if (previous != null && previous.objective == action.objective && previous.sequence + 1L == action.sequence) {
                merged[merged.lastIndex] = previous.copy(amount = Math.addExact(previous.amount, action.amount))
            } else {
                merged += action
            }
        }
        return merged
    }

    private companion object {
        fun fixedCapacity(maximumEntries: Int): () -> Int {
            require(maximumEntries > 0) { "Progress buffer capacity must be positive" }
            return { maximumEntries }
        }
    }
}
