package com.gosu.cloudtune.core

import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: List<String> = emptyList()
) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (preRelease.isEmpty() && other.preRelease.isEmpty()) return 0
        if (preRelease.isEmpty()) return 1
        if (other.preRelease.isEmpty()) return -1
        val count = minOf(preRelease.size, other.preRelease.size)
        for (i in 0 until count) {
            val a = preRelease[i]
            val b = other.preRelease[i]
            if (a == b) continue
            val aNum = a.toLongOrNull()
            val bNum = b.toLongOrNull()
            if (aNum != null && bNum != null) return aNum.compareTo(bNum)
            if (aNum != null) return -1
            if (bNum != null) return 1
            return a.compareTo(b)
        }
        return preRelease.size.compareTo(other.preRelease.size)
    }

    companion object {
        private val IDENT_REGEX = Regex("^[0-9A-Za-z-]+$")

        fun parse(raw: String?): SemVer? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val withoutPrefix = if (trimmed.startsWith("v", ignoreCase = true)) {
                trimmed.substring(1)
            } else {
                trimmed
            }
            val withoutBuild = withoutPrefix.substringBefore('+')
            if (withoutBuild.isEmpty()) return null
            val dashIdx = withoutBuild.indexOf('-')
            val corePart = if (dashIdx >= 0) withoutBuild.substring(0, dashIdx) else withoutBuild
            val prePart = if (dashIdx >= 0) withoutBuild.substring(dashIdx + 1) else null

            val coreSegments = corePart.split('.')
            if (coreSegments.size != 3) return null
            val major = coreSegments[0].takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull() ?: return null
            val minor = coreSegments[1].takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull() ?: return null
            val patch = coreSegments[2].takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull() ?: return null

            val preIdentifiers = if (prePart != null) {
                if (prePart.isEmpty()) return null
                val parts = prePart.split('.')
                if (parts.any { it.isEmpty() || !IDENT_REGEX.matches(it) }) return null
                parts
            } else {
                emptyList()
            }
            return SemVer(major = major, minor = minor, patch = patch, preRelease = preIdentifiers)
        }
    }
}

sealed interface UpdateCheckState {
    data object Idle : UpdateCheckState
    data object Checking : UpdateCheckState
    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String,
        val releasePageUrl: String
    ) : UpdateCheckState

    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val releasePageUrl: String,
        val downloadUrl: String,
        val apkAssetName: String?,
        val apkSizeBytes: Long?
    ) : UpdateCheckState

    data class Failed(
        val reasonCode: String,
        val userMessage: String,
        val releasePageUrl: String = AppUpdateChecker.RELEASES_FALLBACK_URL
    ) : UpdateCheckState
}

object AppUpdateChecker {
    const val RELEASES_FALLBACK_URL: String = "https://github.com/lich13/cloudtune/releases"
    const val LATEST_RELEASE_API_URL: String = "https://api.github.com/repos/lich13/cloudtune/releases/latest"

    private val ALLOWED_RELEASE_HOSTS: Set<String> = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    data class ParsedRelease(
        val tagName: String,
        val normalizedVersion: String,
        val releasePageUrl: String,
        val apkDownloadUrl: String?,
        val apkAssetName: String?,
        val apkSizeBytes: Long?
    )

    fun isNewerVersion(latestRaw: String, currentRaw: String): Boolean {
        val latest = SemVer.parse(latestRaw) ?: return false
        val current = SemVer.parse(currentRaw) ?: return false
        return latest > current
    }

    fun validateSafeGithubReleaseUrlOrNull(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https") return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (parsed.port != 443) return null
        val host = parsed.host.lowercase(Locale.US)
        if (host !in ALLOWED_RELEASE_HOSTS) return null
        if (host == "github.com") {
            val segs = parsed.pathSegments
            if (segs.size < 3) return null
            if (!segs[0].equals("lich13", ignoreCase = true) ||
                !segs[1].equals("cloudtune", ignoreCase = true) ||
                segs[2].isEmpty()
            ) {
                return null
            }
        } else {
            val hasNonEmptySegment = parsed.pathSegments.any { it.isNotEmpty() }
            if (!hasNonEmptySegment) return null
        }
        return parsed.toString()
    }

    /**
     * Validates an outbound release/download URL strictly against HTTPS GitHub release hosts
     * (and `/lich13/cloudtune/` repo scope on `github.com`). Any malformed, HTTP-downgraded,
     * non-GitHub, or foreign-repo URL falls back to [RELEASES_FALLBACK_URL].
     */
    fun validateSafeGithubReleaseUrl(rawUrl: String?): String =
        validateSafeGithubReleaseUrlOrNull(rawUrl) ?: RELEASES_FALLBACK_URL

    fun parseLatestReleaseJson(jsonText: String): ParsedRelease? {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val tagName = Cloud189Protocol.optNonBlank(root, "tag_name") ?: return null
        val parsedSemVer = SemVer.parse(tagName) ?: return null
        val normalized = buildString {
            append(parsedSemVer.major).append('.').append(parsedSemVer.minor).append('.').append(parsedSemVer.patch)
            if (parsedSemVer.preRelease.isNotEmpty()) {
                append('-').append(parsedSemVer.preRelease.joinToString("."))
            }
        }
        val releasePageUrl = validateSafeGithubReleaseUrl(Cloud189Protocol.optNonBlank(root, "html_url"))

        var bestApkUrl: String? = null
        var bestApkName: String? = null
        var bestApkSize: Long? = null
        var bestScore = -1

        val assets = root.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val obj = assets.optJSONObject(i) ?: continue
                val name = Cloud189Protocol.optNonBlank(obj, "name") ?: continue
                val lowerName = name.lowercase(Locale.US)
                if (!lowerName.endsWith(".apk")) continue
                val rawDl = Cloud189Protocol.optNonBlank(obj, "browser_download_url") ?: continue
                val safeDl = validateSafeGithubReleaseUrlOrNull(rawDl) ?: continue
                val size = obj.optLong("size", -1L).takeIf { it > 0L }
                val score = when {
                    lowerName.contains("arm64-v8a") -> 2
                    lowerName.contains("arm64") -> 1
                    else -> 0
                }
                if (score > bestScore) {
                    bestScore = score
                    bestApkUrl = safeDl
                    bestApkName = name
                    bestApkSize = size
                }
            }
        }

        return ParsedRelease(
            tagName = tagName,
            normalizedVersion = normalized,
            releasePageUrl = releasePageUrl,
            apkDownloadUrl = bestApkUrl,
            apkAssetName = bestApkName,
            apkSizeBytes = bestApkSize
        )
    }

    /**
     * Manual-only update check hitting GitHub Releases latest API with redirects disabled.
     * Never called automatically on startup or background polling.
     */
    suspend fun checkLatestRelease(
        currentVersion: String,
        client: OkHttpClient = CloudTuneHttp.updateCheckClient,
        apiUrl: String = LATEST_RELEASE_API_URL
    ): UpdateCheckState {
        val cleanCurrent = currentVersion.trim().removePrefix("v").ifEmpty { "0.0.0" }
        val activeCall = AtomicReference<Call?>(null)
        return try {
            runWithImmediateCancelAbort(
                onCancelAbort = {
                    activeCall.getAndSet(null)?.let { call ->
                        CloudTuneHttp.unregisterActiveCall(call)
                        runCatching { call.cancel() }
                    }
                }
            ) { abortedFlag ->
                withContext(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url(apiUrl)
                        .get()
                        .header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28")
                        .header("User-Agent", "CloudTune-Android/$cleanCurrent")
                        .build()

                    val call = client.newCall(req)
                    CloudTuneHttp.registerActiveCall(call, CloudTuneHttp.currentNetworkEpoch)
                    activeCall.set(call)
                    if (abortedFlag.get() || !isActive) {
                        activeCall.compareAndSet(call, null)
                        CloudTuneHttp.unregisterActiveCall(call)
                        runCatching { call.cancel() }
                        throw CancellationException("更新检查已取消")
                    }

                    try {
                        call.execute().use { response ->
                            val status = response.code
                            if (status != 200) {
                                val reason = "HTTP_$status"
                                CloudTuneDiagLog.record(
                                    level = CloudTuneDiagLog.Level.WARN,
                                    stage = "update",
                                    urlForHost = apiUrl,
                                    httpStatus = status,
                                    reasonCode = reason
                                )
                                val msg = when (status) {
                                    403, 429 -> "GitHub 请求受限 (HTTP $status)，请稍后再试或直接打开 Releases 页面"
                                    404 -> "暂未发布公开版本，可打开 Releases 页面查看"
                                    else -> "检查更新失败 (HTTP $status)"
                                }
                                return@withContext UpdateCheckState.Failed(
                                    reasonCode = reason,
                                    userMessage = msg,
                                    releasePageUrl = RELEASES_FALLBACK_URL
                                )
                            }
                            val bodyText = response.body?.string().orEmpty()
                            val parsed = parseLatestReleaseJson(bodyText)
                            if (parsed == null) {
                                CloudTuneDiagLog.record(
                                    level = CloudTuneDiagLog.Level.WARN,
                                    stage = "update",
                                    urlForHost = apiUrl,
                                    httpStatus = status,
                                    reasonCode = "INVALID_RELEASE_JSON"
                                )
                                return@withContext UpdateCheckState.Failed(
                                    reasonCode = "INVALID_RELEASE_JSON",
                                    userMessage = "无法解析版本信息，请打开 Releases 页面查看",
                                    releasePageUrl = RELEASES_FALLBACK_URL
                                )
                            }
                            if (isNewerVersion(parsed.normalizedVersion, cleanCurrent)) {
                                CloudTuneDiagLog.record(
                                    level = CloudTuneDiagLog.Level.INFO,
                                    stage = "update",
                                    urlForHost = apiUrl,
                                    httpStatus = 200,
                                    reasonCode = "UPDATE_AVAILABLE"
                                )
                                UpdateCheckState.UpdateAvailable(
                                    currentVersion = cleanCurrent,
                                    latestVersion = parsed.normalizedVersion,
                                    releasePageUrl = parsed.releasePageUrl,
                                    downloadUrl = parsed.apkDownloadUrl ?: parsed.releasePageUrl,
                                    apkAssetName = parsed.apkAssetName,
                                    apkSizeBytes = parsed.apkSizeBytes
                                )
                            } else {
                                CloudTuneDiagLog.record(
                                    level = CloudTuneDiagLog.Level.INFO,
                                    stage = "update",
                                    urlForHost = apiUrl,
                                    httpStatus = 200,
                                    reasonCode = "UP_TO_DATE"
                                )
                                UpdateCheckState.UpToDate(
                                    currentVersion = cleanCurrent,
                                    latestVersion = parsed.normalizedVersion,
                                    releasePageUrl = parsed.releasePageUrl
                                )
                            }
                        }
                    } finally {
                        activeCall.compareAndSet(call, null)
                        CloudTuneHttp.unregisterActiveCall(call)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val reason = CloudTuneDiagLog.classifyThrowableReason(t)
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "update",
                urlForHost = apiUrl,
                reasonCode = reason
            )
            UpdateCheckState.Failed(
                reasonCode = reason,
                userMessage = "检查更新失败 [$reason]，可打开 Releases 页面查看",
                releasePageUrl = RELEASES_FALLBACK_URL
            )
        }
    }
}
