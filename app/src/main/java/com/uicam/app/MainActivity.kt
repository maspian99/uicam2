package com.uicam.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var engine: CameraEngine
    private lateinit var gyro: GyroStab
    private var granted by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine = CameraEngine(this)
        gyro = engine.gyro   // satu sensor gyro untuk pipeline OpenGL

        // impor LUT .cube dari penyimpanan
        val lutPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) engine.importLut(uri)
        }
        engine.onImportLut = { lutPicker.launch(arrayOf("*/*")) }

        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= 28) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE

        val launcher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r[Manifest.permission.CAMERA] == true && !granted) { granted = true; engine.start(this) }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            granted = true; engine.start(this)
            if (Build.VERSION.SDK_INT <= 28 || ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                launcher.launch(perms.toTypedArray())
        } else launcher.launch(perms.toTypedArray())

        setContent {
            if (granted) CameraScreen(engine, gyro)
            else Box(Modifier.fillMaxSize().background(Color.Black))
        }
    }

    override fun onPause() { super.onPause(); if (::engine.isInitialized) engine.onPause() }
    override fun onResume() { super.onResume(); if (::engine.isInitialized) engine.onResume() }

    // Tombol volume = shutter
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0 && granted) lifecycleScope.launch { engine.shutter() }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
