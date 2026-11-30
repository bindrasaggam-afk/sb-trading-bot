package com.sb.backend.services

import com.sb.backend.models.Instrument

/**
 * Subscription policy: current MarketDataManager Active Keys plus explicit
 * on-demand chart requests. Eligibility and token uniqueness are audited against
 * the complete active Master, not merely the currently selected subset.
 */
internal object KotakFeedSelectionPolicy {
    const val MAX_SCRIP_SUBSCRIPTIONS = 2_996
    const val MAX_INDEX_SUBSCRIPTIONS = 4

    data class Result(
        val selected: List<Instrument>,
        val activeKeyRows: Int,
        val eligibleNonIndex: Int,
        val selectedIndices: Int,
        val rejectedOrExcluded: Int,
        val masterDuplicateTokenRecords: Int,
        val excludedBySubscriptionLimit: Int = 0
    )

    fun select(
        activeKeyInstruments: List<Instrument>,
        masterInstruments: List<Instrument> = activeKeyInstruments
    ): Result {
        val uniqueSymbols = activeKeyInstruments.distinctBy {
            "${it.exchange.trim().uppercase()}:${it.symbol.trim().uppercase()}"
        }
        val indexCandidates = uniqueSymbols.filter {
            it.isActive && it.segment.trim().equals("INDEX", ignoreCase = true)
        }
        val indices = indexCandidates.take(MAX_INDEX_SUBSCRIPTIONS)
        val excludedIndexSubscriptions = (indexCandidates.size - indices.size).coerceAtLeast(0)

        val activeAudit = KotakFeedInstrumentValidator.audit(uniqueSymbols)
        val masterAudit = KotakFeedInstrumentValidator.audit(masterInstruments)
        val masterEligibleKeys = masterAudit.eligible.mapNotNull {
            KotakFeedInstrumentValidator.feedKey(it)
        }.toSet()

        // Preserve currently requested/visible instruments first, then fill the
        // remaining broker budget from the active Master. This avoids leaving
        // most of the feed idle merely because MarketDataManager has only a
        // handful of UI subscribers.
        val activeKeyEligible = activeAudit.eligible.filter { instrument ->
            KotakFeedInstrumentValidator.feedKey(instrument) in masterEligibleKeys
        }
        val excludedByMasterCollision = (activeAudit.eligible.size - activeKeyEligible.size).coerceAtLeast(0)
        val selectedActiveKeys = activeKeyEligible.mapNotNull {
            KotakFeedInstrumentValidator.feedKey(it)
        }.toSet()
        val masterFallback = masterAudit.eligible.filter { instrument ->
            KotakFeedInstrumentValidator.feedKey(instrument) !in selectedActiveKeys
        }
        val eligiblePool = (activeKeyEligible + masterFallback).distinctBy { instrument ->
            KotakFeedInstrumentValidator.feedKey(instrument)
                ?: "${instrument.exchange.trim().uppercase()}:${instrument.symbol.trim().uppercase()}"
        }
        val cappedScrips = eligiblePool.take(MAX_SCRIP_SUBSCRIPTIONS)
        val excludedBySubscriptionLimit =
            (eligiblePool.size - cappedScrips.size).coerceAtLeast(0) + excludedIndexSubscriptions

        val selected = (cappedScrips + indices).distinctBy { instrument ->
            val key = KotakFeedInstrumentValidator.feedKey(instrument)
            key ?: "${instrument.exchange.trim().uppercase()}:${instrument.symbol.trim().uppercase()}"
        }
        return Result(
            selected = selected,
            activeKeyRows = activeKeyInstruments.size,
            eligibleNonIndex = masterAudit.eligible.size,
            selectedIndices = indices.size,
            rejectedOrExcluded = activeAudit.inactive + activeAudit.missingToken +
                activeAudit.malformedToken + activeAudit.unsupportedSegment +
                activeAudit.duplicateTokenRecords + excludedByMasterCollision +
                excludedBySubscriptionLimit + (activeKeyInstruments.size - uniqueSymbols.size),
            masterDuplicateTokenRecords = masterAudit.duplicateTokenRecords,
            excludedBySubscriptionLimit = excludedBySubscriptionLimit
        )
    }
}