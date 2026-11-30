package com.sb.backend.services

internal object KotakSubscriptionBatchPlanner {
    const val MAX_BATCH_SIZE = 3_000
    const val MAX_TOTAL_SUBSCRIPTIONS = 3_000
    const val RESERVED_INDEX_SUBSCRIPTIONS = 4
    const val MAX_SCRIP_SUBSCRIPTIONS = MAX_TOTAL_SUBSCRIPTIONS - RESERVED_INDEX_SUBSCRIPTIONS

    fun batches(tokens: List<String>): List<List<String>> =
        tokens.asSequence()
            .filter { it.isNotBlank() }
            .map { it.trim() }
            .distinct()
            .toList()
            .chunked(MAX_BATCH_SIZE)
}
