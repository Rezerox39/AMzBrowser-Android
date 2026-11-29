package com.amz.browser.shield

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.TimeUnit

class BlocklistManager private constructor(private val context: Context) {

    @Volatile
    private var blockedHosts: HashSet<String> = HashSet()

    private val urlPathPatterns = listOf(
        "/pagead/",
        "/adserver",
        "doubleclick",
        "/ads/",
        "/ad-banner",
        "/popunder",
        "/popads",
        "googlesyndication",
        "googleadservices"
    )

    private val cachedHostsFile = File(context.filesDir, "amz_shield_hosts.txt")
    private val metaFile = File(context.filesDir, "amz_shield_updated_at.txt")

    suspend fun initializeAndRefreshIfNeeded() = withContext(Dispatchers.IO) {
        // The bundled list and the last good cached download are always loaded
        // first, so a rejected remote response can never leave Shield empty.
        loadFromLocal()
        val lastUpdated = metaFile.takeIf { it.exists() }?.readText()?.toLongOrNull() ?: 0L
        val elapsedHours = TimeUnit.MILLISECONDS.toHours(System.currentTimeMillis() - lastUpdated)
        if (elapsedHours >= 24L) {
            runCatching { refreshFromRemoteLists() }
        }
    }

    private fun loadFromLocal() {
        val next = HashSet<String>(16_384)
        runCatching {
            context.assets.open("blocklist_hosts.txt").bufferedReader().useLines { lines ->
                lines.forEach { parseHostLine(it)?.let(next::add) }
            }
        }
        if (cachedHostsFile.exists()) {
            runCatching {
                cachedHostsFile.bufferedReader().useLines { lines ->
                    lines.forEach { parseHostLine(it)?.let(next::add) }
                }
            }
        }
        blockedHosts = next
    }

    private fun refreshFromRemoteLists() {
        val sources = listOf(
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext",
            "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
        )
        val merged = HashSet<String>(65_536)
        var acceptedSources = 0

        sources.forEach { endpoint ->
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 12_000
                requestMethod = "GET"
            }
            try {
                if (conn.contentLength > MAX_DOWNLOAD_BYTES) return@forEach
                if (conn.responseCode in 200..299) {
                    val parsed = HashSet<String>(16_384)
                    var bytesRead = 0
                    conn.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            bytesRead += line.toByteArray().size + 1
                            if (bytesRead > MAX_DOWNLOAD_BYTES) break
                            parseHostLine(line)?.let { parsed.add(it) }
                            if (parsed.size >= MAX_HOSTS) break
                        }
                    }
                    if (parsed.size >= MIN_REMOTE_HOSTS) {
                        merged.addAll(parsed)
                        acceptedSources++
                    }
                }
            } finally {
                conn.disconnect()
            }
        }

        // Only replace the persisted cache after at least one complete,
        // validated source. Otherwise the previous good copy stays in place.
        if (acceptedSources == 0 || merged.size < MIN_REMOTE_HOSTS) return
        val trimmed = merged.take(MAX_HOSTS)
        cachedHostsFile.writeText(trimmed.sorted().joinToString("\n"))
        metaFile.writeText(System.currentTimeMillis().toString())
        val combined = HashSet(blockedHosts)
        combined.addAll(trimmed)
        blockedHosts = combined
    }

    private fun parseHostLine(raw: String): String? {
        val trimmed = raw.substringBefore('#').trim().lowercase()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split(Regex("\\s+"))
        val host = when {
            parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1") -> parts[1]
            parts.size == 1 -> parts[0]
            else -> return null
        }
        if (host.length > 253) return null
        if (host == "localhost" || host == "0.0.0.0" || !SAFE_HOST.matches(host)) return null
        if (IPV4.matches(host)) return null
        return host
    }

    fun shouldBlock(rawUrl: String): Boolean {
        val lower = rawUrl.lowercase()
        for (i in urlPathPatterns.indices) {
            if (lower.contains(urlPathPatterns[i])) return true
        }
        val host = runCatching { URI(rawUrl).host?.lowercase() }.getOrNull() ?: return false
        val snapshot = blockedHosts
        if (snapshot.contains(host)) return true

        var dot = host.indexOf('.')
        while (dot != -1) {
            val parent = host.substring(dot + 1)
            if (snapshot.contains(parent)) return true
            dot = host.indexOf('.', dot + 1)
        }
        return false
    }

    companion object {
        private const val MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024
        private const val MAX_HOSTS = 100_000
        private const val MIN_REMOTE_HOSTS = 500

        private val SAFE_HOST = Regex(
            "^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$"
        )
        private val IPV4 = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")

        @Volatile
        private var instance: BlocklistManager? = null

        fun getInstance(context: Context): BlocklistManager =
            instance ?: synchronized(this) {
                instance ?: BlocklistManager(context.applicationContext).also { instance = it }
            }
    }
}
