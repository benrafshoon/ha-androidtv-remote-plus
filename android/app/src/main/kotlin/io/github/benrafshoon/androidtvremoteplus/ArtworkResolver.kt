package io.github.benrafshoon.androidtvremoteplus

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadata
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

class ResolvedArtwork(
    val bytes: ByteArray = ByteArray(0),
    val contentType: String = ArtworkResolver.MIME_WEBP,
    val hash: String? = null
)

object ArtworkResolver {
    internal const val MIME_WEBP = "image/webp"
    private const val APP_ICON_SIZE_PX = 512
    private const val WEBP_QUALITY = 85
    private const val MAX_DOWNLOAD_BYTES = 5 * 1024 * 1024
    private const val HTTP_TIMEOUT_MS = 5000

    private val WEBP_FORMAT = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Bitmap.CompressFormat.WEBP_LOSSY
    } else {
        @Suppress("DEPRECATION")
        Bitmap.CompressFormat.WEBP
    }

    private val BITMAP_KEYS = arrayOf(
        MediaMetadata.METADATA_KEY_DISPLAY_ICON,
        MediaMetadata.METADATA_KEY_ART,
        MediaMetadata.METADATA_KEY_ALBUM_ART
    )

    private val URI_KEYS = arrayOf(
        MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
        MediaMetadata.METADATA_KEY_ART_URI,
        MediaMetadata.METADATA_KEY_ALBUM_ART_URI
    )

    sealed interface Source {
        object None : Source
        class EmbeddedBitmap(val bitmap: Bitmap) : Source
        class UriSource(val uri: String, val fallbackPackage: String) : Source
        class AppIcon(val packageName: String) : Source
    }

    fun selectSource(
        metadata: MediaMetadata?,
        watchNextPosterUri: String?,
        packageName: String
    ): Source {
        if (metadata != null) {
            for (key in BITMAP_KEYS) {
                val bitmap = metadata.getBitmap(key)
                if (bitmap != null && !bitmap.isRecycled) {
                    return Source.EmbeddedBitmap(bitmap)
                }
            }
            for (key in URI_KEYS) {
                val uri = metadata.getString(key)
                if (!uri.isNullOrEmpty()) {
                    return Source.UriSource(uri, packageName)
                }
            }
        }
        if (!watchNextPosterUri.isNullOrEmpty()) {
            return Source.UriSource(watchNextPosterUri, packageName)
        }
        return if (packageName.isNotEmpty()) Source.AppIcon(packageName) else Source.None
    }

    suspend fun resolve(context: Context, source: Source): ResolvedArtwork =
        withContext(Dispatchers.IO) {
            val (bytes, contentType) = when (source) {
                Source.None -> return@withContext ResolvedArtwork()
                is Source.UriSource -> loadImageFromUri(context, source.uri)
                    ?: (loadAppIconWebp(context, source.fallbackPackage) to MIME_WEBP)
                is Source.EmbeddedBitmap -> encodeBitmapToWebp(source.bitmap) to MIME_WEBP
                is Source.AppIcon -> loadAppIconWebp(context, source.packageName) to MIME_WEBP
            }
            val hash = if (bytes.isNotEmpty()) TlsManager.sha256Hex(bytes).take(16) else null
            ResolvedArtwork(bytes, contentType, hash)
        }

    private fun loadImageFromUri(context: Context, uriString: String): Pair<ByteArray, String>? {
        return try {
            val bytes = when {
                uriString.startsWith("http://", ignoreCase = true) ||
                    uriString.startsWith("https://", ignoreCase = true) -> downloadHttpBytes(uriString)
                else -> context.contentResolver.openInputStream(Uri.parse(uriString))?.use {
                    readBoundedBytes(it)
                }
            } ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val mimeType = bounds.outMimeType
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || mimeType.isNullOrEmpty()) {
                return null
            }
            bytes to mimeType
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadHttpBytes(urlString: String): ByteArray? {
        val connection = (URI(urlString).toURL().openConnection() as? HttpURLConnection) ?: return null
        return try {
            connection.connectTimeout = HTTP_TIMEOUT_MS
            connection.readTimeout = HTTP_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            connection.inputStream.use { readBoundedBytes(it) }
        } finally {
            connection.disconnect()
        }
    }

    private fun readBoundedBytes(stream: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAX_DOWNLOAD_BYTES) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun loadAppIconWebp(context: Context, packageName: String): ByteArray {
        val drawable = try {
            context.packageManager.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            return ByteArray(0)
        }
        val bitmap = Bitmap.createBitmap(APP_ICON_SIZE_PX, APP_ICON_SIZE_PX, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            encodeBitmapToWebp(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun encodeBitmapToWebp(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(WEBP_FORMAT, WEBP_QUALITY, out)
        return out.toByteArray()
    }
}
