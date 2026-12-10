package io.github.karino2.mejisu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream

interface BookReader : Closeable {
    val pageCount: Int
    fun getPageSize(pageIndex: Int): Pair<Int, Int>?
    fun renderPage(pageIndex: Int, renderScale: Float): Bitmap?

    companion object {
        fun isZipUri(context: Context, uri: Uri): Boolean {
            val mimeType = context.contentResolver.getType(uri)
            if (mimeType != null && (mimeType.equals("application/zip", ignoreCase = true) ||
                        mimeType.equals("application/x-zip-compressed", ignoreCase = true) ||
                        mimeType.equals("application/x-zip", ignoreCase = true))) {
                return true
            }

            var name = ""
            try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1 && cursor.moveToFirst()) {
                        name = cursor.getString(nameIndex) ?: ""
                    }
                }
            } catch (e: Exception) {}

            if (name.isEmpty()) {
                name = uri.lastPathSegment ?: ""
            }

            return name.endsWith(".zip", ignoreCase = true)
        }

        fun open(context: Context, uri: Uri): BookReader? {
            return if (isZipUri(context, uri)) {
                ZipBookReader.open(context, uri)
            } else {
                PdfBookReader.open(context, uri)
            }
        }
    }
}

class PdfBookReader private constructor(
    private val parcelFileDescriptor: ParcelFileDescriptor,
    private val pdfRenderer: PdfRenderer,
) : BookReader {

    override val pageCount: Int
        get() = pdfRenderer.pageCount

    override fun getPageSize(pageIndex: Int): Pair<Int, Int>? {
        if (pageIndex < 0 || pageIndex >= pageCount) return null
        return try {
            pdfRenderer.openPage(pageIndex).use { page ->
                Pair(page.width, page.height)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override fun renderPage(pageIndex: Int, renderScale: Float): Bitmap? {
        if (pageIndex < 0 || pageIndex >= pageCount) return null

        return try {
            pdfRenderer.openPage(pageIndex).use { page ->
                val bw = (page.width * renderScale).toInt()
                val bh = (page.height * renderScale).toInt()

                if (bw <= 0 || bh <= 0) return null
                if (bw.toLong() * bh * 4 > 100 * 1024 * 1024) return null

                val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                val m = Matrix()
                if (renderScale != 1f) {
                    m.setScale(renderScale, renderScale)
                }
                page.render(bitmap, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override fun close() {
        try {
            pdfRenderer.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            parcelFileDescriptor.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    companion object {
        fun open(context: Context, uri: Uri): PdfBookReader? {
            return try {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
                val renderer = PdfRenderer(pfd)
                PdfBookReader(pfd, renderer)
            } catch (e: SecurityException) {
                e.printStackTrace()
                null
            } catch (e: IOException) {
                e.printStackTrace()
                null
            }
        }
    }
}

class ZipBookReader private constructor(
    private val context: Context,
    private val uri: Uri,
    private val entryNames: List<String>
) : BookReader {

    private val pageSizeCache = ConcurrentHashMap<Int, Pair<Int, Int>>()

    override val pageCount: Int
        get() = entryNames.size

    override fun getPageSize(pageIndex: Int): Pair<Int, Int>? {
        if (pageIndex < 0 || pageIndex >= pageCount) return null
        pageSizeCache[pageIndex]?.let { return it }

        val bytes = readEntryBytes(entryNames[pageIndex]) ?: return null
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null

        val size = Pair(options.outWidth, options.outHeight)
        pageSizeCache[pageIndex] = size
        return size
    }

    override fun renderPage(pageIndex: Int, renderScale: Float): Bitmap? {
        if (pageIndex < 0 || pageIndex >= pageCount) return null

        val bytes = readEntryBytes(entryNames[pageIndex]) ?: return null
        val (srcW, srcH) = getPageSize(pageIndex) ?: return null

        val targetW = (srcW * renderScale).toInt()
        val targetH = (srcH * renderScale).toInt()
        if (targetW <= 0 || targetH <= 0) return null

        var inSampleSize = 1
        while ((srcW / (inSampleSize * 2)) >= targetW && (srcH / (inSampleSize * 2)) >= targetH) {
            inSampleSize *= 2
        }

        val options = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
        }

        val decodedBitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null

        if (renderScale == 1f && inSampleSize == 1) {
            return decodedBitmap
        }

        val scaledWidth = Math.max(1, targetW)
        val scaledHeight = Math.max(1, targetH)

        if (decodedBitmap.width == scaledWidth && decodedBitmap.height == scaledHeight) {
            return decodedBitmap
        }

        val scaledBitmap = Bitmap.createScaledBitmap(decodedBitmap, scaledWidth, scaledHeight, true)
        if (scaledBitmap != decodedBitmap) {
            decodedBitmap.recycle()
        }
        return scaledBitmap
    }

    private fun readEntryBytes(entryName: String): ByteArray? {
        for (cs in SUPPORTED_CHARSETS) {
            try {
                context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    ZipInputStream(inputStream, cs).use { zis ->
                        while (true) {
                            val entry = try {
                                zis.nextEntry
                            } catch (e: Exception) {
                                continue
                            } ?: break

                            val isDir = try { entry.isDirectory } catch (e: Exception) { false }
                            val name = try { entry.name } catch (e: Exception) { "" }

                            if (!isDir && name == entryName) {
                                return zis.readBytes()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                // Try next charset
            }
        }
        return null
    }

    override fun close() {
        pageSizeCache.clear()
    }

    companion object {
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
        private val SUPPORTED_CHARSETS = listOf(
            Charset.forName("MS932"),
            StandardCharsets.ISO_8859_1,
            StandardCharsets.UTF_8
        )

        fun open(context: Context, uri: Uri): ZipBookReader? {
            for (cs in SUPPORTED_CHARSETS) {
                val list = mutableListOf<String>()
                try {
                    context.contentResolver.openInputStream(uri)?.use { inputStream ->
                        ZipInputStream(inputStream, cs).use { zis ->
                            while (true) {
                                val entry = try {
                                    zis.nextEntry
                                } catch (e: Exception) {
                                    continue
                                } ?: break

                                val isDir = try { entry.isDirectory } catch (e: Exception) { false }
                                val name = try { entry.name } catch (e: Exception) { "" }

                                if (!isDir && name.isNotEmpty()) {
                                    val ext = name.substringAfterLast('.', "").lowercase()
                                    if (IMAGE_EXTENSIONS.contains(ext)) {
                                        list.add(name)
                                    }
                                }
                            }
                        }
                    }

                    if (list.isNotEmpty()) {
                        list.sortWith(String.CASE_INSENSITIVE_ORDER)
                        return ZipBookReader(context, uri, list)
                    }
                } catch (e: Exception) {
                    // Try next charset
                }
            }
            return null
        }
    }
}
