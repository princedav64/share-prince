package com.proprince.proxy

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet

data class SharedFileItem(
    val id: String,
    val uri: Uri,
    val name: String,
    val size: Long,
    val mimeType: String,
    val addedAtMs: Long
)

object ShareQueueManager {

    private val items = CopyOnWriteArrayList<SharedFileItem>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun addUris(context: Context, uris: List<Uri>): Int {
        if (uris.isEmpty()) return 0
        var addedCount = 0

        for (uri in uris) {
            val uriStr = uri.toString()
            if (items.any { it.uri.toString() == uriStr }) {
                continue
            }

            val meta = resolveMetadata(context, uri)
            val item = SharedFileItem(
                id = UUID.randomUUID().toString().replace("-", "").take(12),
                uri = uri,
                name = meta.name,
                size = meta.size,
                mimeType = meta.mimeType,
                addedAtMs = System.currentTimeMillis()
            )
            items.add(0, item)
            addedCount++
            TrafficStats.addLog("Queued: ${item.name}")
        }

        if (addedCount > 0) {
            notifyListeners()
        }
        return addedCount
    }

    fun getItems(): List<SharedFileItem> = items.toList()

    fun findById(id: String): SharedFileItem? = items.firstOrNull { it.id == id }

    fun removeById(id: String): Boolean {
        val target = items.firstOrNull { it.id == id } ?: return false
        val removed = items.remove(target)
        if (removed) {
            notifyListeners()
        }
        return removed
    }

    fun clear() {
        if (items.isEmpty()) return
        items.clear()
        TrafficStats.addLog("Share queue cleared")
        notifyListeners()
    }

    fun count(): Int = items.size

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        mainHandler.post {
            listeners.forEach { it.invoke() }
        }
    }

    private data class FileMeta(
        val name: String,
        val size: Long,
        val mimeType: String
    )

    private fun resolveMetadata(context: Context, uri: Uri): FileMeta {
        var displayName: String? = null
        var fileSize = -1L

        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        fileSize = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (displayName.isNullOrBlank()) {
            displayName = uri.lastPathSegment
                ?.substringAfterLast('/')
                ?.substringAfterLast(':')
                ?.takeIf { it.isNotBlank() }
                ?: "shared_file_${System.currentTimeMillis()}"
        }

        val detectedMime = try {
            context.contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }

        val mimeType = if (!detectedMime.isNullOrBlank()) {
            detectedMime
        } else {
            val ext = displayName!!.substringAfterLast('.', "").lowercase()
            if (ext.isNotEmpty()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            } else {
                "application/octet-stream"
            }
        }

        return FileMeta(
            name = displayName!!,
            size = fileSize,
            mimeType = mimeType
        )
    }
}
