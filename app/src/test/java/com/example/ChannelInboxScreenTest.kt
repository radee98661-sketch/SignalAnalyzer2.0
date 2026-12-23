package com.example

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.domain.model.SourceNotificationRow
import com.example.ui.screens.ChannelInboxScreen
import com.example.ui.theme.SignalAnalyzerTheme
import com.example.ui.viewmodel.MainViewModel
import com.example.util.TimeUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChannelInboxScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `Channel Inbox renders channel directory, opens chat, expands stats heatmap, previews signal card, and jumps to signals`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val container = AppContainer(app, dbOverride = db, secretStoreOverride = InMemorySecretStore())
        val vm = MainViewModel(app, containerOverride = container)
        try {
            val nowIso = TimeUtils.utcNowIso()
            container.ingestionService.ingest(
                SourceNotificationRow(
                    receivedAt = nowIso,
                    notificationTime = nowIso,
                    sourceApp = "Telegram",
                    packageName = "org.telegram.messenger",
                    channel = "Alpha Forex VIP",
                    category = "Forex",
                    title = "Alpha Forex VIP",
                    message = "GOLD BUY NOW 2650\nSL 2640\nTP 2665",
                    notificationId = "inbox-test-1",
                    deliveryId = "inbox-test-1"
                )
            )
            container.ingestionService.ingest(
                SourceNotificationRow(
                    receivedAt = nowIso,
                    notificationTime = nowIso,
                    sourceApp = "Telegram",
                    packageName = "org.telegram.messenger",
                    channel = "MCX Prime Desk",
                    category = "MCX",
                    title = "MCX Prime Desk",
                    message = "CRUDEOIL SELL 6200 SL 6250 TP 6120",
                    notificationId = "inbox-test-2",
                    deliveryId = "inbox-test-2"
                )
            )

            var jumpedSignalId: Long? = null
            var jumpedChannel: String? = null
            composeRule.setContent {
                SignalAnalyzerTheme {
                    ChannelInboxScreen(
                        viewModel = vm,
                        onJumpToSignal = { sid, ch, cat ->
                            jumpedSignalId = sid
                            jumpedChannel = ch
                            vm.focusSignalInSignals(sid, ch, cat)
                        }
                    )
                }
            }

            // Wait for async ViewModel refreshInboxChannels to populate the directory
            composeRule.waitUntil(timeoutMillis = 8_000) {
                composeRule.onAllNodesWithTag("inbox_ch_Alpha Forex VIP").fetchSemanticsNodes().isNotEmpty()
            }

            // Category chip filtering hides non-matching channels
            composeRule.onNodeWithTag("inbox_cat_mcx").performClick()
            composeRule.waitForIdle()
            assertEquals("MCX", vm.inboxState.value.selectedCategory)
            assertTrue(vm.inboxState.value.filteredChannels.all { it.category == "MCX" })

            // Reset category filter back to All and open Alpha Forex VIP chat
            composeRule.onNodeWithTag("inbox_cat_all").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("inbox_ch_Alpha Forex VIP").performClick()

            composeRule.waitUntil(timeoutMillis = 8_000) {
                vm.inboxState.value.history?.messages?.isNotEmpty() == true
            }
            composeRule.onNodeWithTag("inbox_chat_pane").assertIsDisplayed()

            // Toggle Channel Stats + Day-Wise GitHub Heatmap panel
            composeRule.onNodeWithTag("inbox_stats_button").performClick()
            composeRule.waitUntil(timeoutMillis = 8_000) {
                composeRule.onAllNodesWithTag("inbox_stats_panel").fetchSemanticsNodes().isNotEmpty() &&
                    vm.inboxState.value.channelStats != null
            }
            composeRule.onNodeWithText("Day-Wise Win / Loss Heatmap").assertIsDisplayed()
            composeRule.waitForIdle()

            // Collapse stats panel before clicking message action buttons in the stream
            composeRule.onNodeWithTag("inbox_stats_button").performClick()
            composeRule.waitForIdle()

            val sigId = vm.inboxState.value.history?.messages?.firstNotNullOfOrNull { it.signalId }
            assertNotNull(sigId)

            // Open Inline/Modal Signal Card & Chart Preview
            composeRule.onNodeWithTag("inbox_preview_btn_$sigId").performClick()
            composeRule.waitUntil(timeoutMillis = 8_000) {
                vm.inboxState.value.previewSignal != null &&
                    composeRule.onAllNodesWithTag("inbox_preview_pane").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("inbox_preview_pane").assertIsDisplayed()

            // Verify Jump to Signals sets focusedSignalId and passes channel context
            composeRule.onNodeWithTag("inbox_preview_jump_btn").performClick()
            delay(100)
            assertEquals(sigId, jumpedSignalId)
            assertEquals("Alpha Forex VIP", jumpedChannel)
            assertEquals(sigId, vm.focusedSignalId.value)
            assertEquals("Alpha Forex VIP", vm.signalFilter.value.channel)
        } finally {
            db.close()
        }
    }
}
