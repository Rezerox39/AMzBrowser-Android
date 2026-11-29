package com.amz.browser

import android.net.Uri
import android.os.Bundle
import android.webkit.ValueCallback
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.amz.browser.download.BrowserServices
import com.amz.browser.download.SwiftDownloadEngine
import com.amz.browser.shield.BlocklistManager
import com.amz.browser.ui.screens.AMzBrowserRoot
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    private fun deliverFileResult(uris: Array<Uri>?) {
        // WebChromeClient expects null when the chooser is cancelled.
        pendingFileCallback?.onReceiveValue(uris?.takeIf { it.isNotEmpty() })
        pendingFileCallback = null
    }

    private val singleFilePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> deliverFileResult(uri?.let { arrayOf(it) }) }

    private val multiFilePicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> deliverFileResult(uris.toTypedArray()) }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashReporter.install(applicationContext)
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (BrowserServices.downloadEngine !is SwiftDownloadEngine) {
            BrowserServices.downloadEngine = SwiftDownloadEngine(applicationContext)
        }

        val blocklist = BlocklistManager.getInstance(applicationContext)
        lifecycleScope.launch {
            blocklist.initializeAndRefreshIfNeeded()
        }

        val initialUrl = intent?.dataString

        setContent {
            AMzBrowserRoot(
                initialUrl = initialUrl,
                onRequestFileChooser = { callback, mimeTypes, allowMultiple ->
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = callback
                    val types = mimeTypes.ifEmpty { arrayOf("*/*") }
                    if (allowMultiple) {
                        multiFilePicker.launch(types)
                    } else {
                        singleFilePicker.launch(types)
                    }
                }
            )
        }
    }

    override fun onDestroy() {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
        super.onDestroy()
    }
}
