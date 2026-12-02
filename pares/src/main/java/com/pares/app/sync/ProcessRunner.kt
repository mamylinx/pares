package com.pares.app.sync

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * One place for spawning helper processes, with timeouts, bounded output, and
 * an optional abort predicate (used to stop a transfer when Wi-Fi drops).
 */
internal class ProcessRunner {
    data class Result(val exitCode: Int, val stdout: String, val stderr: String)

    fun run(
        command: List<String>,
        environment: Map<String, String> = emptyMap(),
        input: String? = null,
        timeoutMs: Long = 15_000,
        maxStdoutBytes: Int = 256 * 1024,
        maxStderrBytes: Int = 8 * 1024,
        abort: () -> Boolean = { false },
    ): Result {
        require(command.isNotEmpty()) { "Command is empty" }
        val process = ProcessBuilder(command).apply {
            environment().putAll(environment)
        }.start()

        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val overflow = AtomicBoolean(false)

        fun drain(stream: java.io.InputStream, sink: ByteArrayOutputStream, limit: Int, rolling: Boolean) = thread(isDaemon = true) {
            runCatching {
                stream.use { inputStream ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = inputStream.read(buffer)
                        if (read < 0) break
                        synchronized(sink) {
                            if (rolling && sink.size() + read > limit) {
                                val existing = sink.toByteArray()
                                sink.reset()
                                val keep = (limit - read).coerceAtLeast(0)
                                if (keep > 0) sink.write(existing, existing.size - keep, keep)
                            }
                            val room = limit - sink.size()
                            if (room > 0) sink.write(buffer, 0, minOf(read, room))
                            if (!rolling && read > room) overflow.set(true)
                        }
                        if (overflow.get()) {
                            process.destroyForcibly()
                            break
                        }
                    }
                }
            }
        }

        val outThread = drain(process.inputStream, stdout, maxStdoutBytes, rolling = false)
        val errThread = drain(process.errorStream, stderr, maxStderrBytes, rolling = true)
        try {
            if (input != null) {
                process.outputStream.bufferedWriter().use { it.write(input) }
            } else {
                process.outputStream.close()
            }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                abort()
                check(System.nanoTime() < deadline) { "Command timed out after ${timeoutMs / 1000}s" }
            }
            outThread.join(2_000)
            errThread.join(2_000)
            check(!outThread.isAlive && !errThread.isAlive) { "Command did not close its streams" }
            check(!overflow.get()) { "Command output limit exceeded" }
            return Result(
                exitCode = process.exitValue(),
                stdout = stdout.toString(Charsets.UTF_8.name()),
                stderr = stderr.toString(Charsets.UTF_8.name()),
            )
        } finally {
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }
}
