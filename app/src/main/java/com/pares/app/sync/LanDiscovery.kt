package com.pares.app.sync

import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object LanDiscovery {
    private const val CONNECT_TIMEOUT_MS = 350
    private const val BANNER_TIMEOUT_MS = 500
    private const val SCAN_THREADS = 32

    fun parseHostKeyTokens(hostPubKey: String): Pair<String, String>? {
        val trimmed = hostPubKey.trim()
        if (trimmed.contains('\n') || trimmed.contains('\r')) return null
        val tokens = trimmed.split(Regex("\\s+")).take(2)
        if (tokens.size != 2) return null
        if (!tokens[0].matches(Regex("[A-Za-z0-9@._+-]+"))) return null
        if (!tokens[1].matches(Regex("[A-Za-z0-9+/=]+"))) return null
        return tokens[0] to tokens[1]
    }

    /**
     * Scans the local IPv4 /24 subnet on [network] for an SSH server on [port]
     * whose host key matches [hostPubKey].
     */
    fun discoverByHostKey(
        cm: ConnectivityManager,
        network: Network,
        dbclient: File,
        port: Int,
        hostPubKey: String,
        cacheDir: File,
    ): String? {
        val (keyType, keyBase64) = parseHostKeyTokens(hostPubKey)
            ?: error("Paste the workstation SSH public host key first")
        val candidates = candidateIps(cm, network)
        if (candidates.isEmpty()) return null

        val sshHosts = findSshBannerHosts(network, candidates, port)
        if (sshHosts.isEmpty()) return null

        val tempHome = Files.createTempDirectory(cacheDir.toPath(), "lan-probe-").toFile()
        return try {
            val dotSsh = File(tempHome, ".ssh").apply { mkdirs() }
            val knownHosts = File(dotSsh, "known_hosts")
            for (ip in sshHosts) {
                knownHosts.writeText("$ip $keyType $keyBase64\n")
                if (verifyHostKeyWithDbclient(dbclient, tempHome, ip, port)) {
                    return ip
                }
            }
            null
        } finally {
            tempHome.deleteRecursively()
        }
    }

    private fun candidateIps(cm: ConnectivityManager, network: Network): List<String> {
        val linkProps = cm.getLinkProperties(network) ?: return emptyList()
        val ipv4Link = linkProps.linkAddresses.firstOrNull { link ->
            val addr = link.address
            addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress
        } ?: return emptyList()

        val bytes = ipv4Link.address.address
        val ownIp = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)

        // Cap scan to the /24 containing the device IP (max 253 hosts).
        val effectivePrefix = ipv4Link.prefixLength.coerceIn(24, 30)
        val mask = (-1 shl (32 - effectivePrefix))
        val networkAddr = ownIp and mask
        val broadcastAddr = ownIp or mask.inv()

        val result = ArrayList<String>(254)
        for (ip in (networkAddr + 1) until broadcastAddr) {
            if (ip != ownIp) {
                result.add(
                    "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}",
                )
            }
        }
        return result
    }

    private fun findSshBannerHosts(network: Network, candidates: List<String>, port: Int): List<String> {
        val pool = Executors.newFixedThreadPool(SCAN_THREADS)
        return try {
            val tasks = candidates.map { ip ->
                Callable {
                    runCatching {
                        network.socketFactory.createSocket().use { socket ->
                            socket.soTimeout = BANNER_TIMEOUT_MS
                            socket.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
                            val line = socket.getInputStream().bufferedReader().readLine()
                            if (line != null && line.startsWith("SSH-2.0-")) ip else null
                        }
                    }.getOrNull()
                }
            }
            pool.invokeAll(tasks).mapNotNull { runCatching { it.get() }.getOrNull() }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun verifyHostKeyWithDbclient(
        dbclient: File,
        tempHome: File,
        ip: String,
        port: Int,
    ): Boolean {
        val process = ProcessBuilder(
            dbclient.absolutePath,
            "-o", "BatchMode=yes",
            "-p", port.toString(),
            "-l", "pp-sync-probe",
            ip,
            "true",
        ).apply {
            environment()["HOME"] = tempHome.absolutePath
            redirectErrorStream(true)
        }.start()

        val finished = process.waitFor(3, TimeUnit.SECONDS)
        val output = if (finished) {
            process.inputStream.bufferedReader().readText()
        } else {
            process.destroyForcibly()
            return false
        }

        val lower = output.lowercase()
        if ("mismatch" in lower || "not in the trusted hosts file" in lower || "connect failed" in lower) {
            return false
        }
        return process.exitValue() == 0 ||
            "no auth methods" in lower ||
            "permission denied" in lower ||
            "publickey" in lower ||
            "authentication" in lower
    }

    fun postMain(block: () -> Unit) {
        Handler(Looper.getMainLooper()).post(block)
    }
}
