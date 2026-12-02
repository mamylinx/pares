package com.pares.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncStatusTest {
    @Test
    fun `active statuses are the ones that block another run`() {
        assertFalse(SyncStatus.Idle.isActive)
        assertTrue(SyncStatus.Preparing.isActive)
        assertTrue(SyncStatus.Transferring.isActive)
        assertTrue(SyncStatus.Reconnecting("10.0.0.2").isActive)
        assertFalse(SyncStatus.Synced.isActive)
        assertFalse(SyncStatus.Blocked("offline").isActive)
    }

    @Test
    fun `blocked and review statuses render stable messages`() {
        assertEquals("Blocked: No active Wi-Fi connection", SyncStatus.Blocked("No active Wi-Fi connection").displayMessage)
        assertEquals("2 items need review", SyncStatus.NeedsReview(2).displayMessage)
        assertEquals("Shared folder is synced", SyncStatus.Synced.displayMessage)
        assertEquals("Stopped retrying the interrupted transfer", SyncStatus.RecoveryStopped.displayMessage)
    }
}
