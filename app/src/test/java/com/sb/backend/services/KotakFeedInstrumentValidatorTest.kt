package com.sb.backend.services

import com.sb.backend.models.Instrument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KotakFeedInstrumentValidatorTest {

    private fun instrument(
        symbol: String,
        token: String?,
        exchange: String = "NSE",
        segment: String = "EQ",
        type: String = "EQ",
        feedSegment: String = "",
        active: Boolean = true
    ) = Instrument(
        symbol = symbol, name = symbol, exchange = exchange, segment = segment,
        instrumentType = type, token = token, exchangeSegment = feedSegment, isActive = active
    )

    @Test
    fun rejectsInactiveMissingMalformedAndUnsupportedRecords() {
        val result = KotakFeedInstrumentValidator.audit(
            listOf(
                instrument("INACTIVE", "10", active = false),
                instrument("MISSING", null),
                instrument("BAD", "abc"),
                instrument("UNSUPPORTED", "44", exchange = "OTHER")
            )
        )
        assertEquals(1, result.inactive)
        assertEquals(1, result.missingToken)
        assertEquals(1, result.malformedToken)
        assertEquals(1, result.unsupportedSegment)
        assertTrue(result.eligible.isEmpty())
    }

    @Test
    fun removesAllDuplicateTokenRowsWithinSameFeedSegment() {
        val result = KotakFeedInstrumentValidator.audit(
            listOf(
                instrument("A", "100"),
                instrument("B", "100"),
                instrument("C", "100", exchange = "BSE")
            )
        )
        assertEquals(2, result.duplicateTokenRecords)
        assertEquals(1, result.eligible.size)
        assertEquals("C", result.eligible.single().symbol)
    }

    @Test
    fun segmentMappingSupportsCashAndDerivatives() {
        assertEquals("nse_cm", KotakFeedInstrumentValidator.resolveSegment(instrument("A", "1")))
        assertEquals("nse_fo", KotakFeedInstrumentValidator.resolveSegment(instrument("F", "2", segment = "FO")))
        assertEquals("mcx_fo", KotakFeedInstrumentValidator.resolveSegment(instrument("M", "3", exchange = "MCX")))
        assertEquals("bse_fo", KotakFeedInstrumentValidator.resolveSegment(instrument("B", "4", exchange = "BSE", type = "OPT")))
    }

    @Test
    fun acceptsConfiguredCurrencyDerivativesMarketDataSegment() {
        val currency = instrument("CDS", "880", exchange = "NSE", segment = "CDS", feedSegment = "cde_fo")
        assertEquals("cde_fo|880", KotakFeedInstrumentValidator.feedKey(currency))
        assertEquals("cde_fo", KotakFeedInstrumentValidator.resolveSegment(instrument("CDS", "880", exchange = "CDS", segment = "FO")))
    }

    @Test
    fun onDemandEligibilityRequiresTokenUniqueInFullActiveMaster() {
        val unique = instrument("UNIQUE", "501")
        val duplicate = instrument("DUP", "502")
        assertTrue(KotakFeedInstrumentValidator.isUniqueEligible(unique, listOf(unique)))
        assertTrue(!KotakFeedInstrumentValidator.isUniqueEligible(
            duplicate,
            listOf(duplicate, instrument("OTHER", "502"))
        ))
    }

    @Test
    fun validatesTenThousandUniqueInstrumentsWithoutBulkMasterSubscription() {
        val rows = (1..10_000).map { index ->
            instrument("SYM$index", index.toString())
        }
        val result = KotakFeedInstrumentValidator.audit(rows)
        assertEquals(10_000, result.eligible.size)
        assertEquals(0, result.rejected)
    }

    @Test
    fun explicitUnsupportedSegmentIsNotSilentlyAccepted() {
        val instrument = instrument("BAD_SEG", "123", feedSegment = "unknown")
        assertEquals(null, KotakFeedInstrumentValidator.feedKey(instrument))
    }
}
