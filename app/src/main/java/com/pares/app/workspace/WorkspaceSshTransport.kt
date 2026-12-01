package com.pares.app.workspace

import com.pares.app.model.PairingConfig
import com.pares.app.sync.ProcessRunner
import java.io.File
import org.json.JSONObject

/**
 * A failed SSH/rsync invocation. [connectionFailure] is true when the host
 * looks unreachable or changed, which lets the sync session try re-discovery.
 */
internal class WorkspaceTransportException(
    message: String,
    val connectionFailure: Boolean,
) : IllegalStateException(message)

internal class WorkspaceSshTransport(
    private val config: PairingConfig,
    ssh: File,
    private val rsync: File,
    private val sshHome: File,
    private val wifiLost: () -> Boolean,
) {
    private companion object {
        val CONNECTION_HINTS = listOf(
            "connect failed",
            "connection refused",
            "connection reset",
            "connection closed",
            "broken pipe",
            "timed out",
            "no route to host",
            "unreachable",
        )
    }

    private val runner = ProcessRunner()
    private val transport = listOf(
        ssh.absolutePath, "-o", "BatchMode=yes", "-i", config.inboxKeyPath,
        "-p", config.port.toString(), "-l", config.inboxUser,
    )

    fun control(action: String, request: JSONObject = JSONObject()): JSONObject {
        val response = JSONObject(command(transport + listOf(config.host, "pares-workspace-v1"), request.put("action", action).toString()))
        check(response.getBoolean("ok")) { response.optString("error", "Linux workspace operation failed") }
        return response
    }

    fun transfer(id: String, path: File, upload: Boolean) {
        val shell = transport.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
        val remote = "${config.host}::stage$id/"
        val endpoints = if (upload) listOf(path.absolutePath, remote) else listOf(remote + "item", path.absolutePath + "/")
        command(listOf(rsync.absolutePath, "-r", "--checksum", "--fsync", WorkspaceFilesystem.partialArgument(), "-e", shell) + endpoints)
    }

    private fun command(args: List<String>, input: String? = null): String {
        if (wifiLost()) throw WorkspaceTransportException("Wi-Fi disconnected", connectionFailure = false)
        val result = try {
            runner.run(
                command = args,
                environment = mapOf("HOME" to sshHome.absolutePath),
                input = input,
                timeoutMs = 5 * 60 * 1000L,
                maxStdoutBytes = 16 * 1024 * 1024,
                maxStderrBytes = 1_400,
                abort = {
                    if (wifiLost()) throw WorkspaceTransportException("Wi-Fi disconnected", connectionFailure = false)
                    false
                },
            )
        } catch (error: WorkspaceTransportException) {
            throw error
        } catch (error: IllegalStateException) {
            // ProcessRunner reports timeouts, stream failures, and aborts here.
            throw WorkspaceTransportException(
                error.message ?: "Workspace transport failed",
                connectionFailure = true,
            )
        }
        if (result.exitCode != 0) {
            val detail = result.stderr.trim().ifEmpty { "Workspace transport failed" }
            val text = detail.lowercase()
            throw WorkspaceTransportException(detail, connectionFailure = CONNECTION_HINTS.any { it in text })
        }
        return result.stdout
    }
}
