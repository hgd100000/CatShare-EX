package moe.reimu.catshare.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object MediaPreviewUtils {
    fun isApkFile(name: String, mimeType: String): Boolean {
        return mimeType.equals("application/vnd.android.package-archive", ignoreCase = true) ||
            name.endsWith(".apk", ignoreCase = true)
    }

    suspend fun loadSampledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                val w = bounds.outWidth
                val h = bounds.outHeight
                if (w <= 0 || h <= 0) return@runCatching null
                var sample = 1
                while (w / sample > maxDim || h / sample > maxDim) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val raw = context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                } ?: return@runCatching null
                val orientation = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { inp ->
                        ExifInterface(inp).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL
                        )
                    } ?: ExifInterface.ORIENTATION_NORMAL
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                val degrees = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
                if (degrees == 0f) {
                    raw
                } else {
                    val matrix = Matrix().apply { postRotate(degrees) }
                    Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                }
            }.getOrNull()
        }

    suspend fun loadApkIconBitmap(context: Context, uri: Uri, sizePx: Int = 192): Bitmap? =
        withContext(Dispatchers.IO) {
            var tmpFile: File? = null
            try {
                val input = context.contentResolver.openInputStream(uri) ?: return@withContext null
                val cacheFile = File.createTempFile("apk_icon_", ".apk", context.cacheDir)
                tmpFile = cacheFile
                input.use { src ->
                    cacheFile.outputStream().use { dst ->
                        src.copyTo(dst, bufferSize = 64 * 1024)
                    }
                }
                val pm = context.packageManager
                @Suppress("DEPRECATION")
                val pkgInfo = pm.getPackageArchiveInfo(cacheFile.absolutePath, 0) ?: return@withContext null
                val appInfo = pkgInfo.applicationInfo ?: return@withContext null
                appInfo.sourceDir = cacheFile.absolutePath
                appInfo.publicSourceDir = cacheFile.absolutePath
                val drawable = appInfo.loadIcon(pm) ?: return@withContext null
                val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, sizePx, sizePx)
                drawable.draw(canvas)
                bmp
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { tmpFile?.delete() }
            }
        }

    suspend fun isUriAccessible(context: Context, uri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
        }
}
