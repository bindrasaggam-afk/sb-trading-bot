package com.sb.backend.services

import com.sb.backend.models.Instrument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KotakFeedSelectionPolicyTest {

    private fun instrument(
        symbol: String,
        token: String?,
        segment: String = "EQ",
        exchange: String = "NSE",
        active: Boolean = true
    ) = Instrument(
        symbol = symbol, name = symbol, exchange = exchange, segment = segment,
        instrumentType = if (segment == "FO") "FUT" else segment,
        token = token, isActive = active
    )

    @Test
    fun policySelectsOnlyActiveKeyRowsAndExcludesInvalidAndDuplicateTokens() {
        val result = KotakFeedSelectionPolicy.select(
            listOf(
                instrument("A", "101"),
                instrument("B", "101"),
                instrument("C", null),
                instrument("D", "102", active = false),
                instrument("IDX", "900", segment = "INDEX")
            )
        )
        assertEquals(0, result.eligibleNonIndex)
        assertEquals(1, result.selectedIndices)
        assertEquals(1, result.selected.size)
        assertTrue(result.selected.any { it.symbol == "A" } == false)
        assertTrue(result.selected.any { it.symbol == "B" } == false)
        assertTrue(result.selected.any { it.symbol == "IDX" })
    }

    @Test
    fun duplicateSymbolRowsAreCollapsedBeforeTokenAudit() {
        val result = KotakFeedSelectionPolicy.select(
            listOf(instrument("A", "101"), instrument("A", "101"))
        )
        assertEquals(2, result.activeKeyRows)
        assertEquals(1, result.eligibleNonIndex)
        assertEquals(1, result.selected.size)
    }

    @Test
    fun activeKeyIsExcludedWhenTokenCollidesElsewhereInFullMaster() {
        val selectedKey = instrument("ACTIVE", "777")
        val master = listOf(
            selectedKey,
            instrument("OTHER", "777")
        )
        val result = KotakFeedSelectionPolicy.select(
            activeKeyInstruments = listOf(selectedKey),
            masterInstruments = master
        )
        assertEquals(0, result.eligibleNonIndex)
        assertEquals(0, result.selected.size)
        assertEquals(2, result.masterDuplicateTokenRecords)
        assertEquals(1, result.rejectedOrExcluded)
    }

    @Test
    fun capsScripSubscriptionsAtBrokerTotalMinusReservedIndices() {
        val rows = (1..10_000).map { index -> instrument("S$index", index.toString()) }
        val result = KotakFeedSelectionPolicy.select(rows, rows)
        assertEquals(KotakFeedSelectionPolicy.MAX_SCRIP_SUBSCRIPTIONS, result.selected.size)
        assertEquals(10_000, result.eligibleNonIndex)
        assertEquals(10_000 - KotakFeedSelectionPolicy.MAX_SCRIP_SUBSCRIPTIONS, result.excludedBySubscriptionLimit)
    }

    @Test
    fun fillsSubscriptionBudgetFromActiveMasterWhenOnlyFewUiKeysExist() {
        val activeKeys = listOf(
            instrument("VISIBLE", "10"),
            instrument("CHART", "11")
        )
        val master = (1..3_500).map { index ->
            instrument("M$index", (100_000 + index).toString())
        } + activeKeys

        val result = KotakFeedSelectionPolicy.select(activeKeys, master)

        assertEquals(3_502, result.eligibleNonIndex)
        assertEquals(KotakFeedSelectionPolicy.MAX_SCRIP_SUBSCRIPTIONS, result.selected.size)
        assertEquals("VISIBLE", result.selected.first().symbol)
        assertEquals("CHART", result.selected[1].symbol)
        assertEquals(3_502 - KotakFeedSelectionPolicy.MAX_SCRIP_SUBSCRIPTIONS, result.excludedBySubscriptionLimit)
    }

    @Test
    fun rotatesMasterFallbackBatchWithoutDroppingPriorityActiveKeys() {
        val activeKeys = listOf(instrument("PRIORITY1", "1"), instrument("PRIORITY2", "2"))
        val master = (1..10_000).map { instrument("M$it", (100_000 + it).toString()) } + activeKeys
        val first = KotakFeedSelectionPolicy.select(activeKeys, master, rotationOffset = 0)
        val second = KotakFeedSelectionPolicy.select(activeKeys, master, rotationOffset = first.nextRotationOffset)
        assertEquals(KotakFeedSelectionPolicy.MAX_SCRIP_SUBSCRIPTIONS, first.selected.size)
        assertEquals(KotakFeedSelectionPolicy.MAX_SCRIP_SUBSCRIPTIONS, second.selected.size)
        assertEquals("PRIORITY1", first.selected.first().symbol)
        assertEquals("PRIORITY2", first.selected[1].symbol)
        val firstFallback = first.selected.drop(activeKeys.size).map { it.symbol }.toSet()
        val secondFallback = second.selected.drop(activeKeys.size).map { it.symbol }.toSet()
        assertTrue(firstFallback.intersect(secondFallback).isEmpty())
        assertEquals(first.nextRotationOffset, second.rotationOffsetUsed)
        assertEquals(10_000, first.rotationPoolSize)
    }

    @Test
    fun rotatesActiveKeyPoolWhenItAloneExceedsSubscriptionBudget() {
        val activeKeys = (1..10_000).map { instrument("A$it", it.toString()) }
        val master = activeKeys
        val first = KotakFeedSelectionPolicy.select(activeKeys, master, 0)
        val second = KotakFeedSelectionPolicy.select(activeKeys, master, first.nextRotationOffset)
        assertEquals(KotakFeedSelectionPolicy.MAX_SCRIP_SUBSCRIPTIONS, first.selected.size)
        assertEquals(KotakFeedSelectionPolicy.MAX_SCRIP_SUBSCRIPTIONS, second.selected.size)
        assertTrue(first.selected.map { it.symbol }.toSet().intersect(second.selected.map { it.symbol }.toSet()).isEmpty())
    }

    @Test
    fun capsIndexTokensAtReservedFourSlots() {
        val indices = (1..6).map { instrument("IDX$it", it.toString(), segment = "INDEX") }
        val result = KotakFeedSelectionPolicy.select(indices, indices)
        assertEquals(KotakFeedSelectionPolicy.MAX_INDEX_SUBSCRIPTIONS, result.selectedIndices)
        assertEquals(4, result.selected.size)
        assertEquals(2, result.excludedBySubscriptionLimit)
    }

    @Test
    fun indicesAreSelectedOnlyWhenActive() {
        val result = KotakFeedSelectionPolicy.select(
            listOf(instrument("IDX", "100", segment = "INDEX", active = false))
        )
        assertTrue(result.selected.isEmpty())
        assertEquals(0, result.selectedIndices)
    }
}
