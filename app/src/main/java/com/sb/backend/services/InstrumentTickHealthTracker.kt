package com.sb.backend.services

import com.sb.backend.models.Instrument
import java.util.concurrent.ConcurrentHashMap

internal class InstrumentTickHealthTracker {
    data class Snapshot(
        val exchange: String,
        val symbol: String,
        val token: String,
        val lastReceivedAt: Long,
        val lastPrice: Double,
        val acceptedByCandlePipeline: Boolean
    )

    private val lastTicks = ConcurrentHashMap<String, Snapshot>()

    fun record(
        instrument: Instrument,
        receivedAt: Long,
        price: Double,
        accepted: Boolean
    ) {
        val key = "${instrument.exchange.trim().uppercase()}|${instrument.symbol.trim().uppercase()}"
        lastTicks[key] = Snapshot(
            exchange = instrument.exchange,
            symbol = instrument.symbol,
            token = instrument.token.orEmpty(),
            lastReceivedAt = receivedAt,
            lastPrice = price,
            acceptedByCandlePipeline = accepted
        )
    }

    fun snapshot(): List<Snapshot> = lastTicks.values.sortedByDescending { it.lastReceivedAt }

    fun latestReceivedAt(): Long = lastTicks.values.maxOfOrNull { it.lastReceivedAt } ?: 0L

    fun count(): Int = lastTicks.size
}
