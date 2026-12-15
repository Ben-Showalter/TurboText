// From TurboType (github.com/Ben-Showalter/TurboType), branch claude/fireworks-voice,
// app/src/main/java/com/turbotype/app/VoiceSetupActivity.kt.
// Modified for TurboText: package name; built on a plain AppCompatActivity with TurboText's
// settings-row look (title bar, text rows highlighted with the theme's surface2 and moved with
// the D-pad, as in AdvancedSettingsActivity; ThemeHelper colours) instead of TurboType's
// BaseScreen/RowAdapter; Options (right soft key or MENU) lists the same rows. Strings say
// "voice setup link" instead of "TurboType setup link".
package com.turbotext.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.turbotext.app.scan.ScanQrActivity
import com.turbotext.app.voice.SetupCode
import com.turbotext.app.voice.KeyShare
import com.turbotext.app.voice.VoiceSettings

/**
 * Set up voice typing from a setup code (Flip-DumbPhoneGuide docs/text-input.md "Setup codes"):
 * scan the QR code or paste the link an admin made with tools/setup-code/setup-code.html. The
 * decoded key is shown hidden and saved only on Save. Opened from Settings > Advanced > Voice Key,
 * or from a typing screen when Mic is pressed with no key (VoiceSetupOffer).
 */
class VoiceSetupActivity : AppCompatActivity() {

    private class Row(val title: String, val action: () -> Unit)

    private lateinit var rowsView: LinearLayout
    private var rows: List<Row> = emptyList()
    private var currentRow = 0
    private var optionsDown = false

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
        }
        root.addView(TextView(this).apply {
            text = getString(R.string.voice_setup_title)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            paint.isFakeBoldText = true
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(0xFF222222.toInt())
        })
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rowsView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(rowsView)
        content.addView(TextView(this).apply {
            text = getString(R.string.voice_setup_ask_admin)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isFocusable = false
        })
        root.addView(ScrollView(this).apply { addView(content) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // Another Turbo app or the MDM may have a newer voice setup.
        KeyShare.syncAsync(this) { changed -> if (changed && !isFinishing) refresh() }
    }

    private fun refresh() {
        val list = mutableListOf<Row>()
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            list += Row(getString(R.string.voice_setup_scan)) { askHaveCode() }
        }
        list += Row(getString(R.string.voice_setup_paste)) { paste() }
        if (VoiceSettings.hasApiKey(this)) {
            list += Row(getString(R.string.voice_setup_remove)) { confirmRemove() }
        }
        rows = list
        rowsView.removeAllViews()
        for (row in list) {
            rowsView.addView(TextView(this).apply {
                text = row.title
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(dp(14), dp(14), dp(14), dp(14))
                setOnClickListener { row.action() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        ThemeHelper.apply(this)
        currentRow = currentRow.coerceIn(0, list.size - 1)
        updateRowHighlight()
    }

    private fun updateRowHighlight() {
        val surface2 = ThemeHelper.getCurrentTheme(this).surface2
        for (i in 0 until rowsView.childCount) {
            rowsView.getChildAt(i).setBackgroundColor(if (i == currentRow) surface2 else android.graphics.Color.TRANSPARENT)
        }
    }

    /** Options (right soft key or MENU): the same rows as a list. Whole press consumed. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_SOFT_RIGHT || code == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) optionsDown = true
            if (event.action == KeyEvent.ACTION_UP && (optionsDown || code == KeyEvent.KEYCODE_SOFT_RIGHT)) {
                optionsDown = false
                AlertDialog.Builder(this)
                    .setTitle(R.string.options)
                    .setItems(rows.map { it.title }.toTypedArray()) { _, which -> rows.getOrNull(which)?.action?.invoke() }
                    .show()
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (currentRow > 0) { currentRow--; updateRowHighlight() }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (currentRow < rows.size - 1) { currentRow++; updateRowHighlight() }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.repeatCount == 0) rows.getOrNull(currentRow)?.action?.invoke()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---- scan ----------------------------------------------------------------------------

    /** Guide: ask before opening the camera, so nobody lands in a camera with nothing to scan. */
    private fun askHaveCode() {
        AlertDialog.Builder(this)
            .setMessage(R.string.voice_setup_have_code)
            .setPositiveButton(R.string.voice_setup_yes) { _, _ -> startScan() }
            .setNegativeButton(R.string.voice_setup_no) { _, _ -> message(getString(R.string.voice_setup_ask_admin)) }
            .show()
    }

    private fun startScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, ScanQrActivity::class.java), REQUEST_SCAN)
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startScan()
        else message(getString(R.string.scan_permission_off))
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SCAN || resultCode != RESULT_OK) return
        val text = data?.getStringExtra(ScanQrActivity.EXTRA_TEXT) ?: return
        handleCode(text)
    }

    // ---- paste ---------------------------------------------------------------------------

    private fun paste() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        val text = try {
            clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (e: Exception) {
            null
        }
        if (text.isNullOrBlank()) {
            message(getString(R.string.voice_setup_paste_empty))
            return
        }
        val handled = handleCode(text)
        // Guide: clear the clipboard after reading a setup code. Some builds refuse.
        if (handled) clearClipboard(clipboard)
    }

    private fun clearClipboard(clipboard: ClipboardManager?) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard?.clearPrimaryClip()
            else clipboard?.setPrimaryClip(ClipData.newPlainText("", ""))
        } catch (e: Exception) {
            // not allowed on this phone; nothing else to do
        }
    }

    // ---- the code ------------------------------------------------------------------------

    /** Returns true when the text was a readable setup code (shown for confirmation). */
    private fun handleCode(text: String): Boolean = when (val result = SetupCode.parse(text)) {
        is SetupCode.Result.Key -> {
            confirmSave(result.apiKey)
            true
        }
        SetupCode.Result.TooNew -> {
            message(getString(R.string.voice_setup_newer))
            false
        }
        SetupCode.Result.NotACode -> {
            message(getString(R.string.voice_setup_not_a_code))
            false
        }
    }

    /** Guide: the key hidden as one dot per character, Show key on request, saved only on Save. */
    private fun confirmSave(key: String) {
        val hidden = "•".repeat(key.length)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.voice_setup_confirm_title)
            .setMessage(getString(R.string.voice_setup_confirm, hidden, key.length))
            .setPositiveButton(R.string.save) { _, _ ->
                VoiceSettings.setApiKey(this, key)
                Toast.makeText(this, R.string.voice_setup_saved, Toast.LENGTH_SHORT).show()
                finish()
            }
            .setNeutralButton(R.string.voice_setup_show, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { button ->
                dialog.setMessage(getString(R.string.voice_setup_confirm, key, key.length))
                button.isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
        }
        dialog.show()
    }

    private fun confirmRemove() {
        AlertDialog.Builder(this)
            .setMessage(R.string.voice_setup_remove_confirm)
            .setPositiveButton(R.string.remove) { _, _ ->
                VoiceSettings.setApiKey(this, null)
                Toast.makeText(this, R.string.voice_setup_removed, Toast.LENGTH_SHORT).show()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun message(text: String) {
        AlertDialog.Builder(this)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    companion object {
        private const val REQUEST_SCAN = 1
        private const val REQUEST_CAMERA = 2
    }
}
