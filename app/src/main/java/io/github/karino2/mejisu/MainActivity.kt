package io.github.karino2.mejisu

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Matrix
import android.graphics.PointF
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible

class MainActivity : AppCompatActivity() {
    private lateinit var imageView: ImageView
    private lateinit var pageSeekBar: SeekBar
    private lateinit var currentPageText: TextView
    private lateinit var totalPagesText: TextView
    private lateinit var seekBarContainer: View
    private lateinit var topToolbar: View
    private lateinit var historyButton: ImageButton
    private lateinit var bookmarksButton: ImageButton
    private lateinit var tocButton: ImageButton
    private lateinit var tocDirButton: ImageButton
    private lateinit var bookmarkIndicator: View

    private lateinit var tocDirectoryManager: TocDirectoryManager

    private var bookReader: BookReader? = null
    private var currentDocWidth = 0
    private var currentDocHeight = 0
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

    private val supportedMimeTypes = arrayOf(
        "application/pdf",
        "application/zip",
        "application/x-zip-compressed",
        "application/x-zip"
    )

    private val openFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            addToHistory(it)
            saveLastUri(it)
            if (openRenderer(it)) {
                showPage(0)
            }
        }
    }

    private val openTocDirLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            if (tocDirectoryManager.saveTocDirUri(it)) {
                Toast.makeText(this, "TOC directory updated", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Failed to set TOC directory", Toast.LENGTH_SHORT).show()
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

        tocDirectoryManager = TocDirectoryManager(this)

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
        tocButton = findViewById(R.id.tocButton)
        tocDirButton = findViewById(R.id.tocDirButton)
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

        tocButton.setOnClickListener {
            showTocDialog()
        }

        tocDirButton.setOnClickListener {
            openTocDirLauncher.launch(tocDirectoryManager.getTocDirUri())
        }

        val uri = if (intent?.action == Intent.ACTION_SEND) {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        } else if (intent?.action == Intent.ACTION_VIEW) {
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
                    openFileLauncher.launch(supportedMimeTypes)
                }
            } ?: run {
                openFileLauncher.launch(supportedMimeTypes)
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
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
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
            openFileLauncher.launch(supportedMimeTypes)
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
                openFileLauncher.launch(supportedMimeTypes)
            }
            .show()
    }

    private fun showBookmarksDialog() {
        val uri = currentUri ?: return
        val bookmarks = getBookmarks(uri)
        if (bookmarks.isEmpty()) {
            Toast.makeText(this, "No bookmarks for this file", Toast.LENGTH_SHORT).show()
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

    private fun showTocDialog() {
        val uri = currentUri ?: return
        when (val result = tocDirectoryManager.getTocItems(uri)) {
            is TocResult.DirNotSet -> {
                Toast.makeText(this, "TOC directory not set. Please set TOC Dir.", Toast.LENGTH_SHORT).show()
            }
            is TocResult.FileNotFound -> {
                Toast.makeText(this, "TOC file not found: ${result.fileName}", Toast.LENGTH_SHORT).show()
            }
            is TocResult.ParseError -> {
                Toast.makeText(this, "Failed to parse TOC file: ${result.fileName}", Toast.LENGTH_SHORT).show()
            }
            is TocResult.Success -> {
                val tocItems = result.items
                val items = tocItems.map { "${it.pageNumber}: ${it.title}" }
                val adapter = ArrayAdapter(
                    this,
                    R.layout.dialog_toc_item,
                    android.R.id.text1,
                    items
                )
                AlertDialog.Builder(this)
                    .setTitle("Table of Contents")
                    .setAdapter(adapter) { _, which ->
                        val selectedItem = tocItems[which]
                        showPage(selectedItem.pageIndex)
                    }
                    .show()
            }
        }
    }

    private fun toggleBookmark(uri: Uri, page: Int) {
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        val bookmarks = getBookmarks(uri).toMutableList()
        if (bookmarks.contains(page)) {
            bookmarks.remove(page)
            Toast.makeText(this, "Removed bookmark from page ${page + 1}", Toast.LENGTH_SHORT).show()
        } else {
            bookmarks.add(page)
            bookmarks.sort()
            Toast.makeText(this, "Bookmarked page ${page + 1}", Toast.LENGTH_SHORT).show()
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
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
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
                if (wasZoom) refreshRender()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val wasZoom = mode == ZOOM
                mode = NONE
                if (wasZoom) refreshRender()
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

    private fun refreshRender() {
        val doc = bookReader ?: return
        val values = FloatArray(9)
        matrix.getValues(values)
        val targetScale = values[Matrix.MSCALE_X]

        if (targetScale < 0.1f) return
        if (bitmapScale > 0f && Math.abs(targetScale - bitmapScale) / bitmapScale < 0.2f) return

        val renderScale = Math.min(targetScale, 4f)

        val bitmap = doc.renderPage(pageIndex, renderScale) ?: return
        imageView.setImageBitmap(bitmap)
        bitmapScale = renderScale
        updateImageViewMatrix()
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
        bookReader?.close()
        val doc = BookReader.open(this, uri)
        if (doc != null) {
            bookReader = doc
            pageSeekBar.max = Math.max(0, doc.pageCount - 1)
            totalPagesText.text = doc.pageCount.toString()
            isFirstPage = true
            matrix.reset()
            return true
        } else {
            clearLastUri()
        }
        return false
    }

    private fun showPage(index: Int) {
        val doc = bookReader ?: return
        if (index < 0 || index >= doc.pageCount) return

        pageIndex = index
        pageSeekBar.progress = index
        currentPageText.text = (index + 1).toString()
        updateBookmarkIndicator()

        val (w, h) = doc.getPageSize(index) ?: return
        currentDocWidth = w
        currentDocHeight = h

        if (isFirstPage) {
            val bitmap = doc.renderPage(index, 1f)
            if (bitmap != null) {
                imageView.setImageBitmap(bitmap)
                bitmapScale = 1f
                fitToScreen(currentDocWidth, currentDocHeight)
                isFirstPage = false
            }
        } else {
            bitmapScale = 0f
            refreshRender()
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
        bookReader?.close()
        bookReader = null
        super.onDestroy()
    }
}
