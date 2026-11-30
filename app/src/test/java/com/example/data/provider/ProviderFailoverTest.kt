package com.example.data.provider

import com.example.data.local.InMemorySecretStore
import com.example.data.repository.ProviderFailoverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class ProviderFailoverTest {

    @Test
    fun twelveDataQuotaExceededFailsOverToBackupUntilUtcMidnight() {
        var now = Instant.parse("2026-11-24T10:00:00Z")
        val fm = ProviderFailoverManager(clock = { now })
        val secrets = mapOf(
            "api_key" to "primary-td-key",
            "backup_api_key" to "backup-td-key"
        )

        val configured = fm.twelveDataAccounts(secrets)
        assertEquals(2, configured.size)
        assertEquals(
            ProviderFailoverManager.SLOT_PRIMARY,
            fm.selectOrderedAccounts("twelve_data", configured) { it.slot }.first.first().slot
        )

        // Simulate primary hitting daily quota HTTP 429
        fm.recordSlotFailure("twelve_data", ProviderFailoverManager.SLOT_PRIMARY, "quota_exceeded", 429, "You have run out of API credits for the day.")
        assertTrue(fm.shouldFailover("quota_exceeded", 429))

        // Immediately after failure, only BACKUP should be eligible
        val (afterFail, err) = fm.selectOrderedAccounts("twelve_data", configured) { it.slot }
        assertNull(err)
        assertEquals(1, afterFail.size)
        assertEquals(ProviderFailoverManager.SLOT_BACKUP, afterFail.first().slot)

        val status = fm.getFailoverStatus("twelve_data", secrets)
        assertTrue(status.backupConfigured)
        assertEquals(ProviderFailoverManager.SLOT_BACKUP, status.activeSlot)

        // Still cooling down 5 hours later (15:00 UTC same day)
        now = now.plus(Duration.ofHours(5))
        assertEquals(
            listOf(ProviderFailoverManager.SLOT_BACKUP),
            fm.selectOrderedAccounts("twelve_data", configured) { it.slot }.first.map { it.slot }
        )

        // After UTC midnight reset (next day 00:01 UTC), PRIMARY is eligible and preferred again
        now = Instant.parse("2026-11-25T00:01:00Z")
        val (afterReset, _) = fm.selectOrderedAccounts("twelve_data", configured) { it.slot }
        assertEquals(listOf(ProviderFailoverManager.SLOT_PRIMARY, ProviderFailoverManager.SLOT_BACKUP), afterReset.map { it.slot })
        assertEquals(ProviderFailoverManager.SLOT_PRIMARY, fm.getFailoverStatus("twelve_data", secrets).activeSlot)
    }

    @Test
    fun twelveDataMinuteRateLimitRecoversAfter65Seconds() {
        var now = Instant.parse("2026-11-24T10:00:00Z")
        val fm = ProviderFailoverManager(clock = { now })
        val secrets = mapOf("api_key" to "p-key", "backup_api_key" to "b-key")
        val configured = fm.twelveDataAccounts(secrets)

        fm.recordSlotFailure("twelve_data", ProviderFailoverManager.SLOT_PRIMARY, "rate_limited", 429, "8 credits per minute exceeded")
        assertEquals(
            listOf(ProviderFailoverManager.SLOT_BACKUP),
            fm.selectOrderedAccounts("twelve_data", configured) { it.slot }.first.map { it.slot }
        )

        now = now.plusSeconds(66)
        assertEquals(
            listOf(ProviderFailoverManager.SLOT_PRIMARY, ProviderFailoverManager.SLOT_BACKUP),
            fm.selectOrderedAccounts("twelve_data", configured) { it.slot }.first.map { it.slot }
        )
    }

    @Test
    fun angelOneAuthErrorFailsOverToBackupAndResetsOnCredentialSave() {
        var now = Instant.parse("2026-11-24T06:00:00Z")
        val fm = ProviderFailoverManager(clock = { now })
        val secrets = mapOf(
            "api_key" to "bad-key",
            "client_id" to "C1",
            "password" to "1234",
            "totp_secret" to "JBSWY3DPEHPK3PXP",
            "backup_api_key" to "good-backup-key",
            "backup_client_id" to "C2",
            "backup_password" to "5678",
            "backup_totp_secret" to "JBSWY3DPEHPK3PXP"
        )

        val configured = fm.angelOneAccounts(secrets)
        assertEquals(2, configured.size)
        assertTrue(fm.hasBackupCredentials("angel_one", secrets))

        fm.recordSlotFailure("angel_one", ProviderFailoverManager.SLOT_PRIMARY, "auth_error", 401, "Invalid API Key")
        val (available, err) = fm.selectOrderedAccounts("angel_one", configured) { it.slot }
        assertNull(err)
        assertEquals(1, available.size)
        assertEquals(ProviderFailoverManager.SLOT_BACKUP, available.first().slot)
        assertEquals("good-backup-key", available.first().apiKey)
        assertEquals("C2", available.first().clientId)

        // Saving updated credentials calls resetProvider -> PRIMARY is immediately available again
        fm.resetProvider("angel_one")
        val (afterSave, _) = fm.selectOrderedAccounts("angel_one", configured) { it.slot }
        assertEquals(listOf(ProviderFailoverManager.SLOT_PRIMARY, ProviderFailoverManager.SLOT_BACKUP), afterSave.map { it.slot })
    }

    @Test
    fun emptyForwardCooldownPreventsClosedMarketSpamAndClearsOnNewCandles() {
        var now = Instant.parse("2026-11-28T10:00:00Z")
        val fm = ProviderFailoverManager(clock = { now })

        assertFalse(fm.isForwardFetchCooledDown("twelve_data", "XAUUSD"))
        fm.markEmptyForwardFetch("twelve_data", "XAUUSD")
        assertTrue(fm.isForwardFetchCooledDown("twelve_data", "XAUUSD"))

        // Still cooling down at +3m, expires after +5m
        now = now.plus(Duration.ofMinutes(3))
        assertTrue(fm.isForwardFetchCooledDown("twelve_data", "XAUUSD"))
        now = now.plus(Duration.ofMinutes(3))
        assertFalse(fm.isForwardFetchCooledDown("twelve_data", "XAUUSD"))

        // New candle data clears cooldown immediately
        fm.markEmptyForwardFetch("twelve_data", "XAUUSD")
        fm.clearEmptyForwardFetch("twelve_data", "XAUUSD")
        assertFalse(fm.isForwardFetchCooledDown("twelve_data", "XAUUSD"))
    }

    @Test
    fun secretStoreRemovesOnlyBackupKeysLeavingPrimaryIntact() {
        val store = InMemorySecretStore()
        store.putProviderSecrets(
            "twelve_data",
            mapOf("api_key" to "primary-key", "backup_api_key" to "backup-key")
        )
        store.removeProviderSecretKeys("twelve_data", ProviderFailoverManager.TWELVE_DATA_BACKUP_KEYS)

        val remaining = store.getProviderSecrets("twelve_data")
        assertEquals("primary-key", remaining["api_key"])
        assertFalse(remaining.containsKey("backup_api_key"))
    }
}
