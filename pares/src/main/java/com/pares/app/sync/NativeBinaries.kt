package com.pares.app.sync

import android.content.Context
import java.io.File

internal class NativeBinaries(private val context: Context) {
    fun rsync(): File? = resolve("librsync.so", "rsync")

    fun dbclient(): File? = resolve("libdbclient.so", "dbclient")

    fun dropbearKey(): File? = resolve("libdropbearkey.so", "dropbearkey")

    fun dropbearConvert(): File? = resolve("libdropbearconvert.so", "dropbearconvert")

    fun requireRsync(): File = rsync() ?: error("Missing native rsync binary")

    fun requireDbclient(): File = dbclient() ?: error("Missing native dbclient binary")

    fun requireDropbearKey(): File = dropbearKey() ?: error("Missing native dropbearkey binary")

    fun requireDropbearConvert(): File = dropbearConvert() ?: error("Missing native dropbearconvert binary")

    private fun resolve(vararg names: String): File? {
        val dir = File(context.applicationInfo.nativeLibraryDir)
        return names.map { File(dir, it) }.firstOrNull { it.exists() && it.canExecute() }
            ?: names.map { File(dir, it) }.firstOrNull { it.exists() }
    }
}
