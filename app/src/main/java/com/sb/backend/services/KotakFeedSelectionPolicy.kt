package com.sb.backend.services

import com.sb.backend.models.Instrument

/**
 * Subscription policy: current MarketDataManager Active Keys plus explicit
 * on-demand chart requests. Eligibility and token uniqueness are audited against
 * the complete active Master, not merely the currently selected subset.
 */
internal object KotakFeedSelectionPolicy {

    data class Result(
        val selected: List<Instrument>,
        val activeKeyRows: Int,
        val eligibleNonIndex: Int,
        val selectedIndices: Int,
        val rejectedOrExcluded: Int,
        val masterDuplicateTokenRecords: Int
    )

    fun select(
        activeKeyInstruments: List<Instrument>,
        masterInstruments: List<Instrument> = activeKeyInstruments
    ): Result {
        val uniqueSymbols = activeKeyInstruments.distinctBy {
            "${it.exchange.trim().uppercase()}:${it.symbol.trim().uppercase()}"
        }
        val indices = uniqueSymbols.filter {
            it.isActive && it.segment.trim().equals("INDEX", ignoreCase = true)
        }
        val activeAudit = KotakFeedInstrumentValidator.audit(uniqueSymbols)
        val masterAudit = KotakFeedInstrumentValidator.audit(masterInstruments)
        val masterEligibleKeys = masterAudit.eligible.mapNotNull {
            KotakFeedInstrumentValidator.feedKey(it)
        }.toSet()
        val selectedNonIndices = activeAudit.eligible.filter { instrument ->
            KotakFeedInstrumentValidator.feedKey(instrument) in masterEligibleKeys
        }
        val excludedByMasterCollision = activeAudit.eligible.size - selectedNonIndices.size
        val selected = (selectedNonIndices + indices).distinctBy { instrument ->
            val key = KotakFeedInstrumentValidator.feedKey(instrument)
            key ?: "${instrument.exchange.trim().uppercase()}:${instrument.symbol.trim().uppercase()}"
        }
        return Result(
            selected = selected,
            activeKeyRows = activeKeyInstruments.size,
            eligibleNonIndex = selectedNonIndices.size,
            selectedIndices = indices.size,
            rejectedOrExcluded = activeAudit.inactive + activeAudit.missingToken +
                activeAudit.malformedToken + activeAudit.unsupportedSegment +
                activeAudit.duplicateTokenRecords + excludedByMasterCollision +
                (activeKeyInstruments.size - uniqueSymbols.size),
            masterDuplicateTokenRecords = masterAudit.duplicateTokenRecords
        )
    }
}
