package com.suearscope.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity(), StreamListener {

    private lateinit var imageView: ImageView
    private lateinit var statusText: TextView
    private lateinit var zoomSeek: SeekBar
    private lateinit var wifiButton: Button
    private lateinit var reconnectButton: Button
    private lateinit var rotateCheck: CheckBox
    private lateinit var invertCheck: CheckBox

    private var client: SuearStreamClient? = null

    // Read by the background thread via the constructor lambda below;
    // @Volatile keeps updates from the UI thread visible to it.
    @Volatile private var zoomLevel = 1.0f
    @Volatile private var rotateEnabled = true
    @Volatile private var invertRotation = false

    companion object {
        private const val PREFS_NAME = "ear_scope_prefs"
        private const val KEY_ROTATE = "auto_rotate"
        private const val KEY_INVERT = "invert_rotation"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        imageView = findViewById(R.id.imageView)
        statusText = findViewById(R.id.statusText)
        zoomSeek = findViewById(R.id.zoomSeek)
        wifiButton = findViewById(R.id.wifiButton)
        reconnectButton = findViewById(R.id.reconnectButton)
        rotateCheck = findViewById(R.id.rotateCheck)
        invertCheck = findViewById(R.id.invertCheck)

        // SeekBar 0..200 maps to zoom 0.5x..2.5x, centred at 100 = 1.0x.
        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                zoomLevel = 0.5f + progress / 100f
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Rotation settings, persisted across app restarts.
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        rotateEnabled = prefs.getBoolean(KEY_ROTATE, true)
        invertRotation = prefs.getBoolean(KEY_INVERT, false)
        rotateCheck.isChecked = rotateEnabled
        invertCheck.isChecked = invertRotation

        rotateCheck.setOnCheckedChangeListener { _, checked ->
            rotateEnabled = checked
            prefs.edit().putBoolean(KEY_ROTATE, checked).apply()
        }
        invertCheck.setOnCheckedChangeListener { _, checked ->
            invertRotation = checked
            prefs.edit().putBoolean(KEY_INVERT, checked).apply()
        }

        wifiButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
        reconnectButton.setOnClickListener {
            restartClient()
        }
    }

    override fun onResume() {
        super.onResume()
        restartClient()
    }

    override fun onPause() {
        super.onPause()
        // Stop streaming the moment the app isn't in the foreground - no
        // background network activity, ever.
        client?.stopClient()
        client = null
    }

    private fun restartClient() {
        client?.stopClient()
        statusText.text = getString(R.string.status_connecting)
        client = SuearStreamClient(
            this,
            { zoomLevel },
            { rotateEnabled },
            { invertRotation }
        ).also { it.start() }
    }

    // --- StreamListener callbacks, always invoked on the main thread ---

    override fun onFrame(bitmap: Bitmap) {
        imageView.setImageBitmap(bitmap)
    }

    override fun onStatus(message: String) {
        statusText.text = message
    }

    override fun onConnectionLost() {
        statusText.text = getString(R.string.status_lost)
    }
}
