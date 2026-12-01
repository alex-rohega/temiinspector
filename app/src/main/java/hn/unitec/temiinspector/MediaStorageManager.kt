package hn.unitec.temiinspector

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.security.MessageDigest

/**
 * Manages saving photos, videos, and CSV metadata into either:
 * 1. A user-selected SAF directory tree URI,
 * 2. A user-selected local directory [File], or
 * 3. The default app external folder (`Pictures/temi_datasets`).
 */
class MediaStorageManager(
    private val context: Context,
    private val store: WaypointStore
) {
    companion object {
        private const val TAG = "TemiMediaStorage"
        private const val VIDEO_CSV_HEADER =
            "filename,start_ms,duration_ms,resolution,audio,mode,waypoint,route\n"
    }

    data class VideoOutputTarget(
        val displayName: String,
        val file: File?,
        val documentUri: Uri?,
        val pfd: ParcelFileDescriptor?
    ) {
        fun close() {
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
        }

        fun deleteIfEmpty(context: Context) {
            try {
                if (file != null && file.exists() && file.length() == 0L) {
                    file.delete()
                }
                if (documentUri != null) {
                    val doc = DocumentFile.fromSingleUri(context, documentUri)
                    if (doc != null && doc.length() == 0L) {
                        doc.delete()
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private val ioLock = Any()

    fun getDefaultRootDir(): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "temi_datasets")

    fun setTreeUri(uri: Uri?) {
        if (uri != null) {
            store.saveStorageTreeUri(uri.toString())
            store.saveStorageCustomPath(null)
        } else {
            store.saveStorageTreeUri(null)
        }
    }

    fun setCustomDirectory(dir: File?) {
        if (dir != null) {
            dir.mkdirs()
            store.saveStorageCustomPath(dir.absolutePath)
            store.saveStorageTreeUri(null)
        } else {
            store.saveStorageCustomPath(null)
        }
    }

    fun resetToDefault() {
        store.saveStorageTreeUri(null)
        store.saveStorageCustomPath(null)
    }

    fun isCustomFolderSelected(): Boolean =
        !store.loadStorageTreeUri().isNullOrBlank() || !store.loadStorageCustomPath().isNullOrBlank()

    fun getDisplayFolderLabel(): String {
        val treeStr = store.loadStorageTreeUri()
        if (!treeStr.isNullOrBlank()) {
            return try {
                val uri = Uri.parse(treeStr)
                val docId = DocumentsContract.getTreeDocumentId(uri)
                if (!docId.isNullOrBlank()) {
                    docId.replace("primary:", "Storage/")
                } else {
                    DocumentFile.fromTreeUri(context, uri)?.name ?: treeStr
                }
            } catch (_: Exception) {
                treeStr
            }
        }
        val customPath = store.loadStorageCustomPath()
        if (!customPath.isNullOrBlank()) {
            val baseExt = context.getExternalFilesDir(null)?.absolutePath
            return if (baseExt != null && customPath.startsWith(baseExt)) {
                "App" + customPath.removePrefix(baseExt)
            } else {
                customPath
            }
        }
        return "Default (Pictures/temi_datasets)"
    }

    fun getCurrentSessionDisplayPath(sessionName: String): String {
        val safeSession = sanitizeSegment(sessionName)
        return "${getDisplayFolderLabel()}/$safeSession"
    }

    fun savePhoto(
        sessionName: String,
        filename: String,
        jpegBytes: ByteArray,
        csvHeader: String,
        csvRow: String
    ): String = synchronized(ioLock) {
        val safeSession = sanitizeSegment(sessionName)
        val safRoot = resolveWritableSafRoot()
        if (safRoot != null) {
            try {
                val sessionDoc = safRoot.findFile(safeSession) ?: safRoot.createDirectory(safeSession)
                if (sessionDoc != null) {
                    val baseName = filename.removeSuffix(".jpg").removeSuffix(".jpeg")
                    val photoDoc = sessionDoc.createFile("image/jpeg", baseName)
                    if (photoDoc != null) {
                        context.contentResolver.openOutputStream(photoDoc.uri)?.use { out ->
                            out.write(jpegBytes)
                        } ?: throw IllegalStateException("Failed to open SAF output stream")

                        appendCsvSaf(sessionDoc, "metadata.csv", csvHeader, csvRow)
                        return photoDoc.name ?: filename
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "SAF photo write failed; falling back to local storage", e)
            }
        }

        val sessionDir = File(resolveLocalRootDir(), safeSession).apply { mkdirs() }
        val outFile = File(sessionDir, filename)
        FileOutputStream(outFile).use { it.write(jpegBytes) }

        val csvFile = File(sessionDir, "metadata.csv")
        val needsHeader = !csvFile.exists() || csvFile.length() == 0L
        FileWriter(csvFile, true).use { fw ->
            if (needsHeader) fw.append(csvHeader)
            fw.append(csvRow)
        }
        return filename
    }

    fun openVideoOutput(sessionName: String, baseFilenameNoExt: String): VideoOutputTarget =
        synchronized(ioLock) {
            val safeSession = sanitizeSegment(sessionName)
            val safeBase = sanitizeSegment(baseFilenameNoExt)
            val safRoot = resolveWritableSafRoot()
            if (safRoot != null) {
                try {
                    val sessionDoc = safRoot.findFile(safeSession) ?: safRoot.createDirectory(safeSession)
                    if (sessionDoc != null) {
                        val videoDoc = sessionDoc.createFile("video/mp4", safeBase)
                        if (videoDoc != null) {
                            val pfd = context.contentResolver.openFileDescriptor(videoDoc.uri, "rw")
                            if (pfd != null) {
                                return VideoOutputTarget(
                                    displayName = videoDoc.name ?: "$safeBase.mp4",
                                    file = null,
                                    documentUri = videoDoc.uri,
                                    pfd = pfd
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "SAF video output failed; falling back to local storage", e)
                }
            }

            val sessionDir = File(resolveLocalRootDir(), safeSession).apply { mkdirs() }
            val outFile = File(sessionDir, "$safeBase.mp4")
            return VideoOutputTarget(
                displayName = outFile.name,
                file = outFile,
                documentUri = null,
                pfd = null
            )
        }

    fun appendVideoMetadata(sessionName: String, csvRow: String): Unit = synchronized(ioLock) {
        val safeSession = sanitizeSegment(sessionName)
        val safRoot = resolveWritableSafRoot()
        if (safRoot != null) {
            try {
                val sessionDoc = safRoot.findFile(safeSession) ?: safRoot.createDirectory(safeSession)
                if (sessionDoc != null) {
                    appendCsvSaf(sessionDoc, "videos_metadata.csv", VIDEO_CSV_HEADER, csvRow)
                    return@synchronized
                }
            } catch (e: Exception) {
                Log.w(TAG, "SAF video metadata write failed; falling back to local storage", e)
            }
        }

        val sessionDir = File(resolveLocalRootDir(), safeSession).apply { mkdirs() }
        val csvFile = File(sessionDir, "videos_metadata.csv")
        val needsHeader = !csvFile.exists() || csvFile.length() == 0L
        FileWriter(csvFile, true).use { fw ->
            if (needsHeader) fw.append(VIDEO_CSV_HEADER)
            fw.append(csvRow)
        }
    }

    private fun resolveWritableSafRoot(): DocumentFile? {
        val treeStr = store.loadStorageTreeUri() ?: return null
        return try {
            val uri = Uri.parse(treeStr)
            val doc = DocumentFile.fromTreeUri(context, uri)
            if (doc != null && doc.exists() && doc.canWrite()) doc else null
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveLocalRootDir(): File {
        val customPath = store.loadStorageCustomPath()
        if (!customPath.isNullOrBlank()) {
            val dir = File(customPath)
            if (dir.exists() || dir.mkdirs()) {
                return dir
            }
        }
        return getDefaultRootDir().apply { mkdirs() }
    }

    private fun appendCsvSaf(
        sessionDoc: DocumentFile,
        csvName: String,
        header: String,
        row: String
    ) {
        var csvDoc = sessionDoc.findFile(csvName)
        val isNew: Boolean
        if (csvDoc == null) {
            isNew = true
            csvDoc = try {
                val uri = DocumentsContract.createDocument(
                    context.contentResolver,
                    sessionDoc.uri,
                    "text/csv",
                    csvName
                )
                uri?.let { DocumentFile.fromSingleUri(context, it) }
            } catch (_: Exception) {
                null
            } ?: sessionDoc.createFile("text/csv", csvName.removeSuffix(".csv"))
        } else {
            isNew = csvDoc.length() == 0L
        }

        val targetDoc = csvDoc ?: return
        val contentToAppend = if (isNew) header + row else row

        try {
            context.contentResolver.openOutputStream(targetDoc.uri, "wa")?.use { out ->
                out.write(contentToAppend.toByteArray(Charsets.UTF_8))
                return
            }
        } catch (_: Exception) {
            // Fall through to read + rewrite for providers that do not support "wa" mode.
        }

        val existing = if (!isNew) {
            try {
                context.contentResolver.openInputStream(targetDoc.uri)?.bufferedReader()?.use {
                    it.readText()
                }.orEmpty()
            } catch (_: Exception) {
                ""
            }
        } else {
            ""
        }
        val combined = if (existing.isEmpty()) header + row else existing + row
        context.contentResolver.openOutputStream(targetDoc.uri, "wt")?.use { out ->
            out.write(combined.toByteArray(Charsets.UTF_8))
        }
    }

    private fun sanitizeSegment(raw: String): String {
        val trimmed = raw.trim().ifBlank { "session" }
        return trimmed.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }
}

fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        sb.append(String.format("%02x", b))
    }
    return sb.toString()
}
