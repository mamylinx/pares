package com.pares.app.workspace

import java.text.Normalizer
import java.util.Locale

enum class WorkspaceSide { ANDROID, LINUX }
enum class WorkspaceChoice { OVERWRITE, RENAME, RESTORE, REMOVE }

data class WorkspaceReview(
    val path: String,
    val android: String?,
    val linux: String?,
    val reason: String,
) {
    val missing: Boolean get() = android == null || linux == null
}

internal data class WorkspaceCopy(val path: String, val from: WorkspaceSide, val identity: String, val before: String?)
internal data class WorkspacePlan(
    val common: Map<String, String>,
    val copies: List<WorkspaceCopy>,
    val reviews: List<WorkspaceReview>,
)

/** A user's decision for one review item. Replaces an anonymous Triple. */
internal data class WorkspaceResolution(
    val review: WorkspaceReview,
    val choice: WorkspaceChoice,
    val side: WorkspaceSide,
    val name: String? = null,
)

internal const val WORKSPACE_PARTIAL_DIR = ".pares-partials"

internal fun workspaceName(name: String): Boolean =
    name.isNotEmpty() && name !in setOf(".", "..", WORKSPACE_PARTIAL_DIR) &&
        name.last() !in " ." && name.none { it < ' ' || it in "/\\:*?\"<>|" } &&
        name.toByteArray().size <= 255

internal fun workspaceFold(name: String): String =
    Normalizer.normalize(name, Normalizer.Form.NFC).lowercase(Locale.ROOT)

internal fun workspacePlan(
    android: Map<String, String>,
    linux: Map<String, String>,
    baseline: Map<String, String>,
): WorkspacePlan {
    val common = baseline.toMutableMap()
    val copies = mutableListOf<WorkspaceCopy>()
    val reviews = mutableListOf<WorkspaceReview>()
    val covered = mutableSetOf<String>()
    val paths = (android.keys + linux.keys + baseline.keys).sorted()
    val aliases = (android.keys + linux.keys).distinct().groupBy(::workspaceFold)
        .values.filter { it.size > 1 }.flatten().toSet()
    for (path in paths) {
        var parent = path.substringBeforeLast('/', "")
        var blocked = false
        while (parent.isNotEmpty()) {
            if (parent in covered) {
                blocked = true
                break
            }
            parent = parent.substringBeforeLast('/', "")
        }
        if (blocked) continue
        val a = android[path]
        val l = linux[path]
        val old = baseline[path]
        val aDirectory = a?.startsWith("d:") == true
        val lDirectory = l?.startsWith("d:") == true
        val oldDirectory = old?.startsWith("d:") == true
        when {
            path in aliases -> {
                reviews += WorkspaceReview(path, a, l, "Name collides with a spelling on the other device")
                covered += path
            }
            a == l -> {
                if (a == null) common.remove(path) else common[path] = a
            }
            aDirectory && lDirectory && (old == null || oldDirectory) -> {
                // A directory hash alone does not authorize writes to its children.
                if (old == null || !oldDirectory) common[path] = "d:"
            }
            a == null && l != null -> {
                copies += WorkspaceCopy(path, WorkspaceSide.LINUX, l, null)
                if (lDirectory) covered += path
            }
            l == null && a != null -> {
                copies += WorkspaceCopy(path, WorkspaceSide.ANDROID, a, null)
                if (aDirectory) covered += path
            }
            a != null && l != null && !aDirectory && !lDirectory && !oldDirectory && l == old ->
                copies += WorkspaceCopy(path, WorkspaceSide.ANDROID, a, l)
            a != null && l != null && !aDirectory && !lDirectory && !oldDirectory && a == old ->
                copies += WorkspaceCopy(path, WorkspaceSide.LINUX, l, a)
            else -> {
                reviews += WorkspaceReview(path, a, l, if (aDirectory != lDirectory || oldDirectory) {
                    "File and folder versions need review"
                } else {
                    "Different file versions need review"
                })
                covered += path
            }
        }
    }
    return WorkspacePlan(common, copies, reviews)
}
