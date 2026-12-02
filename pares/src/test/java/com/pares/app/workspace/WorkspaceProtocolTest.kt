package com.pares.app.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceProtocolTest {
    @Test
    fun `inventory limits match the Linux receiver`() {
        // Keep in sync with linux/internal/pares/filesystem.go.
        assertEquals(64, WorkspaceFilesystem.MAX_INVENTORY_DEPTH)
        assertEquals(10_000, WorkspaceFilesystem.MAX_INVENTORY_ENTRIES)
    }

    @Test
    fun `valid names are accepted`() {
        assertTrue(workspaceName("report.txt"))
        assertTrue(workspaceName("folder name"))
        assertTrue(workspaceName("réunion.md"))
    }

    @Test
    fun `unsafe names are rejected`() {
        assertFalse(workspaceName(""))
        assertFalse(workspaceName("."))
        assertFalse(workspaceName(".."))
        assertFalse(workspaceName("trailing."))
        assertFalse(workspaceName("trailing "))
        assertFalse(workspaceName("with/slash"))
        assertFalse(workspaceName("with\\backslash"))
        assertFalse(workspaceName("nul\u0000byte"))
        assertFalse(workspaceName("x".repeat(256)))
        assertFalse(workspaceName(WORKSPACE_PARTIAL_DIR))
    }
}
