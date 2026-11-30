package com.sb.ui.monitor

import com.sb.backend.models.Instrument
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveTokenModelsAuditTest {

    private fun instrument(
        symbol: String,
        token: String?,
        exchange: String = "NSE",
        segment: String = "EQ",
        type: String = "EQ",
        feedSegment: String = ""
    ) = Instrument(
        symbol = symbol,
        name = symbol,
        exchange = exchange,
        segment = segment,
        instrumentType = type,
        token = token,
        exchangeSegment = feedSegment
    )

    @Test
    fun countsMissingMalformedNonPositiveAndValidTokens() {
        val summary = LiveTokenClassifier.auditTokens(
            listOf(
                instrument("MISSING", null),
                instrument("BAD", "12x"),
                instrument("ZERO", "0"),
                instrument("GOOD", "123")
            )
        )
        assertEquals(1, summary.missing)
        assertEquals(1, summary.invalidFormat)
        assertEquals(1, summary.nonPositive)
        assertEquals(0, summary.duplicate)
        assertEquals(1, summary.valid)
    }

    @Test
    fun duplicateTokensAreDetectedWithinSameSegmentScope() {
        val summary = LiveTokenClassifier.auditTokens(
            listOf(
                instrument("A", "100"),
                instrument("B", "100"),
                instrument("C", "100", exchange = "BSE")
            )
        )
        assertEquals(2, summary.duplicate)
        assertEquals(1, summary.valid)
    }

    @Test
    fun detectsCashTokenCollisionsAcrossEquityAndEtfLabels() {
        val summary = LiveTokenClassifier.auditTokens(
            listOf(
                instrument("EQ", "500", segment = "EQ", type = "EQ"),
                instrument("ETF", "500", segment = "ETF", type = "ETF")
            )
        )
        assertEquals(2, summary.duplicate)
        assertEquals(0, summary.valid)
    }

    @Test
    fun explicitFeedSegmentDefinesDuplicateScope() {
        val summary = LiveTokenClassifier.auditTokens(
            listOf(
                instrument("A", "100", feedSegment = "nse_cm"),
                instrument("B", "100", feedSegment = "nse_cm"),
                instrument("C", "100", feedSegment = "nse_fo")
            )
        )
        assertEquals(2, summary.duplicate)
        assertEquals(1, summary.valid)
    }
}
