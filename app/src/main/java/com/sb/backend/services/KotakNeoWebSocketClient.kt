
package com.sb.backend.services

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.URI
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

class KotakNeoWebSocketClient(
    private val ucc: String,
    private val sid: String,
    private val feedUrl: String,
    private val onStatus: (String) -> Unit,
    private val onBinaryFrame: (ByteArray) -> Unit,
    private val onAuthenticated: () -> Unit,
    private val onExchangeDividers: (Map<Int, Double>) -> Unit = {}
) {

    companion object {
        private const val MAX_RECONNECT_DELAY = 30_000L
        private const val MAX_TOTAL_SUBSCRIPTIONS = 3_000
        private const val RESERVED_INDEX_SUBSCRIPTIONS = 4
        private const val NORMAL_CLOSE_CODE = 1000
        private val RESERVED_CLOSE_CODES = setOf(1004, 1005, 1006, 1015)

        internal fun closeResponseCode(code: Int): Int =
            if (code in 1000..4999 && code !in RESERVED_CLOSE_CODES) {
                code
            } else {
                NORMAL_CLOSE_CODE
            }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val connected = AtomicBoolean(false)
    private val authenticated = AtomicBoolean(false)
    private val manuallyClosed = AtomicBoolean(false)
    private val shutdown = AtomicBoolean(false)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var reconnectAttempts = 0

    private val reconnectRunnable = Runnable {
        if (
            !manuallyClosed.get() &&
            !shutdown.get()
        ) {
            openSocket()
        }
    }

    private val subscriptions =
        Collections.synchronizedSet(linkedSetOf<String>())

    private val subscribeTokenAttempts = AtomicLong(0L)
    private val successfulTokenSendCount = AtomicLong(0L)
    private val subscribeBatchSendCount = AtomicLong(0L)
    private val subscribeSendFailureCount = AtomicLong(0L)
    private val subscriptionAckMessageCount = AtomicLong(0L)
    private val subscriptionLimitRejectedCount = AtomicLong(0L)
    private val rejectedAckMessageCount = AtomicLong(0L)
    private val priorityEvictionCount = AtomicLong(0L)
    private val acknowledgedSubscriptions = Collections.synchronizedSet(mutableSetOf<String>())
    private val rejectedAcknowledgedSubscriptions = Collections.synchronizedSet(mutableSetOf<String>())

    data class SubscriptionMetrics(
        val trackedScripSubscriptions: Int,
        val trackedIndexSubscriptions: Int,
        val tokenSendAttempts: Long,
        val successfulTokenSends: Long,
        val batchesSent: Long,
        val sendFailures: Long,
        val acknowledgementMessages: Long,
        val acknowledgedTokens: Int,
        val rejectedAcknowledgedTokens: Int,
        val pendingAcknowledgementTokens: Int,
        val limitRejectedTokens: Long,
        val rejectedAcknowledgementMessages: Long,
        val priorityEvictions: Long
    )

    fun subscriptionMetrics(): SubscriptionMetrics {
        val tracked = synchronized(subscriptions) { subscriptions.toSet() } +
            synchronized(indexSubscriptions) { indexSubscriptions.toSet() }
        val acknowledged = synchronized(acknowledgedSubscriptions) { acknowledgedSubscriptions.toSet() }
        val rejected = synchronized(rejectedAcknowledgedSubscriptions) { rejectedAcknowledgedSubscriptions.toSet() }
        val acceptedCount = acknowledged.intersect(tracked).size
        val rejectedCount = rejected.intersect(tracked).size
        return SubscriptionMetrics(
            trackedScripSubscriptions = subscriptions.size,
            trackedIndexSubscriptions = indexSubscriptions.size,
            tokenSendAttempts = subscribeTokenAttempts.get(),
            successfulTokenSends = successfulTokenSendCount.get(),
            batchesSent = subscribeBatchSendCount.get(),
            sendFailures = subscribeSendFailureCount.get(),
            acknowledgementMessages = subscriptionAckMessageCount.get(),
            acknowledgedTokens = acceptedCount,
            rejectedAcknowledgedTokens = rejectedCount,
            pendingAcknowledgementTokens = (tracked.size - acceptedCount - rejectedCount).coerceAtLeast(0),
            limitRejectedTokens = subscriptionLimitRejectedCount.get(),
            rejectedAcknowledgementMessages = rejectedAckMessageCount.get(),
            priorityEvictions = priorityEvictionCount.get()
        )
    }

    private val indexSubscriptions =
        Collections.synchronizedSet(mutableSetOf<String>())

    private fun applyExchangeDividers(json: JSONObject) {
        val exchanges = json.optJSONObject("exchanges") ?: return
        val exchangeIds = mapOf(
            "none" to 0, "nse_cm" to 1, "nse_fo" to 2, "cde_fo" to 3,
            "nse_com" to 4, "bse_cm" to 5, "bse_fo" to 6, "bse_cd" to 7,
            "bse_co" to 8, "mcx_fo" to 9, "ncd_co" to 10
        )
        val values = mutableMapOf<Int, Double>()
        val keys = exchanges.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val id = exchangeIds[name.lowercase()] ?: continue
            val divider = exchanges.optJSONObject(name)?.optDouble("divider", 0.0) ?: 0.0
            if (divider.isFinite() && divider > 0.0) values[id] = divider
        }
        if (values.isNotEmpty()) onExchangeDividers(values)
    }

    private fun status(message: String) {
        mainHandler.post {
            onStatus(message)
        }
    }

    private fun websocketUrl(): String {
        val value = feedUrl.trim()

        require(value.isNotBlank()) {
            "Kotak feed URL missing"
        }

        val wsUrl = when {
            value.startsWith("https://", ignoreCase = true) ->
                "wss://" + value.substring(8)

            value.startsWith("wss://", ignoreCase = true) ->
                value

            else -> throw IllegalArgumentException(
                "Invalid Kotak feed URL scheme: HTTPS/WSS required"
            )
        }

        val uri = URI(wsUrl)

        require(
            uri.host != null &&
                uri.path.isNotBlank()
        ) {
            "Invalid Kotak WebSocket endpoint"
        }

        return wsUrl
    }

    @Synchronized
    fun connect() {
        check(!shutdown.get()) {
            "Kotak WebSocket client has been shut down"
        }

        require(ucc.isNotBlank()) {
            "Kotak UCC missing"
        }

        require(sid.isNotBlank()) {
            "Kotak SID missing"
        }

        require(feedUrl.isNotBlank()) {
            "Kotak feed URL missing"
        }

        manuallyClosed.set(false)
        reconnectAttempts = 0

        mainHandler.removeCallbacks(reconnectRunnable)

        if (
            connected.get() ||
            authenticated.get()
        ) {
            return
        }

        openSocket()
    }

    @Synchronized
    private fun openSocket() {
        if (
            manuallyClosed.get() ||
            shutdown.get()
        ) {
            return
        }

        if (
            connected.get() ||
            authenticated.get()
        ) {
            return
        }

        mainHandler.removeCallbacks(reconnectRunnable)

        val wsUrl = try {
            websocketUrl()
        } catch (e: Exception) {
            status(
                "ERROR | Invalid WebSocket URL: " +
                    (e.message ?: "Unknown error")
            )
            return
        }

        status("CONNECTING | Connecting to Kotak WebSocket...")

        val request = Request.Builder()
            .url(wsUrl)
            .build()

        try {
            val newSocket = client.newWebSocket(
                request,
                createListener()
            )

            socket = newSocket

        } catch (e: Exception) {
            connected.set(false)
            authenticated.set(false)

            status(
                "ERROR | WebSocket creation failed: " +
                    (e.message ?: "Unknown error")
            )

            scheduleReconnect()
        }
    }

    private fun createListener(): WebSocketListener {

        return object : WebSocketListener() {

            private fun isCurrent(
                webSocket: WebSocket
            ): Boolean {
                return socket === webSocket &&
                    !manuallyClosed.get() &&
                    !shutdown.get()
            }

            override fun onOpen(
                webSocket: WebSocket,
                response: Response
            ) {
                if (!isCurrent(webSocket)) {
                    webSocket.close(1000, "Stale connection")
                    return
                }

                connected.set(true)
                authenticated.set(false)

                val auth = JSONObject().apply {
                    put("user", ucc)
                    put("auth", sid)
                    put("format", "native_batch")
                    put("source", "NEOTRADEAPI")
                    put("platform", "Web")
                    put("sdk_version", 1.1)
                    put("sdk_date", java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()))
                    put("conn_req_time", System.currentTimeMillis())
                    put("version", "1.2.3")
                    put("sessionValidation", false)
                }

                val sent = webSocket.send(auth.toString())

                if (!sent) {
                    status("ERROR | Authentication request send failed")
                    webSocket.close(1011, "Authentication send failed")
                    return
                }

                status(
                    "CONNECTED | WebSocket connected. Authenticating..."
                )
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String
            ) {
                if (!isCurrent(webSocket)) return

                handleTextMessage(webSocket, text)
            }

            override fun onMessage(
                webSocket: WebSocket,
                bytes: ByteString
            ) {
                if (!isCurrent(webSocket)) return

                try {
                    onBinaryFrame(bytes.toByteArray())
                } catch (e: Exception) {
                    status(
                        "ERROR | Binary frame processing failed: " +
                            (e.message ?: "Unknown error")
                    )
                }
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String
            ) {
                webSocket.close(closeResponseCode(code), "Closing")
            }

            override fun onClosed(
                webSocket: WebSocket,
                code: Int,
                reason: String
            ) {
                if (socket !== webSocket) return

                connected.set(false)
                authenticated.set(false)
                socket = null

                status(
                    if (code == 1005) {
                        "WARNING | WebSocket closed by peer without status code; reconnecting..."
                    } else {
                        "ERROR | WebSocket closed: $code $reason"
                    }
                )

                scheduleReconnect()
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?
            ) {
                if (socket !== webSocket) return

                connected.set(false)
                authenticated.set(false)
                socket = null

                status(
                    "ERROR | WebSocket error: " +
                        (t.message ?: "Unknown error")
                )

                scheduleReconnect()
            }
        }
    }

    private fun handleTextMessage(
        webSocket: WebSocket,
        text: String
    ) {
        try {
            val json = JSONObject(text)
            val code = json.optInt("message_code", -1)

            when (code) {

                1117 -> {
                    if (socket !== webSocket) return

                    val responseFormat = json.optString("format", "native_batch")
                    if (responseFormat == "native_fallback") {
                        authenticated.set(false)
                        manuallyClosed.set(true)
                        status("ERROR | Kotak server downgraded feed to native_fallback; unsupported protocol")
                        mainHandler.removeCallbacks(reconnectRunnable)
                        webSocket.close(1008, "Unsupported native_fallback format")
                        return
                    }
                    applyExchangeDividers(json)
                    acknowledgedSubscriptions.clear()
                    rejectedAcknowledgedSubscriptions.clear()
                    authenticated.set(true)
                    reconnectAttempts = 0

                    status(
                        "AUTHENTICATED | Kotak WebSocket authenticated"
                    )

                    resubscribe(webSocket)

                    mainHandler.post {
                        if (
                            socket === webSocket &&
                            authenticated.get()
                        ) {
                            onAuthenticated()
                        }
                    }
                }

                1120 -> {
                    if (socket !== webSocket) return

                    authenticated.set(false)

                    status(
                        "ERROR | Kotak WebSocket authentication failed: " +
                            json.optString("message", text)
                    )

                    // Authentication failure should not cause
                    // an unlimited reconnect loop.
                    manuallyClosed.set(true)

                    mainHandler.removeCallbacks(reconnectRunnable)

                    webSocket.close(
                        1008,
                        "Authentication failed"
                    )
                }

                1119 -> {
                    applyExchangeDividers(json)
                    status(
                        "Kotak WebSocket connection response received"
                    )
                }

                1109 -> {
                    subscriptionAckMessageCount.incrementAndGet()
                    val errorCode = json.optInt("error_code", 0)
                    val data = json.optJSONObject("data")
                    val ackKeys = data?.keys()?.asSequence()?.toList().orEmpty()
                    if (errorCode == 0 && ackKeys.isNotEmpty()) {
                        acknowledgedSubscriptions.addAll(ackKeys)
                        rejectedAcknowledgedSubscriptions.removeAll(ackKeys.toSet())
                    } else if (errorCode != 0) {
                        rejectedAckMessageCount.incrementAndGet()
                        if (ackKeys.isNotEmpty()) {
                            rejectedAcknowledgedSubscriptions.addAll(ackKeys)
                            acknowledgedSubscriptions.removeAll(ackKeys.toSet())
                        }
                    }
                    status(
                        "Kotak subscription ACK: message=$errorCode, tokens=${ackKeys.size}, " +
                            "accepted-keys=${if (errorCode == 0) ackKeys.size else 0}"
                    )
                }

                else -> {
                    status(
                        json.optString(
                            "message",
                            "WebSocket message received: $code"
                        )
                    )
                }
            }

        } catch (e: Exception) {
            status(
                "WebSocket text message received"
            )
        }
    }

    // -------------------------------------------------
    // EQUITY / F&O / MCX SUBSCRIPTION
    // Format: nse_cm|2885
    // -------------------------------------------------

    fun trackedSubscriptionSnapshot(): Set<String> =
        synchronized(subscriptions) { subscriptions.toSet() } +
            synchronized(indexSubscriptions) { indexSubscriptions.toSet() }

    @Synchronized
    fun subscribePriority(tokens: List<String>): List<String> {
        if (shutdown.get()) return emptyList()
        val requested = tokens.filter { it.isNotBlank() }.map { it.trim() }.distinct()
        val current = synchronized(subscriptions) { subscriptions.toList() }
        val currentIndices = synchronized(indexSubscriptions) { indexSubscriptions.size }
        val limit = MAX_TOTAL_SUBSCRIPTIONS - maxOf(RESERVED_INDEX_SUBSCRIPTIONS, currentIndices)
        val plan = KotakSubscriptionBatchPlanner.prioritySelection(current, requested, limit)
        if (plan.evicted.isNotEmpty()) {
            priorityEvictionCount.addAndGet(plan.evicted.size.toLong())
            unsubscribe(plan.evicted)
            status("Priority feed request evicted ${plan.evicted.size} lower-priority scrip subscription(s)")
        }
        val added = plan.selected.filterNot { it in current }
        if (added.isNotEmpty()) subscribe(added)
        if (plan.rejected.isNotEmpty()) {
            subscriptionLimitRejectedCount.addAndGet(plan.rejected.size.toLong())
            status("WARNING | Priority subscription still over limit; rejected ${plan.rejected.size} token(s)")
        }
        return plan.evicted
    }

    @Synchronized
    fun subscribe(tokens: List<String>) {

        if (shutdown.get()) return

        val newTokens = mutableListOf<String>()
        val requested = tokens.filter { it.isNotBlank() }.map { it.trim() }.distinct()
        var rejectedNewTokens = 0
        val currentIndices = synchronized(indexSubscriptions) { indexSubscriptions.size }
        val scripLimit = MAX_TOTAL_SUBSCRIPTIONS - maxOf(RESERVED_INDEX_SUBSCRIPTIONS, currentIndices)
        val currentScrips = synchronized(subscriptions) { subscriptions.size }
        val available = (scripLimit - currentScrips).coerceAtLeast(0)
        requested.forEach { token ->
            if (subscriptions.contains(token)) return@forEach
            if (newTokens.size >= available) {
                subscriptionLimitRejectedCount.incrementAndGet()
                rejectedNewTokens++
                return@forEach
            }
            if (subscriptions.add(token)) newTokens.add(token)
        }
        if (rejectedNewTokens > 0) {
            status("WARNING | Subscription cap: rejected $rejectedNewTokens new scrip tokens; limit=$MAX_TOTAL_SUBSCRIPTIONS total (indices reserved)")
        }

        if (
            authenticated.get() &&
            newTokens.isNotEmpty()
        ) {
            sendScripSubscriptions(newTokens)
        }
    }

    @Synchronized
    fun unsubscribe(tokens: List<String>) {

        val removedTokens = mutableListOf<String>()

        tokens.asSequence()
            .filter { it.isNotBlank() }
            .map { it.trim() }
            .distinct()
            .forEach { token ->
                if (subscriptions.remove(token)) {
                    removedTokens.add(token)
                }
            }

        if (
            authenticated.get() &&
            removedTokens.isNotEmpty()
        ) {
            sendUnsubscribeScrips(removedTokens)
        }
    }

    private fun sendScripSubscriptions(
        tokens: List<String>
    ) {
        val activeSocket = socket ?: return

        if (!authenticated.get()) return

        KotakSubscriptionBatchPlanner.batches(tokens)
            .forEach { batch ->
                subscribeTokenAttempts.addAndGet(batch.size.toLong())
                subscribeBatchSendCount.incrementAndGet()

                val payload = JSONObject().apply {
                    put("event", "subscribeScrips")
                    put("inputtoken", batch.joinToString(","))
                    put("ack_symbol", true)
                }

                val sent = try {
                    activeSocket.send(payload.toString())
                } catch (e: Exception) {
                    false
                }
                if (sent) {
                    successfulTokenSendCount.addAndGet(batch.size.toLong())
                } else {
                    subscribeSendFailureCount.incrementAndGet()
                    status(
                        "ERROR | Scrip subscription send failed"
                    )
                }
            }
    }

    private fun sendUnsubscribeScrips(
        tokens: List<String>
    ) {
        val activeSocket = socket ?: return

        if (!authenticated.get()) return

        KotakSubscriptionBatchPlanner.batches(tokens)
            .forEach { batch ->

                val payload = JSONObject().apply {
                    put("event", "unsubscribeScrips")
                    put("inputtoken", batch.joinToString(","))
                    put("ack_symbol", true)
                }

                if (!activeSocket.send(payload.toString())) {
                    status(
                        "ERROR | Scrip unsubscribe send failed"
                    )
                }
            }
    }

    // -------------------------------------------------
    // INDEX SUBSCRIPTION
    // Format: nse_cm|Nifty 50
    // -------------------------------------------------

    @Synchronized
    fun subscribeIndices(indices: List<String>) {

        if (shutdown.get()) return

        val newIndices = mutableListOf<String>()
        val requested = indices.filter { it.isNotBlank() }.map { it.trim() }.distinct()
        var rejectedNewIndices = 0
        val currentScrips = synchronized(subscriptions) { subscriptions.size }
        val currentIndices = synchronized(indexSubscriptions) { indexSubscriptions.size }
        val available = (MAX_TOTAL_SUBSCRIPTIONS - currentScrips - currentIndices).coerceAtLeast(0)
        requested.forEach { index ->
            if (indexSubscriptions.contains(index)) return@forEach
            if (newIndices.size >= available) {
                subscriptionLimitRejectedCount.incrementAndGet()
                rejectedNewIndices++
                return@forEach
            }
            if (indexSubscriptions.add(index)) newIndices.add(index)
        }
        if (rejectedNewIndices > 0) {
            status("WARNING | Subscription cap: rejected $rejectedNewIndices index tokens; limit=$MAX_TOTAL_SUBSCRIPTIONS total")
        }

        if (
            authenticated.get() &&
            newIndices.isNotEmpty()
        ) {
            sendIndexSubscriptions(newIndices)
        }
    }

    @Synchronized
    fun unsubscribeIndices(indices: List<String>) {

        val removedIndices = mutableListOf<String>()

        indices.asSequence()
            .filter { it.isNotBlank() }
            .map { it.trim() }
            .distinct()
            .forEach { index ->
                if (indexSubscriptions.remove(index)) {
                    removedIndices.add(index)
                }
            }

        if (
            authenticated.get() &&
            removedIndices.isNotEmpty()
        ) {
            sendUnsubscribeIndices(removedIndices)
        }
    }

    private fun sendIndexSubscriptions(
        indices: List<String>
    ) {
        val activeSocket = socket ?: return

        if (!authenticated.get()) return

        KotakSubscriptionBatchPlanner.batches(indices)
            .forEach { batch ->
                subscribeBatchSendCount.incrementAndGet()

                val payload = JSONObject().apply {
                    put("event", "subscribeIndices")
                    put("inputtoken", batch.joinToString(","))
                }

                if (!activeSocket.send(payload.toString())) {
                    subscribeSendFailureCount.incrementAndGet()
                    status(
                        "ERROR | Index subscription send failed"
                    )
                }
            }
    }

    private fun sendUnsubscribeIndices(
        indices: List<String>
    ) {
        val activeSocket = socket ?: return

        if (!authenticated.get()) return

        indices.distinct()
            .chunked(KotakSubscriptionBatchPlanner.MAX_BATCH_SIZE)
            .forEach { batch ->

                val payload = JSONObject().apply {
                    put("event", "unsubscribeIndices")
                    put("inputtoken", batch.joinToString(","))
                }

                if (!activeSocket.send(payload.toString())) {
                    status(
                        "ERROR | Index unsubscribe send failed"
                    )
                }
            }
    }

    // -------------------------------------------------
    // RECONNECT AND RESUBSCRIBE
    // -------------------------------------------------

    private fun resubscribe(
        webSocket: WebSocket
    ) {

        if (
            socket !== webSocket ||
            !authenticated.get()
        ) {
            return
        }

        val scripSnapshot = synchronized(subscriptions) {
            subscriptions.toList()
        }

        val indexSnapshot = synchronized(indexSubscriptions) {
            indexSubscriptions.toList()
        }

        KotakSubscriptionBatchPlanner.batches(scripSnapshot)
            .forEach { batch ->

                val payload = JSONObject().apply {
                    put("event", "subscribeScrips")
                    put("inputtoken", batch.joinToString(","))
                    put("ack_symbol", true)
                }

                subscribeTokenAttempts.addAndGet(batch.size.toLong())
                subscribeBatchSendCount.incrementAndGet()
                if (webSocket.send(payload.toString())) {
                    successfulTokenSendCount.addAndGet(batch.size.toLong())
                } else {
                    subscribeSendFailureCount.incrementAndGet()
                    status(
                        "ERROR | Restoring scrip subscriptions failed"
                    )
                }
            }

        KotakSubscriptionBatchPlanner.batches(indexSnapshot)
            .forEach { batch ->

                val payload = JSONObject().apply {
                    put("event", "subscribeIndices")
                    put("inputtoken", batch.joinToString(","))
                }

                subscribeBatchSendCount.incrementAndGet()
                if (!webSocket.send(payload.toString())) {
                    subscribeSendFailureCount.incrementAndGet()
                    status(
                        "ERROR | Restoring index subscriptions failed"
                    )
                }
            }

        status(
            "Restored ${scripSnapshot.size} scrips and " +
                "${indexSnapshot.size} indices"
        )
    }

    @Synchronized
    private fun scheduleReconnect() {

        if (
            manuallyClosed.get() ||
            shutdown.get()
        ) {
            return
        }

        mainHandler.removeCallbacks(reconnectRunnable)

        val exponent = reconnectAttempts.coerceAtMost(5)

        val delay = minOf(
            MAX_RECONNECT_DELAY,
            1000L * (1L shl exponent)
        )

        reconnectAttempts = (reconnectAttempts + 1).coerceAtMost(Int.MAX_VALUE)

        status(
            "RECONNECTING | attempt $reconnectAttempts in ${delay / 1000} seconds..."
        )

        mainHandler.postDelayed(
            reconnectRunnable,
            delay
        )
    }

    // -------------------------------------------------
    // CONNECTION STATUS
    // -------------------------------------------------

    fun isConnected(): Boolean {
        return connected.get()
    }

    fun isAuthenticated(): Boolean {
        return authenticated.get()
    }

    @Synchronized
    fun disconnect() {

        manuallyClosed.set(true)

        mainHandler.removeCallbacks(reconnectRunnable)

        connected.set(false)
        authenticated.set(false)

        val activeSocket = socket
        socket = null

        activeSocket?.close(
            1000,
            "User disconnected"
        )

        status("Kotak WebSocket disconnected")
    }

    @Synchronized
    fun shutdown() {

        if (!shutdown.compareAndSet(false, true)) {
            return
        }

        disconnect()

        client.dispatcher()
            .cancelAll()

        client.dispatcher()
            .executorService()
            .shutdown()

        client.connectionPool()
            .evictAll()
    }
}
