package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.parser.ParserConstants
import com.example.util.TimeUtils

@Database(
    entities = [
        SchemaVersionEntity::class,
        CategoryEntity::class,
        ChannelEntity::class,
        ChannelGroupEntity::class,
        ChannelGroupMemberEntity::class,
        RawNotificationEntity::class,
        SignalEntity::class,
        IntegrationEntity::class,
        ApplicationSettingEntity::class,
        SynchronizationLogEntity::class,
        MarketCandleEntity::class,
        InstrumentEntity::class,
        InstrumentMappingEntity::class,
        ApiRequestLogEntity::class,
        SignalAnalysisEntity::class,
        TradeResultEntity::class,
        VerificationScheduleEntity::class,
        VerificationRunEntity::class,
        ParsingRunEntity::class,
        SystemLogEntity::class,
        InstrumentLotSizeEntity::class,
        SignalFormatTemplateEntity::class,
        SignalExcursionCacheEntity::class,
        StrategyPresetEntity::class
    ],
    version = 14,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun coreDao(): CoreDao
    abstract fun marketDao(): MarketDao
    abstract fun verificationDao(): VerificationDao
    abstract fun channelGroupDao(): ChannelGroupDao
    abstract fun formatTemplateDao(): SignalFormatTemplateDao
    abstract fun playgroundDao(): PlaygroundDao

    suspend fun initializeDefaults() {
        val dao = coreDao()
        val now = TimeUtils.utcNowIso()
        val currentVersion = dao.getSchemaVersion()
        if (currentVersion == null) {
            dao.insertSchemaVersion(SchemaVersionEntity(4))
        } else {
            if (currentVersion < 3) {
                if (dao.getSetting("verification_initial_wait_minutes") == "60") {
                    dao.upsertSetting(ApplicationSettingEntity("verification_initial_wait_minutes", "15", now))
                }
                if (dao.getSetting("verification_repeat_minutes") == "30") {
                    dao.upsertSetting(ApplicationSettingEntity("verification_repeat_minutes", "15", now))
                }
            }
            if (currentVersion < 4) {
                dao.upsertSetting(ApplicationSettingEntity("dedicated_processing_enabled", "true", now))
                dao.upsertSetting(ApplicationSettingEntity("lan_dashboard_enabled", "true", now))
                dao.insertSchemaVersion(SchemaVersionEntity(4))
            }
        }

        dao.deleteCategoryByName("Indian Options")
        dao.migrateRawNotificationCategory("Indian Options", "Index Options")
        dao.migrateChannelCategory("Indian Options", "Index Options")
        for (cat in SourceNotificationRow.DEFAULT_CATEGORIES) {
            dao.insertCategory(CategoryEntity(name = cat, enabled = 1))
        }

        val defaults = mapOf(
            "timezone" to "Asia/Kolkata",
            "sync_interval_seconds" to "30",
            "default_timeframe" to "5m",
            "entry_tolerance" to "0",
            "duplicate_window_minutes" to "10",
            "teaser_link_window_minutes" to "15",
            "verification_initial_wait_minutes" to "15",
            "verification_repeat_minutes" to "15",
            "verification_fast_phase_minutes" to "60",
            "verification_extended_interval_minutes" to "60",
            "verification_timeframe" to "1m",
            "verification_entry_expiry_hours" to "6",
            "verification_expiry_days" to "2",
            "verification_expiry_hours" to "48",
            "automatic_verification_enabled" to "true",
            "verification_retry_minutes" to "15",
            "market_provider" to "provider_routing",
            "demo_mode" to "false",
            "google_sheets_auto_sync" to "true",
            "dedicated_processing_enabled" to "true",
            "lan_dashboard_enabled" to "true",
            "lan_port" to "8765",
            "lan_dashboard_port" to "8765",
            "forex_rr_1to1_enabled" to "true",
            "forex_default_sl_points" to "10",
            "forex_default_sl_pips" to "100",
            "breakeven_enabled" to "false",
            "breakeven_trigger_mode" to "tp1_ratio",
            "breakeven_threshold_value" to "50",
            "breakeven_strict_manual" to "false",
            "breakeven_min_confidence" to "60",
            "ai_format_provider" to "auto",
            "default_sl_rules" to DefaultRulesEngine.rulesToJson(ParserConstants.defaultSlSeed())
        )
        for ((k, v) in defaults) {
            dao.insertSettingIfMissing(ApplicationSettingEntity(k, v, now))
        }
        dao.upsertSetting(ApplicationSettingEntity("verification_scheduler_started_at", now, now))
        dao.insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "system", message = "Application database initialized"))
    }

    companion object {
        const val DB_NAME = "signals.sqlite3"

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE trade_results ADD COLUMN max_tp_hit INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN all_targets_hit INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN closed_by_sl_after_tp INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN tp1_pnl_amount REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN tp2_pnl_amount REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN tp3_pnl_amount REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN highest_tp_pnl_amount REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN sl_pnl_amount REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN tp_levels_json TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE api_request_log ADD COLUMN http_code INTEGER")
                db.execSQL("ALTER TABLE api_request_log ADD COLUMN error_category TEXT NOT NULL DEFAULT 'ok'")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Normalize legacy Twelve Data symbols containing '/' (e.g. EUR/USD -> EURUSD)
                db.execSQL(
                    """
                    DELETE FROM market_candles
                    WHERE provider = 'twelve_data' AND INSTR(symbol, '/') > 0
                      AND EXISTS (
                        SELECT 1 FROM market_candles m2
                        WHERE m2.provider = market_candles.provider
                          AND m2.symbol = REPLACE(market_candles.symbol, '/', '')
                          AND m2.timeframe = market_candles.timeframe
                          AND m2.candle_time = market_candles.candle_time
                      )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    UPDATE OR IGNORE market_candles
                    SET symbol = REPLACE(symbol, '/', '')
                    WHERE provider = 'twelve_data' AND INSTR(symbol, '/') > 0
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    DELETE FROM market_candles
                    WHERE provider = 'twelve_data' AND INSTR(symbol, '/') > 0
                    """.trimIndent()
                )
                // 2. Deduplicate (provider, symbol, timeframe, candle_time), preferring USD-M over SPOT_MIRROR and newer rows
                db.execSQL(
                    """
                    DELETE FROM market_candles
                    WHERE EXISTS (
                      SELECT 1 FROM market_candles m2
                      WHERE m2.provider = market_candles.provider
                        AND m2.symbol = market_candles.symbol
                        AND m2.timeframe = market_candles.timeframe
                        AND m2.candle_time = market_candles.candle_time
                        AND (
                          (CASE WHEN m2.exchange = 'USD-M' THEN 1 ELSE 0 END) > (CASE WHEN market_candles.exchange = 'USD-M' THEN 1 ELSE 0 END)
                          OR (
                            (CASE WHEN m2.exchange = 'USD-M' THEN 1 ELSE 0 END) = (CASE WHEN market_candles.exchange = 'USD-M' THEN 1 ELSE 0 END)
                            AND m2.id > market_candles.id
                          )
                        )
                    )
                    """.trimIndent()
                )
                // 3. Enforce unique index matching database.py UNIQUE(provider, symbol, timeframe, candle_time)
                db.execSQL("DROP INDEX IF EXISTS idx_candles_lookup")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS idx_candles_lookup ON market_candles(provider, symbol, timeframe, candle_time)"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE signals ADD COLUMN reference_raw_notification_id INTEGER")
                db.execSQL("ALTER TABLE signals ADD COLUMN reference_signal_time TEXT")
                db.execSQL("ALTER TABLE signals ADD COLUMN reference_entry_price REAL")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `channel_groups` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `description` TEXT,
                        `created_at` TEXT NOT NULL,
                        `updated_at` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `idx_channel_groups_name` ON `channel_groups` (`name`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `channel_group_members` (
                        `group_id` INTEGER NOT NULL,
                        `channel_name` TEXT NOT NULL,
                        `added_at` TEXT NOT NULL,
                        PRIMARY KEY(`group_id`, `channel_name`),
                        FOREIGN KEY(`group_id`) REFERENCES `channel_groups`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_group_member_channel` ON `channel_group_members` (`channel_name`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_group_member_group` ON `channel_group_members` (`group_id`)"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE trade_results ADD COLUMN closest_entry_price REAL")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN closest_entry_time TEXT")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN closest_entry_gap REAL")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN missed_tp_level INTEGER")
                db.execSQL("ALTER TABLE trade_results ADD COLUMN missed_outcome_time TEXT")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE signals ADD COLUMN price_scale_factor REAL")
                db.execSQL("ALTER TABLE signals ADD COLUMN raw_levels_json TEXT")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE signals ADD COLUMN resolved_underlying TEXT")
                db.execSQL("ALTER TABLE signals ADD COLUMN resolved_expiry_date TEXT")
                db.execSQL("ALTER TABLE signals ADD COLUMN resolved_contract_symbol TEXT")
                db.execSQL("ALTER TABLE signals ADD COLUMN resolved_provider TEXT")
                db.execSQL("ALTER TABLE signals ADD COLUMN resolved_lot_size REAL")
                db.execSQL("ALTER TABLE signals ADD COLUMN resolved_lot_source TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `instrument_lot_sizes` (
                        `underlying` TEXT NOT NULL PRIMARY KEY,
                        `exchange_segment` TEXT NOT NULL,
                        `lot_size` REAL NOT NULL,
                        `source` TEXT NOT NULL,
                        `updated_at` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE signals ADD COLUMN signal_category TEXT")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `signal_format_templates` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `scope` TEXT NOT NULL DEFAULT 'channel',
                        `channel_name` TEXT,
                        `category` TEXT,
                        `priority` INTEGER NOT NULL DEFAULT 100,
                        `enabled` INTEGER NOT NULL DEFAULT 1,
                        `source` TEXT NOT NULL DEFAULT 'local_learned',
                        `sample_message` TEXT NOT NULL DEFAULT '',
                        `template_json` TEXT NOT NULL DEFAULT '{}',
                        `explanation` TEXT,
                        `match_count` INTEGER NOT NULL DEFAULT 0,
                        `last_matched_at` TEXT,
                        `created_at` TEXT NOT NULL,
                        `updated_at` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_format_templates_scope` ON `signal_format_templates` (`scope`, `enabled`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_format_templates_channel` ON `signal_format_templates` (`channel_name`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_format_templates_category` ON `signal_format_templates` (`category`)"
                )
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_raw_received` ON `raw_notifications` (`received_at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_raw_cat_chan` ON `raw_notifications` (`category`, `channel`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_signals_parsing` ON `signals` (`parsing_status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_signals_cat` ON `signals` (`signal_category`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_signals_symbol` ON `signals` (`symbol`)")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `signal_excursion_cache` (
                        `signal_id` INTEGER NOT NULL PRIMARY KEY,
                        `category` TEXT NOT NULL,
                        `symbol` TEXT NOT NULL,
                        `channel` TEXT NOT NULL,
                        `direction` TEXT NOT NULL,
                        `signal_time` TEXT NOT NULL,
                        `entry_price` REAL NOT NULL,
                        `stop_loss` REAL,
                        `targets_json` TEXT NOT NULL DEFAULT '[]',
                        `entry_mode` TEXT NOT NULL DEFAULT 'limit',
                        `resolved_provider` TEXT NOT NULL DEFAULT '',
                        `resolved_symbol` TEXT NOT NULL DEFAULT '',
                        `lot_size` REAL NOT NULL DEFAULT 1.0,
                        `pip_size` REAL NOT NULL DEFAULT 1.0,
                        `currency` TEXT NOT NULL DEFAULT 'INR',
                        `candle_count` INTEGER NOT NULL DEFAULT 0,
                        `first_candle_time` TEXT,
                        `last_candle_time` TEXT,
                        `signal_updated_at` TEXT NOT NULL DEFAULT '',
                        `entry_hit` INTEGER NOT NULL DEFAULT 0,
                        `mfe_pts` REAL NOT NULL DEFAULT 0.0,
                        `mae_pts` REAL NOT NULL DEFAULT 0.0,
                        `mfe_pct` REAL NOT NULL DEFAULT 0.0,
                        `mae_pct` REAL NOT NULL DEFAULT 0.0,
                        `mfe_pips` REAL NOT NULL DEFAULT 0.0,
                        `mae_pips` REAL NOT NULL DEFAULT 0.0,
                        `tp1_hit` INTEGER NOT NULL DEFAULT 0,
                        `tp2_hit` INTEGER NOT NULL DEFAULT 0,
                        `tp3_hit` INTEGER NOT NULL DEFAULT 0,
                        `sl_hit` INTEGER NOT NULL DEFAULT 0,
                        `tp1_reversed_to_entry` INTEGER NOT NULL DEFAULT 0,
                        `tp1_reversed_to_sl` INTEGER NOT NULL DEFAULT 0,
                        `tp2_reversed_to_entry` INTEGER NOT NULL DEFAULT 0,
                        `tp2_reversed_to_sl` INTEGER NOT NULL DEFAULT 0,
                        `tp3_reversed_to_entry` INTEGER NOT NULL DEFAULT 0,
                        `tp3_reversed_to_sl` INTEGER NOT NULL DEFAULT 0,
                        `post_tp1_giveback_pts` REAL,
                        `post_tp2_giveback_pts` REAL,
                        `post_tp3_giveback_pts` REAL,
                        `post_sl_overshoot_pts` REAL,
                        `post_sl_reversed_to_entry` INTEGER NOT NULL DEFAULT 0,
                        `post_sl_reversed_to_tp1` INTEGER NOT NULL DEFAULT 0,
                        `post_sl_reversed_to_tp2` INTEGER NOT NULL DEFAULT 0,
                        `compact_bars_blob` BLOB NOT NULL,
                        `computed_at` TEXT NOT NULL DEFAULT '',
                        FOREIGN KEY(`signal_id`) REFERENCES `signals`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_excursion_cat` ON `signal_excursion_cache` (`category`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_excursion_sym` ON `signal_excursion_cache` (`symbol`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_excursion_chan` ON `signal_excursion_cache` (`channel`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `idx_excursion_time` ON `signal_excursion_cache` (`signal_time`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `strategy_presets` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `scope_type` TEXT NOT NULL DEFAULT 'global',
                        `scope_value` TEXT NOT NULL DEFAULT '',
                        `mode` TEXT NOT NULL DEFAULT 'normal',
                        `rules_json` TEXT NOT NULL DEFAULT '{}',
                        `summary_json` TEXT NOT NULL DEFAULT '{}',
                        `created_at` TEXT NOT NULL,
                        `updated_at` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `idx_strategy_presets_name` ON `strategy_presets` (`name`)")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_candles_prov_sym_int_ts` ON `market_candles` (`provider`, `symbol`, `interval`, `candle_timestamp`)"
                )
            }
        }

        private val performanceCallback = object : Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                runCatching {
                    db.query("PRAGMA synchronous = NORMAL").close()
                    db.query("PRAGMA temp_store = MEMORY").close()
                    db.query("PRAGMA cache_size = -16000").close()
                }
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DB_NAME
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addCallback(performanceCallback)
                    .addMigrations(
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12,
                        MIGRATION_12_13,
                        MIGRATION_13_14
                    )
                    .fallbackToDestructiveMigration(false)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
