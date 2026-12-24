package com.iris.gallery.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat

/**
 * Shared answer to "can this app write to shared storage right now?".
 *
 * Android 10 and older use the legacy storage model here
 * (requestLegacyExternalStorage="true" in the manifest), so WRITE_EXTERNAL_STORAGE
 * is what actually lets us copy and delete files in DCIM, Pictures, Downloads and
 * on an SD card. Reporting true without checking it, as the old code did, made every
 * write path try a direct file operation that silently failed.
 */
object StorageAccess {
    fun hasWriteAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Android 12+ special app access that lets the gallery trash, restore, update,
     * and delete MediaStore items via ContentResolver without per-item system prompts.
     */
    fun canManageMedia(context: Context): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && MediaStore.canManageMedia(context)
    }

    /**
     * True when deleting/trashing MediaStore media does not require a per-item OS dialog.
     */
    fun hasSilentDeleteAccess(context: Context): Boolean {
        return hasWriteAccess(context) || canManageMedia(context)
    }
}

/**
 * Process-scoped state for "Don't ask again in this session" on delete confirmations.
 * Intentionally held only in memory so it resets whenever the app process is restarted.
 */
object DeleteSessionState {
    @Volatile
    var skipDeleteConfirm: Boolean = false

    @Volatile
    var sessionPermanentChoice: Boolean? = null

    fun reset() {
        skipDeleteConfirm = false
        sessionPermanentChoice = null
    }
}
