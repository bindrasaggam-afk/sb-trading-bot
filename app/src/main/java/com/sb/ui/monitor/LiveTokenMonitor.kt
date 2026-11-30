package com.sb.ui.monitor

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.sb.backend.core.BackendManager
import com.sb.backend.market.MarketDataManager
import com.sb.backend.market.repo.MarketFeedRepository
import com.sb.backend.services.KotakSessionCoordinator
import com.sb.backend.services.MarketRuntimeService
import com.sb.signals.services.SignalsPlatform
import com.sb.backend.models.Instrument
import com.sb.ui.theme.AppDesign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LiveTokenMonitor(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private var mainDialog: Dialog? = null
    private var categoryDialog: Dialog? = null
    private var tickHealthDialog: Dialog? = null
    private var tickHealthList: ListView? = null
    private var lastHealthRows: List<String>? = null
    private var integrationDialog: Dialog? = null
    private var integrationList: ListView? = null
    private var integrationRows: List<String>? = null
    private var integrationPollJob: Job? = null
    private var monitorJob: Job? = null
    private var metricsPollJob: Job? = null
    private var instruments: List<Instrument> = emptyList()
    private var tickKeys: Set<String> = emptySet()
    private val LIVE_TICK_FRESHNESS_MS = 60_000L
    private val HEALTH_DIALOG_REFRESH_MS = 5_000L
    private var lastHealthDialogRefreshAt = 0L
    private var counts = LiveTokenCounts()
    private var tokenAudit = TokenAuditSummary()
    private var activeCategory: LiveTokenCategory? = null
    private var statusView: TextView? = null
    private var withTickCountView: TextView? = null
    private var tokenCountView: TextView? = null
    private var noTokenCountView: TextView? = null
    private var noLivePriceCountView: TextView? = null
    private var categoryCountView: TextView? = null
    private var categoryListView: ListView? = null
    private var lastRenderedCounts: LiveTokenCounts? = null
    private var loadError: String? = null

    fun show() {
        dismiss()

        val dialog = buildMainDialog()
        mainDialog = dialog
        showDialog(dialog, 0.92f, 0.72f)
        startMonitoring()
        refreshInstruments()
    }

    fun dismiss() {
        stopMonitoring()
        categoryDialog?.dismiss()
        categoryDialog = null
        tickHealthDialog?.dismiss()
        tickHealthDialog = null
        integrationDialog?.dismiss()
        integrationDialog = null
        integrationList = null
        integrationRows = null
        integrationPollJob?.cancel()
        integrationPollJob = null
        tickHealthList = null
        lastHealthRows = null
        activeCategory = null
        categoryCountView = null
        categoryListView = null
        lastRenderedCounts = null
        mainDialog?.dismiss()
        mainDialog = null
        clearMainViews()
    }

    private fun buildMainDialog(): Dialog {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppDesign.background)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = AppDesign.text(context, "Live Token", 19f, AppDesign.textPrimary, true)
        title.layoutParams = LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        )
        val close = AppDesign.text(context, "✕", 22f, AppDesign.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(2), dp(8))
            setOnClickListener { dismiss() }
        }
        val healthButton = AppDesign.text(context, "Tick Health", 12f, AppDesign.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { showTickHealthDialog() }
        }
        val integrationButton = AppDesign.text(context, "Integration", 12f, AppDesign.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { showIntegrationDialog() }
        }
        header.addView(title)
        header.addView(healthButton)
        header.addView(integrationButton)
        header.addView(close)
        root.addView(header)

        statusView = AppDesign.text(
            context,
            "Loading instruments...",
            11f,
            AppDesign.textMuted,
            false
        ).apply {
            setPadding(0, dp(2), 0, dp(10))
            maxLines = 9
        }
        root.addView(statusView)

        val withTick = categoryCard(
            root,
            LiveTokenCategory.TOKEN_WITH_TICK,
            AppDesign.positive
        ) { view -> withTickCountView = view }
        val token = categoryCard(
            root,
            LiveTokenCategory.TOKEN_ONLY,
            AppDesign.accent
        ) { view -> tokenCountView = view }
        val noToken = categoryCard(
            root,
            LiveTokenCategory.NO_TOKEN,
            AppDesign.negative
        ) { view -> noTokenCountView = view }
        val noLivePrice = categoryCard(
            root,
            LiveTokenCategory.NO_LIVE_PRICE,
            Color.rgb(251, 146, 60)
        ) { view -> noLivePriceCountView = view }

        withTick.setOnClickListener { showCategory(LiveTokenCategory.TOKEN_WITH_TICK) }
        token.setOnClickListener { showCategory(LiveTokenCategory.TOKEN_ONLY) }
        noToken.setOnClickListener { showCategory(LiveTokenCategory.NO_TOKEN) }
        noLivePrice.setOnClickListener { showCategory(LiveTokenCategory.NO_LIVE_PRICE) }

        val dialog = Dialog(context)
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            if (mainDialog == dialog) {
                stopMonitoring()
                categoryDialog?.dismiss()
                categoryDialog = null
                activeCategory = null
                categoryCountView = null
                categoryListView = null
                lastRenderedCounts = null
                mainDialog = null
                clearMainViews()
            }
        }
        return dialog
    }

    private fun categoryCard(
        root: LinearLayout,
        category: LiveTokenCategory,
        color: Int,
        onCountView: (TextView) -> Unit
    ): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = AppDesign.cardBackground(context, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, dp(10))
            }
        }

        val label = AppDesign.text(context, category.label, 15f, AppDesign.textPrimary, true)
        val count = AppDesign.text(context, "0", 25f, color, true, true).apply {
            setPadding(0, dp(4), 0, dp(2))
        }
        val hint = AppDesign.text(
            context,
            when (category) {
                LiveTokenCategory.TOKEN_WITH_TICK -> "Live total count"
                LiveTokenCategory.TOKEN_ONLY -> "Token exists, tick not received"
                LiveTokenCategory.NO_TOKEN -> "Names with missing details"
                LiveTokenCategory.NO_LIVE_PRICE -> "Missing price reasons"
            },
            10f,
            AppDesign.textMuted,
            false
        )

        label.setOnClickListener { card.performClick() }
        count.setOnClickListener { card.performClick() }
        hint.setOnClickListener { card.performClick() }

        card.addView(label)
        card.addView(count)
        card.addView(hint)
        root.addView(card)
        onCountView(count)
        return card
    }

    private fun showCategory(category: LiveTokenCategory) {
        lastRenderedCounts = null

        categoryDialog?.dismiss()
        activeCategory = category
        val dialog = buildCategoryDialog(category)
        categoryDialog = dialog
        dialog.setOnDismissListener {
            if (categoryDialog == dialog) {
                categoryDialog = null
                activeCategory = null
                categoryCountView = null
                categoryListView = null
                lastRenderedCounts = null
            }
        }

        if (category == LiveTokenCategory.TOKEN_WITH_TICK) {
            showDialog(dialog, 0.86f, 0.42f)
        } else {
            showDialog(dialog, 0.94f, 0.84f)
        }
        renderCategoryDialog()
    }

    private fun buildCategoryDialog(category: LiveTokenCategory): Dialog {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppDesign.background)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = AppDesign.text(context, category.label, 17f, AppDesign.textPrimary, true)
        title.layoutParams = LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        )
        val close = AppDesign.text(context, "✕", 22f, AppDesign.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(2), dp(8))
            setOnClickListener { dialogForCategory()?.dismiss() }
        }
        header.addView(title)
        header.addView(close)
        root.addView(header)

        val count = AppDesign.text(
            context,
            "",
            16f,
            AppDesign.accent,
            true
        ).apply {
            setPadding(0, dp(4), 0, dp(10))
        }
        categoryCountView = count
        root.addView(count)

        if (category == LiveTokenCategory.TOKEN_WITH_TICK) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = AppDesign.cardBackground(context, 14)
                setPadding(dp(16), dp(18), dp(16), dp(18))
            }
            val total = AppDesign.text(context, "0", 34f, AppDesign.positive, true, true)
            total.gravity = Gravity.CENTER
            val note = AppDesign.text(
                context,
                "Token available and live tick received • updating live",
                11f,
                AppDesign.textMuted,
                false
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            }
            val closeButton = AppDesign.text(
                context,
                "Close",
                13f,
                AppDesign.accent,
                true
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(14), 0, 0)
                setOnClickListener { dialogForCategory()?.dismiss() }
            }
            box.addView(total)
            box.addView(note)
            box.addView(closeButton)
            root.addView(box)
            categoryCountView = total
            categoryListView = null
        } else {
            val list = ListView(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                divider = android.graphics.drawable.ColorDrawable(AppDesign.divider)
                dividerHeight = 1
                setPadding(0, 0, 0, dp(6))
                clipToPadding = false
            }
            categoryListView = list
            root.addView(
                list,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
        }

        val dialog = Dialog(context)
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(false)
        return dialog
    }

    private fun dialogForCategory(): Dialog? = categoryDialog

    private fun startMonitoring() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            MarketFeedRepository.observeTicks().debounce(500L).collect { ticks ->
                val now = System.currentTimeMillis()
                tickKeys = ticks.filterValues { tick ->
                    tick.receivedAt > 0L && (now - tick.receivedAt).coerceAtLeast(0L) <= LIVE_TICK_FRESHNESS_MS
                }.keys.map { it.key() }.toSet()
                applySnapshot()
            }
        }
        metricsPollJob?.cancel()
        metricsPollJob = scope.launch {
            while (isActive) {
                refreshTickFreshness()
                applySnapshot()
                renderTickHealthDialog()
                delay(2_000L)
            }
        }
    }

    private fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
        metricsPollJob?.cancel()
        metricsPollJob = null
        tickHealthDialog?.dismiss()
        tickHealthDialog = null
        tickHealthList = null
        lastHealthRows = null
        integrationPollJob?.cancel()
        integrationPollJob = null
        integrationDialog?.dismiss()
        integrationDialog = null
        integrationList = null
        integrationRows = null
    }

    private fun refreshInstruments() {
        statusView?.text = "Loading instruments..."
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                if (!BackendManager.isInitialized()) {
                    emptyList()
                } else {
                    BackendManager.instruments().getActive(50_000)
                }
            }
            loadError = when {
                !BackendManager.isInitialized() -> "Backend is not initialized yet."
                loaded.isEmpty() -> "No active instruments found. Sync scrip master."
                else -> null
            }
            instruments = loaded
            tokenAudit = LiveTokenClassifier.auditTokens(loaded)
            applySnapshot()
        }
    }

    private fun refreshTickFreshness() {
        val now = System.currentTimeMillis()
        tickKeys = MarketFeedRepository.observeTicks().value.filterValues { tick ->
            tick.receivedAt > 0L && (now - tick.receivedAt).coerceAtLeast(0L) <= LIVE_TICK_FRESHNESS_MS
        }.keys.map { it.key() }.toSet()
    }

    private fun applySnapshot() {
        counts = LiveTokenClassifier.counts(instruments, tickKeys)
        updateMainCounts()
        renderCategoryDialog()
    }

    private fun subscribedKeys(): Set<String> = try {
        MarketDataManager.activeKeys().map { it.key() }.toSet()
    } catch (_: Exception) {
        emptySet()
    }

    private fun updateMainCounts() {
        withTickCountView?.text = counts.tokenWithTick.toString()
        tokenCountView?.text = counts.tokenOnly.toString()
        noTokenCountView?.text = counts.noToken.toString()
        noLivePriceCountView?.text = counts.noLivePrice.toString()

        val error = loadError
        val feed = KotakSessionCoordinator.liveFeed()
        val tickMetrics = feed?.liveTickMetrics()
        val persistence = feed?.tickPersistenceMetrics()
        val subscriptionMetrics = feed?.webSocketClient()?.subscriptionMetrics()
        val selectionStatus = KotakSessionCoordinator.feedSelectionStatus()
        val candleDiagnostics = MarketDataManager.candleDiagnostics()
        statusView?.text = if (error != null) {
            error
        } else {
            "MASTER ${counts.total} | token ${counts.token} (${if (counts.total > 0) counts.token * 100 / counts.total else 0}%) | " +
                "missing ${counts.noToken} | invalid ${tokenAudit.invalid} | duplicates ${tokenAudit.duplicate}\n" +
                "${selectionStatus}\n" +
                "APP active keys ${subscribedKeys().size} (not Broker ACK) | fresh tick keys (<60s) ${tickKeys.size}\n" +
                "WS tracked scrip/index ${subscriptionMetrics?.trackedScripSubscriptions ?: 0}/${subscriptionMetrics?.trackedIndexSubscriptions ?: 0} | " +
                "send-ok ${subscriptionMetrics?.successfulTokenSends ?: 0} | ACK msgs ${subscriptionMetrics?.acknowledgementMessages ?: 0} | " +
                "ACK keys accepted/rejected/pending ${subscriptionMetrics?.acknowledgedTokens ?: 0}/${subscriptionMetrics?.rejectedAcknowledgedTokens ?: 0}/${subscriptionMetrics?.pendingAcknowledgementTokens ?: 0} | " +
                "cap rejects ${subscriptionMetrics?.limitRejectedTokens ?: 0} | ACK-error msgs ${subscriptionMetrics?.rejectedAcknowledgementMessages ?: 0} | chart evictions ${subscriptionMetrics?.priorityEvictions ?: 0}\n" +
                "FEED eligible/excluded inactive/index/missing/malformed/unsupported/duplicate ${tickMetrics?.eligibleInstruments ?: 0}/" +
                "${tickMetrics?.excludedInactive ?: 0}/${tickMetrics?.excludedIndices ?: 0}/${tickMetrics?.excludedMissingToken ?: 0}/" +
                "${tickMetrics?.excludedMalformedToken ?: 0}/${tickMetrics?.excludedUnsupportedSegment ?: 0}/${tickMetrics?.excludedDuplicateToken ?: 0}\n" +
                "TICKS instruments ${tickMetrics?.instrumentsWithTicks ?: 0} | latest age " +
                "${if ((tickMetrics?.latestInstrumentTickAt ?: 0L) > 0L) ((System.currentTimeMillis() - (tickMetrics?.latestInstrumentTickAt ?: 0L)).coerceAtLeast(0L) / 1000L).toString() + "s" else "none"} | " +
                "frames/parse-error/empty/invalid-LTP ${tickMetrics?.framesReceived ?: 0}/${tickMetrics?.frameParseFailures ?: 0}/${tickMetrics?.emptyDecodedFrames ?: 0}/${tickMetrics?.invalidLtp ?: 0}\n" +
                "parsed/mapped/accepted/rejected/unmapped ${tickMetrics?.parsed ?: 0}/${tickMetrics?.mapped ?: 0}/${tickMetrics?.accepted ?: 0}/${tickMetrics?.rejected ?: 0}/${tickMetrics?.unmapped ?: 0}\n" +
                "PERSIST processed/dropped/failed/queue ${persistence?.processed ?: 0}/${persistence?.dropped ?: 0}/${persistence?.failed ?: 0}/${persistence?.queueSize ?: 0} | " +
                "CANDLE accepted/duplicate/invalid ${candleDiagnostics.accepted}/${candleDiagnostics.duplicatesRejected}/${candleDiagnostics.invalidRejected}"
        }
    }

    private fun renderCategoryDialog() {
        val category = activeCategory ?: return
        val countView = categoryCountView ?: return

        countView.text = when (category) {
            LiveTokenCategory.TOKEN_WITH_TICK ->
                "${counts.tokenWithTick} instruments have token and live tick"
            LiveTokenCategory.TOKEN_ONLY -> "Total ${counts.tokenOnly} instruments with token but no live tick"
            LiveTokenCategory.NO_TOKEN -> "Total ${counts.noToken} no token"
            LiveTokenCategory.NO_LIVE_PRICE ->
                "Total ${counts.noLivePrice} no live price"
        }

        val list = categoryListView ?: return
        if (lastRenderedCounts == counts) {
            return
        }
        lastRenderedCounts = counts

        val rows = LiveTokenClassifier
            .entries(instruments, tickKeys, category, subscribedKeys())
            .map { it.displayRow }
            .ifEmpty {
                listOf(
                    when (category) {
                        LiveTokenCategory.TOKEN_ONLY -> "No token-only instruments; every tokenized instrument has a tick."
                        LiveTokenCategory.NO_TOKEN -> "All active instruments have a token."
                        LiveTokenCategory.TOKEN_WITH_TICK -> "No live ticks received yet."
                        LiveTokenCategory.NO_LIVE_PRICE -> "All active instruments have a live price."
                    }
                )
            }

        list.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_list_item_1,
            rows
        )
    }

    private fun showTickHealthDialog() {
        tickHealthDialog?.dismiss()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppDesign.background)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val title = AppDesign.text(context, "Per-Instrument Tick Health", 17f, AppDesign.textPrimary, true)
        root.addView(title)
        val list = ListView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            divider = android.graphics.drawable.ColorDrawable(AppDesign.divider)
            dividerHeight = 1
        }
        tickHealthList = list
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        val close = AppDesign.text(context, "Close", 13f, AppDesign.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
            setOnClickListener { tickHealthDialog?.dismiss() }
        }
        root.addView(close)
        val dialog = Dialog(context)
        dialog.setContentView(root)
        dialog.setOnDismissListener {
            if (tickHealthDialog == dialog) {
                tickHealthDialog = null
                tickHealthList = null
                lastHealthRows = null
            }
        }
        tickHealthDialog = dialog
        showDialog(dialog, 0.94f, 0.82f)
        renderTickHealthDialog()
    }

    private fun renderTickHealthDialog() {
        val list = tickHealthList ?: return
        val now = System.currentTimeMillis()
        if (now - lastHealthDialogRefreshAt < HEALTH_DIALOG_REFRESH_MS) return
        lastHealthDialogRefreshAt = now
        val feed = KotakSessionCoordinator.liveFeed()
        val healthRows = feed?.instrumentTickHealthReport().orEmpty()
        val counts = healthRows.groupingBy { it.status }.eachCount()
        val summary = "Eligible tracked: ${healthRows.size} • LIVE: ${counts[com.sb.backend.services.InstrumentTickHealthTracker.Status.LIVE] ?: 0} • " +
            "STALE: ${counts[com.sb.backend.services.InstrumentTickHealthTracker.Status.STALE] ?: 0} • " +
            "NO TICK: ${counts[com.sb.backend.services.InstrumentTickHealthTracker.Status.NO_TICK] ?: 0} • " +
            "PIPELINE REJECTED: ${counts[com.sb.backend.services.InstrumentTickHealthTracker.Status.PIPELINE_REJECTED] ?: 0}"
        val rows = listOf(summary) + healthRows.map { row ->
            val ageSeconds = row.ageMillis?.let { it / 1000L } ?: -1L
            val ageText = if (ageSeconds >= 0L) "${ageSeconds}s ago" else "no tick yet"
            val priceText = row.lastPrice?.let { String.format(Locale.US, "%.2f", it) } ?: "—"
            "${row.status} • ${row.exchange}:${row.symbol} • token ${row.token} • LTP ${priceText} • ${ageText}"
        }.ifEmpty {
            listOf(summary, "No eligible instruments currently selected for the feed.")
        }
        if (lastHealthRows == rows) return
        lastHealthRows = rows
        list.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, rows)
    }

    private fun showIntegrationDialog() {
        integrationDialog?.dismiss()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppDesign.background)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val title = AppDesign.text(context, "SB Live Integration Health", 17f, AppDesign.textPrimary, true)
        root.addView(title)
        val list = ListView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            divider = android.graphics.drawable.ColorDrawable(AppDesign.divider)
            dividerHeight = 1
        }
        integrationList = list
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        val close = AppDesign.text(context, "Close", 13f, AppDesign.accent, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
            setOnClickListener { integrationDialog?.dismiss() }
        }
        root.addView(close)
        val dialog = Dialog(context)
        dialog.setContentView(root)
        dialog.setOnDismissListener {
            if (integrationDialog == dialog) {
                integrationDialog = null
                integrationList = null
                integrationRows = null
                integrationPollJob?.cancel()
                integrationPollJob = null
            }
        }
        integrationDialog = dialog
        showDialog(dialog, 0.94f, 0.82f)
        renderIntegrationDialog()
        integrationPollJob?.cancel()
        integrationPollJob = scope.launch {
            while (isActive && integrationDialog === dialog) {
                renderIntegrationDialog()
                delay(2_000L)
            }
        }
    }

    private fun renderIntegrationDialog() {
        val list = integrationList ?: return
        scope.launch {
            val rows = withContext(Dispatchers.IO) {
                val feed = KotakSessionCoordinator.liveFeed()
                val tickMetrics = feed?.liveTickMetrics()
                val subscriptionMetrics = feed?.webSocketClient()?.subscriptionMetrics()
                val persistenceMetrics = feed?.tickPersistenceMetrics()
                val runtime = MarketRuntimeService.status.value
                val signalLastRun = try {
                    SignalsPlatform.repository(context).getLastRun()
                } catch (_: Exception) {
                    null
                }
                val signalOpenCount = try {
                    SignalsPlatform.repository(context).getOpenSignals().size
                } catch (_: Exception) {
                    null
                }
                val paperRepository = try {
                    BackendManager.paper()
                } catch (_: Exception) {
                    null
                }
                val paperOpen = try {
                    paperRepository?.getOpenOrders()?.size
                } catch (_: Exception) {
                    null
                }
                val paperPending = try {
                    paperRepository?.getPendingOrders()?.size
                } catch (_: Exception) {
                    null
                }
                val paperPositions = try {
                    paperRepository?.getPositions(true)?.size
                } catch (_: Exception) {
                    null
                }
                val account = try {
                    paperRepository?.getAccount()
                } catch (_: Exception) {
                    null
                }
                listOf(
                    "Feed connected: ${KotakSessionCoordinator.isFeedConnected()} • authenticated: ${KotakSessionCoordinator.isFeedAuthenticated()}",
                    "${KotakSessionCoordinator.feedSelectionStatus()}",
                    "Active Keys: ${subscribedKeys().size} • selected scrips: ${subscriptionMetrics?.trackedScripSubscriptions ?: 0} • indices: ${subscriptionMetrics?.trackedIndexSubscriptions ?: 0} • ticked instruments: ${tickMetrics?.instrumentsWithTicks ?: 0}",
                    "Subscription: attempts ${subscriptionMetrics?.tokenSendAttempts ?: 0} • send OK ${subscriptionMetrics?.successfulTokenSends ?: 0} • batches ${subscriptionMetrics?.batchesSent ?: 0} • send failures ${subscriptionMetrics?.sendFailures ?: 0}",
                    "ACK messages/accepted/rejected/pending: ${subscriptionMetrics?.acknowledgementMessages ?: 0}/${subscriptionMetrics?.acknowledgedTokens ?: 0}/${subscriptionMetrics?.rejectedAcknowledgedTokens ?: 0}/${subscriptionMetrics?.pendingAcknowledgementTokens ?: 0} • limit rejects ${subscriptionMetrics?.limitRejectedTokens ?: 0} • ACK-error messages ${subscriptionMetrics?.rejectedAcknowledgementMessages ?: 0} • chart evictions ${subscriptionMetrics?.priorityEvictions ?: 0}",
                    "Frames received/parse-fail/empty/invalid-LTP: ${tickMetrics?.framesReceived ?: 0}/${tickMetrics?.frameParseFailures ?: 0}/${tickMetrics?.emptyDecodedFrames ?: 0}/${tickMetrics?.invalidLtp ?: 0}",
                    "Ticks parsed/mapped/accepted/rejected/unmapped: ${tickMetrics?.parsed ?: 0}/${tickMetrics?.mapped ?: 0}/${tickMetrics?.accepted ?: 0}/${tickMetrics?.rejected ?: 0}/${tickMetrics?.unmapped ?: 0}",
                    "Tick persistence enqueued/processed/dropped/failed/queue: ${persistenceMetrics?.enqueued ?: 0}/${persistenceMetrics?.processed ?: 0}/${persistenceMetrics?.dropped ?: 0}/${persistenceMetrics?.failed ?: 0}/${persistenceMetrics?.queueSize ?: 0}",
                    "Market Runtime: ${runtime.state} • tracked ${runtime.trackedInstruments} • processed ticks ${runtime.processedTicks} • last tick age ${if (runtime.lastTickAt > 0L) ((System.currentTimeMillis() - runtime.lastTickAt).coerceAtLeast(0L) / 1000L).toString() + "s" else "none"} • error ${runtime.lastError ?: "none"}",
                    "Candle persistence: saved ${runtime.savedCandles} • failed ${runtime.failedWrites} • queue ${runtime.queueDepth} • synchronous writes ${runtime.synchronousWrites} • mode ${runtime.persistenceMode}",
                    "Signals service initialized: ${SignalsPlatform.analysisService() != null}",
                    "Signals last run: ${signalLastRun?.finishedAt?.let { java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: "not available"} • generated ${signalLastRun?.signalsGenerated ?: "—"} • errors ${signalLastRun?.errors ?: "—"}",
                    "Open Research Signals: ${signalOpenCount ?: "unavailable"}",
                    "Paper Trading: open orders ${paperOpen ?: "unavailable"} • pending ${paperPending ?: "unavailable"} • positions ${paperPositions ?: "unavailable"}",
                    "Paper account available balance: ${account?.availableBalance?.let { String.format(Locale.US, "%.2f", it) } ?: "unavailable"}",
                    "Research → Paper forwarding runs inside Signals analysis; no live broker orders are enabled by this monitor."
                )
            }
            if (integrationDialog == null || integrationList == null) return@launch
            if (integrationRows == rows) return@launch
            integrationRows = rows
            list.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, rows)
        }
    }

    private fun showDialog(dialog: Dialog, widthRatio: Float, heightRatio: Float) {
        dialog.show()
        AppDesign.styleDialog(dialog)
        val metrics = context.resources.displayMetrics
        dialog.window?.apply {
            setGravity(Gravity.CENTER)
            setLayout(
                (metrics.widthPixels * widthRatio).toInt(),
                (metrics.heightPixels * heightRatio).toInt()
            )
        }
    }

    private fun clearMainViews() {
        statusView = null
        withTickCountView = null
        tokenCountView = null
        noTokenCountView = null
        noLivePriceCountView = null
    }

    private fun dp(value: Int): Int = AppDesign.dp(context, value)
}
