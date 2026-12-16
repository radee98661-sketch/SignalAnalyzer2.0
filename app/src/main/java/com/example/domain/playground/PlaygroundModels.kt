package com.example.domain.playground

import com.example.domain.model.Candle
import com.example.domain.parser.DefaultRulesEngine
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.Locale
import kotlin.math.abs

/**
 * Execution granularity mode for the Strategy Playground engine.
 * - [ONE_MINUTE_CANDLE]: Primary mode running strictly on stored 1-minute OHLCV candles.
 * - [TICK_PRECISION]: Future-proof hook allowing drop-in tick / sub-minute price feeds
 *   without rewriting any core strategy evaluation logic.
 */
enum class ReplayFeedMode(val wireValue: String) {
    ONE_MINUTE_CANDLE("1m_candle"),
    TICK_PRECISION("tick_precision");

    companion object {
        fun fromWire(value: String?): ReplayFeedMode = when (value?.trim()?.lowercase(Locale.US)) {
            "tick_precision", "tick" -> TICK_PRECISION
            else -> ONE_MINUTE_CANDLE
        }
    }
}

/**
 * Normalized chronological price step consumed by [StrategyPlaygroundEngine].
 * For 1m candles, [open]/[high]/[low]/[close] are full bar OHLC values.
 * For tick precision mode, open == high == low == close == tickPrice.
 */
data class ReplayStep(
    val timestampMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double
)

/**
 * Modular price-feed adapter interface decoupling the simulation core from storage or vendor format.
 */
interface ReplayFeedAdapter {
    val mode: ReplayFeedMode
    val size: Int
    fun stepAt(index: Int): ReplayStep
    fun isEmpty(): Boolean = size == 0
}

/**
 * Lightweight 1-minute candle adapter backed by primitive arrays decoded from SQLite binary cache.
 */
class CompactCandleFeedAdapter(
    private val timestampsMs: LongArray,
    private val opens: DoubleArray,
    private val highs: DoubleArray,
    private val lows: DoubleArray,
    private val closes: DoubleArray
) : ReplayFeedAdapter {
    override val mode: ReplayFeedMode = ReplayFeedMode.ONE_MINUTE_CANDLE
    override val size: Int = timestampsMs.size

    override fun stepAt(index: Int): ReplayStep = ReplayStep(
        timestampMs = timestampsMs[index],
        open = opens[index],
        high = highs[index],
        low = lows[index],
        close = closes[index]
    )

    companion object {
        fun fromCandles(candles: List<Candle>): CompactCandleFeedAdapter {
            val n = candles.size
            val ts = LongArray(n)
            val o = DoubleArray(n)
            val h = DoubleArray(n)
            val l = DoubleArray(n)
            val c = DoubleArray(n)
            for (i in 0 until n) {
                val bar = candles[i]
                ts[i] = runCatching { Instant.parse(bar.candleTimestamp).toEpochMilli() }.getOrDefault(i * 60_000L)
                o[i] = bar.open
                h[i] = bar.high
                l[i] = bar.low
                c[i] = bar.close
            }
            return CompactCandleFeedAdapter(ts, o, h, l, c)
        }
    }
}

/**
 * Future-proof sub-minute / tick stream adapter feeding chronological (timestampMs, price) points
 * directly into [StrategyPlaygroundEngine] with zero changes to strategy rule logic.
 */
class TickStreamFeedAdapter(
    private val timestampsMs: LongArray,
    private val prices: DoubleArray
) : ReplayFeedAdapter {
    override val mode: ReplayFeedMode = ReplayFeedMode.TICK_PRECISION
    override val size: Int = minOf(timestampsMs.size, prices.size)

    override fun stepAt(index: Int): ReplayStep {
        val p = prices[index]
        return ReplayStep(
            timestampMs = timestampsMs[index],
            open = p,
            high = p,
            low = p,
            close = p
        )
    }
}

/**
 * Ultra-compact binary codec for 1-minute OHLC path arrays stored in `signal_excursion_cache`.
 * Layout (little-endian): [version:Byte=1][count:Int][baseEpochMin:Long] + count * [offsetMin:Int, o:Float, h:Float, l:Float, c:Float]
 * 20 bytes per 1m bar (400 bars = 8 KB) — decodes in microseconds with minimal GC pressure on phone RAM.
 */
object CompactBarCodec {
    private const val FORMAT_VERSION: Byte = 1
    private const val HEADER_BYTES = 1 + 4 + 8
    private const val BAR_BYTES = 4 + 4 * 4

    fun encode(candles: List<Candle>): ByteArray {
        if (candles.isEmpty()) return ByteArray(0)
        val parsed = ArrayList<Pair<Long, Candle>>(candles.size)
        for (c in candles) {
            val epochMs = runCatching { Instant.parse(c.candleTimestamp).toEpochMilli() }.getOrNull() ?: continue
            parsed += (epochMs / 60_000L) to c
        }
        if (parsed.isEmpty()) return ByteArray(0)
        val baseEpochMin = parsed.first().first
        val buf = ByteBuffer.allocate(HEADER_BYTES + parsed.size * BAR_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(FORMAT_VERSION)
        buf.putInt(parsed.size)
        buf.putLong(baseEpochMin)
        for ((epochMin, bar) in parsed) {
            buf.putInt((epochMin - baseEpochMin).toInt())
            buf.putFloat(bar.open.toFloat())
            buf.putFloat(bar.high.toFloat())
            buf.putFloat(bar.low.toFloat())
            buf.putFloat(bar.close.toFloat())
        }
        return buf.array()
    }

    fun decode(blob: ByteArray): CompactCandleFeedAdapter {
        if (blob.size < HEADER_BYTES) {
            return CompactCandleFeedAdapter(LongArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0))
        }
        val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.get()
        if (version != FORMAT_VERSION) {
            return CompactCandleFeedAdapter(LongArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0))
        }
        val count = buf.int.coerceAtLeast(0)
        val baseEpochMin = buf.long
        if (count == 0 || blob.size < HEADER_BYTES + count * BAR_BYTES) {
            return CompactCandleFeedAdapter(LongArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0))
        }
        val ts = LongArray(count)
        val o = DoubleArray(count)
        val h = DoubleArray(count)
        val l = DoubleArray(count)
        val c = DoubleArray(count)
        for (i in 0 until count) {
            val offsetMin = buf.int.toLong()
            ts[i] = (baseEpochMin + offsetMin) * 60_000L
            o[i] = buf.float.toDouble()
            h[i] = buf.float.toDouble()
            l[i] = buf.float.toDouble()
            c[i] = buf.float.toDouble()
        }
        return CompactCandleFeedAdapter(ts, o, h, l, c)
    }
}

/**
 * Multi-asset unit, pip, and default brokerage/spread/slippage profiles across
 * Indian Index/Stock Options, MCX Commodities, Forex, and Crypto.
 */
data class AssetFrictionProfile(
    val categoryKey: String,           // OPTIONS | STOCK_OPTIONS | MCX | FOREX | CRYPTO
    val flatBrokeragePerOrder: Double, // Flat fee per order leg (e.g. ₹20/order -> ₹40 round-trip)
    val feePctPerSide: Double,         // Percentage fee/tax per side (e.g. 0.06% options taxes or crypto taker fee)
    val spreadInUnit: Double,          // Spread cost in native unit (pips for Forex, points for Options/MCX, bps for Crypto)
    val slippageInUnit: Double,        // Slippage per round-trip in native unit (pips / points / bps)
    val unitLabel: String              // "pts" | "pips" | "bps"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("category_key", categoryKey)
        put("flat_brokerage_per_order", flatBrokeragePerOrder)
        put("fee_pct_per_side", feePctPerSide)
        put("spread_in_unit", spreadInUnit)
        put("slippage_in_unit", slippageInUnit)
        put("unit_label", unitLabel)
    }

    companion object {
        fun fromJson(obj: JSONObject?, fallback: AssetFrictionProfile): AssetFrictionProfile {
            if (obj == null) return fallback
            return AssetFrictionProfile(
                categoryKey = fallback.categoryKey,
                flatBrokeragePerOrder = obj.optDouble("flat_brokerage_per_order", fallback.flatBrokeragePerOrder).coerceAtLeast(0.0),
                feePctPerSide = obj.optDouble("fee_pct_per_side", fallback.feePctPerSide).coerceAtLeast(0.0),
                spreadInUnit = obj.optDouble("spread_in_unit", fallback.spreadInUnit).coerceAtLeast(0.0),
                slippageInUnit = obj.optDouble("slippage_in_unit", fallback.slippageInUnit).coerceAtLeast(0.0),
                unitLabel = fallback.unitLabel
            )
        }
    }
}

object PlaygroundAssetUnits {
    fun normalizeCategoryKey(category: String?, symbol: String? = null): String =
        DefaultRulesEngine.normalizeSlCategory(category, symbol, null)

    fun currencyFor(categoryKey: String): String = when (categoryKey) {
        "OPTIONS", "STOCK_OPTIONS", "MCX" -> "INR"
        else -> "USD"
    }

    fun pipSizeFor(categoryKey: String, symbol: String?): Double {
        if (categoryKey != "FOREX") return 1.0
        val sym = symbol.orEmpty().uppercase(Locale.US).replace("/", "").replace(" ", "")
        return when {
            sym.contains("JPY") -> 0.01
            sym.contains("XAU") || sym.contains("GOLD") || sym.contains("XAG") || sym.contains("OIL") || sym.contains("WTI") || sym.contains("BRENT") -> 0.1
            sym.contains("US30") || sym.contains("NAS") || sym.contains("SPX") || sym.contains("GER") || sym.contains("UK100") || sym.contains("US500") -> 1.0
            else -> 0.0001
        }
    }

    fun defaultFrictionProfiles(): Map<String, AssetFrictionProfile> = linkedMapOf(
        "OPTIONS" to AssetFrictionProfile("OPTIONS", flatBrokeragePerOrder = 20.0, feePctPerSide = 0.06, spreadInUnit = 0.25, slippageInUnit = 0.5, unitLabel = "pts"),
        "STOCK_OPTIONS" to AssetFrictionProfile("STOCK_OPTIONS", flatBrokeragePerOrder = 20.0, feePctPerSide = 0.06, spreadInUnit = 0.3, slippageInUnit = 0.5, unitLabel = "pts"),
        "MCX" to AssetFrictionProfile("MCX", flatBrokeragePerOrder = 20.0, feePctPerSide = 0.03, spreadInUnit = 0.5, slippageInUnit = 1.0, unitLabel = "pts"),
        "FOREX" to AssetFrictionProfile("FOREX", flatBrokeragePerOrder = 3.5, feePctPerSide = 0.0, spreadInUnit = 1.5, slippageInUnit = 0.2, unitLabel = "pips"),
        "CRYPTO" to AssetFrictionProfile("CRYPTO", flatBrokeragePerOrder = 0.0, feePctPerSide = 0.06, spreadInUnit = 2.0, slippageInUnit = 2.0, unitLabel = "bps")
    )

    /**
     * Converts a rule distance specified in [unit] ("points" | "pips" | "pct") into raw price delta.
     */
    fun toPriceDelta(value: Double, unit: String, entryPrice: Double, pipSize: Double): Double {
        if (value <= 0.0) return 0.0
        return when (unit.lowercase(Locale.US)) {
            "pct", "%" -> abs(entryPrice) * (value / 100.0)
            "pips", "pip" -> value * pipSize
            else -> value
        }
    }

    /**
     * Computes realistic round-trip execution cost (brokerage + taxes/fees + spread + slippage)
     * in the signal's native currency (INR for NSE/MCX, USD for Forex/Crypto).
     */
    fun roundTripFrictionCost(
        profile: AssetFrictionProfile,
        entryPrice: Double,
        lotSize: Double,
        pipSize: Double,
        positionWeight: Double = 1.0
    ): Double {
        val safeLots = if (lotSize > 0.0) lotSize else 1.0
        val safeWeight = positionWeight.coerceIn(0.05, 1.0)
        // Brokerage is flat per order (entry + exit = 2 orders)
        val brokerage = profile.flatBrokeragePerOrder * 2.0
        val notional = abs(entryPrice) * safeLots * safeWeight
        val pctFees = notional * (profile.feePctPerSide / 100.0) * 2.0
        val spreadSlipPrice = when (profile.unitLabel) {
            "pips" -> (profile.spreadInUnit + profile.slippageInUnit) * pipSize
            "bps" -> abs(entryPrice) * ((profile.spreadInUnit + profile.slippageInUnit) / 10_000.0)
            else -> (profile.spreadInUnit + profile.slippageInUnit)
        }
        val spreadSlipCost = spreadSlipPrice * safeLots * safeWeight
        return brokerage + pctFees + spreadSlipCost
    }
}

/**
 * Input signal snapshot paired with its 1-minute (or tick) price feed for stateless simulation.
 */
data class PlaygroundSignalInput(
    val signalId: Long,
    val category: String,
    val categoryKey: String,
    val symbol: String,
    val channel: String,
    val direction: String,       // "BUY" | "SELL"
    val signalTime: String,
    val entryPrice: Double,
    val stopLoss: Double?,
    val targets: List<Double>,
    val entryMode: String,       // "limit" | "market_now"
    val lotSize: Double,
    val pipSize: Double,
    val currency: String,
    val feed: ReplayFeedAdapter
)

/**
 * Full interactive rule configuration sent from the Playground UI and stored in Strategy Presets.
 */
data class PlaygroundRuleConfig(
    val mode: String = "normal",                    // "normal" | "reverse"
    val reverseTrigger: String = "entry",           // "entry" | "tp1" | "tp2" | "tp3" | "sl"
    val overrideSlTp: Boolean = false,
    val overrideUnit: String = "points",            // "points" | "pips" | "pct"
    val slDistance: Double = 0.0,
    val tp1Distance: Double = 0.0,
    val tp2Distance: Double = 0.0,
    val tp3Distance: Double = 0.0,
    // Pullback-to-Entry Exit Rule
    val pullbackExitEnabled: Boolean = false,
    val pullbackArmMode: String = "tp1",            // "tp1" | "points" | "pips" | "pct"
    val pullbackArmValue: Double = 10.0,
    val pullbackBufferValue: Double = 0.0,          // Entry ± buffer in same unit (or points/pips)
    // No-SL Touch Re-Entry Rule
    val reentryEnabled: Boolean = false,
    val reentryArmMode: String = "points",          // "tp1" | "points" | "pips" | "pct"
    val reentryArmValue: Double = 10.0,
    val reentryMaxCount: Int = 2,                   // K max re-entries (1..5)
    // Trailing SL & Partial Booking
    val moveSlToEntryAfterTp1: Boolean = false,
    val trailingSlEnabled: Boolean = false,
    val trailingSlUnit: String = "points",          // "points" | "pips" | "pct"
    val trailingSlValue: Double = 15.0,
    val tp1SplitPct: Double = 100.0,
    val tp2SplitPct: Double = 0.0,
    val tp3SplitPct: Double = 0.0,
    // Safeguards & Friction
    val tieBreaker: String = "pessimistic",         // "pessimistic" (SL first) | "optimistic" (TP first)
    val applyFriction: Boolean = true,
    val feedMode: String = ReplayFeedMode.ONE_MINUTE_CANDLE.wireValue,
    val frictionProfiles: Map<String, AssetFrictionProfile> = PlaygroundAssetUnits.defaultFrictionProfiles()
) {
    fun normalizedSplits(targetCount: Int): List<Double> {
        if (targetCount <= 0) return emptyList()
        if (targetCount == 1) return listOf(1.0)
        val raw = listOf(tp1SplitPct.coerceAtLeast(0.0), tp2SplitPct.coerceAtLeast(0.0), tp3SplitPct.coerceAtLeast(0.0))
            .take(targetCount)
        val sum = raw.sum()
        if (sum <= 0.0) {
            // Default: 100% on TP1
            return List(targetCount) { idx -> if (idx == 0) 1.0 else 0.0 }
        }
        return raw.map { it / sum }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("mode", mode)
        put("reverse_trigger", reverseTrigger)
        put("override_sl_tp", overrideSlTp)
        put("override_unit", overrideUnit)
        put("sl_distance", slDistance)
        put("tp1_distance", tp1Distance)
        put("tp2_distance", tp2Distance)
        put("tp3_distance", tp3Distance)
        put("pullback_exit_enabled", pullbackExitEnabled)
        put("pullback_arm_mode", pullbackArmMode)
        put("pullback_arm_value", pullbackArmValue)
        put("pullback_buffer_value", pullbackBufferValue)
        put("reentry_enabled", reentryEnabled)
        put("reentry_arm_mode", reentryArmMode)
        put("reentry_arm_value", reentryArmValue)
        put("reentry_max_count", reentryMaxCount)
        put("move_sl_to_entry_after_tp1", moveSlToEntryAfterTp1)
        put("trailing_sl_enabled", trailingSlEnabled)
        put("trailing_sl_unit", trailingSlUnit)
        put("trailing_sl_value", trailingSlValue)
        put("tp1_split_pct", tp1SplitPct)
        put("tp2_split_pct", tp2SplitPct)
        put("tp3_split_pct", tp3SplitPct)
        put("tie_breaker", tieBreaker)
        put("apply_friction", applyFriction)
        put("feed_mode", feedMode)
        val fric = JSONObject()
        for ((k, v) in frictionProfiles) fric.put(k, v.toJson())
        put("friction_profiles", fric)
    }

    companion object {
        fun fromJson(obj: JSONObject?): PlaygroundRuleConfig {
            if (obj == null) return PlaygroundRuleConfig()
            val defaults = PlaygroundAssetUnits.defaultFrictionProfiles()
            val fricObj = obj.optJSONObject("friction_profiles")
            val mergedFriction = linkedMapOf<String, AssetFrictionProfile>()
            for ((k, defProfile) in defaults) {
                mergedFriction[k] = AssetFrictionProfile.fromJson(fricObj?.optJSONObject(k), defProfile)
            }
            return PlaygroundRuleConfig(
                mode = obj.optString("mode", "normal").lowercase(Locale.US).takeIf { it in setOf("normal", "reverse") } ?: "normal",
                reverseTrigger = obj.optString("reverse_trigger", "entry").lowercase(Locale.US)
                    .takeIf { it in setOf("entry", "tp1", "tp2", "tp3", "sl") } ?: "entry",
                overrideSlTp = obj.optBoolean("override_sl_tp", false),
                overrideUnit = obj.optString("override_unit", "points").lowercase(Locale.US)
                    .takeIf { it in setOf("points", "pips", "pct") } ?: "points",
                slDistance = obj.optDouble("sl_distance", 0.0).coerceAtLeast(0.0),
                tp1Distance = obj.optDouble("tp1_distance", 0.0).coerceAtLeast(0.0),
                tp2Distance = obj.optDouble("tp2_distance", 0.0).coerceAtLeast(0.0),
                tp3Distance = obj.optDouble("tp3_distance", 0.0).coerceAtLeast(0.0),
                pullbackExitEnabled = obj.optBoolean("pullback_exit_enabled", false),
                pullbackArmMode = obj.optString("pullback_arm_mode", "tp1").lowercase(Locale.US)
                    .takeIf { it in setOf("tp1", "points", "pips", "pct") } ?: "tp1",
                pullbackArmValue = obj.optDouble("pullback_arm_value", 10.0).coerceAtLeast(0.0),
                pullbackBufferValue = obj.optDouble("pullback_buffer_value", 0.0),
                reentryEnabled = obj.optBoolean("reentry_enabled", false),
                reentryArmMode = obj.optString("reentry_arm_mode", "points").lowercase(Locale.US)
                    .takeIf { it in setOf("tp1", "points", "pips", "pct") } ?: "points",
                reentryArmValue = obj.optDouble("reentry_arm_value", 10.0).coerceAtLeast(0.0),
                reentryMaxCount = obj.optInt("reentry_max_count", 2).coerceIn(1, 5),
                moveSlToEntryAfterTp1 = obj.optBoolean("move_sl_to_entry_after_tp1", false),
                trailingSlEnabled = obj.optBoolean("trailing_sl_enabled", false),
                trailingSlUnit = obj.optString("trailing_sl_unit", "points").lowercase(Locale.US)
                    .takeIf { it in setOf("points", "pips", "pct") } ?: "points",
                trailingSlValue = obj.optDouble("trailing_sl_value", 15.0).coerceAtLeast(0.0),
                tp1SplitPct = obj.optDouble("tp1_split_pct", 100.0).coerceIn(0.0, 100.0),
                tp2SplitPct = obj.optDouble("tp2_split_pct", 0.0).coerceIn(0.0, 100.0),
                tp3SplitPct = obj.optDouble("tp3_split_pct", 0.0).coerceIn(0.0, 100.0),
                tieBreaker = obj.optString("tie_breaker", "pessimistic").lowercase(Locale.US)
                    .takeIf { it in setOf("pessimistic", "optimistic") } ?: "pessimistic",
                applyFriction = obj.optBoolean("apply_friction", true),
                feedMode = ReplayFeedMode.fromWire(obj.optString("feed_mode", "1m_candle")).wireValue,
                frictionProfiles = mergedFriction
            )
        }
    }
}

data class SignalExcursionMetrics(
    val entryHit: Boolean,
    val mfePts: Double,
    val maePts: Double,
    val mfePct: Double,
    val maePct: Double,
    val mfePips: Double,
    val maePips: Double,
    val tp1Hit: Boolean,
    val tp2Hit: Boolean,
    val tp3Hit: Boolean,
    val slHit: Boolean,
    val tp1ReversedToEntry: Boolean,
    val tp1ReversedToSl: Boolean,
    val tp2ReversedToEntry: Boolean,
    val tp2ReversedToSl: Boolean,
    val tp3ReversedToEntry: Boolean,
    val tp3ReversedToSl: Boolean,
    val postTp1GivebackPts: Double?,
    val postTp2GivebackPts: Double?,
    val postTp3GivebackPts: Double?,
    val postSlOvershootPts: Double?,
    val postSlReversedToEntry: Boolean,
    val postSlReversedToTp1: Boolean,
    val postSlReversedToTp2: Boolean
)

data class SimulatedSignalOutcome(
    val signalId: Long,
    val symbol: String,
    val category: String,
    val channel: String,
    val signalTime: String,
    val originalDirection: String,
    val tradeDirection: String,
    val triggered: Boolean,
    val entryPrice: Double,
    val outcome: String, // "win" | "loss" | "breakeven" | "open" | "not_triggered"
    val exitReason: String,
    val netPnl: Double,
    val grossPnl: Double,
    val frictionCost: Double,
    val currency: String,
    val tradesExecuted: Int,
    val breakevenExitCount: Int,
    val avoidedSl: Boolean,
    val reentryTrades: Int,
    val reentryWins: Int,
    val mfePts: Double,
    val maePts: Double
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("signal_id", signalId)
        put("symbol", symbol)
        put("category", category)
        put("channel", channel)
        put("signal_time", signalTime)
        put("original_direction", originalDirection)
        put("trade_direction", tradeDirection)
        put("triggered", triggered)
        put("entry_price", entryPrice)
        put("outcome", outcome)
        put("exit_reason", exitReason)
        put("net_pnl", netPnl)
        put("gross_pnl", grossPnl)
        put("friction_cost", frictionCost)
        put("currency", currency)
        put("trades_executed", tradesExecuted)
        put("breakeven_exit_count", breakevenExitCount)
        put("avoided_sl", avoidedSl)
        put("reentry_trades", reentryTrades)
        put("reentry_wins", reentryWins)
        put("mfe_pts", mfePts)
        put("mae_pts", maePts)
    }
}

data class StrategyKpiMetrics(
    val signalsEvaluated: Int,
    val triggeredSignals: Int,
    val totalTrades: Int,
    val wins: Int,
    val losses: Int,
    val breakevens: Int,
    val winRatePct: Double,
    val netPnl: Double,
    val grossPnl: Double,
    val totalFrictionCost: Double,
    val profitFactor: Double,
    val maxDrawdown: Double,
    val expectancy: Double,
    val avgWin: Double,
    val avgLoss: Double,
    val breakevenExits: Int,
    val avoidedSlHits: Int,
    val reentryTrades: Int,
    val reentryWins: Int,
    val reentryWinRatePct: Double,
    val primaryCurrency: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("signals_evaluated", signalsEvaluated)
        put("triggered_signals", triggeredSignals)
        put("total_trades", totalTrades)
        put("wins", wins)
        put("losses", losses)
        put("breakevens", breakevens)
        put("win_rate_pct", winRatePct)
        put("net_pnl", netPnl)
        put("gross_pnl", grossPnl)
        put("total_friction_cost", totalFrictionCost)
        put("profit_factor", profitFactor)
        put("max_drawdown", maxDrawdown)
        put("expectancy", expectancy)
        put("avg_win", avgWin)
        put("avg_loss", avgLoss)
        put("breakeven_exits", breakevenExits)
        put("avoided_sl_hits", avoidedSlHits)
        put("reentry_trades", reentryTrades)
        put("reentry_wins", reentryWins)
        put("reentry_win_rate_pct", reentryWinRatePct)
        put("primary_currency", primaryCurrency)
    }
}

data class PercentileStats(
    val sampleCount: Int,
    val p50: Double,
    val p75: Double,
    val p90: Double,
    val avg: Double,
    val max: Double
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("sample_count", sampleCount)
        put("p50", p50)
        put("p75", p75)
        put("p90", p90)
        put("avg", avg)
        put("max", max)
    }
}

data class HistogramBin(
    val label: String,
    val minVal: Double,
    val maxVal: Double,
    val count: Int
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("label", label)
        put("min", minVal)
        put("max", maxVal)
        put("count", count)
    }
}

data class EquityPoint(
    val index: Int,
    val signalId: Long,
    val label: String,
    val timestamp: String,
    val baselineCumPnl: Double,
    val simulatedCumPnl: Double
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        put("signal_id", signalId)
        put("label", label)
        put("timestamp", timestamp)
        put("baseline_cum_pnl", baselineCumPnl)
        put("simulated_cum_pnl", simulatedCumPnl)
    }
}

data class ScatterPoint(
    val signalId: Long,
    val symbol: String,
    val channel: String,
    val category: String,
    val mfePts: Double,
    val maePts: Double,
    val mfePct: Double,
    val maePct: Double,
    val mfePips: Double,
    val maePips: Double,
    val outcome: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("signal_id", signalId)
        put("symbol", symbol)
        put("channel", channel)
        put("category", category)
        put("mfe_pts", mfePts)
        put("mae_pts", maePts)
        put("mfe_pct", mfePct)
        put("mae_pct", maePct)
        put("mfe_pips", mfePips)
        put("mae_pips", maePips)
        put("outcome", outcome)
    }
}

data class ExcursionAnalyticsSummary(
    val totalWithEntry: Int,
    val avgMfePts: Double,
    val avgMaePts: Double,
    val avgMfePct: Double,
    val avgMaePct: Double,
    val avgMfePips: Double,
    val avgMaePips: Double,
    val tp1HitCount: Int,
    val tp2HitCount: Int,
    val tp3HitCount: Int,
    val slHitCount: Int,
    val tp1RevToEntryCount: Int,
    val tp1RevToEntryPct: Double,
    val tp1RevToSlCount: Int,
    val tp1RevToSlPct: Double,
    val tp2RevToEntryCount: Int,
    val tp2RevToEntryPct: Double,
    val tp2RevToSlCount: Int,
    val tp2RevToSlPct: Double,
    val tp3RevToEntryCount: Int,
    val tp3RevToEntryPct: Double,
    val tp3RevToSlCount: Int,
    val tp3RevToSlPct: Double,
    val postSlRevToEntryCount: Int,
    val postSlRevToEntryPct: Double,
    val postSlRevToTp1Count: Int,
    val postSlRevToTp1Pct: Double,
    val postSlRevToTp2Count: Int,
    val postSlRevToTp2Pct: Double,
    val postTp1Giveback: PercentileStats,
    val postTp2Giveback: PercentileStats,
    val postSlOvershoot: PercentileStats,
    val givebackHistogram: List<HistogramBin>,
    val overshootHistogram: List<HistogramBin>,
    val scatterPoints: List<ScatterPoint>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("total_with_entry", totalWithEntry)
        put("avg_mfe_pts", avgMfePts)
        put("avg_mae_pts", avgMaePts)
        put("avg_mfe_pct", avgMfePct)
        put("avg_mae_pct", avgMaePct)
        put("avg_mfe_pips", avgMfePips)
        put("avg_mae_pips", avgMaePips)
        put("tp1_hit_count", tp1HitCount)
        put("tp2_hit_count", tp2HitCount)
        put("tp3_hit_count", tp3HitCount)
        put("sl_hit_count", slHitCount)
        put("tp1_rev_to_entry_count", tp1RevToEntryCount)
        put("tp1_rev_to_entry_pct", tp1RevToEntryPct)
        put("tp1_rev_to_sl_count", tp1RevToSlCount)
        put("tp1_rev_to_sl_pct", tp1RevToSlPct)
        put("tp2_rev_to_entry_count", tp2RevToEntryCount)
        put("tp2_rev_to_entry_pct", tp2RevToEntryPct)
        put("tp2_rev_to_sl_count", tp2RevToSlCount)
        put("tp2_rev_to_sl_pct", tp2RevToSlPct)
        put("tp3_rev_to_entry_count", tp3RevToEntryCount)
        put("tp3_rev_to_entry_pct", tp3RevToEntryPct)
        put("tp3_rev_to_sl_count", tp3RevToSlCount)
        put("tp3_rev_to_sl_pct", tp3RevToSlPct)
        put("post_sl_rev_to_entry_count", postSlRevToEntryCount)
        put("post_sl_rev_to_entry_pct", postSlRevToEntryPct)
        put("post_sl_rev_to_tp1_count", postSlRevToTp1Count)
        put("post_sl_rev_to_tp1_pct", postSlRevToTp1Pct)
        put("post_sl_rev_to_tp2_count", postSlRevToTp2Count)
        put("post_sl_rev_to_tp2_pct", postSlRevToTp2Pct)
        put("post_tp1_giveback", postTp1Giveback.toJson())
        put("post_tp2_giveback", postTp2Giveback.toJson())
        put("post_sl_overshoot", postSlOvershoot.toJson())
        put("giveback_histogram", JSONArray().apply { givebackHistogram.forEach { put(it.toJson()) } })
        put("overshoot_histogram", JSONArray().apply { overshootHistogram.forEach { put(it.toJson()) } })
        put("scatter_points", JSONArray().apply { scatterPoints.forEach { put(it.toJson()) } })
    }
}

data class SlTpRecommendation(
    val mode: String,
    val trigger: String,
    val sampleSize: Int,
    val unit: String,           // "points" | "pips" | "pct"
    val idealSl: Double,
    val idealTp1: Double,
    val idealTp2: Double,
    val idealTp3: Double,
    val expectedWinRatePct: Double,
    val expectedRiskReward: Double,
    val expectedNetExpectancy: Double,
    val expectedProfitFactor: Double,
    val rationale: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("mode", mode)
        put("trigger", trigger)
        put("sample_size", sampleSize)
        put("unit", unit)
        put("ideal_sl", idealSl)
        put("ideal_tp1", idealTp1)
        put("ideal_tp2", idealTp2)
        put("ideal_tp3", idealTp3)
        put("expected_win_rate_pct", expectedWinRatePct)
        put("expected_risk_reward", expectedRiskReward)
        put("expected_net_expectancy", expectedNetExpectancy)
        put("expected_profit_factor", expectedProfitFactor)
        put("rationale", rationale)
    }
}

data class PlaygroundSimulationReport(
    val computeMs: Long,
    val feedMode: String,
    val matchedSignalsTotal: Int,
    val signalsWithCandles: Int,
    val signalsMissingCandles: Int,
    val baseline: StrategyKpiMetrics,
    val simulated: StrategyKpiMetrics,
    val excursions: ExcursionAnalyticsSummary,
    val recommendation: SlTpRecommendation,
    val equityCurve: List<EquityPoint>,
    val trades: List<SimulatedSignalOutcome>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("compute_ms", computeMs)
        put("feed_mode", feedMode)
        put("matched_signals_total", matchedSignalsTotal)
        put("signals_with_candles", signalsWithCandles)
        put("signals_missing_candles", signalsMissingCandles)
        put("baseline", baseline.toJson())
        put("simulated", simulated.toJson())
        put("excursions", excursions.toJson())
        put("recommendation", recommendation.toJson())
        put("equity_curve", JSONArray().apply { equityCurve.forEach { put(it.toJson()) } })
        put("trades", JSONArray().apply { trades.forEach { put(it.toJson()) } })
    }
}
