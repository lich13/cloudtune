@testable import CloudTuneCore
@testable import CloudTuneUI
import Foundation
import SwiftUI
import UIKit
import XCTest

#if DEBUG
final class CloudTuneIOSSnapshotTests: XCTestCase {
    @MainActor
    func testRenderIPhoneAndIPadLightDarkSnapshots() throws {
        guard let fixtureURL = Bundle(for: Self.self).url(forResource: "representative-state", withExtension: "json") else {
            XCTFail("Missing representative-state.json in test bundle")
            return
        }
        let fixture = try RepresentativeFixture.load(from: fixtureURL)
        XCTAssertEqual(SnapshotScene.allCases.count, 9)
        let outBase = URL(
            fileURLWithPath: ProcessInfo.processInfo.environment["CLOUDTUNE_IOS_SNAPSHOT_DIR"]
                ?? "/tmp/cloudtune-ios-snapshots"
        )

        for (deviceName, isIPad) in [("iphone", false), ("ipad", true)] {
            for (themeName, isDark) in [("light", false), ("dark", true)] {
                let dir = outBase.appendingPathComponent("\(deviceName)/\(themeName)", isDirectory: true)
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                var basePNGByScene: [SnapshotScene: Data] = [:]
                for scene in SnapshotScene.allCases {
                    let png = try SnapshotRenderer.renderIOSScenePNG(
                        scene: scene,
                        fixture: fixture,
                        isDark: isDark,
                        isIPad: isIPad
                    )
                    basePNGByScene[scene] = png
                    try png.write(to: dir.appendingPathComponent("\(scene.rawValue).png"), options: .atomic)
                    let metrics = try SnapshotRenderer.analyzePNGData(png)
                    XCTAssertTrue(metrics.isNonBlankAndLegible, "\(deviceName) \(themeName) \(scene.rawValue) failed contrast check")
                    if isDark {
                        XCTAssertLessThan(metrics.meanLuminance, 0.36)
                    } else {
                        XCTAssertGreaterThan(metrics.meanLuminance, 0.58)
                    }
                }

                let lyricsPNG = try Self.renderConfiguredIOSScenePNG(
                    baseScene: .nowPlaying,
                    fixture: fixture,
                    isDark: isDark,
                    isIPad: isIPad,
                    expectsPresentedModal: true
                ) { viewModel in
                    viewModel.inspectorTab = .lyrics
                }
                try lyricsPNG.write(to: dir.appendingPathComponent("10-now-playing-lyrics.png"), options: .atomic)
                let lyricsMetrics = try SnapshotRenderer.analyzePNGData(lyricsPNG)
                XCTAssertTrue(
                    lyricsMetrics.isNonBlankAndLegible,
                    "\(deviceName) \(themeName) 10-now-playing-lyrics failed contrast check"
                )
                XCTAssertNotEqual(lyricsPNG, basePNGByScene[.nowPlaying])
                if isDark {
                    XCTAssertLessThan(lyricsMetrics.meanLuminance, 0.36)
                } else {
                    XCTAssertGreaterThan(lyricsMetrics.meanLuminance, 0.58)
                }

                let albumsPNG = try Self.renderConfiguredIOSScenePNG(
                    baseScene: .music,
                    fixture: fixture,
                    isDark: isDark,
                    isIPad: isIPad,
                    expectsPresentedModal: false
                ) { viewModel in
                    viewModel.libraryViewMode = .albums
                }
                try albumsPNG.write(to: dir.appendingPathComponent("11-music-albums.png"), options: .atomic)
                let albumsMetrics = try SnapshotRenderer.analyzePNGData(albumsPNG)
                XCTAssertTrue(
                    albumsMetrics.isNonBlankAndLegible,
                    "\(deviceName) \(themeName) 11-music-albums failed contrast check"
                )
                XCTAssertNotEqual(albumsPNG, basePNGByScene[.music])
                if isDark {
                    XCTAssertLessThan(albumsMetrics.meanLuminance, 0.36)
                } else {
                    XCTAssertGreaterThan(albumsMetrics.meanLuminance, 0.58)
                }
            }
        }
    }

    @MainActor
    private static func renderConfiguredIOSScenePNG(
        baseScene: SnapshotScene,
        fixture: RepresentativeFixture,
        isDark: Bool,
        isIPad: Bool,
        expectsPresentedModal: Bool,
        configure: (CloudTuneViewModel) -> Void
    ) throws -> Data {
        let size = isIPad ? CGSize(width: 1194, height: 834) : CGSize(width: 393, height: 852)
        let style: UIUserInterfaceStyle = isDark ? .dark : .light
        let sizeClass: UIUserInterfaceSizeClass = isIPad ? .regular : .compact
        IOSTabBarAppearance.apply()

        let previousAnimationsEnabled = UIView.areAnimationsEnabled
        UIView.setAnimationsEnabled(false)
        defer {
            UIView.setAnimationsEnabled(previousAnimationsEnabled)
        }

        let vm = CloudTuneViewModel.fixture(scene: baseScene, fixture: fixture)
        vm.appearancePreference = isDark ? .dark : .light
        configure(vm)

        let rootView = IOSRootView(viewModel: vm)
            .environment(\.colorScheme, isDark ? .dark : .light)
            .environment(\.horizontalSizeClass, isIPad ? .regular : .compact)

        let controller = UIHostingController(rootView: rootView)
        controller.overrideUserInterfaceStyle = style
        controller.traitOverrides.horizontalSizeClass = sizeClass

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
        window.overrideUserInterfaceStyle = style
        window.traitOverrides.horizontalSizeClass = sizeClass
        window.rootViewController = controller
        window.makeKeyAndVisible()

        defer {
            if controller.presentedViewController != nil {
                controller.dismiss(animated: false)
                RunLoop.main.run(until: Date().addingTimeInterval(0.01))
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

        let pumpDeadline = Date().addingTimeInterval(expectsPresentedModal ? 0.50 : 0.10)
        while Date() < pumpDeadline {
            RunLoop.main.run(until: Date().addingTimeInterval(0.02))
            if expectsPresentedModal, controller.presentedViewController != nil {
                RunLoop.main.run(until: Date().addingTimeInterval(0.04))
                break
            }
        }

        if let presented = controller.presentedViewController {
            presented.overrideUserInterfaceStyle = style
            presented.traitOverrides.horizontalSizeClass = sizeClass
            presented.view.setNeedsLayout()
            presented.view.layoutIfNeeded()
        }
        window.setNeedsLayout()
        window.layoutIfNeeded()

        let format = UIGraphicsImageRendererFormat()
        format.scale = 2.0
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
        return png
    }
}
#endif
