
package com.sb.backend.services

import com.sb.backend.market.MarketDataManager
import com.sb.backend.market.model.DepthLevel
import com.sb.backend.market.model.InstrumentKey
import com.sb.backend.market.model.MarketTick
import com.sb.backend.models.Candle
import com.sb.backend.models.Instrument
import com.sb.backend.models.Quote
import com.sb.backend.repositories.MarketRepository
import com.sb.backend.security.KotakNeoSecureStore
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class KotakNeoLiveFeedService(
    private val secureStore: KotakNeoSecureStore,
    private val marketRepository: MarketRepository,
    private val instruments: List<Instrument>,
    private val onStatus: (String) -> Unit,
    private val activeInstrumentsProvider: (() -> List<Instrument>)? = null
) {

    private val parser = KotakNeoBinaryParser()

    private val receivedFrameCount = AtomicLong(0L)
    private val emptyDecodedFrameCount = AtomicLong(0L)
    private val frameParseFailureCount = AtomicLong(0L)
    private val invalidLtpCount = AtomicLong(0L)
    private val instrumentTickHealth = InstrumentTickHealthTracker()
    private val FRESH_TICK_WINDOW_MS = 60_000L

    // Counts parsed market ticks; accepted/rejected are pipeline outcomes.
    private val parsedTickCount = AtomicLong(0L)
    private val mappedTickCount = AtomicLong(0L)
    private val acceptedTickCount = AtomicLong(0L)
    private val rejectedTickCount = AtomicLong(0L)
    private val unmappedTickCount = AtomicLong(0L)

    data class LiveTickMetrics(
        val parsed: Long,
        val mapped: Long,
        val accepted: Long,
        val rejected: Long,
        val unmapped: Long,
        val framesReceived: Long = 0L,
        val emptyDecodedFrames: Long = 0L,
        val frameParseFailures: Long = 0L,
        val invalidLtp: Long = 0L,
        val instrumentsWithTicks: Int = 0,
        val latestInstrumentTickAt: Long = 0L,
        val eligibleInstruments: Int = 0,
        val excludedInactive: Int = 0,
        val excludedIndices: Int = 0,
        val excludedMissingToken: Int = 0,
        val excludedMalformedToken: Int = 0,
        val excludedUnsupportedSegment: Int = 0,
        val excludedDuplicateToken: Int = 0
    )

    private data class TickPersistenceEvent(
        val tick: MarketTick?,
        val audit: MarketRepository.TickAuditDelta
    )

    private val tickPersistenceQueue =
        ArrayBlockingQueue<TickPersistenceEvent>(8_192)
    private val tickPersistenceWorkerRunning = AtomicBoolean(false)
    private val droppedTickPersistenceEvents = AtomicLong(0L)

    data class TickPersistenceMetrics(
        val enqueued: Long,
        val processed: Long,
        val dropped: Long,
        val failed: Long,
        val queueSize: Int,
        val maxQueueSize: Int,
        val lastProcessedAt: Long
    )

    private val enqueuedTickPersistenceEvents = AtomicLong(0L)
    private val processedTickPersistenceEvents = AtomicLong(0L)
    private val failedTickPersistenceEvents = AtomicLong(0L)
    private val maxTickPersistenceQueueSize = AtomicInteger(0)
    private val lastTickPersistenceProcessedAt = AtomicLong(0L)

    @Volatile
    private var tickPersistenceThread: Thread? = null

    private val pendingQuotes = ConcurrentHashMap<String, Quote>()
    private val quoteFlushScheduled = AtomicBoolean(false)
    private val retryWorkerStarted = AtomicBoolean(false)
    private val quoteExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor()
    }

    @Volatile
    private var client: KotakNeoWebSocketClient? = null

    private val indexTokens = listOf(
        "nse_cm|Nifty 50",
        "nse_cm|Nifty Bank",
        "nse_cm|Nifty Fin Service",
        "bse_cm|SENSEX"
    )

    /**
     * Composite mapping:
     * Exchange Segment + Token
     *
     * Example:
     * nse_cm|2885
     * mcx_fo|483079
     */
    private data class FeedKey(
        val feedSegment: String,
        val token: Long
    )

    private fun instrumentKey(instrument: Instrument): FeedKey? {
        val key = KotakFeedInstrumentValidator.feedKey(instrument) ?: return null
        val parts = key.split("|", limit = 2)
        if (parts.size != 2) return null
        val token = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
        return FeedKey(parts[0], token)
    }

    @Volatile
    private var feedEligibilityAudit =
        KotakFeedInstrumentValidator.audit(instruments)

    private val instrumentMap =
        java.util.concurrent.ConcurrentHashMap<FeedKey, Instrument>().apply {
            feedEligibilityAudit.eligible.mapNotNull { instrument ->
                instrumentKey(instrument)?.let { it to instrument }
            }.forEach { (key, instrument) -> put(key, instrument) }
        }

    /**
     * Instruments subscribed after the initial 3000-row snapshot.
     * Needed so ticks for on-demand chart subscriptions are not dropped.
     */
    private val requestedInstruments =
        java.util.concurrent.ConcurrentHashMap<FeedKey, Instrument>()

    private val activeInstruments =
        java.util.concurrent.ConcurrentHashMap<FeedKey, Instrument>()

    @Synchronized
    fun connect() {
        if (client?.isAuthenticated() == true) {
            onStatus("Kotak Live Feed already authenticated")
            return
        }

        val ucc = secureStore.getUcc()
        val sid = secureStore.getTradeSid()
        val feedUrl = secureStore.getTradeFeedUrl()

        require(ucc.isNotBlank()) {
            "ERROR | Kotak UCC missing"
        }

        require(sid.isNotBlank()) {
            "ERROR | Kotak SID missing. Login again."
        }

        require(feedUrl.isNotBlank()) {
            "ERROR | Kotak Feed URL missing. Authenticate again."
        }

        startTickPersistenceWorker()

        val ws = KotakNeoWebSocketClient(
            ucc = ucc,
            sid = sid,
            feedUrl = feedUrl,
            onStatus = onStatus,
            onBinaryFrame = { frame ->
                processFrame(frame)
            },
            onAuthenticated = {
                subscribeAll()
                startQuoteRetryWorker()
            },
            onExchangeDividers = { values ->
                parser.setDividers(values)
                onStatus("Kotak native_batch price dividers loaded: ${values.size} exchanges")
            }
        )

        client?.shutdown()
        client = ws

        onStatus(
            "Kotak WebSocket connecting. Eligible instruments: ${instrumentMap.size}; " +
                "excluded inactive/index/missing/malformed/unsupported/duplicate: " +
                "${feedEligibilityAudit.rejected}"
        )

        ws.connect()
    }

    /**
     * Subscribe only active instruments having valid tokens.
     * Duplicate exchange-segment/token combinations are removed.
     */
    @Synchronized
    fun subscribeAll() {
        val ws = client

        if (ws == null || !ws.isAuthenticated()) {
            onStatus("Subscription skipped: WebSocket not authenticated")
            return
        }

        val restored = activeInstrumentsProvider?.invoke().orEmpty()

        restored.forEach { instrument ->
            instrumentKey(instrument)?.let { key ->
                activeInstruments[key] = instrument
            }
        }

        val restoredIndices = restored
            .filter {
                it.segment.trim().equals("INDEX", ignoreCase = true)
            }
            .mapNotNull { instrument ->
                val feedName = indexFeedName(instrument.symbol)
                if (feedName.isBlank()) {
                    null
                } else {
                    "${feedSegment(instrument)}|$feedName"
                }
            }

        val indexFeedTokens = (indexTokens + restoredIndices).distinct()

        val allKeys = (
            instrumentMap.keys +
                requestedInstruments.keys +
                activeInstruments.keys
            ).distinct()

        val tokens = allKeys.map { key ->
            "${key.feedSegment}|${key.token}"
        }.distinct()

        if (tokens.isNotEmpty()) {
            ws.subscribe(tokens)
        }

        ws.subscribeIndices(indexFeedTokens)

        onStatus(
            "Live feed subscription requested: " +
                "${tokens.size} instruments, ${indexFeedTokens.size} indices"
        )
    }

    @Synchronized
    fun unsubscribeIndices() {
        val ws = client

        if (ws == null || !ws.isConnected()) {
            onStatus("Index unsubscribe skipped: WebSocket disconnected")
            return
        }

        ws.unsubscribeIndices(indexTokens)

        onStatus(
            "Index unsubscribe requested: ${indexTokens.size} indices"
        )
    }

    /**
     * Replaces the rotating Master-fill batch while preserving on-demand chart
     * requests. Unsubscribe old scrip tokens before adding new ones so the
     * 3000-token broker budget is never exceeded during rotation.
     */
    @Synchronized
    fun rotateSubscriptions(newInstruments: List<Instrument>) {
        val ws = client
        if (ws == null || !ws.isAuthenticated()) return

        val nextAudit = KotakFeedInstrumentValidator.audit(newInstruments)
        val nextMasterMap = nextAudit.eligible.mapNotNull { instrument ->
            instrumentKey(instrument)?.let { it to instrument }
        }.toMap()

        val chartRequests = requestedInstruments.entries
            .map { it.key to it.value }
            .filter { (key, _) -> key !in nextMasterMap.keys }
            .take(KotakSubscriptionBatchPlanner.MAX_SCRIP_SUBSCRIPTIONS)
            .toMap()

        val availableScripSlots = (KotakSubscriptionBatchPlanner.MAX_SCRIP_SUBSCRIPTIONS -
            chartRequests.size).coerceAtLeast(0)
        val selectedMasterMap = nextMasterMap.entries
            .take(availableScripSlots)
            .associate { it.key to it.value }
        val finalMap = selectedMasterMap + chartRequests

        val currentlyTrackedTokens = ws.trackedSubscriptionSnapshot()
        val currentScripTokens = (instrumentMap.keys + requestedInstruments.keys + activeInstruments.keys)
            .map { "${it.feedSegment}|${it.token}" }
            .filter { it in currentlyTrackedTokens }
            .toSet()
        val desiredTokens = finalMap.keys.map { "${it.feedSegment}|${it.token}" }.toSet()
        val toUnsubscribe = currentScripTokens - desiredTokens
        val toSubscribe = desiredTokens - currentlyTrackedTokens

        if (toUnsubscribe.isNotEmpty()) {
            ws.unsubscribe(toUnsubscribe.toList())
        }

        instrumentMap.clear()
        instrumentMap.putAll(finalMap)
        activeInstruments.clear()
        activeInstruments.putAll(finalMap)
        feedEligibilityAudit = KotakFeedInstrumentValidator.audit(finalMap.values.toList())

        if (toSubscribe.isNotEmpty()) {
            ws.subscribe(toSubscribe.toList())
        }

        onStatus(
            "Feed rotation applied: selected ${finalMap.size} scrips; " +
                "unsubscribed ${toUnsubscribe.size}; new requests ${toSubscribe.size}; " +
                "preserved chart requests ${chartRequests.size}"
        )
    }

    @Synchronized
    fun subscribeInstrument(instrument: Instrument) {
        val ws = client

        require(ws != null) {
            "Kotak WebSocket is not initialized"
        }

        if (instrument.segment.trim().equals("INDEX", ignoreCase = true)) {
            val segment = feedSegment(instrument)
            val feedName = indexFeedName(instrument.symbol)

            require(feedName.isNotBlank()) {
                "Index feed name missing: ${instrument.symbol}"
            }

            ws.subscribeIndices(listOf("$segment|$feedName"))
            onStatus("Index subscription requested: ${instrument.symbol}")
            return
        }

        val key = instrumentKey(instrument)

        require(key != null) {
            "Instrument inactive or token missing/invalid: ${instrument.symbol}"
        }

        val feedToken = "${key.feedSegment}|${key.token}"
        requestedInstruments[key] = instrument
        activeInstruments[key] = instrument
        val evictedTokens = ws.subscribePriority(listOf(feedToken))
        evictedTokens.forEach { rawToken ->
            val parts = rawToken.split("|", limit = 2)
            if (parts.size == 2) {
                val evictedKey = FeedKey(
                    feedSegment = parts[0],
                    token = parts[1].toLongOrNull() ?: return@forEach
                )
                requestedInstruments.remove(evictedKey)
                activeInstruments.remove(evictedKey)
            }
        }

        val accepted = feedToken in ws.trackedSubscriptionSnapshot()
        onStatus(
            when {
                !accepted -> "Priority chart subscription rejected by feed budget: ${instrument.symbol}"
                evictedTokens.isEmpty() -> "Priority chart subscription requested: ${instrument.symbol}"
                else -> "Priority chart subscription requested: ${instrument.symbol}; evicted ${evictedTokens.size} lower-priority token(s)"
            }
        )
    }

    @Synchronized
    fun unsubscribeInstrument(instrument: Instrument) {
        val ws = client

        if (ws == null) {
            onStatus("Unsubscribe skipped: WebSocket disconnected")
            return
        }

        if (instrument.segment.trim().equals("INDEX", ignoreCase = true)) {
            val segment = feedSegment(instrument)
            val feedName = indexFeedName(instrument.symbol)

            if (feedName.isNotBlank()) {
                ws.unsubscribeIndices(listOf("$segment|$feedName"))
            }

            onStatus("Index unsubscribe requested: ${instrument.symbol}")
            return
        }

        val key = instrumentKey(instrument)

        if (key == null) {
            onStatus("Unsubscribe skipped: invalid instrument ${instrument.symbol}")
            return
        }

        requestedInstruments.remove(key)
        activeInstruments.remove(key)
        ws.unsubscribe(
            listOf("${key.feedSegment}|${key.token}")
        )

        onStatus("Unsubscribe requested: ${instrument.symbol}")
    }

    /**
     * Resolve Kotak feed segment from exchange + instrument metadata.
     */
    private fun feedSegment(instrument: Instrument): String {
        val configuredSegment = instrument.exchangeSegment.trim()
        if (configuredSegment.isNotBlank()) {
            return configuredSegment
        }

        val exchange = instrument.exchange
            .trim()
            .toUpperCase(Locale.ROOT)

        val segment = instrument.segment
            .trim()
            .toUpperCase(Locale.ROOT)

        val type = instrument.instrumentType
            .trim()
            .toUpperCase(Locale.ROOT)

        val derivative = listOf(segment, type).any { value: String ->
            value.contains("FO") ||
                value.contains("FUT") ||
                value.contains("OPT") ||
                value.contains("DERIV")
        }

        return when (exchange) {
            "NSE" -> if (derivative) "nse_fo" else "nse_cm"
            "BSE" -> if (derivative) "bse_fo" else "bse_cm"
            "MCX" -> "mcx_fo"

            else -> throw IllegalArgumentException(
                "Unsupported exchange: ${instrument.exchange}"
            )
        }
    }

    private fun enqueueTickPersistence(
        tick: MarketTick?,
        audit: MarketRepository.TickAuditDelta
    ) {
        val event = TickPersistenceEvent(tick, audit)
        var accepted = false

        // Backpressure instead of immediately dropping events when the bounded
        // queue is saturated. Keep waiting while the persistence worker is alive.
        try {
            while (tickPersistenceWorkerRunning.get()) {
                val workerAlive = tickPersistenceThread?.isAlive == true
                if (!workerAlive) break

                if (tickPersistenceQueue.offer(event, 250L, TimeUnit.MILLISECONDS)) {
                    accepted = true
                    break
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        if (accepted) {
            enqueuedTickPersistenceEvents.incrementAndGet()

            val size = tickPersistenceQueue.size
            maxTickPersistenceQueueSize.updateAndGet { previous ->
                maxOf(previous, size)
            }
        } else {
            val dropped = droppedTickPersistenceEvents.incrementAndGet()

            if (dropped == 1L || dropped % 100L == 0L) {
                onStatus(
                    "WARNING | Tick persistence worker unavailable/interrupted; " +
                        "dropped events=$dropped"
                )
            }
        }
    }

    private fun startTickPersistenceWorker() {
        if (!tickPersistenceWorkerRunning.compareAndSet(false, true)) return

        val worker = Thread({
            val pendingAudits =
                LinkedHashMap<String, MarketRepository.TickAuditDelta>()
            var lastAuditFlushAt = System.currentTimeMillis()

            fun mergeAudit(delta: MarketRepository.TickAuditDelta) {
                val key = delta.exchange.trim().uppercase(Locale.ROOT) + "|" +
                    delta.symbol.trim().uppercase(Locale.ROOT)
                val previous = pendingAudits[key]
                pendingAudits[key] = if (previous == null) {
                    delta
                } else {
                    previous.copy(
                        received = previous.received + delta.received,
                        parsed = previous.parsed + delta.parsed,
                        mapped = previous.mapped + delta.mapped,
                        rejected = previous.rejected + delta.rejected,
                        rawSaved = previous.rawSaved + delta.rawSaved,
                        quoteSaved = previous.quoteSaved + delta.quoteSaved,
                        saveFailed = previous.saveFailed + delta.saveFailed
                    )
                }
            }

            fun flushAudits() {
                if (pendingAudits.isEmpty()) return
                val batch = pendingAudits.values.toList()
                if (marketRepository.recordTickAudits(batch)) {
                    pendingAudits.clear()
                } else {
                    onStatus("Tick audit batch persistence failed: ${batch.size} instruments")
                }
                lastAuditFlushAt = System.currentTimeMillis()
            }

            while (tickPersistenceWorkerRunning.get() || tickPersistenceQueue.isNotEmpty()) {
                try {
                    val batch = ArrayList<TickPersistenceEvent>(512)
                    val first = tickPersistenceQueue.poll(250L, TimeUnit.MILLISECONDS)
                    if (first != null) {
                        batch.add(first)
                        tickPersistenceQueue.drainTo(batch, 511)
                    }

                    batch.forEach { event ->
                        val saved = if (event.tick == null) {
                            null
                        } else {
                            try {
                                marketRepository.saveRawTick(event.tick)
                            } catch (e: Exception) {
                                onStatus("Raw tick save error ${event.tick.key.symbol}: ${e.message}")
                                false
                            }
                        }
                        mergeAudit(
                            if (saved == null) event.audit else event.audit.copy(
                                rawSaved = if (saved) 1 else 0,
                                saveFailed = if (saved) 0 else 1
                            )
                        )

                        processedTickPersistenceEvents.incrementAndGet()
                        lastTickPersistenceProcessedAt.set(System.currentTimeMillis())

                        if (event.tick != null && saved != true) {
                            failedTickPersistenceEvents.incrementAndGet()
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastAuditFlushAt >= 1_000L ||
                        (!tickPersistenceWorkerRunning.get() && tickPersistenceQueue.isEmpty())
                    ) {
                        flushAudits()
                    }
                } catch (e: InterruptedException) {
                    if (!tickPersistenceWorkerRunning.get()) continue
                } catch (e: Exception) {
                    onStatus("Tick persistence worker error: ${e.message}")
                }
            }

            flushAudits()
        }, "KotakTickPersistenceWorker").apply {
            isDaemon = true
            start()
        }

        tickPersistenceThread = worker
    }

    private fun safeRecordTickAudit(
        exchange: String,
        symbol: String,
        received: Int = 0,
        parsed: Int = 0,
        mapped: Int = 0,
        rejected: Int = 0,
        rawSaved: Int = 0,
        quoteSaved: Int = 0,
        saveFailed: Int = 0
    ) {
        try {
            marketRepository.recordTickAudit(
                exchange = exchange,
                symbol = symbol,
                received = received,
                parsed = parsed,
                mapped = mapped,
                rejected = rejected,
                rawSaved = rawSaved,
                quoteSaved = quoteSaved,
                saveFailed = saveFailed
            )
        } catch (e: Exception) {
            onStatus(
                "Tick audit persistence error $symbol: ${e.message}"
            )
        }
    }

    private fun processFrame(frame: ByteArray) {
        receivedFrameCount.incrementAndGet()
        val ticks = try {
            parser.parseFrame(frame)
        } catch (e: Exception) {
            frameParseFailureCount.incrementAndGet()
            onStatus("Kotak binary parse error: ${e.message}")
            return
        }
        if (ticks.isEmpty()) emptyDecodedFrameCount.incrementAndGet()

        ticks.forEach { tick ->
            if (tick.messageCode != 105) parsedTickCount.incrementAndGet()

            if (tick.messageCode == 105) {
                com.sb.backend.market.ExchangeSessionCalendar.updateFromStatus(
                    exchange = tick.exchange,
                    status = tick.status
                )
                onStatus(
                    "Market status ${tick.exchange}: ${tick.status}"
                )
                return@forEach
            }

            val symbol: String
            val exchange: String
            var resolvedInstrument: Instrument? = null

            if (tick.isIndex) {
                symbol = indexSymbol(tick.symbol)
                exchange = exchangeName(tick.exchange)

                if (symbol.isBlank() || exchange.isBlank()) {
                    rejectedTickCount.incrementAndGet()
                    unmappedTickCount.incrementAndGet()
                    return@forEach
                }
            } else {
                val key = FeedKey(
                    feedSegment = tick.exchange
                        .trim()
                        .toLowerCase(Locale.ROOT),
                    token = tick.token
                )

                val instrument = instrumentMap[key]
                    ?: requestedInstruments[key]
                    ?: activeInstruments[key]
                    ?: run {
                        rejectedTickCount.incrementAndGet()
                        unmappedTickCount.incrementAndGet()
                        enqueueTickPersistence(
                            tick = null,
                            audit = MarketRepository.TickAuditDelta(
                                exchange = exchangeName(tick.exchange).ifBlank { tick.exchange },
                                symbol = tick.symbol.ifBlank { tick.token.toString() },
                                received = 1,
                                parsed = 1,
                                mapped = 0,
                                rejected = 1
                            )
                        )
                        return@forEach
                    }

                resolvedInstrument = instrument
                symbol = instrument.symbol
                exchange = instrument.exchange
            }

            mappedTickCount.incrementAndGet()

            if (tick.ltp <= 0.0 || !tick.ltp.isFinite()) {
                invalidLtpCount.incrementAndGet()
                rejectedTickCount.incrementAndGet()
                enqueueTickPersistence(
                    tick = null,
                    audit = MarketRepository.TickAuditDelta(
                        exchange = exchange,
                        symbol = symbol,
                        received = 1,
                        parsed = 1,
                        rejected = 1
                    )
                )
                return@forEach
            }

            val received = System.currentTimeMillis()

            val quote = Quote(
                symbol = symbol,
                exchange = exchange,
                ltp = tick.ltp,
                open = tick.open.takeIf {
                    it > 0.0 && it.isFinite()
                },
                high = tick.high.takeIf {
                    it > 0.0 && it.isFinite()
                },
                low = tick.low.takeIf {
                    it > 0.0 && it.isFinite()
                },
                previousClose = tick.close.takeIf {
                    it > 0.0 && it.isFinite()
                },
                volume = tick.volume.coerceAtLeast(0L),
                change = tick.change,
                changePercent = tick.changePercent,
                timestamp = received,
                isLive = true,
                exchangeTimestamp =
                    MarketTick.normalizeMillis(tick.lastUpdateTime),
                receivedAt = received
            )

            var outcomeCounted = false
            try {
                val mKey = InstrumentKey(exchange = exchange, symbol = symbol)
                val bids = tick.buyDepth.take(5).map { d ->
                    DepthLevel(price = d.price, quantity = d.quantity, orders = d.orders)
                }
                val asks = tick.sellDepth.take(5).map { d ->
                    DepthLevel(price = d.price, quantity = d.quantity, orders = d.orders)
                }
                val bestBid = bids.firstOrNull()
                val bestAsk = asks.firstOrNull()

                val mTick = MarketTick(
                    key = mKey,
                    ltp = tick.ltp,
                    open = tick.open.takeIf { it > 0.0 && it.isFinite() },
                    high = tick.high.takeIf { it > 0.0 && it.isFinite() },
                    low = tick.low.takeIf { it > 0.0 && it.isFinite() },
                    close = tick.close.takeIf { it > 0.0 && it.isFinite() },
                    previousClose = tick.close.takeIf { it > 0.0 && it.isFinite() },
                    volume = tick.volume.coerceAtLeast(0L),
                    change = tick.change,
                    changePercent = tick.changePercent,
                    bidPrice = bestBid?.price,
                    bidQty = bestBid?.quantity,
                    askPrice = bestAsk?.price,
                    askQty = bestAsk?.quantity,
                    bids = bids,
                    asks = asks,
                    totalBuyQty = tick.totalBuyQuantity,
                    totalSellQty = tick.totalSellQuantity,
                    oi = tick.openInterest,
                    lastTradeQty = tick.lastTradeQuantity,
                    lastTradeTime = MarketTick.normalizeMillis(tick.lastTradeTime),
                    exchangeTime = MarketTick.normalizeMillis(tick.lastUpdateTime),
                    receivedAt = received,
                    isIndex = tick.isIndex
                )
                // Keep SQLite off OkHttp's WebSocket reader thread.
                // A bounded worker queue persists raw ticks and batches audit deltas.
                enqueueTickPersistence(
                    tick = mTick,
                    audit = MarketRepository.TickAuditDelta(
                        exchange = exchange,
                        symbol = symbol,
                        received = 1,
                        parsed = 1,
                        mapped = 1
                    )
                )

                val tickResult = MarketDataManager.onNewTick(mTick)
                if (tickResult.accepted) {
                    acceptedTickCount.incrementAndGet()
                } else {
                    rejectedTickCount.incrementAndGet()
                }
                outcomeCounted = true
                resolvedInstrument?.let { instrument ->
                    instrumentTickHealth.record(instrument, received, tick.ltp, tickResult.accepted)
                }
                LiveQuoteCache.updateIfAccepted(quote, tickResult.accepted)

                if (MarketDataManager.currentConnection() !=
                    MarketDataManager.ConnectionState.AUTHENTICATED
                ) {
                    MarketDataManager.updateConnection(
                        MarketDataManager.ConnectionState.AUTHENTICATED
                    )
                }

                // Persist quotes only when MarketDataManager accepts the tick.
                // Raw tick archival above remains independent of acceptance.
                if (tickResult.accepted) {
                    enqueueQuotePersistence(quote)
                }

                val count = parsedTickCount.get()

                if (count == 1L || count % 250L == 0L) {
                    val price = String.format(
                        Locale.US,
                        "%.2f",
                        tick.ltp
                    )

                    onStatus(
                        "Ticks parsed=$count mapped=${mappedTickCount.get()} " +
                            "accepted=${acceptedTickCount.get()} rejected=${rejectedTickCount.get()} " +
                            "unmapped=${unmappedTickCount.get()} | " +
                            "$symbol | Token: ${tick.token} | ₹$price"
                    )
                }
            } catch (e: Exception) {
                if (!outcomeCounted) rejectedTickCount.incrementAndGet()
                onStatus(
                    "Live quote error $symbol: ${e.message}"
                )
            }
        }
    }

    private fun enqueueQuotePersistence(quote: Quote) {
        val key = "${quote.exchange.trim().uppercase(Locale.ROOT)}|" +
            quote.symbol.trim().uppercase(Locale.ROOT)

        pendingQuotes[key] = quote

        if (!quoteFlushScheduled.compareAndSet(false, true)) return

        try {
            quoteExecutor.schedule(
                { flushPendingQuotes() },
                500L,
                TimeUnit.MILLISECONDS
            )
        } catch (_: Exception) {
            quoteFlushScheduled.set(false)
        }
    }

    private fun flushPendingQuotes() {
        quoteFlushScheduled.set(false)

        if (pendingQuotes.isEmpty()) return

        val batch = pendingQuotes.entries.map { entry ->
            entry.key to entry.value
        }

        if (batch.isEmpty()) return

        batch.forEach { (key, quote) ->
            try {
                val saved = marketRepository.saveQuote(quote)

                if (saved) {
                    // केवल वही quote हटेगी जो अभी save की गई है।
                    // इस बीच नई quote आई हो तो वह सुरक्षित रहेगी।
                    pendingQuotes.remove(key, quote)

                    safeRecordTickAudit(
                        exchange = quote.exchange,
                        symbol = quote.symbol,
                        quoteSaved = 1
                    )
                } else {
                    val queued = marketRepository.enqueueQuoteRetry(
                        quote,
                        "Initial quote persistence returned false"
                    )

                    safeRecordTickAudit(
                        exchange = quote.exchange,
                        symbol = quote.symbol,
                        saveFailed = 1
                    )

                    if (queued) {
                        pendingQuotes.remove(key, quote)
                    } else {
                        onStatus(
                            "Quote save and retry enqueue failed: ${quote.symbol}"
                        )
                    }
                }
            } catch (e: Exception) {
                val queued = marketRepository.enqueueQuoteRetry(
                    quote,
                    e.message ?: "Initial quote persistence exception"
                )

                safeRecordTickAudit(
                    exchange = quote.exchange,
                    symbol = quote.symbol,
                    saveFailed = 1
                )

                if (queued) {
                    pendingQuotes.remove(key, quote)
                } else {
                    onStatus(
                        "Quote persistence recovery failed: ${quote.symbol}"
                    )
                }
            }
        }

        // अगर flush के दौरान नई quotes आई हैं तो अगला flush schedule करें।
        if (pendingQuotes.isNotEmpty() &&
            quoteFlushScheduled.compareAndSet(false, true)
        ) {
            try {
                quoteExecutor.schedule(
                    { flushPendingQuotes() },
                    500L,
                    TimeUnit.MILLISECONDS
                )
            } catch (e: Exception) {
                quoteFlushScheduled.set(false)
                onStatus("Quote flush scheduling failed: ${e.message}")
            }
        }
    }

    private fun startQuoteRetryWorker() {
        if (!retryWorkerStarted.compareAndSet(false, true)) return

        try {
            quoteExecutor.scheduleWithFixedDelay(
                {
                    try {
                        val recovered = marketRepository.retryPendingQuotes(100)

                        if (recovered > 0) {
                            onStatus("Quote retry recovered: $recovered")
                        }
                    } catch (e: Exception) {
                        onStatus(
                            "Quote retry worker error: ${e.message}"
                        )
                    }
                },
                5L,
                5L,
                TimeUnit.SECONDS
            )
        } catch (e: Exception) {
            retryWorkerStarted.set(false)
            onStatus("Quote retry scheduler failed: ${e.message}")
        }
    }

    private fun exchangeName(feedSegment: String): String {
        return when (feedSegment.trim().toLowerCase(Locale.ROOT)) {
            "nse_cm", "nse_fo", "nse_com" -> "NSE"
            "bse_cm", "bse_fo", "bse_cd", "bse_co" -> "BSE"
            "mcx_fo" -> "MCX"
            else -> ""
        }
    }

    private fun indexSymbol(name: String): String {
        val normalized = name
            .trim()
            .toUpperCase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")

        return when (normalized) {
            "NIFTY 50", "NIFTY50" -> "NIFTY 50"
            "NIFTY BANK", "BANK NIFTY", "BANKNIFTY" -> "BANK NIFTY"
            "NIFTY FIN SERVICE",
            "NIFTY FINANCIAL SERVICES",
            "FINNIFTY" -> "FINNIFTY"
            "SENSEX" -> "SENSEX"
            else -> normalized
        }
    }

    private fun indexFeedName(symbol: String): String {
        val normalized = symbol
            .trim()
            .toUpperCase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")

        return when (normalized) {
            "NIFTY 50", "NIFTY50" -> "Nifty 50"
            "NIFTY BANK", "BANK NIFTY", "BANKNIFTY" -> "Nifty Bank"
            "FINNIFTY",
            "NIFTY FIN SERVICE",
            "NIFTY FINANCIAL SERVICES" -> "Nifty Fin Service"
            "SENSEX" -> "SENSEX"
            "NIFTY MIDCAP SELECT", "MIDCPNIFTY" -> "Nifty Midcap Select"
            "NIFTY NEXT 50" -> "Nifty Next 50"
            "NIFTY 100" -> "Nifty 100"
            "NIFTY 200" -> "Nifty 200"
            "NIFTY 500" -> "Nifty 500"
            "NIFTY MIDCAP 50" -> "Nifty Midcap 50"
            "NIFTY MIDCAP 100" -> "Nifty Midcap 100"
            "NIFTY SMALLCAP 100" -> "Nifty Smallcap 100"
            "NIFTY IT" -> "Nifty IT"
            "NIFTY AUTO" -> "Nifty Auto"
            "NIFTY PHARMA" -> "Nifty Pharma"
            "NIFTY FMCG" -> "Nifty FMCG"
            "NIFTY METAL" -> "Nifty Metal"
            "NIFTY REALTY" -> "Nifty Realty"
            "NIFTY ENERGY" -> "Nifty Energy"
            "NIFTY PSU BANK" -> "Nifty PSU Bank"
            "NIFTY PRIVATE BANK" -> "Nifty Private Bank"
            "NIFTY MEDIA" -> "Nifty Media"
            "INDIA VIX" -> "India VIX"
            else -> symbol.trim()
        }
    }

    fun isConnected(): Boolean =
        client?.isConnected() == true

    fun isAuthenticated(): Boolean =
        client?.isAuthenticated() == true

    fun webSocketClient(): KotakNeoWebSocketClient? = client

    fun liveTickMetrics(): LiveTickMetrics {
        val snapshots = instrumentTickHealth.snapshot()
        val now = System.currentTimeMillis()
        val freshCount = snapshots.count { snapshot ->
            snapshot.lastReceivedAt > 0L &&
                (now - snapshot.lastReceivedAt).coerceAtLeast(0L) <= FRESH_TICK_WINDOW_MS
        }
        return LiveTickMetrics(
            parsed = parsedTickCount.get(),
            mapped = mappedTickCount.get(),
            accepted = acceptedTickCount.get(),
            rejected = rejectedTickCount.get(),
            unmapped = unmappedTickCount.get(),
            framesReceived = receivedFrameCount.get(),
            emptyDecodedFrames = emptyDecodedFrameCount.get(),
            frameParseFailures = frameParseFailureCount.get(),
            invalidLtp = invalidLtpCount.get(),
            instrumentsWithTicks = freshCount,
            latestInstrumentTickAt = instrumentTickHealth.latestReceivedAt(),
            eligibleInstruments = instrumentMap.size,
            excludedInactive = feedEligibilityAudit.inactive,
            excludedIndices = feedEligibilityAudit.indices,
            excludedMissingToken = feedEligibilityAudit.missingToken,
            excludedMalformedToken = feedEligibilityAudit.malformedToken,
            excludedUnsupportedSegment = feedEligibilityAudit.unsupportedSegment,
            excludedDuplicateToken = feedEligibilityAudit.duplicateTokenRecords
        )
    }

    internal fun instrumentTickHealthSnapshot(): List<InstrumentTickHealthTracker.Snapshot> =
        instrumentTickHealth.snapshot()

    internal fun instrumentTickHealthReport(
        now: Long = System.currentTimeMillis(),
        staleAfterMillis: Long = 60_000L
    ): List<InstrumentTickHealthTracker.HealthRow> {
        val subscribedTokens = client?.trackedSubscriptionSnapshot().orEmpty()
        val selected = (
            instrumentMap.values +
                requestedInstruments.values +
                activeInstruments.values
            ).distinctBy { "${it.exchange.trim().uppercase()}|${it.symbol.trim().uppercase()}" }
            .filter { instrument ->
                instrumentKey(instrument)?.let { "${it.feedSegment}|${it.token}" in subscribedTokens } == true
            }
        return instrumentTickHealth.healthReport(selected, now, staleAfterMillis)
    }

    fun tickPersistenceMetrics(): TickPersistenceMetrics {
        return TickPersistenceMetrics(
            enqueued = enqueuedTickPersistenceEvents.get(),
            processed = processedTickPersistenceEvents.get(),
            dropped = droppedTickPersistenceEvents.get(),
            failed = failedTickPersistenceEvents.get(),
            queueSize = tickPersistenceQueue.size,
            maxQueueSize = maxTickPersistenceQueueSize.get(),
            lastProcessedAt = lastTickPersistenceProcessedAt.get()
        )
    }

    @Synchronized
    fun disconnect() {
        client?.unsubscribeIndices(indexTokens)
        client?.disconnect()
        client = null
        onStatus("Kotak Live Feed disconnected")
    }

    @Synchronized
    fun close() {
        client?.unsubscribeIndices(indexTokens)
        client?.shutdown()
        client = null

        // Stop accepting events and let the persistence worker drain queued ticks.
        tickPersistenceWorkerRunning.set(false)

        try {
            quoteExecutor.execute { flushPendingQuotes() }
        } catch (_: Exception) {
        }

        quoteExecutor.shutdown()

        try {
            tickPersistenceThread?.join(2_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        tickPersistenceThread = null

        onStatus("Kotak Live Feed closed")
    }
}
