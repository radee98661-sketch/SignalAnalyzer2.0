package com.example.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

data class NamedCount(
    val name: String?,
    val value: Int
)

data class SqlSignalsSummaryRow(
    @ColumnInfo(name = "total_count") val totalCount: Int,
    @ColumnInfo(name = "needs_review_count") val needsReviewCount: Int,
    @ColumnInfo(name = "targets") val targets: Int,
    @ColumnInfo(name = "stops") val stops: Int,
    @ColumnInfo(name = "tp1_hits") val tp1Hits: Int,
    @ColumnInfo(name = "tp2_hits") val tp2Hits: Int,
    @ColumnInfo(name = "tp3_hits") val tp3Hits: Int,
    @ColumnInfo(name = "all_tp_hits") val allTpHits: Int,
    @ColumnInfo(name = "tp_then_sl_hits") val tpThenSlHits: Int,
    @ColumnInfo(name = "active_monitoring") val activeMonitoring: Int,
    @ColumnInfo(name = "pnl_inr") val pnlInr: Double,
    @ColumnInfo(name = "pnl_usd") val pnlUsd: Double
)

data class InboxChannelSummaryRow(
    val channel: String?,
    val category: String?,
    @ColumnInfo(name = "total_messages") val totalMessages: Int,
    @ColumnInfo(name = "today_messages") val todayMessages: Int,
    @ColumnInfo(name = "parsed_count") val parsedCount: Int,
    @ColumnInfo(name = "needs_review_count") val needsReviewCount: Int,
    @ColumnInfo(name = "wins_count") val winsCount: Int = 0,
    @ColumnInfo(name = "losses_count") val lossesCount: Int = 0,
    @ColumnInfo(name = "last_message") val lastMessage: String?,
    @ColumnInfo(name = "last_time") val lastTime: String?,
    @ColumnInfo(name = "last_raw_id") val lastRawId: Long
)

data class InboxStatsRawRow(
    @ColumnInfo(name = "notification_time") val notificationTime: String?,
    @ColumnInfo(name = "received_at") val receivedAt: String?,
    @ColumnInfo(name = "is_duplicate") val isDuplicate: Int,
    @ColumnInfo(name = "duplicate_reason") val duplicateReason: String?,
    @ColumnInfo(name = "parsing_status") val parsingStatus: String?,
    @ColumnInfo(name = "manual_review_status") val manualReviewStatus: String?,
    @ColumnInfo(name = "verification_status") val verificationStatus: String?,
    @ColumnInfo(name = "final_result") val finalResult: String?,
    @ColumnInfo(name = "entry_hit_at") val entryHitAt: String?,
    @ColumnInfo(name = "max_tp_hit") val maxTpHit: Int,
    @ColumnInfo(name = "closed_by_sl_after_tp") val closedBySlAfterTp: Int,
    @ColumnInfo(name = "tp1_pnl_amount") val tp1PnlAmount: Double,
    @ColumnInfo(name = "sl_pnl_amount") val slPnlAmount: Double,
    @ColumnInfo(name = "pnl_amount") val pnlAmount: Double,
    @ColumnInfo(name = "pnl_currency") val pnlCurrency: String?
)

data class InboxMessageCountsRow(
    @ColumnInfo(name = "total_count") val totalCount: Int,
    @ColumnInfo(name = "parsed_count") val parsedCount: Int,
    @ColumnInfo(name = "needs_review_count") val needsReviewCount: Int
)

data class OverviewRawCountsRow(
    @ColumnInfo(name = "total_notifications") val totalNotifications: Int,
    @ColumnInfo(name = "today_notifications") val todayNotifications: Int
)

data class OverviewSignalStatsRow(
    val parsed: Int,
    val verified: Int,
    val targets: Int,
    val stops: Int,
    val pending: Int,
    val entered: Int,
    @ColumnInfo(name = "today_parsed") val todayParsed: Int,
    @ColumnInfo(name = "pnl_inr") val pnlInr: Double,
    @ColumnInfo(name = "pnl_usd") val pnlUsd: Double
)

data class SignalJoinedRow(
    val id: Long,
    @ColumnInfo(name = "raw_notification_id") val rawNotificationId: Long,
    val symbol: String?,
    val direction: String?,
    @ColumnInfo(name = "entry_price") val entryPrice: Double?,
    @ColumnInfo(name = "additional_entries") val additionalEntries: String,
    @ColumnInfo(name = "stop_loss") val stopLoss: Double?,
    val targets: String,
    @ColumnInfo(name = "option_type") val optionType: String?,
    @ColumnInfo(name = "strike_price") val strikePrice: Double?,
    @ColumnInfo(name = "expiry_date") val expiryDate: String?,
    @ColumnInfo(name = "entry_mode") val entryMode: String,
    @ColumnInfo(name = "parsing_status") val parsingStatus: String,
    @ColumnInfo(name = "parsing_confidence") val parsingConfidence: Double,
    @ColumnInfo(name = "manual_review_status") val manualReviewStatus: String,
    @ColumnInfo(name = "verification_status") val verificationStatus: String,
    @ColumnInfo(name = "final_result") val finalResult: String?,
    @ColumnInfo(name = "parsing_explanation") val parsingExplanation: String?,
    @ColumnInfo(name = "reference_raw_notification_id") val referenceRawNotificationId: Long? = null,
    @ColumnInfo(name = "reference_signal_time") val referenceSignalTime: String? = null,
    @ColumnInfo(name = "reference_entry_price") val referenceEntryPrice: Double? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(name = "received_at") val receivedAt: String?,
    @ColumnInfo(name = "notification_time") val notificationTime: String?,
    @ColumnInfo(name = "source_app") val sourceApp: String?,
    val channel: String?,
    val category: String?,
    val title: String?,
    val message: String?,
    @ColumnInfo(name = "notification_id") val notificationId: String?,
    @ColumnInfo(name = "is_duplicate") val isDuplicate: Int,
    @ColumnInfo(name = "duplicate_of") val duplicateOf: Long?,
    @ColumnInfo(name = "duplicate_reason") val duplicateReason: String?,
    @ColumnInfo(name = "duplicate_group_id") val duplicateGroupId: String?,
    @ColumnInfo(name = "first_scheduled_at") val firstScheduledAt: String?,
    @ColumnInfo(name = "next_scheduled_at") val nextScheduledAt: String?,
    @ColumnInfo(name = "last_verified_at") val lastVerifiedAt: String?,
    @ColumnInfo(name = "last_result") val lastResult: String?,
    @ColumnInfo(name = "scheduler_status") val schedulerStatus: String?,
    @ColumnInfo(name = "verification_timeframe") val verificationTimeframe: String?,
    @ColumnInfo(name = "entry_hit_at") val entryHitAt: String?,
    @ColumnInfo(name = "target_hit_at") val targetHitAt: String?,
    @ColumnInfo(name = "stop_loss_hit_at") val stopLossHitAt: String?,
    @ColumnInfo(name = "events_json") val eventsJson: String?,
    @ColumnInfo(name = "trade_detail") val tradeDetail: String?,
    @ColumnInfo(name = "pnl_amount") val pnlAmount: Double?,
    @ColumnInfo(name = "pnl_currency") val pnlCurrency: String?,
    @ColumnInfo(name = "trades_count") val tradesCount: Int?,
    @ColumnInfo(name = "legs_json") val legsJson: String?,
    @ColumnInfo(name = "max_tp_hit") val maxTpHit: Int? = 0,
    @ColumnInfo(name = "all_targets_hit") val allTargetsHit: Int? = 0,
    @ColumnInfo(name = "closed_by_sl_after_tp") val closedBySlAfterTp: Int? = 0,
    @ColumnInfo(name = "tp1_pnl_amount") val tp1PnlAmount: Double? = 0.0,
    @ColumnInfo(name = "tp2_pnl_amount") val tp2PnlAmount: Double? = 0.0,
    @ColumnInfo(name = "tp3_pnl_amount") val tp3PnlAmount: Double? = 0.0,
    @ColumnInfo(name = "highest_tp_pnl_amount") val highestTpPnlAmount: Double? = 0.0,
    @ColumnInfo(name = "sl_pnl_amount") val slPnlAmount: Double? = 0.0,
    @ColumnInfo(name = "tp_levels_json") val tpLevelsJson: String? = null,
    @ColumnInfo(name = "closest_entry_price") val closestEntryPrice: Double? = null,
    @ColumnInfo(name = "closest_entry_time") val closestEntryTime: String? = null,
    @ColumnInfo(name = "closest_entry_gap") val closestEntryGap: Double? = null,
    @ColumnInfo(name = "missed_tp_level") val missedTpLevel: Int? = null,
    @ColumnInfo(name = "missed_outcome_time") val missedOutcomeTime: String? = null,
    @ColumnInfo(name = "price_scale_factor") val priceScaleFactor: Double? = null,
    @ColumnInfo(name = "raw_levels_json") val rawLevelsJson: String? = null,
    @ColumnInfo(name = "resolved_underlying") val resolvedUnderlying: String? = null,
    @ColumnInfo(name = "resolved_expiry_date") val resolvedExpiryDate: String? = null,
    @ColumnInfo(name = "resolved_contract_symbol") val resolvedContractSymbol: String? = null,
    @ColumnInfo(name = "resolved_provider") val resolvedProvider: String? = null,
    @ColumnInfo(name = "resolved_lot_size") val resolvedLotSize: Double? = null,
    @ColumnInfo(name = "resolved_lot_source") val resolvedLotSource: String? = null,
    @ColumnInfo(name = "signal_category") val signalCategory: String? = null
)

data class NotificationJoinedRow(
    val id: Long,
    @ColumnInfo(name = "received_at") val receivedAt: String?,
    @ColumnInfo(name = "notification_time") val notificationTime: String?,
    @ColumnInfo(name = "source_app") val sourceApp: String?,
    @ColumnInfo(name = "package") val packageName: String?,
    val channel: String?,
    val category: String?,
    val title: String?,
    val message: String?,
    @ColumnInfo(name = "notification_id") val notificationId: String?,
    @ColumnInfo(name = "delivery_id") val deliveryId: String?,
    @ColumnInfo(name = "imported_at") val importedAt: String,
    @ColumnInfo(name = "is_duplicate") val isDuplicate: Int,
    @ColumnInfo(name = "duplicate_of") val duplicateOf: Long?,
    @ColumnInfo(name = "duplicate_reason") val duplicateReason: String?,
    @ColumnInfo(name = "duplicate_group_id") val duplicateGroupId: String?,
    @ColumnInfo(name = "signal_id") val signalId: Long?,
    val symbol: String?,
    val direction: String?,
    @ColumnInfo(name = "entry_price") val entryPrice: Double?,
    @ColumnInfo(name = "additional_entries") val additionalEntries: String?,
    @ColumnInfo(name = "stop_loss") val stopLoss: Double?,
    val targets: String?,
    @ColumnInfo(name = "option_type") val optionType: String?,
    @ColumnInfo(name = "strike_price") val strikePrice: Double?,
    @ColumnInfo(name = "expiry_date") val expiryDate: String?,
    @ColumnInfo(name = "entry_mode") val entryMode: String?,
    @ColumnInfo(name = "parsing_status") val parsingStatus: String?,
    @ColumnInfo(name = "manual_review_status") val manualReviewStatus: String?,
    @ColumnInfo(name = "parsing_confidence") val parsingConfidence: Double?,
    @ColumnInfo(name = "parsing_explanation") val parsingExplanation: String?,
    @ColumnInfo(name = "verification_status") val verificationStatus: String?
)

data class ChannelAnalyticsRow(
    val channel: String?,
    val total: Int,
    @ColumnInfo(name = "today_total") val todayTotal: Int,
    @ColumnInfo(name = "today_tp") val todayTp: Int,
    @ColumnInfo(name = "today_sl") val todaySl: Int,
    val parsed: Int,
    @ColumnInfo(name = "trades_triggered") val tradesTriggered: Int,
    val targets: Int,
    val stops: Int,
    val pending: Int,
    @ColumnInfo(name = "pnl_inr") val pnlInr: Double,
    @ColumnInfo(name = "pnl_usd") val pnlUsd: Double,
    @ColumnInfo(name = "today_pnl_inr") val todayPnlInr: Double,
    @ColumnInfo(name = "today_pnl_usd") val todayPnlUsd: Double
)

data class MarketCoverageRow(
    val provider: String,
    val symbol: String,
    @ColumnInfo(name = "raw_symbol") val rawSymbol: String,
    val exchange: String,
    val interval: String,
    val candles: Int,
    val earliest: String?,
    val latest: String?,
    @ColumnInfo(name = "last_retrieved") val lastRetrieved: String?
)

data class CandleBounds(
    val minTs: String?,
    val maxTs: String?
)

data class MarketCandleExportRow(
    val provider: String,
    val symbol: String,
    @ColumnInfo(name = "trading_symbol") val tradingSymbol: String?,
    val exchange: String,
    val interval: String,
    @ColumnInfo(name = "candle_timestamp") val candleTimestamp: String,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double?,
    @ColumnInfo(name = "retrieved_at") val retrievedAt: String?
)

data class DistinctSignalSymbol(
    val category: String?,
    val symbol: String?,
    @ColumnInfo(name = "option_type") val optionType: String?
)

data class ChannelCategoryCountRow(
    val channel: String?,
    val category: String?,
    @ColumnInfo(name = "signal_count") val signalCount: Int
)

data class ChannelGroupSummaryRow(
    val id: Long,
    val name: String,
    val description: String?,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(name = "member_count") val memberCount: Int
)

@Dao
interface CoreDao {

    @Query("SELECT MAX(version) FROM schema_version")
    suspend fun getSchemaVersion(): Int?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSchemaVersion(entity: SchemaVersionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCategory(category: CategoryEntity): Long

    @Query("DELETE FROM categories WHERE name = :name")
    suspend fun deleteCategoryByName(name: String)

    @Query("UPDATE raw_notifications SET category = :newName WHERE LOWER(TRIM(COALESCE(category, ''))) = LOWER(:oldName)")
    suspend fun migrateRawNotificationCategory(oldName: String, newName: String)

    @Query("UPDATE channels SET category = :newName WHERE LOWER(TRIM(COALESCE(category, ''))) = LOWER(:oldName)")
    suspend fun migrateChannelCategory(oldName: String, newName: String)

    @Query("SELECT name FROM categories WHERE enabled=1 ORDER BY id")
    suspend fun getEnabledCategoryNames(): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertChannel(channel: ChannelEntity): Long

    @Query("SELECT * FROM application_settings")
    suspend fun getAllSettings(): List<ApplicationSettingEntity>

    @Query("SELECT value FROM application_settings WHERE key = :key LIMIT 1")
    suspend fun getSetting(key: String): String?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSettingIfMissing(setting: ApplicationSettingEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSetting(setting: ApplicationSettingEntity)

    @Insert
    suspend fun insertSystemLog(log: SystemLogEntity): Long

    @Query("SELECT * FROM system_logs ORDER BY id DESC LIMIT 300")
    suspend fun getRecentSystemLogs(): List<SystemLogEntity>

    @Query("SELECT * FROM system_logs ORDER BY id DESC LIMIT 300")
    fun observeRecentSystemLogs(): Flow<List<SystemLogEntity>>

    @Query("DELETE FROM system_logs WHERE id NOT IN (SELECT id FROM system_logs ORDER BY id DESC LIMIT :keepCount)")
    suspend fun pruneOldSystemLogs(keepCount: Int = 500): Int

    // Raw Notifications
    @Query("SELECT id FROM raw_notifications WHERE notification_id = :notificationId LIMIT 1")
    suspend fun findRawIdByNotificationId(notificationId: String): Long?

    @Query("SELECT * FROM raw_notifications WHERE notification_id = :notificationId LIMIT 1")
    suspend fun getRawNotificationByNotificationId(notificationId: String): RawNotificationEntity?

    @Query(
        "UPDATE raw_notifications SET message=:message, title=COALESCE(NULLIF(:title, ''), title), " +
            "category=COALESCE(NULLIF(:category, ''), category), received_at=COALESCE(NULLIF(:receivedAt, ''), received_at), " +
            "delivery_id=COALESCE(NULLIF(:deliveryId, ''), delivery_id), is_duplicate=0, duplicate_of=NULL, duplicate_reason=NULL " +
            "WHERE id=:id"
    )
    suspend fun updateEditedRawNotification(
        id: Long,
        message: String,
        title: String?,
        category: String?,
        receivedAt: String?,
        deliveryId: String?
    )

    @Insert
    suspend fun insertRawNotification(raw: RawNotificationEntity): Long

    @Query("SELECT * FROM raw_notifications WHERE id = :id")
    suspend fun getRawNotificationById(id: Long): RawNotificationEntity?

    @Query("SELECT * FROM raw_notifications WHERE id <> :excludeId AND COALESCE(channel, '') = :channel ORDER BY id")
    suspend fun getRawCandidatesForDuplicateCheck(excludeId: Long, channel: String): List<RawNotificationEntity>

    @Query("SELECT * FROM raw_notifications WHERE duplicate_group_id IS NULL ORDER BY id")
    suspend fun getLegacyUnclassifiedRawNotifications(): List<RawNotificationEntity>

    @Query("UPDATE raw_notifications SET duplicate_group_id=:groupId, is_duplicate=0, duplicate_of=NULL, duplicate_reason=NULL WHERE id=:id")
    suspend fun markRawPrimary(id: Long, groupId: String)

    @Query("UPDATE raw_notifications SET is_duplicate=1, duplicate_of=:duplicateOf, duplicate_group_id=:groupId, duplicate_reason=:reason WHERE id=:id")
    suspend fun markRawDuplicate(id: Long, duplicateOf: Long, groupId: String, reason: String)

    @Query("UPDATE raw_notifications SET duplicate_group_id=:groupId WHERE id IN (:id1, :id2)")
    suspend fun setDuplicateGroupPair(id1: Long, id2: Long, groupId: String)

    @Query("UPDATE raw_notifications SET duplicate_reason=:reason WHERE id=:id")
    suspend fun setDuplicateReason(id: Long, reason: String)

    @Query("UPDATE raw_notifications SET is_duplicate=0, duplicate_of=NULL, duplicate_group_id=:groupId, duplicate_reason=:reason WHERE id=:id")
    suspend fun markRawTeaserReference(id: Long, groupId: String, reason: String)

    @Query("SELECT * FROM raw_notifications WHERE is_duplicate = 0 AND duplicate_reason LIKE 'signal_update:%' ORDER BY id")
    suspend fun getSignalUpdateRawNotifications(): List<RawNotificationEntity>

    @Query("SELECT * FROM raw_notifications WHERE duplicate_group_id = :groupId ORDER BY id")
    suspend fun getRawNotificationsByGroupId(groupId: String): List<RawNotificationEntity>

    @Query("UPDATE raw_notifications SET duplicate_reason = NULL, duplicate_group_id = NULL WHERE id = :id")
    suspend fun clearFalseSignalUpdate(id: Long)

    @Query("UPDATE raw_notifications SET duplicate_group_id = NULL WHERE id = :id")
    suspend fun clearOrphanDuplicateGroup(id: Long)

    @Query("UPDATE raw_notifications SET notification_time=:notificationTime WHERE id=(SELECT raw_notification_id FROM signals WHERE id=:signalId)")
    suspend fun updateNotificationTimeForSignal(signalId: Long, notificationTime: String)

    @Query("SELECT * FROM raw_notifications ORDER BY id DESC LIMIT 8")
    suspend fun getRecentRawNotifications(): List<RawNotificationEntity>

    @Query("SELECT * FROM raw_notifications ORDER BY id ASC")
    suspend fun getAllRawNotifications(): List<RawNotificationEntity>

    @Query("SELECT DISTINCT channel FROM raw_notifications WHERE channel IS NOT NULL AND channel <> '' ORDER BY channel")
    suspend fun getDistinctChannels(): List<String>

    @Query(
        "SELECT TRIM(channel) AS channel, TRIM(COALESCE(category, '')) AS category, COUNT(*) AS signal_count " +
            "FROM raw_notifications " +
            "WHERE channel IS NOT NULL AND TRIM(channel) <> '' " +
            "GROUP BY LOWER(TRIM(channel)), LOWER(TRIM(COALESCE(category, '')))"
    )
    suspend fun getChannelCategoryCounts(): List<ChannelCategoryCountRow>

    @Query("SELECT * FROM channels WHERE name IS NOT NULL AND TRIM(name) <> '' ORDER BY name")
    suspend fun getRegisteredChannels(): List<ChannelEntity>

    @Query("SELECT name FROM channels WHERE name IS NOT NULL AND TRIM(name) <> '' ORDER BY name")
    suspend fun getRegisteredChannelNames(): List<String>

    @Query("SELECT DISTINCT channel FROM raw_notifications WHERE channel IS NOT NULL AND channel <> '' AND LOWER(category) IN (:aliases) ORDER BY channel")
    suspend fun getDistinctChannelsByCategoryAliases(aliases: List<String>): List<String>

    // Signals
    @Insert
    suspend fun insertSignal(signal: SignalEntity): Long

    @Query("SELECT * FROM signals WHERE id = :id")
    suspend fun getSignalById(id: Long): SignalEntity?

    @Query("SELECT * FROM signals WHERE raw_notification_id = :rawId ORDER BY id ASC")
    suspend fun getSignalsByRawId(rawId: Long): List<SignalEntity>

    @Query("SELECT * FROM signals WHERE raw_notification_id = :rawId AND id <> :excludeId ORDER BY id ASC")
    suspend fun getSiblingSignals(rawId: Long, excludeId: Long): List<SignalEntity>

    @Query(
        "SELECT s.symbol FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "WHERE COALESCE(r.channel,'') = :channel AND LOWER(COALESCE(r.category,'')) IN ('forex','fx') " +
            "AND r.is_duplicate = 0 AND s.symbol IS NOT NULL AND s.symbol <> '' " +
            "AND COALESCE(r.notification_time, r.received_at) >= :cutoffIso " +
            "ORDER BY s.id DESC LIMIT 1"
    )
    suspend fun findRecentForexSymbol(channel: String, cutoffIso: String): String?

    @Query(
        "SELECT s.symbol FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "WHERE COALESCE(r.channel,'') = :channel AND LOWER(COALESCE(r.category,'')) IN ('forex','fx') " +
            "AND r.is_duplicate = 0 AND s.symbol IS NOT NULL AND s.symbol <> '' " +
            "AND COALESCE(r.notification_time, r.received_at) >= :cutoffIso " +
            "AND COALESCE(r.notification_time, r.received_at) <= :upperIso AND r.id <> :excludeRawId " +
            "ORDER BY s.id DESC LIMIT 1"
    )
    suspend fun findRecentForexSymbolForReparse(channel: String, cutoffIso: String, upperIso: String, excludeRawId: Long): String?

    @Query(
        "UPDATE signals SET symbol=:symbol, direction=:direction, entry_price=:entryPrice, additional_entries=:additionalEntries, " +
            "stop_loss=:stopLoss, targets=:targets, option_type=:optionType, strike_price=:strikePrice, expiry_date=:expiryDate, " +
            "entry_mode=:entryMode, parsing_status=:parsingStatus, parsing_confidence=:parsingConfidence, " +
            "manual_review_status=:manualReviewStatus, parsing_explanation=:parsingExplanation, signal_category=:signalCategory, updated_at=:updatedAt WHERE id=:id"
    )
    suspend fun updateSignalParsedFields(
        id: Long,
        symbol: String?,
        direction: String?,
        entryPrice: Double?,
        additionalEntries: String,
        stopLoss: Double?,
        targets: String,
        optionType: String?,
        strikePrice: Double?,
        expiryDate: String?,
        entryMode: String,
        parsingStatus: String,
        parsingConfidence: Double,
        manualReviewStatus: String,
        parsingExplanation: String?,
        updatedAt: String,
        signalCategory: String? = null
    )

    @Query(
        "UPDATE signals SET entry_price=:entryPrice, stop_loss=:stopLoss, targets=:targets, " +
            "parsing_explanation=:explanation, updated_at=:updatedAt WHERE id=:id"
    )
    suspend fun updateSignalMarketEntryAndDefaults(
        id: Long,
        entryPrice: Double?,
        stopLoss: Double?,
        targets: String,
        explanation: String?,
        updatedAt: String
    )

    @Query("UPDATE signals SET stop_loss=:stopLoss, targets=:targets, parsing_explanation=:explanation, updated_at=:updatedAt WHERE id=:id")
    suspend fun updateSignalDefaults(id: Long, stopLoss: Double?, targets: String, explanation: String?, updatedAt: String)

    @Query(
        "UPDATE signals SET entry_price=:entryPrice, additional_entries=:additionalEntries, stop_loss=:stopLoss, targets=:targets, " +
            "reference_entry_price=:referenceEntryPrice, price_scale_factor=:priceScaleFactor, raw_levels_json=:rawLevelsJson, " +
            "parsing_explanation=:explanation, updated_at=:updatedAt WHERE id=:id"
    )
    suspend fun updateSignalScaledLevels(
        id: Long,
        entryPrice: Double?,
        additionalEntries: String,
        stopLoss: Double?,
        targets: String,
        referenceEntryPrice: Double?,
        priceScaleFactor: Double?,
        rawLevelsJson: String?,
        explanation: String?,
        updatedAt: String
    )

    @Query("UPDATE signals SET price_scale_factor = NULL, raw_levels_json = NULL, updated_at = :updatedAt WHERE id = :id")
    suspend fun clearSignalScaleMetadata(id: Long, updatedAt: String)

    @Query(
        "UPDATE signals SET resolved_underlying = :resolvedUnderlying, resolved_expiry_date = :resolvedExpiryDate, " +
            "resolved_contract_symbol = :resolvedContractSymbol, resolved_provider = :resolvedProvider, " +
            "resolved_lot_size = :resolvedLotSize, resolved_lot_source = :resolvedLotSource, updated_at = :updatedAt WHERE id = :id"
    )
    suspend fun updateSignalResolvedContract(
        id: Long,
        resolvedUnderlying: String?,
        resolvedExpiryDate: String?,
        resolvedContractSymbol: String?,
        resolvedProvider: String?,
        resolvedLotSize: Double?,
        resolvedLotSource: String?,
        updatedAt: String
    )

    @Query(
        "UPDATE signals SET resolved_underlying = NULL, resolved_expiry_date = NULL, " +
            "resolved_contract_symbol = NULL, resolved_provider = NULL, resolved_lot_size = NULL, " +
            "resolved_lot_source = NULL, updated_at = :updatedAt WHERE id = :id"
    )
    suspend fun clearSignalResolvedContract(id: Long, updatedAt: String)

    @Query("UPDATE signals SET expiry_date = :expiryDate, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateSignalExpiryOnly(id: Long, expiryDate: String?, updatedAt: String)

    @Query(
        "UPDATE signals SET signal_category = NULL, updated_at = :updatedAt " +
            "WHERE signal_category IS NOT NULL " +
            "AND raw_notification_id IN (SELECT id FROM raw_notifications WHERE LOWER(TRIM(COALESCE(category, ''))) = 'mcx')"
    )
    suspend fun clearMcxSignalCategoryOverrides(updatedAt: String): Int

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE s.expiry_date IS NOT NULL OR s.resolved_expiry_date IS NOT NULL OR s.resolved_lot_source = 'fyers_master'"
    )
    suspend fun getSignalsForContractRepair(): List<SignalJoinedRow>

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE s.resolved_lot_size IS NOT NULL OR s.resolved_lot_source IS NOT NULL"
    )
    suspend fun getSignalsWithResolvedLotSize(): List<SignalJoinedRow>

    @Query("UPDATE signals SET verification_status=:status, final_result=:finalResult, updated_at=:updatedAt WHERE id=:id")
    suspend fun updateSignalVerificationStatus(id: Long, status: String, finalResult: String?, updatedAt: String)

    @Query("UPDATE signals SET manual_review_status=:manualReviewStatus, updated_at=:updatedAt WHERE id=:id")
    suspend fun updateSignalManualReviewStatus(id: Long, manualReviewStatus: String, updatedAt: String)

    @Query(
        "UPDATE signals SET parsing_status = 'teaser_linked', manual_review_status = 'not_required', " +
            "parsing_explanation = :parsingExplanation, updated_at = :updatedAt WHERE id = :id"
    )
    suspend fun updateSignalTeaserLinked(id: Long, parsingExplanation: String?, updatedAt: String)

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE COALESCE(r.channel, '') = :channel " +
            "AND LOWER(COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category, '')) IN (:categoryAliases) " +
            "AND UPPER(COALESCE(s.symbol, '')) = UPPER(:symbol) " +
            "AND UPPER(COALESCE(s.direction, '')) = UPPER(:direction) " +
            "AND s.parsing_status = 'waiting_setup' " +
            "AND r.is_duplicate = 0 " +
            "AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') " +
            "AND r.id <> :excludeRawId " +
            "ORDER BY COALESCE(r.notification_time, r.received_at) DESC, s.id DESC LIMIT 10"
    )
    suspend fun findUnlinkedTeaserSignalsForChannel(
        channel: String,
        categoryAliases: List<String>,
        symbol: String,
        direction: String,
        excludeRawId: Long
    ): List<SignalJoinedRow>

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE COALESCE(r.channel, '') = :channel " +
            "AND LOWER(COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category, '')) IN (:categoryAliases) " +
            "AND UPPER(COALESCE(s.symbol, '')) = UPPER(:symbol) " +
            "AND UPPER(COALESCE(s.direction, '')) = UPPER(:direction) " +
            "AND s.parsing_status IN ('parsed', 'manually_corrected') " +
            "AND s.reference_raw_notification_id IS NULL " +
            "AND r.is_duplicate = 0 " +
            "AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') " +
            "AND r.id <> :excludeRawId " +
            "ORDER BY COALESCE(r.notification_time, r.received_at) ASC, s.id ASC LIMIT 10"
    )
    suspend fun findUnlinkedFullSignalsForChannel(
        channel: String,
        categoryAliases: List<String>,
        symbol: String,
        direction: String,
        excludeRawId: Long
    ): List<SignalJoinedRow>

    @Query(
        "UPDATE signals SET entry_price = :entryPrice, additional_entries = :additionalEntries, entry_mode = :entryMode, " +
            "reference_raw_notification_id = :referenceRawNotificationId, reference_signal_time = :referenceSignalTime, " +
            "reference_entry_price = :referenceEntryPrice, parsing_explanation = :parsingExplanation, updated_at = :updatedAt " +
            "WHERE id = :id"
    )
    suspend fun updateSignalReferenceLink(
        id: Long,
        entryPrice: Double?,
        additionalEntries: String,
        entryMode: String,
        referenceRawNotificationId: Long?,
        referenceSignalTime: String?,
        referenceEntryPrice: Double?,
        parsingExplanation: String?,
        updatedAt: String
    )

    @Query("DELETE FROM signals WHERE id = :id")
    suspend fun deleteSignalById(id: Long): Int

    @Query("DELETE FROM signals WHERE id IN (:ids)")
    suspend fun deleteSignalsByIds(ids: List<Long>): Int

    @RawQuery
    suspend fun querySignalsJoined(query: SupportSQLiteQuery): List<SignalJoinedRow>

    @RawQuery
    suspend fun queryNotificationsJoined(query: SupportSQLiteQuery): List<NotificationJoinedRow>

    @RawQuery
    suspend fun queryInt(query: SupportSQLiteQuery): Int

    @RawQuery
    suspend fun queryDouble(query: SupportSQLiteQuery): Double

    @RawQuery
    suspend fun queryNamedCounts(query: SupportSQLiteQuery): List<NamedCount>

    @RawQuery
    suspend fun queryRawNotifications(query: SupportSQLiteQuery): List<RawNotificationEntity>

    @RawQuery
    suspend fun queryInboxChannelSummaries(query: SupportSQLiteQuery): List<InboxChannelSummaryRow>

    @RawQuery
    suspend fun queryInboxStatsRows(query: SupportSQLiteQuery): List<InboxStatsRawRow>

    @RawQuery
    suspend fun querySignalsSummaryAggregate(query: SupportSQLiteQuery): SqlSignalsSummaryRow?

    @RawQuery
    suspend fun queryInboxMessageCounts(query: SupportSQLiteQuery): InboxMessageCountsRow?

    @RawQuery
    suspend fun queryOverviewRawCounts(query: SupportSQLiteQuery): OverviewRawCountsRow?

    @RawQuery
    suspend fun queryOverviewSignalStats(query: SupportSQLiteQuery): OverviewSignalStatsRow?

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE s.id = :signalId LIMIT 1"
    )
    suspend fun getSignalJoinedById(signalId: Long): SignalJoinedRow?

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE r.is_duplicate = 0 " +
            "AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') " +
            "AND s.parsing_status <> 'teaser_linked' " +
            "ORDER BY s.id DESC LIMIT 8"
    )
    suspend fun getRecentSignalsJoined(): List<SignalJoinedRow>

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE r.is_duplicate = 0 " +
            "AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') " +
            "AND s.parsing_status <> 'teaser_linked' " +
            "ORDER BY s.id DESC LIMIT :limit"
    )
    suspend fun getSignalsJoined(limit: Int = 500): List<SignalJoinedRow>

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE r.is_duplicate = 0 " +
            "AND s.parsing_status NOT IN ('waiting_setup', 'teaser_linked') " +
            "AND s.strike_price > 0 " +
            "AND UPPER(COALESCE(s.option_type, '')) IN ('CE', 'PE') " +
            "ORDER BY s.id DESC LIMIT :limit"
    )
    suspend fun getOptionSignalsJoinedForPreCache(limit: Int = 60): List<SignalJoinedRow>

    @Query(
        "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, r.title, r.message, " +
            "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
            "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
            "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
            "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
            "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
            "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
            "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json, " +
            "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE (s.stop_loss IS NULL OR s.targets IS NULL OR s.targets = '' OR s.targets = '[]') " +
            "AND s.entry_price IS NOT NULL AND s.direction IN ('BUY','SELL') AND s.symbol IS NOT NULL " +
            "AND s.parsing_status NOT IN ('waiting_setup', 'teaser_linked')"
    )
    suspend fun getSignalsMissingDefaults(): List<SignalJoinedRow>

    @Query(
        "SELECT DISTINCT COALESCE(NULLIF(TRIM(s.signal_category), ''), r.category) AS category, s.symbol, s.option_type FROM signals s " +
            "JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "WHERE s.symbol IS NOT NULL AND s.symbol <> ''"
    )
    suspend fun getDistinctSignalSymbols(): List<DistinctSignalSymbol>

    @Query(
        "SELECT s.id FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "WHERE s.id IN (:ids) ORDER BY COALESCE(r.notification_time, r.received_at) ASC, s.id ASC"
    )
    suspend fun getSignalIdsOrderedOldestFirst(ids: List<Long>): List<Long>

    @Query("SELECT * FROM signals ORDER BY id ASC")
    suspend fun getAllSignals(): List<SignalEntity>

    // Overview & Analytics
    @Query("SELECT COUNT(*) FROM raw_notifications WHERE is_duplicate = 0 AND (duplicate_reason IS NULL OR duplicate_reason NOT LIKE 'teaser_reference:%')")
    suspend fun countPrimaryNotifications(): Int

    @Query("SELECT COUNT(*) FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id WHERE r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') AND s.parsing_status = 'parsed'")
    suspend fun countParsedSignals(): Int

    @Query("SELECT COUNT(*) FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id WHERE r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') AND s.parsing_status <> 'teaser_linked' AND s.verification_status IN ('target_hit','stop_loss_hit')")
    suspend fun countVerifiedSignals(): Int

    @Query("SELECT COUNT(*) FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id WHERE r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') AND s.parsing_status <> 'teaser_linked' AND s.verification_status = 'target_hit'")
    suspend fun countTargetHits(): Int

    @Query("SELECT COUNT(*) FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id WHERE r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') AND s.parsing_status <> 'teaser_linked' AND s.verification_status = 'stop_loss_hit'")
    suspend fun countStopLossHits(): Int

    @Query("SELECT COUNT(*) FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id WHERE r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') AND s.parsing_status NOT IN ('waiting_setup','teaser_linked') AND s.verification_status = 'pending'")
    suspend fun countPendingSignals(): Int

    @Query("SELECT COUNT(*) FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id WHERE r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') AND s.parsing_status <> 'teaser_linked' AND s.verification_status IN ('entry_hit','target_hit','stop_loss_hit','ambiguous')")
    suspend fun countEnteredSignals(): Int

    @Query("SELECT COUNT(*) FROM raw_notifications WHERE is_duplicate = 0 AND (duplicate_reason IS NULL OR duplicate_reason NOT LIKE 'teaser_reference:%') AND substr(COALESCE(notification_time, received_at), 1, 10) = :todayDate")
    suspend fun countTodayNotifications(todayDate: String): Int

    @Query(
        "SELECT ROUND(COALESCE(SUM(tr.pnl_amount), 0), 2) FROM trade_results tr " +
            "JOIN signals s ON s.id = tr.signal_id JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "WHERE r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') " +
            "AND s.parsing_status <> 'teaser_linked' AND s.verification_status <> 'manual_review' AND tr.pnl_currency = :currency"
    )
    suspend fun sumPnlByCurrency(currency: String): Double

    @Query("SELECT category AS name, COUNT(*) AS value FROM raw_notifications WHERE is_duplicate = 0 AND (duplicate_reason IS NULL OR duplicate_reason NOT LIKE 'teaser_reference:%') GROUP BY category")
    suspend fun getCategoryDistribution(): List<NamedCount>

    @Query("SELECT channel AS name, COUNT(*) AS value FROM raw_notifications WHERE is_duplicate = 0 AND (duplicate_reason IS NULL OR duplicate_reason NOT LIKE 'teaser_reference:%') GROUP BY channel ORDER BY value DESC LIMIT 8")
    suspend fun getChannelDistribution(): List<NamedCount>

    @Query(
        "SELECT r.channel, COUNT(*) AS total, " +
            "SUM(CASE WHEN substr(COALESCE(r.notification_time, r.received_at), 1, 10) = :today THEN 1 ELSE 0 END) AS today_total, " +
            "SUM(CASE WHEN substr(COALESCE(r.notification_time, r.received_at), 1, 10) = :today AND s.verification_status = 'target_hit' THEN 1 ELSE 0 END) AS today_tp, " +
            "SUM(CASE WHEN substr(COALESCE(r.notification_time, r.received_at), 1, 10) = :today AND s.verification_status = 'stop_loss_hit' THEN 1 ELSE 0 END) AS today_sl, " +
            "SUM(CASE WHEN s.parsing_status IN ('parsed','manually_corrected') THEN 1 ELSE 0 END) AS parsed, " +
            "COALESCE(SUM(tr.trades_count), 0) AS trades_triggered, " +
            "SUM(CASE WHEN s.verification_status = 'target_hit' THEN 1 ELSE 0 END) AS targets, " +
            "SUM(CASE WHEN s.verification_status = 'stop_loss_hit' THEN 1 ELSE 0 END) AS stops, " +
            "SUM(CASE WHEN s.verification_status = 'pending' AND s.parsing_status NOT IN ('waiting_setup','teaser_linked') THEN 1 ELSE 0 END) AS pending, " +
            "ROUND(COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND tr.pnl_currency = 'INR' THEN tr.pnl_amount ELSE 0 END), 0), 2) AS pnl_inr, " +
            "ROUND(COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND tr.pnl_currency = 'USD' THEN tr.pnl_amount ELSE 0 END), 0), 2) AS pnl_usd, " +
            "ROUND(COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND substr(COALESCE(r.notification_time, r.received_at), 1, 10) = :today AND tr.pnl_currency = 'INR' THEN tr.pnl_amount ELSE 0 END), 0), 2) AS today_pnl_inr, " +
            "ROUND(COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND substr(COALESCE(r.notification_time, r.received_at), 1, 10) = :today AND tr.pnl_currency = 'USD' THEN tr.pnl_amount ELSE 0 END), 0), 2) AS today_pnl_usd " +
            "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
            "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
            "WHERE r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%') " +
            "AND s.parsing_status <> 'teaser_linked' GROUP BY r.channel ORDER BY total DESC"
    )
    suspend fun getChannelAnalytics(today: String): List<ChannelAnalyticsRow>

    // Integrations & Sync logs
    @Query("SELECT * FROM integrations ORDER BY provider")
    suspend fun getAllIntegrations(): List<IntegrationEntity>

    @Query("SELECT * FROM integrations WHERE provider = :provider LIMIT 1")
    suspend fun getIntegration(provider: String): IntegrationEntity?

    @Query(
        "INSERT INTO integrations(provider, config_json, status, updated_at) VALUES(:provider, :configJson, :status, :updatedAt) " +
            "ON CONFLICT(provider) DO UPDATE SET config_json = excluded.config_json, status = excluded.status, updated_at = excluded.updated_at"
    )
    suspend fun upsertIntegration(provider: String, configJson: String, status: String, updatedAt: String)

    @Query("UPDATE integrations SET status = :status, updated_at = :updatedAt WHERE provider = :provider")
    suspend fun updateIntegrationStatus(provider: String, status: String, updatedAt: String)

    @Query("DELETE FROM integrations WHERE provider = :provider")
    suspend fun deleteIntegration(provider: String)

    @Insert
    suspend fun insertSyncLog(log: SynchronizationLogEntity): Long

    @Query(
        "UPDATE synchronization_logs SET finished_at=:finishedAt, status=:status, imported_rows=:imported, " +
            "duplicate_rows=:duplicates, skipped_rows=:skipped, failed_rows=:failed, detail=:detail WHERE id=:id"
    )
    suspend fun finishSyncLog(
        id: Long,
        finishedAt: String,
        status: String,
        imported: Int,
        duplicates: Int,
        skipped: Int,
        failed: Int,
        detail: String?
    )

    @Query("SELECT * FROM synchronization_logs ORDER BY id DESC LIMIT 100")
    suspend fun getSyncLogs(): List<SynchronizationLogEntity>

    @Query("SELECT * FROM synchronization_logs ORDER BY id DESC LIMIT 1")
    suspend fun getLatestSyncLog(): SynchronizationLogEntity?

    @Query("DELETE FROM synchronization_logs WHERE id NOT IN (SELECT id FROM synchronization_logs ORDER BY id DESC LIMIT :keepCount)")
    suspend fun pruneOldSyncLogs(keepCount: Int = 200): Int

    // Parsing runs
    @Insert
    suspend fun insertParsingRun(run: ParsingRunEntity): Long

    @Query("SELECT * FROM parsing_runs WHERE signal_id = :signalId ORDER BY id DESC LIMIT 50")
    suspend fun getParsingRuns(signalId: Long): List<ParsingRunEntity>
}

@Dao
interface MarketDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCandlesIgnore(candles: List<MarketCandleEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCandlesReplace(candles: List<MarketCandleEntity>): List<Long>

    @Query(
        "SELECT * FROM market_candles WHERE provider = :provider AND symbol = :symbol " +
            "AND interval IN (:intervals) AND candle_timestamp >= :startIso " +
            "ORDER BY candle_timestamp ASC LIMIT :limit"
    )
    suspend fun getCandlesSince(
        provider: String,
        symbol: String,
        startIso: String,
        limit: Int = 10500,
        intervals: List<String> = ONE_MINUTE_INTERVALS
    ): List<MarketCandleEntity>

    @Query(
        "SELECT candle_timestamp FROM market_candles WHERE provider = :provider AND symbol = :symbol " +
            "AND interval IN (:intervals) AND candle_timestamp >= :startIso " +
            "ORDER BY candle_timestamp ASC LIMIT 1 OFFSET :offset"
    )
    suspend fun getNthCandleTimestampSince(
        provider: String,
        symbol: String,
        startIso: String,
        offset: Int,
        intervals: List<String> = ONE_MINUTE_INTERVALS
    ): String?

    @Query(
        "SELECT MIN(candle_timestamp) AS minTs, MAX(candle_timestamp) AS maxTs " +
            "FROM market_candles WHERE provider = :provider AND symbol = :symbol AND interval IN (:intervals)"
    )
    suspend fun getCandleBounds(
        provider: String,
        symbol: String,
        intervals: List<String> = ONE_MINUTE_INTERVALS
    ): CandleBounds?

    @Query(
        "SELECT candle_timestamp FROM market_candles WHERE provider = :provider AND symbol = :symbol " +
            "AND interval IN (:intervals) AND candle_timestamp >= :startIso AND candle_timestamp <= :endIso " +
            "ORDER BY candle_timestamp ASC"
    )
    suspend fun getCandleTimestampsInRange(
        provider: String,
        symbol: String,
        startIso: String,
        endIso: String,
        intervals: List<String> = ONE_MINUTE_INTERVALS
    ): List<String>

    @Query(
        "SELECT mc.provider, COALESCE(i.trading_symbol || ' (' || mc.symbol || ')', mc.symbol) AS symbol, " +
            "mc.symbol AS raw_symbol, mc.exchange, mc.interval, COUNT(*) AS candles, " +
            "MIN(mc.candle_timestamp) AS earliest, MAX(mc.candle_timestamp) AS latest, MAX(mc.retrieved_at) AS last_retrieved " +
            "FROM market_candles mc LEFT JOIN instruments i ON mc.provider = 'angel_one' AND i.instrument_token = mc.symbol " +
            "AND (mc.exchange = '' OR UPPER(i.exchange_segment) = UPPER(mc.exchange)) " +
            "GROUP BY mc.provider, mc.symbol, mc.exchange, mc.interval ORDER BY mc.provider, symbol"
    )
    suspend fun getMarketCoverage(): List<MarketCoverageRow>

    @Query("DELETE FROM market_candles WHERE provider = :provider AND symbol = :symbol")
    suspend fun deleteCacheForSymbol(provider: String, symbol: String): Int

    @Query(
        "SELECT mc.provider, mc.symbol, i.trading_symbol AS trading_symbol, mc.exchange, mc.interval, " +
            "mc.candle_timestamp, mc.open, mc.high, mc.low, mc.close, mc.volume, mc.retrieved_at " +
            "FROM market_candles mc LEFT JOIN instruments i ON mc.provider = 'angel_one' AND i.instrument_token = mc.symbol " +
            "AND (mc.exchange = '' OR UPPER(i.exchange_segment) = UPPER(mc.exchange)) " +
            "WHERE (:provider = '' OR LOWER(mc.provider) = LOWER(:provider)) " +
            "AND (:symbol = '' OR UPPER(mc.symbol) = UPPER(:symbol)) " +
            "AND (:interval = '' OR mc.interval = :interval) " +
            "AND (:startIso = '' OR mc.candle_timestamp >= :startIso) " +
            "AND (:endIso = '' OR mc.candle_timestamp <= :endIso) " +
            "ORDER BY mc.provider ASC, mc.symbol ASC, mc.interval ASC, mc.candle_timestamp ASC"
    )
    suspend fun getCandlesForExport(
        provider: String = "",
        symbol: String = "",
        interval: String = "",
        startIso: String = "",
        endIso: String = ""
    ): List<MarketCandleExportRow>

    // Instruments
    @Query("SELECT COUNT(*) FROM instruments")
    suspend fun countInstruments(): Int

    @Query("SELECT * FROM instruments WHERE instrument_token = :token LIMIT 1")
    suspend fun getInstrumentByToken(token: String): InstrumentEntity?

    @Query("SELECT * FROM instruments WHERE instrument_token = :token AND UPPER(exchange_segment) = UPPER(:exchange) LIMIT 1")
    suspend fun getInstrumentByTokenAndExchange(token: String, exchange: String): InstrumentEntity?

    @Query(
        "INSERT INTO instruments(symbol, trading_symbol, instrument_token, exchange_segment, instrument_type, expiry, strike, lot_size, tick_size, raw_json, updated_at) " +
            "VALUES(:symbol, :tradingSymbol, :token, :exchange, :instType, :expiry, :strike, :lotSize, :tickSize, :rawJson, :updatedAt) " +
            "ON CONFLICT(instrument_token) DO UPDATE SET symbol=excluded.symbol, trading_symbol=excluded.trading_symbol, " +
            "exchange_segment=excluded.exchange_segment, instrument_type=excluded.instrument_type, expiry=excluded.expiry, " +
            "strike=excluded.strike, lot_size=excluded.lot_size, tick_size=excluded.tick_size, raw_json=excluded.raw_json, updated_at=excluded.updated_at"
    )
    suspend fun upsertInstrument(
        symbol: String?,
        tradingSymbol: String,
        token: String,
        exchange: String,
        instType: String?,
        expiry: String?,
        strike: Double,
        lotSize: Double,
        tickSize: Double,
        rawJson: String?,
        updatedAt: String
    )

    @Query(
        "INSERT INTO instruments(symbol, trading_symbol, instrument_token, exchange_segment, instrument_type, expiry, strike, lot_size, tick_size, raw_json, updated_at) " +
            "VALUES(:symbol, :tradingSymbol, :token, :exchange, :instType, :expiry, :strike, :lotSize, :tickSize, :rawJson, :updatedAt) " +
            "ON CONFLICT(instrument_token) DO UPDATE SET trading_symbol=excluded.trading_symbol, " +
            "exchange_segment=excluded.exchange_segment, updated_at=excluded.updated_at"
    )
    suspend fun upsertInstrumentLiveSearch(
        symbol: String?,
        tradingSymbol: String,
        token: String,
        exchange: String,
        instType: String?,
        expiry: String?,
        strike: Double,
        lotSize: Double,
        tickSize: Double,
        rawJson: String?,
        updatedAt: String
    )

    companion object {
        val ONE_MINUTE_INTERVALS: List<String> = listOf("1m", "1min", "ONE_MINUTE", "1")
    }

    @Query("SELECT * FROM instruments WHERE UPPER(exchange_segment) = :exchange AND (:instType = 'ALL' OR UPPER(instrument_type) = :instType)")
    suspend fun getInstrumentsForCatalog(exchange: String, instType: String): List<InstrumentEntity>

    @Query(
        "SELECT * FROM instruments WHERE UPPER(exchange_segment) IN (:exchanges) AND UPPER(instrument_type) IN (:instTypes)"
    )
    suspend fun getInstrumentsBySegmentsAndTypes(exchanges: List<String>, instTypes: List<String>): List<InstrumentEntity>

    @Query(
        "SELECT * FROM instruments WHERE UPPER(exchange_segment) IN (:exchanges) AND UPPER(instrument_type) IN (:instTypes) " +
            "AND (ABS(strike - :scaledStrike) < 1.0 OR ABS(strike - :rawStrike) < 0.05) AND UPPER(trading_symbol) LIKE :optLike"
    )
    suspend fun findOptionInstruments(
        exchanges: List<String>,
        instTypes: List<String>,
        scaledStrike: Double,
        rawStrike: Double,
        optLike: String
    ): List<InstrumentEntity>

    @Query(
        "SELECT * FROM instruments WHERE UPPER(exchange_segment) IN (:exchanges) AND UPPER(instrument_type) IN (:instTypes) " +
            "AND UPPER(trading_symbol) LIKE :prefixLike"
    )
    suspend fun findFutureInstruments(
        exchanges: List<String>,
        instTypes: List<String>,
        prefixLike: String
    ): List<InstrumentEntity>

    @Query("SELECT * FROM instruments WHERE UPPER(trading_symbol) LIKE :prefixLike LIMIT 5")
    suspend fun findCrossSegmentInstruments(prefixLike: String): List<InstrumentEntity>

    @RawQuery
    suspend fun searchInstrumentsRaw(query: SupportSQLiteQuery): List<InstrumentEntity>

    @Query(
        "SELECT * FROM instruments WHERE UPPER(exchange_segment) IN (:exchanges) " +
            "AND UPPER(instrument_type) IN (:instTypes) AND UPPER(trading_symbol) LIKE :prefixLike"
    )
    suspend fun findInstrumentsForUnderlying(
        exchanges: List<String>,
        instTypes: List<String>,
        prefixLike: String
    ): List<InstrumentEntity>

    @Query(
        "SELECT * FROM instruments WHERE lot_size > 0 " +
            "AND NOT (UPPER(exchange_segment) = 'FYERS_MCX' AND lot_size <= 1.0) " +
            "AND (:exchangesEmpty = 1 OR UPPER(exchange_segment) IN (:exchanges)) " +
            "AND (UPPER(COALESCE(symbol, '')) = UPPER(:exactSymbol) OR UPPER(trading_symbol) LIKE :prefixLike) " +
            "ORDER BY CASE WHEN UPPER(exchange_segment) NOT LIKE 'FYERS%' THEN 0 ELSE 1 END, " +
            "CASE WHEN UPPER(COALESCE(symbol, '')) = UPPER(:exactSymbol) THEN 0 ELSE 1 END, updated_at DESC LIMIT 1"
    )
    suspend fun findBestLotSizeInInstruments(
        exchanges: List<String>,
        exchangesEmpty: Int,
        exactSymbol: String,
        prefixLike: String
    ): InstrumentEntity?

    // Cached dynamic lot sizes
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertInstrumentLotSizes(items: List<InstrumentLotSizeEntity>)

    @Query(
        "INSERT INTO instrument_lot_sizes(underlying, exchange_segment, lot_size, source, updated_at) " +
            "VALUES(:underlying, :exchangeSegment, :lotSize, :source, :updatedAt) " +
            "ON CONFLICT(underlying) DO UPDATE SET exchange_segment=excluded.exchange_segment, " +
            "lot_size=excluded.lot_size, source=excluded.source, updated_at=excluded.updated_at"
    )
    suspend fun upsertInstrumentLotSize(
        underlying: String,
        exchangeSegment: String,
        lotSize: Double,
        source: String,
        updatedAt: String
    )

    @Query("SELECT * FROM instrument_lot_sizes WHERE UPPER(underlying) = UPPER(:underlying) LIMIT 1")
    suspend fun getInstrumentLotSize(underlying: String): InstrumentLotSizeEntity?

    @Query("SELECT * FROM instrument_lot_sizes ORDER BY underlying ASC")
    suspend fun getAllInstrumentLotSizes(): List<InstrumentLotSizeEntity>

    @Query("DELETE FROM instrument_lot_sizes WHERE UPPER(exchange_segment) = 'FYERS_MCX' AND lot_size <= 1.0")
    suspend fun deleteInvalidFyersMcxLots(): Int

    @Query("DELETE FROM instrument_lot_sizes WHERE UPPER(underlying) IN ('LEAD','ALUMINIUM','ALUMINUM','ZINC') AND lot_size <= 50.0")
    suspend fun deletePoisonedMcxBaseMetalLots(): Int

    // Mappings
    @Query("SELECT * FROM instrument_mappings ORDER BY updated_at DESC")
    suspend fun getAllInstrumentMappings(): List<InstrumentMappingEntity>

    @Query("SELECT * FROM instrument_mappings WHERE lookup_key = :lookupKey LIMIT 1")
    suspend fun getInstrumentMapping(lookupKey: String): InstrumentMappingEntity?

    @Query(
        "INSERT INTO instrument_mappings(lookup_key, instrument_token, exchange_segment, note, updated_at) " +
            "VALUES(:lookupKey, :token, :exchange, :note, :updatedAt) " +
            "ON CONFLICT(lookup_key) DO UPDATE SET instrument_token=excluded.instrument_token, " +
            "exchange_segment=excluded.exchange_segment, note=excluded.note, updated_at=excluded.updated_at"
    )
    suspend fun upsertInstrumentMapping(lookupKey: String, token: String, exchange: String, note: String?, updatedAt: String)

    // API usage & health log
    @Insert
    suspend fun insertApiRequestLog(log: ApiRequestLogEntity): Long

    @Query("SELECT COALESCE(SUM(credits_used), 0) FROM api_request_log WHERE provider = :provider AND substr(requested_at, 1, 10) = :dayPrefix")
    suspend fun sumCreditsForDay(provider: String, dayPrefix: String): Double

    @Query("SELECT COALESCE(SUM(credits_used), 0) FROM api_request_log WHERE provider = :provider AND substr(requested_at, 1, 16) = :minutePrefix")
    suspend fun sumCreditsForMinute(provider: String, minutePrefix: String): Double

    @Query("SELECT COUNT(*) FROM api_request_log WHERE LOWER(provider) = LOWER(:provider) AND requested_at >= :sinceIso")
    suspend fun countProviderCallsSince(provider: String, sinceIso: String): Int

    @Query("SELECT * FROM api_request_log WHERE requested_at >= :sinceIso ORDER BY id DESC LIMIT :limit")
    suspend fun getApiLogsSince(sinceIso: String, limit: Int = 500): List<ApiRequestLogEntity>

    @Query("SELECT * FROM api_request_log WHERE status <> 'success' AND requested_at >= :sinceIso ORDER BY id DESC LIMIT :limit")
    suspend fun getApiErrorsSince(sinceIso: String, limit: Int = 50): List<ApiRequestLogEntity>

    @Query("DELETE FROM api_request_log WHERE id NOT IN (SELECT id FROM api_request_log ORDER BY id DESC LIMIT :keepCount)")
    suspend fun pruneOldApiRequestLogs(keepCount: Int = 1000): Int
}

@Dao
interface VerificationDao {

    @Query("SELECT * FROM verification_schedules WHERE signal_id = :signalId LIMIT 1")
    suspend fun getScheduleForSignal(signalId: Long): VerificationScheduleEntity?

    @Query("DELETE FROM verification_schedules WHERE signal_id = :signalId")
    suspend fun deleteScheduleForSignal(signalId: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSchedule(schedule: VerificationScheduleEntity): Long

    @Query("UPDATE verification_schedules SET timeframe = :timeframe, updated_at = :updatedAt WHERE signal_id = :signalId")
    suspend fun updateScheduleTimeframe(signalId: Long, timeframe: String, updatedAt: String)

    @Query(
        "UPDATE verification_schedules SET signal_start_at = :startAt, first_scheduled_at = :firstAt, " +
            "next_scheduled_at = :nextAt, status = 'scheduled', updated_at = :updatedAt WHERE signal_id = :signalId"
    )
    suspend fun rescheduleSignal(signalId: Long, startAt: String, firstAt: String, nextAt: String, updatedAt: String)

    @Query(
        "UPDATE verification_schedules SET status = 'scheduled', next_scheduled_at = :nowIso, " +
            "last_result = 'Promoted to automatic self-monitoring', updated_at = :nowIso " +
            "WHERE status = 'manual_required' AND (expires_at IS NULL OR expires_at > :nowIso)"
    )
    suspend fun promoteManualRequiredToScheduled(nowIso: String): Int

    @Query(
        "UPDATE verification_schedules SET status = 'scheduled', locked_at = NULL, updated_at = :updatedAt " +
            "WHERE status = 'processing' AND (locked_at IS NULL OR locked_at < :staleBeforeIso)"
    )
    suspend fun recoverStaleProcessingLeases(staleBeforeIso: String, updatedAt: String): Int

    @Query("SELECT * FROM verification_schedules WHERE status = 'scheduled'")
    suspend fun getAllScheduled(): List<VerificationScheduleEntity>

    @Query(
        "UPDATE verification_schedules SET status = 'manual_required', next_scheduled_at = NULL, " +
            "locked_at = NULL, last_result = :lastResult, updated_at = :updatedAt WHERE id = :scheduleId"
    )
    suspend fun markScheduleManualRequired(scheduleId: Long, lastResult: String, updatedAt: String)

    @Query(
        "UPDATE verification_schedules SET signal_start_at = :startAt, first_scheduled_at = :firstAt, " +
            "next_scheduled_at = NULL, status = 'manual_required', locked_at = NULL, last_result = :lastResult, " +
            "updated_at = :updatedAt WHERE signal_id = :signalId"
    )
    suspend fun markSignalManualRequired(
        signalId: Long,
        startAt: String,
        firstAt: String,
        lastResult: String,
        updatedAt: String
    )

    @Query(
        "SELECT * FROM verification_schedules WHERE status = 'scheduled' AND next_scheduled_at <= :nowIso " +
            "AND (expires_at IS NULL OR expires_at > :nowIso) ORDER BY signal_start_at ASC, next_scheduled_at ASC LIMIT 75"
    )
    suspend fun getDueSchedules(nowIso: String): List<VerificationScheduleEntity>

    @Query(
        "SELECT MIN(next_scheduled_at) FROM verification_schedules WHERE status = 'scheduled' " +
            "AND next_scheduled_at IS NOT NULL AND (expires_at IS NULL OR expires_at > :nowIso)"
    )
    suspend fun getNextScheduledAt(nowIso: String): String?

    @Query(
        "SELECT COUNT(*) FROM verification_schedules WHERE status = 'scheduled' " +
            "AND (expires_at IS NULL OR expires_at > :nowIso)"
    )
    suspend fun countActiveScheduled(nowIso: String): Int

    @Query(
        "UPDATE verification_schedules SET next_scheduled_at = :nextAt, last_result = :lastResult, " +
            "locked_at = NULL, updated_at = :updatedAt WHERE id = :scheduleId AND status = 'scheduled'"
    )
    suspend fun deferScheduleNextRun(scheduleId: Long, nextAt: String, lastResult: String, updatedAt: String): Int

    @Query(
        "UPDATE verification_schedules SET status = 'processing', locked_at = :nowIso, updated_at = :nowIso " +
            "WHERE id = :scheduleId AND status = 'scheduled'"
    )
    suspend fun claimSchedule(scheduleId: Long, nowIso: String): Int

    @Query(
        "UPDATE verification_schedules SET status = :status, last_verified_at = :verifiedAt, " +
            "next_scheduled_at = :nextAt, last_result = :lastResult, locked_at = NULL, updated_at = :updatedAt WHERE id = :scheduleId"
    )
    suspend fun completeScheduleCycle(
        scheduleId: Long,
        status: String,
        verifiedAt: String,
        nextAt: String?,
        lastResult: String?,
        updatedAt: String
    )

    @Insert
    suspend fun insertVerificationRun(run: VerificationRunEntity): Long

    @Query(
        "UPDATE verification_runs SET finished_at = :finishedAt, status = 'complete', result = :result, " +
            "detail = :detail, candle_time = :candleTime WHERE id = :runId"
    )
    suspend fun finishVerificationRun(runId: Long, finishedAt: String, result: String?, detail: String?, candleTime: String?)

    @Query("SELECT * FROM verification_runs WHERE signal_id = :signalId ORDER BY id DESC LIMIT 100")
    suspend fun getVerificationRuns(signalId: Long): List<VerificationRunEntity>

    @Insert
    suspend fun insertSignalAnalysis(analysis: SignalAnalysisEntity): Long

    @Query(
        "INSERT INTO trade_results(signal_id, entry_hit_at, target_hit_at, stop_loss_hit_at, events_json, result, detail, " +
            "pnl_amount, pnl_currency, trades_count, legs_json, max_tp_hit, all_targets_hit, closed_by_sl_after_tp, " +
            "tp1_pnl_amount, tp2_pnl_amount, tp3_pnl_amount, highest_tp_pnl_amount, sl_pnl_amount, tp_levels_json, " +
            "closest_entry_price, closest_entry_time, closest_entry_gap, missed_tp_level, missed_outcome_time, updated_at) " +
            "VALUES(:signalId, :entryHitAt, :targetHitAt, :stopLossHitAt, :eventsJson, :result, :detail, " +
            ":pnlAmount, :pnlCurrency, :tradesCount, :legsJson, :maxTpHit, :allTargetsHit, :closedBySlAfterTp, " +
            ":tp1PnlAmount, :tp2PnlAmount, :tp3PnlAmount, :highestTpPnlAmount, :slPnlAmount, :tpLevelsJson, " +
            ":closestEntryPrice, :closestEntryTime, :closestEntryGap, :missedTpLevel, :missedOutcomeTime, :updatedAt) " +
            "ON CONFLICT(signal_id) DO UPDATE SET entry_hit_at=excluded.entry_hit_at, target_hit_at=excluded.target_hit_at, " +
            "stop_loss_hit_at=excluded.stop_loss_hit_at, events_json=excluded.events_json, result=excluded.result, detail=excluded.detail, " +
            "pnl_amount=excluded.pnl_amount, pnl_currency=excluded.pnl_currency, trades_count=excluded.trades_count, " +
            "legs_json=excluded.legs_json, max_tp_hit=excluded.max_tp_hit, all_targets_hit=excluded.all_targets_hit, " +
            "closed_by_sl_after_tp=excluded.closed_by_sl_after_tp, tp1_pnl_amount=excluded.tp1_pnl_amount, " +
            "tp2_pnl_amount=excluded.tp2_pnl_amount, tp3_pnl_amount=excluded.tp3_pnl_amount, " +
            "highest_tp_pnl_amount=excluded.highest_tp_pnl_amount, sl_pnl_amount=excluded.sl_pnl_amount, " +
            "tp_levels_json=excluded.tp_levels_json, closest_entry_price=excluded.closest_entry_price, " +
            "closest_entry_time=excluded.closest_entry_time, closest_entry_gap=excluded.closest_entry_gap, " +
            "missed_tp_level=excluded.missed_tp_level, missed_outcome_time=excluded.missed_outcome_time, updated_at=excluded.updated_at"
    )
    suspend fun upsertTradeResult(
        signalId: Long,
        entryHitAt: String?,
        targetHitAt: String?,
        stopLossHitAt: String?,
        eventsJson: String,
        result: String,
        detail: String?,
        pnlAmount: Double,
        pnlCurrency: String,
        tradesCount: Int,
        legsJson: String,
        maxTpHit: Int,
        allTargetsHit: Int,
        closedBySlAfterTp: Int,
        tp1PnlAmount: Double,
        tp2PnlAmount: Double,
        tp3PnlAmount: Double,
        highestTpPnlAmount: Double,
        slPnlAmount: Double,
        tpLevelsJson: String,
        updatedAt: String,
        closestEntryPrice: Double? = null,
        closestEntryTime: String? = null,
        closestEntryGap: Double? = null,
        missedTpLevel: Int? = null,
        missedOutcomeTime: String? = null
    )

    @Query("SELECT * FROM trade_results")
    suspend fun getAllTradeResults(): List<TradeResultEntity>

    @Query(
        "UPDATE trade_results SET pnl_amount = :pnlAmount, pnl_currency = :pnlCurrency, legs_json = :legsJson, " +
            "tp1_pnl_amount = :tp1PnlAmount, tp2_pnl_amount = :tp2PnlAmount, tp3_pnl_amount = :tp3PnlAmount, " +
            "highest_tp_pnl_amount = :highestTpPnlAmount, sl_pnl_amount = :slPnlAmount, tp_levels_json = :tpLevelsJson, " +
            "updated_at = :updatedAt WHERE signal_id = :signalId"
    )
    suspend fun updateTradeResultSizingPnl(
        signalId: Long,
        pnlAmount: Double,
        pnlCurrency: String,
        legsJson: String,
        tp1PnlAmount: Double,
        tp2PnlAmount: Double,
        tp3PnlAmount: Double,
        highestTpPnlAmount: Double,
        slPnlAmount: Double,
        tpLevelsJson: String,
        updatedAt: String
    )
}

@Dao
interface ChannelGroupDao {

    @Query(
        "SELECT g.id, g.name, g.description, g.created_at, g.updated_at, " +
            "COUNT(m.channel_name) AS member_count " +
            "FROM channel_groups g " +
            "LEFT JOIN channel_group_members m ON m.group_id = g.id " +
            "GROUP BY g.id " +
            "ORDER BY LOWER(g.name) ASC, g.id ASC"
    )
    suspend fun getGroupSummaries(): List<ChannelGroupSummaryRow>

    @Query("SELECT * FROM channel_groups WHERE id = :id LIMIT 1")
    suspend fun getGroupById(id: Long): ChannelGroupEntity?

    @Query("SELECT * FROM channel_groups WHERE LOWER(TRIM(name)) = LOWER(TRIM(:name)) LIMIT 1")
    suspend fun getGroupByNameIgnoreCase(name: String): ChannelGroupEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertGroup(group: ChannelGroupEntity): Long

    @Query("UPDATE channel_groups SET name = :name, description = :description, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateGroup(id: Long, name: String, description: String?, updatedAt: String): Int

    @Query("UPDATE channel_groups SET updated_at = :updatedAt WHERE id = :id")
    suspend fun touchGroup(id: Long, updatedAt: String): Int

    @Query("DELETE FROM channel_groups WHERE id = :id")
    suspend fun deleteGroupById(id: Long): Int

    @Query("SELECT channel_name FROM channel_group_members WHERE group_id = :groupId ORDER BY LOWER(channel_name) ASC")
    suspend fun getGroupMemberNames(groupId: Long): List<String>

    @Query("SELECT * FROM channel_group_members ORDER BY group_id ASC, LOWER(channel_name) ASC")
    suspend fun getAllMemberships(): List<ChannelGroupMemberEntity>

    @Query("SELECT DISTINCT channel_name FROM channel_group_members WHERE TRIM(channel_name) <> '' ORDER BY LOWER(channel_name) ASC")
    suspend fun getDistinctAssignedChannelNames(): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMembers(members: List<ChannelGroupMemberEntity>)

    @Query("DELETE FROM channel_group_members WHERE group_id = :groupId AND LOWER(TRIM(channel_name)) IN (:normalizedChannels)")
    suspend fun deleteMembersByNormalizedNames(groupId: Long, normalizedChannels: List<String>): Int

    @Query("DELETE FROM channel_group_members WHERE group_id = :groupId")
    suspend fun clearGroupMembers(groupId: Long): Int
}

@Dao
interface SignalFormatTemplateDao {
    @Query("SELECT * FROM signal_format_templates ORDER BY enabled DESC, CASE scope WHEN 'channel' THEN 0 WHEN 'category' THEN 1 ELSE 2 END ASC, priority DESC, match_count DESC, id DESC")
    suspend fun getAllTemplates(): List<SignalFormatTemplateEntity>

    @Query("SELECT * FROM signal_format_templates WHERE enabled = 1 ORDER BY CASE scope WHEN 'channel' THEN 0 WHEN 'category' THEN 1 ELSE 2 END ASC, priority DESC, match_count DESC, id DESC")
    suspend fun getEnabledTemplates(): List<SignalFormatTemplateEntity>

    @Query("SELECT * FROM signal_format_templates WHERE id = :id LIMIT 1")
    suspend fun getTemplateById(id: Long): SignalFormatTemplateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTemplate(entity: SignalFormatTemplateEntity): Long

    @Update
    suspend fun updateTemplate(entity: SignalFormatTemplateEntity): Int

    @Query("UPDATE signal_format_templates SET enabled = :enabled, updated_at = :updatedAt WHERE id = :id")
    suspend fun setTemplateEnabled(id: Long, enabled: Int, updatedAt: String): Int

    @Query("UPDATE signal_format_templates SET match_count = match_count + 1, last_matched_at = :matchedAt WHERE id = :id")
    suspend fun incrementMatchCount(id: Long, matchedAt: String): Int

    @Query("DELETE FROM signal_format_templates WHERE id = :id")
    suspend fun deleteTemplateById(id: Long): Int
}

@Dao
interface PlaygroundDao {

    @Query("SELECT * FROM signal_excursion_cache WHERE signal_id = :signalId LIMIT 1")
    suspend fun getExcursionBySignalId(signalId: Long): SignalExcursionCacheEntity?

    @Query("SELECT * FROM signal_excursion_cache ORDER BY signal_time ASC")
    suspend fun getAllExcursions(): List<SignalExcursionCacheEntity>

    @Query(
        "SELECT * FROM signal_excursion_cache " +
            "WHERE (:category = '' OR LOWER(category) = LOWER(:category)) " +
            "AND (:symbol = '' OR UPPER(symbol) = UPPER(:symbol)) " +
            "AND (:channel = '' OR LOWER(channel) = LOWER(:channel)) " +
            "AND (:dateFrom = '' OR signal_time >= :dateFrom) " +
            "AND (:dateTo = '' OR signal_time <= :dateTo) " +
            "ORDER BY signal_time ASC"
    )
    suspend fun getFilteredExcursions(
        category: String = "",
        symbol: String = "",
        channel: String = "",
        dateFrom: String = "",
        dateTo: String = ""
    ): List<SignalExcursionCacheEntity>

    @Query("SELECT signal_id FROM signal_excursion_cache")
    suspend fun getCachedSignalIds(): List<Long>

    @Query("SELECT COUNT(*) FROM signal_excursion_cache WHERE candle_count > 0")
    suspend fun countCachedWithCandles(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertExcursion(entity: SignalExcursionCacheEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertExcursions(entities: List<SignalExcursionCacheEntity>)

    @Query("DELETE FROM signal_excursion_cache WHERE signal_id = :signalId")
    suspend fun deleteExcursionBySignalId(signalId: Long): Int

    @Query("DELETE FROM signal_excursion_cache")
    suspend fun clearAllExcursions(): Int

    @Query("SELECT * FROM strategy_presets ORDER BY updated_at DESC, id DESC")
    suspend fun getAllPresets(): List<StrategyPresetEntity>

    @Query("SELECT * FROM strategy_presets ORDER BY updated_at DESC, id DESC")
    fun observeAllPresets(): kotlinx.coroutines.flow.Flow<List<StrategyPresetEntity>>

    @Query("SELECT * FROM strategy_presets WHERE id = :id LIMIT 1")
    suspend fun getPresetById(id: Long): StrategyPresetEntity?

    @Query("SELECT * FROM strategy_presets WHERE LOWER(TRIM(name)) = LOWER(TRIM(:name)) LIMIT 1")
    suspend fun getPresetByNameIgnoreCase(name: String): StrategyPresetEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPreset(entity: StrategyPresetEntity): Long

    @Query("DELETE FROM strategy_presets WHERE id = :id")
    suspend fun deletePresetById(id: Long): Int
}


