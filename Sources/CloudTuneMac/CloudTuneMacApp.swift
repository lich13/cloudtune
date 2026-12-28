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
final class CloudTuneAppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate {
    private let viewModel = CloudTuneViewModel()
    private var mainWindow: NSWindow?
    private var preferencesWindow: NSWindow?
    private var miniPlayerWindow: NSWindow?
    private var menuBarController: MenuBarController?
    private var prefsNotificationToken: NSObjectProtocol?
    private var isQuittingExplicitly = false
    private var wasShowingMiniPlayer = false

    func applicationDidFinishLaunching(_ notification: Notification) {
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
            actions: MacShellActions(
                toggleMiniPlayer: { [weak self] in self?.toggleMiniPlayer() },
                toggleFullScreenPlayer: { [weak self] in self?.toggleFullScreenPlayer() },
                showMainWindow: { [weak self] in self?.showOrCreateMainWindow() },
                showPreferences: { [weak self] in self?.showOrCreatePreferencesWindow() },
                quit: { [weak self] in self?.quitExplicitly() }
            )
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

    private func applyAppearancePreference() {
        let userAppearance = MacWindowChrome.resolvedAppearance(for: viewModel.appearancePreference)
        MacWindowChrome.applyMainWindowAppearance(to: mainWindow, viewModel: viewModel)
        preferencesWindow?.appearance = userAppearance
        miniPlayerWindow?.appearance = userAppearance
        menuBarController?.applyPopoverAppearance(userAppearance)
    }

    private func observeAppearanceState() {
        withObservationTracking {
            _ = viewModel.appearancePreference
            _ = viewModel.committedSettings.appearanceMode
            _ = viewModel.isShowingFullScreenPlayer
            _ = viewModel.isAuthenticated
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
        .snapshot(
            viewModel.nowPlayingMenuItems()
                + viewModel.playbackMenuItems(withShortcuts: false)
                + [.separator(), miniPlayerMenuItem(), NSMenuItem.action("显示主窗口") { self.showOrCreateMainWindow() }]
        )
    }

    private func miniPlayerMenuItem() -> NSMenuItem {
        NSMenuItem.action(
            self.viewModel.isShowingMiniPlayer ? "退出迷你播放器" : "迷你播放器",
            key: "m",
            modifiers: [.command, .shift],
            isAvailable: self.viewModel.isAuthenticated
        ) { self.toggleMiniPlayer() }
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

        let window = MacWindowChrome.makeMainWindow(viewModel: viewModel, delegate: self)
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

        let window = MacWindowChrome.makeMiniPlayerWindow(
            viewModel: viewModel,
            onExpandMainWindow: { [weak self] in
                self?.exitMiniPlayerAndShowMainWindow()
            },
            onPreferredSizeChange: { [weak self] newSize in
                self?.resizeMiniPlayerWindow(to: newSize, animated: true)
            },
            delegate: self
        )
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
        MacWindowChrome.resizeMiniPlayerWindow(window, to: contentSize, animated: animated)
    }

    func showOrCreatePreferencesWindow() {
        viewModel.isShowingSettingsSheet = false
        if let existing = preferencesWindow {
            applyAppearancePreference()
            MacWindowChrome.syncPreferencesWindowHeight(existing)
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let window = MacWindowChrome.makePreferencesWindow(
            viewModel: viewModel,
            onClose: { [weak self] in
                guard let self else { return }
                Task { @MainActor in
                    if await self.viewModel.commitPendingSettingsDraftsIfNeeded() {
                        self.preferencesWindow?.close()
                    }
                }
            },
            delegate: self
        )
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
        let appMenu = NSMenu()
        appMenu.addItem(withTitle: "关于 CloudTune", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())
        appMenu.addItem(NSMenuItem.action("偏好设置…", key: ",") { self.showOrCreatePreferencesWindow() })
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "隐藏 CloudTune", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        appMenu.addItem(withTitle: "隐藏其他", action: #selector(NSApplication.hideOtherApplications(_:)), keyEquivalent: "h")
            .keyEquivalentModifierMask = [.command, .option]
        appMenu.addItem(withTitle: "全部显示", action: #selector(NSApplication.unhideAllApplications(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())
        appMenu.addItem(NSMenuItem.action("退出 CloudTune", key: "q") { self.quitExplicitly() })

        let editMenu = NSMenu(title: "编辑")
        editMenu.addItem(withTitle: "撤销", action: Selector(("undo:")), keyEquivalent: "z")
        editMenu.addItem(withTitle: "重做", action: Selector(("redo:")), keyEquivalent: "Z")
        editMenu.addItem(.separator())
        editMenu.addItem(withTitle: "剪切", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        editMenu.addItem(withTitle: "拷贝", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editMenu.addItem(.separator())
        editMenu.addItem(NSMenuItem.action("搜索曲库…", key: "f", isAvailable: self.viewModel.isAuthenticated) {
            self.showOrCreateMainWindow()
            NotificationCenter.default.post(name: .cloudTuneFocusSearch, object: nil)
        })

        let controlMenu = NSMenu(title: "控制")
        controlMenu.items = viewModel.playbackMenuItems(withShortcuts: true) + [
            NSMenuItem.action(
                "切换循环模式",
                key: "r",
                modifiers: [.command, .option],
                isOn: self.viewModel.loopMode != .off,
                isAvailable: self.viewModel.isAuthenticated
            ) { self.viewModel.cycleLoopMode() },
            .separator()
        ] + viewModel.volumeMenuItems(withShortcuts: true) + [
            .separator(),
            NSMenuItem.action(
                "定位当前播放曲目",
                key: "l",
                isAvailable: self.viewModel.isAuthenticated && self.viewModel.currentTrack != nil
            ) {
                self.showOrCreateMainWindow()
                NotificationCenter.default.post(name: .cloudTuneLocateCurrentTrack, object: nil)
            }
        ]

        let viewMenu = NSMenu(title: "视图")
        viewMenu.items = [ModuleTab.music, .video, .cloud, .transfers].enumerated().map { index, tab in
            NSMenuItem.action(tab.title, key: "\(index + 1)", isAvailable: self.viewModel.isAuthenticated) {
                self.showOrCreateMainWindow()
                self.viewModel.isShowingFullScreenPlayer = false
                self.viewModel.isShowingAlbumStage = false
                self.viewModel.activeModule = tab
            }
        } + [
            .separator(),
            NSMenuItem.action(
                "显示 / 隐藏专辑封面舞台",
                key: "k",
                modifiers: [.command, .shift],
                isOn: self.viewModel.isShowingAlbumStage,
                isAvailable: self.viewModel.isAuthenticated
            ) {
                self.showOrCreateMainWindow()
                self.viewModel.isShowingFullScreenPlayer = false
                self.viewModel.isShowingAlbumStage.toggle()
            },
            inspectorMenuItem("显示 / 隐藏同步歌词", key: "'", tab: .lyrics),
            inspectorMenuItem("显示 / 隐藏待播队列", key: "u", tab: .queue),
            .separator(),
            miniPlayerMenuItem(),
            NSMenuItem.action(
                self.viewModel.isShowingFullScreenPlayer ? "退出大屏播放" : "大屏播放",
                key: "f",
                modifiers: [.command, .shift],
                isAvailable: self.viewModel.isAuthenticated
            ) { self.toggleFullScreenPlayer() }
        ]

        let windowMenu = NSMenu(title: "窗口")
        windowMenu.addItem(withTitle: "最小化", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        windowMenu.addItem(withTitle: "缩放", action: #selector(NSWindow.performZoom(_:)), keyEquivalent: "")
        windowMenu.addItem(NSMenuItem.action("关闭窗口", key: "w") { self.closeFrontmostSurface() })
        windowMenu.addItem(.separator())
        windowMenu.addItem(NSMenuItem.action("显示主窗口", key: "0") { self.showOrCreateMainWindow() })

        let mainMenu = NSMenu()
        for submenu in [appMenu, editMenu, controlMenu, viewMenu, windowMenu] {
            let item = NSMenuItem()
            item.submenu = submenu
            mainMenu.addItem(item)
        }
        NSApp.mainMenu = mainMenu
        NSApp.windowsMenu = windowMenu
    }

    private func inspectorMenuItem(_ title: String, key: String, tab: InspectorTab) -> NSMenuItem {
        NSMenuItem.action(
            title,
            key: key,
            isOn: self.viewModel.isShowingNowPlaying && self.viewModel.inspectorTab == tab,
            isAvailable: self.viewModel.isAuthenticated
        ) {
            self.showOrCreateMainWindow()
            if self.viewModel.isShowingNowPlaying && self.viewModel.inspectorTab == tab {
                self.viewModel.isShowingNowPlaying = false
            } else {
                self.viewModel.inspectorTab = tab
                self.viewModel.isShowingNowPlaying = true
            }
        }
    }

    private func closeFrontmostSurface() {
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

    private func toggleMiniPlayer() {
        guard viewModel.isAuthenticated else { return }
        if viewModel.isShowingMiniPlayer {
            exitMiniPlayerAndShowMainWindow()
        } else {
            viewModel.isShowingFullScreenPlayer = false
            viewModel.isShowingMiniPlayer = true
        }
    }

    private func toggleFullScreenPlayer() {
        let isVisible = viewModel.isShowingFullScreenPlayer && mainWindow?.isVisible == true
        showOrCreateMainWindow()
        guard viewModel.isAuthenticated else { return }
        viewModel.isShowingFullScreenPlayer = !isVisible
    }
}

/// Native template `NSStatusItem` + left-click `NSPopover` + right-click `NSMenu` status bar controller.
@MainActor
final class MenuBarController: NSObject, NSPopoverDelegate {
    private let viewModel: CloudTuneViewModel
    private let statusItem: NSStatusItem
    private let popover: NSPopover
    private let popoverHostingController: NSHostingController<MacMenuBarPopoverView>
    private let actions: MacShellActions

    init(viewModel: CloudTuneViewModel, actions: MacShellActions) {
        self.viewModel = viewModel
        self.actions = actions
        self.statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        let bundle = MacWindowChrome.makeMenuBarPopover(viewModel: viewModel, actions: actions)
        self.popover = bundle.popover
        self.popoverHostingController = bundle.hostingController
        super.init()
        popover.delegate = self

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
        MacWindowChrome.applyPopoverAppearance(
            appearance,
            popover: popover,
            hostingController: popoverHostingController
        )
    }

    func popoverWillShow(_ notification: Notification) {
        applyPopoverAppearance(MacWindowChrome.resolvedAppearance(for: viewModel.appearancePreference))
        MacWindowChrome.syncPopoverContentSize(popover: popover, hostingController: popoverHostingController)
    }

    private func observePlaybackIcon() {
        withObservationTracking {
            _ = viewModel.isPlaying
            _ = viewModel.currentTrackId
            _ = viewModel.activeTrack?.id
            _ = viewModel.isAuthenticated
            _ = viewModel.nowPlayingMetadata?.qualityBadge
            _ = viewModel.currentTrack?.qualityBadge
        } onChange: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.observePlaybackIcon()
                self.statusItem.button?.image = MacMenuBarIconFactory.makeStatusBarTemplateImage(
                    isPlaying: self.viewModel.isPlaying
                )
                if self.popover.isShown {
                    MacWindowChrome.syncPopoverContentSize(
                        popover: self.popover,
                        hostingController: self.popoverHostingController
                    )
                    await Task.yield()
                    MacWindowChrome.syncPopoverContentSize(
                        popover: self.popover,
                        hostingController: self.popoverHostingController
                    )
                }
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
                applyPopoverAppearance(MacWindowChrome.resolvedAppearance(for: viewModel.appearancePreference))
                MacWindowChrome.syncPopoverContentSize(popover: popover, hostingController: popoverHostingController)
                popover.show(relativeTo: sender.bounds, of: sender, preferredEdge: .minY)
                MacWindowChrome.syncPopoverContentSize(popover: popover, hostingController: popoverHostingController)
                NSApp.activate(ignoringOtherApps: true)
            }
        }
    }

    private func buildContextMenu() -> NSMenu {
        let volume = NSMenuItem(title: "音量：\(Int((viewModel.volume * 100).rounded()))%", action: nil, keyEquivalent: "")
        volume.isEnabled = false
        return .snapshot(
            viewModel.nowPlayingMenuItems()
                + viewModel.playbackMenuItems(withShortcuts: false)
                + [viewModel.loopModeMenuItem(), .separator(), volume]
                + viewModel.volumeMenuItems(withShortcuts: false)
                + [
                    .separator(),
                    NSMenuItem.action(
                        self.viewModel.isShowingMiniPlayer ? "退出迷你播放器" : "迷你播放器",
                        key: "m",
                        modifiers: [.command, .shift],
                        isAvailable: self.viewModel.isAuthenticated,
                        run: actions.toggleMiniPlayer
                    ),
                    NSMenuItem.action(
                        self.viewModel.isShowingFullScreenPlayer ? "退出大屏播放" : "大屏播放",
                        key: "f",
                        modifiers: [.command, .shift],
                        isAvailable: self.viewModel.isAuthenticated,
                        run: actions.toggleFullScreenPlayer
                    ),
                    .separator(),
                    NSMenuItem.action("偏好设置…", key: ",", run: actions.showPreferences),
                    NSMenuItem.action("显示主窗口", run: actions.showMainWindow),
                    NSMenuItem.action("退出 CloudTune", run: actions.quit)
                ]
        )
    }
}
