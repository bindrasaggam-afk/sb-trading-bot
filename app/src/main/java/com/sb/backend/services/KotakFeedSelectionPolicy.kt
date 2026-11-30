package com.sb.backend.services

import com.sb.backend.models.Instrument

/**
 * Subscription policy: the app subscribes to current MarketDataManager Active Keys
 * plus explicit on-demand chart requests. It does not bulk-subscribe the full master.
 */
internal object KotakFeedSelectionPolicy {

    data class Result(
        val selected: List<Instrument>,
        val activeKeyRows: Int,
        val eligibleNonIndex: Int,
        val selectedIndices: Int,
        val rejectedOrExcluded: Int
    )

    fun select(activeKeyInstruments: List<Instrument>): Result {
        val uniqueSymbols = activeKeyInstruments.distinctBy {
            "${it.exchange.trim().uppercase()}:${it.symbol.trim().uppercase()}"
        }
        val indices = uniqueSymbols.filter {
            it.isActive && it.segment.trim().equals("INDEX", ignoreCase = true)
        }
        val audit = KotakFeedInstrumentValidator.audit(uniqueSymbols)
        val selected = (audit.eligible + indices).distinctBy { instrument ->
            val key = KotakFeedInstrumentValidator.feedKey(instrument)
            key ?: "${instrument.exchange.trim().uppercase()}:${instrument.symbol.trim().uppercase()}"
        }
        return Result(
            selected = selected,
            activeKeyRows = activeKeyInstruments.size,
            eligibleNonIndex = audit.eligible.size,
            selectedIndices = indices.size,
            rejectedOrExcluded = audit.inactive + audit.missingToken + audit.malformedToken +\n                audit.unsupportedSegment + audit.duplicateTokenRecords +\n                (activeKeyInstruments.size - uniqueSymbols.size)
        )
    }
}
