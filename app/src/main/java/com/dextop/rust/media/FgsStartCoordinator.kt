package com.dextop.rust.media

/**
 * Coordinates startForegroundService() and stopService() calls so a service is
 * never cancelled via stopService() before onStartCommand() satisfies the
 * Android 12+ startForeground() contract (which otherwise throws
 * ForegroundServiceDidNotStartInTimeException).
 */
internal class FgsStartCoordinator {
    enum class StopAction { NONE, DEFER_STOP, STOP_NOW }

    private val lock = Any()
    private var awaitingForegroundStart = false
    private var stopRequestedBeforeStart = false
    private var running = false

    fun isRunning(): Boolean = synchronized(lock) { running }

    fun markForegroundStartRequested() = synchronized(lock) {
        awaitingForegroundStart = true
        stopRequestedBeforeStart = false
    }

    fun onForegroundStartDispatchFailed() = synchronized(lock) {
        awaitingForegroundStart = false
        stopRequestedBeforeStart = false
    }

    /**
     * Marks that Service.startForeground() succeeded.
     * Returns true when a stop arrived while startup was in flight so the
     * service must shut down immediately after entering foreground.
     */
    fun onForegroundStarted(): Boolean = synchronized(lock) {
        awaitingForegroundStart = false
        running = true
        val shouldStop = stopRequestedBeforeStart
        stopRequestedBeforeStart = false
        shouldStop
    }

    fun onForegroundStartFailed() = synchronized(lock) {
        awaitingForegroundStart = false
        stopRequestedBeforeStart = false
        running = false
    }

    fun requestStop(): StopAction = synchronized(lock) {
        when {
            awaitingForegroundStart -> {
                stopRequestedBeforeStart = true
                StopAction.DEFER_STOP
            }
            running -> StopAction.STOP_NOW
            else -> StopAction.NONE
        }
    }

    fun onDestroyed() = synchronized(lock) {
        awaitingForegroundStart = false
        stopRequestedBeforeStart = false
        running = false
    }
}
