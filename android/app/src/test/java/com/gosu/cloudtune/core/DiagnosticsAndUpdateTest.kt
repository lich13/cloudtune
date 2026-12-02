package com.gosu.cloudtune.core

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsAndUpdateTest {

    @Test
    fun verifyDiagLogRingBufferCapConcurrencyAndStrictRedaction() {
        CloudTuneDiagLog.clear()

        // 1) Strict URI / token / hash / filename / query signature / raw exception redaction
        val cloudtuneUri = "cloudtune://stream/acctHashSecret999/tokSecret888/Private%20Track%20Name.flac"
        val loopbackUri = "http://127.0.0.1:48921/stream/tokLoopback777/My%20Secret%20Song.m4a?sig=topSecretSig%2B123"
        val cdnUri = "https://cdn-edge01.cloud.189.cn:8443/download/secretPath/Track.flac?Expires=1893456000&Signature=SecretSigXYZ%2B%3D&accessToken=tokXYZ"

        val e1 = CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.WARN,
            stage = "playback",
            urlForHost = cloudtuneUri,
            reasonCode = CloudTuneDiagLog.classifyThrowableReason(
                IOException("failed opening $cloudtuneUri with token=secretToken123 /Users/private/secret.flac")
            ),
            fileExt = CloudTuneDiagLog.safeFileExt("Private Track Name.flac")
        )
        val e2 = CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.WARN,
            stage = "proxy",
            urlForHost = loopbackUri,
            httpStatus = 502,
            reasonCode = "UPSTREAM_HTTP_403",
            fileExt = CloudTuneDiagLog.safeFileExt("My Secret Song.m4a")
        )
        val e3 = CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.ERROR,
            stage = "upstream",
            urlForHost = cdnUri,
            redirectCount = 2,
            httpStatus = 403,
            reasonCode = "HTTP_403",
            networkEpoch = 5L,
            transport = "wifi"
        )
        // Attempt to inject raw secrets, bare hex account hashes, or opaque alphanumeric tokens -> rejected by allowlist
        val bareHash = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val bareToken = "TokOpaqueSession9876543210ABCDEF"
        val e4 = CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.ERROR,
            stage = "bad stage/secret?a=1",
            hostCategoryOverride = "http://evil.invalid/token=123",
            reasonCode = "raw exception text with spaces and /secret/path?sig=abc"
        )
        val e5 = CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.WARN,
            stage = bareHash,
            hostCategoryOverride = bareHash,
            errorCodeName = bareToken,
            reasonCode = bareToken,
            transport = bareHash
        )

        assertEquals("local-stream", e1.hostCategory)
        assertEquals(".flac", e1.fileExt)
        assertEquals("IO_ERROR", e1.reasonCode)

        assertEquals("loopback", e2.hostCategory)
        assertEquals(".m4a", e2.fileExt)

        assertEquals("cdn-edge01.cloud.189.cn", e3.hostCategory)
        assertEquals(2, e3.redirectCount)
        assertEquals(403, e3.httpStatus)

        assertEquals("general", e4.stage)
        assertNull(e4.hostCategory)
        assertNull(e4.reasonCode)

        assertEquals("general", e5.stage)
        assertNull(e5.hostCategory)
        assertNull(e5.errorCodeName)
        assertNull(e5.reasonCode)
        assertNull(e5.transport)

        val export = CloudTuneDiagLog.formatExportText(
            versionName = "1.5.1",
            versionCode = 10501,
            androidApi = 35,
            abi = "arm64-v8a"
        )
        assertTrue(export.contains("Version: v1.5.1 (10501)"))
        assertTrue(export.contains("Android API: 35 | ABI: arm64-v8a"))
        assertTrue(export.contains("host=local-stream"))
        assertTrue(export.contains("host=loopback"))
        assertTrue(export.contains("host=cdn-edge01.cloud.189.cn"))

        val forbiddenFragments = listOf(
            bareHash,
            bareToken,
            "acctHashSecret999",
            "tokSecret888",
            "Private",
            "48921",
            "tokLoopback777",
            "My Secret",
            "topSecretSig",
            "secretPath",
            "SecretSigXYZ",
            "accessToken",
            "tokXYZ",
            "secretToken123",
            "/Users/private",
            "evil.invalid"
        )
        for (secret in forbiddenFragments) {
            assertFalse("Sanitized diagnostics MUST NEVER contain '$secret'", export.contains(secret))
        }

        // 2) Concurrent writers & ring buffer cap (MAX_ENTRIES = 400)
        assertEquals(400, CloudTuneDiagLog.MAX_ENTRIES)
        CloudTuneDiagLog.clear()
        val threads = 6
        val perThread = 80 // 480 total > 400 cap
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        try {
            for (t in 0 until threads) {
                pool.execute {
                    try {
                        for (i in 0 until perThread) {
                            CloudTuneDiagLog.record(
                                level = CloudTuneDiagLog.Level.INFO,
                                stage = "stress",
                                attempt = i,
                                networkEpoch = t.toLong()
                            )
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue("Concurrent diag writers must finish promptly", latch.await(10L, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        val snap = CloudTuneDiagLog.snapshot()
        assertEquals(CloudTuneDiagLog.MAX_ENTRIES, snap.size)
        // Monotonic IDs preserved
        for (i in 1 until snap.size) {
            assertTrue(snap[i].id > snap[i - 1].id)
        }
        CloudTuneDiagLog.clear()
        assertTrue(CloudTuneDiagLog.snapshot().isEmpty())
    }

    @Test
    fun verifySemVerComparisonReleaseParsingAndGithubUrlValidation() {
        // 1) SemVer parsing & comparison
        assertEquals(SemVer(1, 5, 1), SemVer.parse("v1.5.1"))
        assertEquals(SemVer(1, 5, 1), SemVer.parse("1.5.1+build.42"))
        assertEquals(SemVer(1, 5, 1, listOf("rc", "1")), SemVer.parse("v1.5.1-rc.1"))
        assertNull(SemVer.parse(""))
        assertNull(SemVer.parse("1.5"))
        assertNull(SemVer.parse("v1.5.x"))
        assertNull(SemVer.parse("1.5.1-"))

        assertTrue(AppUpdateChecker.isNewerVersion("v1.5.1", "1.5.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("2.0.0", "1.9.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("1.5.1", "1.5.1-rc.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("1.5.1-rc.2", "1.5.1-rc.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.5.1", "1.5.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.5.0", "1.5.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.5.1-beta.1", "1.5.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("invalid", "1.5.0"))

        // 2) Strict HTTPS GitHub URL validation
        assertEquals(
            "https://github.com/lich13/cloudtune/releases/tag/v1.5.1",
            AppUpdateChecker.validateSafeGithubReleaseUrl("https://github.com/lich13/cloudtune/releases/tag/v1.5.1")
        )
        assertEquals(
            "https://github.com/lich13/cloudtune/releases/download/v1.5.1/CloudTune_1.5.1_arm64-v8a.apk",
            AppUpdateChecker.validateSafeGithubReleaseUrl("https://github.com/lich13/cloudtune/releases/download/v1.5.1/CloudTune_1.5.1_arm64-v8a.apk")
        )
        assertEquals(
            "https://objects.githubusercontent.com/github-production-release-asset/12345",
            AppUpdateChecker.validateSafeGithubReleaseUrl("https://objects.githubusercontent.com/github-production-release-asset/12345")
        )
        assertEquals(
            "https://release-assets.githubusercontent.com/github-production-release-asset/999",
            AppUpdateChecker.validateSafeGithubReleaseUrl("https://release-assets.githubusercontent.com/github-production-release-asset/999")
        )

        val rejectedUrls = listOf(
            null,
            "",
            "http://github.com/lich13/cloudtune/releases/tag/v1.5.1", // HTTP downgrade
            "https://github.com/otheruser/cloudtune/releases/tag/v1.5.1", // foreign owner
            "https://github.com/lich13/otherrepo/releases/tag/v1.5.1", // foreign repo
            "https://github.com/lich13/cloudtune/../../evil/repo/releases", // path traversal
            "https://evil.example.invalid/lich13/cloudtune/releases/v1.5.1.apk", // non-GitHub host
            "https://user:pass@github.com/lich13/cloudtune/releases", // userinfo smuggling
            "https://github.com:8443/lich13/cloudtune/releases", // non-443 port
            "https://objects.githubusercontent.com/", // empty path
            "javascript:alert(1)"
        )
        for (bad in rejectedUrls) {
            assertEquals(
                "Unsafe URL '$bad' must fall back to canonical Releases page",
                AppUpdateChecker.RELEASES_FALLBACK_URL,
                AppUpdateChecker.validateSafeGithubReleaseUrl(bad)
            )
        }

        // 3) GitHub Releases JSON parsing & arm64-v8a APK matching
        val releaseJson = """
            {
              "tag_name": "v1.6.0",
              "html_url": "https://github.com/lich13/cloudtune/releases/tag/v1.6.0",
              "assets": [
                {
                  "name": "CloudTune_1.6.0_macOS.dmg",
                  "size": 12000000,
                  "browser_download_url": "https://github.com/lich13/cloudtune/releases/download/v1.6.0/CloudTune_1.6.0_macOS.dmg"
                },
                {
                  "name": "CloudTune_1.6.0_universal.apk",
                  "size": 19000000,
                  "browser_download_url": "https://github.com/lich13/cloudtune/releases/download/v1.6.0/CloudTune_1.6.0_universal.apk"
                },
                {
                  "name": "CloudTune_1.6.0_arm64-v8a.apk",
                  "size": 15400000,
                  "browser_download_url": "https://github.com/lich13/cloudtune/releases/download/v1.6.0/CloudTune_1.6.0_arm64-v8a.apk"
                }
              ]
            }
        """.trimIndent()
        val parsed = AppUpdateChecker.parseLatestReleaseJson(releaseJson)
        assertNotNull(parsed)
        assertEquals("1.6.0", parsed!!.normalizedVersion)
        assertEquals("CloudTune_1.6.0_arm64-v8a.apk", parsed.apkAssetName)
        assertEquals(15_400_000L, parsed.apkSizeBytes)
        assertEquals(
            "https://github.com/lich13/cloudtune/releases/download/v1.6.0/CloudTune_1.6.0_arm64-v8a.apk",
            parsed.apkDownloadUrl
        )

        // Malicious asset URL inside release JSON is skipped (not selected), falling back to Releases page when no valid APK exists
        val hijackedJson = """
            {
              "tag_name": "v1.6.1",
              "html_url": "http://evil.example.invalid/phish",
              "assets": [
                {
                  "name": "CloudTune_1.6.1_arm64-v8a.apk",
                  "size": 1000,
                  "browser_download_url": "https://evil.example.invalid/malware.apk"
                }
              ]
            }
        """.trimIndent()
        val parsedHijacked = AppUpdateChecker.parseLatestReleaseJson(hijackedJson)
        assertNotNull(parsedHijacked)
        assertEquals(AppUpdateChecker.RELEASES_FALLBACK_URL, parsedHijacked!!.releasePageUrl)
        assertNull("Invalid APK asset must be skipped rather than returning a fake fallback asset", parsedHijacked.apkDownloadUrl)
        assertNull(parsedHijacked.apkAssetName)

        // Invalid arm64-v8a asset MUST NOT outrank a valid universal APK
        val mixedAssetsJson = """
            {
              "tag_name": "v1.6.2",
              "html_url": "https://github.com/lich13/cloudtune/releases/tag/v1.6.2",
              "assets": [
                {
                  "name": "CloudTune_1.6.2_arm64-v8a.apk",
                  "size": 1000,
                  "browser_download_url": "http://github.com/lich13/cloudtune/releases/download/v1.6.2/CloudTune_1.6.2_arm64-v8a.apk"
                },
                {
                  "name": "CloudTune_1.6.2_universal.apk",
                  "size": 18500000,
                  "browser_download_url": "https://github.com/lich13/cloudtune/releases/download/v1.6.2/CloudTune_1.6.2_universal.apk"
                }
              ]
            }
        """.trimIndent()
        val parsedMixed = AppUpdateChecker.parseLatestReleaseJson(mixedAssetsJson)
        assertNotNull(parsedMixed)
        assertEquals("CloudTune_1.6.2_universal.apk", parsedMixed!!.apkAssetName)
        assertEquals(
            "https://github.com/lich13/cloudtune/releases/download/v1.6.2/CloudTune_1.6.2_universal.apk",
            parsedMixed.apkDownloadUrl
        )
    }

    @Test
    fun verifyManualUpdateCheckLiveHttpOutcomesAndRedirectBlocking() = runBlocking {
        var mode = 0
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val thread = Thread {
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    runCatching {
                        sock.use { s ->
                            val r = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            while (true) {
                                val line = r.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val resp = when (mode) {
                                0 -> {
                                    val body = """{"tag_name":"v1.6.0","html_url":"https://github.com/lich13/cloudtune/releases/tag/v1.6.0","assets":[{"name":"CloudTune_1.6.0_arm64-v8a.apk","size":14000000,"browser_download_url":"https://github.com/lich13/cloudtune/releases/download/v1.6.0/CloudTune_1.6.0_arm64-v8a.apk"}]}"""
                                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                                }
                                1 -> {
                                    val body = """{"tag_name":"v1.5.1","html_url":"https://github.com/lich13/cloudtune/releases/tag/v1.5.1","assets":[]}"""
                                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                                }
                                2 -> "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:${server.localPort}/redirected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                else -> "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            }
                            s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                            s.getOutputStream().flush()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val client: OkHttpClient = CloudTuneHttp.updateCheckClient
            val url = "http://127.0.0.1:${server.localPort}/repos/lich13/cloudtune/releases/latest"

            mode = 0
            val avail = AppUpdateChecker.checkLatestRelease("1.5.1", client = client, apiUrl = url)
            assertTrue("Expected UpdateAvailable, got $avail", avail is UpdateCheckState.UpdateAvailable)
            assertEquals("1.6.0", (avail as UpdateCheckState.UpdateAvailable).latestVersion)
            assertEquals("CloudTune_1.6.0_arm64-v8a.apk", avail.apkAssetName)

            mode = 1
            val upToDate = AppUpdateChecker.checkLatestRelease("1.5.1", client = client, apiUrl = url)
            assertTrue("Expected UpToDate, got $upToDate", upToDate is UpdateCheckState.UpToDate)
            assertEquals("1.5.1", (upToDate as UpdateCheckState.UpToDate).latestVersion)

            // Redirects MUST be disabled on updateCheckClient
            mode = 2
            val redir = AppUpdateChecker.checkLatestRelease("1.5.1", client = client, apiUrl = url)
            assertTrue("302 redirect must not be followed, got $redir", redir is UpdateCheckState.Failed)
            assertEquals("HTTP_302", (redir as UpdateCheckState.Failed).reasonCode)

            mode = 3
            val rateLimited = AppUpdateChecker.checkLatestRelease("1.5.1", client = client, apiUrl = url)
            assertTrue("Expected Failed on 403, got $rateLimited", rateLimited is UpdateCheckState.Failed)
            assertEquals("HTTP_403", (rateLimited as UpdateCheckState.Failed).reasonCode)
        }
    }

    private class PrivateSecretTrackNameException(msg: String) : RuntimeException(msg)
    private class PrivateSecretError(msg: String) : Error(msg)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun verifyStructuredDiagnosticsClassificationExceptionChainAndAdversarialRedaction() {
        CloudTuneDiagLog.clear()

        // 1) Wrapper penetration: DataSourceException / PlaybackException / UnexpectedLoaderException
        // (HttpDataSourceException with real android.net.Uri is also verified under Robolectric in MediaAndLyricsTest)
        val dsWrappingSsl = androidx.media3.datasource.DataSourceException(
            javax.net.ssl.SSLHandshakeException("handshake failed"),
            2000
        )
        assertEquals("TLS_ERROR", CloudTuneDiagLog.classifyThrowableReason(dsWrappingSsl))

        val dsWrappingDns = androidx.media3.datasource.DataSourceException(
            java.net.UnknownHostException("cdn.example.invalid"),
            2001
        )
        assertEquals("DNS_ERROR", CloudTuneDiagLog.classifyThrowableReason(dsWrappingDns))

        val pbWrappingTimeout = androidx.media3.common.PlaybackException(
            "Source error",
            androidx.media3.datasource.DataSourceException(java.net.SocketTimeoutException("timed out"), 2000),
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        )
        assertEquals("TIMEOUT", CloudTuneDiagLog.classifyThrowableReason(pbWrappingTimeout))

        val loaderWrappingIllegalArg = androidx.media3.exoplayer.upstream.Loader.UnexpectedLoaderException(
            IllegalArgumentException("bad header token=secret")
        )
        assertEquals("ILLEGAL_ARG", CloudTuneDiagLog.classifyThrowableReason(loaderWrappingIllegalArg))

        // Standalone wrappers without more specific inner cause still fall back cleanly
        assertEquals(
            "DATASOURCE_2000",
            CloudTuneDiagLog.classifyThrowableReason(androidx.media3.datasource.DataSourceException(2000))
        )
        assertEquals(
            "OUT_OF_RANGE",
            CloudTuneDiagLog.classifyThrowableReason(
                androidx.media3.datasource.DataSourceException(
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                )
            )
        )
        assertEquals(
            "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            CloudTuneDiagLog.classifyThrowableReason(
                androidx.media3.common.PlaybackException(
                    "net fail",
                    null,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                )
            )
        )

        // 2) CloudTuneException.reasonCode, ALAC digits + default ALAC_DECODE_ERROR, non-IO & Media3 types
        assertEquals("INVALID_MEDIA_URL", CloudTuneDiagLog.classifyThrowableReason(CloudTuneException("bad", reasonCode = "INVALID_MEDIA_URL")))
        assertEquals("INVALID_HEADER", CloudTuneDiagLog.classifyThrowableReason(CloudTuneException("bad", reasonCode = "INVALID_HEADER")))
        assertEquals("SERVER_CLOSED", CloudTuneDiagLog.classifyThrowableReason(CloudTuneException("closed", reasonCode = "SERVER_CLOSED")))
        assertEquals("EMPTY_DOWNLOAD_URL", CloudTuneDiagLog.classifyThrowableReason(CloudTuneException("empty", reasonCode = "EMPTY_DOWNLOAD_URL")))
        assertEquals("SESSION_EXPIRED", CloudTuneDiagLog.classifyThrowableReason(CloudTuneException("expired", isSessionExpired = true)))
        assertEquals("ALAC_DECODE_ERROR", CloudTuneDiagLog.classifyThrowableReason(com.gosu.cloudtune.media.AlacDecoderException("bad")))
        assertEquals("ALAC_V2_ERR", CloudTuneDiagLog.classifyThrowableReason(com.gosu.cloudtune.media.AlacDecoderException("bad", "ALAC_V2_ERR")))
        assertEquals("ILLEGAL_ARG", CloudTuneDiagLog.classifyThrowableReason(IllegalArgumentException("x")))
        assertEquals("ILLEGAL_STATE", CloudTuneDiagLog.classifyThrowableReason(IllegalStateException("x")))
        assertEquals("SECURITY_ERROR", CloudTuneDiagLog.classifyThrowableReason(SecurityException("x")))
        assertEquals("UNSUPPORTED_OP", CloudTuneDiagLog.classifyThrowableReason(UnsupportedOperationException("x")))
        assertEquals("NULL_POINTER", CloudTuneDiagLog.classifyThrowableReason(NullPointerException("x")))
        assertEquals("INDEX_BOUNDS", CloudTuneDiagLog.classifyThrowableReason(IndexOutOfBoundsException("x")))
        assertEquals("URI_SYNTAX", CloudTuneDiagLog.classifyThrowableReason(java.net.URISyntaxException("x", "y")))
        assertEquals("JSON_PARSE", CloudTuneDiagLog.classifyThrowableReason(org.json.JSONException("x")))
        assertEquals("CRYPTO_ERROR", CloudTuneDiagLog.classifyThrowableReason(java.security.InvalidKeyException("x")))
        assertEquals("BINDER_IPC", CloudTuneDiagLog.classifyThrowableReason(android.os.RemoteException("x")))
        assertEquals(
            "UNHANDLED_AUDIO_FORMAT",
            CloudTuneDiagLog.classifyThrowableReason(
                androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException(
                    androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET
                )
            )
        )
        assertEquals(
            "DECODER_ERROR",
            CloudTuneDiagLog.classifyThrowableReason(
                object : androidx.media3.decoder.DecoderException("dec") {}
            )
        )

        // 3) R8-safe 3-hop exception chain (caps at 3 hops, masks unknown/custom classes, ignores .message)
        val fourHop = IOException(
            "secret outer /Users/a",
            CloudTuneException(
                "secret middle token=123",
                cause = IllegalArgumentException("secret inner", NullPointerException("4th hop"))
            )
        )
        assertEquals(
            "IOException>CloudTuneException>IllegalArgumentException",
            CloudTuneDiagLog.describeExceptionChain(fourHop)
        )
        assertEquals(
            "OtherException",
            CloudTuneDiagLog.describeExceptionChain(PrivateSecretTrackNameException("secret msg"))
        )
        assertEquals(
            "OtherError",
            CloudTuneDiagLog.describeExceptionChain(PrivateSecretError("secret err"))
        )

        // 4) Adversarial redaction: pseudo-sensitive inputs matching ^[A-Za-z0-9._-]+$ MUST all be rejected
        val adversarialSamples = listOf(
            "my_secret_track_01.m4a",
            "token_998877",
            "c2.android.my_secret_track.decoder",
            "audio/my_secret_track",
            "SecretRenderer_01",
            "ErrnoException(SECRET_TOKEN)"
        )
        for (sample in adversarialSamples) {
            val rejected = CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "prep",
                op = sample,
                mode = sample,
                exc = sample,
                renderer = sample,
                mime = sample,
                codec = sample,
                reasonCode = sample
            )
            assertNull("op must reject '$sample'", rejected.op)
            assertNull("mode must reject '$sample'", rejected.mode)
            assertNull("exc must reject '$sample'", rejected.exc)
            assertNull("renderer must reject '$sample'", rejected.renderer)
            assertNull("mime must reject '$sample'", rejected.mime)
            assertNull("codec must reject '$sample'", rejected.codec)
            assertNull("reasonCode must reject '$sample'", rejected.reasonCode)
            assertFalse("formattedLine must never contain '$sample'", rejected.formattedLine.contains(sample))
        }

        // 5) Valid structured fields + UTC Z timestamp + RuntimeSnapshot header
        CloudTuneDiagLog.clear()
        val good = CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.ERROR,
            stage = "playback",
            op = "player_error",
            mode = "stream",
            gen = 7,
            codeNum = 2001,
            errorCodeName = "ERROR_CODE_DECODING_FAILED",
            reasonCode = "DECODER_INIT",
            exc = "ExoPlaybackException>CloudTuneException>IllegalArgumentException",
            renderer = "CloudTuneAlacAudioRenderer",
            mime = "audio/alac",
            codec = "c2.android.aac.decoder",
            durMs = 42L,
            fileExt = ".m4a"
        )
        assertTrue(
            "Timestamp must end with explicit UTC Z, got=${good.formattedLine}",
            Regex("^\\[[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z\\]").containsMatchIn(good.formattedLine)
        )
        assertEquals("player_error", good.op)
        assertEquals("stream", good.mode)
        assertEquals(7, good.gen)
        assertEquals(2001, good.codeNum)
        assertEquals("CloudTuneAlacAudioRenderer", good.renderer)
        assertEquals("audio/alac", good.mime)
        assertEquals("c2.android.aac.decoder", good.codec)
        assertEquals(42L, good.durMs)

        val snap = CloudTuneDiagLog.RuntimeSnapshot(
            isDebugBuild = false,
            playbackMode = PlaybackMode.STREAM_CACHE,
            transport = "wifi",
            networkEpoch = 1L,
            controllerConnected = true,
            rawPlayerBound = true,
            serverState = CloudTuneDiagLog.ServerState.UP,
            recoveryState = PlaybackRecoveryState.IDLE
        )
        assertEquals(
            "Runtime: build=release mode=stream net=wifi(ep=1) ctrl=connected raw=bound srv=up rec=IDLE",
            snap.formatLine()
        )
        val exported = CloudTuneDiagLog.formatExportText(
            versionName = "1.5.2",
            versionCode = 10502,
            androidApi = 37,
            abi = "arm64-v8a",
            runtimeSnapshot = snap
        )
        assertTrue(exported.contains("Runtime: build=release mode=stream net=wifi(ep=1) ctrl=connected raw=bound srv=up rec=IDLE"))
        assertTrue(exported.contains("op=player_error"))
        assertTrue(exported.contains("renderer=CloudTuneAlacAudioRenderer"))
        assertTrue(exported.contains("mime=audio/alac"))
        assertTrue(exported.contains("codec=c2.android.aac.decoder"))
        assertTrue(exported.contains("durMs=42"))
        assertTrue(exported.contains("gen=7"))
        assertTrue(exported.contains("codeNum=2001"))

        // 6) Regression: 2-hop cause cycles (A -> B -> A) must NOT emit duplicate hop A>B>A
        class CyclicThrowable(private var nextCause: Throwable? = null) : IOException("secret cycle") {
            fun link(t: Throwable) { nextCause = t }
            override val cause: Throwable? get() = nextCause
        }
        class CyclicState(private val nextCause: Throwable) : IllegalStateException("secret state") {
            override val cause: Throwable get() = nextCause
        }
        val cycA = CyclicThrowable()
        val cycB = CyclicState(cycA)
        cycA.link(cycB)
        assertEquals("IOException>IllegalStateException", CloudTuneDiagLog.describeExceptionChain(cycA))
        assertEquals("ILLEGAL_STATE", CloudTuneDiagLog.classifyThrowableReason(cycA))
        assertNull(CloudTuneDiagLog.extractHttpStatus(cycA))
        assertFalse(CloudTuneDiagLog.isAuthExpiredCause(cycA))
        assertFalse(RecoveryRetryPolicy.isTerminalNonRetryableError(cycA))

        // 7) Regression: stdlib exception subclasses retain parent stdlib type (not OtherException) while private RuntimeException subclasses remain OtherException
        assertEquals(
            "IllegalArgumentException",
            CloudTuneDiagLog.describeExceptionChain(java.util.regex.PatternSyntaxException("bad", "[", 0))
        )
        assertEquals(
            "UnsupportedOperationException",
            CloudTuneDiagLog.describeExceptionChain(java.nio.file.ReadOnlyFileSystemException())
        )
        assertEquals(
            "IllegalStateException",
            CloudTuneDiagLog.describeExceptionChain(object : IllegalStateException("hidden api 37 fgs error") {})
        )
        assertEquals(
            "OtherException",
            CloudTuneDiagLog.describeExceptionChain(PrivateSecretTrackNameException("secret"))
        )

        // 8) Regression: specific PlaybackException error code wins over generic DataSourceException(2000)
        val pbFileNotFoundWrappingGenericDs = androidx.media3.common.PlaybackException(
            "not found",
            androidx.media3.datasource.DataSourceException(
                IOException("missing"),
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED
            ),
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
        )
        assertEquals("FILE_NOT_FOUND", CloudTuneDiagLog.classifyThrowableReason(pbFileNotFoundWrappingGenericDs))
        val dsTimeout = androidx.media3.datasource.DataSourceException(
            IOException("timeout"),
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        )
        assertEquals("TIMEOUT", CloudTuneDiagLog.classifyThrowableReason(dsTimeout))

        // 9) Regression: NetworkOnMainThreadException classification, allowlist sanitization, and terminal non-retryable policy
        val nomtDirect = android.os.NetworkOnMainThreadException()
        val nomtSub = object : android.os.NetworkOnMainThreadException() {}
        val nomtWrappedIo = IOException("main thread io", nomtDirect)
        val nomtWrappedExoUnexpected = androidx.media3.exoplayer.ExoPlaybackException.createForUnexpected(
            nomtDirect,
            androidx.media3.common.PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK
        )
        val nomtWrappedExoSource = androidx.media3.exoplayer.ExoPlaybackException.createForSource(
            nomtWrappedIo,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        )
        assertEquals("NetworkOnMainThreadException", CloudTuneDiagLog.describeExceptionChain(nomtDirect))
        assertEquals("NetworkOnMainThreadException", CloudTuneDiagLog.describeExceptionChain(nomtSub))
        assertEquals("IOException>NetworkOnMainThreadException", CloudTuneDiagLog.describeExceptionChain(nomtWrappedIo))
        assertEquals("ExoPlaybackException>NetworkOnMainThreadException", CloudTuneDiagLog.describeExceptionChain(nomtWrappedExoUnexpected))
        assertEquals("ExoPlaybackException>IOException>NetworkOnMainThreadException", CloudTuneDiagLog.describeExceptionChain(nomtWrappedExoSource))
        assertEquals("NETWORK_ON_MAIN", CloudTuneDiagLog.classifyThrowableReason(nomtDirect))
        assertEquals("NETWORK_ON_MAIN", CloudTuneDiagLog.classifyThrowableReason(nomtSub))
        assertEquals("NETWORK_ON_MAIN", CloudTuneDiagLog.classifyThrowableReason(nomtWrappedIo))
        assertEquals("NETWORK_ON_MAIN", CloudTuneDiagLog.classifyThrowableReason(nomtWrappedExoUnexpected))
        assertEquals("NETWORK_ON_MAIN", CloudTuneDiagLog.classifyThrowableReason(nomtWrappedExoSource))

        val nomtLogged = CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.WARN,
            stage = "api",
            op = "http_send",
            urlForHost = Cloud189Constants.API_URL,
            reasonCode = CloudTuneDiagLog.classifyThrowableReason(nomtDirect),
            exc = CloudTuneDiagLog.describeExceptionChain(nomtDirect),
            durMs = 1L
        )
        assertEquals("NETWORK_ON_MAIN", nomtLogged.reasonCode)
        assertEquals("NetworkOnMainThreadException", nomtLogged.exc)

        assertTrue(RecoveryRetryPolicy.isTerminalNonRetryableError(nomtDirect))
        assertTrue(RecoveryRetryPolicy.isTerminalNonRetryableError(nomtSub))
        assertTrue(RecoveryRetryPolicy.isTerminalNonRetryableError(nomtWrappedIo))
        assertTrue(RecoveryRetryPolicy.isTerminalNonRetryableError(nomtWrappedExoUnexpected))
        assertTrue(RecoveryRetryPolicy.isTerminalNonRetryableError(nomtWrappedExoSource))
        assertTrue(RecoveryRetryPolicy.isTerminalNonRetryableError(CloudTuneException("main", reasonCode = "NETWORK_ON_MAIN")))

        CloudTuneDiagLog.clear()
    }
}
