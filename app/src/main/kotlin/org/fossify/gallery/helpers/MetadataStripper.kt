package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

object MetadataStripper {
    private val SENSITIVE_TAGS = arrayOf(
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_AREA_INFORMATION,
        ExifInterface.TAG_GPS_DEST_BEARING,
        ExifInterface.TAG_GPS_DEST_BEARING_REF,
        ExifInterface.TAG_GPS_DEST_DISTANCE,
        ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
        ExifInterface.TAG_GPS_DEST_LATITUDE,
        ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
        ExifInterface.TAG_GPS_DEST_LONGITUDE,
        ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        ExifInterface.TAG_GPS_SPEED,
        ExifInterface.TAG_GPS_SPEED_REF,
        ExifInterface.TAG_GPS_TRACK,
        ExifInterface.TAG_GPS_TRACK_REF,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_SUBJECT_LOCATION,
        ExifInterface.TAG_SUBJECT_AREA,
        ExifInterface.TAG_BODY_SERIAL_NUMBER,
        ExifInterface.TAG_LENS_SERIAL_NUMBER,
        ExifInterface.TAG_CAMERA_OWNER_NAME,
        ExifInterface.TAG_XMP,
    )

    private val SUPPORTED_EXTENSIONS = setOf("jpg", "jpeg", "heic", "heif", "webp", "tiff", "tif", "png", "dng")
    private val SUPPORTED_MIME_TYPES = setOf(
        "image/jpeg", "image/jpg", "image/heic", "image/heif", "image/webp", "image/tiff", "image/png", "image/x-adobe-dng"
    )
    private const val JPEG_QUALITY = 95

    /** [path] is a file path or, from the viewer for files of other apps, a content:// or file:// address. */
    fun isSupported(context: Context, path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        if (path.startsWith("content://")) {
            val mimeType = runCatching { context.contentResolver.getType(Uri.parse(path)) }.getOrNull()
            if (mimeType != null) return mimeType.lowercase(Locale.ROOT) in SUPPORTED_MIME_TYPES
        }
        val extension = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in SUPPORTED_EXTENSIONS
    }

    /**
     * Makes a copy without the sensitive tags. Returns null when that is not possible: the caller must then not share
     * the original, because the user asked for the location to be removed. Can take a while, call it in the background.
     */
    fun stripToCacheCopy(context: Context, sourcePath: String): String? {
        var copy: File? = null
        val result = try {
            val cacheDir = File(context.cacheDir, "metadata-stripped").apply { mkdirs() }
            val file = File(cacheDir, "${System.nanoTime()}-${fileName(context, sourcePath)}")
            copy = file
            openSource(context, sourcePath).use { input ->
                FileOutputStream(file).use { output -> input.copyTo(output) }
            }
            if (removeTags(file)) file else encodeWithoutMetadata(file)
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }

        if (result != copy) copy?.delete()
        return result?.absolutePath
    }

    private fun openSource(context: Context, path: String): InputStream {
        return if (path.startsWith("content://") || path.startsWith("file://")) {
            context.contentResolver.openInputStream(Uri.parse(path)) ?: throw IOException("Could not open $path")
        } else {
            FileInputStream(path)
        }
    }

    private fun fileName(context: Context, path: String): String {
        if (!path.startsWith("content://")) return File(Uri.decode(path)).name
        val name = runCatching {
            context.contentResolver.query(Uri.parse(path), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
        return File(name ?: "photo.jpg").name
    }

    /** ExifInterface can write JPEG, PNG and WebP only, and throws for the rest. True once the tags are really gone. */
    private fun removeTags(file: File): Boolean {
        return try {
            val exif = ExifInterface(file)
            for (tag in SENSITIVE_TAGS) {
                if (exif.getAttribute(tag) != null) exif.setAttribute(tag, null)
            }
            exif.saveAttributes()

            val saved = ExifInterface(file)
            SENSITIVE_TAGS.none { saved.getAttribute(it) != null }
        } catch (e: Exception) {
            false
        }
    }

    /** HEIC, TIFF and DNG: a new JPEG made from the pixels has no metadata to begin with. */
    private fun encodeWithoutMetadata(source: File): File? {
        val target = File(source.parentFile, "${source.nameWithoutExtension}-clean.jpg")
        val bitmap: Bitmap?
        var orientation = ExifInterface.ORIENTATION_NORMAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // applies the rotation itself
            bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            bitmap = BitmapFactory.decodeFile(source.absolutePath)
            val extension = source.extension.lowercase(Locale.ROOT)
            if (extension != "heic" && extension != "heif") {
                orientation = ExifInterface(source)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }
        if (bitmap == null) return null

        val written = FileOutputStream(target).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        bitmap.recycle()
        if (!written) {
            target.delete()
            return null
        }
        if (orientation != ExifInterface.ORIENTATION_NORMAL && orientation != ExifInterface.ORIENTATION_UNDEFINED) {
            ExifInterface(target).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                saveAttributes()
            }
        }
        return target
    }
}
