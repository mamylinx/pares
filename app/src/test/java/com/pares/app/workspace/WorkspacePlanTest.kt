package com.pares.app.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePlanTest {
    @Test
    fun `one-sided file becomes a copy from its device`() {
        val plan = workspacePlan(
            android = mapOf("notes.txt" to "f:aaa"),
            linux = emptyMap(),
            baseline = emptyMap(),
        )
        assertEquals(emptyList<WorkspaceReview>(), plan.reviews)
        assertEquals(listOf(WorkspaceCopy("notes.txt", WorkspaceSide.ANDROID, "f:aaa", null)), plan.copies)
    }

    @Test
    fun `identical files become common`() {
        val plan = workspacePlan(
            android = mapOf("notes.txt" to "f:aaa"),
            linux = mapOf("notes.txt" to "f:aaa"),
            baseline = emptyMap(),
        )
        assertEquals("f:aaa", plan.common["notes.txt"])
        assertTrue(plan.copies.isEmpty())
        assertTrue(plan.reviews.isEmpty())
    }

    @Test
    fun `diverging edits need review`() {
        val plan = workspacePlan(
            android = mapOf("notes.txt" to "f:aaa"),
            linux = mapOf("notes.txt" to "f:bbb"),
            baseline = mapOf("notes.txt" to "f:old"),
        )
        assertEquals(1, plan.reviews.size)
        assertEquals("notes.txt", plan.reviews.single().path)
        assertTrue(plan.copies.isEmpty())
    }

    @Test
    fun `an edit propagates when the other side still matches the baseline`() {
        val plan = workspacePlan(
            android = mapOf("notes.txt" to "f:new"),
            linux = mapOf("notes.txt" to "f:old"),
            baseline = mapOf("notes.txt" to "f:old"),
        )
        assertEquals(listOf(WorkspaceCopy("notes.txt", WorkspaceSide.ANDROID, "f:new", "f:old")), plan.copies)
    }

    @Test
    fun `deleting on both sides removes the baseline entry`() {
        val plan = workspacePlan(
            android = emptyMap(),
            linux = emptyMap(),
            baseline = mapOf("gone.txt" to "f:old"),
        )
        assertFalse(plan.common.containsKey("gone.txt"))
        assertTrue(plan.copies.isEmpty())
        assertTrue(plan.reviews.isEmpty())
    }

    @Test
    fun `case-colliding names need review`() {
        val plan = workspacePlan(
            android = mapOf("Notes.txt" to "f:a"),
            linux = mapOf("notes.txt" to "f:b"),
            baseline = emptyMap(),
        )
        assertEquals(2, plan.reviews.size)
        assertTrue(plan.reviews.all { it.reason.startsWith("Name collides") })
    }
}
