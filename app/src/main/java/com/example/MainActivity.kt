package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.mutableStateOf
import com.example.ui.GhaddAlBasarApp
import com.example.ui.GhaddViewModel
import com.example.ui.theme.GhaddAlBasarTheme

class MainActivity : ComponentActivity() {
    private val viewModel: GhaddViewModel by viewModels()
    private val pendingBrowserUrl = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShortcutIntent(intent)
        setContent {
            GhaddAlBasarTheme {
                GhaddAlBasarApp(
                    viewModel = viewModel,
                    initialBrowserUrl = pendingBrowserUrl.value,
                    onConsumeBrowserUrl = { pendingBrowserUrl.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShortcutIntent(intent)
    }

    private fun handleShortcutIntent(intent: Intent?) {
        val url = intent?.getStringExtra(EXTRA_OPEN_BROWSER_URL) ?: return
        if (url.startsWith("https://") || url.startsWith("http://")) {
            pendingBrowserUrl.value = url
        }
    }

    companion object {
        const val EXTRA_OPEN_BROWSER_URL = "extra_open_browser_url"
    }
}
