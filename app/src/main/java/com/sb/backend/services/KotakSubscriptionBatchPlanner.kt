package com.sb.backend.services

internal object KotakSubscriptionBatchPlanner {
    const val MAX_BATCH_SIZE = 3_000

    fun batches(tokens: List<String>): List<List<String>> =
        tokens.asSequence()
            .filter { it.isNotBlank() }
            .map { it.trim() }
            .distinct()
            .toList()
            .chunked(MAX_BATCH_SIZE)
}
