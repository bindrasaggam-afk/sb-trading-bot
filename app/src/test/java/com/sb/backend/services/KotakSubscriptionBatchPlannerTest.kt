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
    fun subscriptionBudgetReservesIndexSlotsWithinBrokerTotalLimit() {
        assertEquals(2_996, KotakSubscriptionBatchPlanner.MAX_SCRIP_SUBSCRIPTIONS)
        assertEquals(3_000, KotakSubscriptionBatchPlanner.MAX_TOTAL_SUBSCRIPTIONS)
        val selected = (1..10_000).map { "nse_cm|$it" }
            .take(KotakSubscriptionBatchPlanner.MAX_SCRIP_SUBSCRIPTIONS)
        assertEquals(2_996, selected.size)
        assertEquals(4, KotakSubscriptionBatchPlanner.MAX_TOTAL_SUBSCRIPTIONS - selected.size)
    }

    @Test
    fun priorityRequestEvictsLastSelectedScripAndKeepsTotalWithinLimit() {
        val result = KotakSubscriptionBatchPlanner.prioritySelection(
            current = listOf("A", "B", "C"),
            requested = listOf("CHART"),
            limit = 3
        )
        assertEquals(listOf("A", "B", "CHART"), result.selected)
        assertEquals(listOf("C"), result.evicted)
        assertTrue(result.rejected.isEmpty())
    }

    @Test
    fun priorityRequestIsNoOpForAlreadyTrackedToken() {
        val result = KotakSubscriptionBatchPlanner.prioritySelection(
            current = listOf("A", "B"),
            requested = listOf("A"),
            limit = 2
        )
        assertEquals(listOf("A", "B"), result.selected)
        assertTrue(result.evicted.isEmpty())
    }

    @Test
    fun prioritySelectionRejectsWhenNoSubscriptionSlotsRemain() {
        val result = KotakSubscriptionBatchPlanner.prioritySelection(
            current = emptyList(),
            requested = listOf("CHART"),
            limit = 0
        )
        assertTrue(result.selected.isEmpty())
        assertTrue(result.evicted.isEmpty())
        assertEquals(listOf("CHART"), result.rejected)
    }

    @Test
    fun trimsRemovesBlankAndDeduplicatesPreservingOrder() {
        val batches = KotakSubscriptionBatchPlanner.batches(
            listOf(" nse_cm|1 ", "", "nse_cm|1", "nse_cm|2")
        )
        assertEquals(listOf("nse_cm|1", "nse_cm|2"), batches.flatten())
    }
}
