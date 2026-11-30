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
    fun recordsLatestTickByInstrumentAndReportsSortedSnapshot() {
        val tracker = InstrumentTickHealthTracker()
        tracker.record(instrument("A", "1"), 1000L, 10.0, true)
        tracker.record(instrument("B", "2"), 2000L, 20.0, false)
        tracker.record(instrument("A", "1"), 3000L, 11.0, true)
        val snapshot = tracker.snapshot()
        assertEquals(2, snapshot.size)
        assertEquals("A", snapshot.last().symbol)
        assertEquals(3000L, snapshot.last().lastReceivedAt)
        assertEquals(11.0, snapshot.last().lastPrice, 0.0)
        assertTrue(snapshot.first().acceptedByCandlePipeline.not())
        assertEquals(3000L, tracker.latestReceivedAt())
        assertEquals(2, tracker.count())
    }
}
