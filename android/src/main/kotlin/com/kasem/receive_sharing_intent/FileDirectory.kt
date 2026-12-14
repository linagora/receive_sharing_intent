package com.kasem.receive_sharing_intent

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.*
import android.webkit.MimeTypeMap


object FileDirectory {

    /**
     * Sub-folder of the cache dir that holds the copies of shared content, and nothing else.
     * Must stay equal to `ReceiveSharingIntent.androidSharedFilesFolder` on the Dart side.
     */
    const val SHARED_FILES_FOLDER = "shared_files"

    /**
     * Copy the content behind a shared Uri into the [SHARED_FILES_FOLDER] of the
     * cache dir and return the path of the copy. The copy is made from the Uri
     * itself since only it carries the sender's read grant. It is read with the
     * app's own rights, so a Uri other than a content Uri, or one of the app's
     * own providers, gives null.
     *
     * @param context The context.
     * @param uri The Uri to read.
     * @param taken The copies already made for the same share.
     */
    fun copyToSharedFiles(context: Context, uri: Uri, taken: MutableSet<File> = mutableSetOf()): String? {
        // The resolver drops a "<userId>@" prefix, so the check must too.
        val authority = uri.authority?.substringAfterLast('@')
        if (!"content".equals(uri.scheme, ignoreCase = true) || authority.isNullOrEmpty()) return null
        if (authority in ownAuthorities(context)) return null
        return copyToCacheDir(context, uri, taken)
    }

    /**
     * [copyToSharedFiles], or null when [uri] cannot be read (no grant, file gone,
     * provider error), so a bad share never crashes the host app.
     */
    fun getReadablePath(context: Context, uri: Uri, taken: MutableSet<File> = mutableSetOf()): String? {
        return try {
            copyToSharedFiles(context, uri, taken)
        } catch (e: Exception) {
            // External input boundary: any provider failure means skip the file.
            Log.w("FileDirectory", "Cannot read shared uri from ${uri.authority}: ${e.javaClass.simpleName}")
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun ownAuthorities(context: Context): Set<String> =
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS)
                    .providers.orEmpty()
                    .flatMap { it.authority.orEmpty().split(';') }
                    .toSet()

    internal fun sharedFilesDir(context: Context): File {
        val folder = File(context.cacheDir, SHARED_FILES_FOLDER)
        // An earlier version copied shares to the cache root, where one may hold this name.
        if (folder.isFile) folder.delete()
        return folder.apply { mkdirs() }
    }

    /** Copy the content behind [uri] into the shared files folder; null when it has no readable stream. */
    private fun copyToCacheDir(context: Context, uri: Uri, taken: MutableSet<File>): String? {
        val targetFile = freeFileFor(runCatching { displayNameFile(context, uri) }.getOrNull()
                ?: generatedNameFile(context, uri), taken)
        taken += targetFile
        // A null stream means nothing was copied, so there is no file to report.
        val input = context.contentResolver.openInputStream(uri) ?: return null
        return copyOrCleanUp(input, targetFile)
    }

    private fun displayNameFile(context: Context, uri: Uri): File? {
        val column = "_display_name"
        val cursor = context.contentResolver.query(uri, arrayOf(column), null, null, null)
        return cursor?.use {
            if (!it.moveToFirst()) return null
            cacheFileFor(sharedFilesDir(context), it.getString(it.getColumnIndexOrThrow(column)))
        }
    }

    private fun generatedNameFile(context: Context, uri: Uri): File {
        val mimeType = context.contentResolver.getType(uri)
        val prefix = with(mimeType ?: "") {
            when {
                startsWith("image") -> "IMG"
                startsWith("video") -> "VID"
                else -> "FILE"
            }
        }
        val type = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        return File(sharedFilesDir(context), "${prefix}_${Date().time}.$type")
    }

    /**
     * [file], or the first `name (n).ext` next to it not in [taken], so two copies
     * of one share stay apart while a later share overwrites, keeping its name.
     */
    internal fun freeFileFor(file: File, taken: Set<File>): File {
        if (file !in taken) return file
        val base = file.nameWithoutExtension
        val extension = file.extension.let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(1) { it + 1 }
                .map { File(file.parentFile, "$base ($it)$extension") }
                .first { it !in taken }
    }

    private fun copyOrCleanUp(input: InputStream, targetFile: File): String {
        // Copy aside and move on success, so a failed copy never touches an existing cache entry.
        input.use { stream ->
            val partFile = File.createTempFile("share_", ".part", targetFile.parentFile)
            try {
                FileOutputStream(partFile).use { stream.copyTo(it) }
                if (!partFile.renameTo(targetFile)) throw IOException("Cannot move shared file to $targetFile")
            } finally {
                partFile.delete()
            }
        }
        return targetFile.path
    }

    /**
     * Resolve a provider-supplied display name to a file directly inside
     * [cacheDir]. Only the base name is used, so the result is never a nested
     * or parent path.
     *
     * @param cacheDir The folder the copy goes into.
     * @param displayName The `_display_name` reported by the content provider.
     * @return The target file, or null if no usable name is left or it is
     * not a valid path.
     */
    internal fun cacheFileFor(cacheDir: File, displayName: String?): File? {
        val fileName = displayName?.let { File(it).name }
        if (fileName.isNullOrEmpty()) return null
        val candidate = File(cacheDir, fileName)
        val cacheRoot = cacheDir.canonicalPath + File.separator
        return try {
            if (candidate.canonicalPath.startsWith(cacheRoot)) candidate else null
        } catch (e: IOException) {
            null
        }
    }
}