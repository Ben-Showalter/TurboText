// Shared by the four Turbo apps (TurboType, TurboVoice, TurboText, TurboTranslate): keep the
// copies the same apart from the package line.
package com.turbotext.app.voice

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * The voice setup desk: other apps ask it for this app's voice setup (KeyShare). It only
 * answers call("get"). The owner chose to answer any app that asks; the key goes as a setup
 * link. Nothing here is logged.
 */
class KeyShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != KeyShare.METHOD_GET) return null
        val context = context ?: return null
        return KeyShare.toBundle(VoiceSettings.current(context))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
}
