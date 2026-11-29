import AppKit
import CloudTuneCore
import CloudTuneUI
import SwiftUI

@main
struct CloudTuneMacMain {
    static func main() {
        let app = NSApplication.shared
        let delegate = CloudTuneAppDelegate()
        app.delegate = delegate
        app.setActivationPolicy(.regular)
        withExtendedLifetime(delegate) {
            app.run()
        }
    }
}

@MainActor
final class CloudTuneAppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate, NSMenuItemValidation {
    private let viewModel = CloudTuneViewModel()
    private var mainWindow: NSWindow?
    private var preferencesWindow: NSWindow?
    private var miniPlayerWindow: NSWindow?
    private var menuBarController: MenuBarController?
    private var prefsNotificationToken: NSObjectProtocol?
    private var isQuittingExplicitly = false
    private var wasShowingMiniPlayer = false

    func applicationDidFinishLaunching(_ notification: Notification) {
        configureApplicationDockIcon()
        buildApplicationMenu()
        showOrCreateMainWindow()
        prefsNotificationToken = NotificationCenter.default.addObserver(
            forName: .cloudTuneOpenPreferences,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated {
                self?.showOrCreatePreferencesWindow()
            }
        }
        menuBarController = MenuBarController(
            viewModel: viewModel,
            onToggleMiniPlayer: { [weak self] in self?.handleToggleMiniPlayer() },
            onOpenFullScreenPlayer: { [weak self] in self?.handleEnterFullScreenFromExternal() },
            onShowMainWindow: { [weak self] in self?.showOrCreateMainWindow() },
            onShowPreferences: { [weak self] in self?.showOrCreatePreferencesWindow() },
            onQuitApp: { [weak self] in self?.quitExplicitly() }
        )
        applyAppearancePreference()
        observeAppearanceState()
        observeAuthenticationState()
        observeMiniPlayerState()
        Task {
            await viewModel.bootstrap()
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        if let token = prefsNotificationToken {
            NotificationCenter.default.removeObserver(token)
            prefsNotificationToken = nil
        }
        viewModel.shutdownForTermination()
    }

    private func configureApplicationDockIcon() {
        if let bundledURL = Bundle.main.url(forResource: "AppIcon", withExtension: "icns"),
           let bundledImage = NSImage(contentsOf: bundledURL) {
            NSApp.applicationIconImage = bundledImage
            return
        }

        let fm = FileManager.default
        var candidateURLs: [URL] = [
            URL(fileURLWithPath: fm.currentDirectoryPath, isDirectory: true)
                .appendingPathComponent("Packaging/macos/AppIcon.icns")
        ]
        if var cursor = Bundle.main.executableURL?.deletingLastPathComponent() {
            for _ in 0..<6 {
                candidateURLs.append(cursor.appendingPathComponent("Packaging/macos/AppIcon.icns"))
                let parent = cursor.deletingLastPathComponent()
                if parent.path == cursor.path { break }
                cursor = parent
            }
        }
        for url in candidateURLs where fm.fileExists(atPath: url.path) {
            if let diskIcon = NSImage(contentsOf: url) {
                NSApp.applicationIconImage = diskIcon
                return
            }
        }

        let renderer = ImageRenderer(content: CloudTuneBrandMarkView(size: 512, cornerRadius: 114))
        renderer.scale = 2.0
        if let renderedIcon = renderer.nsImage {
            NSApp.applicationIconImage = renderedIcon
        }
    }

    private func resolvedWindowAppearance() -> NSAppearance? {
        switch viewModel.appearancePreference {
        case .system:
            return nil
        case .light:
            return NSAppearance(named: .aqua)
        case .dark:
            return NSAppearance(named: .darkAqua)
        }
    }

    private func applyAppearancePreference() {
        let resolvedAppearance = resolvedWindowAppearance()
        mainWindow?.appearance = resolvedAppearance
        preferencesWindow?.appearance = resolvedAppearance
        miniPlayerWindow?.appearance = resolvedAppearance
        menuBarController?.applyPopoverAppearance(resolvedAppearance)
    }

    private func observeAppearanceState() {
        withObservationTracking {
            _ = viewModel.appearancePreference
            _ = viewModel.committedSettings.appearanceMode
        } onChange: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.applyAppearancePreference()
                self.observeAppearanceState()
            }
        }
    }

    private func observeAuthenticationState() {
        withObservationTracking {
            _ = viewModel.isAuthenticated
        } onChange: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                if !self.viewModel.isAuthenticated, let prefsWin = self.preferencesWindow {
                    for sheet in prefsWin.sheets {
                        prefsWin.endSheet(sheet)
                    }
                    prefsWin.close()
                }
                self.observeAuthenticationState()
            }
        }
    }

    private func observeMiniPlayerState() {
        withObservationTracking {
            _ = viewModel.isShowingMiniPlayer
            _ = viewModel.isMiniPlayerPinnedOnTop
        } onChange: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.syncMiniPlayerWindowState()
                self.observeMiniPlayerState()
            }
        }
    }

    private func syncMiniPlayerWindowState() {
        miniPlayerWindow?.level = viewModel.isMiniPlayerPinnedOnTop ? .floating : .normal
        if viewModel.isShowingMiniPlayer && viewModel.isAuthenticated {
            wasShowingMiniPlayer = true
            mainWindow?.orderOut(nil)
            showOrCreateMiniPlayerWindow()
        } else if wasShowingMiniPlayer {
            wasShowingMiniPlayer = false
            miniPlayerWindow?.orderOut(nil)
            showOrCreateMainWindow()
        } else {
            miniPlayerWindow?.orderOut(nil)
        }
    }

    private func exitMiniPlayerAndShowMainWindow() {
        wasShowingMiniPlayer = false
        if viewModel.isShowingMiniPlayer {
            viewModel.isShowingMiniPlayer = false
        }
        miniPlayerWindow?.orderOut(nil)
        showOrCreateMainWindow()
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        if !flag {
            if viewModel.isShowingMiniPlayer && viewModel.isAuthenticated {
                showOrCreateMiniPlayerWindow()
            } else {
                showOrCreateMainWindow()
            }
        }
        return true
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }

    func applicationDockMenu(_ sender: NSApplication) -> NSMenu? {
        let menu = NSMenu()
        menu.autoenablesItems = false

        let trackTitle = viewModel.isAuthenticated
            ? cloudTuneResolvedDisplayTitle(for: viewModel)
            : "未在播放"
        let header = NSMenuItem(title: trackTitle, action: nil, keyEquivalent: "")
        header.isEnabled = false
        menu.addItem(header)
        if let artist = viewModel.nowPlayingMetadata?.artist?.trimmedNilIfEmpty ?? viewModel.currentTrack?.displayArtist {
            let sub = NSMenuItem(title: artist, action: nil, keyEquivalent: "")
            sub.isEnabled = false
            menu.addItem(sub)
        }
        menu.addItem(.separator())

        let toggleItem = NSMenuItem(
            title: viewModel.isPlaying ? "暂停" : "播放",
            action: #selector(handleDockTogglePlay),
            keyEquivalent: ""
        )
        toggleItem.target = self
        toggleItem.isEnabled = viewModel.isAuthenticated
        menu.addItem(toggleItem)

        let prevItem = NSMenuItem(title: "上一首", action: #selector(handleDockPrev), keyEquivalent: "")
        prevItem.target = self
        prevItem.isEnabled = viewModel.isAuthenticated && viewModel.canSkipPrevious
        menu.addItem(prevItem)

        let nextItem = NSMenuItem(title: "下一首", action: #selector(handleDockNext), keyEquivalent: "")
        nextItem.target = self
        nextItem.isEnabled = viewModel.isAuthenticated && viewModel.canSkipNext
        menu.addItem(nextItem)

        let shuffleItem = NSMenuItem(title: "随机播放", action: #selector(handleDockToggleShuffle), keyEquivalent: "")
        shuffleItem.target = self
        shuffleItem.state = viewModel.shuffle ? .on : .off
        shuffleItem.isEnabled = viewModel.isAuthenticated
        menu.addItem(shuffleItem)

        menu.addItem(.separator())

        let miniItem = NSMenuItem(
            title: viewModel.isShowingMiniPlayer ? "退出迷你播放器" : "迷你播放器",
            action: #selector(handleToggleMiniPlayer),
            keyEquivalent: ""
        )
        miniItem.target = self
        miniItem.isEnabled = viewModel.isAuthenticated
        menu.addItem(miniItem)

        let showWin = NSMenuItem(title: "显示主窗口", action: #selector(handleMenuShowWindow), keyEquivalent: "")
        showWin.target = self
        menu.addItem(showWin)
        return menu
    }

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        guard !isQuittingExplicitly else { return true }
        if sender === preferencesWindow {
            _ = sender.makeFirstResponder(nil)
            return viewModel.canCloseSettingsSurface()
        }
        if sender === miniPlayerWindow {
            exitMiniPlayerAndShowMainWindow()
            return false
        }
        if sender === mainWindow {
            if viewModel.isShowingSettingsSheet {
                _ = sender.makeFirstResponder(nil)
                _ = viewModel.canCloseSettingsSurface()
                return false
            }
            sender.orderOut(nil)
            return false
        }
        return true
    }

    func showOrCreateMainWindow() {
        if viewModel.isShowingMiniPlayer {
            wasShowingMiniPlayer = false
            viewModel.isShowingMiniPlayer = false
        }
        miniPlayerWindow?.orderOut(nil)

        if let window = mainWindow {
            applyAppearancePreference()
            window.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }

        let hosting = NSHostingController(rootView: MacWorkspaceView(viewModel: viewModel))
        let window = NSWindow(contentViewController: hosting)
        window.identifier = NSUserInterfaceItemIdentifier("cloudtune.main")
        window.title = "CloudTune"
        window.titleVisibility = .hidden
        window.toolbarStyle = .unified
        window.styleMask = [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView]
        window.setContentSize(NSSize(width: 1460, height: 930))
        window.minSize = NSSize(width: 900, height: 620)
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.center()
        self.mainWindow = window
        applyAppearancePreference()

        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    private func showOrCreateMiniPlayerWindow() {
        if let existing = miniPlayerWindow {
            existing.level = viewModel.isMiniPlayerPinnedOnTop ? .floating : .normal
            applyAppearancePreference()
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }

        let miniView = MacMiniPlayerView(
            viewModel: viewModel,
            onExpandMainWindow: { [weak self] in
                self?.exitMiniPlayerAndShowMainWindow()
            },
            onPreferredSizeChange: { [weak self] newSize in
                self?.resizeMiniPlayerWindow(to: newSize, animated: true)
            }
        )
        let hosting = NSHostingController(rootView: miniView)
        let window = NSWindow(contentViewController: hosting)
        window.identifier = NSUserInterfaceItemIdentifier("cloudtune.miniplayer")
        window.title = "CloudTune 迷你播放器"
        window.styleMask = [.titled, .closable, .fullSizeContentView]
        window.titleVisibility = .hidden
        window.titlebarAppearsTransparent = true
        window.isMovableByWindowBackground = true
        window.isOpaque = false
        window.backgroundColor = .clear
        window.hasShadow = true
        window.level = viewModel.isMiniPlayerPinnedOnTop ? .floating : .normal
        window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        window.standardWindowButton(.closeButton)?.isHidden = true
        window.standardWindowButton(.miniaturizeButton)?.isHidden = true
        window.standardWindowButton(.zoomButton)?.isHidden = true
        window.setContentSize(MacMiniPlayerView.artworkSquareSize)
        window.isReleasedWhenClosed = false
        window.delegate = self
        if let screenFrame = (mainWindow?.screen ?? NSScreen.main)?.visibleFrame {
            let winSize = window.frame.size
            let origin = NSPoint(
                x: screenFrame.maxX - winSize.width - 28,
                y: screenFrame.maxY - winSize.height - 36
            )
            window.setFrameOrigin(origin)
        } else {
            window.center()
        }
        self.miniPlayerWindow = window
        applyAppearancePreference()
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    private func resizeMiniPlayerWindow(to contentSize: CGSize, animated: Bool) {
        guard let window = miniPlayerWindow else { return }
        let currentFrame = window.frame
        let targetFrameSize = window.frameRect(forContentRect: NSRect(origin: .zero, size: contentSize)).size
        guard abs(currentFrame.width - targetFrameSize.width) > 0.5
            || abs(currentFrame.height - targetFrameSize.height) > 0.5 else {
            return
        }
        var nextFrame = NSRect(
            x: currentFrame.midX - targetFrameSize.width * 0.5,
            y: currentFrame.maxY - targetFrameSize.height,
            width: targetFrameSize.width,
            height: targetFrameSize.height
        )
        if let visible = (window.screen ?? NSScreen.main)?.visibleFrame {
            nextFrame.origin.x = min(max(visible.minX + 8, nextFrame.origin.x), visible.maxX - nextFrame.width - 8)
            nextFrame.origin.y = min(max(visible.minY + 8, nextFrame.origin.y), visible.maxY - nextFrame.height - 8)
        }
        window.setFrame(nextFrame, display: true, animate: animated)
    }

    func showOrCreatePreferencesWindow() {
        viewModel.isShowingSettingsSheet = false
        if let existing = preferencesWindow {
            applyAppearancePreference()
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let prefsView = MacPreferencesView(
            viewModel: viewModel,
            onClose: { [weak self] in
                guard let self else { return }
                Task { @MainActor in
                    if await self.viewModel.commitPendingSettingsDraftsIfNeeded() {
                        self.preferencesWindow?.close()
                    }
                }
            }
        )
        let hosting = NSHostingController(rootView: prefsView.frame(width: 520))
        hosting.sizingOptions = [.intrinsicContentSize]
        let window = NSWindow(contentViewController: hosting)
        window.identifier = NSUserInterfaceItemIdentifier("cloudtune.preferences")
        window.title = "偏好设置"
        window.styleMask = [.titled, .closable]
        hosting.view.layoutSubtreeIfNeeded()
        let fitted = hosting.view.fittingSize
        window.setContentSize(NSSize(width: 520, height: max(480, fitted.height)))
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.center()
        self.preferencesWindow = window
        applyAppearancePreference()
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    func quitExplicitly() {
        isQuittingExplicitly = true
        NSApplication.shared.terminate(nil)
    }

    private func buildApplicationMenu() {
        let mainMenu = NSMenu()

        // 1. Application Menu
        let appMenuItem = NSMenuItem()
        mainMenu.addItem(appMenuItem)
        let appMenu = NSMenu()
        appMenu.addItem(withTitle: "关于 CloudTune", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())

        let prefsItem = NSMenuItem(title: "偏好设置…", action: #selector(handleMenuShowPreferences), keyEquivalent: ",")
        prefsItem.target = self
        appMenu.addItem(prefsItem)
        appMenu.addItem(.separator())

        let showItem = NSMenuItem(title: "显示主窗口", action: #selector(handleMenuShowWindow), keyEquivalent: "0")
        showItem.target = self
        appMenu.addItem(showItem)

        let closeItem = NSMenuItem(title: "关闭 / 隐藏窗口", action: #selector(handleMenuSmartCloseWindow), keyEquivalent: "w")
        closeItem.target = self
        appMenu.addItem(closeItem)
        appMenu.addItem(.separator())

        let quitItem = NSMenuItem(title: "退出 CloudTune", action: #selector(handleMenuQuit), keyEquivalent: "q")
        quitItem.target = self
        appMenu.addItem(quitItem)
        appMenuItem.submenu = appMenu

        // 2. Edit Menu (with Cmd+F search focus)
        let editMenuItem = NSMenuItem()
        mainMenu.addItem(editMenuItem)
        let editMenu = NSMenu(title: "编辑")
        editMenu.addItem(withTitle: "撤销", action: Selector(("undo:")), keyEquivalent: "z")
        editMenu.addItem(withTitle: "重做", action: Selector(("redo:")), keyEquivalent: "Z")
        editMenu.addItem(.separator())
        editMenu.addItem(withTitle: "剪切", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        editMenu.addItem(withTitle: "拷贝", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editMenu.addItem(.separator())
        let findItem = NSMenuItem(title: "搜索曲库…", action: #selector(handleMenuFocusSearch), keyEquivalent: "f")
        findItem.target = self
        editMenu.addItem(findItem)
        editMenuItem.submenu = editMenu

        // 3. Playback Control Menu
        let controlMenuItem = NSMenuItem()
        mainMenu.addItem(controlMenuItem)
        let controlMenu = NSMenu(title: "控制")
        let playPause = NSMenuItem(title: "播放 / 暂停", action: #selector(handleDockTogglePlay), keyEquivalent: " ")
        playPause.keyEquivalentModifierMask = []
        playPause.target = self
        controlMenu.addItem(playPause)

        let prev = NSMenuItem(title: "上一首", action: #selector(handleDockPrev), keyEquivalent: String(UnicodeScalar(NSLeftArrowFunctionKey)!))
        prev.keyEquivalentModifierMask = [.command]
        prev.target = self
        controlMenu.addItem(prev)

        let next = NSMenuItem(title: "下一首", action: #selector(handleDockNext), keyEquivalent: String(UnicodeScalar(NSRightArrowFunctionKey)!))
        next.keyEquivalentModifierMask = [.command]
        next.target = self
        controlMenu.addItem(next)
        controlMenu.addItem(.separator())

        let shuffleItem = NSMenuItem(title: "随机播放", action: #selector(handleDockToggleShuffle), keyEquivalent: "s")
        shuffleItem.keyEquivalentModifierMask = [.command, .option]
        shuffleItem.target = self
        controlMenu.addItem(shuffleItem)

        let loopItem = NSMenuItem(title: "切换循环模式", action: #selector(handleCycleLoopMode), keyEquivalent: "r")
        loopItem.keyEquivalentModifierMask = [.command, .option]
        loopItem.target = self
        controlMenu.addItem(loopItem)
        controlMenu.addItem(.separator())

        let volUp = NSMenuItem(title: "增大音量", action: #selector(handleVolumeUp), keyEquivalent: String(UnicodeScalar(NSUpArrowFunctionKey)!))
        volUp.keyEquivalentModifierMask = [.command]
        volUp.target = self
        controlMenu.addItem(volUp)

        let volDown = NSMenuItem(title: "减小音量", action: #selector(handleVolumeDown), keyEquivalent: String(UnicodeScalar(NSDownArrowFunctionKey)!))
        volDown.keyEquivalentModifierMask = [.command]
        volDown.target = self
        controlMenu.addItem(volDown)

        let muteItem = NSMenuItem(title: "静音 / 取消静音", action: #selector(handleToggleMute), keyEquivalent: "")
        muteItem.target = self
        controlMenu.addItem(muteItem)
        controlMenu.addItem(.separator())

        let locateItem = NSMenuItem(title: "定位当前播放曲目", action: #selector(handleLocateCurrentTrack), keyEquivalent: "l")
        locateItem.keyEquivalentModifierMask = [.command]
        locateItem.target = self
        controlMenu.addItem(locateItem)
        controlMenuItem.submenu = controlMenu

        // 4. View & Window Menu
        let viewMenuItem = NSMenuItem()
        mainMenu.addItem(viewMenuItem)
        let viewMenu = NSMenu(title: "视图")
        for (idx, tab) in [ModuleTab.music, .video, .cloud, .transfers].enumerated() {
            let item = NSMenuItem(title: tab.title, action: #selector(handleSwitchModule(_:)), keyEquivalent: "\(idx + 1)")
            item.tag = idx
            item.target = self
            viewMenu.addItem(item)
        }
        viewMenu.addItem(.separator())

        let albumStageItem = NSMenuItem(title: "显示 / 隐藏专辑封面舞台", action: #selector(handleToggleAlbumStage), keyEquivalent: "k")
        albumStageItem.keyEquivalentModifierMask = [.command, .shift]
        albumStageItem.target = self
        viewMenu.addItem(albumStageItem)

        let lyricsItem = NSMenuItem(title: "显示 / 隐藏同步歌词", action: #selector(handleToggleSyncedLyrics), keyEquivalent: "'")
        lyricsItem.keyEquivalentModifierMask = [.command]
        lyricsItem.target = self
        viewMenu.addItem(lyricsItem)

        let queueItem = NSMenuItem(title: "显示 / 隐藏待播队列", action: #selector(handleToggleQueueInspector), keyEquivalent: "u")
        queueItem.target = self
        viewMenu.addItem(queueItem)
        viewMenu.addItem(.separator())

        let miniPlayerItem = NSMenuItem(title: "进入 / 退出迷你播放器", action: #selector(handleToggleMiniPlayer), keyEquivalent: "m")
        miniPlayerItem.keyEquivalentModifierMask = [.command, .shift]
        miniPlayerItem.target = self
        viewMenu.addItem(miniPlayerItem)

        let fullScreenItem = NSMenuItem(title: "进入 / 退出沉浸式全屏播放器", action: #selector(handleToggleFullScreenPlayer), keyEquivalent: "f")
        fullScreenItem.keyEquivalentModifierMask = [.command, .shift]
        fullScreenItem.target = self
        viewMenu.addItem(fullScreenItem)
        viewMenuItem.submenu = viewMenu

        NSApp.mainMenu = mainMenu
    }

    func validateMenuItem(_ menuItem: NSMenuItem) -> Bool {
        switch menuItem.action {
        case #selector(handleDockTogglePlay):
            guard viewModel.isAuthenticated else { return false }
            if menuItem.keyEquivalent == " " {
                return MacShortcutFocusGuard.shouldAllowSingleKeyPlaybackShortcut(in: NSApp.keyWindow)
            }
            return true
        case #selector(handleDockPrev):
            return viewModel.isAuthenticated && viewModel.canSkipPrevious
        case #selector(handleDockNext):
            return viewModel.isAuthenticated && viewModel.canSkipNext
        case #selector(handleDockToggleShuffle):
            menuItem.state = viewModel.shuffle ? .on : .off
            return viewModel.isAuthenticated
        case #selector(handleCycleLoopMode):
            menuItem.state = viewModel.loopMode != .off ? .on : .off
            return viewModel.isAuthenticated
        case #selector(handleToggleMute):
            menuItem.state = viewModel.isMuted ? .on : .off
            return true
        case #selector(handleLocateCurrentTrack):
            return viewModel.isAuthenticated && viewModel.currentTrack != nil
        case #selector(handleToggleAlbumStage):
            menuItem.state = viewModel.isShowingAlbumStage ? .on : .off
            return viewModel.isAuthenticated
        case #selector(handleToggleSyncedLyrics):
            menuItem.state = (viewModel.isShowingNowPlaying && viewModel.inspectorTab == .lyrics) ? .on : .off
            return viewModel.isAuthenticated
        case #selector(handleToggleQueueInspector):
            menuItem.state = (viewModel.isShowingNowPlaying && viewModel.inspectorTab == .queue) ? .on : .off
            return viewModel.isAuthenticated
        case #selector(handleToggleMiniPlayer):
            menuItem.state = viewModel.isShowingMiniPlayer ? .on : .off
            return viewModel.isAuthenticated
        case #selector(handleToggleFullScreenPlayer):
            menuItem.state = viewModel.isShowingFullScreenPlayer ? .on : .off
            return viewModel.isAuthenticated
        case #selector(handleVolumeUp),
             #selector(handleVolumeDown),
             #selector(handleMenuFocusSearch),
             #selector(handleSwitchModule(_:)):
            return viewModel.isAuthenticated
        default:
            return true
        }
    }

    @objc private func handleMenuShowWindow() {
        showOrCreateMainWindow()
    }

    @objc private func handleMenuShowPreferences() {
        showOrCreatePreferencesWindow()
    }

    @objc private func handleMenuSmartCloseWindow() {
        if let keyWin = NSApp.keyWindow {
            if keyWin.isSheet, keyWin.sheetParent === preferencesWindow, let parent = keyWin.sheetParent {
                parent.endSheet(keyWin)
                return
            }
            if keyWin === preferencesWindow {
                keyWin.performClose(nil)
                return
            }
            if keyWin === miniPlayerWindow {
                exitMiniPlayerAndShowMainWindow()
                return
            }
        }
        if viewModel.isShowingWebLoginSheet {
            viewModel.isShowingWebLoginSheet = false
            return
        }
        if viewModel.activeVideoURL != nil {
            viewModel.activeVideoURL = nil
            viewModel.activeVideoTrack = nil
            return
        }
        if viewModel.pendingExternalVideoChoice != nil {
            viewModel.pendingExternalVideoChoice = nil
            return
        }
        if viewModel.isShowingFullScreenPlayer {
            viewModel.isShowingFullScreenPlayer = false
            return
        }
        if viewModel.isShowingSettingsSheet {
            _ = mainWindow?.makeFirstResponder(nil)
            _ = viewModel.canCloseSettingsSurface()
            return
        }
        if let keyWin = NSApp.keyWindow {
            if keyWin.isSheet, let parent = keyWin.sheetParent {
                parent.endSheet(keyWin)
                return
            }
            if keyWin !== mainWindow {
                keyWin.performClose(nil)
                return
            }
        }
        mainWindow?.orderOut(nil)
    }

    @objc private func handleMenuFocusSearch() {
        showOrCreateMainWindow()
        NotificationCenter.default.post(name: .cloudTuneFocusSearch, object: nil)
    }

    @objc private func handleLocateCurrentTrack() {
        showOrCreateMainWindow()
        NotificationCenter.default.post(name: .cloudTuneLocateCurrentTrack, object: nil)
    }

    @objc private func handleSwitchModule(_ sender: NSMenuItem) {
        let tabs: [ModuleTab] = [.music, .video, .cloud, .transfers]
        guard tabs.indices.contains(sender.tag) else { return }
        showOrCreateMainWindow()
        viewModel.isShowingFullScreenPlayer = false
        viewModel.isShowingAlbumStage = false
        viewModel.activeModule = tabs[sender.tag]
    }

    @objc private func handleToggleAlbumStage() {
        showOrCreateMainWindow()
        viewModel.isShowingFullScreenPlayer = false
        viewModel.isShowingAlbumStage.toggle()
    }

    @objc private func handleToggleSyncedLyrics() {
        showOrCreateMainWindow()
        if viewModel.isShowingNowPlaying && viewModel.inspectorTab == .lyrics {
            viewModel.isShowingNowPlaying = false
        } else {
            viewModel.inspectorTab = .lyrics
            viewModel.isShowingNowPlaying = true
        }
    }

    @objc private func handleToggleQueueInspector() {
        showOrCreateMainWindow()
        if viewModel.isShowingNowPlaying && viewModel.inspectorTab == .queue {
            viewModel.isShowingNowPlaying = false
        } else {
            viewModel.inspectorTab = .queue
            viewModel.isShowingNowPlaying = true
        }
    }

    @objc private func handleToggleMiniPlayer() {
        guard viewModel.isAuthenticated else { return }
        if viewModel.isShowingMiniPlayer {
            exitMiniPlayerAndShowMainWindow()
        } else {
            viewModel.isShowingFullScreenPlayer = false
            viewModel.isShowingMiniPlayer = true
        }
    }

    @objc private func handleToggleFullScreenPlayer() {
        guard viewModel.isAuthenticated else { return }
        if viewModel.isShowingFullScreenPlayer {
            viewModel.isShowingFullScreenPlayer = false
        } else {
            handleEnterFullScreenFromExternal()
        }
    }

    private func handleEnterFullScreenFromExternal() {
        guard viewModel.isAuthenticated else {
            showOrCreateMainWindow()
            return
        }
        showOrCreateMainWindow()
        viewModel.isShowingFullScreenPlayer = true
    }

    @objc private func handleDockTogglePlay() {
        Task { await viewModel.togglePlayback() }
    }

    @objc private func handleDockPrev() {
        Task { await viewModel.playAdjacent(direction: -1) }
    }

    @objc private func handleDockNext() {
        Task { await viewModel.playAdjacent(direction: 1) }
    }

    @objc private func handleDockToggleShuffle() {
        viewModel.toggleShuffle()
    }

    @objc private func handleCycleLoopMode() {
        viewModel.cycleLoopMode()
    }

    @objc private func handleVolumeUp() {
        viewModel.setVolume(viewModel.volume + 0.08)
    }

    @objc private func handleVolumeDown() {
        viewModel.setVolume(viewModel.volume - 0.08)
    }

    @objc private func handleToggleMute() {
        viewModel.toggleMute()
    }

    @objc private func handleMenuQuit() {
        quitExplicitly()
    }
}

/// Native template `NSStatusItem` + left-click `NSPopover` + right-click `NSMenu` status bar controller.
@MainActor
final class MenuBarController: NSObject {
    private let viewModel: CloudTuneViewModel
    private let statusItem: NSStatusItem
    private let popover: NSPopover
    private let popoverHostingController: NSHostingController<MacMenuBarPopoverView>
    private let onToggleMiniPlayer: () -> Void
    private let onOpenFullScreenPlayer: () -> Void
    private let onShowMainWindow: () -> Void
    private let onShowPreferences: () -> Void
    private let onQuitApp: () -> Void

    init(
        viewModel: CloudTuneViewModel,
        onToggleMiniPlayer: @escaping () -> Void,
        onOpenFullScreenPlayer: @escaping () -> Void,
        onShowMainWindow: @escaping () -> Void,
        onShowPreferences: @escaping () -> Void,
        onQuitApp: @escaping () -> Void
    ) {
        self.viewModel = viewModel
        self.onToggleMiniPlayer = onToggleMiniPlayer
        self.onOpenFullScreenPlayer = onOpenFullScreenPlayer
        self.onShowMainWindow = onShowMainWindow
        self.onShowPreferences = onShowPreferences
        self.onQuitApp = onQuitApp
        self.statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        let pop = NSPopover()
        pop.behavior = .transient
        pop.animates = true
        self.popover = pop

        let placeholderView = MacMenuBarPopoverView(viewModel: viewModel)
        self.popoverHostingController = NSHostingController(rootView: placeholderView)
        super.init()

        let configuredView = MacMenuBarPopoverView(
            viewModel: viewModel,
            onToggleMiniPlayer: { [weak self] in
                self?.popover.performClose(nil)
                self?.onToggleMiniPlayer()
            },
            onOpenFullScreenPlayer: { [weak self] in
                self?.popover.performClose(nil)
                self?.onOpenFullScreenPlayer()
            },
            onShowMainWindow: { [weak self] in
                self?.popover.performClose(nil)
                self?.onShowMainWindow()
            },
            onShowPreferences: { [weak self] in
                self?.popover.performClose(nil)
                self?.onShowPreferences()
            },
            onQuitApp: { [weak self] in
                self?.popover.performClose(nil)
                self?.onQuitApp()
            }
        )
        popoverHostingController.rootView = configuredView
        popoverHostingController.sizingOptions = [.intrinsicContentSize]
        popover.contentViewController = popoverHostingController

        if let button = statusItem.button {
            button.imagePosition = .imageOnly
            button.toolTip = "CloudTune"
            button.setAccessibilityLabel("CloudTune")
            button.image = MacMenuBarIconFactory.makeStatusBarTemplateImage(isPlaying: viewModel.isPlaying)
            button.target = self
            button.action = #selector(handleStatusBarButtonAction(_:))
            button.sendAction(on: [.leftMouseUp, .rightMouseUp])
        }

        observePlaybackIcon()
    }

    func applyPopoverAppearance(_ appearance: NSAppearance?) {
        popoverHostingController.view.appearance = appearance
    }

    private func observePlaybackIcon() {
        withObservationTracking {
            _ = viewModel.isPlaying
            _ = viewModel.currentTrackId
        } onChange: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.statusItem.button?.image = MacMenuBarIconFactory.makeStatusBarTemplateImage(
                    isPlaying: self.viewModel.isPlaying
                )
                self.observePlaybackIcon()
            }
        }
    }

    @objc private func handleStatusBarButtonAction(_ sender: NSStatusBarButton) {
        let event = NSApp.currentEvent
        let isContextClick = (event?.type == .rightMouseUp)
            || (event?.modifierFlags.contains(.control) == true)

        if isContextClick {
            if popover.isShown {
                popover.performClose(nil)
            }
            let menu = buildContextMenu()
            statusItem.menu = menu
            sender.performClick(nil)
            statusItem.menu = nil
        } else {
            if popover.isShown {
                popover.performClose(sender)
            } else {
                popover.show(relativeTo: sender.bounds, of: sender, preferredEdge: .minY)
                NSApp.activate(ignoringOtherApps: true)
            }
        }
    }

    private func buildContextMenu() -> NSMenu {
        let menu = NSMenu()
        menu.autoenablesItems = false

        let trackTitle = viewModel.isAuthenticated
            ? cloudTuneResolvedDisplayTitle(for: viewModel)
            : "未登录"
        let header = NSMenuItem(title: "CloudTune · \(trackTitle)", action: nil, keyEquivalent: "")
        header.isEnabled = false
        menu.addItem(header)
        if let artist = viewModel.nowPlayingMetadata?.artist?.trimmedNilIfEmpty ?? viewModel.currentTrack?.displayArtist {
            let sub = NSMenuItem(title: artist, action: nil, keyEquivalent: "")
            sub.isEnabled = false
            menu.addItem(sub)
        }
        menu.addItem(.separator())

        let toggleItem = NSMenuItem(
            title: viewModel.isPlaying ? "暂停播放" : "开始 / 继续播放",
            action: #selector(menuTogglePlayPause),
            keyEquivalent: ""
        )
        toggleItem.target = self
        toggleItem.isEnabled = viewModel.isAuthenticated
        menu.addItem(toggleItem)

        let prevItem = NSMenuItem(title: "上一首", action: #selector(menuPreviousTrack), keyEquivalent: "")
        prevItem.target = self
        prevItem.isEnabled = viewModel.isAuthenticated && viewModel.canSkipPrevious
        menu.addItem(prevItem)

        let nextItem = NSMenuItem(title: "下一首", action: #selector(menuNextTrack), keyEquivalent: "")
        nextItem.target = self
        nextItem.isEnabled = viewModel.isAuthenticated && viewModel.canSkipNext
        menu.addItem(nextItem)

        let shuffleItem = NSMenuItem(title: "随机播放", action: #selector(menuToggleShuffle), keyEquivalent: "")
        shuffleItem.target = self
        shuffleItem.state = viewModel.shuffle ? .on : .off
        shuffleItem.isEnabled = viewModel.isAuthenticated
        menu.addItem(shuffleItem)

        let loopMenuItem = NSMenuItem(title: "循环模式", action: nil, keyEquivalent: "")
        loopMenuItem.isEnabled = viewModel.isAuthenticated
        let loopSubmenu = NSMenu(title: "循环模式")
        loopSubmenu.autoenablesItems = false
        for (idx, entry) in [(LoopMode.off, "不循环"), (.all, "列表循环"), (.one, "单曲循环")].enumerated() {
            let item = NSMenuItem(title: entry.1, action: #selector(menuSelectLoopMode(_:)), keyEquivalent: "")
            item.tag = idx
            item.target = self
            item.state = (viewModel.loopMode == entry.0) ? .on : .off
            item.isEnabled = viewModel.isAuthenticated
            loopSubmenu.addItem(item)
        }
        loopMenuItem.submenu = loopSubmenu
        menu.addItem(loopMenuItem)

        menu.addItem(.separator())

        let volumePct = Int((viewModel.volume * 100).rounded())
        let volumeHeader = NSMenuItem(title: "音量：\(volumePct)%", action: nil, keyEquivalent: "")
        volumeHeader.isEnabled = false
        menu.addItem(volumeHeader)

        let volUpItem = NSMenuItem(title: "增大音量", action: #selector(menuVolumeUp), keyEquivalent: "")
        volUpItem.target = self
        volUpItem.isEnabled = viewModel.valueCanIncreaseVolume
        menu.addItem(volUpItem)

        let volDownItem = NSMenuItem(title: "减小音量", action: #selector(menuVolumeDown), keyEquivalent: "")
        volDownItem.target = self
        volDownItem.isEnabled = viewModel.valueCanDecreaseVolume
        menu.addItem(volDownItem)

        let muteItem = NSMenuItem(
            title: viewModel.isMuted ? "取消静音" : "静音",
            action: #selector(menuToggleMute),
            keyEquivalent: ""
        )
        muteItem.target = self
        muteItem.state = viewModel.isMuted ? .on : .off
        menu.addItem(muteItem)

        menu.addItem(.separator())

        let miniItem = NSMenuItem(
            title: viewModel.isShowingMiniPlayer ? "退出迷你播放器" : "迷你播放器",
            action: #selector(menuToggleMini),
            keyEquivalent: "m"
        )
        miniItem.keyEquivalentModifierMask = [.command, .shift]
        miniItem.target = self
        miniItem.state = viewModel.isShowingMiniPlayer ? .on : .off
        miniItem.isEnabled = viewModel.isAuthenticated
        menu.addItem(miniItem)

        let fullItem = NSMenuItem(
            title: viewModel.isShowingFullScreenPlayer ? "退出全屏播放器" : "沉浸式全屏播放器",
            action: #selector(menuOpenFullScreen),
            keyEquivalent: "f"
        )
        fullItem.keyEquivalentModifierMask = [.command, .shift]
        fullItem.target = self
        fullItem.state = viewModel.isShowingFullScreenPlayer ? .on : .off
        fullItem.isEnabled = viewModel.isAuthenticated
        menu.addItem(fullItem)

        menu.addItem(.separator())

        let prefsItem = NSMenuItem(title: "偏好设置…", action: #selector(menuShowPrefs), keyEquivalent: ",")
        prefsItem.target = self
        menu.addItem(prefsItem)

        let showItem = NSMenuItem(title: "打开主窗口", action: #selector(menuShowWindow), keyEquivalent: "")
        showItem.target = self
        menu.addItem(showItem)

        let quitItem = NSMenuItem(title: "退出 CloudTune", action: #selector(menuQuit), keyEquivalent: "")
        quitItem.target = self
        menu.addItem(quitItem)

        return menu
    }

    @objc private func menuTogglePlayPause() {
        Task { await viewModel.togglePlayback() }
    }

    @objc private func menuPreviousTrack() {
        Task { await viewModel.playAdjacent(direction: -1) }
    }

    @objc private func menuNextTrack() {
        Task { await viewModel.playAdjacent(direction: 1) }
    }

    @objc private func menuToggleShuffle() {
        viewModel.toggleShuffle()
    }

    @objc private func menuSelectLoopMode(_ sender: NSMenuItem) {
        let modes: [LoopMode] = [.off, .all, .one]
        guard modes.indices.contains(sender.tag) else { return }
        viewModel.loopMode = modes[sender.tag]
    }

    @objc private func menuVolumeUp() {
        viewModel.setVolume(viewModel.volume + 0.10)
    }

    @objc private func menuVolumeDown() {
        viewModel.setVolume(viewModel.volume - 0.10)
    }

    @objc private func menuToggleMute() {
        viewModel.toggleMute()
    }

    @objc private func menuToggleMini() {
        onToggleMiniPlayer()
    }

    @objc private func menuOpenFullScreen() {
        onOpenFullScreenPlayer()
    }

    @objc private func menuShowPrefs() {
        onShowPreferences()
    }

    @objc private func menuShowWindow() {
        onShowMainWindow()
    }

    @objc private func menuQuit() {
        onQuitApp()
    }
}

private extension CloudTuneViewModel {
    var valueCanIncreaseVolume: Bool { volume < 0.999 }
    var valueCanDecreaseVolume: Bool { volume > 0.001 }
}
