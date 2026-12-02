package com.gosu.cloudtune.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gosu.cloudtune.core.Cloud189Constants
import com.gosu.cloudtune.core.Cloud189Protocol

@Composable
internal fun LoginStageScreen(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val safeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(safeInsets)
            .imePadding(),
        contentAlignment = Alignment.Center
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth(),
            contentPadding = PaddingValues(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "login-header", contentType = "header") {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CloudTuneBrandMark(size = 60.dp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "CloudTune",
                        color = colors.inkPrimary,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "连接天翼云盘，串流与缓存无损音乐与现场视频",
                        color = colors.inkSecondary,
                        fontSize = 13.5.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }

            if (!(runtime.statusMessage ?: runtime.busyLabel).isNullOrBlank()) {
                item(key = "login-banner", contentType = "banner") { StatusNoticeBanner(runtime) }
            }

            if (runtime.canRetryStoredSessionRestore) {
                item(key = "login-retry-restore", contentType = "retry_restore") {
                    NeutralOutlineButton(
                        text = "重试恢复登录",
                        isActive = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { runtime.retrySessionRestore() }
                    )
                }
            }

            item(key = "login-qr-card", contentType = "qr_card") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShapeRounded18,
                    color = colors.surface,
                    border = BorderStroke(0.5.dp, colors.separator)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        // Fixed #F6F1E8 substrate + #13271F foreground across light & dark themes
                        Box(
                            modifier = Modifier
                                .size(212.dp)
                                .clip(ShapeRounded16)
                                .background(colors.qrSubstrate)
                                .border(0.5.dp, colors.separator, ShapeRounded16)
                                .padding(12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            val bmp = runtime.qrBitmap
                            if (bmp != null) {
                                val qrImageBitmap = remember(bmp) { bmp.asImageBitmap() }
                                Image(
                                    bitmap = qrImageBitmap,
                                    contentDescription = "天翼云盘二维码",
                                    filterQuality = FilterQuality.None,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        AppIcons.QrCode,
                                        contentDescription = null,
                                        tint = colors.qrForeground,
                                        modifier = Modifier.size(48.dp)
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text("扫码二维码将在此显示", color = colors.qrForeground, fontSize = 12.sp)
                                }
                            }
                        }

                        runtime.qrHint?.takeIf { it.isNotBlank() }?.let { hint ->
                            Text(hint, color = colors.inkSecondary, fontSize = 12.5.sp, textAlign = TextAlign.Center)
                        }

                        PineActionButton(
                            text = "天翼官方网页一键登录",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { runtime.isShowingWebLoginDialog = true }
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            NeutralOutlineButton(
                                text = if (runtime.qrBitmap != null) "刷新二维码" else "生成扫码二维码",
                                modifier = Modifier.weight(1f),
                                onClick = { runtime.beginQrLogin() }
                            )
                            if (runtime.qrBitmap != null) {
                                NeutralOutlineButton(
                                    text = "保存到相册",
                                    modifier = Modifier.weight(1f),
                                    onClick = { runtime.saveQrToGallery(context) }
                                )
                            }
                        }
                    }
                }
            }

            item(key = "login-about-footer", contentType = "about_footer") {
                LoginAboutFooter(runtime)
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun TianyiOfficialWebLoginDialog(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    var readyToLoad by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var canGoBackState by remember { mutableStateOf(false) }
    var webLoadError by remember { mutableStateOf<String?>(null) }
    var isSubmittingCallback by remember { mutableStateOf(false) }

    LaunchedEffect(runtime) {
        runtime.cookieCleanupDeferred?.await()
        readyToLoad = true
    }

    Dialog(
        onDismissRequest = { if (!isSubmittingCallback) runtime.isShowingWebLoginDialog = false },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        SyncDialogSystemBars(darkBackground = colors.isDark)

        BackHandler(enabled = canGoBackState && !isSubmittingCallback) {
            val wv = webViewRef
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
                canGoBackState = wv.canGoBack()
            } else {
                canGoBackState = false
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
                    .imePadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (isSubmittingCallback) "正在验证登录凭据…" else "天翼云盘官方登录",
                        color = colors.inkPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (webLoadError != null) {
                        NeutralOutlineButton("重试", enabled = !isSubmittingCallback) {
                            webLoadError = null
                            webViewRef?.loadUrl(
                                Cloud189Protocol.webLoginEntryUrl(),
                                mapOf("Referer" to Cloud189Constants.REFERER)
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    NeutralOutlineButton("扫码登录", enabled = !isSubmittingCallback) {
                        runtime.isShowingWebLoginDialog = false
                        runtime.beginQrLogin()
                    }
                    Spacer(Modifier.width(8.dp))
                    NeutralOutlineButton("关闭", enabled = !isSubmittingCallback) {
                        runtime.isShowingWebLoginDialog = false
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = colors.separator)
                if (readyToLoad) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                val cookieMgr = CookieManager.getInstance()
                                WebView(ctx).apply {
                                    webViewRef = this
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    webViewClient = object : WebViewClient() {
                                        private var intercepted = false

                                        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                            super.doUpdateVisitedHistory(view, url, isReload)
                                            canGoBackState = view?.canGoBack() == true
                                        }

                                        override fun onPageFinished(view: WebView?, url: String?) {
                                            super.onPageFinished(view, url)
                                            canGoBackState = view?.canGoBack() == true
                                        }

                                        override fun onReceivedError(
                                            view: WebView?,
                                            request: WebResourceRequest?,
                                            error: WebResourceError?
                                        ) {
                                            super.onReceivedError(view, request, error)
                                            if (request?.isForMainFrame == true && !intercepted) {
                                                webLoadError = "登录页面加载失败，请检查网络连接后重试。"
                                            }
                                        }

                                        override fun shouldOverrideUrlLoading(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): Boolean {
                                            val url = request?.url?.toString() ?: return false
                                            if (request.isForMainFrame && !intercepted && Cloud189Protocol.isInterceptableWebLoginCallback(url)) {
                                                intercepted = true
                                                isSubmittingCallback = true
                                                webLoadError = null
                                                runCatching { cookieMgr.flush() }
                                                val cookiesByOrigin = mapOf(
                                                    "https://open.e.189.cn" to cookieMgr.getCookie("https://open.e.189.cn"),
                                                    "https://cloud.189.cn" to cookieMgr.getCookie("https://cloud.189.cn"),
                                                    "https://api.cloud.189.cn" to cookieMgr.getCookie("https://api.cloud.189.cn"),
                                                    "https://m.cloud.189.cn" to cookieMgr.getCookie("https://m.cloud.189.cn")
                                                )
                                                runtime.completeEmbeddedWebLogin(url, cookiesByOrigin) { succeeded ->
                                                    if (!succeeded) {
                                                        isSubmittingCallback = false
                                                        intercepted = false
                                                    }
                                                }
                                                return true
                                            }
                                            return false
                                        }
                                    }
                                    loadUrl(
                                        Cloud189Protocol.webLoginEntryUrl(),
                                        mapOf("Referer" to Cloud189Constants.REFERER)
                                    )
                                }
                            },
                            onRelease = { webView ->
                                if (webViewRef === webView) {
                                    webViewRef = null
                                }
                                canGoBackState = false
                                runCatching {
                                    webView.stopLoading()
                                    webView.destroy()
                                }
                            }
                        )

                        webLoadError?.let { errText ->
                            Surface(
                                modifier = Modifier.fillMaxSize(),
                                color = colors.canvas
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = "登录页加载失败",
                                        color = colors.inkPrimary,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = errText,
                                        color = colors.inkSecondary,
                                        fontSize = 13.sp,
                                        textAlign = TextAlign.Center
                                    )
                                    Spacer(Modifier.height(16.dp))
                                    PineActionButton("重新加载") {
                                        webLoadError = null
                                        webViewRef?.loadUrl(
                                            Cloud189Protocol.webLoginEntryUrl(),
                                            mapOf("Referer" to Cloud189Constants.REFERER)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
