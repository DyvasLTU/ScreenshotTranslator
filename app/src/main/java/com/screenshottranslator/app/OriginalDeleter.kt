package com.screenshottranslator.app

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/**
 * Paliktas tas pats failo vardas, kad ikeliant i GitHub butu perrasyta ankstesne versija.
 * Originaliu nuotrauku trynimas visiskai pasalintas - si klase tik suranda naujausia
 * ekrano nuotrauka skaitymui.
 */
object OriginalDeleter {

    fun findLatestScreenshot(context: Context): Uri? {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DISPLAY_NAME
        )
        val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        return try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sort
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                if (idCol == -1) return null
                val bucketCol = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val nameCol = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                var fallbackFirst: Uri? = null

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val bucket = if (bucketCol != -1 && !cursor.isNull(bucketCol)) {
                        cursor.getString(bucketCol)?.lowercase() ?: ""
                    } else ""
                    val name = if (nameCol != -1 && !cursor.isNull(nameCol)) {
                        cursor.getString(nameCol)?.lowercase() ?: ""
                    } else ""
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

                    if (fallbackFirst == null) fallbackFirst = uri
                    if (
                        bucket.contains("screenshot") ||
                        name.contains("screenshot") ||
                        name.contains("ekrano") ||
                        name.contains("screen_")
                    ) {
                        return uri
                    }
                }
                fallbackFirst
            }
        } catch (_: Exception) {
            null
        }
    }
}
