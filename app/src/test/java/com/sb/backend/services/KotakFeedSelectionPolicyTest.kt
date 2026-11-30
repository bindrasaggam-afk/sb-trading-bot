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
    fun indicesAreSelectedOnlyWhenActive() {
        val result = KotakFeedSelectionPolicy.select(
            listOf(instrument("IDX", "100", segment = "INDEX", active = false))
        )
        assertTrue(result.selected.isEmpty())
        assertEquals(0, result.selectedIndices)
    }
}
