package com.sb.backend.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KotakSubscriptionBatchPlannerTest {

    @Test
    fun batchesTenThousandUniqueTokensWithinThreeThousandLimit() {
        val tokens = (1..10_000).map { "nse_cm|$it" }
        val batches = KotakSubscriptionBatchPlanner.batches(tokens)
        assertEquals(4, batches.size)
        assertEquals(listOf(3000, 3000, 3000, 1000), batches.map { it.size })
        assertTrue(batches.all { it.size <= KotakSubscriptionBatchPlanner.MAX_BATCH_SIZE })
        assertEquals(10_000, batches.flatten().distinct().size)
    }

    @Test
    fun trimsRemovesBlankAndDeduplicatesPreservingOrder() {
        val batches = KotakSubscriptionBatchPlanner.batches(
            listOf(" nse_cm|1 ", "", "nse_cm|1", "nse_cm|2")
        )
        assertEquals(listOf("nse_cm|1", "nse_cm|2"), batches.flatten())
    }
}
