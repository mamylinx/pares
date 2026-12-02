package com.pares.app.sync

import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal class RunHistory(filesDir: File) {
    companion object {
        private const val RUN_LOG_FILE = "run_log.json"
        private const val MAX_RUN_RECORDS = 10
    }

    private val lock = Any()
    private val file = AtomicFile(File(filesDir, RUN_LOG_FILE))

    fun readRunLog(): RunLogState = synchronized(lock) { readLocked() }

    fun upsertRunRecord(record: RunRecord): RunLogState = mutate { current ->
        val filtered = current.runs.filterNot { it.runId == record.runId }
        current.copy(runs = (listOf(record) + filtered).take(MAX_RUN_RECORDS))
    }

    /** Atomically read-modify-write the log. Writes only when [transform] changes it. */
    fun mutate(transform: (RunLogState) -> RunLogState): RunLogState = synchronized(lock) {
        val current = readLocked()
        val updated = transform(current)
        if (updated != current) writeLocked(updated)
        updated
    }

    private fun readLocked(): RunLogState {
        if (!file.baseFile.isFile) return RunLogState()
        return runCatching {
            val json = JSONObject(file.readFully().decodeToString())
            val arr = json.optJSONArray("runs") ?: JSONArray()
            val runs = buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val outcomeStr = item.optString("outcome", "")
                    val outcome = runCatching { SyncOutcome.valueOf(outcomeStr) }.getOrNull()
                    add(
                        RunRecord(
                            runId = item.getString("runId"),
                            startedAtEpochMs = item.getLong("startedAtEpochMs"),
                            endedAtEpochMs = if (item.isNull("endedAtEpochMs")) null else item.getLong("endedAtEpochMs"),
                            direction = item.optString("direction", "WORKSPACE"),
                            outcome = outcome,
                            exitCode = if (item.isNull("exitCode")) null else item.getInt("exitCode"),
                            blockedReason = item.optString("blockedReason").takeIf { !item.isNull("blockedReason") && it.isNotBlank() },
                            notificationSuppressed = item.optBoolean("notificationSuppressed", false),
                        ),
                    )
                }
            }
            RunLogState(runs = runs.take(MAX_RUN_RECORDS))
        }.getOrDefault(RunLogState())
    }

    private fun writeLocked(state: RunLogState) {
        val arr = JSONArray()
        state.runs.forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("runId", r.runId)
                    put("startedAtEpochMs", r.startedAtEpochMs)
                    put("endedAtEpochMs", r.endedAtEpochMs ?: JSONObject.NULL)
                    put("direction", r.direction)
                    put("outcome", r.outcome?.name ?: JSONObject.NULL)
                    put("exitCode", r.exitCode ?: JSONObject.NULL)
                    put("blockedReason", r.blockedReason ?: JSONObject.NULL)
                    put("notificationSuppressed", r.notificationSuppressed)
                },
            )
        }
        val json = JSONObject().apply { put("runs", arr) }
        val stream = file.startWrite()
        try {
            stream.write(json.toString(2).toByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}
