package com.example.seamless

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.seamless.ui.theme.SeamlessTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TransferManager.init(this)
        TransferService.ensureChannels(this)

        // Runtime permissions. The background service is NOT started here any more —
        // it only runs while something is actually being sent or received.
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            // Android 9 and older need this to save received files into Downloads.
            wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
        }

        setContent {
            SeamlessTheme {
                SeamlessApp()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        TransferManager.appInForeground = true
    }

    override fun onStop() {
        TransferManager.appInForeground = false
        super.onStop()
    }
}
