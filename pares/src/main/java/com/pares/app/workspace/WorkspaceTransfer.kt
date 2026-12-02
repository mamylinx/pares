package com.pares.app.workspace

import com.pares.app.model.PairingConfig
import java.io.File
import java.util.UUID
import org.json.JSONObject

internal class WorkspaceTransfer(
    private val config: PairingConfig,
    ssh: File,
    rsync: File,
    sshHome: File,
    wifiLost: () -> Boolean,
    private val root: File,
) {
    private val device: Long get() = WorkspaceFilesystem.device(root)
    private val remote = WorkspaceSshTransport(config, ssh, rsync, sshHome, wifiLost)

    fun verify(store: WorkspaceStore): WorkspaceState {
        check(root.isDirectory || root.mkdirs()) { "Could not create ${WorkspaceFilesystem.displayRoot(root.absolutePath)}" }
        val local = WorkspaceFilesystem.rootIdentity(root)
        val work = WorkspaceFilesystem.workArea(File(config.inboxKeyPath), root)
        WorkspaceFilesystem.checkPublication(work)
        val response = remote.control("hello")
        check(response.getInt("version") == 1) { "Linux workspace protocol is incompatible" }
        val remoteRoot = response.getString("root")
        val verification = WorkspaceState(local, remoteRoot)
        // Check both data directions using a temporary Linux snapshot outside the live root.
        val token = token()
        val probe = File(work, "verify-$token").apply { mkdir() }
        try {
            val content = "pares workspace probe v1"
            remote.control("probe", JSONObject().put("id", token))
            val upload = File(probe, "item").apply { writeText(content) }
            remote.transfer(token, upload, upload = true)
            remote.control("probe_commit", JSONObject().put("id", token))
            check(upload.delete())
            remote.transfer(token, probe, upload = false)
            check(upload.readText() == content) { "Workspace round-trip verification failed" }
        } finally {
            runCatching { finish(token) }
            probe.deleteRecursively()
        }
        inventories(verification)
        if (store.exists()) {
            val state = store.load()
            check(state.localRoot == local && state.remoteRoot == remoteRoot) { "Workspace roots changed" }
            return state
        }
        store.save(verification)
        return verification
    }

    fun run(
        store: WorkspaceStore,
        resolution: WorkspaceResolution? = null,
    ): WorkspaceState {
        var state = store.load()
        val work = WorkspaceFilesystem.workArea(File(config.inboxKeyPath), root)
        if (state.pending.isNotEmpty()) {
            inventories(state)
            state = recoverPending(store, state, work)
        }
        var (android, linux) = inventories(state)
        if (resolution != null) {
            state = applyResolution(store, state, work, resolution)
            val scans = inventories(state)
            android = scans.first
            linux = scans.second
        }
        val plan = workspacePlan(android, linux, state.common)
        state = state.copy(common = plan.common, reviews = plan.reviews)
        store.save(state)
        if (plan.copies.isEmpty()) return state
        for (copy in plan.copies) {
            val step = WorkspaceStep(token(), other(copy.from), copy.path, copy.before, copy.identity, copy.path)
            state = state.copy(pending = listOf(step))
            store.save(state)
            state = recoverPending(store, state, work)
        }
        val (finalAndroid, finalLinux) = inventories(state)
        val finalPlan = workspacePlan(finalAndroid, finalLinux, state.common)
        return state.copy(common = finalPlan.common, reviews = finalPlan.reviews).also(store::save)
    }

    fun recoverAndStop(store: WorkspaceStore): WorkspaceState {
        var state = store.load()
        inventories(state)
        val work = WorkspaceFilesystem.workArea(File(config.inboxKeyPath), root)
        for (step in state.pending.toList()) {
            if (step.destination == WorkspaceSide.ANDROID) {
                val target = WorkspaceFilesystem.pathUnder(root, step.path)
                val backup = File(work, "recovery/${step.id}")
                if (WorkspaceFilesystem.observed(target, device) == null && WorkspaceFilesystem.observed(backup, device) != null) {
                    WorkspaceFilesystem.renameNew(backup, target)
                }
            }
            remote.control("cancel", JSONObject().put("id", step.id))
            state = state.copy(pending = state.pending.drop(1))
            store.save(state)
            File(work, "operations/${step.id}").deleteRecursively()
        }
        val (android, linux) = inventories(state)
        val refreshed = workspacePlan(android, linux, state.common)
        return state.copy(common = refreshed.common, reviews = refreshed.reviews).also(store::save)
    }

    /** Applies one user decision, then replays the resulting pending steps. */
    private fun applyResolution(
        store: WorkspaceStore,
        state: WorkspaceState,
        work: File,
        resolution: WorkspaceResolution,
    ): WorkspaceState {
        val (review, action, side, name) = resolution
        val (android, linux) = inventories(state)
        val plan = workspacePlan(android, linux, state.common)
        var updated = state.copy(common = plan.common, reviews = plan.reviews)
        store.save(updated)
        check(review in plan.reviews) { "This conflict changed. Review the updated versions." }
        check(!review.reason.startsWith("Name collides")) { "Rename the conflicting name on its device, then sync again" }
        val steps = decision(review, action, side, name, android, linux)
        updated = updated.copy(pending = steps)
        store.save(updated)
        return recoverPending(store, updated, work)
    }

    /** Replays pending journal entries until the journal is empty. */
    private fun recoverPending(store: WorkspaceStore, state: WorkspaceState, work: File): WorkspaceState {
        var current = state
        for (step in current.pending.toList()) {
            applyStep(step, current, work)
            val local = WorkspaceFilesystem.pathUnder(root, step.path)
            val matched = remoteIdentity(current, step.path) == step.after &&
                WorkspaceFilesystem.observed(local, device) == step.after
            val common = if (matched) {
                val next = current.common.filterKeys { it != step.path && !it.startsWith("${step.path}/") }.toMutableMap()
                if (step.after != null) {
                    for ((path, identity) in WorkspaceFilesystem.inventory(local, device)) {
                        next[if (path.isEmpty()) step.path else "${step.path}/$path"] = identity
                    }
                    check(next[step.path] == step.after) { "The shared path changed during verification" }
                }
                next
            } else {
                current.common
            }
            current = current.copy(common = common, pending = current.pending.drop(1))
            store.save(current)
            runCatching { finish(step.id) }
            File(work, "operations/${step.id}").deleteRecursively()
        }
        return current
    }

    private fun decision(
        review: WorkspaceReview,
        action: WorkspaceChoice,
        side: WorkspaceSide,
        name: String?,
        android: Map<String, String>,
        linux: Map<String, String>,
    ): List<WorkspaceStep> {
        val selected = if (side == WorkspaceSide.ANDROID) review.android else review.linux
        val opposite = if (side == WorkspaceSide.ANDROID) review.linux else review.android
        checkNotNull(selected) { "Choose the device with the surviving item" }
        return when (action) {
            WorkspaceChoice.OVERWRITE, WorkspaceChoice.RESTORE -> listOf(
                WorkspaceStep(token(), other(side), review.path, opposite, selected, review.path),
            )
            WorkspaceChoice.REMOVE -> {
                check(review.missing)
                listOf(WorkspaceStep(token(), side, review.path, selected, null, null))
            }
            WorkspaceChoice.RENAME -> {
                checkNotNull(opposite)
                require(name != null && workspaceName(name)) { "Enter a name valid on both devices" }
                val parent = review.path.substringBeforeLast('/', "")
                val newPath = if (parent.isEmpty()) name else "$parent/$name"
                check((android.keys + linux.keys).none { workspaceFold(it) == workspaceFold(newPath) }) {
                    "That name is already in use"
                }
                listOf(
                    WorkspaceStep(token(), other(side), newPath, null, selected, review.path),
                    WorkspaceStep(token(), side, newPath, null, selected, newPath),
                    WorkspaceStep(token(), side, review.path, selected, opposite, review.path),
                )
            }
        }
    }

    private fun inventories(state: WorkspaceState): Pair<Map<String, String>, Map<String, String>> {
        check(WorkspaceFilesystem.rootIdentity(root) == state.localRoot) { "Android workspace folder changed" }
        val response = remote.control("inventory")
        check(response.getString("root") == state.remoteRoot) { "Linux workspace folder changed" }
        val json = response.getJSONObject("entries")
        val linux = json.keys().asSequence().associateWith(json::getString)
        val android = WorkspaceFilesystem.inventory(root, device).filterKeys { it.isNotEmpty() }
        return android to linux
    }

    private fun remoteIdentity(state: WorkspaceState, path: String): String? {
        val response = remote.control("fingerprint", JSONObject().put("path", path))
        check(response.getString("root") == state.remoteRoot) { "Linux workspace folder changed" }
        return response.optString("value").takeUnless { response.isNull("value") }
    }

    private fun applyStep(step: WorkspaceStep, state: WorkspaceState, work: File) {
        val local = step.destination == WorkspaceSide.ANDROID
        val localPath = WorkspaceFilesystem.pathUnder(root, if (local) step.path else step.sourcePath ?: step.path)
        val stage = File(work, "operations/${step.id}").apply {
            check((isDirectory || mkdirs()) && canonicalFile == absoluteFile) { "Cannot open transfer staging" }
        }
        val payload = File(stage, "item")
        val backup = File(work, "recovery/${step.id}").apply { parentFile?.mkdirs() }
        val request = JSONObject().put("id", step.id)
        if (local) {
            val current = WorkspaceFilesystem.observed(localPath, device)
            if (current == step.after && (step.before == null || WorkspaceFilesystem.observed(backup, device) == step.before)) return
            if (step.after != null && WorkspaceFilesystem.observed(payload, device) != step.after) {
                remote.control("read", request.put("path", step.sourcePath).put("before", step.after))
                remote.transfer(step.id, stage, upload = false)
            }
            if (step.after != null) {
                check(remoteIdentity(state, checkNotNull(step.sourcePath)) == step.after) { "The Linux source changed" }
            } else {
                check(remoteIdentity(state, step.path) == null) { "The missing Linux item reappeared" }
            }
            WorkspaceFilesystem.publish(step, localPath, payload, backup, device)
        } else {
            val details = request.put("path", step.path)
                .put("before", step.before ?: JSONObject.NULL).put("after", step.after ?: JSONObject.NULL)
            val staged = remote.control(if (step.after == null) "remove" else "write", details)
            if (!staged.optBoolean("committed") && step.after != null) {
                check(WorkspaceFilesystem.observed(localPath, device) == step.after) { "The Android source changed" }
                val snapshot = File(stage, "item")
                if (WorkspaceFilesystem.observed(snapshot, device) != step.after) {
                    snapshot.deleteRecursively()
                    check(localPath.copyRecursively(snapshot)) { "Could not stage the Android source" }
                }
                check(WorkspaceFilesystem.observed(snapshot, device) == step.after) { "The Android source changed during staging" }
                remote.transfer(step.id, snapshot, upload = true)
                check(WorkspaceFilesystem.observed(localPath, device) == step.after) { "The Android source changed" }
            } else if (!staged.optBoolean("committed")) {
                check(WorkspaceFilesystem.observed(localPath, device) == null) { "The missing Android item reappeared" }
            }
            remote.control("commit", request)
        }
        stage.deleteRecursively()
    }

    private fun finish(id: String) {
        remote.control("finish", JSONObject().put("id", id))
    }

    private fun token(): String = UUID.randomUUID().toString().replace("-", "")
    private fun other(side: WorkspaceSide) = if (side == WorkspaceSide.ANDROID) WorkspaceSide.LINUX else WorkspaceSide.ANDROID
}
