import Foundation
import Testing
@testable import CloudTuneCore
@testable import CloudTuneUI

@Suite("Slice 3: Apple Recovery State Machine, Network Wakeup & Interruption Obedience")
struct Slice3PlaybackRecoveryUITests {

    @MainActor
    @Test("Offline WAITING_FOR_NETWORK wakes on network regain; phone interruption (shouldResume=false) & headphone unplug never auto-resume")
    func verifyOfflineWakeupAndInterruptionObedience() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-ui-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let store = try AccountScopedStore(rootDirectory: root)
        let vm = CloudTuneViewModel(accountStore: store, enableLiveObservers: false)
        vm.retryBaseDelayMs = 10
        await vm.activateAuthenticatedAccount(storageKey: "s3-apple@example.invalid", displayName: "s3-apple@example.invalid")

        let track = TrackSummary(id: "t-s3-1", name: "OfflineResume.flac", folderPath: "Music", sizeBytes: 1_048_576)
        vm.currentTrackId = track.id
        vm.activeTrack = track

        // 1) Simulate device going offline -> transient playback failure enters .waitingForNetwork (zero polling!)
        vm.networkMonitor.simulatePathChangeForTest(isOnline: false, interfaceKey: "offline")
        #expect(vm.networkMonitor.isOnline == false)

        let waitTask = Task { @MainActor in
            await vm.handlePlaybackPreparationFailure(
                track: track,
                error: URLError(.notConnectedToInternet),
                wasLoopback: true,
                resumeTime: 42.5
            )
        }
        let enterDeadline = ContinuousClock.now + .seconds(2)
        while vm.recoveryState != .waitingForNetwork && ContinuousClock.now < enterDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(vm.recoveryState == .waitingForNetwork)

        // 2) Headphone unplug while waiting for network MUST immediately cancel recovery and NEVER auto-resume on network regain!
        vm.handleOldAudioDeviceUnavailable()
        #expect(vm.recoveryState == .idle)
        #expect(vm.isPlaying == false)

        // Network returns online -> MUST remain paused / idle because user unplugged headphones!
        vm.networkMonitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "wifi")
        await waitTask.value
        #expect(vm.isPlaying == false)
        #expect(vm.recoveryState == .idle)

        // 3) AVAudioSession interruption with shouldResume == false MUST NEVER auto-resume AND must clear wasPlayingBeforeInterruption!
        vm.isPlaying = true
        vm.recoveryState = .playing
        vm.handleAudioInterruptionBegan()
        #expect(vm.isPlaying == false)
        #expect(vm.recoveryState == .idle)
        await vm.handleAudioInterruptionEnded(shouldResume: false)
        #expect(vm.isPlaying == false)
        #expect(vm.recoveryState == .idle)
        // A stray later ended(shouldResume: true) without a new began must NOT resume because the prior false cleared state!
        await vm.handleAudioInterruptionEnded(shouldResume: true)
        #expect(vm.isPlaying == false)

        // 4) Bounded ONLINE_BACKOFF_RETRY transitions to .failedPermanent once maxOnlineBackoffAttempts is exceeded!
        vm.networkMonitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "wifi")
        vm.allowIndefiniteOnlineBackoff = true
        vm.retryBaseDelayMs = 0
        await vm.playTrack(track)
        let totalAttemptsToExceedBound = PlaybackDecisionPolicy.maxRecoveryAttempts + RecoveryRetryPolicy.maxOnlineBackoffAttempts + 2
        for _ in 0..<totalAttemptsToExceedBound {
            if vm.recoveryState == .failedPermanent { break }
            await vm.handlePlaybackPreparationFailure(
                track: track,
                error: URLError(.timedOut),
                wasLoopback: true,
                resumeTime: 10.0
            )
        }
        #expect(vm.recoveryState == .failedPermanent)
    }
}
