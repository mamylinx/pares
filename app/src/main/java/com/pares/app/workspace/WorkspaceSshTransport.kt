package com.pares.app.workspace

import com.pares.app.model.PairingConfig
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

internal class WorkspaceSshTransport(
    private val config: PairingConfig,
    ssh: File,
    private val rsync: File,
    private val sshHome: File,
    private val wifiLost: () -> Boolean,
) {
    private val transport = listOf(
        ssh.absolutePath, "-o", "BatchMode=yes", "-i", config.inboxKeyPath,
        "-p", config.port.toString(), "-l", config.inboxUser,
    )

    fun control(action: String, request: JSONObject = JSONObject()): JSONObject {
        val response = JSONObject(command(transport + listOf(config.host, "pp-sync-workspace-v1"), request.put("action", action).toString()))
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
        check(!wifiLost()) { "Wi-Fi disconnected" }
        val process = ProcessBuilder(args).apply { environment()["HOME"] = sshHome.absolutePath }.start()
        val stderr = StringBuilder()
        val errors = thread(isDaemon = true) {
            runCatching {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach {
                        stderr.appendLine(it)
                        if (stderr.length > 1400) stderr.delete(0, stderr.length - 1400)
                    }
                }
            }
        }
        val stdout = java.io.ByteArrayOutputStream()
        val output = thread(isDaemon = true) {
            runCatching {
                process.inputStream.use { stream ->
                    val bytes = ByteArray(8192)
                    while (true) {
                        val n = stream.read(bytes)
                        if (n < 0) break
                        if (stdout.size() + n > 16 * 1024 * 1024) {
                            process.destroyForcibly()
                            break
                        }
                        stdout.write(bytes, 0, n)
                    }
                }
            }
        }
        try {
            if (input != null) process.outputStream.bufferedWriter().use { it.write(input) }
            else process.outputStream.close()
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                check(!wifiLost()) { "Wi-Fi disconnected" }
                check(System.nanoTime() < deadline) { "Workspace operation timed out" }
            }
            output.join(2000)
            errors.join(2000)
            check(!output.isAlive && !errors.isAlive) { "Workspace command did not close its streams" }
            check(process.exitValue() == 0) { stderr.toString().trim().ifEmpty { "Workspace transport failed" } }
            return stdout.toString(Charsets.UTF_8.name())
        } finally {
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }
}
