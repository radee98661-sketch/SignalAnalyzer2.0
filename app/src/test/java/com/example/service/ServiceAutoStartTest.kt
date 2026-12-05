package com.example.service

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.SchemaVersionEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ServiceAutoStartTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `fresh initializeDefaults enables dedicated processing and lan dashboard on port 8765`(): Unit = runBlocking {
        db.initializeDefaults()
        val core = db.coreDao()
        assertEquals(4, core.getSchemaVersion())
        assertEquals("true", core.getSetting("dedicated_processing_enabled"))
        assertEquals("true", core.getSetting("lan_dashboard_enabled"))
        assertEquals("8765", core.getSetting("lan_port"))

        val (dedicated, lan, port) = SignalProcessingService.resolveDesiredConfig(db)
        assertTrue(dedicated)
        assertTrue(lan)
        assertEquals(8765, port)
    }

    @Test
    fun `upgrading from schema version 3 enables toggles once and preserves later user opt-out`(): Unit = runBlocking {
        val core = db.coreDao()
        val now = "2026-12-01T00:00:00Z"
        core.insertSchemaVersion(SchemaVersionEntity(3))
        core.upsertSetting(ApplicationSettingEntity("dedicated_processing_enabled", "false", now))
        core.upsertSetting(ApplicationSettingEntity("lan_dashboard_enabled", "false", now))

        db.initializeDefaults()
        assertEquals(4, core.getSchemaVersion())
        assertEquals("true", core.getSetting("dedicated_processing_enabled"))
        assertEquals("true", core.getSetting("lan_dashboard_enabled"))

        // Explicit user opt-out at schema v4 must persist across future initializeDefaults() calls
        core.upsertSetting(ApplicationSettingEntity("dedicated_processing_enabled", "false", now))
        core.upsertSetting(ApplicationSettingEntity("lan_dashboard_enabled", "false", now))
        db.initializeDefaults()
        assertEquals("false", core.getSetting("dedicated_processing_enabled"))
        assertEquals("false", core.getSetting("lan_dashboard_enabled"))
    }

    @Test
    fun `ensureRunningIfConfigured starts SignalProcessingService by default and skips when both disabled`(): Unit = runBlocking {
        db.initializeDefaults()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = shadowOf(app)
        shadowApp.clearStartedServices()

        val started = SignalProcessingService.ensureRunningIfConfigured(context, db)
        assertTrue(started)
        val startedIntent = shadowApp.nextStartedService
        assertNotNull(startedIntent)
        assertEquals(SignalProcessingService.ACTION_START, startedIntent.action)
        assertTrue(startedIntent.getBooleanExtra(SignalProcessingService.EXTRA_DEDICATED, false))
        assertTrue(startedIntent.getBooleanExtra(SignalProcessingService.EXTRA_LAN_ENABLED, false))
        assertEquals(8765, startedIntent.getIntExtra(SignalProcessingService.EXTRA_PORT, -1))

        // When both toggles are disabled, ensureRunningIfConfigured does not start the service
        shadowApp.clearStartedServices()
        val now = "2026-12-03T09:00:00Z"
        db.coreDao().upsertSetting(ApplicationSettingEntity("dedicated_processing_enabled", "false", now))
        db.coreDao().upsertSetting(ApplicationSettingEntity("lan_dashboard_enabled", "false", now))
        val startedWhenDisabled = SignalProcessingService.ensureRunningIfConfigured(context, db)
        assertFalse(startedWhenDisabled)
        assertEquals(null, shadowApp.nextStartedService)
    }
}
