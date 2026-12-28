package com.gosu.cloudtune.ui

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
import android.view.SurfaceView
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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.gosu.cloudtune.MainActivity
import com.gosu.cloudtune.core.AppearanceMode
import com.gosu.cloudtune.core.BreadcrumbItem
import com.gosu.cloudtune.core.BrowserPaneState
import com.gosu.cloudtune.core.CloudTuneException
import com.gosu.cloudtune.core.FolderBrowsePayload
import com.gosu.cloudtune.core.ModuleTab
import com.gosu.cloudtune.core.RemoteFolder
import com.gosu.cloudtune.core.RepresentativeFixture
import com.gosu.cloudtune.core.SnapshotScene
import com.gosu.cloudtune.core.TrackSummary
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
import org.junit.Assert.assertSame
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

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CloudTuneSnapshotTest {
    private fun locateFixture(): RepresentativeFixture {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            val f = File(dir, "contracts/representative-state.json")
            if (f.isFile) return RepresentativeFixture.fromJsonString(f.readText(Charsets.UTF_8))
            dir = dir.parentFile
        }
        error("Could not locate contracts/representative-state.json")
    }

    private fun assertBitmapContrastAndLuminance(
        bitmap: Bitmap,
        label: String,
        expectDark: Boolean,
        minEdges: Int = 250,
        maxDarkMean: Double = 0.40,
        minLightMean: Double = 0.55
    ) {
        val widthPx = bitmap.width
        val heightPx = bitmap.height
        val pixels = IntArray(widthPx * heightPx)
        bitmap.getPixels(pixels, 0, widthPx, 0, 0, widthPx, heightPx)
        var count = 0
        var sum = 0.0
        var sumSq = 0.0
        var edges = 0
        for (y in 0 until heightPx step 2) {
            val row = y * widthPx
            var prev: Double? = null
            for (x in 0 until widthPx step 2) {
                val c = pixels[row + x]
                val r = ((c shr 16) and 0xFF) / 255.0
                val g = ((c shr 8) and 0xFF) / 255.0
                val b = (c and 0xFF) / 255.0
                val lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
                count += 1
                sum += lum
                sumSq += lum * lum
                if (prev != null && abs(lum - prev) >= 0.20) edges += 1
                prev = lum
            }
        }
        val mean = sum / count
        val stdDev = sqrt((sumSq / count - mean * mean).coerceAtLeast(0.0))
        assertTrue("$label stdDev=$stdDev too flat", stdDev > 0.03)
        assertTrue("$label edges=$edges too low", edges > minEdges)
        if (expectDark) {
            assertTrue("$label dark mean=$mean too bright", mean < maxDarkMean)
        } else {
            assertTrue("$label light mean=$mean too dark", mean > minLightMean)
        }
    }

    private fun renderAndAssertAllScenes(formFactor: String, widthPx: Int, heightPx: Int) {
        assumeTrue(System.getenv("CLOUDTUNE_RENDER_SNAPSHOTS") == "1")
        val fixture = locateFixture()
        val outBase = File("build/outputs/snapshots/$formFactor")

        for ((themeFolder, themeMode, expectDark) in listOf(
            Triple("light", AppearanceMode.LIGHT, false),
            Triple("dark", AppearanceMode.DARK, true)
        )) {
            val targetDir = File(outBase, themeFolder).apply { mkdirs() }
            for (scene in SnapshotScene.entries) {
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                val activity = controller.get()
                val vm = CloudTuneViewModel(
                    runtime = CloudTuneAppRuntime.fixture(scene, fixture, appearanceMode = themeMode)
                )
                activity.setContent {
                    CloudTuneRootApp(viewModel = vm)
                }

                val decor = activity.window.decorView
                repeat(3) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                    )
                    decor.layout(0, 0, widthPx, heightPx)
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(bitmap))

                val outFile = File(targetDir, "${scene.fileStem}.png")
                FileOutputStream(outFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                assertTrue("PNG file must exist and be non-trivial", outFile.length() > 4096L)
                assertBitmapContrastAndLuminance(
                    bitmap = bitmap,
                    label = "$formFactor $themeFolder ${scene.fileStem}",
                    expectDark = expectDark
                )
                bitmap.recycle()

                controller.pause().stop().destroy()
            }
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xxhdpi")
    fun renderPhoneLightAndDarkSnapshots() {
        renderAndAssertAllScenes(formFactor = "phone", widthPx = 1080, heightPx = 2400)
    }

    @Test
    @Config(qualifiers = "w1024dp-h768dp-mdpi")
    fun renderTabletLightAndDarkSnapshots() {
        renderAndAssertAllScenes(formFactor = "tablet", widthPx = 1024, heightPx = 768)
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-mdpi")
    fun verifyNarrow360dpAdaptiveRenderWithoutTruncationOrCrash() {
        val fixture = locateFixture()
        val widthPx = 360
        val heightPx = 780

        for ((themeName, themeMode, expectDark) in listOf(
            Triple("light", AppearanceMode.LIGHT, false),
            Triple("dark", AppearanceMode.DARK, true)
        )) {
            for (scene in SnapshotScene.entries) {
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                try {
                    val activity = controller.get()
                    val rt = CloudTuneAppRuntime.fixture(scene, fixture, appearanceMode = themeMode)
                    if (scene == SnapshotScene.SETTINGS) {
                        rt.cacheLimitDraft = "4096"
                        rt.downloadThreadsDraft = "12"
                        assertTrue(rt.hasUncommittedCacheDraft)
                        assertTrue(rt.hasUncommittedThreadDrafts)
                    } else if (scene == SnapshotScene.DOWNLOAD) {
                        val completedItem = rt.transferSnapshot.items.first().copy(
                            state = "completed",
                            transferredBytes = 62_914_560L,
                            totalBytes = 62_914_560L,
                            canPause = false,
                            canResume = false,
                            canDelete = true
                        )
                        rt.transferSnapshot = rt.transferSnapshot.copy(
                            items = listOf(completedItem) + rt.transferSnapshot.items.drop(1)
                        )
                    }
                    val vm = CloudTuneViewModel(runtime = rt)
                    activity.setContent {
                        CloudTuneRootApp(viewModel = vm)
                    }
                    val decor = activity.window.decorView
                    repeat(3) {
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        decor.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                        )
                        decor.layout(0, 0, widthPx, heightPx)
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                    decor.draw(Canvas(bitmap))
                    assertBitmapContrastAndLuminance(
                        bitmap = bitmap,
                        label = "narrow360 $themeName-${scene.fileStem}",
                        expectDark = expectDark,
                        minEdges = 80,
                        maxDarkMean = 0.42,
                        minLightMean = 0.52
                    )
                    bitmap.recycle()
                } finally {
                    controller.pause().stop().destroy()
                }
            }
        }
    }


    @Test
    fun verifyMainActivityPipCloseClearsOverlayAndAudioResumeDismissesVideo() {
        val tempRoot = Files.createTempDirectory("cloudtune-pip-lifecycle").toFile()
        val bootProbe = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val appCtx = bootProbe.get().applicationContext
        bootProbe.pause().stop().destroy()

        val runtime = CloudTuneAppRuntime(
            appContext = appCtx,
            accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot),
            credentialStore = null,
            enableLiveLoops = false
        )
        CloudTuneAppRuntime.setSharedInstanceForTest(runtime)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertEquals(runtime, activity.runtimeRef)
            val config = Configuration(activity.resources.configuration)
            val video = com.gosu.cloudtune.core.TrackSummary("vid-pip-1", "StageLive.mp4", "Videos", 8192L)

            runtime.isAuthenticated = true
            runtime.activeVideoTrack = video
            runtime.activeVideoTitle = video.name
            runtime.activeVideoUrl = "http://127.0.0.1:19000/stream/pip/StageLive.mp4"
            runtime.isVideoPlaying = true

            // 1) Enter PiP (Activity paused -> STARTED): video stays alive
            activity.onPictureInPictureModeChanged(true, config)
            controller.pause()
            assertEquals(Lifecycle.State.STARTED, activity.lifecycle.currentState)
            assertTrue(activity.isInPipMode)
            assertNotNull(runtime.activeVideoUrl)

            // 2) Expand PiP back to full screen (Activity RESUMED >= STARTED): video overlay stays open
            controller.resume()
            activity.onPictureInPictureModeChanged(false, config)
            assertFalse(activity.isInPipMode)
            assertNotNull("Expanding PiP back to foreground must keep activeVideoUrl", runtime.activeVideoUrl)

            // 3) Dismiss/close PiP window ('X'): Activity moves to STOPPED (CREATED) then exits PiP -> closes video player!
            activity.onPictureInPictureModeChanged(true, config)
            controller.pause().stop()
            assertEquals(Lifecycle.State.CREATED, activity.lifecycle.currentState)
            activity.onPictureInPictureModeChanged(false, config)
            assertFalse(activity.isInPipMode)
            assertNull("Closing PiP window must clear activeVideoUrl residue", runtime.activeVideoUrl)
            assertNull(runtime.activeVideoTrack)
            assertFalse(runtime.isVideoPlaying)

            // 4) Resuming audio playback dismisses any active in-app video overlay
            runtime.activeVideoTrack = video
            runtime.activeVideoTitle = video.name
            runtime.activeVideoUrl = "http://127.0.0.1:19000/stream/pip2/StageLive.mp4"
            runtime.isVideoPlaying = true
            val song = com.gosu.cloudtune.core.TrackSummary("aud-1", "Symphony.flac", "Music", 2048L)
            runtime.activeTrack = song
            runtime.currentTrackId = song.id
            runtime.isPlaying = false
            runtime.togglePlayback()
            assertTrue(runtime.isPlaying)
            assertNull("Starting/resuming audio playback must close video overlay", runtime.activeVideoUrl)
        } finally {
            runCatching { controller.destroy() }
            CloudTuneAppRuntime.setSharedInstanceForTest(null)
            tempRoot.deleteRecursively()
        }
    }

    private fun renderAndAssertLyricsAndAlbumsVariants(
        formFactor: String,
        widthPx: Int,
        heightPx: Int
    ) {
        val fixture = locateFixture()
        val writeSnapshots = System.getenv("CLOUDTUNE_RENDER_SNAPSHOTS") == "1"
        val outBase = File("build/outputs/snapshots/$formFactor")

        data class VariantSpec(
            val fileStem: String,
            val scene: SnapshotScene,
            val configure: (CloudTuneAppRuntime) -> Unit
        )

        val variants = listOf(
            VariantSpec(
                fileStem = "03b-music-albums",
                scene = SnapshotScene.MUSIC,
                configure = { rt ->
                    rt.libraryViewMode = LibraryViewMode.ALBUMS
                    assertEquals(3, rt.visibleAlbumGroups.size)
                }
            ),
            VariantSpec(
                fileStem = "09b-now-playing-lyrics",
                scene = SnapshotScene.NOW_PLAYING,
                configure = { rt ->
                    rt.nowPlayingPaneTab = NowPlayingPaneTab.LYRICS
                    assertEquals("24-bit / 96 kHz · FLAC", rt.nowPlayingQualityBadge)
                    assertTrue(rt.lyricsDocument.isSynchronized)
                    assertEquals(10, rt.lyricsDocument.lines.size)
                    assertEquals(4, rt.lyricsDocument.activeLineIndex(rt.currentTime))
                }
            )
        )

        for ((themeFolder, themeMode, expectDark) in listOf(
            Triple("light", AppearanceMode.LIGHT, false),
            Triple("dark", AppearanceMode.DARK, true)
        )) {
            val targetDir = if (writeSnapshots) File(outBase, themeFolder).apply { mkdirs() } else null
            for (variant in variants) {
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                try {
                    val activity = controller.get()
                    val rt = CloudTuneAppRuntime.fixture(variant.scene, fixture, appearanceMode = themeMode)
                    variant.configure(rt)
                    val vm = CloudTuneViewModel(runtime = rt)
                    activity.setContent {
                        CloudTuneRootApp(viewModel = vm)
                    }

                    val decor = activity.window.decorView
                    repeat(3) {
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        decor.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                        )
                        decor.layout(0, 0, widthPx, heightPx)
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                    decor.draw(Canvas(bitmap))

                    if (targetDir != null) {
                        val outFile = File(targetDir, "${variant.fileStem}.png")
                        FileOutputStream(outFile).use { out ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                        assertTrue("PNG file must exist and be non-trivial", outFile.length() > 4096L)
                    }

                    assertBitmapContrastAndLuminance(
                        bitmap = bitmap,
                        label = "$formFactor $themeFolder ${variant.fileStem}",
                        expectDark = expectDark,
                        maxDarkMean = 0.35,
                        minLightMean = 0.55
                    )
                    bitmap.recycle()
                } finally {
                    controller.pause().stop().destroy()
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xxhdpi")
    fun verifyPhoneSyncedLyricsAndAlbumGridLightAndDarkRender() {
        renderAndAssertLyricsAndAlbumsVariants(formFactor = "phone", widthPx = 1080, heightPx = 2400)
    }

    @Test
    @Config(qualifiers = "w1024dp-h768dp-mdpi")
    fun verifyTabletSyncedLyricsAndAlbumGridLightAndDarkRender() {
        renderAndAssertLyricsAndAlbumsVariants(formFactor = "tablet", widthPx = 1024, heightPx = 768)
    }


    @Test
    @Config(qualifiers = "w412dp-h915dp-xxhdpi")
    fun verifyPureKotlinQrRoundTripZeroSheetRecompositionSortAndPipRatio() {
        // 1) Pure-Kotlin ISO/IEC 18004 QR encoder round-trip decoded via ZXing QRCodeReader across versions 1..40 & UTF-8
        val v40Prefix = "https://open.e.189.cn/api/logbox/oauth2/wap/qrcodeLogin.do?scene=天翼云盘无损音乐极速流式播放&blob="
        val v40PrefixUtf8Len = v40Prefix.toByteArray(Charsets.UTF_8).size
        val v40ExactMaxPayload = v40Prefix + "Q".repeat(2331 - v40PrefixUtf8Len)
        assertEquals(2331, v40ExactMaxPayload.toByteArray(Charsets.UTF_8).size)
        org.junit.Assert.assertNull(
            "Payloads > 2331 UTF-8 bytes must exceed Version 40-M Byte capacity cleanly",
            com.gosu.cloudtune.media.QrCodeHelper.generateQrBitmap(v40ExactMaxPayload + "X", 512)
        )
        val payloads = listOf(
            "https://189.cn", // Version 1
            "https://cloud.189.cn/t/short123", // Version 3
            "https://open.e.189.cn/api/logbox/oauth2/wap/qrcodeLogin.do?uuid=7d8e9a0b-1234-4c5d-8e9f-001122334455&appKey=cloud&clientType=10020", // Version 7 (18-bit version info)
            "https://open.e.189.cn/api/logbox/oauth2/wap/qrcodeLogin.do?scene=天翼云盘无损音乐测试&token=" + "a1b2c3d4e5f6".repeat(28), // Version 15
            "https://open.e.189.cn/api/logbox/oauth2/wap/qrcodeLogin.do?v25=" + "0123456789abcdef".repeat(60), // Version 25 (unequal g1/g2 block interleaving)
            v40ExactMaxPayload // Version 40 exact max capacity (2331 UTF-8 bytes, 81 RS blocks)
        )
        val reader = com.google.zxing.qrcode.QRCodeReader()
        val decodeHints = mapOf(com.google.zxing.DecodeHintType.CHARACTER_SET to "UTF-8")
        for (expectedText in payloads) {
            val renderPx = if (expectedText.length > 900) 1024 else 512
            val qrBmp = com.gosu.cloudtune.media.QrCodeHelper.generateQrBitmap(expectedText, renderPx)
            org.junit.Assert.assertNotNull("QR bitmap must not be null", qrBmp)
            val bmp = qrBmp!!
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val source = com.google.zxing.RGBLuminanceSource(bmp.width, bmp.height, px)
            val binary = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
            val decoded = reader.decode(binary, decodeHints)
            assertEquals("QR round-trip decoded payload mismatch (len=${expectedText.length})", expectedText, decoded.text)
            bmp.recycle()
        }

        // 2) NowPlayingFullSheetContent must execute ZERO recompositions across 30 6.67Hz currentTime ticks
        val fixture = locateFixture()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val rt = CloudTuneAppRuntime.fixture(SnapshotScene.NOW_PLAYING, fixture, appearanceMode = AppearanceMode.DARK)
            rt.nowPlayingPaneTab = NowPlayingPaneTab.LYRICS
            rt.currentTime = 10.0
            val vm = CloudTuneViewModel(runtime = rt)
            val driver = CompositionDriver(activity.window.decorView, 1080, 2400)
            activity.setContent {
                CloudTuneRootApp(viewModel = vm)
            }
            driver.advance(1_000)

            nowPlayingSheetRecomposeCountForTesting = 0
            for (tick in 1..30) {
                rt.currentTime = 10.0 + tick * 0.15
                driver.advance(40)
            }
            assertEquals(
                "NowPlayingFullSheetContent must not recompose during 30 currentTime ticks",
                0,
                nowPlayingSheetRecomposeCountForTesting
            )
            rt.nowPlayingPaneTab = NowPlayingPaneTab.QUEUE
            driver.advance(40)
            assertTrue("The counter must see real recompositions", nowPlayingSheetRecomposeCountForTesting > 0)
            driver.close()

            // 3) Settings dirty-draft leave guard, LibrarySortOption, and PiP aspect ratio clamping
            rt.activeModule = com.gosu.cloudtune.core.ModuleTab.SETTINGS
            rt.cacheLimitDraft = "64"
            assertFalse("Invalid cache draft must block leaving settings", rt.tryLeaveSettingsModule(com.gosu.cloudtune.core.ModuleTab.MUSIC))
            assertEquals(com.gosu.cloudtune.core.ModuleTab.SETTINGS, rt.activeModule)
            assertTrue(!rt.settingsValidationError.isNullOrBlank())

            rt.cacheLimitDraft = rt.committedSettings.cacheLimitMb.toString()
            assertTrue(rt.tryLeaveSettingsModule(com.gosu.cloudtune.core.ModuleTab.MUSIC))
            assertEquals(com.gosu.cloudtune.core.ModuleTab.MUSIC, rt.activeModule)

            rt.librarySortOption = LibrarySortOption.SIZE_DESC
            val sizes = rt.visibleTracks.map { it.sizeBytes }
            assertEquals(sizes.sortedDescending(), sizes)

            rt.videoWidth = 3840
            rt.videoHeight = 800
            assertEquals(android.util.Rational(239, 100), rt.resolvedPipAspectRatio())
            rt.videoWidth = 400
            rt.videoHeight = 2000
            assertEquals(android.util.Rational(100, 239), rt.resolvedPipAspectRatio())
            rt.videoWidth = 1920
            rt.videoHeight = 1080
            assertEquals(android.util.Rational(1920, 1080), rt.resolvedPipAspectRatio())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun meanRegionLuminance(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Double {
        val x0 = left.coerceIn(0, bitmap.width - 1)
        val x1 = right.coerceIn(x0 + 1, bitmap.width)
        val y0 = top.coerceIn(0, bitmap.height - 1)
        val y1 = bottom.coerceIn(y0 + 1, bitmap.height)
        val w = x1 - x0
        val h = y1 - y0
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, x0, y0, w, h)
        var sum = 0.0
        for (c in pixels) {
            val r = ((c shr 16) and 0xFF) / 255.0
            val g = ((c shr 8) and 0xFF) / 255.0
            val b = (c and 0xFF) / 255.0
            sum += 0.2126 * r + 0.7152 * g + 0.0722 * b
        }
        return sum / pixels.size.coerceAtLeast(1)
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xxhdpi")
    fun verifyDialogWindowsSystemBarsNeutralContainersAndInAppVideoOverlay() {
        // 1) All 5 surfaceContainer* tokens on Light & Dark schemes must be neutral (no M3 purple bleed)
        fun assertNeutral(name: String, color: androidx.compose.ui.graphics.Color) {
            val maxC = maxOf(color.red, color.green, color.blue)
            val minC = minOf(color.red, color.green, color.blue)
            assertTrue("$name has non-neutral chroma ${maxC - minC}", (maxC - minC) <= 0.08f)
        }
        for ((prefix, scheme) in listOf("light" to LightNeutralPineScheme, "dark" to DarkNeutralPineScheme)) {
            assertNeutral("$prefix.surfaceContainerLowest", scheme.surfaceContainerLowest)
            assertNeutral("$prefix.surfaceContainerLow", scheme.surfaceContainerLow)
            assertNeutral("$prefix.surfaceContainer", scheme.surfaceContainer)
            assertNeutral("$prefix.surfaceContainerHigh", scheme.surfaceContainerHigh)
            assertNeutral("$prefix.surfaceContainerHighest", scheme.surfaceContainerHighest)
            assertEquals("$prefix.surfaceTint must be Transparent", androidx.compose.ui.graphics.Color.Transparent, scheme.surfaceTint)
        }

        // 2) Three-pane tablet threshold: requires width >= 840 && height >= 500
        assertFalse(shouldUseTabletThreePaneLayout(780, 360))
        assertFalse(shouldUseTabletThreePaneLayout(892, 412))
        assertFalse(shouldUseTabletThreePaneLayout(600, 960))
        assertFalse(shouldUseTabletThreePaneLayout(839, 600))
        assertFalse(shouldUseTabletThreePaneLayout(900, 499))
        assertTrue(shouldUseTabletThreePaneLayout(840, 500))
        assertTrue(shouldUseTabletThreePaneLayout(1024, 768))

        val fixture = locateFixture()
        val writeSnapshots = System.getenv("CLOUDTUNE_RENDER_SNAPSHOTS") == "1"
        val outBase = File("build/outputs/snapshots/phone")
        val widthPx = 1080
        val heightPx = 2400

        // 3) Capture actual Dialog windows for ModalBottomSheet (Now Playing) & TianyiOfficialWebLoginDialog
        for ((themeFolder, themeMode, expectDark) in listOf(
            Triple("light", AppearanceMode.LIGHT, false),
            Triple("dark", AppearanceMode.DARK, true)
        )) {
            val targetDir = if (writeSnapshots) File(outBase, themeFolder).apply { mkdirs() } else null

            // 3a) Real ModalBottomSheet Dialog window (enableLiveLoops = true)
            run {
                ShadowDialog.reset()
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                val tempRoot = Files.createTempDirectory("cloudtune-dialog-sheet").toFile()
                val rt = CloudTuneAppRuntime(
                    accountStore = com.gosu.cloudtune.data.AccountStore(tempRoot),
                    enableLiveLoops = true
                )
                val frameClock = BroadcastFrameClock()
                val recomposerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + frameClock)
                val recomposer = Recomposer(recomposerScope.coroutineContext)
                recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
                try {
                    val activity = controller.get()
                    val decor = activity.window.decorView
                    decor.compositionContext = recomposer
                    val base = CloudTuneAppRuntime.fixture(SnapshotScene.NOW_PLAYING, fixture, appearanceMode = themeMode)
                    rt.committedSettings = base.committedSettings
                    rt.syncDraftsFromCommitted()
                    rt.isAuthenticated = true
                    rt.accountName = base.accountName
                    rt.tracks = base.tracks
                    rt.activeTrack = base.activeTrack
                    rt.currentTrackId = base.currentTrackId
                    rt.nowPlayingTitle = base.nowPlayingTitle
                    rt.nowPlayingArtist = base.nowPlayingArtist
                    rt.nowPlayingAlbum = base.nowPlayingAlbum
                    rt.nowPlayingQualityBadge = base.nowPlayingQualityBadge
                    rt.lyricsDocument = base.lyricsDocument
                    rt.currentTime = base.currentTime
                    rt.duration = base.duration
                    rt.upNextQueue = base.upNextQueue
                    rt.isShowingNowPlayingSheet = true

                    val vm = CloudTuneViewModel(runtime = rt)
                    val modalPipToggle = mutableStateOf(false)
                    activity.setContent { CloudTuneRootApp(viewModel = vm, isInPipMode = modalPipToggle.value) }

                    var frameTimeNanos = 1_000_000_000L
                    repeat(4) {
                        frameClock.sendFrame(frameTimeNanos)
                        frameTimeNanos += 16_000_000L
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        decor.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                        )
                        decor.layout(0, 0, widthPx, heightPx)
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    val sheetDialog = ShadowDialog.getLatestDialog()
                    assertNotNull("$themeFolder ModalBottomSheet must present a real Dialog window", sheetDialog)
                    assertTrue("$themeFolder ModalBottomSheet Dialog must be showing", sheetDialog!!.isShowing)
                    val dialogWindow = requireNotNull(sheetDialog.window)
                    val dialogDecor = dialogWindow.decorView
                    // Measure/layout dialog and step BroadcastFrameClock deterministically so ModalBottomSheet finishes its enter transition.
                    repeat(45) {
                        dialogDecor.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                        )
                        dialogDecor.layout(0, 0, widthPx, heightPx)
                        frameClock.sendFrame(frameTimeNanos)
                        frameTimeNanos += 16_000_000L
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                    }
                    dialogDecor.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                    )
                    dialogDecor.layout(0, 0, widthPx, heightPx)
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    val insetsCtrl = WindowCompat.getInsetsController(dialogWindow, dialogDecor)
                    assertEquals(
                        "$themeFolder ModalBottomSheet status bar icon polarity mismatch",
                        !expectDark,
                        insetsCtrl.isAppearanceLightStatusBars
                    )
                    assertEquals(
                        "$themeFolder ModalBottomSheet nav bar icon polarity mismatch",
                        !expectDark,
                        insetsCtrl.isAppearanceLightNavigationBars
                    )

                    val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                    dialogDecor.draw(Canvas(bmp))
                    if (targetDir != null) {
                        FileOutputStream(File(targetDir, "10-now-playing-dialog.png")).use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    }
                    assertBitmapContrastAndLuminance(
                        bitmap = bmp,
                        label = "dialog-sheet-$themeFolder",
                        expectDark = expectDark,
                        minEdges = 150
                    )
                    bmp.recycle()

                    // Trigger parent recomposition of CloudTuneRootApp + ModalBottomSheet WITHOUT configuration change
                    // (e.g., toggling isInPipMode while activeVideoUrl == null) under opposite system theme (notnight + Dark app):
                    // ModalBottomSheet's internal SideEffect must NOT overwrite app-driven dark bar polarity with system theme!
                    modalPipToggle.value = true
                    rt.isPlaying = !rt.isPlaying
                    Snapshot.sendApplyNotifications()
                    repeat(4) {
                        frameClock.sendFrame(frameTimeNanos)
                        frameTimeNanos += 16_000_000L
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                    }
                    assertEquals(
                        "$themeFolder ModalBottomSheet status bar polarity reverted after parent recomposition",
                        !expectDark,
                        insetsCtrl.isAppearanceLightStatusBars
                    )
                    assertEquals(
                        "$themeFolder ModalBottomSheet nav bar polarity reverted after parent recomposition",
                        !expectDark,
                        insetsCtrl.isAppearanceLightNavigationBars
                    )

                    val rotatedModalConfig = Configuration(activity.resources.configuration).apply {
                        orientation = Configuration.ORIENTATION_LANDSCAPE
                        screenWidthDp = 915
                        screenHeightDp = 412
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
                    }
                    activity.onConfigurationChanged(rotatedModalConfig)
                    dialogDecor.dispatchConfigurationChanged(rotatedModalConfig)
                    frameClock.sendFrame(frameTimeNanos)
                    frameTimeNanos += 16_000_000L
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(
                        "$themeFolder ModalBottomSheet status bar polarity reverted after rotation",
                        !expectDark,
                        insetsCtrl.isAppearanceLightStatusBars
                    )
                    assertEquals(
                        "$themeFolder ModalBottomSheet nav bar polarity reverted after rotation",
                        !expectDark,
                        insetsCtrl.isAppearanceLightNavigationBars
                    )
                } finally {
                    recomposer.cancel()
                    recomposerScope.cancel()
                    rt.streamServer?.close()
                    controller.pause().stop().destroy()
                    tempRoot.deleteRecursively()
                }
            }

            // 3b) Real TianyiOfficialWebLoginDialog Dialog window
            run {
                ShadowDialog.reset()
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                try {
                    val activity = controller.get()
                    val rt = CloudTuneAppRuntime.fixture(SnapshotScene.AUTH_IDLE, fixture, appearanceMode = themeMode)
                    rt.isShowingWebLoginDialog = true
                    val vm = CloudTuneViewModel(runtime = rt)
                    activity.setContent { CloudTuneRootApp(viewModel = vm) }

                    val decor = activity.window.decorView
                    repeat(4) {
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        decor.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                        )
                        decor.layout(0, 0, widthPx, heightPx)
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    val loginDialog = ShadowDialog.getLatestDialog()
                    assertNotNull("$themeFolder TianyiOfficialWebLoginDialog must present a real Dialog window", loginDialog)
                    assertTrue(loginDialog!!.isShowing)
                    val dialogWindow = requireNotNull(loginDialog.window)
                    val dialogDecor = dialogWindow.decorView
                    repeat(3) {
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        dialogDecor.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                        )
                        dialogDecor.layout(0, 0, widthPx, heightPx)
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    val insetsCtrl = WindowCompat.getInsetsController(dialogWindow, dialogDecor)
                    assertEquals(!expectDark, insetsCtrl.isAppearanceLightStatusBars)
                    assertEquals(!expectDark, insetsCtrl.isAppearanceLightNavigationBars)
                    assertFalse("$themeFolder web login dialog must disable nav bar contrast scrim", dialogWindow.isNavigationBarContrastEnforced)

                    val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                    dialogDecor.draw(Canvas(bmp))
                    if (targetDir != null) {
                        FileOutputStream(File(targetDir, "11-web-login-dialog.png")).use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    }
                    val topEdgeLum = meanRegionLuminance(bmp, 24, 4, widthPx - 24, 36)
                    val bottomEdgeLum = meanRegionLuminance(bmp, 24, heightPx - 36, widthPx - 24, heightPx - 4)
                    if (expectDark) {
                        assertTrue("$themeFolder web login top edge should stay dark ($topEdgeLum)", topEdgeLum < 0.30)
                        assertTrue("$themeFolder web login bottom edge should stay dark ($bottomEdgeLum)", bottomEdgeLum < 0.30)
                    } else {
                        assertTrue("$themeFolder web login top edge must fill light surface without dark scrim bleed ($topEdgeLum)", topEdgeLum > 0.70)
                        assertTrue("$themeFolder web login bottom edge must fill light surface without dark scrim bleed ($bottomEdgeLum)", bottomEdgeLum > 0.70)
                    }
                    bmp.recycle()
                } finally {
                    controller.pause().stop().destroy()
                }
            }
        }

        // 4) InAppVideoOverlay in Light mode: dark top gradient overlay (NO white bar!) + dark system bars, restored when closed
        run {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val frameClock = BroadcastFrameClock()
            val recomposerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + frameClock)
            val recomposer = Recomposer(recomposerScope.coroutineContext)
            recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
            try {
                val activity = controller.get()
                val decor = activity.window.decorView
                decor.compositionContext = recomposer
                val rt = CloudTuneAppRuntime.fixture(SnapshotScene.VIDEO, fixture, appearanceMode = AppearanceMode.LIGHT)
                rt.activeVideoUrl = "http://127.0.0.1:18080/live-concert.mp4"
                rt.activeVideoTitle = "Village Vanguard Live (4K)"
                val vm = CloudTuneViewModel(runtime = rt)
                val pipState = mutableStateOf(false)
                activity.setContent { CloudTuneRootApp(viewModel = vm, isInPipMode = pipState.value) }

                var frameTimeNanos = 2_000_000_000L
                repeat(4) {
                    frameClock.sendFrame(frameTimeNanos)
                    frameTimeNanos += 16_000_000L
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                    )
                    decor.layout(0, 0, widthPx, heightPx)
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                val ctrl = WindowCompat.getInsetsController(activity.window, decor)
                assertFalse("Light-mode InAppVideoOverlay must switch status bar icons to light-on-dark", ctrl.isAppearanceLightStatusBars)
                assertFalse("Light-mode InAppVideoOverlay must switch nav bar icons to light-on-dark", ctrl.isAppearanceLightNavigationBars)

                // Simulating rotation while system remains in Light mode must keep InAppVideoOverlay system bars dark
                val rotatedLightConfig = Configuration(activity.resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                    screenWidthDp = 915
                    screenHeightDp = 412
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
                }
                activity.onConfigurationChanged(rotatedLightConfig)
                decor.dispatchConfigurationChanged(rotatedLightConfig)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertFalse("Rotation during InAppVideoOverlay under Light system must keep status bar dark", ctrl.isAppearanceLightStatusBars)
                assertFalse("Rotation during InAppVideoOverlay under Light system must keep nav bar dark", ctrl.isAppearanceLightNavigationBars)

                val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(bmp))
                if (writeSnapshots) {
                    val lightDir = File(outBase, "light").apply { mkdirs() }
                    FileOutputStream(File(lightDir, "12-in-app-video-light-mode.png")).use { out ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                }
                val topBarLum = meanRegionLuminance(bmp, 40, 12, widthPx - 40, 140)
                assertTrue("Light-mode InAppVideoOverlay top bar must stay dark gradient, not white bar (lum=$topBarLum)", topBarLum < 0.25)
                // Verify bottom disabled slider track stays clearly visible against black video backdrop in Light mode
                val sliderBounds = findSemanticsNodes(decor)
                    .first { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
                    .boundsInWindow
                val trackY = sliderBounds.center.y.toInt()
                val sliderBandLum = meanRegionLuminance(bmp, 120, trackY - 6, widthPx - 120, trackY + 6)
                assertTrue("Light-mode InAppVideoOverlay bottom slider track must remain legible on black (lum=$sliderBandLum)", sliderBandLum > 0.015)
                bmp.recycle()

                fun findSurfaceView(view: View): SurfaceView? = when (view) {
                    is SurfaceView -> view
                    is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findSurfaceView(view.getChildAt(it)) }
                    else -> null
                }
                val fullScreenSurface = requireNotNull(findSurfaceView(decor))

                // Entering PiP while video stays active in Light mode must restore Light-mode system bar icons
                pipState.value = true
                Snapshot.sendApplyNotifications()
                repeat(4) {
                    frameClock.sendFrame(frameTimeNanos)
                    frameTimeNanos += 16_000_000L
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                    )
                    decor.layout(0, 0, widthPx, heightPx)
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertTrue("PiP mode in Light theme must restore light status bars", ctrl.isAppearanceLightStatusBars)
                assertTrue("PiP mode in Light theme must restore light nav bars", ctrl.isAppearanceLightNavigationBars)
                assertSame("Entering PiP must keep the video surface alive", fullScreenSurface, findSurfaceView(decor))

                // Exiting PiP back to full-screen video overlay switches system bars back to dark
                pipState.value = false
                Snapshot.sendApplyNotifications()
                repeat(4) {
                    frameClock.sendFrame(frameTimeNanos)
                    frameTimeNanos += 16_000_000L
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                    )
                    decor.layout(0, 0, widthPx, heightPx)
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertFalse("Exiting PiP back to full-screen video must restore dark status bars", ctrl.isAppearanceLightStatusBars)
                assertFalse("Exiting PiP back to full-screen video must restore dark nav bars", ctrl.isAppearanceLightNavigationBars)
                assertSame("Leaving PiP must keep the video surface alive", fullScreenSurface, findSurfaceView(decor))

                // Dismiss video overlay -> light mode system bar polarity restores cleanly
                rt.activeVideoUrl = null
                Snapshot.sendApplyNotifications()
                repeat(4) {
                    frameClock.sendFrame(frameTimeNanos)
                    frameTimeNanos += 16_000_000L
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                    )
                    decor.layout(0, 0, widthPx, heightPx)
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertTrue("Closing video overlay in Light mode must restore dark status bar icons", ctrl.isAppearanceLightStatusBars)
                assertTrue("Closing video overlay in Light mode must restore dark nav bar icons", ctrl.isAppearanceLightNavigationBars)
            } finally {
                recomposer.cancel()
                recomposerScope.cancel()
                controller.pause().stop().destroy()
            }
        }
    }

    private fun findSemanticsNodes(root: View): List<SemanticsNode> {
        val result = mutableListOf<SemanticsNode>()
        fun walkViews(view: View) {
            if (view is RootForTest) {
                fun walkSemantics(node: SemanticsNode) {
                    result += node
                    node.children.forEach { walkSemantics(it) }
                }
                walkSemantics(view.semanticsOwner.unmergedRootSemanticsNode)
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    walkViews(view.getChildAt(i))
                }
            }
        }
        walkViews(root)
        return result
    }

    private fun SemanticsNode.allTexts(): List<String> {
        return config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
    }

    private fun SemanticsNode.allContentDescriptions(): List<String> {
        return config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }

    private fun findNodeByExactText(nodes: List<SemanticsNode>, text: String): SemanticsNode? {
        return nodes.firstOrNull { node -> node.allTexts().any { it == text } }
    }

    private fun findNodeByContentDescription(nodes: List<SemanticsNode>, desc: String): SemanticsNode? {
        return nodes.firstOrNull { node -> node.allContentDescriptions().any { it == desc } }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-notnight-xxhdpi")
    fun verifyMainActivitySystemBarsSurviveRotationUnderOppositeSystemTheme() {
        val fixture = locateFixture()
        val tempRoot = Files.createTempDirectory("cloudtune-rotation-bars").toFile()
        val bootProbe = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val appCtx = bootProbe.get().applicationContext
        bootProbe.pause().stop().destroy()

        fun measureAndIdle(decor: View, w: Int, h: Int) {
            repeat(4) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                )
                decor.layout(0, 0, w, h)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        }

        fun simulateRotation(activity: MainActivity, nightModeMask: Int) {
            val rotated = Configuration(activity.resources.configuration).apply {
                orientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
                    Configuration.ORIENTATION_PORTRAIT
                } else {
                    Configuration.ORIENTATION_LANDSCAPE
                }
                val oldW = screenWidthDp
                screenWidthDp = screenHeightDp
                screenHeightDp = oldW
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightModeMask
            }
            activity.onConfigurationChanged(rotated)
            activity.window.decorView.dispatchConfigurationChanged(rotated)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }

        fun runMainActivityRotationScenario(
            appearanceMode: AppearanceMode,
            videoUrl: String?,
            rotatedNightMask: Int,
            expectLightBars: Boolean,
            label: String
        ) {
            val scenarioRoot = Files.createTempDirectory("cloudtune-rot-$label").toFile()
            val runtime = CloudTuneAppRuntime(
                appContext = appCtx,
                accountStore = com.gosu.cloudtune.data.AccountStore(scenarioRoot),
                credentialStore = null,
                enableLiveLoops = false
            ).apply {
                val seed = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture, appearanceMode = appearanceMode)
                isAuthenticated = true
                accountName = seed.accountName
                tracks = seed.tracks
                activeTrack = seed.activeTrack
                currentTrackId = seed.currentTrackId
                committedSettings = committedSettings.copy(appearanceMode = appearanceMode)
                if (videoUrl != null) {
                    activeVideoUrl = videoUrl
                    activeVideoTitle = "Rotation Live Test"
                }
            }
            CloudTuneAppRuntime.setSharedInstanceForTest(runtime)
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                val activity = controller.get()
                val decor = activity.window.decorView
                measureAndIdle(decor, 1080, 2400)

                assertFalse("$label must keep nav bar contrast enforcement off", activity.window.isNavigationBarContrastEnforced)
                assertEquals(
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS,
                    activity.window.attributes.layoutInDisplayCutoutMode
                )
                val ctrl = WindowCompat.getInsetsController(activity.window, decor)
                assertEquals("$label initial status bar polarity mismatch", expectLightBars, ctrl.isAppearanceLightStatusBars)
                assertEquals("$label initial nav bar polarity mismatch", expectLightBars, ctrl.isAppearanceLightNavigationBars)

                // Simulate device rotation under opposite system uiMode
                simulateRotation(activity, rotatedNightMask)
                assertEquals("$label post-rotation status bar polarity mismatch", expectLightBars, ctrl.isAppearanceLightStatusBars)
                assertEquals("$label post-rotation nav bar polarity mismatch", expectLightBars, ctrl.isAppearanceLightNavigationBars)
                assertFalse("$label post-rotation must keep nav bar contrast enforcement off", activity.window.isNavigationBarContrastEnforced)
            } finally {
                runCatching { controller.pause().stop().destroy() }
                CloudTuneAppRuntime.setSharedInstanceForTest(null)
                scenarioRoot.deleteRecursively()
            }
        }

        try {
            // 1) Light system + Dark app -> rotation keeps light-on-dark system bar icons intact
            runMainActivityRotationScenario(
                appearanceMode = AppearanceMode.DARK,
                videoUrl = null,
                rotatedNightMask = Configuration.UI_MODE_NIGHT_NO,
                expectLightBars = false,
                label = "light-system-dark-app"
            )
            // 2) Light system + Light app with InAppVideoOverlay -> rotation keeps light-on-dark system bar icons intact
            runMainActivityRotationScenario(
                appearanceMode = AppearanceMode.LIGHT,
                videoUrl = "http://127.0.0.1:18080/live-rotation.mp4",
                rotatedNightMask = Configuration.UI_MODE_NIGHT_NO,
                expectLightBars = false,
                label = "light-system-video-overlay"
            )
            // 3) Dark system + Light app -> rotation keeps dark-on-light system bar icons intact
            runMainActivityRotationScenario(
                appearanceMode = AppearanceMode.LIGHT,
                videoUrl = null,
                rotatedNightMask = Configuration.UI_MODE_NIGHT_YES,
                expectLightBars = true,
                label = "dark-system-light-app"
            )
            // 4) AppearanceMode.SYSTEM follows OS uiMode switches across onConfigurationChanged,
            //    and onPictureInPictureModeChanged immediately syncs bar polarity for active video.
            run {
                val scenarioRoot = Files.createTempDirectory("cloudtune-rot-system-pip").toFile()
                val runtime = CloudTuneAppRuntime(
                    appContext = appCtx,
                    accountStore = com.gosu.cloudtune.data.AccountStore(scenarioRoot),
                    credentialStore = null,
                    enableLiveLoops = false
                ).apply {
                    val seed = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture, appearanceMode = AppearanceMode.SYSTEM)
                    isAuthenticated = true
                    accountName = seed.accountName
                    tracks = seed.tracks
                    activeTrack = seed.activeTrack
                    currentTrackId = seed.currentTrackId
                    committedSettings = committedSettings.copy(appearanceMode = AppearanceMode.SYSTEM)
                }
                CloudTuneAppRuntime.setSharedInstanceForTest(runtime)
                val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
                try {
                    val activity = controller.get()
                    val decor = activity.window.decorView
                    measureAndIdle(decor, 1080, 2400)
                    val ctrl = WindowCompat.getInsetsController(activity.window, decor)
                    assertTrue("SYSTEM mode starts light under notnight", ctrl.isAppearanceLightStatusBars)
                    assertTrue("SYSTEM mode nav starts light under notnight", ctrl.isAppearanceLightNavigationBars)

                    simulateRotation(activity, Configuration.UI_MODE_NIGHT_YES)
                    assertFalse("SYSTEM mode switches to dark status bars on OS night change", ctrl.isAppearanceLightStatusBars)
                    assertFalse("SYSTEM mode switches to dark nav bars on OS night change", ctrl.isAppearanceLightNavigationBars)

                    simulateRotation(activity, Configuration.UI_MODE_NIGHT_NO)
                    assertTrue("SYSTEM mode returns to light status bars on OS day change", ctrl.isAppearanceLightStatusBars)
                    assertTrue("SYSTEM mode returns to light nav bars on OS day change", ctrl.isAppearanceLightNavigationBars)

                    // Open video under light system -> dark bars; enter PiP -> immediately restores light bars
                    runtime.activeVideoUrl = "http://127.0.0.1:18080/live-pip.mp4"
                    val lightCfg = Configuration(activity.resources.configuration).apply {
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
                    }
                    activity.onPictureInPictureModeChanged(false, lightCfg)
                    assertFalse("Full-screen video under light system must keep dark status bars", ctrl.isAppearanceLightStatusBars)
                    activity.onPictureInPictureModeChanged(true, lightCfg)
                    assertTrue("Entering PiP under light system must immediately restore light status bars", ctrl.isAppearanceLightStatusBars)
                    assertTrue("Entering PiP under light system must immediately restore light nav bars", ctrl.isAppearanceLightNavigationBars)
                } finally {
                    runCatching { controller.pause().stop().destroy() }
                    CloudTuneAppRuntime.setSharedInstanceForTest(null)
                    scenarioRoot.deleteRecursively()
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    @Config(qualifiers = "w850dp-h390dp-mdpi")
    fun verifyShortLandscapePhoneTwoColumnNowPlayingAndNonTabletScaffold() {
        val fixture = locateFixture()
        val widthPx = 850
        val heightPx = 390
        val writeSnapshots = System.getenv("CLOUDTUNE_RENDER_SNAPSHOTS") == "1"
        val outBase = File("build/outputs/snapshots/landscape")

        for ((themeName, themeMode, expectDark) in listOf(
            Triple("light", AppearanceMode.LIGHT, false),
            Triple("dark", AppearanceMode.DARK, true)
        )) {
            for (paneTab in listOf(NowPlayingPaneTab.QUEUE, NowPlayingPaneTab.LYRICS)) {
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                try {
                    val activity = controller.get()
                    val rt = CloudTuneAppRuntime.fixture(SnapshotScene.NOW_PLAYING, fixture, appearanceMode = themeMode)
                    rt.nowPlayingPaneTab = paneTab
                    val vm = CloudTuneViewModel(runtime = rt)
                    activity.setContent { CloudTuneRootApp(viewModel = vm) }

                    val decor = activity.window.decorView
                    repeat(3) {
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        decor.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                        )
                        decor.layout(0, 0, widthPx, heightPx)
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    // Verify actual two-column horizontal layout: playback controls in left half,
                    // queue/lyrics switcher & active pane side-by-side in right half.
                    // Note: PhoneWorkspaceScaffold's MiniPlayerBar sits underneath the full-screen Surface overlay
                    // and also contains "暂停"/"下一首" buttons on the right; select the topmost sheet controls
                    // (matching the sheet's "上一首" row, which MiniPlayerBar does not have).
                    val nodes = findSemanticsNodes(decor)
                    val prevNode = findNodeByContentDescription(nodes, "上一首")
                    assertNotNull("landscape-$themeName-${paneTab.name} missing previous control", prevNode)
                    val prevBounds = prevNode!!.boundsInRoot
                    val playPauseNode = nodes.lastOrNull { node ->
                        node.allContentDescriptions().any { it == "暂停" || it == "播放" } &&
                            abs(node.boundsInRoot.center.y - prevBounds.center.y) <= 24f
                    }
                    val nextNode = nodes.lastOrNull { node ->
                        node.allContentDescriptions().any { it == "下一首" } &&
                            abs(node.boundsInRoot.center.y - prevBounds.center.y) <= 24f
                    }
                    val queueTabNode = findNodeByExactText(nodes, "待播队列")
                    val lyricsTabNode = findNodeByExactText(nodes, "同步歌词")

                    assertNotNull("landscape-$themeName-${paneTab.name} missing sheet play/pause control aligned with previous", playPauseNode)
                    assertNotNull("landscape-$themeName-${paneTab.name} missing sheet next control aligned with previous", nextNode)
                    assertNotNull("landscape-$themeName-${paneTab.name} missing queue tab", queueTabNode)
                    assertNotNull("landscape-$themeName-${paneTab.name} missing lyrics tab", lyricsTabNode)

                    val playBounds = playPauseNode!!.boundsInRoot
                    val nextBounds = nextNode!!.boundsInRoot
                    val queueTabBounds = queueTabNode!!.boundsInRoot
                    val lyricsTabBounds = lyricsTabNode!!.boundsInRoot

                    assertTrue(
                        "Playback controls must sit in left half (prev=${prevBounds.left}..${prevBounds.right}, play=${playBounds.left}..${playBounds.right}, next=${nextBounds.left}..${nextBounds.right}, width=$widthPx)",
                        prevBounds.left >= 0f && nextBounds.right <= widthPx * 0.50f && playBounds.right <= widthPx * 0.50f
                    )
                    assertTrue(
                        "Pane switcher must sit in right half to the right of transport controls (queueTab=${queueTabBounds.left}..${queueTabBounds.right}, lyricsTab=${lyricsTabBounds.left}..${lyricsTabBounds.right}, nextRight=${nextBounds.right})",
                        queueTabBounds.left >= widthPx * 0.44f &&
                            queueTabBounds.left > nextBounds.right &&
                            lyricsTabBounds.right <= widthPx.toFloat()
                    )
                    assertTrue(
                        "Two-column layout must place switcher alongside top of right column above transport controls (switcherTop=${queueTabBounds.top}, playTop=${playBounds.top})",
                        queueTabBounds.top < playBounds.top
                    )

                    // Select from the topmost overlay (lastOrNull below the switcher) so underlying PhoneWorkspaceScaffold rows don't match
                    val paneContentNode = if (paneTab == NowPlayingPaneTab.LYRICS) {
                        nodes.lastOrNull { node ->
                            node.boundsInRoot.top >= queueTabBounds.bottom - 2f &&
                                node.allTexts().any {
                                    it.contains("纽约先锋村") || it.contains("柔和的琴键") || it.contains("低音提琴") || it.contains("Bass counterpoint")
                                }
                        }
                    } else {
                        nodes.lastOrNull { node ->
                            node.boundsInRoot.top >= queueTabBounds.bottom - 2f &&
                                node.allTexts().any {
                                    it.contains("Summer") || it.contains("Clair de Lune") || it.contains("Goldberg") || it.contains("Waltz")
                                }
                        }
                    }
                    assertNotNull("landscape-$themeName-${paneTab.name} must render active right-column pane content", paneContentNode)
                    assertTrue(
                        "Active right-column pane content must lie in right half (bounds=${paneContentNode!!.boundsInRoot})",
                        paneContentNode.boundsInRoot.left >= widthPx * 0.44f
                    )

                    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                    decor.draw(Canvas(bitmap))
                    if (writeSnapshots) {
                        val dir = File(outBase, themeName).apply { mkdirs() }
                        val stem = if (paneTab == NowPlayingPaneTab.LYRICS) "landscape-now-playing-lyrics.png" else "landscape-now-playing-queue.png"
                        FileOutputStream(File(dir, stem)).use { out ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    }
                    assertBitmapContrastAndLuminance(
                        bitmap = bitmap,
                        label = "landscape-$themeName-${paneTab.name}",
                        expectDark = expectDark,
                        minEdges = 80
                    )
                    bitmap.recycle()
                } finally {
                    controller.pause().stop().destroy()
                }
            }
        }

        // Verify 850x390dp short landscape phone uses PhoneWorkspaceScaffold (bottom NavigationBar, NOT 3-pane TabletWorkspaceScaffold)
        val scaffoldController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = scaffoldController.get()
            val rt = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture, appearanceMode = AppearanceMode.LIGHT)
            val vm = CloudTuneViewModel(runtime = rt)
            activity.setContent { CloudTuneRootApp(viewModel = vm) }
            val decor = activity.window.decorView
            repeat(3) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                )
                decor.layout(0, 0, widthPx, heightPx)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val nodes = findSemanticsNodes(decor)
            val videoTab = nodes.lastOrNull { node -> node.allTexts().any { it == "视频" } }
            val cloudTab = nodes.lastOrNull { node -> node.allTexts().any { it == "云盘" } }
            assertNotNull("Short landscape phone must mount PhoneWorkspaceScaffold navigation tabs", videoTab)
            assertNotNull("Short landscape phone must mount PhoneWorkspaceScaffold cloud tab", cloudTab)
            assertTrue(
                "Short landscape phone tabs must live in bottom NavigationBar rather than left NavigationRail (videoTop=${videoTab!!.boundsInRoot.top}, cloudLeft=${cloudTab!!.boundsInRoot.left})",
                videoTab.boundsInRoot.top >= heightPx * 0.65f && cloudTab.boundsInRoot.left > videoTab.boundsInRoot.right
            )
            assertNull(
                "Short landscape phone (850x390dp) must NOT mount TabletWorkspaceScaffold right inspector pane",
                findNodeByExactText(nodes, "同步歌词")
            )
        } finally {
            scaffoldController.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    fun verifyNarrow360dpCloudBrowserOmitsRedundantAuditionLabel() {
        val fixture = locateFixture()
        val widthPx = 720
        val heightPx = 1560
        val writeSnapshots = System.getenv("CLOUDTUNE_RENDER_SNAPSHOTS") == "1"
        val outBase = File("build/outputs/snapshots/phone-360")

        // 1) At narrow 360dp phone width: audio rows are mounted, redundant "试听" label is omitted
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val rt = CloudTuneAppRuntime.fixture(SnapshotScene.CLOUD, fixture, appearanceMode = AppearanceMode.LIGHT)
            val vm = CloudTuneViewModel(runtime = rt)
            activity.setContent { CloudTuneRootApp(viewModel = vm) }

            val decor = activity.window.decorView
            repeat(3) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                )
                decor.layout(0, 0, widthPx, heightPx)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val narrowNodes = findSemanticsNodes(decor)
            assertNotNull(
                "360dp cloud browser must mount audio section header",
                findNodeByExactText(narrowNodes, "目录音频 (4)")
            )
            assertTrue(
                "360dp cloud browser must mount at least one audio row in viewport",
                narrowNodes.any { node -> node.allTexts().any { it.contains("Goldberg Variations") } }
            )
            assertNull(
                "360dp cloud browser must omit redundant '试听' text label (uses play vector icon)",
                findNodeByExactText(narrowNodes, "试听")
            )
            assertNull(
                "360dp cloud browser must omit redundant '打开' text label (uses chevron vector icon)",
                findNodeByExactText(narrowNodes, "打开")
            )
            assertTrue(
                "360dp cloud browser must expose play vector icon semantics ('试听')",
                narrowNodes.any { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == "试听" } == true
                }
            )
            assertTrue(
                "360dp cloud browser must expose folder chevron semantics ('打开目录')",
                narrowNodes.any { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == "打开目录" } == true
                }
            )

            val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            decor.draw(Canvas(bitmap))
            if (writeSnapshots) {
                val dir = File(outBase, "light").apply { mkdirs() }
                FileOutputStream(File(dir, "07-cloud-360dp.png")).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }
            assertBitmapContrastAndLuminance(
                bitmap = bitmap,
                label = "narrow360-cloud-light",
                expectDark = false,
                minEdges = 120
            )
            bitmap.recycle()
        } finally {
            controller.pause().stop().destroy()
        }

        // 2) At wider 412dp phone width: cloud audio rows ALSO use crisp play/chevron vector icons consistently
        val wideController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = wideController.get()
            val wideConfig = Configuration(activity.resources.configuration).apply {
                screenWidthDp = 412
                screenHeightDp = 915
            }
            val rt = CloudTuneAppRuntime.fixture(SnapshotScene.CLOUD, fixture, appearanceMode = AppearanceMode.LIGHT)
            val vm = CloudTuneViewModel(runtime = rt)
            activity.setContent {
                CompositionLocalProvider(LocalConfiguration provides wideConfig) {
                    CloudTuneRootApp(viewModel = vm)
                }
            }

            val decor = activity.window.decorView
            repeat(3) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(824, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1830, View.MeasureSpec.EXACTLY)
                )
                decor.layout(0, 0, 824, 1830)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val wideNodes = findSemanticsNodes(decor)
            assertNotNull(
                "412dp cloud browser must mount audio section header",
                findNodeByExactText(wideNodes, "目录音频 (4)")
            )
            assertNull(
                "412dp cloud browser must replace '试听' text with play vector icon",
                findNodeByExactText(wideNodes, "试听")
            )
            assertTrue(
                "412dp cloud browser must expose play vector icon semantics ('试听')",
                wideNodes.any { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == "试听" } == true
                }
            )
        } finally {
            wideController.pause().stop().destroy()
        }
    }

    /**
     * Drives recomposition, animations and `delay`s of one window. The default window recomposer never
     * ticks here: Compose caches a Choreographer that Robolectric replaces between tests.
     */
    private class CompositionDriver(private val root: View, private val widthPx: Int, private val heightPx: Int) {
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        private var frameNanos = 1_000_000_000L

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            root.compositionContext = recomposer
        }

        fun advance(millis: Long) {
            repeat((millis / 20).toInt()) {
                Snapshot.sendApplyNotifications()
                clock.sendFrame(frameNanos)
                frameNanos += 20_000_000L
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                )
                root.layout(0, 0, widthPx, heightPx)
                layoutComposition(root)
            }
        }

        // Compose defers relayout of an already laid-out view to its next draw pass, which never comes here.
        private fun layoutComposition(view: View) {
            if (view is RootForTest) view.measureAndLayoutForTest()
            if (view is ViewGroup) for (i in 0 until view.childCount) layoutComposition(view.getChildAt(i))
        }

        fun close() {
            recomposer.cancel()
            scope.cancel()
        }
    }

    private fun clickSemanticsNode(node: SemanticsNode): Boolean {
        var cur: SemanticsNode? = node
        while (cur != null) {
            val action = cur.config.getOrNull(SemanticsActions.OnClick)?.action
            if (action != null) {
                return action.invoke()
            }
            cur = cur.parent
        }
        return false
    }

    private fun measureLayoutAndIdle(decor: View, widthPx: Int, heightPx: Int) {
        repeat(4) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
            )
            decor.layout(0, 0, widthPx, heightPx)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xhdpi")
    fun verifyNoticesRaisedAfterFirstFrameStayVisibleAndInfoNoticesExpire() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val rt = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, locateFixture(), appearanceMode = AppearanceMode.LIGHT)
            rt.setStatus(null)
            val decor = activity.window.decorView
            val driver = CompositionDriver(decor, 824, 1830)
            activity.setContent { CloudTuneRootApp(viewModel = CloudTuneViewModel(runtime = rt)) }
            driver.advance(100)

            rt.setStatus("网络不可用", StatusKind.ERROR)
            driver.advance(1_000)
            val nodes = findSemanticsNodes(decor)
            val banner = requireNotNull(findNodeByExactText(nodes, "网络不可用")).boundsInRoot
            val header = requireNotNull(findNodeByExactText(nodes, "曲库")).boundsInRoot
            assertTrue("Notice must sit fully below the header, bounds=$banner header=$header", banner.top >= header.bottom && banner.height > 0f)
            driver.advance(6_000)
            assertNotNull("Error notices stay until dismissed", findNodeByExactText(findSemanticsNodes(decor), "网络不可用"))

            rt.setStatus("已加入待播队列", StatusKind.INFO)
            driver.advance(1_000)
            assertNotNull(findNodeByExactText(findSemanticsNodes(decor), "已加入待播队列"))
            driver.advance(4_000)
            assertNull("Info notices must clear themselves", rt.statusMessage)
            driver.close()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xhdpi")
    fun verifyVideoControlsHideDuringPlaybackAndReturnOnTap() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val rt = CloudTuneAppRuntime.fixture(SnapshotScene.VIDEO, locateFixture(), appearanceMode = AppearanceMode.LIGHT)
            rt.activeVideoUrl = "http://127.0.0.1:18080/live-concert.mp4"
            val decor = activity.window.decorView
            val driver = CompositionDriver(decor, 824, 1830)
            activity.setContent { CloudTuneRootApp(viewModel = CloudTuneViewModel(runtime = rt)) }
            fun controlsShown() = findNodeByContentDescription(findSemanticsNodes(decor), "关闭视频") != null

            driver.advance(5_000)
            assertTrue("Controls stay while paused", controlsShown())

            rt.isVideoPlaying = true
            driver.advance(4_000)
            assertFalse("Controls hide after three seconds of playback", controlsShown())

            val tapTarget = findSemanticsNodes(decor).first {
                it.config.getOrNull(SemanticsActions.OnClick)?.label == "显示控制栏"
            }
            assertTrue(clickSemanticsNode(tapTarget))
            driver.advance(500)
            assertTrue("A tap brings the controls back", controlsShown())
            driver.close()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xhdpi")
    fun verifyScrollPositionsSurviveTabSwitchesAndFoldersStartAtTheTop() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val rt = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, locateFixture(), appearanceMode = AppearanceMode.LIGHT)
            rt.tracks = List(60) { TrackSummary("lib-$it", "Library $it.flac", "Music", 1024L, title = "Library $it") }
            fun folder(id: String?) = BrowserPaneState(
                breadcrumbs = listOfNotNull(BreadcrumbItem.ROOT, id?.let { BreadcrumbItem(it, it) }),
                payload = FolderBrowsePayload(
                    currentFolderId = id ?: "-11",
                    currentFolderName = id ?: "root",
                    parentFolderId = null,
                    isRoot = id == null,
                    folders = List(60) { RemoteFolder("${id ?: "root"}-$it", "Folder ${id ?: "root"} $it") },
                    audioFiles = emptyList(),
                    videoFiles = emptyList(),
                    otherFiles = emptyList()
                )
            )
            rt.cloudBrowser = folder(null)
            val decor = activity.window.decorView
            val driver = CompositionDriver(decor, 824, 1830)
            activity.setContent { CloudTuneRootApp(viewModel = CloudTuneViewModel(runtime = rt)) }
            driver.advance(100)
            fun shows(text: String) = findNodeByExactText(findSemanticsNodes(decor), text) != null
            fun scrollPageTo(index: Int) {
                val page = findSemanticsNodes(decor).last {
                    it.config.getOrNull(SemanticsActions.ScrollToIndex) != null && it.boundsInRoot.height > 600f
                }
                page.config[SemanticsActions.ScrollToIndex].action!!.invoke(index)
                driver.advance(100)
            }

            scrollPageTo(40)
            assertTrue(shows("Library 40"))
            rt.activeModule = ModuleTab.CLOUD
            driver.advance(100)
            scrollPageTo(40)
            assertTrue(shows("Folder root 42"))

            rt.cloudBrowser = folder("child")
            driver.advance(100)
            assertTrue("A newly opened folder starts at the top", shows("Folder child 0"))
            rt.cloudBrowser = folder(null)
            driver.advance(100)
            assertTrue("Going back returns to where the parent folder was left", shows("Folder root 42"))

            rt.activeModule = ModuleTab.MUSIC
            driver.advance(100)
            assertTrue("The library keeps its position across tab switches", shows("Library 40"))
            driver.close()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xxhdpi")
    fun verifyAboutDiagnosticsUpdateLoginFooterAndNowPlayingRetrySnapshots() {
        val fixture = locateFixture()
        val writeSnapshots = System.getenv("CLOUDTUNE_RENDER_SNAPSHOTS") == "1"
        val phoneWidth = 1080
        val phoneHeight = 2400

        // Seed representative sanitized diagnostic entries
        fun seedDiagFixture() {
            com.gosu.cloudtune.core.CloudTuneDiagLog.clear()
            com.gosu.cloudtune.core.CloudTuneDiagLog.record(
                level = com.gosu.cloudtune.core.CloudTuneDiagLog.Level.INFO,
                stage = "network",
                reasonCode = "HANDOFF",
                networkEpoch = 2L,
                transport = "cellular"
            )
            com.gosu.cloudtune.core.CloudTuneDiagLog.record(
                level = com.gosu.cloudtune.core.CloudTuneDiagLog.Level.WARN,
                stage = "upstream",
                urlForHost = "https://cdn-edge01.cloud.189.cn/download/secret.flac?sig=xyz%2B1",
                redirectCount = 1,
                httpStatus = 403,
                reasonCode = "HTTP_403"
            )
            com.gosu.cloudtune.core.CloudTuneDiagLog.record(
                level = com.gosu.cloudtune.core.CloudTuneDiagLog.Level.ERROR,
                stage = "playback",
                httpStatus = 503,
                errorCodeName = "ERROR_CODE_IO_UNSPECIFIED",
                reasonCode = "HTTP_503",
                attempt = 1,
                networkEpoch = 2L,
                transport = "cellular",
                fileExt = ".flac"
            )
        }
        seedDiagFixture()

        for ((themeName, themeMode, expectDark) in listOf(
            Triple("light", AppearanceMode.LIGHT, false),
            Triple("dark", AppearanceMode.DARK, true)
        )) {
            val phoneDir = File("build/outputs/snapshots/phone/$themeName").apply { mkdirs() }

            // === 1) Settings scrolled to 关于与诊断 + UpdateAvailable/UpToDate/Failed + DiagnosticLogDialog ===
            val settingsController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val settingsClock = BroadcastFrameClock()
            val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + settingsClock)
            val settingsRecomposer = Recomposer(settingsScope.coroutineContext)
            settingsScope.launch { settingsRecomposer.runRecomposeAndApplyChanges() }
            try {
                ShadowDialog.reset()
                val activity = settingsController.get()
                val decor = activity.window.decorView
                decor.compositionContext = settingsRecomposer
                val rt = CloudTuneAppRuntime.fixture(SnapshotScene.SETTINGS, fixture, appearanceMode = themeMode)
                rt.refreshDiagLogs()
                assertTrue("appVersionName must be populated from BuildConfig", rt.appVersionName.isNotBlank())
                assertTrue("appVersionCode must be > 0", rt.appVersionCode > 0)
                rt.updateCheckState = com.gosu.cloudtune.core.UpdateCheckState.UpdateAvailable(
                    currentVersion = rt.appVersionName,
                    latestVersion = "1.6.0",
                    releasePageUrl = "https://github.com/lich13/cloudtune/releases/tag/v1.6.0",
                    downloadUrl = "https://github.com/lich13/cloudtune/releases/download/v1.6.0/CloudTune_1.6.0_arm64-v8a.apk",
                    apkAssetName = "CloudTune_1.6.0_arm64-v8a.apk",
                    apkSizeBytes = 15_400_000L
                )
                val vm = CloudTuneViewModel(runtime = rt)
                activity.setContent { CloudTuneRootApp(viewModel = vm) }
                var frameNanos = 1_000_000_000L
                fun pumpSettings(targetView: View, frames: Int = 4) {
                    repeat(frames) {
                        Snapshot.sendApplyNotifications()
                        settingsClock.sendFrame(frameNanos)
                        frameNanos += 16_000_000L
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        targetView.measure(
                            View.MeasureSpec.makeMeasureSpec(phoneWidth, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(phoneHeight, View.MeasureSpec.EXACTLY)
                        )
                        targetView.layout(0, 0, phoneWidth, phoneHeight)
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                }
                pumpSettings(decor, 4)

                // Deterministically scroll Settings LazyColumn to bottom item (关于与诊断)
                val scrollNode = findSemanticsNodes(decor).firstOrNull {
                    it.config.getOrNull(SemanticsActions.ScrollToIndex) != null
                }
                assertNotNull("Settings LazyColumn must expose ScrollToIndex", scrollNode)
                scrollNode!!.config.getOrNull(SemanticsActions.ScrollToIndex)!!.action!!.invoke(3)
                pumpSettings(decor, 6)

                val nodes = findSemanticsNodes(decor)
                assertNotNull(
                    "关于与诊断 heading must be visible; visible=${nodes.flatMap { it.allTexts() }}",
                    findNodeByExactText(nodes, "关于与诊断")
                )
                assertNotNull(
                    "Version line must match BuildConfig",
                    findNodeByExactText(nodes, "版本：v${rt.appVersionName} (${rt.appVersionCode})")
                )
                assertNotNull("检查更新 button must be visible", findNodeByExactText(nodes, "检查更新"))
                val viewLogsBtn = findNodeByExactText(nodes, "查看日志")
                assertNotNull("查看日志 button must be visible", viewLogsBtn)
                assertNotNull("前往下载 button must be visible in UpdateAvailable", findNodeByExactText(nodes, "前往下载"))
                assertNotNull("打开 Releases 页面 button must be visible", findNodeByExactText(nodes, "打开 Releases 页面"))

                val settingsBmp = Bitmap.createBitmap(phoneWidth, phoneHeight, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(settingsBmp))
                if (writeSnapshots) {
                    FileOutputStream(File(phoneDir, "13-settings-about-diagnostics.png")).use {
                        settingsBmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
                assertBitmapContrastAndLuminance(settingsBmp, "settings-about-$themeName", expectDark)
                settingsBmp.recycle()

                // Verify UpToDate and Failed states render cleanly
                rt.updateCheckState = com.gosu.cloudtune.core.UpdateCheckState.UpToDate(
                    currentVersion = rt.appVersionName,
                    latestVersion = rt.appVersionName,
                    releasePageUrl = com.gosu.cloudtune.core.AppUpdateChecker.RELEASES_FALLBACK_URL
                )
                pumpSettings(decor, 4)
                assertNotNull(
                    "UpToDate status text must render",
                    findNodeByExactText(findSemanticsNodes(decor), "已是最新版本 (v${rt.appVersionName})")
                )

                rt.updateCheckState = com.gosu.cloudtune.core.UpdateCheckState.Failed(
                    reasonCode = "HTTP_403",
                    userMessage = "GitHub 请求受限 (HTTP 403)，请稍后再试或直接打开 Releases 页面"
                )
                pumpSettings(decor, 4)
                assertTrue(
                    "Failed status text must render",
                    findSemanticsNodes(decor).any { n -> n.allTexts().any { it.contains("HTTP 403") } }
                )

                // Open DiagnosticLogDialog via clicking 查看日志
                val liveViewLogsBtn = findNodeByExactText(findSemanticsNodes(decor), "查看日志")
                assertNotNull("查看日志 must still be visible", liveViewLogsBtn)
                assertTrue("查看日志 must be clickable", clickSemanticsNode(liveViewLogsBtn!!))
                pumpSettings(decor, 4)
                val diagDialog = ShadowDialog.getLatestDialog()
                assertNotNull("DiagnosticLogDialog must open when tapping 查看日志", diagDialog)
                val dialogDecor = diagDialog!!.window!!.decorView
                pumpSettings(dialogDecor, 4)

                val dialogNodes = findSemanticsNodes(dialogDecor)
                assertNotNull("Dialog title with count must render", findNodeByExactText(dialogNodes, "诊断日志 (3)"))
                val copyBtn = findNodeByExactText(dialogNodes, "复制日志")
                val shareBtn = findNodeByExactText(dialogNodes, "分享")
                val clearBtn = findNodeByExactText(dialogNodes, "清空")
                assertNotNull("复制日志 button must render", copyBtn)
                assertNotNull("分享 button must render", shareBtn)
                assertNotNull("清空 button must render", clearBtn)
                assertTrue(
                    "Dialog must render sanitized monospace entries",
                    dialogNodes.any { n -> n.allTexts().any { it.contains("stage=upstream") && it.contains("http=403") } }
                )

                val dialogBmp = Bitmap.createBitmap(phoneWidth, phoneHeight, Bitmap.Config.ARGB_8888)
                val dialogCanvas = Canvas(dialogBmp)
                decor.draw(dialogCanvas)
                dialogCanvas.drawColor(android.graphics.Color.argb(if (expectDark) 140 else 52, 0, 0, 0))
                dialogDecor.draw(dialogCanvas)
                if (writeSnapshots) {
                    FileOutputStream(File(phoneDir, "14-diag-log-dialog.png")).use {
                        dialogBmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
                assertBitmapContrastAndLuminance(dialogBmp, "diag-dialog-$themeName", expectDark, minEdges = 120)
                dialogBmp.recycle()

                assertTrue("复制日志 must be clickable", clickSemanticsNode(copyBtn!!))
                pumpSettings(dialogDecor, 4)
                assertNotNull(
                    "Copy feedback must appear",
                    findNodeByExactText(findSemanticsNodes(dialogDecor), "已复制脱敏诊断日志到剪贴板")
                )

                // Live-append 40 new entries while dialog is open: must reset copiedNotice and auto-scroll to latest entry
                for (i in 1..40) {
                    com.gosu.cloudtune.core.CloudTuneDiagLog.record(
                        level = com.gosu.cloudtune.core.CloudTuneDiagLog.Level.INFO,
                        stage = "prep",
                        op = "prep_start",
                        mode = "stream",
                        gen = if (i == 40) 99 else i,
                        attempt = i
                    )
                }
                rt.refreshDiagLogs()
                repeat(6) {
                    Snapshot.sendApplyNotifications()
                    settingsClock.sendFrame(frameNanos)
                    frameNanos += 16_000_000L
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                }
                val liveNodes = findSemanticsNodes(dialogDecor)
                assertNotNull("Dialog title must update to live count 43", findNodeByExactText(liveNodes, "诊断日志 (43)"))
                assertNull(
                    "copiedNotice must reset to false when new diagnostic entries arrive",
                    findNodeByExactText(liveNodes, "已复制脱敏诊断日志到剪贴板")
                )
                assertTrue(
                    "LazyColumn must auto-scroll to latest appended entry (gen=99 attempt=40)",
                    liveNodes.any { n -> n.allTexts().any { it.contains("gen=99") && it.contains("attempt=40") } }
                )

                findSemanticsNodes(dialogDecor).last { it.config.contains(SemanticsActions.ScrollToIndex) }
                    .config[SemanticsActions.ScrollToIndex].action!!.invoke(0)
                pumpSettings(dialogDecor, 4)
                com.gosu.cloudtune.core.CloudTuneDiagLog.record(
                    level = com.gosu.cloudtune.core.CloudTuneDiagLog.Level.INFO,
                    stage = "prep"
                )
                rt.refreshDiagLogs()
                pumpSettings(dialogDecor, 4)
                val readingNodes = findSemanticsNodes(dialogDecor)
                assertNotNull(findNodeByExactText(readingNodes, "诊断日志 (44)"))
                assertTrue(
                    "New entries must not pull a reader who scrolled up back to the end",
                    readingNodes.any { n -> n.allTexts().any { it.contains("reason=HANDOFF") } }
                )
                diagDialog.dismiss()
                rt.scope.cancel()
            } finally {
                settingsRecomposer.cancel()
                settingsScope.cancel()
                settingsController.pause().stop().destroy()
                seedDiagFixture()
            }

            // === 2) Login screen footer entry (vX.Y.Z · 诊断日志 · 检查更新) ===
            val loginController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            try {
                val activity = loginController.get()
                val rt = CloudTuneAppRuntime.fixture(SnapshotScene.AUTH_IDLE, fixture, appearanceMode = themeMode)
                rt.refreshDiagLogs()
                rt.updateCheckState = com.gosu.cloudtune.core.UpdateCheckState.UpdateAvailable(
                    currentVersion = rt.appVersionName,
                    latestVersion = "1.6.0",
                    releasePageUrl = "https://github.com/lich13/cloudtune/releases/tag/v1.6.0",
                    downloadUrl = "https://github.com/lich13/cloudtune/releases/download/v1.6.0/CloudTune_1.6.0_arm64-v8a.apk",
                    apkAssetName = "CloudTune_1.6.0_arm64-v8a.apk",
                    apkSizeBytes = 15_400_000L
                )
                val vm = CloudTuneViewModel(runtime = rt)
                activity.setContent { CloudTuneRootApp(viewModel = vm) }
                val decor = activity.window.decorView
                measureLayoutAndIdle(decor, phoneWidth, phoneHeight)

                val loginNodes = findSemanticsNodes(decor)
                assertNotNull("Login footer must display version", findNodeByExactText(loginNodes, "v${rt.appVersionName}"))
                assertNotNull("Login footer must display 诊断日志 (3)", findNodeByExactText(loginNodes, "诊断日志 (3)"))
                assertNotNull("Login footer must display 检查更新", findNodeByExactText(loginNodes, "检查更新"))
                assertNotNull("Login screen must show 前往下载 when UpdateAvailable", findNodeByExactText(loginNodes, "前往下载"))

                val loginBmp = Bitmap.createBitmap(phoneWidth, phoneHeight, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(loginBmp))
                if (writeSnapshots) {
                    FileOutputStream(File(phoneDir, "15-login-about-update.png")).use {
                        loginBmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
                assertBitmapContrastAndLuminance(loginBmp, "login-about-$themeName", expectDark)
                loginBmp.recycle()
            } finally {
                loginController.pause().stop().destroy()
            }

            // === 3) NowPlayingFullSheetContent + TabletNowPlayingQueuePane in BUFFERING_RETRY with StatusNoticeBanner ===
            val retryBannerText = "播放波动，正在重试《Waltz for Debby》[HTTP 503]"
            val npController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val npClock = BroadcastFrameClock()
            val npScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + npClock)
            val npRecomposer = Recomposer(npScope.coroutineContext)
            npScope.launch { npRecomposer.runRecomposeAndApplyChanges() }
            try {
                val activity = npController.get()
                val decor = activity.window.decorView
                decor.compositionContext = npRecomposer
                val rt = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture, appearanceMode = themeMode)
                rt.recoveryState = com.gosu.cloudtune.core.PlaybackRecoveryState.BUFFERING_RETRY
                rt.isPlaying = false
                rt.setStatus(retryBannerText, StatusKind.INFO)
                activity.setContent {
                    CloudTuneTheme(darkTheme = expectDark, dynamicColor = false) {
                        NowPlayingFullSheetContent(runtime = rt, applySystemInsets = false, onCollapse = {})
                    }
                }
                var npFrameNanos = 1_000_000_000L
                repeat(4) {
                    Snapshot.sendApplyNotifications()
                    npClock.sendFrame(npFrameNanos)
                    npFrameNanos += 16_000_000L
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec(phoneWidth, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(phoneHeight, View.MeasureSpec.EXACTLY)
                    )
                    decor.layout(0, 0, phoneWidth, phoneHeight)
                }

                val npNodes = findSemanticsNodes(decor)
                assertNotNull(
                    "NowPlayingFullSheetContent must render StatusNoticeBanner in BUFFERING_RETRY",
                    findNodeByExactText(npNodes, retryBannerText)
                )
                val npBmp = Bitmap.createBitmap(phoneWidth, phoneHeight, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(npBmp))
                if (writeSnapshots) {
                    FileOutputStream(File(phoneDir, "16-now-playing-retry.png")).use {
                        npBmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
                assertBitmapContrastAndLuminance(npBmp, "now-playing-retry-$themeName", expectDark)
                npBmp.recycle()
                rt.scope.cancel()
            } finally {
                npRecomposer.cancel()
                npScope.cancel()
                npController.pause().stop().destroy()
            }
        }
        com.gosu.cloudtune.core.CloudTuneDiagLog.clear()
    }

    @Test
    @Config(qualifiers = "w1024dp-h768dp-mdpi")
    fun verifyTabletNowPlayingRetrySnapshots() {
        val fixture = locateFixture()
        val writeSnapshots = System.getenv("CLOUDTUNE_RENDER_SNAPSHOTS") == "1"
        val tabletWidth = 1024
        val tabletHeight = 768
        val retryBannerText = "播放波动，正在重试《Waltz for Debby》[HTTP 503]"

        for ((themeName, themeMode, expectDark) in listOf(
            Triple("light", AppearanceMode.LIGHT, false),
            Triple("dark", AppearanceMode.DARK, true)
        )) {
            val tabletDir = File("build/outputs/snapshots/tablet/$themeName").apply { mkdirs() }
            val tabController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val tabClock = BroadcastFrameClock()
            val tabScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + tabClock)
            val tabRecomposer = Recomposer(tabScope.coroutineContext)
            tabScope.launch { tabRecomposer.runRecomposeAndApplyChanges() }
            try {
                val activity = tabController.get()
                val decor = activity.window.decorView
                decor.compositionContext = tabRecomposer
                val rt = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture, appearanceMode = themeMode)
                rt.recoveryState = com.gosu.cloudtune.core.PlaybackRecoveryState.BUFFERING_RETRY
                rt.isPlaying = false
                rt.setStatus(retryBannerText, StatusKind.INFO)
                val vm = CloudTuneViewModel(runtime = rt)
                activity.setContent { CloudTuneRootApp(viewModel = vm) }
                var tabFrameNanos = 1_000_000_000L
                repeat(4) {
                    Snapshot.sendApplyNotifications()
                    tabClock.sendFrame(tabFrameNanos)
                    tabFrameNanos += 16_000_000L
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec(tabletWidth, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(tabletHeight, View.MeasureSpec.EXACTLY)
                    )
                    decor.layout(0, 0, tabletWidth, tabletHeight)
                }

                val tabNodes = findSemanticsNodes(decor)
                assertEquals(
                    "Tablet workspace must render exactly one StatusNoticeBanner in BUFFERING_RETRY",
                    1,
                    tabNodes.count { n -> n.allTexts().any { it == retryBannerText } }
                )
                val tabBmp = Bitmap.createBitmap(tabletWidth, tabletHeight, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(tabBmp))
                if (writeSnapshots) {
                    FileOutputStream(File(tabletDir, "16-tablet-now-playing-retry.png")).use {
                        tabBmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
                assertBitmapContrastAndLuminance(tabBmp, "tablet-now-playing-retry-$themeName", expectDark)
                tabBmp.recycle()
                rt.scope.cancel()
            } finally {
                tabRecomposer.cancel()
                tabScope.cancel()
                tabController.pause().stop().destroy()
            }
        }
    }
}
