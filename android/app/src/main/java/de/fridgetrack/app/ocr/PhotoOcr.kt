package de.fridgetrack.app.ocr

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * Shared helpers for full-resolution camera capture and offline Tesseract text recognition.
 */
object PhotoOcr {
    private const val MAX_PHOTO_AGE_MS = 24L * 60L * 60L * 1000L

    /** Creates a fresh full-resolution photo URI inside cacheDir/photos/ for FileProvider. */
    fun createPhotoUri(context: Context, prefix: String): Uri {
        val dir = File(context.cacheDir, "photos")
        if (!dir.exists()) dir.mkdirs()
        pruneOldPhotos(context)
        val photoFile = File(dir, "${prefix}_${System.currentTimeMillis()}.jpg")
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            photoFile
        )
    }

    /** Deletes cached temp photos older than 24 hours. */
    fun pruneOldPhotos(context: Context) {
        pruneOldPhotos(File(context.cacheDir, "photos"))
    }

    private fun pruneOldPhotos(dir: File) {
        val cutoff = System.currentTimeMillis() - MAX_PHOTO_AGE_MS
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    /** Deletes a temp photo file referenced by [uri] if it lives in our cacheDir/photos/. */
    fun deleteTempPhoto(context: Context, uri: Uri) {
        val photosDir = File(context.cacheDir, "photos").canonicalPath
        runCatching {
            // FileProvider Uris expose the relative file name via lastPathSegment,
            // not a filesystem path in uri.path.
            val name = uri.lastPathSegment ?: return@runCatching
            val file = File(File(photosDir), name)
            if (file.canonicalPath.startsWith(photosDir + File.separator)) {
                file.delete()
            }
        }
    }

    fun hasCameraPermission(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** Runs offline Tesseract text recognition on the full-resolution photo at [uri]. */
    suspend fun recognizeText(context: Context, uri: Uri): Result<String> =
        ReceiptParser.recognizeTextFromUri(context, uri)
}
