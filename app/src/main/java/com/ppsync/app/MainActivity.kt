package com.ppsync.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.text.DateFormat
import java.util.Date
import androidx.core.net.toUri

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "pp_sync"
        private const val KEY_LAUNCH_HANDLED = "launch_handled"
    }

    private var launchHandled = false

    private val runner: SyncRunner
        get() = (application as PpSyncApplication).syncRunner

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchHandled = savedInstanceState?.getBoolean(KEY_LAUNCH_HANDLED, false) ?: false

        if (!launchHandled) {
            launchHandled = true
            Log.i(TAG, "MainActivity.onCreate fresh launch")
            if (runner.state.value.pairing.isConfigured) {
                runner.requestSync("launch")
            }
        }

        setContent {
            MaterialTheme {
                PpSyncScreen(runner = runner)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.i(TAG, "MainActivity.onNewIntent launch")
        if (runner.state.value.pairing.isConfigured) {
            runner.requestSync("new_intent")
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PpSyncScreen(runner: SyncRunner) {
    val state by runner.state.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var showSetup by remember(state.pairing.isConfigured) {
        mutableStateOf(!state.pairing.isConfigured)
    }
    var ssid by remember(state.pairing.officeSsid) { mutableStateOf(state.pairing.officeSsid) }
    var host by remember(state.pairing.host) { mutableStateOf(state.pairing.host) }
    var portText by remember(state.pairing.port) { mutableStateOf(state.pairing.port.toString()) }
    var sshUser by remember(state.pairing.inboxUser) { mutableStateOf(state.pairing.inboxUser) }
    var hostPubKey by remember(state.pairing.hostPubKey) { mutableStateOf(state.pairing.hostPubKey) }
    var setupFeedback by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        runner.refreshPermissionsState()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("pp_sync") },
                actions = {
                    TextButton(onClick = { showSetup = !showSetup }) {
                        Text(if (showSetup) "Status" else "Setup")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.notificationSuppressed) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Notifications are disabled. Sync runs will still execute, but results will only appear here and in the run log.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Inbox Push", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Source: Documents/Inbox",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = "Status: ${state.statusMessage}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val lastSuccess = state.runLog.lastSuccessInboxEpochMs?.let {
                            DateFormat.getDateTimeInstance().format(Date(it))
                        } ?: "Never"
                        Text(
                            text = "Last successful sync: $lastSuccess",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { runner.requestSync("manual") },
                                enabled = !state.isRunning && state.pairing.isConfigured,
                            ) {
                                Text(if (state.isRunning) "Syncing..." else "Sync now / Retry")
                            }
                            OutlinedButton(onClick = { runner.probeNativeBinaries() }) {
                                Text("Check Binaries")
                            }
                        }
                    }
                }
            }

            if (state.binaryProbes.isNotEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("Native Binary Check", style = MaterialTheme.typography.titleSmall)
                            state.binaryProbes.forEach { probe ->
                                Text(
                                    text = "${probe.name}: exit=${probe.exitCode} (${probe.path})",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            }

            if (showSetup) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("Pairing & Permissions", style = MaterialTheme.typography.titleMedium)

                            val hasStorage = Environment.isExternalStorageManager()
                            val hasLocation = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.ACCESS_FINE_LOCATION,
                            ) == PackageManager.PERMISSION_GRANTED

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        val intent = Intent(
                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            "package:${context.packageName}".toUri(),
                                        )
                                        context.startActivity(intent)
                                    },
                                ) {
                                    Text(if (hasStorage) "Storage OK" else "Grant All-Files")
                                }
                                OutlinedButton(
                                    onClick = {
                                        val perms = buildList {
                                            add(Manifest.permission.ACCESS_FINE_LOCATION)
                                            add(Manifest.permission.ACCESS_COARSE_LOCATION)
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                add(Manifest.permission.POST_NOTIFICATIONS)
                                            }
                                        }.toTypedArray()
                                        permissionLauncher.launch(perms)
                                    },
                                ) {
                                    Text(if (hasLocation) "Permissions OK" else "Grant Location/Notif")
                                }
                            }

                            OutlinedTextField(
                                value = ssid,
                                onValueChange = { ssid = it },
                                label = { Text("Office Wi-Fi SSID") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = host,
                                onValueChange = { host = it },
                                label = { Text("Workstation Host / IP") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = sshUser,
                                    onValueChange = { sshUser = it },
                                    label = { Text("SSH User") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = portText,
                                    onValueChange = { portText = it },
                                    label = { Text("Port") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(0.5f),
                                )
                            }
                            OutlinedTextField(
                                value = hostPubKey,
                                onValueChange = { hostPubKey = it },
                                label = { Text("Workstation SSH Host Public Key") },
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        val res = runner.generateInboxKeyPair()
                                        setupFeedback = res.fold(
                                            onSuccess = { "Generated Ed25519 keypair" },
                                            onFailure = { "Keygen failed: ${it.message}" },
                                        )
                                    },
                                ) {
                                    Text("Generate Key")
                                }
                                if (state.inboxPublicKey.isNotBlank()) {
                                    OutlinedButton(
                                        onClick = {
                                            clipboard.setText(AnnotatedString(state.inboxPublicKey))
                                            setupFeedback = "Copied public key to clipboard"
                                        },
                                    ) {
                                        Text("Copy Public Key")
                                    }
                                }
                            }

                            if (state.inboxPublicKey.isNotBlank()) {
                                Text(
                                    text = state.inboxPublicKey,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }

                            Button(
                                onClick = {
                                    val port = portText.toIntOrNull() ?: 22
                                    runner.savePairing(
                                        state.pairing.copy(
                                            officeSsid = ssid,
                                            host = host,
                                            port = port,
                                            inboxUser = sshUser,
                                            hostPubKey = hostPubKey,
                                        ),
                                    )
                                    setupFeedback = "Saved pairing configuration"
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Save Pairing")
                            }

                            setupFeedback?.let { msg ->
                                Text(msg, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }

            item {
                Text("Recent Runs", style = MaterialTheme.typography.titleMedium)
            }

            if (state.runLog.runs.isEmpty()) {
                item {
                    Text("No runs recorded yet.", style = MaterialTheme.typography.bodySmall)
                }
            } else {
                items(state.runLog.runs, key = { it.runId }) { run ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            val time = DateFormat.getDateTimeInstance().format(Date(run.startedAtEpochMs))
                            Text(
                                text = "${run.direction} • ${run.outcome?.name ?: "RUNNING"}",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = "$time (id=${run.runId}, exit=${run.exitCode ?: "-"})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            run.blockedReason?.let { reason ->
                                Text(
                                    text = reason,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}
