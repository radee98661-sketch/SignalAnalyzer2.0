package com.example.domain.parser

import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.DefaultSlSymbolRule
import java.util.Locale

object ParserConstants {

    val SUP_MAP: Map<Char, Char> = mapOf(
        '⁰' to '0', '¹' to '1', '²' to '2', '³' to '3', '⁴' to '4',
        '⁵' to '5', '⁶' to '6', '⁷' to '7', '⁸' to '8', '⁹' to '9',
        '①' to ' ', '②' to ' ', '③' to ' ', '④' to ' ', '⑤' to ' ',
        '⑥' to ' ', '⑦' to ' ', '⑧' to ' ', '⑨' to ' ', '⑩' to ' ',
        '❶' to ' ', '❷' to ' ', '❸' to ' ', '❹' to ' ', '❺' to ' ',
        '❻' to ' ', '❼' to ' ', '❽' to ' ', '❾' to ' ', '❿' to ' ',
        '➀' to ' ', '➁' to ' ', '➂' to ' ', '➃' to ' ', '➄' to ' ',
        '➅' to ' ', '➆' to ' ', '➇' to ' ', '➈' to ' ', '➉' to ' ',
        '➊' to ' ', '➋' to ' ', '➌' to ' ', '➍' to ' ', '➎' to ' ',
        '➏' to ' ', '➐' to ' ', '➑' to ' ', '➒' to ' ', '➓' to ' '
    )

    val NOISE_WORDS = Regex(
        "^(BUY|SELL|LONG|SHORT|ENTRY|ENTRYS|ABOVE|ABV|BELOW|BLW|NOW|CMP|AT|NEAR|SL|TP|TGT|TARGET|TARGETS|STOPLOSS|STPLOSS|LEVEL|AGAIN|HERO|ZERO|COIN|PAIR|TYPE|SCALP|CROSS|MARGIN|RISK|USDT|USD|PERP|OPTION|OPTIONS|CALL|CALLS|PUT|PUTS|STOCK|STOCKS|ALERT|INTRADAY|POSITIONAL|BTST|STBT|HIGHLY|BREAKOUT|TRADE|WEEK|WAIT|FOR|PINNED|KING|LOOKING|GOOD|ONLY|MOVE|FAST|JOINING|FREE|CAPITAL|REQUIRED|PROFIT|DEMO|PREMIUM|RECOVERY|FUTURE|COMMODITY|MCX|EXPIRY|EX)$",
        RegexOption.IGNORE_CASE
    )

    val FALSE_FOREX_WORDS = Regex(
        "^(TARGET|STOPLO|STPLOS|SIGNAL|OPTION|CENTER|MASTER|TRADER|EXPERT|CRYPTO|ANDREW|FREE|TRAIL|SCALP|CROSS|MARGIN|COINS|ENTRY|ENTRYS|SHORT|LONG|ALERT|PINNED|LUPIN|PNB|ABB|SENSEX|COPPER|SILVER|GOLD)$",
        RegexOption.IGNORE_CASE
    )

    val TEASER_STOPWORDS = Regex(
        "^(SQUEEZE|TERM|TIME|DAY|DAYS|WEEK|MONTH|YEAR|TODAY|TONIGHT|LATER|SOON|HERE|NOW|LIVE|HOLD|HOLDING|BOOK|BOOKED|CLOSE|CLOSED|CLOSING|UPDATE|UPDATES|SETUP|SETUPS|SIGNAL|SIGNALS|MARKET|MARKETS|DIP|PUMP|DUMP|TOP|BOTTOM|TEST|RETEST|EVERYTHING|ALL|THE|THIS|THAT|THESE|THOSE|WITH|FROM|FOR|AND|ARE|YOU|YOUR|WE|OUR|MY|HIS|HER|ITS|IT|IS|IN|ON|AT|TO|OF|UP|DOWN|OUT|OFF|BACK|OVER|UNDER|INTO|ONTO|MORE|MOST|LESS|NEXT|NEW|OLD|BIG|SMALL|FAST|SLOW|GOOD|BAD|NICE|GREAT|VERY|JUST|ONLY|STILL|READY|GOING|COMING|LOOKS|LOOKING|SEEMS|WAIT|WAITING|SAFE|HIGH|LOW|ZONE|AREA|LEVEL|LEVELS|PRICE|PRICES|CHART|CHARTS|OPEN|VIDEO|LINK|JOIN|VIP|FREE|PAID|GROUP|CHANNEL|ADMIN|TEAM|HAVE|HAS|HAD|WILL|WOULD|CAN|COULD|MAY|MIGHT|MUST|NOT|YES|NO|SOME|ANY|FULL|HALF|PART|POSITION|POSITIONS|TRADE|TRADES|TRADING|ORDER|ORDERS|STOP|LIMIT|PROFIT|PROFITS|LOSS|LOSSES|RISK|NEWS|INFO|ALERT|NOTE|IDEA|VIEW|PLAN|CALL|PUT|SPOT|FUTURES|FUTURE|AGAIN|DONE|HIT|RUN|RUNNING|LET|GET|GOT|TAKE|TAKING|KEEP|STAY|WATCH|WATCHING|CHECK|CHECKING|EARLY|LATE|QUICK|EASY|HARD|STRONG|WEAK|CLEAN|HUGE|NICE|LOVE|LIVE|KING|BOSS|BRO|GUYS|TEAM|EVERYONE|MORNING|EVENING|NIGHT|HELLO|HI|HEY|THANKS|THANK|PLEASE|OK|OKAY|SURE|RIGHT|LEFT|SIDE|WAY|MOVE|MOVING|PLAY|PLAYING|PUSH|DROP|BREAK|BREAKOUT|PULLBACK|BOUNCE|ENTRY|ENTRIES|TARGET|TARGETS|STOPLOSS|SL|TP|CMP|BE|BREAKEVEN)$",
        RegexOption.IGNORE_CASE
    )

    const val MONTHS_PATTERN =
        "(?:JAN(?:UARY)?|FEB(?:RUARY)?|MAR(?:CH)?|APR(?:IL)?|MAY|JUN(?:E)?|JUL(?:Y)?|AUG(?:UST)?|SEP(?:TEMBER)?|OCT(?:OBER)?|NOV(?:EMBER)?|DEC(?:EMBER)?)"

    val MCX_COMMODITY_ALIASES: Map<String, String> = linkedMapOf(
        "CRUDEOILMINI" to "CRUDEOILM",
        "CRUDE OIL MINI" to "CRUDEOILM",
        "CRUDE MINI" to "CRUDEOILM",
        "CRUDEOILM" to "CRUDEOILM",
        "CRUDEOIL" to "CRUDEOIL",
        "CRUDE OIL" to "CRUDEOIL",
        "CRUDE" to "CRUDEOIL",
        "NATURAL GAS MINI" to "NATGASMINI",
        "NATGAS MINI" to "NATGASMINI",
        "NATURALGASM" to "NATURALGASM",
        "NATGASMINI" to "NATGASMINI",
        "NATURAL GAS" to "NATURALGAS",
        "NATURALGAS" to "NATURALGAS",
        "NATGAS" to "NATURALGAS",
        "GOLDPETAL" to "GOLDPETAL",
        "GOLDGUINEA" to "GOLDGUINEA",
        "GOLD MINI" to "GOLDM",
        "GOLDM" to "GOLDM",
        "GOLD" to "GOLD",
        "SILVERMIC" to "SILVERMIC",
        "SILVER MINI" to "SILVERM",
        "SILVERM" to "SILVERM",
        "SILVER" to "SILVER",
        "COPPER" to "COPPER",
        "ZINC" to "ZINC",
        "ALUMINIUM MINI" to "ALUMINI",
        "ALUMINUM MINI" to "ALUMINI",
        "ALUMINI" to "ALUMINI",
        "ALUMINIUM" to "ALUMINIUM",
        "ALUMINUM" to "ALUMINIUM",
        "LEADMINI" to "LEADMINI",
        "LEAD" to "LEAD",
        "NICKEL" to "NICKEL",
        "CARDAMOM" to "CARDAMOM",
        "COTTONOIL" to "COTTONOIL",
        "COTTON" to "COTTON",
        "ELECDMBL" to "ELECDMBL"
    )

    fun mcxCommodityPattern(): String = MCX_COMMODITY_ALIASES.keys
        .sortedByDescending { it.length }
        .joinToString("|") { key ->
            key.split(' ').joinToString("\\s+") { Regex.escape(it) }
        }

    fun normalizeMcxAlias(raw: String): String? {
        val compact = Regex("\\s+").replace(raw.trim().uppercase(Locale.US), " ")
        return MCX_COMMODITY_ALIASES[compact]
    }

    val INDIAN_INDEX_ALIASES: Map<String, String> = linkedMapOf(
        "BANK NIFTY" to "BANKNIFTY",
        "NIFTY BANK" to "BANKNIFTY",
        "NIFTYBANK" to "BANKNIFTY",
        "BANKNIFTY" to "BANKNIFTY",
        "MIDCAP NIFTY" to "MIDCPNIFTY",
        "MIDCPNIFTY" to "MIDCPNIFTY",
        "FIN NIFTY" to "FINNIFTY",
        "FINNIFTY" to "FINNIFTY",
        "NIFTY 50" to "NIFTY",
        "NIFTY50" to "NIFTY",
        "NIFTY" to "NIFTY",
        "SENSEX" to "SENSEX",
        "BANKEX" to "BANKEX"
    )

    fun indianIndexPattern(): String = INDIAN_INDEX_ALIASES.keys
        .sortedByDescending { it.length }
        .joinToString("|") { key ->
            key.split(' ').joinToString("\\s+") { Regex.escape(it) }
        }

    fun normalizeIndianIndexAlias(raw: String): String? {
        val compact = Regex("\\s+").replace(raw.trim().uppercase(Locale.US), " ")
        return INDIAN_INDEX_ALIASES[compact]
    }

    val FOREX_SYMBOL_ALIASES: Map<String, String> = linkedMapOf(
        "GOLD" to "XAUUSD",
        "XAU" to "XAUUSD",
        "XAUUSD" to "XAUUSD",
        "SILVER" to "XAGUSD",
        "XAG" to "XAGUSD",
        "XAGUSD" to "XAGUSD",
        "USOIL" to "USOIL",
        "US OIL" to "USOIL",
        "WTI" to "USOIL",
        "WTIUSD" to "USOIL",
        "XTIUSD" to "USOIL",
        "UKOIL" to "UKOIL",
        "BRENT" to "UKOIL",
        "XBRUSD" to "UKOIL",
        "NAS100" to "NAS100",
        "US100" to "NAS100",
        "USTEC" to "NAS100",
        "NASDAQ100" to "NAS100",
        "NASDAQ" to "NAS100",
        "US30" to "US30",
        "DJ30" to "US30",
        "DOW30" to "US30",
        "DOWJONES" to "US30",
        "BTCUSD" to "BTCUSD"
    )

    val FOREX_PAIRS: Set<String> = linkedSetOf(
        "EURUSD", "GBPUSD", "USDJPY", "GBPJPY", "AUDUSD", "USDCAD", "USDCHF", "NZDUSD",
        "EURJPY", "EURGBP", "EURAUD", "EURCAD", "EURCHF", "GBPAUD", "GBPCAD", "GBPCHF",
        "AUDJPY", "AUDCAD", "AUDNZD", "CADJPY", "CHFJPY", "NZDJPY",
        "XAUUSD", "XAGUSD", "USOIL", "UKOIL", "US30", "DJ30", "DOW30",
        "NAS100", "US100", "USTEC", "NASDAQ100", "SPX500", "US500", "GER40", "UK100",
        "BTCUSD", "ETHUSD"
    )

    val COMEX_TO_FOREX_SYMBOL: Map<String, String> = linkedMapOf(
        "CRUDEOIL" to "USOIL",
        "CRUDEOILM" to "USOIL",
        "CRUDE" to "USOIL",
        "CRUDE OIL" to "USOIL",
        "GOLD" to "XAUUSD",
        "GOLDM" to "XAUUSD",
        "SILVER" to "XAGUSD",
        "SILVERM" to "XAGUSD",
        "NATURALGAS" to "USOIL",
        "COPPER" to "XCUUSD"
    )

    fun mapComexCommodityToForex(rawCommodity: String): String? {
        val norm = normalizeMcxAlias(rawCommodity) ?: rawCommodity.trim().uppercase(Locale.US)
        return when (norm) {
            "CRUDEOIL", "CRUDEOILM", "CRUDE", "CRUDE OIL" -> "USOIL"
            "GOLD", "GOLDM", "GOLDPETAL", "GOLDGUINEA" -> "XAUUSD"
            "SILVER", "SILVERM", "SILVERMIC" -> "XAGUSD"
            "COPPER" -> "XCUUSD"
            "NATURALGAS", "NATGAS", "NATGASMINI", "NATURALGASM" -> "XNGUSD"
            else -> null
        }
    }

    fun defaultSlSeed(): MutableMap<String, DefaultSlCategoryRule> = linkedMapOf(
        "OPTIONS" to DefaultSlCategoryRule(
            categoryDefault = 20.0, tp1 = 20.0, tp2 = 40.0, tp3 = 60.0, lots = 1.0, lotSize = 65.0,
            symbols = linkedMapOf(
                "NIFTY" to DefaultSlSymbolRule(sl = 20.0, tp1 = 20.0, tp2 = 40.0, tp3 = 60.0, lots = 1.0, lotSize = 65.0, lotSizeSource = "builtin_default"),
                "BANKNIFTY" to DefaultSlSymbolRule(sl = 40.0, tp1 = 40.0, tp2 = 80.0, tp3 = 120.0, lots = 1.0, lotSize = 30.0, lotSizeSource = "builtin_default"),
                "FINNIFTY" to DefaultSlSymbolRule(sl = 20.0, tp1 = 20.0, tp2 = 40.0, tp3 = 60.0, lots = 1.0, lotSize = 60.0, lotSizeSource = "builtin_default"),
                "MIDCPNIFTY" to DefaultSlSymbolRule(sl = 20.0, tp1 = 20.0, tp2 = 40.0, tp3 = 60.0, lots = 1.0, lotSize = 120.0, lotSizeSource = "builtin_default"),
                "SENSEX" to DefaultSlSymbolRule(sl = 40.0, tp1 = 40.0, tp2 = 80.0, tp3 = 120.0, lots = 1.0, lotSize = 20.0, lotSizeSource = "builtin_default")
            )
        ),
        "STOCK_OPTIONS" to DefaultSlCategoryRule(
            categoryDefault = null, tp1 = null, tp2 = null, tp3 = null, lots = 1.0, lotSize = null,
            symbols = linkedMapOf()
        ),
        "MCX" to DefaultSlCategoryRule(
            categoryDefault = null, tp1 = null, tp2 = null, tp3 = null, lots = 1.0, lotSize = null,
            symbols = linkedMapOf(
                "ALUMINIUM:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 5000.0, lotSizeSource = "builtin_default"),
                "ALUMINI:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1000.0, lotSizeSource = "builtin_default"),
                "COPPER:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 2500.0, lotSizeSource = "builtin_default"),
                "COPPER:OPT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 2500.0, lotSizeSource = "builtin_default"),
                "CRUDEOIL:FUT" to DefaultSlSymbolRule(sl = 50.0, tp1 = 50.0, tp2 = 100.0, tp3 = 150.0, lots = 1.0, lotSize = 100.0, lotSizeSource = "builtin_default"),
                "CRUDEOIL:OPT" to DefaultSlSymbolRule(sl = 20.0, tp1 = 20.0, tp2 = 40.0, tp3 = 60.0, lots = 1.0, lotSize = 100.0, lotSizeSource = "builtin_default"),
                "CRUDEOILM:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 10.0, lotSizeSource = "builtin_default"),
                "CRUDEOILM:OPT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 10.0, lotSizeSource = "builtin_default"),
                "GOLD:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 100.0, lotSizeSource = "builtin_default"),
                "GOLD:OPT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 100.0, lotSizeSource = "builtin_default"),
                "GOLDGUINEA:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "GOLDM:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 10.0, lotSizeSource = "builtin_default"),
                "GOLDM:OPT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 10.0, lotSizeSource = "builtin_default"),
                "GOLDPETAL:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "LEAD:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 5000.0, lotSizeSource = "builtin_default"),
                "LEADMINI:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1000.0, lotSizeSource = "builtin_default"),
                "NATGASMINI:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 250.0, lotSizeSource = "builtin_default"),
                "NATGASMINI:OPT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 250.0, lotSizeSource = "builtin_default"),
                "NATURALGAS:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1250.0, lotSizeSource = "builtin_default"),
                "NATURALGAS:OPT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1250.0, lotSizeSource = "builtin_default"),
                "NICKEL:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1500.0, lotSizeSource = "builtin_default"),
                "SILVER:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 30.0, lotSizeSource = "builtin_default"),
                "SILVER:OPT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 30.0, lotSizeSource = "builtin_default"),
                "SILVERM:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 5.0, lotSizeSource = "builtin_default"),
                "SILVERM:OPT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 5.0, lotSizeSource = "builtin_default"),
                "SILVERMIC:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "ZINC:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 5000.0, lotSizeSource = "builtin_default"),
                "ZINCMINI:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 1000.0, lotSizeSource = "builtin_default")
            )
        ),
        "FOREX" to DefaultSlCategoryRule(
            categoryDefault = null, tp1 = null, tp2 = null, tp3 = null, lots = 0.01, lotSize = null,
            symbols = linkedMapOf(
                "AUDCAD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "AUDJPY" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "AUDNZD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "AUDUSD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "BTCUSD" to DefaultSlSymbolRule(lots = null, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "CADJPY" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "CHFJPY" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "ETHUSD" to DefaultSlSymbolRule(lots = null, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "EURAUD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "EURCAD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "EURCHF" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "EURGBP" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "EURJPY" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "EURUSD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "GBPAUD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "GBPCAD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "GBPCHF" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "GBPJPY" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "GBPUSD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "GER40" to DefaultSlSymbolRule(lots = null, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "NAS100" to DefaultSlSymbolRule(lots = null, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "NZDJPY" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "NZDUSD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "SPX500" to DefaultSlSymbolRule(lots = null, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "UK100" to DefaultSlSymbolRule(lots = null, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "UKOIL" to DefaultSlSymbolRule(lots = null, lotSize = 100.0, lotSizeSource = "builtin_default"),
                "US30" to DefaultSlSymbolRule(lots = null, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "US500" to DefaultSlSymbolRule(lots = null, lotSize = 1.0, lotSizeSource = "builtin_default"),
                "USDCAD" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "USDCHF" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "USDJPY" to DefaultSlSymbolRule(lots = null, lotSize = 100000.0, lotSizeSource = "builtin_default"),
                "USOIL" to DefaultSlSymbolRule(lots = null, lotSize = 100.0, lotSizeSource = "builtin_default"),
                "XAGUSD" to DefaultSlSymbolRule(lots = null, lotSize = 5000.0, lotSizeSource = "builtin_default"),
                "XAUUSD" to DefaultSlSymbolRule(lots = null, lotSize = 100.0, lotSizeSource = "builtin_default"),
                "XCUUSD" to DefaultSlSymbolRule(lots = null, lotSize = 25000.0, lotSizeSource = "builtin_default"),
                "XNGUSD" to DefaultSlSymbolRule(lots = null, lotSize = 10000.0, lotSizeSource = "builtin_default")
            )
        ),
        "CRYPTO" to DefaultSlCategoryRule(
            categoryDefault = null, tp1 = null, tp2 = null, tp3 = null, lots = null, lotSize = null, usdAmount = 100.0,
            symbols = linkedMapOf(
                "BTCUSDT" to DefaultSlSymbolRule(usdAmount = 100.0),
                "ETHUSDT" to DefaultSlSymbolRule(usdAmount = 100.0),
                "SOLUSDT" to DefaultSlSymbolRule(usdAmount = 100.0)
            )
        )
    )
}
