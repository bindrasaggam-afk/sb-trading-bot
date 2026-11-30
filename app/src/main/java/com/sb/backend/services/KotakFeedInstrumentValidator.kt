package com.sb.backend.services

import com.sb.backend.models.Instrument
import java.util.Locale

/**
 * Feed eligibility is a local sanity gate only. It does not prove the token is
 * broker-valid or subscription-accepted.
 */
internal object KotakFeedInstrumentValidator {

    private val supportedSegments = setOf("nse_cm", "nse_fo", "nse_com", "bse_cm", "bse_fo", "bse_cd", "bse_co", "mcx_fo", "cde_fo")

    data class Result(
        val eligible: List<Instrument>,
        val inactive: Int,
        val indices: Int,
        val missingToken: Int,
        val malformedToken: Int,
        val unsupportedSegment: Int,
        val duplicateTokenRecords: Int
    ) {
        val rejected: Int get() = inactive + indices + missingToken + malformedToken +
            unsupportedSegment + duplicateTokenRecords
    }

    fun feedKey(instrument: Instrument): String? {
        if (!instrument.isActive) return null
        if (instrument.segment.trim().equals("INDEX", ignoreCase = true)) return null
        val token = instrument.token?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val segment = resolveSegment(instrument)?.takeIf { it in supportedSegments } ?: return null
        return "$segment|$token"
    }

    fun resolveSegment(instrument: Instrument): String? {
        val configured = instrument.exchangeSegment.trim().lowercase(Locale.ROOT)
        if (configured.isNotEmpty()) return configured
        val exchange = instrument.exchange.trim().uppercase(Locale.ROOT)
        val segment = instrument.segment.trim().uppercase(Locale.ROOT)
        val type = instrument.instrumentType.trim().uppercase(Locale.ROOT)
        if (exchange == "CDS" || segment.contains("CDS") || type.contains("CDS")) {
            return "cde_fo"
        }
        val derivative = listOf(segment, type).any { value ->
            value.contains("FO") || value.contains("FUT") ||
                value.contains("OPT") || value.contains("DERIV")
        }
        return when (exchange) {
            "NSE" -> if (derivative) "nse_fo" else "nse_cm"
            "BSE" -> if (derivative) "bse_fo" else "bse_cm"
            "MCX" -> "mcx_fo"
            else -> null
        }
    }

    fun isUniqueEligible(instrument: Instrument, activeMaster: List<Instrument>): Boolean {
        val key = feedKey(instrument) ?: return false
        return audit(activeMaster).eligible.any { feedKey(it) == key }
    }

    fun audit(instruments: List<Instrument>): Result {
        var inactive = 0
        var indices = 0
        var missing = 0
        var malformed = 0
        var unsupported = 0
        val candidateRows = ArrayList<Pair<String, Instrument>>()

        instruments.forEach { instrument ->
            when {
                !instrument.isActive -> inactive++
                instrument.segment.trim().equals("INDEX", ignoreCase = true) -> indices++
                instrument.token.isNullOrBlank() -> missing++
                instrument.token.trim().toLongOrNull()?.let { it > 0L } != true -> malformed++
                resolveSegment(instrument)?.let { it in supportedSegments } != true -> unsupported++
                else -> candidateRows.add(feedKey(instrument)!! to instrument)
            }
        }

        val duplicateKeys = candidateRows.groupingBy { it.first }
            .eachCount().filterValues { it > 1 }.keys
        val duplicates = candidateRows.count { it.first in duplicateKeys }
        val eligible = candidateRows.filterNot { it.first in duplicateKeys }.map { it.second }
        return Result(eligible, inactive, indices, missing, malformed, unsupported, duplicates)
    }
}
