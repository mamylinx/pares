package com.pares.app.sync

import android.content.Context
import android.util.Log
import java.io.File

internal class NativeBinaries(private val context: Context) {
    companion object {
        private const val TAG = "pares"
    }

    fun resolveNativeBinary(vararg names: String): File? {
        val dir = File(context.applicationInfo.nativeLibraryDir)
        return names.map { File(dir, it) }.firstOrNull { it.exists() && it.canExecute() }
            ?: names.map { File(dir, it) }.firstOrNull { it.exists() }
    }

    fun probeOne(label: String, candidates: List<String>, arg: String): BinaryProbeResult {
        val file = resolveNativeBinary(*candidates.toTypedArray())
            ?: return BinaryProbeResult(label, "NOT FOUND in ${context.applicationInfo.nativeLibraryDir}", -1, "")
        return try {
            val proc = ProcessBuilder(file.absolutePath, arg)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            Log.i(TAG, "Probe $label (${file.name}) exit=$code")
            BinaryProbeResult(label, file.absolutePath, code, out.take(400))
        } catch (t: Throwable) {
            BinaryProbeResult(label, file.absolutePath, -1, t.message ?: t.javaClass.simpleName)
        }
    }
}
