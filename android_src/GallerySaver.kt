package com.vidcap.screenrec

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import java.io.File

/** نسخ ملف التسجيل إلى معرض الوسائط (يتطلب أندرويد 10+). */
object GallerySaver {
    fun save(ctx: Context, file: File, isAudio: Boolean) {
        if (Build.VERSION.SDK_INT < 29) {
            throw IllegalStateException("الحفظ في المعرض يتطلب أندرويد 10 أو أحدث")
        }
        if (!file.exists()) throw IllegalStateException("الملف غير موجود")
        val resolver = ctx.contentResolver
        val collection = if (isAudio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (isAudio) "audio/mp4" else "video/mp4")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                if (isAudio) "Music/ScreenRecorder" else "Movies/ScreenRecorder"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("تعذر إنشاء الملف في المعرض")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("تعذر الكتابة في المعرض")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
    }
}
