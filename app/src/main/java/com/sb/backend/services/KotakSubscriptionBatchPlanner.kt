package com.sb.backend.services

internal object KotakSubscriptionBatchPlanner {
    const val MAX_BATCH_SIZE = 3_000
    const val MAX_TOTAL_SUBSCRIPTIONS = 3_000
    const val RESERVED_INDEX_SUBSCRIPTIONS = 4
    const val MAX_SCRIP_SUBSCRIPTIONS = MAX_TOTAL_SUBSCRIPTIONS - RESERVED_INDEX_SUBSCRIPTIONS

    data class PrioritySelection(
        val selected: List<String>,
        val evicted: List<String>,
        val rejected: List<String>
    )

    fun prioritySelection(
        current: List<String>,
        requested: List<String>,
        limit: Int
    ): PrioritySelection {
        require(limit >= 0)
        val selected = current.filter { it.isNotBlank() }.map { it.trim() }.distinct().toMutableList()
        val evicted = mutableListOf<String>()
        val rejected = mutableListOf<String>()
        requested.filter { it.isNotBlank() }.map { it.trim() }.distinct().forEach { token ->
            if (token in selected) return@forEach
            while (selected.size >= limit && selected.isNotEmpty()) {
                evicted.add(selected.removeAt(selected.lastIndex))
            }
            if (selected.size >= limit) {
                rejected.add(token)
            } else {
                selected.add(token)
            }
        }
        return PrioritySelection(selected, evicted, rejected)
    }

    fun batches(tokens: List<String>): List<List<String>> =
        tokens.asSequence()
            .filter { it.isNotBlank() }
            .map { it.trim() }
            .distinct()
            .toList()
            .chunked(MAX_BATCH_SIZE)
}
