package com.sb.backend.services

import com.sb.backend.models.Instrument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstrumentTickHealthTrackerTest {

    private fun instrument(symbol: String, token: String) = Instrument(
        symbol = symbol, name = symbol, exchange = "NSE", segment = "EQ",
        instrumentType = "EQ", token = token
    )

    @Test
    fun healthReportClassifiesNoTickLiveStaleAndRejected() {
        val tracker = InstrumentTickHealthTracker()
        tracker.record(instrument("LIVE", "1"), 95_000L, 10.0, true)
        tracker.record(instrument("STALE", "2"), 10_000L, 20.0, true)
        tracker.record(instrument("REJECTED", "3"), 99_000L, 30.0, false)

        val rows = tracker.healthReport(
            instruments = listOf(
                instrument("LIVE", "1"),
                instrument("STALE", "2"),
                instrument("REJECTED", "3"),
                instrument("NO_TICK", "4")
            ),
            now = 100_000L,
            staleAfterMillis = 60_000L
        )
        assertEquals(InstrumentTickHealthTracker.Status.LIVE, rows.first { it.symbol == "LIVE" }.status)
        assertEquals(InstrumentTickHealthTracker.Status.STALE, rows.first { it.symbol == "STALE" }.status)
        assertEquals(InstrumentTickHealthTracker.Status.PIPELINE_REJECTED, rows.first { it.symbol == "REJECTED" }.status)
        assertEquals(InstrumentTickHealthTracker.Status.NO_TICK, rows.first { it.symbol == "NO_TICK" }.status)
    }

    @Test
    fun recordsLatestTickByInstrumentAndReportsSortedSnapshot() {
        val tracker = InstrumentTickHealthTracker()
        tracker.record(instrument("A", "1"), 1000L, 10.0, true)
        tracker.record(instrument("B", "2"), 2000L, 20.0, false)
        tracker.record(instrument("A", "1"), 3000L, 11.0, true)
        val snapshot = tracker.snapshot()
        assertEquals(2, snapshot.size)
        assertEquals("A", snapshot.first().symbol)
        assertEquals(3000L, snapshot.first().lastReceivedAt)
        assertEquals(11.0, snapshot.first().lastPrice, 0.0)
        assertTrue(snapshot.last().acceptedByCandlePipeline.not())
        assertEquals(3000L, tracker.latestReceivedAt())
        assertEquals(2, tracker.count())
    }
}

    @Test
    fun exactStaleThresholdRemainsLiveAndFutureTimestampAgeIsClamped() {
        val tracker = InstrumentTickHealthTracker()
        tracker.record(instrument("BOUNDARY", "5"), 40_000L, 55.0, true)
        tracker.record(instrument("FUTURE", "6"), 110_000L, 66.0, true)

        val rows = tracker.healthReport(
            instruments = listOf(instrument("BOUNDARY", "5"), instrument("FUTURE", "6")),
            now = 100_000L,
            staleAfterMillis = 60_000L
        )
        assertEquals(60_000L, rows.first { it.symbol == "BOUNDARY" }.ageMillis)
        assertEquals(InstrumentTickHealthTracker.Status.LIVE, rows.first { it.symbol == "BOUNDARY" }.status)
        assertEquals(0L, rows.first { it.symbol == "FUTURE" }.ageMillis)
        assertEquals(InstrumentTickHealthTracker.Status.LIVE, rows.first { it.symbol == "FUTURE" }.status)
    }

    @Test
    fun healthReportDeduplicatesInstrumentIdentityIgnoringCaseAndWhitespace() {
        val tracker = InstrumentTickHealthTracker()
        val rows = tracker.healthReport(
            instruments = listOf(
                instrument("ABC", "10"),
                instrument(" abc ", "11"),
                instrument("ABC", "12").copy(exchange = "nse")
            ),
            now = 1_000L
        )
        assertEquals(2, rows.size)
    }
