package com.pares.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.pares.app.R
import com.pares.app.sync.LanDiscovery
import com.pares.app.sync.SyncRunner
import com.pares.app.workspace.WorkspaceFilesystem
import com.pares.app.workspace.WorkspaceReview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

@Composable
internal fun ParesScreen(runner: SyncRunner, setup: SetupViewModel) {
    val state by runner.state.collectAsState()
    val context = LocalContext.current

    var showSetup by rememberSaveable(state.pairing.isConfigured) {
        mutableStateOf(!state.pairing.isConfigured)
    }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    if (showInfo) ParesInfoDialog(onClose = { showInfo = false })
    val pending = state.pendingPairing
    val setupPairing = pending ?: state.pairing
    val form = rememberSetupForm(setupPairing, showSetup)
    var currentWifiSsid by remember { mutableStateOf<String?>(null) }
    val ssid = form.ssidOverride ?: currentWifiSsid.orEmpty()
    val switchesActiveFolder = state.pairing.isConfigured && pending == null
    val syncFolder = if (switchesActiveFolder) state.pairing.syncFolder else form.folderDraft
    val editable = !state.isVerifyingPairing && !setup.isSubmitting
    val canChooseFolder = editable && (!switchesActiveFolder || (!state.isRunning && !state.workspaceRecoveryPending))
    var showFolderPicker by remember { mutableStateOf(false) }
    var showRecentRuns by rememberSaveable { mutableStateOf(true) }
    var confirmRestore by remember { mutableStateOf(false) }
    var confirmRecovery by remember { mutableStateOf(false) }
    var workspaceReview by remember { mutableStateOf<WorkspaceReview?>(null) }

    var hasStorage by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    var hasLocation by remember { mutableStateOf(hasFineLocation(context)) }
    var isResumed by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        isResumed = true
        hasStorage = Environment.isExternalStorageManager()
        hasLocation = hasFineLocation(context)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { isResumed = false }

    LaunchedEffect(isResumed, hasLocation) {
        currentWifiSsid = if (isResumed && hasLocation) runner.readCurrentWifiSsid() else null
    }

    val discoveryInputs = Triple(ssid.trim(), form.portText.toIntOrNull(), form.hostPubKey.trim())
    val fillDiscoveredHost by rememberUpdatedState({ inputs: Triple<String, Int?, String>, previousHost: String, ip: String ->
        if (showSetup && form.host == previousHost && inputs == discoveryInputs) form.host = ip
    })
    LaunchedEffect(showSetup, isResumed, hasLocation, form.hostKeyFocused, form.host.isBlank(), discoveryInputs) {
        val (officeSsid, port, hostKey) = discoveryInputs
        if (!showSetup || !isResumed || !hasLocation || form.hostKeyFocused ||
            (!form.hostKeyEdited && form.host.isNotBlank()) ||
            officeSsid.isBlank() || port == null || port !in 1..65535
        ) return@LaunchedEffect

        delay(500)
        if (LanDiscovery.parseHostKeyTokens(hostKey) == null) return@LaunchedEffect
        snapshotFlow { state.isDiscoveringHost || state.isVerifyingPairing || state.isRunning }.first { !it }
        if (!form.hostKeyEdited && form.host.isNotBlank()) return@LaunchedEffect
        val previousHost = form.host
        runner.discoverWorkstationIp(officeSsid, port, hostKey) { ip ->
            fillDiscoveredHost(discoveryInputs, previousHost, ip)
        }
        form.hostKeyEdited = false
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        hasLocation = hasFineLocation(context)
        runner.refreshPermissionsState()
    }
    val requestPermissions: () -> Unit = {
        val permissions = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }
    val openStorageSettings: () -> Unit = {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:${context.packageName}".toUri()),
        )
    }

    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text("Restore previous pairing?") },
            text = { Text("Confirm that its Linux key is still installed and reconcile any files synced since the switch.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRestore = false
                    setup.restorePairing()
                }) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestore = false }) { Text("Cancel") }
            },
        )
    }

    if (confirmRecovery) {
        AlertDialog(
            onDismissRequest = { confirmRecovery = false },
            title = { Text("Stop retrying this transfer?") },
            text = { Text("Completed changes stay in place. If an unfinished replacement left a path empty, Pares restores its recovery copy.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRecovery = false
                    runner.recoverWorkspace()
                }) { Text("Stop retrying") }
            },
            dismissButton = { TextButton(onClick = { confirmRecovery = false }) { Text("Cancel") } },
        )
    }

    workspaceReview?.let { review ->
        WorkspaceReviewDialog(review, onDismiss = { workspaceReview = null }) { choice, side, name ->
            workspaceReview = null
            runner.resolveWorkspaceReview(review, choice, side, name)
        }
    }

    if (showFolderPicker) {
        AndroidFolderPickerDialog(
            initialPath = syncFolder,
            hasAllFilesAccess = hasStorage,
            selectionEnabled = canChooseFolder,
            onRequestAllFilesAccess = {
                showFolderPicker = false
                openStorageSettings()
            },
            onDismiss = { showFolderPicker = false },
            onSelect = { chosen ->
                showFolderPicker = false
                if (!switchesActiveFolder) {
                    form.folderDraft = chosen.absolutePath
                } else if (chosen.absolutePath != WorkspaceFilesystem.resolveRoot(syncFolder).absolutePath) {
                    setup.switchFolder(chosen.absolutePath)
                }
            },
        )
    }

    val statusScroll = rememberLazyListState()
    val setupScroll = rememberLazyListState()
    var setupTarget by remember { mutableStateOf<SetupSection?>(null) }
    LaunchedEffect(setupTarget, showSetup) {
        val target = setupTarget
        if (showSetup && target != null) {
            setupScroll.scrollToItem(target.ordinal)
            setupTarget = null
        }
    }
    BackHandler(enabled = showSetup && state.pairing.isConfigured) { showSetup = false }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .heightIn(min = 50.dp)
                    .padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(29.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colorResource(R.color.pares_icon_background)),
                ) {
                    Image(
                        painter = painterResource(R.drawable.pares_launcher_foreground),
                        contentDescription = null,
                        modifier = Modifier.matchParentSize().scale(1.2f),
                    )
                }
                Text(
                    stringResource(R.string.app_name),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                )
                IconButton(
                    onClick = { showInfo = true },
                    modifier = Modifier.semantics { contentDescription = "App information" },
                ) {
                    Glyph(SyncIcon.Info, size = 22.dp)
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 0.dp) {
                NavigationBarItem(
                    selected = !showSetup,
                    onClick = { showSetup = false },
                    icon = { Glyph(SyncIcon.Status) },
                    label = { Text("Status") },
                )
                NavigationBarItem(
                    selected = showSetup,
                    onClick = { showSetup = true },
                    icon = { Glyph(SyncIcon.Setup) },
                    label = { Text("Setup") },
                )
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (showSetup) {
                SetupScreen(
                    state = state,
                    setup = setup,
                    form = form,
                    ssid = ssid,
                    syncFolder = syncFolder,
                    scroll = setupScroll,
                    hasStorage = hasStorage,
                    hasLocation = hasLocation,
                    canChooseFolder = canChooseFolder,
                    onStorage = openStorageSettings,
                    onPermissions = requestPermissions,
                    onChooseFolder = { showFolderPicker = true },
                    onRestore = { confirmRestore = true },
                )
            } else {
                LazyColumn(
                    modifier = Modifier.widthIn(max = 560.dp).fillMaxSize(),
                    state = statusScroll,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                ) {
                    statusContent(
                        state = state,
                        currentWifiSsid = currentWifiSsid,
                        showRecentRuns = showRecentRuns,
                        onToggleRuns = { showRecentRuns = !showRecentRuns },
                        onSync = { runner.requestSync("manual") },
                        onSetup = { showSetup = true },
                        onNetwork = {
                            setupTarget = SetupSection.Network
                            showSetup = true
                        },
                        onFolder = {
                            setupTarget = SetupSection.Folder
                            showSetup = true
                        },
                        onRecover = { confirmRecovery = true },
                        onReview = { workspaceReview = it },
                    )
                }
            }
        }
    }
}

private fun hasFineLocation(context: android.content.Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
