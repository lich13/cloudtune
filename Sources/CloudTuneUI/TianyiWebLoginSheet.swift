import CloudTuneCore
import SwiftUI
import WebKit
#if os(macOS)
import AppKit
#elseif os(iOS)
import UIKit
#endif

package struct TianyiWebLoginSheet: View {
    @Bindable package var viewModel: CloudTuneViewModel
    @Environment(\.colorScheme) private var colorScheme
    @State private var currentPageTitle: String = "正在加载天翼云盘官方登录页…"
    @State private var loadErrorMessage: String?
    @State private var reloadToken: Int = 0
    @State private var isSubmittingCallback: Bool = false

    package init(viewModel: CloudTuneViewModel) {
        self.viewModel = viewModel
    }

    package var body: some View {
        let palette = CloudTunePalette(isDark: colorScheme == .dark)
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("天翼云盘官方网页登录")
                        .font(.system(size: 14.5, weight: .semibold))
                        .foregroundStyle(palette.inkPrimary)
                    Text(isSubmittingCallback ? "正在安全验证登录凭据…" : (loadErrorMessage ?? currentPageTitle))
                        .font(.system(size: 12))
                        .foregroundStyle(loadErrorMessage != nil ? palette.destructive : palette.inkTertiary)
                        .lineLimit(1)
                }
                Spacer(minLength: 8)
                if loadErrorMessage != nil {
                    SecondaryActionButton("重新加载", systemImage: "arrow.clockwise", palette: palette, isDisabled: isSubmittingCallback) {
                        loadErrorMessage = nil
                        currentPageTitle = "正在重新加载官方登录页…"
                        reloadToken &+= 1
                    }
                }
                SecondaryActionButton("切换二维码", systemImage: "qrcode", palette: palette, isDisabled: isSubmittingCallback) {
                    viewModel.isShowingWebLoginSheet = false
                    Task { await viewModel.beginQrLogin() }
                }
                SecondaryActionButton("关闭", systemImage: "xmark", palette: palette, isDisabled: isSubmittingCallback) {
                    viewModel.isShowingWebLoginSheet = false
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 11)
            .background(palette.surfacePrimary)

            Divider().overlay(palette.separator)

            ZStack {
                IsolatedTianyiWebView(
                    entryURL: Cloud189Protocol.webLoginEntryURL(),
                    reloadToken: reloadToken,
                    onTitleChange: { title in
                        loadErrorMessage = nil
                        if !title.isEmpty { currentPageTitle = title }
                    },
                    onLoadError: { message in
                        loadErrorMessage = message
                    },
                    onCallbackIntercepted: { url, cookies, resetGuard in
                        guard !isSubmittingCallback else { return }
                        isSubmittingCallback = true
                        loadErrorMessage = nil
                        Task { @MainActor in
                            await viewModel.completeEmbeddedWebLogin(callbackURL: url, cookies: cookies)
                            isSubmittingCallback = false
                            if !viewModel.isAuthenticated {
                                resetGuard()
                            }
                        }
                    }
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)

                if let loadErrorMessage {
                    VStack(spacing: 12) {
                        Image(systemName: "wifi.exclamationmark")
                            .font(.system(size: 32, weight: .light))
                            .foregroundStyle(palette.destructive)
                        Text("登录页加载失败")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(palette.inkPrimary)
                        Text(loadErrorMessage)
                            .font(.system(size: 12.5))
                            .foregroundStyle(palette.inkSecondary)
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: 360)
                        PrimaryActionButton("重新加载", systemImage: "arrow.clockwise", palette: palette, isDisabled: isSubmittingCallback) {
                            self.loadErrorMessage = nil
                            currentPageTitle = "正在重新加载官方登录页…"
                            reloadToken &+= 1
                        }
                    }
                    .padding(24)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(palette.canvasBackground)
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 760, minHeight: 620)
        #endif
    }
}

@MainActor
final class TianyiWebCoordinator: NSObject, WKNavigationDelegate {
    let entryURL: URL
    var onTitleChange: (String) -> Void
    var onLoadError: (String) -> Void
    var onCallbackIntercepted: (URL, [HTTPCookie], @escaping @MainActor () -> Void) -> Void
    private var didCompleteCallback = false
    var appliedReloadToken: Int = 0

    init(
        entryURL: URL,
        onTitleChange: @escaping (String) -> Void,
        onLoadError: @escaping (String) -> Void,
        onCallbackIntercepted: @escaping (URL, [HTTPCookie], @escaping @MainActor () -> Void) -> Void
    ) {
        self.entryURL = entryURL
        self.onTitleChange = onTitleChange
        self.onLoadError = onLoadError
        self.onCallbackIntercepted = onCallbackIntercepted
    }

    static func loadEntryRequest(on webView: WKWebView, entryURL: URL) {
        var req = URLRequest(url: entryURL)
        req.setValue(Cloud189Constants.referer, forHTTPHeaderField: "Referer")
        webView.load(req)
    }

    static func makeWebView(entryURL: URL, delegate: TianyiWebCoordinator) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        let webView = WKWebView(frame: .zero, configuration: config)
        webView.navigationDelegate = delegate
        loadEntryRequest(on: webView, entryURL: entryURL)
        return webView
    }

    func reloadIfNeeded(webView: WKWebView, token: Int) {
        guard token != appliedReloadToken else { return }
        appliedReloadToken = token
        didCompleteCallback = false
        Self.loadEntryRequest(on: webView, entryURL: entryURL)
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping @MainActor @Sendable (WKNavigationActionPolicy) -> Void
    ) {
        guard navigationAction.targetFrame?.isMainFrame != false,
              let url = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        if !didCompleteCallback && Cloud189Protocol.isInterceptableWebLoginCallback(url) {
            didCompleteCallback = true
            decisionHandler(.cancel)
            webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self] cookies in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    self.onCallbackIntercepted(url, cookies) { [weak self] in
                        self?.didCompleteCallback = false
                    }
                }
            }
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        onTitleChange(webView.title ?? "天翼账号安全登录")
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        reportNavigationFailure(error)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        reportNavigationFailure(error)
    }

    private func reportNavigationFailure(_ error: Error) {
        let nsError = error as NSError
        if nsError.domain == NSURLErrorDomain && nsError.code == NSURLErrorCancelled {
            return
        }
        if nsError.domain == "WebKitErrorDomain" && nsError.code == 102 {
            // Frame load interrupted by policy cancel on callback URL
            return
        }
        onLoadError("网络连接异常或官方登录服务暂时不可达，请检查网络后点击重试。")
    }
}

#if os(macOS)
struct IsolatedTianyiWebView: NSViewRepresentable {
    let entryURL: URL
    let reloadToken: Int
    let onTitleChange: (String) -> Void
    let onLoadError: (String) -> Void
    let onCallbackIntercepted: (URL, [HTTPCookie], @escaping @MainActor () -> Void) -> Void

    func makeCoordinator() -> TianyiWebCoordinator {
        TianyiWebCoordinator(
            entryURL: entryURL,
            onTitleChange: onTitleChange,
            onLoadError: onLoadError,
            onCallbackIntercepted: onCallbackIntercepted
        )
    }

    func makeNSView(context: Context) -> WKWebView {
        context.coordinator.appliedReloadToken = reloadToken
        return TianyiWebCoordinator.makeWebView(entryURL: entryURL, delegate: context.coordinator)
    }

    func updateNSView(_ nsView: WKWebView, context: Context) {
        context.coordinator.onTitleChange = onTitleChange
        context.coordinator.onLoadError = onLoadError
        context.coordinator.onCallbackIntercepted = onCallbackIntercepted
        context.coordinator.reloadIfNeeded(webView: nsView, token: reloadToken)
    }
}
#elseif os(iOS)
struct IsolatedTianyiWebView: UIViewRepresentable {
    let entryURL: URL
    let reloadToken: Int
    let onTitleChange: (String) -> Void
    let onLoadError: (String) -> Void
    let onCallbackIntercepted: (URL, [HTTPCookie], @escaping @MainActor () -> Void) -> Void

    func makeCoordinator() -> TianyiWebCoordinator {
        TianyiWebCoordinator(
            entryURL: entryURL,
            onTitleChange: onTitleChange,
            onLoadError: onLoadError,
            onCallbackIntercepted: onCallbackIntercepted
        )
    }

    func makeUIView(context: Context) -> WKWebView {
        context.coordinator.appliedReloadToken = reloadToken
        return TianyiWebCoordinator.makeWebView(entryURL: entryURL, delegate: context.coordinator)
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {
        context.coordinator.onTitleChange = onTitleChange
        context.coordinator.onLoadError = onLoadError
        context.coordinator.onCallbackIntercepted = onCallbackIntercepted
        context.coordinator.reloadIfNeeded(webView: uiView, token: reloadToken)
    }
}
#endif
