package com.pares.app.sync

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the single "one operation at a time" protocol and the lock that keeps
 * pairing/known-hosts writes consistent with a running transfer.
 */
internal class OperationGate {
    private val lock = Any()
    private val active = AtomicBoolean(false)

    fun <T> locked(block: () -> T): T = synchronized(lock, block)

    fun tryAcquire(): Boolean = synchronized(lock) { active.compareAndSet(false, true) }

    fun release() {
        active.set(false)
    }

    fun isActive(): Boolean = active.get()

    fun requireIdle(message: String) {
        check(!isActive()) { message }
    }
}
