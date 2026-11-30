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
        val excludedBySubscriptionLimit: Int = 0,
        val rotationOffsetUsed: Int = 0,
        val nextRotationOffset: Int = 0,
        val rotationPoolSize: Int = 0,
        val masterInactive: Int = 0,
        val masterIndices: Int = 0,
        val masterMissingToken: Int = 0,
        val masterMalformedToken: Int = 0,
        val masterUnsupportedSegment: Int = 0
    )

    fun select(
        activeKeyInstruments: List<Instrument>,
        masterInstruments: List<Instrument> = activeKeyInstruments,
        rotationOffset: Int = 0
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
        val activeKeysExceedBudget = activeKeyEligible.size > MAX_SCRIP_SUBSCRIPTIONS
        val rotationPool = if (activeKeysExceedBudget) {
            activeKeyEligible
        } else {
            val selectedActiveKeys = activeKeyEligible.mapNotNull {
                KotakFeedInstrumentValidator.feedKey(it)
            }.toSet()
            masterAudit.eligible.filter { instrument ->
                KotakFeedInstrumentValidator.feedKey(instrument) !in selectedActiveKeys
            }
        }
        val fixedActiveKeys = if (activeKeysExceedBudget) emptyList() else activeKeyEligible
        val slots = (MAX_SCRIP_SUBSCRIPTIONS - fixedActiveKeys.size).coerceAtLeast(0)
        val rotationOffsetUsed = if (rotationPool.isEmpty()) 0 else rotationOffset.mod(rotationPool.size)
        val rotatedPool = if (rotationOffsetUsed == 0 || rotationPool.isEmpty()) {
            rotationPool
        } else {
            rotationPool.drop(rotationOffsetUsed) + rotationPool.take(rotationOffsetUsed)
        }
        val rotatingSelected = rotatedPool.take(
            if (activeKeysExceedBudget) MAX_SCRIP_SUBSCRIPTIONS else slots
        )
        val cappedScrips = (fixedActiveKeys + rotatingSelected).take(MAX_SCRIP_SUBSCRIPTIONS)
        val nextRotationOffset = if (rotationPool.isEmpty() || rotatingSelected.isEmpty()) {
            rotationOffsetUsed
        } else {
            (rotationOffsetUsed + rotatingSelected.size) % rotationPool.size
        }
        val excludedBySubscriptionLimit =
            (masterAudit.eligible.size - cappedScrips.size).coerceAtLeast(0) + excludedIndexSubscriptions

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
            excludedBySubscriptionLimit = excludedBySubscriptionLimit,
            rotationOffsetUsed = rotationOffsetUsed,
            nextRotationOffset = nextRotationOffset,
            rotationPoolSize = rotationPool.size,
            masterInactive = masterAudit.inactive,
            masterIndices = masterAudit.indices,
            masterMissingToken = masterAudit.missingToken,
            masterMalformedToken = masterAudit.malformedToken,
            masterUnsupportedSegment = masterAudit.unsupportedSegment
        )
    }
}