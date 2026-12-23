package com.example.data.repository

import com.example.domain.model.AppEvent
import com.example.domain.model.BatchProgressState
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

class EventBus {
    private val _events = MutableSharedFlow<AppEvent>(extraBufferCapacity = 512)
    val events: SharedFlow<AppEvent> = _events.asSharedFlow()

    private val _batchProgress = MutableStateFlow(BatchProgressState())
    val batchProgress: StateFlow<BatchProgressState> = _batchProgress.asStateFlow()

    private val _mutationVersion = AtomicLong(0L)
    val mutationVersion: Long
        get() = _mutationVersion.get()

    private val _inboxVersion = AtomicLong(0L)
    val inboxVersion: Long
        get() = _inboxVersion.get()

    private val _apiHealthVersion = AtomicLong(0L)
    val apiHealthVersion: Long
        get() = _apiHealthVersion.get()

    fun bumpMutationVersion(): Long {
        _inboxVersion.incrementAndGet()
        _apiHealthVersion.incrementAndGet()
        return _mutationVersion.incrementAndGet()
    }

    fun bumpApiHealthVersion(): Long = _apiHealthVersion.incrementAndGet()

    fun emit(event: AppEvent) {
        if (event.type != "batch.progress" && event.type != "api.health.changed") {
            _mutationVersion.incrementAndGet()
        }
        if (event.type == "signal.changed" || event.type == "sync.completed") {
            _inboxVersion.incrementAndGet()
        }
        if (event.type == "api.health.changed" || event.type == "sync.completed") {
            _apiHealthVersion.incrementAndGet()
        }
        _events.tryEmit(event)
    }

    fun updateBatchProgress(state: BatchProgressState) {
        _batchProgress.value = state
        val payload = JSONObject().apply {
            put("active", state.active)
            put("action", state.action)
            put("job_id", state.jobId)
            put("completed", state.completed)
            put("total", state.total)
            put("signal_id", state.currentSignalId ?: JSONObject.NULL)
            put("symbol", state.symbol ?: JSONObject.NULL)
            put("phase", state.phase)
            put("message", state.message)
        }
        emit(
            AppEvent(
                type = "batch.progress",
                entityId = state.currentSignalId,
                status = state.action.ifBlank { state.phase },
                detail = payload.toString(),
                timestamp = state.updatedAt
            )
        )
    }
}
