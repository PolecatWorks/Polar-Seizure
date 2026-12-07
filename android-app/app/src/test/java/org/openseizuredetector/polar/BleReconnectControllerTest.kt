package org.openseizuredetector.polar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openseizuredetector.polar.ble.BleReconnectController
import org.openseizuredetector.polar.ble.CancellableTask
import org.openseizuredetector.polar.ble.LogLevel

class BleReconnectControllerTest {

    private class VirtualScheduler {
        private data class ScheduledEntry(
            val id: Long,
            val runAtMs: Long,
            val action: () -> Unit,
            var cancelled: Boolean = false
        )

        var currentTimeMs: Long = 0L
            private set

        private var nextId: Long = 1L
        private val entries = mutableListOf<ScheduledEntry>()

        fun schedule(delayMs: Long, action: () -> Unit): CancellableTask {
            val entry = ScheduledEntry(nextId++, currentTimeMs + delayMs, action)
            entries.add(entry)
            return CancellableTask { entry.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            val targetTime = currentTimeMs + deltaMs
            while (true) {
                val next = entries
                    .filter { !it.cancelled && it.runAtMs <= targetTime }
                    .minWithOrNull(compareBy<ScheduledEntry> { it.runAtMs }.thenBy { it.id })
                    ?: break
                entries.remove(next)
                currentTimeMs = next.runAtMs
                if (!next.cancelled) {
                    next.action()
                }
            }
            currentTimeMs = targetTime
        }

        fun activeTaskCount(): Int = entries.count { !it.cancelled }
    }

    @Test
    fun startupWithRememberedDevice_retriesWithExponentialBackoffWhenConnectionFails() {
        val scheduler = VirtualScheduler()
        val windowStarts = mutableListOf<Pair<Long, Boolean>>()
        var stopScanCount = 0

        val controller = BleReconnectController(
            scheduleTask = scheduler::schedule,
            nowMs = { scheduler.currentTimeMs },
            onStartReconnectWindow = { _, resetStaleGatt ->
                windowStarts.add(scheduler.currentTimeMs to resetStaleGatt)
            },
            onStopActiveScan = { stopScanCount++ },
            onRestartAccStream = {},
            onForceReconnectStalledDevice = {},
            onLog = { _, _ -> },
            getRememberedDeviceId = { "A1B2C3D4" }
        )

        controller.startMonitoring()
        assertEquals(listOf(0L to false), windowStarts)

        // Window 1 runs for 20s -> times out at t=20s -> schedules retry in 5s (t=25s)
        scheduler.advanceBy(20_000L)
        assertEquals(1, stopScanCount)
        assertEquals(1, windowStarts.size)

        scheduler.advanceBy(5_000L)
        assertEquals(25_000L, windowStarts.last().first)

        // Window 2 times out at t=45s -> retry in 10s (t=55s)
        scheduler.advanceBy(30_000L)
        assertEquals(55_000L, windowStarts.last().first)

        // Window 3 times out at t=75s -> retry in 20s (t=95s)
        scheduler.advanceBy(40_000L)
        assertEquals(95_000L, windowStarts.last().first)

        // Window 4 times out at t=115s -> retry in 40s (t=155s)
        scheduler.advanceBy(60_000L)
        assertEquals(155_000L, windowStarts.last().first)

        // Window 5 times out at t=175s -> retry capped at 60s (t=235s)
        scheduler.advanceBy(80_000L)
        assertEquals(235_000L, windowStarts.last().first)

        // Window 6 times out at t=255s -> still capped at 60s (t=315s)
        scheduler.advanceBy(80_000L)
        assertEquals(315_000L, windowStarts.last().first)
    }

    @Test
    fun hungConnectAttempt_timesOutAndRequestsStaleGattResetOnNextRetry() {
        val scheduler = VirtualScheduler()
        val windowStarts = mutableListOf<Pair<String?, Boolean>>()

        val controller = BleReconnectController(
            scheduleTask = scheduler::schedule,
            nowMs = { scheduler.currentTimeMs },
            onStartReconnectWindow = { id, resetStaleGatt ->
                windowStarts.add(id to resetStaleGatt)
            },
            onStopActiveScan = {},
            onRestartAccStream = {},
            onForceReconnectStalledDevice = {},
            onLog = { _, _ -> },
            getRememberedDeviceId = { "POLAR123" }
        )

        controller.startMonitoring()
        assertEquals(1, windowStarts.size)
        assertFalse(windowStarts[0].second)

        // Simulate discovering device 3s into scan and starting a connect attempt that hangs
        scheduler.advanceBy(3_000L)
        controller.onDeviceConnecting("POLAR123")
        assertTrue(controller.isConnectingInProgress())

        // Remaining 17s of the 20s window elapse without deviceConnected firing
        scheduler.advanceBy(17_000L)
        assertFalse(controller.isConnectingInProgress())

        // 5s backoff elapses -> next reconnect window MUST request stale GATT reset
        scheduler.advanceBy(5_000L)
        assertEquals(2, windowStarts.size)
        assertEquals("POLAR123" to true, windowStarts[1])
    }

    @Test
    fun deviceConnected_cancelsRetriesAndResetsBackoffForFutureDisconnect() {
        val scheduler = VirtualScheduler()
        val windowStartTimes = mutableListOf<Long>()

        val controller = BleReconnectController(
            scheduleTask = scheduler::schedule,
            nowMs = { scheduler.currentTimeMs },
            onStartReconnectWindow = { _, _ -> windowStartTimes.add(scheduler.currentTimeMs) },
            onStopActiveScan = {},
            onRestartAccStream = {},
            onForceReconnectStalledDevice = {},
            onLog = { _, _ -> },
            getRememberedDeviceId = { "POLAR123" }
        )

        controller.startMonitoring()
        // Advance through 2 failed windows so backoff increases beyond 5s
        scheduler.advanceBy(55_000L)
        assertEquals(3, windowStartTimes.size)
        assertTrue(controller.currentBackoffIntervalMs() > 5_000L)

        // Device connects -> backoff resets to 5s and no more scan windows run while connected
        controller.onDeviceConnected("POLAR123")
        assertEquals(5_000L, controller.currentBackoffIntervalMs())

        // Simulate packets flowing for 2 minutes
        repeat(12) {
            scheduler.advanceBy(10_000L)
            controller.onPacketReceived()
        }
        assertEquals(3, windowStartTimes.size)

        // Unexpected disconnect -> retries after initial 5s backoff
        val disconnectTime = scheduler.currentTimeMs
        controller.onDeviceDisconnected()
        scheduler.advanceBy(5_000L)
        assertEquals(4, windowStartTimes.size)
        assertEquals(disconnectTime + 5_000L, windowStartTimes.last())
    }

    @Test
    fun blePowerCycleOffThenOn_pausesWhileOffAndReconnectsImmediatelyWhenOn() {
        val scheduler = VirtualScheduler()
        val windowStartTimes = mutableListOf<Long>()

        val controller = BleReconnectController(
            scheduleTask = scheduler::schedule,
            nowMs = { scheduler.currentTimeMs },
            onStartReconnectWindow = { _, _ -> windowStartTimes.add(scheduler.currentTimeMs) },
            onStopActiveScan = {},
            onRestartAccStream = {},
            onForceReconnectStalledDevice = {},
            onLog = { _, _ -> },
            getRememberedDeviceId = { "POLAR123" }
        )

        controller.startMonitoring()
        assertEquals(1, windowStartTimes.size)

        // Bluetooth turned OFF
        controller.onBlePowerStateChanged(false)
        scheduler.advanceBy(120_000L)
        // Should not have started any new reconnect windows while BT is OFF
        assertEquals(1, windowStartTimes.size)

        // Bluetooth turned back ON -> reconnects after 1s settle delay
        val restoreTime = scheduler.currentTimeMs
        controller.onBlePowerStateChanged(true)
        scheduler.advanceBy(1_000L)
        assertEquals(2, windowStartTimes.size)
        assertEquals(restoreTime + 1_000L, windowStartTimes.last())
    }

    @Test
    fun streamStallWhileConnected_restartsAccStreamFirstThenForcesFullReconnect() {
        val scheduler = VirtualScheduler()
        val restartedStreams = mutableListOf<String>()
        val forcedDisconnects = mutableListOf<String>()
        val windowStarts = mutableListOf<Pair<String?, Boolean>>()

        val controller = BleReconnectController(
            scheduleTask = scheduler::schedule,
            nowMs = { scheduler.currentTimeMs },
            onStartReconnectWindow = { id, resetGatt -> windowStarts.add(id to resetGatt) },
            onStopActiveScan = {},
            onRestartAccStream = { restartedStreams.add(it) },
            onForceReconnectStalledDevice = { forcedDisconnects.add(it) },
            onLog = { _, _ -> },
            getRememberedDeviceId = { "POLAR123" }
        )

        controller.startMonitoring()
        controller.onDeviceConnected("POLAR123")
        assertEquals(1, windowStarts.size)

        // Packets arrive for 10s, then stop silently (zombie BLE link)
        scheduler.advanceBy(10_000L)
        controller.onPacketReceived()

        // After 30s+ of silence (next health check at t=45s -> 35s silent), ACC stream restart is attempted
        scheduler.advanceBy(35_000L)
        assertEquals(listOf("POLAR123"), restartedStreams)
        assertTrue(forcedDisconnects.isEmpty())

        // Still no packets for another 30s (t=75s) -> forces full disconnect & reconnect
        scheduler.advanceBy(30_000L)
        assertEquals(listOf("POLAR123"), forcedDisconnects)

        // 2s settle delay elapses -> new reconnect window starts with resetStaleGatt = true
        scheduler.advanceBy(2_000L)
        assertEquals(2, windowStarts.size)
        assertEquals("POLAR123" to true, windowStarts.last())
    }

    @Test
    fun packetsFlowingNormally_neverTriggersStreamRecoveryOrDisconnect() {
        val scheduler = VirtualScheduler()
        var streamRestarts = 0
        var forcedDisconnects = 0

        val controller = BleReconnectController(
            scheduleTask = scheduler::schedule,
            nowMs = { scheduler.currentTimeMs },
            onStartReconnectWindow = { _, _ -> },
            onStopActiveScan = {},
            onRestartAccStream = { streamRestarts++ },
            onForceReconnectStalledDevice = { forcedDisconnects++ },
            onLog = { _, _ -> },
            getRememberedDeviceId = { "POLAR123" }
        )

        controller.startMonitoring()
        controller.onDeviceConnected("POLAR123")

        // Simulate 10 minutes of normal ACC telemetry every 5 seconds
        repeat(120) {
            scheduler.advanceBy(5_000L)
            controller.onPacketReceived()
        }

        assertEquals(0, streamRestarts)
        assertEquals(0, forcedDisconnects)
    }

    @Test
    fun stopMonitoring_cancelsAllPendingTasksAndStopsRetries() {
        val scheduler = VirtualScheduler()
        var windowStarts = 0

        val controller = BleReconnectController(
            scheduleTask = scheduler::schedule,
            nowMs = { scheduler.currentTimeMs },
            onStartReconnectWindow = { _, _ -> windowStarts++ },
            onStopActiveScan = {},
            onRestartAccStream = {},
            onForceReconnectStalledDevice = {},
            onLog = { _, _ -> },
            getRememberedDeviceId = { "POLAR123" }
        )

        controller.startMonitoring()
        assertEquals(1, windowStarts)

        controller.stopMonitoring()
        assertEquals(0, scheduler.activeTaskCount())

        scheduler.advanceBy(300_000L)
        assertEquals(1, windowStarts)
    }
}
