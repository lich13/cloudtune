#if DEBUG
import CloudTuneCore
import CoreGraphics
import Foundation
import ImageIO
import SwiftUI
#if os(macOS)
import AppKit
#elseif os(iOS)
import UIKit
import WebKit
#endif

public struct SnapshotPixelMetrics: Equatable, Sendable {
    public let width: Int
    public let height: Int
    public let meanLuminance: Double
    public let luminanceStdDev: Double
    public let highContrastPixelCount: Int

    public var isNonBlankAndLegible: Bool {
        width >= 300 && height >= 500 && luminanceStdDev > 0.035 && highContrastPixelCount > 1200
    }

    public var isCompactSurfaceLegible: Bool {
        width >= 240 && height >= 80 && luminanceStdDev > 0.03 && highContrastPixelCount > 120
    }
}

public struct SnapshotRegionMetrics: Equatable, Sendable {
    public let meanLuminance: Double
    public let minLuminance: Double
    public let maxLuminance: Double
    public let meanAlpha: Double
    public let sampleCount: Int
}

public enum SnapshotRenderer {
    public static func analyzePNGData(_ pngData: Data) throws -> SnapshotPixelMetrics {
        guard let source = CGImageSourceCreateWithData(pngData as CFData, nil),
              let cgImage = CGImageSourceCreateImageAtIndex(source, 0, nil) else {
            throw CloudTuneError.storageError("无法解码快照 PNG")
        }
        let width = cgImage.width
        let height = cgImage.height
        let bytesPerRow = width * 4
        var pixels = [UInt8](repeating: 0, count: height * bytesPerRow)
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(
            data: &pixels,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: bytesPerRow,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            throw CloudTuneError.storageError("无法创建像素分析上下文")
        }
        ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: width, height: height))

        var sampleCount = 0
        var sum = 0.0
        var sumSq = 0.0
        var edgeCount = 0

        pixels.withUnsafeBufferPointer { buf in
            guard let base = buf.baseAddress else { return }
            var y = 0
            while y < height {
                let rowOffset = y * bytesPerRow
                var prevLum = -1.0
                var x = 0
                while x < width {
                    let idx = rowOffset + (x << 2)
                    let r = Double(base[idx]) * (1.0 / 255.0)
                    let g = Double(base[idx + 1]) * (1.0 / 255.0)
                    let b = Double(base[idx + 2]) * (1.0 / 255.0)
                    let lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
                    sampleCount += 1
                    sum += lum
                    sumSq += lum * lum
                    if prevLum >= 0, abs(lum - prevLum) >= 0.22 {
                        edgeCount += 1
                    }
                    prevLum = lum
                    x += 4
                }
                y += 4
            }
        }

        let denom = Double(max(1, sampleCount))
        let mean = sum / denom
        let variance = max(0, (sumSq / denom) - (mean * mean))
        return SnapshotPixelMetrics(
            width: width,
            height: height,
            meanLuminance: mean,
            luminanceStdDev: sqrt(variance),
            highContrastPixelCount: edgeCount * 16
        )
    }

    /// Samples a top-left-origin point rect (`x, y, width, height` in points, scaled by `scaleFactor`) from PNG data.
    public static func analyzePNGRegion(
        _ pngData: Data,
        pointRect: CGRect,
        scaleFactor: CGFloat
    ) throws -> SnapshotRegionMetrics {
        guard let source = CGImageSourceCreateWithData(pngData as CFData, nil),
              let cgImage = CGImageSourceCreateImageAtIndex(source, 0, nil) else {
            throw CloudTuneError.storageError("无法解码快照 PNG")
        }
        let width = cgImage.width
        let height = cgImage.height
        let bytesPerRow = width * 4
        var pixels = [UInt8](repeating: 0, count: height * bytesPerRow)
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        guard let ctx = CGContext(
            data: &pixels,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: bytesPerRow,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            throw CloudTuneError.storageError("无法创建区域像素分析上下文")
        }
        ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: width, height: height))

        let scale = max(1.0, scaleFactor)
        let minX = max(0, min(width - 1, Int((pointRect.minX * scale).rounded(.down))))
        let maxX = max(minX + 1, min(width, Int((pointRect.maxX * scale).rounded(.up))))
        let minY = max(0, min(height - 1, Int((pointRect.minY * scale).rounded(.down))))
        let maxY = max(minY + 1, min(height, Int((pointRect.maxY * scale).rounded(.up))))

        var count = 0
        var sumLum = 0.0
        var minLum = 1.0
        var maxLum = 0.0
        var sumAlpha = 0.0

        pixels.withUnsafeBufferPointer { buf in
            guard let base = buf.baseAddress else { return }
            for y in minY..<maxY {
                let rowOffset = y * bytesPerRow
                for x in minX..<maxX {
                    let idx = rowOffset + (x << 2)
                    let a = Double(base[idx + 3]) * (1.0 / 255.0)
                    let invA = a > 0.001 ? (1.0 / a) : 0.0
                    let r = min(1.0, Double(base[idx]) * (1.0 / 255.0) * invA)
                    let g = min(1.0, Double(base[idx + 1]) * (1.0 / 255.0) * invA)
                    let b = min(1.0, Double(base[idx + 2]) * (1.0 / 255.0) * invA)
                    let lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
                    sumLum += lum
                    minLum = min(minLum, lum)
                    maxLum = max(maxLum, lum)
                    sumAlpha += a
                    count += 1
                }
            }
        }
        let denom = Double(max(1, count))
        return SnapshotRegionMetrics(
            meanLuminance: sumLum / denom,
            minLuminance: count > 0 ? minLum : 0.0,
            maxLuminance: count > 0 ? maxLum : 0.0,
            meanAlpha: sumAlpha / denom,
            sampleCount: count
        )
    }

    #if os(macOS)
    public struct CapturedWindowFrame: Sendable {
        public let pngData: Data
        public let backingScaleFactor: CGFloat
        public let frameSizePoints: CGSize
    }

    @MainActor
    public static func captureWindowFramePNG(_ window: NSWindow) throws -> CapturedWindowFrame {
        guard let frameView = window.contentView?.superview ?? window.contentView else {
            throw CloudTuneError.storageError("窗口缺少外框视图")
        }
        frameView.layoutSubtreeIfNeeded()
        let bounds = frameView.bounds
        guard bounds.width > 0, bounds.height > 0,
              let rep = frameView.bitmapImageRepForCachingDisplay(in: bounds) else {
            throw CloudTuneError.storageError("无法创建 macOS 窗口外框位图")
        }
        frameView.cacheDisplay(in: bounds, to: rep)
        guard let png = rep.representation(using: .png, properties: [:]) else {
            throw CloudTuneError.storageError("无法编码 macOS 窗口外框 PNG")
        }
        let scale = max(1.0, CGFloat(rep.pixelsWide) / max(1.0, bounds.width))
        return CapturedWindowFrame(
            pngData: png,
            backingScaleFactor: scale,
            frameSizePoints: bounds.size
        )
    }
    private final class MenuBarSampleBackdropNSView: NSView {
        let fillColor: NSColor

        init(frame: NSRect, fillColor: NSColor) {
            self.fillColor = fillColor
            super.init(frame: frame)
        }

        @available(*, unavailable)
        required init?(coder: NSCoder) {
            fatalError("init(coder:) has not been implemented")
        }

        override func draw(_ dirtyRect: NSRect) {
            fillColor.setFill()
            dirtyRect.fill()
        }
    }

    @MainActor
    public static func renderMacScenePNG(
        scene: SnapshotScene,
        fixture: RepresentativeFixture,
        isDark: Bool,
        size: CGSize = CGSize(width: 1460, height: 930)
    ) throws -> Data {
        let vm = CloudTuneViewModel.fixture(scene: scene, fixture: fixture)
        vm.appearancePreference = isDark ? .dark : .light
        if scene == .settings {
            let palette = CloudTunePalette(isDark: isDark)
            return try renderMacCustomViewPNG(
                MacPreferencesView(viewModel: vm)
                    .frame(width: MacWindowChrome.preferencesWindowWidth)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
                    .background(palette.surfacePrimary),
                isDark: isDark,
                size: CGSize(width: MacWindowChrome.preferencesWindowWidth, height: 540)
            )
        }
        return try renderMacCustomViewPNG(
            MacWorkspaceView(viewModel: vm),
            isDark: isDark,
            size: size
        )
    }

    @MainActor
    public static func renderMacCustomViewPNG<V: View>(
        _ view: V,
        isDark: Bool,
        size: CGSize
    ) throws -> Data {
        // Remembered table column widths must not leak from one render into the next, nor into ~/Library/Preferences.
        let defaultsDirectory = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-snapshot-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: defaultsDirectory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: defaultsDirectory) }
        let defaults = UserDefaults(suiteName: defaultsDirectory.appendingPathComponent("Preferences").path)
        let rootView = view
            .environment(\.colorScheme, isDark ? .dark : .light)
            .defaultAppStorage(defaults ?? .standard)
            .frame(width: size.width, height: size.height)

        let hosting = NSHostingView(rootView: rootView)
        hosting.frame = NSRect(origin: .zero, size: size)
        hosting.appearance = NSAppearance(named: isDark ? .darkAqua : .aqua)

        let window = NSWindow(
            contentRect: NSRect(origin: .zero, size: size),
            styleMask: [.borderless],
            backing: .buffered,
            defer: false
        )
        defer {
            window.orderOut(nil)
        }
        window.appearance = NSAppearance(named: isDark ? .darkAqua : .aqua)
        window.contentView = hosting
        hosting.layoutSubtreeIfNeeded()
        RunLoop.main.run(until: Date().addingTimeInterval(0.08))
        hosting.layoutSubtreeIfNeeded()

        guard let rep = hosting.bitmapImageRepForCachingDisplay(in: hosting.bounds) else {
            throw CloudTuneError.storageError("无法创建 macOS 离屏位图")
        }
        hosting.cacheDisplay(in: hosting.bounds, to: rep)
        guard let png = rep.representation(using: .png, properties: [:]) else {
            throw CloudTuneError.storageError("无法编码 macOS PNG")
        }
        return png
    }

    @MainActor
    public static func renderMacStatusBarIconSamplePNG(
        isPlaying: Bool,
        isDarkMenuBar: Bool
    ) throws -> Data {
        let size = CGSize(width: 44, height: 26)
        let bgColor = isDarkMenuBar
            ? NSColor(srgbRed: 0x14 / 255.0, green: 0x16 / 255.0, blue: 0x19 / 255.0, alpha: 1.0)
            : NSColor(srgbRed: 0xEF / 255.0, green: 0xF1 / 255.0, blue: 0xF5 / 255.0, alpha: 1.0)
        let targetAppearance = NSAppearance(named: isDarkMenuBar ? .vibrantDark : .aqua)

        let backdrop = MenuBarSampleBackdropNSView(
            frame: NSRect(origin: .zero, size: size),
            fillColor: bgColor
        )
        backdrop.appearance = targetAppearance

        let button = NSButton(frame: backdrop.bounds)
        button.isBordered = false
        button.title = ""
        button.imagePosition = .imageOnly
        button.imageScaling = .scaleNone
        button.contentTintColor = .labelColor
        button.image = MacMenuBarIconFactory.makeStatusBarTemplateImage(isPlaying: isPlaying)
        button.appearance = targetAppearance
        backdrop.addSubview(button)

        let window = NSWindow(
            contentRect: NSRect(origin: .zero, size: size),
            styleMask: [.borderless],
            backing: .buffered,
            defer: false
        )
        defer {
            window.orderOut(nil)
        }
        window.appearance = targetAppearance
        window.contentView = backdrop
        backdrop.layoutSubtreeIfNeeded()
        RunLoop.main.run(until: Date().addingTimeInterval(0.03))
        backdrop.layoutSubtreeIfNeeded()

        guard let rep = backdrop.bitmapImageRepForCachingDisplay(in: backdrop.bounds) else {
            throw CloudTuneError.storageError("无法创建状态栏图标采样位图")
        }
        backdrop.cacheDisplay(in: backdrop.bounds, to: rep)
        guard let png = rep.representation(using: .png, properties: [:]) else {
            throw CloudTuneError.storageError("无法编码状态栏图标采样 PNG")
        }
        return png
    }
    #elseif os(iOS)
    public struct IOSPresentedSheetMetrics: Equatable, Sendable {
        public let frameInWindow: CGRect
        public let safeAreaInsets: UIEdgeInsets
        public let userInterfaceStyle: UIUserInterfaceStyle
        public let webViewFrameInWindow: CGRect?
    }

    public struct IOSSceneSnapshot: Sendable {
        public let pngData: Data
        public let scaleFactor: CGFloat
        public let windowSizePoints: CGSize
        public let presentedSheet: IOSPresentedSheetMetrics?
    }

    @MainActor
    private final class WebReadinessProbe {
        var domReady = false
        var isEvaluating = false
        var snapshotCommitted = false
        var isTakingSnapshot = false
        var lastJSError: String?
    }

    @MainActor
    private static func topmostPresentedController(from root: UIViewController) -> UIViewController? {
        guard var current = root.presentedViewController else { return nil }
        while let next = current.presentedViewController {
            current = next
        }
        return current
    }

    @MainActor
    private static func findWebView(in root: UIView) -> WKWebView? {
        var stack: [UIView] = [root]
        while let view = stack.popLast() {
            if let webView = view as? WKWebView {
                return webView
            }
            stack.append(contentsOf: view.subviews)
        }
        return nil
    }

    @MainActor
    public static func renderIOSScenePNG(
        scene: SnapshotScene,
        fixture: RepresentativeFixture,
        isDark: Bool,
        isIPad: Bool,
        systemIsDark: Bool? = nil,
        expectsPresentedModalOverride: Bool? = nil,
        configure: ((CloudTuneViewModel) -> Void)? = nil
    ) throws -> Data {
        try renderIOSScene(
            scene: scene,
            fixture: fixture,
            isDark: isDark,
            isIPad: isIPad,
            systemIsDark: systemIsDark,
            expectsPresentedModalOverride: expectsPresentedModalOverride,
            configure: configure
        ).pngData
    }

    @MainActor
    public static func renderIOSScene(
        scene: SnapshotScene,
        fixture: RepresentativeFixture,
        isDark: Bool,
        isIPad: Bool,
        systemIsDark: Bool? = nil,
        expectsPresentedModalOverride: Bool? = nil,
        configure: ((CloudTuneViewModel) -> Void)? = nil
    ) throws -> IOSSceneSnapshot {
        let size = isIPad ? CGSize(width: 1194, height: 834) : CGSize(width: 393, height: 852)
        let hostIsDark = systemIsDark ?? isDark
        let hostStyle: UIUserInterfaceStyle = hostIsDark ? .dark : .light
        let sizeClass: UIUserInterfaceSizeClass = isIPad ? .regular : .compact
        let verticalSizeClass: UIUserInterfaceSizeClass = .regular
        IOSTabBarAppearance.applyIfNeeded()

        let previousAnimationsEnabled = UIView.areAnimationsEnabled
        UIView.setAnimationsEnabled(false)
        defer {
            UIView.setAnimationsEnabled(previousAnimationsEnabled)
        }

        let vm = CloudTuneViewModel.fixture(scene: scene, fixture: fixture)
        vm.appearancePreference = isDark ? .dark : .light
        configure?(vm)
        let rootView = IOSRootView(viewModel: vm)
            .environment(\.colorScheme, hostIsDark ? .dark : .light)
            .environment(\.horizontalSizeClass, isIPad ? .regular : .compact)
            .environment(\.verticalSizeClass, .regular)

        let controller = UIHostingController(rootView: rootView)
        controller.overrideUserInterfaceStyle = hostStyle
        controller.traitOverrides.horizontalSizeClass = sizeClass
        controller.traitOverrides.verticalSizeClass = verticalSizeClass

        let activeScene = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .first
        let previousKeyWindow = activeScene?.windows.first(where: \.isKeyWindow)
        let window: UIWindow
        if let activeScene {
            window = UIWindow(windowScene: activeScene)
        } else {
            window = UIWindow(frame: CGRect(origin: .zero, size: size))
        }
        window.frame = CGRect(origin: .zero, size: size)
        window.bounds = CGRect(origin: .zero, size: size)
        window.overrideUserInterfaceStyle = hostStyle
        window.traitOverrides.horizontalSizeClass = sizeClass
        window.traitOverrides.verticalSizeClass = verticalSizeClass
        window.rootViewController = controller
        window.makeKeyAndVisible()

        defer {
            if let top = topmostPresentedController(from: controller),
               let topView = top.viewIfLoaded,
               let webView = findWebView(in: topView) {
                webView.stopLoading()
                webView.navigationDelegate = nil
            }
            if controller.presentedViewController != nil {
                controller.dismiss(animated: false)
                RunLoop.main.run(until: Date().addingTimeInterval(0.02))
            }
            window.isHidden = true
            window.rootViewController = nil
            previousKeyWindow?.makeKeyAndVisible()
        }

        controller.loadViewIfNeeded()
        controller.view.frame = CGRect(origin: .zero, size: size)
        controller.beginAppearanceTransition(true, animated: false)
        controller.endAppearanceTransition()
        window.setNeedsLayout()
        window.layoutIfNeeded()
        controller.view.setNeedsLayout()
        controller.view.layoutIfNeeded()

        let expectsPresentedSheet = expectsPresentedModalOverride
            ?? ((scene == .nowPlaying) || (isIPad && scene == .settings))

        let presented: UIViewController?
        if expectsPresentedSheet {
            let mountDeadline = Date().addingTimeInterval(5.0)
            var mountedVC: UIViewController?
            while Date() < mountDeadline {
                RunLoop.main.run(until: Date().addingTimeInterval(0.02))
                if let candidate = topmostPresentedController(from: controller),
                   candidate.viewIfLoaded?.window != nil,
                   !candidate.isBeingPresented {
                    mountedVC = candidate
                    break
                }
            }
            guard let mountedVC else {
                throw CloudTuneError.storageError(
                    "等待 iOS 模态页挂载到窗口超时 (scene=\(scene.rawValue), isIPad=\(isIPad))"
                )
            }
            // Do NOT force `presented.overrideUserInterfaceStyle`: production `.preferredColorScheme` must drive modal theme.
            mountedVC.traitOverrides.horizontalSizeClass = sizeClass
            mountedVC.traitOverrides.verticalSizeClass = verticalSizeClass
            mountedVC.view.setNeedsLayout()
            mountedVC.view.layoutIfNeeded()
            window.setNeedsLayout()
            window.layoutIfNeeded()
            mountedVC.updateTraitsIfNeeded()

            if let webView = findWebView(in: mountedVC.view) {
                let webStart = Date()
                let webDeadline = webStart.addingTimeInterval(25.0)
                var didRetryOfflineLoad = false
                let probe = WebReadinessProbe()
                let readinessJS = """
                (() => {
                    if (document.readyState !== 'complete') return false;
                    const marker = document.getElementById('cloudtune-offline-marker');
                    if (marker) {
                        const rect = marker.getBoundingClientRect();
                        return rect.width > 0 && rect.height > 0;
                    }
                    return (document.body && document.body.children.length > 0) || location.href !== 'about:blank';
                })()
                """
                while Date() < webDeadline {
                    RunLoop.main.run(until: Date().addingTimeInterval(0.03))
                    if webView.bounds.width <= 1 || webView.bounds.height <= 1 {
                        mountedVC.view.setNeedsLayout()
                        mountedVC.view.layoutIfNeeded()
                        window.layoutIfNeeded()
                        continue
                    }
                    if !didRetryOfflineLoad,
                       !probe.domReady,
                       Date().timeIntervalSince(webStart) >= 8.0,
                       (webView.url == nil || webView.url?.scheme == "about") {
                        didRetryOfflineLoad = true
                        probe.isEvaluating = false
                        webView.stopLoading()
                        TianyiWebCoordinator.loadEntryRequest(on: webView, entryURL: URL(string: "about:blank")!)
                        continue
                    }
                    if !webView.isLoading && !probe.domReady && !probe.isEvaluating {
                        probe.isEvaluating = true
                        webView.evaluateJavaScript(readinessJS) { result, error in
                            probe.isEvaluating = false
                            if let error {
                                probe.lastJSError = error.localizedDescription
                            }
                            if let boolResult = result as? Bool, boolResult {
                                probe.domReady = true
                            } else if let numberResult = result as? NSNumber, numberResult.boolValue {
                                probe.domReady = true
                            }
                        }
                    }
                    if probe.domReady && !webView.isLoading && !probe.snapshotCommitted && !probe.isTakingSnapshot {
                        // Force WebKit WebContent/GPU process to commit rendered tiles before drawHierarchy capture.
                        probe.isTakingSnapshot = true
                        let snapConfig = WKSnapshotConfiguration()
                        snapConfig.afterScreenUpdates = true
                        webView.takeSnapshot(with: snapConfig) { image, _ in
                            probe.isTakingSnapshot = false
                            if image != nil {
                                probe.snapshotCommitted = true
                            }
                        }
                    }
                    if probe.domReady && probe.snapshotCommitted && !webView.isLoading {
                        RunLoop.main.run(until: Date().addingTimeInterval(0.06))
                        break
                    }
                }
                guard probe.domReady && probe.snapshotCommitted && !webView.isLoading else {
                    throw CloudTuneError.storageError(
                        "等待 iOS 模态页内 WKWebView 加载与渲染就绪超时 (scene=\(scene.rawValue), isIPad=\(isIPad), domReady=\(probe.domReady), snapshotCommitted=\(probe.snapshotCommitted), isLoading=\(webView.isLoading), bounds=\(NSCoder.string(for: webView.bounds)), jsError=\(probe.lastJSError ?? "none"))"
                    )
                }
            } else {
                RunLoop.main.run(until: Date().addingTimeInterval(0.06))
            }
            presented = mountedVC
        } else {
            let pumpDeadline = Date().addingTimeInterval(0.10)
            while Date() < pumpDeadline {
                RunLoop.main.run(until: Date().addingTimeInterval(0.02))
            }
            presented = topmostPresentedController(from: controller)
            if let presented {
                presented.traitOverrides.horizontalSizeClass = sizeClass
                presented.traitOverrides.verticalSizeClass = verticalSizeClass
            }
        }

        let presentedMetrics: IOSPresentedSheetMetrics?
        if let presented {
            presented.view.setNeedsLayout()
            presented.view.layoutIfNeeded()
            window.setNeedsLayout()
            window.layoutIfNeeded()
            presented.updateTraitsIfNeeded()
            let frameInWindow = presented.view.convert(presented.view.bounds, to: window)
            let webViewFrame = findWebView(in: presented.view).map { $0.convert($0.bounds, to: window) }
            presentedMetrics = IOSPresentedSheetMetrics(
                frameInWindow: frameInWindow,
                safeAreaInsets: presented.view.safeAreaInsets,
                userInterfaceStyle: presented.traitCollection.userInterfaceStyle,
                webViewFrameInWindow: webViewFrame
            )
        } else {
            window.setNeedsLayout()
            window.layoutIfNeeded()
            presentedMetrics = nil
        }

        let renderScale: CGFloat = 2.0
        let format = UIGraphicsImageRendererFormat()
        format.scale = renderScale
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        let image = renderer.image { ctx in
            let drewWindow = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
            if !drewWindow {
                window.layer.render(in: ctx.cgContext)
                if let presentedView = controller.presentedViewController?.view, presentedView.window == nil {
                    presentedView.layer.render(in: ctx.cgContext)
                }
            }
        }
        guard let png = image.pngData() else {
            throw CloudTuneError.storageError("无法编码 iOS PNG")
        }
        return IOSSceneSnapshot(
            pngData: png,
            scaleFactor: renderScale,
            windowSizePoints: size,
            presentedSheet: presentedMetrics
        )
    }
    #endif
}
#endif
