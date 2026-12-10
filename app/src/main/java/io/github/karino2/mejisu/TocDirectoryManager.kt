package io.github.karino2.mejisu

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedReader
import java.io.InputStreamReader

data class TocItem(
    val pageIndex: Int,
    val pageNumber: Int,
    val title: String
)

sealed class TocResult {
    object DirNotSet : TocResult()
    data class FileNotFound(val fileName: String) : TocResult()
    data class ParseError(val fileName: String) : TocResult()
    data class Success(val items: List<TocItem>) : TocResult()
}

class TocDirectoryManager(private val context: Context) {

    companion object {
        private const val PREF_NAME = "mejis_prefs"
        private const val KEY_TOC_DIR_URI = "toc_dir_uri"
    }

    fun saveTocDirUri(uri: Uri): Boolean {
        return try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            prefs.edit { putString(KEY_TOC_DIR_URI, uri.toString()) }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun getTocDirUri(): Uri? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val uriString = prefs.getString(KEY_TOC_DIR_URI, null) ?: return null
        return uriString.toUri()
    }

    fun getTocDirFile(): DocumentFile? {
        val uri = getTocDirUri() ?: return null
        val docFile = DocumentFile.fromTreeUri(context, uri)
        return if (docFile != null && docFile.exists() && docFile.canRead()) docFile else null
    }

    fun findFile(fileName: String): DocumentFile? {
        val dir = getTocDirFile() ?: return null
        return dir.findFile(fileName)
    }

    fun readText(fileName: String): String? {
        val file = findFile(fileName) ?: return null
        return try {
            context.contentResolver.openInputStream(file.uri)?.use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    reader.readText()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun getTocFileName(uri: Uri): String {
        val fileName = getFileName(uri)
        val baseName = if (fileName.contains('.')) {
            fileName.substringBeforeLast('.')
        } else {
            fileName
        }
        return "$baseName.md"
    }

    fun getTocItems(uri: Uri): TocResult {
        if (getTocDirUri() == null) return TocResult.DirNotSet
        val fileName = getTocFileName(uri)
        val content = readText(fileName) ?: return TocResult.FileNotFound(fileName)
        val items = parseTocContent(content)
        if (items.isEmpty()) return TocResult.ParseError(fileName)
        return TocResult.Success(items)
    }

    fun parseTocContent(content: String): List<TocItem> {
        val items = mutableListOf<TocItem>()
        val regex = Regex("""^\s*-\s*(\d+)\s+(.+)$""")
        content.lines().forEach { line ->
            val match = regex.find(line)
            if (match != null) {
                val pageNum = match.groupValues[1].toIntOrNull()
                val title = match.groupValues[2].trim()
                if (pageNum != null && pageNum > 0) {
                    items.add(TocItem(pageIndex = pageNum - 1, pageNumber = pageNum, title = title))
                }
            }
        }
        return items
    }

    private fun getFileName(uri: Uri): String {
        var name = ""
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1 && cursor.moveToFirst()) {
                    name = cursor.getString(nameIndex) ?: ""
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return name.ifEmpty { uri.lastPathSegment ?: uri.toString() }
    }
}
