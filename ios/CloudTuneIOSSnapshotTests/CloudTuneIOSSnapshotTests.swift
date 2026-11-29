@testable import CloudTuneCore
@testable import CloudTuneUI
import Foundation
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
            }
        }
    }
}
#endif
