package com.gosu.cloudtune

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.gosu.cloudtune.ui.CloudTuneAppRuntime
import com.gosu.cloudtune.ui.CloudTuneRootApp
import com.gosu.cloudtune.ui.CloudTuneViewModel
import com.gosu.cloudtune.ui.applyEdgeToEdgeSystemBars
import com.gosu.cloudtune.ui.resolveEffectiveSystemBarsDark

class MainActivity : ComponentActivity() {
    internal var isInPipMode by mutableStateOf(false)
        private set
    internal var runtimeRef: CloudTuneAppRuntime? = null

    private fun syncSystemBarsForConfiguration(config: Configuration) {
        val rt = runtimeRef ?: return
        val systemDark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val barsDark = resolveEffectiveSystemBarsDark(
            themeMode = rt.themeMode,
            systemDark = systemDark,
            isInAppVideoVisible = rt.activeVideoUrl != null,
            isInPipMode = isInPipMode
        )
        applyEdgeToEdgeSystemBars(
            window = window,
            view = window.decorView,
            darkBackground = barsDark
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appRuntime = CloudTuneAppRuntime.getOrCreate(applicationContext)
        runtimeRef = appRuntime
        syncSystemBarsForConfiguration(resources.configuration)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return CloudTuneViewModel(runtime = appRuntime).also {
                    it.bootstrap()
                } as T
            }
        }
        val viewModel = ViewModelProvider(this, factory)[CloudTuneViewModel::class.java]
        setContent {
            CloudTuneRootApp(
                viewModel = viewModel,
                isInPipMode = isInPipMode,
                onRequestVideoPip = { enterVideoPipMode() }
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncSystemBarsForConfiguration(newConfig)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val rt = runtimeRef ?: return
        if (rt.activeVideoUrl != null && rt.isVideoPlaying) {
            enterVideoPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode = isInPictureInPictureMode
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            runtimeRef?.closeVideoPlayer()
        }
        syncSystemBarsForConfiguration(newConfig)
    }

    fun enterVideoPipMode(): Boolean {
        return runCatching {
            val ratio = runtimeRef?.resolvedPipAspectRatio() ?: Rational(16, 9)
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(ratio)
                .build()
            enterPictureInPictureMode(params)
        }.getOrDefault(false)
    }
}
