package com.example.data.provider

import com.example.data.local.InstrumentEntity
import com.example.data.local.SignalJoinedRow
import com.example.domain.parser.DefaultRulesEngine
import com.example.util.TimeUtils
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale

sealed class FyersResolutionResult {
    data class Resolved(
        val fyersSymbol: String,
        val exchange: String,
        val expiryDate: LocalDate? = null,
        val expiredNow: Boolean = false,
        val source: String = "derived"
    ) : FyersResolutionResult()

    data class Unresolved(
        val reason: String,
        val isExpired: Boolean = false
    ) : FyersResolutionResult()
}

data class FyersMasterRow(
    val fyToken: String,
    val symTicker: String,
    val exchangeSegment: String,
    val instrumentType: String,
    val underlying: String,
    val expiry: String?,
    val strike: Double,
    val optionType: String?,
    val lotSize: Double,
    val tickSize: Double,
    val description: String
)

object FyersSymbolMapper {

    private val IST_ZONE: ZoneOffset = ZoneOffset.ofHoursMinutes(5, 30)
    private val MONTH_ABBR_FMT = DateTimeFormatter.ofPattern("MMM", Locale.US)
    private val MASTER_EXPIRY_FMT = DateTimeFormatter.ofPattern("ddMMMyyyy", Locale.US)

    val INDEX_SPOT_SYMBOLS: Map<String, String> = mapOf(
        "NIFTY" to "NSE:NIFTY50-INDEX",
        "NIFTY50" to "NSE:NIFTY50-INDEX",
        "NIFTY 50" to "NSE:NIFTY50-INDEX",
        "BANKNIFTY" to "NSE:NIFTYBANK-INDEX",
        "NIFTYBANK" to "NSE:NIFTYBANK-INDEX",
        "NIFTY BANK" to "NSE:NIFTYBANK-INDEX",
        "FINNIFTY" to "NSE:FINNIFTY-INDEX",
        "MIDCPNIFTY" to "NSE:MIDCPNIFTY-INDEX",
        "NIFTYNXT50" to "NSE:NIFTYNXT50-INDEX",
        "INDIAVIX" to "NSE:INDIAVIX-INDEX",
        "SENSEX" to "BSE:SENSEX-INDEX",
        "BANKEX" to "BSE:BANKEX-INDEX"
    )

    private val BSE_INDICES = setOf("SENSEX", "BANKEX")
    private val NSE_INDICES = setOf("NIFTY", "NIFTY50", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "NIFTYNXT50", "NIFTYIT", "INDIAVIX")
    val MCX_SYMBOLS = setOf(
        "CRUDEOIL", "CRUDEOILM", "NATURALGAS", "NATGASMINI", "NATURALGASM",
        "GOLD", "GOLDM", "GOLDPETAL", "GOLDGUINEA",
        "SILVER", "SILVERM", "SILVERMIC",
        "COPPER", "ZINC", "ALUMINIUM", "ALUMINI",
        "LEAD", "LEADMINI", "NICKEL",
        "CARDAMOM", "COTTON", "COTTONOIL", "ELECDMBL"
    )
    private val ALIASES = mapOf(
        "CRUDE" to "CRUDEOIL",
        "CRUDE OIL" to "CRUDEOIL",
        "CRUDE-OIL" to "CRUDEOIL",
        "CRUDEOILMINI" to "CRUDEOILM",
        "CRUDE OIL MINI" to "CRUDEOILM",
        "CRUDE MINI" to "CRUDEOILM",
        "NATGAS" to "NATURALGAS",
        "NATURAL GAS" to "NATURALGAS",
        "NATURAL-GAS" to "NATURALGAS",
        "NATURAL GAS MINI" to "NATGASMINI",
        "NATGAS MINI" to "NATGASMINI",
        "GOLD MINI" to "GOLDM",
        "SILVER MINI" to "SILVERM",
        "ALUMINUM" to "ALUMINIUM",
        "ALUMINIUM MINI" to "ALUMINI",
        "ALUMINUM MINI" to "ALUMINI",
        "NAVINFLOUR" to "NAVINFLUOR",
        "BAJAJFIN" to "BAJAJFINSV",
        "TATAMOTOR" to "TATAMOTORS",
        "TATA MOTORS" to "TATAMOTORS",
        "TATA STEEL" to "TATASTEEL",
        "TATA POWER" to "TATAPOWER",
        "SUN PHARMA" to "SUNPHARMA",
        "AXIS BANK" to "AXISBANK",
        "ICICI BANK" to "ICICIBANK",
        "HDFC BANK" to "HDFCBANK",
        "KOTAK BANK" to "KOTAKBANK",
        "INDUSIND BANK" to "INDUSINDBK",
        "TECH MAHINDRA" to "TECHM",
        "BAJAJ FINANCE" to "BAJFINANCE",
        "HINDUNILV" to "HINDUNILVR",
        "HUL" to "HINDUNILVR",
        "INDUSIND" to "INDUSINDBK",
        "MM" to "M&M",
        "M_M" to "M&M",
        "RIL" to "RELIANCE",
        "AIRTEL" to "BHARTIARTL",
        "SUN" to "SUNPHARMA",
        "ADANI" to "ADANIENT",
        "L&T" to "LT",
        "NIFTY50" to "NIFTY",
        "NIFTY 50" to "NIFTY",
        "NIFTYBANK" to "BANKNIFTY",
        "NIFTY BANK" to "BANKNIFTY"
    )
    private const val MONTH_NAMES_RE = "(?:JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)"
    private val FUT_ROOT_RE = Regex("^([A-Z0-9&]+?)(?:\\d{1,2}$MONTH_NAMES_RE(?:\\d{2}|\\d{4})?)FUT$")
    private val MONTHLY_OPT_ROOT_RE = Regex("^([A-Z0-9&]+?)(?:\\d{1,2}$MONTH_NAMES_RE(?:\\d{2}|\\d{4})?)\\d+(?:\\.\\d+)?(?:CE|PE)$")
    private val WEEKLY_OPT_ROOT_RE = Regex("^([A-Z0-9&]+?)(?:\\d{2}[1-9OND]\\d{2})\\d+(?:\\.\\d+)?(?:CE|PE)$")
    private val GENERIC_DIGIT_ROOT_RE = Regex("^([A-Z&]+?)(?:\\d|EQ$|FUT$|INDEX$)")

    fun fyersWeeklyMonthCode(month: Int): String = when (month) {
        in 1..9 -> month.toString()
        10 -> "O"
        11 -> "N"
        12 -> "D"
        else -> throw IllegalArgumentException("Invalid month: $month")
    }

    fun fyersExchangeFor(category: String, symbol: String): String {
        val clean = normalizeUnderlying(symbol)
        val cat = category.trim().lowercase(Locale.US)
        return when {
            clean in BSE_INDICES -> "BSE"
            clean in NSE_INDICES -> "NSE"
            cat == "mcx" || clean in MCX_SYMBOLS -> "MCX"
            else -> "NSE"
        }
    }

    fun normalizeUnderlying(symbol: String): String {
        val cleaned = Regex("\\s+").replace(
            symbol.trim().uppercase(Locale.US)
                .removePrefix("NSE:")
                .removePrefix("BSE:")
                .removePrefix("MCX:")
                .removeSuffix("-INDEX")
                .removeSuffix("-EQ"),
            " "
        )
        return ALIASES[cleaned] ?: cleaned
    }

    /**
     * Extracts and canonicalizes the exact underlying root from an Angel One or FYERS trading symbol
     * (e.g. `NSE:NIFTY26D1024500CE` -> `NIFTY`, `NSE:NIFTYNXT5026DEC70000CE` -> `NIFTYNXT50`,
     * `MCX:CRUDEOIL26DECFUT` -> `CRUDEOIL`, `MCX:CRUDEOILM26DECFUT` -> `CRUDEOILM`).
     */
    fun extractRootFromTradingSymbol(rawTradingSymbol: String): String {
        val noExch = rawTradingSymbol.trim().uppercase(Locale.US).substringAfter(":")
        if (noExch.isEmpty()) return ""
        val normalizedEq = ALIASES[noExch]
        if (normalizedEq != null) return normalizedEq

        val compact = Regex("[\\s_]+").replace(noExch, "")
        val compactNoHyphen = compact.replace("-", "")
        val rootRaw = when {
            compactNoHyphen.endsWith("EQ") -> compact.removeSuffix("-EQ").removeSuffix("EQ")
            compactNoHyphen.endsWith("INDEX") -> compact.removeSuffix("-INDEX").removeSuffix("INDEX")
            else -> {
                FUT_ROOT_RE.find(compactNoHyphen)?.groupValues?.get(1)
                    ?: MONTHLY_OPT_ROOT_RE.find(compactNoHyphen)?.groupValues?.get(1)
                    ?: WEEKLY_OPT_ROOT_RE.find(compactNoHyphen)?.groupValues?.get(1)
                    ?: GENERIC_DIGIT_ROOT_RE.find(compactNoHyphen)?.groupValues?.get(1)
                    ?: compact
            }
        }
        return normalizeUnderlying(rootRaw)
    }

    /**
     * Enforces strict exact-root equality and exchange/segment sanity (so `CRUDEOIL` never matches
     * `CRUDEOILM`, `NIFTY` never matches `NIFTYNXT50`/`FINNIFTY`, and `MCX` never collides with `NFO`/`BFO`).
     */
    fun rowMatchesExactRootAndExchange(
        row: InstrumentEntity,
        canonicalTargetRoot: String,
        allowedExchanges: Set<String> = emptySet()
    ): Boolean {
        val target = normalizeUnderlying(canonicalTargetRoot)
        if (target.isEmpty()) return false
        val targetComparable = target.replace("-", "")
        val rowExch = row.exchangeSegment.trim().uppercase(Locale.US)
        val tsymRaw = (row.tradingSymbol.ifBlank { row.symbol ?: "" }).trim().uppercase(Locale.US)
        val tsymExch = if (":" in tsymRaw) tsymRaw.substringBefore(":") else ""
        if (allowedExchanges.isNotEmpty()) {
            val exchUpper = allowedExchanges.map { it.uppercase(Locale.US) }.toSet()
            val exchOk = when {
                tsymExch.isNotEmpty() -> tsymExch in exchUpper || rowExch in exchUpper
                else -> rowExch in exchUpper
            }
            if (!exchOk) return false
        }

        val rawName = try {
            org.json.JSONObject(row.rawJson ?: "{}").optString("name", "").trim().uppercase(Locale.US)
        } catch (_: Exception) {
            ""
        }
        val tsymRoot = extractRootFromTradingSymbol(tsymRaw).replace("-", "")
        if (rawName.isNotEmpty()) {
            val normName = normalizeUnderlying(rawName).replace("-", "")
            if (normName != targetComparable) return false
            return tsymRoot.isEmpty() || tsymRoot == targetComparable
        }
        return tsymRoot == targetComparable
    }

    fun formatStrike(strike: Double): String {
        return if (strike == strike.toLong().toDouble()) {
            strike.toLong().toString()
        } else {
            DefaultRulesEngine.formatG(strike)
        }
    }

    fun toFyersSpotSymbol(symbol: String, category: String = ""): String {
        val raw = symbol.trim().uppercase(Locale.US)
        if (raw.startsWith("NSE:") || raw.startsWith("BSE:") || raw.startsWith("MCX:")) {
            return raw
        }
        INDEX_SPOT_SYMBOLS[raw]?.let { return it }
        val clean = normalizeUnderlying(raw)
        INDEX_SPOT_SYMBOLS[clean]?.let { return it }
        val exch = fyersExchangeFor(category, clean)
        return "$exch:$clean-EQ"
    }

    fun formatOptionSymbol(
        fyersExchange: String,
        underlying: String,
        expiryDate: LocalDate,
        strike: Double,
        optionType: String,
        isMonthly: Boolean
    ): String {
        val yy = (expiryDate.year % 100).toString().padStart(2, '0')
        val expCode = if (isMonthly) {
            "$yy${expiryDate.format(MONTH_ABBR_FMT).uppercase(Locale.US)}"
        } else {
            val mCode = fyersWeeklyMonthCode(expiryDate.monthValue)
            val dd = expiryDate.dayOfMonth.toString().padStart(2, '0')
            "$yy$mCode$dd"
        }
        val strikeStr = formatStrike(strike)
        val opt = optionType.trim().uppercase(Locale.US)
        return "${fyersExchange.uppercase(Locale.US)}:${underlying.uppercase(Locale.US)}$expCode$strikeStr$opt"
    }

    fun formatFutureSymbol(
        fyersExchange: String,
        underlying: String,
        expiryDate: LocalDate
    ): String {
        val yy = (expiryDate.year % 100).toString().padStart(2, '0')
        val mmm = expiryDate.format(MONTH_ABBR_FMT).uppercase(Locale.US)
        return "${fyersExchange.uppercase(Locale.US)}:${underlying.uppercase(Locale.US)}$yy${mmm}FUT"
    }

    /**
     * Heuristic when no Symbol Master expiry table is available:
     * Stock options and MCX contracts use monthly format; Index options use monthly format
     * for the final expiry week of the month and weekly `<YY><M><dd>` otherwise.
     */
    fun isLikelyMonthlyExpiry(underlying: String, category: String, expDate: LocalDate): Boolean {
        val clean = normalizeUnderlying(underlying)
        val cat = category.trim().lowercase(Locale.US)
        if (clean !in NSE_INDICES && clean !in BSE_INDICES) return true
        if (cat == "mcx" || clean in MCX_SYMBOLS) return true
        return expDate.plusDays(7).month != expDate.month
    }

    fun parseExpiryDate(rawExpiry: String?, refDate: LocalDate): Pair<LocalDate, Boolean>? {
        val hint = com.example.domain.verification.OptionsContractHelper.parseExpiryHint(rawExpiry, refDate)
            ?: return null
        return hint.date to hint.isMonthOnly
    }

    fun resolveFromSignal(
        item: SignalJoinedRow,
        masterCandidates: List<InstrumentEntity> = emptyList(),
        todayIst: LocalDate = LocalDate.now(IST_ZONE)
    ): FyersResolutionResult {
        val rawSym = (item.symbol ?: "").trim().uppercase(Locale.US)
        if (rawSym.isEmpty()) {
            return FyersResolutionResult.Unresolved("Signal has no symbol to resolve on FYERS.")
        }
        val category = (item.category ?: "").trim().lowercase(Locale.US).replace('_', ' ')
        if (rawSym.startsWith("NSE:") || rawSym.startsWith("BSE:") || rawSym.startsWith("MCX:")) {
            val exch = rawSym.substringBefore(":")
            return FyersResolutionResult.Resolved(rawSym, exch, source = "direct")
        }

        val strike = item.strikePrice
        val optType = (item.optionType ?: "").trim().uppercase(Locale.US)
        val isOption = strike != null && strike > 0.0 && optType in setOf("CE", "PE")
        val targetUnderlying = normalizeUnderlying(rawSym)
        val isFnoCategory = category in setOf("index options", "stock options", "mcx", "indian options", "options") ||
            isOption ||
            targetUnderlying in MCX_SYMBOLS ||
            targetUnderlying in NSE_INDICES ||
            targetUnderlying in BSE_INDICES

        val fyersExch = fyersExchangeFor(category, targetUnderlying)
        val allowedExchanges = when (fyersExch) {
            "MCX" -> setOf("MCX", "FYERS_MCX")
            "BSE" -> setOf("BSE", "BFO", "FYERS_BSE")
            else -> setOf("NSE", "NFO", "FYERS_NSE")
        }
        val refDate = TimeUtils.notificationInstant(item.notificationTime, item.receivedAt)
            .atZone(IST_ZONE).toLocalDate()
        val parsedSigHint = item.expiryDate?.takeIf { it.isNotBlank() }?.let {
            com.example.domain.verification.OptionsContractHelper.parseExpiryHint(it, refDate)
        }
        val parsedResolvedHint = item.resolvedExpiryDate?.takeIf { it.isNotBlank() }?.let {
            com.example.domain.verification.OptionsContractHelper.parseExpiryHint(it, refDate)
        }
        val resolvedPoisonedBeforeSignal = parsedResolvedHint != null &&
            !parsedResolvedHint.isMonthOnly &&
            parsedResolvedHint.date.isBefore(refDate) &&
            (parsedSigHint == null || parsedSigHint.isMonthOnly || parsedSigHint.date != parsedResolvedHint.date)
        val lockedExpDate = when {
            !resolvedPoisonedBeforeSignal && parsedResolvedHint != null && !parsedResolvedHint.isMonthOnly -> parsedResolvedHint.date
            parsedSigHint != null && !parsedSigHint.isMonthOnly -> parsedSigHint.date
            else -> null
        }

        if (!isFnoCategory) {
            val spot = toFyersSpotSymbol(rawSym, category)
            return FyersResolutionResult.Resolved(spot, spot.substringBefore(":"), source = "spot")
        }

        // Preserve an already-persisted FYERS contract symbol for this exact option/future signal
        // (essential after expiry when live Symbol Master purges expired contracts), unless it expired prior to signal date.
        val persistedContract = (item.resolvedContractSymbol ?: "").trim().uppercase(Locale.US)
        val persistedProvider = (item.resolvedProvider ?: "").trim().lowercase(Locale.US)
        val suffixAfterColon = persistedContract.substringAfter(":", "")
        if (!resolvedPoisonedBeforeSignal &&
            (persistedProvider.isEmpty() || persistedProvider == "fyers") &&
            (persistedContract.startsWith("NSE:") || persistedContract.startsWith("BSE:") || persistedContract.startsWith("MCX:")) &&
            suffixAfterColon.any { it.isLetter() }
        ) {
            val exch = persistedContract.substringBefore(":")
            return FyersResolutionResult.Resolved(
                fyersSymbol = persistedContract,
                exchange = exch,
                expiryDate = lockedExpDate,
                expiredNow = lockedExpDate?.isBefore(todayIst) == true,
                source = "persisted_contract"
            )
        }

        val exactCandidates = masterCandidates.filter { row ->
            rowMatchesExactRootAndExchange(row, targetUnderlying, allowedExchanges)
        }

        // 1. Check FYERS-native Symbol Master rows if present in local instruments
        val fyersMasterHits = exactCandidates.filter { row ->
            row.exchangeSegment.startsWith("FYERS", ignoreCase = true) ||
                row.tradingSymbol.startsWith("NSE:", ignoreCase = true) ||
                row.tradingSymbol.startsWith("BSE:", ignoreCase = true) ||
                row.tradingSymbol.startsWith("MCX:", ignoreCase = true)
        }
        if (fyersMasterHits.isNotEmpty()) {
            val picked = pickBestMasterRow(item, fyersMasterHits, refDate, isOption, strike, optType)
            if (picked != null) {
                val (row, expDate) = picked
                val ticker = row.tradingSymbol.ifBlank { row.instrumentToken }.uppercase(Locale.US)
                if (expDate != null && expDate.isBefore(refDate)) {
                    return FyersResolutionResult.Unresolved(
                        "FYERS contract $ticker expired on $expDate (prior to signal date $refDate).",
                        isExpired = true
                    )
                }
                val exch = if (":" in ticker) ticker.substringBefore(":") else fyersExch
                return FyersResolutionResult.Resolved(
                    fyersSymbol = ticker,
                    exchange = exch,
                    expiryDate = expDate,
                    expiredNow = expDate?.isBefore(todayIst) == true,
                    source = "fyers_master"
                )
            }
        }

        // 2. Check Angel One / generic master rows in local instruments to derive exact expiry & monthly/weekly flag
        val genericHits = exactCandidates.filterNot { it in fyersMasterHits }
        if (genericHits.isNotEmpty()) {
            val picked = pickBestMasterRow(item, genericHits, refDate, isOption, strike, optType)
            if (picked != null) {
                val (_, expDate) = picked
                if (expDate == null) {
                    return FyersResolutionResult.Unresolved(
                        "FYERS contract unmapped: master match for $targetUnderlying lacks a valid expiry date."
                    )
                }
                if (expDate.isBefore(refDate)) {
                    return FyersResolutionResult.Unresolved(
                        "FYERS contract for $targetUnderlying expired on $expDate (prior to signal date $refDate).",
                        isExpired = true
                    )
                }
                val sameMonthExpiries = genericHits.mapNotNull { r ->
                    parseExpiryDate(r.expiry, refDate)?.first
                }.filter { it.year == expDate.year && it.month == expDate.month }
                val isMonthly = if (!isOption) {
                    true
                } else if (sameMonthExpiries.size > 1) {
                    expDate == sameMonthExpiries.maxOrNull()
                } else {
                    isLikelyMonthlyExpiry(targetUnderlying, category, expDate)
                }
                val fyersSym = if (isOption) {
                    formatOptionSymbol(fyersExch, targetUnderlying, expDate, strike, optType, isMonthly)
                } else {
                    formatFutureSymbol(fyersExch, targetUnderlying, expDate)
                }
                return FyersResolutionResult.Resolved(
                    fyersSymbol = fyersSym,
                    exchange = fyersExch,
                    expiryDate = expDate,
                    expiredNow = expDate.isBefore(todayIst),
                    source = "master_derived"
                )
            }
        }

        // 3. Fall back to explicit/persisted expiryDate from signal
        val effectiveHintStr = item.resolvedExpiryDate?.takeIf { it.isNotBlank() } ?: item.expiryDate
        val parsedHint = parseExpiryDate(effectiveHintStr, refDate)
        if (parsedHint != null) {
            val (expDate, isMonthOnlyHint) = parsedHint
            if (expDate.isBefore(refDate)) {
                return FyersResolutionResult.Unresolved(
                    "FYERS contract expired on $expDate (prior to signal date $refDate) for $targetUnderlying.",
                    isExpired = true
                )
            }
            val isMonthly = !isOption || isMonthOnlyHint || isLikelyMonthlyExpiry(targetUnderlying, category, expDate)
            val fyersSym = if (isOption) {
                formatOptionSymbol(fyersExch, targetUnderlying, expDate, strike, optType, isMonthly)
            } else {
                formatFutureSymbol(fyersExch, targetUnderlying, expDate)
            }
            return FyersResolutionResult.Resolved(
                fyersSymbol = fyersSym,
                exchange = fyersExch,
                expiryDate = expDate,
                expiredNow = expDate.isBefore(todayIst),
                source = "signal_expiry"
            )
        }

        // 4. Unmapped contract with no expiry date and no Symbol Master match
        val desc = if (isOption) {
            "$targetUnderlying ${formatStrike(strike)} $optType"
        } else {
            targetUnderlying
        }
        return FyersResolutionResult.Unresolved(
            "FYERS contract unmapped: '$desc' has no expiry date, manual FYERS mapping, or Symbol Master match."
        )
    }

    private fun pickBestMasterRow(
        item: SignalJoinedRow,
        rows: List<InstrumentEntity>,
        refDate: LocalDate,
        isOption: Boolean,
        strike: Double?,
        optType: String
    ): Pair<InstrumentEntity, LocalDate?>? {
        val parsedResolved = item.resolvedExpiryDate?.takeIf { it.isNotBlank() }?.let {
            com.example.domain.verification.OptionsContractHelper.parseExpiryHint(it, refDate)
        }
        val parsedSigHint = item.expiryDate?.takeIf { it.isNotBlank() }?.let {
            com.example.domain.verification.OptionsContractHelper.parseExpiryHint(it, refDate)
        }
        val lockedExpDate = when {
            parsedResolved != null && !parsedResolved.isMonthOnly -> parsedResolved.date
            parsedSigHint != null && !parsedSigHint.isMonthOnly -> parsedSigHint.date
            else -> null
        }
        val targetMonth = when {
            lockedExpDate != null -> null
            parsedResolved?.isMonthOnly == true -> parsedResolved.yearMonth
            parsedSigHint?.isMonthOnly == true -> parsedSigHint.yearMonth
            else -> null
        }
        val rawHint = item.resolvedExpiryDate?.takeIf { it.isNotBlank() } ?: item.expiryDate
        val hintExpiry = Regex("[^A-Z0-9]").replace((rawHint ?: "").uppercase(Locale.US), "")
        val hasStrictExpiry = lockedExpDate != null || targetMonth != null || hintExpiry.any { it.isDigit() }
        val filtered = rows.filter { r ->
            if (isOption && strike != null) {
                val rawS = r.strike ?: 0.0
                val normS = if (rawS >= 10000.0 && strike < 1000.0) rawS / 100.0
                else if (rawS > strike * 50.0) rawS / 100.0
                else rawS
                val strikeMatch = kotlin.math.abs(normS - strike) < 0.05 || kotlin.math.abs(rawS - strike * 100.0) < 1.0
                val tsym = r.tradingSymbol.uppercase(Locale.US)
                strikeMatch && tsym.endsWith(optType)
            } else {
                val tsym = r.tradingSymbol.uppercase(Locale.US)
                val itype = (r.instrumentType ?: "").uppercase(Locale.US)
                tsym.endsWith("FUT") || itype.startsWith("FUT")
            }
        }
        if (filtered.isEmpty()) return null

        data class Scored(val hintMatch: Boolean, val active: Boolean, val expDate: LocalDate, val row: InstrumentEntity)
        val scored = filtered.mapNotNull { r ->
            val expDate = parseExpiryDate(r.expiry, refDate)?.first ?: return@mapNotNull null
            val expClean = Regex("[^A-Z0-9]").replace((r.expiry ?: "").uppercase(Locale.US), "")
            val hintMatch = when {
                lockedExpDate != null -> expDate == lockedExpDate
                targetMonth != null -> YearMonth.from(expDate) == targetMonth
                hintExpiry.isNotEmpty() -> hintExpiry in expClean || expClean in hintExpiry
                else -> false
            }
            Scored(hintMatch, !expDate.isBefore(refDate), expDate, r)
        }
        if (scored.isEmpty()) return if (hasStrictExpiry) null else (filtered.first() to null)

        if (hasStrictExpiry) {
            val strictMatches = scored.filter { it.hintMatch }
            if (strictMatches.isEmpty()) return null
            val strictActive = strictMatches.filter { it.active }
            val best = if (strictActive.isNotEmpty()) strictActive.minBy { it.expDate } else strictMatches.maxBy { it.expDate }
            return best.row to best.expDate
        }

        val active = scored.filter { it.active }
        val pick = if (active.isNotEmpty()) {
            active.minBy { it.expDate }
        } else {
            scored.maxBy { it.expDate }
        }
        return pick.row to pick.expDate
    }

    /**
     * Parses FYERS public Symbol Master CSV lines (`NSE_FO.csv`, `BSE_FO.csv`, `MCX_COM.csv`, `NSE_CM.csv`).
     */
    fun parseSymbolMasterCsv(csvText: String, segment: String): List<FyersMasterRow> {
        if (csvText.isBlank()) return emptyList()
        val cleanSeg = segment.trim().uppercase(Locale.US)
        val fyersExchSeg = when {
            cleanSeg.startsWith("BSE") -> "FYERS_BSE"
            cleanSeg.startsWith("MCX") -> "FYERS_MCX"
            else -> "FYERS_NSE"
        }
        val out = mutableListOf<FyersMasterRow>()
        for (line in csvText.lineSequence()) {
            if (line.isBlank()) continue
            val cols = splitCsvLine(line)
            if (cols.size < 14) continue
            val fyToken = cols[0].trim()
            val details = cols[1].trim()
            val lotSize = cols[3].trim().toDoubleOrNull() ?: 0.0
            val tickSize = cols[4].trim().toDoubleOrNull() ?: 0.0
            val expiryEpoch = cols[8].trim().toLongOrNull()
            val symTicker = cols[9].trim().uppercase(Locale.US)
            if (symTicker.isEmpty() || ":" !in symTicker) continue
            val underlying = cols[13].trim().uppercase(Locale.US)
            val strike = cols.getOrNull(15)?.trim()?.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 0.0
            val optType = cols.getOrNull(16)?.trim()?.uppercase(Locale.US)?.takeIf { it in setOf("CE", "PE") }
            val expStr = expiryEpoch?.takeIf { it > 0L }?.let { ep ->
                Instant.ofEpochSecond(ep).atZone(IST_ZONE).toLocalDate().format(MASTER_EXPIRY_FMT).uppercase(Locale.US)
            }
            val instType = when {
                optType != null && cleanSeg.startsWith("MCX") -> "OPTFUT"
                optType != null && normalizeUnderlying(underlying) in (NSE_INDICES + BSE_INDICES) -> "OPTIDX"
                optType != null -> "OPTSTK"
                symTicker.endsWith("FUT") && cleanSeg.startsWith("MCX") -> "FUTCOM"
                symTicker.endsWith("FUT") && normalizeUnderlying(underlying) in (NSE_INDICES + BSE_INDICES) -> "FUTIDX"
                symTicker.endsWith("FUT") -> "FUTSTK"
                symTicker.endsWith("-INDEX") -> "INDEX"
                else -> "EQ"
            }
            out += FyersMasterRow(
                fyToken = fyToken,
                symTicker = symTicker,
                exchangeSegment = fyersExchSeg,
                instrumentType = instType,
                underlying = underlying,
                expiry = expStr,
                strike = strike,
                optionType = optType,
                lotSize = lotSize,
                tickSize = tickSize,
                description = details
            )
        }
        return out
    }

    private fun splitCsvLine(line: String): List<String> {
        if ('"' !in line) return line.split(',')
        val result = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        for (ch in line) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    result += sb.toString()
                    sb.setLength(0)
                }
                else -> sb.append(ch)
            }
        }
        result += sb.toString()
        return result
    }

    fun masterRowToRawJson(row: FyersMasterRow): String = JSONObject().apply {
        put("fyToken", row.fyToken)
        put("name", row.underlying)
        put("symbol", row.symTicker)
        put("details", row.description)
        put("exch_seg", row.exchangeSegment)
    }.toString()
}
