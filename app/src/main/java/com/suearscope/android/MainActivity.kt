package com.suearscope.android

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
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

    private var client: SuearStreamClient? = null

    // Read by the background thread via the constructor lambda below;
    // @Volatile keeps updates from the UI thread visible to it.
    @Volatile private var zoomLevel = 1.0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        imageView = findViewById(R.id.imageView)
        statusText = findViewById(R.id.statusText)
        zoomSeek = findViewById(R.id.zoomSeek)
        wifiButton = findViewById(R.id.wifiButton)
        reconnectButton = findViewById(R.id.reconnectButton)

        // SeekBar 0..200 maps to zoom 0.5x..2.5x, centred at 100 = 1.0x.
        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                zoomLevel = 0.5f + progress / 100f
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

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
        client = SuearStreamClient(this, { zoomLevel }).also { it.start() }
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
