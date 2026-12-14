package com.example.util

import com.example.domain.model.BreakevenModeProjection
import com.example.domain.model.LegResult
import com.example.domain.model.ParsedSignal
import com.example.domain.model.TradeEvent
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

object TimeUtils {
    private val FALLBACK_FORMATS = listOf(
        DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
    )

    fun utcNowIso(): String = Instant.now().toString()

    fun parseUtcInstant(value: String?): Instant? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        try {
            return Instant.parse(trimmed)
        } catch (_: Exception) {
        }
        try {
            return OffsetDateTime.parse(trimmed).toInstant()
        } catch (_: Exception) {
        }
        try {
            return OffsetDateTime.parse(trimmed.replace(" ", "T")).toInstant()
        } catch (_: Exception) {
        }
        for (fmt in FALLBACK_FORMATS) {
            try {
                return LocalDateTime.parse(trimmed, fmt).toInstant(ZoneOffset.UTC)
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun notificationInstant(notificationTime: String?, receivedAt: String?): Instant {
        return parseUtcInstant(notificationTime)
            ?: parseUtcInstant(receivedAt)
            ?: Instant.now()
    }

    fun truncateToMinute(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MINUTES)
}

object JsonUtils {

    fun doubleListToJson(list: List<Double>): String {
        val arr = JSONArray()
        for (v in list) arr.put(v)
        return arr.toString()
    }

    fun jsonToDoubleList(raw: String?): List<Double> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optDouble(i, Double.NaN)
                    if (!v.isNaN()) add(v)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun eventsToJsonArray(events: List<TradeEvent>): JSONArray {
        val arr = JSONArray()
        for (e in events) {
            arr.put(
                JSONObject().apply {
                    put("type", e.type)
                    put("label", e.label)
                    put("price", e.price)
                    put("candle_time", e.candleTime)
                    put("leg", e.leg)
                }
            )
        }
        return arr
    }

    fun eventsToJson(events: List<TradeEvent>): String = eventsToJsonArray(events).toString()

    fun jsonToEvents(raw: String?): List<TradeEvent> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        TradeEvent(
                            type = o.optString("type"),
                            label = o.optString("label"),
                            price = o.optDouble("price", 0.0),
                            candleTime = o.optString("candle_time"),
                            leg = o.optInt("leg", 1)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun tpLevelsToJsonArray(levels: List<com.example.domain.model.TargetLevelPnl>): JSONArray {
        val arr = JSONArray()
        for (lv in levels) {
            arr.put(
                JSONObject().apply {
                    put("index", lv.index)
                    put("level", lv.index)
                    put("label", "TP${lv.index}")
                    put("target_price", lv.targetPrice)
                    put("price", lv.targetPrice)
                    put("points_pnl", lv.pointsPnl)
                    put("money_pnl", lv.moneyPnl)
                    put("hit", lv.hit)
                    put("hit_at", lv.hitAt ?: JSONObject.NULL)
                }
            )
        }
        return arr
    }

    fun tpLevelsToJson(levels: List<com.example.domain.model.TargetLevelPnl>): String =
        tpLevelsToJsonArray(levels).toString()

    fun jsonToTpLevels(raw: String?): List<com.example.domain.model.TargetLevelPnl> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        com.example.domain.model.TargetLevelPnl(
                            index = o.optInt("index", i + 1),
                            targetPrice = o.optDouble("target_price", 0.0),
                            pointsPnl = o.optDouble("points_pnl", 0.0),
                            moneyPnl = o.optDouble("money_pnl", 0.0),
                            hit = o.optBoolean("hit", false),
                            hitAt = if (o.isNull("hit_at")) null else o.optString("hit_at", null)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun legToJsonObject(lg: LegResult): JSONObject = JSONObject().apply {
        put("leg", lg.leg)
        put("leg_type", lg.legType)
        put("entry_price", lg.entryPrice)
        put("entered", lg.entered)
        put("entry_hit_at", lg.entryHitAt ?: JSONObject.NULL)
        put("outcome", lg.outcome)
        put("exit_price", lg.exitPrice ?: JSONObject.NULL)
        put("exit_time", lg.exitTime ?: JSONObject.NULL)
        put("points_pnl", lg.pointsPnl)
        put("targets_hit", JSONArray(lg.targetsHit))
        put("money_pnl", lg.moneyPnl)
        put("currency", lg.currency)
        if (lg.positionLabel != null) put("position_label", lg.positionLabel)
        put("closed_by_sl_after_tp", lg.closedBySlAfterTp)
        put("sl_hit_after_tp_at", lg.slHitAfterTpAt ?: JSONObject.NULL)
        put("tp1_pnl", lg.tp1Pnl ?: JSONObject.NULL)
        put("tp2_pnl", lg.tp2Pnl ?: JSONObject.NULL)
        put("tp3_pnl", lg.tp3Pnl ?: JSONObject.NULL)
        put("highest_tp_pnl", lg.highestTpPnl)
        put("sl_pnl", lg.slPnl)
        put("analysis_only", lg.analysisOnly)
        put("breakeven_cycles", lg.breakevenCycles)
        put("breakeven_confidence_score", lg.breakevenConfidenceScore ?: JSONObject.NULL)
        put("breakeven_confidence_tier", lg.breakevenConfidenceTier ?: JSONObject.NULL)
        put("breakeven_dwell_bars", lg.breakevenDwellBars)
        put("breakeven_peak_buffer_pts", lg.breakevenPeakBufferPts)
        put("breakeven_pullback_bars", lg.breakevenPullbackBars)
        put("breakeven_armed_at", lg.breakevenArmedAt ?: JSONObject.NULL)
        put("breakeven_exit_at", lg.breakevenExitAt ?: JSONObject.NULL)
        put("reentry_at", lg.reentryAt ?: JSONObject.NULL)
        if (lg.beSim != null) put("be_sim", projectionToJson(lg.beSim))
        if (lg.beStrictSim != null) put("be_strict_sim", projectionToJson(lg.beStrictSim))
    }

    fun legsToJsonArray(legs: List<LegResult>, averageLeg: LegResult? = null): JSONArray {
        val arr = JSONArray()
        var hasAvg = false
        for (lg in legs) {
            if (lg.legType == "avg" || lg.leg == 0) hasAvg = true
            arr.put(legToJsonObject(lg))
        }
        if (averageLeg != null && !hasAvg) {
            arr.put(legToJsonObject(averageLeg.copy(leg = 0, legType = "avg")))
        }
        return arr
    }

    fun legsToJson(legs: List<LegResult>, averageLeg: LegResult? = null): String =
        legsToJsonArray(legs, averageLeg).toString()

    private fun projectionToJson(p: BreakevenModeProjection): JSONObject = JSONObject().apply {
        put("outcome", p.outcome)
        put("entered", p.entered)
        put("exit_price", p.exitPrice ?: JSONObject.NULL)
        put("exit_time", p.exitTime ?: JSONObject.NULL)
        put("points_pnl", p.pointsPnl)
        put("money_pnl", p.moneyPnl)
        put("tp1_pnl", p.tp1Pnl ?: JSONObject.NULL)
        put("tp2_pnl", p.tp2Pnl ?: JSONObject.NULL)
        put("tp3_pnl", p.tp3Pnl ?: JSONObject.NULL)
        put("highest_tp_pnl", p.highestTpPnl)
        put("sl_pnl", p.slPnl)
        put("targets_hit", JSONArray(p.targetsHit))
        put("closed_by_sl_after_tp", p.closedBySlAfterTp)
        put("breakeven_cycles", p.breakevenCycles)
        put("confidence_score", p.confidenceScore ?: JSONObject.NULL)
        put("confidence_tier", p.confidenceTier ?: JSONObject.NULL)
        put("dwell_bars", p.dwellBars)
        put("peak_buffer_pts", p.peakBufferPts)
        put("pullback_bars", p.pullbackBars)
        put("reentry_at", p.reentryAt ?: JSONObject.NULL)
        put("rejected_by_strict", p.rejectedByStrict)
        put("analysis_only", p.analysisOnly)
    }

    private fun jsonObjToProjection(o: JSONObject?): BreakevenModeProjection? {
        if (o == null) return null
        val th = o.optJSONArray("targets_hit")
        val hits = buildList {
            if (th != null) {
                for (j in 0 until th.length()) add(th.optInt(j))
            }
        }
        return BreakevenModeProjection(
            outcome = o.optString("outcome", "pending"),
            entered = o.optBoolean("entered", false),
            exitPrice = if (!o.has("exit_price") || o.isNull("exit_price")) null else o.optDouble("exit_price"),
            exitTime = if (!o.has("exit_time") || o.isNull("exit_time")) null else o.optString("exit_time", null),
            pointsPnl = o.optDouble("points_pnl", 0.0),
            moneyPnl = o.optDouble("money_pnl", 0.0),
            tp1Pnl = if (!o.has("tp1_pnl") || o.isNull("tp1_pnl")) null else o.optDouble("tp1_pnl"),
            tp2Pnl = if (!o.has("tp2_pnl") || o.isNull("tp2_pnl")) null else o.optDouble("tp2_pnl"),
            tp3Pnl = if (!o.has("tp3_pnl") || o.isNull("tp3_pnl")) null else o.optDouble("tp3_pnl"),
            highestTpPnl = o.optDouble("highest_tp_pnl", 0.0),
            slPnl = o.optDouble("sl_pnl", 0.0),
            targetsHit = hits,
            closedBySlAfterTp = o.optBoolean("closed_by_sl_after_tp", false),
            breakevenCycles = o.optInt("breakeven_cycles", 0),
            confidenceScore = if (!o.has("confidence_score") || o.isNull("confidence_score")) null else o.optInt("confidence_score"),
            confidenceTier = if (!o.has("confidence_tier") || o.isNull("confidence_tier")) null else o.optString("confidence_tier").takeIf { it.isNotBlank() },
            dwellBars = o.optInt("dwell_bars", 0),
            peakBufferPts = o.optDouble("peak_buffer_pts", 0.0),
            pullbackBars = o.optInt("pullback_bars", 0),
            reentryAt = if (!o.has("reentry_at") || o.isNull("reentry_at")) null else o.optString("reentry_at", null),
            rejectedByStrict = o.optBoolean("rejected_by_strict", false),
            analysisOnly = o.optBoolean("analysis_only", false)
        )
    }

    private fun jsonObjToLegResult(o: org.json.JSONObject, fallbackIdx: Int): LegResult {
        val th = o.optJSONArray("targets_hit")
        val targetsHit = buildList {
            if (th != null) {
                for (j in 0 until th.length()) add(th.optInt(j))
            }
        }
        val legNum = o.optInt("leg", fallbackIdx)
        val legType = o.optString("leg_type", if (legNum == 0) "avg" else "entry")
        return LegResult(
            leg = legNum,
            entryPrice = o.optDouble("entry_price", 0.0),
            entered = o.optBoolean("entered", false),
            entryHitAt = if (o.isNull("entry_hit_at")) null else o.optString("entry_hit_at", null),
            outcome = o.optString("outcome", "pending"),
            exitPrice = if (o.isNull("exit_price")) null else o.optDouble("exit_price"),
            exitTime = if (o.isNull("exit_time")) null else o.optString("exit_time", null),
            pointsPnl = o.optDouble("points_pnl", 0.0),
            targetsHit = targetsHit,
            moneyPnl = o.optDouble("money_pnl", 0.0),
            currency = o.optString("currency", "INR"),
            positionLabel = if (o.has("position_label") && !o.isNull("position_label")) o.optString("position_label") else null,
            closedBySlAfterTp = o.optBoolean("closed_by_sl_after_tp", false),
            slHitAfterTpAt = if (!o.has("sl_hit_after_tp_at") || o.isNull("sl_hit_after_tp_at")) null else o.optString("sl_hit_after_tp_at", null),
            tp1Pnl = if (!o.has("tp1_pnl") || o.isNull("tp1_pnl")) null else o.optDouble("tp1_pnl"),
            tp2Pnl = if (!o.has("tp2_pnl") || o.isNull("tp2_pnl")) null else o.optDouble("tp2_pnl"),
            tp3Pnl = if (!o.has("tp3_pnl") || o.isNull("tp3_pnl")) null else o.optDouble("tp3_pnl"),
            highestTpPnl = o.optDouble("highest_tp_pnl", o.optDouble("money_pnl", 0.0)),
            slPnl = o.optDouble("sl_pnl", 0.0),
            legType = legType,
            analysisOnly = o.optBoolean("analysis_only", false),
            breakevenCycles = o.optInt("breakeven_cycles", 0),
            breakevenConfidenceScore = if (!o.has("breakeven_confidence_score") || o.isNull("breakeven_confidence_score")) null else o.optInt("breakeven_confidence_score"),
            breakevenConfidenceTier = if (!o.has("breakeven_confidence_tier") || o.isNull("breakeven_confidence_tier")) null else o.optString("breakeven_confidence_tier").takeIf { it.isNotBlank() },
            breakevenDwellBars = o.optInt("breakeven_dwell_bars", 0),
            breakevenPeakBufferPts = o.optDouble("breakeven_peak_buffer_pts", 0.0),
            breakevenPullbackBars = o.optInt("breakeven_pullback_bars", 0),
            breakevenArmedAt = if (!o.has("breakeven_armed_at") || o.isNull("breakeven_armed_at")) null else o.optString("breakeven_armed_at", null),
            breakevenExitAt = if (!o.has("breakeven_exit_at") || o.isNull("breakeven_exit_at")) null else o.optString("breakeven_exit_at", null),
            reentryAt = if (!o.has("reentry_at") || o.isNull("reentry_at")) null else o.optString("reentry_at", null),
            beSim = jsonObjToProjection(o.optJSONObject("be_sim")),
            beStrictSim = jsonObjToProjection(o.optJSONObject("be_strict_sim"))
        )
    }

    fun parseLegsAndAverage(raw: String?): Pair<List<LegResult>, LegResult?> {
        if (raw.isNullOrBlank()) return emptyList<LegResult>() to null
        return try {
            val arr = JSONArray(raw)
            val legs = ArrayList<LegResult>(arr.length())
            var avg: LegResult? = null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val parsed = jsonObjToLegResult(o, i + 1)
                if (parsed.legType == "avg" || parsed.leg == 0) {
                    if (avg == null) avg = parsed
                } else {
                    legs.add(parsed)
                }
            }
            legs to avg
        } catch (_: Exception) {
            emptyList<LegResult>() to null
        }
    }

    fun jsonToLegs(raw: String?): List<LegResult> = parseLegsAndAverage(raw).first

    fun jsonToAverageLeg(raw: String?): LegResult? = parseLegsAndAverage(raw).second

    fun parsedSignalToJsonObject(p: ParsedSignal): JSONObject = JSONObject().apply {
        put("category", p.category)
        put("symbol", p.symbol ?: JSONObject.NULL)
        put("direction", p.direction ?: JSONObject.NULL)
        put("entry_price", p.entryPrice ?: JSONObject.NULL)
        put("additional_entries", JSONArray(p.additionalEntries))
        put("stop_loss", p.stopLoss ?: JSONObject.NULL)
        put("targets", JSONArray(p.targets))
        put("option_type", p.optionType ?: JSONObject.NULL)
        put("strike_price", p.strikePrice ?: JSONObject.NULL)
        put("expiry_date", p.expiryDate ?: JSONObject.NULL)
        put("entry_mode", p.entryMode)
        put("status", p.status)
        put("confidence", p.confidence)
        put("review", p.review)
        put("explanation", p.explanation)
        if (p.defaultSlApplied) put("default_sl_applied", true)
        if (p.defaultSlNote != null) put("default_sl_note", p.defaultSlNote)
        if (p.defaultTpApplied) put("default_tp_applied", true)
    }

    fun payloadShape(value: Any?, depth: Int = 0): Any? {
        if (value == null || value === JSONObject.NULL) return "null"
        if (depth >= 2) return value::class.simpleName ?: "Object"
        return when (value) {
            is JSONObject -> {
                val obj = JSONObject()
                val keys = value.keys()
                var count = 0
                while (keys.hasNext() && count < 20) {
                    val k = keys.next()
                    obj.put(k, payloadShape(value.opt(k), depth + 1))
                    count++
                }
                obj
            }
            is JSONArray -> JSONObject().apply {
                put("array_length", value.length())
                put("first_item", if (value.length() > 0) payloadShape(value.opt(0), depth + 1) else JSONObject.NULL)
            }
            is String -> "str"
            is Int, is Long -> "int"
            is Double, is Float -> "float"
            is Boolean -> "bool"
            else -> value::class.simpleName ?: "Object"
        }
    }
}
