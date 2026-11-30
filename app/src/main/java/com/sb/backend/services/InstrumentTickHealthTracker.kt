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

    data class HealthRow(
        val exchange: String,
        val symbol: String,
        val token: String,
        val status: Status,
        val ageMillis: Long?,
        val lastPrice: Double?,
        val acceptedByCandlePipeline: Boolean?
    )

    enum class Status {
        NO_TICK,
        LIVE,
        STALE,
        PIPELINE_REJECTED
    }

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

    fun healthReport(
        instruments: List<Instrument>,
        now: Long = System.currentTimeMillis(),
        staleAfterMillis: Long = 60_000L
    ): List<HealthRow> {
        require(staleAfterMillis > 0L)
        val latest = lastTicks
        return instruments.distinctBy {
            "${it.exchange.trim().uppercase()}|${it.symbol.trim().uppercase()}"
        }.map { instrument ->
            val key = "${instrument.exchange.trim().uppercase()}|${instrument.symbol.trim().uppercase()}"
            val snapshot = latest[key]
            val age = snapshot?.let { (now - it.lastReceivedAt).coerceAtLeast(0L) }
            val status = when {
                snapshot == null -> Status.NO_TICK
                age!! > staleAfterMillis -> Status.STALE
                !snapshot.acceptedByCandlePipeline -> Status.PIPELINE_REJECTED
                else -> Status.LIVE
            }
            HealthRow(
                exchange = instrument.exchange,
                symbol = instrument.symbol,
                token = instrument.token.orEmpty(),
                status = status,
                ageMillis = age,
                lastPrice = snapshot?.lastPrice,
                acceptedByCandlePipeline = snapshot?.acceptedByCandlePipeline
            )
        }.sortedWith(compareBy<HealthRow> { it.status.ordinal }.thenBy { it.exchange }.thenBy { it.symbol })
    }

    fun latestReceivedAt() = lastTicks.values.maxOfOrNull { it.lastReceivedAt } ?: 0L

    fun count(): Int = lastTicks.size
}
