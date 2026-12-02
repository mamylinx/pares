package com.pares.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class InfoPage { About, AppLicense, OpenSource }

private data class LicenseNotice(
    val file: String,
    val name: String,
    val terms: String,
    val sources: Map<String, String> = emptyMap(),
)

private val appLicense = LicenseNotice("pares-mit", "MIT License", "MIT")

private val licenseNotices = listOf(
    LicenseNotice("apache-2.0", "Android and JVM libraries", "Apache License 2.0"),
    LicenseNotice(
        "rsync", "rsync 3.5.2", "GPL 3.0 or later",
        mapOf(
            "rsync source" to "https://github.com/RsyncProject/rsync/releases/tag/v3.5.2",
            "Android build source" to "https://github.com/ribbons/android-rsync/tree/v3.5.2",
        ),
    ),
    LicenseNotice("popt", "popt", "MIT-style license and public-domain notice"),
    LicenseNotice("zlib", "zlib", "zlib license"),
    LicenseNotice(
        "dropbear", "Dropbear 2026.94", "MIT and bundled notices",
        mapOf(
            "Dropbear source" to "https://github.com/mkj/dropbear/releases/tag/DROPBEAR_2026.94",
            "Android build source" to "https://github.com/ribbons/android-dropbear/tree/DROPBEAR_2026.94",
        ),
    ),
    LicenseNotice("libtomcrypt", "LibTomCrypt", "Public domain or WTFPL 2.0"),
    LicenseNotice("libtommath", "LibTomMath", "Unlicense"),
    LicenseNotice("compiler-rt", "LLVM compiler runtime", "Apache License 2.0 with LLVM exceptions"),
)

@Composable
internal fun ParesInfoDialog(onClose: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(InfoPage.About) }
    var selectedFile by rememberSaveable { mutableStateOf<String?>(null) }
    val notice = licenseNotices.find { it.file == selectedFile }
    val context = LocalContext.current
    val version = remember(context) {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }
    val goBack: () -> Unit = {
        when {
            notice != null -> selectedFile = null
            page != InfoPage.About -> page = InfoPage.About
            else -> onClose()
        }
    }

    AlertDialog(
        onDismissRequest = goBack,
        title = {
            Text(
                notice?.name ?: when (page) {
                    InfoPage.About -> "About Pares"
                    InfoPage.AppLicense -> appLicense.name
                    InfoPage.OpenSource -> "Open-source licenses"
                },
            )
        },
        text = {
            when {
                notice != null -> key(notice.file) { LicenseText(notice) }
                page == InfoPage.About -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Version $version")
                    Text("Sync a folder between your Android phone and Linux workstation over Wi-Fi.")
                    TextButton(onClick = { page = InfoPage.AppLicense }) { Text("License") }
                    TextButton(onClick = { page = InfoPage.OpenSource }) { Text("Open-source licenses") }
                }
                page == InfoPage.AppLicense -> LicenseText(appLicense)
                else -> LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                    items(licenseNotices, key = { it.file }) { item ->
                        ListItem(
                            headlineContent = { Text(item.name) },
                            supportingContent = { Text(item.terms) },
                            modifier = Modifier.fillMaxWidth().clickable { selectedFile = item.file },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = if (page == InfoPage.About) null else {
            { TextButton(onClick = goBack) { Text("Back") } }
        },
    )
}

@Composable
private fun LicenseText(notice: LicenseNotice) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val paragraphs by produceState<List<String>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) {
            try {
                val text = context.assets.open("licenses/${notice.file}.txt").bufferedReader().use { it.readText() }
                val libraries = if (notice.file == "apache-2.0") {
                    val list = context.assets.open("licenses/apache-libraries.txt")
                        .bufferedReader().use { it.readLines() }
                    listOf("Libraries included in this build") + list.filter(String::isNotBlank)
                } else {
                    emptyList()
                }
                libraries + text.trim().split(Regex("\\r?\\n(?:[ \\t]*\\r?\\n)+"))
            } catch (_: IOException) {
                listOf("The license text could not be loaded.")
            }
        }
    }
    LazyColumn(
        modifier = Modifier.heightIn(max = 420.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(notice.sources.entries.toList(), key = { it.key }) { (label, url) ->
            TextButton(onClick = { uriHandler.openUri(url) }) { Text(label) }
        }
        items(paragraphs ?: listOf("Loading license…")) { paragraph ->
            Text(paragraph, style = MaterialTheme.typography.bodySmall)
        }
    }
}
