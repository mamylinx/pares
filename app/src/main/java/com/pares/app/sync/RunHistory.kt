package com.pares.app.sync

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal class RunHistory(private val filesDir: File, private val fileLock: Any) {
    companion object {
        private const val RUN_LOG_FILE = "run_log.json"
        private const val MAX_RUN_RECORDS = 10
    }

    fun readRunLog(): RunLogState {
        val file = File(filesDir, RUN_LOG_FILE)
        if (!file.exists()) return RunLogState()
        return runCatching {
            val json = JSONObject(file.readText())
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

    fun upsertRunRecord(record: RunRecord): RunLogState = synchronized(fileLock) {
        val current = readRunLog()
        val filtered = current.runs.filterNot { it.runId == record.runId }
        val updatedRuns = (listOf(record) + filtered).take(MAX_RUN_RECORDS)
        val updated = current.copy(runs = updatedRuns)
        writeRunLog(updated)
        updated
    }

    fun writeRunLog(state: RunLogState) {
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
        val json = JSONObject().apply {
            put("runs", arr)
        }
        File(filesDir, RUN_LOG_FILE).writeText(json.toString(2))
    }
}
