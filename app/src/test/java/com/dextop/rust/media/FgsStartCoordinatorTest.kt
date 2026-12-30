package com.dextop.rust.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FgsStartCoordinatorTest {

    @Test
    fun stopDuringInFlightStartIsDeferredUntilStartForegroundCompletes() {
        val c = FgsStartCoordinator()
        assertEquals(FgsStartCoordinator.StopAction.NONE, c.requestStop())

        c.markForegroundStartRequested()
        assertEquals(FgsStartCoordinator.StopAction.DEFER_STOP, c.requestStop())

        // onStartCommand finishes startForeground() and learns it must stop immediately.
        assertTrue(c.onForegroundStarted())
        assertTrue(c.isRunning())

        // Subsequent stop after foreground completed issues STOP_NOW.
        assertEquals(FgsStartCoordinator.StopAction.STOP_NOW, c.requestStop())

        c.onDestroyed()
        assertFalse(c.isRunning())
        assertEquals(FgsStartCoordinator.StopAction.NONE, c.requestStop())
    }

    @Test
    fun dispatchFailureAndStartFailureResetStateCleanly() {
        val c = FgsStartCoordinator()
        c.markForegroundStartRequested()
        c.onForegroundStartDispatchFailed()
        assertEquals(FgsStartCoordinator.StopAction.NONE, c.requestStop())

        c.markForegroundStartRequested()
        assertEquals(FgsStartCoordinator.StopAction.DEFER_STOP, c.requestStop())
        c.onForegroundStartFailed()
        assertFalse(c.isRunning())
        assertEquals(FgsStartCoordinator.StopAction.NONE, c.requestStop())
    }

    @Test
    fun normalStartThenStopWorksWithoutDeferring() {
        val c = FgsStartCoordinator()
        c.markForegroundStartRequested()
        assertFalse(c.onForegroundStarted())
        assertTrue(c.isRunning())
        assertEquals(FgsStartCoordinator.StopAction.STOP_NOW, c.requestStop())
    }
}
