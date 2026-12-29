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
    private lateinit var zoomLabel: TextView
    private lateinit var offsetSeek: SeekBar
    private lateinit var offsetLabel: TextView
    private lateinit var wifiButton: Button
    private lateinit var reconnectButton: Button
    private lateinit var rotateCheck: CheckBox
    private lateinit var invertCheck: CheckBox
    private lateinit var circleCheck: CheckBox

    private var client: SuearStreamClient? = null

    // Read by the background thread via the constructor lambda below;
    // @Volatile keeps updates from the UI thread visible to it.
    @Volatile private var zoomLevel = 1.0f
    @Volatile private var rotateEnabled = true
    // Reverse is the direction that compensates correctly on the user's
    // unit (verified on tablet), so it is the default.
    @Volatile private var invertRotation = true
    @Volatile private var circleMode = false
    @Volatile private var rotationOffset = 0f

    companion object {
        // Bumped so the new defaults (offset 90°) actually reach devices
        // that already saved the old ones - a one-time settings reset.
        private const val PREFS_NAME = "ear_scope_prefs2"
        private const val KEY_ROTATE = "auto_rotate"
        private const val KEY_INVERT = "invert_rotation"
        private const val KEY_CIRCLE = "circle_view"
        private const val KEY_OFFSET = "rotation_offset"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        imageView = findViewById(R.id.imageView)
        statusText = findViewById(R.id.statusText)
        zoomSeek = findViewById(R.id.zoomSeek)
        zoomLabel = findViewById(R.id.zoomLabel)
        offsetSeek = findViewById(R.id.offsetSeek)
        offsetLabel = findViewById(R.id.offsetLabel)
        wifiButton = findViewById(R.id.wifiButton)
        reconnectButton = findViewById(R.id.reconnectButton)
        rotateCheck = findViewById(R.id.rotateCheck)
        invertCheck = findViewById(R.id.invertCheck)
        circleCheck = findViewById(R.id.circleCheck)

        // SeekBar 0..200 maps to zoom 0.5x..2.5x; the XML initial
        // progress (50 = 1.0x) is synced into zoomLevel below so the
        // thumb position and the applied zoom always agree - previously
        // the thumb started at 100 while zoomLevel stayed 1.0, and the
        // label showed no value at all.
        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                zoomLevel = 0.5f + progress / 100f
                zoomLabel.text = getString(R.string.zoom_value, zoomLevel)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        zoomLevel = 0.5f + zoomSeek.progress / 100f
        zoomLabel.text = getString(R.string.zoom_value, zoomLevel)

        // Rotation offset: SeekBar 0..360 maps to -180..+180 degrees,
        // 180 = 0 (no manual adjustment).
        offsetSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                rotationOffset = (progress - 180).toFloat()
                offsetLabel.text = getString(R.string.offset_value, rotationOffset.toInt())
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Rotation/view settings, persisted across app restarts.
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        rotateEnabled = prefs.getBoolean(KEY_ROTATE, true)
        invertRotation = prefs.getBoolean(KEY_INVERT, true)
        circleMode = prefs.getBoolean(KEY_CIRCLE, false)
        // Offset defaults to +90° (slider position 270; 180 would be 0°).
        rotationOffset = prefs.getInt(KEY_OFFSET, 90).toFloat()
        rotateCheck.isChecked = rotateEnabled
        invertCheck.isChecked = invertRotation
        circleCheck.isChecked = circleMode
        // Setting the progress fires the listener above, which syncs
        // rotationOffset and the label to the persisted value.
        offsetSeek.progress = rotationOffset.toInt() + 180

        rotateCheck.setOnCheckedChangeListener { _, checked ->
            rotateEnabled = checked
            prefs.edit().putBoolean(KEY_ROTATE, checked).apply()
        }
        invertCheck.setOnCheckedChangeListener { _, checked ->
            invertRotation = checked
            prefs.edit().putBoolean(KEY_INVERT, checked).apply()
        }
        circleCheck.setOnCheckedChangeListener { _, checked ->
            circleMode = checked
            prefs.edit().putBoolean(KEY_CIRCLE, checked).apply()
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
            { invertRotation },
            { circleMode },
            { rotationOffset }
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
