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
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.File
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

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

        enableEdgeToEdge()
        setContent {
            PpSyncTheme {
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

@Composable
fun PpSyncScreen(runner: SyncRunner) {
    val state by runner.state.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current

    var showSetup by rememberSaveable(state.pairing.isConfigured) {
        mutableStateOf(!state.pairing.isConfigured)
    }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    if (showInfo) ParesInfoDialog(onClose = { showInfo = false })
    val setupPairing = state.pendingPairing ?: state.pairing
    var ssidOverride by rememberSaveable(setupPairing.officeSsid) { mutableStateOf<String?>(null) }
    var currentWifiSsid by remember { mutableStateOf<String?>(null) }
    val ssid = ssidOverride ?: currentWifiSsid.orEmpty()
    var host by rememberSaveable(setupPairing.host) { mutableStateOf(setupPairing.host) }
    var portText by rememberSaveable(setupPairing.port) { mutableStateOf(setupPairing.port.toString()) }
    var sshUser by rememberSaveable(setupPairing.inboxUser) {
        mutableStateOf(if (!setupPairing.isConfigured && setupPairing.inboxUser == "pp-sync") "" else setupPairing.inboxUser)
    }
    var hostPubKey by rememberSaveable(setupPairing.hostPubKey) { mutableStateOf(setupPairing.hostPubKey) }
    var hostKeyFocused by remember(showSetup) { mutableStateOf(false) }
    var hostKeyEdited by rememberSaveable(setupPairing.hostPubKey) { mutableStateOf(false) }
    var syncFolder by rememberSaveable(setupPairing.syncFolder) { mutableStateOf(setupPairing.syncFolder) }
    var setupFeedback by remember { mutableStateOf<String?>(null) }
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

    val discoveryInputs = Triple(ssid.trim(), portText.toIntOrNull(), hostPubKey.trim())
    val fillDiscoveredHost by rememberUpdatedState({ inputs: Triple<String, Int?, String>, previousHost: String, ip: String ->
        if (showSetup && host == previousHost && inputs == discoveryInputs) host = ip
    })
    LaunchedEffect(showSetup, isResumed, hasLocation, hostKeyFocused, host.isBlank(), discoveryInputs) {
        val (officeSsid, port, hostKey) = discoveryInputs
        if (!showSetup || !isResumed || !hasLocation || hostKeyFocused ||
            (!hostKeyEdited && host.isNotBlank()) ||
            officeSsid.isBlank() || port == null || port !in 1..65535
        ) return@LaunchedEffect

        delay(500)
        if (LanDiscovery.parseHostKeyTokens(hostKey) == null) return@LaunchedEffect
        snapshotFlow { state.isDiscoveringHost || state.isVerifyingPairing || state.isRunning }.first { !it }
        if (!hostKeyEdited && host.isNotBlank()) return@LaunchedEffect
        val previousHost = host
        runner.discoverWorkstationIp(officeSsid, port, hostKey) { ip ->
            fillDiscoveredHost(discoveryInputs, previousHost, ip)
        }
        hostKeyEdited = false
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        hasLocation = hasFineLocation(context)
        runner.refreshPermissionsState()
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
                    setupFeedback = runner.restorePreviousPairing().fold(
                        onSuccess = { "Previous pairing restored" },
                        onFailure = { it.message ?: "Could not restore the previous pairing" },
                    )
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
            onRequestAllFilesAccess = {
                showFolderPicker = false
                openStorageSettings()
            },
            onDismiss = { showFolderPicker = false },
            onSelect = { chosen ->
                syncFolder = chosen.absolutePath
                showFolderPicker = false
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
                val pending = state.pendingPairing
                val editable = !state.isVerifyingPairing
                val verifiedInputs = pending != null &&
                    pending.officeSsid == ssid.trim() &&
                    pending.host == host.trim() &&
                    pending.port == portText.toIntOrNull() &&
                    pending.inboxUser == sshUser.trim() &&
                    pending.hostPubKey == hostPubKey.trim() &&
                    WorkspaceFilesystem.resolveRoot(pending.syncFolder).absolutePath ==
                    WorkspaceFilesystem.resolveRoot(syncFolder).absolutePath
                val folderChanged = state.pairing.isConfigured &&
                    WorkspaceFilesystem.resolveRoot(syncFolder).absolutePath !=
                    WorkspaceFilesystem.resolveRoot(state.pairing.syncFolder).absolutePath

                LazyColumn(
                    modifier = Modifier.widthIn(max = 560.dp).fillMaxSize(),
                    state = setupScroll,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item(SetupSection.Heading.name) { ScreenHeading("Setup", "Manage your sync connection.") }
                    item(SetupSection.Pairing.name) {
                        PairingCard(
                            pairing = state.pairing,
                            hasStorage = hasStorage,
                            hasPermissions = hasLocation && !state.notificationSuppressed,
                            onStorage = openStorageSettings,
                            onPermissions = {
                                val permissions = buildList {
                                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        add(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                }
                                permissionLauncher.launch(permissions.toTypedArray())
                            },
                        )
                    }
                    item(SetupSection.Network.name) {
                        SetupSectionBlock("Network") {
                            SetupForm {
                                SetupField(
                                    value = ssid,
                                    onValueChange = { ssidOverride = it },
                                    label = "Wi-Fi SSID",
                                    icon = SyncIcon.Wifi,
                                    supporting = "Defaults to your current Wi-Fi for pairing.",
                                    enabled = editable,
                                )
                            }
                        }
                    }
                    item(SetupSection.Workstation.name) {
                        SetupSectionBlock("Workstation") {
                            SetupForm {
                                SetupField(
                                    value = sshUser,
                                    onValueChange = { sshUser = it },
                                    label = "SSH username",
                                    enabled = editable,
                                )
                                SetupField(
                                    value = hostPubKey,
                                    onValueChange = {
                                        if (hostPubKey.trim() != it.trim()) hostKeyEdited = true
                                        hostPubKey = it
                                    },
                                    label = "Host public key",
                                    modifier = Modifier.onFocusChanged { hostKeyFocused = it.isFocused },
                                    supporting = "Confirms your phone is talking to the right machine.",
                                    singleLine = false,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                    enabled = editable,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SetupField(
                                        value = host,
                                        onValueChange = {
                                            hostKeyEdited = false
                                            host = it
                                        },
                                        label = "Host or IP",
                                        modifier = Modifier.weight(1f),
                                        icon = SyncIcon.Computer,
                                        supporting = if (state.isDiscoveringHost) "Scanning Wi-Fi…" else null,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                        enabled = editable,
                                    )
                                    SetupField(
                                        value = portText,
                                        onValueChange = { portText = it },
                                        label = "SSH port",
                                        modifier = Modifier.width(84.dp),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        enabled = editable,
                                    )
                                }
                            }
                            if (pending == null && !state.isDiscoveringHost && state.pairingFeedback.isNotBlank()) {
                                SetupFeedback(state.pairingFeedback)
                            }
                        }
                    }
                    item(SetupSection.Folder.name) {
                        SetupSectionBlock("Sync folder") {
                            SetupFolderCard(
                                folder = syncFolder,
                                enabled = editable,
                                onChoose = { showFolderPicker = true },
                            )
                            if (pending == null && folderChanged) {
                                Button(
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = editable && !state.isRunning,
                                    onClick = {
                                        setupFeedback = null
                                        runner.switchAndroidSyncFolder(syncFolder)
                                    },
                                ) { Text("Switch sync folder") }
                                SetupFeedback("Reuses your existing Linux key and verifies the new folder on your current Wi-Fi.")
                            }
                        }
                    }
                    item(SetupSection.Security.name) {
                        SetupSectionBlock("Security") {
                            if (pending == null) {
                                OutlinedButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = editable,
                                    onClick = {
                                        setupFeedback = runner.generateManagedKey(syncFolder).exceptionOrNull()?.message
                                    },
                                ) {
                                    ButtonLabel(
                                        SyncIcon.Key,
                                        if (state.pairing.isConfigured) "Generate replacement key" else "Generate shared-folder key",
                                    )
                                }
                                if (state.hasPreviousPairing) {
                                    TextButton(
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !state.isRunning,
                                        onClick = { confirmRestore = true },
                                    ) { Text("Restore previous pairing") }
                                }
                            } else {
                                SetupForm {
                                    Text("Install this public key in Pares Setup on Linux.")
                                    OutlinedButton(
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            clipboard.setText(AnnotatedString(state.pendingPublicKey))
                                            setupFeedback = "Copied phone public key"
                                        },
                                    ) { Text("Copy phone public key") }
                                    Button(
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = editable && !state.isDiscoveringHost,
                                        onClick = {
                                            setupFeedback = null
                                            runner.verifyManagedPairing(ssid, host, portText.toIntOrNull(), sshUser, hostPubKey, syncFolder)
                                        },
                                    ) { Text(if (state.isVerifyingPairing) "Verifying…" else "Verify shared folder") }
                                    if (state.pairingVerified) {
                                        Button(
                                            modifier = Modifier.fillMaxWidth(),
                                            enabled = editable && verifiedInputs,
                                            onClick = {
                                                setupFeedback = runner.confirmManagedPairing().exceptionOrNull()?.message
                                            },
                                        ) { Text("Activate pairing") }
                                    }
                                    TextButton(
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = editable,
                                        onClick = {
                                            setupFeedback = runner.cancelManagedPairing().exceptionOrNull()?.message
                                        },
                                    ) { Text("Cancel pending pairing") }
                                    if (state.pairingFeedback.isNotBlank()) {
                                        SetupFeedback(state.pairingFeedback)
                                    }
                                }
                            }
                            setupFeedback?.let { SetupFeedback(it) }
                        }
                    }
                }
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

@Composable
private fun WorkspaceReviewDialog(
    review: WorkspaceReview,
    onDismiss: () -> Unit,
    onApply: (WorkspaceChoice, WorkspaceSide, String?) -> Unit,
) {
    val surviving = if (review.android != null) WorkspaceSide.ANDROID else WorkspaceSide.LINUX
    var side by remember(review) { mutableStateOf(surviving) }
    var choice by remember(review) { mutableStateOf<WorkspaceChoice?>(null) }
    val originalName = review.path.substringAfterLast('/')
    var name by remember(review, side) { mutableStateOf(
        originalName.substringBeforeLast('.', originalName) + " (" +
            (if (side == WorkspaceSide.ANDROID) "Android" else "Linux") + ")" +
            if ('.' in originalName && !originalName.startsWith('.')) "." + originalName.substringAfterLast('.') else "",
    ) }
    val alias = review.reason.startsWith("Name collides")
    val selected = choice
    val source = if (side == WorkspaceSide.ANDROID) "Android" else "Linux"
    val destination = if (side == WorkspaceSide.ANDROID) "Linux" else "Android"
    fun version(identity: String?): String = when {
        identity == null -> "Missing"
        identity.startsWith("d:") -> "Folder · ${identity.substringAfter(':').take(8)}"
        else -> "File · ${identity.substringAfter(':').take(8)}"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(review.path) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(review.reason)
                Text("Android: ${version(review.android)}")
                Text("Linux: ${version(review.linux)}")
                if (alias) {
                    Text("Rename the colliding item on either device, then sync again.")
                } else if (review.missing) {
                    TextButton(onClick = { choice = WorkspaceChoice.RESTORE }) { Text("Restore missing copy") }
                    TextButton(onClick = { choice = WorkspaceChoice.REMOVE }) { Text("Move surviving copy to recovery") }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { side = WorkspaceSide.ANDROID }, enabled = side != WorkspaceSide.ANDROID) {
                            Text("Android")
                        }
                        OutlinedButton(onClick = { side = WorkspaceSide.LINUX }, enabled = side != WorkspaceSide.LINUX) {
                            Text("Linux")
                        }
                    }
                    TextButton(onClick = { choice = WorkspaceChoice.OVERWRITE }) { Text("Overwrite with $source") }
                    TextButton(onClick = { choice = WorkspaceChoice.RENAME }) { Text("Rename $source version") }
                }
                when (selected) {
                    WorkspaceChoice.OVERWRITE -> Text("Replace the $destination item and keep its prior version in recovery.")
                    WorkspaceChoice.RESTORE -> Text("Copy the surviving $source item to $destination.")
                    WorkspaceChoice.REMOVE -> Text("Both devices will lack this path. The $source copy will be in recovery.")
                    WorkspaceChoice.RENAME -> OutlinedTextField(
                        value = name, onValueChange = { name = it }, label = { Text("New name on both devices") }, singleLine = true,
                    )
                    null -> Unit
                }
            }
        },
        confirmButton = {
            if (selected != null) {
                TextButton(
                    enabled = selected != WorkspaceChoice.RENAME || workspaceName(name),
                    onClick = { onApply(selected, side, if (selected == WorkspaceChoice.RENAME) name else null) },
                ) { Text("Apply") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Skip for now") } },
    )
}

@Composable
private fun AndroidFolderPickerDialog(
    initialPath: String,
    hasAllFilesAccess: Boolean,
    onRequestAllFilesAccess: () -> Unit,
    onDismiss: () -> Unit,
    onSelect: (File) -> Unit,
) {
    val storageRoot = remember { Environment.getExternalStorageDirectory().canonicalFile }
    var currentDir by remember {
        val candidate = WorkspaceFilesystem.resolveRoot(initialPath).canonicalFile
        mutableStateOf(if (candidate.isDirectory) candidate else storageRoot)
    }
    var refreshTick by remember { mutableStateOf(0) }
    var showNewFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var folderError by remember { mutableStateOf<String?>(null) }

    val atStorageRoot = currentDir.canonicalFile == storageRoot
    val subdirectories = remember(currentDir, refreshTick, hasAllFilesAccess) {
        if (!hasAllFilesAccess) {
            emptyList()
        } else {
            currentDir.listFiles { entry -> entry.isDirectory && !entry.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }
                .orEmpty()
        }
    }

    if (showNewFolder) {
        AlertDialog(
            onDismissRequest = { showNewFolder = false },
            title = { Text("New folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newFolderName,
                        onValueChange = {
                            newFolderName = it
                            folderError = null
                        },
                        label = { Text("Folder name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    folderError?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = newFolderName.trim()
                        if (!workspaceName(trimmed) || trimmed.startsWith(".")) {
                            folderError = "Enter a valid folder name"
                            return@TextButton
                        }
                        val target = File(currentDir, trimmed)
                        if (target.exists()) {
                            folderError = "That name already exists"
                            return@TextButton
                        }
                        if (!target.mkdir()) {
                            folderError = "Could not create folder"
                            return@TextButton
                        }
                        currentDir = target.canonicalFile
                        refreshTick++
                        newFolderName = ""
                        showNewFolder = false
                    },
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolder = false }) { Text("Cancel") }
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose sync folder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = if (atStorageRoot) "Device storage" else WorkspaceFilesystem.displayRoot(currentDir.absolutePath),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (!hasAllFilesAccess) {
                    Text(
                        "Grant All Files Access to browse device folders.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onRequestAllFilesAccess) {
                        Text("Grant All Files Access")
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !atStorageRoot,
                            onClick = {
                                val parent = currentDir.parentFile?.canonicalFile
                                if (parent != null) currentDir = parent
                            },
                        ) {
                            Text("Up")
                        }
                        OutlinedButton(
                            onClick = {
                                newFolderName = ""
                                folderError = null
                                showNewFolder = true
                            },
                        ) {
                            Text("New folder")
                        }
                    }
                    if (subdirectories.isEmpty()) {
                        Text("No subfolders here.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxWidth().height(240.dp)) {
                            items(subdirectories, key = { it.absolutePath }) { dir ->
                                Text(
                                    text = dir.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { currentDir = dir.canonicalFile }
                                        .padding(vertical = 10.dp, horizontal = 4.dp),
                                )
                            }
                        }
                    }
                    if (atStorageRoot) {
                        Text(
                            "Open or create a subfolder to use for sync.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = hasAllFilesAccess && !atStorageRoot,
                onClick = { onSelect(currentDir) },
            ) {
                Text("Use this folder")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
