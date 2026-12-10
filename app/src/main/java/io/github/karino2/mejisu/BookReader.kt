package io.github.karino2.mejisu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.IOException

interface BookReader : Closeable {
    val pageCount: Int
    fun getPageSize(pageIndex: Int): Pair<Int, Int>?
    fun renderPage(pageIndex: Int, renderScale: Float): Bitmap?

    companion object {
        fun open(context: Context, uri: Uri): BookReader? {
            return PdfBookReader.open(context, uri)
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
