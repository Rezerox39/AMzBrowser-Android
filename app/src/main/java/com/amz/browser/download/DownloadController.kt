package com.amz.browser.download

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.amz.browser.download.engine.DownloadEngine
import com.amz.browser.download.engine.DownloadHandle
import com.amz.browser.download.engine.DownloadRequest
import com.amz.browser.download.engine.DownloadSnapshot
import com.amz.browser.download.engine.DownloadStatus
import com.amz.browser.download.engine.FileNames
import com.amz.browser.download.engine.HttpClients
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide holder so a rotation or Activity recreation keeps the download
 * list, pause/resume controls and in-flight transfers. The process itself is
 * still the lifetime limit, exactly like the rest of the browser.
 */
object DownloadHost {
    @Volatile
    private var controller: DownloadController? = null

    fun get(context: Context): DownloadController {
        controller?.let { return it }
        return synchronized(this) {
            controller ?: DownloadController(context.applicationContext).also { controller = it }
        }
    }
}

/**
 * Android adapter for the proven segmented download engine. The engine itself is
 * platform-free; this class only supplies app storage, publication and lifecycle.
 */
class DownloadController(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine = DownloadEngine(HttpClients.shared)
    private val publisher = AmzDownloadPublisher(appContext)
    private val partsDir = File(appContext.filesDir, "amz-download-parts").apply { mkdirs() }
    private val handles = ConcurrentHashMap<String, DownloadHandle>()
    private val notified = ConcurrentHashMap.newKeySet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _snapshots = MutableStateFlow<Map<String, DownloadSnapshot>>(emptyMap())
    val snapshots: StateFlow<Map<String, DownloadSnapshot>> = _snapshots.asStateFlow()

    private fun notify(message: String) {
        mainHandler.post { Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show() }
    }

    fun enqueue(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        if (_snapshots.value.values.any { it.url == url && it.status.isActive }) {
            notify("Download already in progress")
            return
        }
        val id = UUID.randomUUID().toString()
        val name = FileNames.fromContentDisposition(contentDisposition)
            ?: FileNames.fromUrl(url)
            ?: "download-${System.currentTimeMillis()}"
        val headers = buildMap {
            if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
            if (!mimeType.isNullOrBlank()) put("Accept", mimeType)
        }
        val request = DownloadRequest(
            id = id,
            url = url,
            destinationDir = partsDir,
            segments = 8,
            fileNameOverride = FileNames.sanitize(name) ?: "download",
            headers = headers,
            mimeTypeHint = mimeType,
        )
        val handle = engine.start(request, publisherOverride = publisher)
        handles[id] = handle
        scope.launch {
            handle.state.collect { snapshot ->
                _snapshots.value = _snapshots.value + (id to snapshot)
                when {
                    snapshot.status == DownloadStatus.Completed && notified.add(id) ->
                        notify("Downloaded ${snapshot.fileName}")
                    snapshot.status == DownloadStatus.Failed && notified.add(id) ->
                        notify("Download failed: ${snapshot.error?.message ?: "unknown error"}")
                }
            }
        }
        notify("Starting ${request.fileNameOverride}")
    }

    fun pause(id: String) {
        scope.launch { handles[id]?.pause() }
    }

    fun resume(id: String) {
        scope.launch { handles[id]?.resume() }
    }

    fun cancel(id: String) {
        scope.launch {
            handles[id]?.cancel()
            handles.remove(id)
            notified.remove(id)
        }
    }

    fun clearCompleted() {
        val completed = _snapshots.value.filter { it.value.status.isTerminal }.keys
        if (completed.isEmpty()) return
        _snapshots.value = _snapshots.value - completed
        completed.forEach {
            handles.remove(it)
            notified.remove(it)
        }
    }

    /**
     * Stops collecting telemetry when the Activity goes away. Engine sessions own
     * their own scope, so an in-flight download can still finish and publish.
     */
    fun shutdown() {
        handles.clear()
        notified.clear()
        _snapshots.value = emptyMap()
        scope.cancel()
    }
}
