package com.dsh.native_.service

import android.app.PendingIntent
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Device Admin & Device Owner receiver.
 * Unlocks screen-lock control always, and silent APK installation, silent runtime permission grants,
 * app hiding/suspension, and reboot when provisioned as Device Owner (`dpm set-device-owner`).
 */
class DshDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
    }

    companion object {
        fun getComponent(context: Context): ComponentName =
            ComponentName(context, DshDeviceAdminReceiver::class.java)

        fun isAdminActive(context: Context): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
            return dpm.isAdminActive(getComponent(context))
        }

        fun isDeviceOwner(context: Context): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
            return dpm.isDeviceOwnerApp(context.packageName)
        }

        fun lockNow(context: Context): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
            if (!dpm.isAdminActive(getComponent(context))) return false
            dpm.lockNow()
            return true
        }

        fun grantRuntimePermission(context: Context, targetPkg: String, perm: String): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
            if (!dpm.isDeviceOwnerApp(context.packageName)) return false
            return dpm.setPermissionGrantState(
                getComponent(context), targetPkg, perm,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
        }

        fun rebootDevice(context: Context): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !dpm.isDeviceOwnerApp(context.packageName)) return false
            dpm.reboot(getComponent(context))
            return true
        }
    }
}

/**
 * Native PackageInstaller session installer.
 * Performs one-tap system installer flow normally, or silent zero-prompt install when Device Owner.
 */
object AppInstaller {
    const val ACTION_INSTALL_RESULT = "com.dsh.native_.ACTION_INSTALL_RESULT"

    fun installApk(context: Context, apkPath: String): String {
        val file = File(apkPath)
        if (!file.isFile) return "Error: APK file not found: $apkPath"
        return try {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    FileInputStream(file).use { inp -> inp.copyTo(out, 65536) }
                    session.fsync(out)
                }
                val intent = Intent(ACTION_INSTALL_RESULT).setPackage(context.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pi.intentSender)
            }
            if (DshDeviceAdminReceiver.isDeviceOwner(context)) {
                "Silent Device-Owner APK install committed for ${file.name}"
            } else {
                "PackageInstaller session committed for ${file.name} (confirm in system dialog if prompted)"
            }
        } catch (t: Throwable) {
            "Error installing APK: ${t.message}"
        }
    }
}

/**
 * Cross-App Storage Access Framework (SAF) Bridge.
 * Reads, writes, lists, and deletes files inside user-granted folders (such as `/Android/data/...`).
 */
object SafBridge {
    private const val PREFS = "dsh_saf_trees"

    fun addPersistedTree(context: Context, treeUri: Uri, flags: Int) {
        val takeFlags = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { context.contentResolver.takePersistableUriPermission(treeUri, takeFlags) }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = prefs.getStringSet("uris", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(treeUri.toString())
        prefs.edit().putStringSet("uris", set).apply()
    }

    fun listTrees(context: Context): List<JSONObject> {
        val list = mutableListOf<JSONObject>()
        val persisted = context.contentResolver.persistedUriPermissions
        for ((idx, perm) in persisted.withIndex()) {
            if (!perm.isReadPermission) continue
            list.add(JSONObject().apply {
                put("index", idx)
                put("uri", perm.uri.toString())
                put("docId", DocumentsContract.getTreeDocumentId(perm.uri))
                put("readable", perm.isReadPermission)
                put("writable", perm.isWritePermission)
            })
        }
        return list
    }

    fun listChildren(context: Context, treeUriStr: String, relativePath: String = ""): String {
        val cr = context.contentResolver
        val treeUri = Uri.parse(treeUriStr)
        val targetDocId = resolveDocId(cr, treeUri, relativePath)
            ?: return "Error: Path not found inside SAF tree: $relativePath"
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, targetDocId)
        val sb = StringBuilder()
        cr.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            ),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: ""
                val mime = c.getString(1) ?: ""
                val size = c.getLong(2)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    sb.append("$name/\n")
                } else {
                    sb.append("$name (${size}B)\n")
                }
            }
        }
        return sb.toString().ifEmpty { "(empty)" }
    }

    fun readText(context: Context, treeUriStr: String, relativePath: String, maxBytes: Int = 262144): String {
        val cr = context.contentResolver
        val treeUri = Uri.parse(treeUriStr)
        val docId = resolveDocId(cr, treeUri, relativePath) ?: return "Error: SAF file not found: $relativePath"
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return cr.openInputStream(docUri)?.use { inp ->
            val buf = ByteArray(maxBytes)
            val n = inp.read(buf)
            if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
        } ?: "Error: Unable to open SAF stream"
    }

    fun writeText(context: Context, treeUriStr: String, relativePath: String, content: String): String {
        val cr = context.contentResolver
        val treeUri = Uri.parse(treeUriStr)
        val clean = relativePath.trim('/')
        val parentRel = clean.substringBeforeLast('/', "")
        val fileName = clean.substringAfterLast('/')
        val parentDocId = resolveDocId(cr, treeUri, parentRel) ?: return "Error: Parent folder not found in SAF tree"
        val existing = resolveDocId(cr, treeUri, clean)
        val targetUri = if (existing != null) {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, existing)
        } else {
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            DocumentsContract.createDocument(cr, parentUri, "application/octet-stream", fileName)
                ?: return "Error: Failed to create SAF document"
        }
        cr.openOutputStream(targetUri, "wt")?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
        } ?: return "Error: Cannot open SAF output stream"
        return "Wrote ${content.length} chars to SAF:$clean"
    }

    private fun resolveDocId(cr: ContentResolver, treeUri: Uri, relativePath: String): String? {
        var curId = DocumentsContract.getTreeDocumentId(treeUri)
        val segments = relativePath.trim('/').split('/').filter { it.isNotEmpty() && it != "." }
        for (seg in segments) {
            if (seg == "..") return null
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, curId)
            var nextId: String? = null
            cr.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) == seg) {
                        nextId = c.getString(0)
                        break
                    }
                }
            }
            curId = nextId ?: return null
        }
        return curId
    }
}
