package com.gosu.cloudtune.core

import android.Manifest
import android.content.Intent
import android.content.pm.ProviderInfo
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.compositionContext
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.gosu.cloudtune.MainActivity
import com.gosu.cloudtune.core.AppearanceMode
import com.gosu.cloudtune.core.CloudTuneException
import com.gosu.cloudtune.core.RepresentativeFixture
import com.gosu.cloudtune.core.SnapshotScene
import com.gosu.cloudtune.data.SafExporter
import com.gosu.cloudtune.media.AudioMetadataHelper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.time.Duration
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

import com.gosu.cloudtune.ui.CloudTuneAppRuntime
import com.gosu.cloudtune.ui.StatusKind
import com.gosu.cloudtune.ui.fixture

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SafExportAndMediaRuntimeTest {
    class MockSafDocumentsProvider : DocumentsProvider() {
        override fun onCreate(): Boolean = true

        override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
            return documentId == parentDocumentId || documentId.startsWith("$parentDocumentId/")
        }

        override fun queryRoots(projection: Array<out String>?): Cursor {
            val cols = projection?.map { it }?.toTypedArray() ?: arrayOf(
                DocumentsContract.Root.COLUMN_ROOT_ID,
                DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                DocumentsContract.Root.COLUMN_TITLE,
                DocumentsContract.Root.COLUMN_FLAGS
            )
            return MatrixCursor(cols)
        }

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            val file = resolveFile(documentId)
            if (!file.exists()) throw FileNotFoundException("Missing document: $documentId")
            val cursor = MatrixCursor(resolveColumns(projection))
            appendRow(cursor, documentId, file)
            return cursor
        }

        override fun queryChildDocuments(
            parentDocumentId: String,
            projection: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val dir = resolveFile(parentDocumentId)
            if (!dir.isDirectory) throw FileNotFoundException("Not a directory: $parentDocumentId")
            val cursor = MatrixCursor(resolveColumns(projection))
            val children = dir.listFiles()?.sortedBy { it.name }.orEmpty()
            for (child in children) {
                appendRow(cursor, docIdForFile(child), child)
            }
            return cursor
        }

        override fun createDocument(
            parentDocumentId: String,
            mimeType: String,
            displayName: String
        ): String {
            val parent = resolveFile(parentDocumentId)
            if (!parent.isDirectory) throw FileNotFoundException("Parent not a directory: $parentDocumentId")
            val target = File(parent, displayName)
            if (target.exists()) throw IllegalStateException("Already exists: $displayName")
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (!target.mkdirs() && !target.isDirectory) {
                    throw FileNotFoundException("Unable to create directory $displayName")
                }
            } else if (!target.createNewFile()) {
                throw FileNotFoundException("Unable to create file $displayName")
            }
            return docIdForFile(target)
        }

        override fun renameDocument(documentId: String, displayName: String): String {
            if (failRenames) {
                throw UnsupportedOperationException("Simulated provider without rename support")
            }
            val source = resolveFile(documentId)
            if (!source.exists()) throw FileNotFoundException("Missing document: $documentId")
            val dest = File(source.parentFile, displayName)
            if (dest.exists()) throw IllegalStateException("Target exists: $displayName")
            if (!source.renameTo(dest)) {
                throw FileNotFoundException("Rename failed for $documentId -> $displayName")
            }
            return docIdForFile(dest)
        }

        override fun deleteDocument(documentId: String) {
            val target = resolveFile(documentId)
            if (!target.exists()) throw FileNotFoundException("Missing document: $documentId")
            if (!target.deleteRecursively()) {
                throw FileNotFoundException("Delete failed: $documentId")
            }
        }

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor {
            val file = resolveFile(documentId)
            if (!file.exists()) throw FileNotFoundException("Missing document: $documentId")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }

        private fun resolveColumns(projection: Array<out String>?): Array<String> =
            projection?.map { it }?.toTypedArray() ?: DEFAULT_COLUMNS

        private fun appendRow(cursor: MatrixCursor, docId: String, file: File) {
            val mime = if (file.isDirectory) {
                DocumentsContract.Document.MIME_TYPE_DIR
            } else {
                "application/octet-stream"
            }
            val flags = if (file.isDirectory) {
                DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                    DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                    DocumentsContract.Document.FLAG_SUPPORTS_RENAME
            } else {
                DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                    DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                    DocumentsContract.Document.FLAG_SUPPORTS_RENAME
            }
            val names = cursor.columnNames
            val values = Array<Any?>(names.size) { idx ->
                when (names[idx]) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> docId
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> file.name
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> mime
                    DocumentsContract.Document.COLUMN_SIZE -> if (file.isFile) file.length() else 0L
                    DocumentsContract.Document.COLUMN_FLAGS -> flags
                    else -> null
                }
            }
            cursor.addRow(values)
        }

        companion object {
            const val AUTHORITY = "com.gosu.cloudtune.test.saf"
            @Volatile var failRenames: Boolean = false
            private val DEFAULT_COLUMNS = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_FLAGS
            )
            @Volatile var backingRoot: File? = null

            fun resolveFile(documentId: String): File {
                val root = backingRoot ?: throw FileNotFoundException("backingRoot unset")
                if (documentId == "root") return root
                if (!documentId.startsWith("root/")) throw FileNotFoundException("Invalid docId: $documentId")
                val rel = documentId.removePrefix("root/")
                return File(root, rel)
            }

            fun docIdForFile(file: File): String {
                val root = backingRoot!!.canonicalFile
                val target = file.canonicalFile
                if (target == root) return "root"
                val rel = root.toPath().relativize(target.toPath()).toString().replace(File.separatorChar, '/')
                return "root/$rel"
            }
        }
    }

    private fun exportToSafTreeBlocking(
        context: android.content.Context,
        treeUriString: String?,
        stagedFile: File,
        relativeSubpath: String,
        mimeType: String,
        expectedTotalBytes: Long = stagedFile.length(),
        openOutputStreamOverride: ((android.net.Uri) -> OutputStream?)? = null
    ): String = kotlinx.coroutines.runBlocking {
        SafExporter.exportToSafTree(
            context, treeUriString, stagedFile, relativeSubpath, mimeType, expectedTotalBytes, openOutputStreamOverride
        )
    }

    @Test
    fun verifySafExporterTargetSafety() {
        val tempRoot = Files.createTempDirectory("cloudtune-saf-export").toFile()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val exportRoot = File(tempRoot, "exports").apply { mkdirs() }
            MockSafDocumentsProvider.backingRoot = exportRoot
            val providerInfo = ProviderInfo().apply {
                authority = MockSafDocumentsProvider.AUTHORITY
                packageName = activity.packageName
                exported = true
                grantUriPermissions = true
                readPermission = Manifest.permission.MANAGE_DOCUMENTS
                writePermission = Manifest.permission.MANAGE_DOCUMENTS
            }
            Robolectric.buildContentProvider(MockSafDocumentsProvider::class.java).create(providerInfo)

            val treeUri = DocumentsContract.buildTreeDocumentUri(MockSafDocumentsProvider.AUTHORITY, "root")
            val treeUriStr = treeUri.toString()
            Shadows.shadowOf(activity.application).grantPermissions(Manifest.permission.MANAGE_DOCUMENTS)
            activity.grantUriPermission(
                activity.packageName,
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
            assertEquals("exports", SafExporter.persistTreePermission(activity, treeUri))

            val stagedFull = File(tempRoot, "staged.part")
            val part0 = File(tempRoot, "0000.part")
            val newBytes = ByteArray(100_000) { ((it * 19 + 3) and 0xFF).toByte() }
            stagedFull.writeBytes(newBytes)
            part0.writeBytes(newBytes.copyOfRange(0, 50_000))

            // 1) Directory collision MUST throw and keep directory + children intact
            val collidingDir = File(exportRoot, "Collision.flac").apply { mkdirs() }
            val childInside = File(collidingDir, "keep.txt").apply { writeText("precious") }
            assertThrows(CloudTuneException::class.java) {
                exportToSafTreeBlocking(
                    context = activity,
                    treeUriString = treeUriStr,
                    stagedFile = stagedFull,
                    expectedTotalBytes = newBytes.size.toLong(),
                    relativeSubpath = "Collision.flac",
                    mimeType = "audio/flac"
                )
            }
            assertTrue(childInside.isFile)

            // 1b) Truncated staged file vs expectedTotalBytes MUST reject before touching SAF
            assertThrows(CloudTuneException::class.java) {
                exportToSafTreeBlocking(
                    context = activity,
                    treeUriString = treeUriStr,
                    stagedFile = part0,
                    expectedTotalBytes = newBytes.size.toLong(),
                    relativeSubpath = "Truncated.flac",
                    mimeType = "audio/flac"
                )
            }

            // 2) Mid-stream write failure during SAF overwrite MUST preserve existing target file intact & clean up temp sibling
            val albumDir = File(exportRoot, "CD 1").apply { mkdirs() }
            val existingFile = File(albumDir, "Existing.flac")
            val oldBytes = "original-precious-audio-intact".toByteArray(Charsets.UTF_8)
            existingFile.writeBytes(oldBytes)

            assertThrows(CloudTuneException::class.java) {
                exportToSafTreeBlocking(
                    context = activity,
                    treeUriString = treeUriStr,
                    stagedFile = stagedFull,
                    expectedTotalBytes = newBytes.size.toLong(),
                    relativeSubpath = "CD 1/Existing.flac",
                    mimeType = "audio/flac",
                    openOutputStreamOverride = { docUri ->
                        val backing = MockSafDocumentsProvider.resolveFile(DocumentsContract.getDocumentId(docUri))
                        val rawOut = FileOutputStream(backing)
                        object : OutputStream() {
                            private var written = 0
                            override fun write(b: Int) {
                                if (written >= 40_000) throw IOException("simulated mid-stream SAF drop")
                                rawOut.write(b)
                                written += 1
                            }
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                if (written + len > 40_000) {
                                    val partial = (40_000 - written).coerceAtLeast(0)
                                    if (partial > 0) {
                                        rawOut.write(b, off, partial)
                                        written += partial
                                    }
                                    throw IOException("simulated mid-stream SAF drop")
                                }
                                rawOut.write(b, off, len)
                                written += len
                            }
                            override fun close() {
                                rawOut.close()
                            }
                        }
                    }
                )
            }
            assertArrayEquals("Pre-existing SAF file must remain 100% intact on mid-stream failure", oldBytes, existingFile.readBytes())
            assertEquals("Sibling temp document must be deleted on failure", listOf("Existing.flac"), albumDir.list().orEmpty().sorted())

            // 2b) Consecutive renameDocument failure + fallback backup/overwrite failure MUST still preserve existing target file intact
            MockSafDocumentsProvider.failRenames = true
            try {
                assertThrows(CloudTuneException::class.java) {
                    exportToSafTreeBlocking(
                        context = activity,
                        treeUriString = treeUriStr,
                        stagedFile = stagedFull,
                        expectedTotalBytes = newBytes.size.toLong(),
                        relativeSubpath = "CD 1/Existing.flac",
                        mimeType = "audio/flac",
                        openOutputStreamOverride = { docUri ->
                            val backing = MockSafDocumentsProvider.resolveFile(DocumentsContract.getDocumentId(docUri))
                            if (!backing.name.startsWith(".cloudtune-tmp-")) {
                                throw IOException("simulated fallback/backup stream failure after temp staged")
                            }
                            FileOutputStream(backing)
                        }
                    )
                }
                assertArrayEquals(
                    "Pre-existing SAF file must survive when both renameDocument and fallback writes fail",
                    oldBytes,
                    existingFile.readBytes()
                )
                assertEquals(listOf("Existing.flac"), albumDir.list().orEmpty().sorted())
            } finally {
                MockSafDocumentsProvider.failRenames = false
            }

            // 2c) Cancelling (pause / remove / logout) mid-copy stops before the target is replaced
            /** Cancels once a document starting with [namePrefix] is opened and returns every document opened for writing. */
            fun exportCancelledOnOpening(namePrefix: String): List<String> = kotlinx.coroutines.runBlocking {
                val opened = mutableListOf<String>()
                lateinit var exportJob: kotlinx.coroutines.Job
                exportJob = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    SafExporter.exportToSafTree(
                        context = activity,
                        treeUriString = treeUriStr,
                        stagedFile = stagedFull,
                        relativeSubpath = "CD 1/Existing.flac",
                        mimeType = "audio/flac",
                        openOutputStreamOverride = { docUri ->
                            val backing = MockSafDocumentsProvider.resolveFile(DocumentsContract.getDocumentId(docUri))
                            opened += backing.name
                            if (backing.name.startsWith(namePrefix)) exportJob.cancel()
                            FileOutputStream(backing)
                        }
                    )
                }
                exportJob.join()
                assertTrue(exportJob.isCancelled)
                opened
            }
            exportCancelledOnOpening(".cloudtune-tmp-")
            assertArrayEquals("Cancelled export must not replace the existing file", oldBytes, existingFile.readBytes())
            assertEquals(listOf("Existing.flac"), albumDir.list().orEmpty().sorted())

            // 2d) Without rename support the original is overwritten in place, which must never cost its only full copy
            MockSafDocumentsProvider.failRenames = true
            try {
                val openedBeforeCancel = exportCancelledOnOpening(".cloudtune-bak-")
                assertFalse("A cancelled export must not truncate the original", "Existing.flac" in openedBeforeCancel)
                assertArrayEquals(oldBytes, existingFile.readBytes())
                assertEquals(listOf("Existing.flac"), albumDir.list().orEmpty().sorted())

                exportCancelledOnOpening("Existing.flac")
                assertArrayEquals("An overwrite that has begun runs to the end", newBytes, existingFile.readBytes())
                assertEquals(listOf("Existing.flac"), albumDir.list().orEmpty().sorted())

                existingFile.writeBytes(oldBytes)
                val unrestored = assertThrows(CloudTuneException::class.java) {
                    exportToSafTreeBlocking(
                        context = activity,
                        treeUriString = treeUriStr,
                        stagedFile = stagedFull,
                        relativeSubpath = "CD 1/Existing.flac",
                        mimeType = "audio/flac",
                        openOutputStreamOverride = { docUri ->
                            val backing = MockSafDocumentsProvider.resolveFile(DocumentsContract.getDocumentId(docUri))
                            FileOutputStream(backing).also {
                                if (backing.name == "Existing.flac") {
                                    it.close()
                                    throw IOException("simulated storage loss after truncation")
                                }
                            }
                        }
                    )
                }
                val backup = albumDir.listFiles().orEmpty().single { it.name != "Existing.flac" }
                assertArrayEquals("The backup outlives a failed restore", oldBytes, backup.readBytes())
                assertTrue(unrestored.message.orEmpty().contains(backup.name))
                assertTrue(backup.delete())
                existingFile.writeBytes(oldBytes)
            } finally {
                MockSafDocumentsProvider.failRenames = false
            }

            // 3) Valid staged file replacement writes via sibling temp document, verifies byte count, and replaces cleanly
            exportToSafTreeBlocking(
                context = activity,
                treeUriString = treeUriStr,
                stagedFile = stagedFull,
                expectedTotalBytes = newBytes.size.toLong(),
                relativeSubpath = "CD 1/Existing.flac",
                mimeType = "audio/flac"
            )
            assertArrayEquals(newBytes, existingFile.readBytes())
            assertEquals(listOf("Existing.flac"), albumDir.list().orEmpty().sorted())

            // 4) Nested subpath creation via DocumentsContract single-projection child queries
            exportToSafTreeBlocking(
                context = activity,
                treeUriString = treeUriStr,
                stagedFile = part0,
                relativeSubpath = "Jazz/2026 Live/Part0.flac",
                mimeType = "audio/flac"
            )
            assertArrayEquals(newBytes.copyOfRange(0, 50_000), File(exportRoot, "Jazz/2026 Live/Part0.flac").readBytes())

            // 5) sanitizeFileName blocks "." and ".." traversal names
            assertTrue(com.gosu.cloudtune.core.Cloud189Protocol.sanitizeFileName("..") == "_")
            assertTrue(com.gosu.cloudtune.core.Cloud189Protocol.sanitizeFileName(".") == "_")
        } finally {
            MockSafDocumentsProvider.backingRoot = null
            controller.pause().stop().destroy()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyExternalVideoLogoutGuard(): Unit = kotlinx.coroutines.runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-ext-guard").toFile()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            var enteredResolve = kotlinx.coroutines.CompletableDeferred<Unit>()
            var releaseResolve = kotlinx.coroutines.CompletableDeferred<Unit>()
            val transport = object : com.gosu.cloudtune.core.CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): com.gosu.cloudtune.core.CloudHttpResponse {
                    return when {
                        url.contains("refreshToken.do") -> {
                            val b = """{"res_code":0,"accessToken":"at_1","refreshToken":"rt_1"}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getSessionForPC.action") -> {
                            val b = """{"res_code":0,"loginName":"guard@example.invalid","sessionKey":"sk","sessionSecret":"ss","refreshToken":"rt_1"}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            val b = """{"res_code":0,"fileListAO":{"count":0,"folderList":[],"fileList":[]}}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            enteredResolve.complete(Unit)
                            releaseResolve.await()
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/concert.mp4"}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }
            var savedCred = com.gosu.cloudtune.core.PersistedRefreshCredential.createOrNull("rt_init", "guard@example.invalid")
            val memCredStore = object : com.gosu.cloudtune.data.CredentialStore {
                override fun loadCredential() = savedCred
                override fun saveCredential(credential: com.gosu.cloudtune.core.PersistedRefreshCredential) { savedCred = credential }
                override fun clearCredential() { savedCred = null }
            }
            val runtime = CloudTuneAppRuntime(
                appContext = activity.applicationContext,
                cloudClient = com.gosu.cloudtune.core.Cloud189Client(transport),
                accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot),
                credentialStore = memCredStore,
                limiter = com.gosu.cloudtune.core.GlobalTransferLimiter(8),
                enableLiveLoops = false,
                dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
                ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
            )
            runtime.bootstrap().await()
            assertTrue(runtime.isAuthenticated)

            // 1) openVideoExternally completing/cancelled across logout() must not set pendingExternalVideoAction, launch intent, or leave busyLabel stuck
            val video = com.gosu.cloudtune.core.TrackSummary("vid-race", "Concert.mp4", "Videos", 4096L)
            runtime.openVideoExternally(activity, video)
            val extJob1 = runtime.lastExternalVideoJob
            kotlinx.coroutines.withTimeout(15_000L) { enteredResolve.await() }
            assertTrue(runtime.busyLabel != null)
            runtime.logout()
            assertTrue(runtime.busyLabel == null)
            releaseResolve.complete(Unit)
            extJob1?.join()
            runtime.cookieCleanupDeferred?.await()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue("External video preparation completing after logout must not set pendingExternalVideoAction", runtime.pendingExternalVideoAction == null)
            assertTrue("External video preparation completing after logout must not launch intent", Shadows.shadowOf(activity as android.app.Activity).nextStartedActivity == null)
            assertTrue("busyLabel must remain null after logout", runtime.busyLabel == null)

            // 2) downloadVideoAndOpenExternally racing against logout() must not launch intent, overwrite logout statusMessage, or leave busyLabel stuck
            enteredResolve = kotlinx.coroutines.CompletableDeferred()
            releaseResolve = kotlinx.coroutines.CompletableDeferred()
            savedCred = com.gosu.cloudtune.core.PersistedRefreshCredential.createOrNull("rt_init_2", "guard@example.invalid")
            runtime.bootstrap().await()
            assertTrue(runtime.isAuthenticated)

            val dlVideo = com.gosu.cloudtune.core.TrackSummary("vid-dl-race", "Clip.mp4", "Videos", 128L)
            runtime.downloadVideoAndOpenExternally(activity, dlVideo)
            val extJob2 = runtime.lastExternalVideoJob
            kotlinx.coroutines.withTimeout(15_000L) { enteredResolve.await() }
            assertTrue(runtime.busyLabel != null)
            runtime.logout()
            assertTrue(runtime.busyLabel == null)
            releaseResolve.complete(Unit)
            extJob2?.join()
            runtime.cookieCleanupDeferred?.await()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Download-and-open completing after logout must not launch intent", Shadows.shadowOf(activity as android.app.Activity).nextStartedActivity == null)
            assertTrue("busyLabel must remain null after logout", runtime.busyLabel == null)
            assertTrue("statusMessage must keep logout notice", runtime.statusMessage == "已退出登录并清理当前会话")
        } finally {
            controller.pause().stop().destroy()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifySafFirstExportAndDecoupledExternalVideoGeneration(): Unit = kotlinx.coroutines.runBlocking {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        // Same root as production, because file_paths.xml only shares filesDir/accounts.
        val scopedFilesRoot = activity.applicationContext.filesDir
        val mediaBytes = ByteArray(64) { 0x42 }
        try {
            val store = com.gosu.cloudtune.data.AccountStore(scopedFilesRoot)
            val preseedPaths = store.paths("saf@example.invalid")
            val preseedCache = com.gosu.cloudtune.core.CacheManager(preseedPaths.cacheDir)
            val preseededVideoFile = preseedCache.cacheFile("vid-dl-cached", "CachedShow.mp4").apply {
                parentFile?.mkdirs()
                writeBytes(mediaBytes)
            }
            preseedCache.recordCompletedFile(
                trackId = "vid-dl-cached",
                file = preseededVideoFile,
                sizeBytes = mediaBytes.size.toLong(),
                limitBytes = 16L * 1024L * 1024L
            )

            var videoEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
            var videoRelease = kotlinx.coroutines.CompletableDeferred<Unit>()
            val transport = object : com.gosu.cloudtune.core.CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): com.gosu.cloudtune.core.CloudHttpResponse {
                    return when {
                        url.contains("refreshToken.do") -> {
                            val b = """{"res_code":0,"accessToken":"at_1","refreshToken":"rt_1"}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getSessionForPC.action") -> {
                            val b = """{"res_code":0,"loginName":"saf@example.invalid","sessionKey":"sk","sessionSecret":"ss","refreshToken":"rt_1"}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            val b = """{"res_code":0,"fileListAO":{"count":0,"folderList":[],"fileList":[]}}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            if (url.contains("fileId=vid-gated") || url.contains("fileId=vid-dl-gated")) {
                                videoEntered.complete(Unit)
                                videoRelease.await()
                                if (url.contains("fileId=vid-dl-gated")) {
                                    throw com.gosu.cloudtune.core.CloudTuneException("模拟视频缓存源波动")
                                }
                            }
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/media.mp4"}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }
            var savedCred = com.gosu.cloudtune.core.PersistedRefreshCredential.createOrNull("rt_saf", "saf@example.invalid")
            val memCredStore = object : com.gosu.cloudtune.data.CredentialStore {
                override fun loadCredential() = savedCred
                override fun saveCredential(credential: com.gosu.cloudtune.core.PersistedRefreshCredential) { savedCred = credential }
                override fun clearCredential() { savedCred = null }
            }
            val runtime = CloudTuneAppRuntime(
                appContext = activity.applicationContext,
                cloudClient = com.gosu.cloudtune.core.Cloud189Client(transport),
                accountStore = store,
                credentialStore = memCredStore,
                limiter = com.gosu.cloudtune.core.GlobalTransferLimiter(8),
                enableLiveLoops = false,
                dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
                ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
            )
            runtime.bootstrap().await()
            assertTrue(runtime.isAuthenticated)

            // 1) Issue 4: onSafTreeSelected persists exportTreeUri for active account BEFORE invoking onSaved, and ignores logged-out calls
            assertNull(runtime.committedSettings.exportTreeUri)
            val pickedUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ACloudTuneExports")
            var callbackUri: String? = null
            runtime.onSafTreeSelected(activity, pickedUri) { savedTreeUri ->
                callbackUri = savedTreeUri
            }
            assertEquals(pickedUri.toString(), callbackUri)
            assertEquals(pickedUri.toString(), runtime.committedSettings.exportTreeUri)
            assertEquals(
                pickedUri.toString(),
                runtime.accountStore.loadSettingsOrNull(runtime.accountStorageKey!!)?.exportTreeUri
            )

            runtime.logout()
            runtime.cookieCleanupDeferred?.await()
            var postLogoutCallbackInvoked = false
            runtime.onSafTreeSelected(activity, pickedUri) { postLogoutCallbackInvoked = true }
            assertFalse(postLogoutCallbackInvoked)
            assertNull(runtime.committedSettings.exportTreeUri)

            savedCred = com.gosu.cloudtune.core.PersistedRefreshCredential.createOrNull("rt_saf_2", "saf@example.invalid")
            runtime.bootstrap().await()
            assertTrue(runtime.isAuthenticated)

            // 2) Issue 10a: Background audio playTrack (incrementing playbackGeneration) MUST NOT abort openVideoExternally
            val gatedVideo = com.gosu.cloudtune.core.TrackSummary("vid-gated", "Stage4K.mp4", "Videos", mediaBytes.size.toLong())
            runtime.updatePlaybackMode(com.gosu.cloudtune.core.PlaybackMode.STREAM_CACHE)
            runtime.openVideoExternally(activity, gatedVideo)
            val extJob = runtime.lastExternalVideoJob
            kotlinx.coroutines.withTimeout(15_000L) { videoEntered.await() }
            runtime.playTrack(com.gosu.cloudtune.core.TrackSummary("audio-bg", "AutoAdvance.flac", "Music", mediaBytes.size.toLong()))
            runtime.lastPlaybackJob?.join()
            assertEquals("audio-bg", runtime.currentTrackId)
            videoRelease.complete(Unit)
            extJob?.join()
            assertEquals("vid-gated", runtime.pendingExternalVideoAction?.video?.id)

            // 2b) Issue 10b: downloadVideoAndOpenExternally MUST ALSO survive background audio playTrack (not aborted by playbackGeneration)
            runtime.pendingExternalVideoAction = null
            videoEntered = kotlinx.coroutines.CompletableDeferred()
            videoRelease = kotlinx.coroutines.CompletableDeferred()
            val dlGatedVideo = com.gosu.cloudtune.core.TrackSummary("vid-dl-gated", "GatedShow.mp4", "Videos", mediaBytes.size.toLong())
            runtime.downloadVideoAndOpenExternally(activity, dlGatedVideo)
            val dlExtJob = runtime.lastExternalVideoJob
            kotlinx.coroutines.withTimeout(15_000L) { videoEntered.await() }
            runtime.playTrack(com.gosu.cloudtune.core.TrackSummary("audio-bg-2", "AutoAdvance2.flac", "Music", mediaBytes.size.toLong()))
            runtime.lastPlaybackJob?.join()
            assertEquals("audio-bg-2", runtime.currentTrackId)
            videoRelease.complete(Unit)
            dlExtJob?.join()
            assertTrue(
                "downloadVideoAndOpenExternally must retain its externalVideoGeneration across playTrack, got: ${runtime.statusMessage}",
                runtime.statusMessage?.contains("模拟视频缓存源波动") == true
            )

            Shadows.shadowOf(activity as android.app.Activity).clearNextStartedActivities()
            val dlCachedVideo = com.gosu.cloudtune.core.TrackSummary("vid-dl-cached", "CachedShow.mp4", "Videos", mediaBytes.size.toLong())
            runtime.downloadVideoAndOpenExternally(activity, dlCachedVideo)
            runtime.lastExternalVideoJob?.join()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(runtime.cacheUsageBytes >= mediaBytes.size.toLong())
            assertNotNull(
                "downloadVideoAndOpenExternally must launch FileProvider chooser for cached video",
                Shadows.shadowOf(activity as android.app.Activity).nextStartedActivity
            )

            // Conversely, openVideoInApp MUST cancel/invalidate pending external video handoff
            runtime.pendingExternalVideoAction = null
            videoEntered = kotlinx.coroutines.CompletableDeferred()
            videoRelease = kotlinx.coroutines.CompletableDeferred()
            runtime.openVideoExternally(activity, gatedVideo)
            val extJob2 = runtime.lastExternalVideoJob
            kotlinx.coroutines.withTimeout(15_000L) { videoEntered.await() }
            runtime.openVideoInApp(com.gosu.cloudtune.core.TrackSummary("vid-inapp", "InApp.mp4", "Videos", mediaBytes.size.toLong()))
            videoRelease.complete(Unit)
            extJob2?.join()
            runtime.lastInAppVideoJob?.join()
            assertNull(runtime.pendingExternalVideoAction)
            assertEquals("vid-inapp", runtime.activeVideoTrack?.id)
            runtime.closeVideoPlayer()
        } finally {
            controller.pause().stop().destroy()
            scopedFilesRoot.deleteRecursively()
        }
    }

    @Test
    fun verifySampledArtworkDownsamplingAndCompactThumbnail() {
        val width = 2048
        val height = 2048
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val r = (x * 13 + y * 5) and 0xFF
                val g = (x * 3 + y * 17) and 0xFF
                val b = ((x xor y) * 29) and 0xFF
                pixels[row + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val hugeBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
        val rawPngBytes = ByteArrayOutputStream().use { out ->
            assertTrue(hugeBitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        }
        hugeBitmap.recycle()
        assertTrue(
            "Synthetic 2048x2048 PNG should exceed inline threshold, got ${rawPngBytes.size}",
            rawPngBytes.size > AudioMetadataHelper.MAX_INLINE_ARTWORK_BYTES
        )

        val sampled = AudioMetadataHelper.decodeSampledBitmap(rawPngBytes, maxDimensionPx = 512)
        assertNotNull("decodeSampledBitmap must decode valid 2048x2048 PNG", sampled)
        assertTrue("Decoded width must be <= 512, got ${sampled!!.width}", sampled.width <= 512)
        assertTrue("Decoded height must be <= 512, got ${sampled.height}", sampled.height <= 512)
        sampled.recycle()

        val compactBytes = AudioMetadataHelper.compactArtworkBytes(rawPngBytes, maxDimensionPx = 512)
        assertNotNull("compactArtworkBytes must return compact thumbnail bytes", compactBytes)
        assertTrue(
            "Compact bytes (${compactBytes!!.size}) must be much smaller than raw PNG (${rawPngBytes.size})",
            compactBytes.size < rawPngBytes.size / 2
        )
        assertTrue(
            "Compact bytes (${compactBytes.size}) must fit Binder-safe threshold",
            compactBytes.size <= AudioMetadataHelper.MAX_INLINE_ARTWORK_BYTES * 2
        )

        val redecoded = AudioMetadataHelper.decodeSampledBitmap(compactBytes, maxDimensionPx = 512)
        assertNotNull(redecoded)
        assertTrue(redecoded!!.width in 1..512 && redecoded.height in 1..512)
        redecoded.recycle()

        // Covers above the byte cap are re-encoded at the size the UI displays
        val uiBytes = AudioMetadataHelper.compactArtworkBytes(
            rawPngBytes,
            AudioMetadataHelper.MAX_HIRES_ARTWORK_DIMENSION_PX,
            maxBytes = rawPngBytes.size - 1
        )
        val uiCover = AudioMetadataHelper.decodeSampledBitmap(uiBytes, maxDimensionPx = 2048)
        assertEquals(1024, uiCover?.width)
        uiCover?.recycle()
    }


    @Test
    fun verifyProgressiveBootstrapSkipPreviousRestartAndCloudFolderQueue(): Unit = kotlinx.coroutines.runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-v13-runtime").toFile()
        try {
            val listFilesCount = java.util.concurrent.atomic.AtomicInteger(0)
            val simulate429 = java.util.concurrent.atomic.AtomicBoolean(true)
            val transport = object : com.gosu.cloudtune.core.CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): com.gosu.cloudtune.core.CloudHttpResponse {
                    return when {
                        url.contains("listFiles.action") -> {
                            listFilesCount.incrementAndGet()
                            if (simulate429.get()) {
                                com.gosu.cloudtune.core.CloudHttpResponse(429, mapOf("retry-after" to "15"), ByteArray(0))
                            } else {
                                val b = """{"res_code":0,"fileListAO":{"count":2,"folderList":[],"fileList":[{"id":"c-a1","name":"01. Prelude.flac","size":1024},{"id":"c-a2","name":"02. Fugue.flac","size":2048}]}}"""
                                com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                            }
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/audio.flac"}"""
                            com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            var storedCred = com.gosu.cloudtune.core.PersistedRefreshCredential.createOrNull(
                refreshToken = "rt_v13",
                accountName = "v13@example.invalid",
                accessToken = "at_v13",
                sessionKey = "sk_tier1",
                sessionSecret = "ss_tier1"
            )
            val memCredStore = object : com.gosu.cloudtune.data.CredentialStore {
                override fun loadCredential() = storedCred
                override fun saveCredential(credential: com.gosu.cloudtune.core.PersistedRefreshCredential) { storedCred = credential }
                override fun clearCredential() { storedCred = null }
            }

            val runtime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = com.gosu.cloudtune.core.Cloud189Client(transport),
                accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot),
                credentialStore = memCredStore,
                limiter = com.gosu.cloudtune.core.GlobalTransferLimiter(4),
                enableLiveLoops = true,
                dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
                ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
            )
            try {
                // 1) Transient HTTP 429 on cold-start sets canRetryStoredSessionRestore = true
                runtime.bootstrap().await()
                assertFalse(runtime.isAuthenticated)
                assertTrue(runtime.canRetryStoredSessionRestore)
                assertEquals(1, listFilesCount.get())

                // 2) retrySessionRestore() recovers via Tier 1 and reuses initialRootBrowse without duplicate listFiles
                simulate429.set(false)
                runtime.retrySessionRestore().await()
                assertTrue(runtime.isAuthenticated)
                assertFalse(runtime.canRetryStoredSessionRestore)
                assertEquals("Tier 1 restore must reuse initialRootBrowse with zero extra listFiles calls", 2, listFilesCount.get())
                assertEquals(2, runtime.cloudBrowser.payload?.audioFiles?.size)
                assertEquals(2, runtime.videoBrowser.payload?.audioFiles?.size)

                // 3) playTrackFromCloudFolder queues remaining folder tracks automatically
                runtime.updatePlaybackMode(com.gosu.cloudtune.core.PlaybackMode.STREAM_CACHE)
                val folderAudios = runtime.cloudBrowser.payload!!.audioFiles
                runtime.playTrackFromCloudFolder(folderAudios[0], folderAudios)
                runtime.lastPlaybackJob?.join()
                assertEquals("c-a1", runtime.currentTrackId)
                assertEquals(listOf("c-a2"), runtime.upNextQueue.map { it.id })

                // 4) Skip-previous >= 3.5s restart threshold syncs bridge and seeks to 0:00 instead of changing track
                runtime.clearUpNextQueue()
                runtime.tracks = folderAudios
                runtime.shuffle = false
                runtime.loopMode = com.gosu.cloudtune.core.LoopMode.OFF
                runtime.playTrack(folderAudios[0])
                runtime.lastPlaybackJob?.join()
                assertEquals("c-a1", runtime.currentTrackId)
                assertFalse(runtime.canSkipPrevious)
                assertFalse(com.gosu.cloudtune.media.PlaybackSessionBridge.canSkipPrevious)

                runtime.duration = 180.0
                runtime.seekTo(5.0)
                assertTrue(runtime.canSkipPrevious)
                assertTrue(com.gosu.cloudtune.media.PlaybackSessionBridge.canSkipPrevious)

                runtime.playAdjacent(-1)
                assertEquals("c-a1", runtime.currentTrackId)
                assertEquals(0.0, runtime.currentTime, 0.001)
                assertFalse(runtime.canSkipPrevious)
                assertFalse(com.gosu.cloudtune.media.PlaybackSessionBridge.canSkipPrevious)
            } finally {
                runtime.logout()
                runtime.cookieCleanupDeferred?.await()
                runtime.streamServer?.close()
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyZeroPiiResumptionBackgroundPositionPersistenceServiceTeardownAndDownloadFirstRelease() = kotlinx.coroutines.runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-resumption-test").toFile()
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val prefsName = "test_resumption_prefs_${System.nanoTime()}"
        val prefs = ctx.getSharedPreferences(prefsName, android.content.Context.MODE_PRIVATE)
        try {
            val secretAccount = "pii-user@example.invalid"
            val secretFileName = "Private Recording - Live.flac"
            val expectedHash = Cloud189Protocol.accountBucketHash(secretAccount)

            // Pre-seed legacy PII keys that MUST be scrubbed on write & logout
            prefs.edit()
                .putString(CloudTuneAppRuntime.KEY_LEGACY_RESUME_ACCOUNT, secretAccount)
                .putString(CloudTuneAppRuntime.KEY_LEGACY_RESUME_TRACK_NAME, secretFileName)
                .apply()

            val accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot)
            val track = TrackSummary(
                id = "t-res-1",
                name = secretFileName,
                folderPath = "Music",
                sizeBytes = 4096L,
                title = "Midnight Signal",
                artist = "Studio Ensemble",
                album = "Session Tape"
            )
            accountStore.saveLibrary(secretAccount, listOf(track))
            val acctPaths = accountStore.paths(secretAccount)
            val cacheManager = CacheManager(acctPaths.cacheDir)
            val cachedDest = cacheManager.cacheFile(track.id, track.name)
            cachedDest.parentFile?.mkdirs()
            cachedDest.writeBytes(ByteArray(4096) { 0x42 })
            cacheManager.recordCompletedFile(track.id, cachedDest, 4096L, 64L * 1024L * 1024L)

            val runtime = CloudTuneAppRuntime(
                appContext = null,
                accountStore = accountStore,
                credentialStore = null,
                limiter = GlobalTransferLimiter(4),
                enableLiveLoops = true,
                dispatcher = Dispatchers.Default,
                ioDispatcher = Dispatchers.IO
            )
            runtime.uiPrefs = prefs
            runtime.resumePersistIntervalMs = 30L
            val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
            runtime.resumeClockMs = { clockMs.get() }
            try {
                runtime.activateAccount(secretAccount, "Studio User")
                runtime.activeTrack = track
                runtime.currentTrackId = track.id
                runtime.duration = 240.0
                // Simulate backgrounded / screen-off UI (attachedUiCount == 0, isUiForegroundVisible == false)
                runtime.setUiForegroundVisible(false)

                val listeners = java.util.concurrent.CopyOnWriteArrayList<androidx.media3.common.Player.Listener>()
                val fakePlaying = java.util.concurrent.atomic.AtomicBoolean(false)
                val fakePosMs = java.util.concurrent.atomic.AtomicLong(0L)
                val fakeState = java.util.concurrent.atomic.AtomicInteger(androidx.media3.common.Player.STATE_READY)

                val rawPlayer = java.lang.reflect.Proxy.newProxyInstance(
                    androidx.media3.common.Player::class.java.classLoader,
                    arrayOf(androidx.media3.common.Player::class.java)
                ) { _, method, args ->
                    when (method.name) {
                        "addListener" -> {
                            (args?.get(0) as? androidx.media3.common.Player.Listener)?.let { listeners.add(it) }
                            null
                        }
                        "removeListener" -> {
                            (args?.get(0) as? androidx.media3.common.Player.Listener)?.let { listeners.remove(it) }
                            null
                        }
                        "isPlaying" -> fakePlaying.get()
                        "getPlayWhenReady" -> fakePlaying.get()
                        "getCurrentPosition" -> fakePosMs.get()
                        "getPlaybackState" -> fakeState.get()
                        "getCurrentMediaItem" -> null
                        "getMediaItemCount" -> 1
                        "hashCode" -> System.identityHashCode(listeners)
                        "equals" -> false
                        "toString" -> "FakeRawServicePlayer"
                        else -> when (method.returnType) {
                            Boolean::class.javaPrimitiveType -> false
                            Int::class.javaPrimitiveType -> 0
                            Long::class.javaPrimitiveType -> 0L
                            Float::class.javaPrimitiveType -> 0f
                            Double::class.javaPrimitiveType -> 0.0
                            else -> null
                        }
                    }
                } as androidx.media3.common.Player

                runtime.bindRawServicePlayer(rawPlayer)

                // 1) Active background playback: ticker persists throttled progress even with UI detached/backgrounded
                fakePosMs.set(18_000L)
                fakePlaying.set(true)
                clockMs.addAndGet(500L)
                listeners.forEach { it.onIsPlayingChanged(true) }
                assertEquals(18_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                fakePosMs.set(31_000L)
                clockMs.addAndGet(1_000L)
                val waitDeadline = System.nanoTime() + 3_000_000_000L
                while (prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L) != 31_000L && System.nanoTime() < waitDeadline) {
                    kotlinx.coroutines.delay(15L)
                }
                assertEquals(
                    "Background playback ticker must persist updated playback position without foreground UI",
                    31_000L,
                    prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L)
                )

                // 2) Seek via ViewModel immediately persists position
                runtime.seekTo(42.5)
                assertEquals(42_500L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                // 3) External seek via service player discontinuity immediately persists position
                val oldPos = androidx.media3.common.Player.PositionInfo(null, 0, null, null, 0, 42_500L, 42_500L, -1, -1)
                val newPos = androidx.media3.common.Player.PositionInfo(null, 0, null, null, 0, 61_000L, 61_000L, -1, -1)
                fakePosMs.set(61_000L)
                listeners.forEach {
                    it.onPositionDiscontinuity(oldPos, newPos, androidx.media3.common.Player.DISCONTINUITY_REASON_SEEK)
                }
                assertEquals(61_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                // 4) Pause immediately persists position
                fakePosMs.set(73_000L)
                fakePlaying.set(false)
                listeners.forEach { it.onIsPlayingChanged(false) }
                assertEquals(73_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                // 5) PlaybackService teardown (unbindRawServicePlayer) immediately persists final position
                fakePosMs.set(95_000L)
                runtime.unbindRawServicePlayer(rawPlayer)
                assertEquals(95_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                // 6) Verify ZERO plaintext loginName or track filename in SharedPreferences & legacy keys removed
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_LEGACY_RESUME_ACCOUNT))
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_LEGACY_RESUME_TRACK_NAME))
                assertEquals(expectedHash, prefs.getString(CloudTuneAppRuntime.KEY_RESUME_ACCOUNT_HASH, null))
                assertEquals(track.id, prefs.getString(CloudTuneAppRuntime.KEY_RESUME_TRACK_ID, null))
                for ((k, v) in prefs.all) {
                    assertFalse("Prefs key leaked loginName: $k", k.contains(secretAccount, ignoreCase = true))
                    assertFalse("Prefs key leaked filename: $k", k.contains("Private Recording", ignoreCase = true))
                    val strVal = v?.toString().orEmpty()
                    assertFalse("Prefs value leaked loginName: $strVal", strVal.contains(secretAccount, ignoreCase = true))
                    assertFalse("Prefs value leaked filename: $strVal", strVal.contains("Private Recording", ignoreCase = true))
                }

                // 7) Cold resumption from fresh unauthenticated runtime resolves cache & library.json by bucket hash
                val coldRuntime = CloudTuneAppRuntime(
                    appContext = null,
                    accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot),
                    credentialStore = null,
                    enableLiveLoops = false
                )
                coldRuntime.uiPrefs = prefs
                val coldSnapshot = resumeFromDisk(coldRuntime)
                assertNotNull("Cold resumption must succeed using bucket hash without loginName/filename in prefs", coldSnapshot)
                assertEquals(95_000L, coldSnapshot!!.startPositionMs)
                assertEquals(1, coldSnapshot.mediaItems.size)
                assertEquals(track.id, coldSnapshot.mediaItems[0].mediaId)
                assertEquals("Midnight Signal", coldSnapshot.mediaItems[0].mediaMetadata.title?.toString())
                assertEquals("Studio Ensemble", coldSnapshot.mediaItems[0].mediaMetadata.artist?.toString())

                // Cold resumption also succeeds when library.json is missing (falls back to cached file metadata)
                acctPaths.libraryFile.delete()
                val coldNoLibRuntime = CloudTuneAppRuntime(
                    appContext = null,
                    accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot),
                    credentialStore = null,
                    enableLiveLoops = false
                )
                coldNoLibRuntime.uiPrefs = prefs
                val fallbackSnapshot = resumeFromDisk(coldNoLibRuntime)
                assertNotNull(fallbackSnapshot)
                assertEquals(95_000L, fallbackSnapshot!!.startPositionMs)
                assertEquals(track.id, fallbackSnapshot.mediaItems[0].mediaId)

                // 8) DOWNLOAD_FIRST via CloudTuneAppRuntime releases its shared MediaCacheSession after completion
                val dlBytes = ByteArray(131_072) { idx -> ((idx * 7 + 3) and 0xFF).toByte() }
                val dlTrack = TrackSummary("t-dl-release", "DownloadFirst.flac", "Music", dlBytes.size.toLong())
                java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1")).use { httpServer ->
                    val serverPort = httpServer.localPort
                    val stopServer = java.util.concurrent.atomic.AtomicBoolean(false)
                    val acceptThread = Thread {
                        while (!stopServer.get() && !httpServer.isClosed) {
                            val sock = runCatching { httpServer.accept() }.getOrNull() ?: break
                            try {
                                val reader = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
                                var rangeHeader: String? = null
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                    if (line.lowercase().startsWith("range:")) {
                                        rangeHeader = line.substringAfter(":").trim()
                                    }
                                }
                                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                                val resolved = parsed?.resolve(dlBytes.size.toLong()) ?: (0L to (dlBytes.size - 1L))
                                val slice = dlBytes.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                                val status = if (parsed != null) "206 Partial Content" else "200 OK"
                                val crHeader = if (parsed != null) {
                                    "Content-Range: bytes ${resolved.first}-${resolved.second}/${dlBytes.size}\r\n"
                                } else {
                                    ""
                                }
                                val hdr = "HTTP/1.1 $status\r\n" +
                                    "Accept-Ranges: bytes\r\n" +
                                    crHeader +
                                    "Content-Length: ${slice.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                val out = sock.getOutputStream()
                                out.write(hdr.toByteArray(Charsets.US_ASCII))
                                out.write(slice)
                                out.flush()
                            } catch (_: Throwable) {
                            } finally {
                                runCatching { sock.close() }
                            }
                        }
                    }.apply { isDaemon = true; start() }

                    val dlTransport = ScriptedHttpTransport { url, _, _, _, _ ->
                        when {
                            url.contains("getSessionForPC.action") ->
                                CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"$secretAccount","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                            url.contains("getFileDownloadUrl.action") ->
                                CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"http://127.0.0.1:$serverPort/dl.flac"}""".toByteArray())
                            else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                        }
                    }
                    val dlClient = Cloud189Client(dlTransport)
                    dlClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=dl")
                    val dlRuntime = CloudTuneAppRuntime(
                        appContext = null,
                        cloudClient = dlClient,
                        accountStore = accountStore,
                        credentialStore = null,
                        limiter = GlobalTransferLimiter(4),
                        enableLiveLoops = true,
                        dispatcher = Dispatchers.Default,
                        ioDispatcher = Dispatchers.IO
                    )
                    try {
                        dlRuntime.activateAccount(secretAccount, "Studio User")
                        dlRuntime.playTrack(dlTrack, modeOverride = PlaybackMode.DOWNLOAD_FIRST)
                        val dlDeadline = System.nanoTime() + 10_000_000_000L
                        while ((dlRuntime.loadingTrackId != null || !dlRuntime.isPlaying) && System.nanoTime() < dlDeadline) {
                            kotlinx.coroutines.delay(15L)
                        }
                        assertEquals(dlTrack.id, dlRuntime.currentTrackId)
                        assertTrue("DOWNLOAD_FIRST must finish loading and enter playing state (status=${dlRuntime.statusMessage})", dlRuntime.isPlaying && dlRuntime.loadingTrackId == null)
                        val dlServer = dlRuntime.streamServer
                        assertNotNull(dlServer)
                        dlServer!!.awaitPendingSessionFinalizerForTest(expectedHash, dlTrack.id)
                        assertFalse(
                            "DOWNLOAD_FIRST must release its shared MediaCacheSession after completion",
                            dlServer.hasActiveOrWarmSession(expectedHash, dlTrack.id)
                        )
                        val promotedFile = CacheManager(acctPaths.cacheDir).existingCachedFile(dlTrack.id)
                        assertNotNull("DOWNLOAD_FIRST must promote full cached file to disk", promotedFile)
                        assertArrayEquals(dlBytes, promotedFile!!.readBytes())
                    } finally {
                        stopServer.set(true)
                        runCatching { httpServer.close() }
                        acceptThread.join(1_000L)
                        dlRuntime.logout()
                        dlRuntime.streamServer?.close()
                        dlRuntime.networkMonitor.stop()
                    }
                }

                // 9) Logout scrubs all resumption keys
                runtime.logout()
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_RESUME_ACCOUNT_HASH))
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_RESUME_TRACK_ID))
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS))
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_LEGACY_RESUME_ACCOUNT))
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_LEGACY_RESUME_TRACK_NAME))
            } finally {
                runtime.logout()
                runtime.streamServer?.close()
                runtime.networkMonitor.stop()
            }
        } finally {
            prefs.edit().clear().apply()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyColdResumeBootstrapGenerationIdleNonClobberBackwardClockAndFallbackLeakCleanup() = kotlinx.coroutines.runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-resumption-edge-test").toFile()
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val prefsName = "test_resumption_edge_prefs_${System.nanoTime()}"
        val prefs = ctx.getSharedPreferences(prefsName, android.content.Context.MODE_PRIVATE)
        try {
            val secretAccount = "cold-resume@example.invalid"
            val expectedHash = Cloud189Protocol.accountBucketHash(secretAccount)
            val accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot)
            val track = TrackSummary(
                id = "t-cold-1",
                name = "ColdResume.flac",
                folderPath = "Music",
                sizeBytes = 4096L,
                title = "Cold Track",
                artist = "Cold Artist",
                album = "Cold Album"
            )
            accountStore.saveLibrary(secretAccount, listOf(track))
            val acctPaths = accountStore.paths(secretAccount)
            val cm = CacheManager(acctPaths.cacheDir)
            val cachedDest = cm.cacheFile(track.id, track.name)
            cachedDest.parentFile?.mkdirs()
            cachedDest.writeBytes(ByteArray(4096) { 0x31 })
            cm.recordCompletedFile(track.id, cachedDest, 4096L, 64L * 1024L * 1024L)

            prefs.edit()
                .putString(CloudTuneAppRuntime.KEY_RESUME_ACCOUNT_HASH, expectedHash)
                .putString(CloudTuneAppRuntime.KEY_RESUME_TRACK_ID, track.id)
                .putLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, 54_000L)
                .apply()

            // 1) Cold resumption followed by bootstrap()->activateAccount() for the SAME account MUST preserve
            //    playbackGeneration so live cold-resumed MediaItem events (seek/pause/teardown) are NOT dropped!
            val coldRuntime = CloudTuneAppRuntime(
                appContext = null,
                accountStore = accountStore,
                credentialStore = null,
                limiter = GlobalTransferLimiter(4),
                enableLiveLoops = true,
                dispatcher = Dispatchers.Default,
                ioDispatcher = Dispatchers.IO
            )
            coldRuntime.uiPrefs = prefs
            coldRuntime.resumePersistIntervalMs = 5_000L
            val clockMs = java.util.concurrent.atomic.AtomicLong(10_000L)
            coldRuntime.resumeClockMs = { clockMs.get() }
            try {
                val snap = resumeFromDisk(coldRuntime)
                assertNotNull(snap)
                val resumedItem = snap!!.mediaItems[0]
                val genAtResume = coldRuntime.currentPlaybackGenerationForTest

                val listeners = java.util.concurrent.CopyOnWriteArrayList<androidx.media3.common.Player.Listener>()
                val fakePlaying = java.util.concurrent.atomic.AtomicBoolean(true)
                val fakePosMs = java.util.concurrent.atomic.AtomicLong(54_000L)
                val fakeState = java.util.concurrent.atomic.AtomicInteger(androidx.media3.common.Player.STATE_READY)
                val fakeItemCount = java.util.concurrent.atomic.AtomicInteger(1)
                val fakeItemRef = java.util.concurrent.atomic.AtomicReference<androidx.media3.common.MediaItem?>(resumedItem)

                val rawPlayer = java.lang.reflect.Proxy.newProxyInstance(
                    androidx.media3.common.Player::class.java.classLoader,
                    arrayOf(androidx.media3.common.Player::class.java)
                ) { _, method, args ->
                    when (method.name) {
                        "addListener" -> {
                            (args?.get(0) as? androidx.media3.common.Player.Listener)?.let { listeners.add(it) }
                            null
                        }
                        "removeListener" -> {
                            (args?.get(0) as? androidx.media3.common.Player.Listener)?.let { listeners.remove(it) }
                            null
                        }
                        "isPlaying" -> fakePlaying.get()
                        "getPlayWhenReady" -> fakePlaying.get()
                        "getCurrentPosition" -> fakePosMs.get()
                        "getPlaybackState" -> fakeState.get()
                        "getCurrentMediaItem" -> fakeItemRef.get()
                        "getMediaItemCount" -> fakeItemCount.get()
                        "hashCode" -> System.identityHashCode(listeners)
                        "equals" -> false
                        "toString" -> "FakeColdResumePlayer"
                        else -> when (method.returnType) {
                            Boolean::class.javaPrimitiveType -> false
                            Int::class.javaPrimitiveType -> 0
                            Long::class.javaPrimitiveType -> 0L
                            Float::class.javaPrimitiveType -> 0f
                            Double::class.javaPrimitiveType -> 0.0
                            else -> null
                        }
                    }
                } as androidx.media3.common.Player

                coldRuntime.bindRawServicePlayer(rawPlayer)

                // Simulate PlaybackService bootstrap() finishing and activating the same account
                coldRuntime.activateAccount(secretAccount, "Cold User")
                assertEquals(
                    "activateAccount for same cold-resumed account must preserve playbackGeneration",
                    genAtResume,
                    coldRuntime.currentPlaybackGenerationForTest
                )

                // Seek & pause events on the original cold-resumed MediaItem must still be honored
                val oldPos = androidx.media3.common.Player.PositionInfo(null, 0, resumedItem, null, 0, 54_000L, 54_000L, -1, -1)
                val newPos = androidx.media3.common.Player.PositionInfo(null, 0, resumedItem, null, 0, 68_000L, 68_000L, -1, -1)
                fakePosMs.set(68_000L)
                listeners.forEach {
                    it.onPositionDiscontinuity(oldPos, newPos, androidx.media3.common.Player.DISCONTINUITY_REASON_SEEK)
                }
                assertEquals(68_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                // Backward clock jump must NOT stall non-forced resumption saves
                clockMs.set(1_000L)
                fakePosMs.set(79_000L)
                listeners.forEach { it.onIsPlayingChanged(true) }
                assertEquals(79_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                // Pause persists 84_000L
                fakePosMs.set(84_000L)
                fakePlaying.set(false)
                listeners.forEach { it.onIsPlayingChanged(false) }
                assertEquals(84_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                // 2) STATE_IDLE (0ms), STATE_ENDED (240_000ms), or stale MediaItem must NEVER clobber saved position on teardown!
                fakeState.set(androidx.media3.common.Player.STATE_IDLE)
                fakeItemCount.set(0)
                fakePosMs.set(0L)
                assertFalse(coldRuntime.persistActiveResumptionFromPlayer(rawPlayer, force = true))
                assertEquals(84_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                fakeState.set(androidx.media3.common.Player.STATE_ENDED)
                fakeItemCount.set(1)
                fakePosMs.set(240_000L)
                assertFalse(coldRuntime.persistActiveResumptionFromPlayer(rawPlayer, force = true))
                assertEquals(84_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                val staleItem = androidx.media3.common.MediaItem.Builder()
                    .setMediaId("other-track")
                    .setUri("file:///tmp/other.flac")
                    .build()
                fakeState.set(androidx.media3.common.Player.STATE_READY)
                fakeItemRef.set(staleItem)
                fakePosMs.set(5_000L)
                assertFalse(coldRuntime.persistActiveResumptionFromPlayer(rawPlayer, force = true))
                assertEquals(84_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))

                coldRuntime.unbindRawServicePlayer(rawPlayer)
                assertEquals(84_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))
            } finally {
                coldRuntime.logout()
                coldRuntime.streamServer?.close()
                coldRuntime.networkMonitor.stop()
            }

            // 3) Real Robolectric PlaybackService.onCreate() + onDestroy() lifecycle using isolated runtime:
            //    (a) STATE_IDLE destroy must NOT clobber saved position with 0ms
            //    (b) STATE_READY real ExoPlayer seeked to a valid WAV position MUST flush that position on onDestroy()
            val wavFile = File(acctPaths.cacheDir, "t-svc-wav.wav")
            wavFile.parentFile?.mkdirs()
            run {
                // 3-second 8kHz 16-bit mono PCM WAV (48,000 bytes PCM) so real ExoPlayer reaches STATE_READY & seeks cleanly
                val pcmBytes = 48_000
                val wavBuf = java.nio.ByteBuffer.allocate(44 + pcmBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                wavBuf.put("RIFF".toByteArray(Charsets.US_ASCII))
                wavBuf.putInt(36 + pcmBytes)
                wavBuf.put("WAVE".toByteArray(Charsets.US_ASCII))
                wavBuf.put("fmt ".toByteArray(Charsets.US_ASCII))
                wavBuf.putInt(16)
                wavBuf.putShort(1) // PCM
                wavBuf.putShort(1) // mono
                wavBuf.putInt(8000) // sample rate
                wavBuf.putInt(16000) // byte rate
                wavBuf.putShort(2) // block align
                wavBuf.putShort(16) // bits per sample
                wavBuf.put("data".toByteArray(Charsets.US_ASCII))
                wavBuf.putInt(pcmBytes)
                wavFile.writeBytes(wavBuf.array())
            }
            val svcTrack = TrackSummary("t-svc-wav", "ServiceDestroy.wav", "Music", wavFile.length())
            cm.recordCompletedFile(svcTrack.id, wavFile, wavFile.length(), 64L * 1024L * 1024L)
            accountStore.saveLibrary(secretAccount, listOf(track, svcTrack))

            prefs.edit()
                .putString(CloudTuneAppRuntime.KEY_RESUME_ACCOUNT_HASH, expectedHash)
                .putString(CloudTuneAppRuntime.KEY_RESUME_TRACK_ID, svcTrack.id)
                .putLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, 84_000L)
                .apply()

            val svcRuntime = CloudTuneAppRuntime(
                appContext = null,
                accountStore = accountStore,
                credentialStore = null,
                limiter = GlobalTransferLimiter(4),
                enableLiveLoops = false,
                dispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.IO
            )
            svcRuntime.uiPrefs = prefs
            CloudTuneAppRuntime.setSharedInstanceForTest(svcRuntime)
            try {
                // (a) Destroy while ExoPlayer is STATE_IDLE must NOT clobber 84_000L with 0L
                svcRuntime.activateAccount(secretAccount, "Service User")
                svcRuntime.activeTrack = svcTrack
                svcRuntime.currentTrackId = svcTrack.id
                val idleSvc = Robolectric.buildService(com.gosu.cloudtune.media.PlaybackService::class.java).create()
                idleSvc.destroy()
                assertEquals(
                    "PlaybackService.onDestroy() while ExoPlayer is STATE_IDLE must not clobber saved position with 0ms",
                    84_000L,
                    prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L)
                )

                // (b) Destroy while real ExoPlayer is STATE_READY at 1_500ms MUST flush 1_500ms on onDestroy()
                val readySvc = Robolectric.buildService(com.gosu.cloudtune.media.PlaybackService::class.java).create()
                val svcPlayer = readySvc.get().activePlayerForTest
                assertNotNull("PlaybackService must initialize ExoPlayer on create", svcPlayer)
                val extras = android.os.Bundle().apply {
                    putInt(CloudTuneAppRuntime.EXTRA_PLAYBACK_GENERATION, svcRuntime.currentPlaybackGenerationForTest)
                }
                val wavItem = androidx.media3.common.MediaItem.Builder()
                    .setMediaId(svcTrack.id)
                    .setUri(android.net.Uri.fromFile(wavFile))
                    .setMediaMetadata(
                        androidx.media3.common.MediaMetadata.Builder()
                            .setTitle("ServiceDestroy")
                            .setExtras(extras)
                            .build()
                    )
                    .build()
                svcPlayer!!.setMediaItem(wavItem, 1_500L)
                svcPlayer.prepare()
                val mainShadow = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                val playbackShadow = org.robolectric.Shadows.shadowOf(svcPlayer.playbackLooper)
                val readyDeadline = System.nanoTime() + 5_000_000_000L
                while (svcPlayer.playbackState != androidx.media3.common.Player.STATE_READY && System.nanoTime() < readyDeadline) {
                    mainShadow.idleFor(Duration.ofMillis(50))
                    playbackShadow.idle()
                    Thread.sleep(10L)
                }
                val trackSummary = svcPlayer.currentTracks.groups.joinToString { g ->
                    "type=${g.type},supported=${g.isSupported},selected=${g.isSelected},fmt=${g.getTrackFormat(0).sampleMimeType}/${g.getTrackFormat(0).sampleRate}/${g.getTrackFormat(0).channelCount}"
                }
                assertEquals(
                    "ExoPlayer failed to reach STATE_READY (state=${svcPlayer.playbackState}, err=${svcPlayer.playerError}, dur=${svcPlayer.duration}, buf=${svcPlayer.bufferedPosition}, totalBuf=${svcPlayer.totalBufferedDuration}, pos=${svcPlayer.currentPosition}, loading=${svcPlayer.isLoading}, suppress=${svcPlayer.playbackSuppressionReason}, tracks=[$trackSummary])",
                    androidx.media3.common.Player.STATE_READY,
                    svcPlayer.playbackState
                )
                // Verify onTaskRemoved flushes position immediately even before destroy (84_000L -> 1_500L)
                readySvc.get().onTaskRemoved(null)
                assertEquals(1_500L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))
                // Seek to 2_100ms, let ExoPlayer settle back to STATE_READY, roll persisted checkpoint back to 1_234L,
                // then destroy() — PlaybackService.onDestroy() MUST flush 2_100ms (1_234L -> 2_100L)
                svcPlayer.seekTo(2_100L)
                val seekDeadline = System.nanoTime() + 5_000_000_000L
                while (
                    (svcPlayer.playbackState != androidx.media3.common.Player.STATE_READY || svcPlayer.currentPosition < 2_000L) &&
                    System.nanoTime() < seekDeadline
                ) {
                    mainShadow.idleFor(Duration.ofMillis(50))
                    playbackShadow.idle()
                    Thread.sleep(10L)
                }
                assertEquals(androidx.media3.common.Player.STATE_READY, svcPlayer.playbackState)
                svcRuntime.persistActiveResumptionPosition(positionMs = 1_234L, force = true)
                assertEquals(1_234L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))
                readySvc.destroy()
                assertEquals(
                    "PlaybackService.onDestroy() must flush active STATE_READY ExoPlayer position to SharedPreferences",
                    2_100L,
                    prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L)
                )
            } finally {
                CloudTuneAppRuntime.setSharedInstanceForTest(null)
                svcRuntime.logout()
                svcRuntime.streamServer?.close()
                svcRuntime.networkMonitor.stop()
            }

            // 4) DOWNLOAD_FIRST -> FallbackToStreamProxyOnce where follow-up resolveDownloadUrl FAILS before
            //    registerInProcessSource MUST still release the preserved shared MediaCacheSession!
            val fallbackTrack = TrackSummary("t-fb-leak", "FallbackFail.flac", "Music", 512_000L)
            val dlUrlCalls = java.util.concurrent.atomic.AtomicInteger(0)
            java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1")).use { failServer ->
                val failPort = failServer.localPort
                val stopFailServer = java.util.concurrent.atomic.AtomicBoolean(false)
                val acceptThread = Thread {
                    while (!stopFailServer.get() && !failServer.isClosed) {
                        val sock = runCatching { failServer.accept() }.getOrNull() ?: break
                        try {
                            val reader = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            // Return HTTP 503 so ensureFullyCached fails with a download-phase transient error -> FallbackToStreamProxyOnce
                            val hdr = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().write(hdr.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { sock.close() }
                        }
                    }
                }.apply { isDaemon = true; start() }

                val fbTransport = ScriptedHttpTransport { url, _, _, _, _ ->
                    when {
                        url.contains("getSessionForPC.action") ->
                            CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"$secretAccount","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                        url.contains("getFileDownloadUrl.action") -> {
                            val call = dlUrlCalls.incrementAndGet()
                            if (call == 1) {
                                CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"http://127.0.0.1:$failPort/fb.flac"}""".toByteArray())
                            } else {
                                // Second call (inside FallbackToStreamProxyOnce forceStreamProxy=true retry) fails before registerInProcessSource
                                CloudHttpResponse(500, emptyMap(), """{"res_code":-1,"res_message":"upstream boom"}""".toByteArray())
                            }
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                    }
                }
                val fbClient = Cloud189Client(fbTransport)
                fbClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=fb")
                val fbRuntime = CloudTuneAppRuntime(
                    appContext = null,
                    cloudClient = fbClient,
                    accountStore = accountStore,
                    credentialStore = null,
                    limiter = GlobalTransferLimiter(4),
                    enableLiveLoops = true,
                    dispatcher = Dispatchers.Default,
                    ioDispatcher = Dispatchers.IO
                )
                try {
                    fbRuntime.activateAccount(secretAccount, "Fallback User")
                    fbRuntime.playTrack(fallbackTrack, modeOverride = PlaybackMode.DOWNLOAD_FIRST)
                    val fbDeadline = System.nanoTime() + 10_000_000_000L
                    while ((dlUrlCalls.get() < 2 || fbRuntime.loadingTrackId != null) && System.nanoTime() < fbDeadline) {
                        kotlinx.coroutines.delay(20L)
                    }
                    assertTrue("FallbackToStreamProxyOnce retry must have invoked resolveDownloadUrl a second time", dlUrlCalls.get() >= 2)
                    val srv = fbRuntime.streamServer
                    assertNotNull(srv)
                    val releaseDeadline = System.nanoTime() + 5_000_000_000L
                    while (srv!!.hasActiveOrWarmSession(expectedHash, fallbackTrack.id) && System.nanoTime() < releaseDeadline) {
                        kotlinx.coroutines.delay(20L)
                    }
                    srv.awaitPendingSessionFinalizerForTest(expectedHash, fallbackTrack.id)
                    assertFalse(
                        "Preserved shared MediaCacheSession must be released when FallbackToStreamProxyOnce retry fails before registerInProcessSource",
                        srv.hasActiveOrWarmSession(expectedHash, fallbackTrack.id)
                    )
                } finally {
                    stopFailServer.set(true)
                    runCatching { failServer.close() }
                    acceptThread.join(1_000L)
                    fbRuntime.logout()
                    fbRuntime.streamServer?.close()
                    fbRuntime.networkMonitor.stop()
                }
            }
        } finally {
            prefs.edit().clear().apply()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyMismatchedColdResumeStopUiClockNonClobberAndPreStartFallbackCancelRelease() = kotlinx.coroutines.runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-review-hardening-test").toFile()
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val prefsName = "test_review_hardening_prefs_${System.nanoTime()}"
        val prefs = ctx.getSharedPreferences(prefsName, android.content.Context.MODE_PRIVATE)
        try {
            val accountA = "account-a@example.invalid"
            val accountB = "account-b@example.invalid"
            val hashA = Cloud189Protocol.accountBucketHash(accountA)
            val accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot)
            val trackA = TrackSummary("t-a", "TrackA.flac", "Music", 4096L, title = "Song A", artist = "Artist A", album = "Album A")
            val trackB = TrackSummary("t-b", "TrackB.flac", "Music", 8192L, title = "Song B", artist = "Artist B", album = "Album B")
            accountStore.saveLibrary(accountA, listOf(trackA))
            accountStore.saveLibrary(accountB, listOf(trackB))

            val pathsA = accountStore.paths(accountA)
            val cmA = CacheManager(pathsA.cacheDir)
            val cachedA = cmA.cacheFile(trackA.id, trackA.name)
            cachedA.parentFile?.mkdirs()
            cachedA.writeBytes(ByteArray(4096) { 0x42 })
            cmA.recordCompletedFile(trackA.id, cachedA, 4096L, 64L * 1024L * 1024L)

            prefs.edit()
                .putString(CloudTuneAppRuntime.KEY_RESUME_ACCOUNT_HASH, hashA)
                .putString(CloudTuneAppRuntime.KEY_RESUME_TRACK_ID, trackA.id)
                .putLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, 54_000L)
                .apply()

            // 1) Mismatched cold resume (Account A resumed, then Account B activates) MUST stop & clear active player,
            //    reset playback UI state, and remove Account A's persisted resumption keys.
            val mismatchRt = CloudTuneAppRuntime(
                appContext = null,
                accountStore = accountStore,
                credentialStore = null,
                limiter = GlobalTransferLimiter(4),
                enableLiveLoops = true,
                dispatcher = Dispatchers.Default,
                ioDispatcher = Dispatchers.IO
            )
            mismatchRt.uiPrefs = prefs
            try {
                val snapA = resumeFromDisk(mismatchRt)
                assertNotNull(snapA)
                val stopCalls = java.util.concurrent.atomic.AtomicInteger(0)
                val clearCalls = java.util.concurrent.atomic.AtomicInteger(0)
                val playingA = java.util.concurrent.atomic.AtomicBoolean(true)
                val rawPlayerA = java.lang.reflect.Proxy.newProxyInstance(
                    androidx.media3.common.Player::class.java.classLoader,
                    arrayOf(androidx.media3.common.Player::class.java)
                ) { _, method, _ ->
                    when (method.name) {
                        "stop" -> {
                            stopCalls.incrementAndGet()
                            playingA.set(false)
                            null
                        }
                        "clearMediaItems" -> {
                            clearCalls.incrementAndGet()
                            null
                        }
                        "isPlaying", "getPlayWhenReady" -> playingA.get()
                        "getPlaybackState" -> if (playingA.get()) androidx.media3.common.Player.STATE_READY else androidx.media3.common.Player.STATE_IDLE
                        "getCurrentPosition" -> 54_000L
                        "getCurrentMediaItem" -> snapA!!.mediaItems[0]
                        "getMediaItemCount" -> if (clearCalls.get() == 0) 1 else 0
                        "getApplicationLooper" -> null
                        "hashCode" -> 101
                        "equals" -> false
                        "toString" -> "FakeAccountAPlayer"
                        else -> when (method.returnType) {
                            Boolean::class.javaPrimitiveType -> false
                            Int::class.javaPrimitiveType -> 0
                            Long::class.javaPrimitiveType -> 0L
                            Float::class.javaPrimitiveType -> 0f
                            Double::class.javaPrimitiveType -> 0.0
                            else -> null
                        }
                    }
                } as androidx.media3.common.Player
                mismatchRt.bindRawServicePlayer(rawPlayerA)
                mismatchRt.isPlaying = true

                mismatchRt.activateAccount(accountB, "User B")
                assertTrue("Mismatched cold resume must stop bound service player", stopCalls.get() >= 1)
                assertTrue("Mismatched cold resume must clear bound service player media items", clearCalls.get() >= 1)
                assertNull(mismatchRt.activeTrack)
                assertNull(mismatchRt.currentTrackId)
                assertNull(mismatchRt.nowPlayingTitle)
                assertFalse(mismatchRt.isPlaying)
                assertEquals(PlaybackRecoveryState.IDLE, mismatchRt.recoveryState)
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_RESUME_ACCOUNT_HASH))
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_RESUME_TRACK_ID))
                assertFalse(prefs.contains(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS))
            } finally {
                mismatchRt.logout()
                mismatchRt.streamServer?.close()
                mismatchRt.networkMonitor.stop()
            }

            // 2) Dual-state handoff: while UI progress clock runs for playing Track A (185_000ms),
            //    starting playTrack(trackB) switches currentTrackId to trackB while controller still holds trackA.
            //    updateUiProgressClock MUST NOT overwrite trackB's resumption point with trackA's 185_000ms!
            val blockTrackBUrl = java.util.concurrent.CountDownLatch(1)
            val handoffTransport = ScriptedHttpTransport { url, _, _, _, _ ->
                when {
                    url.contains("getSessionForPC.action") ->
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"$accountA","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                    url.contains("getFileDownloadUrl.action") -> {
                        blockTrackBUrl.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        CloudHttpResponse(500, emptyMap(), """{"res_code":-1,"res_message":"cancelled"}""".toByteArray())
                    }
                    else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                }
            }
            val handoffClient = Cloud189Client(handoffTransport)
            handoffClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=ho")
            val handoffRt = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = handoffClient,
                accountStore = accountStore,
                credentialStore = null,
                limiter = GlobalTransferLimiter(4),
                enableLiveLoops = true,
                dispatcher = Dispatchers.Default,
                ioDispatcher = Dispatchers.IO
            )
            handoffRt.uiPrefs = prefs
            handoffRt.resumePersistIntervalMs = 20L
            try {
                handoffRt.activateAccount(accountA, "User A")
                handoffRt.activeTrack = trackA
                handoffRt.currentTrackId = trackA.id
                val genA = handoffRt.currentPlaybackGenerationForTest
                val itemA = androidx.media3.common.MediaItem.Builder()
                    .setMediaId(trackA.id)
                    .setUri("file:///tmp/trackA.flac")
                    .setMediaMetadata(
                        androidx.media3.common.MediaMetadata.Builder()
                            .setExtras(android.os.Bundle().apply {
                                putInt(CloudTuneAppRuntime.EXTRA_PLAYBACK_GENERATION, genA)
                            })
                            .build()
                    )
                    .build()
                val ctrlA = java.lang.reflect.Proxy.newProxyInstance(
                    androidx.media3.common.Player::class.java.classLoader,
                    arrayOf(androidx.media3.common.Player::class.java)
                ) { _, method, _ ->
                    when (method.name) {
                        "isPlaying", "getPlayWhenReady" -> true
                        "getPlaybackState" -> androidx.media3.common.Player.STATE_READY
                        "getCurrentPosition" -> 185_000L
                        "getDuration" -> 240_000L
                        "getCurrentMediaItem" -> itemA
                        "getMediaItemCount" -> 1
                        "getApplicationLooper" -> null
                        "hashCode" -> 202
                        "equals" -> false
                        "toString" -> "FakeControllerHandoff"
                        else -> when (method.returnType) {
                            Boolean::class.javaPrimitiveType -> false
                            Int::class.javaPrimitiveType -> 0
                            Long::class.javaPrimitiveType -> 0L
                            Float::class.javaPrimitiveType -> 0f
                            Double::class.javaPrimitiveType -> 0.0
                            else -> null
                        }
                    }
                } as androidx.media3.common.Player
                handoffRt.attachAudioPlayer(ctrlA)
                handoffRt.isPlaying = true
                handoffRt.persistActiveResumptionPosition(positionMs = 185_000L, force = true)
                handoffRt.onUiAttached()
                handoffRt.setUiForegroundVisible(true)

                // Trigger dual-state switch to Track B while controller still plays Track A (genA) at 185_000ms
                handoffRt.playTrack(trackB)
                kotlinx.coroutines.delay(450L)
                assertEquals(
                    "UI progress clock during dual-state handoff must not overwrite saved track id with pending trackB",
                    trackA.id,
                    prefs.getString(CloudTuneAppRuntime.KEY_RESUME_TRACK_ID, null)
                )
                assertEquals(185_000L, prefs.getLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, -1L))
            } finally {
                blockTrackBUrl.countDown()
                handoffRt.onUiDetached()
                handoffRt.logout()
                handoffRt.streamServer?.close()
                handoffRt.networkMonitor.stop()
            }

            // 3) FallbackToStreamProxyOnce cancelled BEFORE follow-up coroutine ever starts executing (NEW state)
            //    MUST still release the preserved shared MediaCacheSession via invokeOnCompletion!
            val fallbackTrack = TrackSummary("t-fb-prestart", "PreStartCancel.flac", "Music", 512_000L)
            val dlUrlCalls = java.util.concurrent.atomic.AtomicInteger(0)
            java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1")).use { failServer ->
                val failPort = failServer.localPort
                val stopFailServer = java.util.concurrent.atomic.AtomicBoolean(false)
                val acceptThread = Thread {
                    while (!stopFailServer.get() && !failServer.isClosed) {
                        val sock = runCatching { failServer.accept() }.getOrNull() ?: break
                        try {
                            val reader = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val hdr = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().write(hdr.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { sock.close() }
                        }
                    }
                }.apply { isDaemon = true; start() }

                val preStartTransport = ScriptedHttpTransport { url, _, _, _, _ ->
                    when {
                        url.contains("getSessionForPC.action") ->
                            CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"$accountA","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                        url.contains("getFileDownloadUrl.action") -> {
                            dlUrlCalls.incrementAndGet()
                            CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"http://127.0.0.1:$failPort/prestart.flac"}""".toByteArray())
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                    }
                }
                val preStartClient = Cloud189Client(preStartTransport)
                preStartClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=ps")
                val singleExec = java.util.concurrent.Executors.newSingleThreadExecutor()
                val runtimeRef = java.util.concurrent.atomic.AtomicReference<CloudTuneAppRuntime?>(null)
                val heldFallbackBlocks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
                val gatedDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                        if (runtimeRef.get()?.recoveryState == PlaybackRecoveryState.RECOVERING_POSITION) {
                            heldFallbackBlocks.add(block)
                        } else {
                            singleExec.execute(block)
                        }
                    }
                }
                val preStartRt = CloudTuneAppRuntime(
                    appContext = null,
                    cloudClient = preStartClient,
                    accountStore = accountStore,
                    credentialStore = null,
                    limiter = GlobalTransferLimiter(4),
                    enableLiveLoops = true,
                    dispatcher = gatedDispatcher,
                    ioDispatcher = Dispatchers.IO
                )
                runtimeRef.set(preStartRt)
                try {
                    preStartRt.activateAccount(accountA, "PreStart User")
                    preStartRt.playTrack(fallbackTrack, modeOverride = PlaybackMode.DOWNLOAD_FIRST)

                    // Wait until DOWNLOAD_FIRST fails and queues the FallbackToStreamProxyOnce coroutine without running it
                    val queueDeadline = System.nanoTime() + 10_000_000_000L
                    while (heldFallbackBlocks.isEmpty() && System.nanoTime() < queueDeadline) {
                        kotlinx.coroutines.delay(20L)
                    }
                    assertTrue("FallbackToStreamProxyOnce coroutine should be queued in unstarted state", heldFallbackBlocks.isNotEmpty())
                    // Ensure Job 1 has completely exited playTrackInternal + its finally block on singleExec
                    singleExec.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
                    val srv = preStartRt.streamServer
                    assertNotNull(srv)
                    assertTrue(
                        "Shared MediaCacheSession should still be preserved while FallbackToStreamProxyOnce coroutine awaits dispatch",
                        srv!!.hasActiveOrWarmSession(hashA, fallbackTrack.id)
                    )
                    val callsBeforeCancel = dlUrlCalls.get()
                    assertTrue("Initial DOWNLOAD_FIRST attempt must have resolved download URL", callsBeforeCancel >= 1)

                    // Cancel the follow-up job BEFORE it ever starts its try/finally block, then let the dispatcher
                    // process the already-cancelled DispatchedContinuation (which skips try/finally completely).
                    preStartRt.togglePlayback()
                    while (true) {
                        val queued = heldFallbackBlocks.poll() ?: break
                        singleExec.execute(queued)
                    }
                    singleExec.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)

                    val releaseDeadline = System.nanoTime() + 5_000_000_000L
                    while (srv.hasActiveOrWarmSession(hashA, fallbackTrack.id) && System.nanoTime() < releaseDeadline) {
                        kotlinx.coroutines.delay(20L)
                    }
                    srv.awaitPendingSessionFinalizerForTest(hashA, fallbackTrack.id)
                    assertEquals(
                        "Cancelled pre-start follow-up coroutine must never invoke resolveDownloadUrl",
                        callsBeforeCancel,
                        dlUrlCalls.get()
                    )
                    assertFalse(
                        "Preserved shared MediaCacheSession must be released via invokeOnCompletion when FallbackToStreamProxyOnce is cancelled before starting",
                        srv.hasActiveOrWarmSession(hashA, fallbackTrack.id)
                    )
                } finally {
                    stopFailServer.set(true)
                    runCatching { failServer.close() }
                    acceptThread.join(1_000L)
                    preStartRt.logout()
                    preStartRt.streamServer?.close()
                    preStartRt.networkMonitor.stop()
                    singleExec.shutdownNow()
                }
            }
        } finally {
            prefs.edit().clear().apply()
            tempRoot.deleteRecursively()
        }
    }

    /** A `withContext` block that ends before its caller suspended resumes in place, without the dispatch the test hooks into. */
    private fun awaitIdle(main: java.util.concurrent.ExecutorService) {
        runCatching { main.submit(Runnable {}).get(5L, java.util.concurrent.TimeUnit.SECONDS) }
    }

    private fun ioDispatcherAfter(main: java.util.concurrent.ExecutorService, io: java.util.concurrent.ExecutorService) =
        object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                io.execute {
                    awaitIdle(main)
                    block.run()
                }
            }
        }

    @Test
    fun verifyOpenVideoExternallyRegistersSourceOnIoDispatcherAndGuardsNullErrorMessages(): Unit = kotlinx.coroutines.runBlocking {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val tempRoot = Files.createTempDirectory("cloudtune-ext-video-io-test").toFile()
        val mainExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "cloudtune-test-main-thread").apply { isDaemon = true }
        }
        val ioExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "cloudtune-test-io-thread").apply { isDaemon = true }
        }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        try {
            val mainThread = kotlinx.coroutines.withContext(mainDispatcher) { Thread.currentThread() }
            val ioThread = kotlinx.coroutines.withContext(ioDispatcher) { Thread.currentThread() }
            assertTrue("Main and IO test threads must be distinct", mainThread !== ioThread)

            val loopbackBoundThread = java.util.concurrent.atomic.AtomicReference<Thread?>(null)

            val throwNullMessageError = java.util.concurrent.atomic.AtomicBoolean(false)
            val resolveCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val transport = object : com.gosu.cloudtune.core.CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): com.gosu.cloudtune.core.CloudHttpResponse {
                    return when {
                        url.contains("getSessionForPC.action") -> com.gosu.cloudtune.core.CloudHttpResponse(
                            200,
                            emptyMap(),
                            """{"res_code":0,"loginName":"extio@example.invalid","sessionKey":"sk-ext","sessionSecret":"ss-ext"}""".toByteArray()
                        )
                        url.contains("getFileDownloadUrl.action") -> {
                            resolveCalls.incrementAndGet()
                            if (throwNullMessageError.get()) {
                                throw android.os.NetworkOnMainThreadException()
                            }
                            com.gosu.cloudtune.core.CloudHttpResponse(
                                200,
                                emptyMap(),
                                """{"res_code":0,"fileDownloadUrl":"https://cdn.example.invalid/ext-video.mp4?expires=1893456000"}""".toByteArray()
                            )
                        }
                        else -> com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                    }
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            val client = com.gosu.cloudtune.core.Cloud189Client(transport)
            client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=extio")
            val runtime = CloudTuneAppRuntime(
                appContext = activity.applicationContext,
                cloudClient = client,
                accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot),
                credentialStore = null,
                limiter = com.gosu.cloudtune.core.GlobalTransferLimiter(4),
                enableLiveLoops = true,
                dispatcher = mainDispatcher,
                ioDispatcher = ioDispatcher
            )
            try {
                kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.activateAccount("extio@example.invalid", "Ext IO User")
                }
                val server = requireNotNull(runtime.streamServer)
                server.onLoopbackServerBoundForTest = { t -> loopbackBoundThread.set(t) }
                assertFalse("Loopback ServerSocket must remain unbound before openVideoExternally", server.isLoopbackServerRunning)

                // 1) openVideoExternally must bind ServerSocket / invoke registerSource on ioDispatcher (NEVER on main thread)
                val video1 = com.gosu.cloudtune.core.TrackSummary("vid-io-1", "Movie.mp4", "Videos", 8192L)
                val extJob1 = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoExternally(activity, video1)
                    runtime.lastExternalVideoJob
                }
                kotlinx.coroutines.withTimeout(10_000L) { extJob1?.join() }
                assertTrue("Loopback ServerSocket must have been started inside openVideoExternally", server.isLoopbackServerRunning)
                val actualBindThread = loopbackBoundThread.get()
                assertTrue(
                    "registerSource / ServerSocket bind must execute on ioDispatcher thread (expected=${ioThread.name}, actual=${actualBindThread?.name})",
                    actualBindThread === ioThread
                )
                assertTrue(
                    "registerSource / ServerSocket bind must NEVER execute on main dispatcher thread",
                    actualBindThread !== mainThread
                )
                val action1 = runtime.pendingExternalVideoAction
                assertNotNull("Expected pendingExternalVideoAction after openVideoExternally", action1)
                assertTrue(
                    "Expected loopback URL from registerSource, got ${action1?.streamUrl}",
                    action1?.streamUrl?.startsWith("http://127.0.0.1:") == true
                )

                // 2) Cancellation after withContext(ioDispatcher) { server.registerSource(...) } registers token (before main resumption)
                //    MUST revoke the uncommitted token so no source leaks in LocalStreamServer
                val video2 = com.gosu.cloudtune.core.TrackSummary("vid-io-cancel", "CancelRace.mp4", "Videos", 8192L)
                client.resolveDownloadUrl(video2.id)
                val postRegisterPaused = kotlinx.coroutines.CompletableDeferred<Unit>()
                val postRegisterRelease = kotlinx.coroutines.CompletableDeferred<Unit>()
                val cancelRuntimeRef = java.util.concurrent.atomic.AtomicReference<CloudTuneAppRuntime?>(null)
                val cancelMainExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                    Thread(r, "cloudtune-cancel-main-thread").apply { isDaemon = true }
                }
                val cancelMainDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                        cancelMainExec.execute {
                            val srvNow = cancelRuntimeRef.get()?.streamServer
                            if (srvNow != null && srvNow.registeredSourceCount() > 0 && !postRegisterPaused.isCompleted) {
                                postRegisterPaused.complete(Unit)
                                kotlinx.coroutines.runBlocking {
                                    kotlinx.coroutines.withTimeout(5_000L) { postRegisterRelease.await() }
                                }
                            }
                            block.run()
                        }
                    }
                }
                val cancelRuntime = CloudTuneAppRuntime(
                    appContext = activity.applicationContext,
                    cloudClient = client,
                    accountStore = com.gosu.cloudtune.data.AccountStore(File(tempRoot, "cancel-acct")),
                    credentialStore = null,
                    limiter = com.gosu.cloudtune.core.GlobalTransferLimiter(4),
                    enableLiveLoops = true,
                    dispatcher = cancelMainDispatcher,
                    ioDispatcher = ioDispatcherAfter(cancelMainExec, ioExec)
                )
                cancelRuntimeRef.set(cancelRuntime)
                try {
                    kotlinx.coroutines.withContext(cancelMainDispatcher) {
                        cancelRuntime.activateAccount("extio@example.invalid", "Ext IO User")
                        cancelRuntime.openVideoExternally(activity, video2)
                    }
                    kotlinx.coroutines.withTimeout(5_000L) { postRegisterPaused.await() }
                    val cancelServer = requireNotNull(cancelRuntime.streamServer)
                    assertEquals(
                        "Token must already be registered on LocalStreamServer before cancellation fires",
                        1,
                        cancelServer.registeredSourceCount()
                    )
                    val cancelExtJob = cancelRuntime.lastExternalVideoJob
                    cancelExtJob?.cancel()
                    postRegisterRelease.complete(Unit)
                    kotlinx.coroutines.withTimeout(5_000L) { cancelExtJob?.join() }
                    assertEquals(
                        "Cancelled openVideoExternally must revoke uncommitted token registered during withContext(ioDispatcher)",
                        0,
                        cancelServer.registeredSourceCount()
                    )
                    assertNull(cancelRuntime.pendingExternalVideoAction)
                } finally {
                    cancelRuntime.streamServer?.close()
                    cancelRuntime.networkMonitor.stop()
                    cancelRuntime.scope.cancel()
                    cancelMainExec.shutdownNow()
                }

                // 3) Null e.message (NetworkOnMainThreadException) in openVideoExternally & openVideoInApp falls back to NETWORK_ON_MAIN (never "null")
                throwNullMessageError.set(true)
                val videoFailExt = com.gosu.cloudtune.core.TrackSummary("vid-fail-ext", "FailExt.mp4", "Videos", 4096L)
                val failExtJob = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoExternally(activity, videoFailExt)
                    runtime.lastExternalVideoJob
                }
                kotlinx.coroutines.withTimeout(10_000L) { failExtJob?.join() }
                assertEquals(StatusKind.ERROR, runtime.statusKind)
                val extStatus = requireNotNull(runtime.statusMessage)
                assertFalse("openVideoExternally error status must never interpolate 'null': $extStatus", extStatus.contains("null"))
                assertTrue("openVideoExternally error status must fall back to NETWORK_ON_MAIN: $extStatus", extStatus.contains("NETWORK_ON_MAIN"))

                val videoFailInApp = com.gosu.cloudtune.core.TrackSummary("vid-fail-inapp", "FailInApp.mp4", "Videos", 4096L)
                val failInAppJob = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoInApp(videoFailInApp)
                    runtime.lastInAppVideoJob
                }
                kotlinx.coroutines.withTimeout(10_000L) { failInAppJob?.join() }
                assertEquals(StatusKind.ERROR, runtime.statusKind)
                val inAppStatus = requireNotNull(runtime.statusMessage)
                assertFalse("openVideoInApp error status must never be blank or 'null': $inAppStatus", inAppStatus.isBlank() || inAppStatus.contains("null"))
                assertEquals("NETWORK_ON_MAIN", inAppStatus)

                // 4) Playback prep encountering NetworkOnMainThreadException fails fast without retrying and logs NETWORK_ON_MAIN / NetworkOnMainThreadException
                com.gosu.cloudtune.core.CloudTuneDiagLog.clear()
                resolveCalls.set(0)
                val audioFailTrack = com.gosu.cloudtune.core.TrackSummary("aud-nomt", "FailMain.m4a", "Music", 4096L)
                val audioJob = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.playTrack(audioFailTrack, modeOverride = com.gosu.cloudtune.core.PlaybackMode.STREAM_CACHE)
                    runtime.lastPlaybackJob
                }
                kotlinx.coroutines.withTimeout(10_000L) { audioJob?.join() }
                assertEquals("NetworkOnMainThreadException must fail fast on attempt 1 without retries", 1, resolveCalls.get())
                assertEquals(com.gosu.cloudtune.core.PlaybackRecoveryState.FAILED_PERMANENT, runtime.recoveryState)
                val diagEntries = com.gosu.cloudtune.core.CloudTuneDiagLog.snapshot()
                assertTrue(
                    "Prep error must log reasonCode=NETWORK_ON_MAIN exc=NetworkOnMainThreadException",
                    diagEntries.any { it.stage == "prep" && it.reasonCode == "NETWORK_ON_MAIN" && it.exc == "NetworkOnMainThreadException" }
                )
                assertTrue(
                    "Terminal NetworkOnMainThreadException must record op=retry_stop reasonCode=NETWORK_ON_MAIN",
                    diagEntries.any { it.stage == "playback" && it.op == "retry_stop" && it.reasonCode == "NETWORK_ON_MAIN" }
                )

                // 5) ExoPlaybackException wrapping NetworkOnMainThreadException with ERROR_CODE_FAILED_RUNTIME_CHECK
                //    must classify as NETWORK_ON_MAIN (not generic RUNTIME_CHECK)
                val exoNomt = androidx.media3.exoplayer.ExoPlaybackException.createForUnexpected(
                    android.os.NetworkOnMainThreadException(),
                    androidx.media3.common.PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK
                )
                val exoDiag = runtime.extractSanitizedPlaybackDiagnostic(exoNomt)
                assertTrue(
                    "extractSanitizedPlaybackDiagnostic must preserve NETWORK_ON_MAIN over generic RUNTIME_CHECK, got: $exoDiag",
                    exoDiag.contains("NETWORK_ON_MAIN")
                )

                // 6) Two rapid overlapping openVideoExternally calls for the SAME video:
                //    Call #1's cancellation must revoke ONLY Call #1's token and MUST NOT clear Call #2's busyLabel or token
                throwNullMessageError.set(false)
                val overlapVideo = com.gosu.cloudtune.core.TrackSummary("vid-overlap", "Overlap.mp4", "Videos", 8192L)
                client.resolveDownloadUrl(overlapVideo.id)
                val overlapExecMain = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                    Thread(r, "cloudtune-overlap-main").apply { isDaemon = true }
                }
                val overlapExecIo = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
                    Thread(r, "cloudtune-overlap-io").apply { isDaemon = true }
                }
                val call1ResumeQueued = kotlinx.coroutines.CompletableDeferred<Runnable>()
                val call1JobRef = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>(null)
                val holdCall2 = java.util.concurrent.atomic.AtomicBoolean(false)
                val call2IoStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
                val call2IoRelease = kotlinx.coroutines.CompletableDeferred<Unit>()
                val overlapRuntimeRef = java.util.concurrent.atomic.AtomicReference<CloudTuneAppRuntime?>(null)
                val overlapMainDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                        val srv = overlapRuntimeRef.get()?.streamServer
                        val targetCall1Job = call1JobRef.get()
                        if (targetCall1Job != null &&
                            context[kotlinx.coroutines.Job] === targetCall1Job &&
                            srv != null &&
                            srv.registeredSourceCount() > 0 &&
                            !call1ResumeQueued.isCompleted
                        ) {
                            // Capture Call #1's post-registerSource resumption runnable BEFORE it runs on main thread
                            call1ResumeQueued.complete(block)
                            return
                        }
                        overlapExecMain.execute(block)
                    }
                }
                val overlapIoDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                        overlapExecIo.execute {
                            awaitIdle(overlapExecMain)
                            if (holdCall2.compareAndSet(true, false)) {
                                call2IoStarted.complete(Unit)
                                kotlinx.coroutines.runBlocking {
                                    kotlinx.coroutines.withTimeout(5_000L) { call2IoRelease.await() }
                                }
                            }
                            block.run()
                        }
                    }
                }
                val overlapRuntime = CloudTuneAppRuntime(
                    appContext = activity.applicationContext,
                    cloudClient = client,
                    accountStore = com.gosu.cloudtune.data.AccountStore(File(tempRoot, "overlap-acct")),
                    credentialStore = null,
                    limiter = com.gosu.cloudtune.core.GlobalTransferLimiter(4),
                    enableLiveLoops = true,
                    dispatcher = overlapMainDispatcher,
                    ioDispatcher = overlapIoDispatcher
                )
                overlapRuntimeRef.set(overlapRuntime)
                try {
                    val call1Job = kotlinx.coroutines.withContext(overlapMainDispatcher) {
                        overlapRuntime.activateAccount("extio@example.invalid", "Ext IO User")
                        overlapRuntime.openVideoExternally(activity, overlapVideo)
                        overlapRuntime.lastExternalVideoJob.also { call1JobRef.set(it) }
                    }
                    val heldCall1Resume = kotlinx.coroutines.withTimeout(5_000L) { call1ResumeQueued.await() }
                    val overlapServer = requireNotNull(overlapRuntime.streamServer)
                    assertEquals("Call #1 must have registered its token", 1, overlapServer.registeredSourceCount())

                    // Launch Call #2 for the SAME video while Call #1's post-register resumption hasn't run yet
                    holdCall2.set(true)
                    val call2Job = kotlinx.coroutines.withContext(overlapMainDispatcher) {
                        overlapRuntime.openVideoExternally(activity, overlapVideo)
                        overlapRuntime.lastExternalVideoJob
                    }
                    kotlinx.coroutines.withTimeout(5_000L) { call2IoStarted.await() }

                    // Now execute Call #1's held resumption so Call #1 unwinds CancellationException & finally while Call #2 is active
                    overlapExecMain.execute(heldCall1Resume)
                    kotlinx.coroutines.withTimeout(5_000L) { call1Job?.join() }

                    val busyWhileCall2Active = kotlinx.coroutines.withContext(overlapMainDispatcher) { overlapRuntime.busyLabel }
                    assertEquals(
                        "Cancelled Call #1 finally MUST NOT clobber Call #2's active busyLabel",
                        "准备外部播放《${overlapVideo.name}》...",
                        busyWhileCall2Active
                    )
                    assertEquals(
                        "Cancelled Call #1 must revoke its uncommitted token before Call #2 registers",
                        0,
                        overlapServer.registeredSourceCount()
                    )

                    // Now let Call #2 complete cleanly
                    call2IoRelease.complete(Unit)
                    kotlinx.coroutines.withTimeout(5_000L) { call2Job?.join() }
                    assertEquals("Call #2 must leave exactly its own 1 live token registered", 1, overlapServer.registeredSourceCount())
                    val call2Action = kotlinx.coroutines.withContext(overlapMainDispatcher) { overlapRuntime.pendingExternalVideoAction }
                    assertNotNull("Call #2 must publish pendingExternalVideoAction", call2Action)
                    assertEquals(overlapVideo.id, call2Action?.video?.id)
                    assertNull(
                        "busyLabel must clear once Call #2 itself completes",
                        kotlinx.coroutines.withContext(overlapMainDispatcher) { overlapRuntime.busyLabel }
                    )
                } finally {
                    overlapRuntime.streamServer?.close()
                    overlapRuntime.networkMonitor.stop()
                    overlapRuntime.scope.cancel()
                    overlapExecMain.shutdownNow()
                    overlapExecIo.shutdownNow()
                }
            } finally {
                runtime.streamServer?.close()
                runtime.networkMonitor.stop()
                runtime.scope.cancel()
            }
        } finally {
            mainDispatcher.close()
            ioDispatcher.close()
            mainExec.shutdownNow()
            ioExec.shutdownNow()
            controller.pause().stop().destroy()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyCloseVideoPlayerDuringInAppPrepClearsBusyLabel(): Unit = kotlinx.coroutines.runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-close-video-busy-test").toFile()
        val mainExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "cloudtune-video-busy-main").apply { isDaemon = true }
        }
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        try {
            val resolveEntered = java.util.concurrent.atomic.AtomicReference(kotlinx.coroutines.CompletableDeferred<Unit>())
            val resolveRelease = java.util.concurrent.atomic.AtomicReference(kotlinx.coroutines.CompletableDeferred<Unit>())
            val transport = object : com.gosu.cloudtune.core.CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): com.gosu.cloudtune.core.CloudHttpResponse {
                    return when {
                        url.contains("getSessionForPC.action") -> com.gosu.cloudtune.core.CloudHttpResponse(
                            200,
                            emptyMap(),
                            """{"res_code":0,"loginName":"vidbusy@example.invalid","sessionKey":"sk-vb","sessionSecret":"ss-vb"}""".toByteArray()
                        )
                        url.contains("getFileDownloadUrl.action") -> {
                            resolveEntered.get().complete(Unit)
                            resolveRelease.get().await()
                            com.gosu.cloudtune.core.CloudHttpResponse(
                                200,
                                emptyMap(),
                                """{"res_code":0,"fileDownloadUrl":"https://cdn.example.invalid/inapp-busy.mp4?expires=1893456000"}""".toByteArray()
                            )
                        }
                        else -> com.gosu.cloudtune.core.CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                    }
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            val client = com.gosu.cloudtune.core.Cloud189Client(transport)
            client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=vidbusy")
            val runtime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = client,
                accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot),
                credentialStore = null,
                limiter = com.gosu.cloudtune.core.GlobalTransferLimiter(4),
                enableLiveLoops = false,
                dispatcher = mainDispatcher,
                ioDispatcher = Dispatchers.IO
            )
            try {
                kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.activateAccount("vidbusy@example.invalid", "Vid Busy User")
                }

                // 1) Direct closeVideoPlayer() while openVideoInApp is preparing must immediately clear busyLabel
                val video1 = com.gosu.cloudtune.core.TrackSummary("vid-busy-1", "PrepClose.mp4", "Videos", 8192L)
                val prepJob1 = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoInApp(video1)
                    runtime.lastInAppVideoJob
                }
                kotlinx.coroutines.withTimeout(5_000L) { resolveEntered.get().await() }
                assertEquals(
                    "openVideoInApp must publish its preparing busyLabel while resolving URL",
                    "准备视频播放 ${video1.name}...",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
                kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.closeVideoPlayer()
                }
                assertNull(
                    "closeVideoPlayer() during in-app video prep must immediately clear busyLabel",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
                kotlinx.coroutines.withTimeout(5_000L) { prepJob1?.join() }
                assertNull(
                    "busyLabel must stay null after cancelled in-app video prep finishes finally",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )

                // 2) closeVideoPlayer() must NOT clobber an unrelated busyLabel owned by another operation
                resolveEntered.set(kotlinx.coroutines.CompletableDeferred())
                resolveRelease.set(kotlinx.coroutines.CompletableDeferred())
                val video2 = com.gosu.cloudtune.core.TrackSummary("vid-busy-2", "OtherBusy.mp4", "Videos", 8192L)
                val prepJob2 = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoInApp(video2)
                    runtime.lastInAppVideoJob
                }
                kotlinx.coroutines.withTimeout(5_000L) { resolveEntered.get().await() }
                kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.busyLabel = "其他操作进行中..."
                    runtime.closeVideoPlayer()
                }
                assertEquals(
                    "closeVideoPlayer() must not clear an unrelated busyLabel",
                    "其他操作进行中...",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
                kotlinx.coroutines.withTimeout(5_000L) { prepJob2?.join() }
                kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel = null }

                // 3) Switching back to audio via togglePlayback() while openVideoInApp is preparing
                //    cancels in-app video prep and clears busyLabel
                resolveEntered.set(kotlinx.coroutines.CompletableDeferred())
                resolveRelease.set(kotlinx.coroutines.CompletableDeferred())
                val audioTrack = com.gosu.cloudtune.core.TrackSummary("aud-back-1", "Resume.m4a", "Music", 4096L)
                val video3 = com.gosu.cloudtune.core.TrackSummary("vid-busy-3", "SwitchBack.mp4", "Videos", 8192L)
                val prepJob3 = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.activeTrack = audioTrack
                    runtime.currentTrackId = audioTrack.id
                    runtime.isPlaying = false
                    runtime.openVideoInApp(video3)
                    runtime.lastInAppVideoJob
                }
                kotlinx.coroutines.withTimeout(5_000L) { resolveEntered.get().await() }
                assertEquals(
                    "准备视频播放 ${video3.name}...",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
                kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.togglePlayback()
                }
                assertNull(
                    "Resuming audio during in-app video prep must clear video busyLabel via closeVideoPlayer()",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
                kotlinx.coroutines.withTimeout(5_000L) { prepJob3?.join() }
                assertTrue(
                    "In-app video prep job must be cancelled when audio playback resumes",
                    prepJob3?.isCancelled == true
                )
                assertTrue(kotlinx.coroutines.withContext(mainDispatcher) { runtime.isPlaying })

                // 4) Switching back to audio via playTrack() while openVideoInApp is preparing
                //    calls closeVideoPlayer() and clears video busyLabel immediately
                resolveEntered.set(kotlinx.coroutines.CompletableDeferred())
                resolveRelease.set(kotlinx.coroutines.CompletableDeferred())
                val video4 = com.gosu.cloudtune.core.TrackSummary("vid-busy-4", "PlayTrackBack.mp4", "Videos", 8192L)
                val prepJob4 = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoInApp(video4)
                    runtime.lastInAppVideoJob
                }
                kotlinx.coroutines.withTimeout(5_000L) { resolveEntered.get().await() }
                assertEquals(
                    "准备视频播放 ${video4.name}...",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
                val audioJob4 = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.playTrack(audioTrack, modeOverride = com.gosu.cloudtune.core.PlaybackMode.STREAM_CACHE)
                    runtime.lastPlaybackJob
                }
                assertNull(
                    "playTrack() switching back to audio during in-app video prep must clear video busyLabel",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
                audioJob4?.cancel()
                kotlinx.coroutines.withTimeout(5_000L) { prepJob4?.join() }
                assertNull(kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel })

                // 5) openVideoInApp -> immediate closeVideoPlayer() BEFORE coroutine starts on queued mainDispatcher,
                //    plus rapid openVideoInApp(v5a) -> openVideoInApp(v5b) -> closeVideoPlayer() leaves busyLabel clean
                resolveEntered.set(kotlinx.coroutines.CompletableDeferred())
                resolveRelease.set(kotlinx.coroutines.CompletableDeferred())
                val video5a = com.gosu.cloudtune.core.TrackSummary("vid-busy-5a", "QueuedA.mp4", "Videos", 8192L)
                val video5b = com.gosu.cloudtune.core.TrackSummary("vid-busy-5b", "QueuedB.mp4", "Videos", 8192L)
                val (job5a, job5b) = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoInApp(video5a)
                    val j1 = runtime.lastInAppVideoJob
                    runtime.openVideoInApp(video5b)
                    val j2 = runtime.lastInAppVideoJob
                    runtime.closeVideoPlayer()
                    j1 to j2
                }
                kotlinx.coroutines.withTimeout(5_000L) {
                    job5a?.join()
                    job5b?.join()
                }
                assertNull(
                    "Queued openVideoInApp superseded & closed before first coroutine statement must leave busyLabel null",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )

                // 6) openVideoExternally preparing -> superseded by openVideoInApp -> immediate closeVideoPlayer()
                //    before in-app coroutine starts MUST NOT leave external video's busyLabel permanently stuck!
                resolveEntered.set(kotlinx.coroutines.CompletableDeferred())
                resolveRelease.set(kotlinx.coroutines.CompletableDeferred())
                val appCtx = org.robolectric.RuntimeEnvironment.getApplication()
                val video6Ext = com.gosu.cloudtune.core.TrackSummary("vid-busy-6ext", "ExtPrep.mp4", "Videos", 8192L)
                val video6InApp = com.gosu.cloudtune.core.TrackSummary("vid-busy-6inapp", "InAppSupersede.mp4", "Videos", 8192L)
                val extJob6 = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoExternally(appCtx, video6Ext)
                    runtime.lastExternalVideoJob
                }
                kotlinx.coroutines.withTimeout(5_000L) { resolveEntered.get().await() }
                assertEquals(
                    "准备外部播放《${video6Ext.name}》...",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
                val inAppJob6 = kotlinx.coroutines.withContext(mainDispatcher) {
                    runtime.openVideoInApp(video6InApp)
                    val j = runtime.lastInAppVideoJob
                    runtime.closeVideoPlayer()
                    j
                }
                kotlinx.coroutines.withTimeout(5_000L) {
                    extJob6?.join()
                    inAppJob6?.join()
                }
                assertNull(
                    "openVideoInApp + immediate closeVideoPlayer superseding openVideoExternally must clear external busyLabel",
                    kotlinx.coroutines.withContext(mainDispatcher) { runtime.busyLabel }
                )
            } finally {
                resolveRelease.get().complete(Unit)
                runtime.streamServer?.close()
                runtime.networkMonitor.stop()
                runtime.scope.cancel()
            }
        } finally {
            mainDispatcher.close()
            mainExec.shutdownNow()
            tempRoot.deleteRecursively()
        }
    }

    /** What the media session gets back when the system asks to resume, or null when there is nothing to resume. */
    private fun resumeFromDisk(runtime: CloudTuneAppRuntime): androidx.media3.session.MediaSession.MediaItemsWithStartPosition? =
        runCatching {
            runtime.preparePlaybackResumption(isForPlayback = true).get(10L, java.util.concurrent.TimeUnit.SECONDS)
        }.getOrNull()
}
