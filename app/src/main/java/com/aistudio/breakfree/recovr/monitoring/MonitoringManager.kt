package com.aistudio.breakfree.recovr.monitoring

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks lightweight monitoring runtime state shared across the app.
 *
 * The old grace-period state machine was removed; explicit content is now hard-blocked
 * immediately by the accessibility service.
 */
object MonitoringManager {

    private val _isServiceConnected = MutableStateFlow(false)
    val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

    fun init(@Suppress("UNUSED_PARAMETER") context: Context) {
        // Kept for call-site compatibility; no persisted grace state to restore.
    }

    fun setServiceConnected(connected: Boolean) {
        _isServiceConnected.value = connected
    }
}
