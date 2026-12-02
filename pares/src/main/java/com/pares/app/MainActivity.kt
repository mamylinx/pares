package com.pares.app

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.pares.app.sync.SyncRunner
import com.pares.app.sync.SyncTrigger
import com.pares.app.ui.ParesScreen
import com.pares.app.ui.ParesTheme
import com.pares.app.ui.SetupViewModel

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "pares"
        private const val KEY_LAUNCH_HANDLED = "launch_handled"
    }

    private var launchHandled = false

    private val runner: SyncRunner
        get() = (application as ParesApplication).syncRunner

    private val setup by lazy {
        ViewModelProvider(
            this,
            viewModelFactory { initializer { SetupViewModel((application as ParesApplication).pairingOperations) } },
        ).get(SetupViewModel::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchHandled = savedInstanceState?.getBoolean(KEY_LAUNCH_HANDLED, false) ?: false

        if (!launchHandled) {
            launchHandled = true
            Log.i(TAG, "MainActivity.onCreate fresh launch")
            if (runner.state.value.pairing.isConfigured) {
                runner.requestSync(SyncTrigger.LAUNCH)
            }
        }

        enableEdgeToEdge()
        setContent {
            ParesTheme {
                ParesScreen(runner = runner, setup = setup)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.i(TAG, "MainActivity.onNewIntent launch")
        if (runner.state.value.pairing.isConfigured) {
            runner.requestSync(SyncTrigger.NEW_INTENT)
        }
    }

    override fun onResume() {
        super.onResume()
        runner.refreshPermissionsState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCH_HANDLED, launchHandled)
    }
}
