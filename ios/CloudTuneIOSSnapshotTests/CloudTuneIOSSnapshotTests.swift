@testable import CloudTuneCore
@testable import CloudTuneUI
import Foundation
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

        func assertSceneMetrics(_ png: Data, isDark: Bool, label: String) throws {
            let metrics = try SnapshotRenderer.analyzePNGData(png)
            XCTAssertTrue(metrics.isNonBlankAndLegible, "\(label) failed contrast check")
            if isDark {
                XCTAssertLessThan(metrics.meanLuminance, 0.36)
            } else {
                XCTAssertGreaterThan(metrics.meanLuminance, 0.58)
            }
        }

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
                    try assertSceneMetrics(png, isDark: isDark, label: "\(deviceName) \(themeName) \(scene.rawValue)")
                }

                let lyricsPNG = try SnapshotRenderer.renderIOSScenePNG(
                    scene: .nowPlaying,
                    fixture: fixture,
                    isDark: isDark,
                    isIPad: isIPad,
                    expectsPresentedModalOverride: true
                ) { viewModel in
                    viewModel.inspectorTab = .lyrics
                }
                try lyricsPNG.write(to: dir.appendingPathComponent("10-now-playing-lyrics.png"), options: .atomic)
                try assertSceneMetrics(lyricsPNG, isDark: isDark, label: "\(deviceName) \(themeName) 10-now-playing-lyrics")
                XCTAssertNotEqual(lyricsPNG, basePNGByScene[.nowPlaying])

                let albumsPNG = try SnapshotRenderer.renderIOSScenePNG(
                    scene: .music,
                    fixture: fixture,
                    isDark: isDark,
                    isIPad: isIPad,
                    expectsPresentedModalOverride: false
                ) { viewModel in
                    viewModel.libraryViewMode = .albums
                }
                try albumsPNG.write(to: dir.appendingPathComponent("11-music-albums.png"), options: .atomic)
                try assertSceneMetrics(albumsPNG, isDark: isDark, label: "\(deviceName) \(themeName) 11-music-albums")
                XCTAssertNotEqual(albumsPNG, basePNGByScene[.music])

                // Reverse host-vs-app appearance verification (system light / app dark & system dark / app light)
                // without forcing `overrideUserInterfaceStyle` on presented modals.
                let expectedStyle: UIUserInterfaceStyle = isDark ? .dark : .light
                let reverseNowPlaying = try SnapshotRenderer.renderIOSScene(
                    scene: .nowPlaying,
                    fixture: fixture,
                    isDark: isDark,
                    isIPad: isIPad,
                    systemIsDark: !isDark,
                    expectsPresentedModalOverride: true
                )
                let reverseNowPlayingSheet = try XCTUnwrap(
                    reverseNowPlaying.presentedSheet,
                    "\(deviceName) \(themeName) 12-now-playing-reverse-host must present a real modal sheet"
                )
                XCTAssertEqual(
                    reverseNowPlayingSheet.userInterfaceStyle,
                    expectedStyle,
                    "\(deviceName) \(themeName) 12-now-playing-reverse-host presented traitCollection.userInterfaceStyle must follow app preference"
                )
                try reverseNowPlaying.pngData.write(
                    to: dir.appendingPathComponent("12-now-playing-reverse-host.png"),
                    options: .atomic
                )
                try assertSceneMetrics(
                    reverseNowPlaying.pngData,
                    isDark: isDark,
                    label: "\(deviceName) \(themeName) 12-now-playing-reverse-host"
                )

                // TianyiWebLoginSheet presented under opposite host appearance must follow app theme,
                // paint WebKit into the sheet, and fill bottom safe area without white leak.
                let webLogin = try SnapshotRenderer.renderIOSScene(
                    scene: .authIdle,
                    fixture: fixture,
                    isDark: isDark,
                    isIPad: isIPad,
                    systemIsDark: !isDark,
                    expectsPresentedModalOverride: true
                ) { viewModel in
                    viewModel.isShowingWebLoginSheet = true
                }
                let webLoginSheet = try XCTUnwrap(
                    webLogin.presentedSheet,
                    "\(deviceName) \(themeName) 13-web-login-reverse-host must present a real modal sheet"
                )
                XCTAssertEqual(
                    webLoginSheet.userInterfaceStyle,
                    expectedStyle,
                    "\(deviceName) \(themeName) 13-web-login-reverse-host presented traitCollection.userInterfaceStyle must follow app preference"
                )
                let webFrame = try XCTUnwrap(
                    webLoginSheet.webViewFrameInWindow,
                    "\(deviceName) \(themeName) 13-web-login-reverse-host must contain a mounted WKWebView"
                )
                XCTAssertGreaterThan(webFrame.width, 200)
                XCTAssertGreaterThan(webFrame.height, 200)
                try webLogin.pngData.write(
                    to: dir.appendingPathComponent("13-web-login-reverse-host.png"),
                    options: .atomic
                )

                let webLoginMetrics = try SnapshotRenderer.analyzePNGData(webLogin.pngData)
                XCTAssertGreaterThanOrEqual(webLoginMetrics.width, 300)
                XCTAssertGreaterThanOrEqual(webLoginMetrics.height, 500)

                let sheetFrame = webLoginSheet.frameInWindow
                let markerOffset = TianyiWebLoginSheet.offlineFixtureMarkerRectInWebView
                // Inset horizontally past the 7px pill border-radius so we sample pure interior marker pixels.
                let markerRect = CGRect(
                    x: webFrame.minX + markerOffset.minX + 8,
                    y: webFrame.minY + markerOffset.minY + 3,
                    width: max(8, markerOffset.width - 16),
                    height: max(4, markerOffset.height - 6)
                )
                let bodyTop = webFrame.minY + markerOffset.maxY + 24
                let safeBottom = max(webLoginSheet.safeAreaInsets.bottom, 24)
                let stripHeight = min(safeBottom, max(16, sheetFrame.height * 0.10))
                let bottomStripTop = max(bodyTop + 24, sheetFrame.maxY - stripHeight)
                let bodyRect = CGRect(
                    x: webFrame.minX + 24,
                    y: bodyTop,
                    width: max(40, webFrame.width - 48),
                    height: max(40, min(webFrame.maxY, bottomStripTop) - bodyTop - 16)
                )
                let bottomStripRect = CGRect(
                    x: sheetFrame.minX + 24,
                    y: bottomStripTop,
                    width: max(40, sheetFrame.width - 48),
                    height: max(12, sheetFrame.maxY - bottomStripTop - 4)
                )
                let sheetRect = sheetFrame.insetBy(dx: 16, dy: 16)

                let markerRegion = try SnapshotRenderer.analyzePNGRegion(
                    webLogin.pngData,
                    pointRect: markerRect,
                    scaleFactor: webLogin.scaleFactor
                )
                let bodyRegion = try SnapshotRenderer.analyzePNGRegion(
                    webLogin.pngData,
                    pointRect: bodyRect,
                    scaleFactor: webLogin.scaleFactor
                )
                let bottomRegion = try SnapshotRenderer.analyzePNGRegion(
                    webLogin.pngData,
                    pointRect: bottomStripRect,
                    scaleFactor: webLogin.scaleFactor
                )
                let sheetRegion = try SnapshotRenderer.analyzePNGRegion(
                    webLogin.pngData,
                    pointRect: sheetRect,
                    scaleFactor: webLogin.scaleFactor
                )

                // Confirm offline WebKit marker painted into the snapshot (Pine #429A7D ~ 0.52 luminance, contrasting both Light & Dark canvases)
                XCTAssertGreaterThan(
                    abs(markerRegion.meanLuminance - bodyRegion.meanLuminance),
                    0.20,
                    "\(deviceName) \(themeName) offline WebKit marker must render visibly distinct from canvas (marker=\(markerRegion.meanLuminance), body=\(bodyRegion.meanLuminance))"
                )
                XCTAssertGreaterThan(markerRegion.meanLuminance, 0.32)
                XCTAssertLessThan(markerRegion.meanLuminance, 0.72)

                if isDark {
                    XCTAssertLessThan(
                        webLoginMetrics.meanLuminance,
                        0.40,
                        "\(deviceName) dark TianyiWebLoginSheet under light host must stay dark overall"
                    )
                    XCTAssertLessThan(
                        sheetRegion.meanLuminance,
                        0.32,
                        "\(deviceName) dark TianyiWebLoginSheet presented sheet must stay dark (got \(sheetRegion.meanLuminance))"
                    )
                    XCTAssertLessThan(
                        bodyRegion.meanLuminance,
                        0.30,
                        "\(deviceName) dark TianyiWebLoginSheet WebView canvas must stay dark (got \(bodyRegion.meanLuminance))"
                    )
                    XCTAssertLessThan(
                        bottomRegion.meanLuminance,
                        0.30,
                        "\(deviceName) dark TianyiWebLoginSheet bottom safe-area strip must stay dark without white leak (got \(bottomRegion.meanLuminance))"
                    )
                } else {
                    // On iPad pageSheet, UIKit's dimmed outer backdrop surrounds the centered sheet, lowering whole-window mean luminance.
                    let overallLightFloor = isIPad ? 0.36 : 0.55
                    XCTAssertGreaterThan(
                        webLoginMetrics.meanLuminance,
                        overallLightFloor,
                        "\(deviceName) light TianyiWebLoginSheet under dark host overall luminance unexpectedly dark (got \(webLoginMetrics.meanLuminance))"
                    )
                    XCTAssertGreaterThan(
                        sheetRegion.meanLuminance,
                        0.70,
                        "\(deviceName) light TianyiWebLoginSheet presented sheet must stay light (got \(sheetRegion.meanLuminance))"
                    )
                    XCTAssertGreaterThan(
                        bodyRegion.meanLuminance,
                        0.70,
                        "\(deviceName) light TianyiWebLoginSheet WebView canvas must stay light (got \(bodyRegion.meanLuminance))"
                    )
                    XCTAssertGreaterThan(
                        bottomRegion.meanLuminance,
                        0.70,
                        "\(deviceName) light TianyiWebLoginSheet bottom safe-area strip must stay light (got \(bottomRegion.meanLuminance))"
                    )
                }
            }
        }
    }

    @MainActor
    func testIOSSettingsPresentationSynchronizationAcrossBreakpointTransitions() throws {
        guard let fixtureURL = Bundle(for: Self.self).url(forResource: "representative-state", withExtension: "json") else {
            XCTFail("Missing representative-state.json in test bundle")
            return
        }
        let fixture = try RepresentativeFixture.load(from: fixtureURL)
        let vm = CloudTuneViewModel.fixture(scene: .video, fixture: fixture)

        // 1) Compact -> Regular -> Compact roundtrip preserves open settings, unsaved drafts, and prior module (.video)
        vm.openIOSSettings(usesRegularSplitLayout: false)
        XCTAssertTrue(vm.isIOSSettingsPresented)
        XCTAssertEqual(vm.activeModule, .settings)
        XCTAssertTrue(vm.isShowingSettingsSheet)
        XCTAssertEqual(vm.lastNonSettingsModule, .video)

        vm.cacheLimitDraft = "4096"
        vm.noteDraftEdited()
        XCTAssertTrue(vm.hasUnsavedSettingsDrafts)

        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: true)
        XCTAssertTrue(vm.isIOSSettingsPresented)
        XCTAssertTrue(vm.isShowingSettingsSheet)
        XCTAssertEqual(vm.activeModule, .video)
        XCTAssertEqual(vm.effectiveRegularDetailModule, .video)
        XCTAssertEqual(vm.cacheLimitDraft, "4096")
        XCTAssertTrue(vm.hasUnsavedSettingsDrafts)

        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: false)
        XCTAssertTrue(vm.isIOSSettingsPresented)
        XCTAssertTrue(vm.isShowingSettingsSheet)
        XCTAssertEqual(vm.activeModule, .settings)
        XCTAssertEqual(vm.cacheLimitDraft, "4096")
        XCTAssertFalse(vm.closeIOSSettings())
        XCTAssertNotNil(vm.settingsValidationError)

        vm.syncDraftsFromCommitted()
        XCTAssertTrue(vm.closeIOSSettings())
        XCTAssertFalse(vm.isIOSSettingsPresented)
        XCTAssertEqual(vm.activeModule, .video)

        // 2) Regular -> Compact -> Regular roundtrip from .cloud preserves open settings & unsaved drafts
        vm.activeModule = .cloud
        vm.openIOSSettings(usesRegularSplitLayout: true)
        XCTAssertTrue(vm.isIOSSettingsPresented)
        XCTAssertTrue(vm.isShowingSettingsSheet)
        XCTAssertEqual(vm.activeModule, .cloud)

        vm.downloadThreadsDraft = "12"
        vm.noteDraftEdited()

        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: false)
        XCTAssertTrue(vm.isIOSSettingsPresented)
        XCTAssertEqual(vm.activeModule, .settings)
        XCTAssertEqual(vm.downloadThreadsDraft, "12")
        XCTAssertFalse(vm.handleRegularSettingsSheetDismissal(usesRegularSplitLayout: false))
        XCTAssertFalse(vm.handleRegularSettingsSheetDismissal(usesRegularSplitLayout: true))
        XCTAssertTrue(vm.isIOSSettingsPresented)
        XCTAssertNil(vm.settingsValidationError)
        XCTAssertEqual(vm.downloadThreadsDraft, "12")

        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: true)
        XCTAssertTrue(vm.isIOSSettingsPresented)
        XCTAssertTrue(vm.isShowingSettingsSheet)
        XCTAssertEqual(vm.activeModule, .cloud)
        XCTAssertEqual(vm.downloadThreadsDraft, "12")
        XCTAssertFalse(vm.handleRegularSettingsSheetDismissal(usesRegularSplitLayout: true))
        XCTAssertNotNil(vm.settingsValidationError)
        XCTAssertTrue(vm.isIOSSettingsPresented)

        // 3) Direct activeModule = .settings in compact mode upgrades cleanly to regular sheet
        vm.syncDraftsFromCommitted()
        XCTAssertTrue(vm.closeIOSSettings())
        vm.activeModule = .transfers
        vm.activeModule = .settings
        XCTAssertFalse(vm.isShowingSettingsSheet)
        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: true)
        XCTAssertTrue(vm.isShowingSettingsSheet)
        XCTAssertEqual(vm.activeModule, .transfers)
    }
}
#endif
