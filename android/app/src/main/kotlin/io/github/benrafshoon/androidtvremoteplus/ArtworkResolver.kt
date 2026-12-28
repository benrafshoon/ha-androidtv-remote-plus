package io.github.benrafshoon.androidtvremoteplus

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaMetadata
import android.net.Uri
import android.os.Build
import android.util.DisplayMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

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
    private const val PLAY_ICON_CACHE_DIR = "play_icons"
    private const val PLAY_ICON_CACHE_TTL_MS = 30L * 24 * 60 * 60 * 1000
    private const val PLAY_NOT_FOUND_TTL_MS = 24L * 60 * 60 * 1000
    private const val PLAY_ERROR_BACKOFF_MS = 10L * 60 * 1000
    private const val HTTP_USER_AGENT = "Mozilla/5.0"

    private val OG_IMAGE_AFTER_PROPERTY = Regex(
        """<meta\b[^>]*\bproperty\s*=\s*["']og:image["'][^>]*\bcontent\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val OG_IMAGE_BEFORE_PROPERTY = Regex(
        """<meta\b[^>]*\bcontent\s*=\s*["']([^"']+)["'][^>]*\bproperty\s*=\s*["']og:image["']""",
        RegexOption.IGNORE_CASE
    )
    private val PLAY_IMAGE_SIZE_SUFFIX = Regex("=[^/]+$")
    private val playStoreBackoffUntil = ConcurrentHashMap<String, Long>()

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

    internal val DESCRIPTIVE_TEXT_KEYS = arrayOf(
        MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
        MediaMetadata.METADATA_KEY_TITLE,
        MediaMetadata.METADATA_KEY_ARTIST,
        MediaMetadata.METADATA_KEY_ALBUM,
        MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE
    )

    sealed interface Source {
        object None : Source
        class EmbeddedBitmap(val bitmap: Bitmap) : Source
        class UriSource(val uri: String, val fallbackPackage: String) : Source
        class AppIcon(val packageName: String) : Source
    }

    internal fun hasDescriptiveMetadata(getText: (String) -> String?): Boolean =
        DESCRIPTIVE_TEXT_KEYS.any { !getText(it).isNullOrBlank() }

    fun selectSource(
        metadata: MediaMetadata?,
        watchNextPosterUri: String?,
        packageName: String
    ): Source {
        if (metadata != null && hasDescriptiveMetadata(metadata::getString)) {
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
                    ?: resolveAppIcon(context, source.fallbackPackage)
                is Source.EmbeddedBitmap -> encodeBitmapToWebp(source.bitmap) to MIME_WEBP
                is Source.AppIcon -> resolveAppIcon(context, source.packageName)
            }
            val hash = if (bytes.isNotEmpty()) TlsManager.sha256Hex(bytes).take(16) else null
            ResolvedArtwork(bytes, contentType, hash)
        }

    internal fun extractPlayStoreIconUrl(html: String): String? {
        val raw = (OG_IMAGE_AFTER_PROPERTY.find(html) ?: OG_IMAGE_BEFORE_PROPERTY.find(html))
            ?.groupValues?.getOrNull(1)
            ?: return null
        if (
            !raw.startsWith("https://play-lh.googleusercontent.com/") &&
            !raw.startsWith("https://lh3.googleusercontent.com/")
        ) {
            return null
        }
        val base = PLAY_IMAGE_SIZE_SUFFIX.replace(raw, "")
        return "$base=s$APP_ICON_SIZE_PX"
    }

    private fun resolveAppIcon(context: Context, packageName: String): Pair<ByteArray, String> {
        if (packageName.isEmpty()) return ByteArray(0) to MIME_WEBP
        return loadPlayStoreIcon(context, packageName)
            ?: (loadAppIconWebp(context, packageName) to MIME_WEBP)
    }

    private fun loadPlayStoreIcon(context: Context, packageName: String): Pair<ByteArray, String>? {
        val cacheFile = File(
            File(context.cacheDir, PLAY_ICON_CACHE_DIR),
            "${TlsManager.sha256Hex(packageName.toByteArray()).take(16)}.img"
        )
        val now = System.currentTimeMillis()
        val cached = readCachedImage(cacheFile)
        if (cached != null && now - cacheFile.lastModified() < PLAY_ICON_CACHE_TTL_MS) {
            return cached
        }
        val retryAfter = playStoreBackoffUntil[packageName]
        if (retryAfter != null && now < retryAfter) {
            return cached
        }
        val fetched = fetchPlayStoreIcon(packageName, now)
        if (fetched != null) {
            writeCacheFile(cacheFile, fetched.first)
            playStoreBackoffUntil.remove(packageName)
            return fetched
        }
        return cached
    }

    private fun readCachedImage(file: File): Pair<ByteArray, String>? {
        if (!file.isFile || file.length() <= 0L) return null
        return try {
            val bytes = file.readBytes()
            val mimeType = detectImageMimeType(bytes) ?: return null
            bytes to mimeType
        } catch (_: Exception) {
            null
        }
    }

    private fun writeCacheFile(cacheFile: File, bytes: ByteArray) {
        try {
            val dir = cacheFile.parentFile ?: return
            dir.mkdirs()
            val tmp = File(dir, "${cacheFile.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(cacheFile)) {
                cacheFile.writeBytes(bytes)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun fetchPlayStoreIcon(packageName: String, now: Long): Pair<ByteArray, String>? {
        return try {
            val encodedPkg = URLEncoder.encode(packageName, "UTF-8")
            val (code, htmlBytes) = downloadHttp(
                "https://play.google.com/store/apps/details?id=$encodedPkg&hl=en"
            )
            if (htmlBytes == null) {
                playStoreBackoffUntil[packageName] = now + if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    PLAY_NOT_FOUND_TTL_MS
                } else {
                    PLAY_ERROR_BACKOFF_MS
                }
                return null
            }
            val iconUrl = extractPlayStoreIconUrl(String(htmlBytes, Charsets.UTF_8))
            if (iconUrl == null) {
                playStoreBackoffUntil[packageName] = now + PLAY_NOT_FOUND_TTL_MS
                return null
            }
            val imgBytes = downloadHttp(iconUrl).second
            val mimeType = imgBytes?.let(::detectImageMimeType)
            if (imgBytes == null || mimeType == null) {
                playStoreBackoffUntil[packageName] = now + PLAY_ERROR_BACKOFF_MS
                return null
            }
            imgBytes to mimeType
        } catch (_: Exception) {
            playStoreBackoffUntil[packageName] = now + PLAY_ERROR_BACKOFF_MS
            null
        }
    }

    private fun detectImageMimeType(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val mimeType = bounds.outMimeType
        return if (bounds.outWidth > 0 && bounds.outHeight > 0 && !mimeType.isNullOrEmpty()) {
            mimeType
        } else {
            null
        }
    }

    private fun loadImageFromUri(context: Context, uriString: String): Pair<ByteArray, String>? {
        return try {
            val bytes = when {
                uriString.startsWith("http://", ignoreCase = true) ||
                    uriString.startsWith("https://", ignoreCase = true) -> downloadHttp(uriString).second
                else -> context.contentResolver.openInputStream(Uri.parse(uriString))?.use {
                    readBoundedBytes(it)
                }
            } ?: return null
            val mimeType = detectImageMimeType(bytes) ?: return null
            bytes to mimeType
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadHttp(urlString: String): Pair<Int, ByteArray?> {
        val connection = (URI(urlString).toURL().openConnection() as? HttpURLConnection)
            ?: return -1 to null
        return try {
            connection.connectTimeout = HTTP_TIMEOUT_MS
            connection.readTimeout = HTTP_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", HTTP_USER_AGENT)
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) return code to null
            code to connection.inputStream.use { readBoundedBytes(it) }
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

    internal fun fitWithinMaxSize(width: Int, height: Int): Pair<Int, Int> {
        if (width <= APP_ICON_SIZE_PX && height <= APP_ICON_SIZE_PX) return width to height
        return if (width >= height) {
            APP_ICON_SIZE_PX to maxOf(1, (height.toLong() * APP_ICON_SIZE_PX / width).toInt())
        } else {
            maxOf(1, (width.toLong() * APP_ICON_SIZE_PX / height).toInt()) to APP_ICON_SIZE_PX
        }
    }

    private fun loadHighResAppIconDrawable(context: Context, packageName: String): Drawable? {
        val pm = context.packageManager
        try {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            if (appInfo.icon != 0) {
                pm.getResourcesForApplication(appInfo)
                    .getDrawableForDensity(appInfo.icon, DisplayMetrics.DENSITY_XXXHIGH, null)
                    ?.let { return it }
            }
        } catch (_: Exception) {
        }
        return try {
            pm.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun loadAppIconWebp(context: Context, packageName: String): ByteArray {
        val drawable = loadHighResAppIconDrawable(context, packageName) ?: return ByteArray(0)
        if (drawable is BitmapDrawable) {
            val src = drawable.bitmap
            if (src != null && !src.isRecycled && src.width > 0 && src.height > 0) {
                val (targetW, targetH) = fitWithinMaxSize(src.width, src.height)
                if (targetW == src.width && targetH == src.height) {
                    return encodeBitmapToWebp(src)
                }
                val scaled = Bitmap.createScaledBitmap(src, targetW, targetH, true)
                return try {
                    encodeBitmapToWebp(scaled)
                } finally {
                    if (scaled !== src) scaled.recycle()
                }
            }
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
