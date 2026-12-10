package io.github.karino2.mejisu

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.IOException
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.isVisible

class MainActivity : AppCompatActivity() {
    private lateinit var imageView: ImageView
    private lateinit var pageSeekBar: SeekBar
    private lateinit var currentPageText: TextView
    private lateinit var totalPagesText: TextView
    private lateinit var seekBarContainer: View
    private lateinit var topToolbar: View
    private lateinit var historyButton: Button
    private lateinit var bookmarksButton: Button
    private lateinit var bookmarkIndicator: View
    private var pdfRenderer: PdfRenderer? = null
    private var currentPage: PdfRenderer.Page? = null
    private var parcelFileDescriptor: ParcelFileDescriptor? = null
    private var currentUri: Uri? = null
    private var pageIndex: Int = 0
    private var isFirstPage = true
    private var bitmapScale = 1f

    private val matrix = Matrix()
    private val savedMatrix = Matrix()
    private var mode = NONE
    private val start = PointF()
    private val mid = PointF()
    private var oldDist = 1f

    private val openPdfLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            addToHistory(it)
            saveLastUri(it)
            if (openRenderer(it)) {
                showPage(0)
            }
        }
    }

    companion object {
        private const val NONE = 0
        private const val DRAG = 1
        private const val ZOOM = 2
        private const val PREF_NAME = "mejis_prefs"
        private const val KEY_LAST_URI = "last_uri"
        private const val KEY_HISTORY = "mejis_history"
        private const val KEY_BOOKMARKS = "mejis_bookmarks"
        private const val KEY_LAST_PAGE_PREFIX = "last_page_"
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        imageView = findViewById(R.id.pdfImageView)
        imageView.setOnTouchListener { v, event ->
            handleTouch(event)
            if (event.action == MotionEvent.ACTION_UP) {
                v.performClick()
            }
            true
        }

        pageSeekBar = findViewById(R.id.pageSeekBar)
        currentPageText = findViewById(R.id.currentPageText)
        totalPagesText = findViewById(R.id.totalPagesText)
        seekBarContainer = findViewById(R.id.seekBarContainer)
        topToolbar = findViewById(R.id.topToolbar)
        historyButton = findViewById(R.id.historyButton)
        bookmarksButton = findViewById(R.id.bookmarksButton)
        bookmarkIndicator = findViewById(R.id.bookmarkIndicator)

        pageSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    showPage(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        historyButton.setOnClickListener {
            showHistoryDialog()
        }

        bookmarksButton.setOnClickListener {
            showBookmarksDialog()
        }

        val uri = if (intent?.action == android.content.Intent.ACTION_SEND) {
            intent.getParcelableExtra<Uri>(android.content.Intent.EXTRA_STREAM)
        } else if (intent?.action == android.content.Intent.ACTION_VIEW) {
            intent?.data
        } else {
            null
        }

        if (uri != null) {
            if (openRenderer(uri)) {
                showPage(0)
            }
        } else {
            getLastUri()?.let {
                if (openRenderer(it)) {
                    showPage(getLastPage(it))
                } else {
                    openPdfLauncher.launch(arrayOf("application/pdf"))
                }
            } ?: run {
                openPdfLauncher.launch(arrayOf("application/pdf"))
            }
        }
    }

    override fun onPause() {
        super.onPause()
        saveCurrentPage()
    }

    private fun saveCurrentPage() {
        val uri = currentUri ?: return
        // We only save page for URIs that are in our history (SAF opened)
        if (getHistory().contains(uri.toString())) {
            val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
            prefs.edit { putInt(KEY_LAST_PAGE_PREFIX + uri.toString(), pageIndex) }
        }
    }

    private fun getLastPage(uri: Uri): Int {
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        return prefs.getInt(KEY_LAST_PAGE_PREFIX + uri.toString(), 0)
    }

    private fun addToHistory(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {}

        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        val history = getHistory().toMutableList()
        val uriString = uri.toString()
        history.remove(uriString)
        history.add(0, uriString)
        val limitedHistory = history.take(20)
        prefs.edit { putString(KEY_HISTORY, limitedHistory.joinToString(",")) }
    }

    private fun getHistory(): List<String> {
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        val historyString = prefs.getString(KEY_HISTORY, "") ?: ""
        return if (historyString.isEmpty()) emptyList() else historyString.split(",")
    }

    private fun getFileName(uri: Uri): String {
        var name = ""
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst()) {
                    name = cursor.getString(nameIndex)
                }
            }
        } catch (e: Exception) {}
        return name.ifEmpty { uri.lastPathSegment ?: uri.toString() }
    }

    private fun showHistoryDialog() {
        val historyStrings = getHistory()
        if (historyStrings.isEmpty()) {
            openPdfLauncher.launch(arrayOf("application/pdf"))
            return
        }

        val historyUris = historyStrings.map { it.toUri() }
        val fileNames = historyUris.map { getFileName(it) }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("History")
            .setItems(fileNames) { _, which ->
                saveCurrentPage()
                val selectedUri = historyUris[which]
                addToHistory(selectedUri)
                saveLastUri(selectedUri)
                if (openRenderer(selectedUri)) {
                    showPage(getLastPage(selectedUri))
                }
            }
            .setPositiveButton("Open New...") { _, _ ->
                saveCurrentPage()
                openPdfLauncher.launch(arrayOf("application/pdf"))
            }
            .show()
    }

    private fun showBookmarksDialog() {
        val uri = currentUri ?: return
        val bookmarks = getBookmarks(uri)
        if (bookmarks.isEmpty()) {
            android.widget.Toast.makeText(this, "No bookmarks for this file", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val items = bookmarks.map { "Page ${it + 1}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Bookmarks")
            .setItems(items) { _, which ->
                showPage(bookmarks[which])
            }
            .show()
    }

    private fun toggleBookmark(uri: Uri, page: Int) {
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        val bookmarks = getBookmarks(uri).toMutableList()
        if (bookmarks.contains(page)) {
            bookmarks.remove(page)
            android.widget.Toast.makeText(this, "Removed bookmark from page ${page + 1}", android.widget.Toast.LENGTH_SHORT).show()
        } else {
            bookmarks.add(page)
            bookmarks.sort()
            android.widget.Toast.makeText(this, "Bookmarked page ${page + 1}", android.widget.Toast.LENGTH_SHORT).show()
        }
        prefs.edit { putString(KEY_BOOKMARKS + "_" + uri.toString(), bookmarks.joinToString(",")) }
    }

    private fun getBookmarks(uri: Uri): List<Int> {
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        val bookmarksString = prefs.getString(KEY_BOOKMARKS + "_" + uri.toString(), "") ?: ""
        if (bookmarksString.isEmpty()) return emptyList()
        return bookmarksString.split(",").mapNotNull { it.toIntOrNull() }
    }

    private fun updateBookmarkIndicator() {
        val uri = currentUri ?: return
        val isBookmarked = getBookmarks(uri).contains(pageIndex)
        bookmarkIndicator.visibility = if (isBookmarked) View.VISIBLE else View.GONE
    }

    private fun saveLastUri(uri: Uri) {
        // Try to take persistable permission if possible
        try {
            contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // Not a persistable URI, or already granted
        }
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        prefs.edit { putString(KEY_LAST_URI, uri.toString()) }
    }

    private fun clearLastUri() {
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        prefs.edit { remove(KEY_LAST_URI) }
    }

    private fun getLastUri(): Uri? {
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        val uriString = prefs.getString(KEY_LAST_URI, null) ?: return null
        return uriString.toUri()
    }

    private fun handleTouch(event: MotionEvent) {
        when (event.action and MotionEvent.ACTION_MASK) {
            MotionEvent.ACTION_DOWN -> {
                savedMatrix.set(matrix)
                start.set(event.x, event.y)
                mode = DRAG
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                oldDist = spacing(event)
                if (oldDist > 10f) {
                    savedMatrix.set(matrix)
                    midPoint(mid, event)
                    mode = ZOOM
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasZoom = mode == ZOOM
                if (mode == DRAG) {
                    val dx = event.x - start.x
                    val dy = event.y - start.y
                    val dist = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                    if (dist < 10f) {
                        val viewWidth = imageView.width
                        val viewHeight = imageView.height
                        val isMiddleX = event.x > viewWidth / 4f && event.x < viewWidth * 3 / 4f

                        if (isMiddleX) {
                            val nextVis = if (seekBarContainer.isVisible) View.GONE else View.VISIBLE
                            seekBarContainer.visibility = nextVis
                            topToolbar.visibility = nextVis
                        } else if (event.x > viewWidth * 3 / 4f && event.y < viewHeight / 6f) {
                            currentUri?.let {
                                toggleBookmark(it, pageIndex)
                                updateBookmarkIndicator()
                            }
                        } else {
                            seekBarContainer.visibility = View.GONE
                            topToolbar.visibility = View.GONE
                            if (event.x < viewWidth / 4f) {
                                showPage(pageIndex - 1)
                            } else if (event.x > viewWidth * 3 / 4f) {
                                showPage(pageIndex + 1)
                            }
                        }
                    }
                }
                mode = NONE
                if (wasZoom) refreshPdfRender()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val wasZoom = mode == ZOOM
                mode = NONE
                if (wasZoom) refreshPdfRender()
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == DRAG) {
                    matrix.set(savedMatrix)
                    matrix.postTranslate(event.x - start.x, event.y - start.y)
                } else if (mode == ZOOM) {
                    val newDist = spacing(event)
                    if (newDist > 10f) {
                        matrix.set(savedMatrix)
                        val scale = newDist / oldDist
                        matrix.postScale(scale, scale, mid.x, mid.y)
                    }
                }
            }
        }
        updateImageViewMatrix()
    }

    private fun updateImageViewMatrix() {
        val m = Matrix(matrix)
        if (bitmapScale > 0f) {
            m.preScale(1f / bitmapScale, 1f / bitmapScale)
        }
        imageView.imageMatrix = m
    }

    private fun refreshPdfRender() {
        val page = currentPage ?: return
        val values = FloatArray(9)
        matrix.getValues(values)
        val targetScale = values[Matrix.MSCALE_X]

        if (targetScale < 0.1f) return
        if (bitmapScale > 0f && Math.abs(targetScale - bitmapScale) / bitmapScale < 0.2f) return

        val renderScale = Math.min(targetScale, 4f)

        val bw = (page.width * renderScale).toInt()
        val bh = (page.height * renderScale).toInt()

        if (bw <= 0 || bh <= 0) return
        if (bw.toLong() * bh * 4 > 100 * 1024 * 1024) return

        try {
            val bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            val m = Matrix()
            m.setScale(renderScale, renderScale)
            page.render(bitmap, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

            imageView.setImageBitmap(bitmap)
            bitmapScale = renderScale
            updateImageViewMatrix()
        } catch (e: OutOfMemoryError) {
        }
    }

    private fun spacing(event: MotionEvent): Float {
        val x = event.getX(0) - event.getX(1)
        val y = event.getY(0) - event.getY(1)
        return Math.sqrt((x * x + y * y).toDouble()).toFloat()
    }

    private fun midPoint(point: PointF, event: MotionEvent) {
        val x = event.getX(0) + event.getX(1)
        val y = event.getY(0) + event.getY(1)
        point.set(x / 2, y / 2)
    }

    private fun openRenderer(uri: Uri): Boolean {
        currentUri = uri
        try {
            parcelFileDescriptor = contentResolver.openFileDescriptor(uri, "r")
            parcelFileDescriptor?.let {
                val renderer = PdfRenderer(it)
                pdfRenderer = renderer
                pageSeekBar.max = Math.max(0, renderer.pageCount - 1)
                totalPagesText.text = renderer.pageCount.toString()
                return true
            }
        } catch (e: SecurityException) {
            e.printStackTrace()
            clearLastUri()
        } catch (e: IOException) {
            e.printStackTrace()
        }
        return false
    }

    private fun showPage(index: Int) {
        val renderer = pdfRenderer ?: return
        if (index < 0 || index >= renderer.pageCount) return

        currentPage?.close()
        currentPage = renderer.openPage(index)
        pageIndex = index
        pageSeekBar.progress = index
        currentPageText.text = (index + 1).toString()
        updateBookmarkIndicator()

        currentPage?.let { page ->
            if (isFirstPage) {
                val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                imageView.setImageBitmap(bitmap)
                bitmapScale = 1f
                fitToScreen(page.width, page.height)
                isFirstPage = false
            } else {
                bitmapScale = 0f
                refreshPdfRender()
            }
        }
    }

    private fun fitToScreen(pageWidth: Int, pageHeight: Int) {
        val viewWidth = imageView.width.toFloat()
        val viewHeight = imageView.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) {
            imageView.post { fitToScreen(pageWidth, pageHeight) }
            return
        }

        val scaleX = viewWidth / pageWidth
        val scaleY = viewHeight / pageHeight
        val scale = Math.min(scaleX, scaleY)

        val dx = (viewWidth - pageWidth * scale) / 2f
        val dy = (viewHeight - pageHeight * scale) / 2f

        matrix.setScale(scale, scale)
        matrix.postTranslate(dx, dy)
        updateImageViewMatrix()
    }

    override fun onDestroy() {
        currentPage?.close()
        pdfRenderer?.close()
        parcelFileDescriptor?.close()
        super.onDestroy()
    }
}
