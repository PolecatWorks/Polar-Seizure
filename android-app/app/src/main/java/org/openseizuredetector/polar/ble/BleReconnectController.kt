package org.openseizuredetector.polar.ble

/**
 * Lightweight cancellable handle returned by the scheduler abstraction so
 * [BleReconnectController] can be driven by Android's Handler in production
 * and by a deterministic virtual clock in JVM unit tests.
 */
fun interface CancellableTask {
    fun cancel()
}

/**
 * Coordinates automatic BLE reconnection, exponential backoff, hung-connection recovery,
 * Bluetooth radio power-cycle recovery, and silent/zombie stream stall recovery.
 *
 * Key safety invariants:
 * 1. Stopping a BLE scan (e.g. when initiating a connect or during scan error retry)
 *    never cancels the active reconnection window timeout or retry schedule.
 * 2. Starting monitoring with a remembered device always arms the reconnection timeout
 *    so a hung initial connect automatically retries.
 * 3. A periodic health watchdog guarantees that while monitoring is active:
 *    - If disconnected and no retry/window is scheduled, reconnection restarts automatically.
 *    - If connected but no ACC telemetry packets arrive for [streamStallTimeoutMs],
 *      it first restarts ACC streaming, and if still stalled, forces a clean disconnect
 *      and full BLE reconnect.
 */
class BleReconnectController(
    private val scheduleTask: (delayMs: Long, action: () -> Unit) -> CancellableTask,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onStartReconnectWindow: (rememberedDeviceId: String?, resetStaleGatt: Boolean) -> Unit,
    private val onStopActiveScan: () -> Unit,
    private val onRestartAccStream: (deviceId: String) -> Unit,
    private val onForceReconnectStalledDevice: (deviceId: String) -> Unit,
    private val onLog: (LogLevel, String) -> Unit,
    private val getRememberedDeviceId: () -> String?,
    val initialBackoffMs: Long = INITIAL_RECONNECT_INTERVAL_MS,
    val maxBackoffMs: Long = MAX_RECONNECT_INTERVAL_MS,
    val scanWindowDurationMs: Long = DISCONNECTED_SCAN_DURATION_MS,
    val healthCheckIntervalMs: Long = HEALTH_CHECK_INTERVAL_MS,
    val streamStallTimeoutMs: Long = STREAM_STALL_TIMEOUT_MS
) {
    companion object {
        const val INITIAL_RECONNECT_INTERVAL_MS = 5_000L
        const val MAX_RECONNECT_INTERVAL_MS = 60_000L
        const val DISCONNECTED_SCAN_DURATION_MS = 20_000L
        const val HEALTH_CHECK_INTERVAL_MS = 15_000L
        const val STREAM_STALL_TIMEOUT_MS = 30_000L
        const val BLE_POWER_RESTORE_DELAY_MS = 1_000L
        const val FORCED_RECONNECT_SETTLE_DELAY_MS = 2_000L
    }

    private var isMonitoringActive: Boolean = false
    private var isBlePoweredOn: Boolean = true
    private var connectedDeviceId: String? = null
    private var isConnecting: Boolean = false
    private var hadTimedOutConnectAttempt: Boolean = false
    private var currentBackoffMs: Long = initialBackoffMs

    private var connectedAtMs: Long = 0L
    private var lastPacketAtMs: Long = 0L
    private var lastStreamRecoveryAtMs: Long = 0L
    private var streamRecoveryAttempts: Int = 0

    private var pendingReconnectTask: CancellableTask? = null
    private var activeWindowTimeoutTask: CancellableTask? = null
    private var healthCheckTask: CancellableTask? = null

    fun isConnectingInProgress(): Boolean = isConnecting

    fun isMonitoring(): Boolean = isMonitoringActive

    fun currentBackoffIntervalMs(): Long = currentBackoffMs

    fun startMonitoring() {
        isMonitoringActive = true
        ensureHealthCheckRunning()
        if (connectedDeviceId == null) {
            triggerImmediateReconnect(resetBackoff = true)
        }
    }

    fun stopMonitoring() {
        isMonitoringActive = false
        cancelPendingReconnect()
        cancelActiveWindowTimeout()
        healthCheckTask?.cancel()
        healthCheckTask = null
        connectedDeviceId = null
        isConnecting = false
        hadTimedOutConnectAttempt = false
        currentBackoffMs = initialBackoffMs
        streamRecoveryAttempts = 0
    }

    fun onDeviceConnecting(deviceId: String) {
        isConnecting = true
        // Ensure a hung connection attempt (even from manual tap) cannot stall forever
        if (isMonitoringActive && connectedDeviceId == null && activeWindowTimeoutTask == null) {
            armWindowTimeout()
        }
    }

    fun onDeviceConnected(deviceId: String) {
        val now = nowMs()
        connectedDeviceId = deviceId
        isConnecting = false
        hadTimedOutConnectAttempt = false
        currentBackoffMs = initialBackoffMs
        connectedAtMs = now
        lastPacketAtMs = now
        lastStreamRecoveryAtMs = 0L
        streamRecoveryAttempts = 0
        cancelPendingReconnect()
        cancelActiveWindowTimeout()
        if (isMonitoringActive) {
            ensureHealthCheckRunning()
        }
    }

    fun onDeviceDisconnected() {
        connectedDeviceId = null
        isConnecting = false
        streamRecoveryAttempts = 0
        lastStreamRecoveryAtMs = 0L
        cancelActiveWindowTimeout()
        if (isMonitoringActive) {
            currentBackoffMs = initialBackoffMs
            scheduleNextReconnect(currentBackoffMs)
            ensureHealthCheckRunning()
        }
    }

    fun onPacketReceived() {
        lastPacketAtMs = nowMs()
        streamRecoveryAttempts = 0
    }

    fun onBlePowerStateChanged(powered: Boolean) {
        isBlePoweredOn = powered
        if (powered) {
            if (isMonitoringActive && connectedDeviceId == null) {
                onLog(
                    LogLevel.INFO,
                    "Bluetooth radio restored. Scheduling automatic reconnection in ${BLE_POWER_RESTORE_DELAY_MS / 1000}s..."
                )
                currentBackoffMs = initialBackoffMs
                cancelActiveWindowTimeout()
                scheduleNextReconnect(BLE_POWER_RESTORE_DELAY_MS)
            }
        } else {
            onLog(
                LogLevel.WARN,
                "Bluetooth radio turned OFF. Pausing active reconnection until Bluetooth is restored."
            )
            cancelPendingReconnect()
            cancelActiveWindowTimeout()
            isConnecting = false
        }
    }

    fun onAppForegrounded() {
        if (isMonitoringActive && connectedDeviceId == null && isBlePoweredOn && activeWindowTimeoutTask == null) {
            onLog(LogLevel.INFO, "App returned to foreground while disconnected. Triggering immediate reconnection check...")
            triggerImmediateReconnect(resetBackoff = true)
        }
    }

    fun triggerImmediateReconnect(resetBackoff: Boolean = true) {
        if (!isMonitoringActive || connectedDeviceId != null) return
        if (resetBackoff) {
            currentBackoffMs = initialBackoffMs
        }
        cancelPendingReconnect()
        cancelActiveWindowTimeout()
        executeReconnectWindow()
    }

    private fun executeReconnectWindow() {
        if (!isMonitoringActive || connectedDeviceId != null) return
        cancelPendingReconnect()
        cancelActiveWindowTimeout()

        if (!isBlePoweredOn) {
            onLog(LogLevel.WARN, "Bluetooth radio is OFF; deferring reconnection attempt.")
            scheduleNextReconnect(maxBackoffMs)
            return
        }

        val rememberedId = getRememberedDeviceId()
        val resetStaleGatt = hadTimedOutConnectAttempt
        hadTimedOutConnectAttempt = false

        onLog(
            LogLevel.INFO,
            "Initiating ${scanWindowDurationMs / 1000}s BLE reconnection window" +
                (if (!rememberedId.isNullOrEmpty()) " for remembered sensor $rememberedId" else "") +
                (if (resetStaleGatt) " (resetting stale GATT session)" else "") +
                "..."
        )

        // Arm timeout BEFORE invoking callback so synchronous state transitions never lose the watchdog.
        armWindowTimeout()
        onStartReconnectWindow(rememberedId, resetStaleGatt)
    }

    private fun armWindowTimeout() {
        cancelActiveWindowTimeout()
        activeWindowTimeoutTask = scheduleTask(scanWindowDurationMs) {
            onReconnectWindowTimedOut()
        }
    }

    private fun onReconnectWindowTimedOut() {
        activeWindowTimeoutTask = null
        if (!isMonitoringActive || connectedDeviceId != null) return

        onStopActiveScan()

        if (isConnecting) {
            isConnecting = false
            hadTimedOutConnectAttempt = true
            onLog(
                LogLevel.WARN,
                "BLE connection attempt timed out after ${scanWindowDurationMs / 1000}s. Will reset GATT session and retry."
            )
        }

        val nextDelayMs = currentBackoffMs
        currentBackoffMs = (currentBackoffMs * 2).coerceAtMost(maxBackoffMs)

        onLog(
            LogLevel.INFO,
            "Reconnection window (${scanWindowDurationMs / 1000}s) complete without connection. Scheduling next automatic retry in ${nextDelayMs / 1000}s..."
        )
        scheduleNextReconnect(nextDelayMs)
    }

    private fun scheduleNextReconnect(delayMs: Long) {
        cancelPendingReconnect()
        if (!isMonitoringActive || connectedDeviceId != null) return
        pendingReconnectTask = scheduleTask(delayMs) {
            pendingReconnectTask = null
            executeReconnectWindow()
        }
    }

    private fun ensureHealthCheckRunning() {
        if (healthCheckTask != null || !isMonitoringActive) return
        healthCheckTask = scheduleTask(healthCheckIntervalMs) {
            healthCheckTask = null
            runHealthCheck()
        }
    }

    private fun runHealthCheck() {
        if (!isMonitoringActive) return
        ensureHealthCheckRunning()

        val deviceId = connectedDeviceId
        if (deviceId == null) {
            // Fail-safe: ensure the reconnect loop can never silently go idle while disconnected
            if (isBlePoweredOn && pendingReconnectTask == null && activeWindowTimeoutTask == null) {
                onLog(
                    LogLevel.WARN,
                    "Connection watchdog detected idle reconnection loop while disconnected. Restarting automatic reconnection."
                )
                triggerImmediateReconnect(resetBackoff = false)
            }
            return
        }

        // Connected: verify telemetry packets are actually flowing (guards against silent / zombie BLE links)
        val now = nowMs()
        val referenceMs = maxOf(connectedAtMs, lastPacketAtMs, lastStreamRecoveryAtMs)
        val silentMs = now - referenceMs
        if (silentMs >= streamStallTimeoutMs) {
            if (streamRecoveryAttempts == 0) {
                streamRecoveryAttempts = 1
                lastStreamRecoveryAtMs = now
                onLog(
                    LogLevel.WARN,
                    "No ACC telemetry received from $deviceId for ${silentMs / 1000}s while connected. Attempting ACC stream restart..."
                )
                onRestartAccStream(deviceId)
            } else {
                onLog(
                    LogLevel.ERROR,
                    "ACC telemetry for $deviceId still stalled after stream restart (${silentMs / 1000}s silent). Forcing disconnect and automatic reconnect..."
                )
                streamRecoveryAttempts = 0
                connectedDeviceId = null
                isConnecting = false
                hadTimedOutConnectAttempt = true
                lastStreamRecoveryAtMs = 0L
                onForceReconnectStalledDevice(deviceId)
                currentBackoffMs = initialBackoffMs
                scheduleNextReconnect(FORCED_RECONNECT_SETTLE_DELAY_MS)
            }
        }
    }

    private fun cancelPendingReconnect() {
        pendingReconnectTask?.cancel()
        pendingReconnectTask = null
    }

    private fun cancelActiveWindowTimeout() {
        activeWindowTimeoutTask?.cancel()
        activeWindowTimeoutTask = null
    }
}
