package com.dsh.native_.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.dsh.native_.shell.ShizukuBridge

/**
 * Built-in Shizuku & Stellar ContentProvider receiver (`com.dsh.native_.shizuku`).
 * Receives privileged binder objects directly from Shizuku or Stellar servers without
 * depending on external `rikka.shizuku:provider` Gradle artifacts.
 */
class DshShizukuProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "sendBinder" && extras != null) {
            val binder = extras.getBinder("binder")
            val pkg = context?.packageName ?: "com.dsh.native_"
            ShizukuBridge.onBinderReceived(binder, pkg)
            return Bundle().apply { putBoolean("received", binder != null) }
        }
        return super.call(method, arg, extras)
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
