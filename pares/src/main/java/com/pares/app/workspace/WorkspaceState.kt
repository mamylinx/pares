package com.pares.app.workspace

import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal data class WorkspaceStep(
    val id: String,
    val destination: WorkspaceSide,
    val path: String,
    val before: String?,
    val after: String?,
    val sourcePath: String?,
)

internal data class WorkspaceState(
    val localRoot: String,
    val remoteRoot: String,
    val common: Map<String, String> = emptyMap(),
    val reviews: List<WorkspaceReview> = emptyList(),
    val pending: List<WorkspaceStep> = emptyList(),
)

internal class WorkspaceStore(path: File) {
    private val file = AtomicFile(path)

    fun exists(): Boolean = file.baseFile.isFile

    fun load(): WorkspaceState {
        val json = JSONObject(file.readFully().decodeToString())
        check(json.getInt("version") == 1) { "Unsupported workspace state version" }
        val common = json.getJSONObject("common")
        val reviews = json.getJSONArray("reviews")
        val pending = json.getJSONArray("pending")
        return WorkspaceState(
            localRoot = json.getString("localRoot"),
            remoteRoot = json.getString("remoteRoot"),
            common = common.keys().asSequence().associateWith(common::getString),
            reviews = List(reviews.length()) {
                val entry = reviews.getJSONObject(it)
                WorkspaceReview(entry.getString("path"), entry.optional("android"), entry.optional("linux"), entry.getString("reason"))
            },
            pending = List(pending.length()) {
                val step = pending.getJSONObject(it)
                WorkspaceStep(
                    step.getString("id"), WorkspaceSide.valueOf(step.getString("destination")), step.getString("path"),
                    step.optional("before"), step.optional("after"), step.optional("sourcePath"),
                )
            },
        )
    }

    fun save(state: WorkspaceState) {
        val json = JSONObject()
            .put("version", 1)
            .put("localRoot", state.localRoot)
            .put("remoteRoot", state.remoteRoot)
            .put("common", JSONObject(state.common))
            .put("reviews", JSONArray(state.reviews.map {
                JSONObject().put("path", it.path).put("android", it.android).put("linux", it.linux).put("reason", it.reason)
            }))
            .put("pending", JSONArray(state.pending.map {
                JSONObject().put("id", it.id).put("destination", it.destination.name).put("path", it.path)
                    .put("before", it.before).put("after", it.after).put("sourcePath", it.sourcePath)
            }))
        val stream = file.startWrite()
        try {
            stream.write(json.toString().toByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun JSONObject.optional(name: String): String? = optString(name).takeIf { has(name) && !isNull(name) }
}
