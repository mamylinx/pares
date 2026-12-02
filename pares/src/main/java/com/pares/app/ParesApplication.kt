package com.pares.app

import android.app.Application
import com.pares.app.sync.PairingOperations
import com.pares.app.sync.SyncRunner

class ParesApplication : Application() {
    val syncRunner: SyncRunner by lazy { SyncRunner(this) }

    internal val pairingOperations: PairingOperations
        get() = syncRunner.pairingOperations

    override fun onCreate() {
        super.onCreate()
        syncRunner.markUnfinishedRunsInterrupted()
    }
}
