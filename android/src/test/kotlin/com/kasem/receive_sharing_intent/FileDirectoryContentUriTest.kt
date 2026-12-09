package com.kasem.receive_sharing_intent

import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
class FileDirectoryContentUriTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("content://$AUTHORITY/shared/1")
    private val content = "shared content".toByteArray()
    private val sharedDir = File(context.cacheDir, FileDirectory.SHARED_FILES_FOLDER)

    @Before
    fun setUp() {
        FakeProvider.displayName = "photo.jpg"
        FakeProvider.queryError = null
        sharedDir.mkdirs()
        Robolectric.setupContentProvider(FakeProvider::class.java, AUTHORITY)
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(content))
    }

    @Test
    fun copyToSharedFiles_copiesPlainNameIntoCacheDir() {
        FakeProvider.displayName = "photo.jpg"

        val path = FileDirectory.copyToSharedFiles(context, uri)

        assertEquals(File(sharedDir, "photo.jpg").path, path)
        assertTrue(File(path!!).readBytes().contentEquals(content))
    }

    @Test
    fun copyToSharedFiles_keepsParentPathNameInsideCacheDir() {
        FakeProvider.displayName = "../evil.txt"

        val path = FileDirectory.copyToSharedFiles(context, uri)

        assertEquals(File(sharedDir, "evil.txt").path, path)
        assertTrue(File(path!!).readBytes().contentEquals(content))
        assertFalse(File(sharedDir.parentFile, "evil.txt").exists())
    }

    @Test
    fun copyToSharedFiles_usesGeneratedNameForParentDirName() {
        FakeProvider.displayName = ".."

        assertCopiedToGeneratedName(FileDirectory.copyToSharedFiles(context, uri))
    }

    @Test
    fun copyToSharedFiles_usesGeneratedNameForInvalidPathName() {
        FakeProvider.displayName = "a\u0000b.jpg"

        assertCopiedToGeneratedName(FileDirectory.copyToSharedFiles(context, uri))
    }

    @Test
    fun copyToSharedFiles_usesGeneratedNameForMissingName() {
        FakeProvider.displayName = null

        assertCopiedToGeneratedName(FileDirectory.copyToSharedFiles(context, uri))
    }

    @Test
    fun copyToSharedFiles_returnsNullForFileUri() {
        val appFile = File(context.filesDir, "data.bin").apply { writeText("app") }

        assertNull(FileDirectory.copyToSharedFiles(context, Uri.fromFile(appFile)))
    }

    @Test
    fun copyToSharedFiles_returnsNullForContentUriWithoutAuthority() {
        assertNull(FileDirectory.copyToSharedFiles(context, Uri.parse("content:///shared/1")))
    }

    @Test
    fun copyToSharedFiles_returnsNullForOwnProvider() {
        ownProvider(AUTHORITY)

        assertNull(FileDirectory.copyToSharedFiles(context, uri))
        assertFalse(File(sharedDir, "photo.jpg").exists())
    }

    @Test
    fun copyToSharedFiles_returnsNullForOwnProviderWithUserId() {
        ownProvider("other.authority;$AUTHORITY")
        val withUserId = Uri.parse("content://0@$AUTHORITY/shared/1")
        shadowOf(context.contentResolver).registerInputStream(withUserId, ByteArrayInputStream(content))

        assertNull(FileDirectory.copyToSharedFiles(context, withUserId))
        assertFalse(File(sharedDir, "photo.jpg").exists())
    }

    @Test
    fun copyToSharedFiles_replacesLegacyFileNamedLikeSharedFilesFolder() {
        sharedDir.deleteRecursively()
        sharedDir.writeText("legacy")

        val path = FileDirectory.copyToSharedFiles(context, uri)

        assertEquals(File(sharedDir, "photo.jpg").path, path)
    }

    @Test
    fun copyToSharedFiles_copiesIntoSharedFilesFolderOnly() {
        sharedDir.deleteRecursively()

        val path = FileDirectory.copyToSharedFiles(context, uri)

        assertEquals(File(context.cacheDir, "shared_files/photo.jpg").path, path)
        assertFalse(File(context.cacheDir, "photo.jpg").exists())
    }

    @Test
    fun getReadablePath_copiesReadableFile() {
        val path = FileDirectory.getReadablePath(context, uri)

        assertEquals(File(sharedDir, "photo.jpg").path, path)
        assertTrue(File(path!!).readBytes().contentEquals(content))
    }

    @Test
    fun getReadablePath_usesGeneratedNameWhenNameLookupFails() {
        FakeProvider.queryError = UnsupportedOperationException("no query")

        assertCopiedToGeneratedName(FileDirectory.getReadablePath(context, uri))
    }

    @Test
    fun getReadablePath_returnsNullWhenFileIsGone() {
        assertNull(FileDirectory.getReadablePath(context, Uri.parse("content://$AUTHORITY/missing/1")))
    }

    @Test
    fun getReadablePath_returnsNullWhenStreamIsNull() {
        assertNull(FileDirectory.getReadablePath(context, Uri.parse("content://$AUTHORITY/null-stream/1")))
        assertFalse(File(sharedDir, "photo.jpg").exists())
    }

    @Test
    fun getReadablePath_returnsNullWhenStreamAccessIsDenied() {
        assertNull(FileDirectory.getReadablePath(context, Uri.parse("content://$AUTHORITY/denied/1")))
    }

    @Test
    fun getReadablePath_keepsExistingCacheFileAndCopiesNextToIt() {
        File(sharedDir, "photo.jpg").writeText("old")

        val path = FileDirectory.getReadablePath(context, uri)

        assertEquals(File(sharedDir, "photo (1).jpg").path, path)
        assertTrue(File(path!!).readBytes().contentEquals(content))
        assertEquals("old", File(sharedDir, "photo.jpg").readText())
        assertNoPartFileLeft()
    }

    @Test
    fun getReadablePath_keepsExistingCacheFileWhenCopyFails() {
        val broken = Uri.parse("content://$AUTHORITY/broken/1")
        shadowOf(context.contentResolver).registerInputStream(broken, FailingInputStream())
        File(sharedDir, "photo.jpg").writeText("old")

        assertNull(FileDirectory.getReadablePath(context, broken))
        assertEquals("old", File(sharedDir, "photo.jpg").readText())
        assertNoPartFileLeft()
    }

    @Test
    fun getReadablePath_copiesNextToDirectoryWithTargetName() {
        val directory = File(sharedDir, "photo.jpg").apply { mkdir() }
        File(directory, "keep.txt").writeText("keep")

        val path = FileDirectory.getReadablePath(context, uri)

        assertEquals(File(sharedDir, "photo (1).jpg").path, path)
        assertEquals("keep", File(directory, "keep.txt").readText())
        assertNoPartFileLeft()
    }

    @Test
    fun getReadablePath_copiesMediaDocumentFromSharedUri() {
        assertCopiedFromSharedUri(documentUri(MEDIA_DOCUMENTS_AUTHORITY, "document:42"))
    }

    @Test
    fun getReadablePath_copiesMediaImageFromSharedUri() {
        assertCopiedFromSharedUri(documentUri(MEDIA_DOCUMENTS_AUTHORITY, "image:42"))
    }

    @Test
    fun getReadablePath_copiesInternalStorageDocumentFromSharedUri() {
        assertCopiedFromSharedUri(documentUri(EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY, "primary:Download/report.pdf"))
    }

    @Test
    fun getReadablePath_copiesDownloadsDocumentFromSharedUri() {
        assertCopiedFromSharedUri(documentUri(DOWNLOADS_DOCUMENTS_AUTHORITY, "42"))
    }

    @Test
    fun getReadablePath_copiesOtherProviderDocumentFromSharedUri() {
        assertCopiedFromSharedUri(documentUri(OTHER_DOCUMENTS_AUTHORITY, "doc:42"))
    }

    private fun assertCopiedFromSharedUri(document: Uri) {
        val path = FileDirectory.getReadablePath(context, document)

        assertEquals(File(sharedDir, "photo.jpg").path, path)
        assertTrue(File(path!!).readBytes().contentEquals(content))
    }

    private fun documentUri(documentAuthority: String, documentId: String): Uri {
        Robolectric.setupContentProvider(FakeProvider::class.java, documentAuthority)
        val component = ComponentName(SENDER_PACKAGE, FakeProvider::class.java.name)
        shadowOf(context.packageManager).apply {
            addOrUpdateProvider(ProviderInfo().apply {
                authority = documentAuthority
                packageName = component.packageName
                name = component.className
                exported = true
            })
            addIntentFilterForProvider(component, IntentFilter(DocumentsContract.PROVIDER_INTERFACE))
        }
        val document = DocumentsContract.buildDocumentUri(documentAuthority, documentId)
        // Without this the test would pass through the plain content branch.
        assertTrue(DocumentsContract.isDocumentUri(context, document))
        shadowOf(context.contentResolver).registerInputStream(document, ByteArrayInputStream(content))
        return document
    }

    private fun ownProvider(authority: String) {
        shadowOf(context.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            this.authority = authority
            packageName = context.packageName
            name = "OwnProvider"
        })
    }

    private fun assertNoPartFileLeft() {
        assertEquals(emptyList<String>(), sharedDir.list()!!.filter { it.endsWith(".part") })
    }

    private fun assertCopiedToGeneratedName(path: String?) {
        val file = File(path!!)
        assertEquals(sharedDir.canonicalPath, file.parentFile!!.canonicalPath)
        assertTrue(file.name.startsWith("IMG_"))
        assertTrue(file.readBytes().contentEquals(content))
    }

    private class FailingInputStream : InputStream() {
        private var delivered = false

        override fun read(): Int = throw IOException("stream broken")

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (delivered) throw IOException("stream broken")
            delivered = true
            b[off] = 'x'.code.toByte()
            return 1
        }
    }

    class FakeProvider : ContentProvider() {
        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            queryError?.let { throw it }
            return MatrixCursor(arrayOf("_display_name")).apply { addRow(arrayOf(displayName)) }
        }

        override fun getType(uri: Uri) = "image/jpeg"

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            if (uri.pathSegments.first() == "null-stream") return null
            if (uri.pathSegments.first() == "denied") throw SecurityException("no grant: $uri")
            throw FileNotFoundException("gone: $uri")
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

        override fun update(uri: Uri, values: ContentValues?, selection: String?,
                            selectionArgs: Array<out String>?) = 0

        companion object {
            var displayName: String? = null
            var queryError: RuntimeException? = null
        }
    }

    private companion object {
        const val SENDER_PACKAGE = "com.example.sender"
        const val AUTHORITY = "com.kasem.receive_sharing_intent.test"
        const val MEDIA_DOCUMENTS_AUTHORITY = "com.android.providers.media.documents"
        const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
        const val DOWNLOADS_DOCUMENTS_AUTHORITY = "com.android.providers.downloads.documents"
        const val OTHER_DOCUMENTS_AUTHORITY = "com.kasem.receive_sharing_intent.test.documents"
    }
}
