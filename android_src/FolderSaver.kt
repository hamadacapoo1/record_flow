package com.vidcap.screenrec

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * حفظ/نسخ التسجيلات داخل مجلد يختاره المستخدم عبر SAF (مثل بطاقة SD أو Download).
 * يُحفظ إذن المجلد بشكل دائم فلا يُطلب مجددًا.
 */
object FolderSaver {
    const val KEY_URI = "save_folder_uri"
    const val KEY_NAME = "save_folder_name"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(RecorderService.PREFS, Context.MODE_PRIVATE)

    fun uri(ctx: Context): Uri? = prefs(ctx).getString(KEY_URI, null)?.let { Uri.parse(it) }

    fun name(ctx: Context): String? = prefs(ctx).getString(KEY_NAME, null)

    fun setFolder(ctx: Context, uri: Uri, displayName: String?) {
        val resolver = ctx.contentResolver
        try {
            resolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {}
        val label = displayName ?: DocumentFile.fromTreeUri(ctx, uri)?.name ?: "مجلد مخصص"
        prefs(ctx).edit().putString(KEY_URI, uri.toString()).putString(KEY_NAME, label).apply()
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(KEY_URI).remove(KEY_NAME).apply()
    }

    /** ينسخ الملف إلى المجلد المختار. يعيد المسار النهائي أو null. */
    fun copyToFolder(ctx: Context, file: File, isAudio: Boolean): Boolean {
        val tree = uri(ctx) ?: return false
        if (!file.exists()) return false
        return try {
            val root = DocumentFile.fromTreeUri(ctx, tree) ?: return false
            val mime = if (isAudio) "audio/mp4" else "video/mp4"
            val safeName = uniqueName(root, file.name)
            val doc = root.createFile(mime, safeName) ?: return false
            ctx.contentResolver.openOutputStream(doc.uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: return false
            doc.length() > 0
        } catch (_: Exception) {
            false
        }
    }

    private fun uniqueName(root: DocumentFile, name: String): String {
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var candidate = name
        var i = 1
        while (root.findFile(candidate) != null && i < 500) {
            candidate = if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext"
            i++
        }
        return candidate
    }

    fun folderLabel(ctx: Context): String? {
        val tree = uri(ctx) ?: return null
        return name(ctx) ?: DocumentFile.fromTreeUri(ctx, tree)?.name
    }
}
