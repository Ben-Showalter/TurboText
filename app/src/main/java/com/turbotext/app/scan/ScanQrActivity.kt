// From TurboCal (github.com/Ben-Showalter/TurboCal), app/src/main/java/com/turbocal/app/ui/scan/ScanQrActivity.kt,
// by way of TurboType (branch claude/fireworks-voice, app/src/main/java/com/turbotype/app/scan/ScanQrActivity.kt).
// Modified for TurboText: package name and log tag; built on a plain AppCompatActivity (no
// BaseScreen): the title, preview and hint are made in code, Options (right soft key or MENU) is
// caught in dispatchKeyEvent; colours are TurboText's (black and white, like its other screens); the buzz is a local vibrate().
@file:Suppress("DEPRECATION") // android.hardware.Camera: the one camera API that behaves the same on API 24-34 and Kyocera's HAL.

package com.turbotext.app.scan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Camera
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.turbotext.app.R
import java.util.concurrent.Executors

/**
 * Voice setup > Scan QR setup code. Shows the back camera and decodes preview frames until it
 * finds a QR code, then returns its text as [EXTRA_TEXT]. The text holds a secret (the voice
 * key): it is never logged or stored here.
 *
 * Keys: OK toggles the light (when the phone has one); Options or Back cancels.
 * The caller asks for the CAMERA permission before opening this screen.
 */
class ScanQrActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var preview: SurfaceView
    private lateinit var frame: FrameLayout
    private var camera: Camera? = null
    private var previewWidth = 0
    private var previewHeight = 0
    private var surfaceReady = false
    private var resumed = false
    private var torchOn = false
    private var hasTorch = false

    /** Frames are decoded one at a time on this thread; frames arriving meanwhile are not requested. */
    private val decodeThread = Executors.newSingleThreadExecutor()
    private val decoder = QrDecoder()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var found = false

    private val refocus = object : Runnable {
        override fun run() {
            val cam = camera ?: return
            try {
                cam.autoFocus { _, _ -> }
            } catch (e: RuntimeException) {
                // focusing while the preview stops; the next round retries
            }
            main.postDelayed(this, AUTOFOCUS_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preview = SurfaceView(this).apply { isFocusable = false }
        frame = FrameLayout(this).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setOnClickListener { toggleTorch() }
            addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(TextView(this@ScanQrActivity).apply {
                text = getString(R.string.scan_hint)
                setTextColor(TEXT_COLOR)
                setBackgroundColor(SURFACE_COLOR)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                paint.isFakeBoldText = true
                maxLines = 1
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(2), dp(4), dp(2))
                isFocusable = false
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND_COLOR)
        }
        root.addView(TextView(this).apply {
            text = getString(R.string.scan_title)
            setTextColor(TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            paint.isFakeBoldText = true
            maxLines = 1
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isFocusable = false
        })
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        preview.holder.addCallback(this)
        frame.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            finish() // the caller explains how to allow it
            return
        }
        if (surfaceReady) startCamera()
    }

    override fun onPause() {
        resumed = false
        stopCamera()
        super.onPause()
    }

    override fun onDestroy() {
        decodeThread.shutdownNow()
        super.onDestroy()
    }

    private var optionsDown = false

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    /** Options (right soft key or MENU) cancels, like Back. Whole press consumed. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_SOFT_RIGHT || code == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) optionsDown = true
            if (event.action == KeyEvent.ACTION_UP && (optionsDown || code == KeyEvent.KEYCODE_SOFT_RIGHT)) {
                optionsDown = false
                cancel()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun vibrate(ms: Long) {
        try {
            val v = getSystemService(VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms)
            }
        } catch (e: Exception) {
            // no buzz; the scan still worked
        }
    }

    private fun cancel() {
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        if (resumed) startCamera()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stopCamera()
    }

    private fun startCamera() {
        if (camera != null || found) return
        val cam = try {
            openBackCamera()
        } catch (e: RuntimeException) {
            Log.w(TAG, "camera open failed: ${e.javaClass.simpleName}")
            null
        }
        if (cam == null) {
            showCameraFailed()
            return
        }
        camera = cam
        try {
            val params = cam.parameters
            val size = pickPreviewSize(params.supportedPreviewSizes)
            params.setPreviewSize(size.width, size.height)
            previewWidth = size.width
            previewHeight = size.height
            val modes = params.supportedFocusModes.orEmpty()
            val continuous = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in modes
            when {
                continuous -> params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                Camera.Parameters.FOCUS_MODE_AUTO in modes -> params.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
            }
            hasTorch = Camera.Parameters.FLASH_MODE_TORCH in params.supportedFlashModes.orEmpty()
            if (hasTorch) params.flashMode = if (torchOn) Camera.Parameters.FLASH_MODE_TORCH else Camera.Parameters.FLASH_MODE_OFF
            cam.parameters = params
            cam.setDisplayOrientation(displayOrientation())
            cam.setPreviewDisplay(preview.holder)
            cam.startPreview()
            if (!continuous && Camera.Parameters.FOCUS_MODE_AUTO in modes) main.post(refocus)
            requestFrame()
        } catch (e: Exception) {
            Log.w(TAG, "camera start failed: ${e.javaClass.simpleName}")
            stopCamera()
            showCameraFailed()
        }
    }

    private fun stopCamera() {
        main.removeCallbacks(refocus)
        val cam = camera ?: return
        camera = null
        try {
            cam.setPreviewCallback(null)
            cam.stopPreview()
        } catch (e: RuntimeException) {
            // already stopped
        }
        cam.release()
    }

    private fun openBackCamera(): Camera? {
        val info = Camera.CameraInfo()
        for (i in 0 until Camera.getNumberOfCameras()) {
            Camera.getCameraInfo(i, info)
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return Camera.open(i)
        }
        return if (Camera.getNumberOfCameras() > 0) Camera.open(0) else null
    }

    /** About 640×480: enough detail for a dense code, small enough to decode quickly on a Snapdragon 215. */
    private fun pickPreviewSize(sizes: List<Camera.Size>): Camera.Size =
        sizes.filter { it.width * it.height <= 1280 * 720 }
            .minByOrNull { Math.abs(it.width * it.height - 640 * 480) }
            ?: sizes.minByOrNull { it.width * it.height }!!

    private fun displayOrientation(): Int {
        val info = Camera.CameraInfo()
        val id = (0 until Camera.getNumberOfCameras()).firstOrNull {
            Camera.getCameraInfo(it, info)
            info.facing == Camera.CameraInfo.CAMERA_FACING_BACK
        } ?: 0
        Camera.getCameraInfo(id, info)
        val degrees = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (info.orientation - degrees + 360) % 360
    }

    private fun requestFrame() {
        val cam = camera ?: return
        if (found) return
        try {
            cam.setOneShotPreviewCallback { data, _ -> onFrame(data) }
        } catch (e: RuntimeException) {
            // camera released meanwhile
        }
    }

    private fun onFrame(data: ByteArray?) {
        val w = previewWidth
        val h = previewHeight
        if (data == null || data.size < w * h || found || decodeThread.isShutdown) {
            requestFrame()
            return
        }
        decodeThread.execute {
            val text = try {
                decoder.decode(data, w, h)
            } catch (e: RuntimeException) {
                null
            }
            main.post { if (text != null) onFound(text) else requestFrame() }
        }
    }

    private fun onFound(text: String) {
        if (found || isFinishing) return
        found = true
        stopCamera()
        vibrate(80)
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
        finish()
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        if (!hasTorch) return
        torchOn = !torchOn
        try {
            cam.parameters = cam.parameters.apply {
                flashMode = if (torchOn) Camera.Parameters.FLASH_MODE_TORCH else Camera.Parameters.FLASH_MODE_OFF
            }
        } catch (e: RuntimeException) {
            torchOn = false
        }
    }

    private fun showCameraFailed() {
        if (isFinishing) return
        val dialog = AlertDialog.Builder(this)
            .setMessage(R.string.scan_camera_failed)
            .setPositiveButton(R.string.scan_retry) { _, _ -> if (resumed && surfaceReady) startCamera() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancel() }
            .setOnCancelListener { cancel() }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    companion object {
        const val EXTRA_TEXT = "text"
        private const val TAG = "TurboTextScan"
        private const val AUTOFOCUS_MS = 2000L
        private const val BACKGROUND_COLOR = 0xFF000000.toInt()
        private const val SURFACE_COLOR = 0xFF222222.toInt()
        private const val TEXT_COLOR = 0xFFFFFFFF.toInt()
    }
}
