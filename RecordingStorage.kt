package com.example.callrecorder

import android.content.Context
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** إدارة مكان حفظ التسجيلات (مجلد خاص بالتطبيق، لا يحتاج صلاحيات تخزين). */
object RecordingStorage {

    private const val MIN_FREE_BYTES = 20L * 1024 * 1024

    /** مسار الملف الجاري تسجيله حالياً (يُستثنى من القائمة لتجنب حذفه أو تشغيله). */
    @Volatile
    var activePath: String? = null

    fun dir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        val dir = File(base, "recordings")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun hasEnoughSpace(context: Context): Boolean = dir(context).usableSpace >= MIN_FREE_BYTES

    fun newFile(context: Context, prefix: String, extension: String): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(dir(context), "${prefix}_$stamp.$extension")
    }

    fun list(context: Context): List<File> {
        val active = activePath
        return dir(context).listFiles { f ->
            f.isFile && f.length() > 0 &&
                f.absolutePath != active &&
                (f.extension.equals("m4a", ignoreCase = true) || f.extension.equals("wav", ignoreCase = true))
        }?.sortedByDescending { it.lastModified() } ?: emptyList()
    }
}
