package io.jcz.predestination.exo

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.ImageView
import android.view.OrientationEventListener
import android.view.View
import android.widget.LinearLayout
import android.widget.ImageButton
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

internal class RotationTools(private val activity: Activity) : LinearLayout(activity) {
    private val prefs = activity.getSharedPreferences("orientation", Context.MODE_PRIVATE)
    private val setting = Settings.System.ACCELEROMETER_ROTATION
    private var active = false
    private var locked = false
    private var osdVisible = false
    private var physicalRotation: Int? = null
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = applyPolicy()
    }

    private val sensor = object : OrientationEventListener(activity) {
        override fun onOrientationChanged(angle: Int) {
            // Sensor angles run clockwise; Android display rotations run the opposite way.
            val quadrant = (angle + 45) / 90
            val next = when {
                angle == ORIENTATION_UNKNOWN -> null
                kotlin.math.abs(angle - quadrant * 90) <= 30 -> (4 - quadrant) % 4
                else -> null
            }
            if (physicalRotation != next) {
                physicalRotation = next
                updateButton()
            }
        }
    }

    private val rotate = ImageButton(activity).apply {
        setImageResource(R.drawable.rotate_screen)
        scaleType = ImageView.ScaleType.CENTER
        setPadding(0, 0, 0, 0)
        isFocusable = true
        setBackgroundResource(R.drawable.osd_focus)
        setOnClickListener {
            val rotation = physicalRotation ?: return@setOnClickListener
            if (!locked || !osdVisible) return@setOnClickListener
            val target = orientationFor(rotation)
            prefs.edit().putInt("manual", target).apply()
            activity.requestedOrientation = target
            updateButton()
        }
    }

    init {
        orientation = HORIZONTAL
        val density = resources.displayMetrics.density
        val size = (32 * density + 0.5f).toInt()
        val margin = (16 * density + 0.5f).toInt()
        addView(rotate, LayoutParams(size, size))
        setPadding(margin, margin, margin, 0)
        ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            view.setPadding(margin, margin + safe.top, margin + safe.right, 0)
            insets
        }
        refreshLanguage()
        visibility = View.GONE
    }

    fun refreshLanguage() {
        rotate.contentDescription = activity.tr(R.string.rotate_screen)
    }

    private fun orientationFor(rotation: Int): Int {
        val mode = activity.windowManager.defaultDisplay.mode
        val landscape = (mode.physicalWidth > mode.physicalHeight) xor (rotation % 2 == 1)
        return when {
            landscape && rotation >= 2 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            landscape -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            rotation >= 2 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    fun resume() {
        active = true
        activity.contentResolver.registerContentObserver(Settings.System.getUriFor(setting), false, observer)
        applyPolicy()
    }

    fun pause() {
        active = false
        activity.contentResolver.unregisterContentObserver(observer)
        updateSensor()
    }

    private fun applyPolicy() {
        locked = Settings.System.getInt(activity.contentResolver, setting, 0) == 0
        val target = if (locked) prefs.getInt("manual", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            else ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        if (activity.requestedOrientation != target) activity.requestedOrientation = target
        updateSensor()
    }

    fun setOsdVisible(visible: Boolean) {
        osdVisible = visible
        updateSensor()
    }

    private fun updateSensor() {
        if (active && locked && osdVisible && sensor.canDetectOrientation()) {
            sensor.enable()
        } else {
            sensor.disable()
            physicalRotation = null
        }
        updateButton()
    }

    fun updateButton() {
        val rotation = physicalRotation
        val visible = active && locked && osdVisible && rotation != null &&
            rotation != activity.windowManager.defaultDisplay.rotation
        visibility = if (visible) View.VISIBLE else View.GONE
    }
}
